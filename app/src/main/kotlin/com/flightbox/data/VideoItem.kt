package com.flightbox.data

import android.net.Uri
import android.os.Parcelable
import kotlinx.parcelize.Parcelize

/**
 * A single video file discovered in the user-chosen folder.
 *
 * Fields are filled in stages:
 * - `uri`, `displayName` and `relativePath` come from the SAF tree
 *   walk (Step 2). `relativePath` is the path relative to the picked
 *   tree root, using '/' separators (e.g. "PeppaPig1-EP01.mp4" for a
 *   root-level file or "Peppa/EP01.mp4" inside a category folder).
 * - `durationMs` and `sizeBytes` are extracted via MediaMetadataRetriever
 *   on a background thread; -1L means "not yet known".
 *
 * `relativePath` is the stats identity: it survives a different SAF
 * tree URI for the same folder, and it keeps same-named files in
 * different category folders apart.
 *
 * Parcelable so the player activity can carry items in its Intent extras
 * without rebuilding the list.
 */
@Parcelize
data class VideoItem(
    val uri: Uri,
    val displayName: String,
    val durationMs: Long = -1L,
    val sizeBytes: Long = -1L,
    val relativePath: String = ""
) : Parcelable {

    /**
     * First-level directory under the picked tree root; root-level
     * files are grouped under [UNCATEGORIZED].
     */
    val category: String
        get() {
            val rel = relativePath.ifEmpty { displayName }
            return if (rel.contains('/')) rel.substringBefore('/') else UNCATEGORIZED
        }

    companion object {
        const val UNCATEGORIZED = "Uncategorized"
    }
}
