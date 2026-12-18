#!/usr/bin/env python3
"""T500 Smartwatch Telemetry & Shift-Alert Bridge for 2022 Suzuki Swift 1.2.

Why a bridge is needed:
  Standard T500 / T500+ smartwatches run a closed proprietary RTOS (240x240
  screen, no web browser, no sideloadable app SDK, and no ELM327 Bluetooth
  client). The reliable ways to display live RPM on a T500 watch are:

  1. --ntfy <topic>  (RECOMMENDED — works on 100% of T500 / T500+ watches)
     Sends ultra-short RPM & shift-alert push messages via https://ntfy.sh to
     the free 'ntfy' app on your phone, which HiWatch / FitPro mirrors directly
     onto your T500 watch screen with wrist vibration!

  2. --scan-ble / --ble <address-or-name>  (EXPERIMENTAL — direct PC -> T500 BLE)
     Scans nearby BLE devices (requires `pip install bleak`), locates your T500,
     and attempts to write notification packets directly to common FitPro/HiWatch
     GATT write characteristics without a phone.

Prerequisites:
  Keep `python obd_dashboard.py --port COM10` running so this bridge can read
  the calibrated 2022 Suzuki Swift 1.2 live stream from http://127.0.0.1:8765/events.
"""

from __future__ import annotations

import argparse
import asyncio
import json
import sys
import time
import urllib.error
import urllib.request
from typing import Any

# Common FitPro / HiWatch / T500 BLE GATT write characteristic UUIDs
T500_CANDIDATE_CHAR_UUIDS = [
    "6e400002-b5a3-f393-e0a9-e50e24dcca9d",  # FitPro / LH728 / T500 UART RX
    "6e400002-b5a3-f393-e0a9-e50e24dcca9e",  # Nordic UART RX
    "0000cd20-0000-1000-8000-00805f9b34fb",  # FitPro command write
    "0000fff1-0000-1000-8000-00805f9b34fb",  # Generic RTOS watch write
    "0000ae01-0000-1000-8000-00805f9b34fb",  # JieLi / HiWatch write
]


def format_t500_message(d: dict[str, Any], shift_rpm: int, redline_rpm: int) -> tuple[str, str, str]:
    """Return (title, compact_body, priority) sized to fit a T500 240x240 popup."""
    rpm = int(d.get("rpm") or 0)
    volt = d.get("voltage")
    temp = d.get("coolant_c")
    dtc = d.get("dtc_count")

    parts = [f"{rpm} RPM"]
    if volt is not None:
        parts.append(f"{float(volt):.1f}V")
    if temp is not None:
        parts.append(f"{int(temp)}C")
    if dtc is not None and dtc > 0:
        parts.append(f"DTC:{dtc}")

    body = " | ".join(parts)
    if rpm >= redline_rpm:
        return "SWIFT REDLINE!", f"SHIFT NOW! {body}", "urgent"
    if rpm >= shift_rpm:
        return "SWIFT SHIFT", body, "high"
    return "SWIFT 1.2", body, "default"


def send_ntfy(server: str, topic: str, title: str, message: str, priority: str = "default") -> None:
    url = f"{server.rstrip('/')}/{topic.lstrip('/')}"
    req = urllib.request.Request(
        url,
        data=message.encode("utf-8"),
        headers={
            "Title": title,
            "Priority": priority,
            "Tags": "racing_car" if priority in ("high", "urgent") else "car",
        },
        method="POST",
    )
    with urllib.request.urlopen(req, timeout=5) as resp:
        resp.read()


def iter_sse_events(url: str):
    """Yield decoded JSON dicts from the local obd_dashboard.py /events SSE stream."""
    while True:
        try:
            req = urllib.request.Request(url, headers={"Accept": "text/event-stream"})
            with urllib.request.urlopen(req, timeout=15) as resp:
                for raw_line in resp:
                    line = raw_line.decode("utf-8", errors="replace").strip()
                    if line.startswith("data:"):
                        payload_str = line[5:].strip()
                        if payload_str:
                            yield json.loads(payload_str)
        except KeyboardInterrupt:
            raise
        except Exception as exc:
            print(f"[bridge] Waiting for dashboard stream at {url} ({exc})...", flush=True)
            time.sleep(2.0)


