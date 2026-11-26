package com.sven.cardesk.ai

import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** 校验服务端 /car/getAiTalk 响应结构能被正确解析。 */
class AiTalkApiTest {

    private val gson = Gson()

    @Test
    fun parsesSuccessfulReply() {
        val json = """
            {"msg":"获取成功","code":200,"data":{"reply":"今天晴，气温 18 到 25 度。","sessionId":"t1"}}
        """.trimIndent()
        val envelope = gson.fromJson(json, AiTalkEnvelope::class.java)
        assertEquals(200, envelope.code)
        assertEquals("今天晴，气温 18 到 25 度。", envelope.data?.reply)
        assertEquals("t1", envelope.data?.sessionId)
    }

    @Test
    fun parsesErrorEnvelope() {
        val json = """{"msg":"AI 服务暂不可用，请稍后再试","code":500}"""
        val envelope = gson.fromJson(json, AiTalkEnvelope::class.java)
        assertEquals(500, envelope.code)
        assertTrue(envelope.data == null)
        assertFalse(envelope.code == 200)
    }

    @Test
    fun serializesRealtimeLocationFields() {
        val request = AiTalkRequest(
            text = "今天天气怎么样",
            userId = "u1",
            city = "厦门",
            latitude = 24.48,
            longitude = 118.08
        )
        val json = gson.toJson(request)
        assertTrue(json.contains("\"city\":\"厦门\""))
        assertTrue(json.contains("\"latitude\":24.48"))
        assertTrue(json.contains("\"longitude\":118.08"))
    }
}
