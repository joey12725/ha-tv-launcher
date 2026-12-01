package org.hatvlauncher.ui

import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.tv.material3.Text
import org.hatvlauncher.actions.ActionRunner
import org.hatvlauncher.app

/**
 * Press remote buttons here to learn their key codes (for keyRemaps), see which app a hard-wired
 * button opens (for appRedirects), and list the HDMI inputs this TV exposes (for hdmi tiles).
 */
class DiagnosticsActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val inputs = ActionRunner.hdmiInputs(this).map { "${it.loadLabel(this)}  ->  ${it.id}" }
        val cr = contentResolver
        fun secure(key: String) = runCatching { android.provider.Settings.Secure.getString(cr, key) }.getOrNull()
        val adb = runCatching { android.provider.Settings.Global.getInt(cr, android.provider.Settings.Global.ADB_ENABLED) == 1 }.getOrNull()
        val buttons = secure("enabled_accessibility_services")?.contains(packageName)
        val dream = secure("screensaver_components")
        val home = packageManager.resolveActivity(android.content.Intent(android.content.Intent.ACTION_MAIN)
            .addCategory(android.content.Intent.CATEGORY_HOME), 0)?.activityInfo?.packageName
        val status = listOf(
            "ADB debugging: " + when (adb) { true -> "on"; false -> "off"; null -> "unknown" },
            "Remote buttons service: " + when (buttons) { true -> "enabled"; false -> "not enabled"; null -> "unknown" },
            "System screensaver: " + (dream?.substringBefore('/') ?: "unknown") + if (dream?.startsWith(packageName) == true) " (ours)" else "",
            "Default home app: " + (home ?: "chooser") + if (home == packageName) " (ours)" else "",
        )
        val cfg = app.config
        setContent {
            val log by app.diagnostics.collectAsState()
            val ha by app.ha.connected.collectAsState()
            Row(Modifier.fillMaxSize().background(Color(0xFF0B0B10)).padding(48.dp)) {
                Column(Modifier.weight(1f)) {
                    T("Device", 22)
                    T("${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
                    T("Room: ${cfg.room} · Home Assistant: ${if (ha) "connected" else "not connected"}")
                    T("Plex: ${cfg.plex?.url ?: "not set"} · Immich: ${cfg.immich?.url ?: "not set"}")
                    T("Screensaver mode: ${app.screensaverMode.value ?: cfg.screensaver.defaultMode}")
                    T("Restricted labels: " + (app.screensaverExcludedLabels().ifEmpty { listOf("none, allowed") }.joinToString()) +
                        if (cfg.screensaver.restrictedHaControl) " (HA: ${cfg.screensaver.restrictedEntity})" else " (locked by config)")
                    status.forEach { T(it) }
                    Spacer(Modifier.width(1.dp).padding(8.dp))
                    T("HDMI inputs (TV Input Framework)", 22)
                    if (inputs.isEmpty()) T("None — this is a streaming box; HDMI tiles use their Home Assistant fallback.")
                    inputs.forEach { T(it) }
                }
                Column(Modifier.weight(1f)) {
                    T("Live log (press remote buttons)", 22)
                    LazyColumn { items(log) { T(it, 14) } }
                }
            }
        }
    }
}

@androidx.compose.runtime.Composable
private fun T(text: String, size: Int = 16) =
    Text(text, color = if (size > 18) Color(0xFFF5A524) else Color(0xFFE8E6E1), fontSize = size.sp,
        modifier = Modifier.padding(vertical = 3.dp))
