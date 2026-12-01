package com.github.damontecres.stashapp.handy

import android.content.Context
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import com.github.damontecres.stashapp.R
import com.github.damontecres.stashapp.proto.HandyPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import kotlin.time.Duration.Companion.minutes

val HandyPreferences.loadConfirmationEnabled get() = !hasShowLoadConfirmation() || showLoadConfirmation

val HandyPreferences.loadFailureNoticeEnabled get() = !hasShowLoadFailureNotice() || showLoadFailureNotice

/**
 * Where Stash serves a scene's script as CSV, the format the Handy plays
 *
 * @param funscriptUrl the scene's `paths.funscript`
 */
fun stashScriptUrl(funscriptUrl: String): String? {
    val url = funscriptUrl.toHttpUrlOrNull() ?: return null
    if (url.pathSegments.lastOrNull() != "funscript") return null
    return url
        .newBuilder()
        .setPathSegment(url.pathSize - 1, "interactive_csv")
        .build()
        .toString()
}

/**
 * Download a scene's CSV script from Stash. [client] authenticates to Stash, so the API key never
 * leaves the LAN.
 */
suspend fun fetchStashScript(
    client: OkHttpClient,
    url: String,
): ByteArray =
    withContext(Dispatchers.IO) {
        try {
            // Stash redirects to its login page if the API key is missing or wrong
            val noRedirects = client.newBuilder().followRedirects(false).build()
            noRedirects.newCall(Request.Builder().url(url).build()).execute().use {
                if (!it.isSuccessful) throw HandyException.ScriptFetchFailed("HTTP ${it.code}")
                it.body.bytes()
            }
        } catch (ex: IOException) {
            throw HandyException.ScriptFetchFailed(ex.message ?: "Network error")
        }
    }

fun HandyException.describe(context: Context): String =
    when (this) {
        is HandyException.NoConnectionKey -> context.getString(R.string.handy_error_no_key)
        is HandyException.InvalidConnectionKey -> context.getString(R.string.handy_error_invalid_key)
        is HandyException.ScriptUrlRejected -> context.getString(R.string.handy_error_script_url_rejected)
        is HandyException.Offline -> context.getString(R.string.handy_error_offline)
        is HandyException.DownloadFailed -> context.getString(R.string.handy_error_download)
        is HandyException.ScriptFetchFailed -> context.getString(R.string.handy_error_script_fetch, message)
        is HandyException.UploadFailed -> context.getString(R.string.handy_error_upload, message)
        is HandyException.Network -> context.getString(R.string.handy_error_network)
        is HandyException.ScriptLoadTimeout -> context.getString(R.string.handy_error_script_load_timeout)
        is HandyException.Api -> context.getString(R.string.handy_error_other, message)
    }

/**
 * Caches the Handy server time offset across scenes. Measuring takes a few seconds, and the clocks
 * drift slowly, so it is re-measured only occasionally.
 */
object HandyServerTime {
    private val maxAge = 30.minutes.inWholeMilliseconds
    private val lock = Mutex()
    private var offsetMs: Long? = null
    private var measuredAt = 0L

    suspend fun offset(device: HandyDevice): Long =
        lock.withLock {
            val now = System.currentTimeMillis()
            offsetMs?.takeIf { now - measuredAt < maxAge }
                ?: HandyTimeSync(device).measureOffsetMs().also {
                    offsetMs = it
                    measuredAt = now
                }
        }
}

/**
 * Reports player events to a [HandySyncController]
 */
class HandyPlayerListener(
    private val player: Player,
    private val controller: HandySyncController,
) : Player.Listener {
    override fun onIsPlayingChanged(isPlaying: Boolean) {
        controller.setPlaying(isPlaying, player.playbackParameters.speed)
    }

    override fun onPlaybackParametersChanged(playbackParameters: PlaybackParameters) {
        controller.setPlaying(player.isPlaying, playbackParameters.speed)
    }

    override fun onPositionDiscontinuity(
        oldPosition: Player.PositionInfo,
        newPosition: Player.PositionInfo,
        reason: Int,
    ) {
        if (reason == Player.DISCONTINUITY_REASON_SEEK ||
            reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
        ) {
            controller.onSeek()
        }
    }
}
