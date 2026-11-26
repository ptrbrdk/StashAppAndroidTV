package com.github.damontecres.stashapp.handy

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

sealed interface HandyLoadResult {
    data object Loaded : HandyLoadResult

    data class Failed(
        val error: HandyException,
    ) : HandyLoadResult
}

/**
 * Keeps a Handy in sync with video playback of one scene at a time.
 *
 * The caller reports what the player does ([loadScene], [setPlaying], [onSeek], [release]) and this
 * decides what to send to the device:
 * - The Handy only moves while the video is actually playing at normal speed. Pausing, buffering
 *   and any other playback speed stop it (API v2 cannot change the script speed).
 * - Whenever it should move again, or the user seeks while it moves, it is restarted at the
 *   current video position plus the Sync Offset.
 *
 * Commands are sent one at a time in order. [position] is read right before each play command, on
 * [scope]'s thread, so [scope] should use the player's thread.
 *
 * @param syncOffsetMs positive values make the Handy move earlier relative to the video
 * @param serverTimeOffset returns the estimated offset from this device's clock to the Handy server's
 */
class HandySyncController(
    private val device: HandyDevice,
    private val scope: CoroutineScope,
    private val position: () -> Long,
    private val syncOffsetMs: Long,
    private val serverTimeOffset: suspend () -> Long,
    private val onLoadResult: (sceneId: String, result: HandyLoadResult) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
    private val seekSettleMs: Long = SEEK_SETTLE_MS,
    private val releaseScope: CoroutineScope = scope,
) {
    private val commands = Mutex()

    private var sceneId: String? = null
    private var scriptReady = false
    private var shouldMove = false
    private var deviceMoving = false

    private var loadJob: Job? = null
    private var seekJob: Job? = null
    private var released = false

    /**
     * A new scene is playing. [script] downloads its CSV script, and is null when the scene is not
     * interactive. The script is put on Handy's script hosting for the device to download.
     *
     * Calling again for the scene already loaded or loading does nothing.
     */
    fun loadScene(
        sceneId: String,
        script: (suspend () -> ByteArray)?,
    ) {
        if (released || sceneId == this.sceneId) return
        clearScene()
        this.sceneId = sceneId
        if (script == null) return
        loadJob =
            scope.launch {
                val result =
                    try {
                        val url = device.uploadScript(script())
                        commands.withLock {
                            serverTimeOffset()
                            device.setupScript(url)
                        }
                        HandyLoadResult.Loaded
                    } catch (ex: CancellationException) {
                        throw ex
                    } catch (ex: HandyException) {
                        Timber.w(ex, "Handy script load failed for scene %s", sceneId)
                        HandyLoadResult.Failed(ex)
                    }
                if (result == HandyLoadResult.Loaded) {
                    scriptReady = true
                    if (shouldMove) sendPlay()
                }
                onLoadResult(sceneId, result)
            }
    }

    /**
     * Forget the current scene and stop the device, e.g. when moving to another scene
     */
    fun clearScene() {
        loadJob?.cancel()
        seekJob?.cancel()
        sceneId = null
        scriptReady = false
        if (deviceMoving) sendStop()
    }

    /**
     * The player started or stopped actually playing (including buffering), or its speed changed
     */
    fun setPlaying(
        playing: Boolean,
        speed: Float,
    ) {
        val move = playing && speed == 1f
        if (released || move == shouldMove) return
        shouldMove = move
        seekJob?.cancel()
        if (!scriptReady) return
        if (move) sendPlay() else sendStop()
    }

    /**
     * The user moved the playback position
     */
    fun onSeek() {
        if (released || !scriptReady || !shouldMove) return
        // Wait for rapid repeated seeks (e.g. holding a skip button) to settle
        seekJob?.cancel()
        seekJob =
            scope.launch {
                delay(seekSettleMs)
                sendPlay()
            }
    }

    /**
     * Playback is over, stop the device
     */
    fun release() {
        if (released) return
        released = true
        loadJob?.cancel()
        seekJob?.cancel()
        val wasActive = scriptReady || deviceMoving
        scriptReady = false
        if (wasActive) {
            deviceMoving = false
            releaseScope.launch { send("stop") { device.stop() } }
        }
    }

    private fun sendPlay() {
        deviceMoving = true
        scope.launch {
            send("play") {
                // Recheck: the state may have changed while waiting for the previous command
                if (!scriptReady || !shouldMove) return@send
                val offset = serverTimeOffset()
                val startTime = (position() + syncOffsetMs).coerceAtLeast(0)
                device.play(startTime, clock() + offset)
            }
        }
    }

    private fun sendStop() {
        deviceMoving = false
        scope.launch { send("stop") { device.stop() } }
    }

    private suspend fun send(
        name: String,
        block: suspend () -> Unit,
    ) {
        commands.withLock {
            try {
                block()
            } catch (ex: CancellationException) {
                throw ex
            } catch (ex: HandyException) {
                Timber.w(ex, "Handy %s failed", name)
            }
        }
    }

    companion object {
        const val SEEK_SETTLE_MS = 300L
    }
}
