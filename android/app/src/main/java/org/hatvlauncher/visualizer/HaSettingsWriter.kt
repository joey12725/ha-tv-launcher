package org.hatvlauncher.visualizer

import org.hatvlauncher.App
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

sealed class WriteResult {
    data object Saved : WriteResult()
    data object Unreachable : WriteResult()
    data object NotSent : WriteResult()
    data class SentToHub(val id: Int) : WriteResult()
}

/**
 * Home Assistant is the authority. Entity ids come from the latest `state.ha`.
 * A null HTTP result (HA not reached) changes nothing, including via the hub.
 * A non-2xx result falls back to the hub `set` message, which writes HA itself.
 * When `state.ha` is not known yet, the hub `set` message is used directly.
 */
class HaSettingsWriter(private val app: App, private val session: VisualizerSession) {
    private val cache = HashMap<String, JSONObject?>()

    fun clear() {
        cache.clear()
    }

    suspend fun write(key: String, value: Any?, displayName: String? = null): WriteResult {
        val ha = session.hubState.value?.optJSONObject("ha") ?: return hubSet(key, value)
        return when (key) {
            "preset", "overlay", "source" -> {
                val entity = ha.optString(key).ifBlank { null } ?: return hubSet(key, value)
                val id = value as? String ?: return WriteResult.NotSent
                writeSelect(entity, id, displayName, key, id)
            }
            "brightness" -> {
                val entity = ha.optString("brightness").ifBlank { null } ?: return hubSet(key, value)
                val number = asDouble(value) ?: return WriteResult.NotSent
                writeNumber(entity, number, key)
            }
            "lyric_offset_ms" -> {
                val entity = ha.optString("lyric_offset_ms").ifBlank { null } ?: return hubSet(key, value)
                val number = asDouble(value) ?: return WriteResult.NotSent
                writeNumber(entity, number, key, hubValue = (value as? Number)?.toInt() ?: number)
            }
            "colors" -> writeColors(stringList(value))
            "showing" -> {
                val entity = ha.optString("showing").ifBlank { null } ?: return hubSet(key, value)
                val on = value == true
                val domain = entity.substringBefore('.')
                val service = if (on) "$domain.turn_on" else "$domain.turn_off"
                call(service, JSONObject().put("entity_id", entity)) { hubSet(key, on) }
            }
            else -> hubSet(key, value)
        }
    }

    private suspend fun writeSelect(entityId: String, id: String, displayName: String?, key: String, hubValue: String): WriteResult {
        // HA answers 200 even for an entity that does not exist, so check it is there first.
        val doc = entity(entityId) ?: return missing(entityId) { hubSet(key, hubValue) }
        val options = stringList(doc.optJSONObject("attributes")?.optJSONArray("options"))
        val option = matchSelectOption(options, id, displayName)
        val service = if (entityId.startsWith("input_select.")) "input_select.select_option" else "select.select_option"
        val data = JSONObject().put("entity_id", entityId).put("option", option)
        return call(service, data) { hubSet(key, hubValue) }
    }

    private suspend fun writeNumber(entityId: String, value: Double, key: String, hubValue: Any? = value): WriteResult {
        val attrs = (entity(entityId) ?: return missing(entityId) { hubSet(key, hubValue) }).optJSONObject("attributes")
        val max = if (attrs != null && attrs.has("max")) attrs.optDouble("max") else null
        val scaled = scaleNumber(value, max)
        val service = if (entityId.startsWith("input_number.")) "input_number.set_value" else "number.set_value"
        val data = JSONObject().put("entity_id", entityId).put("value", scaled)
        return call(service, data) { hubSet(key, hubValue) }
    }

    private suspend fun writeColors(colors: List<String>): WriteResult {
        val field = session.hubState.value?.optJSONObject("ha")?.opt("colors") ?: return hubSet("colors", colors)
        return when (field) {
            is String -> writeColorEntity(field, colors)
            is JSONArray -> writeColorList(field, colors)
            else -> hubSet("colors", colors)
        }
    }

