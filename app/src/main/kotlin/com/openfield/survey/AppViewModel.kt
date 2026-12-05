package com.openfield.survey

import android.app.Application
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import com.openfield.core.config.*
import com.openfield.core.device.*
import com.openfield.core.geo.*
import com.openfield.core.gnss.*
import com.openfield.core.io.CsvFormat
import com.openfield.core.io.CsvIO
import com.openfield.core.io.JobJson
import com.openfield.core.io.DesignFile
import com.openfield.core.io.DesignLayer
import com.openfield.core.io.DesignPoint
import com.openfield.core.io.DxfReader
import com.openfield.core.io.LandXmlReader
import com.openfield.core.ntrip.*
import com.openfield.core.survey.*
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.Executors

/**
 * Single source of truth for the UI. Receiver and NTRIP callbacks arrive on background threads and are marshalled to the
 * main thread before touching state, so [SurveyEngine] (single-threaded by design) is only ever used from the main thread.
 */
class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val appContext = app
    val store = Storage(app.filesDir)
    private val main = Handler(Looper.getMainLooper())
    private val io = Executors.newSingleThreadExecutor()       // file writes, in order
    private val net = Executors.newCachedThreadPool()          // blocking network calls

    // ---------------- observable state ----------------
    var config by mutableStateOf(UserConfig())
        private set
    val devices = mutableStateListOf<DeviceProfile>()
    val styles = mutableStateListOf<SurveyStyle>()
    val ntripProfiles = mutableStateListOf<NtripProfile>()
    val userCoordSystems = mutableStateListOf<CoordinateSystem>()
    var featureCodes by mutableStateOf(FeatureCodeLibrary())
        private set

    var job by mutableStateOf<Job?>(null)
        private set
    private var jobFile: File? = null
    /** Bumped whenever points change so screens that read the job's (non-observable) point list recompose. */
    var pointsRev by mutableIntStateOf(0)
        private set

    var snapshot by mutableStateOf<GnssSnapshot?>(null)
        private set
    var live by mutableStateOf<LivePosition?>(null)
        private set
    var headingDeg by mutableStateOf<Double?>(null)
        private set
    var connection by mutableStateOf(ConnectionState.DISCONNECTED)
        private set
    var connectionMessage by mutableStateOf<String?>(null)
        private set
    var ntripState by mutableStateOf(NtripState.IDLE)
        private set
    var ntripMessage by mutableStateOf<String?>(null)
        private set
    var ntripBytes by mutableLongStateOf(0L)
        private set
    var progress by mutableStateOf<MeasureProgress?>(null)
        private set
    var continuousOn by mutableStateOf(false)
        private set

    var message by mutableStateOf<String?>(null)
    val loadErrors = mutableStateListOf<String>()
    val console = mutableStateListOf<String>()
    @Volatile var consoleOn = false

    // antenna height entry is shared by every measuring screen
    var antennaHeightText by mutableStateOf("2.000")
    var antennaMethod by mutableStateOf(HeightMeasurement.VERTICAL_TO_ARP)
    var antennaError by mutableStateOf<String?>(null)
        private set

    var screenStack by mutableStateOf(listOf("home"))
        private set

    // ---------------- connections ----------------
    private var engine: SurveyEngine? = null
    @Volatile private var session: ReceiverSession? = null
    private var ntrip: NtripClient? = null
    @Volatile private var lastSnap: GnssSnapshot? = null
    var simulator: NmeaSimulator? = null
    /** What the receiver link is really delivering: byte count, the latest bytes, and the driver's own status line. */
    var rxBytes by mutableLongStateOf(0L)
    var rxTail by mutableStateOf(ByteArray(0))
    var driverNote by mutableStateOf<String?>(null)
        private set

    val activeStyle: SurveyStyle
        get() = styles.firstOrNull { it.id == config.activeStyleId } ?: styles.firstOrNull() ?: SurveyStyle.builtin[0]
    /** The rover's receiver profile: chosen on the Connections screen, otherwise the one in the survey style. */
    val activeDevice: DeviceProfile
        get() {
            val id = config.roverDeviceId.ifBlank { activeStyle.deviceProfileId }
            val d = devices.firstOrNull { it.id == id } ?: devices.firstOrNull() ?: DeviceProfile.builtin[0]
            return if (config.roverBtName.isNotBlank() && d.connection == ConnectionType.BLUETOOTH_SPP) d.copy(address = config.roverBtName) else d
        }
    val baseDevice: DeviceProfile
        get() {
            val d = devices.firstOrNull { it.id == config.baseDeviceId } ?: devices.firstOrNull { it.protocol == "unicore" } ?: devices.firstOrNull() ?: DeviceProfile.builtin[0]
            return if (config.baseBtName.isNotBlank() && d.connection == ConnectionType.BLUETOOTH_SPP) d.copy(address = config.baseBtName) else d
        }
    val activeNtrip: NtripProfile?
        get() = ntripProfiles.firstOrNull { it.name == activeStyle.ntripProfileName }
    val unit: LinearUnit get() = job?.coordinateSystem?.unit ?: LinearUnit.METER
    val isConnected get() = connection == ConnectionState.CONNECTED

    init {
        config = store.loadConfig()
        reloadLibraries()
        resetAntennaDefaults()
        config.lastJobFile.takeIf { it.isNotBlank() }?.let { name ->
            val f = File(store.jobsDir, name)
            if (f.exists()) try { openJob(f) } catch (e: Exception) { loadErrors.add("Could not reopen last job: ${e.message}") }
        }
    }

    override fun onCleared() {
        disconnect(); stopNtrip(); io.shutdown(); net.shutdown()
    }

    // ---------------- navigation ----------------
    val route: String get() = screenStack.last()
    fun go(r: String) { screenStack = screenStack + r }
    fun back() { if (screenStack.size > 1) screenStack = screenStack.dropLast(1) }
    fun home() { screenStack = listOf("home") }

    // ---------------- libraries ----------------
    fun reloadLibraries() {
        loadErrors.clear()
        store.loadDevices().let { devices.clear(); devices.addAll(it.items); loadErrors.addAll(it.errors) }
        store.loadStyles().let { styles.clear(); styles.addAll(it.items); loadErrors.addAll(it.errors) }
        store.loadCoordSystems().let { userCoordSystems.clear(); userCoordSystems.addAll(it.items); loadErrors.addAll(it.errors) }
        ntripProfiles.clear(); ntripProfiles.addAll(store.loadNtrip())
        featureCodes = store.loadCodes()
    }

    /** The user's own systems first, then WGS 84 lat/lon and every UTM zone in both hemispheres. */
    fun allCoordSystems(): List<CoordinateSystem> =
        userCoordSystems.toList() + CoordinateSystem.presets + (1..60).map { CoordinateSystem.utm(it, south = true) }

    /** Map / form split shared by the screens that show a map beside their form (Measure points, Continuous topo, Stake out). */
    var mapMode by mutableStateOf(MapMode.SPLIT)
    var splitRatio by mutableFloatStateOf(0.5f)

    fun isFavorite(featureId: String) = config.layout.homeTiles.firstOrNull { it.id == featureId }?.favorite == true
    fun toggleFavorite(featureId: String) = updateConfig { it.copy(layout = it.layout.updateTile(featureId) { t -> t.copy(favorite = !t.favorite) }) }

    /** Receiver position in WGS 84 degrees, or null when there is no position yet. */
    fun currentLatLon(): Pair<Double, Double>? {
        val s = snapshot
        if (s != null && s.hasPosition) return s.latDeg to s.lonDeg
        return null
    }

    fun updateConfig(f: (UserConfig) -> UserConfig) {
        config = f(config)
        val text = config.toJson()
        io.execute { store.saveConfigText(text) }
    }

    // ---------------- devices, styles, real-time profiles ----------------
    /** Returns validation problems, or an empty list when saved. */
    fun saveDevice(p: DeviceProfile): List<String> {
        val problems = p.validate(); if (problems.isNotEmpty()) return problems
        store.saveDevice(p)
        val i = devices.indexOfFirst { it.id == p.id }
        if (i >= 0) devices[i] = p else devices.add(p)
        refreshEngineSettings()
        return emptyList()
    }

    /** Removes a user profile, or reverts a built-in profile to its shipped defaults. */
    fun deleteDevice(id: String) {
        store.deleteDevice(id)
        val builtin = DeviceProfile.builtin.firstOrNull { it.id == id }
        val i = devices.indexOfFirst { it.id == id }
        if (builtin != null) { if (i >= 0) devices[i] = builtin } else if (i >= 0) devices.removeAt(i)
        refreshEngineSettings()
    }

    fun isDeviceCustomised(id: String) = store.deviceFile(id).exists()

    fun saveStyle(s: SurveyStyle): String? {
        if (s.id.isBlank() || !s.id.matches(Regex("[A-Za-z0-9_.-]+"))) return "Style id must be letters, digits, '.', '_' or '-'"
        if (s.name.isBlank()) return "Style name is required"
        store.saveStyle(s)
        val i = styles.indexOfFirst { it.id == s.id }
        if (i >= 0) styles[i] = s else styles.add(s)
        refreshEngineSettings()
        return null
    }

    fun deleteStyle(id: String) {
        store.deleteStyle(id)
        val builtin = SurveyStyle.builtin.firstOrNull { it.id == id }
        val i = styles.indexOfFirst { it.id == id }
        if (builtin != null) { if (i >= 0) styles[i] = builtin } else if (i >= 0) styles.removeAt(i)
        if (config.activeStyleId == id && builtin == null) updateConfig { it.copy(activeStyleId = SurveyStyle.builtin[0].id) }
        refreshEngineSettings()
    }

    fun isStyleCustomised(id: String) = store.styleFile(id).exists()

    fun setActiveStyle(id: String) {
        updateConfig { it.copy(activeStyleId = id) }
        resetAntennaDefaults()
        refreshEngineSettings()
        if (isConnected) message = "Disconnect and reconnect to use this style's receiver"
    }

    /** The receiver and real-time connection belong to the survey style, as in a typical data collector. */
    fun setDeviceForActiveStyle(deviceId: String) { saveStyle(activeStyle.copy(deviceProfileId = deviceId)); refreshEngineSettings() }
    fun setNtripForActiveStyle(name: String) { saveStyle(activeStyle.copy(ntripProfileName = name)) }

    fun saveNtripProfile(p: NtripProfile, replaceName: String? = null) {
        val key = replaceName ?: p.name
        val i = ntripProfiles.indexOfFirst { it.name == key }
        if (i >= 0) ntripProfiles[i] = p else ntripProfiles.add(p)
        store.saveNtrip(ntripProfiles.toList())
        if (replaceName != null && replaceName != p.name && activeStyle.ntripProfileName == replaceName) setNtripForActiveStyle(p.name)
    }

    fun deleteNtripProfile(name: String) {
        ntripProfiles.removeAll { it.name == name }
        store.saveNtrip(ntripProfiles.toList())
    }

    fun saveFeatureCodes(lib: FeatureCodeLibrary) { featureCodes = lib; io.execute { store.saveCodes(lib) } }

    fun saveCoordSystem(cs: CoordinateSystem) {
        store.saveCoordSystem(cs)
        val i = userCoordSystems.indexOfFirst { it.name == cs.name }
        if (i >= 0) userCoordSystems[i] = cs else userCoordSystems.add(cs)
    }

    fun deleteCoordSystem(name: String) { store.deleteCoordSystem(name); userCoordSystems.removeAll { it.name == name } }

    // ---------------- antenna ----------------
    fun resetAntennaDefaults() {
        antennaHeightText = fmtNum(unit.fromMeters(activeStyle.defaultAntennaHeight), 3)
        antennaMethod = activeStyle.defaultHeightMethod
    }

    /** Validates the entered antenna height and pushes it to the live ground-position calculation. */
    fun applyAntenna() {
        val h = antennaHeightText.toDoubleOrNull()
        if (h == null) { antennaError = "Enter the antenna height"; return }
        try {
            val arp = activeDevice.antenna.arpHeight(unit.toMeters(h), antennaMethod)
            engine?.liveArpHeight = arp
            antennaError = null
        } catch (e: IllegalArgumentException) {
            antennaError = e.message
        }
    }

    /** Antenna height as entered, in metres (what [SurveyEngine] expects). */
    fun antennaMeasuredMetres(): Double? = antennaHeightText.toDoubleOrNull()?.let { unit.toMeters(it) }

    // ---------------- jobs ----------------
    /** The New job screen's draft lives here so the coordinate system picker can be opened and closed without losing it. */
    /** Project (folder) whose jobs are listed and where new jobs are created; "" is the unfiled jobs folder. */
    var project by mutableStateOf("")
    /** Which Cogo function is open; set by the Cogo flyout in the main menu. */
    var cogoTab by mutableIntStateOf(0)
    var newJobName by mutableStateOf("")
    var newJobDescription by mutableStateOf("")
    var newJobSystem by mutableStateOf(CoordinateSystem.utm(18))

    fun beginNewJob() {
        newJobName = ""; newJobDescription = ""
        val s = snapshot
        newJobSystem = if (s != null && s.hasPosition) CoordinateSystem.utm(TransverseMercator.utmZoneFor(s.latDeg, s.lonDeg), s.latDeg < 0) else job?.coordinateSystem?.copy(localization = null, ground = null) ?: CoordinateSystem.utm(18)
    }

    fun createJob(name: String, cs: CoordinateSystem, description: String): String? {
        val n = name.trim()
        if (n.isEmpty()) return "Enter a job name"
        val f = store.jobFile(n, project)
        if (f.exists()) return "A job named '$n' already exists"
        val j = Job(n, cs, description, operator = config.operatorName)
        j.styleId = activeStyle.id
        job = j; jobFile = f
        pointsRev++
        store.atomicWrite(f, JobJson.toJson(j))
        updateConfig { it.copy(lastJobFile = store.relPath(f)) }
        resetAntennaDefaults()
        rebuildEngine()
        return null
    }

    /** Opens a job file. Returns warnings (for example a missing geoid grid). */
    fun openJob(f: File): List<String> {
        val (j, warnings) = store.loadJob(f)
        stopContinuous(); engine?.cancelMeasure(); progress = null; duplicateRequest = null
        job = j; jobFile = f
        project = if (f.parentFile == store.jobsDir) "" else f.parentFile?.name ?: ""
        designFiles = store.loadDesign(f)
        pointsRev++
        updateConfig { it.copy(lastJobFile = store.relPath(f)) }
        resetAntennaDefaults()
        rebuildEngine()
        warnings.firstOrNull()?.let { message = it }
        return warnings
    }

    fun importJobText(text: String): String? = try {
        val (j, _) = store.loadJobText(text)
        var f = store.jobFile(j.name, project); var n = 2
        while (f.exists()) { f = store.jobFile("${j.name} ($n)", project); n++ }
        store.atomicWrite(f, text)
        openJob(f); null
    } catch (e: Exception) { "Not a valid OpenField job: ${e.message}" }

    fun deleteJob(f: File) {
        if (f == jobFile) { job = null; jobFile = null; engine = null; live = null; updateConfig { it.copy(lastJobFile = "") } }
        f.delete(); store.deleteDesign(f)
        pointsRev++
    }

    fun closeJob() { designFiles = emptyList(); stopContinuous(); engine?.cancelMeasure(); progress = null; duplicateRequest = null; job = null; jobFile = null; engine = null; live = null; updateConfig { it.copy(lastJobFile = "") } }

    private fun persistJob() {
        val j = job ?: return; val f = jobFile ?: return
        val text = JobJson.toJson(j)       // serialised on the main thread so it cannot race with edits
        io.execute { store.atomicWrite(f, text) }
    }

    val openJobFile: File? get() = jobFile
    fun deleteProject(d: File) { if (jobFile?.parentFile == d) closeJob(); d.deleteRecursively(); pointsRev++ }

    /** Saves the job properties edited on the Job properties screen. */
    fun updateJobInfo(description: String, operator: String) { val j = job ?: return; j.description = description; j.operator = operator; pointsRev++; persistJob() }

    fun deletePoint(name: String) { if (job?.remove(name) == true) { pointsRev++; persistJob() } }

    fun updatePoint(p: SurveyPoint) { job?.replacePosition(p); pointsRev++; persistJob() }

    /** Deletes one stored observation of a point; [index] is its position in the job's records for that name. */
    fun deleteObservation(name: String, index: Int) { if (job?.removeRecord(name, index) == true) { pointsRev++; persistJob() } }

    /** A finished measurement whose name already exists, waiting for Store another / Average / Store as check / Overwrite. */
    var duplicateRequest by mutableStateOf<DuplicateRequest?>(null)
        private set

    fun resolveDuplicate(action: DuplicateAction?) {
        duplicateRequest = null
        engine?.resolveDuplicate(action)
    }

    fun addLine(l: DesignLine) { job?.lines?.add(l); pointsRev++; persistJob() }
    fun addAlignment(a: Alignment) { job?.alignments?.add(a); pointsRev++; persistJob() }
    fun deleteAlignment(a: Alignment) { job?.alignments?.remove(a); pointsRev++; persistJob() }
    // ---------------- design files and the map ----------------
    var designFiles by mutableStateOf<List<DesignFile>>(emptyList())
    var showPoints by mutableStateOf(true)
    var showLinework by mutableStateOf(true)
    var showDesignLines by mutableStateOf(true)
    var showDesignFiles by mutableStateOf(true)
    var snapMode by mutableStateOf(SnapMode.POINTS)

    private fun persistDesign() { val f = jobFile ?: return; val list = designFiles; io.execute { store.saveDesign(f, list) } }

    /** Reads a DXF or LandXML file into the job's design files. [fileUnit] only matters for DXF, which carries no units of its own. */
    fun importDesignFile(fileName: String, text: String, fileUnit: LinearUnit): String {
        val j = job ?: return "Open a job first"
        val base = fileName.substringBeforeLast('.').ifEmpty { fileName }
        return try {
            val isXml = fileName.endsWith(".xml", true) || fileName.endsWith(".landxml", true) || text.trimStart().startsWith("<")
            val r = if (isXml) LandXmlReader.read(text, base, j.coordinateSystem.unit)
                    else DxfReader.read(text, base, fileUnit.metersPerUnit / j.coordinateSystem.unit.metersPerUnit)
            if (r.file.pointCount == 0 && r.file.pathCount == 0) return "Nothing usable found in $fileName. " + r.warnings.joinToString(" ")
            designFiles = designFiles.filter { it.name != r.file.name } + r.file
            persistDesign(); pointsRev++
            "Linked $fileName: ${r.file.pointCount} point(s), ${r.file.pathCount} line(s) on ${r.file.layers.size} layer(s)." + if (r.warnings.isNotEmpty()) " " + r.warnings.joinToString(" ") else ""
        } catch (e: Exception) { "Could not read $fileName: ${e.message}" }
    }
    fun removeDesignFile(f: DesignFile) { designFiles = designFiles - f; persistDesign(); pointsRev++ }
    fun setLayerVisible(l: DesignLayer, v: Boolean) { l.visible = v; designFiles = designFiles.toList(); persistDesign(); pointsRev++ }
    /** Copies a file's points into the job as design points (names already in the job are skipped). */
    fun importDesignPointsToJob(f: DesignFile): String {
        val pts = f.layers.flatMap { it.points }.map { SurveyPoint(name = it.name, code = it.code.ifEmpty { "" }, kind = PointKind.DESIGN, method = MeasureMethod.IMPORTED, e = it.e, n = it.n, z = it.z) }
        val (added, skipped) = addImportedPoints(pts)
        return "Added $added point(s) to the job" + if (skipped > 0) ", skipped $skipped whose names are already used" else ""
    }

    fun mapPoints(): List<SurveyPoint> = if (showPoints) job?.points ?: emptyList() else emptyList()

    /** Design points on visible layers, as stakeable points. Names that clash with the job or each other get a suffix. */
    fun designPointsForStake(): List<SurveyPoint> {
        if (!showDesignFiles) return emptyList()
        val used = HashSet<String>(job?.points?.map { it.name } ?: emptyList())
        val out = ArrayList<SurveyPoint>()
        for (f in designFiles) for (l in f.layers) if (l.visible) for (p in l.points) {
            var name = p.name; var k = 2
            while (!used.add(name)) { name = "${p.name} (${k++})" }
            out.add(SurveyPoint(name = name, code = p.code, kind = PointKind.DESIGN, method = MeasureMethod.IMPORTED, e = p.e, n = p.n, z = p.z))
        }
        return out
    }
    fun stakeablePoints(): List<SurveyPoint> = (job?.points ?: emptyList()) + designPointsForStake()

    fun designMarkers(): List<MapMarker> = designPointsForStake().map { MapMarker(it.name, it.e, it.n, it.z, it.code) }

    /** Paths from visible design-file layers as alignments named "file: path". */
    fun designAlignments(): List<Alignment> {
        if (!showDesignFiles) return emptyList()
        return designFiles.flatMap { f -> f.layers.filter { it.visible }.flatMap { l -> l.paths.map { p -> Alignment("${f.name}: ${p.name}", p.alignment.segments, p.alignment.startStation, p.alignment.z1, p.alignment.z2) } } }
    }
    fun stakeAlignments(): List<Alignment> = (job?.alignments ?: emptyList()) + (job?.lines?.map { Alignment.fromLine(it) } ?: emptyList()) + designAlignments()
    fun findAlignment(name: String): Alignment? = stakeAlignments().firstOrNull { it.name == name }

    private fun sample(a: Alignment): List<Pair<Double, Double>> {
        val pts = ArrayList<Pair<Double, Double>>(); var acc = 0.0
        for (seg in a.segments) {
            val steps = if (seg is ArcSegment) maxOf(4, (Math.toDegrees(Math.abs(seg.sweepRad)) / 3).toInt()) else 1
            for (i in 0..steps) { if (i == 0 && pts.isNotEmpty()) continue; pts.add(a.pointAt(a.startStation + acc + seg.length * i / steps, 0.0)) }
            acc += seg.length
        }
        return pts
    }
    /** Every line the map shows: job lines, alignments, and design-file paths (in grey-blue). */
    fun mapPaths(): List<MapPath> {
        val j = job ?: return emptyList()
        val out = ArrayList<MapPath>()
        if (showDesignLines) {
            j.lines.forEach { out.add(MapPath(it.name, listOf(it.e1 to it.n1, it.e2 to it.n2))) }
            j.alignments.forEach { out.add(MapPath(it.name, sample(it))) }
        }
        designAlignments().forEach { out.add(MapPath(it.name, sample(it), "#5C7A99")) }
        return out
    }

    // presets so a tap on the map can open stake out or measure already aimed at what was picked
    var stakePresetPoint: SurveyPoint? = null
    var stakePresetPath: String? = null
    var stakePresetStation: Double? = null
    var measurePresetName: String? = null
    fun takeStakePresetPoint(): SurveyPoint? = stakePresetPoint.also { stakePresetPoint = null }
    fun takeStakePresetPath(): String? = stakePresetPath.also { stakePresetPath = null }
    fun takeStakePresetStation(): Double? = stakePresetStation.also { stakePresetStation = null }
    fun takeMeasurePreset(): String? = measurePresetName.also { measurePresetName = null }

    /** Adds a design (construction) point at a map location, named from the job's counter. */
    fun addConstructionPoint(e: Double, n: Double, z: Double): String {
        val j = job ?: return "Open a job first"
        val name = j.freeName()
        j.store(SurveyPoint(name = name, code = "CONSTR", kind = PointKind.DESIGN, method = MeasureMethod.KEYED_IN, e = e, n = n, z = z), DuplicateAction.STORE_ANOTHER)
        pointsRev++; persistJob()
        return "Added design point $name"
    }

    fun mapAction(action: MapAction, hit: MapHit) {
        val j = job ?: return
        when (action) {
            MapAction.ADD_POINT -> message = addConstructionPoint(hit.e, hit.n, hit.z ?: 0.0)
            MapAction.MEASURE -> { measurePresetName = hit.name; go(Feature.MEASURE_TOPO) }
            MapAction.STAKE -> when (hit.kind) {
                HitKind.JOB_POINT, HitKind.DESIGN_POINT -> {
                    stakePresetPoint = j.find(hit.name)?.takeIf { hit.kind == HitKind.JOB_POINT } ?: SurveyPoint(name = hit.name, code = hit.code, kind = PointKind.DESIGN, e = hit.e, n = hit.n, z = hit.z ?: 0.0)
                    go(Feature.STAKE_POINTS)
                }
                HitKind.VERTEX, HitKind.ON_LINE -> {
                    val al = hit.path?.let { findAlignment(it) }
                    if (al == null) { message = "Linework from point codes cannot be staked. Stake its points instead." }
                    else { stakePresetPath = al.name; stakePresetStation = al.locate(hit.e, hit.n, null).station; go(Feature.STAKE_LINES) }
                }
                HitKind.FREE -> { stakePresetPoint = SurveyPoint(name = "Map location", e = hit.e, n = hit.n, z = hit.z ?: 0.0); go(Feature.STAKE_POINTS) }
            }
        }
    }

    private var lwKey: Triple<Int, Int, Int>? = null
    private var lwCache: List<Pair<String, List<Pair<Double, Double>>>> = emptyList()
    /** Linework built from point codes as (colour, vertices) for the map; recalculated only when points or codes change. */
    fun lineworkPaths(): List<Pair<String, List<Pair<Double, Double>>>> {
        val j = job ?: return emptyList()
        if (!showLinework) return emptyList()
        val key = Triple(pointsRev, System.identityHashCode(featureCodes), System.identityHashCode(j))
        if (key != lwKey) {
            lwKey = key
            val byName = j.points.associateBy { it.name }
            lwCache = Linework.build(j.points, featureCodes).map { ls ->
                val pts = ls.pointNames.mapNotNull { byName[it] }.map { it.e to it.n }
                (featureCodes.find(ls.feature)?.colorHex ?: "#37474F") to (if (ls.closed && pts.isNotEmpty()) pts + pts.first() else pts)
            }
        }
        return lwCache
    }

    /** Merges codes from a CSV feature library into the current one (same code = replaced). Returns a message. */
    fun importFeatureCodesCsv(text: String): String {
        val (codes, errors) = FeatureLibraryCsv.parse(text)
        if (codes.isEmpty()) return errors.firstOrNull() ?: "No codes found"
        val keep = featureCodes.codes.filter { old -> codes.none { it.code.equals(old.code, true) } }
        saveFeatureCodes(FeatureCodeLibrary((keep + codes).sortedBy { it.code }))
        return "Imported ${codes.size} code(s)" + if (errors.isNotEmpty()) ". ${errors.size} row(s) skipped or adjusted: ${errors.first()}" else ""
    }

    /** Alignments sampled into polylines (arcs every few degrees) for drawing on the map. */
    fun designPaths(): List<List<Pair<Double, Double>>> = job?.alignments?.map { a ->
        val pts = ArrayList<Pair<Double, Double>>()
        var acc = 0.0
        for (seg in a.segments) {
            val steps = if (seg is ArcSegment) maxOf(4, (Math.toDegrees(Math.abs(seg.sweepRad)) / 3).toInt()) else 1
            for (i in 0..steps) { if (i == 0 && pts.isNotEmpty()) continue; pts.add(a.pointAt(a.startStation + acc + seg.length * i / steps, 0.0)) }
            acc += seg.length
        }
        pts
    } ?: emptyList()

    /** What a stake-out measurement is aimed at, so the stored point can be compared with the design in the report. */
    data class StakeTarget(val name: String, val e: Double, val n: Double, val z: Double?, val station: Double? = null, val offset: Double? = null)
    private var pendingStake: StakeTarget? = null
    fun storeAsStaked(t: StakeTarget) {
        val h = antennaMeasuredMetres()
        if (h == null) { message = "Enter the antenna height"; return }
        pendingStake = t
        val err = startMeasure(MeasureSpec(null, "STAKED", MeasureMethod.TOPO, null, h, antennaMethod, "Staked ${t.name}"))
        if (err != null) { pendingStake = null; message = err }
    }

    fun deleteLine(l: DesignLine) { job?.lines?.remove(l); pointsRev++; persistJob() }

    /**
     * Switches the job to a new coordinate system and re-derives every GNSS-measured point from its stored geodetic position,
     * so numbers stay consistent. Typed-in and imported points keep their numeric coordinates. Returns the count recomputed.
     */
    fun applyCoordinateSystem(cs: CoordinateSystem): Int {
        val j = job ?: return 0
        j.coordinateSystem = cs
        var n = 0
        // every observation is re-derived, not just each point's position
        j.transformAll { p ->
            val derived = p.method == MeasureMethod.TOPO || p.method == MeasureMethod.OBSERVED_CONTROL || p.method == MeasureMethod.CONTINUOUS || p.method == MeasureMethod.AVERAGED
            val lat = p.latDeg; val lon = p.lonDeg; val h = p.ellipsoidalHeight
            if (derived && lat != null && lon != null && h != null) {
                val g = cs.toLocal(LatLonH(lat, lon, h))
                n++; p.copy(e = g.e, n = g.n, z = g.z)
            } else p
        }
        pointsRev++
        persistJob()
        resetAntennaDefaults()
        rebuildEngine()
        return n
    }

    /** Bulk-adds imported points, skipping names that already exist. Returns (added, skipped). */
    fun addImportedPoints(points: List<SurveyPoint>): Pair<Int, Int> {
        val j = job ?: return 0 to points.size
        var added = 0; var skipped = 0
        for (p in points) { if (j.has(p.name)) skipped++ else { j.add(p); added++ } }
        pointsRev++; persistJob()
        return added to skipped
    }

    fun importCsv(text: String, format: CsvFormat, source: LinearUnit, kind: PointKind): String {
        val j = job ?: return "Open a job first"
        val r = CsvIO.import(text, format, j.coordinateSystem.unit, source, kind)
        val (added, skipped) = addImportedPoints(r.points)
        return buildString {
            append("Imported $added point(s)")
            if (skipped > 0) append(", skipped $skipped with names already in the job")
            if (r.errors.isNotEmpty()) append(". ${r.errors.size} line(s) could not be read: ${r.errors.take(3).joinToString("; ")}")
        }
    }

    // ---------------- engine ----------------
    private val surveyListener = object : SurveyListener {
        override fun onLive(p: LivePosition) { live = p }
        override fun onProgress(p: MeasureProgress) { progress = p }
        override fun onPointStored(point: SurveyPoint) {
            pendingStake?.let { t ->
                if (point.code == "STAKED") { job?.stakeRecords?.add(StakeRecord(t.name, t.e, t.n, t.z, point.name, point.e, point.n, point.z, t.station, t.offset, point.timestampMillis)); pendingStake = null }
            }
            pointsRev++; progress = null; persistJob()
            val pos = job?.find(point.name)
            message = when {
                point.classification == Classification.CHECK && pos != null -> {
                    val d = PositionDifference.between(pos, point)
                    "Stored check of ${point.name}: dH ${fmtDist(d.horizontal)}, dV ${fmtDist(d.dz)} ${unit.abbr()}"
                }
                point.method == MeasureMethod.AVERAGED -> "Averaged ${point.name} from ${job?.recordsOf(point.name)?.count { !it.deleted && it.classification == Classification.NORMAL && it.method != MeasureMethod.AVERAGED } ?: 0} observations"
                else -> "Stored ${point.name}"
            }
        }
        override fun onDuplicate(request: DuplicateRequest) { progress = null; duplicateRequest = request }
        override fun onMessage(text: String) { message = text; if (engine?.isMeasuring != true) progress = null }
    }

    private fun rebuildEngine() {
        duplicateRequest = null
        val j = job
        if (j == null) { engine = null; live = null; return }
        val e = SurveyEngine(j, activeStyle, activeDevice.antenna, activeDevice.id, surveyListener)
        engine = e
        applyAntenna()
        snapshot?.let { e.onSnapshot(it); live = e.live }
    }

    private fun refreshEngineSettings() {
        val e = engine ?: return
        e.style = activeStyle; e.antenna = activeDevice.antenna; e.deviceId = activeDevice.id
        applyAntenna()
    }

    fun startMeasure(spec: MeasureSpec): String? {
        val e = engine ?: return "Open a job first"
        if (e.isMeasuring) return "A measurement is already running"
        return try { e.startMeasure(spec); null } catch (ex: IllegalArgumentException) { ex.message } catch (ex: IllegalStateException) { ex.message }
    }

    fun finishMeasureEarly() { engine?.finishMeasureEarly() }
    fun cancelMeasure() { pendingStake = null; engine?.cancelMeasure(); progress = null; duplicateRequest = null }

    fun startContinuous(code: String): String? {
        val e = engine ?: return "Open a job first"
        val h = antennaMeasuredMetres() ?: return "Enter the antenna height"
        return try { e.startContinuous(code, h, antennaMethod); continuousOn = true; null } catch (ex: IllegalArgumentException) { ex.message }
    }

    fun stopContinuous() { engine?.stopContinuous(); continuousOn = false }

    fun keyIn(name: String?, code: String, e: Double, n: Double, z: Double, kind: PointKind = PointKind.KEYED_IN, note: String = ""): String? {
        val eng = engine ?: return "Open a job first"
        return try { eng.keyIn(name, code, e, n, z, kind, note); null } catch (ex: DuplicatePointException) { ex.message }
    }

    // ---------------- base receiver (second link) and receiver commands ----------------
    var baseConnection by mutableStateOf(ConnectionState.DISCONNECTED)
    var baseConnectionMessage by mutableStateOf<String?>(null)
    var baseSnapshot by mutableStateOf<GnssSnapshot?>(null)
    var baseRxBytes by mutableLongStateOf(0L)
    var baseRxTail by mutableStateOf(ByteArray(0))
    val baseLog = mutableStateListOf<String>()
    val roverLog = mutableStateListOf<String>()
    @Volatile private var baseSession: ReceiverSession? = null
    /** Set after "Start base" in averaging mode: the base position is stored in the job once the receiver reports its fixed position. */
    var basePendingId by mutableStateOf<String?>(null)

    /** After a command is sent, text lines that come back (command replies and ASCII logs such as #VERSIONA) are copied into the console log. */
    private class ReplyCapture { @Volatile var until = 0L; val sb = StringBuilder() }
    private val roverCapture = ReplyCapture()
    private val baseCapture = ReplyCapture()
    private fun captureReplies(c: ReplyCapture, log: MutableList<String>, buf: ByteArray, len: Int) {
        if (System.currentTimeMillis() > c.until) { c.sb.setLength(0); return }
        val lines = ArrayList<String>()
        for (i in 0 until len) {
            val b = buf[i].toInt() and 0xFF
            if (b == 10 || b == 13) {
                if (c.sb.isNotEmpty()) { lines.add(c.sb.toString()); c.sb.setLength(0) }
            } else if (b in 32..126) { if (c.sb.length < 600) c.sb.append(b.toChar()) }
            else if (c.sb.isNotEmpty()) c.sb.append('\u0000')
        }
        for (l in lines) {
            val t = l.trim()
            if (t.contains('\u0000') || t.length < 4) continue
            if (t.startsWith("\$command", true) || t.startsWith("#") || t.startsWith("<") || t.contains("response", true)) main.post { addLog(log, "< " + t.take(300)) }
        }
    }

    private fun addLog(log: MutableList<String>, line: String) { log.add(line); while (log.size > 80) log.removeAt(0) }

    private val baseListener = object : ReceiverListener {
        override fun onState(state: ConnectionState, message: String?) { main.post { baseConnection = state; baseConnectionMessage = message } }
        override fun onSnapshot(snapshot: GnssSnapshot) { main.post { baseSnapshot = snapshot; checkBaseAveraged(snapshot) } }
        override fun onRxStats(totalBytes: Long, tail: ByteArray) { main.post { baseRxBytes = totalBytes; baseRxTail = tail } }
        override fun onRxData(buf: ByteArray, len: Int) { captureReplies(baseCapture, baseLog, buf, len) }
        override fun onRawLine(line: String) { if (line.startsWith("# ")) main.post { addLog(baseLog, line) } }
    }

    private fun checkBaseAveraged(s: GnssSnapshot) {
        val id = basePendingId ?: return
        val j = job
        if (s.solution != SolutionType.MANUAL || !s.hasPosition) return
        basePendingId = null
        if (j == null) { message = "Base position fixed, but no job is open to store it. Open a job and use \"Use base position now\"."; return }
        j.setBase(id, s.latDeg, s.lonDeg, s.ellipsoidalHeight); pointsRev++; persistJob()
        message = "Base position stored: ${fmtNum(s.latDeg, 9)}, ${fmtNum(s.lonDeg, 9)}, ${fmtNum(s.ellipsoidalHeight, 3)}"
    }

    fun connectBase() {
        if (baseSession != null) return
        val dev = baseDevice
        val transport: Transport = when (dev.connection) {
            ConnectionType.BLUETOOTH_SPP -> BluetoothTransport(appContext, dev.address)
            ConnectionType.TCP -> TcpTransport(dev.address, dev.port)
            else -> { message = "The base must be a Bluetooth or TCP receiver"; return }
        }
        val driver = try { dev.createDriver({ RhinoRuntime() }, { store.readDriver(it) }) } catch (e: Exception) { message = e.message ?: "Could not start the base driver"; return }
        val s = ReceiverSession(transport, driver, baseListener, autoReconnect = true)
        baseSession = s
        s.start()
    }

    fun disconnectBase() {
        baseSession?.stop(); baseSession = null
        baseConnection = ConnectionState.DISCONNECTED; baseConnectionMessage = null; baseSnapshot = null
    }

    /** Sends ASCII command lines to the base or the rover, one every 250 ms. Replies arrive in the receiver log. */
    fun sendReceiverCommands(toBase: Boolean, commands: List<String>) {
        val s = (if (toBase) baseSession else session)
        val log = if (toBase) baseLog else roverLog
        (if (toBase) baseCapture else roverCapture).until = System.currentTimeMillis() + 5000L + commands.size * 300L
        if (s == null) { message = "Connect the ${if (toBase) "base" else "rover"} first"; return }
        Thread {
            for (c in commands) {
                val ok = s.write((c.trim() + "\r\n").toByteArray(Charsets.US_ASCII))
                main.post { addLog(log, "> " + c.trim() + if (ok) "" else "   (not sent: link is down)") }
                try { Thread.sleep(250) } catch (_: InterruptedException) { break }
            }
        }.also { it.isDaemon = true }.start()
    }

    /** Start the base on a known point. The marker height plus antenna height is the reference point height the base transmits. */
    fun startBaseKnown(id: String, latDeg: Double, lonDeg: Double, markerHeight: Double, antennaHeight: Double, port: String): String? {
        val arp = markerHeight + antennaHeight
        val cmds = try { UnicoreCommands.startBaseKnown(latDeg, lonDeg, arp, port) } catch (e: IllegalArgumentException) { return e.message }
        sendReceiverCommands(true, cmds)
        basePendingId = null
        val j = job
        if (j != null) { j.setBase(id.ifBlank { "BASE" }, latDeg, lonDeg, arp); pointsRev++; persistJob() }
        return if (j == null) "Base started, but no job is open, so its position was not stored for vectors." else null
    }

    fun startBaseAverage(id: String, seconds: Int, hAcc: Double, vAcc: Double, port: String): String? {
        val cmds = try { UnicoreCommands.startBaseAverage(seconds, hAcc, vAcc, port) } catch (e: IllegalArgumentException) { return e.message }
        sendReceiverCommands(true, cmds)
        basePendingId = id.ifBlank { "BASE" }
        return null
    }

    fun stopBase() { sendReceiverCommands(true, UnicoreCommands.stopBase()); basePendingId = null }

    /** Stores the base receiver's current position (ellipsoidal) as the job's base position. */
    fun useBasePositionNow(id: String): String? {
        val s = baseSnapshot?.takeIf { it.hasPosition } ?: return "The base has no position yet"
        val j = job ?: return "Open a job first"
        j.setBase(id.ifBlank { "BASE" }, s.latDeg, s.lonDeg, s.ellipsoidalHeight); pointsRev++; persistJob()
        return null
    }

    // ---------------- receiver ----------------
    private val rxListener = object : ReceiverListener {
        override fun onState(state: ConnectionState, message: String?) { main.post { connection = state; connectionMessage = message } }
        override fun onSnapshot(snapshot: GnssSnapshot) { lastSnap = snapshot; main.post { handleSnapshot(snapshot) } }
        override fun onRxStats(totalBytes: Long, tail: ByteArray) { main.post { rxBytes = totalBytes; rxTail = tail } }
        override fun onRxData(buf: ByteArray, len: Int) { captureReplies(roverCapture, roverLog, buf, len) }
        override fun onRawLine(line: String) {
            if (line.startsWith("# unicore")) main.post { driverNote = line.removePrefix("# ") }
            if (consoleOn) main.post { console.add(line); while (console.size > 150) console.removeAt(0) }
        }
    }

    private fun handleSnapshot(s: GnssSnapshot) {
        snapshot = s
        val speed = s.speedMps
        if (speed != null && speed >= 0.3 && s.courseDeg != null) headingDeg = s.courseDeg
        val e = engine
        if (e == null) { live = null; return }
        try {
            e.onSnapshot(s); live = e.live
        } catch (ex: IllegalArgumentException) {
            // A geoid grid that does not cover the receiver's position: say so instead of showing a wrong height.
            live = null
            val text = ex.message ?: "Position is outside the geoid grid"
            if (message != text) message = "$text. Install a geoid grid that covers this area (Coordinate systems)."
        }
    }

    fun connect() {
        if (session != null) return
        val dev = activeDevice
        console.clear()
        val transport: Transport = when (dev.connection) {
            ConnectionType.BLUETOOTH_SPP -> BluetoothTransport(appContext, dev.address)
            ConnectionType.TCP -> TcpTransport(dev.address, dev.port)
            ConnectionType.SIMULATOR -> {
                val o = simOrigin(job?.coordinateSystem)
                val sim = NmeaSimulator(o.first, o.second, 30.0, geoidSep = -34.0)
                simulator = sim
                StreamTransport(sim.asStream(1.0), ByteArrayOutputStream(), "Simulator")
            }
            ConnectionType.USB_SERIAL -> {
                message = "USB serial is not included in this build. Use Bluetooth or TCP, or add a USB Transport (see docs/DEVICE_PROFILES.md)."
                return
            }
        }
        val driver = try {
            dev.createDriver({ RhinoRuntime() }, { store.readDriver(it) })
        } catch (e: Exception) { message = e.message ?: "Could not start the receiver driver"; simulator = null; return }
        rtcmBase.reset()
        val s = ReceiverSession(transport, driver, rxListener, autoReconnect = dev.connection != ConnectionType.SIMULATOR, baseProvider = { rtcmBase.base ?: job?.baseStation() })
        session = s
        s.start()
    }

    fun disconnect() {
        session?.stop(); session = null; simulator = null
        connection = ConnectionState.DISCONNECTED; connectionMessage = null
        snapshot = null; lastSnap = null; live = null
    }

    fun setSimulatorQuality(q: Int) { simulator?.quality = q }

    /** Puts the simulated receiver inside the job's coordinate system so demo points land where the plan view expects. */
    private fun simOrigin(cs: CoordinateSystem?): Pair<Double, Double> = when (val p = cs?.projection) {
        is TransverseMercator -> (if (p.lat0Deg != 0.0) p.lat0Deg else 40.0) to (p.lon0Deg + 0.05)
        is LambertConic2SP -> p.lat0Deg to p.lon0Deg
        else -> 40.74844 to -73.985664
    }

    // ---------------- real-time corrections ----------------
    /** Reference-station position decoded from RTCM 1005/1006 in the correction stream; used to form RTK vectors. */
    private val rtcmBase = RtcmBaseTracker()
    val baseStation: BasePosition? get() = rtcmBase.base ?: job?.baseStation()
    val baseFromRtcm: Boolean get() = rtcmBase.base != null
    fun setJobBase(id: String, latDeg: Double, lonDeg: Double, height: Double) { job?.setBase(id, latDeg, lonDeg, height); pointsRev++; persistJob() }
    fun clearJobBase() { job?.clearBase(); pointsRev++; persistJob() }

    fun startNtrip() {
        val p = activeNtrip ?: run { message = "Choose a real-time connection first (Real-time connection screen)"; return }
        stopNtrip()
        rtcmBase.reset()
        val accepts = activeDevice.acceptsRtcm
        val c = NtripClient(p)
        c.setGgaProvider { ggaNow() }
        ntrip = c
        ntripBytes = 0
        c.start(object : NtripListener {
            override fun onData(buf: ByteArray, len: Int) { rtcmBase.feed(buf, len); if (accepts) session?.write(buf, len) }
            override fun onState(state: NtripState, message: String?) { main.post { ntripState = state; ntripMessage = message } }
            override fun onStats(bytesReceived: Long) { main.post { ntripBytes = bytesReceived } }
        })
    }

    fun stopNtrip() { ntrip?.stop(); ntrip = null; ntripState = NtripState.IDLE; ntripMessage = null }

    private fun ggaNow(): String? {
        val s = lastSnap ?: return null
        if (!s.hasPosition) return null
        val q = when (s.solution) {
            SolutionType.RTK_FIXED -> 4; SolutionType.RTK_FLOAT -> 5; SolutionType.DGPS -> 2; SolutionType.PPS -> 3
            SolutionType.AUTONOMOUS -> 1; else -> 0
        }
        return NtripClient.ggaFor(s.latDeg, s.lonDeg, s.altMsl, s.geoidSep, s.utcSeconds ?: 0.0, s.satellitesUsed, q, s.hdop ?: 1.0)
    }

    fun fetchSourcetable(p: NtripProfile, onResult: (Result<List<Mountpoint>>) -> Unit) {
        net.execute {
            val r = runCatching { NtripClient(p).fetchSourcetable() }
            main.post { onResult(r) }
        }
    }

    // ---------------- formatting helpers shared by screens ----------------
    fun angleFormat(): AngleFormat = AngleFormat.entries.firstOrNull { it.name == config.angleFormat } ?: AngleFormat.DMS
    fun fmtAngle(deg: Double): String = Angles.format(deg, angleFormat(), 4)
    fun fmtDist(v: Double): String = fmtNum(v, config.distanceDecimals)
}

/** How a map + form screen divides the display. */
enum class MapMode { SPLIT, MAP, FORM }
