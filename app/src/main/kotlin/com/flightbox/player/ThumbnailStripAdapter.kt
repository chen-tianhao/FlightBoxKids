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
 * Adapter for the bottom-1/3 horizontal strip in the player.
 *
 * Each card shows a thumbnail, a duration badge (bottom-right), and,
 * when the active sort mode calls for it, a stat text in the
 * top-right corner:
 *  - [SortMode.RANDOM]: hidden.
 *  - [SortMode.CLICKS]: cumulative tap count (plain int or "1.2k").
 *  - [SortMode.DURATION]: per-session average play length with "s".
 *
 * Tapping a card calls back with the clicked [VideoItem]. The
 * activity compares against the live current video and either calls
 * [PlayerViewModel.selectVideo] or just re-shows the strip.
 *
 * The currently-playing card is highlighted via [currentVideoUri]
 * comparison; the activity rebuilds the adapter whenever the sort or
 * stats change so this stays correct.
 */
class ThumbnailStripAdapter(
    private val context: Context,
    private val videos: List<VideoItem>,
    private val sortMode: SortMode,
    private val stats: Map<String, VideoStats>,
    private val currentVideoUri: Uri? = null,
    private val onThumbnailClick: (VideoItem) -> Unit
) : RecyclerView.Adapter<ThumbnailStripAdapter.VH>() {

    private val selectedIndex: Int =
        if (currentVideoUri == null) 0
        else videos.indexOfFirst { it.uri == currentVideoUri }.coerceAtLeast(0)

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

            val stat = stats[video.displayName]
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