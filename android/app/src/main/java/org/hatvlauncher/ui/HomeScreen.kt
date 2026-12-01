@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package org.hatvlauncher.ui

import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Lightbulb
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.ChatBubbleOutline
import androidx.compose.material.icons.outlined.GraphicEq
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Sms
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import androidx.tv.material3.Border
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import org.hatvlauncher.R
import org.hatvlauncher.actions.ActionRunner
import org.hatvlauncher.app
import org.hatvlauncher.companion.CompanionClient
import org.hatvlauncher.config.Action
import org.hatvlauncher.config.Config
import org.hatvlauncher.config.Tile
import org.hatvlauncher.visualizer.VisualizerActivity
import org.hatvlauncher.visualizer.VisualizerConfig
import org.hatvlauncher.plex.PlexClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// The design was drawn on a 1920x1080 canvas; TVs run at 960x540dp, so 1 design px = 0.5dp.
internal val Number.u: Dp get() = (toFloat() / 2f).dp
internal val Number.t: TextUnit get() = (toFloat() / 2f).sp

internal val Ink = Color(0xFFF7F3EC)
internal val Muted = Color(0x9EF7F3EC)
internal val Faint = Color(0x61F7F3EC)
internal val Accent = Color(0xFFFFD27A)
internal val Glass = Color(0x17FFFFFF)
internal val Night = Color(0xFF07070A)

