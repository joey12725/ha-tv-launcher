package org.hatvlauncher.service

import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.Intent
import org.hatvlauncher.actions.ActionRunner
import org.hatvlauncher.app
import org.hatvlauncher.ui.MainActivity
import org.hatvlauncher.visualizer.VisualizerActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * Newer Fire OS wipes third-party accessibility services, so the stock-home redirect and the
 * app-button redirects can't rely on RemoteKeyService there. This watches the foreground app through
 * UsageStats instead (deploy.py grants GET_USAGE_STATS over ADB) and applies the same rules.
 */
object ForegroundRules {
    @Volatile private var lastRedirectAt = 0L
    @Volatile private var lastActivity: String? = null
    @Volatile var lastPackage: String? = null
        private set

    /**
     * Activities in a hijacked stock-home package that are not its home screen and must stay up:
     * Google TV's Settings-button side panel lives in launcherx (dashboard.DashboardHandler ->
     * DashboardActivity). Bouncing those would close the panel as soon as it opened.
     */
    private val STOCK_PANEL_PREFIXES = listOf("com.google.android.apps.tv.launcherx.dashboard.")

    fun isStockPanel(cls: String?) = cls != null && STOCK_PANEL_PREFIXES.any { cls.startsWith(it) }

    /** True if [pkg]/[cls] in front is the stock home that should be replaced by ours right now. */
    fun shouldHijack(context: Context, pkg: String, cls: String?) =
        pkg in context.app.config.hijackHomePackages && !isStockPanel(cls) &&
            System.currentTimeMillis() > ActionRunner.stockHomeAllowedUntil && !VisualizerActivity.blocksHomeHijack

    /**
     * Returns true if it acted. Called by both the accessibility service and the usage-stats watcher.
     * [cls] is the foreground activity class when known (null = treat as the package's home).
     */
    fun onForeground(context: Context, pkg: String, cls: String? = null): Boolean {
        // The home check runs per activity: the stock panel and the stock home share a package.
        val activity = "$pkg/$cls"
        if (activity == lastActivity) return false
        lastActivity = activity
        val app = context.app
        val cfg = app.config
        val now = System.currentTimeMillis()
        val hijack = shouldHijack(context, pkg, cls)
        android.util.Log.i("TvlForeground", "foreground $pkg/$cls hijack=$hijack")
        if (hijack) {
            lastPackage = pkg
            context.startActivity(Intent(context, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            return true
        }
        if (pkg == lastPackage) return false
        lastPackage = pkg
        app.log("foreground $pkg")
        cfg.appRedirects[pkg]?.let { action ->
            if (now - lastRedirectAt > 3000) {
                lastRedirectAt = now
                ActionRunner.run(context, action)
                return true
            }
        }
        if (pkg != context.packageName) app.ha.publishState(pkg, JSONObject().put("app", pkg))
        return false
    }
}

class ForegroundWatcher(private val context: Context) {
    private var job: Job? = null

    fun start() {
        if (job != null) return
        val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager ?: return
        job = context.app.scope.launch {
            var current: String? = null
            var currentClass: String? = null
            var lastBounce = 0L
            while (isActive) {
                val now = System.currentTimeMillis()
                try {
                    // A generous window: Fire OS writes usage events late, so a tight window misses switches.
                    val events = usm.queryEvents(now - 15_000, now)
                    val e = UsageEvents.Event()
                    var latest: String? = null
                    var latestClass: String? = null
                    while (events.hasNextEvent()) {
                        events.getNextEvent(e)
                        if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND) {
                            latest = e.packageName
                            latestClass = e.className
                        }
                    }
                    if (latest != null) { current = latest; currentClass = latestClass }
                } catch (ex: Exception) {
                    android.util.Log.w("TvlForeground", "usage query failed: $ex")
                }
                val pkg = current
                val cls = currentClass
                if (pkg != null) {
                    withContext(Dispatchers.Main) { ForegroundRules.onForeground(context, pkg, cls) }
                    // Keep bouncing the stock home while it stays on top: the first attempt is often
                    // swallowed by Android's post-Home launch freeze.
                    if (now - lastBounce > 2_000 && ForegroundRules.shouldHijack(context, pkg, cls)) {
                        lastBounce = now
                        withContext(Dispatchers.Main) {
                            try {
                                context.startActivity(Intent(context, MainActivity::class.java)
                                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT))
                            } catch (ex: Exception) {
                                android.util.Log.w("TvlForeground", "bounce failed: $ex")
                            }
                        }
                    }
                }
                delay(500)
            }
        }
    }

    fun stop() {
        job?.cancel(); job = null
    }
}
