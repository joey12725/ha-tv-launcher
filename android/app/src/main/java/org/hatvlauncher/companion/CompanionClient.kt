package org.hatvlauncher.companion

import android.util.Log
import org.hatvlauncher.App
import org.hatvlauncher.plex.objects
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject

/**
 * Talks to the companion service (companion/ in the repo), which runs next to Beeper Desktop and
 * holds the Spotify login. The TV never sees chat messages: destinations are name + network only.
 */
class CompanionClient(private val app: App) {
    data class Playlist(val uri: String, val name: String, val image: String?, val owner: String?)
    data class Destination(val id: String, val name: String, val network: String, val pinned: Boolean)

    /** What to send to a chat. [wire] is the `kind` the companion service expects. */
    enum class ShareKind(val wire: String, val label: String, val detail: String) {
        SPOTIFY("spotify", "Spotify Jam", "Invite to your Spotify Jam (starts one if none is running)"),
        MUSIC_ASSISTANT("music_assistant", "Music Assistant party", "Friends add songs to the house queue from their phone. No account needed"),
    }

    private val base get() = app.config.raw.optJSONObject("companion")?.optString("url")?.trimEnd('/')?.ifBlank { null }
    private val token get() = app.config.raw.optJSONObject("companion")?.optString("token").orEmpty()
    val enabled get() = base != null

    /** Config musicAssistant: {url, token}. The token belongs to a non-admin MA user; it only reads the Party join link. */
    private val maBase get() = app.config.raw.optJSONObject("musicAssistant")?.optString("url")?.trimEnd('/')?.ifBlank { null }
    private val maToken get() = app.config.raw.optJSONObject("musicAssistant")?.optString("token").orEmpty()
    val musicAssistantEnabled get() = maBase != null && maToken.isNotBlank()

    /** Config companion.pinned: [{id, label}] — always listed first; label replaces the chat's own name. */
    private val pinned: List<Pair<String, String?>> get() =
        app.config.raw.optJSONObject("companion")?.optJSONArray("pinned").objects().mapNotNull { o ->
            o.optString("id").ifBlank { null }?.let { it to o.optString("label").ifBlank { null } }
        }

    private fun call(path: String, body: JSONObject? = null): JSONObject? {
        val b = base ?: return null
        val req = Request.Builder().url("$b$path").header("Authorization", "Bearer $token")
        if (body != null) req.post(body.toString().toRequestBody("application/json".toMediaType()))
        return try {
            app.http.newCall(req.build()).execute().use { r ->
                val text = r.body?.string().orEmpty()
                if (!r.isSuccessful) {
                    Log.w(TAG, "$path -> ${r.code}")
                    JSONObject().put("error", runCatching { JSONObject(text).optString("error") }.getOrNull() ?: "HTTP ${r.code}")
                } else JSONObject(text)
            }
        } catch (e: Exception) {
            Log.w(TAG, "$path failed", e); null
        }
    }

    fun recentPlaylists(limit: Int = 6): List<Playlist> =
        if (!enabled && app.config.demo) org.hatvlauncher.demo.DemoData.playlists().take(limit) else call("/spotify/recent-playlists?limit=$limit")?.optJSONArray("playlists").objects().map {
            Playlist(it.optString("uri"), it.optString("name"), it.optString("image").ifBlank { null }, it.optString("owner").ifBlank { null })
        }

    fun destinations(limit: Int = 25): List<Destination> {
        val pins = pinned
        val q = pins.joinToString(",") { java.net.URLEncoder.encode(it.first, "UTF-8") }
        val list = call("/share/destinations?limit=$limit" + if (q.isNotEmpty()) "&pinned=$q" else "")?.optJSONArray("destinations").objects().map {
            // Only these four fields are ever read, whatever the service returns.
            val id = it.optString("id")
            val label = pins.firstOrNull { p -> p.first == id }?.second
            Destination(id, label ?: it.optString("name"), it.optString("network"), it.optBoolean("pinned"))
        }
        val first = app.settings.jamFirst ?: return list
        return list.sortedBy { if (it.id == first) 0 else 1 }
    }

    /** Returns null on success, or a short reason to show. */
    fun sendJam(destinationId: String, kind: ShareKind = ShareKind.SPOTIFY): String? {
        val body = JSONObject().put("destinationId", destinationId).put("room", app.config.displayName).put("kind", kind.wire)
        if (kind == ShareKind.MUSIC_ASSISTANT) body.put("link", partyLink().getOrElse { return it.message })
        val r = call("/share/jam", body) ?: return "Companion service unreachable"
        return if (r.optBoolean("ok")) null else r.optString("error", "Couldn't send")
    }

    /**
     * The Music Assistant Party join link (`party/url` on the MA server in the house). Only a remote-access link
     * (app.music-assistant.io) is useful in a chat; a LAN link means MA's remote access is off.
     */
    private fun partyLink(): Result<String> {
        val b = maBase ?: return Result.failure(Exception("Music Assistant isn't set up for this TV"))
        val link = try {
            val req = Request.Builder().url("$b/api").header("Authorization", "Bearer $maToken")
                .post(JSONObject().put("message_id", "tv-share").put("command", "party/url").put("args", JSONObject())
                    .toString().toRequestBody("application/json".toMediaType()))
                .build()
            app.http.newCall(req).execute().use { r ->
                if (!r.isSuccessful) {
                    Log.w(TAG, "party/url -> ${r.code}")
                    return Result.failure(Exception(if (r.code == 400) "Turn on the Party plugin in Music Assistant" else "Music Assistant refused (HTTP ${r.code})"))
                }
                (runCatching { org.json.JSONTokener(r.body?.string().orEmpty()).nextValue() }.getOrNull() as? String).orEmpty().trim()
            }
        } catch (e: Exception) {
            Log.w(TAG, "party/url failed", e)
            return Result.failure(Exception("Couldn't reach Music Assistant"))
        }
        return when {
            link.isBlank() -> Result.failure(Exception("Turn on guest access in Music Assistant's Party plugin"))
            !link.startsWith("https://app.music-assistant.io/") -> Result.failure(Exception("Music Assistant remote access is off, so the link would only work at home"))
            else -> Result.success(link)
        }
    }

    companion object {
        private const val TAG = "Companion"
    }
}
