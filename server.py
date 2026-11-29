#!/usr/bin/env python3
"""Xiaomi 17 Pro Max Rear Screen AI Pet — Standalone Cross-Platform Local Server.

Works out-of-the-box on macOS, Windows, and Linux with ZERO external dependencies
(Python 3.9+ standard library only):
  - Built-in universal HTTP event hub (POST /api/event) for Claude Code, Codex,
    Antigravity, Cursor, Gemini CLI, DeepSeek Harness, and custom scripts.
  - One-click Hook install/uninstall API (/api/agents) powering the web console.
  - UDP LAN Auto-Discovery (port 8766) so the native Android app finds the PC
    automatically without typing IP addresses.
  - Built-in QR code generator (/api/qr.svg) and direct Wi-Fi APK download route
    (/download/MiRearPet.apk).
"""

import argparse
import errno
import hashlib
import json
import mimetypes
import os
import platform
import queue
import re
import secrets
import socket
import struct
import subprocess
import sys
import threading
import time
import urllib.request
import uuid
import zipfile
from http import HTTPStatus
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple
from urllib.parse import parse_qs, urlparse

import hook_manager
import qrcode_svg

ROOT_DIR = Path(__file__).resolve().parent
WEB_DIR = ROOT_DIR / "web"
APK_PATH = ROOT_DIR / "android" / "dist" / "MiRearPet.apk"
SHIZUKU_APK_PATH = ROOT_DIR / "android" / "dist" / "Shizuku.apk"
DISCOVERY_PORT = 8766
CLIENT_LOG_MAX_BYTES = 512 * 1024
CLIENT_LOG_KEEP_BYTES = 256 * 1024
HTTP_SOCKET_TIMEOUT_SEC = 10.0
MAX_CONCURRENT_CONNS = 64
MAX_SSE_SUBSCRIBERS = 24
_CLIENT_LOG_LOCK = threading.Lock()
_APK_META_LOCK = threading.Lock()
_APK_META_CACHE: Dict[str, Any] = {"sig": None, "meta": (0, "0.0.0", "")}


def _parse_axml_manifest_version(raw: bytes) -> Tuple[int, str]:
    """Parse versionCode & versionName from Android binary XML (AXML) inside an APK."""
    vc, vn = 0, "0.0.0"
    if len(raw) < 8 or struct.unpack_from("<H", raw, 0)[0] != 0x0003:
        return vc, vn
    strings: List[str] = []
    pos = 8
    while pos + 8 <= len(raw):
        ctype, hlen, clen = struct.unpack_from("<HHI", raw, pos)
        if clen < 8 or pos + clen > len(raw):
            break
        if ctype == 0x0001 and pos + 28 <= len(raw):  # RES_STRING_POOL_TYPE
            scount, _, flags, soff, _ = struct.unpack_from("<IIIII", raw, pos + 8)
            is_utf8 = bool(flags & (1 << 8))
            offsets_base = pos + hlen
            data_base = pos + soff
            for i in range(scount):
                if offsets_base + (i + 1) * 4 > pos + clen:
                    break
                o = struct.unpack_from("<I", raw, offsets_base + i * 4)[0]
                p = data_base + o
                if p >= pos + clen:
                    strings.append("")
                    continue
                if is_utf8:
                    b0 = raw[p]
                    p += 2 if (b0 & 0x80) else 1
                    if p >= pos + clen:
                        strings.append("")
                        continue
                    b1 = raw[p]
                    if b1 & 0x80:
                        if p + 1 >= pos + clen:
                            strings.append("")
                            continue
                        blen = ((b1 & 0x7F) << 8) | raw[p + 1]
                        p += 2
                    else:
                        blen = b1
                        p += 1
                    strings.append(raw[p : p + blen].decode("utf-8", errors="replace"))
                else:
                    if p + 2 > pos + clen:
                        strings.append("")
                        continue
                    u0 = struct.unpack_from("<H", raw, p)[0]
                    if u0 & 0x8000:
                        if p + 4 > pos + clen:
                            strings.append("")
                            continue
                        u1 = struct.unpack_from("<H", raw, p + 2)[0]
                        ulen = ((u0 & 0x7FFF) << 16) | u1
                        p += 4
                    else:
                        ulen = u0
                        p += 2
                    strings.append(raw[p : p + ulen * 2].decode("utf-16le", errors="replace"))
        elif ctype == 0x0102 and pos + 30 <= len(raw):  # RES_XML_START_ELEMENT_TYPE
            name_idx = struct.unpack_from("<i", raw, pos + 20)[0]
            attr_start, attr_size, attr_count = struct.unpack_from("<HHH", raw, pos + 24)
            el_name = strings[name_idx] if 0 <= name_idx < len(strings) else ""
            if el_name == "manifest" and attr_size >= 20:
                base = pos + hlen + attr_start
                for i in range(attr_count):
                    ap = base + i * attr_size
                    if ap + 20 > pos + clen:
                        break
                    _, aname_idx, raw_val_idx, _, _, val_type, val_data = struct.unpack_from("<iiiHBBi", raw, ap)
                    aname = strings[aname_idx] if 0 <= aname_idx < len(strings) else ""
                    if aname == "versionCode" and val_type in (0x10, 0x11):
                        vc = int(val_data)
                    elif aname == "versionName":
                        if 0 <= raw_val_idx < len(strings):
                            vn = strings[raw_val_idx]
                        elif val_type == 0x03 and 0 <= val_data < len(strings):
                            vn = strings[val_data]
                break
        pos += clen
    return vc, vn


