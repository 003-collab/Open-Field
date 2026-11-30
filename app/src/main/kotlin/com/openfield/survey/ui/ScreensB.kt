@file:OptIn(ExperimentalLayoutApi::class)

package com.openfield.survey.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openfield.core.config.ColorRole
import com.openfield.core.geo.LatLonH
import com.openfield.core.geo.Localization
import com.openfield.core.geo.ControlPair
import com.openfield.core.geo.CalibrationReport
import com.openfield.core.geo.VerticalAdjustment
import com.openfield.core.survey.Angles
import com.openfield.core.survey.Classification
import com.openfield.core.survey.Cogo
import com.openfield.core.survey.DesignLine
import com.openfield.core.survey.MeasureMethod
import com.openfield.core.survey.MeasureSpec
import com.openfield.core.survey.PointKind
import com.openfield.core.survey.PositionDifference
import com.openfield.core.survey.SurveyPoint
import com.openfield.survey.AppViewModel
import com.openfield.survey.abbr
import com.openfield.survey.fmtDateTime
import com.openfield.survey.fmtNum
import com.openfield.survey.fmtNumOrDash
import com.openfield.survey.parseNum
import kotlin.math.abs

// ------------------------------------------------------------------ review

@Composable
fun ReviewScreen(vm: AppViewModel) {
    @Suppress("UNUSED_VARIABLE") val revTop = vm.pointsRev   // the detail dialog below is outside the frame, so subscribe here too
    val job = vm.job
    var q by remember { mutableStateOf("") }
    var detail by remember { mutableStateOf<String?>(null) }
    ScreenFrame(vm, label("tile.review_job")) {
        if (job == null) { NoJob(vm); return@ScreenFrame }
        val rev = vm.pointsRev
        val list = remember(q, rev) { job.points.asReversed().filter { q.isBlank() || it.name.contains(q, true) || it.code.contains(q, true) } }
        Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            TextInput("Search name or code", q, { q = it })
            InfoText("${job.points.size} point(s), ${job.lines.size} line(s). Newest first.")
            LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(list, key = { it.name }) { p ->
                    Panel(onClick = { detail = p.name }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(p.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                val obsCount = job.recordsOf(p.name).count { !it.deleted }
                                InfoText("${p.code}  ${p.kind.label} / ${p.method.label}" + if (obsCount > 1) "  -  $obsCount observations" else "")
                                p.solution?.let { s -> Text(s.label, color = LocalAppTheme.current.solutionColor(s), style = MaterialTheme.typography.labelMedium) }
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text("N ${vm.fmtDist(p.n)}", fontFamily = FontFamily.Monospace)
                                Text("E ${vm.fmtDist(p.e)}", fontFamily = FontFamily.Monospace)
                                Text("Z ${vm.fmtDist(p.z)}", fontFamily = FontFamily.Monospace)
                            }
                        }
                    }
                }
            }
        }
    }
    detail?.let { n -> vm.job?.find(n)?.let { PointDetailDialog(vm, it) { detail = null } } }
}

