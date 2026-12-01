"""Share destinations, Home Assistant jam-link lookup and message templating."""

from __future__ import annotations

import logging
import re
import threading
import time
import urllib.parse
from typing import Callable, Optional

from .beeper import BeeperClient, display_network, normalize_network
from .httpclient import Transport, TransportError, UpstreamError, urllib_transport

log = logging.getLogger("companion.share")

_HTTP_URL_RE = re.compile(r"^https?://[^\s<>\"']+$")
_PLACEHOLDER_RE = re.compile(r"\{(jam_link|now_playing_link|room|link)\}")
_ENTITY_RE = re.compile(r"^[a-z_]+\.[a-z0-9_]+$")


class NoLinkAvailable(Exception):
    pass


class DestinationNotFound(Exception):
    pass


# ---------------------------------------------------------------- Home Assistant

class HomeAssistantClient:
    def __init__(self, url: str, token: str, entity: str, transport: Transport = urllib_transport):
        self.url = (url or "").rstrip("/")
        self.token = token or ""
        self.entity = entity or ""
        self.transport = transport

    @property
    def configured(self) -> bool:
        return bool(self.url and self.token and self.entity)

    def jam_link(self) -> Optional[str]:
        """Value of the configured input_text entity if it is an http(s) URL."""
        if not self.configured or not _ENTITY_RE.match(self.entity):
            return None
        try:
            resp = self.transport(
                "GET",
                f"{self.url}/api/states/{urllib.parse.quote(self.entity)}",
                {"Authorization": f"Bearer {self.token}", "Accept": "application/json"},
                None,
                5,
            )
        except TransportError:
            log.warning("home assistant unreachable; falling back to Spotify link")
            return None
        if resp.status != 200:
            log.warning("home assistant returned HTTP %s; falling back to Spotify link", resp.status)
            return None
        data = resp.json()
        value = data.get("state") if isinstance(data, dict) else None
        if isinstance(value, str) and _HTTP_URL_RE.match(value.strip()):
            return value.strip()
        return None


# ---------------------------------------------------------------- templating

def clean_room(room: object, default: str) -> str:
    text = room if isinstance(room, str) else ""
    text = " ".join(text.split())[:64]  # collapse whitespace/newlines
    return text or default


def render_template(template: str, values: dict) -> str:
    """Replace only the known placeholders; other braces are left untouched."""
    return _PLACEHOLDER_RE.sub(lambda m: values.get(m.group(1), m.group(0)), template)


def build_jam_message(
    template: str,
    room: str,
    ha: Optional[HomeAssistantClient],
    now_playing: Callable[[], Optional[str]],
) -> str:
    """Resolve placeholders that the template actually uses.

    {jam_link}: HA entity URL if set, else the Spotify now-playing link.
    {now_playing_link}: Spotify now-playing link.
    Raises NoLinkAvailable if a used link placeholder cannot be resolved.
    """
    used = set(_PLACEHOLDER_RE.findall(template))
    values = {"room": room}
    np_cache: dict = {}

    def get_now_playing() -> Optional[str]:
        if "v" not in np_cache:
            np_cache["v"] = now_playing()
        return np_cache["v"]

    if "jam_link" in used:
        link = ha.jam_link() if ha else None
        if not link:
            link = get_now_playing()
        if not link:
            raise NoLinkAvailable(
                "No Jam link available: set the Home Assistant jam link entity, "
                "or start playing something on Spotify."
            )
        values["jam_link"] = link
    if "now_playing_link" in used:
        link = get_now_playing()
        if not link:
            raise NoLinkAvailable("Nothing is currently playing on Spotify.")
        values["now_playing_link"] = link
    return render_template(template, values)


# ---------------------------------------------------------------- destinations

def _pinned_display(entry: dict) -> tuple[str, str]:
    name = str(entry.get("name") or "").strip()[:120]
    network = display_network(entry.get("network") or (entry.get("match") or {}).get("network"))
    label = str(entry.get("serverLabel") or "").strip()
    if label:
        network = f"{network} · {label}"
    return name, network


def chat_matches(rule: dict, chat: dict) -> bool:
    """Match rule: {"titleContains": str, "network": str} (both optional, AND-ed)."""
    if not isinstance(rule, dict) or not (rule.get("titleContains") or rule.get("network")):
        return False
    needle = str(rule.get("titleContains") or "").casefold()
    if needle and needle not in chat["name"].casefold():
        return False
    want = normalize_network(rule.get("network"))
    if want and normalize_network(chat["network"]) != normalize_network(display_network(want)):
        return False
    return True


def merge_destinations(pinned_cfg: list, chats: list[dict], limit: int) -> list[dict]:
    """Pinned first (in config order), then recent chats, deduped by id.

    ``chats`` must already be sanitized ({id, name, network}). The recent part
    contains at most ``limit`` chats. Pinned entries whose match rule finds no
    chat (and that have no chatId) are left out.
    """
    out: list[dict] = []
    seen: set[str] = set()
    for entry in pinned_cfg or []:
        if not isinstance(entry, dict):
            continue
        chat_id = entry.get("chatId")
        if not chat_id or str(chat_id).startswith("REPLACE"):
            chat_id = None
            rule = entry.get("match")
            for chat in chats:
                if chat_matches(rule, chat):
                    chat_id = chat["id"]
                    break
        if not chat_id or chat_id in seen:
            continue
        name, network = _pinned_display(entry)
        out.append({"id": str(chat_id), "name": name, "network": network, "pinned": True})
        seen.add(str(chat_id))
    recent = 0
    for chat in chats:
        if recent >= limit:
            break
        if chat["id"] in seen:
            continue
        out.append({"id": chat["id"], "name": chat["name"], "network": chat["network"], "pinned": False})
        seen.add(chat["id"])
        recent += 1
    return out


class DestinationService:
    """Builds destination listings and validates send targets."""

    def __init__(self, beeper: BeeperClient, pinned_cfg: list, match_scan_limit: int = 200,
                 clock: Callable[[], float] = time.time):
        self.beeper = beeper
        self.pinned_cfg = pinned_cfg or []
        self.match_scan_limit = max(1, min(int(match_scan_limit), 200))
        self.clock = clock
        self._lock = threading.Lock()
        self._known_ids: dict[str, float] = {}

    def _needs_match_scan(self) -> bool:
        return any(isinstance(p, dict) and not (p.get("chatId") and not str(p["chatId"]).startswith("REPLACE"))
                   for p in self.pinned_cfg)

    def list(self, limit: int = 25) -> tuple[list[dict], bool]:
        """Return (destinations, beeper_reachable)."""
        fetch = limit + len(self.pinned_cfg)
        if self._needs_match_scan():
            fetch = max(fetch, self.match_scan_limit)
        reachable = True
        try:
            chats = self.beeper.list_recent_chats(min(fetch, 200))
        except (TransportError, UpstreamError) as exc:
            log.warning("beeper chat listing failed: %s", exc)
            chats, reachable = [], False
        dests = merge_destinations(self.pinned_cfg, chats, limit)
        with self._lock:
            now = self.clock()
            for d in dests:
                self._known_ids[d["id"]] = now
        return dests, reachable

    def ensure_sendable(self, destination_id: str) -> None:
        """Only allow sending to ids that appear in a destination listing."""
        with self._lock:
            known = destination_id in self._known_ids
        if known:
            return
        dests, reachable = self.list(200)
        if any(d["id"] == destination_id for d in dests):
            return
        if not reachable:
            raise TransportError("beeper unreachable")
        raise DestinationNotFound(destination_id)
