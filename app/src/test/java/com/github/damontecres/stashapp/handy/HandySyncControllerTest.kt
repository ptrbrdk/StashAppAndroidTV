package com.github.damontecres.stashapp.handy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

private const val SERVER_OFFSET = 5_000L
private const val CSV = "0,0\n1000,100"
private const val HOSTED = "https://hosted/$CSV"
private val SCRIPT: suspend () -> ByteArray = { CSV.toByteArray() }

private class FakeHandy : HandyDevice {
    val commands = mutableListOf<String>()
    var failSetup: HandyException? = null
    var failUpload: HandyException? = null

    override suspend fun info() = HandyInfo("H01", "3.2.0")

    override suspend fun serverTime() = 0L

    override suspend fun uploadScript(csv: ByteArray): String {
        failUpload?.let { throw it }
        return "https://hosted/${String(csv)}"
    }

    override suspend fun setupScript(url: String) {
        failSetup?.let { throw it }
        commands += "setup $url"
    }

    override suspend fun play(
        startTimeMs: Long,
        estimatedServerTimeMs: Long,
    ) {
        commands += "play $startTimeMs @$estimatedServerTimeMs"
    }

    override suspend fun stop() {
        commands += "stop"
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class HandySyncControllerTest {
    private val device = FakeHandy()
    private var position = 0L
    private val results = mutableListOf<Pair<String, HandyLoadResult>>()

    private fun TestScope.controller(syncOffsetMs: Long = 0) =
        HandySyncController(
            device = device,
            scope = CoroutineScope(StandardTestDispatcher(testScheduler)),
            position = { position },
            syncOffsetMs = syncOffsetMs,
            serverTimeOffset = { SERVER_OFFSET },
            onLoadResult = { id, result -> results += id to result },
            clock = { 1_000_000L },
        )

    private val expectedServerTime = 1_000_000L + SERVER_OFFSET

    @Test
    fun `plays from the current position once the script loads`() =
        runTest {
            val handy = controller()
            position = 42_000
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("setup $HOSTED", "play 42000 @$expectedServerTime"), device.commands)
            assertEquals(listOf("1" to HandyLoadResult.Loaded), results)
        }

    @Test
    fun `waits for playback before moving`() =
        runTest {
            val handy = controller()
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("setup $HOSTED"), device.commands)
            position = 1_000
            handy.setPlaying(true, 1f)
            testScheduler.advanceUntilIdle()
            assertEquals("play 1000 @$expectedServerTime", device.commands.last())
        }

    @Test
    fun `scene that is not interactive sends nothing`() =
        runTest {
            val handy = controller()
            handy.setPlaying(true, 1f)
            handy.loadScene("1", null)
            handy.onSeek()
            handy.setPlaying(false, 1f)
            handy.release()
            testScheduler.advanceUntilIdle()
            assertTrue(device.commands.isEmpty())
            assertTrue(results.isEmpty())
        }

    @Test
    fun `pause stops and resume restarts at the new position`() =
        runTest {
            val handy = controller()
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            device.commands.clear()

            handy.setPlaying(false, 1f)
            testScheduler.advanceUntilIdle()
            position = 90_500
            handy.setPlaying(true, 1f)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("stop", "play 90500 @$expectedServerTime"), device.commands)
        }

    @Test
    fun `repeated seeks while playing restart once at the final position`() =
        runTest {
            val handy = controller()
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            device.commands.clear()

            position = 10_000
            handy.onSeek()
            testScheduler.advanceTimeBy(100)
            position = 20_000
            handy.onSeek()
            testScheduler.advanceTimeBy(100)
            position = 30_000
            handy.onSeek()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("play 30000 @$expectedServerTime"), device.commands)
        }

    @Test
    fun `seek while paused waits for resume`() =
        runTest {
            val handy = controller()
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            device.commands.clear()

            position = 60_000
            handy.onSeek()
            testScheduler.advanceUntilIdle()
            assertTrue(device.commands.isEmpty())

            handy.setPlaying(true, 1f)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("play 60000 @$expectedServerTime"), device.commands)
        }

    @Test
    fun `other playback speeds stop the device`() =
        runTest {
            val handy = controller()
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            device.commands.clear()

            handy.setPlaying(true, 1.5f)
            testScheduler.advanceUntilIdle()
            position = 5_000
            handy.setPlaying(true, 1f)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("stop", "play 5000 @$expectedServerTime"), device.commands)
        }

    @Test
    fun `sync offset shifts the start time and never goes below zero`() =
        runTest {
            val handy = controller(syncOffsetMs = -300)
            position = 1_000
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            assertEquals("play 700 @$expectedServerTime", device.commands.last())

            position = 100
            handy.onSeek()
            testScheduler.advanceUntilIdle()
            assertEquals("play 0 @$expectedServerTime", device.commands.last())
        }

    @Test
    fun `changing scene stops the device and loads the new script`() =
        runTest {
            val handy = controller()
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            device.commands.clear()

            handy.clearScene()
            position = 0
            handy.loadScene("2") { "script2".toByteArray() }
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("stop", "setup https://hosted/script2", "play 0 @$expectedServerTime"), device.commands)
        }

    @Test
    fun `loading the same scene again does nothing`() =
        runTest {
            val handy = controller()
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("setup $HOSTED"), device.commands)
            assertEquals(1, results.size)
        }

    @Test
    fun `failed load is reported and the device is left alone`() =
        runTest {
            val handy = controller()
            val error = HandyException.Offline()
            device.failSetup = error
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            handy.onSeek()
            handy.setPlaying(false, 1f)
            testScheduler.advanceUntilIdle()
            assertTrue(device.commands.isEmpty())
            assertEquals(listOf("1" to HandyLoadResult.Failed(error)), results)
        }

    @Test
    fun `failed upload is reported and the script is not set up`() =
        runTest {
            val handy = controller()
            val error = HandyException.UploadFailed("missing or bad file")
            device.failUpload = error
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            assertTrue(device.commands.isEmpty())
            assertEquals(listOf("1" to HandyLoadResult.Failed(error)), results)
        }

    @Test
    fun `failed download from Stash is reported`() =
        runTest {
            val handy = controller()
            val error = HandyException.ScriptFetchFailed("HTTP 401")
            handy.loadScene("1") { throw error }
            testScheduler.advanceUntilIdle()
            assertTrue(device.commands.isEmpty())
            assertEquals(listOf("1" to HandyLoadResult.Failed(error)), results)
        }

    @Test
    fun `release stops the device`() =
        runTest {
            val handy = controller()
            handy.setPlaying(true, 1f)
            handy.loadScene("1", SCRIPT)
            testScheduler.advanceUntilIdle()
            device.commands.clear()

            handy.release()
            handy.setPlaying(true, 1f)
            handy.onSeek()
            testScheduler.advanceUntilIdle()
            assertEquals(listOf("stop"), device.commands)
        }
}