def _read_apk_dist_metadata() -> Tuple[int, str, str]:
    """Read real (versionCode, versionName, sha256) directly from android/dist/MiRearPet.apk."""
    if not APK_PATH.is_file():
        return 0, "0.0.0", ""
    try:
        st = APK_PATH.stat()
        sig = (st.st_mtime_ns, st.st_size)
    except OSError:
        return 0, "0.0.0", ""

    with _APK_META_LOCK:
        if _APK_META_CACHE.get("sig") == sig:
            return _APK_META_CACHE["meta"]

    try:
        data = APK_PATH.read_bytes()
        sha256 = hashlib.sha256(data).hexdigest()
        vc, vn = 0, "0.0.0"
        with zipfile.ZipFile(APK_PATH, "r") as zf:
            manifest_raw = zf.read("AndroidManifest.xml")
            vc, vn = _parse_axml_manifest_version(manifest_raw)
        meta = (vc, vn, sha256)
    except Exception:
        meta = (0, "0.0.0", "")

    with _APK_META_LOCK:
        _APK_META_CACHE["sig"] = sig
        _APK_META_CACHE["meta"] = meta
    return meta

PROVIDERS = ("codex", "dsh", "antigravity", "claude", "workbuddy", "cursor", "gemini", "custom")
PRIORITY = {
    "idle": 0,
    "completed_unread": 1,
    "failed": 2,
    "running": 3,
    "waiting_user": 4,
}


def _is_good_lan_ip(ip: str) -> bool:
    if not ip or ip.startswith("127.") or ip.startswith("169.254.") or ip.startswith("198.18."):
        return False
    return bool(re.match(r"^\d{1,3}(\.\d{1,3}){3}$", ip))


def get_lan_ips() -> List[str]:
    """Cross-platform real LAN IPv4 discovery (filters Clash/VPN 198.18.x.x & loopback)."""
    candidates: List[str] = []

    def add(ip: str) -> None:
        ip = ip.strip()
        if _is_good_lan_ip(ip) and ip not in candidates:
            candidates.append(ip)

    sys_name = platform.system().lower()
    if sys_name == "darwin":
        ipconfig_bin = "/usr/sbin/ipconfig" if Path("/usr/sbin/ipconfig").exists() else "ipconfig"
        for iface in ("en0", "en1", "en2", "en3"):
            try:
                out = subprocess.check_output(
                    [ipconfig_bin, "getifaddr", iface],
                    stderr=subprocess.DEVNULL,
                    text=True,
                    timeout=1,
                ).strip()
                add(out)
            except Exception:
                pass
        if not candidates:
            try:
                ifconfig_bin = "/sbin/ifconfig" if Path("/sbin/ifconfig").exists() else "ifconfig"
                out = subprocess.check_output(
                    [ifconfig_bin], stderr=subprocess.DEVNULL, text=True, timeout=1
                )
                for match in re.findall(r"\binet\s+(\d{1,3}(?:\.\d{1,3}){3})\b", out):
                    add(match)
            except Exception:
                pass
    elif sys_name == "windows":
        try:
            out = subprocess.check_output(
                ["ipconfig"], stderr=subprocess.DEVNULL, text=True, errors="ignore", timeout=2
            )
            for match in re.findall(r"(?:IPv4[^:]*:\s*)(\d{1,3}(?:\.\d{1,3}){3})", out):
                add(match)
        except Exception:
            pass
    else:
        try:
            out = subprocess.check_output(
                ["hostname", "-I"], stderr=subprocess.DEVNULL, text=True, timeout=1
            )
            for token in out.split():
                add(token)
        except Exception:
            pass

    # Fallback UDP routing trick (no packets actually sent)
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        sock.connect(("192.0.2.1", 80))
        add(sock.getsockname()[0])
    except OSError:
        pass
    finally:
        sock.close()

    # Prefer RFC1918 private LAN ranges (192.168.x.x > 10.x.x.x > 172.16-31.x.x)
    def score(ip: str) -> int:
        if ip.startswith("192.168."):
            return 0
        if ip.startswith("10."):
            return 1
        if ip.startswith("172."):
            return 2
        return 3

    candidates.sort(key=score)
    return candidates or ["127.0.0.1"]


def get_lan_ip() -> str:
    return get_lan_ips()[0]


