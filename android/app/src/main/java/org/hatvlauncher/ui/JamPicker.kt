@file:OptIn(androidx.tv.material3.ExperimentalTvMaterial3Api::class, androidx.compose.ui.ExperimentalComposeUiApi::class)

package org.hatvlauncher.ui

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import org.hatvlauncher.R
import org.hatvlauncher.app
import org.hatvlauncher.companion.CompanionClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * "Share the music" sheet. Pinned destinations first (config / Settings), then up to 25 recent
 * Beeper chats. Only a name and a platform are ever shown — never message content.
 * Picking a chat then asks what to send: a Spotify Jam link or a Music Assistant Party join link
 * (the last choice is focused first). Without Music Assistant configured it sends the Jam straight away.
 */
@Composable
fun JamPicker(onClose: () -> Unit) {
    val context = LocalContext.current
    val app = context.app
    val scope = rememberCoroutineScope()
    var list by remember { mutableStateOf<List<CompanionClient.Destination>?>(null) }
    var sending by remember { mutableStateOf(false) }
    var chosen by remember { mutableStateOf<CompanionClient.Destination?>(null) }
    val first = remember { FocusRequester() }
    val panel = remember { FocusRequester() }
    val listFocus = remember { mutableMapOf<String, FocusRequester>() }
    val listState = rememberLazyListState()
    var lastPicked by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(chosen) {
        // Back from the second step: put focus back on the chat that was picked.
        if (chosen == null) lastPicked?.let { id -> delay(50); runCatching { listFocus[id]?.requestFocus() } }
    }
    BackHandler(onBack = { if (chosen != null) chosen = null else onClose() })

    fun send(d: CompanionClient.Destination, kind: CompanionClient.ShareKind) {
        if (sending) return
        sending = true
        scope.launch {
            val err = withContext(Dispatchers.IO) { app.companion.sendJam(d.id, kind) }
            val what = if (kind == CompanionClient.ShareKind.SPOTIFY) "the Jam" else "the party link"
            Toast.makeText(context, err ?: "Sent $what to ${d.name}", Toast.LENGTH_SHORT).show()
            sending = false
            if (err == null) {
                app.settings.shareKind = kind.wire
                onClose()
            }
        }
    }
    LaunchedEffect(Unit) {
        // Take focus off the home screen behind the sheet straight away, even while chats load.
        withFrameNanos { }
        runCatching { panel.requestFocus() }
        list = withContext(Dispatchers.IO) { app.companion.destinations(25) }
        // Wait for the rows to be laid out, or focus stays on the home screen behind the sheet.
        withFrameNanos { }
        runCatching { first.requestFocus() }
    }

    Box(Modifier.fillMaxSize().background(Color(0xB805050A))) {
        // Modal: focus can't leave the sheet for the home screen behind it.
        Column(Modifier.align(Alignment.CenterEnd).focusRequester(panel).focusProperties { exit = { FocusRequester.Cancel } }.focusable()
            .fillMaxHeight().width(820.u).background(Color(0xF514141A)).padding(horizontal = 56.u, vertical = 64.u)) {
            val pick = chosen
            if (pick != null) KindChooser(pick, sending, onPick = { send(pick, it) })
            else {
            Text("Share the music", color = Ink, fontSize = 40.t, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = 28.u))
            when {
                !app.companion.enabled -> Text("The companion service isn't set up for this TV yet.", color = Muted, fontSize = 20.t)
                list == null -> Text("Loading conversations…", color = Muted, fontSize = 20.t)
                list!!.isEmpty() -> Text("Couldn't reach Beeper through the companion service.", color = Muted, fontSize = 20.t)
                else -> LazyColumn(state = listState, verticalArrangement = Arrangement.spacedBy(8.u)) {
                    itemsIndexed(list!!, key = { _, d -> d.id }) { i, d ->
                        if (i > 0 && !d.pinned && list!![i - 1].pinned) {
                            Text("RECENT CONVERSATIONS", color = Faint, fontSize = 14.t, letterSpacing = 2.t,
                                modifier = Modifier.padding(start = 4.u, top = 14.u, bottom = 4.u))
                        }
                        val fr = listFocus.getOrPut(d.id) { if (i == 0) first else FocusRequester() }
                        DestinationRow(d, Modifier.focusRequester(fr)) {
                            if (sending) return@DestinationRow
                            if (app.companion.musicAssistantEnabled) { lastPicked = d.id; chosen = d }
                            else send(d, CompanionClient.ShareKind.SPOTIFY)
                        }
                    }
                }
            }
            }
        }
    }
}

