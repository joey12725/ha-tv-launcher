# Music visualizer (optional)

The launcher can show a full-screen music visualizer that stays in time with the speakers in the room. The TV does not render it and plays no audio: a **visualizer hub** on a computer with a GPU renders the picture, encodes it as H.264 or HEVC, and streams it over a WebSocket; the TV decodes it in hardware and shows each frame at the hub's clock time.

The feature is **off unless your config has a `visualizer` block**. It needs a hub that speaks the protocol below: [tv-lyric-visualizer](https://github.com/joey12725/tv-lyric-visualizer) is the full one (projectM, lyrics, Music Assistant and Home Assistant). This repo includes a stand-in hub for testing ([`scripts/visualizer_fake_hub.py`](../scripts/visualizer_fake_hub.py)): it streams a test pattern with a burnt-in clock, no audio or Home Assistant required.

```sh
pip install aiohttp            # and ffmpeg on PATH
python3 scripts/visualizer_fake_hub.py --host 0.0.0.0 --port 8790
```

```json
"visualizer": {"enabled": true, "hubUrl": "http://<this machine>:8790"}
```

## Using it

- The round sound-wave button in the top bar opens it; so does `command: visualizer` from Home Assistant or a `visualizer` screensaver mode.
- **OK** opens a small menu (preset, music source, overlay, palette, brightness, lyric timing, stats). Changes are written to Home Assistant, which stays the source of truth.
- **Back** returns to the app that was in front before.
- After `screensaverAfterMinutes` (default 15) with no music it hands over to the screensaver; with `returnOnMusic` (default on) it comes back when a Music Assistant player in the room starts playing.

## Config

```json
"visualizer": {
  "enabled": true,
  "hubUrl": "http://visualizer-hub.local:8787",
  "room": "<defaults to the launcher room>",
  "mediaPlayer": null,
  "menuHideSeconds": 10,
  "showStats": false,
  "screensaverAfterMinutes": 15,
  "returnOnMusic": true,
  "musicPlayers": null,
  "ignorePlayers": ["media_player.visualizer_*"],
  "musicScope": "room",
  "roomWords": null
}
```

- `mediaPlayer`: an HA `media_player` the remote's play/pause/next/previous control while the visualizer is up.
- `musicPlayers`: only these HA players count as "music started"; default is every Music Assistant player (`mass_player_type` attribute) except `ignorePlayers`.
- `musicScope`: `room` counts players whose name contains one of `roomWords` (default: the room id with spaces, e.g. "living room"); `house` counts every player.

Hub discovery order: a hub named by the open command, the last hub that answered, `hubUrl`, then the state (or `url` attribute) of `sensor.tv_visualizer_hub` in Home Assistant.

## Home Assistant entities the hub is expected to provide

| Entity | Use |
| --- | --- |
| `switch.visualizer_<room>_showing` | On opens the visualizer on that room's TV, off closes it. The TV turns it off when you press Back. |
| `select.visualizer_<room>_source` | Music source: `Auto` or a player name. |
| `sensor.tv_visualizer_hub` | Optional: the hub's URL, for discovery. |

## Protocol outline

- `GET <hub>/tv/info` describes the hub (`service: "tv-visualizer"`, `min_protocol`).
- `WS <hub>/tv/stream?room=<room>&v=<protocol>`: the TV sends a JSON `hello` with its decoders and display modes; the hub answers with `config`, then sends binary video frames (a 24-byte big-endian header followed by Annex-B access units) and JSON messages (`state`, `options`, `settings`, `stop`, `error`, `pong`, `decode_check_request`, `proof_request`).
- The TV sends `ping` (clock sync), `stats` every 5 s, `displayed`, `visible`, `set` (menu changes) and `decode_check` replies.
- Close codes: 4001/4002 ask the TV to retry with a lower protocol version; the TV speaks protocol 4 and steps down to 1.

The client code is in `android/app/src/main/java/org/hatvlauncher/visualizer/` with unit tests in `android/app/src/test/.../visualizer/`; the fake hub is the executable reference for the framing.
