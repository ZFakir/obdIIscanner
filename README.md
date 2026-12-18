# Suzuki Swift 1.2 (K12M) OBD-II & KWP2000-over-CAN Toolkit

A complete Python + Android toolkit for connecting to a Classic Bluetooth ELM327 (`OBDII`) scanner, reading live telemetry from both **standard OBD-II (Mode 01/03/09)** vehicles and **2022 Suzuki Swift 1.2 (K12M / Bosch ME17.9.61)** ECUs using **KWP2000-over-CAN** (`ISO 15765-4 11-bit 500 kbaud`, `7E0 → 7E8`).

## What's Included

| Component | Description |
|---|---|
| `obd_scanner.py` | CLI diagnostics tool: auto-discovers paired Windows `OBDII` Bluetooth COM ports, runs ELM327 AT probes, sweeps protocols 1–9, reads standard OBD-II or Suzuki KWP2000-over-CAN (VIN `1A 90`, ECU ID `21 D0`, DTCs `18 00 FF 00`, live `21 00` blocks), and exports JSON. |
| `obd_dashboard.py` + `dashboard_ui.html` | Real-time local web tachometer & telemetry cluster (SSE streaming) calibrated to the **2022 Suzuki Swift 1.2** range (`0–8,000 RPM`, `650–800 RPM` idle band, `5,200 RPM` shift warning, `6,000 RPM` redline / `6,200` cut) with 1-click **Match Dash Tach** calibration & **Rev-Blip Auto-Finder**. |
| `watch_ui.html` + `t500_bridge.py` | Compact `240×240` smartwatch HUD (`/watch`) plus a T500 notification/BLE bridge (`ntfy.sh` + HiWatch/FitPro mirroring or direct BLE GATT). |
| `android-app/` | Standalone Kotlin + Jetpack Compose Android app (no laptop needed) connecting directly to `OBDII` over Classic Bluetooth SPP with live **RPM**, **Coolant & Engine Temperatures**, **Throttle Position**, **Fuel Consumption (`L/h`)**, and **GPS-backed Fuel Economy (`L/100km` & `km/L`)**. |

---

## Quick Start (Python Tools)

```bash
pip install -r requirements.txt

# 1. Run CLI diagnostics & pull vehicle data (auto-detects paired OBDII COM port)
python obd_scanner.py --output obd_output.json

# 2. Start the live web RPM dashboard (desktop + /watch view over LAN)
python obd_dashboard.py --open
# Or specify your COM port directly:
python obd_dashboard.py --port COM10 --open
# Or preview without a car:
python obd_dashboard.py --demo --open
```

---

## Building the Standalone Android APK

Open `android-app/` in Android Studio / Antigravity IDE, or build from the command line (requires JDK 17 and Android SDK 35):

```bash
cd android-app
# Windows:
gradlew.bat assembleDebug
# macOS / Linux:
./gradlew assembleDebug
```

The debug APK is written to:
`android-app/app/build/outputs/apk/debug/app-debug.apk`

> **Note:** `android-app/local.properties` is gitignored. Set `ANDROID_HOME` (or create `android-app/local.properties` with `sdk.dir=<path-to-your-Android-Sdk>`) on a new machine before building.

---

## Protocol Notes (2022 Suzuki Swift 1.2 K12M — Bosch ME17.9.61)

- On some regional/export Maruti Suzuki Swift `ZC63S` calibrations (`Bosch ME17.9.61`), broadcast OBD-II (`7DF`) returns `NO DATA` and Mode `01` on `7E0` returns `7E8 03 7F 01 11` (`serviceNotSupported`).
- Both the Python scripts and the Android app automatically fall back to **KWP2000-over-CAN** (`ATSP6`, `ATSH7E0`, `ATCRA7E8`):
  - `1A 90` — VIN
  - `21 D0` — ECU Software / Platform ID
  - `18 00 FF 00` — Stored DTC count & codes
  - `21 00` — Live engine telemetry stream
  - `ATRV` — Live battery / alternator voltage
- Budget `ELM327 v1.5` clones cap ISO-TP multi-frame reception at 5 CAN frames (34 bytes); the first 32 data bytes of `21 00` still provide live RPM and temperature channels, and the Android app combines live RPM/load with phone GPS speed for fuel consumption and fuel economy.
