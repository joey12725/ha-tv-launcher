#!/usr/bin/env python3
"""Stand-in TV visualizer hub for emulator and TV tests.

No Home Assistant, no Music Assistant, and no audio. One ffmpeg process
encodes a test pattern and fans Annex-B access units out on the v1/v2
TV protocol (see docs/visualizer.md).

    python visualizer_fake_hub.py --port 8790 --host 0.0.0.0
    python visualizer_fake_hub.py --selftest --codec h264
    python visualizer_fake_hub.py --selftest --codec hevc

Ports are limited to 8790-8799. SIGUSR1 tells every client to stop
(close 4010). Ctrl-C closes 1001 and kills ffmpeg.
"""

from __future__ import annotations

import argparse
import asyncio
import base64
import contextlib
import datetime
import gc
import json
import os
import re
import shutil
import signal
import socket
import struct
import sys
import tempfile
import time
import traceback
from collections import deque

import aiohttp
from aiohttp import WSMsgType, web

HOST_MIN_PORT = 8790
HOST_MAX_PORT = 8799
HEADER_LEN = 24
FLAG_KEY = 0x01
FLAG_DISCONTINUITY = 0x02
HELLO_TIMEOUT_S = 5.0
SET_ECHO_DELAY_S = 0.3
STATE_INTERVAL_S = 1.0
WS_MAX_BYTES = 8 * 1024 * 1024

ROOM_ALIASES = {
    "living-room": "living_room",
}

PRESETS = (
    {
        "id": "soft-ribbons",
        "name": "Soft Ribbons With Slow Colour Waves",
        "description": "Wide flowing ribbons that drift and shift colour slowly.",
        "universal": True,
        "flash": "low",
        "overlays": ["lyrics", "icon", "none"],
    },
    {
        "id": "neon-grid",
        "name": "Neon Grid Of Straight Perspective Lines",
        "description": "A clean receding grid of thin neon lines on a dark field.",
        "universal": True,
        "flash": "low",
        "overlays": ["lyrics", "icon", "none"],
    },
    {
        "id": "solid-bars",
        "name": "Solid Vertical Bars With Even Spacing",
        "description": "Flat vertical bars of equal width that rise and fall together.",
        "universal": False,
        "flash": "low",
        "overlays": ["lyrics", "icon", "none"],
    },
    {
        "id": "circle-pulses",
        "name": "Concentric Circles That Pulse On Each Beat",
        "description": "Rings that expand from the centre, one pulse per beat.",
        "universal": False,
        "flash": "medium",
        "overlays": ["lyrics", "icon", "none"],
    },
    {
        "id": "hard-strobe-edges",
        "name": "Hard Edge Shapes With High Flash",
        "description": "Sharp geometric shapes that flash brightly. High flash.",
        "universal": False,
        "flash": "high",
        "overlays": ["lyrics", "icon", "none"],
    },
    {
        "id": "slow-gradient-field",
        "name": "Slow Full Screen Gradient With No Hard Edges",
        "description": "A soft gradient that shifts colour across the whole frame.",
        "universal": True,
        "flash": "low",
        "overlays": ["lyrics", "icon", "none"],
    },
)
PRESET_IDS = {item["id"]: item for item in PRESETS}
OVERLAYS = (
    {"id": "lyrics", "name": "Lyrics"},
    {"id": "icon", "name": "DVD logo"},
    {"id": "none", "name": "None"},
)
OVERLAY_IDS = {item["id"] for item in OVERLAYS}
SWATCHES = (
    ["#ff6a00", "#ffd23f", "#3a86ff", "#8338ec"],
    ["#f4f1de", "#e07a5f", "#3d405b", "#81b29a"],
    ["#ffffff", "#9aa0a6", "#202124", "#000000"],
)
COLOR_RE = re.compile(r"^#[0-9A-Fa-f]{6}$")
STATS_KEYS = (
    "received",
    "decoded",
    "shown",
    "dropped_late",
    "late_ms_p50",
    "late_ms_p95",
    "offset_us",
    "rtt_us",
    "queue",
    "decoder",
)
FONT_CANDIDATES = (
    "/usr/share/fonts/noto/NotoSansMono-Regular.ttf",
    "/usr/share/fonts/liberation/LiberationMono-Regular.ttf",
    "/usr/share/fonts/Adwaita/AdwaitaMono-Regular.ttf",
    "/usr/share/fonts/TTF/DejaVuSansMono.ttf",
    "/usr/share/fonts/truetype/dejavu/DejaVuSansMono.ttf",
)
TRACK_DURATION_S = 215.0


def unix_us() -> int:
    return time.time_ns() // 1000


def find_font() -> str | None:
    for path in FONT_CANDIDATES:
        if os.path.isfile(path):
            return path
    return None


def start_positions(data: bytes | bytearray) -> list[int]:
    positions: list[int] = []
    index = 0
    limit = len(data)
    while index < limit - 2:
        found = data.find(b"\x00\x00\x01", index)
        if found < 0:
            break
        start = found - 1 if found > 0 and data[found - 1] == 0 else found
        if not positions or positions[-1] != start:
            positions.append(start)
        index = found + 3
    return positions


def nal_type_at(data: bytes | bytearray, start: int, codec: str) -> int | None:
    if data[start : start + 4] == b"\x00\x00\x00\x01":
        offset = start + 4
    elif data[start : start + 3] == b"\x00\x00\x01":
        offset = start + 3
    else:
        return None
    if offset >= len(data):
        return None
    byte0 = data[offset]
    if codec == "h264":
        return byte0 & 0x1F
    return (byte0 >> 1) & 0x3F


def iter_nals(data: bytes | bytearray, codec: str):
    starts = start_positions(data)
    for index, start in enumerate(starts):
        end = starts[index + 1] if index + 1 < len(starts) else len(data)
        kind = nal_type_at(data, start, codec)
        if kind is None:
            continue
        yield kind, bytes(data[start:end])


def is_aud(kind: int | None, codec: str) -> bool:
    if kind is None:
        return False
    return kind == (9 if codec == "h264" else 35)


def is_vcl(kind: int | None, codec: str) -> bool:
    if kind is None:
        return False
    if codec == "h264":
        return 1 <= kind <= 5
    return kind <= 9 or 16 <= kind <= 21


def is_key_nal(kind: int | None, codec: str) -> bool:
    if kind is None:
        return False
    if codec == "h264":
        return kind == 5
    return kind in (16, 17, 18, 19, 20, 21)


def pack_frame(epoch: int, seq: int, media_us: int, show_us: int, flags: int, payload: bytes) -> bytes:
    header = struct.pack(
        ">BBHIqq",
        HEADER_LEN,
        flags & 0xFF,
        epoch & 0xFFFF,
        seq & 0xFFFFFFFF,
        int(media_us),
        int(show_us),
    )
    return header + payload


