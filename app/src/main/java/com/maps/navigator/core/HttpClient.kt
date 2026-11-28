package com.maps.navigator.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.UnknownHostException
import java.nio.charset.StandardCharsets
import java.util.zip.GZIPInputStream
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HttpResponse(
    val statusCode: Int,
    val body: String
)

/**
 * Minimal HTTP transport interface backed by [HttpURLConnection] in production
 * and easily faked in JVM unit tests without third-party networking libraries.
 */
interface HttpTransport {
    suspend fun get(
        url: String,
        headers: Map<String, String> = emptyMap(),
        connectTimeoutMs: Int = 8_000,
        readTimeoutMs: Int = 12_000
    ): AppResult<HttpResponse>
}

class UrlConnectionHttpTransport(
    private val dispatchers: DispatcherProvider,
    private val defaultUserAgent: String
) : HttpTransport {

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): AppResult<HttpResponse> = withContext(dispatchers.io) {
        try {
            executeCancellableGet(url, headers, connectTimeoutMs, readTimeoutMs)
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: SocketTimeoutException) {
            AppResult.Error(
                kind = ErrorKind.TIMEOUT,
                userMessage = "Tempo di attesa scaduto. Verifica la connessione di rete."
            )
        } catch (_: UnknownHostException) {
            AppResult.Error(
                kind = ErrorKind.NO_NETWORK,
                userMessage = "Nessuna connessione di rete disponibile."
            )
        } catch (ioe: IOException) {
            AppResult.Error(
                kind = ErrorKind.NO_NETWORK,
                userMessage = "Errore di connessione al servizio remoto.",
                cause = ioe
            )
        } catch (t: Throwable) {
            AppResult.Error(
                kind = ErrorKind.UNKNOWN,
                userMessage = "Si è verificato un errore imprevisto di rete.",
                cause = t
            )
        }
    }

    private suspend fun executeCancellableGet(
        urlString: String,
        headers: Map<String, String>,
        connectTimeoutMs: Int,
        readTimeoutMs: Int
    ): AppResult<HttpResponse> = suspendCancellableCoroutine { cont ->
        val connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = connectTimeoutMs
            readTimeout = readTimeoutMs
            instanceFollowRedirects = true
            useCaches = false
            setRequestProperty("User-Agent", defaultUserAgent)
            setRequestProperty("Accept", "application/json")
            setRequestProperty("Accept-Encoding", "gzip")
            for ((k, v) in headers) {
                setRequestProperty(k, v)
            }
        }

        cont.invokeOnCancellation {
            try {
                connection.disconnect()
            } catch (_: Throwable) {
            }
        }

        try {
            val code = connection.responseCode
            val rawStream: InputStream? = if (code in 200..299) {
                connection.inputStream
            } else {
                connection.errorStream
            }
            val body = if (rawStream != null) {
                val decodedStream = if ("gzip".equals(connection.contentEncoding, ignoreCase = true)) {
                    GZIPInputStream(rawStream)
                } else {
                    rawStream
                }
                decodedStream.use { stream ->
                    BufferedReader(InputStreamReader(stream, StandardCharsets.UTF_8)).use { reader ->
                        reader.readText()
                    }
                }
            } else {
                ""
            }
            if (cont.isActive) {
                cont.resume(AppResult.Success(HttpResponse(statusCode = code, body = body)))
            }
        } catch (t: Throwable) {
            if (cont.isActive) {
                cont.resumeWithException(t)
            }
        } finally {
            connection.disconnect()
        }
    }
}
