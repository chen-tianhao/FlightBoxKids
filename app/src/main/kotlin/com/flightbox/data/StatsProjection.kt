package com.flightbox.data

/**
 * Derives both the player's [VideoStats] view (CLICKS / DURATION sort
 * modes and thumbnail badges) and the parent panel's aggregates from the
 * event log. The event log is the single source of truth; nothing here
 * writes storage.
 */
object StatsProjection {

    /** "Opened and abandoned": not completed AND watched < min(10s, 25% of clip). */
    const val ABANDON_ABS_MS = 10_000L
    const val ABANDON_FRACTION = 0.25

    // ----- player projections -----

    fun playerStats(events: List<StatsEvent>): Map<String, VideoStats> {
        val clicks = HashMap<String, Int>()
        val watched = HashMap<String, Long>()
        val views = HashMap<String, Int>()
        val keys = HashSet<String>()
        for (e in events) {
            when (e.type) {
                StatsEvent.TYPE_PICK -> {
                    clicks[e.key] = (clicks[e.key] ?: 0) + 1
                    keys.add(e.key)
                }
                StatsEvent.TYPE_VIEW -> {
                    watched[e.key] = (watched[e.key] ?: 0L) + e.watchedMs.coerceAtLeast(0L)
                    views[e.key] = (views[e.key] ?: 0) + 1
                    keys.add(e.key)
                }
            }
        }
        return keys.associateWith { key ->
            VideoStats(
                clickCount = clicks[key] ?: 0,
                totalDurationMs = watched[key] ?: 0L,
                sessionCount = views[key] ?: 0
            )
        }
    }

    fun withPick(current: Map<String, VideoStats>, key: String): Map<String, VideoStats> {
        val old = current[key] ?: VideoStats()
        return current + (key to old.copy(clickCount = old.clickCount + 1))
    }

    fun withView(
        current: Map<String, VideoStats>,
        key: String,
        watchedMs: Long
    ): Map<String, VideoStats> {
        val old = current[key] ?: VideoStats()
        return current + (key to old.copy(
            totalDurationMs = old.totalDurationMs + watchedMs.coerceAtLeast(0L),
            sessionCount = old.sessionCount + 1
        ))
    }

    // ----- parent panel aggregates -----

    fun computeParentStats(
        events: List<StatsEvent>,
        videos: List<VideoItem>,
        nowMs: Long,
        windowMs: Long?
    ): ParentStats {
        val currentKeys = videos.map { it.relativePath }.toHashSet()
        val cutoff = if (windowMs == null) Long.MIN_VALUE else nowMs - windowMs
        val filtered = events.filter { e ->
            e.ts >= cutoff && e.key.isNotEmpty() && currentKeys.contains(e.key)
        }

        // Per-key accumulators.
        val acc = HashMap<String, KeyAcc>()
        for (e in filtered) {
            val a = acc.getOrPut(e.key) { KeyAcc() }
            when (e.type) {
                StatsEvent.TYPE_SHOWN -> a.shown++
                StatsEvent.TYPE_PICK -> a.picks++
                StatsEvent.TYPE_VIEW -> {
                    a.views++
                    a.watchedMs += e.watchedMs.coerceAtLeast(0L)
                    if (e.ts > a.lastWatchedTs) a.lastWatchedTs = e.ts
                    if (e.durMs > 0L) {
                        a.validDurViews++
                        if (e.completed) a.completed++
                    }
                    if (!e.completed && e.watchedMs < abandonThresholdMs(e.durMs)) {
                        a.abandoned++
                    }
                }
            }
        }

        val videoRows = videos.map { v ->
            val a = acc[v.relativePath] ?: KeyAcc()
            VideoStatRow(
                relativePath = v.relativePath,
                displayName = v.displayName,
                category = v.category,
                watchedMs = a.watchedMs,
                views = a.views,
                completedViews = a.completed,
                validDurationViews = a.validDurViews,
                abandonedViews = a.abandoned,
                shown = a.shown,
                picks = a.picks,
                lastWatchedTs = if (a.lastWatchedTs > 0L) a.lastWatchedTs else null
            )
        }.sortedWith(
            compareByDescending<VideoStatRow> { it.watchedMs }
                .thenByDescending { it.views }
                .thenBy { it.displayName.lowercase() }
        )

        // Categories from the current library plus any category present in
        // the video list (all events are already restricted to current keys).
        val catRows = videos.groupBy { it.category }.map { (cat, list) ->
            var watched = 0L
            var views = 0
            var completed = 0
            var valid = 0
            var abandoned = 0
            var shown = 0
            var picks = 0
            var neverPicked = 0
            for (v in list) {
                val a = acc[v.relativePath]
                if (a == null) {
                    neverPicked++
                    continue
                }
                watched += a.watchedMs
                views += a.views
                completed += a.completed
                valid += a.validDurViews
                abandoned += a.abandoned
                shown += a.shown
                picks += a.picks
                if (a.picks == 0) neverPicked++
            }
            CategoryStat(
                category = cat,
                videoCount = list.size,
                neverPickedCount = neverPicked,
                watchedMs = watched,
                views = views,
                completedViews = completed,
                validDurationViews = valid,
                abandonedViews = abandoned,
                shown = shown,
                picks = picks
            )
        }.sortedWith(compareByDescending<CategoryStat> { it.watchedMs }.thenBy { it.category })

        val totalWatched = catRows.sumOf { it.watchedMs }
        return ParentStats(
            totalWatchedMs = totalWatched,
            totalViews = catRows.sumOf { it.views },
            totalCompletedViews = catRows.sumOf { it.completedViews },
            totalValidDurationViews = catRows.sumOf { it.validDurationViews },
            totalAbandonedViews = catRows.sumOf { it.abandonedViews },
            totalShown = catRows.sumOf { it.shown },
            totalPicks = catRows.sumOf { it.picks },
            videoCount = videos.size,
            neverPickedCount = catRows.sumOf { it.neverPickedCount },
            neverOpenedCount = videoRows.count { it.views == 0 },
            categories = catRows.map { c ->
                c.copy(shareOfWatch = if (totalWatched > 0L) c.watchedMs.toDouble() / totalWatched else null)
            },
            videos = videoRows
        )
    }

