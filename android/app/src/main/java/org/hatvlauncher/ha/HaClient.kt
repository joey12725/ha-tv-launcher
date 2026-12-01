package org.hatvlauncher.ha

import android.os.Handler
import android.os.Looper
import android.util.Log
import org.hatvlauncher.App
import org.hatvlauncher.config.Config
import org.hatvlauncher.config.HaConfig
import org.hatvlauncher.visualizer.HubLocator
import org.hatvlauncher.visualizer.VisualizerActivity
import org.hatvlauncher.visualizer.VisualizerConfig
import org.hatvlauncher.visualizer.isMusicPlayer
import org.hatvlauncher.visualizer.parseHaTime
import org.hatvlauncher.visualizer.roomShowingEntity
import org.hatvlauncher.visualizer.roomSourceEntity
import org.hatvlauncher.visualizer.shouldReconcileShowing
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.withTimeoutOrNull

/**
 * One persistent Home Assistant websocket per TV.
 *
 *  - Listens for `tv_launcher_command` events (fired by script.tv_launcher_command) addressed to this room.
 *  - Watches the screensaver-mode input_select and the weather entity.
 *  - Calls services for scene tiles.
 *  - Publishes sensor.tv_launcher_<room> so automations can see what the TV is doing.
 */
class HaClient(private val app: App) {
    data class EntityState(val state: String, val attributes: JSONObject)

    val connected = MutableStateFlow(false)
    val entities = MutableStateFlow<Map<String, EntityState>>(emptyMap())
    /** Music Assistant players watched so the screensaver can tell when music starts (see MusicWatch.kt). */
    val musicPlayers = MutableStateFlow<List<String>>(emptyList())
    var onCommand: ((JSONObject) -> Unit)? = null
    /** Home Assistant origin from config (no trailing slash), for resolving /local/... and signed media paths. */
    val baseUrl: String? get() = cfg?.url

    private var cfg: HaConfig? = null
    private var room: String = "tv"
    private var watched: List<String> = emptyList()
    private var socket: WebSocket? = null
    private var loop: Job? = null
    private val ids = AtomicInteger(1)
    private val pending = ConcurrentHashMap<Int, CompletableDeferred<JSONObject>>()
    private val json = "application/json".toMediaType()

    fun configure(config: Config) {
        val changed = config.ha != cfg || config.room != room
        cfg = config.ha
        room = config.room
        watched = listOfNotNull(
            config.screensaver.haModeEntity,
            config.weatherEntity,
            config.screensaver.restrictedEntity?.takeIf { config.screensaver.restrictedHaControl },
        )
        if (changed) restart()
    }

    private fun restart() {
        loop?.cancel()
        socket?.cancel()
        socket = null
        connected.value = false
        val c = cfg ?: return
        loop = app.scope.launch {
            var backoff = 2_000L
            while (true) {
                if (socket == null) {
                    connect(c)
                }
                delay(backoff)
                backoff = if (connected.value) 2_000L else (backoff * 2).coerceAtMost(60_000L)
            }
        }
    }

    private fun wsUrl(c: HaConfig) = c.url.replaceFirst("http", "ws") + "/api/websocket"