@Composable
private fun PointDetailDialog(vm: AppViewModel, p: SurveyPoint, onDismiss: () -> Unit) {
    var code by remember(p.name) { mutableStateOf(p.code) }
    var note by remember(p.name) { mutableStateOf(p.note) }
    var confirmDelete by remember { mutableStateOf(false) }
    val u = " " + vm.unit.abbr()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(p.name) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                KeyValue("Type", "${p.kind.label} / ${p.method.label}")
                KeyValue(label("field.northing"), vm.fmtDist(p.n) + u, mono = true)
                KeyValue(label("field.easting"), vm.fmtDist(p.e) + u, mono = true)
                KeyValue(label("field.elevation"), vm.fmtDist(p.z) + u, mono = true)
                p.latDeg?.let { KeyValue(label("field.lat"), fmtNum(it, 9) + "°", mono = true) }
                p.lonDeg?.let { KeyValue(label("field.lon"), fmtNum(it, 9) + "°", mono = true) }
                p.ellipsoidalHeight?.let { KeyValue(label("field.ellh"), fmtNum(vm.unit.fromMeters(it), 3) + u, mono = true) }
                p.solution?.let { KeyValue("Solution", it.label, LocalAppTheme.current.solutionColor(it)) }
                p.attributes.forEach { (k, v) -> KeyValue(k, v) }
                if (p.epochs > 0) KeyValue("Epochs", p.epochs.toString())
                p.satellites?.let { KeyValue("Satellites (min)", it.toString()) }
                p.hdop?.let { KeyValue("HDOP", fmtNum(it, 1)) }
                p.pdop?.let { KeyValue("PDOP", fmtNum(it, 1)) }
                p.sigmaH?.let { KeyValue("Reported precision H", fmtNum(vm.unit.fromMeters(it), 3) + u) }
                p.sigmaV?.let { KeyValue("Reported precision V", fmtNum(vm.unit.fromMeters(it), 3) + u) }
                p.sdH?.let { KeyValue("Repeatability H (1σ)", fmtNum(vm.unit.fromMeters(it), 3) + u) }
                p.sdV?.let { KeyValue("Repeatability V (1σ)", fmtNum(vm.unit.fromMeters(it), 3) + u) }
                p.antennaHeight?.let { KeyValue("ARP height", fmtNum(vm.unit.fromMeters(it), 3) + u) }
                p.vector?.let { v ->
                    SectionTitle("Vector from base ${v.baseId}")
                    KeyValue("Length", fmtNum(vm.unit.fromMeters(v.length), 3) + u, mono = true)
                    KeyValue("dX", fmtNum(vm.unit.fromMeters(v.dX), 3) + u, mono = true)
                    KeyValue("dY", fmtNum(vm.unit.fromMeters(v.dY), 3) + u, mono = true)
                    KeyValue("dZ", fmtNum(vm.unit.fromMeters(v.dZ), 3) + u, mono = true)
                    v.sigmaXyz()?.let { sg -> KeyValue("σ X/Y/Z", sg.joinToString(" / ") { fmtNum(vm.unit.fromMeters(it), 3) } + u) }
                    KeyValue("Source", if (v.source == "driver") "Reported by receiver" else "Rover position minus RTCM base")
                }
                if (p.timestampMillis > 0) KeyValue("Time", fmtDateTime(p.timestampMillis))
                if (p.deviceId.isNotEmpty()) KeyValue("Receiver", p.deviceId)
                val recs = vm.job?.recordsOf(p.name) ?: emptyList()
                if (recs.size > 1) {
                    SectionTitle("Observations (${recs.size})")
                    recs.forEachIndexed { i, r ->
                        val d = PositionDifference.between(p, r)
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                val kind = when {
                                    r.deleted -> "Overwritten"
                                    r.classification == Classification.CHECK -> "Check"
                                    r.method == MeasureMethod.AVERAGED -> "Average"
                                    else -> "Normal"
                                }
                                Text(kind + (if (r == p) " (position)" else "") + (if (r.timestampMillis > 0) "  " + fmtDateTime(r.timestampMillis) else ""), fontWeight = FontWeight.Medium)
                                if (r != p) InfoText("dN ${vm.fmtDist(d.dn)}  dE ${vm.fmtDist(d.de)}  dZ ${vm.fmtDist(d.dz)}$u")
                            }
                            TextButton(onClick = { vm.deleteObservation(p.name, i) }) { Text("Delete") }
                        }
                    }
                }
                TextInput(label("point.code"), code, { code = it })
                TextInput("Note", note, { note = it })
            }
        },
        confirmButton = { TextButton(onClick = { vm.updatePoint(p.copy(code = code.trim(), note = note)); onDismiss() }) { Text("Save") } },
        dismissButton = {
            Row {
                TextButton(onClick = { confirmDelete = true }) { Text("Delete") }
                TextButton(onClick = onDismiss) { Text("Close") }
            }
        }
    )
    if (confirmDelete) ConfirmDialog("Delete point?", "Delete ${p.name} and all of its observations from this job?", "Delete", { vm.deletePoint(p.name); onDismiss() }, { confirmDelete = false })
}

