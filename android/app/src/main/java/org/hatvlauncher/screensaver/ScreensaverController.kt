package org.hatvlauncher.screensaver

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextClock
import android.widget.TextView
import androidx.annotation.OptIn
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import coil.load
import org.hatvlauncher.App
import org.hatvlauncher.app
import org.hatvlauncher.config.ScreensaverMode
import org.hatvlauncher.plex.objects
import org.hatvlauncher.visualizer.Capabilities
import org.hatvlauncher.visualizer.IdleFallback
import org.hatvlauncher.visualizer.VisualizerSession
import org.hatvlauncher.visualizer.VisualizerActivity
import org.hatvlauncher.visualizer.VisualizerConfig
import org.hatvlauncher.visualizer.VisualizerView
import org.hatvlauncher.visualizer.followedPlayerStates
import org.hatvlauncher.visualizer.musicStarted
import org.hatvlauncher.visualizer.roomSourceEntity
import org.hatvlauncher.visualizer.VizStatus
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import kotlin.random.Random

/** Picks the mode: explicit > Home Assistant / last command > the TV's setting > config default > first. */
fun resolveScreensaverMode(app: App, explicit: String? = null): ScreensaverMode {
    val ss = app.config.screensaver
    return ss.mode(explicit) ?: ss.mode(app.screensaverMode.value) ?: ss.mode(app.settings.screensaverMode)
        ?: ss.mode(ss.defaultMode) ?: ss.modes.first()
}

data class PlayItem(
    val url: String,
    val title: String,
    val durationMs: Long,
    val isVideo: Boolean,
    val headers: Map<String, String> = emptyMap(),
)

/**
 * Plain-View screensaver so it runs identically inside a DreamService (system screensaver)
 * and inside ScreensaverActivity (when the TV ignores third-party dreams, or HA starts it).
 */
