"""HTTP server (stdlib ThreadingHTTPServer)."""

from __future__ import annotations

import hmac
import json
import logging
import threading
import time
import urllib.parse
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Optional

from .beeper import BeeperClient
from .config import StateStore
from .httpclient import Transport, TransportError, UpstreamError, urllib_transport
from .share import (
    DestinationNotFound,
    DestinationService,
    HomeAssistantClient,
    NoLinkAvailable,
    build_jam_message,
    clean_room,
    render_template,
)
from .spotify import SpotifyClient, SpotifyNotLinked

log = logging.getLogger("companion.server")

MAX_BODY = 16 * 1024


class App:
    """Wires the clients together; independent of the HTTP layer for testing."""

    def __init__(self, cfg: dict, state: StateStore, transport: Transport = urllib_transport,
                 clock=time.time):
        self.cfg = cfg
        self.token = str(cfg.get("companionToken") or "")
        sp = cfg["spotify"]
        bp = cfg["beeper"]
        ha = cfg["ha"]
        self.share_cfg = cfg["share"]
        self.spotify = SpotifyClient(sp.get("clientId", ""), state, transport,
                                     float(sp.get("recentCacheSeconds", 300)), clock)
        self.beeper = BeeperClient(bp.get("baseUrl", ""), bp.get("token", ""), transport,
                                   float(bp.get("timeoutSeconds", 10)))
        self.ha = HomeAssistantClient(ha.get("url", ""), ha.get("token", ""), ha.get("jamLinkEntity", ""), transport)
        self.destinations = DestinationService(self.beeper, self.share_cfg.get("pinned", []),
                                               int(bp.get("matchScanLimit", 200)), clock)
        self.clock = clock
        self._health_lock = threading.Lock()
        self._beeper_health: tuple[float, bool] = (0.0, False)

    # -- auth
    def authorized(self, header: Optional[str]) -> bool:
        if not self.token or not header:
            return False
        scheme, _, value = header.partition(" ")
        if scheme.lower() != "bearer":
            return False
        return hmac.compare_digest(value.strip().encode("utf-8"), self.token.encode("utf-8"))

    # -- endpoints: each returns (status, payload)
    def health(self):
        with self._health_lock:
            checked_at, ok = self._beeper_health
            if self.clock() - checked_at > 10:
                ok = self.beeper.is_reachable()
                self._beeper_health = (self.clock(), ok)
        return 200, {
            "ok": True,
            "spotify": "linked" if self.spotify.is_linked() else "unlinked",
            "beeper": "reachable" if ok else "unreachable",
        }

    def recent_playlists(self, query: dict):
        limit = _int_param(query, "limit", 6, 1, 20)
        return 200, {"playlists": self.spotify.recent_playlists(limit)}

    def share_destinations(self, query: dict):
        limit = _int_param(query, "limit", 25, 1, 100)
        dests, reachable = self.destinations.list(limit)
        payload = {"destinations": dests}
        if not reachable:
            payload["warning"] = "beeper_unreachable"
        return 200, payload

    def share_jam(self, body: object):
        if not isinstance(body, dict):
            return 400, {"error": "bad_request", "message": "JSON object body required"}
        dest = body.get("destinationId")
        if not isinstance(dest, str) or not dest.strip() or len(dest) > 512:
            return 400, {"error": "bad_request", "message": "destinationId is required"}
        dest = dest.strip()
        room = clean_room(body.get("room"), str(self.share_cfg.get("defaultRoom") or "living room"))
        try:
            self.destinations.ensure_sendable(dest)
        except DestinationNotFound:
            return 404, {"error": "unknown_destination", "message": "destinationId is not a listed destination"}
        kind = body.get("kind") or "spotify"
        if kind == "music_assistant":
            # The TV fetched the Music Assistant Party join link itself; only public https links are sent.
            link = body.get("link")
            if not isinstance(link, str) or not link.startswith("https://") or len(link) > 512 or any(c.isspace() for c in link):
                return 400, {"error": "bad_request", "message": "link must be an https URL"}
            template = str(self.share_cfg.get("partyTemplate") or "")
            text = render_template(template, {"room": room, "link": link})
            self.beeper.send_text(dest, text)
            log.info("sent to %s", dest)
            return 200, {"ok": True}
        if kind != "spotify":
            return 400, {"error": "bad_request", "message": "kind must be spotify or music_assistant"}
        template = str(self.share_cfg.get("template") or "")
        if not template.strip():
            return 500, {"error": "config", "message": "share.template is empty"}
        try:
            text = build_jam_message(template, room, self.ha if self.ha.configured else None,
                                     self.spotify.now_playing_link)
        except NoLinkAvailable as exc:
            return 409, {"error": "no_link", "message": str(exc)}
        self.beeper.send_text(dest, text)
        log.info("sent to %s", dest)
        return 200, {"ok": True}


