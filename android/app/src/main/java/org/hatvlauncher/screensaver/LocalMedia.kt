package org.hatvlauncher.screensaver

import android.content.Context
import org.json.JSONObject
import java.io.File

/**
 * The "files" screensaver: your own pictures and videos.
 *
 *   {"id": "photos", "label": "Our photos", "type": "files", "folder": "screensaver", "seconds": 12}
 *   {"id": "loops", "type": "files", "urls": ["https://example.com/a.mp4", "asset://demo/coast.jpg"]}
 *
 * `folder` is relative to the app's own storage (no storage permission needed):
 *   adb push my-pictures/. /sdcard/Android/data/<applicationId>/files/screensaver/
 * An absolute path also works if the app can read it. Sub-folders are included.
 */
object LocalMedia {
    private val IMAGE = setOf("jpg", "jpeg", "png", "webp", "gif", "bmp", "heic", "heif")
    private val VIDEO = setOf("mp4", "m4v", "mkv", "webm", "mov", "3gp", "ts")

    fun isVideo(name: String): Boolean = name.substringBefore('?').substringAfterLast('.', "").lowercase() in VIDEO
    fun isMedia(name: String): Boolean = name.substringBefore('?').substringAfterLast('.', "").lowercase().let { it in IMAGE || it in VIDEO }

    /** asset://x/y.jpg -> a URI both Coil (images) and ExoPlayer (videos) can open. */
    fun playableUrl(url: String, video: Boolean): String = when {
        !url.startsWith("asset://") -> url
        video -> "asset:///" + url.removePrefix("asset://")
        else -> "file:///android_asset/" + url.removePrefix("asset://")
    }

    fun items(context: Context, params: JSONObject): List<PlayItem> {
        val out = mutableListOf<PlayItem>()
        val urls = params.optJSONArray("urls")
        for (i in 0 until (urls?.length() ?: 0)) {
            val u = urls!!.optString(i).trim()
            if (u.isEmpty()) continue
            val video = isVideo(u)
            out += PlayItem(playableUrl(u, video), titleOf(u), 0, video)
        }
        val folderName = params.optString("folder").ifBlank { if (urls == null) "screensaver" else "" }
        if (folderName.isNotBlank()) {
            val dir = if (folderName.startsWith("/")) File(folderName) else File(context.getExternalFilesDir(null), folderName)
            dir.walkTopDown().maxDepth(4).filter { it.isFile && isMedia(it.name) }.forEach { f ->
                out += PlayItem(f.toURI().toString(), titleOf(f.name), 0, isVideo(f.name))
            }
        }
        return if (params.optBoolean("shuffle", true)) out.shuffled() else out.sortedBy { it.url }
    }

    /** "2024-06-01 lake.jpg" -> "2024-06-01 lake"; captions can be hidden with showCaption: false. */
    private fun titleOf(path: String): String =
        path.substringBefore('?').substringAfterLast('/').substringBeforeLast('.').replace('_', ' ')
}
