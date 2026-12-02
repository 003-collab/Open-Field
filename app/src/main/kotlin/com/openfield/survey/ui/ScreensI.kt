@file:OptIn(androidx.compose.foundation.layout.ExperimentalLayoutApi::class)

package com.openfield.survey.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.openfield.core.config.ColorRole
import com.openfield.core.geo.LinearUnit
import com.openfield.core.survey.ArcParam
import com.openfield.core.survey.ArcSolver
import com.openfield.core.survey.Angles
import com.openfield.core.survey.Bearings
import com.openfield.core.survey.Calculator
import com.openfield.core.survey.Cogo
import com.openfield.core.survey.CogoTools
import com.openfield.core.survey.PointKind
import com.openfield.core.survey.SurveyPoint
import com.openfield.core.survey.Transform2D
import com.openfield.core.survey.Traverse
import com.openfield.core.survey.TraverseLeg
import com.openfield.core.survey.Triangles
import com.openfield.survey.AppViewModel
import com.openfield.survey.abbr
import com.openfield.survey.fmtNum
import com.openfield.survey.parseNum

// ------------------------------------------------------------------ cogo

private val cogoTabs = listOf("Inverse", "Point by azimuth", "Intersection", "Key in", "Average", "Area", "Centre", "Subdivide", "Arc", "Triangle", "Traverse", "Transform", "Calculator")

@Composable
fun CogoScreen(vm: AppViewModel) {
    val job = vm.job
    val tab = vm.cogoTab
    ScreenFrame(vm, cogoTabs.getOrElse(tab) { label("tile.cogo") }) {
        if (job == null) { NoJob(vm); return@ScreenFrame }
        @Suppress("UNUSED_VARIABLE") val rev = vm.pointsRev
        ScrollBody {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                cogoTabs.forEachIndexed { i, title -> FilterChip(selected = tab == i, onClick = { vm.cogoTab = i }, label = { Text(title) }) }
            }
            when (tab) {
                0 -> CogoInverse(vm)
                1 -> CogoPointByAz(vm)
                2 -> CogoIntersection(vm)
                3 -> CogoKeyIn(vm)
                4 -> CogoAverage(vm)
                5 -> CogoArea(vm)
                6 -> CogoCentre(vm)
                7 -> CogoSubdivide(vm)
                8 -> CogoArc(vm)
                9 -> CogoTriangle(vm)
                10 -> CogoTraverse(vm)
                11 -> CogoTransform(vm)
                else -> CogoCalculator(vm)
            }
        }
    }
}

