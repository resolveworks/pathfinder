package works.resolve.pathfinder.ai.transport

import java.io.IOException
import java.net.SocketTimeoutException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.onCompletion
import kotlinx.coroutines.flow.receiveAsFlow
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** The provider deadline ends at headers; body reads use the client's inter-read idle timeout. */
class OkHttpTransport(private val client: OkHttpClient = OkHttpClient()) : HttpStreamingTransport {

    override suspend fun post(request: TransportRequest): TransportResponse {
        val builder = Request.Builder()
            .url(request.url)
            .post(request.body.toRequestBody("application/json".toMediaType()))
        request.bearerToken?.let { builder.header("Authorization", "Bearer $it") }
        for ((name, value) in request.headers) builder.header(name, value)

        val call = client.newCall(builder.build())
        val events = Channel<SseEvent>(Channel.UNLIMITED)
        val headersReceived = CompletableDeferred<Unit>()
        val result = CompletableDeferred<TransportResponse>()
        val cleanup = currentCoroutineContext()[Job]?.invokeOnCompletion { call.cancel() }
        call.enqueue(
            object : Callback {
                override fun onResponse(call: Call, response: Response) {
                    headersReceived.complete(Unit)
                    try {
                        response.use {
                            val headers = response.headers.toMultimap()
                            if (!response.isSuccessful) {
                                val body = try {
                                    response.body.string().trim()
                                } catch (_: IOException) {
                                    ""
                                }
                                result.completeExceptionally(
                                    ProviderHttpException(
                                        response.code,
                                        headers,
                                        body,
                                        response.message
                                    )
                                )
                                events.close()
                                return
                            }
                            result.complete(
                                TransportResponse(
                                    response.code,
                                    headers,
                                    events.receiveAsFlow().onCompletion { call.cancel() }
                                )
                            )
                            readEvents(response, events)
                        }
                        events.close()
                    } catch (e: IOException) {
                        events.close(NetworkException(e, "terminated"))
                    } finally {
                        cleanup?.dispose()
                    }
                }

                override fun onFailure(call: Call, e: IOException) {
                    headersReceived.completeExceptionally(NetworkException(e, "fetch failed"))
                    events.close()
                    cleanup?.dispose()
                }
            }
        )

        try {
            val timeout = request.timeoutMs
            if (timeout != null) {
                val received = withTimeoutOrNull(timeout) { headersReceived.await() }
                if (received == null) {
                    throw NetworkException(SocketTimeoutException("timeout"), "fetch failed")
                }
            } else {
                headersReceived.await()
            }
            return result.await()
        } catch (error: Throwable) {
            call.cancel()
            throw error
        }
    }

    private fun readEvents(response: Response, events: Channel<SseEvent>) {
        val decoder = SseDecoder { events.trySend(it) }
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
