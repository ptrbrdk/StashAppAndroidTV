package com.github.damontecres.stashapp.handy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

class HandyApiTest {
    private val server = HangingServer()

    @After
    fun tearDown() {
        server.close()
    }

    private fun api(setupTimeoutMs: Long = 60_000) =
        HandyApiV2(
            connectionKey = "abcde",
            client = OkHttpClient(),
            baseUrl = "http://127.0.0.1:${server.port}",
            uploadUrl = "http://127.0.0.1:${server.port}/upload?local=true",
            timeoutMs = 300,
            setupTimeoutMs = setupTimeoutMs,
        )

    @Test
    fun `cancelling a script load aborts it right away`() =
        runBlocking {
            // Off this thread, which blocks below waiting for the server
            val load = async(Dispatchers.IO) { api().setupScript("http://stash/script") }
            assertTrue(server.setupReceived.await(5, TimeUnit.SECONDS))
            val start = System.nanoTime()
            load.cancel()
            val ex = runCatching { load.await() }.exceptionOrNull()
            val elapsedMs = (System.nanoTime() - start) / 1_000_000
            assertTrue("was $ex", ex is CancellationException)
            assertTrue("took ${elapsedMs}ms", elapsedMs < 1_000)
            // The server sees the connection closed
            assertTrue(server.setupClosed.await(5, TimeUnit.SECONDS))
        }

    @Test
    fun `a slow script load times out as a script load timeout`() =
        runBlocking {
            val ex = withTimeout(5_000) { runCatching { api(setupTimeoutMs = 300).setupScript("http://stash/script") } }
            assertTrue("was ${ex.exceptionOrNull()}", ex.exceptionOrNull() is HandyException.ScriptLoadTimeout)
        }

    @Test
    fun `other timeouts are network errors`() =
        runBlocking {
            server.hangOnEverything = true
            val ex = withTimeout(5_000) { runCatching { api().stop() } }
            assertTrue("was ${ex.exceptionOrNull()}", ex.exceptionOrNull() is HandyException.Network)
        }

    @Test
    fun `scripts are uploaded as a file and the hosted url returned`() =
        runBlocking {
            val url = withTimeout(5_000) { api().uploadScript("0,0\n1000,100".toByteArray()) }
            assertEquals("https://hosted/abc", url)
            val body = server.uploadBody
            assertTrue(body, body.contains("""name="syncFile"; filename="script.csv""""))
            assertTrue(body, body.contains("0,0\n1000,100"))
        }

    @Test
    fun `a script is downloaded from Stash`() =
        runBlocking {
            val csv = withTimeout(5_000) { fetchStashScript(OkHttpClient(), "http://127.0.0.1:${server.port}/scene/1/interactive_csv") }
            assertEquals("0,0\n1000,100", String(csv))
        }

    @Test
    fun `a redirect to Stash's login page is not a script`() =
        runBlocking {
            val ex =
                withTimeout(5_000) {
                    runCatching { fetchStashScript(OkHttpClient(), "http://127.0.0.1:${server.port}/scene/2/interactive_csv") }
                }.exceptionOrNull()
            assertTrue("was $ex", ex is HandyException.ScriptFetchFailed && ex.message == "HTTP 302")
        }

    // Bodies as sent by the Handy v2 API
    @Test
    fun `bad request for a script url is not a connection key error`() {
        val ex =
            HandyApiV2.badRequest(
                """{"name":"UNSUPPORTED_URL","message":"Unsupported url or the server can not access the script at the specified url"}""",
            )
        assertTrue("was $ex", ex is HandyException.ScriptUrlRejected)
    }

    @Test
    fun `bad request for the connection key is a connection key error`() {
        val invalid = HandyApiV2.badRequest("""{"name":"Bad request","message":"Invalid connection key or channel reference"}""")
        assertTrue("was $invalid", invalid is HandyException.InvalidConnectionKey)
        val missing = HandyApiV2.badRequest("""{"name":"Bad request","message":"Missing connection key in request"}""")
        assertTrue("was $missing", missing is HandyException.InvalidConnectionKey)
    }

    @Test
    fun `other bad requests keep the server's explanation`() {
        val ex = HandyApiV2.badRequest("""{"name":"Bad request","message":"something else"}""")
        assertTrue("was $ex", ex is HandyException.Api && ex.code == 400 && ex.message == "Bad request: something else")
        val notJson = HandyApiV2.badRequest("oops")
        assertTrue("was $notJson", notJson is HandyException.Api && notJson.message == "HTTP 400")
    }

    /**
     * Answers PUT /mode, uploads, and Stash's script and login pages, and never answers anything
     * else. Scene 2's script redirects to the login page.
     */
    private class HangingServer {
        private val socket = ServerSocket(0)
        val port = socket.localPort
        val setupReceived = CountDownLatch(1)
        val setupClosed = CountDownLatch(1)

        @Volatile
        var hangOnEverything = false

        @Volatile
        var uploadBody = ""

        init {
            thread(isDaemon = true) {
                while (!socket.isClosed) {
                    val client = runCatching { socket.accept() }.getOrNull() ?: break
                    thread(isDaemon = true) { serve(client) }
                }
            }
        }

        private fun serve(client: Socket) {
            client.use {
                val input = it.getInputStream().bufferedReader()
                val output = it.getOutputStream()
                while (true) {
                    val requestLine = input.readLine() ?: return
                    var length = 0
                    while (true) {
                        val header = input.readLine() ?: return
                        if (header.isEmpty()) break
                        if (header.startsWith("Content-Length:", ignoreCase = true)) {
                            length = header.substringAfter(':').trim().toInt()
                        }
                    }
                    val received = CharArray(length).also { buffer -> repeat(length) { i -> buffer[i] = input.read().toChar() } }
                    val page =
                        when {
                            requestLine.contains("/scene/1/") -> "200 OK\r\n" to "0,0\n1000,100"
                            requestLine.contains("/scene/2/") -> "302 Found\r\nLocation: /login\r\n" to ""
                            requestLine.contains("/login") -> "200 OK\r\n" to "<html></html>"
                            else -> null
                        }
                    if (page != null) {
                        val (head, content) = page
                        output.write("HTTP/1.1 ${head}Content-Length: ${content.length}\r\n\r\n$content".toByteArray())
                        output.flush()
                        continue
                    }
                    val isUpload = requestLine.contains("/upload")
                    if (isUpload) uploadBody = String(received)
                    if (!hangOnEverything && (isUpload || requestLine.contains("/mode"))) {
                        val body = if (isUpload) """{"url":"https://hosted/abc","success":true}""" else """{"result":0}"""
                        output.write(
                            "HTTP/1.1 200 OK\r\nContent-Type: application/json\r\nContent-Length: ${body.length}\r\n\r\n$body"
                                .toByteArray(),
                        )
                        output.flush()
                        continue
                    }
                    if (requestLine.contains("/hssp/setup")) setupReceived.countDown()
                    // Hang until the client closes the connection
                    while (input.read() != -1) Unit
                    if (requestLine.contains("/hssp/setup")) setupClosed.countDown()
                    return
                }
            }
        }

        fun close() = socket.close()
    }
}
