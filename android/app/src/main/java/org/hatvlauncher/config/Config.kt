package org.hatvlauncher.config

import android.content.Context
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Everything room-specific lives in one JSON file so the same APK runs on every TV.
 *
 * Load order: files/config.json (pushed by scripts/deploy.py) -> assets/default-config.json.
 * The repo's config/ example files (common.example.json and friends) show every key; docs/configuration.md describes them.
 */
data class Config(
    val room: String,
    val displayName: String,
    val ha: HaConfig?,
    val plex: PlexConfig?,
    val immich: ImmichConfig?,
    val arcadeUrl: String?,
    val weatherEntity: String?,
    val launch: List<Tile>,
    val scenes: List<Tile>,
    val spotify: List<Tile>,
    val youtube: List<Tile>,
    val extraRows: List<Row>,
    val screensaver: ScreensaverConfig,
    val keyRemaps: Map<Int, Action>,
    val appRedirects: Map<String, Action>,
    val hijackHomePackages: List<String>,
    val background: String,
    /** Synthetic artwork and data so the launcher looks complete before anything is connected. */
    val demo: Boolean,
    val assistant: AssistantConfig?,
    val raw: JSONObject,
) {
    companion object {
        private const val TAG = "Config"

        fun file(context: Context) = File(context.getExternalFilesDir(null), "config.json")

        fun load(context: Context): Config {
            val candidates = listOfNotNull(
                file(context).takeIf { it.exists() },
                File(context.filesDir, "config.json").takeIf { it.exists() },
            )
            for (f in candidates) {
                try {
                    return parse(JSONObject(f.readText()))
                } catch (e: Exception) {
                    Log.e(TAG, "Bad config at $f, falling back", e)
                }
            }
            val text = context.assets.open("default-config.json").bufferedReader().use { it.readText() }
            return parse(JSONObject(text))
        }

        fun parse(o: JSONObject): Config {
            val ha = o.optJSONObject("homeAssistant")?.let {
                HaConfig(it.optString("url").trimEnd('/'), it.optString("token"))
            }?.takeIf { it.url.isNotBlank() && it.token.isNotBlank() }
            val plex = o.optJSONObject("plex")?.let {
                PlexConfig(it.optString("url").trimEnd('/'), it.optString("token"), it.optString("machineId").ifBlank { null })
            }?.takeIf { it.url.isNotBlank() }
            val immich = o.optJSONObject("immich")?.let {
                ImmichConfig(it.optString("url").trimEnd('/'), it.optString("apiKey"), it.optJSONArray("albumIds").strings())
            }?.takeIf { it.url.isNotBlank() && it.apiKey.isNotBlank() }

            val keyRemaps = mutableMapOf<Int, Action>()
            o.optJSONObject("keyRemaps")?.let { m ->
                m.keys().forEach { k ->
                    val code = keyCodeFrom(k)
                    if (code != null) Action.parse(m.optJSONObject(k))?.let { keyRemaps[code] = it }
                }
            }
            val redirects = mutableMapOf<String, Action>()
            o.optJSONObject("appRedirects")?.let { m ->
                m.keys().forEach { k -> Action.parse(m.optJSONObject(k))?.let { redirects[k] = it } }
            }

            return Config(
                room = o.optString("room", "tv"),
                displayName = o.optString("displayName", "TV"),
                ha = ha,
                plex = plex,
                immich = immich,
                arcadeUrl = o.optString("arcadeUrl").trimEnd('/').ifBlank { null },
                weatherEntity = o.optString("weatherEntity").ifBlank { null },
                launch = Tile.list(o.optJSONArray("launch")),
                scenes = Tile.list(o.optJSONArray("scenes")),
                spotify = Tile.list(o.optJSONArray("spotify")),
                youtube = Tile.list(o.optJSONArray("youtube")),
                extraRows = (0 until (o.optJSONArray("extraRows")?.length() ?: 0)).mapNotNull { i ->
                    o.optJSONArray("extraRows")?.optJSONObject(i)?.let { Row(it.optString("title"), Tile.list(it.optJSONArray("tiles"))) }
                },
                screensaver = ScreensaverConfig.parse(o.optJSONObject("screensaver") ?: JSONObject()),
                keyRemaps = keyRemaps,
                appRedirects = redirects,
                hijackHomePackages = o.optJSONArray("hijackHomePackages").strings(),
                background = o.optString("background", "auto"),
                demo = o.optBoolean("demo", false),
                assistant = AssistantConfig.parse(o.optJSONObject("assistant")),
                raw = o,
            )
        }

        /** Accepts "KEYCODE_PROG_RED", "PROG_RED" or a raw number like "301". */
        fun keyCodeFrom(k: String): Int? {
            k.toIntOrNull()?.let { return it }
            val name = if (k.startsWith("KEYCODE_")) k else "KEYCODE_$k"
            val code = android.view.KeyEvent.keyCodeFromString(name)
            return if (code == android.view.KeyEvent.KEYCODE_UNKNOWN) null else code
        }
    }
}

