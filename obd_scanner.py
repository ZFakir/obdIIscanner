#!/usr/bin/env python3
"""OBD-II & KWP2000-over-CAN Bluetooth Scanner Utility & Diagnostics Tool.

Features:
  1. Auto-discovers all paired Bluetooth OBD-II (ELM327) outgoing COM ports on
     Windows via instant registry lookup (or uses --port), automatically failing
     over if an older paired adapter is offline.
  2. Runs low-level ELM327 AT diagnostics (adapter version, battery voltage,
     protocol detection, optional protocol 1-9 sweep).
  3. Pulls standard OBD-II Mode 01/03/09 telemetry via python-OBD when supported.
  4. Automatically detects KWP2000-over-CAN ECUs (such as Maruti Suzuki / Bosch
     ME17.9.61 on CAN 11-bit 500k 7E0->7E8 when Mode 01 returns 7F 01 11) and
     pulls VIN (1A 90), ECU ID/software (21 D0, 1A 80/81/95/98/99), DTCs
     (18 00 FF 00), and live KWP2000 data blocks (21 00, 21 30-36, 21 3D, 21 40).
"""

from __future__ import annotations

import argparse
import json
import re
import sys
import time
from datetime import datetime
from typing import Any

import obd
import serial
import serial.tools.list_ports

if sys.platform == "win32":
    import winreg

DEFAULT_BAUDRATES = [38400, 9600, 115200, 57600, 19200]

# ELM327 protocol IDs (ATSP1 .. ATSP9)
OBD_PROTOCOLS = [
    ("6", "ISO 15765-4 CAN (11 bit ID, 500 kbaud)"),
    ("7", "ISO 15765-4 CAN (29 bit ID, 500 kbaud)"),
    ("8", "ISO 15765-4 CAN (11 bit ID, 250 kbaud)"),
    ("9", "ISO 15765-4 CAN (29 bit ID, 250 kbaud)"),
    ("3", "ISO 9141-2 (5 baud init, 10.4 kbaud)"),
    ("4", "ISO 14230-4 KWP (5 baud init, 10.4 kbaud)"),
    ("5", "ISO 14230-4 KWP (fast init, 10.4 kbaud)"),
    ("1", "SAE J1850 PWM (41.6 kbaud)"),
    ("2", "SAE J1850 VPW (10.4 kbaud)"),
]

# Core Mode 01 live sensor commands to query via python-OBD
LIVE_COMMANDS = [
    ("RPM", "Engine RPM"),
    ("SPEED", "Vehicle Speed"),
    ("ENGINE_LOAD", "Calculated Engine Load"),
    ("COOLANT_TEMP", "Engine Coolant Temp"),
    ("INTAKE_TEMP", "Intake Air Temp"),
    ("AMBIANT_AIR_TEMP", "Ambient Air Temp"),
    ("OIL_TEMP", "Engine Oil Temp"),
    ("THROTTLE_POS", "Throttle Position"),
    ("INTAKE_PRESSURE", "Intake Manifold Pressure"),
    ("BAROMETRIC_PRESSURE", "Barometric Pressure"),
    ("MAF", "Mass Air Flow (MAF)"),
    ("TIMING_ADVANCE", "Timing Advance"),
    ("FUEL_LEVEL", "Fuel Tank Level"),
    ("FUEL_PRESSURE", "Fuel Pressure"),
    ("SHORT_FUEL_TRIM_1", "Short Term Fuel Trim (Bank 1)"),
    ("LONG_FUEL_TRIM_1", "Long Term Fuel Trim (Bank 1)"),
    ("CONTROL_MODULE_VOLTAGE", "Control Module Voltage"),
    ("RUN_TIME", "Engine Run Time"),
    ("DISTANCE_W_MIL", "Distance with MIL On"),
    ("DISTANCE_SINCE_DTC_CLEAR", "Distance Since DTC Clear"),
]


def _lookup_bt_name_windows(mac_hex: str) -> str:
    """Read a paired Bluetooth device's friendly name directly from the Windows registry."""
    if sys.platform != "win32":
        return ""
    reg_path = rf"SYSTEM\CurrentControlSet\Services\BTHPORT\Parameters\Devices\{mac_hex.lower()}"
    try:
        with winreg.OpenKey(winreg.HKEY_LOCAL_MACHINE, reg_path) as key:
            raw_name, _ = winreg.QueryValueEx(key, "Name")
            if isinstance(raw_name, bytes):
                return raw_name.rstrip(b"\x00").decode("utf-8", errors="replace")
            return str(raw_name)
    except OSError:
        return ""