// ------------------------------------------------------------------ cogo

@Composable
fun CogoScreen(vm: AppViewModel) {
    val job = vm.job
    var tab by remember { mutableIntStateOf(0) }
    ScreenFrame(vm, label("tile.cogo")) {
        if (job == null) { NoJob(vm); return@ScreenFrame }
        @Suppress("UNUSED_VARIABLE") val rev = vm.pointsRev
        ScrollBody {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                listOf("Inverse", "Point by azimuth", "Intersection").forEachIndexed { i, title ->
                    FilterChip(selected = tab == i, onClick = { tab = i }, label = { Text(title) })
                }
            }
            when (tab) {
                0 -> CogoInverse(vm)
                1 -> CogoPointByAz(vm)
                else -> CogoIntersection(vm)
            }
        }
    }
}

@Composable
private fun CogoInverse(vm: AppViewModel) {
    val job = vm.job ?: return
    var a by remember { mutableStateOf("") }
    var b by remember { mutableStateOf("") }
    PointField(vm, "From point", a) { a = it }
    PointField(vm, "To point", b) { b = it }
    val pa = job.find(a.trim()); val pb = job.find(b.trim())
    if (pa != null && pb != null) {
        val i = Cogo.inverse(pa.e, pa.n, pa.z, pb.e, pb.n, pb.z)
        val u = " " + vm.unit.abbr()
        Panel {
            KeyValue("Azimuth", vm.fmtAngle(i.azimuthDeg))
            KeyValue("Back azimuth", vm.fmtAngle(i.azimuthDeg + 180.0))
            KeyValue("Horizontal distance", vm.fmtDist(i.horizontalDistance) + u, mono = true)
            KeyValue("Δ Easting", vm.fmtDist(i.deltaE) + u, mono = true)
            KeyValue("Δ Northing", vm.fmtDist(i.deltaN) + u, mono = true)
            KeyValue("Δ Elevation", vm.fmtDist(i.deltaZ) + u, mono = true)
            KeyValue("Slope distance", vm.fmtDist(i.slopeDistance) + u, mono = true)
            KeyValue("Grade", i.gradePercent?.let { fmtNum(it, 2) + " %" } ?: "-")
        }
    } else if (a.isNotBlank() || b.isNotBlank()) InfoText("Enter two point names that exist in the job.")
}

@Composable
private fun CogoPointByAz(vm: AppViewModel) {
    val job = vm.job ?: return
    var from by remember { mutableStateOf("") }
    var az by remember { mutableStateOf("") }
    var dist by remember { mutableStateOf("") }
    var name by remember(vm.pointsRev) { mutableStateOf(job.freeName()) }
    val p = job.find(from.trim())
    val azv = Angles.parse(az); val d = parseNum(dist)
    PointField(vm, "From point", from) { from = it }
    TextInput("Azimuth (decimal degrees, or deg min sec)", az, { az = it }, keyboard = androidx.compose.ui.text.input.KeyboardType.Text)
    NumField("Horizontal distance", dist, { dist = it }, suffix = vm.unit.abbr())
    TextInput("New point name", name, { name = it })
    if (p != null && azv != null && d != null) {
        val r = Cogo.forward(p.e, p.n, azv, d)
        Panel {
            KeyValue(label("field.northing"), vm.fmtDist(r.second), mono = true)
            KeyValue(label("field.easting"), vm.fmtDist(r.first), mono = true)
            KeyValue(label("field.elevation"), vm.fmtDist(p.z), mono = true)
            ActionBar {
                AppButton("Store point", {
                    val err = vm.keyIn(name.trim().ifEmpty { null }, "COGO", r.first, r.second, p.z, PointKind.KEYED_IN, "From ${p.name}")
                    vm.message = err ?: "Stored"
                })
            }
        }
    }
}

