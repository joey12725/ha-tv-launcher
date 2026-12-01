import json
import unittest

from companion.beeper import BeeperClient, sanitize_chat
from companion.httpclient import TransportError
from companion.share import (
    DestinationNotFound,
    DestinationService,
    HomeAssistantClient,
    NoLinkAvailable,
    build_jam_message,
    clean_room,
    merge_destinations,
    render_template,
)
from companion.tests.fakes import FakeTransport, jresp

BEEPER = "http://127.0.0.1:23373"
SECRET = "SECRET MESSAGE BODY do not leak"


def raw_chat(cid, title, network, **extra):
    chat = {
        "id": cid, "accountID": network.lower(), "network": network, "localChatID": "1", "title": title,
        "type": "group", "description": "desc " + SECRET, "unreadCount": 2,
        "lastActivity": "2026-11-17T10:00:00.000Z",
        "participants": {"items": [{"fullName": "Alice"}], "hasMore": False, "total": 1},
        "draft": {"text": SECRET},
        "preview": {"id": "m1", "text": SECRET, "senderName": "Alice", "chatID": cid},
        "lastMessage": {"text": SECRET},
        "snippet": SECRET,
    }
    chat.update(extra)
    return chat


CHATS = [
    raw_chat("!a:beeper.local", "Alice", "WhatsApp"),
    raw_chat("!gen:beeper.local", "#general", "discord"),
    raw_chat("!b:beeper.local", "Book club", "Signal"),
    raw_chat("!arch:beeper.local", "Old stuff", "Telegram", isArchived=True),
    raw_chat("!c:beeper.local", "Carol", "Instagram"),
]


class SanitizeTests(unittest.TestCase):
    def test_only_allowed_fields(self):
        clean = sanitize_chat(raw_chat("!x", "Team", "slackgo"))
        self.assertEqual(clean, {"id": "!x", "name": "Team", "network": "Slack"})

    def test_list_recent_chats_strips_content(self):
        t = FakeTransport({("GET", BEEPER + "/v1/chats"): jresp(200, {"items": CHATS, "hasMore": False})})
        b = BeeperClient(BEEPER, "tok", t)
        chats = b.list_recent_chats(25)
        self.assertNotIn(SECRET, json.dumps(chats))
        for c in chats:
            self.assertEqual(set(c), {"id", "name", "network"})
        self.assertEqual([c["id"] for c in chats], ["!a:beeper.local", "!gen:beeper.local",
                                                    "!b:beeper.local", "!c:beeper.local"])
        call = t.calls[0]
        self.assertEqual(call["headers"]["Authorization"], "Bearer tok")
        self.assertEqual(call["query"]["limit"], ["25"])

    def test_send_text_url_encodes_chat_id(self):
        t = FakeTransport({("POST", BEEPER + "/v1/chats/%21gen%3Abeeper.local/messages"):
                           jresp(200, {"chatID": "!gen:beeper.local", "pendingMessageID": "p1"})})
        BeeperClient(BEEPER, "tok", t).send_text("!gen:beeper.local", "hello")
        self.assertEqual(json.loads(t.calls[0]["body"]), {"text": "hello"})


def sanitized():
    return [c for c in (sanitize_chat(r) for r in CHATS) if c]