class UniversalStatusHub:
    """Standalone multi-agent state reducer + SSE broadcaster."""

    def __init__(self, poll_interval: float = 1.0):
        self.poll_interval = poll_interval
        self._lock = threading.Lock()
        self._subscribers: Dict[queue.Queue, str] = {}  # queue -> role ("phone" | "preview")
        self._sessions: Dict[Tuple[str, str], Dict[str, Any]] = {}
        self._recent_events: List[Dict[str, Any]] = []
        self._completion_epoch = uuid.uuid4().hex
        self._completion_seq = 0
        self._completions: List[Dict[str, Any]] = []
        self._turn_meta: Dict[Tuple[str, str, str], Dict[str, Any]] = {}
        self._agy_ax_waiting = False
        self._agy_ax_next_check = 0.0
        self._agy_ax_backoff_until = 0.0
        self._last_payload_str = ""
        with self._lock:
            self._current = self._build_snapshot_locked()
            self._last_payload_str = self._snapshot_key(self._current)
        self._stop_event = threading.Event()
        self._wake_event = threading.Event()
        self._thread = threading.Thread(target=self._watch_loop, daemon=True)

    def start(self) -> None:
        self._thread.start()

    def is_stopped(self) -> bool:
        return self._stop_event.is_set()

    def stop(self) -> None:
        self._stop_event.set()
        self._wake_event.set()
        with self._lock:
            subs = list(self._subscribers.keys())
        for q in subs:
            try:
                q.put_nowait(None)
            except queue.Full:
                try:
                    q.get_nowait()
                    q.put_nowait(None)
                except queue.Empty:
                    pass

    def accept_event(self, body: Dict[str, Any]) -> Dict[str, Any]:
        """Accept a lifecycle event from POST /api/event or POST /api/test."""
        now = time.time()
        provider = str(body.get("provider", "custom")).strip().lower()
        if provider not in PROVIDERS:
            provider = "custom"
        state = str(body.get("state", "idle")).strip().lower()
        if state not in PRIORITY:
            return {"ok": False, "error": f"Invalid state: {state}"}

        session = str(body.get("session") or "default")[:48]
        turn = str(body.get("turn") or "")[:48]
        event_name = str(body.get("event") or state)[:48]
        is_completion = bool(body.get("completion", False)) or state == "completed_unread"
        raw_seq = body.get("seq")
        seq: Optional[int] = raw_seq if isinstance(raw_seq, int) and not isinstance(raw_seq, bool) else None

        with self._lock:
            key = (provider, session)
            turn_key = (provider, session, turn) if turn else None
            meta = self._turn_meta.get(turn_key) if turn_key is not None else None

            if meta is not None:
                # Reject out-of-order older sequence numbers within the same turn
                if seq is not None and meta.get("max_seq") is not None and seq < meta["max_seq"]:
                    return {"ok": True, "provider": provider, "state": state, "ignored": "stale_seq"}
                # Reject late in-flight active states after this turn already completed
                if meta.get("completed") and not is_completion and state in ("running", "waiting_user"):
                    return {"ok": True, "provider": provider, "state": state, "ignored": "already_completed"}

            if turn_key is not None:
                if meta is None:
                    meta = {"max_seq": seq, "completed": False, "at": now}
                    self._turn_meta[turn_key] = meta
                else:
                    if seq is not None and (meta.get("max_seq") is None or seq > meta["max_seq"]):
                        meta["max_seq"] = seq
                    meta["at"] = now

            already_completed = bool(meta and meta.get("completed"))

            self._sessions[key] = {
                "provider": provider,
                "state": state,
                "at": now,
                "turn": turn,
                "event": event_name,
            }
            if is_completion and not already_completed:
                self._completion_seq += 1
                self._completions.append(
                    {
                        "provider": provider,
                        "sequence": self._completion_seq,
                        "at": now,
                    }
                )
                self._completions = self._completions[-64:]
                if meta is not None:
                    meta["completed"] = True

            self._recent_events.insert(
                0,
                {
                    "provider": provider,
                    "state": state,
                    "event": event_name,
                    "at": round(now, 3),
                },
            )
            self._recent_events = self._recent_events[:12]
            self._refresh_and_broadcast_locked()

        self._wake_event.set()
        return {"ok": True, "provider": provider, "state": state}

    def acknowledge_all(self) -> None:
        with self._lock:
            for item in self._sessions.values():
                if item.get("state") in ("completed_unread", "failed"):
                    item["state"] = "idle"
            self._refresh_and_broadcast_locked()
        self._wake_event.set()

    def clear_test_sessions(self) -> None:
        with self._lock:
            self._sessions = {k: v for k, v in self._sessions.items() if k[1] != "console-test"}
            self._refresh_and_broadcast_locked()
        self._wake_event.set()

    def _build_snapshot_locked(self) -> Dict[str, Any]:
        """Caller MUST hold self._lock."""
        now = time.time()

        # Auto-decay stale sessions so crashes never leave rear screen stuck
        alive_sessions: Dict[Tuple[str, str], Dict[str, Any]] = {}
        for key, item in self._sessions.items():
            age = now - float(item.get("at", 0))
            st = item.get("state", "idle")
            ttl = 600.0 if st in ("running", "waiting_user") else 300.0
            if age < ttl and st != "idle":
                alive_sessions[key] = item
        self._sessions = alive_sessions

        # Prune completions older than 30s and turn dedup metadata older than 180s
        self._completions = [
            c for c in self._completions if now >= float(c.get("at", 0)) and float(c.get("at", 0)) + 30.0 >= now
        ]
        self._turn_meta = {
            k: v for k, v in self._turn_meta.items() if now - float(v.get("at", 0)) < 180.0
        }

        providers: Dict[str, str] = {p: "idle" for p in PROVIDERS}
        for item in self._sessions.values():
            p = item["provider"]
            st = item["state"]
            if PRIORITY.get(st, 0) > PRIORITY.get(providers[p], 0):
                providers[p] = st

        if self._agy_ax_waiting and providers.get("antigravity") == "running":
            providers["antigravity"] = "waiting_user"

        combined = max(providers.values(), key=PRIORITY.get)
        phone_count = sum(1 for role in self._subscribers.values() if role == "phone")
        total_clients = len(self._subscribers)

        return {
            "hub_online": True,
            "stale": False,
            "providers": providers,
            "combined": combined,
            "completion_epoch": self._completion_epoch,
            "completions": list(self._completions[-16:]),
            "connected_phones": phone_count,
            "connected_clients": total_clients,
            "server_time": now,
        }

    def _snapshot_key(self, snap: Dict[str, Any]) -> str:
        seqs = [(c.get("provider"), c.get("sequence")) for c in snap.get("completions", [])]
        key_obj = {
            "providers": snap["providers"],
            "combined": snap["combined"],
            "completion_epoch": snap.get("completion_epoch", ""),
            "completion_seqs": seqs,
            "connected_phones": snap.get("connected_phones", 0),
            "connected_clients": snap.get("connected_clients", 0),
        }
        return json.dumps(key_obj, sort_keys=True)

    def _refresh_and_broadcast(self) -> None:
        with self._lock:
            self._refresh_and_broadcast_locked()

    def _refresh_and_broadcast_locked(self) -> Dict[str, Any]:
        """Atomically rebuild snapshot, update state, and enqueue SSE broadcast in strict FIFO order.
        Caller MUST hold self._lock."""
        snap = self._build_snapshot_locked()
        key = self._snapshot_key(snap)
        self._current = snap
        if key != self._last_payload_str:
            self._last_payload_str = key
            self._broadcast_locked(snap)
        return snap

    def _poll_antigravity_permission_ui(self) -> None:
        """macOS-only lightweight Accessibility check while Antigravity is running.
        Detects native permission/question cards (e.g. Allow...? / Yes, allow this time /
        Skip + Submit / Waiting for user input.) without reading text inputs or storing text.
        Only runs when at least one display client is connected; gracefully no-ops otherwise."""
        if platform.system() != "Darwin":
            return
        now = time.time()
        with self._lock:
            has_clients = bool(self._subscribers)
            agy_running = any(
                item.get("provider") == "antigravity" and item.get("state") == "running"
                for item in self._sessions.values()
            )
            if not agy_running or not has_clients:
                self._agy_ax_waiting = False
                return
        if now < self._agy_ax_backoff_until or now < self._agy_ax_next_check:
            return

        self._agy_ax_next_check = now + 1.5
        jxa = (
            'var se = Application("System Events");'
            'var procs = se.applicationProcesses.whose({name: {_contains: "Antigravity"}});'
            'if (procs.length === 0) { "NO_PROC"; } else {'
            '  var p = procs[0];'
            '  var found = false, hasSkip = false, hasSubmit = false;'
            '  try {'
            '    var wins = p.windows();'
            '    for (var w = 0; w < Math.min(wins.length, 2) && !found; w++) {'
            '      var elems = wins[w].entireContents();'
            '      var limit = Math.min(elems.length, 320);'
            '      for (var i = 0; i < limit && !found; i++) {'
            '        try {'
            '          var el = elems[i];'
            '          var role = el.role();'
            '          if (role === "AXTextField" || role === "AXTextArea") continue;'
            '          if (role !== "AXButton" && role !== "AXStaticText") continue;'
            '          var txt = "";'
            '          try { txt = String(el.title() || el.description() || el.value() || ""); } catch (e) {}'
            '          if (!txt || txt.length > 120) continue;'
            '          if (txt === "Skip") hasSkip = true;'
            '          if (txt === "Submit") hasSubmit = true;'
            '          if (txt.indexOf("Yes, allow this time") !== -1 ||'
            '              txt.indexOf("Waiting for user input") !== -1 ||'
            '              /^Allow .+\\?$/.test(txt) ||'
            '              (hasSkip && hasSubmit)) { found = true; }'
            '        } catch (e) {}'
            '      }'
            '    }'
            '    found ? "WAITING" : "NONE";'
            '  } catch (e) { "AX_ERR"; }'
            '}'
        )
        try:
            proc = subprocess.run(
                ["osascript", "-l", "JavaScript", "-e", jxa],
                capture_output=True,
                text=True,
                timeout=1.2,
                check=False,
            )
            out = (proc.stdout or "").strip()
            if "AX_ERR" in out or proc.returncode != 0:
                with self._lock:
                    self._agy_ax_waiting = False
                self._agy_ax_backoff_until = now + 60.0
                return
            with self._lock:
                self._agy_ax_waiting = (out == "WAITING")
        except Exception:
            with self._lock:
                self._agy_ax_waiting = False
            self._agy_ax_backoff_until = now + 30.0

    def _compute_next_wait(self) -> Optional[float]:
        """Compute exact seconds until next scheduled expiry or Accessibility check; None = sleep until event."""
        now = time.time()
        next_due: Optional[float] = None

        def consider(ts: float) -> None:
            nonlocal next_due
            if next_due is None or ts < next_due:
                next_due = ts

        with self._lock:
            for item in self._sessions.values():
                st = item.get("state", "idle")
                if st == "idle":
                    continue
                ttl = 600.0 if st in ("running", "waiting_user") else 300.0
                consider(float(item.get("at", now)) + ttl)

            for comp in self._completions:
                consider(float(comp.get("at", now)) + 30.0)

            if platform.system() == "Darwin" and self._subscribers:
                agy_running = any(
                    item.get("provider") == "antigravity" and item.get("state") == "running"
                    for item in self._sessions.values()
                )
                if agy_running:
                    ax_due = max(self._agy_ax_next_check, self._agy_ax_backoff_until)
                    consider(ax_due if ax_due > now else now + 0.05)

        if next_due is None:
            return None
        return max(0.05, next_due - now)

    def _watch_loop(self) -> None:
        while not self._stop_event.is_set():
            self._wake_event.clear()
            try:
                self._poll_antigravity_permission_ui()
                self._refresh_and_broadcast()
            except Exception:
                pass
            if self._stop_event.is_set():
                break
            timeout = self._compute_next_wait()
            self._wake_event.wait(timeout)

    def get_current(self) -> Dict[str, Any]:
        with self._lock:
            return dict(self._current)

    def get_recent_events(self) -> List[Dict[str, Any]]:
        with self._lock:
            return list(self._recent_events)

    def get_connected_counts(self) -> Tuple[int, int]:
        with self._lock:
            phones = sum(1 for role in self._subscribers.values() if role == "phone")
            return phones, len(self._subscribers)

    def subscribe(self, role: str = "phone") -> Tuple[queue.Queue, Dict[str, Any]]:
        q: queue.Queue = queue.Queue(maxsize=16)
        with self._lock:
            self._subscribers[q] = "preview" if role == "preview" else "phone"
            snap = self._refresh_and_broadcast_locked()
            # Clear any duplicate copy just enqueued into the brand-new queue so initial frame is sent once
            while True:
                try:
                    q.get_nowait()
                except queue.Empty:
                    break
            initial = dict(snap)
        self._wake_event.set()
        return q, initial

    def unsubscribe(self, q: queue.Queue) -> None:
        with self._lock:
            self._subscribers.pop(q, None)
            self._refresh_and_broadcast_locked()
        self._wake_event.set()

    def _broadcast_locked(self, payload: Dict[str, Any]) -> None:
        """Caller MUST hold self._lock."""
        data = json.dumps(payload, ensure_ascii=False)
        for q in list(self._subscribers.keys()):
            try:
                q.put_nowait(data)
            except queue.Full:
                try:
                    q.get_nowait()
                    q.put_nowait(data)
                except queue.Empty:
                    pass