    private suspend fun writeColorList(field: JSONArray, colors: List<String>): WriteResult {
        if (field.length() == 0) return hubSet("colors", colors)
        val first = field.optString(0)
        if (first.startsWith("text.") || first.startsWith("input_text.")) return writeColorEntity(first, colors)
        var rejected = false
        for (i in 0 until minOf(4, field.length())) {
            val id = field.optString(i)
            if (id.isBlank()) continue
            // docs/home-assistant.md: a light that is off is an unused slot; all four off = preset colours.
            val result = if (colors.isEmpty() || (id.startsWith("light.") && i >= colors.size)) {
                switchEntity(id, on = false)
            } else if (id.startsWith("light.")) {
                lightOn(id, colors[i])
            } else {
                writeColorEntity(id, colors)
            }
            when (result) {
                WriteResult.Unreachable -> return WriteResult.Unreachable
                WriteResult.Saved, is WriteResult.SentToHub -> Unit
                else -> rejected = true
            }
        }
        return if (rejected) hubSet("colors", colors) else WriteResult.Saved
    }

    private suspend fun writeColorEntity(entityId: String, colors: List<String>): WriteResult {
        if (entityId.startsWith("light.")) {
            return if (colors.isEmpty()) switchEntity(entityId, on = false) else lightOn(entityId, colors.first())
        }
        val service = if (entityId.startsWith("input_text.")) "input_text.set_value" else "text.set_value"
        val data = JSONObject().put("entity_id", entityId).put("value", colorsToText(colors))
        return call(service, data) { hubSet("colors", colors) }
    }

    /** The entity id from `state.ha` is not in Home Assistant (or HA could not be read): let the hub write it. */
    private suspend fun missing(entityId: String, fallback: suspend () -> WriteResult): WriteResult {
        val haAnswers = app.ha.connected.value ||
            withContext(Dispatchers.IO) { app.ha.fetchEntity("sensor.tv_visualizer_hub") } != null
        if (!haAnswers) return WriteResult.Unreachable
        android.util.Log.w(VisualizerSession.TAG, "HA has no $entityId; asking the hub to write it")
        return fallback()
    }

    private suspend fun lightOn(entityId: String, hex: String): WriteResult {
        val rgb = rgbOf(hex) ?: return WriteResult.NotSent
        val data = JSONObject()
            .put("entity_id", entityId)
            .put("rgb_color", JSONArray().put(rgb[0]).put(rgb[1]).put(rgb[2]))
            .put("brightness", 255) // a light's brightness darkens its colour; the menu picks the colour as shown
        return call("light.turn_on", data) { WriteResult.NotSent }
    }

    private suspend fun switchEntity(entityId: String, on: Boolean): WriteResult {
        val domain = entityId.substringBefore('.').ifBlank { return WriteResult.NotSent }
        val service = if (on) "$domain.turn_on" else "$domain.turn_off"
        return call(service, JSONObject().put("entity_id", entityId)) { WriteResult.NotSent }
    }

    private suspend fun call(service: String, data: JSONObject, fallback: suspend () -> WriteResult): WriteResult {
        val code = app.ha.callServiceStatus(service, data)
        android.util.Log.i(VisualizerSession.TAG, "HA $service ${data.optString("entity_id")} -> ${code ?: "unreachable"}")
        return when {
            code == null -> WriteResult.Unreachable
            code in 200..299 -> WriteResult.Saved
            else -> fallback()
        }
    }

    private suspend fun hubSet(key: String, value: Any?): WriteResult {
        val values = JSONObject()
        when (value) {
            is List<*> -> values.put(key, JSONArray(value))
            else -> values.put(key, value ?: JSONObject.NULL)
        }
        val id = session.sendSet(values)
        android.util.Log.i(VisualizerSession.TAG, "hub set $values -> ${if (id < 0) "not sent" else "id $id"}")
        return if (id < 0) WriteResult.NotSent else WriteResult.SentToHub(id)
    }

    private suspend fun entity(id: String): JSONObject? = withContext(Dispatchers.IO) {
        if (cache.containsKey(id)) cache[id] else app.ha.fetchEntity(id).also { cache[id] = it }
    }
}

private fun asDouble(value: Any?): Double? = when (value) {
    is Double -> value
    is Float -> value.toDouble()
    is Int -> value.toDouble()
    is Long -> value.toDouble()
    else -> null
}

private fun stringList(value: Any?): List<String> = when (value) {
    is JSONArray -> {
        val out = ArrayList<String>(value.length())
        for (i in 0 until value.length()) {
            val s = value.optString(i)
            if (s.isNotBlank()) out.add(s)
        }
        out
    }
    is List<*> -> value.mapNotNull { it as? String }
    else -> emptyList()
}