def _extract_bt_mac(hwid: str) -> str | None:
    """Extract the 12-hex Bluetooth MAC from a Windows BTHENUM HWID string."""
    match = re.search(r"&([0-9A-Fa-f]{12})_C", hwid)
    if match:
        mac = match.group(1).upper()
        if mac != "000000000000":
            return mac
    return None


def find_obd_bluetooth_ports(device_name_hint: str = "OBDII") -> list[tuple[str, str]]:
    """Return candidate (port, label) tuples for paired Bluetooth OBD-II adapters."""
    ports = list(serial.tools.list_ports.comports())
    hint_lower = device_name_hint.lower()

    exact_matches: list[tuple[str, str]] = []
    other_bt_outgoing: list[tuple[str, str]] = []

    for p in ports:
        hwid = p.hwid or ""
        desc = p.description or ""
        mac = _extract_bt_mac(hwid)
        bt_name = _lookup_bt_name_windows(mac) if mac else ""

        combined = f"{bt_name} {desc} {hwid}".lower()
        if hint_lower in bt_name.lower() or "obd" in combined or "elm327" in combined:
            label = f"{bt_name or desc} ({mac or 'serial'})"
            exact_matches.append((p.device, label))
        elif mac and "00001101" in hwid.upper():
            label = f"{bt_name or desc} ({mac})"
            other_bt_outgoing.append((p.device, label))

    return exact_matches if exact_matches else other_bt_outgoing


def list_serial_ports() -> None:
    """Print all detected serial/COM ports along with Bluetooth friendly names."""
    ports = list(serial.tools.list_ports.comports())
    if not ports:
        print("  No serial/COM ports detected.")
        return
    for p in ports:
        mac = _extract_bt_mac(p.hwid or "")
        bt_name = _lookup_bt_name_windows(mac) if mac else ""
        extra = f" | BT Name: {bt_name!r}, MAC: {mac}" if mac else ""
        print(f"  - {p.device}: {p.description}{extra}")


def send_at_lines(ser: serial.Serial, cmd: str, timeout: float = 3.0) -> list[str]:
    """Send a raw AT/OBD/KWP command to an ELM327 adapter and return cleaned response lines."""
    ser.reset_input_buffer()
    ser.write((cmd.strip() + "\r").encode("ascii"))
    ser.flush()

    deadline = time.monotonic() + timeout
    chunks: list[bytes] = []
    while time.monotonic() < deadline:
        waiting = ser.in_waiting
        data = ser.read(waiting or 1)
        if data:
            chunks.append(data)
            if b">" in data:
                break
        else:
            time.sleep(0.002)

    raw = b"".join(chunks).decode("ascii", errors="replace")
    lines = [
        line.strip()
        for line in raw.replace("\r", "\n").splitlines()
        if line.strip() and line.strip() != ">"
    ]
    if lines and lines[0].upper() == cmd.strip().upper():
        lines = lines[1:]
    return lines


def send_at_command(ser: serial.Serial, cmd: str, timeout: float = 3.0) -> str:
    """Send an AT/OBD command and join cleaned response lines with ' | '."""
    return " | ".join(send_at_lines(ser, cmd, timeout=timeout))


def _is_valid_0100_reply(reply: str) -> bool:
    """Return True if an OBD-II Mode 01 PID 00 reply contains a valid 41 00 response."""
    upper = reply.upper()
    return "41 00" in upper or "4100" in upper


def parse_isotp_can_frames(
    lines: list[str], ecu_rx_id: str = "7E8"
) -> tuple[bytes | None, int | None, bool]:
    """Reassemble ISO-TP (ISO 15765-2) payload from ELM327 ATH1+ATS0 lines.

    Returns:
      (payload_bytes, expected_total_len, truncated)
    """
    frames: list[bytes] = []
    rx_upper = ecu_rx_id.upper()
    for line in lines:
        cleaned = line.replace(" ", "").upper()
        if cleaned.startswith(rx_upper):
            hex_part = cleaned[len(rx_upper):]
            if len(hex_part) >= 4 and len(hex_part) % 2 == 0:
                try:
                    frames.append(bytes.fromhex(hex_part))
                except ValueError:
                    pass

    if not frames:
        return None, None, False

    # Prefer First Frame (0x10) so preceding 7F xx 78 ResponsePending frames don't hide multi-frame replies
    first_multi = next((i for i, f in enumerate(frames) if (f[0] & 0xF0) == 0x10 and len(f) >= 2), None)
    if first_multi is not None:
        first = frames[first_multi]
        total_len = ((first[0] & 0x0F) << 8) | first[1]
        data = bytearray(first[2:])
        for f in frames[first_multi + 1 :]:
            if (f[0] & 0xF0) == 0x20:
                data.extend(f[1:])
        truncated = len(data) < total_len
        return bytes(data[:total_len]), total_len, truncated

    # Single Frame (0x0N), skipping 7F xx 78 ResponsePending
    for f in frames:
        if (f[0] & 0xF0) == 0x00:
            length = f[0] & 0x0F
            payload = f[1 : 1 + length]
            if len(payload) >= 3 and payload[0] == 0x7F and payload[2] == 0x78:
                continue
            return payload, length, False

    return None, None, False


