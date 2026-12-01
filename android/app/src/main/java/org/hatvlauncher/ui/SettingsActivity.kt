@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package org.hatvlauncher.ui

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.hatvlauncher.actions.ActionRunner
import org.hatvlauncher.app
import org.hatvlauncher.companion.CompanionClient
import org.hatvlauncher.config.Settings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Viewer-facing settings. Device plumbing (ADB, services, inputs) lives one level down in Advanced. */
class SettingsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent { SettingsScreen(onDone = { finish() }) }
    }
}

private enum class Section(val title: String) { HOME("Home screen"), SAVER("Screensaver"), APPS("Apps"), SHARING("Sharing"), ADVANCED("Advanced") }

/**
 * Two panes like the approved mockup: a sidebar of sections on the left (focusing one shows it;
 * Right/Enter moves into it) and that section's settings on the right (Left/Back returns to the sidebar).
 */
@Composable
private fun SettingsScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val app = context.app
    val s = app.settings
    val cfg = app.config
    val version by s.version.collectAsState()
    val haEntities by app.ha.entities.collectAsState()
    var section by remember { mutableStateOf(Section.HOME) }
    var addingApps by remember { mutableStateOf(false) }
    var destinations by remember { mutableStateOf<List<CompanionClient.Destination>>(emptyList()) }
    val navFocus = remember { Section.entries.associateWith { FocusRequester() } }
    val paneFirst = remember { FocusRequester() }
    var inPane by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        destinations = withContext(Dispatchers.IO) { app.companion.destinations(25) }
    }
    LaunchedEffect(Unit) { runCatching { navFocus.getValue(Section.HOME).requestFocus() } }
    LaunchedEffect(addingApps) { if (addingApps) runCatching { paneFirst.requestFocus() } }
    BackHandler {
        when {
            addingApps -> addingApps = false
            inPane -> runCatching { navFocus.getValue(section).requestFocus() }
            else -> onDone()
        }
    }
    // Reading these subscribes the screen to settings / HA changes.
    if (version < 0 || haEntities.isEmpty() && false) Unit
    val sections = Section.entries.filter { it != Section.SHARING || app.companion.enabled }

    Row(Modifier.fillMaxSize().background(Color(0xFF0E0E12)).padding(horizontal = 72.u, vertical = 64.u)) {
        Column(Modifier.width(320.u).onFocusChanged { if (it.hasFocus) inPane = false }) {
            Text("Settings", color = Ink, fontSize = 40.t, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(start = 18.u, bottom = 24.u))
            sections.forEach { sec ->
                NavItem(sec.title, selected = sec == section, modifier = Modifier.focusRequester(navFocus.getValue(sec)),
                    onFocus = { section = sec; addingApps = false }) {
                    runCatching { paneFirst.requestFocus() }
                }
            }
        }
        LazyColumn(
            Modifier.weight(1f).padding(start = 40.u).onFocusChanged { if (it.hasFocus) inPane = true }
                // Right from the sidebar lands on the section's first row; Left goes back to that section.
                .focusProperties {
                    enter = { paneFirst }
                    exit = { dir -> if (dir == FocusDirection.Left) navFocus.getValue(section) else FocusRequester.Default }
                }
                .focusGroup(),
            verticalArrangement = Arrangement.spacedBy(8.u),
        ) {
            val first = Modifier.focusRequester(paneFirst)
            if (addingApps) {
                header("Add installed apps")
                appsPage(context, s, paneFirst)
                return@LazyColumn
            }
            header(section.title)
            when (section) {
                Section.HOME -> {
                    item { Toggle("Autoplay preview", "A short clip, then a still", s.autoplay, first) { s.autoplay = it } }
                    item { Toggle("Play preview with sound", null, s.previewSound) { s.previewSound = it } }
                    item { Cycle("Clips for shows come from", "Previous episode avoids spoilers", s.showClip.label,
                        Settings.ShowClip.entries.map { it.label }) { l -> s.showClip = Settings.ShowClip.entries.first { it.label == l } } }
                    item { Cycle("Clips for movies come from", null, s.movieClip.label,
                        Settings.MovieClip.entries.map { it.label }) { l -> s.movieClip = Settings.MovieClip.entries.first { it.label == l } } }
                    item { Cycle("Switch to a still after", null, secondsLabel(s.stillAfterSeconds), listOf(15, 30, 60, 0).map(::secondsLabel)) { l ->
                        s.stillAfterSeconds = listOf(15, 30, 60, 0).first { secondsLabel(it) == l } } }
                }
                Section.SAVER -> {
                    item {
                        val current = cfg.screensaver.mode(app.screensaverMode.value ?: s.screensaverMode)?.label ?: "—"
                        Cycle("Screensaver button plays", "Home Assistant can change this too", current,
                            cfg.screensaver.modes.map { it.label }, first) { l ->
                            cfg.screensaver.modes.firstOrNull { it.label == l }?.let { app.chooseScreensaverMode(it.id) }
                        }
                    }
                    item { Cycle("Start after idle", null, minutesLabel(s.idleMinutes), listOf(5, 10, 20, 0).map(::minutesLabel)) { l ->
                        s.idleMinutes = listOf(5, 10, 20, 0).first { minutesLabel(it) == l } } }
                    item { Cycle("Leave the music visualizer", "Switch to the screensaver after this long with no music", minutesLabel(s.visualizerIdleMinutes),
                        VIZ_IDLE_CHOICES.map(::minutesLabel)) { l ->
                        s.visualizerIdleMinutes = VIZ_IDLE_CHOICES.first { minutesLabel(it) == l } } }
                    item { Toggle("Back to the visualizer when music starts", "After it switched to the screensaver",
                        s.visualizerReturnOnMusic) { s.visualizerReturnOnMusic = it } }
                    if (cfg.screensaver.restrictedHaControl) item {
                        Cycle("Restricted titles", cfg.screensaver.restrictedEntity?.let { "Synced with Home Assistant" },
                            if (app.restrictedAllowed()) "Allowed" else "Excluded", listOf("Excluded", "Allowed")) { l -> app.setRestrictedAllowed(l == "Allowed") }
                    }
                }
                Section.APPS -> {
                    cfg.launch.forEachIndexed { i, tile ->
                        item { Toggle(tile.label, tile.subtitle, tile.label !in s.hiddenLaunch, if (i == 0) first else Modifier) { on ->
                            s.hiddenLaunch = if (on) s.hiddenLaunch - tile.label else s.hiddenLaunch + tile.label } }
                    }
                    item { Row_Button("Add an installed app…", "${s.extraApps.size} added",
                        if (cfg.launch.isEmpty()) first else Modifier) { addingApps = true } }
                }
                Section.SHARING -> item {
                    val options = listOf("Config order") + destinations.map { "${it.name} · ${it.network}" }
                    val cur = destinations.firstOrNull { it.id == s.jamFirst }?.let { "${it.name} · ${it.network}" } ?: "Config order"
                    Cycle("Jam picker lists first", null, cur, options, first) { l ->
                        s.jamFirst = destinations.firstOrNull { "${it.name} · ${it.network}" == l }?.id
                    }
                }
                Section.ADVANCED -> {
                    item { Row_Button("Device & control status", "ADB, Home Assistant, remote buttons, HDMI inputs, key tester", first) {
                        context.startActivity(Intent(context, DiagnosticsActivity::class.java)) } }
                    item { Row_Button("Open stock home (2 minutes)", null) { ActionRunner.run(context, org.hatvlauncher.config.Action.Builtin("stock_home")) } }
                    item { Row_Button("Android settings", null) { ActionRunner.run(context, org.hatvlauncher.config.Action.Builtin("settings")) } }
                    item { Row_Button("Reload config", null) { ActionRunner.run(context, org.hatvlauncher.config.Action.Builtin("reload")) } }
                }
            }
        }
    }
}

