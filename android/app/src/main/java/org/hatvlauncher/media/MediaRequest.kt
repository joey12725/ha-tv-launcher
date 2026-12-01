package org.hatvlauncher.media

import org.hatvlauncher.App
import org.json.JSONObject

/**
 * One "play this file" request, from a Home Assistant event or an ADB broadcast.
 *
 *   url      http(s)://...                       streamed as-is
 *            /local/morning.mp3                  relative to Home Assistant
 *            media-source://media_source/...     resolved (signed) through Home Assistant
 *   media    alias of url; may also be HA's media-selector object {media_content_id, ...}
 *   kind     audio | video | auto (default; decided by the tracks actually in the file)
 *   title, subtitle, text, image                 shown on screen (text scrolls along with playback)
 *   volume   0..1 player volume
 *   cleanup  true = delete the media-source file from Home Assistant once it's finished/stopped
 *   loop     true = repeat until stopped
 */
data class MediaRequest(
    val source: String,
    val kind: String,
    val title: String?,
    val subtitle: String?,
    val text: String?,
    val image: String?,
    val volume: Float?,
    val cleanup: Boolean,
    val loop: Boolean,
    /** Big uploads arrive as consecutive byte slices (HA caps uploads at 10 MB); played as one stream. */
    val parts: List<String> = emptyList(),
    /** Byte size of each part, when the sender knows them (saves a probe per part). */
    val partSizes: List<Long> = emptyList(),
) {
    val isMediaSource get() = source.startsWith("media-source://")

    /** A title even when none was given: the file name without extension. */
    val displayTitle: String
        get() = title?.takeIf { it.isNotBlank() } ?: source.substringBefore('?').trimEnd('/')
            .substringAfterLast('/').substringBeforeLast('.').replace(Regex("^tvl-\\d+-"), "")
            .replace('_', ' ').replace('-', ' ').ifBlank { "Now playing" }

    fun toJson(): JSONObject = JSONObject().put("url", source).put("kind", kind).put("title", title)
        .put("subtitle", subtitle).put("text", text).put("image", image).put("volume", volume?.toDouble())
        .put("cleanup", cleanup).put("loop", loop).put("parts", org.json.JSONArray(parts)).put("part_sizes", org.json.JSONArray(partSizes))

    companion object {
        fun parse(o: JSONObject): MediaRequest? {
            val media = o.opt("media")
            val src = o.optString("url").ifBlank {
                when (media) {
                    is JSONObject -> media.optString("media_content_id")
                    is String -> media
                    else -> ""
                }
            }.trim().let { if (it.startsWith("media-source://")) it.replace("/./", "/") else it }
            // ("local/./x.mp3" from an upload signs as /media/local/./x.mp3, but HTTP clients drop the
            //  "/./", which then fails the signature check.)
            if (src.isBlank()) return null
            fun str(k: String) = o.optString(k).takeIf { it.isNotBlank() && it != "null" }
            return MediaRequest(
                source = src,
                kind = (str("kind") ?: "auto").lowercase(),
                title = str("title"),
                subtitle = str("subtitle"),
                text = str("text"),
                image = str("image"),
                volume = o.optDouble("volume", Double.NaN).takeIf { !it.isNaN() }?.toFloat()?.coerceIn(0f, 1f),
                cleanup = bool(o, "cleanup"),
                loop = bool(o, "loop"),
                parts = when (val p = o.opt("parts")) {
                    is org.json.JSONArray -> (0 until p.length()).map { p.optString(it) }
                    is String -> if (p.trim().startsWith("[")) org.json.JSONArray(p).let { a -> (0 until a.length()).map { a.optString(it) } } else emptyList()
                    else -> emptyList()
                }.map { it.trim().replace("/./", "/") }.filter { it.isNotBlank() },
                partSizes = when (val p = o.opt("part_sizes")) {
                    is org.json.JSONArray -> (0 until p.length()).map { p.optLong(it) }
                    is String -> if (p.trim().startsWith("[")) org.json.JSONArray(p).let { a -> (0 until a.length()).map { a.optLong(it) } } else emptyList()
                    else -> emptyList()
                },
            )
        }

        private fun bool(o: JSONObject, k: String): Boolean = when (val v = o.opt(k)) {
            is Boolean -> v
            is String -> v.equals("true", true) || v == "1" || v.equals("on", true) || v.equals("yes", true)
            is Number -> v.toInt() != 0
            else -> false
        }

        private val VIDEO_EXT = setOf("mp4", "m4v", "mkv", "webm", "mov", "avi", "ts", "m3u8", "mpd")

        fun guessVideo(url: String, mime: String?): Boolean {
            if (mime != null) return mime.startsWith("video/")
            val ext = url.substringBefore('?').substringAfterLast('.', "").lowercase()
            return ext in VIDEO_EXT
        }
    }
}