/** Point names separated by spaces or commas; returns the points found and the names that were not in the job. */
private fun namedPoints(vm: AppViewModel, text: String): Pair<List<SurveyPoint>, List<String>> {
    val job = vm.job ?: return emptyList<SurveyPoint>() to emptyList()
    val names = text.split(' ', ',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
    val found = ArrayList<SurveyPoint>(); val missing = ArrayList<String>()
    for (n in names) job.find(n)?.let { found.add(it) } ?: missing.add(n)
    return found to missing
}

private fun storeAll(vm: AppViewModel, pts: List<Triple<Double, Double, Double>>, code: String, note: String) {
    var stored = 0; var err: String? = null
    for ((e, n, z) in pts) { val r = vm.keyIn(null, code, e, n, z, PointKind.KEYED_IN, note); if (r == null) stored++ else err = r }
    vm.message = err ?: "Stored $stored point(s)"
}

@Composable
private fun CogoKeyIn(vm: AppViewModel) {
    val job = vm.job ?: return
    var name by remember(vm.pointsRev) { mutableStateOf(job.freeName()) }
    var north by remember { mutableStateOf("") }
    var east by remember { mutableStateOf("") }
    var elev by remember { mutableStateOf("0") }
    var code by remember { mutableStateOf("") }
    TextInput("Point name", name, { name = it })
    NumField(label("field.northing"), north, { north = it }, suffix = vm.unit.abbr())
    NumField(label("field.easting"), east, { east = it }, suffix = vm.unit.abbr())
    NumField(label("field.elevation"), elev, { elev = it }, suffix = vm.unit.abbr())
    TextInput("Code", code, { code = it })
    val n = parseNum(north); val e = parseNum(east); val z = parseNum(elev)
    ActionBar {
        AppButton("Store point", {
            vm.message = vm.keyIn(name.trim().ifEmpty { null }, code.trim(), e!!, n!!, z ?: 0.0, PointKind.KEYED_IN, "Keyed in") ?: "Stored"
        }, enabled = n != null && e != null)
    }
}

@Composable
private fun CogoAverage(vm: AppViewModel) {
    var text by remember { mutableStateOf("") }
    TextInput("Point names, separated by spaces or commas", text, { text = it })
    val (pts, missing) = namedPoints(vm, text)
    if (missing.isNotEmpty()) InfoText("Not in the job: ${missing.joinToString(", ")}", color = LocalAppTheme.current.c(ColorRole.BAD))
    val avg = CogoTools.average(pts)
    if (avg != null && pts.size >= 2) Panel {
        KeyValue("Points averaged", pts.size.toString())
        KeyValue(label("field.northing"), vm.fmtDist(avg.n), mono = true)
        KeyValue(label("field.easting"), vm.fmtDist(avg.e), mono = true)
        KeyValue(label("field.elevation"), vm.fmtDist(avg.z), mono = true)
        val spread = pts.maxOf { Math.hypot(it.e - avg.e, it.n - avg.n) }
        KeyValue("Largest horizontal distance from the mean", vm.fmtDist(spread) + " " + vm.unit.abbr(), mono = true)
        ActionBar { AppButton("Store point", { storeAll(vm, listOf(Triple(avg.e, avg.n, avg.z)), "AVG", "Average of ${pts.joinToString(" ") { it.name }}") }) }
    } else InfoText("Enter at least two point names.")
}

@Composable
private fun CogoArea(vm: AppViewModel) {
    var text by remember { mutableStateOf("") }
    TextInput("Boundary points in order, separated by spaces or commas", text, { text = it })
    val (pts, missing) = namedPoints(vm, text)
    if (missing.isNotEmpty()) InfoText("Not in the job: ${missing.joinToString(", ")}", color = LocalAppTheme.current.c(ColorRole.BAD))
    if (pts.size < 3) { InfoText("Enter at least three points."); return }
    val xy = pts.map { it.e to it.n }
    val area = Cogo.area(xy); val per = CogoTools.perimeter(xy)
    val m2 = area * vm.unit.metersPerUnit * vm.unit.metersPerUnit
    val acres = when (vm.unit) { LinearUnit.US_SURVEY_FOOT, LinearUnit.INTL_FOOT -> area / 43560.0; else -> m2 / 4046.8564224 }
    val u = vm.unit.abbr()
    Panel {
        KeyValue("Area", fmtNum(area, 3) + " $u²", mono = true)
        KeyValue("Area", fmtNum(m2, 3) + " m²", mono = true)
        KeyValue("Hectares", fmtNum(m2 / 10000.0, 4), mono = true)
        KeyValue("Acres", fmtNum(acres, 4), mono = true)
        KeyValue("Perimeter (closed)", vm.fmtDist(per) + " $u", mono = true)
        CogoTools.areaCentroid(xy)?.let { c ->
            KeyValue("Centroid N", vm.fmtDist(c.second), mono = true)
            KeyValue("Centroid E", vm.fmtDist(c.first), mono = true)
            ActionBar { AppButton("Store centroid", { storeAll(vm, listOf(Triple(c.first, c.second, pts.map { it.z }.average())), "CENTROID", "Centroid of ${pts.size} points") }) }
        }
    }
}

@Composable
private fun CogoCentre(vm: AppViewModel) {
    val job = vm.job ?: return
    var a by remember { mutableStateOf("") }; var b by remember { mutableStateOf("") }; var c by remember { mutableStateOf("") }
    InfoText("Centre and radius of the circle through three points on an arc.")
    PointField(vm, "Point 1", a) { a = it }; PointField(vm, "Point 2", b) { b = it }; PointField(vm, "Point 3", c) { c = it }
    val p = listOf(a, b, c).map { job.find(it.trim()) }
    if (p.all { it != null }) {
        val r = CogoTools.circleThrough(p[0]!!.e to p[0]!!.n, p[1]!!.e to p[1]!!.n, p[2]!!.e to p[2]!!.n)
        if (r == null) InfoText("The three points are in a line.", color = LocalAppTheme.current.c(ColorRole.BAD))
        else Panel {
            KeyValue("Radius", vm.fmtDist(r.third) + " " + vm.unit.abbr(), mono = true)
            KeyValue(label("field.northing"), vm.fmtDist(r.second), mono = true)
            KeyValue(label("field.easting"), vm.fmtDist(r.first), mono = true)
            ActionBar { AppButton("Store centre point", { storeAll(vm, listOf(Triple(r.first, r.second, p.map { it!!.z }.average())), "CENTRE", "Arc centre") }) }
        }
    }
}

@Composable
private fun CogoSubdivide(vm: AppViewModel) {
    val job = vm.job ?: return
    var a by remember { mutableStateOf("") }; var b by remember { mutableStateOf("") }
    var byInterval by remember { mutableStateOf(false) }
    var value by remember { mutableStateOf("") }
    PointField(vm, "From point", a) { a = it }; PointField(vm, "To point", b) { b = it }
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FilterChip(selected = !byInterval, onClick = { byInterval = false }, label = { Text("Equal parts") })
        FilterChip(selected = byInterval, onClick = { byInterval = true }, label = { Text("Every distance") })
    }
    if (byInterval) NumField("Distance from the start point, repeated", value, { value = it }, suffix = vm.unit.abbr()) else NumField("Number of equal parts", value, { value = it })
    val pa = job.find(a.trim()); val pb = job.find(b.trim()); val v = parseNum(value)
    if (pa != null && pb != null && v != null && v > 0) {
        val s = CogoTools.Position(pa.e, pa.n, pa.z); val e = CogoTools.Position(pb.e, pb.n, pb.z)
        val out = if (byInterval) CogoTools.alongLine(s, e, v) else CogoTools.divideLine(s, e, v.toInt())
        Panel {
            KeyValue("Line length", vm.fmtDist(Math.hypot(pb.e - pa.e, pb.n - pa.n)) + " " + vm.unit.abbr(), mono = true)
            KeyValue("Points created", out.size.toString())
            ActionBar { AppButton("Store ${out.size} point(s)", { storeAll(vm, out.map { Triple(it.e, it.n, it.z) }, "SUBDIV", "Between ${pa.name} and ${pb.name}") }, enabled = out.isNotEmpty() && out.size <= 500) }
            if (out.size > 500) InfoText("That would create more than 500 points. Use a longer distance.")
        }
    }
}

