package org.hatvlauncher.immich

import android.util.Log
import org.hatvlauncher.App
import org.hatvlauncher.plex.objects
import org.hatvlauncher.screensaver.PlayItem
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Immich (self-hosted photo library): random photos and clips for backgrounds and the screensaver. */
class ImmichClient(private val app: App) {
    val enabled get() = app.config.immich != null
    val headers: Map<String, String> get() = app.config.immich?.let { mapOf("x-api-key" to it.apiKey) } ?: emptyMap()

    fun random(count: Int, videos: Boolean, albumIds: List<String>? = null): List<PlayItem> {
        val c = app.config.immich ?: return emptyList()
        val body = JSONObject().put("size", count).put("type", if (videos) "VIDEO" else "IMAGE")
        val albums = albumIds ?: c.albumIds
        if (albums.isNotEmpty()) body.put("albumIds", JSONArray(albums))
        return try {
            app.http.newCall(
                Request.Builder().url("${c.url}/api/search/random")
                    .header("x-api-key", c.apiKey)
                    .header("Accept", "application/json")
                    .post(body.toString().toRequestBody("application/json".toMediaType())).build()
            ).execute().use { r ->
                if (!r.isSuccessful) return emptyList()
                JSONArray(r.body!!.string()).objects().map { a ->
                    val id = a.optString("id")
                    val isVideo = a.optString("type") == "VIDEO"
                    PlayItem(
                        url = if (isVideo) "${c.url}/api/assets/$id/video/playback" else "${c.url}/api/assets/$id/thumbnail?size=preview",
                        title = a.optJSONObject("exifInfo")?.optString("city")?.ifBlank { null }
                            ?: a.optString("fileCreatedAt").take(10),
                        durationMs = 0,
                        isVideo = isVideo,
                        headers = mapOf("x-api-key" to c.apiKey),
                    )
                }
            }
        } catch (e: Exception) {
            Log.w("Immich", "random failed", e); emptyList()
        }
    }
}