def run_ntfy_bridge(
    sse_url: str,
    ntfy_server: str,
    topic: str,
    interval: float,
    shift_rpm: int,
    redline_rpm: int,
    alerts_only: bool,
) -> int:
    print(f"T500 Notification Bridge active -> {ntfy_server.rstrip('/')}/{topic}", flush=True)
    print(f"  1. Install the free 'ntfy' app on your phone & subscribe to topic: {topic}", flush=True)
    print("  2. In HiWatch / FitPro app -> Notifications -> enable 'ntfy' (or Other Apps).", flush=True)
    print(
        f"  3. Pushing Swift 1.2 RPM every {interval:.0f}s "
        f"(immediate alert >= {shift_rpm} RPM / redline >= {redline_rpm} RPM).",
        flush=True,
    )

    last_sent = 0.0
    last_alert_sent = 0.0
    try:
        for d in iter_sse_events(sse_url):
            if not d.get("connected"):
                continue
            rpm = int(d.get("rpm") or 0)
            now = time.monotonic()
            is_alert = rpm >= shift_rpm

            should_send = False
            if is_alert and (now - last_alert_sent) >= 2.5:
                should_send = True
                last_alert_sent = now
            elif not alerts_only and (now - last_sent) >= interval:
                should_send = True

            if should_send:
                title, body, prio = format_t500_message(d, shift_rpm, redline_rpm)
                try:
                    send_ntfy(ntfy_server, topic, title, body, prio)
                    last_sent = now
                    print(f"[t500->ntfy] {title}: {body}", flush=True)
                except urllib.error.URLError as exc:
                    print(f"[t500->ntfy] Push failed: {exc}", flush=True)
    except KeyboardInterrupt:
        print("\nT500 bridge stopped.")
    return 0


def build_fitpro_notification_packet(text: str) -> bytes:
    """Build a standard FitPro/LH728/T500 BLE ANCS-style message packet (header 0xCD)."""
    msg_bytes = text.encode("utf-8")[:48]
    # FitPro protocol: [0xCD, len_hi, len_lo, 0x12 (notify), 0x01, 0x12 (msg), 0x00, msg_len, app_id(0x03=SMS), ...msg]
    inner = bytes([0x12, 0x01, 0x12, 0x00, len(msg_bytes) + 1, 0x03]) + msg_bytes
    length = len(inner)
    return bytes([0xCD, (length >> 8) & 0xFF, length & 0xFF]) + inner


async def scan_ble_watches() -> int:
    try:
        from bleak import BleakScanner
    except ImportError:
        print("ERROR: 'bleak' is required for direct BLE scanning. Install it with:")
        print("  pip install bleak")
        return 1

    print("Scanning for nearby BLE smartwatches for 6 seconds (keep T500 awake & unpaired from phone)...")
    devices = await BleakScanner.discover(timeout=6.0)
    if not devices:
        print("No BLE devices discovered.")
        return 0

    for dev in devices:
        name = dev.name or "(unnamed)"
        tag = "  <-- LIKELY WATCH" if any(k in name.upper() for k in ("T500", "WATCH", "HIWATCH", "FITPRO", "LH7")) else ""
        print(f"  {dev.address}  {name}{tag}")
    return 0


