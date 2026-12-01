package org.hatvlauncher.media

import android.content.Context
import android.content.Intent
import android.graphics.Color as AColor
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.GraphicEq
import androidx.compose.material.icons.filled.Pause
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import androidx.media3.exoplayer.audio.TeeAudioProcessor
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Icon
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import org.hatvlauncher.App
import org.hatvlauncher.app
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.lang.ref.WeakReference
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

/**
 * Full-screen player for one-off audio/video sent from Home Assistant (command=play_media).
 * Streams straight from the URL into memory: nothing is written to the TV's storage.
 *
 * Remote: OK / Play-Pause toggles, ◀ ▶ seek, Back stops. Media keys and Alexa/media-session
 * transport work too. Audio gets a live spectrum visualizer and an optional scrolling text panel.
 */
@OptIn(UnstableApi::class)
class MediaPlayerActivity : ComponentActivity() {
    private val app get() = application as App

    private var player: ExoPlayer? = null
    private var session: MediaSession? = null
    private val tap = SpectrumTap()
    private var loadJob: Job? = null

    private var request by mutableStateOf<MediaRequest?>(null)
    private var hasVideo by mutableStateOf(false)
    private var isPlaying by mutableStateOf(false)
    private var buffering by mutableStateOf(true)
    private var ended by mutableStateOf(false)
    private var error by mutableStateOf<String?>(null)
    private var overlayUntil by mutableLongStateOf(0L)
    private var cleanedUp = false

