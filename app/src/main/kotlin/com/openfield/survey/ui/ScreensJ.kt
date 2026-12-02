package com.openfield.survey.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Description
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openfield.core.config.ColorRole
import com.openfield.core.config.CoordinateOrder
import com.openfield.core.geo.LinearUnit
import com.openfield.core.survey.AngleFormat
import com.openfield.survey.AppViewModel
import com.openfield.survey.fmtDateTime
import java.io.File

// Projects -> jobs -> job properties -> units, laid out like the Trimble Access project and job screens.

private fun dateOnly(millis: Long): String = if (millis <= 0) "" else java.text.SimpleDateFormat("M/d/yyyy", java.util.Locale.US).format(java.util.Date(millis))

@Composable
private fun SearchBar(vm: AppViewModel, query: String, onQuery: (String) -> Unit, onNew: () -> Unit) {
    val t = LocalAppTheme.current
    Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onNew, colors = ButtonDefaults.buttonColors(containerColor = t.c(ColorRole.ACCENT), contentColor = Color0), shape = RoundedCornerShape(2.dp)) { Text("New", fontWeight = FontWeight.SemiBold) }
        OutlinedTextField(query, onQuery, Modifier.weight(1f), singleLine = true, placeholder = { Text("Search") })
        Text("Last used", style = MaterialTheme.typography.bodyMedium)
    }
}

private val Color0 = androidx.compose.ui.graphics.Color.Black

private class ListEntry(val key: String, val title: String, val millis: Long, val current: Boolean = false, val file: File? = null)

@Composable
private fun EntryRow(e: ListEntry, selected: Boolean, icon: androidx.compose.ui.graphics.vector.ImageVector, menu: @Composable ColumnScope.(dismiss: () -> Unit) -> Unit, onClick: () -> Unit) {
    val t = LocalAppTheme.current
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().background(if (selected) t.c(ColorRole.PRIMARY).copy(alpha = 0.18f) else t.c(ColorRole.SURFACE)).clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Icon(icon, null, tint = if (e.current) t.c(ColorRole.ACCENT) else t.c(ColorRole.PRIMARY)); Spacer(Modifier.width(14.dp))
        Text(e.title, Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = if (e.current) FontWeight.Bold else FontWeight.Normal, maxLines = 1)
        Text(dateOnly(e.millis), style = MaterialTheme.typography.bodyMedium)
        Box {
            IconButton(onClick = { open = true }) { Icon(Icons.Default.MoreVert, "More") }
            DropdownMenu(expanded = open, onDismissRequest = { open = false }) { menu { open = false } }
        }
    }
    HorizontalDivider()
}

/** Screen 1: project folders. */
@Composable
fun ProjectsScreen(vm: AppViewModel) {
    val rev = vm.pointsRev
    var query by remember { mutableStateOf("") }
    var newOpen by remember { mutableStateOf(false) }
    var newName by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<File?>(null) }
    var stamp by remember { mutableIntStateOf(0) }
    val entries = remember(rev, stamp) {
        val list = ArrayList<ListEntry>()
        for (d in vm.store.listProjects()) list.add(ListEntry(d.name, d.name, vm.store.projectMillis(d), file = d))
        val loose = vm.store.listJobs("")
        if (loose.isNotEmpty()) list.add(ListEntry("", "Unfiled jobs", loose.maxOf { it.lastModified() }))
        list.sortedByDescending { it.millis }
    }
    val shown = entries.filter { query.isBlank() || it.title.contains(query, true) }
    fun open(e: ListEntry) { vm.project = e.key; vm.go("project_jobs") }
    ScreenFrame(
        vm, "Projects",
        softKeys = listOf(SoftKey("Esc", { vm.back() }), SoftKey("Open", { entries.firstOrNull { it.key == selected }?.let { open(it) } }, enabled = selected != null, primary = true))
    ) {
        SearchBar(vm, query, { query = it }, { newName = ""; newOpen = true })
        LazyColumn(Modifier.fillMaxSize()) {
            if (shown.isEmpty()) item { InfoText("No projects yet. Tap New to create one, then add jobs inside it.", Modifier.padding(16.dp)) }
            items(shown, key = { it.key }) { e ->
                EntryRow(e, selected == e.key, Icons.Default.Folder, { dismiss ->
                    DropdownMenuItem(text = { Text("Open") }, onClick = { dismiss(); open(e) })
                    if (e.file != null) DropdownMenuItem(text = { Text("Delete") }, onClick = { dismiss(); deleting = e.file })
                }) { if (selected == e.key) open(e) else selected = e.key }
            }
        }
    }
    if (newOpen) AlertDialog(
        onDismissRequest = { newOpen = false }, title = { Text("New project") },
        text = { OutlinedTextField(newName, { newName = it }, singleLine = true, label = { Text("Project name") }) },
        confirmButton = { TextButton(onClick = {
            if (newName.isNotBlank()) { vm.store.projectDir(newName); stamp++; selected = vm.store.safeName(newName) }
            newOpen = false
        }) { Text("Create") } },
        dismissButton = { TextButton(onClick = { newOpen = false }) { Text("Cancel") } }
    )
    deleting?.let { d ->
        ConfirmDialog("Delete project?", "'${d.name}' and every job inside it will be deleted from this device.", "Delete", {
            if (vm.jobFile?.parentFile == d) vm.closeJob()
            d.deleteRecursively(); stamp++; vm.pointsRev++; selected = null; deleting = null
        }, { deleting = null })
    }
}