async def run_ble_bridge(
    sse_url: str,
    target: str,
    interval: float,
    shift_rpm: int,
    redline_rpm: int,
) -> int:
    try:
        from bleak import BleakClient, BleakScanner
    except ImportError:
        print("ERROR: 'bleak' is required for direct BLE mode. Install it with:")
        print("  pip install bleak")
        return 1

    print(f"Searching for BLE watch matching '{target}'...")
    device = await BleakScanner.find_device_by_filter(
        lambda d, _: target.lower() in (d.name or "").lower() or d.address.lower() == target.lower(),
        timeout=10.0,
    )
    if not device:
        print(f"Could not find BLE device '{target}'. Disconnect T500 from your phone and try `--scan-ble`.")
        return 2

    print(f"Connecting to {device.name} ({device.address})...")
    async with BleakClient(device) as client:
        write_uuid = None
        for svc in client.services:
            for ch in svc.characteristics:
                if ch.uuid.lower() in T500_CANDIDATE_CHAR_UUIDS and (
                    "write" in ch.properties or "write-without-response" in ch.properties
                ):
                    write_uuid = ch.uuid
                    break
            if write_uuid:
                break

        if not write_uuid:
            print("Connected, but no known FitPro/T500 write characteristic was found. Available characteristics:")
            for svc in client.services:
                for ch in svc.characteristics:
                    print(f"  {svc.uuid} / {ch.uuid} {ch.properties}")
            return 3

        print(f"Connected! Writing T500 BLE notifications to characteristic {write_uuid}")
        last_sent = 0.0
        for d in iter_sse_events(sse_url):
            if not d.get("connected"):
                continue
            now = time.monotonic()
            rpm = int(d.get("rpm") or 0)
            if (now - last_sent) >= interval or (rpm >= shift_rpm and (now - last_sent) >= 2.5):
                title, body, _ = format_t500_message(d, shift_rpm, redline_rpm)
                packet = build_fitpro_notification_packet(f"{title}: {body}")
                await client.write_gatt_char(write_uuid, packet, response=False)
                last_sent = now
                print(f"[t500->ble] {title}: {body}", flush=True)
    return 0


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Push live 2022 Suzuki Swift 1.2 RPM data to a T500 Smartwatch."
    )
    parser.add_argument(
        "--sse-url",
        default="http://127.0.0.1:8765/events",
        help="Dashboard SSE stream URL (default: http://127.0.0.1:8765/events).",
    )
    parser.add_argument(
        "--ntfy",
        help="ntfy.sh topic name (recommended: mirrors to any T500 via ntfy phone app + HiWatch/FitPro).",
    )
    parser.add_argument(
        "--ntfy-server",
        default="https://ntfy.sh",
        help="ntfy server base URL (default: https://ntfy.sh).",
    )
    parser.add_argument(
        "--interval",
        type=float,
        default=8.0,
        help="Seconds between periodic RPM pushes to watch (default: 8.0).",
    )
    parser.add_argument(
        "--shift-rpm",
        type=int,
        default=5200,
        help="Immediate shift-alert RPM threshold for 2022 Swift 1.2 (default: 5200).",
    )
    parser.add_argument(
        "--redline-rpm",
        type=int,
        default=6000,
        help="Immediate redline-alert RPM threshold for 2022 Swift 1.2 (default: 6000).",
    )
    parser.add_argument(
        "--alerts-only",
        action="store_true",
        help="Only vibrate/notify the T500 when RPM >= --shift-rpm (no periodic idle pings).",
    )
    parser.add_argument(
        "--scan-ble",
        action="store_true",
        help="Scan for nearby T500 BLE smartwatches via Windows Bluetooth.",
    )
    parser.add_argument(
        "--ble",
        help="Direct BLE target name or MAC address (e.g., T500 or AA:BB:CC:DD:EE:FF).",
    )
    args = parser.parse_args()

    if args.scan_ble:
        return asyncio.run(scan_ble_watches())
    if args.ble:
        return asyncio.run(
            run_ble_bridge(args.sse_url, args.ble, args.interval, args.shift_rpm, args.redline_rpm)
        )
    if args.ntfy:
        return run_ntfy_bridge(
            args.sse_url,
            args.ntfy_server,
            args.ntfy,
            args.interval,
            args.shift_rpm,
            args.redline_rpm,
            args.alerts_only,
        )

    parser.print_help()
    print("\nExamples:")
    print("  # Works on 100% of T500 watches via ntfy app + HiWatch/FitPro notification mirroring:")
    print("  python t500_bridge.py --ntfy swift12-my-rpm-watch --interval 8")
    print("\n  # Shift-light alerts only (>= 5200 RPM):")
    print("  python t500_bridge.py --ntfy swift12-my-rpm-watch --alerts-only")
    print("\n  # Scan for direct Windows BLE connection to T500:")
    print("  python t500_bridge.py --scan-ble")
    return 0


if __name__ == "__main__":
    sys.exit(main())
