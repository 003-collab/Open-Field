package com.openfield.survey.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Checkbox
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
import com.openfield.core.survey.Alignment as DesignAlignment
import com.openfield.core.survey.Angles
import com.openfield.core.survey.ArcSegment
import com.openfield.core.survey.Cogo
import com.openfield.core.survey.DesignLine
import com.openfield.core.survey.SlopeStake
import com.openfield.core.survey.SurveyPoint
import com.openfield.survey.AppViewModel
import com.openfield.survey.abbr
import com.openfield.survey.fmtNum
import com.openfield.survey.parseNum
import kotlin.math.abs

// ------------------------------------------------------------------ stake out: points

@Composable
fun StakePointsScreen(vm: AppViewModel) {
    val job = vm.job
    var target by remember { mutableStateOf(vm.takeStakePresetPoint()) }
    var queue by remember { mutableStateOf<List<SurveyPoint>>(emptyList()) }
    val selected = remember { mutableStateListOf<String>() }
    var relative by remember { mutableStateOf(false) }
    BackHandler(enabled = target != null) { target = null }
    var useZ by remember(target?.name) { mutableStateOf((target?.z ?: 0.0) != 0.0) }
    val runTarget = target
    val runPts = if (queue.isNotEmpty()) queue else if (runTarget != null) vm.stakeablePoints() else emptyList()
    val runIdx = runPts.indexOfFirst { it.name == runTarget?.name }
    val runMeasuring = vm.progress != null
    val runKeys = if (runTarget == null) null else if (runMeasuring) listOf(
        SoftKey("Cancel", { vm.cancelMeasure() }), SoftKey("Store now", { vm.finishMeasureEarly() }, primary = true)
    ) else listOf(
        SoftKey("Esc", { target = null }),
        SoftKey("Previous", { if (runIdx > 0) target = runPts[runIdx - 1] }, enabled = runIdx > 0),
        SoftKey("Next", { if (runIdx in 0 until runPts.size - 1) target = runPts[runIdx + 1] }, enabled = runIdx in 0 until runPts.size - 1),
        SoftKey("Store", {
            vm.storeAsStaked(AppViewModel.StakeTarget(runTarget.name, runTarget.e, runTarget.n, if (useZ) runTarget.z else null))
        }, enabled = vm.live != null && vm.antennaError == null, primary = true)
    )
    ScreenFrame(vm, label("tile.stake_points"), onBack = { if (target != null) target = null else vm.back() }, actions = { if (target != null) MapModeButtons(vm) }, softKeys = runKeys) {
        if (job == null) { NoJob(vm); return@ScreenFrame }
        @Suppress("UNUSED_VARIABLE") val rev = vm.pointsRev
        val tgt = target
        if (tgt == null) {
            var q by remember { mutableStateOf("") }
            val all = vm.stakeablePoints()
            val list = remember(q, vm.pointsRev, vm.designFiles, all.size) { all.filter { q.isBlank() || it.name.contains(q, true) || it.code.contains(q, true) } }
            Column(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextInput("Search points to stake", q, { q = it })
                if (all.isEmpty()) InfoText("This job has no points. Import design points in Import / Export, link a DXF or LandXML file in Layers, or key them in with Cogo.")
                else InfoText("Tap a point to stake it, or tick several and stake them as a list.")
                LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    items(list, key = { it.name }) { p ->
                        Panel(onClick = { queue = emptyList(); target = p }) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = p.name in selected, onCheckedChange = { if (it) selected.add(p.name) else selected.remove(p.name) })
                                Column(Modifier.weight(1f)) {
                                    Text(p.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                    InfoText("${p.code}  ${p.kind.label}")
                                }
                                Column(horizontalAlignment = Alignment.End) {
                                    Text("N ${vm.fmtDist(p.n)}", fontFamily = FontFamily.Monospace)
                                    Text("E ${vm.fmtDist(p.e)}", fontFamily = FontFamily.Monospace)
                                }
                            }
                        }
                    }
                }
                ActionBar {
                    AppButton("Azimuth / distance…", { relative = true }, primary = false, enabled = all.isNotEmpty())
                    AppButton("Stake list (${selected.size})", {
                        val chosen = all.filter { it.name in selected }
                        if (chosen.isNotEmpty()) { queue = chosen; target = chosen.first() }
                    }, enabled = selected.isNotEmpty())
                }
            }
        } else {
            StakeRun(vm, tgt, queue, useZ, { useZ = it }) { target = it }
        }
    }
    if (relative && job != null) RelativePointDialog(vm, { relative = false }) { p -> relative = false; queue = emptyList(); target = p }
}

