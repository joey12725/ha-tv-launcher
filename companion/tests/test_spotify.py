import json
import os
import tempfile
import unittest
import urllib.parse

from companion.config import StateStore
from companion.spotify import (
    API_BASE,
    TOKEN_URL,
    SpotifyClient,
    SpotifyNotLinked,
    build_authorize_url,
    make_pkce_pair,
    now_playing_link_from,
    playlist_ids_from_recently_played,
)
from companion.tests.fakes import FakeTransport, jresp

RP = API_BASE + "/me/player/recently-played"
CP = API_BASE + "/me/player/currently-playing"


def item(played_at, ctx_type=None, uri=None):
    ctx = None if ctx_type is None else {"type": ctx_type, "uri": uri}
    return {"played_at": played_at, "context": ctx, "track": {"name": "x"}}


def playlist_route(pid, name):
    return jresp(200, {"name": name, "images": [{"url": f"https://i.scdn.co/{pid}.jpg"}],
                       "owner": {"display_name": "owner-" + pid}})


class Clock:
    def __init__(self, t=1_000_000.0):
        self.t = t

    def __call__(self):
        return self.t


class PlaylistIdTests(unittest.TestCase):
    def test_dedupe_preserves_most_recent_first(self):
        data = {"items": [
            item("2026-11-17T10:05:00Z", "playlist", "spotify:playlist:AAA"),
            item("2026-11-17T10:04:00Z", "album", "spotify:album:ZZZ"),
            item("2026-11-17T10:03:00Z", "playlist", "spotify:playlist:BBB"),
            item("2026-11-17T10:02:00Z"),  # no context
            item("2026-11-17T10:01:00Z", "playlist", "spotify:playlist:AAA"),
            item("2026-11-17T10:00:00Z", "playlist", "spotify:playlist:CCC"),
        ]}
        self.assertEqual(playlist_ids_from_recently_played(data), ["AAA", "BBB", "CCC"])

    def test_sorts_by_played_at_even_if_unordered(self):
        data = {"items": [
            item("2026-11-17T09:00:00Z", "playlist", "spotify:playlist:OLD"),
            item("2026-11-17T11:00:00Z", "playlist", "spotify:playlist:NEW"),
        ]}
        self.assertEqual(playlist_ids_from_recently_played(data), ["NEW", "OLD"])

    def test_rejects_garbage_ids_and_handles_legacy_uri(self):
        data = {"items": [
            item("3", "playlist", "spotify:playlist:../../evil"),
            item("2", "playlist", "spotify:user:bob:playlist:LEG123"),
            item("1", "playlist", None),
        ]}
        self.assertEqual(playlist_ids_from_recently_played(data), ["LEG123"])
        self.assertEqual(playlist_ids_from_recently_played(None), [])


class SpotifyClientTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.state = StateStore(os.path.join(self.tmp.name, "state.json"))
        self.state.update("spotify", {"refreshToken": "rt-1"})
        self.clock = Clock()

    def tearDown(self):
        self.tmp.cleanup()

    def client(self, routes):
        self.t = FakeTransport(routes)
        self.t.routes.setdefault(("POST", TOKEN_URL), jresp(200, {"access_token": "at-1", "expires_in": 3600}))
        return SpotifyClient("cid", self.state, self.t, cache_seconds=300, clock=self.clock)

    def recent_routes(self, n_playlists=8):
        items = []
        for i in range(n_playlists):
            items.append(item(f"2026-11-17T10:{59 - i:02d}:00Z", "playlist", f"spotify:playlist:P{i}"))
            items.append(item(f"2026-11-17T10:{59 - i:02d}:30Z", "playlist", f"spotify:playlist:P{i}"))
        routes = {("GET", RP): jresp(200, {"items": items})}
        for i in range(n_playlists):
            routes[("GET", f"{API_BASE}/playlists/P{i}")] = playlist_route(f"P{i}", f"Playlist {i}")
        return routes

    def test_recent_playlists_shape_order_and_limit(self):
        c = self.client(self.recent_routes())
        out = c.recent_playlists(6)
        self.assertEqual([p["uri"] for p in out], [f"spotify:playlist:P{i}" for i in range(6)])
        self.assertEqual(out[0], {"uri": "spotify:playlist:P0", "name": "Playlist 0",
                                  "image": "https://i.scdn.co/P0.jpg", "owner": "owner-P0"})
        rp_call = self.t.calls_to("GET", RP)[0]
        self.assertEqual(rp_call["query"]["limit"], ["50"])
        pl_call = self.t.calls_to("GET", f"{API_BASE}/playlists/P0")[0]
        self.assertEqual(pl_call["query"]["fields"], ["name,images,owner(display_name)"])
        self.assertEqual(rp_call["headers"]["Authorization"], "Bearer at-1")
        # Only the needed playlists were fetched.
        self.assertEqual(self.t.calls_to("GET", f"{API_BASE}/playlists/P6"), [])

    def test_skips_unreadable_playlists(self):
        routes = self.recent_routes(3)
        routes[("GET", f"{API_BASE}/playlists/P1")] = jresp(404, {"error": {"status": 404}})
        c = self.client(routes)
        self.assertEqual([p["name"] for p in c.recent_playlists(6)], ["Playlist 0", "Playlist 2"])

    def test_cache(self):
        c = self.client(self.recent_routes())
        c.recent_playlists(6)
        c.recent_playlists(6)
        self.assertEqual(len(self.t.calls_to("GET", RP)), 1)
        self.clock.t += 301
        c.recent_playlists(6)
        self.assertEqual(len(self.t.calls_to("GET", RP)), 2)

    def test_refresh_persists_rotated_token(self):
        c = self.client(self.recent_routes(1))
        self.t.routes[("POST", TOKEN_URL)] = jresp(200, {"access_token": "at-2", "expires_in": 3600,
                                                         "refresh_token": "rt-2"})
        c.recent_playlists(6)
        body = urllib.parse.parse_qs(self.t.calls_to("POST", TOKEN_URL)[0]["body"].decode())
        self.assertEqual(body, {"grant_type": ["refresh_token"], "refresh_token": ["rt-1"], "client_id": ["cid"]})
        with open(self.state.path, encoding="utf-8") as fh:
            saved = json.load(fh)["spotify"]
        self.assertEqual(saved["refreshToken"], "rt-2")
        self.assertEqual(saved["accessToken"], "at-2")

    def test_access_token_reused_until_expiry(self):
        c = self.client(self.recent_routes(1))
        c.recent_playlists(1)
        self.clock.t += 400  # past cache, token still valid
        c.recent_playlists(1)
        self.assertEqual(len(self.t.calls_to("POST", TOKEN_URL)), 1)

    def test_401_forces_refresh_and_retry(self):
        routes = self.recent_routes(1)
        good = routes[("GET", RP)]
        routes[("GET", RP)] = [jresp(401, {}), good]
        c = self.client(routes)
        self.assertEqual(len(c.recent_playlists(6)), 1)
        self.assertEqual(len(self.t.calls_to("POST", TOKEN_URL)), 2)

    def test_not_linked(self):
        self.state.update("spotify", {"refreshToken": None})
        c = self.client({})
        self.assertFalse(c.is_linked())
        with self.assertRaises(SpotifyNotLinked):
            c.recent_playlists(6)

    def test_now_playing(self):
        c = self.client({("GET", CP): jresp(204)})
        self.assertIsNone(c.now_playing_link())

    def test_now_playing_link_prefers_context(self):
        data = {"context": {"external_urls": {"spotify": "https://open.spotify.com/playlist/AAA"}},
                "item": {"external_urls": {"spotify": "https://open.spotify.com/track/TTT"}}}
        self.assertEqual(now_playing_link_from(data), "https://open.spotify.com/playlist/AAA")
        data["context"] = None
        self.assertEqual(now_playing_link_from(data), "https://open.spotify.com/track/TTT")
        self.assertIsNone(now_playing_link_from({"item": {"external_urls": {"spotify": "https://evil.example/x"}}}))


class PkceTests(unittest.TestCase):
    def test_pkce_and_authorize_url(self):
        verifier, challenge = make_pkce_pair()
        self.assertTrue(43 <= len(verifier) <= 128)
        self.assertNotIn("=", challenge)
        url = build_authorize_url("cid", "http://127.0.0.1:8888/callback", challenge, "st")
        q = urllib.parse.parse_qs(urllib.parse.urlsplit(url).query)
        self.assertEqual(q["code_challenge_method"], ["S256"])
        self.assertEqual(q["redirect_uri"], ["http://127.0.0.1:8888/callback"])
        self.assertEqual(q["scope"], ["user-read-recently-played user-read-currently-playing "
                                      "user-read-playback-state"])
        self.assertNotIn("client_secret", q)


if __name__ == "__main__":
    unittest.main()
