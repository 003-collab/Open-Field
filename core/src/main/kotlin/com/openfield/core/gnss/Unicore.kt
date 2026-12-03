package com.openfield.core.gnss

import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Unicore (UM980 / UM982 family, for example Gintec G20) binary log decoder.
 *
 * Frame layout, assumed to match the NovAtel-compatible Unicore binary format (verify against the Unicore reference manual):
 *   header, 24 bytes, little endian: sync AA 44 B5, cpu idle u8, message id u16, body length u16, time reference u8,
 *   time status u8, GPS week u16, GPS milliseconds u32, receiver status u32, reserved u8, release version u8, left time u16
 *   body, [length] bytes
 *   CRC-32 (polynomial 0xEDB88320, no final xor, over header + body), 4 bytes
 * Frames that fail the CRC are skipped, so a wrong assumption shows up as no data instead of wrong data.
 *
 * Decoded messages: BESTPOS (42), BESTVEL (99), PSRDOP (174). Others are skipped.
 */
class UnicoreFrameParser(private val onFrame: (id: Int, week: Int, ms: Long, body: ByteArray) -> Unit) {
    private val buf = ByteArray(MAX_FRAME * 2)
    private var n = 0
    var framesOk = 0L; private set
    var crcFailures = 0L; private set

    fun feed(data: ByteArray, len: Int) {
        var i = 0
        while (i < len) {
            val take = minOf(len - i, buf.size - n)
            System.arraycopy(data, i, buf, n, take); n += take; i += take
            drain()
            if (take == 0) { n = 0 } // cannot happen after drain, guards against a stuck buffer
        }
    }

    private fun drain() {
        var pos = 0
        while (true) {
            // find sync
            var s = pos
            while (s + 2 < n && !(buf[s] == SYNC0 && buf[s + 1] == SYNC1 && buf[s + 2] == SYNC2)) s++
            if (s + 2 >= n) { pos = maxOf(pos, n - 2).coerceAtLeast(0); break }
            if (s + HEADER > n) { pos = s; break }
            val bodyLen = u16(s + 6)
            if (bodyLen > MAX_BODY) { pos = s + 1; continue }
            val total = HEADER + bodyLen + 4
            if (s + total > n) { pos = s; break }
            val expected = u32(s + HEADER + bodyLen)
            if (crc32(buf, s, HEADER + bodyLen) == expected) {
                framesOk++
                onFrame(u16(s + 4), u16(s + 10), u32(s + 12), buf.copyOfRange(s + HEADER, s + HEADER + bodyLen))
                pos = s + total
            } else { crcFailures++; pos = s + 1 }
        }
        if (pos > 0) { System.arraycopy(buf, pos, buf, 0, n - pos); n -= pos }
    }

    private fun u16(o: Int) = (buf[o].toInt() and 0xFF) or ((buf[o + 1].toInt() and 0xFF) shl 8)
    private fun u32(o: Int) = (u16(o).toLong()) or (u16(o + 2).toLong() shl 16)

    companion object {
        const val HEADER = 24
        const val MAX_BODY = 8192
        const val MAX_FRAME = HEADER + MAX_BODY + 4
        private const val SYNC0 = 0xAA.toByte(); private const val SYNC1 = 0x44.toByte(); private const val SYNC2 = 0xB5.toByte()

        private val table = LongArray(256) { i ->
            var c = i.toLong()
            repeat(8) { c = if (c and 1L != 0L) (c ushr 1) xor 0xEDB88320L else c ushr 1 }
            c
        }
        fun crc32(b: ByteArray, off: Int, len: Int): Long {
            var c = 0L
            for (k in off until off + len) c = table[((c xor b[k].toLong()) and 0xFF).toInt()] xor (c ushr 8)
            return c and 0xFFFFFFFFL
        }

        /** Builds a valid frame, used by tests and simulators. */
        fun frame(id: Int, week: Int, ms: Long, body: ByteArray): ByteArray {
            val b = ByteBuffer.allocate(HEADER + body.size + 4).order(ByteOrder.LITTLE_ENDIAN)
            b.put(SYNC0).put(SYNC1).put(SYNC2).put(0).putShort(id.toShort()).putShort(body.size.toShort())
            b.put(0).put(0).putShort(week.toShort()).putInt(ms.toInt()).putInt(0).put(0).put(0).putShort(0)
            b.put(body)
            val a = b.array()
            b.putInt(crc32(a, 0, HEADER + body.size).toInt())
            return a
        }
    }
}