def _int_param(query: dict, name: str, default: int, lo: int, hi: int) -> int:
    values = query.get(name)
    if not values:
        return default
    try:
        return max(lo, min(hi, int(values[0])))
    except ValueError:
        return default


def make_handler(app: App):
    class Handler(BaseHTTPRequestHandler):
        server_version = "tv-companion/0.1"
        sys_version = ""
        protocol_version = "HTTP/1.1"

        def log_message(self, fmt, *args):  # path only (no query strings, never bodies)
            log.info("%s %s -> %s", self.command, urllib.parse.urlsplit(self.path).path,
                     args[1] if len(args) > 1 else "-")

        def log_request(self, code="-", size="-"):
            self.log_message("%s", self.requestline, str(code), str(size))

        def _send(self, status: int, payload: dict):
            data = json.dumps(payload).encode("utf-8")
            self.send_response(status)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            if status == 401:
                self.send_header("WWW-Authenticate", 'Bearer realm="companion"')
            if not getattr(self, "_body_read", True) and self._content_length() > 0:
                # Unconsumed request body: don't reuse the connection.
                self.send_header("Connection", "close")
                self.close_connection = True
            self.end_headers()
            self.wfile.write(data)

        def _content_length(self) -> int:
            try:
                return int(self.headers.get("Content-Length") or 0)
            except ValueError:
                return 1

        def _dispatch(self, method: str):
            self._body_read = False
            parts = urllib.parse.urlsplit(self.path)
            path = parts.path.rstrip("/") or "/"
            query = urllib.parse.parse_qs(parts.query)
            routes = {
                ("GET", "/health"): lambda: app.health(),
                ("GET", "/spotify/recent-playlists"): lambda: app.recent_playlists(query),
                ("GET", "/share/destinations"): lambda: app.share_destinations(query),
                ("POST", "/share/jam"): lambda: app.share_jam(self._read_json()),
            }
            route = routes.get((method, path))
            if route is None:
                known_paths = {p for (_, p) in routes}
                if path in known_paths:
                    return self._send(405, {"error": "method_not_allowed"})
                return self._send(404, {"error": "not_found"})
            if path != "/health" and not app.authorized(self.headers.get("Authorization")):
                return self._send(401, {"error": "unauthorized"})
            try:
                status, payload = route()
            except _BadBody as exc:
                status, payload = exc.status, {"error": "bad_request", "message": str(exc)}
            except SpotifyNotLinked as exc:
                status, payload = 409, {"error": "spotify_not_linked", "message": str(exc)}
            except TransportError as exc:
                log.warning("upstream unreachable: %s", exc)
                status, payload = 502, {"error": "upstream_unreachable"}
            except UpstreamError as exc:
                log.warning("%s", exc)
                status, payload = 502, {"error": "upstream_error", "service": exc.service,
                                        "status": exc.status}
            except Exception:  # noqa: BLE001
                log.exception("unhandled error on %s %s", method, path)
                status, payload = 500, {"error": "internal"}
            self._send(status, payload)

        def _read_json(self):
            try:
                length = int(self.headers.get("Content-Length") or 0)
            except ValueError:
                raise _BadBody("invalid Content-Length")
            if length <= 0:
                raise _BadBody("JSON body required")
            if length > MAX_BODY:
                raise _BadBody("body too large", 413)
            raw = self.rfile.read(length)
            self._body_read = True
            try:
                return json.loads(raw.decode("utf-8"))
            except (ValueError, UnicodeDecodeError):
                raise _BadBody("invalid JSON")

        def do_GET(self):
            self._dispatch("GET")

        def do_POST(self):
            self._dispatch("POST")

        def do_PUT(self):
            self._dispatch("PUT")

        def do_DELETE(self):
            self._dispatch("DELETE")

    return Handler


class _BadBody(Exception):
    def __init__(self, message: str, status: int = 400):
        super().__init__(message)
        self.status = status


def make_server(app: App, host: str, port: int) -> ThreadingHTTPServer:
    httpd = ThreadingHTTPServer((host, port), make_handler(app))
    httpd.daemon_threads = True
    return httpd
