package io.github.ccch1mneyyy.dsh_app.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.HttpURLConnection
import java.net.URL

/** The loopback MCP endpoint the app's own reverse tunnel publishes. */
class PhoneGatewayServerTest {
    private fun gateway(): PhoneGatewayServer {
        val server = McpServer(PhoneToolCatalog.listJson(), { _, _, _ -> ToolOutput("ok") })
        val gateway = PhoneGatewayServer(server)
        assertNotNull(gateway.start(0))
        return gateway
    }

    private fun call(
        port: Int,
        method: String,
        path: String = "/mcp",
        body: String? = null,
        bearer: String? = PhoneGatewayServer.BEARER,
    ): Pair<Int, String> {
        val connection = URL("http://127.0.0.1:$port$path").openConnection() as HttpURLConnection
        connection.requestMethod = method
        connection.setRequestProperty("accept", "application/json")
        if (bearer != null) connection.setRequestProperty("authorization", "Bearer $bearer")
        if (body != null) {
            connection.doOutput = true
            connection.setRequestProperty("content-type", "application/json")
            connection.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
        }
        val status = connection.responseCode
        val stream = if (status >= 400) connection.errorStream else connection.inputStream
        val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
        connection.disconnect()
        return status to text
    }

    private fun rpc(id: Int, method: String, params: String = "{}") =
        """{"jsonrpc":"2.0","id":$id,"method":"$method","params":$params}"""

    private fun bodyOf(json: String): Map<*, *> = Json.parse(json) as Map<*, *>

    @Test
    fun initializeAdvertisesThePhoneServer() {
        val gateway = gateway()
        try {
            val (status, body) = call(gateway.port!!, "POST", body = rpc(1, "initialize"))
            assertEquals(200, status)
            val result = bodyOf(body)["result"] as Map<*, *>
            val info = result["serverInfo"] as Map<*, *>
            assertEquals("dsh-app-phone", info["name"])
            val capabilities = result["capabilities"] as Map<*, *>
            assertTrue(capabilities.containsKey("tools"))
        } finally {
            gateway.stop()
        }
    }

    @Test
    fun toolsListServesTheWholeCatalog() {
        val gateway = gateway()
        try {
            val (status, body) = call(gateway.port!!, "POST", body = rpc(2, "tools/list"))
            assertEquals(200, status)
            val tools = (bodyOf(body)["result"] as Map<*, *>)["tools"] as List<*>
            assertEquals(16, tools.size)
            val names = tools.map { (it as Map<*, *>)["name"] }
            assertEquals(PhoneToolCatalog.tools.map { it.name }.toSet(), names.toSet())
        } finally {
            gateway.stop()
        }
    }

    @Test
    fun toolsCallRunsThroughTheSharedDispatcher() {
        val gateway = gateway()
        try {
            val (status, body) = call(
                gateway.port!!, "POST",
                body = """{"jsonrpc":"2.0","id":3,"method":"tools/call","params":{"name":"apps","arguments":{}}}""",
            )
            assertEquals(200, status)
            val result = bodyOf(body)["result"] as Map<*, *>
            val content = result["content"] as List<*>
            assertEquals("ok", (content.first() as Map<*, *>)["text"])
        } finally {
            gateway.stop()
        }
    }

    @Test
    fun notificationsAreAcceptedWithoutABody() {
        val gateway = gateway()
        try {
            val notification = """{"jsonrpc":"2.0","method":"notifications/initialized"}"""
            val (status, body) = call(gateway.port!!, "POST", body = notification)
            assertEquals(202, status)
            assertEquals("", body)
        } finally {
            gateway.stop()
        }
    }

    @Test
    fun bearerIsTheOnlyGate() {
        val gateway = gateway()
        try {
            assertEquals(401, call(gateway.port!!, "POST", body = rpc(4, "tools/list"), bearer = "wrong").first)
            assertEquals(401, call(gateway.port!!, "POST", body = rpc(4, "tools/list"), bearer = null).first)
            assertEquals(200, call(gateway.port!!, "POST", body = rpc(4, "tools/list")).first)
        } finally {
            gateway.stop()
        }
    }

    @Test
    fun anythingButPostMcpIs405() {
        val gateway = gateway()
        try {
            assertEquals(405, call(gateway.port!!, "GET").first)
            assertEquals(405, call(gateway.port!!, "POST", path = "/other", body = rpc(5, "tools/list")).first)
        } finally {
            gateway.stop()
        }
    }

    @Test
    fun aBodyThatIsNotJsonIsAJsonRpcParseError() {
        val gateway = gateway()
        try {
            val (status, body) = call(gateway.port!!, "POST", body = "not json")
            assertEquals(400, status)
            val error = bodyOf(body)["error"] as Map<*, *>
            assertEquals(-32700L, error["code"])
        } finally {
            gateway.stop()
        }
    }
}
