"""Install / update the launcher on the TVs over network ADB.

    python scripts/deploy.py                      # all rooms in config/devices.json, once
    python scripts/deploy.py living_room bedroom  # some rooms
    python scripts/deploy.py --watch 110          # keep trying for up to 110 minutes; deploys each TV as it comes online
    python scripts/deploy.py --config-only        # just push a new config.json and reload
    python scripts/deploy.py --undo bedroom       # restore the settings saved before the first deploy

What it does per TV:
  1. adb connect (the TV shows "Allow USB debugging?" the first time: pick Always allow)
  2. installs android/app/build/outputs/apk/debug/app-debug.apk
  3. pushes the merged config: common.json <- rooms/<room>.json <- secrets.json
  4. grants overlay permission, enables the remote-buttons accessibility service,
     sets our screensaver as the system screensaver, makes us the home app where Android allows it
  5. saves the previous values of every setting it touches to scripts/backups/ (used by --undo)

Config files (copy the *.example.json files next to them first; the copies are gitignored):
  config/common.json, config/rooms/<room>.json, config/secrets.json, config/devices.json
Set ADB=/path/to/adb if adb isn't on PATH, and SUBNET=10.0.0 to choose the network scanned for
TVs that have no fixed host.
"""
from __future__ import annotations

import argparse
import concurrent.futures as cf
import copy
import json
import os
import socket
import subprocess
import sys
import tempfile
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
PKG = "org.hatvlauncher"
HOME = f"{PKG}/.ui.MainActivity"
DREAM = f"{PKG}/.screensaver.LauncherDream"
A11Y = f"{PKG}/.access.RemoteKeyService"
APK = ROOT / "android/app/build/outputs/apk/debug/app-debug.apk"
BACKUPS = ROOT / "scripts/backups"
ADB = os.environ.get("ADB") or "adb"
TOUCHED = [
    ("secure", "enabled_accessibility_services"),
    ("secure", "accessibility_enabled"),
    ("secure", "screensaver_components"),
    ("secure", "screensaver_enabled"),
    ("secure", "screensaver_activate_on_sleep"),
    ("secure", "screensaver_activate_on_dock"),
]


def log(room: str, msg: str) -> None:
    print(f"[{time.strftime('%H:%M:%S')}] {room}: {msg}", flush=True)


def adb(serial: str | None, *args: str, timeout: int = 120) -> subprocess.CompletedProcess:
    cmd = [ADB] + (["-s", serial] if serial else []) + list(args)
    try:
        return subprocess.run(cmd, capture_output=True, text=True, timeout=timeout)
    except subprocess.TimeoutExpired:
        return subprocess.CompletedProcess(cmd, 1, "", "timed out")


def ha_call(service: str, data: dict) -> bool:
    """Call a Home Assistant service with the token from secrets.json."""
    import urllib.request
    cfg = build_config_common()
    url = cfg["homeAssistant"]["url"].rstrip("/") + "/api/services/" + service.replace(".", "/", 1)
    req = urllib.request.Request(url, json.dumps(data).encode(), method="POST", headers={
        "Authorization": "Bearer " + cfg["homeAssistant"]["token"], "Content-Type": "application/json"})
    try:
        with urllib.request.urlopen(req, timeout=15) as r:
            return r.status < 300
    except Exception as e:  # noqa: BLE001
        print("HA call failed:", e, flush=True)
        return False


def sh(serial: str, command: str) -> str:
    return adb(serial, "shell", command).stdout.strip()


def deep_merge(base: dict, over: dict) -> dict:
    out = copy.deepcopy(base)
    for k, v in over.items():
        if isinstance(v, dict) and isinstance(out.get(k), dict):
            out[k] = deep_merge(out[k], v)
        else:
            out[k] = copy.deepcopy(v)
    return out


def strip_comments(o):
    if isinstance(o, dict):
        return {k: strip_comments(v) for k, v in o.items() if k != "_comment"}
    if isinstance(o, list):
        return [strip_comments(v) for v in o]
    return o


def read_json(rel: str) -> dict:
    p = ROOT / rel
    if not p.exists():
        sys.exit(f"Missing {rel}. Copy {rel.replace('.json', '.example.json')} (or the example in config/) and edit it.")
    return json.loads(p.read_text(encoding="utf8"))


def room_file(room: str) -> str:
    """config/rooms/<room>.json; living_room and living-room are treated as the same room."""
    for name in (room, room.replace("-", "_"), room.replace("_", "-")):
        if (ROOT / f"config/rooms/{name}.json").exists():
            return f"config/rooms/{name}.json"
    return f"config/rooms/{room}.json"


