package com.openfield.core.survey

import kotlin.math.*

/** Quadrant bearings: "N 45 30 00 E", "S45°30'W" and so on. */
object Bearings {
    private val rx = Regex("^([NS])\\s*([0-9.°'\"\\s]+?)\\s*([EW])$", RegexOption.IGNORE_CASE)
    /** Azimuth (degrees clockwise from north) for a quadrant bearing, or null when [text] is not one. */
    fun parse(text: String): Double? {
        val m = rx.matchEntire(text.trim()) ?: return null
        val a = Angles.parse(m.groupValues[2]) ?: return null
        if (a < 0 || a > 90) return null
        val ns = m.groupValues[1].uppercase(); val ew = m.groupValues[3].uppercase()
        return when { ns == "N" && ew == "E" -> a; ns == "S" && ew == "E" -> 180 - a; ns == "S" && ew == "W" -> 180 + a; else -> 360 - a }
    }
    fun format(azimuthDeg: Double, decimals: Int = 2): String {
        val az = Angles.normalize360(azimuthDeg)
        val (ns, a, ew) = when { az <= 90 -> Triple("N", az, "E"); az <= 180 -> Triple("S", 180 - az, "E"); az <= 270 -> Triple("S", az - 180, "W"); else -> Triple("N", 360 - az, "W") }
        val d = Angles.format(a, AngleFormat.DMS, decimals).replace(Regex("^0*(?=\\d)"), "")
        return "$ns $d $ew"
    }
}

data class ArcSolution(val radius: Double, val deltaDeg: Double, val length: Double, val chord: Double, val tangent: Double, val external: Double, val middleOrdinate: Double)
enum class ArcParam(val label: String) { RADIUS("Radius"), DELTA("Delta angle"), LENGTH("Arc length"), CHORD("Chord"), TANGENT("Tangent") }

object ArcSolver {
    private fun bisect(lo0: Double, hi0: Double, f: (Double) -> Double): Double {
        var lo = lo0; var hi = hi0; val flo = f(lo)
        repeat(200) { val mid = (lo + hi) / 2; if ((f(mid) > 0) == (flo > 0)) lo = mid else hi = mid }
        return (lo + hi) / 2
    }
    /** Any two of radius, delta (degrees), length, chord and tangent give the whole curve. Returns null for impossible combinations. */
    fun solve(known: Map<ArcParam, Double>): ArcSolution? {
        val k = known.filterValues { it > 0 }
        if (k.size < 2) return null
        val R = k[ArcParam.RADIUS]; val D = k[ArcParam.DELTA]?.let { Math.toRadians(it) }; val L = k[ArcParam.LENGTH]; val C = k[ArcParam.CHORD]; val T = k[ArcParam.TANGENT]
        if (D != null && D >= 2 * PI - 1e-9) return null
        val radius: Double; val delta: Double
        when {
            R != null && D != null -> { radius = R; delta = D }
            R != null && L != null -> { radius = R; delta = L / R }
            R != null && C != null -> { if (C > 2 * R) return null; radius = R; delta = 2 * asin(C / (2 * R)) }
            R != null && T != null -> { radius = R; delta = 2 * atan(T / R) }
            D != null && L != null -> { radius = L / D; delta = D }
            D != null && C != null -> { radius = C / (2 * sin(D / 2)); delta = D }
            D != null && T != null -> { if (D >= PI) return null; radius = T / tan(D / 2); delta = D }
            L != null && C != null -> {
                if (C >= L) return null
                val x = bisect(1e-9, PI - 1e-9) { sin(it) / it - C / L }; delta = 2 * x; radius = L / delta
            }
            L != null && T != null -> {
                if (T / L <= 0.5) return null
                val x = bisect(1e-9, PI / 2 - 1e-9) { tan(it) / (2 * it) - T / L }; delta = 2 * x; radius = L / delta
            }
            C != null && T != null -> { if (C >= 2 * T) return null; delta = 2 * acos(C / (2 * T)); radius = T / tan(delta / 2) }
            else -> return null
        }
        if (delta <= 0 || delta >= 2 * PI) return null
        val half = delta / 2
        return ArcSolution(radius, Math.toDegrees(delta), radius * delta, 2 * radius * sin(half),
            if (delta < PI) radius * tan(half) else Double.POSITIVE_INFINITY, radius * (1 / cos(half) - 1), radius * (1 - cos(half)))
    }
}