def decode_kwp_dtc(b_high: int, b_low: int) -> str:
    """Convert a 2-byte ISO 14230 / SAE J2012 DTC into P/C/B/Uxxxx notation."""
    prefix_map = {0: "P", 1: "C", 2: "B", 3: "U"}
    prefix = prefix_map[(b_high >> 6) & 0x03]
    d1 = (b_high >> 4) & 0x03
    d2 = b_high & 0x0F
    d3 = (b_low >> 4) & 0x0F
    d4 = b_low & 0x0F
    return f"{prefix}{d1}{d2:X}{d3:X}{d4:X}"


def _printable_ascii(data: bytes) -> str:
    """Extract clean printable ASCII text from ECU identification payloads."""
    cleaned = bytes(c if 32 <= c < 127 else 32 for c in data)
    return " ".join(cleaned.decode("ascii", errors="ignore").split())


def pull_kwp2000_can_data(ser: serial.Serial) -> dict[str, Any]:
    """Query an Engine ECU over KWP2000-over-CAN (CAN 11-bit 500k, 7E0 -> 7E8)."""
    kwp: dict[str, Any] = {
        "protocol": "KWP2000-over-CAN (ISO 14230 / ISO 15765-4 11-bit 500k)",
        "tx_id": "7E0",
        "rx_id": "7E8",
        "detected": False,
        "voltage": None,
        "vin": None,
        "ecu_software": None,
        "ecu_ids": {},
        "dtc_count": None,
        "dtcs": [],
        "live_blocks": {},
        "decoded_estimates": {},
        "notes": [],
    }

    # Configure ELM327 for CAN 11-bit 500k targeting Engine ECU 7E0 -> 7E8
    send_at_command(ser, "ATE0", 1.5)
    send_at_command(ser, "ATL0", 1.5)
    send_at_command(ser, "ATH1", 1.5)
    send_at_command(ser, "ATS0", 1.5)
    send_at_command(ser, "ATAL", 1.5)
    send_at_command(ser, "ATSP6", 1.5)
    send_at_command(ser, "ATCAF1", 1.5)
    send_at_command(ser, "ATSH7E0", 1.5)
    send_at_command(ser, "ATCRA7E8", 1.5)
    send_at_command(ser, "ATSTFF", 1.5)

    kwp["voltage"] = send_at_command(ser, "ATRV", 1.5)

    # Probe TesterPresent (3E) or VIN (1A90) to verify KWP2000-over-CAN presence
    tp_lines = send_at_lines(ser, "3E", 2.0)
    tp_payload, _, _ = parse_isotp_can_frames(tp_lines)
    vin_lines = send_at_lines(ser, "1A90", 2.5)
    vin_payload, _, _ = parse_isotp_can_frames(vin_lines)

    if not ((tp_payload and tp_payload[0] == 0x7E) or (vin_payload and vin_payload[:2] == b"\x5A\x90")):
        return kwp

    kwp["detected"] = True

    # 1. Decode VIN (1A 90 -> 5A 90 <17 ASCII chars>)
    if vin_payload and vin_payload[:2] == b"\x5A\x90":
        raw_vin = vin_payload[2:].rstrip(b"\x00\xFF")
        kwp["vin"] = raw_vin.decode("ascii", errors="replace").strip()

    # 2. ECU Identification records (1A 80, 1A 81, 1A 95, 1A 98, 1A 99, 1A 9A)
    for lid, label in [
        ("80", "ecu_id_block_80"),
        ("81", "ecu_id_index_81"),
        ("95", "ecu_id_95"),
        ("98", "ecu_id_98"),
        ("99", "ecu_id_99"),
        ("9A", "ecu_id_9A"),
    ]:
        time.sleep(0.15)
        lines = send_at_lines(ser, f"1A{lid}", 2.5)
        payload, total_len, truncated = parse_isotp_can_frames(lines)
        if payload and len(payload) >= 2 and payload[0] == 0x5A:
            body = payload[2:]
            kwp["ecu_ids"][label] = {
                "cmd": f"1A{lid}",
                "bytes_received": len(payload),
                "bytes_expected": total_len,
                "truncated_by_adapter": truncated,
                "hex": body.hex().upper(),
                "ascii": _printable_ascii(body),
            }

    # 3. ECU Software / Platform string (21 D0 -> 61 D0 <ASCII>)
    time.sleep(0.2)
    d0_lines = send_at_lines(ser, "21D0", 2.5)
    d0_payload, d0_len, d0_trunc = parse_isotp_can_frames(d0_lines)
    if d0_payload and d0_payload[:2] == b"\x61\xD0":
        sw_ascii = _printable_ascii(d0_payload[2:])
        kwp["ecu_software"] = sw_ascii
        kwp["ecu_ids"]["software_21D0"] = {
            "cmd": "21D0",
            "bytes_received": len(d0_payload),
            "bytes_expected": d0_len,
            "truncated_by_adapter": d0_trunc,
            "ascii": sw_ascii,
        }

    # 4. KWP2000 DTCs (18 00 FF 00 -> 58 <count> [<hi> <lo> <status>]...)
    time.sleep(0.2)
    dtc_lines = send_at_lines(ser, "1800FF00", 2.5)
    dtc_payload, _, _ = parse_isotp_can_frames(dtc_lines)
    if dtc_payload and len(dtc_payload) >= 2 and dtc_payload[0] == 0x58:
        count = dtc_payload[1]
        kwp["dtc_count"] = count
        offset = 2
        for _ in range(count):
            if offset + 3 <= len(dtc_payload):
                code = decode_kwp_dtc(dtc_payload[offset], dtc_payload[offset + 1])
                status = dtc_payload[offset + 2]
                kwp["dtcs"].append({"code": code, "status_hex": f"0x{status:02X}"})
                offset += 3

    # 5. Live KWP2000 Data Blocks (21 xx)
    any_truncated = False
    for lid, desc in [
        ("00", "Primary Engine Live Stream (21 00)"),
        ("30", "Live Engine / Fuel Trim Block (21 30)"),
        ("32", "Compact Live Block (21 32)"),
        ("33", "Compact Live Block (21 33)"),
        ("34", "Cylinder / Timing Block (21 34)"),
        ("35", "Fuel Trim / Sensor Block (21 35)"),
        ("36", "Compact Live Block (21 36)"),
        ("3D", "Compact Live Block (21 3D)"),
        ("40", "Extended Engine Block (21 40)"),
    ]:
        time.sleep(0.25)
        lines = send_at_lines(ser, f"21{lid}", 2.5)
        payload, total_len, truncated = parse_isotp_can_frames(lines)
        if payload and len(payload) >= 2 and payload[0] == 0x61:
            body = payload[2:]
            if truncated:
                any_truncated = True
            kwp["live_blocks"][f"21{lid}"] = {
                "description": desc,
                "bytes_received": len(payload),
                "bytes_expected": total_len,
                "truncated_by_adapter": truncated,
                "hex": body.hex().upper(),
            }

            # Extract key live metrics observed in Suzuki Bosch ME17.9.61 21 00 block
            if lid == "00" and len(body) >= 28:
                raw_ect = body[17]
                raw_aux_temp = body[21]
                raw_rpm_word = (body[23] << 8) | body[24]
                kwp["decoded_estimates"]["coolant_temp_est_c"] = {
                    "value": f"{raw_ect - 40} C",
                    "raw_hex": f"0x{raw_ect:02X} (byte 17, formula A - 40)",
                }
                kwp["decoded_estimates"]["secondary_temp_est_c"] = {
                    "value": f"{raw_aux_temp - 40} C",
                    "raw_hex": f"0x{raw_aux_temp:02X} (byte 21, formula A - 40)",
                }
                kwp["decoded_estimates"]["live_word_23_24"] = {
                    "value": f"{raw_rpm_word} (raw u16)",
                    "raw_hex": f"0x{raw_rpm_word:04X} (bytes 23-24)",
                }

    if any_truncated:
        kwp["notes"].append(
            "ELM327 v1.5 adapter truncated multi-frame ISO-TP blocks > 5 CAN frames (34 bytes); "
            "short blocks (1A90, 1800FF00, 2132-2136, 213D) were received completely."
        )

    return kwp


