package com.privatetube.app.data

import com.privatetube.app.core.network.PageFetcher
import com.privatetube.app.core.network.SiteException
import com.privatetube.app.core.network.sameCategory
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class CategoryAndThumbTest {
    private val base = "https://www.pornhub.com/video?c=3"

    private fun list(vararg keys: String) = keys.joinToString("", "<ul class=\"browseVideo-tabSplit\">", "</ul>") {
        "<li><a href=\"/view_video.php?viewkey=$it\" title=\"Video $it\">x</a></li>"
    } + "<ul class=\"scrollable\"><li><a href=\"/view_video.php?viewkey=other\" title=\"Other\">x</a></li></ul>"

    private fun repo(pages: Map<String, String>, asked: MutableList<String> = mutableListOf()) =
        ContentRepository(PageFetcher { url, _ ->
            asked += url
            pages[url] ?: throw SiteException.Http(404)
        })

    @Test fun aCategoryGoesThroughItsOrdersOneAfterAnother() = runTest {
        val repo = repo(
            mapOf(
                "$base&o=ht" to list("a1"), "$base&o=ht&page=2" to list("a2"),
                "$base&o=mv" to list("b1"), "$base&o=tr" to list("c1"), "$base&o=cm" to list("d1"),
            ),
        )
        val seen = (1..5).map { repo.category("/video?c=3", it) }
        assertEquals(listOf("a1", "a2", "b1", "c1", "d1"), seen.flatMap { p -> p.items.map { it.viewKey } })
        assertEquals((1..5).toList(), seen.map { it.page })
        val last = repo.category("/video?c=3", 6)
        assertTrue(last.items.isEmpty())
        assertFalse(last.hasMore)
    }

    @Test fun onlyTheCategoryListIsRead_neverTheRestOfThePage() = runTest {
        val repo = repo(mapOf("$base&o=ht" to list("a1")))
        assertEquals(listOf("a1"), repo.category("/video?c=3").items.map { it.viewKey })
    }

    @Test fun aPageWithoutACategoryListShowsNothing() = runTest {
        val home = "<ul class=\"latestThumbDesign\"><li><a href=\"/view_video.php?viewkey=home\" title=\"H\">x</a></li></ul>"
        try {
            repo(mapOf("$base&o=ht" to home)).category("/video?c=3")
            fail()
        } catch (e: SiteException.ParseFailed) { /* expected */ }
    }

    @Test fun anotherPageInsteadOfTheCategoryIsRecognised() {
        val asked = "$base&o=ht".toHttpUrl()
        assertTrue(sameCategory(asked, "https://de.pornhub.com/video?c=3&o=ht".toHttpUrl()))
        assertFalse(sameCategory(asked, "https://www.pornhub.com/".toHttpUrl()))
        assertFalse(sameCategory(asked, "https://www.pornhub.com/video?c=4&o=ht".toHttpUrl()))
        val slug = "https://www.pornhub.com/categories/teen?o=ht".toHttpUrl()
        assertTrue(sameCategory(slug, slug))
        assertFalse(sameCategory(slug, "https://www.pornhub.com/categories".toHttpUrl()))
    }

    @Test fun expiredPicturesAreRenewedWithoutWaiting_othersAreLeftAlone() = runTest {
        val looked = mutableListOf<String>()
        val renewer = ThumbRenewer(
            scope = kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            fresh = { looked += it; "https://x/p.jpg?hdnea=st=1~exp=1000000000~hmac=a" },
            save = { _, _ -> },
            now = { 1_700_000_000_000 },
        )
        fun video(key: String, url: String?) = com.privatetube.app.domain.VideoItem(key, key, url)
        renewer.renewExpired(
            listOf(
                video("old", "https://x/a.jpg?hdnea=st=1~exp=1600000000~hdl=-1~hmac=a"),
                video("good", "https://x/b.jpg?hdnea=st=1~exp=1800000000~hmac=b"),
                video("unsigned", "https://x/c.jpg"),
                video("other-server", "https://x/d.jpg?hash=a%3D&validto=1600000000"),
                video("none", null),
            ),
        )
        assertEquals(listOf("old", "other-server", "none"), looked)
        looked.retainAll(listOf("old"))
        // A clock that is far ahead makes the new address look expired too: it is not renewed again at once.
        renewer.renewExpired(listOf(video("old", "https://x/p.jpg?hdnea=st=1~exp=1000000000~hmac=a")))
        assertEquals(listOf("old"), looked)
    }

    @Test fun aDeadPictureIsLookedUpOnce_andAgainLaterOnlyAfterANetworkFailure() = runTest {
        var now = 0L
        var offline = true
        var lookups = 0
        val saved = mutableListOf<Pair<String, String>>()
        val renewer = ThumbRenewer(
            scope = kotlinx.coroutines.CoroutineScope(UnconfinedTestDispatcher(testScheduler)),
            fresh = { lookups++; if (offline) throw SiteException.NoConnection() else "new" },
            save = { key, url -> saved += key to url },
            retryAfterMs = 1_000,
            now = { now },
        )
        renewer.broken("k", "old")
        renewer.broken("k", "old")
        assertEquals(1, lookups)
        offline = false
        now = 2_000
        renewer.broken("k", "old")
        now = 100_000
        renewer.broken("k", "old")
        assertEquals(2, lookups)
        assertEquals(listOf("k" to "new"), saved)
    }
}
