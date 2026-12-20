package com.tuhin118.morvax.ai.network

import com.tuhin118.morvax.ai.model.AiBounds
import com.tuhin118.morvax.ai.model.AiErrorType
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLException

sealed interface HttpPostOutcome {
    data class Success(val statusCode: Int, val body: String) : HttpPostOutcome
    data class HttpError(val statusCode: Int, val body: String) : HttpPostOutcome
    data class TransportFailure(
        val errorType: AiErrorType,
        val userMessage: String,
        val networkRequestDispatched: Boolean = true
    ) : HttpPostOutcome
}

class AiHttpClient {

    suspend fun postJson(
        endpointUrl: String,
        headers: Map<String, String>,
        jsonBody: String,
        connectTimeoutMs: Int,
        readTimeoutMs: Int,
        maxResponseBytes: Int = AiBounds.MAX_RESPONSE_BYTES
    ): HttpPostOutcome = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()

        val parsedUrl = try {
            URL(endpointUrl)
        } catch (_: IOException) {
            return@withContext HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "Invalid AI endpoint URL.",
                networkRequestDispatched = false
            )
        } catch (_: IllegalArgumentException) {
            return@withContext HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "Invalid AI endpoint URL.",
                networkRequestDispatched = false
            )
        }

        if (!parsedUrl.protocol.equals("https", ignoreCase = true)) {
            return@withContext HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.INVALID_REQUEST,
                userMessage = "Only HTTPS endpoints are permitted.",
                networkRequestDispatched = false
            )
        }

        val clampedConnect = connectTimeoutMs.coerceIn(
            AiBounds.MIN_CONNECT_TIMEOUT_MS,
            AiBounds.MAX_CONNECT_TIMEOUT_MS
        )
        val clampedRead = readTimeoutMs.coerceIn(
            AiBounds.MIN_READ_TIMEOUT_MS,
            AiBounds.MAX_READ_TIMEOUT_MS
        )

        val connection = try {
            (parsedUrl.openConnection() as? HttpsURLConnection)
                ?: return@withContext HttpPostOutcome.TransportFailure(
                    errorType = AiErrorType.INVALID_REQUEST,
                    userMessage = "Secure HTTPS connection could not be initialized.",
                    networkRequestDispatched = false
                )
        } catch (_: IOException) {
            return@withContext HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.NETWORK_UNAVAILABLE,
                userMessage = "Failed to open network connection.",
                networkRequestDispatched = false
            )
        } catch (_: SecurityException) {
            return@withContext HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.PERMISSION_DENIED,
                userMessage = "Network permission is missing or restricted.",
                networkRequestDispatched = false
            )
        }

        val ioExecutor = Dispatchers.IO.asExecutor()
        val cancellationHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
            if (cause != null) {
                ioExecutor.execute {
                    try {
                        connection.disconnect()
                    } catch (_: IOException) {
                        // Best-effort disconnect on cancellation.
                    } catch (_: RuntimeException) {
                        // Best-effort disconnect on cancellation.
                    }
                }
            }
        }

        var requestDispatched = false
        try {
            val requestBytes = jsonBody.toByteArray(Charsets.UTF_8)

            connection.requestMethod = "POST"
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.doInput = true
            connection.doOutput = true
            connection.connectTimeout = clampedConnect
            connection.readTimeout = clampedRead
            connection.setRequestProperty("Content-Type", "application/json; charset=utf-8")
            connection.setRequestProperty("Accept", "application/json")
            for ((headerName, headerValue) in headers) {
                connection.setRequestProperty(headerName, headerValue)
            }
            connection.setFixedLengthStreamingMode(requestBytes.size)

            currentCoroutineContext().ensureActive()

            // DNS resolution, TCP connect, and TLS handshake occur inside outputStream acquisition.
            // Mark requestDispatched = true ONLY after the request body is completely written and flushed.
            connection.outputStream.use { out ->
                out.write(requestBytes)
                out.flush()
            }
            requestDispatched = true

            currentCoroutineContext().ensureActive()

            val statusCode = connection.responseCode
            if (statusCode in 200..299) {
                val declaredLength = connection.contentLengthLong
                if (declaredLength > maxResponseBytes.toLong()) {
                    return@withContext HttpPostOutcome.TransportFailure(
                        errorType = AiErrorType.RESPONSE_TOO_LARGE,
                        userMessage = "AI response exceeded the 512 KB limit and was aborted.",
                        networkRequestDispatched = true
                    )
                }

                val stream = connection.inputStream
                    ?: return@withContext HttpPostOutcome.TransportFailure(
                        errorType = AiErrorType.INVALID_RESPONSE,
                        userMessage = "Empty response stream from AI server.",
                        networkRequestDispatched = true
                    )

                when (val readResult = readBoundedStream(stream, maxResponseBytes)) {
                    is StreamReadResult.Success -> {
                        currentCoroutineContext().ensureActive()
                        HttpPostOutcome.Success(statusCode = statusCode, body = readResult.text)
                    }
                    StreamReadResult.LimitExceeded -> {
                        HttpPostOutcome.TransportFailure(
                            errorType = AiErrorType.RESPONSE_TOO_LARGE,
                            userMessage = "AI response exceeded the 512 KB limit and was aborted without parsing.",
                            networkRequestDispatched = true
                        )
                    }
                }
            } else {
                val errStream = connection.errorStream ?: connection.inputStream
                val errorBody = if (errStream != null) {
                    when (val errRead = readBoundedStream(errStream, AiBounds.MAX_ERROR_BODY_BYTES)) {
                        is StreamReadResult.Success -> errRead.text
                        StreamReadResult.LimitExceeded -> ""
                    }
                } else {
                    ""
                }
                currentCoroutineContext().ensureActive()
                HttpPostOutcome.HttpError(statusCode = statusCode, body = errorBody)
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SocketTimeoutException) {
            currentCoroutineContext().ensureActive()
            HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.NETWORK_TIMEOUT,
                userMessage = "AI request timed out while waiting for a response.",
                networkRequestDispatched = requestDispatched
            )
        } catch (_: UnknownHostException) {
            currentCoroutineContext().ensureActive()
            HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.NETWORK_UNAVAILABLE,
                userMessage = "Unable to reach AI server. Check your internet connection.",
                networkRequestDispatched = requestDispatched
            )
        } catch (_: SSLException) {
            currentCoroutineContext().ensureActive()
            HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.NETWORK_UNAVAILABLE,
                userMessage = "Secure TLS connection to AI server failed.",
                networkRequestDispatched = requestDispatched
            )
        } catch (_: IOException) {
            currentCoroutineContext().ensureActive()
            HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.NETWORK_UNAVAILABLE,
                userMessage = "Network error while communicating with AI server.",
                networkRequestDispatched = requestDispatched
            )
        } catch (_: SecurityException) {
            currentCoroutineContext().ensureActive()
            HttpPostOutcome.TransportFailure(
                errorType = AiErrorType.PERMISSION_DENIED,
                userMessage = "Network access was denied by system policy.",
                networkRequestDispatched = requestDispatched
            )
        } finally {
            cancellationHandle?.dispose()
            try {
                connection.disconnect()
            } catch (_: IOException) {
                // Ignore cleanup disconnect failure.
            } catch (_: RuntimeException) {
                // Ignore cleanup disconnect failure.
            }
        }
    }

    private suspend fun readBoundedStream(
        inputStream: InputStream,
        maxBytes: Int
    ): StreamReadResult {
        val buffer = ByteArray(STREAM_CHUNK_SIZE)
        val output = ByteArrayOutputStream()
        var totalRead = 0

        inputStream.use { stream ->
            while (true) {
                currentCoroutineContext().ensureActive()
                val bytesRead = stream.read(buffer)
                if (bytesRead == -1) {
                    break
                }
                if (totalRead + bytesRead > maxBytes) {
                    return StreamReadResult.LimitExceeded
                }
                output.write(buffer, 0, bytesRead)
                totalRead += bytesRead
            }
        }
        return StreamReadResult.Success(String(output.toByteArray(), Charsets.UTF_8))
    }

    private sealed interface StreamReadResult {
        data class Success(val text: String) : StreamReadResult
        data object LimitExceeded : StreamReadResult
    }

    companion object {
        private const val STREAM_CHUNK_SIZE = 8192
    }
}