def probe_elm327(
    port: str,
    baudrates: list[int],
    protocol: str | None = None,
    scan_protocols: bool = False,
    serial_timeout: float = 3.0,
) -> dict[str, Any]:
    """Verify serial/ELM327 AT communication, test OBD-II 0100, and detect KWP2000-over-CAN."""
    result: dict[str, Any] = {
        "port": port,
        "connected": False,
        "baudrate": None,
        "elm_version": None,
        "device_desc": None,
        "voltage": None,
        "protocol": None,
        "protocol_id": None,
        "ecu_responding": False,
        "raw_0100": None,
        "protocol_scan": [],
        "kwp2000_can": None,
        "error": None,
    }

    last_error = None
    for baud in baudrates:
        ser = None
        try:
            print(f"  Probing {port} @ {baud} baud...")
            ser = serial.Serial(
                port=port,
                baudrate=baud,
                timeout=1.0,
                write_timeout=2.0,
            )
            time.sleep(0.5)

            atz = send_at_command(ser, "ATZ", timeout=serial_timeout + 1.5)
            if not atz:
                send_at_command(ser, "", timeout=1.0)
                atz = send_at_command(ser, "ATI", timeout=serial_timeout)

            if atz and any(k in atz.upper() for k in ("ELM", "OBD", "STN", "OK")):
                send_at_command(ser, "ATE0", timeout=2.0)
                send_at_command(ser, "ATL0", timeout=2.0)
                send_at_command(ser, "ATS1", timeout=2.0)

                ati = send_at_command(ser, "ATI", timeout=2.0)
                at_desc = send_at_command(ser, "AT@1", timeout=2.0)
                voltage = send_at_command(ser, "ATRV", timeout=2.0)

                proto_cmd = f"ATSP{protocol}" if protocol else "ATSP0"
                send_at_command(ser, proto_cmd, timeout=2.0)

                pid00 = send_at_command(ser, "0100", timeout=8.0)
                proto_name = send_at_command(ser, "ATDP", timeout=2.0)
                proto_num = send_at_command(ser, "ATDPN", timeout=2.0)
                ecu_ok = _is_valid_0100_reply(pid00)

                # Optional explicit protocol sweep when AUTO fails
                if not ecu_ok and scan_protocols and not protocol:
                    print("  AUTO protocol did not reach OBD-II Mode 01. Sweeping protocols 1-9...")
                    for pid, pname in OBD_PROTOCOLS:
                        send_at_command(ser, f"ATSP{pid}", timeout=2.0)
                        reply = send_at_command(ser, "0100", timeout=6.0)
                        ok = _is_valid_0100_reply(reply)
                        result["protocol_scan"].append(
                            {"id": pid, "name": pname, "reply": reply, "ok": ok}
                        )
                        print(f"    Protocol {pid} ({pname}): {reply}")
                        if ok:
                            ecu_ok = True
                            pid00 = reply
                            proto_name = send_at_command(ser, "ATDP", timeout=2.0)
                            proto_num = pid
                            break

                # If standard OBD-II Mode 01 didn't answer, test KWP2000-over-CAN (7E0 -> 7E8)
                kwp_data = None
                if not ecu_ok:
                    print("  Standard Mode 01 not supported/unresponsive. Checking KWP2000-over-CAN (7E0 -> 7E8)...")
                    kwp_data = pull_kwp2000_can_data(ser)
                    if kwp_data["detected"]:
                        print(
                            f"  KWP2000-over-CAN ECU detected! VIN={kwp_data['vin']}, "
                            f"DTCs={kwp_data['dtc_count']}, Voltage={kwp_data['voltage']}"
                        )

                result["connected"] = True
                result["baudrate"] = baud
                result["elm_version"] = ati or atz
                result["device_desc"] = at_desc
                result["voltage"] = (kwp_data or {}).get("voltage") or voltage
                result["protocol"] = (
                    kwp_data["protocol"] if kwp_data and kwp_data["detected"] else proto_name
                )
                result["protocol_id"] = (
                    "6 (KWP2000-CAN)" if kwp_data and kwp_data["detected"] else proto_num
                )
                result["raw_0100"] = pid00
                result["ecu_responding"] = ecu_ok or bool(kwp_data and kwp_data["detected"])
                result["kwp2000_can"] = kwp_data if kwp_data and kwp_data["detected"] else None
                return result
            else:
                last_error = f"Opened {port} @ {baud} baud, unexpected/empty response: {atz!r}"
        except serial.SerialException as exc:
            last_error = str(exc)
            if any(
                token in last_error.lower()
                for token in ("permissionerror", "filenotfounderror", "semaphore timeout")
            ):
                break
        finally:
            if ser is not None and ser.is_open:
                try:
                    ser.close()
                except Exception:
                    pass
                # Allow Windows Bluetooth SPP/RFCOMM stack time to release the COM port
                time.sleep(1.5)

    result["error"] = last_error
    return result