class LanDiscoveryResponder:
    """UDP broadcaster responder on port 8766 so the Android app discovers the PC in < 0.5s."""

    def __init__(self, http_port: int, discovery_port: int = DISCOVERY_PORT):
        self.http_port = http_port
        self.discovery_port = discovery_port
        self._stop = threading.Event()
        self._sock: Optional[socket.socket] = None
        self._cached_lan_ip: str = ""
        self._cached_lan_ip_at: float = 0.0
        self._thread = threading.Thread(target=self._run, daemon=True)

    def _get_cached_lan_ip(self) -> str:
        now = time.monotonic()
        if not self._cached_lan_ip or (now - self._cached_lan_ip_at) >= 10.0:
            self._cached_lan_ip = get_lan_ip()
            self._cached_lan_ip_at = now
        return self._cached_lan_ip

    def start(self) -> None:
        self._thread.start()

    def stop(self) -> None:
        self._stop.set()
        if self._sock:
            try:
                self._sock.close()
            except OSError:
                pass

    def _run(self) -> None:
        try:
            sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            sock.bind(("0.0.0.0", self.discovery_port))
            sock.settimeout(1.0)
            self._sock = sock
        except OSError:
            return

        hostname = socket.gethostname().split(".")[0] or "My-PC"
        while not self._stop.is_set():
            try:
                data, addr = sock.recvfrom(512)
                if b"MI_REAR_PET_DISCOVER" in data:
                    lan_ip = self._get_cached_lan_ip()
                    reply = json.dumps(
                        {
                            "service": "mi-rear-pet",
                            "version": "2.0",
                            "host": hostname,
                            "os": platform.system(),
                            "ip": lan_ip,
                            "port": self.http_port,
                            "url": f"http://{lan_ip}:{self.http_port}/",
                        },
                        ensure_ascii=False,
                    ).encode("utf-8")
                    sock.sendto(reply, addr)
            except socket.timeout:
                continue
            except OSError:
                break