@Composable
fun HomeScreen(config: Config, refreshKey: Int, onOpenJam: () -> Unit, onOpenAssistant: () -> Unit = {}) {
    val context = LocalContext.current
    val app = context.app
    val settingsVersion by app.settings.version.collectAsState()
    var continueWatching by remember { mutableStateOf<List<PlexClient.Item>>(emptyList()) }
    var playlists by remember { mutableStateOf<List<CompanionClient.Playlist>>(emptyList()) }
    var selected by remember { mutableStateOf<PlexClient.Item?>(null) }
    var hero by remember { mutableStateOf<PlexClient.Hero?>(null) }
    val firstFocus = remember { FocusRequester() }

    LaunchedEffect(refreshKey, config) {
        val cw = withContext(Dispatchers.IO) { app.plex.continueWatching() }
        continueWatching = cw
        if (selected == null || cw.none { it.ratingKey == selected?.ratingKey }) selected = cw.firstOrNull()
        playlists = withContext(Dispatchers.IO) { app.companion.recentPlaylists(config.raw.optInt("spotifyRecentCount", 6)) }
    }
    // Debounced so scrolling along Up next doesn't start a stream per card.
    LaunchedEffect(selected, settingsVersion, refreshKey) {
        val item = selected ?: return@LaunchedEffect
        hero = PlexClient.Hero(null, 0, app.plex.imageUrl(item.art ?: item.thumb, 1920, 1080), "Still")
        delay(700)
        hero = withContext(Dispatchers.IO) { app.plex.hero(item, app.settings) }
    }

    val handle: (Action) -> Unit = { action ->
        when {
            action is Action.Builtin && action.name == "jam" -> onOpenJam()
            action is Action.Builtin && action.name == "assistant" -> onOpenAssistant()
            else -> ActionRunner.run(context, action)
        }
    }

    Box(Modifier.fillMaxSize().background(Night)) {
        HeroLayer(hero, sound = app.settings.previewSound, stillAfterSeconds = app.settings.stillAfterSeconds, resumeKey = refreshKey)
        Box(Modifier.fillMaxSize().background(Brush.horizontalGradient(
            0f to Night.copy(alpha = .94f), .42f to Night.copy(alpha = .6f), .72f to Night.copy(alpha = .05f))))
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
            .36f to Color.Transparent, .66f to Night.copy(alpha = .9f), 1f to Night)))
        hero?.let { h ->
            if (h.videoUrl != null) Text(h.label, color = Muted, fontSize = 15.t,
                modifier = Modifier.align(Alignment.TopEnd).padding(top = 440.u, end = 80.u)
                    .background(Color(0x59000000), RoundedCornerShape(50)).padding(horizontal = 14.u, vertical = 9.u))
        }

        // The hero text and Resume stay put; only the rows underneath scroll.
        InfoBlock(selected, firstFocus) { selected?.let { openInPlex(context, it) } }
        LazyColumn(Modifier.fillMaxSize().padding(top = 560.u), contentPadding = PaddingValues(top = 14.u, bottom = 260.u)) {
            if (continueWatching.isNotEmpty()) item {
                Row_("Up next") {
                    items(continueWatching, key = { it.ratingKey }) { item ->
                        UpNextCard(item, onFocus = { selected = item }) { openInPlex(context, item) }
                    }
                }
            }
            item {
                val tiles = config.launch.filter { it.label !in app.settings.hiddenLaunch }
                val extras = app.settings.extraApps
                Row_(if (tiles.any { it.action is Action.Hdmi }) "Apps & inputs" else "Apps") {
                    items(tiles.size) { i -> AppTile(tiles[i]) { handle(tiles[i].action) } }
                    items(extras.size) { i ->
                        val pkg = extras[i]
                        AppTile(Tile(pkg, null, null, null, null, Action.App(listOf(pkg)), null)) { handle(Action.App(listOf(pkg))) }
                    }
                }
            }
            // Always: YouTube (Watch Later) first, then Spotify Liked Songs, then the recent playlists.
            val pinnedUris = config.spotify.mapNotNull { (it.action as? Action.DeepLink)?.uri }.toSet()
            val recents = playlists.filter { it.uri !in pinnedUris }
            if (config.youtube.isNotEmpty() || config.spotify.isNotEmpty() || recents.isNotEmpty()) item {
                Row_("Watch & listen", logo = R.drawable.logo_youtube, logoTint = Color(0xFFFF0000),
                    logo2 = R.drawable.logo_spotify, logo2Tint = Color(0xFF1DB954)) {
                    items(config.youtube.size) { i -> val tl = config.youtube[i]
                        SquareCard(tl.label, tl.subtitle ?: "Playlist", tl.image, R.drawable.logo_youtube, Color(0xFFFF3B30),
                            fallback = Brush.linearGradient(listOf(Color(0xFF2A0B0B), Color(0xFF7A1414)))) { handle(tl.action) }
                    }
                    items(config.spotify.size) { i -> val tl = config.spotify[i]
                        SquareCard(tl.label, tl.subtitle ?: "Spotify", tl.image, R.drawable.logo_spotify, Color(0xFF1DB954),
                            fallback = Brush.linearGradient(listOf(Color(0xFF3B0764), Color(0xFF6D28D9), Color(0xFFC4B5FD)))) { handle(tl.action) }
                    }
                    items(recents, key = { it.uri }) { p ->
                        SquareCard(p.name, p.owner ?: "Playlist", p.image, R.drawable.logo_spotify, Color(0xFF1DB954)) {
                            handle(Action.DeepLink(p.uri, listOf("com.spotify.tv.android", "com.spotify.music")))
                        }
                    }
                }
            }
            // Your own rows from config "extraRows": [{"title": "Games", "tiles": [...]}]
            config.extraRows.filter { it.tiles.isNotEmpty() }.forEach { row ->
                item {
                    Row_(row.title) { items(row.tiles.size) { i -> AppTile(row.tiles[i]) { handle(row.tiles[i].action) } } }
                }
            }
        }

        TopBar(config, Modifier.align(Alignment.TopStart), handle)
    }
    LaunchedEffect(Unit) { delay(300); runCatching { firstFocus.requestFocus() } }
}

private fun openInPlex(context: android.content.Context, item: PlexClient.Item) {
    val app = context.app
    val link = app.plex.deepLink(item.ratingKey)
    ActionRunner.run(context, if (link != null) Action.DeepLink(link, listOf("com.plexapp.android")) else Action.App(listOf("com.plexapp.android")))
}

// ---------------------------------------------------------------- hero

