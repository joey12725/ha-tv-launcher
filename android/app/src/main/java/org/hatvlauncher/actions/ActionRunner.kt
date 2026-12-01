package org.hatvlauncher.actions

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.tv.TvContract
import android.media.tv.TvInputInfo
import android.media.tv.TvInputManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.widget.Toast
import org.hatvlauncher.app
import org.hatvlauncher.config.Action
import org.hatvlauncher.screensaver.ScreensaverActivity
import org.hatvlauncher.ui.DiagnosticsActivity
import org.hatvlauncher.ui.MainActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object ActionRunner {
    /** Set when the user explicitly asks for the stock home, so the accessibility service lets it through. */
    @Volatile var stockHomeAllowedUntil = 0L

    fun run(context: Context, action: Action) {
        val app = context.app
        when (action) {
            is Action.App -> {
                val pkg = firstInstalled(context, action.packages)
                if (pkg == null) toast(context, "Not installed: ${action.packages.firstOrNull()}")
                else launchPackage(context, pkg)
            }
            is Action.DeepLink -> openDeepLink(context, action.uri, action.packages)
            is Action.Hdmi -> app.scope.launch {
                action.before?.let { withContext(Dispatchers.Main) { run(context, it) }; delay(1500) }
                withContext(Dispatchers.Main) {
                    if (!switchToHdmi(context, action.port, action.inputId)) {
                        action.fallback?.let { run(context, it) } ?: toast(context, "No HDMI ${action.port ?: action.inputId} on this device")
                    }
                }
            }
            is Action.Ha -> app.ha.callService(action.service, action.data) { ok ->
                if (!ok) app.scope.launch(Dispatchers.Main) { toast(context, "Home Assistant didn't answer") }
            }
            is Action.Screensaver -> {
                if (action.mode != null) app.screensaverMode.value = action.mode
                context.startActivity(Intent(context, ScreensaverActivity::class.java).newTask()
                    .putExtra(ScreensaverActivity.EXTRA_MODE, action.mode))
            }
            is Action.Builtin -> builtin(context, action.name)
            is Action.Sequence -> app.scope.launch(Dispatchers.Main) {
                action.steps.forEach { run(context, it); delay(400) }
            }
        }
    }

    private fun builtin(context: Context, name: String) {
        when (name) {
            "home" -> context.startActivity(Intent(context, MainActivity::class.java).newTask())
            "settings" -> context.startActivity(Intent(Settings.ACTION_SETTINGS).newTask())
            "diagnostics" -> context.startActivity(Intent(context, DiagnosticsActivity::class.java).newTask())
            "reload" -> { context.app.reloadConfig(); toast(context, "Config reloaded") }
            "stock_home" -> {
                stockHomeAllowedUntil = System.currentTimeMillis() + 120_000
                val stock = listOf("com.amazon.tv.launcher", "com.google.android.apps.tv.launcherx",
                    "com.google.android.leanbacklauncher")
                firstInstalled(context, stock)?.let { launchPackage(context, it) }
            }
            "tv_settings" -> context.startActivity(Intent(context, org.hatvlauncher.ui.SettingsActivity::class.java).newTask())
            "jam" -> context.startActivity(Intent(context, MainActivity::class.java).newTask()
                .putExtra(MainActivity.EXTRA_OPEN_JAM, true))
            "assistant" -> context.startActivity(Intent(context, MainActivity::class.java).newTask()
                .putExtra(MainActivity.EXTRA_OPEN_ASSISTANT, true))
            "screensaver_stop" -> context.sendBroadcast(Intent(ScreensaverActivity.ACTION_STOP).setPackage(context.packageName))
        }
    }

    fun firstInstalled(context: Context, packages: List<String>): String? =
        packages.firstOrNull { isInstalled(context, it) }

    fun isInstalled(context: Context, pkg: String): Boolean = try {
        context.packageManager.getApplicationInfo(pkg, 0).enabled
    } catch (_: PackageManager.NameNotFoundException) {
        false
    }

    fun launchIntent(context: Context, pkg: String): Intent? {
        val pm = context.packageManager
        return pm.getLeanbackLaunchIntentForPackage(pkg) ?: pm.getLaunchIntentForPackage(pkg)
    }

    fun launchPackage(context: Context, pkg: String) {
        val i = launchIntent(context, pkg)
        if (i == null) toast(context, "Can't open $pkg") else context.startActivity(i.newTask())
    }

    private fun openDeepLink(context: Context, uri: String, packages: List<String>) {
        val pkg = firstInstalled(context, packages)
        val intent = Intent(Intent.ACTION_VIEW, Uri.parse(uri)).newTask()
        if (pkg != null) intent.setPackage(pkg)
        try {
            context.startActivity(intent)
        } catch (_: Exception) {
            if (pkg != null) launchPackage(context, pkg) else toast(context, "Nothing can open $uri")
        }
    }

    /** HDMI inputs exposed through the TV Input Framework (Fire TV Edition / Google TV televisions). */
    fun hdmiInputs(context: Context): List<TvInputInfo> {
        if (Build.VERSION.SDK_INT < 21) return emptyList()
        val tim = context.getSystemService(Context.TV_INPUT_SERVICE) as? TvInputManager ?: return emptyList()
        return try {
            tim.tvInputList.filter { it.type == TvInputInfo.TYPE_HDMI && it.parentId == null }
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun switchToHdmi(context: Context, port: Int?, inputId: String?): Boolean {
        val inputs = hdmiInputs(context)
        if (inputs.isEmpty()) return false
        val target = inputs.firstOrNull { inputId != null && it.id == inputId }
            ?: inputs.firstOrNull { port != null && it.loadLabel(context).toString().replace(" ", "").equals("HDMI$port", true) }
            ?: inputs.firstOrNull { port != null && it.id.endsWith("HW${port + 1}") }
            ?: port?.let { inputs.sortedBy { i -> i.id }.getOrNull(it - 1) }
            ?: return false
        return try {
            val uri = TvContract.buildChannelUriForPassthroughInput(target.id)
            context.startActivity(Intent(Intent.ACTION_VIEW, uri).newTask())
            true
        } catch (e: Exception) {
            context.app.log("HDMI switch failed: ${e.message}")
            false
        }
    }

    fun toast(context: Context, text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()

    private fun Intent.newTask() = addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    @Suppress("unused")
    private fun component(pkg: String, cls: String) = ComponentName(pkg, cls)
}
