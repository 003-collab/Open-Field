package com.openfield.core.survey

import kotlin.math.*

/**
 * Horizontal design geometry made of straight and circular-arc segments chained end to end: a line, a polyline, an arc
 * or any mix. Stationing runs from [startStation]; offsets are positive to the right when looking along the direction of increasing station.
 * Azimuths are degrees clockwise from north, coordinates are (E, N).
 */
sealed class Segment {
    abstract val length: Double
    abstract val startE: Double
    abstract val startN: Double
    abstract val endE: Double
    abstract val endN: Double
    /** Azimuth of the direction of travel at distance [s] from the segment start, in degrees. */
    abstract fun azimuthAt(s: Double): Double
    /** Coordinates at distance [s] along the segment and [offset] to the right (s may lie outside 0..length for lines). */
    abstract fun pointAt(s: Double, offset: Double): Pair<Double, Double>
    /** Closest approach to (e, n): distance along the segment (unclamped for lines), signed right offset, and distance to the segment itself. */
    abstract fun project(e: Double, n: Double): Projection
    data class Projection(val along: Double, val offset: Double, val distance: Double)
}

class LineSegment(override val startE: Double, override val startN: Double, override val endE: Double, override val endN: Double) : Segment() {
    override val length = hypot(endE - startE, endN - startN)
    private val ux = if (length > 0) (endE - startE) / length else 0.0
    private val uy = if (length > 0) (endN - startN) / length else 1.0
    override fun azimuthAt(s: Double) = Angles.normalize360(Math.toDegrees(atan2(ux, uy)))
    override fun pointAt(s: Double, offset: Double) = (startE + s * ux + offset * uy) to (startN + s * uy - offset * ux)
    override fun project(e: Double, n: Double): Segment.Projection {
        val dx = e - startE; val dy = n - startN
        val along = dx * ux + dy * uy
        val off = dx * uy - dy * ux
        val dist = if (along < 0) hypot(dx, dy) else if (along > length) hypot(e - endE, n - endN) else abs(off)
        return Segment.Projection(along, off, dist)
    }
}

/** Circular arc from a start point around a centre, through [sweepRad] radians (positive = clockwise / turning right, negative = anticlockwise). */
class ArcSegment(override val startE: Double, override val startN: Double, val centerE: Double, val centerN: Double, val sweepRad: Double) : Segment() {
    val radius = hypot(startE - centerE, startN - centerN)
    private val cw = sweepRad >= 0
    private val a0 = atan2(startE - centerE, startN - centerN)    // azimuth (rad) from centre to start
    override val length = abs(sweepRad) * radius
    override val endE: Double get() = centerE + radius * sin(a0 + sweepRad)
    override val endN: Double get() = centerN + radius * cos(a0 + sweepRad)
    private fun azRad(s: Double) = if (cw) a0 + s / radius else a0 - s / radius
    override fun azimuthAt(s: Double) = Angles.normalize360(Math.toDegrees(azRad(s) + if (cw) PI / 2 else -PI / 2))
    override fun pointAt(s: Double, offset: Double): Pair<Double, Double> {
        val r = if (cw) radius - offset else radius + offset   // right of a clockwise arc is toward the centre
        val a = azRad(s)
        return (centerE + r * sin(a)) to (centerN + r * cos(a))
    }
    override fun project(e: Double, n: Double): Segment.Projection {
        val dx = e - centerE; val dy = n - centerN
        val r = hypot(dx, dy)
        val ap = atan2(dx, dy)
        var swept = (if (cw) ap - a0 else a0 - ap) % (2 * PI); if (swept < 0) swept += 2 * PI
        val total = abs(sweepRad)
        val off = if (cw) radius - r else r - radius
        if (swept <= total) return Segment.Projection(swept * radius, off, abs(r - radius))
        // outside the arc's angular range: nearer end wins
        val beyond = swept - total; val before = 2 * PI - swept
        return if (before < beyond) Segment.Projection(-before * radius, off, hypot(e - startE, n - startN))
        else Segment.Projection(total * radius + beyond * radius, off, hypot(e - endE, n - endN))
    }