@OptIn(UnstableApi::class)
@Composable
private fun HeroLayer(hero: PlexClient.Hero?, sound: Boolean, stillAfterSeconds: Int, resumeKey: Int) {
    val context = LocalContext.current
    val app = context.app
    val player = remember {
        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(OkHttpDataSource.Factory(app.http)))
            .build().apply { repeatMode = Player.REPEAT_MODE_OFF }
    }
    var showVideo by remember { mutableStateOf(false) }
    val videoAlpha by animateFloatAsState(if (showVideo) 1f else 0f, tween(1400), label = "video")

    DisposableEffect(player) {
        val l = object : Player.Listener { override fun onRenderedFirstFrame() { showVideo = true } }
        player.addListener(l)
        onDispose { player.removeListener(l); player.release() }
    }
    // Never stream behind Plex/Spotify: stop as soon as the launcher isn't visible.
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_STOP) { player.stop(); showVideo = false } }
        lifecycle.addObserver(obs)
        onDispose { lifecycle.removeObserver(obs) }
    }
    LaunchedEffect(hero?.videoUrl, resumeKey) {
        showVideo = false
        player.stop()
        val url = hero?.videoUrl ?: return@LaunchedEffect
        player.volume = if (sound) 1f else 0f
        player.setMediaItem(MediaItem.fromUri(url))
        player.repeatMode = if (stillAfterSeconds <= 0) Player.REPEAT_MODE_ONE else Player.REPEAT_MODE_OFF
        player.prepare()
        if (hero.startMs > 0) player.seekTo(hero.startMs)
        player.playWhenReady = true
        if (stillAfterSeconds > 0) {
            delay(stillAfterSeconds * 1000L)
            showVideo = false          // fade to the 16:9 still
            delay(1500)
            player.stop()
        }
    }
    LaunchedEffect(sound) { player.volume = if (sound) 1f else 0f }

    Box(Modifier.fillMaxSize()) {
        AsyncImage(model = hero?.stillUrl, contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        AndroidView(
            factory = { ctx ->
                (android.view.LayoutInflater.from(ctx).inflate(R.layout.hero_player, null) as PlayerView).apply {
                    this.player = player
                }
            },
            modifier = Modifier.fillMaxSize().alpha(videoAlpha),
        )
    }
}

@Composable
private fun InfoBlock(item: PlexClient.Item?, firstFocus: FocusRequester, onResume: () -> Unit) {
    Column(Modifier.padding(start = 80.u, top = 200.u).width(900.u)) {
        Text(if (item == null) "Welcome home" else "CONTINUE WATCHING", color = Accent, fontSize = 16.t, letterSpacing = 3.t)
        Text(item?.title ?: "Nothing in progress", color = Ink, fontSize = 92.t, lineHeight = 92.t,
            fontFamily = FontFamily.Serif, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(top = 16.u, bottom = 14.u))
        if (item != null) {
            val left = if (item.remainingMin > 0) " · ${item.remainingMin} min left" else ""
            Text(item.subtitle + left, color = Muted, fontSize = 22.t, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Box(Modifier.padding(top = 24.u, bottom = 28.u).width(420.u).height(5.u).clip(RoundedCornerShape(3.u)).background(Color(0x2EFFFFFF))) {
                Box(Modifier.fillMaxHeight().fillMaxWidth(item.progress).background(Accent))
            }
        } else Spacer(Modifier.height(60.u))
        Row {
            PillButton("Resume", Icons.Filled.PlayArrow, Modifier.focusRequester(firstFocus), onResume)
            Spacer(Modifier.width(12.u))
            PillButton("Details", null, Modifier, onResume)
        }
    }
}

@Composable
private fun PillButton(label: String, icon: ImageVector?, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.u)
    Surface(
        onClick = onClick, modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(containerColor = Color(0x24FFFFFF), contentColor = Ink,
            focusedContainerColor = Accent, focusedContentColor = Color(0xFF1B1300)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.05f),
    ) {
        Row(Modifier.padding(horizontal = 30.u, vertical = 16.u), verticalAlignment = Alignment.CenterVertically) {
            icon?.let { Icon(it, null, Modifier.size(26.u)); Spacer(Modifier.width(10.u)) }
            Text(label, fontSize = 20.t, fontWeight = FontWeight.SemiBold)
        }
    }
}

// ---------------------------------------------------------------- top bar

