package com.flightbox.player

import android.app.Application
import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.flightbox.R
import com.flightbox.data.AppSettings
import com.flightbox.data.StatsEvent
import com.flightbox.data.StatsEventStore
import com.flightbox.data.StatsProjection
import com.flightbox.data.VideoItem
import com.flightbox.data.VideoStats
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlin.random.Random

/**
 * Three sort modes for the thumbnail strip. Cycled by the top-right
 * sort button on the player screen; never persisted — every fresh
 * entry to the player lands on [RANDOM].
 */
enum class SortMode {
    RANDOM,
    CLICKS,
    DURATION;

    fun next(): SortMode = when (this) {
        RANDOM -> CLICKS
        CLICKS -> DURATION
        DURATION -> RANDOM
    }
}

/**
 * Combined state the strip needs to render: videos in display order,
 * the active sort mode, the stats map, and the currently-playing
 * video (so the highlight can follow it across re-sorts).
 */
data class StripState(
    val videos: List<VideoItem>,
    val sortMode: SortMode,
    val stats: Map<String, VideoStats>,
    val currentVideo: VideoItem?
)

/**
 * State owner for the FlightBox player.
 *
 * Position memory: per-video last-known pause position is remembered
 * so that switching back resumes correctly.
 *
 * Statistics (only when `R.bool.stats_enabled` is true — the three
 * single-theme flavors turn it off):
 *  - `shown` once per list load for every video (appearance chance);
 *  - `pick` when the child taps another thumbnail;
 *  - `view` when one watching segment ends (switch, natural end,
 *    leaving the foreground via onStop, or exit). While playing, the
 *    progress tick accumulates watched time with an elapsed-aware
 *    threshold so seeks and clock jitter neither inflate nor wipe it.
 *
 * The event log is the single source of truth; the [VideoStats] map
 * that drives CLICKS / DURATION sorting is derived from it.
 */
class PlayerViewModel(application: Application) : AndroidViewModel(application) {

    private val statsEnabled: Boolean =
        application.resources.getBoolean(R.bool.stats_enabled)

    private val eventStore = StatsEventStore(application)

    private val appSettings = AppSettings(application)

    private val _videos = MutableStateFlow<List<VideoItem>>(emptyList())
    val videos: StateFlow<List<VideoItem>> = _videos.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _stats = MutableStateFlow(
        if (statsEnabled) StatsProjection.playerStats(eventStore.readAll()) else emptyMap()
    )
    val stats: StateFlow<Map<String, VideoStats>> = _stats.asStateFlow()

    /** Sort order comes from Settings (defaults to [SortMode.RANDOM]). */
    private val _sortMode = MutableStateFlow(parseSortMode(appSettings.sortMode))
    val sortMode: StateFlow<SortMode> = _sortMode.asStateFlow()

    private val _currentVideo = MutableStateFlow<VideoItem?>(null)
    val currentVideoFlow: StateFlow<VideoItem?> = _currentVideo.asStateFlow()

    /** True after the current video reached its natural end (end overlay). */
    private val _ended = MutableStateFlow(false)
    val ended: StateFlow<Boolean> = _ended.asStateFlow()

    /** True when the player reported an error for the current media item. */
    private val _playbackError = MutableStateFlow(false)
    val playbackError: StateFlow<Boolean> = _playbackError.asStateFlow()

    /**
     * Single combined flow for everything the strip needs. Updates
     * whenever any of the four inputs changes.
     */
    val stripState: StateFlow<StripState> =
        combine(_videos, _sortMode, _stats, _currentVideo) { videos, mode, stats, current ->
            StripState(
                videos = sortVideos(videos, mode, stats),
                sortMode = mode,
                stats = stats,
                currentVideo = current
            )
        }.stateIn(
            viewModelScope,
            SharingStarted.Eagerly,
            StripState(emptyList(), SortMode.RANDOM, emptyMap(), null)
        )

    /** One ExoPlayer; the activity attaches it to the top-area PlayerView. */
    val player: ExoPlayer = ExoPlayer.Builder(application).build().also {
        it.repeatMode = Player.REPEAT_MODE_OFF
    }

    /** Per-video last-known position (ms). Switch back to a video and resume. */
    private val positions = mutableMapOf<Int, Long>()

    // ----- current viewing segment (one "view" event) -------------------------
    private var sessionOpen: Boolean = false
    private var sessionKey: String? = null
    private var sessionCategory: String = ""
    private var sessionDurationMs: Long = -1L
    private var sessionStartMs: Long = 0L
    private var sessionWatchedMs: Long = 0L
    private var sessionLastPosMs: Long = 0L
    private var sessionLastTickAt: Long = 0L

    private var shownRecorded: Boolean = false