data class TriangleSolution(val a: Double, val b: Double, val c: Double, val angleA: Double, val angleB: Double, val angleC: Double) {
    val area get() = 0.5 * b * c * sin(Math.toRadians(angleA))
}

object Triangles {
    /** Sides a, b, c and the angles A, B, C (degrees) opposite them; give any three values including at least one side. Returns every solution (the side-side-angle case can have two). */
    fun solve(a: Double?, b: Double?, c: Double?, angleA: Double?, angleB: Double?, angleC: Double?): List<TriangleSolution> {
        val sides = listOf(a, b, c); val angles = listOf(angleA, angleB, angleC)
        if (sides.count { it != null } + angles.count { it != null } != 3 || sides.all { it == null }) return emptyList()
        if (sides.any { it != null && it <= 0 } || angles.any { it != null && (it <= 0 || it >= 180) }) return emptyList()
        val r = Math::toRadians; val d = Math::toDegrees
        fun make(s: DoubleArray, an: DoubleArray) = TriangleSolution(s[0], s[1], s[2], an[0], an[1], an[2])
        val ns = sides.count { it != null }
        return when (ns) {
            3 -> {
                val (x, y, z) = listOf(a!!, b!!, c!!)
                if (x + y <= z || x + z <= y || y + z <= x) return emptyList()
                val A = d(acos(((y * y + z * z - x * x) / (2 * y * z)).coerceIn(-1.0, 1.0))); val B = d(acos(((x * x + z * z - y * y) / (2 * x * z)).coerceIn(-1.0, 1.0)))
                listOf(make(doubleArrayOf(x, y, z), doubleArrayOf(A, B, 180 - A - B)))
            }
            1 -> { // one side, two angles
                val an = DoubleArray(3) { angles[it] ?: Double.NaN }
                val missing = an.indexOfFirst { it.isNaN() }; an[missing] = 180 - an.filter { !it.isNaN() }.sum()
                if (an[missing] <= 0) return emptyList()
                val si = sides.indexOfFirst { it != null }; val k = sides[si]!! / sin(r(an[si]))
                listOf(make(DoubleArray(3) { k * sin(r(an[it])) }, an))
            }
            else -> { // two sides, one angle
                val ai = angles.indexOfFirst { it != null }; val ang = angles[ai]!!
                val known = sides.indices.filter { sides[it] != null }
                if (ai !in known) { // the angle is between the two known sides: side-angle-side
                    val s1 = sides[known[0]]!!; val s2 = sides[known[1]]!!
                    val third = sqrt(s1 * s1 + s2 * s2 - 2 * s1 * s2 * cos(r(ang)))
                    val s = DoubleArray(3); s[known[0]] = s1; s[known[1]] = s2; s[ai] = third
                    val an = DoubleArray(3); an[ai] = ang
                    an[known[0]] = d(acos(((s2 * s2 + third * third - s1 * s1) / (2 * s2 * third)).coerceIn(-1.0, 1.0)))
                    an[known[1]] = 180 - ang - an[known[0]]
                    listOf(make(s, an))
                } else { // side-side-angle: the angle is opposite one known side
                    val other = known.first { it != ai }
                    val sAng = sides[ai]!!; val sOth = sides[other]!!
                    val sinOther = sOth * sin(r(ang)) / sAng
                    if (sinOther > 1 + 1e-12) return emptyList()
                    val base = d(asin(sinOther.coerceAtMost(1.0)))
                    val out = ArrayList<TriangleSolution>()
                    for (candidate in listOf(base, 180 - base).distinct()) {
                        val third = 180 - ang - candidate
                        if (third <= 1e-9) continue
                        val an = DoubleArray(3); an[ai] = ang; an[other] = candidate
                        val ti = (0..2).first { it != ai && it != other }; an[ti] = third
                        val k = sAng / sin(r(ang))
                        out.add(make(DoubleArray(3) { k * sin(r(an[it])) }, an))
                    }
                    out
                }
            }
        }
    }
}

