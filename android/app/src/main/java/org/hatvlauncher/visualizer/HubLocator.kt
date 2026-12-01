package org.hatvlauncher.visualizer

import android.content.Context
import android.util.Log
import org.hatvlauncher.App
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.util.concurrent.TimeUnit

sealed class LocateResult {
    data class Found(val base: String) : LocateResult()
    data object None : LocateResult()
    data object ProtocolTooNew : LocateResult()
}

/**
 * Section 1. Tries the open command, the remembered hub and config first; only when none of
 * them answers does it read Home Assistant, then try its hub and the fallback. A candidate
 * counts only when GET /tv/info says service tv-visualizer and its min_protocol is one this
 * client can speak. Blocking; call off the main thread.
 */
class HubLocator(private val app: App) {
    private val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val http = app.http.newBuilder()
        .connectTimeout(2, TimeUnit.SECONDS)
        .readTimeout(2, TimeUnit.SECONDS)
        .callTimeout(3, TimeUnit.SECONDS)
        .build()

    fun locate(openHub: String?): LocateResult {
        val viz = VisualizerConfig.read(app.config)
        val remembered = prefs.getString(KEY_HUB, null)
        val tried = HashSet<String>()
        var tooNew = false
        fun firstAnswering(candidates: List<String>): String? {
            for (base in candidates) {
                if (!tried.add(base)) continue
                when (probe(base)) {
                    Probe.OK -> {
                        prefs.edit().putString(KEY_HUB, base).apply()
                        Log.i(TAG, "hub $base")
                        return base
                    }
                    Probe.TOO_NEW -> tooNew = true
                    Probe.NO -> Unit
                }
            }
            return null
        }
        // What the TV already knows first; Home Assistant (seconds on a busy Pi) only if none answers.
        firstAnswering(knownHubCandidates(remembered, openHub, viz.hubUrl))?.let { return LocateResult.Found(it) }
        val (haState, haUrl) = readHa()
        firstAnswering(hubCandidates(remembered, openHub, viz.hubUrl, haState, haUrl))?.let { return LocateResult.Found(it) }
        return if (tooNew) LocateResult.ProtocolTooNew else LocateResult.None
    }

    private fun readHa(): Pair<String?, String?> {
        val entity = try {
            app.ha.fetchEntity(HUB_ENTITY)
        } catch (_: Exception) {
            null
        } ?: return null to null
        val state = entity.optString("state").ifBlank { null }
        val url = entity.optJSONObject("attributes")?.optString("url")?.ifBlank { null }
        return state to url
    }

    private fun probe(base: String): Probe {
        return try {
            val response = http.newCall(
                Request.Builder().url(infoUrl(base)).header("User-Agent", "tv-visualizer/0.1").build()
            ).execute()
            response.use { r ->
                if (!r.isSuccessful) return Probe.NO
                val body = r.body?.string().orEmpty()
                val o = JSONObject(body)
                val min = if (o.has("min_protocol")) o.optInt("min_protocol") else 1
                val service = o.optString("service")
                if (service == "tv-visualizer" && min > CLIENT_PROTOCOL) Probe.TOO_NEW
                else if (acceptsHub(service, min)) Probe.OK
                else Probe.NO
            }
        } catch (_: Exception) {
            Probe.NO
        }
    }

    private enum class Probe { OK, NO, TOO_NEW }

    companion object {
        private const val TAG = "Visualizer"
        const val PREFS = "visualizer"
        const val KEY_HUB = "hub"
        const val KEY_SHOWING_ENTITY = "showing_entity"
        const val HUB_ENTITY = "sensor.tv_visualizer_hub"
    }
}
