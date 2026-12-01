package org.hatvlauncher.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import org.hatvlauncher.App
import org.hatvlauncher.actions.ActionRunner
import org.hatvlauncher.app
import org.hatvlauncher.config.Action
import org.hatvlauncher.config.Config
import org.hatvlauncher.screensaver.ScreensaverActivity
import org.hatvlauncher.media.MediaPlayerActivity
import org.hatvlauncher.visualizer.VisualizerActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch
import org.json.JSONObject

/** Keeps the Home Assistant link alive and turns HA events into TV actions. */
class HubService : Service() {
    private var watch: Job? = null
    private var restrictedWatch: Job? = null
    private val foreground by lazy { ForegroundWatcher(this) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        goForeground()
        val app = app
        app.ha.onCommand = { data -> app.scope.launch(Dispatchers.Main) { Commands.run(this@HubService, data) } }
        restrictedWatch = watchRestricted()
        foreground.start()
        watch = app.scope.launch {
            app.ha.entities
                .map { it[app.config.screensaver.haModeEntity ?: ""]?.state }
                .distinctUntilChanged()
                .collectLatest { mode ->
                    if (mode.isNullOrBlank() || mode == "unknown" || mode == "unavailable") return@collectLatest
                    app.screensaverMode.value = mode
                    app.log("Screensaver mode from HA: $mode")
                    // If the saver is already up, switch it live.
                    sendBroadcast(Intent(ScreensaverActivity.ACTION_SWITCH).setPackage(packageName)
                        .putExtra(ScreensaverActivity.EXTRA_MODE, mode))
                }
        }
    }

    private fun watchRestricted() = app.scope.launch {
        val app = app
        app.ha.entities
            .map { e -> app.config.screensaver.restrictedEntity?.let { e[it]?.state } }
            .distinctUntilChanged()
            .collectLatest { state ->
                if (state == null || !app.config.screensaver.restrictedHaControl) return@collectLatest
                app.log("Restricted titles in screensaver: ${if (state == "on") "allowed" else "excluded"} (HA)")
                // Restart a running saver so the new rule applies immediately.
                sendBroadcast(Intent(ScreensaverActivity.ACTION_SWITCH).setPackage(packageName)
                    .putExtra(ScreensaverActivity.EXTRA_MODE, app.screensaverMode.value ?: app.config.screensaver.defaultMode))
            }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        watch?.cancel()
        restrictedWatch?.cancel()
        foreground.stop()
        super.onDestroy()
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= 26) {
            nm.createNotificationChannel(NotificationChannel("hub", "Home Assistant link", NotificationManager.IMPORTANCE_MIN))
        }
        val n = (if (Build.VERSION.SDK_INT >= 26) Notification.Builder(this, "hub") else @Suppress("DEPRECATION") Notification.Builder(this))
            .setSmallIcon(android.R.drawable.stat_notify_sync_noanim)
            .setContentTitle("TV Launcher")
            .setContentText("Listening for Home Assistant")
            .build()
        if (Build.VERSION.SDK_INT >= 34) startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        else startForeground(1, n)
    }
}

/**
 * Command vocabulary shared by Home Assistant events and ADB broadcasts.
 *
 *   command=screensaver [mode=<id|label>]   start (or switch) the screensaver
 *   command=stop_screensaver
 *   command=set_mode mode=<id>               change the saver mode without starting it
 *   command=home
 *   command=launch target=<tile label | package>
 *   command=input target=<tile label | HDMI number>
 *   command=action action={...}             any action JSON (see Config.kt)
 *   command=reload                           re-read config.json
 *   command=play_media url=<http(s) | /local/... | media-source://...> [kind title subtitle text image volume cleanup loop]
 *   command=media_pause | media_play | media_toggle | media_stop | media_seek position=<seconds>
 *   command=visualizer action=open|close [hub=<url>]
 *   command=visualizer_open [hub=<url>] | visualizer_close
 *   command=assistant [prompt=<text>]       open the assistant panel (and ask prompt)
 * For command=visualizer, "action" is the plain string open or close (not the JSON used by command=action).
 */
object Commands {
    fun run(context: Context, data: JSONObject) {
        val app = context.app
        val cfg = app.config
        val target = data.optString("target")
        when (data.optString("command")) {
            "screensaver" -> ActionRunner.run(context, Action.Screensaver(data.optString("mode").ifBlank { null }))
            "stop_screensaver" -> ActionRunner.run(context, Action.Builtin("screensaver_stop"))
            "set_mode" -> app.screensaverMode.value = data.optString("mode").ifBlank { null }
            "home" -> ActionRunner.run(context, Action.Builtin("home"))
            "reload" -> ActionRunner.run(context, Action.Builtin("reload"))
            "launch" -> {
                val tile = allTiles(cfg).firstOrNull { it.label.equals(target, true) }
                ActionRunner.run(context, tile?.action ?: Action.App(listOf(target)))
            }
            "input" -> {
                val tile = cfg.launch.firstOrNull { it.label.equals(target, true) && it.action is Action.Hdmi }
                ActionRunner.run(context, tile?.action ?: Action.Hdmi(target.toIntOrNull(), null, null, null))
            }
            "play_media" -> MediaPlayerActivity.play(context, data)
            "media_pause", "media_play", "media_resume", "media_toggle", "media_play_pause", "media_stop", "media_seek" ->
                MediaPlayerActivity.control(context, data.optString("command"), data)
            "action" -> Action.parse(data.optJSONObject("action"))?.let { ActionRunner.run(context, it) }
            "visualizer" -> when (data.optString("action")) {
                "close" -> VisualizerActivity.close(context)
                "open", "" -> VisualizerActivity.open(
                    context,
                    data.optString("hub").ifBlank { null },
                    fromUser = false,
                    reason = data.optString("reason").ifBlank { null },
                )
                else -> app.log("visualizer action ${data.optString("action")}")
            }
            "visualizer_open" -> VisualizerActivity.open(
                context,
                data.optString("hub").ifBlank { null },
                fromUser = false,
                reason = data.optString("reason").ifBlank { null },
            )
            "visualizer_close" -> VisualizerActivity.close(context)
            "assistant" -> context.startActivity(Intent(context, org.hatvlauncher.ui.MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                .putExtra(org.hatvlauncher.ui.MainActivity.EXTRA_OPEN_ASSISTANT, true)
                .putExtra(org.hatvlauncher.ui.MainActivity.EXTRA_ASSISTANT_PROMPT, data.optString("prompt").ifBlank { null }))
            else -> app.log("Unknown command: $data")
        }
    }

    fun allTiles(cfg: Config) = cfg.launch + cfg.scenes + cfg.spotify + cfg.youtube + cfg.extraRows.flatMap { it.tiles }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        App.startHub(context)
    }
}

/** adb shell am broadcast -a org.hatvlauncher.COMMAND -n org.hatvlauncher/.service.CommandReceiver --es command screensaver --es mode pictures */
class CommandReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val data = JSONObject()
        intent.extras?.keySet()?.forEach { k ->
            val v = intent.extras?.getString(k) ?: return@forEach
            // command=action passes JSON; command=visualizer passes a plain "open"/"close".
            if (k == "action" && v.trimStart().startsWith("{")) data.put(k, JSONObject(v)) else data.put(k, v)
        }
        App.startHub(context)
        Commands.run(context, data)
    }
}