def parse_frame(data: bytes):
    if len(data) < 2:
        raise ValueError("short frame")
    header_len = data[0]
    if header_len < HEADER_LEN or len(data) < header_len:
        raise ValueError("bad header_len")
    _length, flags, epoch, seq, media_us, show_us = struct.unpack_from(">BBHIqq", data)
    return flags, epoch, seq, media_us, show_us, data[header_len:]


class AnnexBSplitter:
    """Split an Annex-B byte stream into access units on AUD boundaries."""

    def __init__(self, codec: str) -> None:
        self.codec = codec
        self.buf = bytearray()
        self.open_us: int | None = None

    def _aud_positions(self) -> list[int]:
        found = []
        for start in start_positions(self.buf):
            if is_aud(nal_type_at(self.buf, start, self.codec), self.codec):
                found.append(start)
        return found

    def feed(self, chunk: bytes, now_us: int) -> list[tuple[bytes, int]]:
        if chunk:
            self.buf.extend(chunk)
        units: list[tuple[bytes, int]] = []
        while True:
            auds = self._aud_positions()
            if len(auds) < 2:
                if auds and self.open_us is None:
                    self.open_us = now_us
                break
            end = auds[1]
            opened = self.open_us if self.open_us is not None else now_us
            units.append((bytes(self.buf[:end]), opened))
            del self.buf[:end]
            self.open_us = now_us
        return units

    def flush(self, now_us: int) -> list[tuple[bytes, int]]:
        if not self.buf:
            return []
        kinds = [kind for kind, _raw in iter_nals(self.buf, self.codec)]
        if not any(is_vcl(kind, self.codec) for kind in kinds):
            self.buf.clear()
            self.open_us = None
            return []
        opened = self.open_us if self.open_us is not None else now_us
        unit = bytes(self.buf)
        self.buf.clear()
        self.open_us = None
        return [(unit, opened)]


class Client:
    def __init__(self, hub: Hub, ws: web.WebSocketResponse, room: str, protocol: int) -> None:
        self.hub = hub
        self.ws = ws
        self.room = room
        self.protocol = protocol
        self.buffer: deque = deque()
        self.event = asyncio.Event()
        self.closing = False
        self.drop_video = False
        self.sender: asyncio.Task | None = None
        self.max_video = max(2, hub.fps * 2)

    def offer_msg_locked(self, payload: dict) -> None:
        if self.closing:
            return
        self.buffer.append(payload)
        self.event.set()

    def offer_frame_locked(self, packed: bytes, keyframe: bool) -> None:
        if self.closing:
            return
        if self.drop_video:
            if not keyframe:
                return
            self.buffer = deque(item for item in self.buffer if not isinstance(item, (bytes, bytearray)))
            self.drop_video = False
        else:
            queued = sum(1 for item in self.buffer if isinstance(item, (bytes, bytearray)))
            if queued >= self.max_video:
                self.drop_video = True
                print(f"slow client room={self.room} dropping until keyframe", flush=True)
                if not keyframe:
                    return
                self.buffer = deque(item for item in self.buffer if not isinstance(item, (bytes, bytearray)))
                self.drop_video = False
        self.buffer.append(packed)
        self.event.set()

    async def take(self):
        while True:
            async with self.hub.lock:
                if self.buffer:
                    return self.buffer.popleft()
                if self.closing:
                    return None
                self.event.clear()
            await self.event.wait()


