package com.github.damontecres.stashapp.handy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress
import java.net.UnknownHostException

class HandyHelpersTest {
    @Test
    fun `script url points at Stash's CSV conversion`() {
        assertEquals(
            "http://192.168.1.5:9999/scene/12/interactive_csv",
            handyScriptUrl("http://192.168.1.5:9999/scene/12/funscript", null),
        )
    }

    @Test
    fun `script url carries the api key`() {
        assertEquals(
            "http://stash:9999/scene/12/interactive_csv?apikey=abc",
            handyScriptUrl("http://stash:9999/scene/12/funscript", "abc"),
        )
        assertEquals(
            "http://stash:9999/scene/12/interactive_csv?apikey=xyz",
            handyScriptUrl("http://stash:9999/scene/12/funscript?apikey=xyz", "abc"),
        )
    }

    @Test
    fun `unexpected funscript urls are rejected`() {
        assertNull(handyScriptUrl("not a url", null))
        assertNull(handyScriptUrl("http://stash/scene/12/stream", null))
    }

    @Test
    fun `single label host names are replaced with the address this device resolves`() {
        val lookup = { _: String -> listOf(InetAddress.getByAddress("falcon", byteArrayOf(192.toByte(), 168.toByte(), 3, 9))) }
        assertEquals(
            "http://192.168.3.9:9999/scene/1/interactive_csv?apikey=abc",
            resolveHostForHandy("http://falcon:9999/scene/1/interactive_csv?apikey=abc", lookup),
        )
    }

    @Test
    fun `fully qualified names are never resolved`() {
        val lookup = { _: String -> throw AssertionError("should not look up") }
        assertEquals(
            "https://stash.example.com/scene/1/interactive_csv",
            resolveHostForHandy("https://stash.example.com/scene/1/interactive_csv", lookup),
        )
        assertEquals(
            "http://falcon.home.lan:9999/x",
            resolveHostForHandy("http://falcon.home.lan:9999/x", lookup),
        )
    }

    @Test
    fun `addresses and unresolvable hosts are left alone`() {
        val fail = { _: String -> throw UnknownHostException() }
        assertEquals("http://[::1]:9999/x", resolveHostForHandy("http://[::1]:9999/x", fail))
        assertEquals("http://10.0.0.2:9999/x", resolveHostForHandy("http://10.0.0.2:9999/x", fail))
        assertEquals("http://nowhere:9999/x", resolveHostForHandy("http://nowhere:9999/x", fail))
        val loopback = { _: String -> listOf(InetAddress.getByAddress("me", byteArrayOf(127, 0, 1, 1))) }
        assertEquals("http://me:9999/x", resolveHostForHandy("http://me:9999/x", loopback))
    }

    @Test
    fun `time offset corrects for half the round trip`() {
        // Sent at 1000, server says 6050, received at 1100: server time at receipt is about 6100
        assertEquals(5_000L, HandyTimeSync.offsetOf(1_000, 6_050, 1_100))
    }

    @Test
    fun `time offset ignores outliers`() {
        val samples = listOf(100L, 102L, 98L, 101L, 99L, 900L)
        assertEquals(100L, HandyTimeSync.averageWithoutOutliers(samples))
    }

    @Test
    fun `success responses are returned`() {
        val json = HandyApiV2.parseResponse("""{"connected":true}""")
        assertEquals("true", json["connected"].toString())
    }

    @Test
    fun `offline error is recognised`() {
        val ex =
            runCatching {
                HandyApiV2.parseResponse(
                    """{"error":{"code":1001,"name":"DeviceNotConnected","message":"Device not connected","connected":false}}""",
                )
            }.exceptionOrNull()
        assertTrue(ex is HandyException.Offline)
    }

    @Test
    fun `download failure is recognised`() {
        val ex =
            runCatching {
                HandyApiV2.parseResponse(
                    """{"error":{"code":4001,"name":"DOWNLOAD_FAILED","message":"failed","connected":true}}""",
                )
            }.exceptionOrNull()
        assertTrue(ex is HandyException.DownloadFailed)
    }

    @Test
    fun `other errors include the code even without a message`() {
        val ex =
            runCatching {
                HandyApiV2.parseResponse(
                    """{"error":{"code":4006,"name":"","message":"","connected":true}}""",
                )
            }.exceptionOrNull()
        assertTrue(ex is HandyException.Api)
        assertEquals(4006, (ex as HandyException.Api).code)
        assertEquals("code 4006", ex.message)
    }

    @Test
    fun `other errors include the code and details`() {
        val ex =
            runCatching {
                HandyApiV2.parseResponse(
                    """{"error":{"code":2002,"name":"ModeMismatch","message":"Wrong mode","connected":true}}""",
                )
            }.exceptionOrNull()
        assertEquals("code 2002 (ModeMismatch: Wrong mode)", ex?.message)
    }
}
