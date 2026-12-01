# Companion service API

Two home-screen features need a small server, because a TV shouldn't hold a Spotify login or see your chats:

- **Recent Spotify playlists** in the "Watch & listen" row.
- **Share the music**: pick a chat and send it a Spotify Jam link or a Music Assistant Party join link.

[`companion/`](../companion/README.md) is a ready-made implementation in plain Python (standard library only) that uses the Spotify Web API and the [Beeper Desktop API](https://developers.beeper.com), so one service reaches WhatsApp, Signal, Discord, iMessage and the rest. If you'd rather use another chat bridge (Matrix, Telegram, Discord webhooks, Home Assistant notify), implement the four endpoints below in whatever you like. Both features are optional; without `companion.url` the row shows only your pinned cards and the share button explains it isn't set up.

## Contract

The TV sends `Authorization: Bearer <companion.token>` on every call except `/health`. Responses are JSON.

### `GET /health`

`{"ok": true, ...}`. Anything else in the object is ignored by the TV.

### `GET /spotify/recent-playlists?limit=6`

```json
{"playlists": [{"uri": "spotify:playlist:…", "name": "Sunday Morning", "image": "https://…", "owner": "Playlist"}]}
```

`uri` is opened with the Spotify app. `image` and `owner` may be missing.

### `GET /share/destinations?limit=25[&pinned=<id>,<id>]`

```json
{"destinations": [{"id": "…", "name": "Book club", "network": "Signal", "pinned": false}]}
```

Pinned ones first. The TV reads only these four fields and never shows message content. `pinned` carries the ids from the TV's `companion.pinned` config, for servers that want to list them even when they aren't recent (the reference server ignores it and uses its own `share.pinned`). The TV itself uses `companion.pinned` labels to rename those chats.

### `POST /share/jam`

```json
{"destinationId": "…", "room": "Living Room", "kind": "spotify"}
{"destinationId": "…", "room": "Living Room", "kind": "music_assistant", "link": "https://app.music-assistant.io/…"}
```

`kind: spotify` (the default): the server builds the message (a Jam link or the now-playing link). `kind: music_assistant`: the TV has already fetched the Party join link from Music Assistant (`musicAssistant.url` + token, the `party/url` command) and only remote-access links (`https://app.music-assistant.io/…`) are sent.

Success: `{"ok": true}`. Failure: HTTP 4xx/5xx with `{"error": "<code>", "message"?: "…"}`; the TV shows the code or message. Codes the reference server uses: `bad_request`, `unauthorized`, `unknown_destination`, `spotify_not_linked`, `no_link`, `upstream_error`, `upstream_unreachable`.

## Running the reference server

See [companion/README.md](../companion/README.md): Python 3.11+, a Spotify app (PKCE, no secret), Beeper Desktop with its API on, `python -m companion spotify-link` once, then `python -m companion serve` or the Dockerfile. Point the TVs at it:

```json
"companion": {"url": "http://<host>:8787", "token": "<companionToken>"}
```
