package com.github.damontecres.stashapp.handy

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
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
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resumeWithException

/**
 * The commands this app sends to a Handy. Kept small so that a different API version can replace it.
 */
interface HandyDevice {
    suspend fun info(): HandyInfo

    suspend fun serverTime(): Long

    /**
     * Put a CSV script on Handy's script hosting, returning the URL to give [setupScript]
     */
    suspend fun uploadScript(csv: ByteArray): String

    /**
     * Load the script at [url] for HSSP playback. Handy's server only accepts URLs it can reach from
     * the internet (firmware 4 refuses every LAN URL), so use one from [uploadScript].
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

    /** Handy's server refused the script URL, e.g. because it cannot reach it from the internet */
    class ScriptUrlRejected(
        message: String,
    ) : HandyException(message)

    /** The device is not online, or the connection key does not match a device */
    class Offline : HandyException("Device not connected")

    /** The device could not download the script */
    class DownloadFailed(
        message: String,
    ) : HandyException(message)

    /** The script could not be downloaded from Stash */
    class ScriptFetchFailed(
        message: String,
    ) : HandyException(message)

    /** The script could not be put on Handy's script hosting */
    class UploadFailed(
        message: String,
    ) : HandyException(message)

    class Network(
        cause: Throwable,
    ) : HandyException(cause.message ?: "Network error", cause)

    /** The device did not finish downloading the script in time, e.g. because it is large */
    class ScriptLoadTimeout(
        cause: Throwable,
    ) : HandyException("Script load timed out", cause)

    class Api(
        val code: Int?,
        message: String,
    ) : HandyException(message)
}

/**
 * Client for the Handy REST API v2 (firmware 3, still served for firmware 4), and for Handy's script
 * hosting. See docs/adr/0001-handy-api-v2.md and 0002-script-delivery-to-handy.md in the workspace.
 */