class Hub:
    def __init__(self, args: argparse.Namespace) -> None:
        width, height = parse_size(args.size)
        self.host = args.host
        self.port = args.port
        self.codec = args.codec
        self.width = width
        self.height = height
        self.fps = args.fps
        self.lead_ms = args.lead_ms
        self.display_offset_ms = args.display_offset_ms
        self.lead_us = int(args.lead_ms) * 1000
        self.offset_us = int(args.display_offset_ms) * 1000
        self.idle_every = float(args.idle_every)
        self.drop_every = float(args.drop_every)
        self.restart_every = float(args.restart_every)
        self.rooms = tuple(part.strip() for part in args.rooms.split(",") if part.strip())
        if not self.rooms:
            raise SystemExit("error: --rooms is empty")
        self.room_set = set(self.rooms)
        self.lock = asyncio.Lock()
        self.clients: set[Client] = set()
        self.settings = {room: default_settings() for room in self.rooms}
        self.idle = False
        self.resume_at_keyframe = False
        self.position = 0.0
        self.epoch = 0
        self.seq = 0
        self.gop: list[bytes] = []
        self.csd: list[str] | None = None
        self.csd_ready = asyncio.Event()
        self.vps = b""
        self.sps = b""
        self.pps = b""
        self.disc_next = False
        self.stopping = False
        self.try_drawtext = find_font() is not None
        self.font = find_font()
        self.drawtext_on = False
        self.proc: asyncio.subprocess.Process | None = None
        self.proc_lock = asyncio.Lock()
        self.restart_event = asyncio.Event()
        self.last_error = b""
        self.encoder_task: asyncio.Task | None = None
        self.state_task: asyncio.Task | None = None
        self.idle_task: asyncio.Task | None = None
        self.drop_task: asyncio.Task | None = None
        self.restart_task: asyncio.Task | None = None
        self.background: set[asyncio.Task] = set()
        self.epoch_announced = 0
        log_path = getattr(args, "log", "") or ""
        self.log_fp = open(log_path, "a", encoding="utf-8") if log_path else None
        self.clock_path = os.path.join(tempfile.gettempdir(), f"viz-fake-hub-clock-{os.getpid()}.txt")

    def canon(self, name: str | None) -> str | None:
        if not name:
            return None
        if name in self.room_set:
            return name
        mapped = ROOM_ALIASES.get(name)
        if mapped and mapped in self.room_set:
            return mapped
        return None

    def spawn(self, coro) -> asyncio.Task:
        task = asyncio.create_task(coro)
        self.background.add(task)
        task.add_done_callback(self.background.discard)
        return task

    async def start(self) -> web.AppRunner:
        app = web.Application()
        app["hub"] = self
        app.router.add_get("/", self.http_index)
        app.router.add_get("/tv/info", self.http_info)
        app.router.add_get("/tv/stream", self.http_stream)
        runner = web.AppRunner(app)
        await runner.setup()
        site = web.TCPSite(runner, self.host, self.port)
        await site.start()
        self.encoder_task = asyncio.create_task(self.encoder_loop())
        self.state_task = asyncio.create_task(self.state_loop())
        if self.idle_every > 0:
            self.idle_task = asyncio.create_task(self.idle_loop())
        if self.drop_every > 0:
            self.drop_task = asyncio.create_task(self.drop_loop())
        if self.restart_every > 0:
            self.restart_task = asyncio.create_task(self.restart_loop())
        return runner

    async def http_index(self, _request: web.Request) -> web.Response:
        body = (
            "fake visualizer hub\n"
            "GET /tv/info\n"
            "WS  /tv/stream?room=<room>&v=1\n"
            "video only, no audio\n"
        )
        return web.Response(text=body, content_type="text/plain", charset="utf-8")

    async def http_info(self, _request: web.Request) -> web.Response:
        return web.json_response(
            {
                "service": "tv-visualizer",
                "protocol": 2,
                "min_protocol": 1,
                "rooms": list(self.rooms),
                "stream": "/tv/stream",
                "hub_version": "0.1-fake",
            }
        )

    async def http_stream(self, request: web.Request) -> web.WebSocketResponse:
        ws = web.WebSocketResponse(
            heartbeat=10.0,
            compress=False,
            max_msg_size=WS_MAX_BYTES,
            timeout=5.0,
        )
        await ws.prepare(request)
        try:
            await self.handle_ws(request, ws)
        finally:
            await close_ws(ws, 1001, b"shutdown")
        return ws

    def origin_allowed(self, request: web.Request) -> bool:
        origin = request.headers.get("Origin")
        if not origin:
            return True
        host = request.headers.get("Host", "")
        allowed = {origin_item.rstrip("/") for origin_item in (
            f"http://{host}",
            f"https://{host}",
            f"{request.scheme}://{request.host}",
        ) if origin_item not in ("http://", "https://")}
        return origin.rstrip("/") in allowed

    async def handle_ws(self, request: web.Request, ws: web.WebSocketResponse) -> None:
        if not self.origin_allowed(request):
            await ws.close(code=4003, message=b"origin")
            return
        raw_version = request.query.get("v", "1")
        try:
            version = int(raw_version)
        except (TypeError, ValueError):
            version = -1
        if version not in (1, 2):
            await self._reject_protocol(ws, f"unsupported protocol version {raw_version}")
            return
        room = self.canon(request.query.get("room", ""))
        if room is None:
            await ws.close(code=4004, message=b"unknown room")
            return
        try:
            incoming = await asyncio.wait_for(ws.receive(), HELLO_TIMEOUT_S)
        except asyncio.TimeoutError:
            await ws.close(code=4001, message=b"hello timeout")
            return
        if incoming.type != WSMsgType.TEXT:
            await ws.close(code=4001, message=b"expected hello")
            return
        try:
            hello = json.loads(incoming.data)
        except json.JSONDecodeError:
            await ws.close(code=4001, message=b"bad hello")
            return
        if not isinstance(hello, dict) or hello.get("type") != "hello":
            await ws.close(code=4001, message=b"expected hello")
            return
        protocol = hello.get("protocol")
        if type(protocol) is not int or protocol not in (1, 2):
            await self._reject_protocol(ws, "unsupported protocol")
            return
        if hello.get("room") is not None:
            hello_room = self.canon(str(hello.get("room")))
            if hello_room is None:
                await ws.close(code=4004, message=b"unknown room")
                return
            if hello_room != room:
                await ws.close(code=4001, message=b"room mismatch")
                return
        if not await self.wait_csd():
            if not ws.closed:
                await ws.close(code=1001, message=b"shutdown")
            return
        client = Client(self, ws, room, protocol)
        async with self.lock:
            if self.stopping or not self.csd:
                join = False
            else:
                self._enqueue_join_locked(client)
                self.clients.add(client)
                join = True
        if not join:
            if not ws.closed:
                await ws.close(code=1001, message=b"shutdown")
            return
        print(f"join room={room} protocol={protocol} gop={len(self.gop)} epoch={self.epoch}", flush=True)
        client.sender = asyncio.create_task(self.sender(client))
        try:
            await self.reader(client)
        finally:
            await self.detach(client)

    async def _reject_protocol(self, ws: web.WebSocketResponse, message: str) -> None:
        with contextlib.suppress(Exception):
            await ws.send_json({"type": "error", "code": "unsupported_protocol", "message": message})
        if not ws.closed:
            await ws.close(code=4002, message=b"unsupported protocol")

    async def wait_csd(self) -> bool:
        deadline = time.monotonic() + 30.0
        while not self.stopping and time.monotonic() < deadline:
            remaining = deadline - time.monotonic()
            try:
                await asyncio.wait_for(self.csd_ready.wait(), remaining)
            except asyncio.TimeoutError:
                return False
            async with self.lock:
                if self.stopping:
                    return False
                if self.csd:
                    return True
        return False

    def _enqueue_join_locked(self, client: Client) -> None:
        client.offer_msg_locked(self.config_msg(client.room))
        client.offer_msg_locked(self.settings_msg(client.room))
        client.offer_msg_locked(self.options_msg())
        client.offer_msg_locked(self.state_msg(client.room))
        if not self.idle and not self.resume_at_keyframe:
            for packed in self.gop:
                flags = packed[1]
                client.offer_frame_locked(packed, bool(flags & FLAG_KEY))

    async def reader(self, client: Client) -> None:
        while not client.closing and not self.stopping:
            msg = await client.ws.receive()
            if msg.type == WSMsgType.TEXT:
                self.on_text(client, msg.data)
            elif msg.type == WSMsgType.BINARY:
                continue
            elif msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSING, WSMsgType.CLOSED, WSMsgType.ERROR):
                break

    def on_text(self, client: Client, raw: str) -> None:
        try:
            msg = json.loads(raw)
        except json.JSONDecodeError:
            return
        if not isinstance(msg, dict):
            return
        kind = msg.get("type")
        if kind == "ping":
            client_buffer_pong(client, msg)
        elif kind == "set":
            self.on_set(client, msg)
        elif kind == "stats":
            self.on_stats(client, msg)
        # now_playing is accepted and ignored: the fake track stays put.

    def on_set(self, client: Client, msg: dict) -> None:
        result_id = msg.get("id")
        values = msg.get("values")
        if not isinstance(values, dict):
            self._reply_set(client, result_id, False, "missing values")
            return
        room_values = self.settings[client.room]
        error = validate_values(values)
        if error:
            self._reply_set(client, result_id, False, error)
            return
        applied = dict(room_values)
        if "colors" in values:
            applied["colors"] = list(values["colors"])
        for key in ("preset", "overlay", "brightness", "lyric_offset_ms", "showing"):
            if key in values:
                applied[key] = values[key]
        self.settings[client.room] = applied
        if values.get("showing") is False:
            print(f"set room={client.room} showing=false", flush=True)
        self._reply_set(client, result_id, True, None)
        self.spawn(self._broadcast_settings_later(client.room))

    def _reply_set(self, client: Client, result_id, ok: bool, error: str | None) -> None:
        payload = {"type": "set_result", "id": result_id, "ok": ok}
        if ok:
            # This process never writes Home Assistant.
            payload["local_only"] = True
        elif error:
            payload["error"] = error
        # offer_msg takes the lock itself via a scheduled call; the reader
        # is outside the lock, so take it here.
        self.spawn(self._offer(client, payload))

    async def _offer(self, client: Client, payload: dict) -> None:
        async with self.lock:
            if client in self.clients:
                client.offer_msg_locked(payload)

    async def _broadcast_settings_later(self, room: str) -> None:
        await asyncio.sleep(SET_ECHO_DELAY_S)
        async with self.lock:
            if self.stopping:
                return
            payload = self.settings_msg(room)
            for client in self.clients:
                if client.room == room:
                    client.offer_msg_locked(payload)

    def on_stats(self, client: Client, msg: dict) -> None:
        parts = [f"room={client.room}"]
        for key in STATS_KEYS:
            if key in msg:
                parts.append(f"{key}={msg[key]}")
        print("stats " + " ".join(parts), flush=True)
        if self.log_fp is None:
            return
        record = {"t_us": unix_us(), "room": client.room, "type": "stats"}
        for key in STATS_KEYS:
            if key in msg:
                record[key] = msg[key]
        self.log_fp.write(json.dumps(record, separators=(",", ":")) + "\n")
        self.log_fp.flush()

    async def sender(self, client: Client) -> None:
        try:
            while not client.closing:
                item = await client.take()
                if item is None or client.ws.closed:
                    return
                if isinstance(item, dict):
                    payload = item
                    if payload.get("type") == "pong" and payload.get("t2") is None:
                        payload = dict(payload)
                        payload["t2"] = unix_us()
                    await client.ws.send_json(payload)
                else:
                    await client.ws.send_bytes(item)
        except asyncio.CancelledError:
            raise
        except (ConnectionResetError, ConnectionError, RuntimeError, aiohttp.ClientConnectionError) as exc:
            client.closing = True
            print(f"send error room={client.room} {type(exc).__name__}: {exc}", flush=True)
        except Exception as exc:
            client.closing = True
            print(f"send error room={client.room} {type(exc).__name__}: {exc}", flush=True)

    async def detach(self, client: Client) -> None:
        async with self.lock:
            self.clients.discard(client)
        client.closing = True
        client.event.set()
        sender = client.sender
        if sender is not None and not sender.done():
            sender.cancel()
            with contextlib.suppress(asyncio.CancelledError, asyncio.TimeoutError, Exception):
                await asyncio.wait_for(sender, 2.0)

    def config_msg(self, room: str) -> dict:
        if self.codec == "h264":
            mime, profile = "video/avc", "high"
        else:
            mime, profile = "video/hevc", "main"
        return {
            "type": "config",
            "protocol": 2,
            "room": room,
            "session": room,
            "epoch": self.epoch,
            "codec": self.codec,
            "mime": mime,
            "profile": profile,
            "width": self.width,
            "height": self.height,
            "fps": self.fps,
            "csd": list(self.csd or []),
            "lead_ms": self.lead_ms,
            "display_offset_ms": self.display_offset_ms,
        }

    def settings_msg(self, room: str) -> dict:
        values = self.settings[room]
        copied = dict(values)
        copied["colors"] = list(values["colors"])
        return {"type": "settings", "room": room, "values": copied}

    def options_msg(self) -> dict:
        return {
            "type": "options",
            "presets": [dict(item) for item in PRESETS],
            "overlays": [dict(item) for item in OVERLAYS],
            "colors": {"count": 4, "swatches": [list(item) for item in SWATCHES]},
            "brightness": {"min": 0.0, "max": 1.0, "step": 0.05},
            "lyric_offset_ms": {"min": -2000, "max": 2000, "step": 50},
        }

    def state_msg(self, room: str) -> dict:
        values = self.settings[room]
        preset = PRESET_IDS.get(values["preset"])
        viewers = sum(1 for client in self.clients if client.room == room)
        playing = not self.idle
        return {
            "type": "state",
            "room": room,
            "status": "playing" if playing else "idle",
            "track": {
                "title": "Test tone pattern",
                "artist": "Fake hub",
                "album": "Test patterns",
                "duration": TRACK_DURATION_S,
                "image": None,
            },
            "position": round(self.position, 1),
            "playing": playing,
            "audio_mode": "demo",
            "source": "fake_hub",
            "preset_name": preset["name"] if preset else values["preset"],
            "lyrics": None,
            "viewers": viewers,
            "ha": ha_entities(room),
        }

    async def state_loop(self) -> None:
        while not self.stopping:
            await asyncio.sleep(STATE_INTERVAL_S)
            if self.stopping:
                return
            async with self.lock:
                if not self.idle:
                    self.position = (self.position + STATE_INTERVAL_S) % TRACK_DURATION_S
                for room in self.rooms:
                    payload = self.state_msg(room)
                    for client in self.clients:
                        if client.room == room:
                            client.offer_msg_locked(payload)

    async def idle_loop(self) -> None:
        while not self.stopping:
            await asyncio.sleep(self.idle_every)
            if self.stopping:
                return
            async with self.lock:
                self.idle = not self.idle
                if self.idle:
                    status = "idle"
                else:
                    status = "playing"
                    self.resume_at_keyframe = True
                    self.gop.clear()
                print(f"status {status}", flush=True)
                for room in self.rooms:
                    payload = self.state_msg(room)
                    for client in self.clients:
                        if client.room == room:
                            client.offer_msg_locked(payload)

    async def drop_loop(self) -> None:
        while not self.stopping:
            await asyncio.sleep(self.drop_every)
            if self.stopping:
                return
            print("drop clients code=4000", flush=True)
            await self.disconnect_all(4000, None)

    async def restart_loop(self) -> None:
        while not self.stopping:
            await asyncio.sleep(self.restart_every)
            if self.stopping:
                return
            print("encoder restart", flush=True)
            self.restart_event.set()
            await self._kill_ffmpeg()

    async def encoder_loop(self) -> None:
        try:
            while not self.stopping:
                self.epoch += 1
                async with self.lock:
                    self.seq = 0
                    self.gop.clear()
                    self.csd = None
                    self.vps = b""
                    self.sps = b""
                    self.pps = b""
                    self.csd_ready.clear()
                    self.disc_next = self.epoch > 1
                    for client in self.clients:
                        client.buffer.clear()
                        client.drop_video = False
                await self.run_one_encoder()
                if self.stopping:
                    break
                self.restart_event.clear()
                await asyncio.sleep(0.2)
        except asyncio.CancelledError:
            await self._kill_ffmpeg()
            raise
        except Exception:
            traceback.print_exc()
            raise

    async def run_one_encoder(self) -> None:
        attempts = [True, False] if self.try_drawtext and self.font else [False]
        seen = set()
        for use_drawtext in attempts:
            if use_drawtext in seen or self.stopping:
                return
            seen.add(use_drawtext)
            produced, err = await self.spawn_and_pump(use_drawtext)
            self.last_error = err
            if self.stopping or produced > 0:
                return
            if use_drawtext:
                self.try_drawtext = False
                tail = err.decode("utf-8", "replace").strip().splitlines()
                detail = tail[-1] if tail else "ffmpeg exited"
                print(f"drawtext/fonts failed; falling back to testsrc2 alone ({detail})", flush=True)
                continue
            print("encoder produced no frames; retrying", flush=True)
            return

    async def spawn_and_pump(self, use_drawtext: bool) -> tuple[int, bytes]:
        clock_stop = asyncio.Event()
        clock_task = None
        if use_drawtext and self.font:
            write_clock(self.clock_path)
            clock_task = asyncio.create_task(clock_loop(self.clock_path, clock_stop))
        cmd = ffmpeg_cmd(
            self.codec,
            self.width,
            self.height,
            self.fps,
            self.font if use_drawtext else None,
            self.clock_path if use_drawtext else None,
        )
        proc = await asyncio.create_subprocess_exec(
            *cmd,
            stdout=asyncio.subprocess.PIPE,
            stderr=asyncio.subprocess.PIPE,
            start_new_session=True,
        )
        async with self.proc_lock:
            self.proc = proc
        bucket: list[bytes] = []
        err_task = asyncio.create_task(drain_stderr(proc, bucket))
        produced = 0
        try:
            produced = await self.pump(proc, use_drawtext)
        finally:
            await self._kill_ffmpeg()
            if clock_task is not None:
                clock_stop.set()
                with contextlib.suppress(asyncio.CancelledError):
                    await clock_task
            with contextlib.suppress(asyncio.TimeoutError):
                await asyncio.wait_for(err_task, 2.0)
            if not err_task.done():
                err_task.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await err_task
        return produced, b"".join(bucket)[-4000:]

    async def pump(self, proc: asyncio.subprocess.Process, use_drawtext: bool) -> int:
        assert proc.stdout is not None
        splitter = AnnexBSplitter(self.codec)
        produced = 0
        while not self.stopping:
            chunk = await proc.stdout.read(65536)
            if not chunk:
                break
            for unit, opened in splitter.feed(chunk, unix_us()):
                await self.on_au(unit, opened, use_drawtext)
                produced += 1
        if not self.stopping:
            for unit, opened in splitter.flush(unix_us()):
                await self.on_au(unit, opened, use_drawtext)
                produced += 1
        return produced

    async def on_au(self, unit: bytes, opened_us: int, use_drawtext: bool) -> None:
        nals = list(iter_nals(unit, self.codec))
        if not any(is_vcl(kind, self.codec) for kind, _raw in nals):
            return
        key = any(is_key_nal(kind, self.codec) for kind, _raw in nals)
        found = {"vps": b"", "sps": b"", "pps": b""}
        for kind, raw in nals:
            if self.codec == "h264":
                if kind == 7:
                    found["sps"] = raw
                elif kind == 8:
                    found["pps"] = raw
            else:
                if kind == 32:
                    found["vps"] = raw
                elif kind == 33:
                    found["sps"] = raw
                elif kind == 34:
                    found["pps"] = raw
        async with self.lock:
            if self.stopping:
                return
            if found["vps"]:
                self.vps = found["vps"]
            if found["sps"]:
                self.sps = found["sps"]
            if found["pps"]:
                self.pps = found["pps"]
            payload = unit
            if key:
                payload = ensure_parameter_sets(unit, self.codec, self.vps, self.sps, self.pps)
            csd_became_ready = False
            if self.csd is None and self._have_parameter_sets():
                self.csd = self._build_csd()
                self.csd_ready.set()
                csd_became_ready = True
                if self.epoch_announced != self.epoch:
                    self.epoch_announced = self.epoch
                    self.drawtext_on = bool(use_drawtext)
                    print(
                        f"encoder epoch={self.epoch} codec={self.codec} "
                        f"{self.width}x{self.height}@{self.fps} drawtext={int(self.drawtext_on)}",
                        flush=True,
                    )
            seq = self.seq
            self.seq += 1
            media_us = seq * 1_000_000 // self.fps
            show_us = opened_us + self.lead_us + self.offset_us
            send = not self.idle
            if self.resume_at_keyframe and not key:
                send = False
            flags = FLAG_KEY if key else 0
            if send and self.resume_at_keyframe:
                flags |= FLAG_DISCONTINUITY
                self.resume_at_keyframe = False
            if send and self.disc_next:
                flags |= FLAG_DISCONTINUITY
                self.disc_next = False
            packed = pack_frame(self.epoch, seq, media_us, show_us, flags, payload)
            if key:
                self.gop = [packed]
            elif self.gop:
                self.gop.append(packed)
                if len(self.gop) > self.fps * 2 + 2:
                    self.gop.clear()
            if csd_became_ready:
                for client in self.clients:
                    client.offer_msg_locked(self.config_msg(client.room))
            if not send:
                return
            for client in self.clients:
                client.offer_frame_locked(packed, key)

    def _have_parameter_sets(self) -> bool:
        if self.codec == "h264":
            return bool(self.sps and self.pps)
        return bool(self.vps and self.sps and self.pps)

    def _build_csd(self) -> list[str]:
        if self.codec == "h264":
            blobs = [self.sps, self.pps]
        else:
            blobs = [self.vps + self.sps + self.pps]
        return [base64.b64encode(blob).decode("ascii") for blob in blobs]

    async def disconnect_all(self, code: int, reason: str | None) -> None:
        async with self.lock:
            clients = list(self.clients)
            self.clients.clear()
        for client in clients:
            client.closing = True
            client.event.set()
            if client.sender is not None and not client.sender.done():
                client.sender.cancel()
                with contextlib.suppress(asyncio.CancelledError, asyncio.TimeoutError, Exception):
                    await asyncio.wait_for(client.sender, 2.0)
            with contextlib.suppress(Exception):
                if reason and not client.ws.closed:
                    await asyncio.wait_for(client.ws.send_json({"type": "stop", "reason": reason}), 1.0)
            await close_ws(client.ws, code, reason.encode("ascii") if reason else b"")

    async def shutdown(self, code: int = 1001, reason: str = "shutdown") -> None:
        if self.stopping and self.encoder_task is None:
            return
        self.stopping = True
        self.csd_ready.set()
        self.restart_event.set()
        await self._kill_ffmpeg()
        for task in (self.idle_task, self.drop_task, self.restart_task, self.state_task, self.encoder_task):
            await cancel_task(task)
        self.encoder_task = None
        for task in list(self.background):
            await cancel_task(task)
        await self.disconnect_all(code, reason)
        if self.log_fp is not None:
            self.log_fp.close()
            self.log_fp = None
        with contextlib.suppress(OSError):
            os.remove(self.clock_path)
        await asyncio.sleep(0.05)

    async def _kill_ffmpeg(self) -> None:
        async with self.proc_lock:
            proc = self.proc
            self.proc = None
        if proc is None or proc.returncode is not None:
            return
        _signal_group(proc, signal.SIGTERM)
        try:
            await asyncio.wait_for(proc.wait(), 1.5)
        except (asyncio.TimeoutError, Exception):
            _signal_group(proc, signal.SIGKILL)
            with contextlib.suppress(Exception):
                await asyncio.wait_for(proc.wait(), 1.0)