def format_obd_value(resp: Any) -> str:
    """Safely format a python-OBD response value."""
    if resp is None or resp.is_null():
        return "N/A"
    val = resp.value
    if hasattr(val, "magnitude") and hasattr(val, "units"):
        return (
            f"{val.magnitude:.2f} {val.units}"
            if isinstance(val.magnitude, float)
            else f"{val.magnitude} {val.units}"
        )
    return str(val)


def pull_obd_data(
    port: str,
    baudrate: int | None = None,
    protocol: str | None = None,
    fast: bool = False,
    debug: bool = False,
    retries: int = 3,
) -> dict[str, Any]:
    """Connect via python-OBD and pull adapter status, vehicle info, DTCs, and live sensors."""
    if debug:
        obd.logger.setLevel(obd.logging.DEBUG)

    connection = None
    for attempt in range(1, retries + 1):
        connection = obd.OBD(
            portstr=port,
            baudrate=baudrate,
            protocol=protocol,
            fast=fast,
            timeout=10,
        )
        if connection.status() != obd.OBDStatus.NOT_CONNECTED:
            break
        connection.close()
        if attempt < retries:
            time.sleep(1.5)

    assert connection is not None

    data: dict[str, Any] = {
        "timestamp": datetime.now().isoformat(timespec="seconds"),
        "port": connection.port_name(),
        "status": connection.status(),
        "protocol_name": connection.protocol_name(),
        "protocol_id": connection.protocol_id(),
        "supported_command_count": len(connection.supported_commands),
        "adapter": {},
        "vehicle": {},
        "dtcs": [],
        "current_dtcs": [],
        "mil_status": {},
        "sensors": {},
    }

    try:
        for cmd_name in ("ELM_VERSION", "ELM_VOLTAGE"):
            cmd = getattr(obd.commands, cmd_name, None)
            if cmd:
                r = connection.query(cmd, force=True)
                data["adapter"][cmd_name] = format_obd_value(r)

        if not connection.is_connected():
            return data

        for cmd_name in ("VIN", "CALIBRATION_ID", "CVN"):
            cmd = getattr(obd.commands, cmd_name, None)
            if cmd and connection.supports(cmd):
                r = connection.query(cmd)
                if not r.is_null():
                    val = r.value
                    if isinstance(val, (bytes, bytearray)):
                        val = val.decode("ascii", errors="replace").strip()
                    data["vehicle"][cmd_name] = str(val)

        status_resp = connection.query(obd.commands.STATUS)
        if not status_resp.is_null() and status_resp.value is not None:
            st = status_resp.value
            data["mil_status"] = {
                "mil_on": getattr(st, "MIL", None),
                "dtc_count": getattr(st, "DTC_count", None),
                "ignition_type": getattr(st, "ignition_type", None),
            }

        dtc_resp = connection.query(obd.commands.GET_DTC)
        if not dtc_resp.is_null() and dtc_resp.value:
            data["dtcs"] = [{"code": c, "description": d} for c, d in dtc_resp.value]

        cur_dtc_resp = connection.query(obd.commands.GET_CURRENT_DTC)
        if not cur_dtc_resp.is_null() and cur_dtc_resp.value:
            data["current_dtcs"] = [
                {"code": c, "description": d} for c, d in cur_dtc_resp.value
            ]

        for cmd_name, label in LIVE_COMMANDS:
            cmd = getattr(obd.commands, cmd_name, None)
            if cmd and connection.supports(cmd):
                r = connection.query(cmd)
                if not r.is_null():
                    data["sensors"][cmd_name] = {
                        "label": label,
                        "value": format_obd_value(r),
                    }
    finally:
        connection.close()

    return data


