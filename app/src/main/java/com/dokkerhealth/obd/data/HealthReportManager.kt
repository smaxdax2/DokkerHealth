package com.dokkerhealth.obd.data

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.dokkerhealth.obd.model.DriveEventRecord
import com.dokkerhealth.obd.model.GpsMotionSample
import com.dokkerhealth.obd.model.LiveTelemetrySnapshot
import com.dokkerhealth.obd.model.SavedHealthReport
import com.dokkerhealth.obd.model.StaticHealthSnapshot
import java.io.BufferedWriter
import java.io.File
import java.io.FileWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Crash-safe CSV logger & AI Health Report exporter.
 * Writes each ~1 Hz row directly to disk and exports the final report to Downloads/DokkerHealth/.
 */
class HealthReportManager(private val context: Context) {

    private var activeRawFile: File? = null
    private var activeWriter: BufferedWriter? = null
    private var activeFileName = ""
    private var sessionStartMs = 0L
    private var sessionStartIso = ""
    private var startSnapshot: StaticHealthSnapshot? = null

    private var rowCount = 0
    private var minVolt: Double? = null
    private var maxVolt: Double? = null
    private var maxCoolant: Double? = null
    private var minCoolantAfterWarm: Double? = null
    private var reachedWarm80C = false
    private var maxBoostKpa: Double? = null
    private var maxRailBar: Double? = null
    private var maxRpm: Double? = null
    private var speedDiffSum = 0.0
    private var speedDiffCount = 0
    private val events = mutableListOf<DriveEventRecord>()

    private fun getLogsDir(): File {
        val base = context.getExternalFilesDir(Environment.DIRECTORY_DOCUMENTS) ?: context.filesDir
        val dir = File(base, "health_logs")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    @Synchronized
    fun startSession(staticStart: StaticHealthSnapshot?): String {
        closeWriterQuietly()
        sessionStartMs = System.currentTimeMillis()
        val fileTs = SimpleDateFormat("yyyy-MM-dd_HH-mm-ss", Locale.ROOT).format(Date(sessionStartMs))
        sessionStartIso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).format(Date(sessionStartMs))
        activeFileName = "dokker_health_$fileTs.csv"
        startSnapshot = staticStart

        rowCount = 0
        minVolt = staticStart?.restingVoltageV
        maxVolt = staticStart?.restingVoltageV
        maxCoolant = null
        minCoolantAfterWarm = null
        reachedWarm80C = false
        maxBoostKpa = null
        maxRailBar = null
        maxRpm = null
        speedDiffSum = 0.0
        speedDiffCount = 0
        events.clear()

        val rawTemp = File(getLogsDir(), "$activeFileName.tmp")
        activeRawFile = rawTemp
        activeWriter = BufferedWriter(FileWriter(rawTemp, false)).apply {
            write(CSV_COLUMNS)
            newLine()
            flush()
        }
        return activeFileName
    }

    @Synchronized
    fun appendRow(
        telemetry: LiveTelemetrySnapshot,
        gps: GpsMotionSample,
        eventMarker: String = ""
    ): Int {
        val writer = activeWriter ?: return rowCount
        val nowMs = System.currentTimeMillis()
        val iso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.ROOT).format(Date(nowMs))
        val elapsed = ((nowMs - sessionStartMs).coerceAtLeast(0L)) / 1000.0

        telemetry.voltageV?.let { v ->
            minVolt = minVolt?.let { minOf(it, v) } ?: v
            maxVolt = maxVolt?.let { maxOf(it, v) } ?: v
        }
        telemetry.coolantC?.let { c ->
            maxCoolant = maxCoolant?.let { maxOf(it, c) } ?: c
            if (c >= 80.0) reachedWarm80C = true
            if (reachedWarm80C) {
                minCoolantAfterWarm = minCoolantAfterWarm?.let { minOf(it, c) } ?: c
            }
        }
        telemetry.boostMapKpa?.let { b ->
            maxBoostKpa = maxBoostKpa?.let { maxOf(it, b) } ?: b
        }
        telemetry.fuelRailBar?.let { r ->
            maxRailBar = maxRailBar?.let { maxOf(it, r) } ?: r
        }
        telemetry.rpm?.let { r ->
            maxRpm = maxRpm?.let { maxOf(it, r) } ?: r
        }
        if (gps.hasFix && gps.speedKmh != null && telemetry.obdSpeedKmh != null && gps.speedKmh >= 30.0) {
            speedDiffSum += (telemetry.obdSpeedKmh - gps.speedKmh)
            speedDiffCount++
        }