/** Unicore BESTPOS solution types mapped to the app's solution types (NovAtel numbering, confirmed for 8 and 16 by a G20 console capture). */
fun unicorePosType(t: Int): SolutionType = when (t) {
    0 -> SolutionType.NONE
    1, 2 -> SolutionType.MANUAL
    16 -> SolutionType.AUTONOMOUS
    17, 18, 68, 69, 70 -> SolutionType.DGPS
    32, 33, 34 -> SolutionType.RTK_FLOAT
    48, 49, 50 -> SolutionType.RTK_FIXED
    else -> if (t > 0) SolutionType.AUTONOMOUS else SolutionType.NONE
}

/** Receiver driver for Unicore binary output. Position epochs come from BESTPOS; DOP and velocity from PSRDOP and BESTVEL. */
class UnicoreDriver(
    override val id: String = "unicore-binary",
    private val initCommands: List<String> = emptyList(),
    /** GPS time minus UTC in seconds (18 since 2017). */
    private val leapSeconds: Int = 18,
    private val clock: () -> Long = System::currentTimeMillis
) : ReceiverDriver {
    private var sink: DriverSink? = null
    private var lastBinaryPos = 0L
    private var lastNote = 0L
    // The port may also carry NMEA (some firmwares mirror it); decode that too, but only use it while no binary BESTPOS is arriving.
    private val nmea = NmeaDriver(id + "-nmea")
    private var wrapped: DriverSink? = null
    private var hdop: Double? = null; private var pdop: Double? = null; private var vdop: Double? = null
    private var speed: Double? = null; private var course: Double? = null
    private val parser = UnicoreFrameParser { mid, week, ms, body -> handle(mid, week, ms, body) }
    val framesOk get() = parser.framesOk
    val crcFailures get() = parser.crcFailures

    override fun onOpen(io: DriverIO) {
        nmea.onOpen(io)
        for (c in initCommands) io.write((c.trimEnd() + "\r\n").toByteArray(Charsets.US_ASCII))
    }

    override fun onData(buf: ByteArray, len: Int, sink: DriverSink) {
        this.sink = sink
        if (wrapped == null) wrapped = object : DriverSink {
            override fun snapshot(s: GnssSnapshot) { if (clock() - lastBinaryPos > 2500) sink.snapshot(s) }
            override fun rawLine(line: String) = sink.rawLine(line)
            override fun baseline(v: BaselineVector) = sink.baseline(v)
        }
        parser.feed(buf, len)
        nmea.onData(buf, len, wrapped!!)
        val now = clock()
        if (now - lastNote > 3000) { lastNote = now; sink.rawLine("# unicore: ${parser.framesOk} binary frames ok, ${parser.crcFailures} failed the checksum") }
    }

    private fun handle(mid: Int, week: Int, ms: Long, body: ByteArray) {
        val s = sink ?: return
        val b = ByteBuffer.wrap(body).order(ByteOrder.LITTLE_ENDIAN)
        when (mid) {
            ID_PSRDOP -> if (body.size >= 24) {
                pdop = b.getFloat(4).toDouble(); hdop = b.getFloat(8).toDouble()
                vdop = pdop?.let { p -> hdop?.let { h -> if (p > h) Math.sqrt(p * p - h * h) else null } }
            }
            ID_BESTVEL -> if (body.size >= 40) {
                speed = b.getDouble(16); course = b.getDouble(24)
            }
            ID_BESTPOS -> if (body.size >= 72) {
                val solStat = b.getInt(0)
                val type = b.getInt(4)
                val lat = b.getDouble(8); val lon = b.getDouble(16); val hgt = b.getDouble(24)
                val und = b.getFloat(32).toDouble()
                val sLat = b.getFloat(40).toDouble(); val sLon = b.getFloat(44).toDouble(); val sHgt = b.getFloat(48).toDouble()
                val stn = String(body, 52, 4, Charsets.US_ASCII).trim { it == '\u0000' || it == ' ' }
                val diffAge = b.getFloat(56).toDouble()
                val used = body[65].toInt() and 0xFF
                lastBinaryPos = clock()
                val sol = if (solStat == 0) unicorePosType(type) else SolutionType.NONE
                val sec = (((ms / 1000.0) - leapSeconds) % 86400.0 + 86400.0) % 86400.0
                s.snapshot(
                    GnssSnapshot(
                        utcSeconds = sec, receivedAtMillis = clock(), latDeg = lat, lonDeg = lon, altMsl = hgt, geoidSep = und,
                        solution = sol, satellitesUsed = used, hdop = hdop, pdop = pdop, vdop = vdop,
                        sigmaLat = sLat, sigmaLon = sLon, sigmaAlt = sHgt, diffAgeSeconds = if (sol.isRtk || sol == SolutionType.DGPS) diffAge else null,
                        referenceStation = stn.ifEmpty { null }, speedMps = speed, courseDeg = course
                    )
                )
            }
        }
    }

    companion object { const val ID_BESTPOS = 42; const val ID_BESTVEL = 99; const val ID_PSRDOP = 174 }
}
