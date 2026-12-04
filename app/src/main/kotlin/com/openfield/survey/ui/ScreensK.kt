package com.openfield.survey.ui

import android.content.Intent
import android.provider.Settings
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.openfield.core.config.ColorRole
import com.openfield.core.device.ConnectionType
import com.openfield.core.gnss.ConnectionState
import com.openfield.core.gnss.GnssSnapshot
import com.openfield.core.gnss.UnicoreCommands
import com.openfield.survey.AppViewModel
import com.openfield.survey.BluetoothTransport
import com.openfield.survey.fmtNum
import com.openfield.survey.parseNum

// Connections (rover and base), base receiver setup, and a receiver console.

private const val NONE = "(none)"

private fun stateLine(state: ConnectionState, msg: String?) = when (state) {
    ConnectionState.CONNECTED -> "Connected"
    ConnectionState.CONNECTING -> "Connecting…"
    ConnectionState.ERROR -> "Error: ${msg ?: ""}"
    ConnectionState.DISCONNECTED -> "Not connected"
}

private fun snapLine(s: GnssSnapshot?): String =
    if (s == null || !s.hasPosition) "No position yet"
    else "${s.solution.label}, ${s.satellitesUsed ?: "-"} satellites" + (s.hdop?.let { ", HDOP ${fmtNum(it, 1)}" } ?: "")

@Composable
private fun RoleCard(
    title: String, paired: List<String>, btName: String, onBt: (String) -> Unit,
    deviceId: String, onDevice: (String) -> Unit, vm: AppViewModel,
    state: ConnectionState, message: String?, snap: GnssSnapshot?, bytes: Long, tail: ByteArray,
    onConnect: () -> Unit, onDisconnect: () -> Unit, extra: @Composable ColumnScope.() -> Unit = {}
) {
    val t = LocalAppTheme.current
    val profiles = vm.devices.filter { it.connection != ConnectionType.SIMULATOR || title.contains("rover") }
    Panel {
        SectionTitle(title)
        Dropdown("Bluetooth device (paired)", listOf(NONE) + paired, btName.ifBlank { NONE }, { it }, { onBt(if (it == NONE) "" else it) })
        if (paired.isEmpty()) InfoText("No paired devices found. Press Search to pair the receiver in Android's Bluetooth settings.")
        Dropdown("Receiver profile", profiles.map { it.id }, deviceId, { id -> profiles.firstOrNull { it.id == id }?.name ?: id }, onDevice)
        val up = state == ConnectionState.CONNECTED
        Text(
            stateLine(state, message), fontWeight = FontWeight.SemiBold,
            color = t.c(if (up) ColorRole.GOOD else if (state == ConnectionState.ERROR) ColorRole.BAD else ColorRole.ON_SURFACE)
        )
        if (up) {
            Text(snapLine(snap))
            Text("Received $bytes bytes", style = MaterialTheme.typography.bodySmall)
            if (bytes == 0L) InfoText("Nothing is arriving. In the receiver's web UI, Data Port → Bluetooth, set Send Data to Message Text (or Message Raw).")
            else Text("Latest: " + String(CharArray(tail.size) { i -> val c = tail[i].toInt() and 0xFF; if (c in 32..126) c.toChar() else '.' }).takeLast(48), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
        }
        extra()
        ActionBar {
            if (state == ConnectionState.DISCONNECTED) AppButton("Connect", onConnect, enabled = btName.isNotBlank() || title.contains("rover"))
            else AppButton("Disconnect", onDisconnect, color = t.c(ColorRole.BAD))
        }
    }
}

/** Access-style Connections: choose which paired receiver is the rover and which is the base, and connect each. */
@Composable
fun ConnectionsScreen(vm: AppViewModel) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    val paired = remember(tick) { BluetoothTransport.pairedNames(ctx) }
    val cfg = vm.config
    ScreenFrame(
        vm, "Connections", showStatus = false,
        softKeys = listOf(
            SoftKey("Esc", { vm.back() }),
            SoftKey("Search", { try { ctx.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) } catch (_: Exception) { vm.message = "Open Android Bluetooth settings to pair the receiver" }; tick++ }),
            SoftKey("Console", { vm.go("rx_console") }),
            SoftKey("Profiles", { vm.go("profiles") }),
            SoftKey("Accept", { vm.back() }, primary = true)
        )
    ) {
        ScrollBody {
            RoleCard(
                "GNSS rover", paired, cfg.roverBtName, { n -> vm.updateConfig { it.copy(roverBtName = n) } },
                vm.activeDevice.id, { id -> vm.updateConfig { it.copy(roverDeviceId = id) } }, vm,
                vm.connection, vm.connectionMessage, vm.snapshot, vm.rxBytes, vm.rxTail, { vm.connect() }, { vm.disconnect() }
            )
            RoleCard(
                "GNSS base", paired, cfg.baseBtName, { n -> vm.updateConfig { it.copy(baseBtName = n) } },
                vm.baseDevice.id, { id -> vm.updateConfig { it.copy(baseDeviceId = id) } }, vm,
                vm.baseConnection, vm.baseConnectionMessage, vm.baseSnapshot, vm.baseRxBytes, vm.baseRxTail, { vm.connectBase() }, { vm.disconnectBase() },
                extra = {
                    val job = vm.job?.baseStation()
                    InfoText(if (job == null) "No base position stored in this job." else "Job base: ${vm.job?.baseId} (${fmtNum(vm.job!!.baseLat!!, 9)}, ${fmtNum(vm.job!!.baseLon!!, 9)}, ${fmtNum(vm.job!!.baseHeight!!, 3)} m)")
                    ActionBar { AppButton("Start base receiver…", { vm.go("base_setup") }, primary = false) }
                }
            )
        }
    }
}

