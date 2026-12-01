"""Configuration and persistent state (tokens).

* Config: JSON file at ``$COMPANION_CONFIG`` (default ``companion/config.json``).
* State:  JSON file at ``$COMPANION_STATE`` or config ``statePath`` (default
  ``companion/state.json``). Holds the Spotify refresh/access tokens only.
"""

from __future__ import annotations

import copy
import json
import os
import tempfile
import threading
from pathlib import Path
from typing import Optional

PACKAGE_DIR = Path(__file__).resolve().parent

DEFAULT_TEMPLATE = "Spotify Jam in the {room}: {jam_link}"
DEFAULT_PARTY_TEMPLATE = "Add songs to the {room} queue: {link}"

DEFAULTS: dict = {
    "companionToken": "",
    "server": {"host": "0.0.0.0", "port": 8787},
    "statePath": "",
    "spotify": {
        "clientId": "",
        "redirectUri": "http://127.0.0.1:8888/callback",
        "recentCacheSeconds": 300,
    },
    "beeper": {
        "baseUrl": "http://127.0.0.1:23373",
        "token": "",
        "timeoutSeconds": 10,
        # How many chats to pull (one GET /v1/chats page, max 200) when
        # resolving pinned "match" rules.
        "matchScanLimit": 200,
    },
    "ha": {"url": "", "token": "", "jamLinkEntity": ""},
    "share": {
        "template": DEFAULT_TEMPLATE,
        "partyTemplate": DEFAULT_PARTY_TEMPLATE,
        "defaultRoom": "living room",
        "pinned": [],
    },
}


class ConfigError(Exception):
    pass


def _deep_merge(base: dict, override: dict) -> dict:
    out = copy.deepcopy(base)
    for key, value in (override or {}).items():
        if isinstance(value, dict) and isinstance(out.get(key), dict):
            out[key] = _deep_merge(out[key], value)
        else:
            out[key] = value
    return out


def default_config_path() -> Path:
    env = os.environ.get("COMPANION_CONFIG")
    return Path(env) if env else PACKAGE_DIR / "config.json"


def load_config(path: Optional[os.PathLike] = None) -> dict:
    path = Path(path) if path else default_config_path()
    if not path.exists():
        raise ConfigError(
            f"config file not found: {path} (copy companion/config.example.json "
            "to companion/config.json or set COMPANION_CONFIG)"
        )
    try:
        raw = json.loads(path.read_text(encoding="utf-8"))
    except ValueError as exc:
        raise ConfigError(f"config file {path} is not valid JSON: {exc}") from exc
    if not isinstance(raw, dict):
        raise ConfigError("config root must be a JSON object")
    raw = {k: v for k, v in raw.items() if not k.startswith("_")}  # allow _comment keys
    cfg = _deep_merge(DEFAULTS, raw)
    cfg["_configPath"] = str(path)
    return cfg


def validate_for_serve(cfg: dict) -> list[str]:
    """Return a list of fatal problems for running the HTTP server."""
    problems = []
    token = cfg.get("companionToken")
    if not isinstance(token, str) or not token.strip():
        problems.append("companionToken must be set (a long random string)")
    elif token.startswith("CHANGE-ME"):
        problems.append("companionToken still has the example placeholder value")
    elif len(token) < 16:
        problems.append("companionToken is too short (use at least 16 characters)")
    try:
        port = int(cfg["server"]["port"])
        if not 0 < port < 65536:
            raise ValueError
    except (KeyError, TypeError, ValueError):
        problems.append("server.port must be an integer 1-65535")
    pinned = cfg.get("share", {}).get("pinned", [])
    if not isinstance(pinned, list):
        problems.append("share.pinned must be a list")
    else:
        for i, entry in enumerate(pinned):
            if not isinstance(entry, dict) or not entry.get("name"):
                problems.append(f"share.pinned[{i}] needs at least a name")
            elif not entry.get("chatId") and not isinstance(entry.get("match"), dict):
                problems.append(f"share.pinned[{i}] needs either chatId or match")
    return problems


def resolve_state_path(cfg: dict) -> Path:
    env = os.environ.get("COMPANION_STATE")
    if env:
        return Path(env)
    configured = cfg.get("statePath")
    if configured:
        p = Path(configured)
        if not p.is_absolute() and cfg.get("_configPath"):
            p = Path(cfg["_configPath"]).resolve().parent / p
        return p
    return PACKAGE_DIR / "state.json"


class StateStore:
    """Thread-safe JSON state file with atomic writes."""

    def __init__(self, path: Optional[os.PathLike]):
        self.path = Path(path) if path else None
        self._lock = threading.RLock()
        self._data: dict = {}
        if self.path and self.path.exists():
            try:
                loaded = json.loads(self.path.read_text(encoding="utf-8"))
                if isinstance(loaded, dict):
                    self._data = loaded
            except ValueError:
                self._data = {}

    def get(self, section: str) -> dict:
        with self._lock:
            return copy.deepcopy(self._data.get(section, {}))

    def update(self, section: str, values: dict) -> None:
        with self._lock:
            current = self._data.setdefault(section, {})
            for key, value in values.items():
                if value is None:
                    current.pop(key, None)
                else:
                    current[key] = value
            self._save()

    def _save(self) -> None:
        if not self.path:
            return
        self.path.parent.mkdir(parents=True, exist_ok=True)
        fd, tmp = tempfile.mkstemp(prefix=".state-", suffix=".json", dir=str(self.path.parent))
        try:
            with os.fdopen(fd, "w", encoding="utf-8") as fh:
                json.dump(self._data, fh, indent=2)
            try:
                os.chmod(tmp, 0o600)
            except OSError:
                pass
            os.replace(tmp, self.path)
        except BaseException:
            try:
                os.unlink(tmp)
            except OSError:
                pass
            raise
