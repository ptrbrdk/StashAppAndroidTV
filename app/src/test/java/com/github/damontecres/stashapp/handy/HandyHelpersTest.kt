package com.github.damontecres.stashapp.handy

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HandyHelpersTest {
    @Test
    fun `script url points at Stash's CSV conversion`() {
        assertEquals(
            "http://192.168.1.5:9999/scene/12/interactive_csv",
            stashScriptUrl("http://192.168.1.5:9999/scene/12/funscript"),
        )
        assertEquals(
            "https://stash.example.com/scene/12/interactive_csv?apikey=xyz",
            stashScriptUrl("https://stash.example.com/scene/12/funscript?apikey=xyz"),
        )
    }

    @Test
    fun `unexpected funscript urls are rejected`() {
        assertNull(stashScriptUrl("not a url"))
        assertNull(stashScriptUrl("http://stash/scene/12/stream"))
    }

    @Test
    fun `upload response gives the hosted url`() {
        assertEquals(
            "https://www.handyfeeling.com/api/hosting/v1/download/abc",
            HandyApiV2.parseUploadResponse(
                """{"url":"https://www.handyfeeling.com/api/hosting/v1/download/abc","success":true,"info":"File is uploaded"}""",
            ),
        )
    }

    @Test
    fun `failed uploads are recognised`() {
        val rejected = runCatching { HandyApiV2.parseUploadResponse("\"missing or bad file\"") }.exceptionOrNull()
        assertTrue("was $rejected", rejected is HandyException.UploadFailed)
        val unsuccessful = runCatching { HandyApiV2.parseUploadResponse("""{"success":false,"info":"too big"}""") }.exceptionOrNull()
        assertTrue("was $unsuccessful", unsuccessful is HandyException.UploadFailed && unsuccessful.message == "too big")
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
