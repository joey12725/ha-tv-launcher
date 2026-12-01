"""Spotify Web API client (PKCE public client, refresh-token based)."""

from __future__ import annotations

import base64
import hashlib
import logging
import re
import secrets
import threading
import time
import urllib.parse
from typing import Callable, Optional

from .config import StateStore
from .httpclient import Response, Transport, UpstreamError, urllib_transport

log = logging.getLogger("companion.spotify")

AUTHORIZE_URL = "https://accounts.spotify.com/authorize"
TOKEN_URL = "https://accounts.spotify.com/api/token"
API_BASE = "https://api.spotify.com/v1"
SCOPES = "user-read-recently-played user-read-currently-playing user-read-playback-state"

_ID_RE = re.compile(r"^[A-Za-z0-9]{1,64}$")
_OPEN_SPOTIFY_RE = re.compile(r"^https://open\.spotify\.com/\S+$")


class SpotifyNotLinked(Exception):
    pass


# ---------------------------------------------------------------- pure helpers

def playlist_ids_from_recently_played(data: object) -> list[str]:
    """Distinct playlist IDs from a recently-played payload, most recent first."""
    if not isinstance(data, dict):
        return []
    items = [i for i in data.get("items") or [] if isinstance(i, dict)]
    # The API already returns newest first; sort defensively by played_at
    # (ISO-8601 UTC strings sort lexicographically). Stable for ties/missing.
    items.sort(key=lambda i: str(i.get("played_at") or ""), reverse=True)
    seen: set[str] = set()
    out: list[str] = []
    for item in items:
        ctx = item.get("context")
        if not isinstance(ctx, dict) or ctx.get("type") != "playlist":
            continue
        uri = str(ctx.get("uri") or "")
        # spotify:playlist:<id>  (legacy: spotify:user:<u>:playlist:<id>)
        pid = uri.rsplit(":", 1)[-1] if ":playlist:" in uri else ""
        if not _ID_RE.match(pid) or pid in seen:
            continue
        seen.add(pid)
        out.append(pid)
    return out


def shape_playlist(pid: str, data: dict) -> dict:
    images = data.get("images") or []
    image = None
    if images and isinstance(images[0], dict):
        image = images[0].get("url")
    owner = data.get("owner") if isinstance(data.get("owner"), dict) else {}
    return {
        "uri": f"spotify:playlist:{pid}",
        "name": str(data.get("name") or ""),
        "image": image,
        "owner": owner.get("display_name"),
    }


def now_playing_link_from(data: object) -> Optional[str]:
    """open.spotify.com link for the playing context (playlist/album...), else the track."""
    if not isinstance(data, dict):
        return None
    candidates = []
    ctx = data.get("context")
    if isinstance(ctx, dict):
        candidates.append((ctx.get("external_urls") or {}).get("spotify"))
    item = data.get("item")
    if isinstance(item, dict):
        candidates.append((item.get("external_urls") or {}).get("spotify"))
    for url in candidates:
        if isinstance(url, str) and _OPEN_SPOTIFY_RE.match(url):
            return url
    return None


def make_pkce_pair() -> tuple[str, str]:
    verifier = secrets.token_urlsafe(64)[:128]
    digest = hashlib.sha256(verifier.encode("ascii")).digest()
    challenge = base64.urlsafe_b64encode(digest).rstrip(b"=").decode("ascii")
    return verifier, challenge


def build_authorize_url(client_id: str, redirect_uri: str, challenge: str, state: str) -> str:
    query = urllib.parse.urlencode(
        {
            "client_id": client_id,
            "response_type": "code",
            "redirect_uri": redirect_uri,
            "code_challenge_method": "S256",
            "code_challenge": challenge,
            "scope": SCOPES,
            "state": state,
        }
    )
    return f"{AUTHORIZE_URL}?{query}"


def exchange_code(
    client_id: str,
    code: str,
    redirect_uri: str,
    verifier: str,
    transport: Transport = urllib_transport,
) -> dict:
    body = urllib.parse.urlencode(
        {
            "grant_type": "authorization_code",
            "code": code,
            "redirect_uri": redirect_uri,
            "client_id": client_id,
            "code_verifier": verifier,
        }
    ).encode()
    resp = transport("POST", TOKEN_URL, {"Content-Type": "application/x-www-form-urlencoded"}, body, 15)
    data = resp.json()
    if resp.status != 200 or not isinstance(data, dict) or not data.get("refresh_token"):
        err = data.get("error") if isinstance(data, dict) else None
        raise UpstreamError("spotify", resp.status, f"token exchange failed ({err or 'unknown'})")
    return data


