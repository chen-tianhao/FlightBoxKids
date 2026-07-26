package com.flightbox.data

/**
 * Long-term stats for a single video. Stored under the video's
 * display filename in [VideoStatsStore]; survives across sessions.
 *
 * Per design: keyed by filename (not URI). When the user picks a
 * folder under a fresh SAF grant the underlying tree URI may differ,
 * but the files inside are the same — the filename is the natural
 * identity for this app's purposes. Two folders sharing a filename
 * would conflate stats; accepted trade-off.
 */
data class VideoStats(
    val clickCount: Int = 0,
    val totalDurationMs: Long = 0L,
    val sessionCount: Int = 0
) {
    /** Average play duration per session, in milliseconds; 0 if never played. */
    val avgSessionMs: Long
        get() = if (sessionCount <= 0) 0L else totalDurationMs / sessionCount
}