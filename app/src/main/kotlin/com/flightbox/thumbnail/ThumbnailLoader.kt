package com.flightbox.thumbnail

import android.content.Context
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.util.LruCache
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * In-memory first-frame extractor. Pulls the closest sync frame from
 * a video via [MediaMetadataRetriever] and caches the resulting
 * [Bitmap] in a small byte-budgeted LRU map.
 *
 * Each cached bitmap is downscaled to at most [TARGET_MAX_PX] on its
 * long edge so a long library cannot blow the app's memory budget
 * on a low-end device. On API 27+ we use the framework's
 * [MediaMetadataRetriever.getScaledFrameAtTime] to skip the full-res
 * allocation entirely; on API 26 (minSdk) we fall back to
 * [Bitmap.createScaledBitmap] over a regular frame.
 */
object ThumbnailLoader {

    // Cap the in-memory cache at ~24 MB so a long library cannot OOM
    // a low-end device. Sized by bytes, not by count.
    private const val MAX_CACHE_BYTES = 24 * 1024 * 1024

    // Largest dimension of the cached thumbnail. 480 px is plenty for
    // a strip card even on a tablet (cards are typically 240-360 dp
    // wide; 720-1080 px on xxhdpi, and 480x270 looks fine when
    // stretched). For 9:16 content the long side is 480, short ~270.
    private const val TARGET_MAX_PX = 480

    private val cache = object : LruCache<Uri, Bitmap>(MAX_CACHE_BYTES) {
        override fun sizeOf(key: Uri, value: Bitmap): Int = value.byteCount
    }

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    fun load(context: Context, uri: Uri, onLoaded: (Bitmap?) -> Unit) {
        cache.get(uri)?.let { onLoaded(it); return }
        scope.launch {
            val bitmap = extractFrame(context.applicationContext, uri, TARGET_MAX_PX)
            if (bitmap != null) cache.put(uri, bitmap)
            withContext(Dispatchers.Main) { onLoaded(bitmap) }
        }
    }

    private fun extractFrame(context: Context, uri: Uri, targetMaxPx: Int): Bitmap? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, uri)
            val durationMs = mmr.extractMetadata(
                MediaMetadataRetriever.METADATA_KEY_DURATION
            )?.toLongOrNull() ?: -1L
            // Cover frame = the frame at 50% of the clip, so cards show a
            // representative scene instead of all sharing the opening shot.
            // Try a fast sync-frame seek first; only pay for exact (non-sync)
            // decoding, and fall back to other points, if it is unavailable
            // or still mostly black (fade / title card).
            val candidates = if (durationMs > 0L) {
                val half = durationMs * 1000L / 2
                val quarter = durationMs * 1000L / 4
                val threeQuarter = durationMs * 1000L * 3 / 4
                buildList {
                    add(half to MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    add(half to MediaMetadataRetriever.OPTION_CLOSEST)
                    add(quarter to MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    add(threeQuarter to MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    add(quarter to MediaMetadataRetriever.OPTION_CLOSEST)
                    add(threeQuarter to MediaMetadataRetriever.OPTION_CLOSEST)
                    add(0L to MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                }
            } else {
                // Duration unknown: cannot target 50%; use a small offset
                // rather than the very first frame.
                listOf(
                    1_000_000L to MediaMetadataRetriever.OPTION_CLOSEST_SYNC,
                    1_000_000L to MediaMetadataRetriever.OPTION_CLOSEST,
                    0L to MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                )
            }
            var fallback: Bitmap? = null
            for ((timeUs, option) in candidates) {
                val bmp = frameAt(mmr, timeUs, option, targetMaxPx) ?: continue
                if (fallback == null) fallback = bmp
                if (!isMostlyBlack(bmp)) return bmp
            }
            fallback
        } catch (_: Exception) {
            null
        } finally {
            try { mmr.release() } catch (_: Exception) {}
        }
    }

    private fun frameAt(
        mmr: MediaMetadataRetriever,
        timeUs: Long,
        option: Int,
        targetMaxPx: Int
    ): Bitmap? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            mmr.getScaledFrameAtTime(timeUs, option, targetMaxPx, targetMaxPx)
        } else {
            mmr.getFrameAtTime(timeUs, option)
                ?.let { scaleToMax(it, targetMaxPx) }
        }
    }

    /** True when a sampled grid of the frame is almost entirely dark. */
    private fun isMostlyBlack(bmp: Bitmap): Boolean {
        val w = bmp.width
        val h = bmp.height
        if (w <= 0 || h <= 0) return true
        val stepX = maxOf(1, w / 12)
        val stepY = maxOf(1, h / 12)
        var sum = 0L
        var count = 0
        var y = stepY / 2
        while (y < h) {
            var x = stepX / 2
            while (x < w) {
                val p = bmp.getPixel(x, y)
                sum += ((p shr 16) and 0xFF) + ((p shr 8) and 0xFF) + (p and 0xFF)
                count++
                x += stepX
            }
            y += stepY
        }
        return count > 0 && sum / count < 48
    }

    private fun scaleToMax(src: Bitmap, maxPx: Int): Bitmap {
        val w = src.width
        val h = src.height
        if (w <= maxPx && h <= maxPx) return src
        val scale = maxPx.toFloat() / maxOf(w, h)
        val newW = (w * scale).toInt().coerceAtLeast(1)
        val newH = (h * scale).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, newW, newH, true)
    }
}