/** Plane similarity transformation: E' = a E - b N + tE, N' = b E + a N + tN. Scale is hypot(a, b) and rotation atan2(b, a) (clockwise-positive azimuth sense is the caller's choice). */
class Transform2D(val a: Double, val b: Double, val tE: Double, val tN: Double) {
    val scale get() = hypot(a, b)
    /** Rotation in degrees, anticlockwise (mathematical sense). */
    val rotationDeg get() = Math.toDegrees(atan2(b, a))
    fun apply(e: Double, n: Double) = (a * e - b * n + tE) to (b * e + a * n + tN)

    companion object {
        /** Rotation about a pivot with a scale and a shift; rotation is clockwise in degrees, as azimuths are. */
        fun fromParts(dE: Double, dN: Double, rotationCwDeg: Double, scale: Double, pivotE: Double, pivotN: Double): Transform2D {
            val th = -Math.toRadians(rotationCwDeg); val a = scale * cos(th); val b = scale * sin(th)
            // E' = pivotE + (a (E-pivotE) - b (N-pivotN)) + dE
            return Transform2D(a, b, pivotE - a * pivotE + b * pivotN + dE, pivotN - b * pivotE - a * pivotN + dN)
        }

        data class Fit(val transform: Transform2D, val residuals: List<Pair<Double, Double>>, val rms: Double)
        /** Least-squares fit from at least two (from, to) pairs. [fixScale] forces a pure rotation and shift. */
        fun fit(pairs: List<Pair<Pair<Double, Double>, Pair<Double, Double>>>, fixScale: Boolean = false): Fit? {
            if (pairs.size < 2) return null
            val n = pairs.size
            val mx = pairs.sumOf { it.first.first } / n; val my = pairs.sumOf { it.first.second } / n
            val ux = pairs.sumOf { it.second.first } / n; val uy = pairs.sumOf { it.second.second } / n
            var sxx = 0.0; var sa = 0.0; var sb = 0.0
            for ((f, t) in pairs) {
                val x = f.first - mx; val y = f.second - my; val xp = t.first - ux; val yp = t.second - uy
                sxx += x * x + y * y; sa += x * xp + y * yp; sb += x * yp - y * xp
            }
            if (sxx < 1e-12) return null
            var a = sa / sxx; var b = sb / sxx
            if (fixScale) { val h = hypot(a, b); if (h < 1e-15) return null; a /= h; b /= h }
            val tr = Transform2D(a, b, ux - (a * mx - b * my), uy - (b * mx + a * my))
            val res = pairs.map { (f, t) -> val p = tr.apply(f.first, f.second); (t.first - p.first) to (t.second - p.second) }
            return Fit(tr, res, sqrt(res.sumOf { it.first * it.first + it.second * it.second } / n))
        }
    }
}

data class TraverseLeg(val azimuthDeg: Double, val distance: Double)
class TraverseResult(
    /** Computed positions: the start, then the end of each leg. */
    val raw: List<Pair<Double, Double>>,
    /** Compass-rule adjusted positions, equal to [raw] when no closing point was given. */
    val adjusted: List<Pair<Double, Double>>,
    val misclosureE: Double, val misclosureN: Double, val perimeter: Double
) {
    val misclosure get() = hypot(misclosureE, misclosureN)
    /** Relative precision 1:N, or null for a perfect closure. */
    val precisionRatio: Double? get() = if (misclosure < 1e-12) null else perimeter / misclosure
}

object Traverse {
    /** Computes a traverse from a start point; with a closing point the misclosure is spread by the compass (Bowditch) rule in proportion to distance. */
    fun compute(startE: Double, startN: Double, legs: List<TraverseLeg>, closeE: Double? = null, closeN: Double? = null): TraverseResult {
        val raw = ArrayList<Pair<Double, Double>>(); raw.add(startE to startN)
        var e = startE; var n = startN
        for (l in legs) { val p = Cogo.forward(e, n, l.azimuthDeg, l.distance); e = p.first; n = p.second; raw.add(e to n) }
        val total = legs.sumOf { it.distance }
        if (closeE == null || closeN == null || total <= 0) return TraverseResult(raw, raw, 0.0, 0.0, total)
        val mE = e - closeE; val mN = n - closeN
        var run = 0.0
        val adj = ArrayList<Pair<Double, Double>>(); adj.add(raw[0])
        legs.forEachIndexed { i, l -> run += l.distance; adj.add((raw[i + 1].first - mE * run / total) to (raw[i + 1].second - mN * run / total)) }
        return TraverseResult(raw, adj, mE, mN, total)
    }
}

