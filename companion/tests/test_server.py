import copy
import http.client
import json
import logging
import os
import tempfile
import threading
import unittest

from companion.config import DEFAULTS, StateStore, validate_for_serve
from companion.server import App, make_server
from companion.spotify import API_BASE, TOKEN_URL
from companion.tests.fakes import FakeTransport, jresp
from companion.tests.test_share import BEEPER, CHATS, SECRET

TOKEN = "test-companion-token-0123456789"
CP = API_BASE + "/me/player/currently-playing"


def make_cfg():
    cfg = copy.deepcopy(DEFAULTS)
    cfg["companionToken"] = TOKEN
    cfg["spotify"]["clientId"] = "cid"
    cfg["beeper"]["token"] = "btok"
    cfg["share"]["pinned"] = [{"name": "#general", "network": "Discord", "serverLabel": "Music Club",
                               "match": {"titleContains": "general", "network": "discord"}}]
    return cfg


class ServerTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state = StateStore(os.path.join(self.tmp.name, "state.json"))
        self.state.update("spotify", {"refreshToken": "rt"})
        self.transport = FakeTransport({
            ("GET", BEEPER + "/v1/info"): jresp(200, {"app": {"name": "Beeper"}}),
            ("GET", BEEPER + "/v1/chats"): jresp(200, {"items": CHATS, "hasMore": False}),
            ("POST", TOKEN_URL): jresp(200, {"access_token": "at", "expires_in": 3600}),
            ("GET", CP): jresp(200, {"context": {"external_urls":
                                                 {"spotify": "https://open.spotify.com/playlist/PPP"}}}),
            ("POST", BEEPER + "/v1/chats/%21gen%3Abeeper.local/messages"):
                jresp(200, {"chatID": "!gen:beeper.local", "pendingMessageID": "p"}),
        })
        self.app = App(make_cfg(), self.state, self.transport)
        self.httpd = make_server(self.app, "127.0.0.1", 0)
        self.port = self.httpd.server_address[1]
        self.thread = threading.Thread(target=self.httpd.serve_forever, daemon=True)
        self.thread.start()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        self.tmp.cleanup()

    def request(self, method, path, body=None, token=TOKEN, auth_header=None):
        conn = http.client.HTTPConnection("127.0.0.1", self.port, timeout=5)
        headers = {}
        if auth_header is not None:
            headers["Authorization"] = auth_header
        elif token:
            headers["Authorization"] = f"Bearer {token}"
        data = None
        if body is not None:
            data = json.dumps(body).encode()
            headers["Content-Type"] = "application/json"
        conn.request(method, path, body=data, headers=headers)
        resp = conn.getresponse()
        raw = resp.read()
        conn.close()
        return resp.status, raw.decode("utf-8")

    def test_health_needs_no_auth(self):
        status, raw = self.request("GET", "/health", token=None)
        self.assertEqual(status, 200)
        self.assertEqual(json.loads(raw), {"ok": True, "spotify": "linked", "beeper": "reachable"})

    def test_auth_rejection(self):
        for kwargs in ({"token": None}, {"token": "wrong-token"}, {"auth_header": f"Basic {TOKEN}"},
                       {"auth_header": TOKEN}, {"auth_header": "Bearer "}):
            for method, path, body in (("GET", "/spotify/recent-playlists", None),
                                       ("GET", "/share/destinations", None),
                                       ("POST", "/share/jam", {"destinationId": "!gen:beeper.local"})):
                status, raw = self.request(method, path, body, **kwargs)
                self.assertEqual(status, 401, (kwargs, path))
                self.assertEqual(json.loads(raw), {"error": "unauthorized"})
        self.assertEqual(self.transport.calls_to("POST", BEEPER + "/v1/chats/%21gen%3Abeeper.local/messages"), [])

    def test_destinations_contain_no_message_content(self):
        status, raw = self.request("GET", "/share/destinations?limit=25")
        self.assertEqual(status, 200)
        self.assertNotIn(SECRET, raw)
        self.assertNotIn("preview", raw)
        dests = json.loads(raw)["destinations"]
        self.assertEqual(dests[0], {"id": "!gen:beeper.local", "name": "#general",
                                    "network": "Discord · Music Club", "pinned": True})
        for d in dests:
            self.assertEqual(set(d), {"id", "name", "network", "pinned"})
        self.assertEqual(len([d for d in dests if d["id"] == "!gen:beeper.local"]), 1)

    def test_share_jam_sends_and_logs_no_text(self):
        with self.assertLogs("companion", level="DEBUG") as logs:
            status, raw = self.request("POST", "/share/jam", {"destinationId": "!gen:beeper.local",
                                                              "room": "living room"})
        self.assertEqual((status, json.loads(raw)), (200, {"ok": True}))
        sends = self.transport.calls_to("POST", BEEPER + "/v1/chats/%21gen%3Abeeper.local/messages")
        self.assertEqual(len(sends), 1)
        self.assertEqual(json.loads(sends[0]["body"]),
                         {"text": "Spotify Jam in the living room: https://open.spotify.com/playlist/PPP"})
        self.assertEqual(sends[0]["headers"]["Authorization"], "Bearer btok")
        joined = "\n".join(logs.output)
        self.assertIn("sent to !gen:beeper.local", joined)
        self.assertNotIn("open.spotify.com", joined)
        self.assertNotIn("Spotify Jam in", joined)

    def test_share_music_assistant_party_link(self):
        link = "https://app.music-assistant.io/party/abc"
        status, raw = self.request("POST", "/share/jam", {"destinationId": "!gen:beeper.local", "room": "den",
                                                          "kind": "music_assistant", "link": link})
        self.assertEqual((status, json.loads(raw)), (200, {"ok": True}))
        sends = self.transport.calls_to("POST", BEEPER + "/v1/chats/%21gen%3Abeeper.local/messages")
        self.assertEqual(json.loads(sends[-1]["body"]), {"text": "Add songs to the den queue: " + link})
        for bad in ({"kind": "music_assistant", "link": "http://10.0.0.5/party"},
                    {"kind": "music_assistant"}, {"kind": "other"}):
            status, _ = self.request("POST", "/share/jam", {"destinationId": "!gen:beeper.local", **bad})
            self.assertEqual(status, 400)

    def test_share_jam_409_without_link(self):
        self.transport.routes[("GET", CP)] = jresp(204)
        status, raw = self.request("POST", "/share/jam", {"destinationId": "!gen:beeper.local"})
        self.assertEqual(status, 409)
        self.assertEqual(json.loads(raw)["error"], "no_link")

    def test_share_jam_validation(self):
        status, _ = self.request("POST", "/share/jam", {"room": "den"})
        self.assertEqual(status, 400)
        status, _ = self.request("POST", "/share/jam", {"destinationId": "!unknown:x"})
        self.assertEqual(status, 404)

    def test_recent_playlists_not_linked(self):
        self.state.update("spotify", {"refreshToken": None})
        status, raw = self.request("GET", "/spotify/recent-playlists")
        self.assertEqual(status, 409)
        self.assertEqual(json.loads(raw)["error"], "spotify_not_linked")

    def test_upstream_error_does_not_leak_body(self):
        self.transport.routes[("GET", BEEPER + "/v1/chats")] = jresp(500, {"error": SECRET})
        status, raw = self.request("POST", "/share/jam", {"destinationId": "!zzz"})
        self.assertNotIn(SECRET, raw)
        self.assertIn(status, (502, 404))

    def test_unknown_route(self):
        self.assertEqual(self.request("GET", "/nope")[0], 404)
        self.assertEqual(self.request("GET", "/share/jam")[0], 405)


class AuthUnitTests(unittest.TestCase):
    def test_authorized(self):
        app = App(make_cfg(), StateStore(None), FakeTransport())
        self.assertTrue(app.authorized(f"Bearer {TOKEN}"))
        self.assertTrue(app.authorized(f"bearer {TOKEN}"))
        self.assertFalse(app.authorized(f"Bearer {TOKEN}x"))
        self.assertFalse(app.authorized(None))
        cfg = make_cfg()
        cfg["companionToken"] = ""
        self.assertFalse(App(cfg, StateStore(None), FakeTransport()).authorized("Bearer "))

    def test_validate_for_serve(self):
        cfg = make_cfg()
        self.assertEqual(validate_for_serve(cfg), [])
        cfg["companionToken"] = ""
        cfg["share"]["pinned"] = [{"name": "x"}]
        self.assertEqual(len(validate_for_serve(cfg)), 2)


if __name__ == "__main__":
    logging.basicConfig(level=logging.CRITICAL)
    unittest.main()
