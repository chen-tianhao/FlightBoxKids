package com.flightbox.data

import org.json.JSONObject

/**
 * One line of the append-only statistics log ("flightbox_stats/events.jsonl"
 * under the app's internal files directory).
 *
 * Types:
 *  - [TYPE_SHOWN]: the list became visible in the player; recorded once per
 *    video per player entry (an "appearance opportunity").
 *  - [TYPE_PICK]: the child tapped another thumbnail and switched to it.
 *  - [TYPE_VIEW]: one watching segment ended (switch / natural end /
 *    leaving the foreground / exit). `watchedMs` is the real watched time
 *    accumulated while the player was playing; seeks do not count.
 *
 * `key` is the full path relative to the picked folder root; `category` is
 * its first path segment (or [VideoItem.UNCATEGORIZED] for root-level files).
 */
data class StatsEvent(
    val type: String,
    val ts: Long,
    val key: String,
    val category: String,
    val durMs: Long = -1L,
    val startMs: Long = 0L,
    val endMs: Long = 0L,
    val watchedMs: Long = 0L,
    val completed: Boolean = false
) {
    fun toJson(): String {
        val o = JSONObject().apply {
            put("v", VERSION)
            put("type", type)
            put("ts", ts)
            put("key", key)
            put("cat", category)
            if (type == TYPE_VIEW) {
                put("durMs", durMs)
                put("startMs", startMs)
                put("endMs", endMs)
                put("watchedMs", watchedMs)
                put("completed", completed)
            }
        }
        return o.toString()
    }

    companion object {
        const val VERSION = 1
        const val TYPE_SHOWN = "shown"
        const val TYPE_PICK = "pick"
        const val TYPE_VIEW = "view"

        fun shown(ts: Long, key: String, category: String) =
            StatsEvent(type = TYPE_SHOWN, ts = ts, key = key, category = category)

        fun pick(ts: Long, key: String, category: String) =
            StatsEvent(type = TYPE_PICK, ts = ts, key = key, category = category)

        fun view(
            ts: Long,
            key: String,
            category: String,
            durMs: Long,
            startMs: Long,
            endMs: Long,
            watchedMs: Long,
            completed: Boolean
        ) = StatsEvent(
            type = TYPE_VIEW, ts = ts, key = key, category = category,
            durMs = durMs, startMs = startMs, endMs = endMs,
            watchedMs = watchedMs, completed = completed
        )

        /** Parse one JSONL line; returns null for corrupt lines. */
        fun fromJson(line: String): StatsEvent? {
            return try {
                val o = JSONObject(line)
                val type = o.optString("type")
                if (type != TYPE_SHOWN && type != TYPE_PICK && type != TYPE_VIEW) return null
                StatsEvent(
                    type = type,
                    ts = o.optLong("ts", -1L),
                    key = o.optString("key"),
                    category = o.optString("cat"),
                    durMs = o.optLong("durMs", -1L),
                    startMs = o.optLong("startMs", 0L),
                    endMs = o.optLong("endMs", 0L),
                    watchedMs = o.optLong("watchedMs", 0L),
                    completed = o.optBoolean("completed", false)
                )
            } catch (_: Exception) {
                null
            }
        }
    }
}
