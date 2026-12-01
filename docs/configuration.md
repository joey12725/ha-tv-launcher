# Configuration reference

The TV reads one JSON file, `/sdcard/Android/data/org.hatvlauncher/files/config.json`. `scripts/deploy.py` builds it by deep-merging three files, later ones winning:

```
config/common.json  <-  config/rooms/<room>.json  <-  config/secrets.json
```

Objects merge key by key; arrays and plain values replace. Keys starting with `_` (such as `_comment`) are dropped. Start from the `*.example.json` files in `config/`. With no file on the TV, the app uses its built-in demo config (`android/app/src/main/assets/default-config.json`).

After editing, push with `python3 scripts/deploy.py --config-only` (or send the `reload` command if you copied the file yourself).

## Top level

| Key | Type | Default | What it does |
| --- | --- | --- | --- |
| `room` | string | `tv` | Room id. Used in Home Assistant entity names (`sensor.tv_launcher_<room>`) and to address commands. Use `snake_case`. |
| `displayName` | string | `TV` | Shown in the top bar and used in share messages. |
| `demo` | bool | `false` | Fill sections that aren't configured with invented titles, playlists, weather and an assistant explainer. For trying the app; leave it off in real configs. |
| `homeAssistant` | object | none | `{url, token}`. Both are needed; without them every Home Assistant feature is off. |
| `plex` | object | none | `{url, token, machineId?}`. Powers "Up next", the hero preview and `plex` screensaver modes. `machineId` is looked up from `/identity` when missing. |
| `immich` | object | none | `{url, apiKey, albumIds?}`. Random photos/videos from an [Immich](https://immich.app) library for `immich` screensaver modes. |
| `assistant` | object | none | Chat assistant; see [assistant.md](assistant.md). |
| `companion` | object | none | `{url, token, pinned?}`. Spotify recent playlists and "Share the music"; see [companion-api.md](companion-api.md). `pinned`: `[{id, label?}]` chats always listed first. |
| `musicAssistant` | object | none | `{url, token}`. Lets "Share the music" send a Music Assistant Party join link. Use a token of a non-admin user. |
| `arcadeUrl` | string | none | Base URL of an [Arcade Relay](https://github.com/joey12725/Arcade-Relay) server, for the `arcade` screensaver type. |
| `weatherEntity` | string | none | HA `weather.*` entity shown next to the room name. |
| `launch` | tiles | `[]` | The "Apps & inputs" row. |
| `scenes` | tiles | `[]` | Round buttons in the top-right corner (usually Home Assistant scripts). |
| `spotify`, `youtube` | tiles | `[]` | Pinned cards in the "Watch & listen" row (recent Spotify playlists from the companion follow them). |
| `spotifyRecentCount` | int | `6` | How many recent playlists to ask the companion for. |
| `extraRows` | array | `[]` | More rows: `[{"title": "Games", "tiles": [...]}]`. |
| `hero` | object | see below | Defaults for the big preview behind "Continue watching". |
| `screensaver` | object | see below | Idle screensaver. |
| `visualizer` | object | none | Optional music visualizer; see [visualizer.md](visualizer.md). |
| `keyRemaps` | object | `{}` | Remote button → action, e.g. `{"PROG_RED": {"type": "screensaver"}}`. Keys are `KEYCODE_*` names with or without the prefix, or numbers. Needs the accessibility service. |
| `appRedirects` | object | `{}` | Package → action. When a hard-wired remote button opens that app, run the action instead (e.g. the Netflix button opens Plex). |
| `hijackHomePackages` | array | `[]` | Stock home packages to send back to this launcher (Fire TV: `["com.amazon.tv.launcher"]`). |

## Tiles

```json
{"label": "Plex", "subtitle": "optional", "icon": "plex", "image": "https://…/art.jpg", "color": "#00439C",
 "action": {...}, "longPress": {...}, "statusEntity": "input_text.scene_status"}
```

- `icon`: a bundled logo (`plex`, `spotify`, `youtube`, `playstation`, `xbox`, `nintendoswitch`, `discord`) for app tiles; for scene buttons one of `colorful`, `warm`, `movie`/`night`, `spotify`, `discord`, `messages`, `assistant`, `screensaver`, `visualizer`, `settings`, `restore`, `power`.
- `statusEntity` (scene buttons): an entity read 3.5 s after the action. If its state starts with `no_eligible` or reports `unavailable=<n>`, the TV says which lights didn't answer.

## Actions

| `type` | Fields | Does |
| --- | --- | --- |
| `app` | `packages: [...]` | Opens the first installed package. |
| `deeplink` | `uri`, `packages` | Opens a URI, preferably in the first installed package. |
| `hdmi` | `port` or `inputId`, `before?`, `fallback?` | Switches input on TVs with the TV Input Framework (TVs with Fire TV / Google TV built in). On streaming sticks `fallback` runs instead (e.g. an HA script that sends IR or CEC). |
| `ha` | `service`, `data` | Calls a Home Assistant service. |
| `script` | `entity` | Shorthand for `script.turn_on`. |
| `screensaver` | `mode?` | Starts the screensaver. |
| `builtin` | `name` | `home`, `settings` (Android), `tv_settings` (launcher), `diagnostics`, `reload`, `stock_home`, `jam` (share the music), `assistant`, `screensaver_stop`. |
| `sequence` | `steps: [...]` | Runs actions 400 ms apart. |

## `hero`

| Key | Default | |
| --- | --- | --- |
| `autoplay` | `true` | Play a muted clip behind the selected "Up next" item. |
| `sound` | `false` | Play it with sound. |
| `showClip` | `PREVIOUS` | `PREVIOUS` (avoids spoilers), `CURRENT`, `SEASON_PREMIERE`, `SERIES_PREMIERE`, `OFF`. |
| `movieClip` | `TRAILER` | `TRAILER` (Plex extras), `MOVIE`, `OFF`. |
| `stillAfterSeconds` | `30` | Fade back to the still after this long; `0` keeps playing. |

Each TV's Settings → Home screen can override these.

## `screensaver`

| Key | Default | |
| --- | --- | --- |
| `idleMinutes` | `5` | Start after this long with no remote presses on the home screen. Fire OS turns the screen off after its own timeout; set this lower than that. |
| `defaultMode` | first mode | Mode id. Order of precedence: Home Assistant's `haModeEntity` or a command, the TV's own setting, `defaultMode`. |
| `haModeEntity` | none | `input_select` whose option is a mode **label**. The TV follows it and writes back when you pick a mode on the TV. |
| `clipMinutes` | `6` | Longest stretch of one video before moving on. |
| `showClock` | `true` | Clock in the corner. |
| `dim` | `0.0` | 0–1 black overlay. |
| `youtubeOrigin` | `https://tv-launcher.localhost/` | Page origin for the YouTube embed; any https origin works. |
| `restricted` | | `{excludeLabels: ["restricted"], haControl: false, haEntity}`. Plex titles with these labels never play. With `haControl: true`, the `input_boolean` in `haEntity` lifts the exclusion while it is on. |
| `modes` | Aurora | List of modes, below. |

### Screensaver modes

Every mode has `id`, `label` and `type`, plus:

| `type` | Fields | Plays |
| --- | --- | --- |
| `files` | `folder?` (default `screensaver`), `urls?`, `shuffle?` (`true`), `seconds?` (`12`), `showCaption?` (`true`) | **Your own pictures and videos.** `folder` is inside the app's storage, so no permission is needed: `adb push ./pictures/. /sdcard/Android/data/org.hatvlauncher/files/screensaver/`. Sub-folders count. `urls` adds http(s) or `asset://` files. Images: jpg, png, webp, gif, heic. Videos: mp4, mkv, webm, mov, ts. |
| `plex` | `section` (title or key), `genre?` / `collection?` / `label?`, `titleContains?`, `watched` (`watched` / `unwatched` / `any`), `maxTitles` (30) | Random stretches of episodes or movies, muted, straight from the media file (watch state is never touched). |
| `immich` | `videos` (bool), `albumIds?`, `count?`, `seconds?` | Random photos or clips from Immich. |
| `youtube` | `video` (URL or id), `sound?`, `randomStart?`, `origin?` | One YouTube video, looped, through the embed player. |
| `web` | `url` | Any web page; `asset://aurora.html` is the built-in animation. |
| `arcade` | | Arcade Relay's attract-mode playlist (`<arcadeUrl>/screensaver/playlist`). |
| `visualizer` | `fallback?` | The music visualizer; switches to `fallback` after 20 s of no music or no hub. |
| `mix` | `modes: [ids]` | Rotates through other modes item by item. |

## TV-side settings

Each TV has its own Settings page (the gear in the top bar). It stores choices on the TV and overrides the config: hero preview options, screensaver mode and idle time, visualizer timeouts, restricted titles, which launch tiles to hide, extra installed apps, and the order of the share list. Settings → Advanced has diagnostics, the stock home screen and "Reload config".

## Secrets

Everything in `secrets.json` ends up in the config file on the TV, which any app with ADB or root access can read. Use tokens with the least access that works:

- Home Assistant: the TV writes its own `sensor.tv_launcher_<room>` and listens to a custom event, and Home Assistant only allows both for administrators. Create a dedicated user for the TVs and a long-lived token for it, so you can revoke it on its own.
- Plex: a token of a managed user restricted to the libraries the TV should show.
- Music Assistant: a non-admin user.
- Assistant: the Hermes `API_SERVER_KEY` gives full access to the agent; only connect TVs you trust, and keep Hermes's own tool permissions in mind.
