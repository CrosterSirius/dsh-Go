package io.github.ccch1mneyyy.dsh_app.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/** The voice panel dispatches through the same handler as `tools/call`, without a socket. */
class McpServerDirectCallTest {
    @Test
    fun directCallRunsTheSameToolHandler() {
        var seenName = ""
        var seenApp = ""
        val server = McpServer(emptyList(), { name, args, caller ->
            seenName = name
            seenApp = args["app"] as? String ?: ""
            ToolOutput("opened:$name:$seenApp")
        })

        val out = server.directCall("open", mapOf("app" to "微信"))

        assertFalse(out.isError)
        assertEquals("open", seenName)
        assertEquals("微信", seenApp)
        assertEquals("opened:open:微信", out.text)
    }

    @Test
    fun directCallTurnsAHandlerCrashIntoAToolError() {
        val server = McpServer(emptyList(), { _, _, _ -> error("boom") })
        val out = server.directCall("open", mapOf("app" to "微信"))
        assertTrue(out.isError)
        assertTrue(out.text.contains("手机操控出错"))
    }
}
