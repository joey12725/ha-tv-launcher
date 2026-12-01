#!/usr/bin/env python3
"""Install the freshly built APK on a TV *through Home Assistant's ADB connection*.

For when this machine can't reach the TV's ADB port itself (different Wi-Fi, client isolation,
away from home) but Home Assistant's Android TV integration can.

    python3 scripts/deploy_via_ha.py bedroom                  # once
    python3 scripts/deploy_via_ha.py bedroom --wait 120       # wait up to 120 min for the TV to wake
    python3 scripts/deploy_via_ha.py bedroom --config         # install, then push the merged config.json + reload
    python3 scripts/deploy_via_ha.py bedroom --config-only    # just the config

Steps: upload the APK to HA's media folder (as a temporary tvl-*.apk) -> androidtv.upload to the TV
-> adb_command "pm install -r" -> read back the installed version -> delete both temporary copies.
--config pushes common.json <- rooms/<room>.json <- secrets.json (same merge as deploy.py) as base64
through adb_command, so secrets never land in HA's media folder. Permissions are untouched (use
deploy.py for a first install).
"""
from __future__ import annotations

import argparse
import base64
import hashlib
import json
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import tv_media  # noqa: E402

ROOT = Path(__file__).resolve().parents[1]
APK = ROOT / "android/app/build/outputs/apk/debug/app-debug.apk"
PKG = "org.hatvlauncher"
DEVICE_TMP = "/data/local/tmp/ha-tv-launcher.apk"


def entity_for(room: str) -> str:
    import deploy  # noqa: E402
    devices = deploy.read_json("config/devices.json")
    d = devices.get(room) or devices.get(room.replace("_", "-")) or {}
    if d.get("haEntity"):
        return d["haEntity"]
    if not d.get("host"):
        sys.exit(f"No host or haEntity for {room} in config/devices.json")
    return "media_player.fire_tv_" + d["host"].replace(".", "_")


def push_config(ha: tv_media.HA, entity: str, room: str) -> None:
    import deploy  # noqa: E402  (same merge as a LAN deploy)
    data = json.dumps(deploy.build_config(room), indent=2).encode()
    target = f"/sdcard/Android/data/{PKG}/files/config.json"
    tmp = target + ".b64"
    b64 = base64.b64encode(data).decode()
    adb(ha, entity, f"mkdir -p /sdcard/Android/data/{PKG}/files && : > {tmp}")
    for i in range(0, len(b64), 3000):
        adb(ha, entity, f"echo -n '{b64[i:i + 3000]}' >> {tmp}")
    got = adb(ha, entity, f"base64 -d {tmp} > {target}.new && md5sum {target}.new; rm -f {tmp}").split()
    want = hashlib.md5(data).hexdigest()
    if not got or got[0] != want:
        adb(ha, entity, f"rm -f {target}.new")
        sys.exit(f"config checksum mismatch on TV ({got[:1]} vs {want}); old config left in place")
    adb(ha, entity, f"mv {target}.new {target} && am broadcast -a {PKG}.COMMAND "
                    f"-n {PKG}/.service.CommandReceiver --es command reload")
    print(f"config pushed ({len(data)} bytes) and reloaded")


def state(ha: tv_media.HA, entity: str) -> dict:
    return ha.rest("GET", f"/api/states/{entity}")