def client_buffer_pong(client: Client, msg: dict) -> None:
    payload = {
        "type": "pong",
        "id": msg.get("id"),
        "t0": msg.get("t0"),
        "t1": unix_us(),
        "t2": None,
    }
    client.hub.spawn(client.hub._offer(client, payload))


def ensure_parameter_sets(unit: bytes, codec: str, vps: bytes, sps: bytes, pps: bytes) -> bytes:
    if codec == "h264":
        required = [blob for blob in (sps, pps) if blob and blob not in unit]
    else:
        required = [blob for blob in (vps, sps, pps) if blob and blob not in unit]
    if not required:
        return unit
    nals = list(iter_nals(unit, codec))
    if not nals:
        return b"".join(required) + unit
    first = nals[0][1]
    return first + b"".join(required) + unit[len(first) :]


def default_settings() -> dict:
    return {
        "preset": PRESETS[0]["id"],
        "overlay": "lyrics",
        "colors": list(SWATCHES[0]),
        "brightness": 0.85,
        "lyric_offset_ms": 0,
        "showing": True,
    }


def ha_entities(room: str) -> dict:
    return {
        "preset": f"select.visualizer_{room}_preset",
        "overlay": f"select.visualizer_{room}_overlay",
        "colors": [f"light.visualizer_{room}_color_{index}" for index in range(1, 5)],
        "brightness": f"number.visualizer_{room}_brightness",
        "lyric_offset_ms": f"number.visualizer_{room}_lyric_offset",
        "showing": f"switch.visualizer_{room}_showing",
    }


