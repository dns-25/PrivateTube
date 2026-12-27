package com.privatetube.app.core.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * What went wrong. The messages are technical (English, for logs); the text a viewer sees is chosen by the UI layer
 * from the exception type (see `userMessage()`), so it follows the app language.
 */
sealed class SiteException(message: String, cause: Throwable? = null) : Exception(message, cause) {
    /** [dropped]: the server was reached but closed the connection without an answer (not "no network at all"). */
    class NoConnection(cause: Throwable? = null, val dropped: Boolean = false) : SiteException("No internet connection", cause)
    class Timeout(cause: Throwable? = null) : SiteException("Server did not respond", cause)
    class Http(val code: Int) : SiteException("HTTP $code")
    class EmptyResponse : SiteException("Empty response")
    /**
     * The site answered a burst of requests with a short script page instead of the content (HTTP 200, about 1.5 KB,
     * a "Loading..." page that computes a cookie and reloads). The app does not run it: it waits and asks again slower.
     */
    class RateLimited : SiteException("Too many requests: the site sent its waiting page")
    /** The page loaded but did not contain what the parser expects: the site's markup probably changed. */
    class ParseFailed(what: String) : SiteException("Could not parse: $what")
    /** A category was asked for and the site sent the viewer somewhere else (some regions get the home page). */
    class Redirected : SiteException("The site redirected a category to another page")
}

/** False when a category was asked for and another page came back: its videos must not be shown as that category. */
internal fun sameCategory(asked: okhttp3.HttpUrl, got: okhttp3.HttpUrl): Boolean {
    val id = asked.queryParameter("c")
    return when {
        asked.encodedPath == "/video" && id != null -> got.encodedPath == "/video" && got.queryParameter("c") == id
        asked.encodedPath.startsWith("/categories/") -> got.encodedPath == asked.encodedPath
        else -> true
    }
}

/** The site's waiting page: tiny, with the script that computes a cookie. Real pages are tens of kilobytes. */
internal fun isWaitingPage(body: String): Boolean =
    body.length < 6_000 && body.contains("leastFactor") && body.contains("document.cookie")

