#!/usr/bin/env python3
"""Play a one-off audio or video file on a TV running HA TV Launcher, through Home Assistant.

    python3 scripts/tv_media.py play report.mp3                      # default TV, title from file name
    python3 scripts/tv_media.py play report.mp3 --title "Morning report" --text-file report.txt
    python3 scripts/tv_media.py play clip.mp4 --room living_room
    python3 scripts/tv_media.py play https://example.com/a.mp3        # URLs are streamed as-is
    python3 scripts/tv_media.py pause | resume | toggle | stop [--room bedroom]
    python3 scripts/tv_media.py seek 90
    python3 scripts/tv_media.py status
    python3 scripts/tv_media.py prune                                 # delete leftover uploads now

A local file is uploaded to Home Assistant's media folder as tvl-<time>-<name> and the TV deletes it
when playback ends or is stopped (--keep to leave it). Leftovers older than --max-age hours (e.g. the
TV was off) are pruned on every upload, so nothing piles up. If report.txt sits next to report.mp3 it
is used as the on-screen text automatically.

Home Assistant URL/token: --ha / HA_URL and HA_TOKEN env vars, else config/common.json +
config/secrets.json (homeAssistant.url, homeAssistant.token, optional homeAssistant.cliUrls list of
extra URLs to try when the LAN address isn't reachable). Standard library only, so it also runs on
any box with Python 3.8+ (an agent's host, a NAS, Home Assistant's own shell).
"""
from __future__ import annotations

import argparse
import base64
import json
import mimetypes
import os
import re
import socket
import ssl
import struct
import sys
import time
import urllib.error
import urllib.parse
import urllib.request
import uuid
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PREFIX = "tvl-"
LOCAL_ROOT = "media-source://media_source/local"


# ---- config ------------------------------------------------------------------------------

def load_ha(args) -> tuple[list[str], str]:
    urls: list[str] = []
    token = os.environ.get("HA_TOKEN", "")
    if args.ha:
        urls.append(args.ha)
    if os.environ.get("HA_URL"):
        urls.append(os.environ["HA_URL"])
    for name in ("config/common.json", "config/secrets.json"):
        p = ROOT / name
        if not p.exists():
            continue
        ha = json.loads(p.read_text()).get("homeAssistant", {})
        if ha.get("url"):
            urls.append(ha["url"])
        urls += ha.get("cliUrls", [])
        token = token or ha.get("token", "")
    if not token:
        sys.exit("No Home Assistant token: set HA_TOKEN or homeAssistant.token in config/secrets.json")
    seen, out = set(), []
    for u in urls:
        u = u.rstrip("/")
        if u and u not in seen:
            seen.add(u)
            out.append(u)
    if not out:
        sys.exit("No Home Assistant URL: pass --ha or set HA_URL")
    return out, token


class HA:
    def __init__(self, urls: list[str], token: str):
        self.token = token
        self.url = self._pick(urls)

    def _pick(self, urls: list[str]) -> str:
        for _ in range(3):
            for u in urls:
                try:
                    req = urllib.request.Request(u + "/api/", headers={"Authorization": "Bearer " + self.token})
                    with urllib.request.urlopen(req, timeout=4) as r:
                        if r.status == 200:
                            return u
                except Exception:  # noqa: BLE001
                    continue
        sys.exit("Couldn't reach Home Assistant at: " + ", ".join(urls))

    def rest(self, method: str, path: str, body: bytes | None = None, ctype: str = "application/json", timeout=60):
        req = urllib.request.Request(self.url + path, data=body, method=method, headers={
            "Authorization": "Bearer " + self.token, "Content-Type": ctype})
        for attempt in range(4):
            try:
                with urllib.request.urlopen(req, timeout=timeout) as r:
                    text = r.read().decode() or "null"
                    return json.loads(text)
            except urllib.error.HTTPError as e:
                sys.exit(f"Home Assistant {method} {path}: HTTP {e.code} {e.read().decode()[:300]}")
            except (urllib.error.URLError, OSError) as e:
                if attempt == 3:
                    sys.exit(f"Home Assistant {method} {path}: {e}")
                time.sleep(1.5)

    def fire(self, data: dict) -> None:
        self.rest("POST", "/api/events/tv_launcher_command", json.dumps(data).encode())

    def upload(self, path: Path, stamp: int | None = None) -> str:
        name = PREFIX + str(stamp or int(time.time())) + "-" + re.sub(r"[^A-Za-z0-9._-]+", "_", path.name)
        mime = mimetypes.guess_type(path.name)[0] or "application/octet-stream"
        if not mime.startswith(("audio/", "video/", "image/")):
            sys.exit(f"{path.name}: Home Assistant only accepts audio/video/image uploads (got {mime})")
        last = None
        for target in (LOCAL_ROOT + "/.", LOCAL_ROOT + "/", LOCAL_ROOT):
            boundary = uuid.uuid4().hex
            parts = [
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"media_content_id\"\r\n\r\n{target}\r\n".encode(),
                f"--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"{name}\"\r\n"
                f"Content-Type: {mime}\r\n\r\n".encode(),
                path.read_bytes(),
                f"\r\n--{boundary}--\r\n".encode(),
            ]
            req = urllib.request.Request(self.url + "/api/media_source/local_source/upload", data=b"".join(parts),
                                         method="POST", headers={"Authorization": "Bearer " + self.token,
                                                                 "Content-Type": f"multipart/form-data; boundary={boundary}"})
            for attempt in range(3):
                try:
                    with urllib.request.urlopen(req, timeout=300) as r:
                        # "local/./x" would be signed with the "/./" that HTTP clients strip.
                        return json.loads(r.read().decode())["media_content_id"].replace("/./", "/")
                except urllib.error.HTTPError as e:
                    last = f"HTTP {e.code} {e.read().decode()[:200]}"
                    break
                except (urllib.error.URLError, OSError) as e:
                    last = str(e)
                    time.sleep(1.5)
        sys.exit(f"Upload failed: {last}")


