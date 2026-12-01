# Home Assistant

Each TV keeps one websocket open to Home Assistant. Through it the TV:

- listens for `tv_launcher_command` events addressed to its room,
- follows its screensaver `input_select`, the weather entity and the restricted-titles `input_boolean`,
- calls services for scene buttons and HDMI fallbacks,
- reports what it is doing as `sensor.tv_launcher_<room>`.

## Connect a TV

1. In Home Assistant, create a user for the TVs (Settings → People → Users; it must be an administrator, see [configuration.md § Secrets](configuration.md#secrets)), log in as it once, and create a long-lived access token under its profile → Security.
2. In `config/common.json`: `"homeAssistant": {"url": "http://homeassistant.local:8123"}`. Use an address the TV can resolve; if `.local` names don't work on your TV, use the IP.
3. In `config/secrets.json`: `"homeAssistant": {"token": "<token>"}`.
4. `python3 scripts/deploy.py --config-only`.

The top bar says "Home Assistant offline" while the websocket is down; it reconnects on its own with backoff.

## The example package

[`homeassistant/packages/tv_launcher.yaml`](../homeassistant/packages/tv_launcher.yaml) has everything in one place: the screensaver `input_select`, the restricted-titles `input_boolean`, scene scripts for the home-screen buttons, an HDMI fallback script, wrappers for the commands below, and two example automations (off until you enable them). Copy it into `<config>/packages/`, enable packages in `configuration.yaml` if you haven't:

```yaml
homeassistant:
  packages: !include_dir_named packages
```

then rename the entities (`light.living_room`, `media_player.living_room_tv`) to yours and restart Home Assistant.

Two scripts create helpers through the API instead, from your config:

- `node scripts/ha_setup.mjs` (Node 22+) creates or updates one `input_select.tv_launcher_<room>_screensaver` per room with your mode labels as options, and the restricted `input_boolean` if `haControl` is on.
- `python3 scripts/ha_media_setup.py` installs `script.tv_launcher_play_media` (with a media picker) and `script.tv_launcher_media_control`.

## Commands

Fire the event from an automation, a script or Developer tools → Events:

```yaml
action: event
event_type: tv_launcher_command
event_data:
  room: living_room        # or "all", or a comma-separated list
  command: screensaver
  mode: pictures
```

| `command` | Extra fields | Does |
| --- | --- | --- |
| `screensaver` | `mode?` (id or label) | Start (or switch) the screensaver. |
| `stop_screensaver` | | Stop it. |
| `set_mode` | `mode` | Change the screensaver mode without starting it. |
| `home` | | Go to the launcher home screen. |
| `launch` | `target` (tile label or package) | Open an app or run a tile's action. |
| `input` | `target` (HDMI tile label or number) | Switch input. |
| `action` | `action` (action object) | Run any [action](configuration.md#actions). |
| `reload` | | Re-read the config file. |
| `assistant` | `prompt?` | Open the assistant panel; with a prompt, ask it straight away. |
| `play_media` | `url`, `kind?`, `title?`, `subtitle?`, `text?`, `image?`, `volume?`, `cleanup?`, `loop?` | Play one audio or video file full screen (below). |
| `media_pause`, `media_play`, `media_toggle`, `media_stop`, `media_seek` | `position` for seek (seconds) | Control it. |
| `visualizer` | `action` (`open`/`close`), `hub?` | Open or close the music visualizer. |

The same commands work over ADB, which is handy for testing and from Home Assistant's `androidtv.adb_command`:

```sh
adb shell am broadcast -a org.hatvlauncher.COMMAND -n org.hatvlauncher/.service.CommandReceiver \
  --es command screensaver --es mode pictures
```

## What the TV reports

`sensor.tv_launcher_<room>` (created by the TV, so it has no unique id and can't be renamed in the UI):

| State | Attributes |
| --- | --- |
| `home` | `room` |
| `screensaver` | `screensaver_mode` |
| `<package>` (another app in front) | `app` |
| `media` | `media_state`, `media_title`, `media_position`, `media_duration` |
| `visualizer` | `visualizer_status`, `_hub`, `_preset`, `_codec`, `_size`, `_fps`, … |

Example: dim the lights whenever the TV is in Plex.

```yaml
triggers:
  - trigger: state
    entity_id: sensor.tv_launcher_living_room
    to: com.plexapp.android
actions:
  - action: light.turn_on
    target: {entity_id: light.living_room}
    data: {brightness_pct: 15}
```

## Play a one-off file on a TV

The launcher plays it full screen: audio gets a live visualizer, optional artwork and a text panel that scrolls with playback; video plays as is. Remote: OK / Play-Pause pauses, ◀ ▶ seek, Back stops. Files are streamed, never stored on the TV.

From any machine with Python 3.8+:

```sh
export HA_URL=http://homeassistant.local:8123 HA_TOKEN=<token>
python3 scripts/tv_media.py play report.mp3 --title "Morning report"   # report.txt next to it = on-screen text
python3 scripts/tv_media.py play clip.mp4 --room bedroom
python3 scripts/tv_media.py pause | resume | stop | status
```

Local files are uploaded to Home Assistant's media folder as `tvl-<time>-<name>` and deleted after they play; leftovers older than 12 hours are pruned on the next upload. Home Assistant rejects uploads over 10 MB, so bigger files go up in 9 MB parts that the TV streams as one file.

From Home Assistant:

```yaml
action: script.tv_launcher_play_media
data: {room: living_room, media: {media_content_id: media-source://media_source/local/report.mp3}, title: Morning report, text: "...", cleanup: true}
```

This is also the easiest way for an agent to show something on a TV: it can call the script, or run `tv_media.py`.
