package com.github.damontecres.stashapp.handy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

/**
 * The commands this app sends to a Handy. Kept small so that a different API version can replace it.
 */
interface HandyDevice {
    suspend fun info(): HandyInfo

    suspend fun serverTime(): Long

    /**
     * Load the script at [url] for HSSP playback. The Handy downloads it itself.
     */
    suspend fun setupScript(url: String)

    suspend fun play(
        startTimeMs: Long,
        estimatedServerTimeMs: Long,
    )

    suspend fun stop()
}

data class HandyInfo(
    val model: String,
    val firmwareVersion: String,
)

/**
 * Why a Handy request failed
 */
sealed class HandyException(
    message: String,
    cause: Throwable? = null,
) : Exception(message, cause) {
    class NoConnectionKey : HandyException("No connection key")

    class InvalidConnectionKey : HandyException("Invalid connection key")

    /** The device is not online, or the connection key does not match a device */
    class Offline : HandyException("Device not connected")

    /** The device could not download the script */
    class DownloadFailed(
        message: String,
    ) : HandyException(message)

    class Network(
        cause: Throwable,
    ) : HandyException(cause.message ?: "Network error", cause)

    class Api(
        val code: Int?,
        message: String,
    ) : HandyException(message)
}

/**
 * Client for the Handy REST API v2 (firmware 3). See docs/adr/0001-handy-api-v2.md in the workspace.
 */
class HandyApiV2(
    private val connectionKey: String,
    client: OkHttpClient,
    private val baseUrl: String = BASE_URL,
) : HandyDevice {
    // Never cache device calls
    private val client =
        client
            .newBuilder()
            .cache(null)
            .callTimeout(15, TimeUnit.SECONDS)
            .build()

    override suspend fun info(): HandyInfo {
        val connected = request("GET", "/connected")
        if (connected["connected"]?.jsonPrimitive?.booleanOrNull != true) {
            throw HandyException.Offline()
        }
        val info = request("GET", "/info")
        return HandyInfo(
            model = info["model"]?.jsonPrimitive?.content ?: "?",
            firmwareVersion = info["fwVersion"]?.jsonPrimitive?.content ?: "?",
        )
    }

    override suspend fun serverTime(): Long =
        request("GET", "/servertime")["serverTime"]?.jsonPrimitive?.longOrNull
            ?: throw HandyException.Api(null, "Missing serverTime")

    override suspend fun setupScript(url: String) {
        request("PUT", "/mode", buildJsonObject { put("mode", MODE_HSSP) })
        try {
            request("PUT", "/hssp/setup", buildJsonObject { put("url", url) })
        } catch (ex: HandyException.Api) {
            // Firmware 3 reports a failed download as a generic error
            if (ex.code == ERROR_GENERIC) throw HandyException.DownloadFailed(ex.message ?: "")
            throw ex
        }
    }

    override suspend fun play(
        startTimeMs: Long,
        estimatedServerTimeMs: Long,
    ) {
        request(
            "PUT",
            "/hssp/play",
            buildJsonObject {
                put("estimatedServerTime", estimatedServerTimeMs)
                put("startTime", startTimeMs)
            },
        )
    }

    override suspend fun stop() {
        request("PUT", "/hssp/stop")
    }

    private suspend fun request(
        method: String,
        path: String,
        body: JsonObject? = null,
    ): JsonObject =
        withContext(Dispatchers.IO) {
            if (connectionKey.isBlank()) throw HandyException.NoConnectionKey()
            if (!CONNECTION_KEY_REGEX.matches(connectionKey)) throw HandyException.InvalidConnectionKey()
            val requestBody =
                when {
                    body != null -> body.toString().toRequestBody(JSON)
                    method == "PUT" -> "".toRequestBody(JSON)
                    else -> null
                }
            val request =
                Request
                    .Builder()
                    .url(baseUrl + path)
                    .header("X-Connection-Key", connectionKey)
                    .header("Accept", "application/json")
                    .method(method, requestBody)
                    .build()
            val text =
                try {
                    client.newCall(request).execute().use { response ->
                        if (response.code == 400) throw HandyException.InvalidConnectionKey()
                        if (!response.isSuccessful) {
                            throw HandyException.Api(response.code, "HTTP ${response.code}")
                        }
                        response.body.string()
                    }
                } catch (ex: IOException) {
                    throw HandyException.Network(ex)
                }
            parseResponse(text)
        }

    companion object {
        const val BASE_URL = "https://www.handyfeeling.com/api/handy/v2"
        private const val MODE_HSSP = 1
        private val JSON = "application/json".toMediaType()
        private val CONNECTION_KEY_REGEX = Regex("^[a-zA-Z0-9]{5,64}$")

        /**
         * Parse a v2 response body, throwing if it is an error response
         */
        internal fun parseResponse(text: String): JsonObject {
            val json =
                try {
                    Json.parseToJsonElement(text).jsonObject
                } catch (ex: IllegalArgumentException) {
                    throw HandyException.Api(null, "Unexpected response: ${text.take(100)}")
                }
            val error = json["error"]?.asObject() ?: return json
            val code = error["code"]?.jsonPrimitive?.intOrNull
            val message = error["message"]?.jsonPrimitive?.content ?: "Unknown error"
            if (error["connected"]?.jsonPrimitive?.booleanOrNull == false) {
                throw HandyException.Offline()
            }
            if (code == ERROR_DOWNLOAD_FAILED) throw HandyException.DownloadFailed(message)
            throw HandyException.Api(code, message)
        }

        private const val ERROR_GENERIC = 4000
        private const val ERROR_DOWNLOAD_FAILED = 4001

        private fun JsonElement.asObject(): JsonObject? = this as? JsonObject
    }
}