@OptIn(UnstableApi::class)
class ScreensaverController(private val context: Context, private val root: FrameLayout) {
    private val app = context.app
    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private val playerView = PlayerView(context).apply {
        useController = false
        resizeMode = AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        setShutterBackgroundColor(Color.BLACK)
        visibility = View.GONE
    }
    private val photoA = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0f }
    private val photoB = ImageView(context).apply { scaleType = ImageView.ScaleType.CENTER_CROP; alpha = 0f }
    private var frontPhoto = photoA
    private var web: WebView? = null
    private val dim = View(context).apply { setBackgroundColor(Color.BLACK); alpha = 0f }
    private val caption = TextView(context).apply {
        setTextColor(Color.argb(170, 255, 255, 255)); textSize = 16f; setShadowLayer(8f, 0f, 0f, Color.BLACK)
    }
    private val clock = TextClock(context).apply {
        format12Hour = "h:mm"; format24Hour = "H:mm"
        setTextColor(Color.argb(210, 255, 255, 255)); textSize = 54f; setShadowLayer(12f, 0f, 0f, Color.BLACK)
    }

    private var queue: List<PlayItem> = emptyList()
    private var index = 0
    private var mode: ScreensaverMode? = null
    private var mixModes: List<ScreensaverMode> = emptyList()
    private var mixIndex = 0
    private var loadJob: Job? = null
    private var vizView: VisualizerView? = null
    private var vizSession: VisualizerSession? = null
    private var vizJob: Job? = null
    /** Resolved queues per mode, with the position reached, so mix mode doesn't re-query Plex every clip. */
    private val cache = mutableMapOf<String, Pair<List<PlayItem>, Int>>()
    private val advance = Runnable { next() }
    /** Set by the host when the full-screen visualizer handed over to this screensaver for lack of music. */
    var returnToVisualizer = false
    /** Waits for music to start (see [watchMusic]). */
    private var musicJob: Job? = null

    init {
        root.setBackgroundColor(Color.BLACK)
        root.addView(playerView, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(photoA, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(photoB, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        root.addView(dim, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        val pad = (48 * context.resources.displayMetrics.density).toInt()
        root.addView(caption, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.START).apply {
            setMargins(pad, pad, pad, pad)
        })
        root.addView(clock, FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.BOTTOM or Gravity.END).apply {
            setMargins(pad, pad, pad, pad / 2)
        })
        val ss = app.config.screensaver
        clock.visibility = if (ss.showClock) View.VISIBLE else View.GONE
        dim.alpha = ss.dim.coerceIn(0f, 0.9f)
    }

    /** Picks the mode: explicit > Home Assistant / last command > config default > first. */
    fun resolveMode(explicit: String?): ScreensaverMode = resolveScreensaverMode(app, explicit)

    fun start(explicit: String? = null) {
        stopWatchingMusic()
        if (returnToVisualizer) watchMusic {
            app.log("screensaver: music started, back to the visualizer")
            VisualizerActivity.open(context, null, fromUser = true, reason = "music")
        }
        val m = resolveMode(explicit)
        if (m.type == "mix") {
            val ids = m.params.optJSONArray("modes")
            mixModes = (0 until (ids?.length() ?: 0)).mapNotNull { app.config.screensaver.mode(ids?.optString(it)) }
                .filter { it.type != "mix" }
            mixIndex = Random.nextInt(mixModes.size.coerceAtLeast(1))
            if (mixModes.isNotEmpty()) return play(mixModes[mixIndex])
        }
        mixModes = emptyList()
        play(m)
    }

    private fun play(m: ScreensaverMode) {
        stopMedia()
        mode = m
        app.ha.publishState("screensaver", JSONObject().put("screensaver_mode", m.id))
        caption.text = m.label
        if (m.type == "web") return showWeb(m.params.optString("url"))
        if (m.type == "visualizer") return showVisualizer(m)
        if (m.type == "youtube") return showYoutube(m.params)
        cache[cacheKey(m)]?.let { (items, at) ->
            queue = items; index = at; return advanceWithin()
        }
        loadJob = app.scope.launch {
            val items = try { resolve(m) } catch (e: Exception) { Log.w(TAG, "resolve failed", e); emptyList() }
            withContext(Dispatchers.Main) {
                if (items.isEmpty()) {
                    caption.text = "${m.label}: nothing to show yet"
                    showWeb("asset://aurora.html")
                } else {
                    queue = items; index = -1
                    cache[cacheKey(m)] = items to -1
                    advanceWithin()
                }
            }
        }
    }

    private fun resolve(m: ScreensaverMode): List<PlayItem> = when (m.type) {
        "plex" -> app.plex.screensaverItems(m.params, app.screensaverExcludedLabels())
        "immich" -> app.immich.random(
            m.params.optInt("count", 60),
            videos = m.params.optBoolean("videos", false),
            albumIds = m.params.optJSONArray("albumIds")?.let { a -> (0 until a.length()).map { a.getString(it) } },
        )
        "arcade" -> arcadePlaylist()
        "files" -> LocalMedia.items(context, m.params)
        else -> emptyList()
    }

    /** Arcade Relay (github.com/joey12725/Arcade-Relay) serves a curated, 480p-transcoded attract-mode playlist. */
    private fun arcadePlaylist(): List<PlayItem> {
        val base = app.config.arcadeUrl ?: return emptyList()
        val body = app.http.newCall(Request.Builder().url("$base/screensaver/playlist").build()).execute()
            .use { if (it.isSuccessful) it.body!!.string() else return emptyList() }
        return JSONObject(body).optJSONArray("playlist").objects().mapNotNull {
            val id = it.optString("id").ifBlank { return@mapNotNull null }
            PlayItem("$base$id", "Arcade attract mode", 0, true)
        }
    }

    private fun next() {
        main.removeCallbacks(advance)
        if (mixModes.size > 1) {
            // In mix mode each clip/photo comes from the next mode in the rotation.
            mixIndex = (mixIndex + 1) % mixModes.size
            return play(mixModes[mixIndex])
        }
        advanceWithin()
    }

    private fun advanceWithin() {
        main.removeCallbacks(advance)
        if (queue.isEmpty()) return
        index = (index + 1) % queue.size
        mode?.let { cache[cacheKey(it)] = queue to index }
        val item = queue[index]
        caption.text = if (mode?.params?.optBoolean("showCaption", true) == false) "" else item.title
        if (item.isVideo) playVideo(item) else showPhoto(item)
    }

    private fun showPhoto(item: PlayItem) {
        playerView.visibility = View.GONE
        val back = if (frontPhoto === photoA) photoB else photoA
        back.scaleX = 1f; back.scaleY = 1f
        back.load(item.url) {
            item.headers.forEach { (k, v) -> addHeader(k, v) }
            crossfade(false)
            listener(onSuccess = { _, _ ->
                back.animate().alpha(1f).setDuration(1500).start()
                back.animate().scaleX(1.12f).scaleY(1.12f).setDuration(16_000).start()
                frontPhoto.animate().alpha(0f).setDuration(1500).start()
                frontPhoto = back
            }, onError = { _, _ -> main.postDelayed(advance, 500) })
        }
        main.postDelayed(advance, (mode?.params?.optInt("seconds", 12) ?: 12) * 1000L)
    }

    private fun playVideo(item: PlayItem) {
        photoA.alpha = 0f; photoB.alpha = 0f
        playerView.visibility = View.VISIBLE
        val p = player ?: ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(app.http)))
            .build().also { pl ->
                player = pl
                pl.volume = 0f // always silent
                pl.repeatMode = Player.REPEAT_MODE_OFF
                playerView.player = pl
                pl.addListener(object : Player.Listener {
                    override fun onPlayerError(error: PlaybackException) {
                        Log.w(TAG, "skip after error", error); main.postDelayed(advance, 300)
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        if (state == Player.STATE_ENDED) next()
                    }
                })
            }
        val factory = OkHttpDataSource.Factory(app.http).setDefaultRequestProperties(item.headers)
        // DefaultDataSource adds file:// and asset:/// (the "files" screensaver) on top of OkHttp.
        val source = DefaultMediaSourceFactory(androidx.media3.datasource.DefaultDataSource.Factory(context, factory))
            .createMediaSource(MediaItem.fromUri(item.url))
        p.setMediaSource(source)
        p.prepare()
        val clipMs = app.config.screensaver.clipMinutes * 60_000L
        if (item.durationMs > clipMs * 1.3) {
            // Start somewhere in the middle so it feels like channel surfing, not "previously on".
            p.seekTo((item.durationMs * (0.08 + Random.nextDouble() * 0.6)).toLong())
        }
        p.playWhenReady = true
        if (item.durationMs == 0L || item.durationMs > clipMs) main.postDelayed(advance, clipMs)
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun showWeb(url: String?) {
        playerView.visibility = View.GONE
        val w = web ?: WebView(context).also { wv ->
            web = wv
            wv.settings.javaScriptEnabled = true
            wv.settings.mediaPlaybackRequiresUserGesture = false
            wv.settings.domStorageEnabled = true
            wv.setBackgroundColor(Color.BLACK)
            wv.webViewClient = WebViewClient()
            root.addView(wv, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        }
        w.visibility = View.VISIBLE
        if (url == null) return
        w.loadUrl(if (url.startsWith("asset://")) "file:///android_asset/screensavers/" + url.removePrefix("asset://") else url)
    }

    /**
     * A YouTube video (fireplace, aquarium...) full-screen through the embed player. The page is served
     * from an https base URL because YouTube refuses embeds with no referrer (error 152/153).
     */
    private fun showYoutube(p: JSONObject) {
        val id = youtubeId(p.optString("video").ifBlank { p.optString("url") })
            ?: return showWeb("asset://aurora.html")
        val html = context.assets.open("screensavers/youtube.html").bufferedReader().use { it.readText() }
            .replace("__VIDEO__", id)
            .replace("__MUTE__", if (p.optBoolean("sound", false)) "0" else "1")
            .replace("__RANDOM_START__", if (p.optBoolean("randomStart", true)) "1" else "0")
        showWeb(null)
        // Any https origin works; override with the mode's "origin" or screensaver.youtubeOrigin.
        val origin = p.optString("origin").ifBlank {
            app.config.raw.optJSONObject("screensaver")?.optString("youtubeOrigin").orEmpty()
        }.ifBlank { YT_ORIGIN }
        web?.loadDataWithBaseURL(origin, html, "text/html", "utf-8", null)
    }

    /** Queues depend on the restricted setting, so flipping it in HA re-resolves instead of reusing. */
    private fun cacheKey(m: ScreensaverMode) = m.id + "|" + app.screensaverExcludedLabels().joinToString(",")

    private fun stopMedia() {
        loadJob?.cancel()
        stopVisualizer()
        main.removeCallbacks(advance)
        player?.stop()
        web?.apply { loadUrl("about:blank"); visibility = View.GONE }
    }

    /** Full-screen visualizer under the clock and caption. Falls back when the hub stays idle or unreachable. */
    private fun showVisualizer(m: ScreensaverMode) {
        val fallbackId = m.params.optString("fallback").ifBlank { null }
        val view = VisualizerView(context)
        val session = VisualizerSession(app, openHub = null) { Capabilities.displayFacts(context) }
        vizView = view
        vizSession = session
        view.bind(session)
        root.addView(view, 0, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        session.start()
        if (fallbackId == null) return
        val gate = IdleFallback()
        vizJob = app.scope.launch {
            while (isActive) {
                delay(1_000)
                val status = session.status.value
                val bad = session.playback.value == "idle" ||
                    status is VizStatus.Unreachable || status is VizStatus.Reconnecting
                if (!gate.observe(bad, android.os.SystemClock.elapsedRealtime())) continue
                withContext(Dispatchers.Main) {
                    val target = app.config.screensaver.mode(fallbackId) ?: return@withContext
                    if (target.type == "visualizer" || mode?.type != "visualizer") return@withContext
                    play(target)
                    watchMusic {
                        app.log("screensaver: music started, back to ${m.id}")
                        play(m)
                    }
                }
                return@launch
            }
        }
    }

    private fun stopVisualizer() {
        vizJob?.cancel()
        vizJob = null
        vizSession?.stop(sendShowingFalse = false)
        vizSession = null
        vizView?.let {
            it.unbind()
            root.removeView(it)
        }
        vizView = null
    }

    /** This room's music, from Home Assistant's Music Assistant players (see [followedPlayerStates]). */
    private fun followedMusic(): Map<String, String> {
        val ents = app.ha.entities.value
        val players = app.ha.musicPlayers.value
        val viz = VisualizerConfig.read(app.config)
        return followedPlayerStates(
            states = players.mapNotNull { id -> ents[id]?.let { id to it.state } }.toMap(),
            names = players.mapNotNull { id -> ents[id]?.attributes?.optString("friendly_name")?.let { id to it } }.toMap(),
            players = players,
            source = ents[roomSourceEntity(viz.room)]?.state,
            // An explicit musicPlayers list is already the room's choice.
            roomWords = viz.roomWords.takeIf { viz.musicScope == "room" && viz.musicPlayers == null },
        )
    }

    /**
     * Runs [onStart] once, on the main thread, when a followed player starts playing. Off when the
     * TV's "Back to the visualizer when music starts" setting is off.
     */
    private fun watchMusic(onStart: () -> Unit) {
        stopWatchingMusic()
        if (!app.settings.visualizerReturnOnMusic) return
        musicJob = app.scope.launch {
            var before = followedMusic()
            combine(app.ha.entities, app.ha.musicPlayers) { _, _ -> followedMusic() }
                .distinctUntilChanged()
                .collect { now ->
                    val started = musicStarted(before, now)
                    before = now
                    if (!started) return@collect
                    withContext(Dispatchers.Main) {
                        stopWatchingMusic()
                        onStart()
                    }
                }
        }
    }

    private fun stopWatchingMusic() {
        musicJob?.cancel()
        musicJob = null
    }

    fun release() {
        stopWatchingMusic()
        stopMedia()
        player?.release(); player = null
        web?.destroy(); web = null
        app.ha.publishState("home", JSONObject())
    }

    companion object {
        private const val TAG = "Screensaver"
        private const val YT_ORIGIN = "https://tv-launcher.localhost/"

        /** Accepts a bare 11-char id or any watch / youtu.be / embed / shorts / live URL. */
        fun youtubeId(s: String): String? {
            if (Regex("^[\\w-]{11}$").matches(s)) return s
            return Regex("(?:v=|youtu\\.be/|/embed/|/shorts/|/live/)([\\w-]{11})").find(s)?.groupValues?.get(1)
        }
    }
}