@Composable
private fun NavItem(title: String, selected: Boolean, modifier: Modifier, onFocus: () -> Unit, onClick: () -> Unit) {
    val shape = RoundedCornerShape(12.u)
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().padding(vertical = 3.u).onFocusChanged { if (it.isFocused) onFocus() },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(
            containerColor = if (selected) Color(0x10FFFFFF) else Color.Transparent,
            contentColor = if (selected) Ink else Muted,
            focusedContainerColor = Ink, focusedContentColor = Color(0xFF111111)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Text(title, fontSize = 20.t, modifier = Modifier.padding(horizontal = 18.u, vertical = 14.u))
    }
}

private fun LazyListScope.appsPage(context: android.content.Context, s: Settings, first: FocusRequester) {
    val pm = context.packageManager
    val launchable = pm.getInstalledApplications(0)
        .filter { ActionRunner.launchIntent(context, it.packageName) != null && it.packageName != context.packageName }
        .map { it.packageName to pm.getApplicationLabel(it).toString() }
        .sortedBy { it.second.lowercase() }
    launchable.forEachIndexed { i, (pkg, label) ->
        item(key = pkg) {
            Toggle(label, pkg, pkg in s.extraApps, if (i == 0) Modifier.focusRequester(first) else Modifier) { on ->
                s.extraApps = if (on) s.extraApps + pkg else s.extraApps - pkg
            }
        }
    }
}