@Composable
private fun RelativePointDialog(vm: AppViewModel, onDismiss: () -> Unit, onTarget: (SurveyPoint) -> Unit) {
    val job = vm.job ?: return
    var from by remember { mutableStateOf("") }
    var az by remember { mutableStateOf("") }
    var dist by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Stake a point by azimuth and distance") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PointField(vm, "From point", from) { from = it }
                TextInput("Azimuth (e.g. 45.3015 or 45°30'15\")", az, { az = it })
                NumField("Horizontal distance", dist, { dist = it }, suffix = vm.unit.abbr())
                InfoText("The new position is staked but not stored as a design point. Elevation is taken from the From point.")
                error?.let { InfoText(it, color = LocalAppTheme.current.c(ColorRole.BAD)) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val b = job.find(from.trim()); val a = Angles.parse(az); val d = parseNum(dist)
                when {
                    b == null -> error = "The From point must exist in the job"
                    a == null -> error = "Enter an azimuth"
                    d == null || d < 0 -> error = "Enter a distance"
                    else -> { val (e, n) = Cogo.forward(b.e, b.n, a, d); onTarget(SurveyPoint(name = "${b.name}@${fmtNum(a, 4)}/${fmtNum(d, 3)}", e = e, n = n, z = b.z)) }
                }
            }) { Text("Stake") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun StakeRun(vm: AppViewModel, target: SurveyPoint, queue: List<SurveyPoint>, useZ: Boolean, onUseZ: (Boolean) -> Unit, onTarget: (SurveyPoint) -> Unit) {
    val job = vm.job ?: return
    val t = LocalAppTheme.current
    val pts = if (queue.isNotEmpty()) queue else vm.stakeablePoints()
    val idx = pts.indexOfFirst { it.name == target.name }
    TwoPane(vm,
        left = {
            Panel {
                Text(target.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (target.code.isNotEmpty()) InfoText(target.code)
                if (queue.isNotEmpty() && idx >= 0) InfoText("Stake list: ${idx + 1} of ${queue.size}")
                KeyValue(label("field.northing"), vm.fmtDist(target.n), mono = true)
                KeyValue(label("field.easting"), vm.fmtDist(target.e), mono = true)
                KeyValue(label("field.elevation"), vm.fmtDist(target.z), mono = true)
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Include elevation (cut/fill)", Modifier.weight(1f))
                    Switch(checked = useZ, onCheckedChange = onUseZ)
                }
            }
            GuidancePanel(vm, target.e, target.n, if (useZ) target.z else null)
            AntennaEditor(vm)
            MeasureProgressPanel(vm)
        },
        right = { m -> PlanView(vm.mapPoints(), vm.featureCodes, vm.live?.ground?.let { it.e to it.n }, target.e to target.n, m, vm.mapPaths(), linework = vm.lineworkPaths(), markers = vm.designMarkers()) }
    )
}

// ------------------------------------------------------------------ stake out: lines, polylines and arcs

@Composable
fun StakeLinesScreen(vm: AppViewModel) {
    val job = vm.job
    val t = LocalAppTheme.current
    var selected by remember { mutableStateOf(vm.takeStakePresetPath()) }
    var addingLine by remember { mutableStateOf(false) }
    var addingPath by remember { mutableStateOf(false) }
    BackHandler(enabled = selected != null) { selected = null }
    ScreenFrame(
        vm, label("tile.stake_lines"),
        onBack = { if (selected != null) selected = null else vm.back() },
        actions = {
            if (selected == null && job != null) {
                TextButton(onClick = { addingPath = true }) { Text("Polyline / arc", color = t.c(ColorRole.ON_HEADER)) }
                IconButton(onClick = { addingLine = true }) { Icon(Icons.Default.Add, "Add line", tint = t.c(ColorRole.ON_HEADER)) }
            }
            if (selected != null) MapModeButtons(vm)
        }
    ) {
        if (job == null) { NoJob(vm); return@ScreenFrame }
        @Suppress("UNUSED_VARIABLE") val rev = vm.pointsRev
        val chosen: DesignAlignment? = selected?.let { n -> vm.findAlignment(n) }
        if (chosen == null) {
            ScrollBody {
                if (job.lines.isEmpty() && job.alignments.isEmpty() && vm.designAlignments().isEmpty()) InfoText("Nothing to stake yet. Tap + for a line between two points, Polyline / arc, or link a DXF or LandXML file in Layers.")
                job.lines.toList().forEach { l ->
                    Panel(onClick = { selected = l.name }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(l.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                InfoText("Line  Length ${vm.fmtDist(l.length)} ${vm.unit.abbr()}   Azimuth ${vm.fmtAngle(l.azimuthDeg)}   Start station ${vm.fmtDist(l.startStation)}")
                            }
                            IconButton(onClick = { vm.deleteLine(l) }) { Icon(Icons.Default.Delete, "Delete line") }
                        }
                    }
                }
                job.alignments.toList().forEach { a ->
                    Panel(onClick = { selected = a.name }) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(a.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                                val arcs = a.segments.count { it is ArcSegment }
                                InfoText("${if (arcs > 0) "Alignment with $arcs arc(s)" else "Polyline"}  Length ${vm.fmtDist(a.length)} ${vm.unit.abbr()}   Start station ${vm.fmtDist(a.startStation)}")
                            }
                            IconButton(onClick = { vm.deleteAlignment(a) }) { Icon(Icons.Default.Delete, "Delete") }
                        }
                    }
                }
                val fromFiles = vm.designAlignments()
                if (fromFiles.isNotEmpty()) SectionTitle("From linked design files")
                fromFiles.forEach { a ->
                    Panel(onClick = { selected = a.name }) {
                        Text(a.name, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.Bold)
                        InfoText("Length ${vm.fmtDist(a.length)} ${vm.unit.abbr()}")
                    }
                }
            }
        } else {
            AlignmentRun(vm, chosen)
        }
    }
    if (addingLine) AddLineDialog(vm) { addingLine = false }
    if (addingPath) AddAlignmentDialog(vm) { addingPath = false }
}