class HandyApiV2(
    private val connectionKey: String,
    client: OkHttpClient,
    private val baseUrl: String = BASE_URL,
    private val uploadUrl: String = UPLOAD_URL,
    timeoutMs: Long = DEFAULT_TIMEOUT_MS,
    setupTimeoutMs: Long = SETUP_TIMEOUT_MS,
) : HandyDevice {
    // Never cache device calls
    private val client =
        client
            .newBuilder()
            .cache(null)
            .callTimeout(timeoutMs, TimeUnit.MILLISECONDS)
            .build()

    private val setupClient =
        this.client
            .newBuilder()
            .callTimeout(setupTimeoutMs, TimeUnit.MILLISECONDS)
            // The server replies only once the device has the script, so wait as long for the reply
            .readTimeout(setupTimeoutMs, TimeUnit.MILLISECONDS)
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

    override suspend fun uploadScript(csv: ByteArray): String {
        val body =
            MultipartBody
                .Builder()
                .setType(MultipartBody.FORM)
                .addFormDataPart("syncFile", "script.csv", csv.toRequestBody(CSV))
                .build()
        val request =
            Request
                .Builder()
                .url(uploadUrl)
                .post(body)
                .build()
        val text =
            try {
                withContext(Dispatchers.IO) {
                    client.newCall(request).execute().use {
                        val text = it.body.string()
                        if (!it.isSuccessful) throw HandyException.UploadFailed("HTTP ${it.code}: ${text.take(100)}")
                        text
                    }
                }
            } catch (ex: IOException) {
                throw HandyException.Network(ex)
            }
        return parseUploadResponse(text)
    }

    override suspend fun setupScript(url: String) {
        request("PUT", "/mode", buildJsonObject { put("mode", MODE_HSSP) })
        try {
            request("PUT", "/hssp/setup", buildJsonObject { put("url", url) }, scriptLoad = true)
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

    /**
     * @param scriptLoad the request makes the device download a script: it uses the long timeout,
     * reports timing out as [HandyException.ScriptLoadTimeout], and is aborted if cancelled
     */
    private suspend fun request(
        method: String,
        path: String,
        body: JsonObject? = null,
        scriptLoad: Boolean = false,
    ): JsonObject {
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
                if (scriptLoad) {
                    // Cancelling closes the connection at once, so the next command need not wait
                    setupClient.newCall(request).awaitText()
                } else {
                    // Other commands, such as stop, always run to completion even if cancelled
                    withContext(Dispatchers.IO) { client.newCall(request).execute().use { readText(it) } }
                }
            } catch (ex: InterruptedIOException) {
                // Call and socket timeouts
                throw if (scriptLoad) HandyException.ScriptLoadTimeout(ex) else HandyException.Network(ex)
            } catch (ex: IOException) {
                throw HandyException.Network(ex)
            }
        return parseResponse(text)
    }

    private suspend fun Call.awaitText(): String =
        suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onFailure(
                        call: Call,
                        e: IOException,
                    ) {
                        cont.resumeWithException(e)
                    }

                    override fun onResponse(
                        call: Call,
                        response: Response,
                    ) {
                        cont.resumeWith(runCatching { response.use { readText(it) } })
                    }
                },
            )
        }

    private fun readText(response: Response): String {
        val text = response.body.string()
        if (response.code == 400) throw badRequest(text)
        if (!response.isSuccessful) throw HandyException.Api(response.code, "HTTP ${response.code}")
        return text
    }

    companion object {
        const val BASE_URL = "https://www.handyfeeling.com/api/handy/v2"

        // Handy's script hosting, as used by Stash's web player
        const val UPLOAD_URL = "https://www.handyfeeling.com/api/sync/upload?local=true"
        private val CSV = "text/csv".toMediaType()

        /**
         * The hosted URL from an upload response, e.g. `{"url": "https://...", "success": true}`
         */
        internal fun parseUploadResponse(text: String): String {
            val json =
                runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
                    ?: throw HandyException.UploadFailed("Unexpected response: ${text.take(100)}")
            val url = json["url"]?.jsonPrimitive?.content
            if (json["success"]?.jsonPrimitive?.booleanOrNull != true || url.isNullOrBlank()) {
                val info = json["info"]?.jsonPrimitive?.content
                throw HandyException.UploadFailed(info ?: "Unexpected response: ${text.take(100)}")
            }
            return url
        }

        private const val MODE_HSSP = 1
        const val DEFAULT_TIMEOUT_MS = 15_000L

        // The Handy downloads the script during setup at roughly 30 KB/s, so large scripts take a while
        const val SETUP_TIMEOUT_MS = 90_000L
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
            throw HandyException.Api(code, errorDescription(code, error))
        }

        /**
         * What an HTTP 400 means. Its body is `{"name": ..., "message": ...}`, and only some are about
         * the connection key, e.g. `UNSUPPORTED_URL` when the server cannot fetch a script.
         */
        internal fun badRequest(text: String): HandyException {
            val json = runCatching { Json.parseToJsonElement(text).jsonObject }.getOrNull()
            val name =
                json
                    ?.get("name")
                    ?.jsonPrimitive
                    ?.content
                    .orEmpty()
            val message =
                json
                    ?.get("message")
                    ?.jsonPrimitive
                    ?.content
                    .orEmpty()
            return when {
                name == UNSUPPORTED_URL -> {
                    HandyException.ScriptUrlRejected(message.ifBlank { name })
                }

                message.contains("connection key", ignoreCase = true) -> {
                    HandyException.InvalidConnectionKey()
                }

                else -> {
                    val details = listOf(name, message).filter(String::isNotBlank).distinct().joinToString(": ")
                    HandyException.Api(400, details.ifBlank { "HTTP 400" })
                }
            }
        }

        private const val UNSUPPORTED_URL = "UNSUPPORTED_URL"

        /**
         * The Handy often sends an empty name and message, so the code is the only clue
         */
        private fun errorDescription(
            code: Int?,
            error: JsonObject,
        ): String {
            val details =
                listOf("name", "message")
                    .mapNotNull { error[it]?.jsonPrimitive?.content?.takeIf(String::isNotBlank) }
                    .distinct()
                    .joinToString(": ")
            return when {
                code == null -> details.ifBlank { "Unknown error" }
                details.isBlank() -> "code $code"
                else -> "code $code ($details)"
            }
        }

        private const val ERROR_GENERIC = 4000
        private const val ERROR_DOWNLOAD_FAILED = 4001

        private fun JsonElement.asObject(): JsonObject? = this as? JsonObject
    }
}
