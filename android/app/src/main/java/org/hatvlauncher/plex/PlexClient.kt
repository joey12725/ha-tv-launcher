package org.hatvlauncher.plex

import android.net.Uri
import android.util.Log
import org.hatvlauncher.App
import org.hatvlauncher.config.PlexConfig
import org.hatvlauncher.screensaver.PlayItem
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject

/**
 * Read-only Plex access. Nothing here scrobbles, marks watched or opens a playback session:
 * screensaver video is fetched straight from the part file, so watch state is never touched.
 */
class PlexClient(private val app: App) {
    data class Item(
        val ratingKey: String,
        val type: String,
        val title: String,
        val subtitle: String,
        val thumb: String?,
        val art: String?,
        /** Title-treatment logo (transparent PNG) for the show or movie, drawn over [art] on the card. */
        val logo: String?,
        val progress: Float,
        val remainingMin: Int,
        val showKey: String?,
        val seasonIndex: Int,
        val episodeIndex: Int,
    ) {
        val isEpisode get() = type == "episode"
    }

    /** What the cinema hero shows for an item: a muted clip (optional) that settles on a 16:9 still. */
    data class Hero(val videoUrl: String?, val startMs: Long, val stillUrl: String?, val label: String)

    private val cfg: PlexConfig? get() = app.config.plex
    @Volatile private var machineId: String? = null

