package com.dokkerhealth.obd.viewmodel

import android.app.Application
import android.content.Context
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.dokkerhealth.obd.bluetooth.ReadOnlyElm327Manager
import com.dokkerhealth.obd.data.HealthReportManager
import com.dokkerhealth.obd.location.GpsMotionTracker
import com.dokkerhealth.obd.model.BluetoothDeviceItem
import com.dokkerhealth.obd.model.ConnectionState
import com.dokkerhealth.obd.model.EcuDtcResult
import com.dokkerhealth.obd.model.GpsMotionSample
import com.dokkerhealth.obd.model.HealthSessionState
import com.dokkerhealth.obd.model.LiveTelemetrySnapshot
import com.dokkerhealth.obd.model.SavedHealthReport
import com.dokkerhealth.obd.model.StaticHealthSnapshot
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sin

class HealthViewModel(application: Application) : AndroidViewModel(application) {

    private val prefs = application.getSharedPreferences("dokker_health_prefs", Context.MODE_PRIVATE)
    private val btManager = ReadOnlyElm327Manager(application.applicationContext)
    private val gpsTracker = GpsMotionTracker(application.applicationContext)
    private val reportManager = HealthReportManager(application.applicationContext)

    private val _connectionState = MutableStateFlow(ConnectionState.DISCONNECTED)
    val connectionState: StateFlow<ConnectionState> = _connectionState.asStateFlow()

    private val _statusMessage = MutableStateFlow("Disconnected — Select Bluetooth OBD2 adapter")
    val statusMessage: StateFlow<String> = _statusMessage.asStateFlow()

    private val _connectedDeviceName = MutableStateFlow<String?>(null)
    val connectedDeviceName: StateFlow<String?> = _connectedDeviceName.asStateFlow()

    private val _pairedDevices = MutableStateFlow<List<BluetoothDeviceItem>>(emptyList())
    val pairedDevices: StateFlow<List<BluetoothDeviceItem>> = _pairedDevices.asStateFlow()

    private val _liveTelemetry = MutableStateFlow(LiveTelemetrySnapshot())
    val liveTelemetry: StateFlow<LiveTelemetrySnapshot> = _liveTelemetry.asStateFlow()

    val gpsMotion: StateFlow<GpsMotionSample> = gpsTracker.motionState

    private val _sessionState = MutableStateFlow(HealthSessionState())
    val sessionState: StateFlow<HealthSessionState> = _sessionState.asStateFlow()

    private val _recentReports = MutableStateFlow<List<SavedHealthReport>>(emptyList())
    val recentReports: StateFlow<List<SavedHealthReport>> = _recentReports.asStateFlow()

    private var pollingJob: Job? = null
    private var timerJob: Job? = null
    private var lastConnectedDevice: BluetoothDeviceItem? = null
    private var supportedMode01Pids: Set<Int> = emptySet()
    private var demoTick = 0.0

    init {
        refreshPairedDevices()
        refreshRecentReports()
    }

    fun refreshPairedDevices() {
        _pairedDevices.value = btManager.getPairedDevices()
    }

    fun refreshRecentReports() {
        viewModelScope.launch(Dispatchers.IO) {
            _recentReports.value = reportManager.listRecentReports()
        }
    }

    fun getLastSavedDeviceAddress(): String? = prefs.getString("last_bt_address", null)

    fun startGpsIfPermitted() {
        if (_connectionState.value != ConnectionState.DEMO_MODE) {
            gpsTracker.startTracking()
        }
    }

    fun connectToDevice(device: BluetoothDeviceItem) {
        pollingJob?.cancel()
        lastConnectedDevice = device
        viewModelScope.launch {
            _connectionState.value = ConnectionState.CONNECTING
            _connectedDeviceName.value = device.name
            _statusMessage.value = "Connecting to ${device.name} (${device.address})..."

            val res = btManager.connectAndInitialize(device.address)
            res.fold(
                onSuccess = { ver ->
                    prefs.edit().putString("last_bt_address", device.address).apply()
                    _connectionState.value = ConnectionState.CONNECTED
                    _statusMessage.value = "Connected ($ver) — Read-Only Mode Ready"
                    gpsTracker.startTracking()
                    _sessionState.update {
                        it.copy(statusNote = "Connected — Tap START to run Static ECU Scan & Test-Drive Log")
                    }
                    startLivePollingLoop()
                },
                onFailure = { err ->
                    _connectionState.value = ConnectionState.ERROR
                    _statusMessage.value = err.message ?: "Connection failed"
                }
            )
        }
    }

