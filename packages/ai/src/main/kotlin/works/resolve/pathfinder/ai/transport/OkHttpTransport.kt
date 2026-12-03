package works.resolve.pathfinder.ai.transport

import java.io.IOException
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.SendChannel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.buffer
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import works.resolve.pathfinder.ai.ProviderResponse
import works.resolve.pathfinder.ai.headersToRecord

/** The provider deadline ends at headers; body reads use the client's inter-read idle timeout. */
class OkHttpTransport internal constructor(
    private val client: OkHttpClient,
    private val sseDispatcher: CoroutineDispatcher
) : HttpStreamingTransport {
    constructor(client: OkHttpClient = OkHttpClient()) : this(client, Dispatchers.IO)

    override suspend fun post(
        request: TransportRequest,
        onHeaders: (suspend (ProviderResponse) -> Unit)?
    ): TransportResponse {
        val builder = Request.Builder()
            .url(request.url)
            .post(request.body.toRequestBody("application/json".toMediaType()))
        request.bearerToken?.let { builder.header("Authorization", "Bearer $it") }
        for ((name, value) in request.headers) builder.header(name, value)

        val call = client.newCall(builder.build())
        var received: Response? = null
        try {
            val timeout = request.timeoutMs
            val response = if (timeout != null) {
                // Keep ownership even if the deadline wins just as the headers arrive.
                withTimeoutOrNull(timeout) { call.awaitHeaders().also { received = it } }
                    ?: throw ResponseHeadersTimeoutException(timeout)
            } else {
                call.awaitHeaders().also { received = it }
            }
            val headers = response.headers.toMultimap()
            onHeaders?.invoke(ProviderResponse(response.code, headersToRecord(headers)))
            currentCoroutineContext().ensureActive()
            if (!response.isSuccessful) {
                throw call.readHttpError(response, headers)
            }

            // SDK-style callers may fail before collecting (e.g. in their response hook).
            val uncollected = currentCoroutineContext()[Job]?.invokeOnCompletion {
                call.cancel()
                response.close()
            }
            val events = channelFlow<SseEvent> {
                val reader = launch(sseDispatcher) {
                    try {
                        response.use { readEvents(it, channel) }
                        channel.close()
                    } catch (e: IOException) {
                        channel.close(NetworkException(e, "terminated"))
                    }
                }
                reader.invokeOnCompletion { cause -> if (cause != null) response.close() }
                uncollected?.dispose()
                try {
                    reader.join()
                } finally {
                    // Cancellation must also unblock an in-flight socket read.
                    if (!isActive) call.cancel()
                }
            }.buffer(Channel.RENDEZVOUS)
            return TransportResponse(response.code, headers, events)
        } catch (error: Throwable) {
            call.cancel()
            received?.close()
            throw error
        }
    }

    private suspend fun Call.awaitHeaders(): Response =
        suspendCancellableCoroutine { continuation ->
            continuation.invokeOnCancellation { cancel() }
            enqueue(
                object : Callback {
                    override fun onResponse(call: Call, response: Response) {
                        continuation.resume(response) { _, undelivered, _ -> undelivered.close() }
                    }

                    override fun onFailure(call: Call, e: IOException) {
                        continuation.resumeWithException(NetworkException(e, "fetch failed"))
                    }
                }
            )
        }

    private suspend fun Call.readHttpError(
        response: Response,
        headers: Map<String, List<String>>
    ): ProviderHttpException = supervisorScope {
        val reader = async(Dispatchers.IO) { response.body.string().trim() }
        try {
            ProviderHttpException(response.code, headers, reader.await(), response.message)
        } catch (error: IOException) {
            currentCoroutineContext().ensureActive()
            ProviderHttpException(
                response.code,
                headers,
                NetworkException(error, "terminated"),
                response.message
            )
        } finally {
            if (!reader.isCompleted) cancel()
        }
    }

    private suspend fun readEvents(response: Response, events: SendChannel<SseEvent>) {
        val decoder = SseDecoder { events.send(it) }
        val reader = response.body.byteStream().reader(Charsets.UTF_8)
        val chars = CharArray(8192)
        while (true) {
            val count = reader.read(chars)
            if (count < 0) break
            decoder.push(chars, count)
        }
        decoder.end()
    }
}