/** Where the bytes actually come from, after Home Assistant has signed a media-source id. */
data class ResolvedMedia(val url: String, val mime: String?, val parts: List<String> = emptyList(), val sizes: List<Long> = emptyList())

object MediaResolver {
    /** Blocking-free; call from a coroutine. Throws with a human message on failure. */
    suspend fun resolve(app: App, req: MediaRequest): ResolvedMedia {
        if (req.parts.size > 1) {
            val resolved = req.parts.map { resolveOne(app, req.copy(source = it, parts = emptyList())) }
            val sizes = if (req.partSizes.size == req.parts.size && req.partSizes.all { it > 0 }) req.partSizes
            else resolved.map { r ->
                // HA answers HEAD without a length, so ask for one byte and read the total from Content-Range.
                app.http.newCall(okhttp3.Request.Builder().url(r.url).header("Range", "bytes=0-0").build()).execute().use { resp ->
                    resp.header("Content-Range")?.substringAfter('/')?.toLongOrNull()
                        ?: error("No size for a part (HTTP ${resp.code})")
                }
            }
            val mime = resolved.first().mime
            return ResolvedMedia(resolved.first().url, mime, resolved.map { it.url }, sizes)
        }
        return resolveOne(app, req)
    }

    private suspend fun resolveOne(app: App, req: MediaRequest): ResolvedMedia {
        val base = app.ha.baseUrl
        val src = req.source
        return when {
            src.startsWith("http://") || src.startsWith("https://") -> ResolvedMedia(src, null)
            src.startsWith("/") -> ResolvedMedia((base ?: error("No Home Assistant URL configured")) + src, null)
            req.isMediaSource -> {
                val msg = { withExpiry: Boolean ->
                    JSONObject().put("type", "media_source/resolve_media").put("media_content_id", src)
                        .apply { if (withExpiry) put("expires", 6 * 3600) }
                }
                var r = app.ha.request(msg(true))
                if (r != null && !r.optBoolean("success")) r = app.ha.request(msg(false))
                r ?: error("Home Assistant didn't answer")
                if (!r.optBoolean("success")) error(r.optJSONObject("error")?.optString("message") ?: "Couldn't resolve $src")
                val res = r.optJSONObject("result") ?: error("Empty media-source reply")
                val path = res.optString("url")
                val full = if (path.startsWith("http")) path else (base ?: error("No Home Assistant URL configured")) + path
                ResolvedMedia(full, res.optString("mime_type").takeIf { it.isNotBlank() })
            }
            else -> error("Don't know how to play $src")
        }
    }

    /** Deletes a disposable upload from Home Assistant's media folder. */
    suspend fun cleanup(app: App, req: MediaRequest) {
        if (!req.cleanup) return
        for (id in (listOf(req.source) + req.parts).distinct().filter { it.startsWith("media-source://") }) {
            val r = app.ha.request(JSONObject().put("type", "media_source/local_source/remove").put("media_content_id", id))
            app.log("Media cleanup ${id.substringAfterLast('/')}: ${if (r?.optBoolean("success") == true) "deleted" else r?.optJSONObject("error")?.optString("message") ?: "no answer"}")
        }
    }
}