/** Screen 2: the jobs inside one project. */
@Composable
fun ProjectJobsScreen(vm: AppViewModel) {
    val rev = vm.pointsRev
    val project = vm.project
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf<File?>(null) }
    var deleting by remember { mutableStateOf<File?>(null) }
    val files = remember(rev, project) { vm.store.listJobs(project) }
    val shown = files.filter { query.isBlank() || it.nameWithoutExtension.contains(query, true) }
    fun openJob(f: File): Boolean = try { vm.openJob(f); true } catch (e: Exception) { vm.message = "Could not open ${f.name}: ${e.message}"; false }
    ScreenFrame(
        vm, if (project.isEmpty()) "Unfiled jobs" else project,
        softKeys = listOf(
            SoftKey("Esc", { vm.back() }),
            SoftKey("Properties", { selected?.let { if (openJob(it)) vm.go("job_props") } }, enabled = selected != null),
            SoftKey("Import", { vm.go(com.openfield.core.config.Feature.IMPORT_EXPORT) }),
            SoftKey("Export", { selected?.let { if (openJob(it)) vm.go(com.openfield.core.config.Feature.IMPORT_EXPORT) } }, enabled = selected != null),
            SoftKey("Open", { selected?.let { if (openJob(it)) vm.home() } }, enabled = selected != null, primary = true)
        )
    ) {
        SearchBar(vm, query, { query = it }, { vm.beginNewJob(); vm.go("job_new") })
        LazyColumn(Modifier.fillMaxSize()) {
            if (shown.isEmpty()) item { InfoText("No jobs in this project yet. Tap New to create one.", Modifier.padding(16.dp)) }
            items(shown, key = { it.path }) { f ->
                val current = vm.jobFile == f
                val e = ListEntry(f.path, f.nameWithoutExtension, f.lastModified(), current, f)
                EntryRow(e, selected == f, if (current) Icons.Default.History else Icons.Default.Description, { dismiss ->
                    DropdownMenuItem(text = { Text("Open") }, onClick = { dismiss(); if (openJob(f)) vm.home() })
                    DropdownMenuItem(text = { Text("Properties") }, onClick = { dismiss(); if (openJob(f)) vm.go("job_props") })
                    DropdownMenuItem(text = { Text("Delete") }, onClick = { dismiss(); deleting = f })
                }) { if (selected == f) { if (openJob(f)) vm.home() } else selected = f }
            }
        }
    }
    deleting?.let { f ->
        ConfirmDialog("Delete job?", "'${f.nameWithoutExtension}' and all of its points will be deleted from this device.", "Delete", { vm.deleteJob(f); selected = null; deleting = null }, { deleting = null })
    }
}

