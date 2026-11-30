package com.openfield.survey.ui

import android.provider.OpenableColumns
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.openfield.core.geo.LinearUnit
import com.openfield.survey.AppViewModel

/** Which layers the map shows, and the CAD / LandXML design files linked to the job. */
@Composable
fun LayersScreen(vm: AppViewModel) {
    val ctx = LocalContext.current
    var unit by remember { mutableStateOf(vm.unit) }
    var info by remember { mutableStateOf<String?>(null) }
    val opener = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
            val name = try {
                ctx.contentResolver.query(uri, null, null, null, null)?.use { c -> if (c.moveToFirst()) c.getString(c.getColumnIndexOrThrow(OpenableColumns.DISPLAY_NAME)) else null }
            } catch (e: Exception) { null } ?: "design"
            val text = try { ctx.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() } } catch (e: Exception) { null }
            info = if (text == null) "Could not read that file" else vm.importDesignFile(name, text, unit)
        }
    }
    ScreenFrame(vm, "Layers") {
        if (vm.job == null) { NoJob(vm); return@ScreenFrame }
        @Suppress("UNUSED_VARIABLE") val rev = vm.pointsRev
        ScrollBody {
            Panel {
                SectionTitle("Show on the map")
                SwitchRow("Job points", vm.showPoints) { vm.showPoints = it }
                SwitchRow("Linework from point codes", vm.showLinework) { vm.showLinework = it }
                SwitchRow("Design lines and alignments", vm.showDesignLines) { vm.showDesignLines = it }
                SwitchRow("Linked design files", vm.showDesignFiles) { vm.showDesignFiles = it }
            }
            Panel {
                SectionTitle("Link a design file")
                InfoText("DXF (ASCII) and LandXML files are kept beside the job, drawn on the map and available to stake out. Points and lines on hidden layers are neither drawn nor offered for stake out.")
                Dropdown("DXF file units (LandXML carries its own)", LinearUnit.entries.toList(), unit, { it.label }, { unit = it })
                AppButton("Choose DXF or LandXML file", { opener.launch(arrayOf("*/*")) }, modifier = androidx.compose.ui.Modifier.fillMaxWidth())
                info?.let { InfoText(it) }
            }
            vm.designFiles.forEach { f ->
                Panel {
                    SectionTitle(f.name)
                    InfoText("${f.pointCount} point(s), ${f.pathCount} line(s)")
                    f.layers.forEach { l -> SwitchRow("${l.name}  (${l.points.size} pts, ${l.paths.size} lines)", l.visible) { vm.setLayerVisible(l, it) } }
                    ActionBar {
                        AppButton("Points to job", { info = vm.importDesignPointsToJob(f) }, primary = false, enabled = f.pointCount > 0)
                        AppButton("Remove", { vm.removeDesignFile(f) }, primary = false)
                    }
                }
            }
        }
    }
}
