package org.hatvlauncher.access

import android.accessibilityservice.AccessibilityService
import android.content.Intent
import android.view.KeyEvent
import android.view.accessibility.AccessibilityEvent
import org.hatvlauncher.App
import org.hatvlauncher.actions.ActionRunner
import org.hatvlauncher.app
import org.hatvlauncher.ui.MainActivity
import org.json.JSONObject

/**
 * Enabled by deploy.py (settings secure enabled_accessibility_services). It:
 *  1. remaps remote buttons that arrive as key events (keyRemaps in config),
 *  2. redirects apps opened by hard-wired remote buttons (appRedirects: e.g. Netflix button -> Plex),
 *  3. on Fire TV, where the Amazon home can't be replaced, bounces the stock home to ours,
 *  4. reports the foreground app to Home Assistant.
 */
class RemoteKeyService : AccessibilityService() {
    private var lastPackage: String? = null
    private var lastRedirectAt = 0L
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var homeLongFired = false
    private val homeLongPress = Runnable {
        homeLongFired = true
        ActionRunner.run(this, org.hatvlauncher.config.Action.Builtin("settings"))
    }

    /** Only where a stock home has to be hijacked (Fire TV), and not while an action asked for the stock home. */
    private fun interceptHome() = app.config.hijackHomePackages.isNotEmpty() &&
        System.currentTimeMillis() > ActionRunner.stockHomeAllowedUntil

    override fun onServiceConnected() {
        super.onServiceConnected()
        App.startHub(this)
        app.log("Remote button service connected")
    }

    override fun onKeyEvent(event: KeyEvent): Boolean {
        val cfg = app.config
        if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            app.log("key ${KeyEvent.keyCodeToString(event.keyCode)} (${event.keyCode}) scan=${event.scanCode}")
        }
        if (event.keyCode == KeyEvent.KEYCODE_HOME) android.util.Log.i("TvlKey", "home action=${event.action} intercept=${interceptHome()}")
        if (event.keyCode == KeyEvent.KEYCODE_HOME && interceptHome()) {
            // Fire TV: catch Home before Amazon's launcher draws, instead of bouncing back after it shows.
            // Holding Home opens Fire TV settings, since the stock long-press menu can't be reached from here.
            when (event.action) {
                KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                    homeLongFired = false
                    handler.removeCallbacks(homeLongPress)
                    handler.postDelayed(homeLongPress, LONG_PRESS_MS)
                }
                KeyEvent.ACTION_UP -> {
                    handler.removeCallbacks(homeLongPress)
                    if (!homeLongFired) ActionRunner.run(this, org.hatvlauncher.config.Action.Builtin("home"))
                }
            }
            return true
        }
        val action = cfg.keyRemaps[event.keyCode] ?: return false
        if (event.action == KeyEvent.ACTION_UP) ActionRunner.run(this, action)
        return true
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent) {
        if (event.eventType != AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) return
        val pkg = event.packageName?.toString() ?: return
        if (pkg == "android" || pkg == "com.android.systemui") return
        // Window-state events also fire for dialogs and views; only an activity class says what is in front.
        val cls = event.className?.toString()?.takeIf { isActivity(pkg, it) }
        if (cls == null && pkg == org.hatvlauncher.service.ForegroundRules.lastPackage) return
        org.hatvlauncher.service.ForegroundRules.onForeground(this, pkg, cls)
    }

    private fun isActivity(pkg: String, cls: String) = try {
        packageManager.getActivityInfo(android.content.ComponentName(pkg, cls), 0); true
    } catch (e: Exception) {
        false
    }

    override fun onInterrupt() {}

    private companion object {
        const val LONG_PRESS_MS = 600L
    }
}