    fun startDemoMode() {
        pollingJob?.cancel()
        viewModelScope.launch {
            btManager.disconnect()
            gpsTracker.stopTracking()
            gpsTracker.resetCounters()
            demoTick = 0.0
            _connectionState.value = ConnectionState.DEMO_MODE
            _connectedDeviceName.value = "Simulated Dokker 1.5 dCi (8212/ABO)"
            _statusMessage.value = "Demo Mode — Simulating OBD2 + GPS Motion Profile"
            _sessionState.update {
                it.copy(statusNote = "Demo Mode — Tap START to preview Static Scan + GPS Drive Log + Gemini Share")
            }
            startDemoPollingLoop()
        }
    }

    fun disconnect() {
        if (_sessionState.value.isLogging) {
            stopHealthCheckAndSave()
        }
        pollingJob?.cancel()
        gpsTracker.stopTracking()
        viewModelScope.launch {
            btManager.disconnect()
            _connectionState.value = ConnectionState.DISCONNECTED
            _connectedDeviceName.value = null
            _statusMessage.value = "Disconnected"
            _sessionState.update {
                it.copy(
                    isReconnecting = false,
                    statusNote = "100% Read-Only • Connect OBD2 adapter to start car health check"
                )
            }
        }
    }

    /**
     * Runs Phase 1 (Static Multi-ECU Health Scan) and automatically starts Phase 2 (1 Hz OBD2 + GPS Test Drive Log).
     */
    fun startHealthCheckAndDriveLog() {
        val conn = _connectionState.value
        if (conn != ConnectionState.CONNECTED && conn != ConnectionState.DEMO_MODE) return
        if (_sessionState.value.isLogging || _sessionState.value.isScanningStatic) return

        viewModelScope.launch {
            _sessionState.update {
                it.copy(
                    isScanningStatic = true,
                    scanProgressText = "Phase 1/2: Reading Static ECU Health & Fault Logs...",
                    statusNote = "Keep ignition ON — scanning Engine, UCH, ABS, Cluster, EPS & Airbag (read-only)...",
                    endSnapshot = null,
                    eventHistory = emptyList(),
                    lastEventLabel = null,
                    minVoltageV = null,
                    maxCoolantC = null,
                    maxBoostBar = null,
                    maxRailBar = null
                )
            }

            if (conn == ConnectionState.CONNECTED) {
                gpsTracker.startTracking()
            } else {
                gpsTracker.resetCounters()
            }

            val startSnap = withContext(Dispatchers.IO) {
                if (conn == ConnectionState.CONNECTED) {
                    runCatching {
                        btManager.runStaticHealthScan(
                            phase = "START",
                            includeSecondaryEcus = true,
                            onProgress = { msg ->
                                _sessionState.update { it.copy(scanProgressText = msg) }
                            }
                        )
                    }.getOrNull()
                } else {
                    _sessionState.update { it.copy(scanProgressText = "Demo: Scanning 6 Dokker ECUs (Read-Only)...") }
                    delay(650L)
                    buildDemoStaticSnapshot("START", 12.45, 11.4)
                }
            }

            if (startSnap != null && startSnap.supportedMode01Pids.isNotEmpty()) {
                supportedMode01Pids = startSnap.supportedMode01Pids
            }

            val fileName = withContext(Dispatchers.IO) {
                reportManager.startSession(startSnap)
            }

            val nowMs = System.currentTimeMillis()
            _sessionState.update {
                it.copy(
                    isScanningStatic = false,
                    scanProgressText = "",
                    isLogging = true,
                    activeFileName = fileName,
                    startedAtMs = nowMs,
                    elapsedSeconds = 0L,
                    sampleCount = 0,
                    startSnapshot = startSnap,
                    minVoltageV = startSnap?.restingVoltageV,
                    statusNote = "Phase 2/2: Recording OBD2 + GPS Motion Profile (~1 Hz) — Start driving!"
                )
            }

            timerJob?.cancel()
            timerJob = viewModelScope.launch {
                while (isActive && _sessionState.value.isLogging) {
                    val sec = ((System.currentTimeMillis() - nowMs).coerceAtLeast(0L)) / 1000L
                    _sessionState.update { it.copy(elapsedSeconds = sec) }
                    delay(1000L)
                }
            }
        }
    }

