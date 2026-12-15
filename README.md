# Dokker Health — Read-Only Car Health & GPS Test-Drive Analyzer

A standalone, **100% read-only** Android app built specifically for the **2014 Dacia Dokker 1.5 dCi 75 PS (HSN 8212 / TSN ABO000766, K9K 612 Euro 5)**.

## Core Capabilities

1. **Strictly Read-Only Safety Architecture**
   - Enforces a command whitelist inside the Bluetooth OBD2 layer: only read-only OBD-II (`01`, `02`, `03`, `07`, `09`, `0A`), diagnostic session (`10`), read DTC (`17`, `19`), read data by ID (`22`), and ELM327 `AT` commands are permitted.
   - Zero write (`2E`), clear-DTC (`04`/`14`), routine (`31`), or ECU reset (`11`) commands exist anywhere in the app.

2. **Phase 1 — Static Multi-ECU Health Snapshot**
   - Scans stored, pending, permanent, and manufacturer DTCs across reachable Dokker ECUs:
     - Engine ECU (`7E0/7E8`): Mode `03`, `07`, `0A`, Freeze Frame (`02`), UDS `1902FF` / KWP `17FF00`
     - UCH / Body Control (`745/765`), ABS/ESP (`740/760`), Instrument Cluster (`743/763`), Power Steering (`742/762`), Airbag (`752/772`)
   - Reads VIN (`0902`), ECU Calibration ID (`0904`), MIL & Readiness Monitors (`0101`), Distance with MIL (`0121`), Distance & Warm-ups since DTC clear (`0131`, `0130`), and Supported Mode 01 PID Bitmaps (`0100`, `0120`, `0140`, `0160`).
   - Captures resting battery voltage (`ATRV`) and K9K DPF soot mass (`22242C`).

3. **Phase 2 — Live Test-Drive Telemetry + Privacy-Safe Phone GPS Motion Profile (~1 Hz)**
   - Automatically logs all supported engine, cooling/thermostat, turbo/boost, fuel rail pressure, EGR/MAF, DPF soot, and battery/alternator metrics.
   - Tracks phone GPS motion profile **without storing private home lat/lon coordinates**:
     - `gps_speed_kmh`, `gps_altitude_m`, `gps_grade_pct` (uphill/downhill slope), `gps_accel_mps2`, `gps_dist_km`, and `motion_phase` (`STOPPED`, `ACCEL`, `CRUISE`, `DECEL`), plus total standstill vs. moving time!
   - Driver event marker buttons: `Idle Warm`, `Hard Accel Pull`, `Steady Cruise`, `Issue / Strange Noise`.

4. **Phase 3 — Post-Drive DTC Rescan & One-Tap Gemini Health Report**
   - Re-scans DTCs after the drive to detect faults triggered while warm.
   - Saves a single AI-ready CSV report in **`Downloads/DokkerHealth/`** and opens Android's Share menu straight to the **Gemini app** with a comprehensive car-health scorecard prompt.
