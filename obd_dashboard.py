#!/usr/bin/env python3
"""Real-time 2022 Suzuki Swift 1.2 (K12M) OBD-II / KWP2000-over-CAN Dashboard Server.

Streams live engine RPM, battery voltage, temperature sensors, DTC count, and
raw KWP2000 21 00 ECU bytes over Server-Sent Events (SSE) to:
  - Full desktop dashboard: http://127.0.0.1:8765/
  - T500 240x240 watch UI : http://<LAN-IP>:8765/watch
  - JSON telemetry API    : http://127.0.0.1:8765/api/latest
  - Calibration sync API  : http://127.0.0.1:8765/api/calibration
"""

from __future__ import annotations

import argparse
import json
import math
import queue
import re
import socket
import sys
import threading
import time
import urllib.parse
import urllib.request
import webbrowser
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any

import serial

from obd_scanner import (
    _printable_ascii,
    find_obd_bluetooth_ports,
    parse_isotp_can_frames,
    send_at_command,
    send_at_lines,
)

UI_HTML_PATH = Path(__file__).with_name("dashboard_ui.html")
WATCH_HTML_PATH = Path(__file__).with_name("watch_ui.html")
CAL_JSON_PATH = Path(__file__).with_name("swift_calibration.json")
FUEL_PRICE_JSON_PATH = Path(__file__).with_name("swift_fuel_price.json")
AA_FUEL_AJAX_URL = "https://aa.co.za/wp-admin/admin-ajax.php"
DEFAULT_INLAND_93_ZAR = 26.35
DEFAULT_INLAND_93_DATE = "2026-12-02"

# 2022 Suzuki Swift 1.2 (K12M) standard cluster limits
SWIFT_MAX_RPM = 8000
SWIFT_IDLE_MIN = 650
SWIFT_IDLE_MAX = 800
SWIFT_SHIFT_RPM = 5200
SWIFT_REDLINE_RPM = 6000
SWIFT_REV_LIMIT_RPM = 6200

DEFAULT_CALIBRATION: dict[str, Any] = {
    "idx": 23,
    "width": 2,
    "scale": 0.4375,  # Maps warm idle raw ~1716 -> ~751 RPM (2022 Swift 1.2 nominal idle 750 RPM)
    "label": "Swift 1.2 u16[23..24] × 0.4375",
}


def load_calibration() -> dict[str, Any]:
    if CAL_JSON_PATH.exists():
        try:
            data = json.loads(CAL_JSON_PATH.read_text(encoding="utf-8"))
            if (
                isinstance(data, dict)
                and isinstance(data.get("idx"), int)
                and data.get("width") in (1, 2)
                and isinstance(data.get("scale"), (int, float))
                and data["scale"] > 0
            ):
                return {
                    "idx": max(0, min(31, int(data["idx"]))),
                    "width": int(data["width"]),
                    "scale": float(data["scale"]),
                    "label": str(data.get("label") or f"B[{data['idx']}] × {data['scale']}"),
                }
        except Exception:
            pass
    return dict(DEFAULT_CALIBRATION)


def save_calibration(cal: dict[str, Any]) -> None:
    try:
        CAL_JSON_PATH.write_text(json.dumps(cal, indent=2), encoding="utf-8")
    except OSError:
        pass


def load_cached_fuel_price() -> dict[str, Any]:
    if FUEL_PRICE_JSON_PATH.exists():
        try:
            data = json.loads(FUEL_PRICE_JSON_PATH.read_text(encoding="utf-8"))
            price = float(data.get("zar_per_l", 0))
            if 5.0 <= price <= 100.0:
                return {
                    "zar_per_l": price,
                    "effective_date": str(data.get("effective_date") or DEFAULT_INLAND_93_DATE),
                    "source": str(data.get("source") or "Cached 93"),
                    "fetched_ts": float(data.get("fetched_ts", 0)),
                }
        except Exception:
            pass
    return {
        "zar_per_l": DEFAULT_INLAND_93_ZAR,
        "effective_date": DEFAULT_INLAND_93_DATE,
        "source": "Default 93",
        "fetched_ts": 0.0,
    }