def make_handler(hub: UniversalStatusHub, port: int):
    admin_token = secrets.token_urlsafe(24)

    class PetRequestHandler(BaseHTTPRequestHandler):
        protocol_version = "HTTP/1.1"
        timeout = HTTP_SOCKET_TIMEOUT_SEC

        def log_message(self, format: str, *args) -> None:
            client_ip = self.client_address[0] if self.client_address else ""
            if client_ip and client_ip not in ("127.0.0.1", "::1", "::ffff:127.0.0.1"):
                print(f"[局域网设备 {client_ip}] {format % args}", flush=True)

        def _is_loopback_client(self) -> bool:
            ip = self.client_address[0] if self.client_address else ""
            return ip in ("127.0.0.1", "::1", "::ffff:127.0.0.1")

        def _is_loopback_host(self) -> bool:
            raw_host = (self.headers.get("Host") or "").strip().lower()
            if not raw_host:
                return True
            if raw_host.startswith("["):
                host_part = raw_host.split("]", 1)[0].lstrip("[")
            else:
                host_part = raw_host.split(":", 1)[0]
            return host_part in ("127.0.0.1", "localhost", "::1")

        def _is_allowed_local_origin(self) -> bool:
            origin = (self.headers.get("Origin") or "").strip()
            if not origin:
                return True
            try:
                u = urlparse(origin)
            except Exception:
                return False
            if u.scheme not in ("http", "https"):
                return False
            if (u.hostname or "").lower() not in ("127.0.0.1", "localhost", "::1"):
                return False
            if u.port is not None and u.port != port:
                return False
            return True

        def _require_local_client(self, require_token: bool = False) -> bool:
            if not (self._is_loopback_client() and self._is_loopback_host() and self._is_allowed_local_origin()):
                self._send_json(
                    {"ok": False, "error": "Forbidden: local console only"},
                    HTTPStatus.FORBIDDEN,
                    allow_cors=False,
                )
                return False
            if require_token:
                supplied = (self.headers.get("X-Mi-Admin-Token") or "").strip()
                if not supplied or not secrets.compare_digest(supplied, admin_token):
                    self._send_json(
                        {"ok": False, "error": "Forbidden: invalid admin token"},
                        HTTPStatus.FORBIDDEN,
                        allow_cors=False,
                    )
                    return False
            return True

        def _send_bytes(
            self,
            body: bytes,
            content_type: str,
            status: int = HTTPStatus.OK,
            extra_headers: Optional[Dict[str, str]] = None,
            head_only: bool = False,
            allow_cors: bool = True,
        ) -> None:
            self.close_connection = True
            self.send_response(status)
            self.send_header("Content-Type", content_type)
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.send_header("Cache-Control", "no-cache, no-store, must-revalidate")
            if allow_cors:
                self.send_header("Access-Control-Allow-Origin", "*")
                self.send_header("Access-Control-Allow-Private-Network", "true")
            if extra_headers:
                for k, v in extra_headers.items():
                    self.send_header(k, v)
            self.end_headers()
            if not head_only and body:
                self.wfile.write(body)

        def do_HEAD(self) -> None:
            self._handle_get_or_head(head_only=True)

        def do_GET(self) -> None:
            self._handle_get_or_head(head_only=False)

        def _send_json(self, obj: Any, status: int = HTTPStatus.OK, allow_cors: bool = False) -> None:
            body = json.dumps(obj, ensure_ascii=False).encode("utf-8")
            self._send_bytes(body, "application/json; charset=utf-8", status, allow_cors=allow_cors)

        def _read_json_body(self) -> Dict[str, Any]:
            try:
                length = int(self.headers.get("Content-Length", "0"))
            except ValueError:
                length = 0
            if length <= 0 or length > 256 * 1024:
                return {}
            try:
                raw = self.rfile.read(length)
            except (TimeoutError, socket.timeout, OSError):
                return {}
            try:
                parsed = json.loads(raw.decode("utf-8"))
                return parsed if isinstance(parsed, dict) else {}
            except ValueError:
                return {}

        def do_OPTIONS(self) -> None:
            path = urlparse(self.path).path
            public_get_paths = (
                "/",
                "/index.html",
                "/manifest.json",
                "/icon.svg",
                "/api/status",
                "/api/info",
                "/api/events",
                "/api/qr.svg",
                "/download/MiRearPet.apk",
                "/download/Shizuku.apk",
            )
            self.close_connection = True
            if path not in public_get_paths:
                self.send_response(HTTPStatus.FORBIDDEN)
                self.send_header("Connection", "close")
                self.send_header("Content-Length", "0")
                self.end_headers()
                return
            self.send_response(HTTPStatus.NO_CONTENT)
            self.send_header("Connection", "close")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.send_header("Access-Control-Allow-Private-Network", "true")
            self.send_header("Access-Control-Allow-Methods", "GET, HEAD, OPTIONS")
            self.send_header("Access-Control-Allow-Headers", "Content-Type")
            self.end_headers()

        def do_POST(self) -> None:
            parsed = urlparse(self.path)
            path = parsed.path

            if path == "/api/event":
                if not self._require_local_client(require_token=False):
                    return
                body = self._read_json_body()
                res = hub.accept_event(body)
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST, allow_cors=False)
                return

            if path == "/api/test":
                if not self._require_local_client(require_token=False):
                    return
                body = self._read_json_body()
                provider = str(body.get("provider", "codex"))
                state = str(body.get("state", "running"))
                if state == "idle":
                    hub.clear_test_sessions()
                    self._send_json({"ok": True, "provider": provider, "state": "idle"}, allow_cors=False)
                    return
                res = hub.accept_event(
                    {
                        "provider": provider,
                        "state": state,
                        "session": "console-test",
                        "turn": uuid.uuid4().hex[:12],
                        "event": "ConsoleTest",
                        "completion": state == "completed_unread",
                    }
                )
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST, allow_cors=False)
                return

            if path == "/api/ack":
                if not self._require_local_client(require_token=False):
                    return
                hub.acknowledge_all()
                self._send_json({"ok": True}, allow_cors=False)
                return

            if path == "/api/agents/install":
                if not self._require_local_client(require_token=True):
                    return
                body = self._read_json_body()
                agent = str(body.get("agent", "")).strip().lower()
                res = hook_manager.install_agent(agent)
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST, allow_cors=False)
                return

            if path == "/api/agents/remove":
                if not self._require_local_client(require_token=True):
                    return
                body = self._read_json_body()
                agent = str(body.get("agent", "")).strip().lower()
                res = hook_manager.remove_agent(agent)
                self._send_json(res, HTTPStatus.OK if res.get("ok") else HTTPStatus.BAD_REQUEST, allow_cors=False)
                return

            if path == "/api/client-log":
                if not self._require_local_client(require_token=False):
                    return
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                except ValueError:
                    length = 0
                try:
                    raw = self.rfile.read(min(max(length, 0), 256 * 1024)) if length > 0 else b""
                except (TimeoutError, socket.timeout, OSError):
                    raw = b""
                text = raw.decode("utf-8", errors="replace").strip()
                if text:
                    log_path = Path.home() / ".local" / "state" / "mi-rear-pet" / "android_client.log"
                    try:
                        with _CLIENT_LOG_LOCK:
                            log_path.parent.mkdir(parents=True, exist_ok=True)
                            with log_path.open("a", encoding="utf-8") as fh:
                                fh.write(text + "\n")
                            size = log_path.stat().st_size
                            if size > CLIENT_LOG_MAX_BYTES:
                                with log_path.open("rb") as fh:
                                    fh.seek(max(0, size - CLIENT_LOG_KEEP_BYTES))
                                    raw_tail = fh.read(CLIENT_LOG_KEEP_BYTES)
                                nl = raw_tail.find(b"\n")
                                if nl != -1 and nl + 1 < len(raw_tail):
                                    raw_tail = raw_tail[nl + 1 :]
                                else:
                                    # Advance past any leading UTF-8 continuation bytes (0x80..0xBF)
                                    idx = 0
                                    while idx < len(raw_tail) and (raw_tail[idx] & 0xC0) == 0x80:
                                        idx += 1
                                    raw_tail = raw_tail[idx:]
                                tmp_path = log_path.with_suffix(".log.tmp")
                                tmp_path.write_bytes(raw_tail)
                                os.replace(tmp_path, log_path)
                    except OSError:
                        pass
                self._send_json({"ok": True}, allow_cors=False)
                return

            self._send_json({"ok": False, "error": "Not Found"}, HTTPStatus.NOT_FOUND, allow_cors=False)

        def _handle_get_or_head(self, head_only: bool = False) -> None:
            parsed = urlparse(self.path)
            path = parsed.path
            qs = parse_qs(parsed.query)

            if path == "/api/status":
                body = json.dumps(hub.get_current(), ensure_ascii=False).encode("utf-8")
                self._send_bytes(body, "application/json; charset=utf-8", head_only=head_only)
                return

            if path == "/api/info":
                lan_ips = get_lan_ips()
                lan_ip = lan_ips[0]
                lan_url = f"http://{lan_ip}:{port}/"
                apk_ok = APK_PATH.is_file()
                shizuku_ok = SHIZUKU_APK_PATH.is_file()
                apk_vc, apk_vn, apk_sha256 = _read_apk_dist_metadata()
                phones, total = hub.get_connected_counts()
                is_local = self._is_loopback_client() and self._is_loopback_host()
                body = json.dumps(
                    {
                        "version": "2.1",
                        "hostname": socket.gethostname().split(".")[0],
                        "os": platform.system(),
                        "lan_ip": lan_ip,
                        "lan_ips": lan_ips,
                        "port": port,
                        "lan_url": lan_url,
                        "apk_available": apk_ok,
                        "apk_version_code": apk_vc,
                        "apk_version_name": apk_vn,
                        "apk_sha256": apk_sha256,
                        "apk_url": f"http://{lan_ip}:{port}/download/MiRearPet.apk",
                        "apk_size_kb": round(APK_PATH.stat().st_size / 1024, 1) if apk_ok else 0,
                        "shizuku_apk_available": shizuku_ok,
                        "shizuku_apk_url": f"http://{lan_ip}:{port}/download/Shizuku.apk",
                        "shizuku_apk_size_mb": round(SHIZUKU_APK_PATH.stat().st_size / (1024 * 1024), 2) if shizuku_ok else 0,
                        "connected_phones": phones,
                        "connected_clients": total,
                        "recent_events": hub.get_recent_events() if is_local else [],
                    },
                    ensure_ascii=False,
                ).encode("utf-8")
                self._send_bytes(body, "application/json; charset=utf-8", head_only=head_only)
                return

            if path == "/api/client-log":
                if not self._require_local_client(require_token=False):
                    return
                log_path = Path.home() / ".local" / "state" / "mi-rear-pet" / "android_client.log"
                content = log_path.read_text(encoding="utf-8", errors="replace") if log_path.is_file() else ""
                self._send_bytes(content.encode("utf-8"), "text/plain; charset=utf-8", head_only=head_only, allow_cors=False)
                return

            if path == "/api/agents":
                if not self._require_local_client(require_token=False):
                    return
                body = json.dumps({"agents": hook_manager.get_agents_status()}, ensure_ascii=False).encode("utf-8")
                self._send_bytes(body, "application/json; charset=utf-8", head_only=head_only, allow_cors=False)
                return

            if path == "/api/qr.svg":
                data = (qs.get("data") or [""])[0].strip()
                if not data:
                    data = f"http://{get_lan_ip()}:{port}/"
                try:
                    svg = qrcode_svg.render_svg(data)
                    self._send_bytes(svg.encode("utf-8"), "image/svg+xml; charset=utf-8", head_only=head_only)
                except Exception as exc:
                    self._send_bytes(
                        str(exc).encode("utf-8"), "text/plain; charset=utf-8", HTTPStatus.BAD_REQUEST, head_only=head_only
                    )
                return

            if path == "/download/Shizuku.apk":
                if not SHIZUKU_APK_PATH.is_file():
                    self._send_bytes(
                        b"Shizuku APK not bundled", "text/plain; charset=utf-8", HTTPStatus.NOT_FOUND, head_only=head_only
                    )
                    return
                try:
                    body = SHIZUKU_APK_PATH.read_bytes()
                    self._send_bytes(
                        body,
                        "application/vnd.android.package-archive",
                        HTTPStatus.OK,
                        {"Content-Disposition": 'attachment; filename="Shizuku-v13.6.0.apk"'},
                        head_only=head_only,
                    )
                except OSError:
                    self._send_bytes(
                        b"Internal Error",
                        "text/plain; charset=utf-8",
                        HTTPStatus.INTERNAL_SERVER_ERROR,
                        head_only=head_only,
                    )
                return

            if path == "/download/MiRearPet.apk":
                if not APK_PATH.is_file():
                    self._send_bytes(
                        b"APK not built yet", "text/plain; charset=utf-8", HTTPStatus.NOT_FOUND, head_only=head_only
                    )
                    return
                try:
                    body = APK_PATH.read_bytes()
                    self._send_bytes(
                        body,
                        "application/vnd.android.package-archive",
                        HTTPStatus.OK,
                        {"Content-Disposition": 'attachment; filename="MiRearPet.apk"'},
                        head_only=head_only,
                    )
                except OSError:
                    self._send_bytes(
                        b"Internal Error",
                        "text/plain; charset=utf-8",
                        HTTPStatus.INTERNAL_SERVER_ERROR,
                        head_only=head_only,
                    )
                return

            if path == "/api/events":
                if head_only:
                    self._send_bytes(b"", "text/event-stream; charset=utf-8", head_only=True)
                    return
                role = (qs.get("role") or ["phone"])[0]
                self._handle_sse(role)
                return

            rel = "index.html" if path in ("/", "") else path.lstrip("/")
            web_root = WEB_DIR.resolve()
            target = (WEB_DIR / rel).resolve()
            if not target.is_relative_to(web_root) or not target.is_file():
                self._send_bytes(b"Not Found", "text/plain; charset=utf-8", HTTPStatus.NOT_FOUND, head_only=head_only)
                return

            ctype, _ = mimetypes.guess_type(str(target))
            if not ctype:
                ctype = "application/octet-stream"
            if ctype.startswith("text/") or ctype in ("application/json", "application/javascript", "image/svg+xml"):
                ctype += "; charset=utf-8"

            try:
                body = target.read_bytes()
                is_local_index = (
                    rel == "index.html"
                    and self._is_loopback_client()
                    and self._is_loopback_host()
                )
                if is_local_index:
                    meta_tag = f'  <meta name="mi-admin-token" content="{admin_token}" />\n</head>'.encode("utf-8")
                    body = body.replace(b"</head>", meta_tag, 1)
                self._send_bytes(body, ctype, head_only=head_only, allow_cors=not is_local_index)
            except OSError:
                self._send_bytes(
                    b"Internal Error",
                    "text/plain; charset=utf-8",
                    HTTPStatus.INTERNAL_SERVER_ERROR,
                    head_only=head_only,
                )

        def _handle_sse(self, role: str) -> None:
            _, total_clients = hub.get_connected_counts()
            if total_clients >= MAX_SSE_SUBSCRIBERS:
                self._send_json(
                    {"ok": False, "error": "Too many SSE subscribers"},
                    HTTPStatus.SERVICE_UNAVAILABLE,
                    allow_cors=True,
                )
                return

            try:
                self.connection.settimeout(HTTP_SOCKET_TIMEOUT_SEC)
            except OSError:
                pass

            self.send_response(HTTPStatus.OK)
            self.send_header("Content-Type", "text/event-stream; charset=utf-8")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Connection", "keep-alive")
            self.send_header("X-Accel-Buffering", "no")
            self.send_header("Access-Control-Allow-Origin", "*")
            self.end_headers()

            q, initial_snap = hub.subscribe(role=role)
            try:
                initial = json.dumps(initial_snap, ensure_ascii=False)
                self.wfile.write(f"data: {initial}\n\n".encode("utf-8"))
                self.wfile.flush()

                while not hub.is_stopped():
                    try:
                        data = q.get(timeout=25.0)
                        if data is None:
                            break
                        self.wfile.write(f"data: {data}\n\n".encode("utf-8"))
                        self.wfile.flush()
                    except queue.Empty:
                        if hub.is_stopped():
                            break
                        self.wfile.write(b": ping\n\n")
                        self.wfile.flush()
            except (BrokenPipeError, ConnectionResetError, TimeoutError, socket.timeout, OSError):
                pass
            finally:
                hub.unsubscribe(q)
                self.close_connection = True

    return PetRequestHandler


