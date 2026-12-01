package org.hatvlauncher.assistant

import org.hatvlauncher.config.AssistantConfig
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AssistantClientTest {
    private fun cfg(extra: String = "") = AssistantConfig.parse(JSONObject("""{"url": "http://hermes.local:8642/v1/" $extra}"""))!!

    @Test
    fun configDefaultsSuitAHermesApiServer() {
        val c = cfg()
        assertEquals("http://hermes.local:8642/v1", c.url)
        assertEquals("hermes-agent", c.model)
        assertEquals("Assistant", c.name)
        assertNull(c.systemPrompt)
        assertNull(AssistantConfig.parse(JSONObject("""{"url": ""}""")))
        assertNull(AssistantConfig.parse(JSONObject("""{"url": "http://x/v1", "enabled": false}""")))
        assertEquals(mapOf("X-Hermes-Session-Id" to "tv"), cfg(""", "headers": {"X-Hermes-Session-Id": "tv"}""").headers)
    }

    @Test
    fun requestCarriesTheWholeConversation() {
        val body = AssistantClient.requestBody(cfg(""", "systemPrompt": "Be brief." """),
            listOf(AssistantClient.Turn("user", "hi"), AssistantClient.Turn("assistant", "hello"), AssistantClient.Turn("user", "lights?")))
        assertEquals("hermes-agent", body.getString("model"))
        assertEquals(false, body.getBoolean("stream"))
        val m = body.getJSONArray("messages")
        assertEquals(4, m.length())
        assertEquals("system", m.getJSONObject(0).getString("role"))
        assertEquals("lights?", m.getJSONObject(3).getString("content"))
    }

    @Test
    fun replyTextReadsStringAndPartContent() {
        assertEquals("Done.", AssistantClient.replyText("""{"choices":[{"message":{"role":"assistant","content":" Done. "}}]}"""))
        assertEquals("ab", AssistantClient.replyText(
            """{"choices":[{"message":{"content":[{"type":"text","text":"a"},{"type":"image_url"},{"type":"text","text":"b"}]}}]}"""))
        assertNull(AssistantClient.replyText("""{"choices":[]}"""))
        assertNull(AssistantClient.replyText("not json"))
        assertEquals("bad key", AssistantClient.errorMessage("""{"error":{"message":"bad key"}}"""))
    }
}