# ---- minimal websocket client (stdlib only) ---------------------------------------------

class WS:
    def __init__(self, ha: HA):
        u = urllib.parse.urlparse(ha.url)
        port = u.port or (443 if u.scheme == "https" else 80)
        for attempt in range(4):
            try:
                raw = socket.create_connection((u.hostname, port), timeout=8)
                break
            except OSError:
                if attempt == 3:
                    raise
                time.sleep(1.5)
        self.s = ssl.create_default_context().wrap_socket(raw, server_hostname=u.hostname) if u.scheme == "https" else raw
        key = base64.b64encode(os.urandom(16)).decode()
        self.s.sendall((f"GET /api/websocket HTTP/1.1\r\nHost: {u.hostname}:{port}\r\nUpgrade: websocket\r\n"
                        f"Connection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n").encode())
        head = b""
        while b"\r\n\r\n" not in head:
            chunk = self.s.recv(1)
            if not chunk:
                raise OSError("websocket handshake failed")
            head += chunk
        if b" 101 " not in head.split(b"\r\n")[0]:
            raise OSError("websocket handshake refused")
        self.id = 0
        self.recv()  # auth_required
        self.send({"type": "auth", "access_token": ha.token})
        if self.recv().get("type") != "auth_ok":
            raise OSError("websocket auth failed")

    def send(self, obj: dict) -> None:
        data = json.dumps(obj).encode()
        hdr = bytearray([0x81])
        n = len(data)
        if n < 126:
            hdr.append(0x80 | n)
        elif n < 65536:
            hdr += bytes([0x80 | 126]) + struct.pack(">H", n)
        else:
            hdr += bytes([0x80 | 127]) + struct.pack(">Q", n)
        mask = os.urandom(4)
        self.s.sendall(bytes(hdr) + mask + bytes(b ^ mask[i % 4] for i, b in enumerate(data)))

    def _exact(self, n: int) -> bytes:
        buf = b""
        while len(buf) < n:
            chunk = self.s.recv(n - len(buf))
            if not chunk:
                raise OSError("websocket closed")
            buf += chunk
        return buf

    def recv(self) -> dict:
        payload = b""
        while True:
            b1, b2 = self._exact(2)
            n = b2 & 0x7F
            if n == 126:
                n = struct.unpack(">H", self._exact(2))[0]
            elif n == 127:
                n = struct.unpack(">Q", self._exact(8))[0]
            data = self._exact(n)
            op = b1 & 0x0F
            if op == 9:  # ping
                continue
            payload += data
            if b1 & 0x80:
                return json.loads(payload.decode())

    def call(self, obj: dict) -> dict:
        self.id += 1
        obj["id"] = self.id
        self.send(obj)
        while True:
            m = self.recv()
            if m.get("type") == "result" and m.get("id") == self.id:
                return m

    def close(self) -> None:
        try:
            self.s.close()
        except OSError:
            pass


def prune(ha: HA, max_age_h: float, quiet=False) -> int:
    try:
        ws = WS(ha)
    except OSError as e:
        if not quiet:
            print("prune skipped:", e)
        return 0
    removed = 0
    try:
        r = ws.call({"type": "media_source/browse_media", "media_content_id": LOCAL_ROOT + "/."})
        if not r.get("success"):
            r = ws.call({"type": "media_source/browse_media", "media_content_id": LOCAL_ROOT})
        now = time.time()
        for child in (r.get("result") or {}).get("children", []):
            m = re.match(re.escape(PREFIX) + r"(\d+)-", child.get("title", ""))
            if not m or now - int(m.group(1)) < max_age_h * 3600:
                continue
            res = ws.call({"type": "media_source/local_source/remove", "media_content_id": child["media_content_id"]})
            if res.get("success"):
                removed += 1
                if not quiet:
                    print("removed", child["title"])
    finally:
        ws.close()
    return removed


# ---- commands ----------------------------------------------------------------------------

PART_BYTES = 9 * 1024 * 1024  # Home Assistant rejects request bodies over 10 MB


