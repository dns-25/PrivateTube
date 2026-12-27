package com.privatetube.app.data

import com.privatetube.app.core.network.Layout
import com.privatetube.app.core.network.PageFetcher
import com.privatetube.app.core.network.SiteConfig
import com.privatetube.app.core.network.SiteException
import com.privatetube.app.core.parsing.CategoryParser
import com.privatetube.app.core.parsing.ChannelParser
import com.privatetube.app.core.parsing.ParsingRules
import com.privatetube.app.core.parsing.StarParser
import com.privatetube.app.core.parsing.VideoListParser
import com.privatetube.app.core.parsing.VideoPageParser
import com.privatetube.app.domain.CategoryItem
import com.privatetube.app.domain.ChannelItem
import com.privatetube.app.domain.Page
import com.privatetube.app.domain.StarItem
import com.privatetube.app.domain.VideoDetails
import com.privatetube.app.domain.VideoItem
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import kotlin.random.Random

/**
 * The single entry point the UI layer uses to get content. Knows which URL, layout and parser belongs to
 * each kind of data; the UI never sees HTML.
 *
 * - results are cached in memory for [ttlMs], so going back and forth does not re-download pages;
 * - identical simultaneous requests are collapsed into one;
 * - at most [maxParallel] downloads run at once, to stay polite to the site and cheap on weak devices.
 */
