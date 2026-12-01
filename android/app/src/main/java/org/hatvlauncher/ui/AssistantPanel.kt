@file:OptIn(androidx.compose.ui.ExperimentalComposeUiApi::class, androidx.tv.material3.ExperimentalTvMaterial3Api::class)

package org.hatvlauncher.ui

import android.app.Activity
import android.content.Intent
import android.speech.RecognizerIntent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Keyboard
import androidx.compose.material.icons.outlined.Mic
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.tv.material3.ClickableSurfaceDefaults
import androidx.tv.material3.Icon
import androidx.tv.material3.Surface
import androidx.tv.material3.Text
import coil.compose.AsyncImage
import org.hatvlauncher.app
import org.hatvlauncher.assistant.AssistantClient
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Side sheet for talking to the configured assistant (a Hermes agent by default). Speak (where the TV
 * has a speech recognizer) or type; suggestions from the config are one press away. The conversation
 * is kept only while the sheet is open.
 */
@Composable
fun AssistantPanel(initialPrompt: String?, onClose: () -> Unit) {
    val context = LocalContext.current
    val app = context.app
    val client = app.assistant
    val cfg = app.config.assistant
    val scope = rememberCoroutineScope()
    val turns = remember { mutableStateListOf<AssistantClient.Turn>() }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var draft by remember { mutableStateOf("") }
    val panel = remember { FocusRequester() }
    val inputFocus = remember { FocusRequester() }
    val startFocus = remember { FocusRequester() }
    val listState = rememberLazyListState()
    BackHandler(onBack = onClose)

    fun send(text: String) {
        val q = text.trim()
        if (q.isEmpty() || busy) return
        turns += AssistantClient.Turn("user", q)
        draft = ""
        busy = true
        error = null
        scope.launch {
            val result = withContext(Dispatchers.IO) { client.ask(turns.toList()) }
            result.onSuccess { turns += AssistantClient.Turn("assistant", it) }
                .onFailure { error = it.message ?: "Something went wrong" }
            busy = false
        }
    }

    val canSpeak = remember {
        Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).resolveActivity(context.packageManager) != null
    }
    val speech = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) {
            r.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.let(::send)
        }
    }
    fun listen() = runCatching {
        speech.launch(Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
            .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            .putExtra(RecognizerIntent.EXTRA_PROMPT, "Ask ${client.name}"))
    }

    LaunchedEffect(Unit) {
        withFrameNanos { }
        runCatching { panel.requestFocus() }
        if (!initialPrompt.isNullOrBlank()) send(initialPrompt)
        withFrameNanos { }
        // A suggestion or the mic, not the text field: focusing the field would pop the keyboard over the chat.
        runCatching { startFocus.requestFocus() }
    }
    LaunchedEffect(turns.size, busy) { if (turns.isNotEmpty()) listState.animateScrollToItem(turns.size - 1 + if (busy) 1 else 0) }

    Box(Modifier.fillMaxSize().background(Color(0xB805050A))) {
        Column(Modifier.align(Alignment.CenterEnd).focusRequester(panel).focusProperties { exit = { FocusRequester.Cancel } }.focusable()
            .fillMaxHeight().width(900.u).background(Color(0xFF14141A)).padding(horizontal = 56.u, vertical = 56.u)) {
            Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(bottom = 24.u)) {
                Avatar(cfg?.avatar, client.name)
                Spacer(Modifier.width(20.u))
                Column {
                    Text(client.name, color = Ink, fontSize = 40.t, fontWeight = FontWeight.SemiBold)
                    Text(when {
                        busy -> "Thinking…"
                        cfg == null -> "Demo mode · not connected"
                        else -> "Ask anything · Back closes"
                    }, color = Muted, fontSize = 17.t)
                }
            }

            LazyColumn(state = listState, modifier = Modifier.weight(1f).fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.u)) {
                if (turns.isEmpty()) item {
                    Text("Say or type a question. Your ${client.name} can also run Home Assistant actions if you've given it the tools.",
                        color = Faint, fontSize = 19.t, modifier = Modifier.padding(top = 8.u))
                }
                itemsIndexed(turns) { _, t -> Bubble(t) }
                if (busy) item { Text("…", color = Muted, fontSize = 28.t, modifier = Modifier.padding(start = 8.u)) }
            }
            error?.let { Text(it, color = Color(0xFFFF8A80), fontSize = 17.t, modifier = Modifier.padding(top = 10.u)) }

            val suggestions = cfg?.suggestions.orEmpty().ifEmpty {
                if (cfg == null) listOf("What can you do?", "Turn on movie mode") else emptyList()
            }
            if (suggestions.isNotEmpty() && turns.isEmpty()) LazyRow(
                horizontalArrangement = Arrangement.spacedBy(10.u), modifier = Modifier.padding(top = 18.u),
            ) { itemsIndexed(suggestions) { i, s -> Chip(s, if (i == 0) Modifier.focusRequester(startFocus) else Modifier) { send(s) } } }

            Row(Modifier.padding(top = 18.u), verticalAlignment = Alignment.CenterVertically) {
                val chipsShown = suggestions.isNotEmpty() && turns.isEmpty()
                if (canSpeak) {
                    RoundButton(Icons.Outlined.Mic, "Speak", if (chipsShown) Modifier else Modifier.focusRequester(startFocus)) { listen() }
                    Spacer(Modifier.width(14.u))
                }
                // Nothing else to land on: the text field (and its keyboard) is the only way in.
                val inputMod = if (!canSpeak && !chipsShown) Modifier.focusRequester(startFocus) else Modifier.focusRequester(inputFocus)
                Input(draft, { draft = it }, Modifier.weight(1f).then(inputMod), onSend = { send(draft) })
            }
        }
    }
}

@Composable
private fun Avatar(url: String?, name: String) {
    Box(Modifier.size(84.u).clip(CircleShape).background(Accent), contentAlignment = Alignment.Center) {
        Text(name.take(1).uppercase(), color = Color(0xFF1B1300), fontSize = 36.t, fontWeight = FontWeight.Bold)
        if (url != null) AsyncImage(
            model = if (url.startsWith("asset://")) "file:///android_asset/" + url.removePrefix("asset://") else url,
            contentDescription = null, contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize(),
        )
    }
}

@Composable
private fun Bubble(t: AssistantClient.Turn) {
    val mine = t.role == "user"
    Box(Modifier.fillMaxWidth(), contentAlignment = if (mine) Alignment.CenterEnd else Alignment.CenterStart) {
        Text(t.text, color = if (mine) Color(0xFF1B1300) else Ink, fontSize = 21.t, lineHeight = 30.t,
            modifier = Modifier.widthIn(max = 680.u)
                .background(if (mine) Accent else Glass, RoundedCornerShape(18.u))
                .padding(horizontal = 22.u, vertical = 14.u))
    }
}

@Composable
private fun Chip(label: String, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick, modifier = modifier,
        shape = ClickableSurfaceDefaults.shape(RoundedCornerShape(50)),
        colors = ClickableSurfaceDefaults.colors(containerColor = Glass, contentColor = Ink,
            focusedContainerColor = Ink, focusedContentColor = Color(0xFF111111)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.04f),
    ) { Text(label, fontSize = 17.t, modifier = Modifier.padding(horizontal = 20.u, vertical = 10.u)) }
}

@Composable
private fun RoundButton(icon: ImageVector, label: String, modifier: Modifier, onClick: () -> Unit) {
    Surface(
        onClick = onClick, modifier = modifier.size(64.u),
        shape = ClickableSurfaceDefaults.shape(CircleShape),
        colors = ClickableSurfaceDefaults.colors(containerColor = Glass, contentColor = Ink,
            focusedContainerColor = Accent, focusedContentColor = Color(0xFF1B1300)),
        scale = ClickableSurfaceDefaults.scale(focusedScale = 1.08f),
    ) { Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { Icon(icon, label, Modifier.size(30.u)) } }
}

@Composable
private fun Input(value: String, onChange: (String) -> Unit, modifier: Modifier, onSend: () -> Unit) {
    var focused by remember { mutableStateOf(false) }
    Row(
        modifier.onFocusChanged { focused = it.hasFocus }
            .border(2.u, if (focused) Ink else Color(0x33FFFFFF), RoundedCornerShape(16.u))
            .background(Color(0x0FFFFFFF), RoundedCornerShape(16.u))
            .padding(horizontal = 20.u, vertical = 16.u),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(Icons.Outlined.Keyboard, null, Modifier.size(26.u), tint = Muted)
        Spacer(Modifier.width(14.u))
        Box(Modifier.weight(1f)) {
            if (value.isEmpty()) Text("Type a message, then press Enter", color = Faint, fontSize = 20.t)
            BasicTextField(
                value = value, onValueChange = onChange, singleLine = true,
                textStyle = TextStyle(color = Ink, fontSize = 20.t),
                cursorBrush = SolidColor(Accent),
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { onSend() }, onDone = { onSend() }),
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