    fun markDriveEvent(code: String, label: String) {
        if (!_sessionState.value.isLogging) return
        viewModelScope.launch(Dispatchers.IO) {
            val rec = reportManager.recordEvent(code, label)
            val rows = reportManager.appendRow(_liveTelemetry.value, gpsTracker.motionState.value, code)
            _sessionState.update {
                it.copy(
                    sampleCount = rows,
                    lastEventLabel = "$label (${formatDuration(rec.elapsedSeconds)})",
                    eventHistory = it.eventHistory + rec
                )
            }
        }
    }

    /**
     * Stops test-drive recording, runs Phase 3 (End-of-Drive DTC Rescan on 7E0 & 745), and exports the CSV report.
     */
    fun stopHealthCheckAndSave() {
        if (!_sessionState.value.isLogging) return
        timerJob?.cancel()

        viewModelScope.launch {
            val finalGps = gpsTracker.motionState.value
            _sessionState.update {
                it.copy(
                    isLogging = false,
                    isScanningStatic = true,
                    isReconnecting = false,
                    scanProgressText = "Phase 3: End-of-drive DTC rescan & saving CSV...",
                    statusNote = "Checking for any faults triggered during the drive & finalizing report..."
                )
            }

            val conn = _connectionState.value
            val endSnap = withContext(Dispatchers.IO) {
                if (conn == ConnectionState.CONNECTED) {
                    runCatching {
                        btManager.runStaticHealthScan(
                            phase = "END",
                            includeSecondaryEcus = true,
                            onProgress = { msg ->
                                _sessionState.update { it.copy(scanProgressText = "End scan: $msg") }
                            }
                        )
                    }.getOrNull()
                } else {
                    delay(450L)
                    buildDemoStaticSnapshot("END", 14.18, 10.9)
                }
            }

            val saved = withContext(Dispatchers.IO) {
                reportManager.finishSession(endSnap, finalGps)
            }
            val recent = withContext(Dispatchers.IO) {
                reportManager.listRecentReports()
            }
            _recentReports.value = recent

            _sessionState.update {
                it.copy(
                    isLogging = false,
                    isScanningStatic = false,
                    scanProgressText = "",
                    endSnapshot = endSnap,
                    lastSavedReport = saved,
                    statusNote = if (saved != null) {
                        "Saved ${saved.sampleCount} rows (${String.format(Locale.ROOT, "%.2f", saved.distanceKm)} km) to ${saved.publicDisplayPath}"
                    } else {
                        "Stopped"
                    }
                )
            }
        }
    }

    fun buildGeminiPrompt(report: SavedHealthReport): String = reportManager.buildGeminiHealthPrompt(report)

