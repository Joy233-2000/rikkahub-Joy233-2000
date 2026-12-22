package me.rerere.ai.util

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ErrorParserTest {
    @Test
    fun `sse wrapped error body still yields the server message`() {
        // 小米 400 时返回的原始正文：JSON 被包在流式的 data: 后面
        val raw = """data:{"error":{"code":"400","message":"Invalid request parameters","param":"","type":"BadRequest"}}"""
        val error = parseErrorBody(raw)!!
        assertEquals("Invalid request parameters", error.message)
    }

    @Test
    fun `plain json error keeps working`() {
        val raw = """{"error":{"message":"quota exceeded","type":"insufficient_quota"}}"""
        assertEquals("quota exceeded", parseErrorBody(raw)!!.message)
    }

    @Test
    fun `multi line sse framing is stripped including event and comment lines`() {
        val raw = ": keep-alive\nevent: error\ndata: {\"error\":\ndata:   {\"message\":\"too many requests\"}}"
        assertEquals("too many requests", parseErrorBody(raw)!!.message)
    }

    @Test
    fun `non json body falls back to the raw text instead of a parser error`() {
        val raw = "<html><body>502 Bad Gateway</body></html>"
        assertEquals(raw, parseErrorBody(raw)!!.message)

        val huge = "x".repeat(2000)
        assertEquals(500, parseErrorBody(huge)!!.message!!.length)
    }

    @Test
    fun `empty body gives no error`() {
        assertNull(parseErrorBody(null))
        assertNull(parseErrorBody(""))
        assertNull(parseErrorBody("  \n "))
    }

    @Test
    fun `a body that merely mentions data colon is not mistaken for sse`() {
        val raw = "upstream says: data: is not json"
        assertEquals(raw, parseErrorBody(raw)!!.message)
        assertTrue(stripSsePrefix(raw) == raw)
    }
}
