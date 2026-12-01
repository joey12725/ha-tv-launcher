package org.hatvlauncher.config

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
import org.json.JSONObject

/**
 * Choices made on the TV's own Settings page. They sit on top of config.json: anything the
 * viewer hasn't touched falls back to the config value, so a fresh deploy still sets sane defaults.
 */
class Settings(context: Context, private val config: () -> Config) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    /** Bumps on every change so Compose screens can recompose. */
    val version = MutableStateFlow(0)

    enum class ShowClip(val label: String) {
        PREVIOUS("Previous episode"),
        CURRENT("Current episode"),
        SEASON_PREMIERE("First episode of the season"),
        SERIES_PREMIERE("First episode of the series"),
        OFF("Off (still only)"),
    }

    enum class MovieClip(val label: String) { TRAILER("Trailer"), MOVIE("The movie itself"), OFF("Off (still only)") }

    private val hero get() = config().raw.optJSONObject("hero") ?: JSONObject()

    var autoplay: Boolean
        get() = prefs.getBoolean("autoplay", hero.optBoolean("autoplay", true))
        set(v) = put { putBoolean("autoplay", v) }

    var previewSound: Boolean
        get() = prefs.getBoolean("previewSound", hero.optBoolean("sound", false))
        set(v) = put { putBoolean("previewSound", v) }

    var showClip: ShowClip
        get() = enumOr(prefs.getString("showClip", null) ?: hero.optString("showClip"), ShowClip.PREVIOUS)
        set(v) = put { putString("showClip", v.name) }

    var movieClip: MovieClip
        get() = enumOr(prefs.getString("movieClip", null) ?: hero.optString("movieClip"), MovieClip.TRAILER)
        set(v) = put { putString("movieClip", v.name) }

    /** Seconds of motion before settling on the 16:9 still; 0 = never settle. */
    var stillAfterSeconds: Int
        get() = prefs.getInt("stillAfter", hero.optInt("stillAfterSeconds", 30))
        set(v) = put { putInt("stillAfter", v) }

    /** Mode the Screensaver button (and idle timeout) uses unless Home Assistant overrides it. */
    var screensaverMode: String?
        get() = prefs.getString("screensaverMode", null) ?: config().screensaver.defaultMode
        set(v) = put { putString("screensaverMode", v) }

    var idleMinutes: Int
        get() = prefs.getInt("idleMinutes", config().screensaver.idleMinutes)
        set(v) = put { putInt("idleMinutes", v) }

    /** Minutes the full-screen visualizer waits with no music before starting the screensaver; 0 = never. */
    var visualizerIdleMinutes: Int
        get() = prefs.getInt("visualizerIdleMinutes", org.hatvlauncher.visualizer.VisualizerConfig.read(config()).screensaverAfterMinutes)
        set(v) = put { putInt("visualizerIdleMinutes", v) }

    /** After the visualizer handed over to the screensaver, music starting brings the visualizer back. */
    var visualizerReturnOnMusic: Boolean
        get() = prefs.getBoolean("visualizerReturnOnMusic", org.hatvlauncher.visualizer.VisualizerConfig.read(config()).returnOnMusic)
        set(v) = put { putBoolean("visualizerReturnOnMusic", v) }

    /** Local restricted-titles choice; only offered when config allows HA/viewer control. */
    var allowRestrictedLocal: Boolean
        get() = prefs.getBoolean("allowRestricted", false)
        set(v) = put { putBoolean("allowRestricted", v) }

    /** Config launch tiles the viewer switched off on the TV (by label). */
    var hiddenLaunch: Set<String>
        get() = prefs.getStringSet("hiddenLaunch", emptySet()) ?: emptySet()
        set(v) = put { putStringSet("hiddenLaunch", v) }

    /** Extra installed apps the viewer added to the Apps row, in order. */
    var extraApps: List<String>
        get() = prefs.getString("extraApps", null)?.let { s -> JSONArray(s).let { a -> (0 until a.length()).map(a::getString) } }
            ?: emptyList()
        set(v) = put { putString("extraApps", JSONArray(v).toString()) }

    /** Destination id to list first in the Jam picker (null = config's pinned order). */
    var jamFirst: String?
        get() = prefs.getString("jamFirst", null)
        set(v) = put { putString("jamFirst", v) }

    /** Link type last sent from the Jam picker ("spotify" or "music_assistant"); focused first next time. */
    var shareKind: String
        get() = prefs.getString("shareKind", null) ?: "spotify"
        set(v) = put { putString("shareKind", v) }

    private inline fun <reified E : Enum<E>> enumOr(name: String?, fallback: E): E =
        enumValues<E>().firstOrNull { it.name.equals(name, true) } ?: fallback

    private fun put(edit: android.content.SharedPreferences.Editor.() -> Unit) {
        prefs.edit().apply(edit).apply()
        version.value++
    }
}