class MergeTests(unittest.TestCase):
    def test_pinned_first_then_recent_without_duplicates(self):
        pinned = [{"name": "#general", "network": "Discord", "serverLabel": "Music Club",
                   "chatId": "!gen:beeper.local"}]
        out = merge_destinations(pinned, sanitized(), 25)
        self.assertEqual(out[0], {"id": "!gen:beeper.local", "name": "#general",
                                  "network": "Discord · Music Club", "pinned": True})
        self.assertEqual([d["id"] for d in out[1:]], ["!a:beeper.local", "!b:beeper.local", "!c:beeper.local"])
        self.assertTrue(all(d["pinned"] is False for d in out[1:]))
        for d in out:
            self.assertEqual(set(d), {"id", "name", "network", "pinned"})

    def test_match_rule_resolves_id(self):
        pinned = [{"name": "#general", "network": "Discord", "chatId": "REPLACE_WITH_BEEPER_CHAT_ID",
                   "match": {"titleContains": "GENERAL", "network": "Discord"}}]
        out = merge_destinations(pinned, sanitized(), 25)
        self.assertEqual(out[0]["id"], "!gen:beeper.local")
        self.assertTrue(out[0]["pinned"])
        self.assertEqual(sum(1 for d in out if d["id"] == "!gen:beeper.local"), 1)

    def test_match_rule_network_must_match(self):
        pinned = [{"name": "x", "match": {"titleContains": "general", "network": "telegram"}}]
        out = merge_destinations(pinned, sanitized(), 25)
        self.assertFalse(any(d["pinned"] for d in out))

    def test_unresolvable_pinned_is_omitted_and_limit_applies(self):
        pinned = [{"name": "nope", "match": {"titleContains": "zzz"}},
                  {"name": "Pinned B", "network": "Signal", "chatId": "!b:beeper.local"}]
        out = merge_destinations(pinned, sanitized(), 2)
        self.assertEqual([d["id"] for d in out], ["!b:beeper.local", "!a:beeper.local", "!gen:beeper.local"])

    def test_service_lists_pinned_when_beeper_down(self):
        t = FakeTransport({("GET", BEEPER + "/v1/chats"): TransportError("down")})
        svc = DestinationService(BeeperClient(BEEPER, "tok", t),
                                 [{"name": "#general", "network": "Discord", "chatId": "!gen"}])
        dests, reachable = svc.list(25)
        self.assertFalse(reachable)
        self.assertEqual([d["id"] for d in dests], ["!gen"])

    def test_service_rejects_unknown_destination(self):
        t = FakeTransport({("GET", BEEPER + "/v1/chats"): jresp(200, {"items": CHATS})})
        svc = DestinationService(BeeperClient(BEEPER, "tok", t), [])
        svc.ensure_sendable("!a:beeper.local")
        with self.assertRaises(DestinationNotFound):
            svc.ensure_sendable("!not-a-chat")


class TemplateTests(unittest.TestCase):
    HA_URL = "http://ha.local:8123"
    HA_STATE = HA_URL + "/api/states/input_text.spotify_jam_link"

    def ha(self, response):
        t = FakeTransport({("GET", self.HA_STATE): response})
        return HomeAssistantClient(self.HA_URL, "hatok", "input_text.spotify_jam_link", t), t

    def test_render_only_known_placeholders(self):
        out = render_template("{room} {jam_link} {unknown} {0} {{x}}", {"room": "den", "jam_link": "L"})
        self.assertEqual(out, "den L {unknown} {0} {{x}}")

    def test_jam_link_from_home_assistant(self):
        ha, t = self.ha(jresp(200, {"state": "https://spotify.link/abc123"}))
        msg = build_jam_message("Spotify Jam in the {room}: {jam_link}", "living room", ha,
                                lambda: self.fail("should not need Spotify"))
        self.assertEqual(msg, "Spotify Jam in the living room: https://spotify.link/abc123")
        self.assertEqual(t.calls[0]["headers"]["Authorization"], "Bearer hatok")

    def test_fallback_to_now_playing_when_ha_not_url(self):
        for resp in (jresp(200, {"state": "unknown"}), jresp(200, {"state": ""}), jresp(404, {}),
                     TransportError("down"), jresp(200, {"state": "javascript:alert(1)"})):
            ha, _ = self.ha(resp)
            msg = build_jam_message("{jam_link}", "den", ha, lambda: "https://open.spotify.com/playlist/X")
            self.assertEqual(msg, "https://open.spotify.com/playlist/X")

    def test_fallback_without_ha(self):
        msg = build_jam_message("Jam ({room}) {jam_link} / {now_playing_link}", "den", None,
                                lambda: "https://open.spotify.com/track/T")
        self.assertEqual(msg, "Jam (den) https://open.spotify.com/track/T / https://open.spotify.com/track/T")

    def test_no_link_raises(self):
        ha, _ = self.ha(jresp(200, {"state": "unknown"}))
        with self.assertRaises(NoLinkAvailable):
            build_jam_message("{jam_link}", "den", ha, lambda: None)

    def test_template_without_links_needs_nothing(self):
        self.assertEqual(build_jam_message("Join us in the {room}", "den", None, lambda: None),
                         "Join us in the den")

    def test_clean_room(self):
        self.assertEqual(clean_room("  game\n room ", "x"), "game room")
        self.assertEqual(clean_room(None, "living room"), "living room")
        self.assertEqual(len(clean_room("a" * 500, "x")), 64)


if __name__ == "__main__":
    unittest.main()