    private fun connect(c: HaConfig) {
        val req = Request.Builder().url(wsUrl(c)).build()
        socket = app.http.newWebSocket(req, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) = handle(webSocket, c, JSONObject(text))

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = dropped(webSocket, reason)

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) =
                dropped(webSocket, t.message ?: "failure")
        })
    }

    private fun dropped(ws: WebSocket, why: String) {
        if (socket === ws) {
            Log.w(TAG, "HA socket dropped: $why")
            socket = null
            connected.value = false
        }
    }

    private fun send(ws: WebSocket, o: JSONObject): Int {
        val id = ids.getAndIncrement()
        o.put("id", id)
        ws.send(o.toString())
        return id
    }

    /**
     * One websocket command with a reply (e.g. media_source/resolve_media). Returns the whole
     * result message ({success, result | error}) or null if HA isn't connected or doesn't answer.
     */
    suspend fun request(msg: JSONObject, timeoutMs: Long = 10_000): JSONObject? {
        val waitUntil = System.currentTimeMillis() + timeoutMs
        while (socket == null || !connected.value) {
            if (System.currentTimeMillis() > waitUntil) return null
            delay(250)
        }
        val ws = socket ?: return null
        val reply = CompletableDeferred<JSONObject>()
        val id = ids.getAndIncrement()
        pending[id] = reply
        msg.put("id", id)
        if (!ws.send(msg.toString())) { pending.remove(id); return null }
        return withTimeoutOrNull(timeoutMs) { reply.await() }.also { pending.remove(id) }
    }

    private fun handle(ws: WebSocket, c: HaConfig, m: JSONObject) {
        when (m.optString("type")) {
            "auth_required" -> ws.send(JSONObject().put("type", "auth").put("access_token", c.token).toString())
            "auth_invalid" -> {
                app.log("HA: token rejected")
                ws.close(1000, "auth invalid")
            }
            "auth_ok" -> {
                connected.value = true
                app.log("HA: connected")
                send(ws, JSONObject().put("type", "subscribe_events").put("event_type", "tv_launcher_command"))
                if (watched.isNotEmpty()) {
                    send(ws, JSONObject().put("type", "subscribe_entities").put("entity_ids", JSONArray(watched)))
                }
                publishState("home", JSONObject())
                app.scope.launch { reconcileShowing() }
                app.scope.launch { watchMusicPlayers() }
            }
            "result" -> pending.remove(m.optInt("id"))?.complete(m)
            "event" -> {
                val ev = m.optJSONObject("event") ?: return
                if (ev.has("event_type")) {
                    if (ev.optString("event_type") == "tv_launcher_command") {
                        val data = ev.optJSONObject("data") ?: JSONObject()
                        val target = data.optString("room", "all")
                        val targets = target.split(',').map { it.trim().lowercase() }
                        if ("all" in targets || room.lowercase() in targets) {
                            app.log("HA command: $data")
                            onCommand?.invoke(data)
                        }
                    }
                } else {
                    applyEntityEvent(ev)
                }
            }
        }
    }

    /** subscribe_entities compressed format: {"a": {id: {s, a}}, "c": {id: {"+": {s, a}}}, "r": [ids]} */
    private fun applyEntityEvent(ev: JSONObject) {
        val next = entities.value.toMutableMap()
        ev.optJSONObject("a")?.let { a ->
            a.keys().forEach { id ->
                val e = a.getJSONObject(id)
                next[id] = EntityState(e.optString("s"), e.optJSONObject("a") ?: JSONObject())
            }
        }
        ev.optJSONObject("c")?.let { ch ->
            ch.keys().forEach { id ->
                val plus = ch.getJSONObject(id).optJSONObject("+") ?: return@forEach
                val prev = next[id]
                val attrs = JSONObject((prev?.attributes ?: JSONObject()).toString())
                plus.optJSONObject("a")?.let { a -> a.keys().forEach { k -> attrs.put(k, a.get(k)) } }
                next[id] = EntityState(plus.optString("s", prev?.state ?: ""), attrs)
            }
        }
        ev.optJSONArray("r")?.let { r -> for (i in 0 until r.length()) next.remove(r.optString(i)) }
        entities.value = next
    }

    /**
     * Subscribes to the players whose music the visualizer follows, plus the room's Music source
     * select. With no `visualizer.musicPlayers` configured, every Music Assistant player HA knows.
     */
    private suspend fun watchMusicPlayers() {
        val viz = runCatching { VisualizerConfig.read(app.config) }.getOrNull() ?: return
        if (!viz.enabled) return
        val players = viz.musicPlayers ?: run {
            val all = request(JSONObject().put("type", "get_states"), 20_000)?.optJSONArray("result") ?: return
            (0 until all.length()).mapNotNull { i ->
                val e = all.optJSONObject(i) ?: return@mapNotNull null
                val id = e.optString("entity_id")
                val type = e.optJSONObject("attributes")?.optString("mass_player_type")
                id.takeIf { isMusicPlayer(it, type, viz.ignorePlayers) }
            }
        }
        musicPlayers.value = players
        val ids = JSONArray(players + roomSourceEntity(viz.room))
        request(JSONObject().put("type", "subscribe_entities").put("entity_ids", ids))
        app.log("HA: watching ${players.size} music players for the screensaver")
    }

    /**
     * The open event can be missed when Home Assistant turns the visualizer on in the few seconds
     * before this socket exists. After subscribe, if the room's showing switch is on and that
     * change is recent, open the same way the event would. This does not wake a sleeping panel.
     */
    private fun reconcileShowing() {
        val entity = try {
            app.getSharedPreferences(HubLocator.PREFS, android.content.Context.MODE_PRIVATE)
                .getString(HubLocator.KEY_SHOWING_ENTITY, null)
                ?.takeIf { it.isNotBlank() }
        } catch (_: Exception) {
            null
        } ?: roomShowingEntity(room)
        val doc = fetchEntity(entity) ?: return
        val open = shouldReconcileShowing(
            state = doc.optString("state"),
            lastChangedMs = parseHaTime(doc.optString("last_changed")),
            nowMs = System.currentTimeMillis(),
            inFront = VisualizerActivity.inFront,
            enabled = runCatching { VisualizerConfig.read(app.config).enabled }.getOrDefault(false),
        )
        if (!open) return
        Handler(Looper.getMainLooper()).post {
            if (VisualizerActivity.inFront) return@post
            VisualizerActivity.open(app, null, fromUser = false)
        }
    }

    /** Calls e.g. "script.turn_on" with data. Uses REST so it works even mid-reconnect. */
    fun callService(service: String, data: JSONObject, onDone: (Boolean) -> Unit = {}) {
        val c = cfg ?: return onDone(false)
        val (domain, name) = service.split('.', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        app.scope.launch {
            val ok = try {
                app.http.newCall(
                    Request.Builder().url("${c.url}/api/services/$domain/$name")
                        .header("Authorization", "Bearer ${c.token}")
                        .post(data.toString().toRequestBody(json)).build()
                ).execute().use { it.isSuccessful }
            } catch (e: Exception) {
                Log.w(TAG, "service $service failed", e); false
            }
            app.log("HA $service -> ${if (ok) "ok" else "failed"}")
            onDone(ok)
        }
    }

    /** Reads one entity's state over REST (blocking; call off the main thread). */
    fun fetchState(entityId: String): String? {
        val c = cfg ?: return null
        return try {
            app.http.newCall(
                Request.Builder().url("${c.url}/api/states/$entityId")
                    .header("Authorization", "Bearer ${c.token}").build()
            ).execute().use { r -> if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()).optString("state") else null }
        } catch (e: Exception) {
            Log.w(TAG, "state $entityId failed", e); null
        }
    }

    /**
     * Full state document for one entity (REST /api/states/<id>). Blocking; call off the main thread.
     * Null when Home Assistant is not configured, the request fails, or the entity is missing.
     */
    fun fetchEntity(id: String): JSONObject? {
        val c = cfg ?: return null
        return try {
            app.http.newCall(
                Request.Builder().url("${c.url}/api/states/$id")
                    .header("Authorization", "Bearer ${c.token}").build()
            ).execute().use { r -> if (r.isSuccessful) JSONObject(r.body?.string().orEmpty()) else null }
        } catch (e: Exception) {
            Log.w(TAG, "entity $id failed", e); null
        }
    }

    /**
     * Like [callService], but returns the HTTP status, or null when Home Assistant could not be reached.
     * [callService] is unchanged.
     */
    suspend fun callServiceStatus(service: String, data: JSONObject): Int? {
        val c = cfg ?: return null
        val (domain, name) = service.split('.', limit = 2).let { it[0] to it.getOrElse(1) { "" } }
        return withContext(Dispatchers.IO) {
            try {
                app.http.newCall(
                    Request.Builder().url("${c.url}/api/services/$domain/$name")
                        .header("Authorization", "Bearer ${c.token}")
                        .post(data.toString().toRequestBody(json)).build()
                ).execute().use { it.code }
            } catch (e: Exception) {
                Log.w(TAG, "service $service failed", e); null
            }
        }
    }

    /** sensor.tv_launcher_<room>: home | screensaver | <package>; attributes carry details. */
    fun publishState(state: String, attrs: JSONObject) {
        val c = cfg ?: return
        attrs.put("friendly_name", "TV launcher ${room.replace('_', ' ')}")
        attrs.put("icon", "mdi:television-shimmer")
        attrs.put("room", room)
        val body = JSONObject().put("state", state).put("attributes", attrs)
        app.scope.launch {
            try {
                app.http.newCall(
                    Request.Builder().url("${c.url}/api/states/sensor.tv_launcher_$room")
                        .header("Authorization", "Bearer ${c.token}")
                        .post(body.toString().toRequestBody(json)).build()
                ).execute().close()
            } catch (_: Exception) {
            }
        }
    }

    companion object {
        private const val TAG = "HaClient"
    }
}