    private fun startLivePollingLoop() {
        pollingJob?.cancel()
        pollingJob = viewModelScope.launch {
            var cycleIndex = 0
            while (isActive && _connectionState.value == ConnectionState.CONNECTED) {
                if (_sessionState.value.isScanningStatic) {
                    delay(200L)
                    continue
                }

                try {
                    val pollDpf = (cycleIndex % 5 == 0)
                    val snap = btManager.pollLiveTelemetry(
                        supportedPids = supportedMode01Pids,
                        pollDpfSootThisCycle = pollDpf
                    )
                    cycleIndex++

                    // Preserve last known DPF soot between every-5th-cycle reads
                    val merged = if (snap.dpfSootG == null) {
                        snap.copy(dpfSootG = _liveTelemetry.value.dpfSootG)
                    } else {
                        snap
                    }
                    _liveTelemetry.value = merged
                    updateLiveExtremes(merged)

                    if (_sessionState.value.isLogging && !_sessionState.value.isScanningStatic) {
                        val rows = withContext(Dispatchers.IO) {
                            reportManager.appendRow(merged, gpsTracker.motionState.value)
                        }
                        _sessionState.update { it.copy(sampleCount = rows) }
                    }
                } catch (e: IOException) {
                    val device = lastConnectedDevice
                    if (_sessionState.value.isLogging && device != null) {
                        _sessionState.update {
                            it.copy(
                                isReconnecting = true,
                                statusNote = "Bluetooth hiccup — Auto-reconnecting to ${device.name}..."
                            )
                        }
                        var ok = false
                        for (attempt in 1..6) {
                            if (!isActive || !_sessionState.value.isLogging) break
                            delay(2500L)
                            if (btManager.connectAndInitialize(device.address).isSuccess) {
                                ok = true
                                withContext(Dispatchers.IO) {
                                    reportManager.recordEvent("BT_RECONNECTED", "Bluetooth Reconnected")
                                    reportManager.appendRow(_liveTelemetry.value, gpsTracker.motionState.value, "BT_RECONNECTED")
                                }
                                _sessionState.update {
                                    it.copy(
                                        isReconnecting = false,
                                        statusNote = "Reconnected — Recording resumed seamlessly"
                                    )
                                }
                                break
                            }
                        }
                        if (!ok) {
                            _connectionState.value = ConnectionState.ERROR
                            _statusMessage.value = "Bluetooth lost — saving collected report..."
                            stopHealthCheckAndSave()
                            break
                        }
                    } else {
                        _connectionState.value = ConnectionState.ERROR
                        _statusMessage.value = "Connection lost — Tap Connect OBD2"
                        break
                    }
                } catch (_: Exception) {
                    delay(150L)
                }

                delay(80L)
            }
        }
    }

    private fun startDemoPollingLoop() {
        pollingJob?.cancel()
        pollingJob = viewModelScope.launch {
            while (isActive && _connectionState.value == ConnectionState.DEMO_MODE) {
                if (_sessionState.value.isScanningStatic) {
                    delay(200L)
                    continue
                }
                demoTick += 1.0
                // Realistic stop-and-go -> acceleration -> cruise -> deceleration GPS + K9K simulation
                val cyclePos = (demoTick.toInt()) % 40
                val (simSpeed, simAccel, simGrade) = when {
                    cyclePos < 8 -> Triple(0.0, 0.0, 0.0)
                    cyclePos < 16 -> Triple(((cyclePos - 7) * 9.5).coerceAtMost(75.0), 1.4, 3.2)
                    cyclePos < 32 -> Triple(76.0 + 4.0 * sin(demoTick * 0.3), 0.05, 1.5 * sin(demoTick * 0.2))
                    else -> Triple(((40 - cyclePos) * 9.0).coerceAtLeast(0.0), -1.2, -2.5)
                }
                val simAlt = 310.0 + 18.0 * sin(demoTick * 0.06)
                gpsTracker.updateSimulatedSample(simSpeed, simAlt, simGrade, simAccel, 1L)

                val simLoad = when {
                    simSpeed < 2.0 -> 18.0
                    simAccel > 0.5 -> 84.0
                    simAccel < -0.5 -> 4.0
                    else -> 42.0
                }
                val snap = LiveTelemetrySnapshot(
                    rpm = if (simSpeed < 2.0) 820.0 else (1550.0 + simSpeed * 14.0 + if (simAccel > 0.5) 450.0 else 0.0),
                    obdSpeedKmh = if (simSpeed < 2.0) 0.0 else simSpeed + 2.0,
                    engineLoadPct = simLoad,
                    coolantC = (64.0 + demoTick * 0.45).coerceAtMost(86.0),
                    intakeC = 22.0 + 2.0 * abs(sin(demoTick * 0.05)),
                    boostMapKpa = 101.0 + simLoad * 1.35,
                    baroKpa = 99.0,
                    fuelRailBar = 275.0 + simLoad * 11.5,
                    mafGps = 9.0 + simLoad * 0.55,
                    egrCmdPct = if (simLoad > 75.0) 0.0 else 38.0,
                    egrErrPct = 0.8 * sin(demoTick * 0.4),
                    pedalPct = simLoad * 0.85,
                    dpfSootG = (11.4 - demoTick * 0.005).coerceAtLeast(9.0),
                    voltageV = 14.24 + 0.05 * sin(demoTick * 0.3)
                )
                _liveTelemetry.value = snap
                updateLiveExtremes(snap)

                if (_sessionState.value.isLogging) {
                    val rows = withContext(Dispatchers.IO) {
                        reportManager.appendRow(snap, gpsTracker.motionState.value)
                    }
                    _sessionState.update { it.copy(sampleCount = rows) }
                }
                delay(1000L)
            }
        }
    }

