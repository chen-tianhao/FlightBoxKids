package com.flightbox.data

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists [VideoStats] keyed by display filename to a JSON blob in
 * SharedPreferences. Stats survive app restarts; a missing entry
 * means "never recorded" (click count 0, no play data).
 */
class VideoStatsStore(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE
    )

    fun load(): Map<String, VideoStats> {
        val json = prefs.getString(KEY, null) ?: return emptyMap()
        return try {
            val arr = JSONArray(json)
            buildMap {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    val filename = o.optString(KEY_FILENAME).takeIf { it.isNotEmpty() }
                        ?: continue
                    put(
                        filename,
                        VideoStats(
                            clickCount = o.optInt(KEY_CLICK_COUNT, 0),
                            totalDurationMs = o.optLong(KEY_TOTAL_DURATION_MS, 0L),
                            sessionCount = o.optInt(KEY_SESSION_COUNT, 0)
                        )
                    )
                }
            }
        } catch (_: Exception) {
            emptyMap()
        }
    }

    fun save(stats: Map<String, VideoStats>) {
        val arr = JSONArray()
        for ((filename, s) in stats) {
            arr.put(JSONObject().apply {
                put(KEY_FILENAME, filename)
                put(KEY_CLICK_COUNT, s.clickCount)
                put(KEY_TOTAL_DURATION_MS, s.totalDurationMs)
                put(KEY_SESSION_COUNT, s.sessionCount)
            })
        }
        prefs.edit().putString(KEY, arr.toString()).apply()
    }

    fun recordClick(stats: Map<String, VideoStats>, filename: String): Map<String, VideoStats> {
        val updated = stats.toMutableMap()
        val current = updated[filename] ?: VideoStats()
        updated[filename] = current.copy(clickCount = current.clickCount + 1)
        save(updated)
        return updated
    }

    fun recordPlaySession(
        stats: Map<String, VideoStats>,
        filename: String,
        durationMs: Long
    ): Map<String, VideoStats> {
        if (durationMs <= 0L) return stats
        val updated = stats.toMutableMap()
        val current = updated[filename] ?: VideoStats()
        updated[filename] = current.copy(
            totalDurationMs = current.totalDurationMs + durationMs,
            sessionCount = current.sessionCount + 1
        )
        save(updated)
        return updated
    }

    private companion object {
        const val PREFS_NAME = "flightbox_stats"
        const val KEY = "stats"
        const val KEY_FILENAME = "filename"
        const val KEY_CLICK_COUNT = "clickCount"
        const val KEY_TOTAL_DURATION_MS = "totalDurationMs"
        const val KEY_SESSION_COUNT = "sessionCount"
    }
}