@Composable
private fun AlignmentRun(vm: AppViewModel, al: DesignAlignment) {
    val job = vm.job ?: return
    val t = LocalAppTheme.current
    val live = vm.live
    val measuring = vm.progress != null
    val u = " " + vm.unit.abbr()
    var mode by remember(al.name) { mutableIntStateOf(0) }
    var stationText by remember(al.name) { mutableStateOf(fmtNum(vm.takeStakePresetStation() ?: al.startStation, 3)) }
    var offsetText by remember(al.name) { mutableStateOf("0") }
    var skewText by remember(al.name) { mutableStateOf("0") }
    var intervalText by remember(al.name) { mutableStateOf("10") }
    var hingeText by remember(al.name) { mutableStateOf("") }
    var slopeText by remember(al.name) { mutableStateOf("50") }
    val st = parseNum(stationText); val off = parseNum(offsetText); val skew = parseNum(skewText); val interval = parseNum(intervalText)
    val tgt: Pair<Double, Double>? = when (mode) {
        0 -> if (st != null && off != null) al.pointAt(st, off) else null
        1 -> if (st != null && off != null && skew != null) al.pointAtSkew(st, off, skew) else null
        else -> null
    }
    val tgtZ = if (st != null && mode < 2) al.designZAt(st - al.startStation) else null
    TwoPane(vm,
        left = {
            Panel {
                Text(al.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                if (live == null) Text("Waiting for a position…") else {
                    val r = al.locate(live.ground.e, live.ground.n, live.ground.z)
                    BigValue(label("stake.station"), vm.fmtDist(r.station) + u)
                    BigValue(if (r.offset >= 0) "${label("stake.offset")} right" else "${label("stake.offset")} left", vm.fmtDist(abs(r.offset)) + u)
                    r.cutFill?.let { BigValue(if (it >= 0) label("stake.cut") else label("stake.fill"), vm.fmtDist(abs(it)) + u) }
                    if (r.beyondEnds) InfoText("Beyond the ends of the alignment", color = t.c(ColorRole.WARNING))
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("Station / offset", "Skew offset", "Slope").forEachIndexed { i, title ->
                    FilterChip(selected = mode == i, onClick = { mode = i }, label = { Text(title) })
                }
            }
            when (mode) {
                0, 1 -> Panel {
                    SectionTitle(if (mode == 0) "Go to station / offset" else "Go to station along a skewed line")
                    NumField(label("stake.station"), stationText, { stationText = it }, suffix = vm.unit.abbr())
                    NumField(if (mode == 0) "${label("stake.offset")} (right +, left -)" else "Distance along the skewed line (right +, left -)", offsetText, { offsetText = it }, suffix = vm.unit.abbr())
                    if (mode == 1) NumField("Skew angle (degrees, + leans toward higher station)", skewText, { skewText = it })
                    NumField("Station interval", intervalText, { intervalText = it }, suffix = vm.unit.abbr())
                    ActionBar {
                        AppButton("Previous station", {
                            if (st != null && interval != null && interval > 0) stationText = fmtNum(maxOf(al.startStation, st - interval), 3)
                        }, primary = false, enabled = st != null && interval != null && interval > 0 && st > al.startStation + 1e-9)
                        AppButton("Next station", {
                            if (st != null && interval != null && interval > 0) stationText = fmtNum(minOf(al.endStation, st + interval), 3)
                        }, primary = false, enabled = st != null && interval != null && interval > 0 && st < al.endStation - 1e-9)
                    }
                }
                else -> Panel {
                    SectionTitle("Slope from the alignment")
                    NumField("Slope % (rise over run, + rises away from the alignment)", slopeText, { slopeText = it })
                    NumField("Hinge elevation (blank = alignment elevation here)", hingeText, { hingeText = it }, suffix = vm.unit.abbr())
                    val slope = parseNum(slopeText)?.div(100.0)
                    if (live == null || slope == null) InfoText("Needs a position and a slope.") else {
                        val r = al.locate(live.ground.e, live.ground.n, live.ground.z)
                        val hinge = parseNum(hingeText) ?: r.designZ
                        if (hinge == null) InfoText("This alignment has no elevations. Enter a hinge elevation.") else {
                            val dz = SlopeStake.designZ(hinge, slope, r.offset)
                            KeyValue("Slope elevation here", vm.fmtDist(dz) + u, mono = true)
                            val diff = live.ground.z - dz
                            KeyValue(if (diff >= 0) label("stake.cut") else label("stake.fill"), vm.fmtDist(abs(diff)) + u, mono = true)
                            SlopeStake.catchPoint(hinge, slope, r.offset, live.ground.z)?.let { (d, move) ->
                                KeyValue("Catch point from alignment", vm.fmtDist(d) + u, mono = true)
                                KeyValue(if (move >= 0) "Move away from alignment" else "Move toward alignment", vm.fmtDist(abs(move)) + u, mono = true)
                            } ?: InfoText("The ground at this elevation does not meet the slope on this side.")
                        }
                    }
                }
            }
            if (tgt != null) GuidancePanel(vm, tgt.first, tgt.second, tgtZ)
            AntennaEditor(vm)
            MeasureProgressPanel(vm)
            ActionBar {
                if (measuring) {
                    AppButton("Cancel", { vm.cancelMeasure() }, primary = false)
                    AppButton("Store now", { vm.finishMeasureEarly() }, color = t.c(ColorRole.ACCENT))
                } else {
                    AppButton("Store as-staked", {
                        val r = live?.let { al.locate(it.ground.e, it.ground.n, it.ground.z) }
                        val target = when {
                            tgt != null -> AppViewModel.StakeTarget("${al.name} ${fmtNum(st ?: 0.0, 3)}", tgt.first, tgt.second, tgtZ, st, off)
                            // slope mode: the design position is where you stand, only the elevation is compared
                            live != null && r != null -> {
                                val hinge = parseNum(hingeText) ?: r.designZ
                                val slope = parseNum(slopeText)?.div(100.0)
                                AppViewModel.StakeTarget("${al.name} slope", live.ground.e, live.ground.n, if (hinge != null && slope != null) SlopeStake.designZ(hinge, slope, r.offset) else null, r.station, r.offset)
                            }
                            else -> null
                        }
                        if (target != null) vm.storeAsStaked(target)
                    }, enabled = live != null && vm.antennaError == null)
                }
            }
        },
        right = { m -> PlanView(vm.mapPoints(), vm.featureCodes, live?.ground?.let { it.e to it.n }, tgt, m, vm.mapPaths(), linework = vm.lineworkPaths(), markers = vm.designMarkers()) }
    )
}

@Composable
private fun AddLineDialog(vm: AppViewModel, onDismiss: () -> Unit) {
    val job = vm.job ?: return
    var name by remember { mutableStateOf("Line ${job.lines.size + 1}") }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var start by remember { mutableStateOf("0") }
    var useZ by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New line") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                TextInput("Line name", name, { name = it })
                PointField(vm, "Start point", from) { from = it }
                PointField(vm, "End point", to) { to = it }
                NumField("Start station", start, { start = it }, suffix = vm.unit.abbr())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Use point elevations for cut/fill", Modifier.weight(1f))
                    Switch(checked = useZ, onCheckedChange = { useZ = it })
                }
                error?.let { InfoText(it, color = LocalAppTheme.current.c(ColorRole.BAD)) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val a = job.find(from.trim()); val b = job.find(to.trim()); val s = parseNum(start)
                when {
                    name.isBlank() -> error = "Enter a line name"
                    job.lines.any { it.name == name.trim() } || job.alignments.any { it.name == name.trim() } -> error = "A line or alignment with this name already exists"
                    a == null || b == null -> error = "Both points must exist in the job"
                    a.name == b.name || (a.e == b.e && a.n == b.n) -> error = "The two points must be different"
                    s == null -> error = "Enter a start station"
                    else -> { vm.addLine(DesignLine(name.trim(), a.e, a.n, if (useZ) a.z else null, b.e, b.n, if (useZ) b.z else null, s)); onDismiss() }
                }
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}

@Composable
private fun AddAlignmentDialog(vm: AppViewModel, onDismiss: () -> Unit) {
    val job = vm.job ?: return
    var kind by remember { mutableIntStateOf(0) }
    var name by remember { mutableStateOf("Alignment ${job.alignments.size + 1}") }
    var list by remember { mutableStateOf("") }
    var from by remember { mutableStateOf("") }
    var to by remember { mutableStateOf("") }
    var radius by remember { mutableStateOf("") }
    var clockwise by remember { mutableStateOf(true) }
    var large by remember { mutableStateOf(false) }
    var start by remember { mutableStateOf("0") }
    var useZ by remember { mutableStateOf(true) }
    var error by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("New polyline or arc") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FilterChip(selected = kind == 0, onClick = { kind = 0 }, label = { Text("Polyline") })
                    FilterChip(selected = kind == 1, onClick = { kind = 1 }, label = { Text("Arc") })
                }
                TextInput("Name", name, { name = it })
                if (kind == 0) {
                    TextInput("Point names in order, separated by spaces or commas", list, { list = it })
                } else {
                    PointField(vm, "Start point", from) { from = it }
                    PointField(vm, "End point", to) { to = it }
                    NumField("Radius", radius, { radius = it }, suffix = vm.unit.abbr())
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(if (clockwise) "Turns right (clockwise)" else "Turns left (anticlockwise)", Modifier.weight(1f))
                        Switch(checked = clockwise, onCheckedChange = { clockwise = it })
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Major arc (more than half a circle)", Modifier.weight(1f))
                        Switch(checked = large, onCheckedChange = { large = it })
                    }
                }
                NumField("Start station", start, { start = it }, suffix = vm.unit.abbr())
                if (kind == 1) Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Interpolate elevation between the end points", Modifier.weight(1f))
                    Switch(checked = useZ, onCheckedChange = { useZ = it })
                }
                error?.let { InfoText(it, color = LocalAppTheme.current.c(ColorRole.BAD)) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val s = parseNum(start)
                if (name.isBlank()) { error = "Enter a name"; return@TextButton }
                if (job.lines.any { it.name == name.trim() } || job.alignments.any { it.name == name.trim() }) { error = "A line or alignment with this name already exists"; return@TextButton }
                if (s == null) { error = "Enter a start station"; return@TextButton }
                if (kind == 0) {
                    val names = list.split(' ', ',', ';', '\n').map { it.trim() }.filter { it.isNotEmpty() }
                    val pts = names.map { job.find(it) }
                    when {
                        names.size < 2 -> error = "Enter at least two point names"
                        pts.any { it == null } -> error = "Not in the job: " + names.filterIndexed { i, _ -> pts[i] == null }.joinToString(", ")
                        else -> { vm.addAlignment(DesignAlignment.polyline(name.trim(), pts.map { it!!.e to it.n }, s)); onDismiss() }
                    }
                } else {
                    val a = job.find(from.trim()); val b = job.find(to.trim()); val r = parseNum(radius)
                    when {
                        a == null || b == null -> error = "Both points must exist in the job"
                        r == null || r <= 0 -> error = "Enter a radius"
                        else -> {
                            val arc = ArcSegment.fromEndpoints(a.e, a.n, b.e, b.n, r, clockwise, large)
                            if (arc == null) error = "The radius is too small to reach between the two points"
                            else { vm.addAlignment(DesignAlignment(name.trim(), listOf(arc), s, if (useZ) a.z else null, if (useZ) b.z else null)); onDismiss() }
                        }
                    }
                }
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