@Composable
private fun TopBar(config: Config, modifier: Modifier, handle: (Action) -> Unit) {
    val context = LocalContext.current
    val app = context.app
    val entities by app.ha.entities.collectAsState()
    val connected by app.ha.connected.collectAsState()
    var now by remember { mutableStateOf(Date()) }
    LaunchedEffect(Unit) { while (true) { now = Date(); delay(10_000) } }
    val weather = entities[config.weatherEntity ?: ""]
    val wx = weather?.let { w ->
        val t = w.attributes.opt("temperature")?.toString()?.substringBefore('.')
        " · ${t ?: ""}${w.attributes.optString("temperature_unit", "°").take(1)} ${w.state.replace('-', ' ')}"
    } ?: ""
    Row(modifier.fillMaxWidth().padding(start = 80.u, end = 80.u, top = 40.u), verticalAlignment = Alignment.CenterVertically) {
        Text(SimpleDateFormat("h:mm", Locale.getDefault()).format(now), color = Ink, fontSize = 30.t, fontWeight = FontWeight.Medium)
        Box(Modifier.padding(horizontal = 18.u).width(1.u).height(22.u).background(Color(0x4DFFFFFF)))
        Text(config.displayName + wx, color = Muted, fontSize = 18.t)
        if (!connected && config.ha != null) Text("  · Home Assistant offline", color = Faint, fontSize = 15.t)
        Spacer(Modifier.weight(1f))
        config.scenes.forEach { tile -> RoundAction(tile.label, tile.icon) { runScene(context, tile, handle) }; Spacer(Modifier.width(14.u)) }
        if (VisualizerConfig.read(config).enabled) {
            RoundAction("Visualizer", "visualizer") { VisualizerActivity.open(context, hub = null, fromUser = true) }
            Spacer(Modifier.width(14.u))
        }
        if (app.assistant.enabled) {
            RoundAction(app.assistant.name, "assistant") { handle(Action.Builtin("assistant")) }
            Spacer(Modifier.width(14.u))
        }
        Spacer(Modifier.width(18.u))
        RoundAction("Screensaver", "screensaver") { handle(Action.Screensaver(null)) }
        Spacer(Modifier.width(14.u))
        RoundAction("Settings", "settings") { handle(Action.Builtin("tv_settings")) }
    }
}

/**
 * Scene buttons say what happened: "Colorful sent", or why nothing changed. When the scene names a
 * statusEntity (e.g. input_text.living_room_scene_status), it is read back and surfaced if no light answered.
 */
private fun runScene(context: android.content.Context, tile: Tile, handle: (Action) -> Unit) {
    val action = tile.action
    if (action !is Action.Ha) return handle(action)
    val app = context.app
    fun toast(text: String) = app.scope.launch(Dispatchers.Main) {
        android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_LONG).show()
    }
    app.ha.callService(action.service, action.data) { ok ->
        if (!ok) { toast("${tile.label}: Home Assistant didn't answer"); return@callService }
        toast("${tile.label} ✓")
        val entity = tile.statusEntity ?: return@callService
        app.scope.launch {
            delay(3_500)
            val status = app.ha.fetchState(entity) ?: return@launch
            if (status.startsWith("no_eligible") || status.contains("unavailable=") && !status.contains("unavailable=0")) {
                val offline = Regex("unavailable=(\\d+)").find(status)?.groupValues?.get(1)
                toast(if (status.startsWith("no_eligible")) "${tile.label}: no lights answered — ${offline ?: "they're"} offline in Home Assistant"
                      else "${tile.label}: $offline light(s) are offline in Home Assistant")
            }
        }
    }
}

@Composable
private fun RoundAction(label: String, icon: String?, onClick: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Box(contentAlignment = Alignment.TopCenter) {
        Surface(
            onClick = onClick,
            modifier = Modifier.size(64.u).onFocusChanged { focused = it.isFocused },
            shape = ClickableSurfaceDefaults.shape(CircleShape),
            colors = ClickableSurfaceDefaults.colors(containerColor = Glass, contentColor = Ink,
                focusedContainerColor = Ink, focusedContentColor = Color(0xFF111111)),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.1f),
        ) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { ActionGlyph(icon, focused) } }
        if (focused) Text(label, color = Ink, fontSize = 15.t, fontWeight = FontWeight.Medium, maxLines = 1,
            modifier = Modifier.offset(y = 76.u).wrapContentSize(unbounded = true)
                .background(Color(0x99000000), RoundedCornerShape(8.u)).padding(horizontal = 12.u, vertical = 6.u))
    }
}

