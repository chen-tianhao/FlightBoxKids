package com.flightbox

import android.content.res.ColorStateList
import android.os.Bundle
import android.util.TypedValue
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.flightbox.data.ParentStats
import com.flightbox.data.StatsEventStore
import com.flightbox.data.StatsProjection
import com.flightbox.data.VideoCache
import com.flightbox.data.VideoStatRow
import com.flightbox.databinding.ActivityParentStatsBinding
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * Parent-facing statistics panel (main flavor only; see bool/stats_enabled).
 *
 * Reads the append-only event log and the current scan list, then shows:
 *  - Overview: watch time, views, completion rate, opened & abandoned rate,
 *    pick / shown, never-picked / never-opened counts.
 *  - By category: the same metrics broken down by first-level folder.
 *  - Videos: all currently scanned videos sorted by watch time, with
 *    never-picked / never-opened flags and last watched time.
 *
 * Notes on definitions are rendered at the bottom. Orphan events (videos
 * no longer in the current folder) are ignored; pure threshold hints
 * (no rule engine) are intentionally left for a later version.
 */
class ParentStatsActivity : AppCompatActivity() {

    private lateinit var binding: ActivityParentStatsBinding
    private var windowMs: Long? = SEVEN_DAYS
    private var loadJob: Job? = null

    private val dateFormat = SimpleDateFormat("MMM d, HH:mm", Locale.getDefault())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityParentStatsBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.statsBackButton.setOnClickListener { finish() }
        binding.period7Button.setOnClickListener { selectWindow(SEVEN_DAYS) }
        binding.period30Button.setOnClickListener { selectWindow(THIRTY_DAYS) }
        binding.periodAllButton.setOnClickListener { selectWindow(null) }
        binding.clearStatsButton.setOnClickListener { confirmClear() }