def fetch_aa_inland_93_price() -> dict[str, Any] | None:
    """Pull official South Africa Inland 93 Unleaded (ULP) price from AA South Africa."""
    try:
        body_data = urllib.parse.urlencode({"action": "getFuelPricesStart"}).encode("ascii")
        req = urllib.request.Request(
            AA_FUEL_AJAX_URL,
            data=body_data,
            headers={
                "Content-Type": "application/x-www-form-urlencoded",
                "Referer": "https://aa.co.za/fuel-pricing/",
                "User-Agent": "SwiftOBD/1.0",
            },
        )
        with urllib.request.urlopen(req, timeout=10) as resp:
            parsed = json.loads(resp.read().decode("utf-8", errors="replace"))
        prices = parsed[0]["prices"]
        if not prices.get("ok"):
            return None
        latest = prices["fuelPrices"][0]
        price = float(latest["unleaded93Inland"])
        if not (5.0 <= price <= 100.0):
            return None
        info = {
            "zar_per_l": round(price, 2),
            "effective_date": str(latest.get("updatedOn") or "Live"),
            "source": "AA SA 93",
            "fetched_ts": time.time(),
        }
        try:
            FUEL_PRICE_JSON_PATH.write_text(json.dumps(info, indent=2), encoding="utf-8")
        except OSError:
            pass
        return info
    except Exception:
        return None


def classify_swift_rpm(rpm: int) -> str:
    if rpm >= SWIFT_REDLINE_RPM:
        return "redline"
    if rpm >= SWIFT_SHIFT_RPM:
        return "shift"
    if SWIFT_IDLE_MIN <= rpm <= SWIFT_IDLE_MAX:
        return "idle"
    return "normal"


def get_lan_ip() -> str:
    try:
        with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
            s.connect(("8.8.8.8", 80))
            return s.getsockname()[0]
    except OSError:
        return "127.0.0.1"