@Composable
private fun ActionGlyph(icon: String?, focused: Boolean) {
    val size = Modifier.size(30.u)
    when (icon) {
        "colorful", "shuffle", "party" -> Canvas(size) {
            val r = this.size.minDimension * .22f
            drawCircle(Color(0xFFF43F5E), r, Offset(this.size.width * .34f, this.size.height * .38f))
            drawCircle(Color(0xFF8B5CF6).copy(alpha = .9f), r, Offset(this.size.width * .66f, this.size.height * .38f))
            drawCircle(Color(0xFF22D3EE).copy(alpha = .9f), r, Offset(this.size.width * .5f, this.size.height * .66f))
        }
        "warm", "lightbulb" -> Icon(Icons.Filled.Lightbulb, null, size, tint = Color(0xFFFFC56B))
        "movie", "dark", "night", "moon" -> Icon(Icons.Filled.Bedtime, null, size)
        "spotify", "jam" -> Image(painterResource(R.drawable.logo_spotify), null, size,
            colorFilter = ColorFilter.tint(if (focused) Color(0xFF128C3E) else Color(0xFF1DB954)))
        "discord" -> Image(painterResource(R.drawable.logo_discord), null, size, colorFilter = ColorFilter.tint(Color(0xFF5865F2)))
        "messages", "chat", "share" -> Icon(Icons.Outlined.Sms, null, size)
        "screensaver" -> Icon(Icons.Outlined.AutoAwesome, null, size)
        "visualizer" -> Icon(Icons.Outlined.GraphicEq, null, size)
        "assistant" -> Icon(Icons.Outlined.ChatBubbleOutline, null, size)
        "settings" -> Icon(Icons.Outlined.Settings, null, size)
        "restore" -> Icon(Icons.Filled.Restore, null, size)
        "power" -> Icon(Icons.Filled.PowerSettingsNew, null, size)
        else -> Icon(Icons.Outlined.AutoAwesome, null, size)
    }
}

// ---------------------------------------------------------------- rows & cards

@Composable
private fun Row_(title: String, logo: Int? = null, logoTint: Color = Muted, logo2: Int? = null, logo2Tint: Color = Muted, content: androidx.compose.foundation.lazy.LazyListScope.() -> Unit) {
    Column(Modifier.padding(bottom = 26.u)) {
        Row(Modifier.padding(start = 80.u, bottom = 12.u), verticalAlignment = Alignment.CenterVertically) {
            logo?.let { Image(painterResource(it), null, Modifier.size(18.u), colorFilter = ColorFilter.tint(logoTint)); Spacer(Modifier.width(10.u)) }
            logo2?.let { Image(painterResource(it), null, Modifier.size(18.u), colorFilter = ColorFilter.tint(logo2Tint)); Spacer(Modifier.width(10.u)) }
            Text(title, color = Muted, fontSize = 17.t, fontWeight = FontWeight.Medium)
        }
        LazyRow(contentPadding = PaddingValues(horizontal = 80.u, vertical = 8.u), horizontalArrangement = Arrangement.spacedBy(18.u), content = content)
    }
}

@Composable
private fun focusBorder(shape: RoundedCornerShape) =
    ClickableSurfaceDefaults.border(focusedBorder = Border(BorderStroke(3.u, Accent), shape = shape))

@Composable
private fun UpNextCard(item: PlexClient.Item, onFocus: () -> Unit, onClick: () -> Unit) {
    val app = LocalContext.current.app
    val shape = RoundedCornerShape(12.u)
    Surface(
        onClick = onClick,
        modifier = Modifier.width(280.u).height(158.u).onFocusChanged { if (it.isFocused) onFocus() },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(containerColor = Glass, focusedContainerColor = Glass),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.07f),
        border = focusBorder(shape),
    ) {
        // The show's or movie's own landscape art with its title logo, so cards read at a glance
        // (episode screenshots all look alike). No logo: the title in text instead.
        val artUrl = app.plex.imageUrl(item.art ?: item.thumb, 560, 316)
        var logoFailed by remember(item.ratingKey) { mutableStateOf(item.logo == null) }
        AsyncImage(model = artUrl, contentDescription = item.title,
            contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
        Box(Modifier.fillMaxSize().background(Brush.verticalGradient(.35f to Color.Transparent, 1f to Color(0xCC000000))))
        if (!logoFailed) AsyncImage(model = app.plex.imageUrl(item.logo, 400, 160, fit = true), contentDescription = null,
            contentScale = ContentScale.Fit, alignment = Alignment.BottomStart,
            modifier = Modifier.align(Alignment.BottomStart).padding(start = 16.u, end = 60.u, bottom = 18.u).fillMaxWidth().height(62.u),
            onError = { logoFailed = true })
        else Text(item.title, color = Ink, fontSize = 20.t, fontWeight = FontWeight.SemiBold, maxLines = 2,
            modifier = Modifier.align(Alignment.BottomStart).padding(start = 16.u, end = 16.u, bottom = 16.u))
        if (item.progress > 0f) Box(Modifier.align(Alignment.BottomStart).fillMaxWidth().height(5.u).background(Color(0x80000000))) {
            Box(Modifier.fillMaxHeight().fillMaxWidth(item.progress).background(Accent))
        }
    }
}