def upload_parts(ha: HA, p: Path) -> list[str]:  # noqa: D401
    """Uploads p, in consecutive byte slices if it's too big for one request; the TV stitches them."""
    size = p.stat().st_size
    if size <= PART_BYTES:
        return [ha.upload(p)]
    import tempfile
    ids = []
    with tempfile.TemporaryDirectory() as d, p.open("rb") as f:
        stamp = int(time.time())
        n = 0
        while chunk := f.read(PART_BYTES):
            part = Path(d) / f"{p.stem}.part{n:02d}{p.suffix}"
            part.write_bytes(chunk)
            ids.append(ha.upload(part, stamp=stamp))
            n += 1
            print(f"  part {n}/{-(-size // PART_BYTES)}")
    return ids


def cmd_play(ha: HA, a) -> None:
    src = a.source
    cleanup = False
    text = a.text
    if text is None and a.text_file:
        text = Path(a.text_file).read_text()
    if re.match(r"^(https?://|/local/|media-source://)", src):
        url = src
    else:
        p = Path(src).expanduser()
        if not p.is_file():
            sys.exit(f"No such file: {p}")
        if text is None:
            side = p.with_suffix(".txt")
            if side.is_file():
                text = side.read_text()
        removed = prune(ha, a.max_age, quiet=True)
        if removed:
            print(f"pruned {removed} old upload(s)")
        print(f"uploading {p.name} ({p.stat().st_size / 1e6:.1f} MB)…")
        parts = upload_parts(ha, p)
        url = parts[0]
        cleanup = not a.keep
    data = {"room": a.room, "command": "play_media", "url": url, "kind": a.kind, "cleanup": cleanup, "loop": a.loop}
    if not re.match(r"^(https?://|/local/|media-source://)", src) and len(parts) > 1:
        size = Path(src).expanduser().stat().st_size
        data["parts"] = parts
        data["part_sizes"] = [min(PART_BYTES, size - i * PART_BYTES) for i in range(len(parts))]
    for k in ("title", "subtitle", "image", "volume"):
        v = getattr(a, k)
        if v is not None:
            data[k] = v
    if text:
        data["text"] = text.strip()
    ha.fire(data)
    print(f"sent to {a.room}: {url}")


def cmd_simple(ha: HA, a, command: str, **extra) -> None:
    ha.fire({"room": a.room, "command": command, **extra})
    print(f"{command} -> {a.room}")


def cmd_status(ha: HA, a) -> None:
    s = ha.rest("GET", f"/api/states/sensor.tv_launcher_{a.room}")
    attrs = s.get("attributes", {})
    print(s.get("state"), json.dumps({k: v for k, v in attrs.items() if k.startswith("media_")}, indent=1))


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--ha", help="Home Assistant base URL (else HA_URL / repo config)")
    ap.add_argument("--room", default=os.environ.get("TV_ROOM", "living_room"), help="TV room id (e.g. living_room), or all; default $TV_ROOM or living_room")
    sub = ap.add_subparsers(dest="cmd", required=True)
    p = sub.add_parser("play")
    p.add_argument("source", help="local file, http(s) URL, /local/... path or media-source:// id")
    p.add_argument("--title")
    p.add_argument("--subtitle")
    p.add_argument("--text")
    p.add_argument("--text-file")
    p.add_argument("--image", help="artwork URL")
    p.add_argument("--kind", default="auto", choices=["auto", "audio", "video"])
    p.add_argument("--volume", type=float)
    p.add_argument("--loop", action="store_true")
    p.add_argument("--keep", action="store_true", help="don't delete the upload after playing")
    p.add_argument("--max-age", type=float, default=12, help="prune uploads older than this many hours")
    for c in ("pause", "resume", "toggle", "stop", "status"):
        sub.add_parser(c)
    s = sub.add_parser("seek")
    s.add_argument("seconds", type=float)
    pr = sub.add_parser("prune")
    pr.add_argument("--max-age", type=float, default=0)
    # Let --room/--ha also come after the subcommand.
    for sp in sub.choices.values():
        sp.add_argument("--room", dest="room", default=argparse.SUPPRESS)
        sp.add_argument("--ha", dest="ha", default=argparse.SUPPRESS)
    a = ap.parse_args()

    urls, token = load_ha(a)
    ha = HA(urls, token)
    if a.cmd == "play":
        cmd_play(ha, a)
    elif a.cmd == "pause":
        cmd_simple(ha, a, "media_pause")
    elif a.cmd == "resume":
        cmd_simple(ha, a, "media_play")
    elif a.cmd == "toggle":
        cmd_simple(ha, a, "media_toggle")
    elif a.cmd == "stop":
        cmd_simple(ha, a, "media_stop")
    elif a.cmd == "seek":
        cmd_simple(ha, a, "media_seek", position=a.seconds)
    elif a.cmd == "status":
        cmd_status(ha, a)
    elif a.cmd == "prune":
        print(f"removed {prune(ha, a.max_age)} upload(s)")


if __name__ == "__main__":
    main()