def validate_values(values: dict) -> str | None:
    allowed = {"preset", "overlay", "colors", "brightness", "lyric_offset_ms", "showing"}
    for key in values:
        if key not in allowed:
            return "unknown setting"
    if "preset" in values:
        preset = values["preset"]
        if not isinstance(preset, str) or preset not in PRESET_IDS:
            return "unknown preset"
    if "overlay" in values:
        overlay = values["overlay"]
        if not isinstance(overlay, str) or overlay not in OVERLAY_IDS:
            return "unknown overlay"
    if "colors" in values:
        colors = values["colors"]
        if not isinstance(colors, list) or len(colors) > 4:
            return "bad colors"
        if any(not isinstance(item, str) or not COLOR_RE.fullmatch(item) for item in colors):
            return "bad colors"
    if "brightness" in values:
        brightness = values["brightness"]
        if isinstance(brightness, bool) or not isinstance(brightness, (int, float)):
            return "brightness out of range"
        if brightness != brightness or brightness < 0 or brightness > 1:
            return "brightness out of range"
    if "lyric_offset_ms" in values:
        offset = values["lyric_offset_ms"]
        if type(offset) is not int or offset < -2000 or offset > 2000:
            return "lyric_offset_ms out of range"
    if "showing" in values and type(values["showing"]) is not bool:
        return "showing must be a boolean"
    return None