/** Installed apps show their own TV banner (the genuine app art); HDMI tiles show the console's logo. */
@Composable
private fun AppTile(tile: Tile, onClick: () -> Unit) {
    val context = LocalContext.current
    val shape = RoundedCornerShape(22.u)
    val pkg = (tile.action as? Action.App)?.packages?.let { ActionRunner.firstInstalled(context, it) }
    val art = remember(pkg) { pkg?.let { AppArt.load(context, it) } }
    val brand = tile.color?.let { runCatching { Color(android.graphics.Color.parseColor(it)) }.getOrNull() }
    val logo = when (tile.icon) {
        "playstation" -> R.drawable.logo_playstation
        "xbox" -> R.drawable.logo_xbox
        "switch", "nintendoswitch" -> R.drawable.logo_nintendoswitch
        "plex" -> R.drawable.logo_plex
        "spotify" -> R.drawable.logo_spotify
        "youtube" -> R.drawable.logo_youtube
        else -> null
    }
    Surface(
        onClick = onClick,
        modifier = Modifier.width(280.u).height(158.u),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(containerColor = brand ?: Glass, focusedContainerColor = brand ?: Glass),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
        border = focusBorder(shape),
    ) {
        when {
            art?.banner != null -> Image(art.banner.asImageBitmap(), tile.label, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            art?.icon != null -> Image(art.icon.asImageBitmap(), tile.label, Modifier.align(Alignment.Center).size(88.u))
            logo != null -> Image(painterResource(logo), tile.label, Modifier.align(Alignment.Center).height(64.u).width(160.u),
                colorFilter = ColorFilter.tint(Color.White))
            else -> Text(art?.label ?: tile.label, color = Ink, fontSize = 20.t, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.align(Alignment.Center))
        }
    }
}

@Composable
private fun SquareCard(title: String, caption: String, image: String?, logo: Int, logoTint: Color,
                       fallback: Brush = Brush.linearGradient(listOf(Color(0xFF1E1B2E), Color(0xFF3B2F5C))), onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.u)
    Column(Modifier.width(200.u)) {
        Surface(
            onClick = onClick,
            modifier = Modifier.size(200.u),
            shape = ClickableSurfaceDefaults.shape(shape),
            colors = ClickableSurfaceDefaults.colors(containerColor = Glass, focusedContainerColor = Glass),
            scale = ClickableSurfaceDefaults.scale(focusedScale = 1.07f),
            border = focusBorder(shape),
        ) {
            if (image != null) AsyncImage(model = image, contentDescription = title, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize())
            else Box(Modifier.fillMaxSize().background(fallback)) {
                Text(title, color = Ink, fontSize = 22.t, fontWeight = FontWeight.SemiBold, lineHeight = 23.t,
                    modifier = Modifier.align(Alignment.BottomStart).padding(14.u))
            }
            Image(painterResource(logo), null, Modifier.align(Alignment.TopEnd).padding(12.u).size(22.u), colorFilter = ColorFilter.tint(logoTint))
        }
        Text(if (image != null) title else caption, color = if (image != null) Ink else Muted, fontSize = 15.t,
            maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 10.u))
    }
}

/** Banner / icon / label for an installed package, straight from the system. */
internal object AppArt {
    data class Art(val label: String, val banner: android.graphics.Bitmap?, val icon: android.graphics.Bitmap?)
    private val cache = mutableMapOf<String, Art>()

    fun load(context: android.content.Context, pkg: String): Art? = cache[pkg] ?: runCatching {
        val pm = context.packageManager
        val info = pm.getApplicationInfo(pkg, 0)
        val launch = ActionRunner.launchIntent(context, pkg)
        val activityBanner = launch?.component?.let { runCatching { pm.getActivityBanner(it) }.getOrNull() }
        val banner = activityBanner ?: pm.getApplicationBanner(info)
        Art(pm.getApplicationLabel(info).toString(),
            banner?.toBitmap(640, 360),
            if (banner == null) pm.getApplicationIcon(info).toBitmap(192, 192) else null)
    }.getOrNull()?.also { cache[pkg] = it }
}