    // ---- video health (see VideoWatchdog) ----
    /** Frames the current player has rendered; 0 until the first frame. Published as media_video_frames. */
    private var videoFrames = 0
    /** Name of the video decoder ExoPlayer picked. Published as media_video_decoder. */
    private var videoDecoder: String? = null
    private var firstFramePublished = false
    /** Rebuilds done for the current item (0 = original player). */
    private var rebuilds = 0
    private var playingMsWithoutFrame = 0L
    /** Read by the codec selector each time a decoder is chosen. */
    @Volatile private var preferSoftware = false
    /** Bumped on a rebuild so Compose throws the PlayerView (and its surface) away and makes a new one. */
    private var playerGen by mutableIntStateOf(0)
    private var watchJob: Job? = null
    /** Puts the current item into a (possibly new) player. */
    private var loadSource: ((ExoPlayer) -> Unit)? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        current = WeakReference(this)
        if (Build.VERSION.SDK_INT >= 27) { setTurnScreenOn(true); setShowWhenLocked(true) }
        else @Suppress("DEPRECATION") window.addFlags(
            WindowManager.LayoutParams.FLAG_TURN_SCREEN_ON or WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContent { Scene() }
        handle(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handle(intent)
    }

    private fun handle(intent: Intent?) {
        val json = intent?.getStringExtra(EXTRA_REQUEST) ?: return
        val req = MediaRequest.parse(JSONObject(json)) ?: return
        start(req)
    }

    private fun start(req: MediaRequest) {
        val previous = request
        loadJob?.cancel()
        if (previous != null && previous != req) {
            val old = previous
            app.scope.launch { MediaResolver.cleanup(app, old) }
        }
        cleanedUp = false
        request = req
        hasVideo = req.kind == "video"
        ended = false
        error = null
        buffering = true
        overlayUntil = System.currentTimeMillis() + 6_000
        resetVideoHealth()
        rebuilds = 0
        preferSoftware = false
        loadSource = null
        watchJob?.cancel()
        player?.stop()
        loadJob = lifecycleScope.launch {
            val resolved = try {
                withContext(kotlinx.coroutines.Dispatchers.IO) { MediaResolver.resolve(app, req) }
            } catch (e: Exception) {
                fail(e.message ?: "Couldn't load that file"); return@launch
            }
            if (req.kind == "auto") hasVideo = MediaRequest.guessVideo(resolved.url, resolved.mime)
            app.log("Playing ${req.displayTitle} (${resolved.mime ?: "?"})")
            val p = ensurePlayer()
            val item = MediaItem.Builder().setUri(resolved.url).apply { resolved.mime?.let { setMimeType(it) } }.build()
            val load: (ExoPlayer) -> Unit = { target ->
                target.repeatMode = if (req.loop) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
                req.volume?.let { target.volume = it }
                if (resolved.parts.size > 1) {
                    val ds = PartsDataSource.Factory(OkHttpDataSource.Factory(app.http), resolved.parts, resolved.sizes)
                    target.setMediaSource(ProgressiveMediaSource.Factory(ds).createMediaSource(item))
                } else target.setMediaItem(item)
            }
            loadSource = load
            tap.needsBase = true
            load(p)
            p.prepare()
            p.play()
            publish()
            watchJob = lifecycleScope.launch { watchVideo() }
        }
    }

    private fun resetVideoHealth() {
        videoFrames = 0
        videoDecoder = null
        firstFramePublished = false
        playingMsWithoutFrame = 0L
    }

    /** Frames rendered by the current player's video decoder (0 until the first). */
    private fun renderedFrames(p: ExoPlayer?): Int {
        val counters = p?.videoDecoderCounters ?: return videoFrames
        counters.ensureUpdated()
        return max(videoFrames, counters.renderedOutputBufferCount)
    }

    /**
     * Video watchdog: ExoPlayer's clock runs on audio, so a video decoder that never outputs still
     * looks like "playing". After ~5 s of playback with no rendered frame, rebuild the player and
     * surface; then rebuild preferring software decoders; then fail so HA sees media_state=error.
     */
    private suspend fun watchVideo() {
        var last = SystemClock.elapsedRealtime()
        while (true) {
            delay(500)
            val now = SystemClock.elapsedRealtime()
            val p = player
            videoFrames = renderedFrames(p)
            if (videoFrames > 0 && !firstFramePublished) {
                firstFramePublished = true
                app.log("Video: first frame (${videoDecoder ?: "?"})")
                publish()
            }
            if (isPlaying && videoFrames == 0 && hasVideo && error == null && !ended) playingMsWithoutFrame += now - last
            last = now
            when (VideoWatchdog.decide(hasVideo && error == null && !ended, videoFrames, playingMsWithoutFrame, rebuilds)) {
                VideoWatchdog.Step.Wait -> Unit
                VideoWatchdog.Step.RebuildSurface -> rebuild(software = false)
                VideoWatchdog.Step.SoftwareDecoder -> rebuild(software = true)
                VideoWatchdog.Step.Fail -> {
                    app.log("Video watchdog: still no picture after $rebuilds rebuilds (decoder ${videoDecoder ?: "?"})")
                    player?.stop()
                    fail("No picture from the video decoder")
                    return
                }
            }
        }
    }

    /** Throw the player and its PlayerView surface away and resume the same item at the same position. */
    private fun rebuild(software: Boolean) {
        val old = player ?: return
        val load = loadSource ?: return
        val position = old.currentPosition
        val wasPlaying = old.playWhenReady
        app.log("Video watchdog: playing ${playingMsWithoutFrame} ms with no frame (decoder ${videoDecoder ?: "?"}); " +
            "rebuilding ${if (software) "with software decoder" else "player and surface"} at ${position} ms")
        rebuilds++
        preferSoftware = software
        session?.release(); session = null
        old.release(); player = null
        isPlaying = false // the released player sends no more callbacks
        buffering = true
        resetVideoHealth()
        val p = ensurePlayer()
        load(p)
        p.seekTo(position)
        p.prepare()
        p.playWhenReady = wasPlaying
        playerGen++ // new PlayerView, new surface
        publish()
    }

    private fun ensurePlayer(): ExoPlayer {
        player?.let { return it }
        val renderers = object : DefaultRenderersFactory(this) {
            override fun buildAudioSink(context: Context, enableFloatOutput: Boolean, enableAudioTrackPlaybackParams: Boolean): AudioSink =
                DefaultAudioSink.Builder(context)
                    .setAudioProcessors(arrayOf(TeeAudioProcessor(tap)))
                    .setEnableFloatOutput(enableFloatOutput)
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .build()
        }
        // The watchdog's last resort prefers software video decoders (c2.android.*, OMX.google.*).
        renderers.setMediaCodecSelector { mimeType, secure, tunneling ->
            val all = MediaCodecUtil.getDecoderInfos(mimeType, secure, tunneling)
            if (preferSoftware && mimeType.startsWith("video/")) VideoWatchdog.preferSoftware(all, { it.name }, { it.softwareOnly })
            else all
        }
        renderers.setEnableDecoderFallback(true)
        // Keep (up to 64 MB of) the file in RAM so a short report survives its upload being deleted
        // and Wi-Fi blips. Nothing is cached to disk.
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(20 * 60_000, 20 * 60_000, 1_500, 3_000)
            .setTargetBufferBytes(64 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()
        val p = ExoPlayer.Builder(this, renderers)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(app.http)))
            .setLoadControl(load)
            .build()
        p.addListener(object : Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) {
                isPlaying = playing
                if (playing) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                publish()
            }

            override fun onPlaybackStateChanged(state: Int) {
                buffering = state == Player.STATE_BUFFERING || state == Player.STATE_IDLE
                if (state == Player.STATE_ENDED) finishedPlaying()
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (tracks.groups.isEmpty()) return
                hasVideo = tracks.containsType(C.TRACK_TYPE_VIDEO)
            }

            override fun onPlayerError(e: PlaybackException) {
                fail(e.cause?.message ?: e.errorCodeName)
            }

            override fun onRenderedFirstFrame() {
                if (player !== p) return
                if (videoFrames == 0) videoFrames = 1
                if (!firstFramePublished) {
                    firstFramePublished = true
                    app.log("Video: first frame (${videoDecoder ?: "?"})")
                    publish()
                }
            }
        })
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onVideoDecoderInitialized(
                eventTime: AnalyticsListener.EventTime, decoderName: String,
                initializedTimestampMs: Long, initializationDurationMs: Long,
            ) {
                if (player !== p) return
                videoDecoder = decoderName
                app.log("Video decoder: $decoderName (${initializationDurationMs} ms)")
            }
        })
        player = p
        session = try { MediaSession.Builder(this, p).build() } catch (_: Exception) { null }
        return p
    }

    private fun finishedPlaying() {
        if (ended) return
        ended = true
        publish()
        cleanupOnce()
        lifecycleScope.launch { delay(3_500); if (ended) finish() }
    }

    private fun fail(msg: String) {
        error = msg
        app.log("Media error: $msg")
        publish()
        lifecycleScope.launch { delay(10_000); if (error == msg) finish() }
    }

    private fun cleanupOnce() {
        val req = request ?: return
        if (cleanedUp) return
        cleanedUp = true
        app.scope.launch { withContext(NonCancellable) { MediaResolver.cleanup(app, req) } }
    }

    // ---- control -------------------------------------------------------------------------

    fun control(cmd: String, data: JSONObject) {
        val p = player
        when (cmd) {
            "media_pause" -> p?.pause()
            "media_play", "media_resume" -> p?.play()
            "media_toggle", "media_play_pause" -> toggle()
            "media_stop" -> finish()
            "media_seek" -> p?.seekTo((data.optDouble("position", 0.0) * 1000).toLong())
        }
        overlayUntil = System.currentTimeMillis() + 4_000
    }

    private fun toggle() {
        val p = player ?: return
        if (ended) { ended = false; p.seekTo(0); p.play(); return }
        if (p.isPlaying) p.pause() else p.play()
    }

    private fun seekBy(ms: Long) {
        val p = player ?: return
        val dur = p.duration.takeIf { it > 0 } ?: Long.MAX_VALUE
        p.seekTo((p.currentPosition + ms).coerceIn(0, max(0, dur - 500)))
        overlayUntil = System.currentTimeMillis() + 4_000
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (event.action != KeyEvent.ACTION_DOWN) {
            return code in HANDLED || super.dispatchKeyEvent(event)
        }
        when (code) {
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_HEADSETHOOK ->
                if (event.repeatCount == 0) toggle()
            KeyEvent.KEYCODE_MEDIA_PLAY -> player?.play()
            KeyEvent.KEYCODE_MEDIA_PAUSE -> player?.pause()
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> seekBy(-10_000)
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> seekBy(30_000)
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO ->
                overlayUntil = System.currentTimeMillis() + 5_000
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_ESCAPE -> finish()
            else -> return super.dispatchKeyEvent(event)
        }
        return true
    }

    // ---- state to Home Assistant ----------------------------------------------------------

    private fun publish() {
        val req = request ?: return
        val p = player
        val state = when {
            error != null -> "error"
            ended -> "ended"
            isPlaying -> "playing"
            p != null && p.playbackState == Player.STATE_READY -> "paused"
            else -> "loading"
        }
        app.ha.publishState("media", JSONObject()
            .put("media_state", state)
            .put("media_title", req.displayTitle)
            .put("media_kind", if (hasVideo) "video" else "audio")
            .put("media_source", req.source)
            .put("media_position", (p?.currentPosition ?: 0) / 1000)
            .put("media_duration", (p?.duration?.takeIf { it > 0 } ?: 0) / 1000)
            .apply {
                if (hasVideo) {
                    put("media_video_frames", renderedFrames(p).also { videoFrames = it })
                    put("media_video_decoder", videoDecoder ?: "")
                }
                error?.let { put("media_error", it) }
            })
    }

    override fun onStop() {
        super.onStop()
        // Home was pressed or another app took over: don't keep playing invisibly.
        if (!isChangingConfigurations) finish()
    }

    override fun onDestroy() {
        if (current?.get() === this) current = null
        loadJob?.cancel()
        watchJob?.cancel()
        cleanupOnce()
        session?.release(); session = null
        player?.release(); player = null
        super.onDestroy()
    }

    // ---- UI -------------------------------------------------------------------------------

    @Composable
    private fun Scene() {
        val req = request
        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
        var position by remember { mutableLongStateOf(0L) }
        var duration by remember { mutableLongStateOf(0L) }
        var frameNanos by remember { mutableLongStateOf(0L) }
        LaunchedEffect(Unit) {
            while (true) {
                withFrameNanos { frameNanos = it }
                val p = player
                if (tap.needsBase && p != null && p.playbackState == Player.STATE_READY) {
                    tap.basePositionMs = p.currentPosition; tap.needsBase = false
                }
                position = p?.currentPosition ?: 0
                duration = p?.duration?.takeIf { it > 0 } ?: 0
                now = System.currentTimeMillis()
            }
        }
        // Every so often tell HA where we are (cheap, and lets dashboards show progress).
        LaunchedEffect(req) { while (true) { delay(15_000); publish() } }

        Box(Modifier.fillMaxSize().background(Bg)) {
            if (hasVideo) {
                // Keyed on playerGen: a watchdog rebuild gets a brand-new PlayerView and video surface.
                key(playerGen) {
                    AndroidView(
                        factory = { ctx ->
                            PlayerView(ctx).apply {
                                useController = false
                                resizeMode = AspectRatioFrameLayout.RESIZE_MODE_FIT
                                setShutterBackgroundColor(AColor.BLACK)
                                keepScreenOn = false
                                player = this@MediaPlayerActivity.player
                            }
                        },
                        update = { if (it.player !== player) it.player = player },
                        modifier = Modifier.fillMaxSize(),
                    )
                }
                val showOverlay = !isPlaying || now < overlayUntil || error != null
                AnimatedVisibility(showOverlay, enter = fadeIn(), exit = fadeOut()) {
                    Box(Modifier.fillMaxSize().background(
                        Brush.verticalGradient(0f to Color.Black.copy(alpha = 0.65f), 0.3f to Color.Transparent,
                            0.7f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.75f)))) {
                        Header(req, Modifier.align(Alignment.TopStart))
                        Progress(position, duration, Modifier.align(Alignment.BottomCenter))
                    }
                }
            } else if (req != null) {
                AudioScene(req, position, duration, frameNanos)
            }
            if (req == null || (buffering && !isPlaying && !ended && error == null)) {
                Status(if (req == null) "Waiting…" else "Loading…", null)
            }
            if (!isPlaying && !buffering && !ended && error == null && req != null) {
                Status("Paused", Icons.Filled.Pause)
            }
            if (ended) Status("Done", null)
            error?.let { Status("Couldn't play this", null, it) }
        }
    }

    @Composable
    private fun Header(req: MediaRequest?, modifier: Modifier = Modifier) {
        Column(modifier.padding(start = 64.dp, top = 44.dp, end = 64.dp)) {
            Text("${app.config.displayName.uppercase()} · NOW PLAYING", color = Accent, fontSize = 14.sp,
                fontWeight = FontWeight.SemiBold, letterSpacing = 3.sp)
            Spacer(Modifier.height(8.dp))
            Text(req?.displayTitle ?: "", color = Color.White, fontSize = 40.sp, fontWeight = FontWeight.Bold,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            req?.subtitle?.let {
                Spacer(Modifier.height(4.dp))
                Text(it, color = Color.White.copy(alpha = 0.7f), fontSize = 20.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }

    @Composable
    private fun Status(label: String, icon: ImageVector?, detail: String? = null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Column(
                Modifier.clip(RoundedCornerShape(28.dp)).background(Color.Black.copy(alpha = 0.6f))
                    .padding(horizontal = 40.dp, vertical = 24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                if (icon != null) Icon(icon, null, tint = Color.White, modifier = Modifier.size(64.dp))
                Text(label, color = Color.White, fontSize = 28.sp, fontWeight = FontWeight.SemiBold)
                detail?.let { Text(it, color = Color.White.copy(alpha = 0.7f), fontSize = 16.sp, maxLines = 3) }
            }
        }
    }

    @Composable
    private fun Progress(position: Long, duration: Long, modifier: Modifier = Modifier) {
        Column(modifier.fillMaxWidth().padding(horizontal = 64.dp, vertical = 36.dp)) {
            Canvas(Modifier.fillMaxWidth().height(6.dp)) {
                val r = CornerRadius(size.height / 2)
                drawRoundRect(Color.White.copy(alpha = 0.18f), cornerRadius = r)
                val f = if (duration > 0) (position.toFloat() / duration).coerceIn(0f, 1f) else 0f
                drawRoundRect(Brush.horizontalGradient(listOf(Accent, Magenta)), size = Size(size.width * f, size.height), cornerRadius = r)
            }
            Spacer(Modifier.height(10.dp))
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(fmt(position), color = Color.White.copy(alpha = 0.75f), fontSize = 16.sp)
                Text(if (duration > 0) "-" + fmt(duration - position) else "", color = Color.White.copy(alpha = 0.75f), fontSize = 16.sp)
            }
        }
    }

    @Composable
    private fun AudioScene(req: MediaRequest, position: Long, duration: Long, frameNanos: Long) {
        val raw = remember { FloatArray(SpectrumTap.BANDS) }
        val smooth = remember { FloatArray(SpectrumTap.BANDS) }
        val levelBox = remember { FloatArray(1) }

        // Pull the bands for the current position once per frame, with fast attack / slow decay.
        val l = tap.snapshot(position, raw)
        val playing = isPlaying
        for (i in raw.indices) {
            val target = if (playing) raw[i] else 0f
            smooth[i] += (target - smooth[i]) * if (target > smooth[i]) 0.55f else 0.12f
        }
        levelBox[0] += ((if (playing) l else 0f) - levelBox[0]) * 0.15f
        val level = levelBox[0]
        val t = frameNanos / 1e9f

        Box(Modifier.fillMaxSize()) {
            // Slow aurora that breathes with loudness.
            Canvas(Modifier.fillMaxSize()) {
                val w = size.width; val h = size.height
                val blobs = listOf(Triple(Accent, 0.13f, 0f), Triple(Magenta, 0.09f, 2.1f), Triple(Teal, 0.07f, 4.2f))
                for ((c, speed, phase) in blobs) {
                    val cx = w * (0.5f + 0.32f * cos(t * speed + phase))
                    val cy = h * (0.45f + 0.25f * sin(t * speed * 1.3f + phase))
                    val r = max(w, h) * (0.42f + 0.18f * level)
                    drawCircle(Brush.radialGradient(listOf(c.copy(alpha = 0.20f + 0.25f * level), Color.Transparent),
                        center = Offset(cx, cy), radius = r), radius = r, center = Offset(cx, cy))
                }
            }

            Header(req, Modifier.align(Alignment.TopStart))
            Clock(Modifier.align(Alignment.TopEnd))

            val text = req.text
            if (text != null) {
                Row(Modifier.fillMaxSize().padding(top = 150.dp, bottom = 110.dp, start = 64.dp, end = 64.dp)) {
                    Teleprompter(text, position, duration, Modifier.weight(1.35f).fillMaxHeight())
                    Spacer(Modifier.width(48.dp))
                    Box(Modifier.weight(1f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        Ring(req, smooth, level, t, Modifier.fillMaxSize())
                    }
                }
            } else {
                Box(Modifier.fillMaxSize().padding(top = 120.dp, bottom = 230.dp), contentAlignment = Alignment.Center) {
                    Ring(req, smooth, level, t, Modifier.fillMaxSize())
                }
                Skyline(smooth, Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(150.dp).padding(bottom = 96.dp))
            }
            Progress(position, duration, Modifier.align(Alignment.BottomCenter))
        }
    }

    /** Circular spectrum around artwork (or an equalizer glyph). */
    @Composable
    private fun Ring(req: MediaRequest, bands: FloatArray, level: Float, t: Float, modifier: Modifier) {
        BoxWithConstraints(modifier, contentAlignment = Alignment.Center) {
            val side = min(maxWidth.value, maxHeight.value)
            val baseDp = side * 0.25f
            val discDp = baseDp * 2f * 0.86f
            Canvas(Modifier.fillMaxSize()) {
                val c = center
                val base = baseDp.dp.toPx()
                val reach = side.dp.toPx() * 0.22f
                val n = bands.size * 2
                val stroke = 5.dp.toPx()
                val spin = t * 0.08f
                drawCircle(Brush.radialGradient(listOf(Accent.copy(alpha = 0.30f + 0.45f * level), Color.Transparent),
                    center = c, radius = base * (1.25f + 0.3f * level)), radius = base * (1.25f + 0.3f * level), center = c)
                for (i in 0 until n) {
                    // Mirror so the lows sit at the top and the highs meet at the bottom.
                    val b = if (i < bands.size) bands[i] else bands[n - 1 - i]
                    val a = (i.toFloat() / n) * 2f * PI.toFloat() - PI.toFloat() / 2 + spin
                    val len = 4f + b * reach
                    val r0 = base + 6f
                    val start = Offset(c.x + cos(a) * r0, c.y + sin(a) * r0)
                    val end = Offset(c.x + cos(a) * (r0 + len), c.y + sin(a) * (r0 + len))
                    val col = lerp(Accent, Magenta, (if (i < bands.size) i else n - 1 - i).toFloat() / bands.size)
                    drawLine(col.copy(alpha = 0.35f + 0.65f * b), start, end, strokeWidth = stroke, cap = StrokeCap.Round)
                }
                drawCircle(Accent.copy(alpha = 0.25f + 0.5f * level), radius = base * 0.9f, center = c,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 2.dp.toPx()))
            }
            val img = req.image
            Box(Modifier.size(discDp.dp).clip(CircleShape).background(Color(0xFF15151E)), contentAlignment = Alignment.Center) {
                if (img != null) AsyncImage(model = img, contentDescription = null, contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize())
                else Icon(Icons.Filled.GraphicEq, null, tint = Accent.copy(alpha = (0.55f + 0.45f * level).coerceAtMost(1f)),
                    modifier = Modifier.size((discDp * 0.45f).dp))
            }
        }
    }

    /** Mirrored bar skyline along the bottom. */
    @Composable
    private fun Skyline(bands: FloatArray, modifier: Modifier) {
        Canvas(modifier.padding(horizontal = 64.dp)) {
            val n = bands.size * 2
            val gap = size.width / n
            val barW = gap * 0.62f
            val mid = size.height * 0.72f
            for (i in 0 until n) {
                val half = bands.size
                val bi = if (i < half) half - 1 - i else i - half
                val v = bands[bi]
                val h = 4f + v * mid
                val x = i * gap + (gap - barW) / 2
                val col = lerp(Accent, Magenta, bi.toFloat() / half)
                drawRoundRect(Brush.verticalGradient(listOf(col, col.copy(alpha = 0.5f)), startY = mid - h, endY = mid),
                    topLeft = Offset(x, mid - h), size = Size(barW, h), cornerRadius = CornerRadius(barW / 2))
                drawRoundRect(col.copy(alpha = 0.14f), topLeft = Offset(x, mid + 4f), size = Size(barW, h * 0.35f),
                    cornerRadius = CornerRadius(barW / 2))
            }
        }
    }

    /** Text that scrolls in step with playback, so a read-aloud report stays roughly in sync. */
    @Composable
    private fun Teleprompter(text: String, position: Long, duration: Long, modifier: Modifier) {
        val scroll = rememberScrollState()
        LaunchedEffect(position / 100, scroll.maxValue) {
            if (duration > 0 && scroll.maxValue > 0) {
                // Hold the top for the first few percent, finish slightly before the end.
                val f = ((position.toFloat() / duration - 0.04f) / 0.9f).coerceIn(0f, 1f)
                scroll.scrollTo((f * scroll.maxValue).toInt())
            }
        }
        Box(modifier.clip(RoundedCornerShape(24.dp)).background(Color.White.copy(alpha = 0.05f))
            .drawWithContent {
                drawContent()
                val fade = 48.dp.toPx()
                drawRect(Brush.verticalGradient(listOf(Bg.copy(alpha = 0.9f), Color.Transparent), endY = fade))
                drawRect(Brush.verticalGradient(listOf(Color.Transparent, Bg.copy(alpha = 0.9f)),
                    startY = size.height - fade, endY = size.height), topLeft = Offset(0f, size.height - fade))
            }) {
            Column(Modifier.fillMaxSize().verticalScroll(scroll).padding(horizontal = 40.dp, vertical = 48.dp)) {
                text.split(Regex("\n\\s*\n")).forEach { para ->
                    Text(para.trim(), color = Color.White.copy(alpha = 0.92f), fontSize = 26.sp, lineHeight = 38.sp)
                    Spacer(Modifier.height(22.dp))
                }
                Spacer(Modifier.height(120.dp))
            }
        }
    }

    @Composable
    private fun Clock(modifier: Modifier) {
        var label by remember { mutableStateOf("") }
        LaunchedEffect(Unit) {
            val f = SimpleDateFormat("h:mm", Locale.getDefault())
            while (true) { label = f.format(Date()); delay(5_000) }
        }
        Text(label, color = Color.White.copy(alpha = 0.8f), fontSize = 34.sp, fontWeight = FontWeight.Light,
            modifier = modifier.padding(top = 40.dp, end = 64.dp))
    }

    companion object {
        const val EXTRA_REQUEST = "request"
        @Volatile private var current: WeakReference<MediaPlayerActivity>? = null

        private val Bg = Color(0xFF0B0B10)
        private val Accent = Color(0xFFF5A524)
        private val Magenta = Color(0xFFE0457B)
        private val Teal = Color(0xFF2EC4B6)
        private val HANDLED = setOf(
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE, KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY, KeyEvent.KEYCODE_MEDIA_PAUSE, KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD,
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_INFO,
            KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_MEDIA_STOP, KeyEvent.KEYCODE_ESCAPE,
        )

        private fun fmt(ms: Long): String {
            val s = max(0, ms / 1000)
            return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, s / 60 % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
        }

        private fun lerp(a: Color, b: Color, f: Float) = Color(
            a.red + (b.red - a.red) * f, a.green + (b.green - a.green) * f, a.blue + (b.blue - a.blue) * f, 1f)

        /** Entry point for Commands: play_media starts/replaces; the rest steer the running player. */
        fun play(context: Context, data: JSONObject) {
            val req = MediaRequest.parse(data) ?: run { context.app.log("play_media without url: $data"); return }
            wake(context)
            context.startActivity(Intent(context, MediaPlayerActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
                .putExtra(EXTRA_REQUEST, req.toJson().toString()))
        }

        fun control(context: Context, cmd: String, data: JSONObject) {
            val a = current?.get()
            if (a == null) context.app.log("$cmd: nothing playing") else a.control(cmd, data)
        }

        @Suppress("DEPRECATION")
        private fun wake(context: Context) {
            try {
                val pm = context.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
                if (!pm.isInteractive) {
                    pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "tvlauncher:media").acquire(10_000)
                }
            } catch (_: Exception) {
            }
        }
    }
}
