"""CLI: ``python -m companion serve`` / ``python -m companion spotify-link``."""

from __future__ import annotations

import argparse
import html
import logging
import secrets
import sys
import threading
import time
import urllib.parse
import webbrowser
from http.server import BaseHTTPRequestHandler, HTTPServer

from .config import ConfigError, StateStore, load_config, resolve_state_path, validate_for_serve
from .spotify import build_authorize_url, exchange_code, make_pkce_pair

log = logging.getLogger("companion")


def cmd_serve(cfg: dict) -> int:
    from .server import App, make_server

    problems = validate_for_serve(cfg)
    if problems:
        for p in problems:
            print(f"config error: {p}", file=sys.stderr)
        return 2
    state = StateStore(resolve_state_path(cfg))
    app = App(cfg, state)
    host, port = str(cfg["server"]["host"]), int(cfg["server"]["port"])
    httpd = make_server(app, host, port)
    log.info("companion listening on http://%s:%s", host, port)
    try:
        httpd.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        httpd.server_close()
    return 0


def cmd_spotify_link(cfg: dict, open_browser: bool = True, timeout: float = 300) -> int:
    client_id = cfg["spotify"].get("clientId")
    redirect_uri = cfg["spotify"].get("redirectUri") or "http://127.0.0.1:8888/callback"
    if not client_id:
        print("config error: spotify.clientId is not set", file=sys.stderr)
        return 2
    parsed = urllib.parse.urlsplit(redirect_uri)
    if parsed.scheme != "http" or parsed.hostname not in ("127.0.0.1", "::1", "[::1]") or not parsed.port:
        print("config error: spotify.redirectUri must be a loopback URL like http://127.0.0.1:8888/callback",
              file=sys.stderr)
        return 2

    verifier, challenge = make_pkce_pair()
    state_param = secrets.token_urlsafe(24)
    auth_url = build_authorize_url(client_id, redirect_uri, challenge, state_param)
    result: dict = {}
    done = threading.Event()

    class CallbackHandler(BaseHTTPRequestHandler):
        def log_message(self, fmt, *args):  # keep the auth code out of logs
            pass

        def do_GET(self):
            parts = urllib.parse.urlsplit(self.path)
            if parts.path != (parsed.path or "/"):
                self.send_response(404)
                self.end_headers()
                return
            q = urllib.parse.parse_qs(parts.query)
            if q.get("state", [""])[0] != state_param:
                result["error"] = "state mismatch"
            elif "error" in q:
                result["error"] = q["error"][0]
            elif "code" in q:
                result["code"] = q["code"][0]
            else:
                result["error"] = "no code in callback"
            msg = "Spotify linked. You can close this tab." if "code" in result else \
                f"Spotify linking failed: {result.get('error')}"
            body = f"<!doctype html><title>Companion</title><p>{html.escape(msg)}</p>".encode()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.end_headers()
            self.wfile.write(body)
            done.set()

    bind_host = parsed.hostname.strip("[]")
    httpd = HTTPServer((bind_host, parsed.port), CallbackHandler)
    thread = threading.Thread(target=httpd.serve_forever, daemon=True)
    thread.start()
    print("Register this Redirect URI in your Spotify app settings:", redirect_uri)
    print("Open this URL to authorize (opening your browser now):\n")
    print(auth_url, "\n")
    if open_browser:
        try:
            webbrowser.open(auth_url)
        except Exception:  # noqa: BLE001
            pass
    try:
        if not done.wait(timeout):
            print("Timed out waiting for the Spotify callback.", file=sys.stderr)
            return 1
    finally:
        httpd.shutdown()
        httpd.server_close()
    if "code" not in result:
        print(f"Spotify linking failed: {result.get('error')}", file=sys.stderr)
        return 1
    tokens = exchange_code(client_id, result["code"], redirect_uri, verifier)
    state = StateStore(resolve_state_path(cfg))
    state.update("spotify", {
        "refreshToken": tokens["refresh_token"],
        "accessToken": tokens.get("access_token"),
        "expiresAt": time.time() + int(tokens.get("expires_in") or 3600),
    })
    print(f"Spotify linked. Tokens saved to {state.path}")
    return 0


def main(argv=None) -> int:
    parser = argparse.ArgumentParser(prog="python -m companion")
    parser.add_argument("--config", help="config file (default: $COMPANION_CONFIG or companion/config.json)")
    parser.add_argument("--log-level", default="INFO")
    sub = parser.add_subparsers(dest="command", required=True)
    sub.add_parser("serve", help="run the HTTP service")
    link = sub.add_parser("spotify-link", help="link a Spotify account (Authorization Code + PKCE)")
    link.add_argument("--no-browser", action="store_true", help="only print the authorization URL")
    args = parser.parse_args(argv)

    logging.basicConfig(level=getattr(logging, str(args.log_level).upper(), logging.INFO),
                        format="%(asctime)s %(levelname)s %(name)s: %(message)s")
    try:
        cfg = load_config(args.config)
    except ConfigError as exc:
        print(f"config error: {exc}", file=sys.stderr)
        return 2
    if args.command == "serve":
        return cmd_serve(cfg)
    return cmd_spotify_link(cfg, open_browser=not args.no_browser)


if __name__ == "__main__":
    sys.exit(main())
