package com.flightbox.data

import android.content.Context
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject

/**
 * Persists the last successful video scan as a JSON blob in
 * SharedPreferences so MainActivity can show the same list on next
 * launch without forcing the user to re-scan.
 *
 * The list only holds file metadata (uri, display name, duration,
 * size); no video bytes live here. JSON is therefore plenty fast
 * for the few dozen entries a kids' library typically has.
 */
class VideoCache(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE
    )

    fun save(videos: List<VideoItem>) {
        val arr = JSONArray()
        for (v in videos) {
            arr.put(JSONObject().apply {
                put(KEY_URI, v.uri.toString())
                put(KEY_DISPLAY_NAME, v.displayName)
                put(KEY_DURATION_MS, v.durationMs)
                put(KEY_SIZE_BYTES, v.sizeBytes)
            })
        }
        prefs.edit().putString(KEY_VIDEOS, arr.toString()).apply()
    }

    /**
     * Returns the cached list, or null if the cache is empty,
     * missing, or corrupt.
     */
    fun load(): List<VideoItem>? {
        val json = prefs.getString(KEY_VIDEOS, null) ?: return null
        return try {
            val arr = JSONArray(json)
            buildList {
                for (i in 0 until arr.length()) {
                    val o = arr.getJSONObject(i)
                    add(
                        VideoItem(
                            uri = Uri.parse(o.getString(KEY_URI)),
                            displayName = o.getString(KEY_DISPLAY_NAME),
                            durationMs = o.optLong(KEY_DURATION_MS, -1L),
                            sizeBytes = o.optLong(KEY_SIZE_BYTES, -1L)
                        )
                    )
                }
            }.takeIf { it.isNotEmpty() }
        } catch (_: Exception) {
            null
        }
    }

    fun clear() {
        prefs.edit().remove(KEY_VIDEOS).apply()
    }

    private companion object {
        const val PREFS_NAME = "flightbox_video_cache"
        const val KEY_VIDEOS = "cached_videos"
        const val KEY_URI = "uri"
        const val KEY_DISPLAY_NAME = "displayName"
        const val KEY_DURATION_MS = "durationMs"
        const val KEY_SIZE_BYTES = "sizeBytes"
    }
}