@Composable
private fun CogoArc(vm: AppViewModel) {
    var r by remember { mutableStateOf("") }; var d by remember { mutableStateOf("") }; var l by remember { mutableStateOf("") }
    var c by remember { mutableStateOf("") }; var t by remember { mutableStateOf("") }
    InfoText("Enter any two values to solve the rest of the curve.")
    NumField("Radius", r, { r = it }, suffix = vm.unit.abbr())
    TextInput("Delta angle", d, { d = it })
    NumField("Arc length", l, { l = it }, suffix = vm.unit.abbr())
    NumField("Chord", c, { c = it }, suffix = vm.unit.abbr())
    NumField("Tangent", t, { t = it }, suffix = vm.unit.abbr())
    val known = buildMap<ArcParam, Double> {
        parseNum(r)?.let { put(ArcParam.RADIUS, it) }; Angles.parse(d)?.let { put(ArcParam.DELTA, it) }
        parseNum(l)?.let { put(ArcParam.LENGTH, it) }; parseNum(c)?.let { put(ArcParam.CHORD, it) }; parseNum(t)?.let { put(ArcParam.TANGENT, it) }
    }
    when {
        known.size < 2 -> {}
        known.size > 2 -> InfoText("Enter exactly two values; clear the others.")
        else -> {
            val s = ArcSolver.solve(known)
            if (s == null) InfoText("Those two values do not describe a curve.", color = LocalAppTheme.current.c(ColorRole.BAD))
            else Panel {
                val u = " " + vm.unit.abbr()
                KeyValue("Radius", vm.fmtDist(s.radius) + u, mono = true)
                KeyValue("Delta angle", vm.fmtAngle(s.deltaDeg))
                KeyValue("Arc length", vm.fmtDist(s.length) + u, mono = true)
                KeyValue("Chord", vm.fmtDist(s.chord) + u, mono = true)
                KeyValue("Tangent", if (s.tangent.isFinite()) vm.fmtDist(s.tangent) + u else "-", mono = true)
                KeyValue("External", vm.fmtDist(s.external) + u, mono = true)
                KeyValue("Middle ordinate", vm.fmtDist(s.middleOrdinate) + u, mono = true)
            }
        }
    }
}