    companion object {
        /** Arc from (e1,n1) to (e2,n2) with the given radius. [clockwise] picks the turning direction, [large] the arc longer than a half circle. */
        fun fromEndpoints(e1: Double, n1: Double, e2: Double, n2: Double, radius: Double, clockwise: Boolean, large: Boolean = false): ArcSegment? {
            val chord = hypot(e2 - e1, n2 - n1)
            if (chord < 1e-9 || radius < chord / 2 - 1e-9) return null
            val h = sqrt(max(0.0, radius * radius - chord * chord / 4))
            // centre lies on the perpendicular bisector; for a clockwise minor arc the centre is to the right of the chord
            val mx = (e1 + e2) / 2; val my = (n1 + n2) / 2
            val ux = (e2 - e1) / chord; val uy = (n2 - n1) / chord
            val rightE = uy; val rightN = -ux
            val side = if (clockwise != large) 1.0 else -1.0
            val ce = mx + side * h * rightE; val cn = my + side * h * rightN
            val half = asin((chord / 2 / radius).coerceAtMost(1.0))
            val sweep = (if (large) 2 * PI - 2 * half else 2 * half)
            return ArcSegment(e1, n1, ce, cn, if (clockwise) sweep else -sweep)
        }
    }
}

data class AlignmentLocation(val station: Double, val offset: Double, val designZ: Double?, val cutFill: Double?, val distanceFromAlignment: Double, val beyondEnds: Boolean)

class Alignment(
    val name: String,
    val segments: List<Segment>,
    val startStation: Double = 0.0,
    /** Design elevation at the start and end, interpolated by distance along; null for plan-only geometry. */
    val z1: Double? = null, val z2: Double? = null
) {
    init { require(segments.isNotEmpty()) { "Alignment needs at least one segment" } }
    val length: Double = segments.sumOf { it.length }
    val endStation get() = startStation + length

    fun designZAt(s: Double): Double? = if (z1 != null && z2 != null && length > 0) z1 + (z2 - z1) * (s / length).coerceIn(0.0, 1.0) else z1

    fun locate(e: Double, n: Double, z: Double?): AlignmentLocation {
        var best: Segment.Projection? = null; var bestStart = 0.0; var bestIndex = 0
        var acc = 0.0
        segments.forEachIndexed { i, seg ->
            val p = seg.project(e, n)
            if (best == null || p.distance < best!!.distance - 1e-12) { best = p; bestStart = acc; bestIndex = i }
            acc += seg.length
        }
        val p = best!!; val seg = segments[bestIndex]
        val clamped = p.along.coerceIn(0.0, seg.length)
        var along = bestStart + clamped
        // straight end segments extend past the alignment so "before the start / past the end" still has a station
        if (seg is LineSegment && ((bestIndex == 0 && p.along < 0) || (bestIndex == segments.lastIndex && p.along > seg.length))) along = bestStart + p.along
        val beyond = along < -1e-9 || along > length + 1e-9
        val dz = designZAt(along)
        return AlignmentLocation(startStation + along, p.offset, dz, if (dz != null && z != null) z - dz else null, p.distance, beyond)
    }

    private fun segmentAt(s: Double): Pair<Segment, Double> {
        var acc = 0.0
        for ((i, seg) in segments.withIndex()) {
            if (s <= acc + seg.length || i == segments.lastIndex) return seg to (s - acc)
            acc += seg.length
        }
        error("unreachable")
    }
    /** Coordinates at [station] and [offset] (right positive). */
    fun pointAt(station: Double, offset: Double): Pair<Double, Double> { val (seg, s) = segmentAt(station - startStation); return seg.pointAt(s, offset) }
    fun azimuthAt(station: Double): Double { val (seg, s) = segmentAt(station - startStation); return seg.azimuthAt(s) }
    /** Point at [station] reached along a line that is [skewDeg] clockwise from the perpendicular (positive skew leans toward increasing station on the right side). */
    fun pointAtSkew(station: Double, distance: Double, skewDeg: Double): Pair<Double, Double> {
        val (e0, n0) = pointAt(station, 0.0)
        val az = Math.toRadians(azimuthAt(station) + 90.0 - skewDeg)
        return (e0 + distance * sin(az)) to (n0 + distance * cos(az))
    }
    /** Stations at a regular [interval], always including the start and the end. */
    fun stationsAt(interval: Double): List<Double> {
        require(interval > 0)
        val out = ArrayList<Double>(); var s = startStation
        while (s < endStation - 1e-9) { out.add(s); s += interval }
        out.add(endStation); return out
    }

    companion object {
        fun line(name: String, e1: Double, n1: Double, z1: Double?, e2: Double, n2: Double, z2: Double?, startStation: Double = 0.0) =
            Alignment(name, listOf(LineSegment(e1, n1, e2, n2)), startStation, z1, z2)
        fun polyline(name: String, vertices: List<Pair<Double, Double>>, startStation: Double = 0.0): Alignment {
            require(vertices.size >= 2) { "A polyline needs at least two vertices" }
            return Alignment(name, vertices.zipWithNext { a, b -> LineSegment(a.first, a.second, b.first, b.second) }, startStation)
        }
        fun fromLine(l: DesignLine) = line(l.name, l.e1, l.n1, l.z1, l.e2, l.n2, l.z2, l.startStation)
    }
}