/** Start the base from a known point or by averaging its own position, by sending Unicore commands over Bluetooth. */
@Composable
fun BaseSetupScreen(vm: AppViewModel) {
    var mode by remember { mutableIntStateOf(0) } // 0 known point, 1 average here
    val job = vm.job
    var id by remember { mutableStateOf(job?.baseId?.ifBlank { "BASE" } ?: "BASE") }
    var lat by remember { mutableStateOf(job?.baseLat?.let { fmtNum(it, 11) } ?: "") }
    var lon by remember { mutableStateOf(job?.baseLon?.let { fmtNum(it, 11) } ?: "") }
    var markerH by remember { mutableStateOf("") }
    var antH by remember { mutableStateOf("1.895") }
    var seconds by remember { mutableStateOf("60") }
    var hAcc by remember { mutableStateOf("1.5") }
    var vAcc by remember { mutableStateOf("2.5") }
    var port by remember { mutableStateOf("com2") }
    var error by remember { mutableStateOf<String?>(null) }
    val baseUp = vm.baseConnection == ConnectionState.CONNECTED

    fun start() {
        error = null
        val e = if (mode == 0) {
            val la = com.openfield.core.survey.Angles.parse(lat); val lo = com.openfield.core.survey.Angles.parse(lon)
            val mh = parseNum(markerH); val ah = parseNum(antH)
            if (la == null || lo == null || mh == null || ah == null) "Enter latitude, longitude, marker height and antenna height" else vm.startBaseKnown(id, la, lo, mh, ah, port)
        } else {
            val s = seconds.trim().toIntOrNull(); val h = parseNum(hAcc); val v = parseNum(vAcc)
            if (s == null || h == null || v == null) "Enter the averaging time and accuracies" else vm.startBaseAverage(id, s, h, v, port)
        }
        if (e != null) error = e
    }

    ScreenFrame(
        vm, "Start base receiver", showStatus = false,
        softKeys = listOf(
            SoftKey("Esc", { vm.back() }),
            SoftKey("Stop base", { vm.stopBase() }, enabled = baseUp),
            SoftKey("Console", { vm.go("rx_console") }),
            SoftKey("Start", { start() }, enabled = baseUp, primary = true)
        )
    ) {
        ScrollBody {
            Panel {
                SectionTitle("Base receiver")
                Text(stateLine(vm.baseConnection, vm.baseConnectionMessage), fontWeight = FontWeight.SemiBold)
                Text(snapLine(vm.baseSnapshot))
                if (!baseUp) {
                    InfoText("Connect the base first (Connections).")
                    ActionBar { AppButton("Connections", { vm.go(com.openfield.core.config.Feature.EQUIPMENT) }, primary = false) }
                }
            }
            Panel {
                SectionTitle("Base position")
                Dropdown("Method", listOf(0, 1), mode, { if (it == 0) "Known point" else "Average here" }, { mode = it })
                TextInput("Base ID", id, { id = it })
                if (mode == 0) {
                    TextInput("Latitude (decimal degrees or d°m's\")", lat, { lat = it })
                    TextInput("Longitude (negative west)", lon, { lon = it })
                    NumField("Ellipsoidal height of the marker", markerH, { markerH = it }, suffix = "m")
                    NumField("Antenna height (marker to antenna reference point)", antH, { antH = it }, suffix = "m")
                    ActionBar {
                        AppButton("Fill from base position", {
                            val s = vm.baseSnapshot
                            if (s == null || !s.hasPosition) error = "The base has no position yet"
                            else { lat = fmtNum(s.latDeg, 11); lon = fmtNum(s.lonDeg, 11); markerH = fmtNum(s.ellipsoidalHeight - (parseNum(antH) ?: 0.0), 4); error = null }
                        }, primary = false, enabled = baseUp)
                    }
                    InfoText("The base is told the antenna reference point: marker height plus antenna height. That is the position it transmits, and the same numbers are stored in the job for vectors.")
                } else {
                    NumField("Averaging time", seconds, { seconds = it }, suffix = "s", keyboard = androidx.compose.ui.text.input.KeyboardType.Number)
                    NumField("Stop early at horizontal accuracy", hAcc, { hAcc = it }, suffix = "m")
                    NumField("and vertical accuracy", vAcc, { vAcc = it }, suffix = "m")
                    InfoText("The receiver averages its own position, then fixes it. The app stores the fixed position in the job when the receiver reports it. A standalone average is good to about a metre, so every vector is right relative to the others, but absolute coordinates carry that offset. Tie to a known control point in the adjustment, or use a known point.")
                    vm.basePendingId?.let { InfoText("Waiting for the receiver to fix its base position…", color = LocalAppTheme.current.c(ColorRole.WARNING)) }
                    ActionBar { AppButton("Use base position now", { vm.useBasePositionNow(id)?.let { error = it } ?: run { vm.message = "Base position stored" } }, primary = false, enabled = baseUp && job != null) }
                }
                Dropdown("Receiver port that carries corrections to the radio", UnicoreCommands.PORTS, port, { it }, { port = it })
                InfoText("Port com2 is the manual's example. If the radio does not receive corrections, check which port the radio is wired to (send config on the Console screen) and pick it here.")
            }
            Panel {
                SectionTitle("Commands that will be sent")
                val preview = try {
                    if (mode == 0) {
                        val la = com.openfield.core.survey.Angles.parse(lat) ?: 0.0; val lo = com.openfield.core.survey.Angles.parse(lon) ?: 0.0
                        UnicoreCommands.startBaseKnown(la, lo, (parseNum(markerH) ?: 0.0) + (parseNum(antH) ?: 0.0), port)
                    } else UnicoreCommands.startBaseAverage(seconds.trim().toIntOrNull() ?: 60, parseNum(hAcc) ?: 1.5, parseNum(vAcc) ?: 2.5, port)
                } catch (e: IllegalArgumentException) { listOf(e.message ?: "") }
                preview.forEach { Text(it, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
                InfoText("From the Unicore UM4B0 manual. They are saved to the receiver (saveconfig), so the base stays a base after power-off until you press Stop base.")
            }
            error?.let { Text(it, color = LocalAppTheme.current.c(ColorRole.BAD)) }
            LogPanel("Base replies", vm.baseLog)
        }
    }
}

@Composable
private fun LogPanel(title: String, lines: List<String>) {
    Panel {
        SectionTitle(title)
        if (lines.isEmpty()) InfoText("Nothing yet. Replies look like  \$command,…,response: OK")
        lines.takeLast(30).forEach { l ->
            val ok = UnicoreCommands.replyOk(l)
            Text(l, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall,
                color = when (ok) { true -> LocalAppTheme.current.c(ColorRole.GOOD); false -> LocalAppTheme.current.c(ColorRole.BAD); null -> MaterialTheme.colorScheme.onSurface })
        }
    }
}

/** Send any command to the rover or base and read the reply: the quickest way to find out what the Bluetooth link passes through. */
@Composable
fun ReceiverConsoleScreen(vm: AppViewModel) {
    var toBase by remember { mutableStateOf(false) }
    var cmd by remember { mutableStateOf("version") }
    val up = if (toBase) vm.baseConnection == ConnectionState.CONNECTED else vm.connection == ConnectionState.CONNECTED
    ScreenFrame(
        vm, "Receiver console", showStatus = false,
        softKeys = listOf(SoftKey("Esc", { vm.back() }), SoftKey("Send", { if (cmd.isNotBlank()) vm.sendReceiverCommands(toBase, listOf(cmd)) }, enabled = up, primary = true))
    ) {
        ScrollBody {
            Panel {
                SectionTitle("Command")
                Dropdown("Send to", listOf(false, true), toBase, { if (it) "GNSS base" else "GNSS rover" }, { toBase = it })
                if (!up) InfoText("That receiver is not connected.")
                TextInput("Command", cmd, { cmd = it })
                FlowRowChips(listOf("version", "config", "bestpos", "unlog", "mode rover", "saveconfig")) { cmd = it }
                InfoText("Unicore commands, for example version, config, mode base time 60 1.5 2.5. A reply starts with \$command. If nothing comes back, the Bluetooth link may not pass commands through to the GNSS board.")
            }
            LogPanel(if (toBase) "Base replies" else "Rover replies", if (toBase) vm.baseLog else vm.roverLog)
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun FlowRowChips(items: List<String>, onPick: (String) -> Unit) {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        items.forEach { AssistChip(onClick = { onPick(it) }, label = { Text(it) }) }
    }
}