data class HaConfig(val url: String, val token: String)
data class PlexConfig(val url: String, val token: String, val machineId: String?)
data class ImmichConfig(val url: String, val apiKey: String, val albumIds: List<String>)
data class Row(val title: String, val tiles: List<Tile>)

/**
 * A chat assistant behind any OpenAI-compatible Chat Completions endpoint. Built for a Hermes agent's
 * API server (https://github.com/NousResearch/hermes-agent, `http://<host>:8642/v1`, model
 * `hermes-agent`), but anything that speaks `POST <url>/chat/completions` works.
 */
data class AssistantConfig(
    val name: String,
    /** Base URL up to and including the version segment, e.g. http://hermes.local:8642/v1 */
    val url: String,
    val apiKey: String,
    val model: String,
    /** Optional system prompt; Hermes already has its own persona, so it is empty by default. */
    val systemPrompt: String?,
    /** Extra request headers, e.g. {"X-Hermes-Session-Id": "living-room-tv"} to keep one Hermes session. */
    val headers: Map<String, String>,
    /** Shown as quick prompts under the input. */
    val suggestions: List<String>,
    /** Optional avatar image (http(s) URL or asset://...). */
    val avatar: String?,
    val timeoutSeconds: Int,
) {
    companion object {
        fun parse(o: JSONObject?): AssistantConfig? {
            o ?: return null
            if (!o.optBoolean("enabled", true)) return null
            val url = o.optString("url").trimEnd('/').ifBlank { return null }
            val headers = mutableMapOf<String, String>()
            o.optJSONObject("headers")?.let { h -> h.keys().forEach { k -> headers[k] = h.optString(k) } }
            return AssistantConfig(
                name = o.optString("name").ifBlank { "Assistant" },
                url = url,
                apiKey = o.optString("apiKey"),
                model = o.optString("model").ifBlank { "hermes-agent" },
                systemPrompt = o.optString("systemPrompt").ifBlank { null },
                headers = headers,
                suggestions = o.optJSONArray("suggestions").strings(),
                avatar = o.optString("avatar").ifBlank { null },
                timeoutSeconds = o.optInt("timeoutSeconds", 120).coerceIn(10, 600),
            )
        }
    }
}

data class Tile(
    val label: String,
    val subtitle: String?,
    val icon: String?,
    val image: String?,
    val color: String?,
    val action: Action,
    val longPress: Action?,
    /** Optional HA entity read a few seconds after the action, e.g. a script's status text. */
    val statusEntity: String? = null,
) {
    companion object {
        fun parse(o: JSONObject): Tile? {
            val action = Action.parse(o.optJSONObject("action") ?: o) ?: return null
            return Tile(
                label = o.optString("label"),
                subtitle = o.optString("subtitle").ifBlank { null },
                icon = o.optString("icon").ifBlank { null },
                image = o.optString("image").ifBlank { null },
                color = o.optString("color").ifBlank { null },
                action = action,
                longPress = o.optJSONObject("longPress")?.let { Action.parse(it) },
                statusEntity = o.optString("statusEntity").ifBlank { null },
            )
        }

        fun list(a: JSONArray?): List<Tile> =
            (0 until (a?.length() ?: 0)).mapNotNull { a?.optJSONObject(it)?.let(::parse) }
    }
}

/** What a tile, a remote button or a Home Assistant command does. */
sealed class Action {
    /** Launch the first installed package from [packages]. */
    data class App(val packages: List<String>) : Action()

    /** Open a URI, preferring the first installed package in [packages]; falls back to just launching that app. */
    data class DeepLink(val uri: String, val packages: List<String>) : Action()

    /**
     * Switch the TV to an HDMI input. Works natively on Fire TV Edition / Google TV televisions that
     * expose inputs through the TV Input Framework. On a streaming box (no TIF inputs) [fallback]
     * runs instead, e.g. a Home Assistant script that sends IR/CEC to the TV.
     * [before] runs first either way (wake a console, etc).
     */
    data class Hdmi(val port: Int?, val inputId: String?, val before: Action?, val fallback: Action?) : Action()

    /** Call a Home Assistant service. */
    data class Ha(val service: String, val data: JSONObject) : Action()

    /** Start the screensaver now, optionally in a specific mode. */
    data class Screensaver(val mode: String?) : Action()

    /** Built-ins: home, settings, tv_settings, diagnostics, reload, stock_home, jam, assistant, screensaver_stop. */
    data class Builtin(val name: String) : Action()

    /** Several actions in order. */
    data class Sequence(val steps: List<Action>) : Action()