# ---------------------------------------------------------------- client

class SpotifyClient:
    def __init__(
        self,
        client_id: str,
        state: StateStore,
        transport: Transport = urllib_transport,
        cache_seconds: float = 300,
        clock: Callable[[], float] = time.time,
    ):
        self.client_id = client_id or ""
        self.state = state
        self.transport = transport
        self.cache_seconds = cache_seconds
        self.clock = clock
        self._token_lock = threading.Lock()
        self._cache_lock = threading.Lock()
        self._cache: dict[int, tuple[float, list]] = {}

    # -- tokens
    def is_linked(self) -> bool:
        return bool(self.state.get("spotify").get("refreshToken"))

    def _access_token(self, force_refresh: bool = False) -> str:
        with self._token_lock:
            s = self.state.get("spotify")
            if not force_refresh and s.get("accessToken") and float(s.get("expiresAt", 0)) > self.clock() + 60:
                return s["accessToken"]
            refresh = s.get("refreshToken")
            if not refresh:
                raise SpotifyNotLinked("Spotify is not linked; run: python -m companion spotify-link")
            if not self.client_id:
                raise SpotifyNotLinked("spotify.clientId is not configured")
            body = urllib.parse.urlencode(
                {"grant_type": "refresh_token", "refresh_token": refresh, "client_id": self.client_id}
            ).encode()
            resp = self.transport(
                "POST", TOKEN_URL, {"Content-Type": "application/x-www-form-urlencoded"}, body, 15
            )
            data = resp.json()
            if resp.status == 400 and isinstance(data, dict) and data.get("error") == "invalid_grant":
                raise SpotifyNotLinked("Spotify refresh token was rejected; re-run spotify-link")
            if resp.status != 200 or not isinstance(data, dict) or not data.get("access_token"):
                raise UpstreamError("spotify", resp.status, "token refresh failed")
            update = {
                "accessToken": data["access_token"],
                "expiresAt": self.clock() + int(data.get("expires_in") or 3600),
            }
            if data.get("refresh_token"):  # rotated refresh token: persist it
                update["refreshToken"] = data["refresh_token"]
            self.state.update("spotify", update)
            log.info("spotify access token refreshed")
            return update["accessToken"]

    def _get(self, path: str, params: Optional[dict] = None) -> Response:
        url = API_BASE + path
        if params:
            url += "?" + urllib.parse.urlencode(params)
        resp = None
        for attempt in range(2):
            token = self._access_token(force_refresh=attempt == 1)
            resp = self.transport("GET", url, {"Authorization": f"Bearer {token}"}, None, 15)
            if resp.status != 401:
                break
        return resp

    # -- features
    def recent_playlists(self, limit: int = 6) -> list[dict]:
        now = self.clock()
        with self._cache_lock:
            hit = self._cache.get(limit)
            if hit and now - hit[0] < self.cache_seconds:
                return list(hit[1])

        resp = self._get("/me/player/recently-played", {"limit": 50})
        if resp.status != 200:
            raise UpstreamError("spotify", resp.status, "recently-played")
        ids = playlist_ids_from_recently_played(resp.json())

        playlists: list[dict] = []
        for pid in ids:
            if len(playlists) >= limit:
                break
            p = self._get(f"/playlists/{pid}", {"fields": "name,images,owner(display_name)"})
            if p.status in (403, 404):
                # e.g. Spotify-generated/editorial playlists are not readable by
                # development-mode apps. Skip and try the next one.
                log.info("skipping playlist the API will not return (HTTP %s)", p.status)
                continue
            data = p.json()
            if p.status != 200 or not isinstance(data, dict):
                raise UpstreamError("spotify", p.status, "playlist lookup")
            playlists.append(shape_playlist(pid, data))

        with self._cache_lock:
            self._cache[limit] = (self.clock(), list(playlists))
        return playlists

    def now_playing_link(self) -> Optional[str]:
        resp = self._get("/me/player/currently-playing")
        if resp.status == 204:
            return None
        if resp.status != 200:
            raise UpstreamError("spotify", resp.status, "currently-playing")
        return now_playing_link_from(resp.json())