class TelemetryHub:
    """Thread-safe pub/sub broker and calibration store for dashboard & T500 clients."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._subscribers: set[queue.Queue[str]] = set()
        self.calibration: dict[str, Any] = load_calibration()
        self.fuel_price: dict[str, Any] = load_cached_fuel_price()
        self.trip_fuel_ml: float = 0.0
        self._last_fuel_ts: float | None = None
        self.latest: dict[str, Any] = {
            "connected": False,
            "mode": None,
            "port": None,
            "protocol": "Initializing...",
            "vin": None,
            "ecu_software": None,
            "dtc_count": None,
            "voltage": None,
            "rpm": 0,
            "rpm_zone": "normal",
            "coolant_c": None,
            "engine_temp_c": None,
            "throttle_pct": None,
            "fuel_lh": None,
            "fuel_ml_s": None,
            "trip_fuel_ml": 0.0,
            "fuel_price_zar_per_l": self.fuel_price["zar_per_l"],
            "fuel_price_date": self.fuel_price["effective_date"],
            "fuel_price_source": self.fuel_price["source"],
            "trip_cost_zar": 0.0,
            "speed_kmh": 0.0,
            "latency_ms": 0,
            "kwp_bytes": [],
            "calibration": dict(self.calibration),
            "error": None,
            "ts": time.time(),
        }

    def get_calibration(self) -> dict[str, Any]:
        with self._lock:
            return dict(self.calibration)

    def set_calibration(self, new_cal: dict[str, Any]) -> dict[str, Any]:
        cleaned = {
            "idx": max(0, min(31, int(new_cal.get("idx", 23)))),
            "width": 1 if int(new_cal.get("width", 2)) == 1 else 2,
            "scale": max(0.001, float(new_cal.get("scale", 0.4375))),
            "label": str(new_cal.get("label") or "Custom Swift Calibration"),
        }
        with self._lock:
            self.calibration = cleaned
        save_calibration(cleaned)
        return dict(cleaned)

    def compute_kwp_rpm(self, body: list[int]) -> int:
        cal = self.get_calibration()
        idx = cal["idx"]
        width = cal["width"]
        if len(body) <= idx + width - 1:
            return 0
        raw = ((body[idx] << 8) | body[idx + 1]) if width == 2 else body[idx]
        return min(SWIFT_MAX_RPM, max(0, round(raw * cal["scale"])))

    def subscribe(self) -> queue.Queue[str]:
        q: queue.Queue[str] = queue.Queue(maxsize=32)
        with self._lock:
            self._subscribers.add(q)
            initial = json.dumps(self.latest)
        q.put_nowait(initial)
        return q

    def unsubscribe(self, q: queue.Queue[str]) -> None:
        with self._lock:
            self._subscribers.discard(q)

    def refresh_fuel_price(self, force: bool = False) -> dict[str, Any]:
        with self._lock:
            age = time.time() - float(self.fuel_price.get("fetched_ts", 0))
            current = dict(self.fuel_price)
        if not force and age < 12 * 3600:
            return current
        fresh = fetch_aa_inland_93_price()
        if fresh:
            with self._lock:
                self.fuel_price = fresh
                self.latest["fuel_price_zar_per_l"] = fresh["zar_per_l"]
                self.latest["fuel_price_date"] = fresh["effective_date"]
                self.latest["fuel_price_source"] = fresh["source"]
                self.latest["trip_cost_zar"] = round((self.trip_fuel_ml / 1000.0) * fresh["zar_per_l"], 2)
                self._broadcast_locked(json.dumps(self.latest))
            return dict(fresh)
        return current

    def reset_fuel(self) -> float:
        with self._lock:
            self.trip_fuel_ml = 0.0
            self._last_fuel_ts = time.monotonic()
            self.latest["trip_fuel_ml"] = 0.0
            self.latest["trip_cost_zar"] = 0.0
            self.latest["ts"] = time.time()
            encoded = json.dumps(self.latest)
            self._broadcast_locked(encoded)
        return 0.0

    def _broadcast_locked(self, encoded: str) -> None:
        dead: list[queue.Queue[str]] = []
        for q in self._subscribers:
            try:
                if q.full():
                    try:
                        q.get_nowait()
                    except queue.Empty:
                        pass
                q.put_nowait(encoded)
            except Exception:
                dead.append(q)
        for q in dead:
            self._subscribers.discard(q)

    def publish(self, payload: dict[str, Any]) -> None:
        payload["ts"] = time.time()
        payload["calibration"] = self.get_calibration()
        now_mono = time.monotonic()
        with self._lock:
            if payload.get("connected") and payload.get("fuel_ml_s") is not None:
                if self._last_fuel_ts is not None:
                    dt = min(1.0, max(0.0, now_mono - self._last_fuel_ts))
                    self.trip_fuel_ml += float(payload["fuel_ml_s"]) * dt
                self._last_fuel_ts = now_mono
            elif not payload.get("connected"):
                self._last_fuel_ts = None
            payload["trip_fuel_ml"] = round(self.trip_fuel_ml, 2)
            price = float(self.fuel_price["zar_per_l"])
            payload["fuel_price_zar_per_l"] = price
            payload["fuel_price_date"] = self.fuel_price["effective_date"]
            payload["fuel_price_source"] = self.fuel_price["source"]
            payload["trip_cost_zar"] = round((self.trip_fuel_ml / 1000.0) * price, 2)
            encoded = json.dumps(payload)
            self.latest = dict(payload)
            self._broadcast_locked(encoded)


def _parse_voltage(raw: str) -> float | None:
    match = re.search(r"(\d{1,2}\.\d{1,2})\s*V?", raw or "", re.IGNORECASE)
    if not match:
        return None
    val = float(match.group(1))
    return val if 6.0 <= val <= 18.5 else None


def _parse_obd_pid_bytes(lines: list[str], mode_resp: str, pid: str) -> list[int] | None:
    target = (mode_resp + pid).upper()
    for line in lines:
        cleaned = line.replace(" ", "").upper()
        idx = cleaned.find(target)
        if idx != -1:
            hex_tail = cleaned[idx + len(target) :]
            if len(hex_tail) >= 2 and len(hex_tail) % 2 == 0:
                try:
                    return list(bytes.fromhex(hex_tail))
                except ValueError:
                    pass
    return None


class ScannerWorker(threading.Thread):
    """Background worker maintaining a live ELM327 serial stream."""

    def __init__(
        self,
        hub: TelemetryHub,
        port: str | None,
        baudrate: int,
        bt_name: str,
        poll_delay: float,
        demo: bool = False,
    ) -> None:
        super().__init__(daemon=True)
        self.hub = hub
        self.explicit_port = port
        self.baudrate = baudrate
        self.bt_name = bt_name
        self.poll_delay = poll_delay
        self.demo = demo
        self.stop_event = threading.Event()

    def _run_demo(self) -> None:
        t0 = time.monotonic()
        while not self.stop_event.is_set():
            t = time.monotonic() - t0
            accel = max(0.0, math.sin(t * 0.4)) ** 2
            rpm = int(750 + 35 * math.sin(t * 2.1) + (3400 * accel))
            throttle = max(0.0, min(100.0, 12.0 + 65.0 * accel + 2.0 * math.sin(t * 1.3)))
            speed = max(0.0, 78.0 * accel)
            coolant = int(86 + 3 * math.sin(t * 0.08))
            eng_temp = int(92 + 4 * math.sin(t * 0.09))
            fuel_lh = max(0.25, min(22.0, 0.60 * (rpm / 750.0) * (1.0 + 2.6 * (throttle / 100.0))))
            cal = self.hub.get_calibration()
            raw_u16 = int(rpm / cal["scale"])
            sim_bytes = [0xFF] * 32
            sim_bytes[15] = 0x02
            sim_bytes[17] = eng_temp + 40
            sim_bytes[18] = coolant + 40
            sim_bytes[21] = coolant - 12 + 40
            sim_bytes[23] = (raw_u16 >> 8) & 0xFF
            sim_bytes[24] = raw_u16 & 0xFF
            sim_bytes[27] = max(0, min(254, int(143 + throttle * 0.85)))
            self.hub.publish(
                {
                    "connected": True,
                    "mode": "kwp2000",
                    "port": "DEMO",
                    "protocol": "DEMO Swift 1.2 KWP2000-CAN",
                    "vin": "MBHCZC63S00DEMO01",
                    "ecu_software": "Hattori Bosch.GS_248_0187.Switch (DEMO)",
                    "dtc_count": 0,
                    "voltage": 13.7,
                    "rpm": rpm,
                    "rpm_zone": classify_swift_rpm(rpm),
                    "coolant_c": coolant,
                    "engine_temp_c": eng_temp,
                    "throttle_pct": round(throttle, 1),
                    "fuel_lh": round(fuel_lh, 2),
                    "fuel_ml_s": round(fuel_lh / 3.6, 2),
                    "speed_kmh": round(speed, 1),
                    "latency_ms": 14,
                    "kwp_bytes": sim_bytes,
                    "error": None,
                }
            )
            time.sleep(0.033)

    def _select_ports(self) -> list[str]:
        if self.explicit_port:
            return [self.explicit_port]
        candidates = find_obd_bluetooth_ports(self.bt_name)
        return [p for p, _ in candidates]

    def run(self) -> None:
        if self.demo:
            self._run_demo()
            return

        while not self.stop_event.is_set():
            ports = self._select_ports()
            if not ports:
                self.hub.publish(
                    {
                        **self.hub.latest,
                        "connected": False,
                        "error": "No paired OBD-II Bluetooth COM port found",
                    }
                )
                time.sleep(2.5)
                continue

            connected_once = False
            for port in ports:
                if self.stop_event.is_set():
                    return
                try:
                    self._stream_from_port(port)
                    connected_once = True
                except Exception as exc:
                    print(f"[scanner] {port} disconnected/error: {exc}", flush=True)
                    self.hub.publish(
                        {
                            **self.hub.latest,
                            "connected": False,
                            "port": port,
                            "error": str(exc),
                        }
                    )
            if not connected_once:
                time.sleep(2.0)

    def _stream_from_port(self, port: str) -> None:
        print(f"[scanner] Opening {port} @ {self.baudrate} baud...", flush=True)
        with serial.Serial(port, self.baudrate, timeout=0.025, write_timeout=2.0) as ser:
            time.sleep(0.25)
            atz = send_at_command(ser, "ATZ", timeout=3.0)
            if not any(k in atz.upper() for k in ("ELM", "OBD", "STN", "OK")):
                raise RuntimeError(f"ELM327 did not respond on {port}: {atz!r}")

            send_at_command(ser, "ATE0", 1.0)
            send_at_command(ser, "ATL0", 1.0)
            send_at_command(ser, "ATS0", 1.0)
            send_at_command(ser, "ATAL", 1.0)
            send_at_command(ser, "ATAT2", 1.0)
            voltage = _parse_voltage(send_at_command(ser, "ATRV", 1.2))

            # 1. Try standard OBD-II Mode 01
            send_at_command(ser, "ATH0", 1.0)
            send_at_command(ser, "ATSP0", 1.0)
            pid00 = send_at_command(ser, "0100", 5.0)
            if "4100" in pid00.replace(" ", "").upper():
                self._stream_standard_obd(ser, port, voltage)
                return

            # 2. Fall back to KWP2000-over-CAN (7E0 -> 7E8, Protocol 6)
            send_at_command(ser, "ATH1", 1.0)
            send_at_command(ser, "ATSP6", 1.0)
            send_at_command(ser, "ATCAF1", 1.0)
            send_at_command(ser, "ATSH7E0", 1.0)
            send_at_command(ser, "ATCRA7E8", 1.0)
            send_at_command(ser, "ATST32", 1.0)
            send_at_command(ser, "ATAT2", 1.0)

            tp_lines = send_at_lines(ser, "3E", 1.8)
            tp_payload, _, _ = parse_isotp_can_frames(tp_lines)
            vin_lines = send_at_lines(ser, "1A90", 2.0)
            vin_payload, _, _ = parse_isotp_can_frames(vin_lines)

            if not (
                (tp_payload and tp_payload[0] == 0x7E)
                or (vin_payload and vin_payload[:2] == b"\x5A\x90")
            ):
                raise RuntimeError(f"Adapter OK ({voltage}V), but ECU not responding (ignition off?)")

            vin = None
            if vin_payload and vin_payload[:2] == b"\x5A\x90":
                vin = vin_payload[2:].rstrip(b"\x00\xFF").decode("ascii", errors="replace").strip()

            time.sleep(0.04)
            d0_payload, _, _ = parse_isotp_can_frames(send_at_lines(ser, "21D0", 1.8))
            ecu_sw = (
                _printable_ascii(d0_payload[2:])
                if d0_payload and d0_payload[:2] == b"\x61\xD0"
                else "KWP2000-CAN ECU"
            )

            time.sleep(0.04)
            dtc_payload, _, _ = parse_isotp_can_frames(send_at_lines(ser, "1800FF00", 1.8))
            dtc_count = (
                int(dtc_payload[1])
                if dtc_payload and len(dtc_payload) >= 2 and dtc_payload[0] == 0x58
                else None
            )

            # Low-latency CAN tuning: probe frame count and tighten ATST to 48ms (0x0C)
            probe_lines = send_at_lines(ser, "2100", 1.2)
            frame_count = sum(
                1
                for ln in probe_lines
                if ln.replace(" ", "").upper().startswith("7E8")
                and not ln.replace(" ", "").upper()[3:].startswith("037F")
            )
            send_at_command(ser, "ATST0C", 0.6)

            live_cmd = "2100"
            if 4 <= frame_count <= 9:
                fast_cmd = f"2100{frame_count}"
                fast_payload, _, _ = parse_isotp_can_frames(send_at_lines(ser, fast_cmd, 0.7))
                if fast_payload and len(fast_payload) >= 28 and fast_payload[:2] == b"\x61\x00":
                    live_cmd = fast_cmd

            print(
                f"[scanner] KWP2000-CAN live on {port} ({live_cmd})! VIN={vin}, ECU={ecu_sw}, DTCs={dtc_count}",
                flush=True,
            )

            last_volt_ts = time.monotonic()
            last_good_ts = time.monotonic()
            last_valid_rpm = 0
            zero_rpm_streak = 0
            consecutive_misses = 0
            relaxed_timeout = False
            while not self.stop_event.is_set():
                now = time.monotonic()
                if now - last_volt_ts >= 10.0:
                    v = _parse_voltage(send_at_command(ser, "ATRV", 0.45))
                    if v is not None:
                        voltage = v
                    last_volt_ts = now

                t_poll = time.monotonic()
                lines = send_at_lines(ser, live_cmd, 0.55)
                rtt_ms = max(1, int((time.monotonic() - t_poll) * 1000))
                payload, _, _ = parse_isotp_can_frames(lines)
                if payload and len(payload) >= 28 and payload[:2] == b"\x61\x00":
                    last_good_ts = time.monotonic()
                    consecutive_misses = 0
                    body = list(payload[2:])
                    cand_rpm = self.hub.compute_kwp_rpm(body)
                    if cand_rpm == 0 and last_valid_rpm >= 900:
                        zero_rpm_streak += 1
                        rpm_est = last_valid_rpm if zero_rpm_streak < 3 else 0
                    else:
                        zero_rpm_streak = 0
                        rpm_est = cand_rpm
                    if rpm_est > 0:
                        last_valid_rpm = rpm_est
                    elif zero_rpm_streak >= 3:
                        last_valid_rpm = 0

                    # Bosch ME17 native thermal scaling (0.75 * A - 48) on B21 / B17
                    coolant_est = (
                        round(body[21] * 0.75 - 48.0)
                        if len(body) > 21 and 0 < body[21] < 0xFE
                        else None
                    )
                    eng_temp_est = (
                        round(body[17] * 0.75 - 48.0)
                        if len(body) > 17 and 0 < body[17] < 0xFE
                        else coolant_est
                    )
                    if len(body) > 27 and body[27] != 0xFF:
                        delta = max(0, body[27] - 143)
                        rpm_load = max(0, rpm_est - 750) / 5250.0 * 65.0
                        throttle_est = min(100.0, max(delta * 1.15, rpm_load * 0.65 + delta * 0.65))
                    else:
                        throttle_est = max(0.0, min(100.0, max(0, rpm_est - 700) / 5300.0 * 80.0))
                    fuel_lh = (
                        0.0
                        if rpm_est < 250
                        else max(0.25, min(22.0, 0.60 * (rpm_est / 750.0) * (1.0 + 2.6 * (throttle_est / 100.0))))
                    )
                    self.hub.publish(
                        {
                            "connected": True,
                            "mode": "kwp2000",
                            "port": port,
                            "protocol": f"KWP2000-CAN ({live_cmd})",
                            "vin": vin,
                            "ecu_software": ecu_sw,
                            "dtc_count": dtc_count,
                            "voltage": voltage,
                            "rpm": rpm_est,
                            "rpm_zone": classify_swift_rpm(rpm_est),
                            "coolant_c": coolant_est,
                            "engine_temp_c": eng_temp_est,
                            "throttle_pct": round(throttle_est, 1),
                            "fuel_lh": round(fuel_lh, 2),
                            "fuel_ml_s": round(fuel_lh / 3.6, 2),
                            "speed_kmh": 0.0,
                            "latency_ms": rtt_ms,
                            "kwp_bytes": body,
                            "error": None,
                        }
                    )
                else:
                    consecutive_misses += 1
                    if live_cmd != "2100" and consecutive_misses == 2:
                        live_cmd = "2100"
                    elif not relaxed_timeout and consecutive_misses == 3:
                        relaxed_timeout = True
                        send_at_command(ser, "ATST24", 0.5)
                    elif consecutive_misses == 5:
                        send_at_lines(ser, "3E", 0.4)
                    if time.monotonic() - last_good_ts >= 4.0:
                        raise RuntimeError("ECU silent for 4s (ignition off)")
                    time.sleep(0.015)

                if self.poll_delay > 0:
                    time.sleep(self.poll_delay)

    def _stream_standard_obd(
        self, ser: serial.Serial, port: str, voltage: float | None
    ) -> None:
        proto = send_at_command(ser, "ATDP", 1.2)
        send_at_command(ser, "ATAT2", 0.8)
        send_at_command(ser, "ATST14", 0.8)
        fast_probe = _parse_obd_pid_bytes(send_at_lines(ser, "010C1", 0.6), "41", "0C")
        hint = "1" if fast_probe and len(fast_probe) >= 2 else ""
        print(f"[scanner] Standard OBD-II live on {port} ({proto}, hint={hint!r})", flush=True)

        last_slow_ts = 0.0
        slow_idx = 0
        cycle = 0
        coolant_c: int | None = None
        throttle_pct: float | None = None
        speed_kmh = 0.0
        tps_misses = 0
        spd_misses = 0

        while not self.stop_event.is_set():
            t_poll = time.monotonic()
            rpm_bytes = _parse_obd_pid_bytes(send_at_lines(ser, f"010C{hint}", 0.55), "41", "0C")
            rpm = ((rpm_bytes[0] << 8) | rpm_bytes[1]) / 4.0 if rpm_bytes and len(rpm_bytes) >= 2 else None

            if cycle % 2 == 0 and tps_misses < 3:
                tps_b = _parse_obd_pid_bytes(send_at_lines(ser, f"0111{hint}", 0.4), "41", "11")
                if tps_b:
                    throttle_pct = round(tps_b[0] * 100.0 / 255.0, 1)
                    tps_misses = 0
                else:
                    tps_misses += 1
            elif cycle % 2 == 1 and spd_misses < 3:
                spd_b = _parse_obd_pid_bytes(send_at_lines(ser, f"010D{hint}", 0.4), "41", "0D")
                if spd_b:
                    speed_kmh = float(spd_b[0])
                    spd_misses = 0
                else:
                    spd_misses += 1

            now = time.monotonic()
            if now - last_slow_ts >= 3.0:
                if slow_idx % 2 == 0:
                    v = _parse_voltage(send_at_command(ser, "ATRV", 0.45))
                    if v is not None:
                        voltage = v
                else:
                    ect = _parse_obd_pid_bytes(send_at_lines(ser, f"0105{hint}", 0.45), "41", "05")
                    if ect:
                        coolant_c = ect[0] - 40
                slow_idx += 1
                last_slow_ts = now

            rtt_ms = max(1, int((time.monotonic() - t_poll) * 1000))
            cycle += 1

            if rpm is not None:
                rpm_int = round(rpm)
                fuel_lh = (
                    0.0
                    if rpm_int < 250
                    else round(max(0.25, min(22.0, 0.60 * (rpm_int / 750.0) * (1.0 + 2.6 * ((throttle_pct or 10.0) / 100.0)))), 2)
                )
                self.hub.publish(
                    {
                        "connected": True,
                        "mode": "obd",
                        "port": port,
                        "protocol": proto,
                        "vin": None,
                        "ecu_software": "Standard OBD-II ECU",
                        "dtc_count": None,
                        "voltage": voltage,
                        "rpm": rpm_int,
                        "rpm_zone": classify_swift_rpm(rpm_int),
                        "coolant_c": coolant_c,
                        "engine_temp_c": coolant_c,
                        "throttle_pct": throttle_pct,
                        "fuel_lh": fuel_lh,
                        "fuel_ml_s": round(fuel_lh / 3.6, 2),
                        "speed_kmh": speed_kmh,
                        "latency_ms": rtt_ms,
                        "kwp_bytes": [],
                        "error": None,
                    }
                )
            if self.poll_delay > 0:
                time.sleep(self.poll_delay)


def make_handler(hub: TelemetryHub):
    class DashboardHandler(BaseHTTPRequestHandler):
        def log_message(self, format: str, *args: Any) -> None:
            return

        def _send_file(self, path: Path, content_type: str) -> None:
            try:
                body = path.read_bytes()
            except OSError as exc:
                self.send_error(HTTPStatus.INTERNAL_SERVER_ERROR, str(exc))
                return
            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def _send_json(self, obj: Any, status: HTTPStatus = HTTPStatus.OK) -> None:
            body = json.dumps(obj).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(body)

        def do_GET(self) -> None:
            if self.path in ("/", "/index.html"):
                self._send_file(UI_HTML_PATH, "text/html; charset=utf-8")
                return

            if self.path in ("/watch", "/watch/"):
                self._send_file(WATCH_HTML_PATH, "text/html; charset=utf-8")
                return

            if self.path == "/api/latest":
                self._send_json(hub.latest)
                return

            if self.path == "/api/calibration":
                self._send_json(hub.get_calibration())
                return

            if self.path == "/events":
                self.send_response(HTTPStatus.OK)
                self.send_header("Content-Type", "text/event-stream")
                self.send_header("Cache-Control", "no-cache")
                self.send_header("Connection", "keep-alive")
                self.end_headers()
                q = hub.subscribe()
                try:
                    while True:
                        try:
                            msg = q.get(timeout=5.0)
                            self.wfile.write(f"data: {msg}\n\n".encode("utf-8"))
                            self.wfile.flush()
                        except queue.Empty:
                            self.wfile.write(b": keepalive\n\n")
                            self.wfile.flush()
                except (BrokenPipeError, ConnectionResetError, ConnectionAbortedError, OSError):
                    pass
                finally:
                    hub.unsubscribe(q)
                return

            self.send_error(HTTPStatus.NOT_FOUND, "Not Found")

        def do_POST(self) -> None:
            if self.path == "/api/calibration":
                length = int(self.headers.get("Content-Length", "0") or "0")
                raw = self.rfile.read(min(length, 4096))
                try:
                    payload = json.loads(raw.decode("utf-8"))
                    updated = hub.set_calibration(payload)
                    self._send_json(updated)
                except Exception as exc:
                    self._send_json({"error": str(exc)}, status=HTTPStatus.BAD_REQUEST)
                return

            if self.path == "/api/reset_fuel":
                hub.reset_fuel()
                self._send_json({"trip_fuel_ml": 0.0, "trip_cost_zar": 0.0})
                return

            if self.path == "/api/refresh_fuel_price":
                info = hub.refresh_fuel_price(force=True)
                self._send_json(info)
                return

            self.send_error(HTTPStatus.NOT_FOUND, "Not Found")

    return DashboardHandler


def main() -> int:
    parser = argparse.ArgumentParser(description="Live 2022 Suzuki Swift 1.2 RPM Web & T500 Dashboard Server.")
    parser.add_argument("--port", help="Serial COM port (e.g., COM10). Auto-detected if omitted.")
    parser.add_argument("--baudrate", type=int, default=38400, help="Serial baudrate (default: 38400).")
    parser.add_argument("--name", default="OBDII", help="Bluetooth device name hint (default: OBDII).")
    parser.add_argument("--host", default="0.0.0.0", help="HTTP bind host (default: 0.0.0.0 for LAN/watch access).")
    parser.add_argument("--http-port", type=int, default=8765, help="HTTP port (default: 8765).")
    parser.add_argument("--delay", type=float, default=0.0, help="Extra delay between ECU polls in seconds (default: 0.0).")
    parser.add_argument("--open", action="store_true", help="Automatically open the dashboard in your default browser.")
    parser.add_argument("--demo", action="store_true", help="Run with simulated live RPM data.")
    args = parser.parse_args()

    hub = TelemetryHub()

    def _fuel_price_sync_loop() -> None:
        while not worker.stop_event.is_set():
            info = hub.refresh_fuel_price(force=False)
            print(
                f"[fuel] Inland 93 ULP: R{info['zar_per_l']:.2f}/L ({info['effective_date']}, {info['source']})",
                flush=True,
            )
            worker.stop_event.wait(12 * 3600)

    worker = ScannerWorker(
        hub=hub,
        port=args.port,
        baudrate=args.baudrate,
        bt_name=args.name,
        poll_delay=args.delay,
        demo=args.demo,
    )
    worker.start()
    threading.Thread(target=_fuel_price_sync_loop, daemon=True).start()

    server = ThreadingHTTPServer((args.host, args.http_port), make_handler(hub))
    lan_ip = get_lan_ip()
    local_url = f"http://127.0.0.1:{args.http_port}"
    print(f"Desktop Dashboard  : {local_url}", flush=True)
    print(f"T500 240x240 Watch : http://{lan_ip}:{args.http_port}/watch", flush=True)
    print("Press Ctrl+C to stop.", flush=True)

    if args.open:
        threading.Timer(0.8, lambda: webbrowser.open(local_url)).start()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\nShutting down dashboard...")
    finally:
        worker.stop_event.set()
        server.server_close()
    return 0


if __name__ == "__main__":
    sys.exit(main())