object CogoTools {
    data class Position(val e: Double, val n: Double, val z: Double)

    fun average(points: List<SurveyPoint>): Position? = if (points.isEmpty()) null else Position(points.sumOf { it.e } / points.size, points.sumOf { it.n } / points.size, points.sumOf { it.z } / points.size)

    fun perimeter(points: List<Pair<Double, Double>>, closed: Boolean = true): Double {
        var s = 0.0
        for (i in 0 until points.size - 1) s += hypot(points[i + 1].first - points[i].first, points[i + 1].second - points[i].second)
        if (closed && points.size > 2) s += hypot(points.first().first - points.last().first, points.first().second - points.last().second)
        return s
    }

    /** Centroid of the polygon's area (not of its vertices); null for fewer than three points or zero area. */
    fun areaCentroid(points: List<Pair<Double, Double>>): Pair<Double, Double>? {
        if (points.size < 3) return null
        var a = 0.0; var cx = 0.0; var cy = 0.0
        for (i in points.indices) {
            val (x1, y1) = points[i]; val (x2, y2) = points[(i + 1) % points.size]; val cr = x1 * y2 - x2 * y1
            a += cr; cx += (x1 + x2) * cr; cy += (y1 + y2) * cr
        }
        if (abs(a) < 1e-12) return null
        return (cx / (3 * a)) to (cy / (3 * a))
    }

    /** Centre and radius of the circle through three points; null when they are in a line. */
    fun circleThrough(p1: Pair<Double, Double>, p2: Pair<Double, Double>, p3: Pair<Double, Double>): Triple<Double, Double, Double>? {
        val (ax, ay) = p1; val (bx, by) = p2; val (cx, cy) = p3
        val d = 2 * (ax * (by - cy) + bx * (cy - ay) + cx * (ay - by))
        if (abs(d) < 1e-12) return null
        val ux = ((ax * ax + ay * ay) * (by - cy) + (bx * bx + by * by) * (cy - ay) + (cx * cx + cy * cy) * (ay - by)) / d
        val uy = ((ax * ax + ay * ay) * (cx - bx) + (bx * bx + by * by) * (ax - cx) + (cx * cx + cy * cy) * (bx - ax)) / d
        return Triple(ux, uy, hypot(ax - ux, ay - uy))
    }

    /** Points that split the segment into [parts] equal parts (the interior division points), elevations interpolated. */
    fun divideLine(a: Position, b: Position, parts: Int): List<Position> =
        if (parts < 2) emptyList() else (1 until parts).map { i -> val t = i.toDouble() / parts; Position(a.e + (b.e - a.e) * t, a.n + (b.n - a.n) * t, a.z + (b.z - a.z) * t) }

    /** Points every [interval] along the segment from the start; the end point is included only when it falls exactly on an interval. */
    fun alongLine(a: Position, b: Position, interval: Double): List<Position> {
        val len = hypot(b.e - a.e, b.n - a.n)
        if (interval <= 0 || len <= 0) return emptyList()
        val out = ArrayList<Position>(); var s = interval
        while (s <= len + 1e-9) { val t = s / len; out.add(Position(a.e + (b.e - a.e) * t, a.n + (b.n - a.n) * t, a.z + (b.z - a.z) * t)); s += interval }
        return out
    }
}

/** Expression calculator for the field: + - * / ^ %, parentheses, pi, and sin cos tan asin acos atan atan2 sqrt abs ln log exp pow min max deg rad dms. */
object Calculator {
    fun eval(expression: String, degrees: Boolean = true): Double = Parser(expression, degrees).parse()