@Composable
private fun CogoTriangle(vm: AppViewModel) {
    val f = remember { List(6) { mutableStateOf("") } }
    InfoText("Enter any three values, at least one a side. Angles are opposite the sides with the same letter.")
    val names = listOf("Side a", "Side b", "Side c", "Angle A", "Angle B", "Angle C")
    for (i in 0 until 3) Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.weight(1f)) { NumField(names[i], f[i].value, { f[i].value = it }) }
        Row(Modifier.weight(1f)) { TextInput(names[i + 3], f[i + 3].value, { f[i + 3].value = it }) }
    }
    val sides = (0..2).map { parseNum(f[it].value) }; val angles = (3..5).map { Angles.parse(f[it].value) }
    val given = sides.count { it != null } + angles.count { it != null }
    if (given == 3) {
        val sol = Triangles.solve(sides[0], sides[1], sides[2], angles[0], angles[1], angles[2])
        if (sol.isEmpty()) InfoText("No triangle fits those values.", color = LocalAppTheme.current.c(ColorRole.BAD))
        sol.forEachIndexed { i, s ->
            Panel {
                if (sol.size > 1) SectionTitle("Solution ${i + 1}")
                val u = " " + vm.unit.abbr()
                KeyValue("Side a", vm.fmtDist(s.a) + u, mono = true); KeyValue("Side b", vm.fmtDist(s.b) + u, mono = true); KeyValue("Side c", vm.fmtDist(s.c) + u, mono = true)
                KeyValue("Angle A", vm.fmtAngle(s.angleA)); KeyValue("Angle B", vm.fmtAngle(s.angleB)); KeyValue("Angle C", vm.fmtAngle(s.angleC))
                KeyValue("Area", fmtNum(s.area, 3) + " ${vm.unit.abbr()}²", mono = true)
            }
        }
    } else if (given > 3) InfoText("Enter exactly three values; clear the others.")
}

@Composable
private fun CogoTraverse(vm: AppViewModel) {
    val job = vm.job ?: return
    var start by remember { mutableStateOf("") }; var close by remember { mutableStateOf("") }
    var legsText by remember { mutableStateOf("") }
    PointField(vm, "Start point", start) { start = it }
    PointField(vm, "Closing point (blank for an open traverse)", close) { close = it }
    TextInput("Legs, one per line: azimuth or bearing, then distance (e.g. N 45 30 E 120.55)", legsText, { legsText = it }, singleLine = false)
    val ps = job.find(start.trim()); val pc = job.find(close.trim())
    val bad = ArrayList<String>(); val legs = ArrayList<TraverseLeg>()
    legsText.lines().map { it.trim() }.filter { it.isNotEmpty() }.forEachIndexed { i, line ->
        val dist = line.substringAfterLast(' ').let { parseNum(it) }
        val angle = line.substringBeforeLast(' ', "").let { Angles.parse(it) }
        if (dist == null || dist <= 0 || angle == null) bad.add("line ${i + 1}") else legs.add(TraverseLeg(angle, dist))
    }
    if (bad.isNotEmpty()) InfoText("Could not read: ${bad.joinToString(", ")}", color = LocalAppTheme.current.c(ColorRole.BAD))
    if (ps == null || legs.isEmpty()) return
    val res = Traverse.compute(ps.e, ps.n, legs, pc?.e, pc?.n)
    val u = " " + vm.unit.abbr()
    Panel {
        KeyValue("Legs", legs.size.toString()); KeyValue("Perimeter", vm.fmtDist(res.perimeter) + u, mono = true)
        if (pc != null) {
            KeyValue("Misclosure N", vm.fmtDist(res.misclosureN) + u, mono = true); KeyValue("Misclosure E", vm.fmtDist(res.misclosureE) + u, mono = true)
            KeyValue("Linear misclosure", vm.fmtDist(res.misclosure) + u, mono = true)
            KeyValue("Precision", res.precisionRatio?.let { "1 : ${Math.round(it)}" } ?: "Perfect")
            KeyValue("Direction of misclosure", vm.fmtAngle(Cogo.inverse(0.0, 0.0, 0.0, res.misclosureE, res.misclosureN, 0.0).azimuthDeg))
        } else InfoText("Give a closing point to see the misclosure and adjust by the compass rule.")
        val list = if (pc != null) res.adjusted else res.raw
        list.drop(1).forEachIndexed { i, p -> KeyValue("Leg ${i + 1} end  N / E", vm.fmtDist(p.second) + "  " + vm.fmtDist(p.first), mono = true) }
        ActionBar {
            AppButton(if (pc != null) "Store adjusted points" else "Store points", {
                val pts = list.drop(1).let { if (pc != null) it.dropLast(1) else it }.map { Triple(it.first, it.second, ps.z) }
                storeAll(vm, pts, "TRAV", "Traverse from ${ps.name}")
            })
        }
        if (pc != null) InfoText("The last leg lands on the closing point, so only the points between are stored.")
    }
}