private fun secondsLabel(v: Int) = if (v <= 0) "Never" else "$v seconds"
private val VIZ_IDLE_CHOICES = listOf(5, 15, 30, 60, 0)

private fun minutesLabel(v: Int) = if (v <= 0) "Off" else "$v minutes"

private fun LazyListScope.header(text: String) = item {
    Text(text.uppercase(), color = Faint, fontSize = 14.t, letterSpacing = 2.t, modifier = Modifier.padding(start = 4.u, top = 22.u, bottom = 4.u))
}

@Composable
private fun SettingRow(modifier: Modifier = Modifier, onClick: () -> Unit, content: @Composable androidx.compose.foundation.layout.RowScope.(focused: Boolean) -> Unit) {
    var focused by remember { mutableStateOf(false) }
    val shape = RoundedCornerShape(14.u)
    Surface(
        onClick = onClick,
        modifier = modifier.fillMaxWidth().onFocusChanged { focused = it.isFocused },
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(containerColor = Color(0x0AFFFFFF), contentColor = Ink,
            focusedContainerColor = Ink, focusedContentColor = Color(0xFF111111)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1f),
    ) {
        Row(Modifier.padding(horizontal = 22.u, vertical = 18.u), verticalAlignment = Alignment.CenterVertically) { content(focused) }
    }
}

@Composable
private fun Label(title: String, hint: String?, focused: Boolean, modifier: Modifier) {
    Column(modifier) {
        Text(title, fontSize = 20.t)
        hint?.let { Text(it, fontSize = 14.t, color = if (focused) Color(0xFF555555) else Faint) }
    }
}

@Composable
private fun Toggle(title: String, hint: String?, value: Boolean, modifier: Modifier = Modifier, onChange: (Boolean) -> Unit) =
    SettingRow(modifier, onClick = { onChange(!value) }) { focused ->
        Label(title, hint, focused, Modifier.weight(1f))
        Box(Modifier.width(52.u).height(30.u).background(if (value) Color(0xFF4ADE80) else Color(0x33888888), RoundedCornerShape(15.u))) {
            Box(Modifier.offset(x = if (value) 25.u else 3.u, y = 3.u).size(24.u).background(Color.White, CircleShape))
        }
    }

@Composable
private fun Cycle(title: String, hint: String?, value: String, options: List<String>, modifier: Modifier = Modifier, onChange: (String) -> Unit) =
    SettingRow(modifier, onClick = {
        if (options.isNotEmpty()) onChange(options[(options.indexOf(value) + 1).mod(options.size)])
    }) { focused ->
        Label(title, hint, focused, Modifier.weight(1f))
        Text(value, fontSize = 20.t, color = if (focused) Color(0xFF444444) else Muted)
    }

@Composable
private fun Row_Button(title: String, hint: String?, modifier: Modifier = Modifier, onClick: () -> Unit) =
    SettingRow(modifier, onClick = onClick) { focused ->
        Label(title, hint, focused, Modifier.weight(1f))
        Text("›", fontSize = 24.t, color = if (focused) Color(0xFF444444) else Muted)
    }