    private class Parser(val s: String, val deg: Boolean) {
        var i = 0
        fun parse(): Double {
            val v = expr(); ws()
            if (i < s.length) fail("Unexpected '${s[i]}'")
            if (v.isNaN() || v.isInfinite()) fail("Result is not a finite number")
            return v
        }
        fun fail(m: String): Nothing = throw IllegalArgumentException(m)
        fun ws() { while (i < s.length && s[i].isWhitespace()) i++ }
        fun peek(): Char? { ws(); return s.getOrNull(i) }
        fun expr(): Double {
            var v = term()
            while (true) { when (peek()) { '+' -> { i++; v += term() }; '-' -> { i++; v -= term() }; else -> return v } }
        }
        fun term(): Double {
            var v = unary()
            while (true) {
                when (peek()) {
                    '*' -> { i++; v *= unary() }
                    '/' -> { i++; val d = unary(); if (d == 0.0) fail("Division by zero"); v /= d }
                    '%' -> { i++; val d = unary(); if (d == 0.0) fail("Division by zero"); v %= d }
                    else -> return v
                }
            }
        }
        fun unary(): Double = when (peek()) { '-' -> { i++; -unary() }; '+' -> { i++; unary() }; else -> power() }
        fun power(): Double { val b = atom(); return if (peek() == '^') { i++; b.pow(unary()) } else b }   // right associative, binds tighter than unary minus on the left
        fun atom(): Double {
            val c = peek() ?: fail("Expression ended early")
            if (c == '(') { i++; val v = expr(); if (peek() != ')') fail("Missing )"); i++; return v }
            if (c.isDigit() || c == '.') {
                val st = i
                while (i < s.length && (s[i].isDigit() || s[i] == '.')) i++
                if (i < s.length && (s[i] == 'e' || s[i] == 'E')) {
                    var j = i + 1; if (j < s.length && (s[j] == '+' || s[j] == '-')) j++
                    if (j < s.length && s[j].isDigit()) { while (j < s.length && s[j].isDigit()) j++; i = j }
                }
                return s.substring(st, i).toDoubleOrNull() ?: fail("Bad number '${s.substring(st, i)}'")
            }
            if (c.isLetter()) {
                val st = i; while (i < s.length && (s[i].isLetterOrDigit() || s[i] == '_')) i++
                val name = s.substring(st, i).lowercase()
                if (peek() != '(') return when (name) { "pi" -> PI; "e" -> E; else -> fail("Unknown name '$name'") }
                i++
                val args = ArrayList<Double>()
                if (peek() == ')') i++ else { while (true) { args.add(expr()); when (peek()) { ',' -> i++; ')' -> { i++; break }; else -> fail("Missing ) after $name") } } }
                return call(name, args)
            }
            fail("Unexpected '$c'")
        }
        fun toRad(x: Double) = if (deg) Math.toRadians(x) else x
        fun fromRad(x: Double) = if (deg) Math.toDegrees(x) else x
        fun need(name: String, a: List<Double>, n: Int) { if (a.size != n) fail("$name needs $n value(s)") }
        fun call(name: String, a: List<Double>): Double = when (name) {
            "sin" -> { need(name, a, 1); sin(toRad(a[0])) }
            "cos" -> { need(name, a, 1); cos(toRad(a[0])) }
            "tan" -> { need(name, a, 1); tan(toRad(a[0])) }
            "asin" -> { need(name, a, 1); fromRad(asin(a[0])) }
            "acos" -> { need(name, a, 1); fromRad(acos(a[0])) }
            "atan" -> { need(name, a, 1); fromRad(atan(a[0])) }
            "atan2" -> { need(name, a, 2); fromRad(atan2(a[0], a[1])) }
            "sqrt" -> { need(name, a, 1); if (a[0] < 0) fail("Square root of a negative number"); sqrt(a[0]) }
            "abs" -> { need(name, a, 1); abs(a[0]) }
            "ln" -> { need(name, a, 1); ln(a[0]) }
            "log" -> { need(name, a, 1); log10(a[0]) }
            "exp" -> { need(name, a, 1); exp(a[0]) }
            "pow" -> { need(name, a, 2); a[0].pow(a[1]) }
            "min" -> { if (a.isEmpty()) fail("min needs values"); a.min() }
            "max" -> { if (a.isEmpty()) fail("max needs values"); a.max() }
            "deg" -> { need(name, a, 1); Math.toDegrees(a[0]) }
            "rad" -> { need(name, a, 1); Math.toRadians(a[0]) }
            "dms" -> { if (a.isEmpty() || a.size > 3) fail("dms needs degrees, minutes, seconds"); a[0] + (a.getOrNull(1) ?: 0.0) / 60 + (a.getOrNull(2) ?: 0.0) / 3600 }
            else -> fail("Unknown function '$name'")
        }
    }
}