@Composable
private fun CogoTransform(vm: AppViewModel) {
    val job = vm.job ?: return
    var pairsText by remember { mutableStateOf("") }
    var which by remember { mutableStateOf("") }
    var fixScale by remember { mutableStateOf(false) }
    var dz by remember { mutableStateOf("0") }
    InfoText("Control pairs: one per line, 'from to'. The point named first is moved onto the one named second. Two or more pairs fit a rotation, scale and shift by least squares.")
    TextInput("Control pairs", pairsText, { pairsText = it }, singleLine = false)
    TextInput("Points to transform (names, or leave blank for none)", which, { which = it })
    SwitchRow("Keep scale at 1 (rotate and shift only)", fixScale) { fixScale = it }
    NumField("Elevation shift", dz, { dz = it }, suffix = vm.unit.abbr())
    val bad = ArrayList<String>()
    val pairs = pairsText.lines().map { it.trim() }.filter { it.isNotEmpty() }.mapNotNull { line ->
        val t = line.split(' ', ',', '\t').filter { it.isNotEmpty() }
        val a = t.getOrNull(0)?.let { job.find(it) }; val b = t.getOrNull(1)?.let { job.find(it) }
        if (t.size != 2 || a == null || b == null) { bad.add(line); null } else (a.e to a.n) to (b.e to b.n)
    }
    if (bad.isNotEmpty()) InfoText("Could not use: ${bad.joinToString("; ")}", color = LocalAppTheme.current.c(ColorRole.BAD))
    val fit = Transform2D.fit(pairs, fixScale)
    if (fit == null) { InfoText("Needs two control pairs that are not at the same place."); return }
    val u = " " + vm.unit.abbr()
    Panel {
        KeyValue("Scale", fmtNum(fit.transform.scale, 8), mono = true)
        KeyValue("Rotation (clockwise)", vm.fmtAngle(-fit.transform.rotationDeg))
        KeyValue("Shift at origin  N / E", vm.fmtDist(fit.transform.tN) + "  " + vm.fmtDist(fit.transform.tE), mono = true)
        KeyValue("RMS of residuals", vm.fmtDist(fit.rms) + u, mono = true)
        fit.residuals.forEachIndexed { i, r -> KeyValue("Pair ${i + 1} residual  N / E", fmtNum(r.second, 4) + "  " + fmtNum(r.first, 4), mono = true) }
        val (pts, missing) = namedPoints(vm, which)
        if (missing.isNotEmpty()) InfoText("Not in the job: ${missing.joinToString(", ")}", color = LocalAppTheme.current.c(ColorRole.BAD))
        ActionBar {
            AppButton("Create ${pts.size} transformed point(s)", {
                val z = parseNum(dz) ?: 0.0
                storeAll(vm, pts.map { p -> fit.transform.apply(p.e, p.n).let { Triple(it.first, it.second, p.z + z) } }, "XFORM", "Transformed copy")
            }, enabled = pts.isNotEmpty())
        }
        InfoText("New points are created; the originals are not changed.")
    }
}

@Composable
private fun CogoCalculator(vm: AppViewModel) {
    var expr by remember { mutableStateOf("") }
    var degrees by remember { mutableStateOf(true) }
    val history = remember { mutableStateListOf<String>() }
    TextInput("Expression, e.g. sqrt(30^2 + 40^2) or sin(dms(30, 15, 0))", expr, { expr = it })
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (degrees) "Angles in degrees" else "Angles in radians", Modifier.weight(1f))
        Switch(checked = degrees, onCheckedChange = { degrees = it })
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        listOf("sin(", "cos(", "tan(", "asin(", "acos(", "atan(", "atan2(", "sqrt(", "dms(", "pi", "^", "(", ")").forEach { t ->
            FilterChip(selected = false, onClick = { expr += t }, label = { Text(t) })
        }
    }
    val result = if (expr.isBlank()) null else runCatching { Calculator.eval(expr, degrees) }
    result?.onSuccess { v ->
        Panel {
            KeyValue("Result", fmtNum(v, 8), mono = true)
            KeyValue("As an azimuth", vm.fmtAngle(v))
            KeyValue("As a bearing", Bearings.format(v))
            ActionBar {
                AppButton("Keep result", { history.add(0, "$expr = ${fmtNum(v, 8)}"); expr = fmtNum(v, 8) }, primary = false)
                AppButton("Clear", { expr = "" }, primary = false)
            }
        }
    }
    result?.onFailure { InfoText(it.message ?: "Cannot calculate that", color = LocalAppTheme.current.c(ColorRole.BAD)) }
    history.take(10).forEach { InfoText(it) }
}
