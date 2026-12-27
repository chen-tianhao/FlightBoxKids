package com.flightbox.player

import android.content.Context
import android.net.Uri
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.recyclerview.widget.RecyclerView
import com.flightbox.data.VideoItem
import com.flightbox.data.VideoStats
import com.flightbox.thumbnail.ThumbnailLoader
import com.flightbox.databinding.ItemThumbnailBinding

/**
 * Adapter for the bottom thumbnail rail in the landscape player (Plan B overlay).
 *
 * Each card shows a rounded 4:3 thumbnail, a duration badge, and,
 * depending on the active sort mode, a stat badge in the top-right
 * corner:
 *  - [SortMode.RANDOM]: hidden.
 *  - [SortMode.CLICKS]: cumulative tap count (plain int or "1.2k").
 *  - [SortMode.DURATION]: per-session average play length with "s".
 *
 * The adapter instance is created once per player entry; later
 * state emissions call [submit] so the rail is re-bound in place
 * instead of rebuilding the adapter (no scroll reset / flash).
 */
class ThumbnailStripAdapter(
    private val context: Context,
    private val onThumbnailClick: (VideoItem) -> Unit
) : RecyclerView.Adapter<ThumbnailStripAdapter.VH>() {

    private var videos: List<VideoItem> = emptyList()
    private var sortMode: SortMode = SortMode.RANDOM
    private var stats: Map<String, VideoStats> = emptyMap()
    private var selectedIndex: Int = 0

    /**
     * Replace the rendered state. Keeps the same adapter instance so
     * the recycler preserves its layout / scroll state while bindings
     * refresh synchronously (thumbnails are served from the LRU cache
     * on repeat binds, so cached cards do not flash the placeholder).
     */
    fun submit(
        videos: List<VideoItem>,
        sortMode: SortMode,
        stats: Map<String, VideoStats>,
        currentVideoUri: Uri?
    ) {
        this.videos = videos
        this.sortMode = sortMode
        this.stats = stats
        this.selectedIndex = if (currentVideoUri == null) {
            0
        } else {
            videos.indexOfFirst { it.uri == currentVideoUri }.coerceAtLeast(0)
        }
        notifyDataSetChanged()
    }


    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val binding = ItemThumbnailBinding.inflate(
            LayoutInflater.from(parent.context), parent, false
        )
        return VH(binding)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val video = videos[position]
        with(holder.binding) {
            duration.text = formatDuration(video.durationMs)
            selectedOverlay.visibility =
                if (position == selectedIndex) View.VISIBLE else View.GONE

            val stat = stats[video.relativePath]
            val text = formatStat(sortMode, stat)
            if (text != null) {
                statText.visibility = View.VISIBLE
                statText.text = text
            } else {
                statText.visibility = View.GONE
            }

            root.setOnClickListener {
                val pos = holder.bindingAdapterPosition
                if (pos != RecyclerView.NO_POSITION) {
                    onThumbnailClick(videos[pos])
                }
            }
            thumbnail.setImageDrawable(null)
            ThumbnailLoader.load(context, video.uri) { bitmap ->
                if (bitmap != null && holder.bindingAdapterPosition == position) {
                    thumbnail.setImageBitmap(bitmap)
                }
            }
        }
    }

    override fun getItemCount(): Int = videos.size

    private fun formatDuration(ms: Long): String {
        if (ms <= 0L) return "--:--"
        val totalSec = ms / 1000
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val s = totalSec % 60
        return if (h > 0) String.format("%d:%02d:%02d", h, m, s)
        else String.format("%d:%02d", m, s)
    }

    private fun formatStat(mode: SortMode, stat: VideoStats?): String? {
        return when (mode) {
            SortMode.RANDOM -> null
            SortMode.CLICKS -> formatCount(stat?.clickCount ?: 0)
            SortMode.DURATION -> "${(stat?.avgSessionMs ?: 0L) / 1000}s"
        }
    }

    private fun formatCount(n: Int): String = when {
        n < 1000 -> n.toString()
        n < 10000 -> "%.1fk".format(n / 1000.0)
        else -> "${n / 1000}k"
    }

    class VH(val binding: ItemThumbnailBinding) : RecyclerView.ViewHolder(binding.root)
}