        val line = listOf(
            iso,
            String.format(Locale.ROOT, "%.1f", elapsed),
            gps.motionPhase.label,
            gps.speedKmh?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "",
            telemetry.obdSpeedKmh?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "",
            gps.altitudeM?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "",
            gps.gradePct?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "",
            gps.accelMps2?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "",
            String.format(Locale.ROOT, "%.3f", gps.totalDistKm),
            telemetry.rpm?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "",
            telemetry.engineLoadPct?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "",
            telemetry.coolantC?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "",
            telemetry.intakeC?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "",
            telemetry.boostMapKpa?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "",
            telemetry.baroKpa?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "",
            telemetry.fuelRailBar?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "",
            telemetry.mafGps?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "",
            telemetry.egrCmdPct?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "",
            telemetry.egrErrPct?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "",
            telemetry.pedalPct?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "",
            telemetry.dpfSootG?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "",
            telemetry.voltageV?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "",
            eventMarker.replace(",", ";")
        ).joinToString(",")

        writer.write(line)
        writer.newLine()
        writer.flush()
        rowCount++
        return rowCount
    }

    @Synchronized
    fun recordEvent(code: String, label: String): DriveEventRecord {
        val nowMs = System.currentTimeMillis()
        val iso = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date(nowMs))
        val elapsedSec = ((nowMs - sessionStartMs).coerceAtLeast(0L)) / 1000L
        val rec = DriveEventRecord(iso, elapsedSec, code, label)
        events.add(rec)
        return rec
    }

    @Synchronized
    fun finishSession(
        endSnapshot: StaticHealthSnapshot?,
        finalGps: GpsMotionSample
    ): SavedHealthReport? {
        closeWriterQuietly()
        val rawFile = activeRawFile ?: return null
        if (!rawFile.exists()) return null

        val endMs = System.currentTimeMillis()
        val endIso = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.ROOT).format(Date(endMs))
        val durationSec = ((endMs - sessionStartMs).coerceAtLeast(0L)) / 1000L

        val totalGpsSec = (finalGps.stoppedSeconds + finalGps.movingSeconds).coerceAtLeast(1L)
        val stoppedPct = ((finalGps.stoppedSeconds * 100L) / totalGpsSec).toInt()

        val finalFile = File(getLogsDir(), activeFileName)
        val header = buildHealthReportHeader(
            startIso = sessionStartIso,
            endIso = endIso,
            durationSec = durationSec,
            startSnap = startSnapshot,
            endSnap = endSnapshot,
            gps = finalGps,
            stoppedPct = stoppedPct
        )

        BufferedWriter(FileWriter(finalFile, false)).use { out ->
            out.write(header)
            rawFile.bufferedReader().useLines { lines ->
                lines.forEach { line ->
                    out.write(line)
                    out.newLine()
                }
            }
            out.flush()
        }
        runCatching { rawFile.delete() }

        val publicPath = exportToPublicDownloads(finalFile, activeFileName)
        val dtcSummary = endSnapshot?.shortDtcSummary()
            ?: startSnapshot?.shortDtcSummary()
            ?: "Not scanned"
        val sizeKb = ((finalFile.length() + 1023L) / 1024L).coerceAtLeast(1L)
        activeRawFile = null

        return SavedHealthReport(
            fileName = activeFileName,
            internalFilePath = finalFile.absolutePath,
            publicDisplayPath = publicPath,
            createdAtDisplay = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).format(Date(endMs)),
            durationSeconds = durationSec,
            sampleCount = rowCount,
            distanceKm = finalGps.totalDistKm,
            stoppedPct = stoppedPct,
            dtcSummary = dtcSummary,
            sizeKb = sizeKb
        )
    }

    fun listRecentReports(): List<SavedHealthReport> {
        val dir = getLogsDir()
        val files = dir.listFiles { f -> f.isFile && f.name.endsWith(".csv") }
            ?.sortedByDescending { it.lastModified() }
            ?: return emptyList()

        return files.take(10).map { f ->
            var duration = 0L
            var samples = 0
            var distKm = 0.0
            var stoppedPct = 0
            var dtcSummary = "See report"
            runCatching {
                f.bufferedReader().useLines { lines ->
                    for (line in lines.take(65)) {
                        when {
                            line.startsWith("# Duration_Seconds:") ->
                                duration = line.substringAfter(":").trim().toLongOrNull() ?: 0L
                            line.startsWith("# Total_Samples:") ->
                                samples = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            line.startsWith("# GPS_Distance_km:") ->
                                distKm = line.substringAfter(":").trim().toDoubleOrNull() ?: 0.0
                            line.startsWith("# GPS_Stopped_Pct:") ->
                                stoppedPct = line.substringAfter(":").trim().toIntOrNull() ?: 0
                            line.startsWith("# End_DTC_Summary:") ->
                                dtcSummary = line.substringAfter(":").trim()
                        }
                    }
                }
            }
            SavedHealthReport(
                fileName = f.name,
                internalFilePath = f.absolutePath,
                publicDisplayPath = "Downloads/DokkerHealth/${f.name}",
                createdAtDisplay = SimpleDateFormat("dd.MM.yyyy HH:mm", Locale.ROOT).format(Date(f.lastModified())),
                durationSeconds = duration,
                sampleCount = samples,
                distanceKm = distKm,
                stoppedPct = stoppedPct,
                dtcSummary = dtcSummary,
                sizeKb = ((f.length() + 1023L) / 1024L).coerceAtLeast(1L)
            )
        }
    }

    fun buildGeminiHealthPrompt(report: SavedHealthReport): String = buildString {
        appendLine("Please act as a master Renault/Dacia diesel diagnostic technician and analyze the attached Car Health & GPS Test-Drive CSV report (${report.fileName}) from my 2014 Dacia Dokker 1.5 dCi 75 PS (HSN 8212 / TSN ABO000766, Engine K9K 612 Euro 5).")
        appendLine()
        appendLine("Please evaluate EVERY subsystem using both the static multi-ECU scan header and the ~1 Hz OBD2 + GPS motion telemetry:")
        appendLine("1. **Fault Codes & ECU Health**: Analyze all Start & End DTCs across Engine (7E0), UCH (745), ABS (740), Cluster (743), EPS (742), and Airbag (752), plus Readiness Monitors.")
        appendLine("2. **Cooling System & Thermostat**: Analyze `coolant_c` warm-up curve and check if temperature drops during `CRUISE` or downhill (`gps_grade_pct < 0`) `DECEL` phases (sign of a stuck-open thermostat).")
        appendLine("3. **Turbocharger, Boost & Air Path**: Compare `boost_map_kpa` (and `maf_gps` / `egr_cmd_pct` / `egr_err_pct` if present) against `rpm`, `engine_load_pct`, `gps_grade_pct`, and `ACCEL` phases to spot boost leaks, sluggish spool, or sticking EGR.")
        appendLine("4. **Common-Rail Fuel Injection (K9K 1.5 dCi)**: Evaluate `fuel_rail_bar` stability at `STOPPED` idle (~250-300 bar) and peak pressure under `ACCEL` / uphill load.")
        appendLine("5. **DPF / Particulate Filter**: Evaluate `dpf_soot_g` start/end values and regeneration health.")
        appendLine("6. **12V Battery & Alternator Charging**: Evaluate resting voltage, minimum voltage drop, and charging voltage stability during `STOPPED` idle vs. `CRUISE`.")
        appendLine("7. **Driving Profile & Speedometer Calibration**: Compare `gps_speed_kmh` vs. `obd_speed_kmh`, standstill vs. moving time, and elevation/grade context.")
        appendLine()
        append("Finish with a clear **Overall Car Health Scorecard (0-100 per subsystem)**, prioritized list of any anomalies found, and concrete preventive maintenance recommendations for a 2014 K9K 1.5 dCi.")
    }

    private fun buildHealthReportHeader(
        startIso: String,
        endIso: String,
        durationSec: Long,
        startSnap: StaticHealthSnapshot?,
        endSnap: StaticHealthSnapshot?,
        gps: GpsMotionSample,
        stoppedPct: Int
    ): String = buildString {
        appendLine("# === DACIA DOKKER READ-ONLY CAR HEALTH & GPS TEST-DRIVE REPORT (DokkerHealth v1.0) ===")
        appendLine("# Mode: 100% READ-ONLY (Zero ECU writes, resets, or clears executed)")
        appendLine("# Vehicle: Dacia Dokker 1.5 dCi 75 PS (55 kW) | Year: 2014 | HSN: 8212 | TSN: ABO000766 | Engine: K9K 612 Euro 5")
        appendLine("# VIN: ${startSnap?.vin ?: "N/A"} | ECU_Cal_ID: ${startSnap?.calId ?: "N/A"}")
        appendLine("# Session_Start: $startIso | Session_End: $endIso")
        appendLine("# Duration_Seconds: $durationSec")
        appendLine("# Total_Samples: $rowCount")
        appendLine("# --- Static Vehicle & Readiness Baseline ---")
        appendLine("# Readiness_Start: ${startSnap?.readinessSummary ?: "N/A"}")
        appendLine("# Distance_With_MIL_km: ${startSnap?.distWithMilKm ?: "N/A"} | Distance_Since_Clear_km: ${startSnap?.distSinceClearKm ?: "N/A"} | Warmups_Since_Clear: ${startSnap?.warmupsSinceClear ?: "N/A"}")
        appendLine("# Freeze_Frame_Snapshot: ${startSnap?.freezeFrameSummary ?: "None"}")
        appendLine("# Supported_Mode01_PIDs_Hex: ${startSnap?.supportedMode01Pids?.sorted()?.joinToString(",") { String.format(Locale.ROOT, "%02X", it) } ?: "N/A"}")
        appendLine("# Resting_Voltage_V: ${startSnap?.restingVoltageV?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "N/A"} | Drive_Voltage_Min_Max_V: ${minVolt?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "N/A"} .. ${maxVolt?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "N/A"}")
        appendLine("# Coolant_Max_C: ${maxCoolant?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "N/A"} | Coolant_Min_After_80C: ${minCoolantAfterWarm?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "N/A"}")
        appendLine("# Max_Boost_MAP_kPa: ${maxBoostKpa?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "N/A"} | Max_Fuel_Rail_bar: ${maxRailBar?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "N/A"} | Max_RPM: ${maxRpm?.let { String.format(Locale.ROOT, "%.0f", it) } ?: "N/A"}")
        appendLine("# DPF_Soot_Start_End_g: ${startSnap?.dpfSootMassG?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "N/A"} -> ${endSnap?.dpfSootMassG?.let { String.format(Locale.ROOT, "%.2f", it) } ?: "N/A"}")
        appendLine("# AC_Static_Pressure_bar: ${startSnap?.acStaticPressBar?.let { String.format(Locale.ROOT, "%.1f", it) } ?: "N/A"}")
        appendLine("# --- Phone GPS Motion Profile Summary (Privacy-Safe: No Raw Lat/Lon Stored) ---")
        appendLine("# GPS_Distance_km: ${String.format(Locale.ROOT, "%.2f", gps.totalDistKm)}")
        appendLine("# GPS_Max_Speed_kmh: ${String.format(Locale.ROOT, "%.1f", gps.maxSpeedKmh)}")
        appendLine("# GPS_Stopped_Pct: $stoppedPct")
        appendLine("# GPS_Phase_Breakdown_Seconds: STOPPED=${gps.stoppedSeconds}s | MOVING=${gps.movingSeconds}s (ACCEL=${gps.accelSeconds}s, CRUISE=${gps.cruiseSeconds}s, DECEL=${gps.decelSeconds}s)")
        appendLine("# GPS_Elevation_Gain_Loss_m: +${String.format(Locale.ROOT, "%.0f", gps.elevationGainM)}m / -${String.format(Locale.ROOT, "%.0f", gps.elevationLossM)}m")
        val avgSpdDiff = if (speedDiffCount > 0) String.format(Locale.ROOT, "%+.1f km/h", speedDiffSum / speedDiffCount) else "N/A"
        appendLine("# OBD_vs_GPS_Avg_Speed_Offset: $avgSpdDiff (at >=30 km/h)")
        if (events.isNotEmpty()) {
            appendLine("# Driver_Events: ${events.joinToString(" | ") { "${it.elapsedSeconds}s (${it.timestampIso}): ${it.code}" }}")
        }
        appendLine("# --- Start-of-Drive Multi-ECU Fault Scan ---")
        appendLine("# Start_DTC_Summary: ${startSnap?.shortDtcSummary() ?: "Not scanned"}")
        startSnap?.ecuDtcResults?.forEach { ecu ->
            appendLine("# START_ECU [${ecu.txHeader}/${ecu.rxHeader}] ${ecu.ecuName}: reachable=${ecu.reachable} | codes=${ecu.allCodes.joinToString(";").ifEmpty { "NONE" }} | raw=${ecu.rawHex}")
        }
        appendLine("# --- End-of-Drive Fault Rescan ---")
        appendLine("# End_DTC_Summary: ${endSnap?.shortDtcSummary() ?: "Not scanned"}")
        endSnap?.ecuDtcResults?.forEach { ecu ->
            appendLine("# END_ECU [${ecu.txHeader}/${ecu.rxHeader}] ${ecu.ecuName}: reachable=${ecu.reachable} | codes=${ecu.allCodes.joinToString(";").ifEmpty { "NONE" }} | raw=${ecu.rawHex}")
        }
        appendLine("# --- CSV Columns ---")
        appendLine("# motion_phase = STOPPED / ACCEL / CRUISE / DECEL / NO_GPS (from phone GPS)")
        appendLine("# gps_grade_pct = road slope % (+ uphill, - downhill) | gps_accel_mps2 = longitudinal acceleration (m/s^2)")
        appendLine("# boost_map_kpa = absolute manifold pressure (~100 kPa ambient/idle, ~200-230 kPa full boost)")
        appendLine("# fuel_rail_bar = common-rail diesel pressure (~250-300 bar idle, up to ~1600 bar under load)")
    }

    private fun exportToPublicDownloads(sourceFile: File, fileName: String): String {
        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                val values = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                    put(MediaStore.Downloads.MIME_TYPE, "text/csv")
                    put(MediaStore.Downloads.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/DokkerHealth")
                    put(MediaStore.Downloads.IS_PENDING, 1)
                }
                val resolver = context.contentResolver
                val uri = resolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                if (uri != null) {
                    resolver.openOutputStream(uri)?.use { out ->
                        sourceFile.inputStream().use { inp -> inp.copyTo(out) }
                    }
                    values.clear()
                    values.put(MediaStore.Downloads.IS_PENDING, 0)
                    resolver.update(uri, values, null, null)
                    "Downloads/DokkerHealth/$fileName"
                } else {
                    sourceFile.absolutePath
                }
            } else {
                @Suppress("DEPRECATION")
                val pubDir = File(
                    Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                    "DokkerHealth"
                )
                if (!pubDir.exists()) pubDir.mkdirs()
                val dest = File(pubDir, fileName)
                sourceFile.copyTo(dest, overwrite = true)
                "Downloads/DokkerHealth/$fileName"
            }
        } catch (_: Exception) {
            sourceFile.absolutePath
        }
    }

    private fun closeWriterQuietly() {
        runCatching { activeWriter?.flush() }
        runCatching { activeWriter?.close() }
        activeWriter = null
    }

    companion object {
        const val CSV_COLUMNS =
            "timestamp_iso,elapsed_s,motion_phase,gps_speed_kmh,obd_speed_kmh,gps_altitude_m,gps_grade_pct,gps_accel_mps2,gps_dist_km,rpm,engine_load_pct,coolant_c,intake_c,boost_map_kpa,baro_kpa,fuel_rail_bar,maf_gps,egr_cmd_pct,egr_err_pct,pedal_pct,dpf_soot_g,voltage_v,event_marker"
    }
}