    private fun get(path: String): JSONObject? {
        val c = cfg ?: return null
        val sep = if ('?' in path) '&' else '?'
        val req = Request.Builder()
            .url("${c.url}$path${sep}X-Plex-Token=${Uri.encode(c.token)}")
            .header("Accept", "application/json")
            .header("X-Plex-Product", "TV Launcher")
            .header("X-Plex-Client-Identifier", "ha-tv-launcher-${app.config.room}")
            .build()
        return try {
            app.http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) { Log.w(TAG, "$path -> ${r.code}"); null }
                else JSONObject(r.body!!.string()).optJSONObject("MediaContainer")
            }
        } catch (e: Exception) {
            Log.w(TAG, "$path failed", e); null
        }
    }

    /** [fit] keeps the whole image inside w x h as a transparent PNG (title logos); otherwise it fills (crops). */
    fun imageUrl(path: String?, w: Int, h: Int, fit: Boolean = false): String? {
        if (path != null && path.startsWith("asset://")) return "file:///android_asset/" + path.removePrefix("asset://")
        val c = cfg ?: return null
        if (path.isNullOrBlank()) return null
        val mode = if (fit) "format=png" else "minSize=1&upscale=1"
        return "${c.url}/photo/:/transcode?width=$w&height=$h&$mode&url=${Uri.encode(path)}" +
            "&X-Plex-Token=${Uri.encode(c.token)}"
    }

    fun machineId(): String? {
        machineId?.let { return it }
        cfg?.machineId?.let { machineId = it; return it }
        return get("/identity")?.optString("machineIdentifier")?.ifBlank { null }?.also { machineId = it }
    }

    /** The URI the Plex Android/TV app accepts to open an item's detail page. */
    fun deepLink(ratingKey: String): String? =
        machineId()?.let { "plex://server://$it/com.plexapp.plugins.library/library/metadata/$ratingKey" }

    fun continueWatching(limit: Int = 20): List<Item> {
        if (cfg == null) return if (app.config.demo) org.hatvlauncher.demo.DemoData.continueWatching().take(limit) else emptyList()
        val mc = get("/hubs/continueWatching/items?count=$limit&includeImages=1") ?: get("/library/onDeck?includeImages=1") ?: return emptyList()
        return mc.optJSONArray("Metadata").objects().map { m ->
            val isEp = m.optString("type") == "episode"
            val dur = m.optLong("duration", 0)
            val offset = m.optLong("viewOffset", 0)
            // Image entries already point at the show (for episodes) or the movie.
            val images = m.optJSONArray("Image").objects().associate { it.optString("type") to it.optString("url") }
            val showKey = m.optString("grandparentRatingKey").ifBlank { null }
            Item(
                ratingKey = m.optString("ratingKey"),
                type = m.optString("type"),
                title = if (isEp) m.optString("grandparentTitle") else m.optString("title"),
                subtitle = if (isEp) "Season ${m.optInt("parentIndex")} · Episode ${m.optInt("index")} · ${m.optString("title")}"
                else listOf(m.optString("year"), "Movie").filter { it.isNotBlank() }.joinToString(" · "),
                // 16:9 images only: episode screenshot or background art, never the vertical poster.
                thumb = if (isEp) m.optString("thumb").ifBlank { m.optString("grandparentArt") } else m.optString("art").ifBlank { m.optString("thumb") },
                art = images["background"]?.ifBlank { null }
                    ?: (if (isEp) m.optString("grandparentArt") else m.optString("art")).ifBlank { null },
                logo = images["clearLogo"]?.ifBlank { null },
                progress = if (dur > 0) (offset.toFloat() / dur).coerceIn(0f, 1f) else 0f,
                remainingMin = if (dur > 0) ((dur - offset) / 60_000).toInt() else 0,
                showKey = showKey,
                seasonIndex = m.optInt("parentIndex"),
                episodeIndex = m.optInt("index"),
            )
        }.take(limit)
    }

    /**
     * Screensaver source. params:
     *   section     "TV Shows" | "2"
     *   genre / collection / label   title to filter on (optional)
     *   watched     "watched" (default) | "unwatched" | "any"
     *   titleContains  title substring (e.g. "Christmas")
     *   maxTitles   how many shows/movies to sample (default 30)
     */
    fun screensaverItems(params: JSONObject, excludeLabels: List<String>): List<PlayItem> {
        val c = cfg ?: return emptyList()
        val sections = get("/library/sections")?.optJSONArray("Directory").objects()
        val want = params.optString("section", "TV Shows")
        val section = sections.firstOrNull { it.optString("key") == want || it.optString("title").equals(want, true) }
            ?: return emptyList()
        val key = section.optString("key")
        val isShow = section.optString("type") == "show"

        var listPath = "/library/sections/$key/all"
        for (filter in listOf("genre", "collection", "label")) {
            val title = params.optString(filter).ifBlank { null } ?: continue
            val dir = get("/library/sections/$key/$filter")?.optJSONArray("Directory").objects()
                .firstOrNull { it.optString("title").equals(title, true) } ?: return emptyList()
            listPath = dir.optString("fastKey").ifBlank { "/library/sections/$key/all?$filter=${dir.optString("key")}" }
            break
        }
        params.optString("titleContains").ifBlank { null }?.let { q ->
            listPath += (if ('?' in listPath) "&" else "?") + "title=" + Uri.encode(q)
        }
        // Titles carrying an excluded label (config screensaver.restricted, optionally HA-controlled) are skipped.
        val excluded = mutableSetOf<String>()
        if (excludeLabels.isNotEmpty()) {
            val labels = get("/library/sections/$key/label")?.optJSONArray("Directory").objects()
            labels.filter { l -> excludeLabels.any { it.equals(l.optString("title"), true) } }.forEach { l ->
                val path = l.optString("fastKey").ifBlank { "/library/sections/$key/all?label=${l.optString("key")}" }
                get(path)?.optJSONArray("Metadata").objects().forEach { excluded += it.optString("ratingKey") }
            }
        }
        val watched = params.optString("watched", "watched")
        val maxTitles = params.optInt("maxTitles", 30)
        val titles = get(listPath)?.optJSONArray("Metadata").objects()
            .filter { it.optString("ratingKey") !in excluded }
            .shuffled().take(maxTitles)

        val leaves = if (isShow) titles.flatMap { show ->
            get("/library/metadata/${show.optString("ratingKey")}/allLeaves")?.optJSONArray("Metadata").objects()
        } else titles

        return leaves.filter {
            when (watched) {
                "watched" -> it.optInt("viewCount", 0) > 0
                "unwatched" -> it.optInt("viewCount", 0) == 0
                else -> true
            }
        }.filter {
            it.optString("ratingKey") !in excluded && it.optString("grandparentRatingKey") !in excluded
        }.mapNotNull { m ->
            val part = m.optJSONArray("Media").objects().firstOrNull()?.optJSONArray("Part").objects().firstOrNull()
                ?: return@mapNotNull null
            val partKey = part.optString("key").ifBlank { return@mapNotNull null }
            val title = if (m.optString("type") == "episode")
                "${m.optString("grandparentTitle")} · S${m.optInt("parentIndex")}E${m.optInt("index")}"
            else m.optString("title")
            PlayItem(
                url = "${c.url}$partKey?X-Plex-Token=${Uri.encode(c.token)}",
                title = title,
                durationMs = m.optLong("duration", 0),
                isVideo = true,
            )
        }.shuffled()
    }

    private fun partUrl(m: JSONObject?): String? {
        val c = cfg ?: return null
        val part = m?.optJSONArray("Media").objects().firstOrNull()?.optJSONArray("Part").objects().firstOrNull() ?: return null
        val key = part.optString("key").ifBlank { return null }
        return if (key.startsWith("http")) key else "${c.url}$key?X-Plex-Token=${Uri.encode(c.token)}"
    }

    private fun metadata(key: String): JSONObject? = get("/library/metadata/$key")?.optJSONArray("Metadata").objects().firstOrNull()

    /**
     * Picks the hero clip per the TV settings. Shows: previous / current / season premiere / series premiere
     * episode (previous avoids spoilers; the first episode falls back to itself). Movies: trailer from Plex
     * extras, or the movie itself. Reads only — nothing is marked played.
     */
    fun hero(item: Item, settings: org.hatvlauncher.config.Settings): Hero {
        val still = imageUrl(item.art ?: item.thumb, 1920, 1080)
        if (!settings.autoplay || cfg == null) return Hero(null, 0, still, "Still")
        return try {
            if (item.isEpisode) episodeHero(item, settings.showClip, still) else movieHero(item, settings.movieClip, still)
        } catch (e: Exception) {
            Log.w(TAG, "hero lookup failed", e); Hero(null, 0, still, "Still")
        }
    }

    private fun episodeHero(item: Item, mode: org.hatvlauncher.config.Settings.ShowClip, still: String?): Hero {
        if (mode == org.hatvlauncher.config.Settings.ShowClip.OFF) return Hero(null, 0, still, "Still")
        val leaves = item.showKey?.let { get("/library/metadata/$it/allLeaves")?.optJSONArray("Metadata").objects() }
            .orEmpty().sortedWith(compareBy({ it.optInt("parentIndex") }, { it.optInt("index") }))
        val regular = leaves.filter { it.optInt("parentIndex") > 0 }.ifEmpty { leaves }
        val at = regular.indexOfFirst { it.optString("ratingKey") == item.ratingKey }
        val (pick, label) = when (mode) {
            org.hatvlauncher.config.Settings.ShowClip.PREVIOUS ->
                if (at > 0) regular[at - 1] to "previous episode" else regular.getOrNull(at) to "first episode, nothing earlier"
            org.hatvlauncher.config.Settings.ShowClip.CURRENT -> regular.getOrNull(at) to "this episode"
            org.hatvlauncher.config.Settings.ShowClip.SEASON_PREMIERE ->
                regular.firstOrNull { it.optInt("parentIndex") == item.seasonIndex } to "season premiere"
            else -> regular.firstOrNull() to "series premiere"
        }
        pick ?: return Hero(null, 0, still, "Still")
        val full = metadata(pick.optString("ratingKey")) ?: pick
        val url = partUrl(full) ?: return Hero(null, 0, still, "Still")
        val dur = full.optLong("duration", 0)
        val start = if (dur > 0) (dur * (0.2 + Math.random() * 0.4)).toLong() else 0L
        return Hero(url, start, still, "S${pick.optInt("parentIndex")} E${pick.optInt("index")} · $label")
    }

    private fun movieHero(item: Item, mode: org.hatvlauncher.config.Settings.MovieClip, still: String?): Hero {
        when (mode) {
            org.hatvlauncher.config.Settings.MovieClip.OFF -> return Hero(null, 0, still, "Still")
            org.hatvlauncher.config.Settings.MovieClip.TRAILER -> {
                val trailer = get("/library/metadata/${item.ratingKey}/extras")?.optJSONArray("Metadata").objects()
                    .firstOrNull { it.optInt("extraType") == 1 || it.optString("subtype") == "trailer" }
                val url = partUrl(trailer) ?: return Hero(null, 0, still, "Still · no trailer")
                return Hero(url, 0, still, "Trailer")
            }
            org.hatvlauncher.config.Settings.MovieClip.MOVIE -> {
                val full = metadata(item.ratingKey)
                val url = partUrl(full) ?: return Hero(null, 0, still, "Still")
                val dur = full?.optLong("duration", 0) ?: 0
                return Hero(url, (dur * (0.1 + Math.random() * 0.3)).toLong(), still, "From the movie")
            }
        }
    }

    companion object {
        private const val TAG = "Plex"
    }
}

fun JSONArray?.objects(): List<JSONObject> =
    if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }
