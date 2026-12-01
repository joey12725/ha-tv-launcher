package org.hatvlauncher.ui

import android.content.Intent
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import org.hatvlauncher.App
import org.hatvlauncher.screensaver.ScreensaverActivity
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONObject

class MainActivity : ComponentActivity() {
    private var lastInput = System.currentTimeMillis()
    private val refreshKey = mutableIntStateOf(0)
    private var jamOpen by mutableStateOf(false)
    private var assistantOpen by mutableStateOf(false)
    private var assistantPrompt: String? = null
    private val app get() = application as App

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        App.startHub(this)
        val flow = app.configFlow
        setContent {
            val config by flow.collectAsState()
            Box {
                config?.let { HomeScreen(it, refreshKey.intValue, onOpenJam = { jamOpen = true },
                    onOpenAssistant = { assistantPrompt = null; assistantOpen = true }) }
                if (jamOpen) JamPicker(onClose = { jamOpen = false })
                if (assistantOpen) AssistantPanel(assistantPrompt, onClose = { assistantOpen = false })
            }
        }
        if (intent?.getBooleanExtra(EXTRA_OPEN_JAM, false) == true) jamOpen = true
        intent?.let(::openAssistantFrom)
        // Launcher-level idle timer: starts the screensaver even on TVs that ignore third-party dreams.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (true) {
                    delay(15_000)
                    val idle = app.settings.idleMinutes
                    if (idle > 0 && System.currentTimeMillis() - lastInput > idle * 60_000L) {
                        lastInput = System.currentTimeMillis()
                        startActivity(Intent(this@MainActivity, ScreensaverActivity::class.java))
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        lastInput = System.currentTimeMillis()
        refreshKey.intValue++
        app.ha.publishState("home", JSONObject())
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        lastInput = System.currentTimeMillis()
        if (intent.getBooleanExtra(EXTRA_OPEN_JAM, false)) jamOpen = true
        openAssistantFrom(intent)
    }

    private fun openAssistantFrom(intent: Intent) {
        if (!intent.getBooleanExtra(EXTRA_OPEN_ASSISTANT, false)) return
        // Re-open so a new prompt from Home Assistant starts a fresh conversation.
        assistantOpen = false
        assistantPrompt = intent.getStringExtra(EXTRA_ASSISTANT_PROMPT)
        window.decorView.post { assistantOpen = true }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        lastInput = System.currentTimeMillis()
        return super.dispatchKeyEvent(event)
    }

    @Deprecated("Home screen: back does nothing")
    override fun onBackPressed() {
        // Compose BackHandlers (the Jam picker's second step) go first; otherwise Back only closes the picker.
        if (onBackPressedDispatcher.hasEnabledCallbacks()) super.onBackPressed()
        else if (jamOpen) jamOpen = false
        else if (assistantOpen) assistantOpen = false
    }

    companion object {
        /** Lets a remapped remote button or Home Assistant open the Jam picker. */
        const val EXTRA_OPEN_JAM = "open_jam"
        const val EXTRA_OPEN_ASSISTANT = "open_assistant"
        const val EXTRA_ASSISTANT_PROMPT = "assistant_prompt"
    }
}