@Composable
private fun CogoIntersection(vm: AppViewModel) {
    val job = vm.job ?: return
    var p1 by remember { mutableStateOf("") }
    var a1 by remember { mutableStateOf("") }
    var p2 by remember { mutableStateOf("") }
    var a2 by remember { mutableStateOf("") }
    var name by remember(vm.pointsRev) { mutableStateOf(job.freeName()) }
    PointField(vm, "Point 1", p1) { p1 = it }
    TextInput("Azimuth from point 1", a1, { a1 = it })
    PointField(vm, "Point 2", p2) { p2 = it }
    TextInput("Azimuth from point 2", a2, { a2 = it })
    TextInput("New point name", name, { name = it })
    val q1 = job.find(p1.trim()); val q2 = job.find(p2.trim()); val z1 = Angles.parse(a1); val z2 = Angles.parse(a2)
    if (q1 != null && q2 != null && z1 != null && z2 != null) {
        val r = Cogo.bearingBearing(q1.e, q1.n, z1, q2.e, q2.n, z2)
        if (r == null) InfoText("The two lines are parallel, so there is no intersection.", color = LocalAppTheme.current.c(ColorRole.BAD))
        else Panel {
            KeyValue(label("field.northing"), vm.fmtDist(r.second), mono = true)
            KeyValue(label("field.easting"), vm.fmtDist(r.first), mono = true)
            ActionBar {
                AppButton("Store point", {
                    val err = vm.keyIn(name.trim().ifEmpty { null }, "COGO", r.first, r.second, (q1.z + q2.z) / 2, PointKind.KEYED_IN, "Intersection ${q1.name}/${q2.name}")
                    vm.message = err ?: "Stored"
                })
            }
        }
    }
}

// ------------------------------------------------------------------ calibration

private data class CalPair(val gnss: String, val control: String, val h: Boolean = true, val v: Boolean = true)