class QuietThreadingHTTPServer(ThreadingHTTPServer):
    """Suppress noisy stack traces when mobile browsers sleep or reset keep-alive sockets."""

    daemon_threads = True
    allow_reuse_address = os.name != "nt"

    def __init__(self, server_address, RequestHandlerClass):
        self._conn_lock = threading.Lock()
        self._active_sockets: Set[socket.socket] = set()
        super().__init__(server_address, RequestHandlerClass)

    def process_request(self, request, client_address) -> None:
        with self._conn_lock:
            if len(self._active_sockets) >= MAX_CONCURRENT_CONNS:
                try:
                    request.sendall(
                        b"HTTP/1.1 503 Service Unavailable\r\n"
                        b"Connection: close\r\n"
                        b"Content-Length: 0\r\n\r\n"
                    )
                except OSError:
                    pass
                self.shutdown_request(request)
                return
            self._active_sockets.add(request)
        super().process_request(request, client_address)

    def shutdown_request(self, request) -> None:
        with self._conn_lock:
            self._active_sockets.discard(request)
        super().shutdown_request(request)

    def shutdown_active_sockets(self) -> None:
        with self._conn_lock:
            socks = list(self._active_sockets)
            self._active_sockets.clear()
        for sock in socks:
            try:
                sock.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                sock.close()
            except OSError:
                pass

    def handle_error(self, request, client_address) -> None:
        exc = sys.exc_info()[1]
        if isinstance(exc, (ConnectionResetError, BrokenPipeError, ConnectionAbortedError, TimeoutError, socket.timeout)):
            return
        super().handle_error(request, client_address)