def print_report(probe: dict[str, Any], obd_data: dict[str, Any] | None) -> None:
    """Print a clean human-readable report of the OBD-II / KWP2000 session."""
    print("\n" + "=" * 66)
    print("OBD-II / KWP2000 BLUETOOTH SCANNER REPORT")
    print("=" * 66)

    print(f"Port           : {probe['port']}")
    print(f"ELM327 Link    : {'OK' if probe['connected'] else 'FAILED'}")
    if probe["connected"]:
        print(f"Baudrate       : {probe['baudrate']}")
        print(f"Adapter ID     : {probe['elm_version']}")
        if probe.get("device_desc"):
            print(f"Adapter Desc   : {probe['device_desc']}")
        print(f"Battery Voltage: {probe['voltage']}")
        print(f"Protocol       : {probe['protocol']} (ID: {probe.get('protocol_id')})")
        print(f"ECU Responding : {'YES' if probe['ecu_responding'] else 'NO'}")
    else:
        print(f"Probe Error    : {probe['error']}")

    kwp = probe.get("kwp2000_can")
    if kwp and kwp.get("detected"):
        print("-" * 66)
        print("[KWP2000-over-CAN Vehicle & ECU Identity (7E0 -> 7E8)]")
        print(f"  VIN (1A 90)          : {kwp.get('vin') or 'N/A'}")
        print(f"  ECU Software (21 D0) : {kwp.get('ecu_software') or 'N/A'}")
        for k, info in kwp.get("ecu_ids", {}).items():
            if k == "software_21D0":
                continue
            ascii_str = info.get("ascii", "")
            print(f"  {info['cmd']} ({k:<15}): hex={info['hex'][:40]}{'...' if len(info['hex']) > 40 else ''}")
            if ascii_str:
                print(f"      ASCII            : {ascii_str}")

        print("\n[KWP2000 Diagnostic Trouble Codes (18 00 FF 00)]")
        print(f"  Stored DTC Count     : {kwp.get('dtc_count')}")
        if kwp.get("dtcs"):
            for item in kwp["dtcs"]:
                print(f"  - {item['code']} (status {item['status_hex']})")
        else:
            print("  None (0 fault codes stored)")

        if kwp.get("decoded_estimates"):
            print("\n[Decoded Live Telemetry Estimates (from 21 00)]")
            for k, info in kwp["decoded_estimates"].items():
                print(f"  {k:<24}: {info['value']}  [{info['raw_hex']}]")

        print("\n[Live KWP2000 Data Blocks (Service 21)]")
        for cmd_hex, blk in kwp.get("live_blocks", {}).items():
            trunc_tag = (
                f" (truncated {blk['bytes_received']}/{blk['bytes_expected']}B by adapter)"
                if blk["truncated_by_adapter"]
                else f" ({blk['bytes_received']}B complete)"
            )
            print(f"  {cmd_hex} - {blk['description']}{trunc_tag}")
            print(f"      HEX: {blk['hex']}")

        for note in kwp.get("notes", []):
            print(f"\nNote: {note}")

        print("=" * 66)
        return

    if not obd_data:
        print("=" * 66)
        return

    print("-" * 66)
    print(f"OBD Status     : {obd_data['status']}")
    print(f"OBD Protocol   : {obd_data['protocol_name'] or 'None'} (ID: {obd_data['protocol_id'] or 'None'})")
    print(f"Supported PIDs : {obd_data['supported_command_count']}")

    if obd_data["adapter"]:
        print("\n[Adapter Telemetry]")
        for k, v in obd_data["adapter"].items():
            print(f"  {k:<18}: {v}")

    if obd_data["vehicle"]:
        print("\n[Vehicle Info]")
        for k, v in obd_data["vehicle"].items():
            print(f"  {k:<18}: {v}")

    if obd_data["mil_status"]:
        mil = obd_data["mil_status"]
        print("\n[MIL / Engine Status]")
        print(f"  Check Engine Light (MIL): {'ON' if mil.get('mil_on') else 'OFF'}")
        print(f"  Stored DTC Count        : {mil.get('dtc_count')}")
        print(f"  Ignition Type           : {mil.get('ignition_type')}")

    print("\n[Diagnostic Trouble Codes (DTCs)]")
    if obd_data["dtcs"]:
        for item in obd_data["dtcs"]:
            print(f"  - {item['code']}: {item['description']}")
    else:
        print("  None (No stored DTCs)")

    if obd_data["current_dtcs"]:
        print("\n[Pending / Current DTCs]")
        for item in obd_data["current_dtcs"]:
            print(f"  - {item['code']}: {item['description']}")

    print("\n[Live Sensor Telemetry]")
    if obd_data["sensors"]:
        for _, info in obd_data["sensors"].items():
            print(f"  {info['label']:<30}: {info['value']}")
    else:
        print("  No ECU sensor data returned.")
        if not probe["ecu_responding"]:
            print("  -> Turn the vehicle ignition to ON (KOEO) or start the engine, then re-run.")

    print("=" * 66)


