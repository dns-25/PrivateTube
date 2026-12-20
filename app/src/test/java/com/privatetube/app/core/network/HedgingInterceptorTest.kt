package com.privatetube.app.core.network

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class HedgingInterceptorTest {
    private lateinit var server: MockWebServer

    @Before fun setUp() { server = MockWebServer().also { it.start() } }
    @After fun tearDown() { runCatching { server.shutdown() } }

    private fun client(delays: List<Long>): OkHttpClient {
        val hedging = HedgingInterceptor(delays)
        return OkHttpClient.Builder().addInterceptor(hedging).build().also(hedging::attach)
    }

    @Test fun aRequestThatGetsNoAnswerIsAskedAgain_andTheFastCopyWins() {
        val calls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.getAndIncrement() == 0) MockResponse().setHeadersDelay(3, TimeUnit.SECONDS).setBody("slow")
                else MockResponse().setBody("fast")
        }
        val started = System.nanoTime()
        val body = client(listOf(300L, 600L)).newCall(Request.Builder().url(server.url("/")).build()).execute().use { it.body!!.string() }
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("fast", body)
        assertTrue("took $tookMs ms", tookMs < 2_000)
    }

    @Test fun playlistsAreAskedForAtOnce_andTheFirstAnswerWins() {
        val calls = AtomicInteger(0)
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                if (calls.getAndIncrement() == 0) MockResponse().setHeadersDelay(3, TimeUnit.SECONDS).setBody("slow")
                else MockResponse().setBody("fast")
        }
        val hedging = HedgingInterceptor(listOf(10_000L, 20_000L)) { it.encodedPath.endsWith(".m3u8") }
        val client = OkHttpClient.Builder().addInterceptor(hedging).build().also(hedging::attach)
        val started = System.nanoTime()
        val body = client.newCall(Request.Builder().url(server.url("/video/index.m3u8")).build()).execute().use { it.body!!.string() }
        val tookMs = (System.nanoTime() - started) / 1_000_000
        assertEquals("fast", body)
        assertTrue("took $tookMs ms", tookMs < 1_500)
    }

    @Test fun anAnsweringServerIsAskedOnlyOnce() {
        server.enqueue(MockResponse().setBody("one"))
        val body = client(listOf(300L, 600L)).newCall(Request.Builder().url(server.url("/")).build()).execute().use { it.body!!.string() }
        assertEquals("one", body)
        assertEquals(1, server.requestCount)
    }

    @Test fun theInternalMarkIsNeverSentToTheServer() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setBody(request.getHeader("X-Internal-Hedge") ?: "clean")
        }
        val body = client(listOf(300L)).newCall(Request.Builder().url(server.url("/")).build()).execute().use { it.body!!.string() }
        assertEquals("clean", body)
    }

    @Test fun aLowPriorityRequestIsSentOnce_withoutExtraCopies_andWithoutTheMark() {
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse =
                MockResponse().setHeadersDelay(900, TimeUnit.MILLISECONDS)
                    .setBody(request.getHeader(HedgingInterceptor.NO_HEDGE) ?: "clean")
        }
        val request = Request.Builder().url(server.url("/")).header(HedgingInterceptor.NO_HEDGE, "1").build()
        val body = client(listOf(200L, 400L)).newCall(request).execute().use { it.body!!.string() }
        assertEquals("clean", body)
        assertEquals(1, server.requestCount)
    }

    @Test fun whenEveryCopyFails_theErrorIsReported() {
        server.shutdown()
        val failed = runCatching {
            client(listOf(100L, 200L)).newCall(Request.Builder().url(server.url("/")).build()).execute().close()
        }.isFailure
        assertTrue(failed)
        assertFalse(server.requestCount > 100)
    }
}
