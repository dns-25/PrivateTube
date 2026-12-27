package com.privatetube.app.data

import com.privatetube.app.core.network.SiteException
import com.privatetube.app.domain.VideoItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap

/**
 * Gets new picture addresses for stored videos (favorites, history). A video is found again by its `viewKey`, which
 * never changes; only the signed address of its picture does. The address says when it expires (`exp=` or `validto=`,
 * Unix time, depending on the picture server), so an expired one is replaced without waiting for it to fail; one that
 * fails is replaced too, and so is a missing one.
 *
 * Videos whose tile is on the screen go to the head of the queue. Each dead address is looked up once. When the site
 * could not be reached it may be tried again after [retryAfterMs], as a failing tile reports itself over and over; a
 * page without a picture is asked for again much later (another VPN region may give it). Three video pages at most are
 * read at the same time.
 */
class ThumbRenewer(
    private val scope: CoroutineScope,
    private val fresh: suspend (viewKey: String) -> String?,
    private val save: suspend (viewKey: String, url: String) -> Unit,
    private val retryAfterMs: Long = 30_000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private class Task(val viewKey: String, val address: String)

    /** By dead address: when it may be asked for again. */
    private val asked = ConcurrentHashMap<String, Long>()
    /** By video: when it got a new address. A TV with a wrong clock must not renew the new one at once, and so on. */
    private val renewed = ConcurrentHashMap<String, Long>()
    private val queue = ArrayDeque<Task>()
    private var workers = 0

    /** Replaces the addresses that have expired or are missing, in the order of the list. */
    fun renewExpired(videos: List<VideoItem>) {
        for (video in videos) {
            if (video.thumbUrl != null) {
                val expires = expiresAtMs(video.thumbUrl) ?: continue
                if (expires > now()) continue
            }
            val last = renewed[video.viewKey]
            if (last == null || now() - last >= QUIET_MS) broken(video.viewKey, video.thumbUrl)
        }
    }

    /** [onScreen]: the viewer is looking at the empty tile, so it does not wait behind the others. */
    fun broken(viewKey: String, url: String?, onScreen: Boolean = false) {
        val address = url ?: "missing:$viewKey"
        val start = synchronized(queue) {
            val waiting = queue.indexOfFirst { it.address == address }
            if (waiting >= 0) {
                if (onScreen) queue.addFirst(queue.removeAt(waiting))
                return
            }
            val until = asked[address]
            if (until != null && now() < until) return
            asked[address] = Long.MAX_VALUE
            val task = Task(viewKey, address)
            if (onScreen) queue.addFirst(task) else queue.addLast(task)
            if (workers < MAX_WORKERS) { workers++; true } else false
        }
        if (start) scope.launch { work() }
    }

    private suspend fun work() {
        while (true) {
            val task = synchronized(queue) {
                queue.removeFirstOrNull().also { if (it == null) workers-- }
            } ?: return
            renew(task)
        }
    }

    private suspend fun renew(task: Task) {
        try {
            fresh(task.viewKey)?.let {
                renewed[task.viewKey] = now()
                save(task.viewKey, it)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // A removed video stays as it is; a network failure is tried again soon.
            val temporary = e is SiteException.NoConnection || e is SiteException.Timeout ||
                e is SiteException.RateLimited || e is SiteException.EmptyResponse ||
                (e is SiteException.Http && e.code >= 500)
            if (temporary) asked[task.address] = now() + retryAfterMs
            else if (e is SiteException.ParseFailed) asked[task.address] = now() + QUIET_MS
        }
    }

    companion object {
        private const val QUIET_MS = 10 * 60_000L
        private const val MAX_WORKERS = 3
        private val EXPIRES = Regex("""[?&~](?:exp|validto)=(\d{9,11})(?!\d)""")

        /** When a signed picture address stops working; null when the address does not say. */
        fun expiresAtMs(url: String?): Long? = url?.let { EXPIRES.find(it) }?.groupValues?.get(1)?.toLong()?.times(1000)
    }
}
