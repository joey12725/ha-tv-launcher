# TV launcher companion service

A small HTTP service that the Android TV launcher calls for two things:

1. **Recent Spotify playlists.** It returns the last 6 distinct playlists you listened to, for the home screen.
2. **Share the music in a chat.** It sends a Spotify Jam link, or a Music Assistant Party join link the TV fetched, to a chat you pick. It lists share destinations (your pinned chats first, then your 25 most recent Beeper chats) and sends a Jam message to the one you pick through Beeper.

It needs Python 3.11+ and uses only the standard library. Nothing is hard-coded to one user: everything comes from a config file.

## Where to run it

The service talks to the **Beeper Desktop API**, which Beeper Desktop serves locally (by default at `http://127.0.0.1:23373`, on localhost only). So you should either:

- run the companion **on the same machine as Beeper Desktop** (simplest), or
- turn on remote access in Beeper Desktop's API settings and point `beeper.baseUrl` at that machine.

The TVs reach the companion over your LAN (it listens on `0.0.0.0:8787` by default), so allow that port through the host firewall. Don't expose the companion to the internet.

## Setup

1. Copy `config.example.json` to `config.json` (it is gitignored) and fill it in:
   - `companionToken`: a long random secret, e.g. `python -c "import secrets; print(secrets.token_urlsafe(32))"`. Put the same value in the TV app.
   - `beeper.token`: in Beeper Desktop, go to Settings, then Integrations, then Approved connections, and create or approve a token.
   - `spotify.clientId`: create an app at https://developer.spotify.com/dashboard, add the Redirect URI **`http://127.0.0.1:8888/callback`** (or whatever you set in `spotify.redirectUri`; Spotify only allows loopback IPs, not `localhost`), and tick Web API. No client secret is used, because this is a PKCE public client.
   - `ha.*` is optional (see "Jam links" below).
2. Link Spotify once, on a machine with a browser:
   ```
   python -m companion spotify-link          # add --no-browser to only print the URL
   ```
   This opens the authorize URL (and prints it), catches the callback on the loopback redirect URI, and stores the refresh token in `state.json` (gitignored).
3. Run it:
   ```
   python -m companion serve
   ```
   Run these commands from the repo root, the directory that contains `companion/`.

Environment variables:

- `COMPANION_CONFIG`: path to the config file (default `companion/config.json`). The `--config PATH` flag also works.
- `COMPANION_STATE`: path to the state file. This overrides `statePath`; the default is `companion/state.json`.

### Docker

```
docker build -t tv-companion companion
docker run -d --name tv-companion -p 8787:8787 -v /path/to/data:/data tv-companion
```

`/data` must contain `config.json`. The container writes `state.json` there. Run `spotify-link` on a machine with a browser and copy `state.json` into `/data`. Inside a container, `127.0.0.1` is the container itself. Point `beeper.baseUrl` at the host instead, for example `http://host.docker.internal:23373` (Docker Desktop) or use `--network host` on Linux, and make sure Beeper accepts that connection.

## Endpoints

Every endpoint except `/health` needs `Authorization: Bearer <companionToken>`. The token is compared in constant time.

| Method & path | Response |
|---|---|
| `GET /health` | `{"ok": true, "spotify": "linked"\|"unlinked", "beeper": "reachable"\|"unreachable"}` |
| `GET /spotify/recent-playlists?limit=6` | `{"playlists": [{"uri", "name", "image", "owner"}]}` (limit 1-20, cached for `spotify.recentCacheSeconds`) |
| `GET /share/destinations?limit=25` | `{"destinations": [{"id", "name", "network", "pinned"}]}`, pinned first. Adds `"warning": "beeper_unreachable"` if Beeper could not be reached (pinned entries with a fixed `chatId` are still listed). |
| `POST /share/jam` `{"destinationId", "room", "kind"?, "link"?}` | `{"ok": true}`. `kind` is `spotify` (default: a Jam message from `share.template`) or `music_assistant` (sends `link`, a Music Assistant Party join link the TV fetched, with `share.partyTemplate`; must be `https://`). |

Errors are JSON `{"error": "<code>", "message"?: ...}`:

| Status | Error code | Meaning |
|---|---|---|
| 400 | `bad_request` | The request body is invalid. |
| 401 | `unauthorized` | The bearer token is missing or wrong. |
| 404 | `unknown_destination` | `destinationId` is not one of the listed destinations. |
| 409 | `spotify_not_linked` | Spotify has not been linked yet. |
| 409 | `no_link` | No Jam link or now-playing link is available. |
| 502 | `upstream_error` or `upstream_unreachable` | Spotify, Beeper or Home Assistant failed. |

How recent playlists are built: the service calls Spotify `GET /v1/me/player/recently-played?limit=50`, takes each item's `context` with `type == "playlist"`, dedupes them keeping the most recent first, then calls `GET /v1/playlists/{id}?fields=name,images,owner(display_name)` for each. Playlists that the API refuses (403/404) are skipped. This happens, for example, with Spotify-generated mixes, which development-mode apps can't read. The access token is refreshed with the stored refresh token, and a rotated refresh token is saved.