class ContentRepository(
    private val fetcher: PageFetcher,
    private val ttlMs: Long = 5 * 60_000L,
    maxParallel: Int = 3,
    private val now: () -> Long = System::currentTimeMillis,
    /** For background work nobody waits for: one request at a time (see SiteClient.fetchQuietly). */
    private val quietFetcher: PageFetcher = fetcher,
) {
    private class Entry(val at: Long, val value: Any)

    private val cache = ConcurrentHashMap<String, Entry>()
    private val locks = ConcurrentHashMap<String, Mutex>()
    private val gate = Semaphore(maxParallel)

    @Suppress("UNCHECKED_CAST")
    private suspend fun <T : Any> cached(key: String, force: Boolean, gated: Boolean = true, load: suspend () -> T): T {
        if (!force) (cache[key]?.takeIf { now() - it.at < ttlMs })?.let { return it.value as T }
        val lock = locks.getOrPut(key) { Mutex() }
        return lock.withLock {
            // A concurrent caller may have filled the cache while we were waiting for the lock.
            if (!force) (cache[key]?.takeIf { now() - it.at < ttlMs })?.let { return it.value as T }
            val value = if (gated) gate.withPermit { load() } else load()
            cache[key] = Entry(now(), value)
            value
        }
    }

    private suspend fun download(url: String, layout: Layout): String = fetcher.fetch(url, layout)

    /** Videos of any list path: `/video?o=mv`, `/video?c=37`, `/channels/x/videos`, `/pornstar/x/videos`, search... */
    suspend fun videos(path: String, page: Int = 1, force: Boolean = false): Page<VideoItem> {
        val url = SiteConfig.absolute(SiteConfig.withPage(SiteConfig.withDefaultSort(path), page))
        val desktop = ParsingRules.DESKTOP_LIST_PATHS.any { path.startsWith(it) }
        val category = SiteConfig.isCategory(path)
        return try {
            cached("v:$url", force) {
                val html = download(url, if (desktop) Layout.DESKTOP else Layout.TV)
                val scopes = when {
                    category -> ParsingRules.CATEGORY_LIST_SCOPES
                    desktop -> ParsingRules.DESKTOP_LIST_SCOPES
                    else -> ParsingRules.TV_LIST_SCOPES
                }
                val items = withContext(Dispatchers.Default) { VideoListParser.parse(html, scopes, wholePage = !category) }
                // A category is never empty: a first page without its list is a page the app does not understand.
                if (category && page == 1 && items.isEmpty()) throw SiteException.ParseFailed("no category list")
                Page(items, page, hasMore = items.isNotEmpty())
            }
        } catch (e: SiteException) {
            // Lists are finite, and the site ends them in different ways: HTTP 404, or closing the connection without
            // an answer. The page before this one was loaded just now, so on a later page that is the end of the
            // list, not a failure to retry for ever.
            if (page > 1 && (endsList(e) || e is SiteException.Redirected)) Page(emptyList(), page, hasMore = false) else throw e
        }
    }

    /**
     * The home feed: the site's own "Recommended" list (`/recommended`, linked from the site's TV menu).
     * The site personalises that list and may serve an empty one to a visitor with no history. The feed then starts
     * with the videos of the site's home page and goes on with the pages of its "hot" list. That list is finite
     * (55 pages when checked, then HTTP 404), so after it come the pages of "most viewed", which goes much deeper.
     */
    suspend fun recommended(page: Int = 1, force: Boolean = false): Page<VideoItem> {
        if (page <= 1) {
            val rec = videos("/recommended", 1, force)
            val fallback = rec.items.isEmpty()
            var offset = 0
            var first: Page<VideoItem>? = null
            // Refresh must show other videos. The home page of a visitor with no history is always the same, and the
            // site's own list may be too, so then the feed starts somewhere else in the "hot" list.
            val unchanged = !fallback && lastFeedStart.isNotEmpty() &&
                rec.items.take(FEED_FINGERPRINT).map { it.viewKey } == lastFeedStart
            if (force && (fallback || unchanged)) {
                val start = Random.nextInt(1, HOT_START_RANGE + 1)
                val other = videos(HOME_HOT, start, true)
                if (other.items.isNotEmpty()) {
                    first = Page(other.items, 1, hasMore = true)
                    offset = start
                }
            }
            val firstPage = first ?: if (fallback) Page(videos("/", 1, force).items, 1, hasMore = true) else rec
            lastFeedStart = firstPage.items.take(FEED_FINGERPRINT).map { it.viewKey }
            feedOffset = offset
            homeFeedFallback = fallback || offset > 0
            hotPages = null
            return firstPage
        }
        if (!homeFeedFallback) return videos("/recommended", page, force)
        // Page 2 of the feed is page 1 of the "hot" list, and so on (further down when the feed was started there).
        val hotIndex = if (feedOffset > 0) feedOffset + page - 1 else page - 1
        if (hotPages.let { it == null || hotIndex <= it }) {
            val items = try {
                videos(HOME_HOT, hotIndex, force).items
            } catch (e: SiteException) {
                // On the very first page a failure is a real one; deeper it is how the site ends the list (an HTTP
                // 404 earlier, a connection that the server simply closes now: page 57 of "hot" does that).
                if (hotIndex == 1 || !endsList(e)) throw e
                emptyList()
            }
            if (items.isNotEmpty()) return Page(items, page, hasMore = true)
            // The end is remembered only once the next list answers: with no connection at all nothing is decided.
            val first = videos(HOME_POPULAR, 1, force)
            hotPages = hotIndex - 1
            return Page(first.items, page, first.hasMore)
        }
        val popularPage = hotIndex - (hotPages ?: 0)
        val popular = try {
            videos(HOME_POPULAR, popularPage, force)
        } catch (e: SiteException) {
            // "Most viewed" is finite too: far down the site closes the connection or answers 404.
            if (popularPage <= 1 || !endsList(e)) throw e
            Page(emptyList<VideoItem>(), popularPage, hasMore = false)
        }
        return Page(popular.items, page, popular.hasMore)
    }

    /** How many pages each sort order of a category turned out to have, in the order they were walked. */
    private val categoryEnds = ConcurrentHashMap<String, List<Int>>()

    /**
     * A category as one long list: first what is popular now (it changes from day to day, "most viewed" hardly ever),
     * and when the site stops giving pages of one order, the next order of the same category follows. Repeats are
     * dropped by the screen.
     */
    suspend fun category(path: String, page: Int = 1, force: Boolean = false): Page<VideoItem> {
        if (page <= 1) categoryEnds.remove(path)
        val ends = categoryEnds[path].orEmpty()
        var source = 0
        var local = page
        while (source < ends.size && local > ends[source]) local -= ends[source++]
        val newEnds = ends.take(source).toMutableList()
        while (source < CATEGORY_SORTS.size) {
            val result = videos(SiteConfig.withSort(path, CATEGORY_SORTS[source]), local, force)
            if (result.items.isNotEmpty()) {
                // The end of an order is remembered only once the next one has answered.
                categoryEnds[path] = newEnds
                return Page(result.items, page, hasMore = true)
            }
            if (page <= 1) break
            newEnds += local - 1
            source++
            local = 1
        }
        return Page(emptyList(), page, hasMore = false)
    }

    /**
     * The picture address of a video as its page gives it now, for a stored video whose old address has expired
     * (the site signs them for about a day). Null when the page names none.
     */
    suspend fun freshThumbnail(viewKey: String): String? {
        val html = quietFetcher.fetch(SiteConfig.videoPage(viewKey), Layout.DESKTOP)
        return withContext(Dispatchers.Default) { VideoPageParser.parse(html, viewKey).thumbUrl }
    }

    /** How the site ends a list that has no more pages: 404, or closing the connection without an answer. */
    private fun endsList(e: SiteException) =
        (e is SiteException.Http && e.code == 404) || (e is SiteException.NoConnection && e.dropped)

    /** Which source the home feed uses; decided each time its first page is loaded. */
    @Volatile
    private var homeFeedFallback = false

    /** How many pages the "hot" list turned out to have; null until its end has been reached. */
    @Volatile
    private var hotPages: Int? = null

    /** The first videos of the feed as last shown: a refresh that brings the same ones is changed (see [recommended]). */
    @Volatile
    private var lastFeedStart: List<String> = emptyList()

    /** The page of the "hot" list the feed was started from by a refresh; 0 = the feed starts with the home page. */
    @Volatile
    private var feedOffset = 0

    private companion object {
        const val HOME_HOT = "/video?o=ht"
        const val HOME_POPULAR = "/video?o=mv"
        const val FEED_FINGERPRINT = 6
        const val HOT_START_RANGE = 30
        /** Popular now, most viewed, top rated, newest. */
        val CATEGORY_SORTS = listOf("ht", "mv", "tr", "cm")
    }
    suspend fun search(query: String, page: Int = 1): Page<VideoItem> {
        val q = URLEncoder.encode(query.trim(), "UTF-8")
        return videos("/video/search?search=$q", page)
    }

    suspend fun categories(force: Boolean = false): List<CategoryItem> =
        cached("categories", force) {
            val html = download(SiteConfig.absolute("/categories"), Layout.TV)
            val items = withContext(Dispatchers.Default) { CategoryParser.parse(html) }
            if (items.isEmpty()) throw SiteException.ParseFailed("empty category list")
            items
        }

    suspend fun channels(page: Int = 1, force: Boolean = false): Page<ChannelItem> {
        val url = SiteConfig.absolute(SiteConfig.withPage(ParsingRules.CHANNEL_LIST_PATH, page))
        return cached("ch:$url", force) {
            // This page has the covers. Should the site stop serving it, the parser reads the usual page (logos only).
            val items = withContext(Dispatchers.Default) { ChannelParser.parse(download(url, Layout.SMART_TV)) }
            Page(items, page, items.isNotEmpty())
        }
    }

    suspend fun stars(page: Int = 1, force: Boolean = false): Page<StarItem> {
        val url = SiteConfig.absolute(SiteConfig.withPage("/pornstars", page))
        return cached("st:$url", force) {
            // Always the desktop page: the site hands the other kind of list (24 names, few pictures) to the TV
            // user-agent from time to time, so the list used to change from one visit to the next. The old TV page is
            // only a fallback, when the desktop page has no list.
            var items = withContext(Dispatchers.Default) { StarParser.parse(download(url, Layout.DESKTOP)) }
            if (items.isEmpty()) items = withContext(Dispatchers.Default) { StarParser.parse(download(url, Layout.TV)) }
            Page(items, page, items.isNotEmpty())
        }
    }

    /**
     * Details and stream list of one video. Stream links are signed and expire (the site signs them for about a
     * day), so they are cached only for the short [ttlMs]: enough for details -> player, never for long.
     * The heavy desktop page is downloaded at most once for that hop.
     */
    suspend fun videoDetails(viewKey: String, force: Boolean = false): VideoDetails =
        // Not queued behind the list pages: the viewer is waiting for this one, so it never stands in line.
        cached("d:$viewKey", force, gated = false) {
            val html = download(SiteConfig.videoPage(viewKey), Layout.DESKTOP)
            withContext(Dispatchers.Default) { VideoPageParser.parse(html, viewKey) }
        }

    fun clearCache() = cache.clear()
}