    companion object {
        fun parse(o: JSONObject?): Action? {
            o ?: return null
            return when (o.optString("type")) {
                "app" -> App(o.optJSONArray("packages").strings().ifEmpty { listOf(o.optString("package")) })
                "deeplink" -> DeepLink(o.optString("uri"), o.optJSONArray("packages").strings().ifEmpty {
                    listOfNotNull(o.optString("package").ifBlank { null })
                })
                "hdmi" -> Hdmi(
                    port = if (o.has("port")) o.optInt("port") else null,
                    inputId = o.optString("inputId").ifBlank { null },
                    before = parse(o.optJSONObject("before")),
                    fallback = parse(o.optJSONObject("fallback")),
                )
                "ha" -> Ha(o.optString("service"), o.optJSONObject("data") ?: JSONObject())
                "script" -> Ha("script.turn_on", JSONObject().put("entity_id", o.optString("entity")))
                "screensaver" -> Screensaver(o.optString("mode").ifBlank { null })
                "builtin" -> Builtin(o.optString("name"))
                "sequence" -> Sequence((0 until (o.optJSONArray("steps")?.length() ?: 0)).mapNotNull {
                    parse(o.optJSONArray("steps")?.optJSONObject(it))
                })
                else -> null
            }
        }
    }
}

data class ScreensaverConfig(
    val idleMinutes: Int,
    val defaultMode: String?,
    val haModeEntity: String?,
    val clipMinutes: Int,
    val showClock: Boolean,
    val dim: Float,
    val modes: List<ScreensaverMode>,
    /** Plex labels never shown by the screensaver (default ["restricted"]). */
    val excludeLabels: List<String>,
    /**
     * When true, Home Assistant may lift [excludeLabels] by turning [restrictedEntity] on.
     * When false, the exclusion is fixed and HA can't change it.
     */
    val restrictedHaControl: Boolean,
    val restrictedEntity: String?,
) {
    fun mode(idOrLabel: String?): ScreensaverMode? {
        if (idOrLabel.isNullOrBlank()) return null
        return modes.firstOrNull { it.id.equals(idOrLabel, true) || it.label.equals(idOrLabel, true) }
    }

    /**
     * Mode to start when the full-screen visualizer gives up after a stretch with no music.
     * A "visualizer" screensaver would just show the same idle picture, so it goes straight to its
     * fallback; with no usable fallback there is nothing better to show and this returns null.
     */
    fun afterIdleVisualizer(chosen: ScreensaverMode): ScreensaverMode? {
        if (chosen.type != "visualizer") return chosen
        return mode(chosen.params.optString("fallback"))?.takeIf { it.type != "visualizer" }
    }

    companion object {
        fun parse(o: JSONObject) = ScreensaverConfig(
            idleMinutes = o.optInt("idleMinutes", 5),
            defaultMode = o.optString("defaultMode").ifBlank { null },
            haModeEntity = o.optString("haModeEntity").ifBlank { null },
            clipMinutes = o.optInt("clipMinutes", 6),
            showClock = o.optBoolean("showClock", true),
            dim = o.optDouble("dim", 0.0).toFloat(),
            modes = (0 until (o.optJSONArray("modes")?.length() ?: 0)).mapNotNull {
                o.optJSONArray("modes")?.optJSONObject(it)?.let(ScreensaverMode::parse)
            }.ifEmpty { listOf(ScreensaverMode("ambient", "Ambient", "web", JSONObject().put("url", "asset://aurora.html"))) },
            excludeLabels = o.optJSONObject("restricted")?.optJSONArray("excludeLabels")?.strings() ?: listOf("restricted"),
            restrictedHaControl = o.optJSONObject("restricted")?.optBoolean("haControl", false) ?: false,
            restrictedEntity = o.optJSONObject("restricted")?.optString("haEntity")?.ifBlank { null },
        )
    }
}

/**
 * type:
 *  - "plex":   {section, genre?, collection?, label?, watched: watched|unwatched|any, kind: episodes|movies, maxTitles}
 *  - "arcade": {playlist?}            -> Arcade-Relay's /screensaver/playlist (480p transcodes)
 *  - "immich": {albumIds?, videos: true|false, seconds}
 *  - "files":  {folder?, urls?, shuffle?, seconds} -> your own images/videos: a folder in the app's storage
 *              (default "screensaver", push with adb) and/or a list of http(s) / asset:// URLs
 *  - "web":    {url}                  -> any page/script; asset://name.html for bundled ones
 *  - "youtube": {video, sound?, randomStart?} -> one YouTube video looped full-screen (id or URL; muted by default)
 *  - "visualizer": {fallback?}        -> the room's visualizer; optional fallback mode id if it is idle or unreachable
 *  - "mix":    {modes: [ids]}         -> rotates through other modes
 */
data class ScreensaverMode(val id: String, val label: String, val type: String, val params: JSONObject) {
    companion object {
        fun parse(o: JSONObject) = ScreensaverMode(
            id = o.optString("id"),
            label = o.optString("label", o.optString("id")),
            type = o.optString("type"),
            params = o,
        )
    }
}

fun JSONArray?.strings(): List<String> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optString(it).ifBlank { null } }
