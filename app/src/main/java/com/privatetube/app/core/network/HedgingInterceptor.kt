package com.privatetube.app.core.network

import okhttp3.Call
import okhttp3.ConnectionPool
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Races identical GET requests against a connection that hangs. A request that has received no response headers after
 * the first delay gets a second copy on a brand-new connection, and after the second delay a third one; whichever
 * answers first is used, every other one is cancelled. A hung connection (a VPN swallowing packets, a dead keep-alive
 * connection) otherwise costs a whole timeout, which for a picture or the start of a video was 10-25 seconds, while
 * a fresh connection usually answers in a second.
 *
 * Only the wait for the headers is raced; once a response has started, its body is read as it is (a second copy of a
 * large file would only halve the speed of the first). Requests with a method other than GET pass through untouched.
 * Call [attach] with the finished client, which the copies are sent through.
 */
class HedgingInterceptor(
    private val delaysMs: List<Long> = listOf(2_500L, 5_000L),
    /** Requests for which all copies are sent at once instead of after the delays. */
    private val immediate: (okhttp3.HttpUrl) -> Boolean = { false },
) : Interceptor {
    @Volatile private var client: OkHttpClient? = null
    private val freshConnectionClient: OkHttpClient? by lazy {
        // No connection pool: a copy never reuses the (possibly dead) connection the first request is waiting on.
        client?.newBuilder()?.connectionPool(ConnectionPool(0, 1, TimeUnit.SECONDS))?.build()
    }

    /** The client that owns this interceptor; the extra copies go through it (marked, so they are not raced again). */
    fun attach(owner: OkHttpClient) { client = owner }

    override fun intercept(chain: Interceptor.Chain): Response {
        val request = chain.request()
        if (request.header(MARK) != null) {
            return chain.proceed(request.newBuilder().removeHeader(MARK).build())
        }
        if (request.header(NO_HEDGE) != null) {
            // Low priority (a picture far below the screen): one plain request, no extra copies.
            return chain.proceed(request.newBuilder().removeHeader(NO_HEDGE).build())
        }
        val owner = client
        if (request.method != "GET" || owner == null || delaysMs.isEmpty()) return chain.proceed(request)

        val plan = if (immediate(request.url)) delaysMs.map { 0L } else delaysMs

        class Outcome(val call: Call, val response: Response?, val error: Throwable?)

        val outcomes = LinkedBlockingQueue<Outcome>()
        val calls = CopyOnWriteArrayList<Call>()
        val started = AtomicInteger(0)
        fun launch(index: Int) {
            started.incrementAndGet()
            val marked = request.newBuilder().header(MARK, "1").build()
            val call = (if (index == 0) owner else freshConnectionClient ?: owner).newCall(marked)
            calls.add(call)
            POOL.execute {
                val outcome = try {
                    Outcome(call, call.execute(), null)
                } catch (t: Throwable) {
                    Outcome(call, null, t)
                }
                outcomes.put(outcome)
            }
        }

        val begin = System.nanoTime()
        var next = 0
        var finished = 0
        var lastError: Throwable? = null
        var winner: Call? = null
        launch(0)
        try {
            while (true) {
                if (chain.call().isCanceled()) throw IOException("Canceled")
                val elapsedMs = (System.nanoTime() - begin) / 1_000_000
                if (next < plan.size && elapsedMs >= plan[next]) { launch(next + 1); next++ }
                val outcome = outcomes.poll(50, TimeUnit.MILLISECONDS) ?: continue
                if (outcome.response != null) {
                    winner = outcome.call
                    return outcome.response
                }
                lastError = outcome.error
                finished++
                if (finished >= started.get()) {
                    // Everything that was started has failed. A copy still waiting for its turn starts right away.
                    if (next < plan.size) { launch(next + 1); next++ } else throw asIo(lastError)
                }
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw InterruptedIOException("Interrupted")
        } finally {
            calls.filter { it !== winner }.forEach { it.cancel() }
            // A copy that answered at the very same moment: close it, nobody reads it.
            while (true) {
                val late = outcomes.poll() ?: break
                late.response?.close()
            }
        }
    }

    private fun asIo(t: Throwable?): IOException = t as? IOException ?: IOException(t)

    companion object {
        /** A request carrying this header is sent once, without extra copies; the header is removed before sending. */
        const val NO_HEDGE = "X-No-Hedge"
        private const val MARK = "X-Internal-Hedge"
        private val POOL = Executors.newCachedThreadPool { r -> Thread(r, "hedge").apply { isDaemon = true } }
    }
}