    init {
        // Record the session whenever a video reaches its end naturally.
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    closeSession(endedByState = true)
                    // Do not remember the very end as a resume position:
                    // otherwise switching back would seek to the end and
                    // immediately end again (video could never be replayed).
                    positions[_currentIndex.value] = 0L
                    _ended.value = true
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                closeSession(endedByState = false)
                _playbackError.value = true
            }
        })
    }

    fun setVideos(list: List<VideoItem>) {
        _videos.value = list
        positions.clear()
        _ended.value = false
        _playbackError.value = false
        shownRecorded = false
        // Default to the first video of the displayed order: with the
        // default RANDOM sort that is the first entry of the hourly
        // shuffle, shown leftmost in the rail.
        val first = sortVideos(list, _sortMode.value, _stats.value).firstOrNull()
        val startIndex = if (first == null) 0 else list.indexOf(first).coerceAtLeast(0)
        _currentIndex.value = startIndex
        _currentVideo.value = list.getOrNull(startIndex)
    }

    /**
     * Record one `shown` event per video, once per player entry.
     * Called by the activity once the list is ready.
     */
    fun recordShownIfNeeded() {
        if (!statsEnabled || shownRecorded) return
        val list = _videos.value
        if (list.isEmpty()) return
        shownRecorded = true
        val now = System.currentTimeMillis()
        eventStore.appendAll(list.map { v ->
            StatsEvent.shown(now, v.relativePath, v.category)
        })
    }

    /**
     * Switch to the video whose URI matches [uri]. Idempotent.
     * Records a `pick` event for the destination thumbnail.
     */
    fun selectVideo(uri: Uri) {
        val max = (_videos.value.size - 1).coerceAtLeast(0)
        val targetIdx = _videos.value.indexOfFirst { it.uri == uri }
        if (targetIdx < 0) return
        val safe = targetIdx.coerceIn(0, max)
        if (safe == _currentIndex.value) return
        val target = _videos.value.getOrNull(safe)
        // Close the previous watching segment first so the log reads
        // view (old video) followed by pick (new video).
        closeSession(endedByState = false)
        if (target != null) {
            recordPick(target)
        }
        positions[_currentIndex.value] =
            if (_ended.value || _playbackError.value) 0L else player.currentPosition
        _currentIndex.value = safe
        _currentVideo.value = target
        loadCurrent()
    }

    /**
     * Load the video at [currentIndex] into the player and start
     * playing from the saved position (or 0). Closes the previous
     * watching segment (if still open) and opens a new one.
     */
    fun loadCurrent() {
        val item = _videos.value.getOrNull(_currentIndex.value) ?: return
        closeSession(endedByState = false)
        _ended.value = false
        _playbackError.value = false
        player.stop()
        player.setMediaItem(MediaItem.fromUri(item.uri))
        val resumePos = positions[_currentIndex.value] ?: 0L
        if (resumePos > 0L) player.seekTo(resumePos)
        player.prepare()
        player.play()
        openSession(item, if (resumePos > 0L) resumePos else 0L)
    }

    /**
     * Replay the current video from the beginning after it ended.
     */
    fun replay() {
        val idx = _currentIndex.value
        val item = _videos.value.getOrNull(idx) ?: return
        _ended.value = false
        positions[idx] = 0L
        closeSession(endedByState = false)
        player.seekTo(0L)
        player.play()
        openSession(item, 0L)
    }

    /**
     * Switch to the next video in the current list without counting
     * it as a thumbnail click. With a single video this reloads it
     * (used as "try again" after an error and as replay at the end).
     */
    fun selectNext() {
        val list = _videos.value
        if (list.isEmpty()) return
        val next = (_currentIndex.value + 1) % list.size
        if (next == _currentIndex.value) {
            positions[_currentIndex.value] = 0L
            loadCurrent()
            return
        }
        positions[_currentIndex.value] =
            if (_ended.value || _playbackError.value) 0L else player.currentPosition
        _currentIndex.value = next
        _currentVideo.value = list[next]
        loadCurrent()
    }

    /**
     * Called from the activity's progress polling loop. Accumulates
     * watched time only while actually playing and only for
     * plausible forward steps; seeks and long jank gaps are excluded.
     */
    fun onProgressTick(positionMs: Long, playing: Boolean) {
        val now = SystemClock.elapsedRealtime()
        if (sessionOpen) {
            if (playing) {
                val delta = positionMs - sessionLastPosMs
                val elapsed = (now - sessionLastTickAt).coerceAtLeast(0L)
                val allow = maxOf(WATCH_STEP_FLOOR_MS, elapsed + WATCH_STEP_SLACK_MS)
                if (delta in 1..allow) {
                    sessionWatchedMs += delta
                    if (sessionDurationMs > 0L && sessionWatchedMs > sessionDurationMs) {
                        sessionWatchedMs = sessionDurationMs
                    }
                }
            }
            sessionLastPosMs = positionMs
            sessionLastTickAt = now
        }
    }

    /** Called from the activity's onStop: leaving the screen closes the view. */
    fun onActivityStopped() {
        closeSession(endedByState = false)
    }

    fun pause() {
        player.playWhenReady = false
    }

    /**
     * Called from onResume. Resumes playback and, if the previous
     * segment was closed by leaving the foreground, starts a new
     * watching segment at the resumed position.
     */
    fun resume() {
        player.playWhenReady = true
        if (!_ended.value && !_playbackError.value) {
            val item = currentVideo()
            if (item != null && !sessionOpen) {
                openSession(item, player.currentPosition.coerceAtLeast(0L))
            }
        }
    }

    fun currentVideo(): VideoItem? = _videos.value.getOrNull(_currentIndex.value)

    fun positionFor(index: Int): Long = positions[index] ?: 0L

    fun persistCurrentPosition() {
        if (_videos.value.isNotEmpty() && !_ended.value) {
            positions[_currentIndex.value] = player.currentPosition
        }
    }

    /**
     * Re-read the sort order from Settings (called when the player comes
     * back to the foreground after the Settings page closed).
     */
    fun syncSortModeFromSettings() {
        val mode = parseSortMode(appSettings.sortMode)
        if (_sortMode.value != mode) {
            _sortMode.value = mode
        }
    }

    private fun openSession(item: VideoItem, startPosMs: Long) {
        if (!statsEnabled) return
        val start = startPosMs.coerceAtLeast(0L)
        sessionOpen = true
        sessionKey = item.relativePath
        sessionCategory = item.category
        sessionDurationMs = item.durationMs
        sessionStartMs = start
        sessionWatchedMs = 0L
        sessionLastPosMs = start
        sessionLastTickAt = SystemClock.elapsedRealtime()
    }

    private fun closeSession(endedByState: Boolean) {
        if (!sessionOpen) return
        sessionOpen = false
        if (!statsEnabled) return
        val key = sessionKey ?: return
        val endPos = player.currentPosition.coerceAtLeast(0L)
        var watched = sessionWatchedMs
        if (sessionDurationMs > 0L) watched = watched.coerceAtMost(sessionDurationMs)
        if (watched <= 0L) return
        val completed = endedByState ||
            (sessionDurationMs > 0L && endPos >= sessionDurationMs - END_TOLERANCE_MS)
        eventStore.append(
            StatsEvent.view(
                ts = System.currentTimeMillis(),
                key = key,
                category = sessionCategory,
                durMs = sessionDurationMs,
                startMs = sessionStartMs,
                endMs = endPos,
                watchedMs = watched,
                completed = completed
            )
        )
        _stats.value = StatsProjection.withView(_stats.value, key, watched)
    }

    private fun recordPick(item: VideoItem) {
        if (!statsEnabled) return
        eventStore.append(
            StatsEvent.pick(System.currentTimeMillis(), item.relativePath, item.category)
        )
        _stats.value = StatsProjection.withPick(_stats.value, item.relativePath)
    }

    /**
     * Compute the display order. Mode-1 (RANDOM) is computed first
     * with an hour-stable seed; Modes 2 and 3 fall back to it as the
     * tie-breaker so newly-discovered videos (no stats yet) get a
     * stable order rather than sorted-by-identity.
     */
    private fun sortVideos(
        videos: List<VideoItem>,
        mode: SortMode,
        stats: Map<String, VideoStats>
    ): List<VideoItem> {
        if (videos.isEmpty()) return videos
        val seed = (System.currentTimeMillis() / 1000L / 3600L).toInt()
        val mode1 = videos.shuffled(Random(seed))
        val rankByVideo = mode1.withIndex().associate { (i, v) -> v to i }
        val rankOf: (VideoItem) -> Int = { v -> rankByVideo[v] ?: Int.MAX_VALUE }
        return when (mode) {
            SortMode.RANDOM -> mode1
            SortMode.CLICKS -> videos.sortedWith(
                compareByDescending<VideoItem> { stats[it.relativePath]?.clickCount ?: 0 }
                    .thenBy { rankOf(it) }
            )
            SortMode.DURATION -> videos.sortedWith(
                compareByDescending<VideoItem> { stats[it.relativePath]?.avgSessionMs ?: 0L }
                    .thenBy { rankOf(it) }
            )
        }
    }

    override fun onCleared() {
        closeSession(endedByState = false)
        player.release()
        super.onCleared()
    }

    companion object {
        /** Minimum allowed per-tick position step (ms). */
        private const val WATCH_STEP_FLOOR_MS = 750L
        /** Extra slack added to the measured tick interval (ms). */
        private const val WATCH_STEP_SLACK_MS = 500L
        /** endPos within this many ms of duration counts as completed. */
        private const val END_TOLERANCE_MS = 1_000L

        private fun parseSortMode(raw: String?): SortMode = try {
            SortMode.valueOf(raw ?: SortMode.RANDOM.name)
        } catch (_: Exception) {
            SortMode.RANDOM
        }
    }
}
