<img src="assets/icon.svg" width="64" height="64" alt="">

# HA TV Launcher

A home screen for Fire TV and Android TV that is wired into your smart home. It shows what you were watching on Plex, your apps and HDMI inputs, Home Assistant scene buttons and the weather, and a screensaver that plays your own pictures, Plex shows or a YouTube fireplace. Home Assistant can drive every TV in the house, and an assistant button lets you talk to your own [Hermes](https://github.com/NousResearch/hermes-agent) agent (or any OpenAI-compatible endpoint) from the couch.

<p>
  <img src="docs/images/home.jpg" width="32%" alt="Home screen: continue watching, up next, apps and inputs, scene buttons">
  <img src="docs/images/assistant.jpg" width="32%" alt="Assistant panel answering a question">
  <img src="docs/images/screensaver.jpg" width="32%" alt="Screensaver showing a picture with the clock">
</p>

The screenshots are the app itself in an Android TV emulator, in demo mode: the titles, artwork and playlists are invented ([`tools/demo-art`](tools/demo-art/make_demo_art.py) draws them), and the assistant is a local stub.

## Hardware

| | |
| --- | --- |
| TV | Fire TV (Fire OS 6 or newer: sticks, Cube, TVs with Fire TV built in) or Android TV / Google TV (Android 7.1+: Chromecast with Google TV, Onn 4K, Shield, TVs). Stock firmware; no root. |
| Computer | Any machine with JDK 17 and the Android SDK to build, and `adb` on the same network as the TVs to install. |
| Home Assistant | Optional, but most of the point. Any install type; the TV talks to its websocket API. |
| Media server | Optional: Plex for "continue watching" and Plex screensavers, Immich for photo screensavers. |
| Assistant | Optional: a Hermes agent with its API server on, or any OpenAI-compatible endpoint. |

## Quickstart (about 10 minutes)

**1. Build** (JDK 17 and the Android SDK):

```sh
git clone https://github.com/joey12725/ha-tv-launcher && cd ha-tv-launcher
export JAVA_HOME=/path/to/jdk-17 ANDROID_HOME=/path/to/android-sdk
echo "sdk.dir=$ANDROID_HOME" > android/local.properties
./android/gradlew -p android assembleDebug
```

**2. Configure.** Turn on ADB debugging on the TV ([how](docs/setup.md#3-turn-on-network-debugging-on-the-tv)), then:

```sh
cp config/common.example.json config/common.json
cp config/secrets.example.json config/secrets.json
cp config/devices.example.json config/devices.json
cp config/rooms/living_room.example.json config/rooms/living_room.json
```

Set the TV's IP in `devices.json`, your Home Assistant URL in `common.json`, and its long-lived access token in `secrets.json`. Delete what you don't use.

**3. Deploy:**

```sh
python3 scripts/deploy.py living_room
```

Accept "Allow USB debugging?" on the TV. The script installs the app, pushes the config, and makes the launcher the home screen and screensaver (every system setting it changes is saved, and `--undo` puts them back). Details: [docs/setup.md](docs/setup.md).

**4. Home Assistant:** copy [`homeassistant/packages/tv_launcher.yaml`](homeassistant/packages/tv_launcher.yaml) into your packages folder, rename the example entities, restart. Then try:

```yaml
action: event
event_type: tv_launcher_command
event_data: {room: living_room, command: screensaver}
```

Without any config the app runs in demo mode, so you can also just `adb install` the APK on an emulator and look around.

## Features

| Area | What you get | Needs |
| --- | --- | --- |
| Home screen | Clock, room and weather; apps; HDMI inputs (TV Input Framework on TVs, a Home Assistant fallback on sticks); your own rows of tiles. | Nothing |
| Continue watching | The Plex "continue watching" hub with a muted preview clip (previous episode, trailer or still), and one press to resume in Plex. | Plex |
| Scene buttons | Round buttons that run Home Assistant scripts and tell you if lights didn't answer. | Home Assistant |
| Home Assistant control | Start/stop the screensaver, pick its mode, open apps or inputs, run any action, play a file full screen, on one TV or all of them. The TV reports what it is doing as `sensor.tv_launcher_<room>`. | Home Assistant |
| Screensaver | Your own pictures and videos (pushed to the TV or from URLs), Plex shows and movies, Immich photos, a YouTube video, a web page, or a mix. Mode follows an `input_select`; restricted Plex labels can be locked or unlocked from Home Assistant. | Depends on mode |
| Assistant | Side panel to talk to your agent: speak, type or pick a suggestion. Home Assistant can open it with a question. | Hermes or an OpenAI-compatible endpoint |
| Play media | Show a report, a clip or a song on a TV from an automation or a script, with a visualizer and scrolling text for audio. | Home Assistant |
| Remote buttons | Remap buttons, send hard-wired app buttons (Netflix, Prime Video) somewhere useful, keep the Fire TV stock home away. | Accessibility service (set by `deploy.py`) |
| Watch & listen | Pinned YouTube and Spotify cards plus your recent Spotify playlists. | [Companion service](docs/companion-api.md) for recents |
| Share the music | Send a Spotify Jam or a Music Assistant Party join link to a chat. | Companion service, Beeper Desktop; Music Assistant for party links |
| Music visualizer | A GPU-rendered visualizer streamed to the TV in sync with the room's speakers. | A [visualizer hub](docs/visualizer.md), such as [tv-lyric-visualizer](https://github.com/joey12725/tv-lyric-visualizer) |

Everything specific to your home is configuration: rooms, tiles, entities, hosts, the assistant's name. See [docs/configuration.md](docs/configuration.md).

## How it fits together

```
                 ┌───────────── your LAN ─────────────────────────────────────────┐
 scripts/        │                                                                │
 deploy.py ──adb──▶  TV: HA TV Launcher ──websocket──▶ Home Assistant             │
                 │    │   ▲   (events in, sensor out)     ▲                       │
                 │    │   └── tv_launcher_command ────────┘  automations, scripts │
                 │    ├──HTTP──▶ Plex · Immich · Music Assistant                  │
                 │    ├──HTTP──▶ Hermes API server (/v1/chat/completions)         │
                 │    ├──HTTP──▶ companion/ ──▶ Spotify Web API · Beeper Desktop  │
                 │    └──WS────▶ visualizer hub (optional)                        │
                 └────────────────────────────────────────────────────────────────┘
```

- **The app** (`android/`, Kotlin, Jetpack Compose for TV, Media3) is one APK for every TV; a JSON config makes each one a room.
- **The scripts** (`scripts/`, Python standard library) build that config, install it over ADB (or through Home Assistant's Android TV integration), create Home Assistant helpers, and push one-off media.
- **The companion** (`companion/`, Python standard library) is optional and holds the Spotify login and the chat bridge so the TV never does.

## Documentation

- [Setup](docs/setup.md): build, signing, ADB, deploy, what changes on the TV and how to undo it.
- [Configuration reference](docs/configuration.md): every key, actions, screensaver modes, secrets.
- [Home Assistant](docs/home-assistant.md): connecting, the example package, commands, the TV's sensor, playing media.
- [Assistant](docs/assistant.md): connecting a Hermes agent or another OpenAI-compatible endpoint.
- [Companion API](docs/companion-api.md) and the [companion service](companion/README.md): recent playlists and sharing, with the HTTP contract for your own implementation.
- [Music visualizer](docs/visualizer.md): the optional hub, its Home Assistant entities and protocol.

## Development

```sh
./android/gradlew -p android testDebugUnitTest            # app unit tests
python3 -m unittest discover -s companion/tests -t .      # companion tests
python3 tools/demo-art/make_demo_art.py                   # redraw demo artwork (rsvg-convert + ImageMagick)
```

Handy while working on the app: `adb logcat -s Screensaver HaClient Assistant Visualizer`, the Diagnostics screen (Settings → Advanced), and the ADB command broadcast:

```sh
adb shell am broadcast -a org.hatvlauncher.COMMAND -n org.hatvlauncher/.service.CommandReceiver --es command reload
```

CI builds the APK and runs both test suites on every push: [.github/workflows/ci.yml](.github/workflows/ci.yml).

## Security

The config on the TV contains your tokens, and any app or person with ADB access to the TV can read it and send the launcher commands. Keep ADB debugging limited to your own network, use dedicated tokens (see [configuration.md § Secrets](docs/configuration.md#secrets)), and report security problems privately as described in [SECURITY.md](SECURITY.md).

## Licence

MIT licensed ([LICENSE](LICENSE)). Third-party names and logos are described in [NOTICE.md](NOTICE.md). This project is not affiliated with Home Assistant, Nabu Casa, Amazon, Google, Plex, Spotify, Beeper, Nous Research or Music Assistant.