@Composable
fun CalibrationScreen(vm: AppViewModel) {
    val job = vm.job
    ScreenFrame(vm, label("tile.calibration")) {
        if (job == null) { NoJob(vm); return@ScreenFrame }
        @Suppress("UNUSED_VARIABLE") val rev = vm.pointsRev
        val t = LocalAppTheme.current
        val pairs = remember { mutableStateListOf<CalPair>() }
        var gnss by remember { mutableStateOf("") }
        var control by remember { mutableStateOf("") }
        var mode by remember { mutableStateOf(VerticalAdjustment.CONSTANT) }
        var report by remember { mutableStateOf<Pair<Localization, CalibrationReport>?>(null) }
        var error by remember { mutableStateOf<String?>(null) }
        var confirmApply by remember { mutableStateOf(false) }
        val cs = job.coordinateSystem
        val u = " " + vm.unit.abbr()

        ScrollBody {
            Panel {
                SectionTitle("Site calibration")
                InfoText(
                    "Fit the GNSS grid to known local control. First measure each control point with GNSS (Observed control), and key in or import " +
                        "its known local coordinates as a second point. Then pair them here. Two points fit rotation, scale and shift; three or more also give " +
                        "residuals so you can see how well the control agrees."
                )
                if (cs.projection == null) InfoText("This job uses latitude/longitude, which has no grid to calibrate. Choose a projected coordinate system first.", color = t.c(ColorRole.BAD))
                if (cs.localization != null) {
                    val l = cs.localization!!
                    KeyValue("Current calibration", "Scale ${fmtNum(l.scale, 8)}, rotation ${vm.fmtAngle(l.rotationDeg)}")
                    ActionBar { AppButton("Remove calibration", { vm.applyCoordinateSystem(cs.withLocalization(null)); vm.message = "Calibration removed; measured points recomputed" }, primary = false) }
                }
            }
            Panel {
                SectionTitle("Control pairs")
                PointField(vm, "GNSS-measured point", gnss) { gnss = it }
                PointField(vm, "Known local control point", control) { control = it }
                ActionBar {
                    AppButton("Add pair", {
                        val g = job.find(gnss.trim()); val c = job.find(control.trim())
                        when {
                            g == null || c == null -> error = "Both points must exist in the job"
                            g.latDeg == null || g.lonDeg == null || g.ellipsoidalHeight == null -> error = "${g.name} has no GNSS position. Choose a point that was measured with the receiver."
                            g.name == c.name -> error = "Choose two different points"
                            else -> { pairs.add(CalPair(g.name, c.name)); gnss = ""; control = ""; error = null; report = null }
                        }
                    })
                }
                pairs.forEachIndexed { i, pr ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("${pr.gnss} → ${pr.control}", Modifier.weight(1f), fontWeight = FontWeight.SemiBold)
                        Text("H"); Switch(checked = pr.h, onCheckedChange = { pairs[i] = pr.copy(h = it); report = null })
                        Text("V"); Switch(checked = pr.v, onCheckedChange = { pairs[i] = pr.copy(v = it); report = null })
                        IconButton(onClick = { pairs.removeAt(i); report = null }) { Icon(Icons.Default.Delete, "Remove pair") }
                    }
                }
                Dropdown("Vertical adjustment", VerticalAdjustment.entries.toList(), mode, { it.label }, { mode = it; report = null })
                error?.let { InfoText(it, color = t.c(ColorRole.BAD)) }
                ActionBar {
                    AppButton("Compute", {
                        error = null
                        try {
                            val cp = pairs.map { pr ->
                                val g = job.find(pr.gnss) ?: throw IllegalArgumentException("${pr.gnss} is no longer in the job")
                                val c = job.find(pr.control) ?: throw IllegalArgumentException("${pr.control} is no longer in the job")
                                val ll = LatLonH(
                                    g.latDeg ?: throw IllegalArgumentException("${g.name} has no GNSS position"),
                                    g.lonDeg ?: throw IllegalArgumentException("${g.name} has no GNSS position"),
                                    g.ellipsoidalHeight ?: throw IllegalArgumentException("${g.name} has no GNSS height")
                                )
                                val grid = cs.toProjectedMetres(ll)    // grid coordinates with any previous calibration removed
                                ControlPair("${pr.gnss}→${pr.control}", grid.e, grid.n, grid.z, cs.unit.toMeters(c.e), cs.unit.toMeters(c.n), cs.unit.toMeters(c.z), pr.h, pr.v)
                            }
                            report = Localization.fit(cp, mode)
                        } catch (e: IllegalArgumentException) { report = null; error = e.message }
                    }, enabled = pairs.size >= 2 && cs.projection != null)
                }
            }
            report?.let { (loc, r) ->
                Panel(borderColor = t.c(ColorRole.PRIMARY)) {
                    SectionTitle("Result")
                    KeyValue("Scale", fmtNum(r.scale, 8) + "  (" + fmtNum((r.scale - 1) * 1e6, 2) + " ppm)", mono = true)
                    KeyValue("Rotation", vm.fmtAngle(r.rotationDeg))
                    KeyValue("RMS horizontal", fmtNum(vm.unit.fromMeters(r.rmsH), 4) + u, mono = true)
                    KeyValue("RMS vertical", fmtNum(vm.unit.fromMeters(r.rmsV), 4) + u, mono = true)
                    SectionTitle("Residuals (control minus fitted)")
                    r.residuals.forEach { res ->
                        KeyValue(res.name, "E ${fmtNum(vm.unit.fromMeters(res.dE), 3)}  N ${fmtNum(vm.unit.fromMeters(res.dN), 3)}  Z ${fmtNum(vm.unit.fromMeters(res.dZ), 3)}", mono = true)
                    }
                    if (pairs.size == 2) InfoText("With only two points there is no redundancy, so residuals are zero by construction. Add a third point to check the fit.")
                    ActionBar { AppButton("Apply to job", { confirmApply = true }) }
                    if (confirmApply) ConfirmDialog(
                        "Apply calibration?",
                        "Every GNSS-measured point in this job is recomputed with the new calibration. Typed-in and imported points keep their numbers.",
                        "Apply", { vm.applyCoordinateSystem(cs.withLocalization(loc)); vm.message = "Calibration applied"; pairs.clear(); report = null }, { confirmApply = false }
                    )
                }
            }
        }
    }
}