    fun abandonThresholdMs(durMs: Long): Long {
        if (durMs <= 0L) return ABANDON_ABS_MS
        val fraction = (durMs * ABANDON_FRACTION).toLong()
        return minOf(ABANDON_ABS_MS, fraction)
    }

    private class KeyAcc {
        var shown = 0
        var picks = 0
        var views = 0
        var watchedMs = 0L
        var completed = 0
        var validDurViews = 0
        var abandoned = 0
        var lastWatchedTs = 0L
    }
}

data class CategoryStat(
    val category: String,
    val videoCount: Int,
    val neverPickedCount: Int,
    val watchedMs: Long,
    val views: Int,
    val completedViews: Int,
    val validDurationViews: Int,
    val abandonedViews: Int,
    val shown: Int,
    val picks: Int,
    val shareOfWatch: Double? = null
) {
    val completionRate: Double?
        get() = if (validDurationViews > 0) completedViews.toDouble() / validDurationViews else null
    val abandonRate: Double?
        get() = if (views > 0) abandonedViews.toDouble() / views else null
    val clickThroughRate: Double?
        get() = if (shown > 0) picks.toDouble() / shown else null
}

data class VideoStatRow(
    val relativePath: String,
    val displayName: String,
    val category: String,
    val watchedMs: Long,
    val views: Int,
    val completedViews: Int,
    val validDurationViews: Int,
    val abandonedViews: Int,
    val shown: Int,
    val picks: Int,
    val lastWatchedTs: Long?
) {
    val completionRate: Double?
        get() = if (validDurationViews > 0) completedViews.toDouble() / validDurationViews else null
    val abandonRate: Double?
        get() = if (views > 0) abandonedViews.toDouble() / views else null
}

data class ParentStats(
    val totalWatchedMs: Long,
    val totalViews: Int,
    val totalCompletedViews: Int,
    val totalValidDurationViews: Int,
    val totalAbandonedViews: Int,
    val totalShown: Int,
    val totalPicks: Int,
    val videoCount: Int,
    val neverPickedCount: Int,
    val neverOpenedCount: Int,
    val categories: List<CategoryStat>,
    val videos: List<VideoStatRow>
) {
    val completionRate: Double?
        get() = if (totalValidDurationViews > 0) {
            totalCompletedViews.toDouble() / totalValidDurationViews
        } else null
    val abandonRate: Double?
        get() = if (totalViews > 0) totalAbandonedViews.toDouble() / totalViews else null
    val clickThroughRate: Double?
        get() = if (totalShown > 0) totalPicks.toDouble() / totalShown else null
}
