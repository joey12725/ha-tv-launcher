"""Beeper Desktop API client.

Endpoints used (confirmed against developers.beeper.com Desktop API reference):

* ``GET  /v1/info``                      - reachability check
* ``GET  /v1/chats?limit=N``             - chats sorted by last activity, newest first
* ``POST /v1/chats/{chatID}/messages``   - body ``{"text": "..."}``

Privacy: ``GET /v1/chats`` returns full Chat objects, which may include a
``preview`` message (with ``text``). There is no documented parameter to omit
it, so :func:`sanitize_chat` builds a brand-new dict from an allow-list of
fields (id, title, network/accountID) and everything else is dropped right away.
Nothing from Beeper responses is logged or returned verbatim.
"""

from __future__ import annotations

import logging
import urllib.parse
from typing import Optional

from .httpclient import Transport, TransportError, UpstreamError, json_body, urllib_transport

log = logging.getLogger("companion.beeper")

_NETWORK_NAMES = {
    "discord": "Discord",
    "whatsapp": "WhatsApp",
    "telegram": "Telegram",
    "signal": "Signal",
    "instagram": "Instagram",
    "instagramgo": "Instagram",
    "facebook": "Messenger",
    "facebookgo": "Messenger",
    "messenger": "Messenger",
    "imessage": "iMessage",
    "imessagego": "iMessage",
    "sms": "SMS",
    "gmessages": "Google Messages",
    "googlemessages": "Google Messages",
    "googlechat": "Google Chat",
    "gchat": "Google Chat",
    "slack": "Slack",
    "slackgo": "Slack",
    "linkedin": "LinkedIn",
    "twitter": "X",
    "x": "X",
    "matrix": "Matrix",
    "beeper": "Beeper",
    "hungryserv": "Beeper",
    "bluesky": "Bluesky",
}


def normalize_network(value: object) -> str:
    return "".join(ch for ch in str(value or "").lower() if ch.isalnum())


def display_network(value: object) -> str:
    raw = str(value or "").strip()
    if not raw:
        return "Unknown"
    return _NETWORK_NAMES.get(normalize_network(raw), raw if not raw.islower() else raw.title())


def sanitize_chat(raw: object) -> Optional[dict]:
    """Return ``{id, name, network}`` only; ``None`` for unusable chats."""
    if not isinstance(raw, dict):
        return None
    chat_id = raw.get("id")
    if not isinstance(chat_id, str) or not chat_id:
        return None
    if raw.get("isArchived") is True or raw.get("isReadOnly") is True:
        return None
    title = raw.get("title")
    name = title.strip() if isinstance(title, str) and title.strip() else "Unnamed chat"
    network = raw.get("network") or raw.get("accountID")
    return {"id": chat_id, "name": name[:120], "network": display_network(network)}


class BeeperClient:
    def __init__(self, base_url: str, token: str, transport: Transport = urllib_transport, timeout: float = 10):
        self.base_url = (base_url or "").rstrip("/")
        self.token = token or ""
        self.transport = transport
        self.timeout = timeout

    def _headers(self, json_content: bool = False) -> dict:
        h = {"Accept": "application/json"}
        if self.token:
            h["Authorization"] = f"Bearer {self.token}"
        if json_content:
            h["Content-Type"] = "application/json"
        return h

    def is_reachable(self, timeout: float = 2.0) -> bool:
        try:
            resp = self.transport("GET", f"{self.base_url}/v1/info", self._headers(), None, timeout)
        except TransportError:
            return False
        return 200 <= resp.status < 300

    def list_recent_chats(self, limit: int = 25) -> list[dict]:
        """Most-recently-active chats, sanitized to {id, name, network}.

        Endpoint: GET /v1/chats (documented: sorted by last activity, newest
        first; limit 1-200, default 25).
        """
        limit = max(1, min(int(limit), 200))
        url = f"{self.base_url}/v1/chats?" + urllib.parse.urlencode({"limit": limit})
        resp = self.transport("GET", url, self._headers(), None, self.timeout)
        if resp.status != 200:
            raise UpstreamError("beeper", resp.status, "list chats")
        payload = resp.json()
        items = payload.get("items") if isinstance(payload, dict) else None
        chats = []
        for raw in items or []:
            clean = sanitize_chat(raw)
            if clean:
                chats.append(clean)
        del payload, items  # drop the raw objects (may include previews) promptly
        return chats

    def send_text(self, chat_id: str, text: str) -> None:
        """Endpoint: POST /v1/chats/{chatID}/messages with {"text": ...}."""
        url = f"{self.base_url}/v1/chats/{urllib.parse.quote(chat_id, safe='')}/messages"
        resp = self.transport("POST", url, self._headers(json_content=True), json_body({"text": text}), self.timeout)
        if not 200 <= resp.status < 300:
            raise UpstreamError("beeper", resp.status, "send message")
