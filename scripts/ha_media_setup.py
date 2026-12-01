#!/usr/bin/env python3
"""Creates (or updates) the Home Assistant scripts for one-off TV media. Idempotent.

    python3 scripts/ha_media_setup.py            # create/update
    python3 scripts/ha_media_setup.py --dry-run  # print the configs

script.tv_launcher_play_media      Play a file / URL / media-source item full-screen on a TV.
script.tv_launcher_media_control   pause | play | toggle | stop | seek on that TV.

Both just fire the tv_launcher_command event the launcher already listens to, so automations can
also fire it directly:  event: tv_launcher_command / event_data: {room: living_room, command: play_media, url: ...}
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import tv_media  # noqa: E402

def room_options() -> list[dict]:
    """One option per config/rooms/<room>.json (room + displayName), plus "Every TV"."""
    rooms_dir = Path(__file__).resolve().parents[1] / "config/rooms"
    out = []
    for f in sorted(rooms_dir.glob("*.json")):
        if f.name.endswith(".example.json"):
            continue
        r = json.loads(f.read_text(encoding="utf8"))
        rid = r.get("room") or f.stem.replace("-", "_")
        out.append({"label": r.get("displayName") or rid.replace("_", " ").title(), "value": rid})
    return (out or [{"label": "Living room", "value": "living_room"}]) + [{"label": "Every TV", "value": "all"}]


ROOM_OPTIONS = room_options()
DEFAULT_ROOM = ROOM_OPTIONS[0]["value"]

PLAY = {
    "alias": "TV: Play media",
    "icon": "mdi:play-box-multiple",
    "mode": "queued",
    "description": (
        "Plays an audio or video file full-screen on a TV running HA TV Launcher, with a visualizer and optional "
        "scrolling text for audio. Pick a file under Media, or give a URL, a /local/... path or a "
        "media-source:// id. The remote's OK/Play-Pause pauses it, Back stops it; see "
        "script.tv_launcher_media_control. Streams only; nothing is stored on the TV."
    ),
    "fields": {
        "room": {"name": "TV", "required": True, "default": DEFAULT_ROOM,
                 "selector": {"select": {"options": ROOM_OPTIONS}}},
        "media": {"name": "Media", "description": "A file from Home Assistant's media folder.",
                  "selector": {"media": {}}},
        "url": {"name": "URL", "description": "Or: http(s) URL, /local/... path, or media-source:// id.",
                "selector": {"text": {}}},
        "kind": {"name": "Kind", "default": "auto",
                 "selector": {"select": {"options": ["auto", "audio", "video"]}}},
        "title": {"name": "Title", "selector": {"text": {}}},
        "subtitle": {"name": "Subtitle", "selector": {"text": {}}},
        "text": {"name": "On-screen text", "description": "Shown next to the visualizer; scrolls with playback.",
                 "selector": {"text": {"multiline": True}}},
        "image": {"name": "Artwork URL", "selector": {"text": {}}},
        "volume": {"name": "Player volume", "selector": {"number": {"min": 0, "max": 1, "step": 0.05}}},
        "cleanup": {"name": "Delete after playing",
                    "description": "Remove the media-folder file once it has played or been stopped.",
                    "default": False, "selector": {"boolean": {}}},
        "loop": {"name": "Loop", "default": False, "selector": {"boolean": {}}},
    },
    "sequence": [
        {"variables": {"src": "{{ ((media.media_content_id if media is defined and media is mapping else '') "
                              "or (url | default(''))) | trim }}"}},
        {"condition": "template", "value_template": "{{ src != '' }}"},
        {"event": "tv_launcher_command", "event_data": {
            "room": "{{ room | default('%s') }}" % DEFAULT_ROOM,
            "command": "play_media",
            "url": "{{ src }}",
            "kind": "{{ kind | default('auto') }}",
            "title": "{{ title | default('') }}",
            "subtitle": "{{ subtitle | default('') }}",
            "text": "{{ text | default('') }}",
            "image": "{{ image | default('') }}",
            "volume": "{{ volume | default('') }}",
            "cleanup": "{{ cleanup | default(false) }}",
            "loop": "{{ loop | default(false) }}",
        }},
    ],
}

CONTROL = {
    "alias": "TV: Media control",
    "icon": "mdi:play-pause",
    "mode": "queued",
    "description": "Pause, resume, toggle, stop or seek whatever script.tv_launcher_play_media is playing on a TV.",
    "fields": {
        "room": {"name": "TV", "required": True, "default": DEFAULT_ROOM,
                 "selector": {"select": {"options": ROOM_OPTIONS}}},
        "action": {"name": "Action", "required": True, "default": "toggle",
                   "selector": {"select": {"options": ["pause", "play", "toggle", "stop", "seek"]}}},
        "position": {"name": "Seek to (seconds)", "selector": {"number": {"min": 0, "max": 36000, "mode": "box"}}},
    },
    "sequence": [
        {"event": "tv_launcher_command", "event_data": {
            "room": "{{ room | default('%s') }}" % DEFAULT_ROOM,
            "command": "media_{{ action | default('toggle') }}",
            "position": "{{ position | default(0) }}",
        }},
    ],
}

SCRIPTS = {"tv_launcher_play_media": PLAY, "tv_launcher_media_control": CONTROL}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("--dry-run", action="store_true")
    ap.add_argument("--ha")
    a = ap.parse_args()
    if a.dry_run:
        print(json.dumps(SCRIPTS, indent=2))
        return
    urls, token = tv_media.load_ha(a)
    ha = tv_media.HA(urls, token)
    for sid, cfg in SCRIPTS.items():
        res = ha.rest("POST", f"/api/config/script/config/{sid}", json.dumps(cfg).encode())
        print(f"script.{sid}:", res)


if __name__ == "__main__":
    main()