def _configure_stdio_utf8() -> None:
    """Prevent UnicodeEncodeError on non-UTF-8 Windows consoles (e.g. English CP1252)."""
    for stream in (sys.stdout, sys.stderr):
        if hasattr(stream, "reconfigure"):
            try:
                stream.reconfigure(encoding="utf-8", errors="replace")
            except Exception:
                pass


def _check_existing_server(port: int) -> Optional[Dict[str, Any]]:
    """Return /api/status payload if Mi Rear Pet is already running on localhost:port."""
    try:
        opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
        with opener.open(f"http://127.0.0.1:{port}/api/status", timeout=1.0) as resp:
            if resp.status != 200:
                return None
            data = json.loads(resp.read().decode("utf-8", errors="replace"))
            if isinstance(data, dict) and data.get("hub_online") is True and "providers" in data:
                return data
    except Exception:
        pass
    return None


def _open_browser(url: str) -> None:
    """Open desktop console URL in the default browser with Windows fallbacks."""
    try:
        import webbrowser

        if webbrowser.open(url):
            return
    except Exception:
        pass
    if os.name == "nt":
        try:
            os.startfile(url)  # type: ignore[attr-defined]
            return
        except Exception:
            pass
        try:
            subprocess.Popen(["cmd", "/c", "start", "", url], shell=False)
        except Exception:
            pass


