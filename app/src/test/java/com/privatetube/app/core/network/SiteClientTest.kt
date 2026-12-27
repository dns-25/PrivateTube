package com.privatetube.app.core.network

import com.privatetube.app.data.AppLanguage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import java.util.concurrent.TimeUnit
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.SocketPolicy
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class SiteClientTest {
    private lateinit var server: MockWebServer
    private lateinit var client: SiteClient

    @Before fun setUp() {
        server = MockWebServer().also { it.start() }
        client = SiteClient(maxAttempts = 3, retryDelayMs = 1, hedgeAfterMs = 0, minGapMs = 0, coolDownMs = 0)
    }

    private val waitingPage = """<html><head><script type="text/javascript"><!--
        function leastFactor(n) { return n; } function go() { document.cookie="KEY=1;path=/;"; document.location.reload(true); }
        //--></script></head><body onload="go()"> Loading... </body></html>"""

    @Test fun theSitesWaitingPageIsNotMistakenForAnEmptyList_itIsRetriedAndThenReported() = runTest {
        repeat(3) { server.enqueue(MockResponse().setBody(waitingPage)) }
        assertTrue(errorOf() is SiteException.RateLimited)
        assertEquals(3, server.requestCount)
    }

    @Test fun afterTheWaitingPageTheSameRequestWorksOnceTheSiteHasCalmedDown() = runTest {
        server.enqueue(MockResponse().setBody(waitingPage))
        server.enqueue(MockResponse().setBody("<html>the real page</html>"))
        assertEquals("<html>the real page</html>", client.fetch(url(), Layout.TV))
    }

    @Test fun requestsAreSpacedOut_andACoolDownHoldsThemBack() = runBlocking {
        val paced = SiteClient(maxAttempts = 1, retryDelayMs = 1, hedgeAfterMs = 0, minGapMs = 250, coolDownMs = 600)
        repeat(3) { server.enqueue(MockResponse().setBody("<html>page</html>")) }
        val started = System.nanoTime()
        repeat(3) { paced.fetch(url(), Layout.TV) }
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("three requests at 250 ms apart need about 500 ms, took $tookMs", tookMs >= 450)
        server.enqueue(MockResponse().setBody(waitingPage))
        server.enqueue(MockResponse().setBody("<html>page</html>"))
        try { paced.fetch(url(), Layout.TV); fail() } catch (_: SiteException.RateLimited) { /* expected */ }
        val before = System.nanoTime()
        paced.fetch(url(), Layout.TV)
        val waitedMs = (System.nanoTime() - before) / 1_000_000
        assertTrue("the request after the waiting page must wait out the cool-down, waited $waitedMs", waitedMs >= 300)
    }

    @Test fun aQuietRequestStopsReadingOnceItHasWhatItCameFor() = runBlocking {
        val field = com.privatetube.app.core.parsing.ParsingRules.PICTURE_FIELD
        val page = "a".repeat(30_000) + "\"image_url\":\"https:\\/\\/x\\/p.jpg\"," + "b".repeat(300_000)
        server.enqueue(MockResponse().setBody(page))
        val got = client.fetchQuietly(url(), Layout.DESKTOP, field)
        assertTrue(field.containsMatchIn(got))
        assertTrue("the rest of the page is not read: ${got.length}", got.length < 60_000)
        server.enqueue(MockResponse().setBody("<html>no picture here</html>"))
        assertEquals("<html>no picture here</html>", client.fetchQuietly(url(), Layout.DESKTOP, field))
    }

    /** Real time, not the test clock: the point is that the second request is started while the first one hangs. */
    @Test fun requestWithNoAnswer_getsASecondOneNextToIt_andTheFirstAnswerWins() = runBlocking {
        val hedging = SiteClient(maxAttempts = 3, retryDelayMs = 1, hedgeAfterMs = 300, minGapMs = 0)
        server.enqueue(MockResponse().setHeadersDelay(2, TimeUnit.SECONDS).setBody("late"))
        server.enqueue(MockResponse().setBody("quick"))
        val started = System.nanoTime()
        assertEquals("quick", hedging.fetch(url(), Layout.TV))
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("took ${tookMs} ms", tookMs < 1_500)
        assertEquals(2, server.requestCount)
    }

    @Test fun aVideoPageIsRequestedThreeTimesAtOnce_andTheFirstAnswerWins() = runBlocking {
        val hedging = SiteClient(maxAttempts = 1, retryDelayMs = 1, hedgeAfterMs = 10_000, minGapMs = 0)
        val calls = java.util.concurrent.atomic.AtomicInteger(0)
        server.dispatcher = object : okhttp3.mockwebserver.Dispatcher() {
            override fun dispatch(request: okhttp3.mockwebserver.RecordedRequest): MockResponse =
                if (calls.getAndIncrement() < 2) MockResponse().setHeadersDelay(2, TimeUnit.SECONDS).setBody("late")
                else MockResponse().setBody("quick")
        }
        val started = System.nanoTime()
        assertEquals("quick", hedging.fetch(server.url("/view_video.php?viewkey=abc").toString(), Layout.DESKTOP))
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertTrue("took $tookMs ms", tookMs < 1_500)
    }

    @Test fun slowButAnsweringServer_isNotDoubled() = runBlocking {
        val hedging = SiteClient(maxAttempts = 3, retryDelayMs = 1, hedgeAfterMs = 200, minGapMs = 0)
        server.enqueue(MockResponse().setBody("slow body").setBodyDelay(900, TimeUnit.MILLISECONDS))
        assertEquals("slow body", hedging.fetch(url(), Layout.TV))
        assertEquals("a server that has begun to answer gets no second request", 1, server.requestCount)
    }

    @After fun tearDown() = server.shutdown()

    private fun url() = server.url("/page").toString()

    private suspend fun errorOf(): SiteException = try {
        client.fetch(url(), Layout.TV); fail("expected an exception"); error("unreachable")
    } catch (e: SiteException) { e }

    @Test fun ok_returnsBodyAndSendsLayoutUserAgent() = runTest {
        server.enqueue(MockResponse().setBody("<html>ok</html>"))
        assertEquals("<html>ok</html>", client.fetch(url(), Layout.TV))
        assertEquals(SiteConfig.UA_TV, server.takeRequest().getHeader("User-Agent"))
        server.enqueue(MockResponse().setBody("x"))
        client.fetch(url(), Layout.DESKTOP)
        assertEquals(SiteConfig.UA_DESKTOP, server.takeRequest().getHeader("User-Agent"))
    }

    @Test fun http403_404_429_failFastWithoutRetry() = runTest {
        for (code in listOf(403, 404, 429)) {
            server.enqueue(MockResponse().setResponseCode(code))
            val e = errorOf()
            assertTrue("code $code", e is SiteException.Http && e.code == code)
        }
        assertEquals("4xx answers must not be retried", 3, server.requestCount)
    }

    @Test fun http500_isRetriedThenSucceeds() = runTest {
        server.enqueue(MockResponse().setResponseCode(500))
        server.enqueue(MockResponse().setResponseCode(503))
        server.enqueue(MockResponse().setBody("recovered"))
        assertEquals("recovered", client.fetch(url(), Layout.TV))
        assertEquals(3, server.requestCount)
    }

    @Test fun http500_everyTime_givesUpAfterLimitedAttempts() = runTest {
        repeat(5) { server.enqueue(MockResponse().setResponseCode(500)) }
        val e = errorOf()
        assertTrue(e is SiteException.Http && e.code == 500)
        assertEquals(3, server.requestCount)
    }

    @Test fun emptyBody_isReportedAsEmptyResponse() = runTest {
        repeat(3) { server.enqueue(MockResponse().setBody("   ")) }
        assertTrue(errorOf() is SiteException.EmptyResponse)
    }

    @Test fun droppedConnection_isReportedAsNoConnection() = runTest {
        repeat(3) { server.enqueue(MockResponse().setSocketPolicy(SocketPolicy.DISCONNECT_AT_START)) }
        assertTrue(errorOf() is SiteException.NoConnection)
    }

    @Test fun exceptionsCarryTechnicalMessages_viewerTextComesFromTheUiLayer() {
        assertTrue(SiteException.Http(429).message!!.contains("429"))
        assertTrue(SiteException.Http(403).message!!.contains("403"))
        assertTrue(SiteException.NoConnection().message!!.isNotBlank())
    }

    @Test fun acceptLanguageAndHostFollowTheSiteLanguage() {
        try {
            SiteConfig.language = "ru"
            assertEquals("https://rt.pornhub.com", SiteConfig.BASE_URL)
            assertTrue(SiteConfig.ACCEPT_LANGUAGE.startsWith("ru-RU"))
            assertEquals("https://rt.pornhub.com/video?o=mv", SiteConfig.absolute("/video?o=mv"))
        } finally {
            SiteConfig.language = "en"
        }
        assertEquals("https://www.pornhub.com", SiteConfig.BASE_URL)
        assertEquals("en-US,en;q=0.9", SiteConfig.ACCEPT_LANGUAGE)
    }

    @Test fun everyAppLanguageHasItsSiteEdition() {
        val hosts = mapOf(
            "en" to "www", "ru" to "rt", "uk" to "rt", "es" to "es", "pt" to "pt", "fr" to "fr", "de" to "de",
            "it" to "it", "pl" to "pl", "nl" to "nl", "cs" to "cz", "ja" to "jp", "zh" to "cn",
        )
        assertEquals(AppLanguage.entries.mapNotNull { it.code }.toSet(), hosts.keys)
        try {
            for ((code, host) in hosts) {
                SiteConfig.language = code
                assertEquals(code, "https://$host.pornhub.com", SiteConfig.BASE_URL)
            }
        } finally {
            SiteConfig.language = "en"
        }
    }
}