/** Design elevation on a slope that starts at a hinge line. [slope] is rise over run, positive when the ground rises away from the hinge. */
object SlopeStake {
    fun designZ(hingeZ: Double, slope: Double, distanceFromHinge: Double) = hingeZ + slope * abs(distanceFromHinge)
    /**
     * Where the current ground elevation meets the slope: the horizontal distance from the hinge, and how far to move (positive = further from the hinge).
     * Null when the slope is flat.
     */
    fun catchPoint(hingeZ: Double, slope: Double, currentOffset: Double, currentZ: Double): Pair<Double, Double>? {
        if (abs(slope) < 1e-12) return null
        val d = (currentZ - hingeZ) / slope
        if (d < 0) return null
        return d to (d - abs(currentOffset))
    }
}

/** One staked position and how it compares with the design it was staked to. Distances in the job unit. */
data class StakeRecord(
    val designName: String, val designE: Double, val designN: Double, val designZ: Double?,
    val stakedName: String, val stakedE: Double, val stakedN: Double, val stakedZ: Double,
    val station: Double? = null, val offset: Double? = null,
    val timeMillis: Long = 0
) {
    val deltaE get() = stakedE - designE
    val deltaN get() = stakedN - designN
    val deltaZ: Double? get() = designZ?.let { stakedZ - it }
    val horizontalError get() = hypot(deltaE, deltaN)
}

object StakeoutReport {
    fun csv(records: List<StakeRecord>, tolerance: Double? = null): String {
        val sb = StringBuilder("Design,Design N,Design E,Design Z,Staked,Staked N,Staked E,Staked Z,dN,dE,dZ,Horizontal error,Station,Offset,In tolerance,Time UTC\n")
        fun f(v: Double?) = v?.let { String.format(java.util.Locale.ROOT, "%.4f", it) } ?: ""
        fun q(s: String) = if (s.any { it == ',' || it == '"' }) "\"" + s.replace("\"", "\"\"") + "\"" else s
        for (r in records) {
            sb.append(q(r.designName)).append(',').append(f(r.designN)).append(',').append(f(r.designE)).append(',').append(f(r.designZ)).append(',')
                .append(q(r.stakedName)).append(',').append(f(r.stakedN)).append(',').append(f(r.stakedE)).append(',').append(f(r.stakedZ)).append(',')
                .append(f(r.deltaN)).append(',').append(f(r.deltaE)).append(',').append(f(r.deltaZ)).append(',').append(f(r.horizontalError)).append(',')
                .append(f(r.station)).append(',').append(f(r.offset)).append(',')
                .append(tolerance?.let { if (r.horizontalError <= it) "Yes" else "No" } ?: "").append(',')
                .append(if (r.timeMillis > 0) java.time.format.DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss").withZone(java.time.ZoneOffset.UTC).format(java.time.Instant.ofEpochMilli(r.timeMillis)) else "").append('\n')
        }
        return sb.toString()
    }
}