def main() -> None:
    _configure_stdio_utf8()

    parser = argparse.ArgumentParser(description="Xiaomi Rear Screen AI Pet Standalone Server")
    parser.add_argument("--host", default="0.0.0.0", help="Bind host (default: 0.0.0.0)")
    parser.add_argument("--port", type=int, default=8765, help="Bind port (default: 8765)")
    parser.add_argument("--open", action="store_true", help="Auto-open desktop preview & setup console in browser")
    args = parser.parse_args()

    console_url = f"http://127.0.0.1:{args.port}/?preview=1"

    existing = _check_existing_server(args.port)
    if existing is not None:
        lan_ip = get_lan_ip()
        print("=" * 64)
        print(f"  检测到「小米妙享背屏 AI 桌宠」服务已在端口 {args.port} 运行中！")
        print(f"  电脑控制台/预览 : {console_url}")
        print(f"  手机局域网直连  : http://{lan_ip}:{args.port}/")
        print("=" * 64)
        if args.open:
            print("  正在为你重新打开浏览器控制台...")
            _open_browser(console_url)
            time.sleep(2.5)
        return

    hub = UniversalStatusHub()
    try:
        server = QuietThreadingHTTPServer((args.host, args.port), make_handler(hub, args.port))
    except OSError as exc:
        winerr = getattr(exc, "winerror", None)
        print("=" * 64)
        print(f"  [错误] 无法监听端口 {args.port}：{exc}")
        if winerr == 10013:
            print("  可能原因：Windows 的 Hyper-V / WSL / Docker 保留了该端口段，或被安全软件拦截。")
            print("  解决建议：可尝试在命令行运行 python server.py --port 18765 --open，")
            print("           或右键以管理员运行「Windows放行防火墙8765端口.bat」后重试。")
        elif exc.errno == errno.EADDRINUSE or winerr == 10048:
            print(f"  可能原因：端口 {args.port} 已被本机其他程序占用。")
            print(f"  解决建议：关闭占用 {args.port} 端口的程序，或改用其他端口启动。")
        print("=" * 64)
        sys.exit(1)

    hub.start()
    discovery = LanDiscoveryResponder(http_port=args.port)
    discovery.start()

    lan_ip = get_lan_ip()
    phone_url = f"http://{lan_ip}:{args.port}/"

    print("=" * 64)
    print("  小米妙享背屏 AI 桌宠 · 通用独立版服务已启动 (v2.1.4)")
    print("=" * 64)
    print(f"  电脑控制台/预览 : {console_url}")
    print(f"  手机局域网直连  : {phone_url}")
    print(f"  APK 扫码直装    : http://{lan_ip}:{args.port}/download/MiRearPet.apk")
    print(f"  局域网自动发现  : UDP :{DISCOVERY_PORT} 已开启（App 打开自动搜到本机）")
    print(f"  USB 数据线直连  : adb reverse tcp:{args.port} tcp:{args.port}")
    print("=" * 64)

    if args.open:
        threading.Timer(0.6, lambda: _open_browser(console_url)).start()

    try:
        server.serve_forever()
    except KeyboardInterrupt:
        print("\n正在停止服务...")
    finally:
        discovery.stop()
        hub.stop()
        server.shutdown_active_sockets()
        server.server_close()


if __name__ == "__main__":
    main()
