package com.github.damontecres.stashapp.handy

import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Estimates the offset between this device's clock and the Handy server's clock, which the Handy
 * needs to start a script at the right moment.
 *
 * Follows the TIMESYNC procedure of the Handy API: sample the server time several times, correct
 * each sample by half its round trip, and average. Samples more than one standard deviation from
 * the mean are dropped first, as Stash's web player does.
 */
class HandyTimeSync(
    private val device: HandyDevice,
    private val clock: () -> Long = System::currentTimeMillis,
    private val sampleCount: Int = 30,
) {
    suspend fun measureOffsetMs(): Long {
        val samples =
            List(sampleCount) {
                val sent = clock()
                val serverTime = device.serverTime()
                val received = clock()
                offsetOf(sent, serverTime, received)
            }
        return averageWithoutOutliers(samples)
    }

    companion object {
        fun offsetOf(
            sentMs: Long,
            serverTimeMs: Long,
            receivedMs: Long,
        ): Long = serverTimeMs + (receivedMs - sentMs) / 2 - receivedMs

        fun averageWithoutOutliers(samples: List<Long>): Long {
            require(samples.isNotEmpty())
            val mean = samples.average()
            val sd = sqrt(samples.sumOf { (it - mean) * (it - mean) } / samples.size)
            val kept = samples.filter { abs(it - mean) <= sd }.ifEmpty { samples }
            return Math.round(kept.average())
        }
    }
}