def build_config_common() -> dict:
    cfg = read_json("config/common.json")
    secrets = ROOT / "config/secrets.json"
    if secrets.exists():
        cfg = deep_merge(cfg, json.loads(secrets.read_text(encoding="utf8")))
    return cfg


def build_config(room: str) -> dict:
    cfg = deep_merge(read_json("config/common.json"), read_json(room_file(room)))
    secrets = ROOT / "config/secrets.json"
    if secrets.exists():
        cfg = deep_merge(cfg, json.loads(secrets.read_text(encoding="utf8")))
    return strip_comments(cfg)


def port_open(ip: str, port: int = 5555, timeout: float = 0.6) -> bool:
    with socket.socket() as s:
        s.settimeout(timeout)
        return s.connect_ex((ip, port)) == 0


def local_ip() -> str:
    """This machine's LAN address (no packet is sent; UDP connect only picks a route)."""
    with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
        try:
            s.connect(("10.255.255.255", 1))
            return s.getsockname()[0]
        except OSError:
            return "127.0.0.1"


def find_by_scan(match: str, skip: set[str]) -> str | None:
    """Find an ADB device on the LAN whose model/manufacturer contains `match`."""
    prefix = os.environ.get("SUBNET") or ".".join(local_ip().split(".")[:3])
    ips = [f"{prefix}.{i}" for i in range(1, 255) if f"{prefix}.{i}" not in skip]
    with cf.ThreadPoolExecutor(96) as ex:
        live = [ip for ip, ok in zip(ips, ex.map(port_open, ips)) if ok]
    for ip in live:
        serial = f"{ip}:5555"
        adb(None, "connect", serial, timeout=15)
        ident = sh(serial, "getprop ro.product.manufacturer; getprop ro.product.model").lower()
        if match.lower() in ident:
            return ip
    return None


def connect(room: str, ip: str, wait_auth_s: int) -> str | None:
    serial = f"{ip}:5555"
    if not port_open(ip):
        return None
    adb(None, "connect", serial, timeout=45)
    deadline = time.time() + wait_auth_s
    warned = False
    while True:
        state = adb(serial, "get-state", timeout=10).stdout.strip()
        if state == "device":
            return serial
        if not warned:
            log(room, "waiting for you to accept 'Allow USB debugging?' on the TV (choose Always allow)")
            warned = True
        if time.time() > deadline:
            return None
        time.sleep(5)
        if "offline" in adb(None, "devices").stdout and not port_open(ip):
            return None
        adb(None, "connect", serial, timeout=45)


def snapshot(serial: str) -> dict:
    return {f"{ns}/{key}": sh(serial, f"settings get {ns} {key}") for ns, key in TOUCHED}