    private fun updateLiveExtremes(snap: LiveTelemetrySnapshot) {
        _sessionState.update { st ->
            st.copy(
                minVoltageV = snap.voltageV?.let { v -> st.minVoltageV?.let { minOf(it, v) } ?: v } ?: st.minVoltageV,
                maxCoolantC = snap.coolantC?.let { c -> st.maxCoolantC?.let { maxOf(it, c) } ?: c } ?: st.maxCoolantC,
                maxBoostBar = snap.boostMapKpa?.let { kpa ->
                    val bar = kpa / 100.0
                    st.maxBoostBar?.let { maxOf(it, bar) } ?: bar
                } ?: st.maxBoostBar,
                maxRailBar = snap.fuelRailBar?.let { r -> st.maxRailBar?.let { maxOf(it, r) } ?: r } ?: st.maxRailBar
            )
        }
    }

    private fun buildDemoStaticSnapshot(phase: String, volt: Double, soot: Double): StaticHealthSnapshot {
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).format(Date())
        return StaticHealthSnapshot(
            phase = phase,
            timestampIso = iso,
            vin = "UU10SDCJ550000000",
            calId = "237103842R_DEMO",
            milOn = false,
            milDtcCount = 0,
            readinessSummary = "Diesel/CI | MIL=OFF (DTCs:0) | Misfire=OK, FuelSys=OK, Components=OK, BoostPress=OK, DPF_PM_Filter=OK, EGR_VVT=OK",
            distWithMilKm = 0,
            distSinceClearKm = 18420,
            warmupsSinceClear = 255,
            restingVoltageV = volt,
            dpfSootMassG = soot,
            acStaticPressBar = 5.6,
            supportedMode01Pids = setOf(0x04, 0x05, 0x0B, 0x0C, 0x0D, 0x0F, 0x10, 0x23, 0x2C, 0x2D, 0x33, 0x49),
            ecuDtcResults = listOf(
                EcuDtcResult("Engine ECU (K9K 612)", "7E0", "7E8", true, rawHex = "5902FF (DEMO)"),
                EcuDtcResult("UCH / Body Control", "745", "765", true, rawHex = "5902FF (DEMO)"),
                EcuDtcResult("ABS / ESP", "740", "760", true, rawHex = "5902FF (DEMO)"),
                EcuDtcResult("Instrument Cluster", "743", "763", true, rawHex = "5902FF (DEMO)"),
                EcuDtcResult("Power Steering (EPS)", "742", "762", true, rawHex = "5902FF (DEMO)"),
                EcuDtcResult("Airbag / SRS", "752", "772", true, rawHex = "5902FF (DEMO)")
            )
        )
    }

    override fun onCleared() {
        super.onCleared()
        timerJob?.cancel()
        pollingJob?.cancel()
        gpsTracker.stopTracking()
        if (_sessionState.value.isLogging) {
            runCatching { reportManager.finishSession(null, gpsTracker.motionState.value) }
        }
        viewModelScope.launch { btManager.disconnect() }
    }

    companion object {
        fun formatDuration(seconds: Long): String {
            val mins = seconds / 60L
            val secs = seconds % 60L
            return String.format(Locale.ROOT, "%02d:%02d", mins, secs)
        }
    }
}
