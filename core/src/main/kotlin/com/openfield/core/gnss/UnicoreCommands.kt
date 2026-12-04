package com.openfield.core.gnss

import java.util.Locale

/**
 * Unicore receiver commands for base station setup, taken from the UM4B0 user manual (section 5, "Configuration Commands" and
 * 5.1 "RTK Reference Station Configuration"). Commands are plain ASCII lines ending in CR LF.
 */
object UnicoreCommands {
    val PORTS = listOf("com1", "com2", "com3")

    fun validPort(p: String) = p.trim().lowercase() in PORTS

    /** RTCM 3.2 output set from the manual: 1033 and 1006 every 10 s, MSM4 observations (GPS 1074, GLONASS 1084, Galileo 1094, BDS 1124) every second. */
    fun rtcmOutputs(port: String): List<String> {
        val p = port.trim().lowercase()
        require(validPort(p)) { "Port must be com1, com2 or com3" }
        return listOf("rtcm1033 $p 10", "rtcm1006 $p 10", "rtcm1074 $p 1", "rtcm1084 $p 1", "rtcm1094 $p 1", "rtcm1124 $p 1")
    }

    /** Base on a known point. [arpHeight] is the ellipsoidal height of the antenna reference point, which is the position the base then transmits. */
    fun startBaseKnown(latDeg: Double, lonDeg: Double, arpHeight: Double, port: String, save: Boolean = true): List<String> {
        require(latDeg in -90.0..90.0 && lonDeg in -180.0..180.0) { "Latitude or longitude out of range" }
        val head = String.format(Locale.ROOT, "mode base %.11f %.11f %.4f", latDeg, lonDeg, arpHeight)
        return listOf(head) + rtcmOutputs(port) + (if (save) listOf("saveconfig") else emptyList())
    }

    /** Base that averages its own position first: [seconds] of averaging, or earlier once horizontal and vertical accuracy (m) are reached. */
    fun startBaseAverage(seconds: Int, horizontalAccuracy: Double, verticalAccuracy: Double, port: String, save: Boolean = true): List<String> {
        require(seconds in 1..86400) { "Averaging time must be between 1 and 86400 seconds" }
        val head = String.format(Locale.ROOT, "mode base time %d %.1f %.1f", seconds, horizontalAccuracy, verticalAccuracy)
        return listOf(head) + rtcmOutputs(port) + (if (save) listOf("saveconfig") else emptyList())
    }

    fun stopBase(save: Boolean = true): List<String> = listOf("mode rover") + (if (save) listOf("saveconfig") else emptyList())

    /** Reply lines look like "$command,<echo>,response: OK*xx". Returns true for an OK reply, false for an error reply, null for anything else. */
    fun replyOk(line: String): Boolean? {
        if (!line.startsWith("\$command", ignoreCase = true)) return null
        val resp = line.substringAfter("response:", "").trim().substringBefore('*').trim()
        return if (resp.isEmpty()) null else resp.equals("OK", ignoreCase = true)
    }
}