@Composable
private fun PropRow(name: String, content: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.width(150.dp), style = MaterialTheme.typography.bodyMedium)
        Box(Modifier.weight(1f)) { content() }
    }
}

@Composable
private fun ValueBox(text: String, onClick: (() -> Unit)? = null) {
    val t = LocalAppTheme.current
    Surface(
        Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier), color = t.c(ColorRole.SURFACE),
        border = BorderStroke(1.dp, t.c(ColorRole.OUTLINE))
    ) { Text(text, Modifier.padding(horizontal = 12.dp, vertical = 10.dp), fontWeight = FontWeight.SemiBold) }
}

/** Screen 3: job properties. */
@Composable
fun JobPropertiesScreen(vm: AppViewModel) {
    val job = vm.job
    var description by remember { mutableStateOf(job?.description ?: "") }
    var operator by remember { mutableStateOf(job?.operator ?: "") }
    ScreenFrame(
        vm, "Job properties: ${job?.name ?: ""}", showStatus = false,
        softKeys = listOf(SoftKey("Esc", { vm.back() }), SoftKey("Accept", { vm.updateJobInfo(description, operator); vm.back() }, enabled = job != null, primary = true))
    ) {
        if (job == null) { NoJob(vm); return@ScreenFrame }
        ScrollBody {
            PropRow("Job path") { Text("…/" + (vm.jobFile?.let { vm.store.relPath(it) } ?: ""), fontWeight = FontWeight.SemiBold) }
            Panel {
                SectionTitle("Properties")
                PropRow("Coord. sys.") { ValueBox("${job.coordinateSystem.librarySystem?.let { "$it - " } ?: ""}${job.coordinateSystem.libraryZone ?: job.coordinateSystem.name}") { vm.go("coord_library:job") } }
                PropRow("Units (Dist.)") {
                    Dropdown("", LinearUnit.entries.toList(), job.coordinateSystem.unit, { it.label }, { u ->
                        val n = vm.applyCoordinateSystem(job.coordinateSystem.copy(unit = u)); vm.message = "Units changed, recomputed $n point(s)"
                    })
                }
                PropRow("Geoid") { ValueBox(job.coordinateSystem.geoid.name) }
                PropRow("Site calibration") { ValueBox(if (job.coordinateSystem.localization != null) "Applied" else "None") }
                PropRow("Description") { OutlinedTextField(description, { description = it }, Modifier.fillMaxWidth(), singleLine = true) }
                PropRow("Operator") { OutlinedTextField(operator, { operator = it }, Modifier.fillMaxWidth(), singleLine = true) }
            }
        }
    }
}

/** Screen 6: units and display. Distance units are per job; the rest are app settings. */
@Composable
fun UnitsScreen(vm: AppViewModel) {
    val cfg = vm.config
    val job = vm.job
    ScreenFrame(vm, "Units", showStatus = false, softKeys = listOf(SoftKey("Esc", { vm.back() }), SoftKey("Accept", { vm.back() }, primary = true))) {
        ScrollBody {
            Panel {
                SectionTitle("Units")
                if (job != null) Dropdown("Distance and grid coords", LinearUnit.entries.toList(), job.coordinateSystem.unit, { it.label }, { u ->
                    val n = vm.applyCoordinateSystem(job.coordinateSystem.copy(unit = u)); vm.message = "Units changed, recomputed $n point(s)"
                }) else InfoText("Open a job to change its distance units.")
                Dropdown("Angles", AngleFormat.entries.toList(), vm.angleFormat(), { it.label }, { a -> vm.updateConfig { it.copy(angleFormat = a.name) } })
            }
            Panel {
                SectionTitle("Display")
                Dropdown("Distance and coordinate display", listOf(0, 1, 2, 3, 4, 5), cfg.distanceDecimals, { if (it == 0) "1" else "0." + "0".repeat(it - 1) + "1" }, { d -> vm.updateConfig { it.copy(distanceDecimals = d) } })
                Dropdown("Coordinate order", CoordinateOrder.entries.toList(), cfg.coordinateOrder, { it.label }, { o -> vm.updateConfig { it.copy(coordinateOrder = o) } })
            }
        }
    }
}