def adb(ha: tv_media.HA, entity: str, command: str) -> str:
    ha.rest("POST", "/api/services/androidtv/adb_command",
            json.dumps({"entity_id": entity, "command": command}).encode(), timeout=180)
    return str(state(ha, entity).get("attributes", {}).get("adb_response") or "")


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("room")
    ap.add_argument("--entity", help="HA androidtv media_player (default from devices.json host)")
    ap.add_argument("--wait", type=float, default=0, help="minutes to wait for the TV to become available")
    ap.add_argument("--config", action="store_true", help="also push the merged config.json and reload")
    ap.add_argument("--config-only", action="store_true", help="push config.json, skip the APK")
    ap.add_argument("--ha")
    a = ap.parse_args()
    if not a.config_only and not APK.exists():
        sys.exit(f"Build first: {APK}")
    urls, token = tv_media.load_ha(a)
    ha = tv_media.HA(urls, token)
    entity = a.entity or entity_for(a.room)

    deadline = time.time() + a.wait * 60
    while state(ha, entity).get("state") in ("unavailable", "unknown", None):
        if time.time() > deadline:
            sys.exit(f"{entity} is unavailable (TV asleep or ADB disconnected)")
        time.sleep(30)
    print(f"{entity}: {state(ha, entity).get('state')}")
    if a.config_only:
        return push_config(ha, entity, a.room)

    before = adb(ha, entity, f"dumpsys package {PKG} | grep -m1 lastUpdateTime")
    print("before:", before.strip() or "?")

    # HA caps uploads at 10 MB, so ship the APK in parts and stitch them back together on the TV.
    import mimetypes
    mimetypes.add_type("video/mp4", ".apk")  # HA's uploader only takes audio/video/image types; bytes untouched
    data = APK.read_bytes()
    chunk = 9 * 1024 * 1024
    stamp = int(time.time())
    ids, parts = [], []
    out = ""
    try:
        for i in range(0, len(data), chunk):
            tmp = APK.parent / f"{tv_media.PREFIX}{stamp}-launcher{i // chunk:02d}.apk"
            tmp.write_bytes(data[i:i + chunk])
            try:
                ids.append(ha.upload(tmp))
            finally:
                tmp.unlink(missing_ok=True)
        print(f"uploaded {len(ids)} part(s); pushing to TV…")
        for n, mid in enumerate(ids):
            dev = f"{DEVICE_TMP}.{n:02d}"
            parts.append(dev)
            ha.rest("POST", "/api/services/androidtv/upload", json.dumps(
                {"entity_id": entity, "device_path": dev,
                 "local_path": "/media/" + mid.split("media_source/local/", 1)[1]}).encode(), timeout=600)
        adb(ha, entity, f"cat {' '.join(parts)} > {DEVICE_TMP} && ls -l {DEVICE_TMP}")
        size = adb(ha, entity, f"wc -c < {DEVICE_TMP}").strip()
        if size != str(len(data)):
            sys.exit(f"size mismatch on TV: {size} vs {len(data)}")
        # Run pm install in the foreground: on the bedroom Fire TV (Android 7.1) a backgrounded job is killed when
        # HA's ADB shell closes. If the call outlasts HA's timeout, the log poll below and lastUpdateTime still tell.
        log = DEVICE_TMP + ".log"
        adb(ha, entity, f"rm -f {log}; pm install -r {DEVICE_TMP} > {log} 2>&1")
        for _ in range(40):
            time.sleep(5)
            out = adb(ha, entity, f"cat {log} 2>/dev/null; echo __end")
            if "Success" in out or "Failure" in out or "Error" in out:
                break
        out = out.replace("__end", "").strip()
        print("install:", out)
        parts.append(log)
    finally:
        if parts:
            adb(ha, entity, f"rm -f {DEVICE_TMP} {' '.join(parts)}")
        ws = tv_media.WS(ha)
        for mid in ids:
            ws.call({"type": "media_source/local_source/remove", "media_content_id": mid})
        ws.close()
    after = adb(ha, entity, f"dumpsys package {PKG} | grep -m1 lastUpdateTime")
    print("after:", after.strip())
    # MY_PACKAGE_REPLACED restarts the Home Assistant link; whatever is on screen is left alone.
    # adb_response can be stale or empty, so a changed lastUpdateTime also counts as installed.
    if "Success" not in out and after.strip() == before.strip():
        sys.exit(1)
    if a.config:
        push_config(ha, entity, a.room)


if __name__ == "__main__":
    main()