## Jam links

Spotify's public API cannot create or read a Jam link. The message is built from `share.template`, which supports these placeholders:

- `{jam_link}`: the state of the Home Assistant entity `ha.jamLinkEntity` (read via `GET <ha.url>/api/states/<entity>` with `ha.token`) when that state is an http(s) URL. Otherwise it falls back to the Spotify now-playing link.
- `{now_playing_link}`: the `open.spotify.com` link for the currently playing context (playlist or album), or the track if there is no context, from `GET /v1/me/player/currently-playing`.
- `{room}`: the `room` value from the request (whitespace collapsed, at most 64 characters), defaulting to `share.defaultRoom`.

Other `{...}` text in the template is left as-is. If a link placeholder that the template uses can't be resolved, the request fails with **409** `no_link`.

## Beeper Desktop API calls

These were confirmed against the developers.beeper.com Desktop API reference in Nov 2026. All of them live in `beeper.py`.

| Call | Use |
|---|---|
| `GET /v1/info` | Reachability check for `/health`, cached for 10 seconds. |
| `GET /v1/chats?limit=N` | Lists chats. Documented as "sorted by last activity (most recent first)"; `limit` is 1-200. |
| `POST /v1/chats/{chatID}/messages` with body `{"text": "..."}` | Sends the message. The chat ID is URL-encoded. |

All of them are sent with `Authorization: Bearer <beeper.token>`.

## Privacy guarantees

- The TV never gets message content. Destination listings contain only `id`, `name` (the chat title), `network` and `pinned`.
- `GET /v1/chats` returns full chat objects, which can include a `preview` message, and the API has no documented option to omit it. The service builds each destination from an allow-list (`id`, `title`, `network`/`accountID`) in `sanitize_chat` and drops everything else straight away. Nothing from the raw response is stored, logged or returned. Tests check that previews, drafts and descriptions never reach the output.
- The service never calls Beeper's message-reading or search endpoints.
- The sent text is never logged. The log line is `sent to <chat id>`. Request logs contain the method, path (without query string) and status only. Upstream error bodies are never logged or forwarded.
- Archived and read-only chats are left out. `POST /share/jam` only sends to IDs that appear in a destination listing.

## Config reference

| Key | Default | Notes |
|---|---|---|
| `companionToken` | (required) | Bearer token the TVs send. At least 16 characters. |
| `server.host` / `server.port` | `0.0.0.0` / `8787` | Bind address. |
| `statePath` | `state.json` next to the package | Relative paths resolve against the config file's directory. |
| `spotify.clientId` | | Your Spotify app's client ID. |
| `spotify.redirectUri` | `http://127.0.0.1:8888/callback` | Must be a loopback `http://127.0.0.1:<port>/...` URL that is registered in the Spotify app. |
| `spotify.recentCacheSeconds` | `300` | Cache time for recent playlists. |
| `beeper.baseUrl` | `http://127.0.0.1:23373` | Beeper Desktop API base URL. |
| `beeper.token` | | Beeper Desktop API token. |
| `beeper.timeoutSeconds` | `10` | |
| `beeper.matchScanLimit` | `200` | How many recent chats are scanned (one request, max 200) to resolve pinned `match` rules. |
| `ha.url`, `ha.token`, `ha.jamLinkEntity` | empty | Optional Home Assistant source for `{jam_link}`, e.g. `input_text.spotify_jam_link`. |
| `share.template` | `Spotify Jam in the {room}: {jam_link}` | Message template. |
| `share.partyTemplate` | `Add songs to the {room} queue: {link}` | Message for a Music Assistant Party link (`{room}`, `{link}`). |
| `share.defaultRoom` | `living room` | Used when the request has no `room`. |
| `share.pinned` | `[]` | Pinned destinations, listed first in config order (see below). |

A pinned entry looks like this:

```json
{
  "name": "#general",
  "network": "Discord",
  "serverLabel": "Neighborhood Music Club",
  "chatId": "<beeper chat id>",
  "match": { "titleContains": "general", "network": "discord" }
}
```

- `name` and `network` are what the TV shows. If you set `serverLabel`, it is appended to the network, as in `Discord · Neighborhood Music Club`.
- Provide `chatId`, or a `match` rule, or both. A `chatId` wins unless it is empty or starts with `REPLACE`.
- `match` is resolved against the most recent `beeper.matchScanLimit` chats. `titleContains` is a case-insensitive substring of the chat title. `network` is compared case- and punctuation-insensitively. Both conditions must hold, and the first match wins.
- A pinned entry that can't be resolved is left out of the listing, and a chat that is pinned is not repeated in the recent list.
- Use a specific `titleContains`: many Discord servers have a `#general`. Setting `chatId` is the most reliable option.

## Tests

```
python -m unittest discover -s companion/tests -t .
```

All Spotify, Beeper and Home Assistant HTTP calls are faked. No network access is needed.