/** Second step: what to send to [d]. The kind used last time gets focus. */
@Composable
private fun KindChooser(d: CompanionClient.Destination, sending: Boolean, onPick: (CompanionClient.ShareKind) -> Unit) {
    val app = LocalContext.current.app
    val last = CompanionClient.ShareKind.entries.firstOrNull { it.wire == app.settings.shareKind } ?: CompanionClient.ShareKind.SPOTIFY
    val focus = remember { FocusRequester() }
    LaunchedEffect(d.id) { runCatching { focus.requestFocus() } }
    Text("Send to ${d.name}", color = Ink, fontSize = 40.t, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(bottom = 6.u))
    Text(d.network.replaceFirstChar(Char::uppercase), color = Muted, fontSize = 18.t, modifier = Modifier.padding(bottom = 28.u))
    Column(verticalArrangement = Arrangement.spacedBy(12.u)) {
        CompanionClient.ShareKind.entries.forEach { k ->
            KindRow(k, if (k == last) Modifier.focusRequester(focus) else Modifier) { if (!sending) onPick(k) }
        }
    }
    Text(if (sending) "Sending…" else "Back returns to the list", color = Faint, fontSize = 15.t, modifier = Modifier.padding(top = 22.u, start = 4.u))
}

@Composable
private fun KindRow(k: CompanionClient.ShareKind, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.u)
    Surface(
        onClick = onClick, modifier = modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(containerColor = Color(0x0AFFFFFF), contentColor = Ink,
            focusedContainerColor = Ink, focusedContentColor = Color(0xFF111111)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
    ) {
        Row(Modifier.padding(horizontal = 20.u, vertical = 20.u), verticalAlignment = Alignment.CenterVertically) {
            val spotify = k == CompanionClient.ShareKind.SPOTIFY
            Box(Modifier.size(48.u).background(if (spotify) Color(0xFF1DB954) else Color(0xFF1E88E5), RoundedCornerShape(12.u)),
                contentAlignment = Alignment.Center) {
                if (spotify) Image(painterResource(R.drawable.logo_spotify), null, Modifier.size(28.u), colorFilter = ColorFilter.tint(Color.White))
                else Text("MA", color = Color.White, fontSize = 15.t, fontWeight = FontWeight.Bold)
            }
            Spacer(Modifier.width(20.u))
            Column(Modifier.weight(1f)) {
                Text(k.label, fontSize = 23.t, fontWeight = FontWeight.Medium)
                Text(k.detail, fontSize = 15.t, color = Color(0x99888888))
            }
        }
    }
}

@Composable
private fun DestinationRow(d: CompanionClient.Destination, modifier: Modifier, onClick: () -> Unit) {
    val shape = RoundedCornerShape(14.u)
    Surface(
        onClick = onClick, modifier = modifier.fillMaxWidth(),
        shape = ClickableSurfaceDefaults.shape(shape),
        colors = ClickableSurfaceDefaults.colors(containerColor = Color(0x0AFFFFFF), contentColor = Ink,
            focusedContainerColor = Ink, focusedContentColor = Color(0xFF111111)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.0f),
    ) {
        Row(Modifier.padding(horizontal = 20.u, vertical = 16.u), verticalAlignment = Alignment.CenterVertically) {
            NetworkBadge(d.network)
            Spacer(Modifier.width(18.u))
            Column(Modifier.weight(1f)) {
                Text(d.name, fontSize = 21.t)
                Text(d.network.replaceFirstChar(Char::uppercase), fontSize = 15.t, color = Color(0x99888888))
            }
            if (d.pinned) Text("PINNED", color = Accent, fontSize = 13.t, letterSpacing = 2.t)
        }
    }
}

@Composable
private fun NetworkBadge(network: String) {
    val n = network.lowercase()
    val (bg, abbr) = when {
        "discord" in n -> Color(0xFF5865F2) to ""
        "whatsapp" in n -> Color(0xFF25D366) to "WA"
        "signal" in n -> Color(0xFF3A76F0) to "SG"
        "imessage" in n -> Color(0xFF34C759) to "iM"
        "telegram" in n -> Color(0xFF229ED9) to "TG"
        "instagram" in n -> Color(0xFFE1306C) to "IG"
        "slack" in n -> Color(0xFF4A154B) to "SL"
        "messenger" in n || "facebook" in n -> Color(0xFF0084FF) to "MS"
        "google" in n || "sms" in n -> Color(0xFF1A73E8) to "GM"
        else -> Color(0xFF333340) to network.take(2).uppercase()
    }
    Box(Modifier.size(40.u).background(bg, RoundedCornerShape(10.u)), contentAlignment = Alignment.Center) {
        if (abbr.isEmpty()) Image(painterResource(R.drawable.logo_discord), null, Modifier.size(22.u), colorFilter = ColorFilter.tint(Color.White))
        else Text(abbr, color = Color.White, fontSize = 13.t, fontWeight = FontWeight.Bold)
    }
}