def deploy(room: str, serial: str, kind: str, config_only: bool) -> bool:
    model = sh(serial, "getprop ro.product.manufacturer; getprop ro.product.model").replace("\n", " ")
    log(room, f"connected: {model}")

    BACKUPS.mkdir(parents=True, exist_ok=True)
    backup = BACKUPS / f"{room}-original.json"
    if not backup.exists():
        backup.write_text(json.dumps({"serial": serial, "model": model, "settings": snapshot(serial)}, indent=2))
        log(room, f"saved original settings to {backup.relative_to(ROOT)}")

    if not config_only:
        if not APK.exists():
            log(room, f"missing {APK}; build first (android/gradlew assembleDebug)")
            return False
        r = adb(serial, "install", "-r", "-g", str(APK), timeout=600)
        if "Success" not in r.stdout:
            r = adb(serial, "install", "-r", str(APK), timeout=600)
        if "Success" not in r.stdout:
            log(room, f"install failed: {(r.stdout + r.stderr).strip()[-300:]}")
            return False
        log(room, "installed")

    # First launch creates the app's external files dir.
    sh(serial, f"am start -n {HOME}")
    time.sleep(2)
    cfg = build_config(room)
    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf8") as f:
        json.dump(cfg, f, indent=2)
        tmp = f.name
    target_dir = f"/sdcard/Android/data/{PKG}/files"
    sh(serial, f"mkdir -p {target_dir}")
    r = adb(serial, "push", tmp, f"{target_dir}/config.json")
    os.unlink(tmp)
    if r.returncode != 0:
        log(room, f"config push failed: {r.stderr.strip()}")
        return False
    log(room, "config pushed")
    if config_only:
        sh(serial, f"am broadcast -a {PKG}.COMMAND -n {PKG}/.service.CommandReceiver --es command reload")
        return True

    # Overlay permission lets the app start the screensaver / home from the background (HA commands).
    sh(serial, f"appops set {PKG} SYSTEM_ALERT_WINDOW allow")
    # Foreground-app watching (stock-home + app-button redirects) where Fire OS refuses accessibility services.
    sh(serial, f"appops set {PKG} GET_USAGE_STATS allow")
    # Remote buttons + stock-home redirect.
    current = sh(serial, "settings get secure enabled_accessibility_services")
    services = [s for s in current.split(":") if s and s != "null" and s != A11Y]
    sh(serial, "settings put secure enabled_accessibility_services " + ":".join(services + [A11Y]))
    sh(serial, "settings put secure accessibility_enabled 1")
    # System screensaver.
    sh(serial, f"settings put secure screensaver_components {DREAM}")
    sh(serial, "settings put secure screensaver_enabled 1")
    sh(serial, "settings put secure screensaver_activate_on_sleep 0")
    # Home app. Google TV honours this; Fire TV ignores it and relies on the accessibility redirect.
    out = sh(serial, f"cmd package set-home-activity {HOME}")
    log(room, f"set home: {out or 'ok'}")
    sh(serial, "input keyevent KEYCODE_HOME")
    time.sleep(2)

    a11y = sh(serial, "settings get secure enabled_accessibility_services")
    dream = sh(serial, "settings get secure screensaver_components")
    home = sh(serial, "cmd package resolve-activity --brief -a android.intent.action.MAIN -c android.intent.category.HOME | tail -1")
    usage = sh(serial, f"appops get {PKG} GET_USAGE_STATS")
    log(room, f"verify: usage-watch={'yes' if 'allow' in usage else 'NO'} buttons={'yes' if A11Y in a11y else 'no (OS blocks it)'} screensaver={'yes' if dream == DREAM else 'NO ('+dream+')'} home={home}")
    return True


def undo(room: str, serial: str) -> None:
    data = json.loads((BACKUPS / f"{room}-original.json").read_text())
    for k, v in data["settings"].items():
        ns, key = k.split("/")
        sh(serial, f"settings delete {ns} {key}" if v in ("", "null") else f"settings put {ns} {key} '{v}'")
    sh(serial, f"cmd package set-home-activity com.google.android.apps.tv.launcherx/.home.HomeActivity")
    adb(serial, "uninstall", PKG)
    log(room, "restored original settings and removed the launcher")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("rooms", nargs="*")
    ap.add_argument("--watch", type=int, default=0, help="minutes to keep retrying offline TVs")
    ap.add_argument("--config-only", action="store_true")
    ap.add_argument("--undo", action="store_true")
    ap.add_argument("--no-wake", action="store_true", help="never send the IR power toggle")
    ap.add_argument("--auth-wait", type=int, default=300, help="seconds to wait for the on-TV debugging prompt")
    args = ap.parse_args()

    devices = {k: v for k, v in read_json("config/devices.json").items() if not k.startswith("_")}
    rooms = args.rooms or list(devices)
    pending = set(rooms)
    known = {d["host"] for d in devices.values() if d.get("host")}
    deadline = time.time() + args.watch * 60
    woken: set[str] = set()
    while True:
        for room in sorted(pending):
            d = devices[room]
            ip = d.get("host") or find_by_scan(d.get("match", ""), skip=known)
            if ip and not port_open(ip) and d.get("wake") and room not in woken and not args.no_wake:
                # IR power is a toggle: send it once only, then wait for the TV to come up.
                woken.add(room)
                ok = ha_call(d["wake"]["service"], d["wake"]["data"])
                log(room, f"unreachable; sent IR power via Home Assistant ({'ok' if ok else 'failed'}), waiting for it to boot")
                for _ in range(24):
                    if port_open(ip):
                        break
                    time.sleep(5)
            if not ip:
                continue
            serial = connect(room, ip, args.auth_wait)
            if not serial:
                continue
            try:
                if args.undo:
                    undo(room, serial)
                    ok = True
                else:
                    ok = deploy(room, serial, d.get("kind", ""), args.config_only)
            except subprocess.TimeoutExpired as e:
                log(room, f"timed out: {e}")
                ok = False
            if ok:
                pending.discard(room)
        if not pending:
            print("All done.", flush=True)
            return 0
        if time.time() > deadline:
            print("Still offline: " + ", ".join(sorted(pending)), flush=True)
            return 1
        time.sleep(45)


if __name__ == "__main__":
    sys.exit(main())