def parse_size(text: str) -> tuple[int, int]:
    match = re.fullmatch(r"(\d+)x(\d+)", text or "")
    if not match:
        raise SystemExit("error: --size must be WxH")
    width, height = int(match.group(1)), int(match.group(2))
    if width < 16 or height < 16 or width % 2 or height % 2:
        raise SystemExit("error: --size must be even and at least 16x16")
    return width, height


def ffmpeg_cmd(codec: str, width: int, height: int, fps: int, font: str | None, clock_path: str | None) -> list[str]:
    gop = max(2, fps * 2)
    cmd = [
        "ffmpeg",
        "-hide_banner",
        "-loglevel",
        "error",
        "-nostdin",
        "-re",
        "-f",
        "lavfi",
        "-i",
        f"testsrc2=size={width}x{height}:rate={fps}",
    ]
    if font and clock_path:
        fontsize = max(24, min(72, height // 12))
        drawtext = (
            f"drawtext=fontfile={font}:textfile={clock_path}:reload=1:"
            f"fontsize={fontsize}:fontcolor=white:box=1:boxcolor=black@0.7:"
            f"x=(w-text_w)/2:y=h-text_h-{max(16, height // 30)}"
        )
        cmd.extend(["-vf", drawtext])
    cmd.extend(["-an", "-pix_fmt", "yuv420p"])
    if codec == "h264":
        cmd.extend(
            [
                "-c:v",
                "libx264",
                "-preset",
                "veryfast",
                "-tune",
                "zerolatency",
                "-bf",
                "0",
                "-g",
                str(gop),
                "-profile:v",
                "high",
                "-x264-params",
                f"repeat-headers=1:scenecut=0:keyint={gop}:min-keyint={gop}",
                "-bsf:v",
                "h264_metadata=aud=insert",
                "-f",
                "h264",
            ]
        )
    else:
        cmd.extend(
            [
                "-c:v",
                "libx265",
                "-preset",
                "ultrafast",
                "-tune",
                "zerolatency",
                "-bf",
                "0",
                "-g",
                str(gop),
                "-x265-params",
                f"bframes=0:keyint={gop}:min-keyint={gop}:scenecut=0:repeat-headers=1",
                "-bsf:v",
                "hevc_metadata=aud=insert",
                "-f",
                "hevc",
            ]
        )
    cmd.append("pipe:1")
    return cmd


def write_clock(path: str) -> None:
    stamp = datetime.datetime.now().strftime("%H:%M:%S.%f")[:-3]
    temporary = path + ".tmp"
    with open(temporary, "w", encoding="utf-8") as handle:
        handle.write(stamp)
    os.replace(temporary, path)


async def clock_loop(path: str, stop: asyncio.Event) -> None:
    while not stop.is_set():
        try:
            write_clock(path)
        except OSError:
            return
        try:
            await asyncio.wait_for(stop.wait(), 0.05)
        except asyncio.TimeoutError:
            continue


async def drain_stderr(proc: asyncio.subprocess.Process, bucket: list[bytes]) -> None:
    if proc.stderr is None:
        return
    while True:
        chunk = await proc.stderr.read(65536)
        if not chunk:
            return
        bucket.append(chunk)
        if sum(len(part) for part in bucket) > 16000:
            blob = b"".join(bucket)[-8000:]
            bucket[:] = [blob]


def _signal_group(proc: asyncio.subprocess.Process, sig: int) -> None:
    try:
        os.killpg(proc.pid, sig)
    except (ProcessLookupError, PermissionError, OSError):
        with contextlib.suppress(ProcessLookupError, OSError):
            proc.send_signal(sig)


async def cancel_task(task: asyncio.Task | None) -> None:
    if task is None or task.done():
        return
    task.cancel()
    with contextlib.suppress(asyncio.CancelledError, asyncio.TimeoutError, Exception):
        await asyncio.wait_for(task, 2.0)


async def close_ws(ws: web.WebSocketResponse, code: int, message: bytes = b"") -> None:
    if ws.closed:
        return
    try:
        await asyncio.wait_for(ws.close(code=code, message=message), 1.0)
    except (asyncio.TimeoutError, Exception):
        transport = ws._req.transport if ws._req is not None else None
        if transport is not None:
            transport.abort()


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="Fake visualizer hub (video only, no audio).")
    parser.add_argument("--port", type=int, default=8790)
    parser.add_argument("--host", default="0.0.0.0")
    parser.add_argument("--codec", choices=("h264", "hevc"), default="h264")
    parser.add_argument("--size", default="1920x1080")
    parser.add_argument("--fps", type=int, default=30)
    parser.add_argument("--lead-ms", type=int, default=400)
    parser.add_argument("--display-offset-ms", type=int, default=0)
    parser.add_argument("--idle-every", type=float, default=0)
    parser.add_argument("--drop-every", type=float, default=0)
    parser.add_argument("--restart-every", type=float, default=0)
    parser.add_argument("--rooms", default="living_room,bedroom")
    parser.add_argument("--log", default="")
    parser.add_argument("--selftest", action="store_true")
    return parser.parse_args(argv)


def port_allowed(port: int) -> bool:
    return HOST_MIN_PORT <= port <= HOST_MAX_PORT


def free_port(preferred: int) -> int:
    order = list(range(preferred, HOST_MAX_PORT + 1)) + list(range(HOST_MIN_PORT, preferred))
    for port in order:
        with socket.socket(socket.AF_INET, socket.SOCK_STREAM) as sock:
            sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
            try:
                sock.bind(("127.0.0.1", port))
            except OSError:
                continue
            return port
    raise SystemExit("error: no free port in 8790-8799")


async def serve(args: argparse.Namespace) -> int:
    hub = Hub(args)
    runner = await hub.start()
    loop = asyncio.get_running_loop()
    stop = asyncio.Event()

    def ask_stop() -> None:
        stop.set()

    def ask_usr1() -> None:
        asyncio.create_task(hub.disconnect_all(4010, "off"))

    loop.add_signal_handler(signal.SIGINT, ask_stop)
    loop.add_signal_handler(signal.SIGTERM, ask_stop)
    loop.add_signal_handler(signal.SIGUSR1, ask_usr1)
    rooms = ",".join(hub.rooms)
    print(
        f"fake hub http://{args.host}:{args.port}/tv/info codec={args.codec} rooms={rooms}",
        flush=True,
    )
    try:
        await stop.wait()
    finally:
        await hub.shutdown()
        await runner.cleanup()
    return 0


async def selftest(args: argparse.Namespace) -> int:
    args.host = "127.0.0.1"
    args.port = free_port(args.port if port_allowed(args.port) else HOST_MIN_PORT)
    args.idle_every = 0
    args.drop_every = 0
    args.restart_every = 0
    args.log = ""
    hub = Hub(args)
    runner = await hub.start()
    problems: list[str] = []
    summary = ""
    try:
        problems, summary = await asyncio.wait_for(exercise(hub), 75)
    except asyncio.TimeoutError:
        problems.append("selftest timed out")
        if hub.last_error:
            problems.append(hub.last_error.decode("utf-8", "replace")[-400:])
    except Exception as exc:
        problems.append(f"{type(exc).__name__}: {exc}")
        traceback.print_exc()
    finally:
        try:
            await asyncio.wait_for(hub.shutdown(), 8)
        except asyncio.TimeoutError:
            print("shutdown timed out", flush=True)
        with contextlib.suppress(Exception):
            await asyncio.wait_for(runner.cleanup(), 3)
        gc.collect()
        await asyncio.sleep(0)
    if summary:
        print(summary, flush=True)
    for problem in problems:
        print(f"FAIL {problem}", flush=True)
    if problems:
        print(f"selftest codec={args.codec} FAIL", flush=True)
        return 1
    print(f"selftest codec={args.codec} PASS", flush=True)
    return 0


async def exercise(hub: Hub) -> tuple[list[str], str]:
    problems: list[str] = []
    room = hub.rooms[0]
    base = f"http://127.0.0.1:{hub.port}"
    timeout = aiohttp.ClientTimeout(total=80)
    frames = []
    pongs = {}
    sent_pings = {}
    config = None
    async with aiohttp.ClientSession(timeout=timeout) as session:
        async with session.get(base + "/") as response:
            text = await response.text()
            if response.status != 200 or "/tv/info" not in text:
                problems.append(f"GET / status={response.status}")
        async with session.get(base + "/tv/info") as response:
            info = await response.json(content_type=None)
            if info.get("service") != "tv-visualizer" or info.get("protocol") != 2:
                problems.append(f"/tv/info unexpected {info!r}")
            if info.get("min_protocol") != 1 or info.get("stream") != "/tv/stream":
                problems.append(f"/tv/info fields {info!r}")
            if room not in info.get("rooms", []):
                problems.append("room missing from /tv/info")
        url = f"{base}/tv/stream?room={room}&v=1"
        async with session.ws_connect(url, compress=0, max_msg_size=WS_MAX_BYTES, autoping=True) as ws:
            await ws.send_json(
                {
                    "type": "hello",
                    "protocol": 1,
                    "room": room,
                    "client": {
                        "app": "visualizer_fake_hub",
                        "version": "selftest",
                        "model": "selftest",
                        "sdk": 0,
                        "abi": "x86_64",
                    },
                    "display": {"width": hub.width, "height": hub.height, "refresh_hz": 60.0},
                    "decoders": [
                        {
                            "mime": "video/avc" if hub.codec == "h264" else "video/hevc",
                            "name": "selftest",
                            "hw": False,
                            "max_width": hub.width,
                            "max_height": hub.height,
                            "max_fps": hub.fps,
                            "profiles": ["high"] if hub.codec == "h264" else ["main"],
                            "max_level": "4.2",
                        }
                    ],
                    "network": "loopback",
                }
            )

            async def send_pings() -> None:
                for ping_id in range(1, 9):
                    t0 = unix_us()
                    sent_pings[ping_id] = t0
                    await ws.send_json({"type": "ping", "id": ping_id, "t0": t0})
                    await asyncio.sleep(0.1)

            ping_task = asyncio.create_task(send_pings())
            deadline = time.monotonic() + 45.0
            try:
                while time.monotonic() < deadline and (config is None or len(frames) < 60 or len(pongs) < 8):
                    remaining = max(0.1, deadline - time.monotonic())
                    try:
                        msg = await asyncio.wait_for(ws.receive(), remaining)
                    except asyncio.TimeoutError:
                        break
                    if msg.type == WSMsgType.TEXT:
                        payload = json.loads(msg.data)
                        if payload.get("type") == "config" and config is None:
                            config = payload
                        elif payload.get("type") == "pong":
                            pongs[payload.get("id")] = payload
                        elif payload.get("type") == "error":
                            problems.append(f"hub error {payload}")
                    elif msg.type == WSMsgType.BINARY:
                        flags, epoch, seq, media_us, show_us, annex = parse_frame(msg.data)
                        frames.append(
                            {
                                "flags": flags,
                                "epoch": epoch,
                                "seq": seq,
                                "media_us": media_us,
                                "show_us": show_us,
                                "recv_us": unix_us(),
                                "payload": annex,
                            }
                        )
                    elif msg.type in (WSMsgType.CLOSE, WSMsgType.CLOSED, WSMsgType.ERROR):
                        problems.append(f"socket closed early type={msg.type} data={msg.data!r}")
                        break
            finally:
                ping_task.cancel()
                with contextlib.suppress(asyncio.CancelledError):
                    await ping_task
    if config is None:
        problems.append("no config")
        err = hub.last_error.decode("utf-8", "replace").strip()
        if err:
            problems.append(err[-400:])
        return problems, ""
    if config.get("codec") != hub.codec or config.get("width") != hub.width or config.get("fps") != hub.fps:
        problems.append(f"config mismatch {config.get('codec')} {config.get('width')} {config.get('fps')}")
    if config.get("lead_ms") != hub.lead_ms:
        problems.append(f"lead_ms {config.get('lead_ms')}")
    csd = config.get("csd") or []
    expected_csd = 2 if hub.codec == "h264" else 1
    if len(csd) != expected_csd:
        problems.append(f"csd count {len(csd)}")
    else:
        for blob in csd:
            raw = base64.b64decode(blob)
            if not raw.startswith(b"\x00\x00\x00\x01") and not raw.startswith(b"\x00\x00\x01"):
                problems.append("csd is not Annex-B")
                break
    if len(frames) < 60:
        problems.append(f"frames {len(frames)}")
    if frames:
        first = frames[0]
        if not first["flags"] & FLAG_KEY:
            problems.append(f"first flags {first['flags']}")
        if not first["payload"].startswith(b"\x00\x00\x00\x01"):
            problems.append("payload does not start with 00 00 00 01")
        epoch = config.get("epoch")
        for index, frame in enumerate(frames):
            if frame["epoch"] != (int(epoch) & 0xFFFF):
                problems.append(f"epoch mismatch at {index}")
                break
            if frame["media_us"] != frame["seq"] * 1_000_000 // hub.fps:
                problems.append(f"media_us at seq {frame['seq']}")
                break
            if index and frame["seq"] != frames[index - 1]["seq"] + 1:
                problems.append(f"seq jump {frames[index - 1]['seq']} -> {frame['seq']}")
                break
        lead_us = (hub.lead_ms + hub.display_offset_ms) * 1000
        last_delta = frames[-1]["show_us"] - frames[-1]["recv_us"]
        tail = frames[-10:]
        median_delta = sorted(item["show_us"] - item["recv_us"] for item in tail)[len(tail) // 2]
        if not (1_500_000_000_000_000 < frames[-1]["show_us"] < 2_000_000_000_000_000):
            problems.append(f"show_us not unix us {frames[-1]['show_us']}")
        if abs(last_delta - lead_us) > 2_000_000 or abs(median_delta - lead_us) > 2_000_000:
            problems.append(f"show_us delta last={last_delta} median10={median_delta} lead={lead_us}")
        if csd:
            raw_csd = b"".join(base64.b64decode(blob) for blob in csd)
            if raw_csd not in first["payload"] and not all(base64.b64decode(blob) in first["payload"] for blob in csd):
                problems.append("keyframe missing in-band parameter sets")
    if len(pongs) < 8:
        problems.append(f"pongs {len(pongs)}")
    for ping_id in range(1, 9):
        pong = pongs.get(ping_id)
        if not pong:
            continue
        t0 = sent_pings.get(ping_id)
        if pong.get("t0") != t0:
            problems.append(f"pong {ping_id} t0 mismatch")
            break
        t1 = pong.get("t1")
        t2 = pong.get("t2")
        if type(t1) is not int or type(t2) is not int or t2 < t1:
            problems.append(f"pong {ping_id} times t1={t1} t2={t2}")
            break
    decode_code = None
    if len(frames) >= 60 and not any(item.startswith("payload") or item.startswith("frames") for item in problems):
        annex = b"".join(frame["payload"] for frame in frames[:60])
        fmt = "h264" if hub.codec == "h264" else "hevc"
        proc = await asyncio.create_subprocess_exec(
            "ffmpeg",
            "-hide_banner",
            "-loglevel",
            "error",
            "-f",
            fmt,
            "-i",
            "pipe:0",
            "-f",
            "null",
            "-",
            stdin=asyncio.subprocess.PIPE,
            stdout=asyncio.subprocess.DEVNULL,
            stderr=asyncio.subprocess.PIPE,
        )
        _stdout, stderr = await proc.communicate(annex)
        decode_code = proc.returncode
        if decode_code != 0:
            detail = stderr.decode("utf-8", "replace").strip()[-300:]
            problems.append(f"ffmpeg decode exit {decode_code} {detail}")
    last_delta_ms = None
    if frames:
        last_delta_ms = (frames[-1]["show_us"] - frames[-1]["recv_us"]) / 1000.0
    seq_text = "-"
    if frames:
        seq_text = f"{frames[0]['seq']}..{frames[min(59, len(frames) - 1)]['seq']}"
    summary = (
        f"selftest codec={hub.codec} port={hub.port} frames={len(frames)} "
        f"epoch={None if config is None else config.get('epoch')} seq={seq_text} "
        f"first_keyframe={int(bool(frames and frames[0]['flags'] & FLAG_KEY))} "
        f"show_delta_ms={None if last_delta_ms is None else round(last_delta_ms, 1)} "
        f"pongs={len(pongs)} decode={decode_code} drawtext={int(hub.drawtext_on)}"
    )
    return problems, summary


def main(argv: list[str] | None = None) -> int:
    if shutil.which("ffmpeg") is None:
        print("error: ffmpeg not found", file=sys.stderr)
        return 1
    args = parse_args(argv)
    if not args.selftest and not port_allowed(args.port):
        print("error: --port must be in 8790-8799", file=sys.stderr)
        return 2
    try:
        if args.selftest:
            return asyncio.run(selftest(args))
        return asyncio.run(serve(args))
    except KeyboardInterrupt:
        return 0


if __name__ == "__main__":
    sys.exit(main())