def main() -> int:
    parser = argparse.ArgumentParser(
        description="Connect to a Bluetooth OBD-II / KWP2000 (ELM327) scanner and pull vehicle data."
    )
    parser.add_argument(
        "--port",
        help="Serial/COM port (e.g., COM10). Auto-detected from paired Bluetooth devices if omitted.",
    )
    parser.add_argument(
        "--name",
        default="OBDII",
        help="Bluetooth device name hint for auto-detection (default: OBDII).",
    )
    parser.add_argument(
        "--baudrate",
        type=int,
        help="Force a specific baudrate (e.g., 38400 or 9600).",
    )
    parser.add_argument(
        "--protocol",
        help="Force a specific OBD protocol ID (e.g., 6 for ISO 15765-4 CAN 11/500).",
    )
    parser.add_argument(
        "--scan-protocols",
        action="store_true",
        help="If AUTO protocol fails to reach Mode 01, explicitly sweep protocols 1-9.",
    )
    parser.add_argument(
        "--watch",
        action="store_true",
        help="Continuously poll live telemetry until Ctrl+C.",
    )
    parser.add_argument(
        "--interval",
        type=float,
        default=2.0,
        help="Polling interval in seconds for --watch mode (default: 2.0).",
    )
    parser.add_argument(
        "--output",
        help="Optional path to save pulled OBD-II/KWP2000 data as JSON.",
    )
    parser.add_argument(
        "--list-ports",
        action="store_true",
        help="List all detected COM/serial ports and exit.",
    )
    parser.add_argument(
        "--debug",
        action="store_true",
        help="Enable verbose python-OBD debug logging.",
    )
    args = parser.parse_args()

    if args.list_ports:
        print("Detected serial/COM ports:")
        list_serial_ports()
        return 0

    if args.port:
        candidates = [(args.port, "user-specified")]
    else:
        candidates = find_obd_bluetooth_ports(args.name)
        if not candidates:
            print("ERROR: Could not auto-detect an OBD-II Bluetooth COM port.")
            print("Detected ports:")
            list_serial_ports()
            print("Specify a port manually with: python obd_scanner.py --port COM10")
            return 1

    baudrates = [args.baudrate] if args.baudrate else DEFAULT_BAUDRATES

    print("Step 1: Probing candidate OBD-II Bluetooth port(s)...")
    probe: dict[str, Any] | None = None
    active_port: str | None = None
    for port, label in candidates:
        print(f"Trying {port} [{label}]...")
        attempt = probe_elm327(
            port=port,
            baudrates=baudrates,
            protocol=args.protocol,
            scan_protocols=args.scan_protocols,
        )
        probe = attempt
        if attempt["connected"]:
            active_port = port
            break
        print(f"  {port} unavailable: {attempt['error']}")

    if not probe or not active_port:
        if probe:
            print_report(probe, None)
        print("\nTroubleshooting tips:")
        print("  1. Ensure the OBD-II dongle is plugged into the vehicle's OBD-II port (or powered).")
        print("  2. Ensure the adapter is within Bluetooth range and not actively used by another app/phone.")
        print("  3. Run `python obd_scanner.py --list-ports` to verify your COM port.")
        return 2

    print(
        f"  ELM327 responded on {active_port}! "
        f"({probe['elm_version']} @ {probe['baudrate']} baud, Voltage: {probe['voltage']})"
    )

    try:
        while True:
            obd_data = None
            if probe.get("kwp2000_can"):
                # In KWP2000-over-CAN mode, print report directly (and re-poll in --watch mode)
                print_report(probe, None)
                if args.output:
                    payload = {
                        "timestamp": datetime.now().isoformat(timespec="seconds"),
                        "probe": probe,
                    }
                    with open(args.output, "w", encoding="utf-8") as f:
                        json.dump(payload, f, indent=2)
                    print(f"Saved KWP2000-over-CAN data to {args.output}")
                if not args.watch:
                    break
                time.sleep(args.interval)
                # Refresh KWP2000 snapshot
                with serial.Serial(active_port, probe["baudrate"], timeout=1.0) as ser:
                    time.sleep(0.3)
                    probe["kwp2000_can"] = pull_kwp2000_can_data(ser)
                    if probe["kwp2000_can"].get("voltage"):
                        probe["voltage"] = probe["kwp2000_can"]["voltage"]
                continue

            detected_proto = args.protocol
            if not detected_proto and probe["ecu_responding"] and probe.get("protocol_id"):
                clean_id = str(probe["protocol_id"]).strip().upper().lstrip("A")
                if clean_id in {"1", "2", "3", "4", "5", "6", "7", "8", "9"}:
                    detected_proto = clean_id

            print("Step 2: Pulling standard OBD-II data via python-OBD...")
            obd_data = pull_obd_data(
                port=active_port,
                baudrate=probe["baudrate"],
                protocol=detected_proto,
                fast=False,
                debug=args.debug,
            )
            print_report(probe, obd_data)

            if args.output:
                payload = {"probe": probe, "obd": obd_data}
                with open(args.output, "w", encoding="utf-8") as f:
                    json.dump(payload, f, indent=2)
                print(f"Saved OBD-II data to {args.output}")

            if not args.watch:
                break
            time.sleep(args.interval)
    except KeyboardInterrupt:
        print("\nStopped by user.")

    return 0


if __name__ == "__main__":
    sys.exit(main())
