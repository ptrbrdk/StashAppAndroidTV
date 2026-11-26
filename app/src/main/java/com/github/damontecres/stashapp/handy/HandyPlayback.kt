package com.github.damontecres.stashapp.handy

import android.content.Context
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import com.github.damontecres.stashapp.R
import com.github.damontecres.stashapp.proto.HandyPreferences
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.net.Inet4Address
import java.net.InetAddress
import java.net.UnknownHostException
import kotlin.time.Duration.Companion.minutes

val HandyPreferences.loadConfirmationEnabled get() = !hasShowLoadConfirmation() || showLoadConfirmation

val HandyPreferences.loadFailureNoticeEnabled get() = !hasShowLoadFailureNotice() || showLoadFailureNotice

/**
 * The URL the Handy should download a scene's script from: Stash's CSV conversion of the scene's
 * Funscript, which the Handy fetches directly from the Stash server.
 *
 * @param funscriptUrl the scene's `paths.funscript`
 */
fun handyScriptUrl(
    funscriptUrl: String,
    apiKey: String?,
): String? {
    val url = funscriptUrl.toHttpUrlOrNull() ?: return null
    if (url.pathSegments.lastOrNull() != "funscript") return null
    return url
        .newBuilder()
        .setPathSegment(url.pathSize - 1, "interactive_csv")
        .apply {
            if (!apiKey.isNullOrBlank() && url.queryParameter("apikey") == null) {
                addQueryParameter("apikey", apiKey)
            }
        }.build()
        .toString()
}

/**
 * If [url]'s host is a single-label name (e.g. `falcon`), replace it with the IPv4 address this
 * device resolves it to.
 *
 * The Handy downloads scripts itself and does not apply the network's DNS search domain, so it
 * cannot resolve bare host names. Fully qualified names are left alone so that they still work
 * behind reverse proxies, as are IP addresses and names that cannot be resolved. Blocking: call off
 * the main thread.
 */
fun resolveHostForHandy(
    url: String,
    lookup: (String) -> List<InetAddress> = { InetAddress.getAllByName(it).toList() },
): String {
    val parsed = url.toHttpUrlOrNull() ?: return url
    // FQDNs and IPv4 addresses contain a dot, IPv6 addresses a colon
    if (parsed.host.contains('.') || parsed.host.contains(':')) return url
    val address =
        try {
            lookup(parsed.host).filterIsInstance<Inet4Address>().firstOrNull { !it.isLoopbackAddress }
        } catch (ex: UnknownHostException) {
            null
        } ?: return url
    return parsed
        .newBuilder()
        .host(address.hostAddress!!)
        .build()
        .toString()
}

fun HandyException.describe(context: Context): String =
    when (this) {
        is HandyException.NoConnectionKey -> context.getString(R.string.handy_error_no_key)
        is HandyException.InvalidConnectionKey -> context.getString(R.string.handy_error_invalid_key)
        is HandyException.ScriptUrlRejected -> context.getString(R.string.handy_error_script_url_rejected)
        is HandyException.Offline -> context.getString(R.string.handy_error_offline)
        is HandyException.DownloadFailed -> context.getString(R.string.handy_error_download)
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