private val BODY_TAG = Regex("""<body\b[^>]*>""")
private val SFW_CLASS = Regex("""class\s*=\s*"(?:[^"]*\s)?sfw-page(?:\s[^"]*)?"""")

/**
 * Whether the site sent its safe-for-work edition: in some regions every list is replaced by a home page of ordinary
 * videos, marked `<body class="sfw-page ...">`. Null when [page] is not an HTML page with a body.
 */
internal fun isSafeForWorkPage(page: String): Boolean? =
    BODY_TAG.find(page)?.let { SFW_CLASS.containsMatchIn(it.value) }

/** What the latest page said about the region. [recoveries] grows each time the usual site comes back. */
data class Region(val safeForWork: Boolean = false, val recoveries: Int = 0)

/** Fetches raw page text. An interface so repositories can be tested without a network. */
fun interface PageFetcher {
    suspend fun fetch(url: String, layout: Layout): String
}

/**
 * OkHttp-based fetcher. It has no disk cache on purpose: the player downloads the video through the same client, and
 * neither pages nor video may stay on the device. Stateless (no cookie jar): the TV and desktop layouts are chosen by
 * user-agent only, and a shared cookie would make the site mix them up.
 * Retries only transient failures (I/O errors, 5xx) a limited number of times with a growing pause;
 * 4xx answers (403, 404, 429) are reported straight away so the app does not hammer the site.
 */
class SiteClient(
    private val maxAttempts: Int = 3,
    private val retryDelayMs: Long = 600,
    clientOverride: OkHttpClient? = null,
    private val hedgeAfterMs: Long = 2_000,
    /** The least time between two requests to the site; the list pages of a fast scroll used to come in a burst. */
    private val minGapMs: Long = 700,
    /** How long every request waits after the site has answered with its waiting page. */
    private val coolDownMs: Long = 6_000,
) : PageFetcher {

    private val _region = MutableStateFlow(Region())
    val region: StateFlow<Region> = _region.asStateFlow()

    /** Called when the usual site is back, before the page that showed it is handed on. */
    @Volatile
    var onRegionRecovered: () -> Unit = {}

    private fun noteRegion(page: String) {
        val safe = isSafeForWorkPage(page) ?: return
        val recovered = synchronized(_region) {
            val before = _region.value
            val back = before.safeForWork && !safe
            _region.value = Region(safe, before.recoveries + if (back) 1 else 0)
            back
        }
        if (recovered) onRegionRecovered()
    }

    private val paceLock = Any()
    private var nextSlotNs = 0L

    /** Waits for this request's turn: requests start at least [minGapMs] apart, and none during a cool-down. */
    private suspend fun pace() {
        val waitNs = synchronized(paceLock) {
            val now = System.nanoTime()
            val slot = maxOf(now, nextSlotNs)
            nextSlotNs = slot + minGapMs * 1_000_000
            slot - now
        }
        if (waitNs > 0) delay(waitNs / 1_000_000)
    }

    private fun coolDown() {
        synchronized(paceLock) { nextSlotNs = maxOf(nextSlotNs, System.nanoTime() + coolDownMs * 1_000_000) }
    }

    val http: OkHttpClient = clientOverride ?: OkHttpClient.Builder()
        // One request per connection (no HTTP/2 multiplexing): a stalled connection then holds up only its own request,
        // and a second copy of a slow request really gets a connection of its own.
        .protocols(listOf(okhttp3.Protocol.HTTP_1_1))
        .connectTimeout(8, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /**
     * The client of the video player. Pages must finish within [callTimeout]; a video segment or a long file may take
     * longer on a slow link, and cutting it off after 30 seconds would stop the picture.
     */
    val playerHttp: OkHttpClient by lazy {
        // A playlist or a segment that gets no answer is asked for again on a fresh connection (see HedgingInterceptor).
        // Playlists (small, and the picture cannot start without them) are asked for three times at once; anything
        // else waits a few seconds before a copy is sent.
        val hedging = HedgingInterceptor(listOf(2_500L, 5_000L)) { it.encodedPath.endsWith(".m3u8") }
        http.newBuilder().callTimeout(0, TimeUnit.SECONDS).addInterceptor(hedging).build().also(hedging::attach)
    }

    /**
     * A request that has not been answered after [hedgeAfterMs] gets a second, identical one next to it; whichever
     * delivers first wins and the other is cancelled. A connection that hangs (a VPN dropping the first packets)
     * otherwise costs the whole connect timeout, and a video or a page then took 10-15 seconds instead of one or two.
     * Only slow requests are doubled; a 4xx answer is final at once.
     */
    override suspend fun fetch(url: String, layout: Layout): String = coroutineScope {
        val result = CompletableDeferred<String>()
        val failed = AtomicInteger(0)
        val started = AtomicInteger(0)
        val track = Tracking()
        // hedgeAfterMs <= 0: no extra requests (the tests of the plain behaviour use that). Otherwise up to three run
        // side by side: the first at once, the others after one and two hedge intervals if nothing has answered yet.
        val attempts = if (hedgeAfterMs > 0) 3 else 1
        // A video's own page is what the viewer is waiting for with nothing else on the screen: all three requests
        // go out at once and the first answer is used.
        val step = if (url.contains("viewkey=")) 0L else hedgeAfterMs
        val jobs = (0 until attempts).map { index ->
            launch {
                if (index > 0) {
                    delay(step * index)
                    // A server that has started to answer is only slow: a second copy of a large page would take
                    // half of the bandwidth from the first. Hedging is for requests that get no answer at all.
                    if (track.responding.get()) return@launch
                }
                started.incrementAndGet()
                try {
                    result.complete(fetchWithRetries(url, layout, track))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // A chain has already tried everything (with its own retries): when every chain that was started
                    // has failed there is nothing left to wait for.
                    val final = (e is SiteException.Http && e.code < 500) || failed.incrementAndGet() >= started.get()
                    if (final) result.completeExceptionally(e)
                }
            }
        }
        try {
            result.await()
        } finally {
            jobs.forEach { it.cancel() }
            // The blocking calls do not notice the cancelled coroutines; the loser is stopped here.
            track.calls.forEach { it.cancel() }
        }
    }

    /**
     * One request at a time, in line with the list pages: for background work nobody is waiting for (a new picture
     * address for a stored video), which must not take speed from what is on the screen.
     */
    suspend fun fetchQuietly(url: String, layout: Layout, stopAt: Regex? = null): String =
        fetchWithRetries(url, layout, Tracking(), quiet = true, stopAt = stopAt)

    /** What the parallel attempts of one [fetch] share. */
    private class Tracking {
        val responding = AtomicBoolean(false)
        val calls = java.util.concurrent.ConcurrentLinkedQueue<okhttp3.Call>()
    }

    private suspend fun fetchWithRetries(
        url: String,
        layout: Layout,
        track: Tracking,
        quiet: Boolean = false,
        stopAt: Regex? = null,
    ): String = withContext(Dispatchers.IO) {
        var lastError: SiteException? = null
        repeat(maxAttempts) { attempt ->
            try {
                // Opening a video must not queue behind list pages that are waiting for their turn.
                if (quiet || !url.contains("viewkey=")) pace()
                return@withContext executeOnce(url, layout, track, stopAt)
            } catch (e: CancellationException) {
                throw e
            } catch (e: SiteException) {
                if (e is SiteException.Http && e.code < 500) throw e
                lastError = e
            }
            if (attempt < maxAttempts - 1) delay(retryDelayMs * (attempt + 1))
        }
        throw lastError ?: SiteException.Timeout()
    }

    /** The text of [body] up to the first [stopAt]; all of it when there is no such place. */
    private fun readUntil(body: okhttp3.ResponseBody, stopAt: Regex): String {
        val text = StringBuilder()
        val chunk = CharArray(16_384)
        val reader = body.charStream()
        while (true) {
            val read = reader.read(chunk)
            if (read < 0) break
            // The match may straddle two chunks, so a little of the previous text is searched again.
            val from = (text.length - 4_096).coerceAtLeast(0)
            text.append(chunk, 0, read)
            if (stopAt.containsMatchIn(text.substring(from))) break
        }
        return text.toString()
    }

    private fun executeOnce(url: String, layout: Layout, track: Tracking, stopAt: Regex? = null): String {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", layout.userAgent)
            .header("Accept", "text/html,application/xhtml+xml,application/xml;q=0.9,*/*;q=0.8")
            .header("Accept-Language", SiteConfig.ACCEPT_LANGUAGE)
            .build()
        try {
            val call = http.newCall(request)
            track.calls.add(call)
            call.execute().use { response ->
                track.responding.set(true)
                if (!response.isSuccessful) throw SiteException.Http(response.code)
                val body = response.body?.let { if (stopAt == null) it.string() else readUntil(it, stopAt) }.orEmpty()
                if (body.isBlank()) throw SiteException.EmptyResponse()
                if (isWaitingPage(body)) {
                    coolDown()
                    throw SiteException.RateLimited()
                }
                noteRegion(body)
                // After the region is noted: a redirected category is how a safe-for-work region shows itself too.
                if (!sameCategory(request.url, response.request.url)) throw SiteException.Redirected()
                return body
            }
        } catch (e: SiteException) {
            throw e
        } catch (e: UnknownHostException) {
            throw SiteException.NoConnection(e)
        } catch (e: SocketTimeoutException) {
            throw SiteException.Timeout(e)
        } catch (e: java.net.ConnectException) {
            throw SiteException.NoConnection(e)
        } catch (e: java.net.NoRouteToHostException) {
            throw SiteException.NoConnection(e)
        } catch (e: IOException) {
            // Reset, closed early, TLS cut off: the site was reached and ended the conversation.
            throw SiteException.NoConnection(e, dropped = true)
        }
    }
}
