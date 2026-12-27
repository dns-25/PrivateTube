package com.privatetube.app.ui

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import coil3.ImageLoader
import coil3.SingletonImageLoader
import coil3.compose.AsyncImage
import coil3.network.NetworkHeaders
import coil3.network.httpHeaders
import coil3.request.ImageRequest
import coil3.request.ImageResult
import coil3.size.Scale
import coil3.size.Size
import com.privatetube.app.PrivateTubeApplication
import com.privatetube.app.core.network.HedgingInterceptor
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.delay

/**
 * Pictures are loaded by Coil itself, straight when a tile appears, in parallel and cancelled when the tile leaves the
 * screen. The network side is in `ImageCaches`: a connection per picture and a second request on a fresh connection
 * when the first one gets no answer. What is left here is the last safety net: a tile whose picture has neither
 * arrived nor failed in time, or has failed, asks again with a longer patience, for as long as it is on screen.
 * (Earlier versions queued every picture through their own scheduler; it left tiles empty that nothing but leaving
 * the screen and coming back would fill, and is gone.)
 */
object Thumbs {
    /** Cached pictures are decoded at this size; every tile reuses them, whatever its own size. */
    private val DECODE_SIZE = Size(640, 360)

    /** Kept for the "clear cache" button; there is no separate bookkeeping any more. */
    fun reset() {}

    fun loader(context: Context, permanent: Boolean): ImageLoader =
        if (permanent) (context.applicationContext as PrivateTubeApplication).catalogImages else SingletonImageLoader.get(context)

    fun request(context: Context, url: String): ImageRequest =
        ImageRequest.Builder(context).data(url).size(DECODE_SIZE).scale(Scale.FILL).build()

    /**
     * Starts fetching a picture that is about to come on screen; it ends up in the caches. With [lowPriority] the
     * request is sent once, without the extra copies a slow picture otherwise gets. Returns the running job.
     */
    fun prefetch(context: Context, url: String, permanent: Boolean, lowPriority: Boolean = false): Deferred<ImageResult> {
        val builder = ImageRequest.Builder(context).data(url).size(DECODE_SIZE).scale(Scale.FILL)
        if (lowPriority) {
            builder.httpHeaders(NetworkHeaders.Builder().set(HedgingInterceptor.NO_HEDGE, "1").build())
        }
        return loader(context, permanent).enqueue(builder.build()).job
    }

    /** How long a tile waits for its picture before asking again, by attempt number. */
    internal fun patienceMs(attempt: Int): Long = when {
        attempt < 2 -> 9_000L
        attempt < 4 -> 14_000L
        else -> 20_000L
    }
}

/** A thumbnail: a plain box until the picture is there. */
@Composable
fun Thumb(
    url: String?,
    modifier: Modifier = Modifier,
    contentScale: ContentScale = ContentScale.Crop,
    /** A picture that does not change (category, channel, model): kept on disk between launches. */
    permanent: Boolean = false,
    /** The address did not give a picture. */
    onFailed: (() -> Unit)? = null,
) {
    if (url.isNullOrEmpty()) return
    val context = LocalContext.current
    var attempt by remember(url) { mutableIntStateOf(0) }
    var done by remember(url) { mutableStateOf(false) }
    var failed by remember(url) { mutableStateOf(false) }
    if (!done) {
        LaunchedEffect(url, attempt, failed) {
            // A failure is retried soon, a silent stall after the patience of this attempt.
            if (failed) delay(1_000L * (attempt + 1).coerceAtMost(4)) else delay(Thumbs.patienceMs(attempt))
            failed = false
            attempt++
        }
    }
    Box(modifier) {
        // A new attempt is a new AsyncImage: the old request is cancelled and a fresh one is sent.
        key(attempt) {
            AsyncImage(
                model = Thumbs.request(context, url),
                imageLoader = Thumbs.loader(context, permanent),
                contentDescription = null,
                contentScale = contentScale,
                modifier = Modifier.fillMaxSize(),
                onSuccess = { done = true },
                onError = { failed = true; onFailed?.invoke() },
            )
        }
    }
}