        applyPeriodStyles()
        refresh()
    }

    private fun selectWindow(ms: Long?) {
        if (windowMs == ms) return
        windowMs = ms
        applyPeriodStyles()
        refresh()
    }

    private fun applyPeriodStyles() {
        stylePeriodButton(binding.period7Button, windowMs == SEVEN_DAYS)
        stylePeriodButton(binding.period30Button, windowMs == THIRTY_DAYS)
        stylePeriodButton(binding.periodAllButton, windowMs == null)
    }

    private fun stylePeriodButton(button: MaterialButton, selected: Boolean) {
        button.backgroundTintList = ColorStateList.valueOf(
            getColor(if (selected) R.color.stats_accent else R.color.stats_surface)
        )
        button.setTextColor(
            getColor(if (selected) android.R.color.white else R.color.stats_secondary_text)
        )
    }

    private fun confirmClear() {
        AlertDialog.Builder(this)
            .setTitle(R.string.parent_stats_clear_title)
            .setMessage(R.string.parent_stats_clear_message)
            .setPositiveButton(R.string.parent_stats_clear_confirm) { _, _ ->
                lifecycleScope.launch {
                    withContext(Dispatchers.IO) {
                        StatsEventStore(applicationContext).clear()
                    }
                    refresh()
                }
            }
            .setNegativeButton(R.string.parent_stats_cancel, null)
            .show()
    }

    private fun refresh() {
        loadJob?.cancel()
        val win = windowMs
        loadJob = lifecycleScope.launch {
            val stats = withContext(Dispatchers.IO) {
                val events = StatsEventStore(applicationContext).readAll()
                val videos = VideoCache(applicationContext).load() ?: emptyList()
                StatsProjection.computeParentStats(events, videos, System.currentTimeMillis(), win)
            }
            render(stats)
        }
    }

    // ----- rendering ---------------------------------------------------------

    private fun render(stats: ParentStats) {
        binding.statsContent.removeAllViews()

        if (stats.videoCount == 0) {
            addText(getString(R.string.stats_empty_videos), 14f, R.color.brand_on_background_subtle)
            return
        }

        addSection(getString(R.string.stats_section_overview))
        addText(
            getString(R.string.stats_watch_time_line, formatDuration(stats.totalWatchedMs)),
            17f, R.color.brand_on_background, bold = true
        )
        addText(
            getString(
                R.string.stats_views_line,
                stats.totalViews,
                formatCompletion(stats.completionRate, stats.totalCompletedViews, stats.totalValidDurationViews)
            ),
            14f, R.color.stats_secondary_text, topDp = 4
        )
        addText(
            getString(R.string.stats_abandoned_line, stats.totalAbandonedViews, formatPct(stats.abandonRate)),
            14f, R.color.stats_secondary_text, topDp = 4
        )
        addText(
            getString(R.string.stats_pick_line, formatPct(stats.clickThroughRate), stats.totalPicks, stats.totalShown),
            14f, R.color.stats_secondary_text, topDp = 4
        )
        addText(
            getString(R.string.stats_never_summary, stats.neverPickedCount, stats.videoCount, stats.neverOpenedCount),
            14f, R.color.stats_secondary_text, topDp = 4
        )
        if (stats.totalShown == 0 && stats.totalViews == 0 && stats.totalPicks == 0) {
            addText(getString(R.string.stats_no_activity), 13f, R.color.stats_muted, topDp = 8)
        }

        addSection(getString(R.string.stats_section_categories))
        if (stats.categories.isEmpty()) {
            addText(getString(R.string.stats_no_categories), 13f, R.color.stats_muted)
        }
        for (cat in stats.categories) {
            addText(cat.category, 16f, R.color.brand_on_background, bold = true, topDp = 12)
            val share = cat.shareOfWatch
            val shareText = if (share != null) {
                getString(R.string.stats_share_of_total, formatPct(share))
            } else ""
            addText(
                getString(R.string.stats_cat_watch, formatDuration(cat.watchedMs), shareText, cat.views),
                13f, R.color.stats_secondary_text, topDp = 3
            )
            addText(
                getString(
                    R.string.stats_cat_completion,
                    formatCompletion(cat.completionRate, cat.completedViews, cat.validDurationViews),
                    cat.abandonedViews,
                    formatPct(cat.abandonRate)
                ),
                13f, R.color.stats_secondary_text, topDp = 2
            )
            addText(
                getString(
                    R.string.stats_cat_pick,
                    formatPct(cat.clickThroughRate),
                    cat.picks,
                    cat.shown,
                    cat.videoCount,
                    cat.neverPickedCount
                ),
                13f, R.color.stats_secondary_text, topDp = 2
            )
        }

        addSection(getString(R.string.stats_section_videos))
        addText(getString(R.string.stats_videos_hint), 12f, R.color.stats_muted)
        for (row in stats.videos) {
            renderVideoRow(row)
        }
        addText(getString(R.string.stats_definitions), 11f, R.color.stats_muted, topDp = 20)
    }

    private fun renderVideoRow(row: VideoStatRow) {
        val flags = ArrayList<String>(2)
        if (row.picks == 0) flags.add(getString(R.string.stats_flag_never_picked))
        if (row.views == 0) flags.add(getString(R.string.stats_flag_never_opened))
        val title = if (flags.isEmpty()) {
            row.displayName
        } else {
            getString(
                R.string.stats_title_with_flags,
                row.displayName,
                flags.joinToString(getString(R.string.stats_flags_separator))
            )
        }
        addText(title, 15f, R.color.brand_on_background, bold = true, topDp = 12)
        val lastWatched = row.lastWatchedTs?.let {
            getString(R.string.stats_last_watched, dateFormat.format(Date(it)))
        } ?: getString(R.string.stats_never_watched)
        addText(
            getString(
                R.string.stats_video_meta,
                row.category,
                formatDuration(row.watchedMs),
                row.views,
                formatCompletion(row.completionRate, row.completedViews, row.validDurationViews),
                row.picks,
                lastWatched
            ),
            12f, R.color.brand_on_background_subtle, topDp = 2
        )
    }

    private fun addSection(title: String) {
        addText(title, 12f, R.color.stats_accent, bold = true, topDp = 18).apply {
            letterSpacing = 0.08f
        }
    }

    private fun addText(
        text: String,
        sizeSp: Float,
        colorRes: Int,
        bold: Boolean = false,
        topDp: Int = 0
    ): TextView {
        val tv = TextView(this).apply {
            this.text = text
            setTextSize(TypedValue.COMPLEX_UNIT_SP, sizeSp)
            setTextColor(getColor(colorRes))
            if (bold) {
                typeface = android.graphics.Typeface.create(
                    android.graphics.Typeface.DEFAULT, android.graphics.Typeface.BOLD
                )
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(topDp)
            }
        }
        binding.statsContent.addView(tv)
        return tv
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).roundToInt()

    private fun formatPct(rate: Double?): String {
        if (rate == null) return getString(R.string.stats_not_available)
        val pct = rate * 100.0
        return if (pct > 0.0 && pct < 1.0) {
            String.format(Locale.US, "%.1f%%", pct)
        } else {
            "${pct.roundToInt()}%"
        }
    }

    private fun formatCompletion(rate: Double?, completed: Int, valid: Int): String {
        if (valid <= 0) return getString(R.string.stats_no_timed_views)
        return "${formatPct(rate)} ($completed/$valid)"
    }

    private fun formatDuration(ms: Long): String {
        val totalSec = (ms / 1000L).coerceAtLeast(0L)
        val h = totalSec / 3600L
        val m = (totalSec % 3600L) / 60L
        val s = totalSec % 60L
        return when {
            h > 0 -> String.format(Locale.US, "%dh %02dm", h, m)
            m > 0 -> String.format(Locale.US, "%dm %02ds", m, s)
            else -> "${s}s"
        }
    }

    companion object {
        private const val HOUR_MS = 3_600_000L
        private const val SEVEN_DAYS = 7L * 24L * HOUR_MS
        private const val THIRTY_DAYS = 30L * 24L * HOUR_MS
    }
}
