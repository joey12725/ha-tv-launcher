package org.hatvlauncher

import android.app.Application
import android.content.Context
import android.content.Intent
import android.os.Build
import org.hatvlauncher.assistant.AssistantClient
import org.hatvlauncher.config.Config
import org.hatvlauncher.config.Settings
import org.hatvlauncher.companion.CompanionClient
import org.hatvlauncher.ha.HaClient
import org.hatvlauncher.immich.ImmichClient
import org.hatvlauncher.plex.PlexClient
import org.hatvlauncher.service.HubService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

class App : Application() {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .pingInterval(30, TimeUnit.SECONDS)
        .build()

    private val _config = MutableStateFlow<Config?>(null)
    val configFlow: StateFlow<Config?> = _config
    val config: Config get() = _config.value ?: reloadConfig()

    lateinit var ha: HaClient
        private set
    lateinit var plex: PlexClient
        private set
    lateinit var immich: ImmichClient
        private set
    lateinit var settings: Settings
        private set
    lateinit var companion: CompanionClient
        private set
    lateinit var assistant: AssistantClient
        private set

    /** Screensaver mode chosen by Home Assistant (input_select) or a command; null = config default. */
    val screensaverMode = MutableStateFlow<String?>(null)

    /**
     * Plex labels the screensaver must skip right now. Fixed by config unless restricted.haControl is on,
     * in which case the HA entity (input_boolean, "on" = allow) lifts the exclusion live.
     */
    fun screensaverExcludedLabels(): List<String> = if (restrictedAllowed()) emptyList() else config.screensaver.excludeLabels

    /** True only when config lets restricted titles be unlocked AND they currently are (HA entity, or the TV toggle without HA). */
    fun restrictedAllowed(): Boolean {
        val ss = config.screensaver
        if (!ss.restrictedHaControl) return false
        val haState = ss.restrictedEntity?.let { ha.entities.value[it]?.state }
        return if (haState == "on" || haState == "off") haState == "on" else settings.allowRestrictedLocal
    }

    /** Flip restricted titles from the TV: goes through Home Assistant when it owns the toggle, so both stay in sync. */
    fun setRestrictedAllowed(allow: Boolean) {
        val ss = config.screensaver
        if (!ss.restrictedHaControl) return
        settings.allowRestrictedLocal = allow
        ss.restrictedEntity?.let { ha.callService(if (allow) "input_boolean.turn_on" else "input_boolean.turn_off",
            org.json.JSONObject().put("entity_id", it)) }
    }

    /** Screensaver mode picked on the TV; mirrored to the HA input_select so automations see it. */
    fun chooseScreensaverMode(id: String) {
        settings.screensaverMode = id
        screensaverMode.value = id
        val mode = config.screensaver.mode(id) ?: return
        config.screensaver.haModeEntity?.let {
            ha.callService("input_select.select_option", org.json.JSONObject().put("entity_id", it).put("option", mode.label))
        }
    }

    /** Last key codes / foreground packages seen by the accessibility service (diagnostics screen). */
    val diagnostics = MutableStateFlow<List<String>>(emptyList())

    override fun onCreate() {
        super.onCreate()
        instance = this
        ha = HaClient(this)
        plex = PlexClient(this)
        immich = ImmichClient(this)
        settings = Settings(this) { config }
        companion = CompanionClient(this)
        assistant = AssistantClient(this)
        reloadConfig()
        startHub(this)
    }

    fun reloadConfig(): Config {
        val c = Config.load(this)
        _config.value = c
        if (::ha.isInitialized) {
            ha.configure(c)
            // Demo mode without Home Assistant: a made-up weather reading for the top bar.
            if (c.demo && c.ha == null && c.weatherEntity != null) {
                ha.entities.value = mapOf(c.weatherEntity to org.hatvlauncher.ha.HaClient.EntityState(
                    "sunny", org.json.JSONObject().put("temperature", 18).put("temperature_unit", "°C")))
            }
        }
        return c
    }

    fun log(line: String) {
        val next = (listOf(line) + diagnostics.value).take(40)
        diagnostics.value = next
    }

    companion object {
        lateinit var instance: App
            private set

        fun startHub(context: Context) {
            val i = Intent(context, HubService::class.java)
            try {
                if (Build.VERSION.SDK_INT >= 26) context.startForegroundService(i) else context.startService(i)
            } catch (_: Exception) {
                // Background start restrictions: the activity / accessibility service will retry.
            }
        }
    }
}

val Context.app: App get() = applicationContext as App
