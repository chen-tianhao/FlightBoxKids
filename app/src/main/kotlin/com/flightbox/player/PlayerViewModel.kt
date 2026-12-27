package com.flightbox.player

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.flightbox.data.VideoItem
import com.flightbox.data.VideoStats
import com.flightbox.data.VideoStatsStore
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
 * Stats tracking: every thumbnail tap that switches videos bumps its
 * click count. Every play session (one video played from
 * [loadCurrent] to user-switch or natural end) contributes its
 * duration to the video's [VideoStats]. These stats back the
 * [SortMode.CLICKS] and [SortMode.DURATION] sort modes.
 */
class PlayerViewModel(application: Application) : AndroidViewModel(application) {

    private val statsStore = VideoStatsStore(application)

    private val _videos = MutableStateFlow<List<VideoItem>>(emptyList())
    val videos: StateFlow<List<VideoItem>> = _videos.asStateFlow()

    private val _currentIndex = MutableStateFlow(0)
    val currentIndex: StateFlow<Int> = _currentIndex.asStateFlow()

    private val _stats = MutableStateFlow(statsStore.load())
    val stats: StateFlow<Map<String, VideoStats>> = _stats.asStateFlow()

    /** Always starts at [SortMode.RANDOM]; not persisted. */
    private val _sortMode = MutableStateFlow(SortMode.RANDOM)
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
     * whenever any of the four inputs changes; the activity rebuilds
     * the adapter on every emission.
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

    /** Filename the current play session was started for; null before first load. */
    private var sessionVideoFilename: String? = null

    /** Player position when the current play session started. */
    private var sessionStartPosition: Long = 0L

    init {
        // Record the session whenever a video reaches its end naturally.
        player.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    recordCurrentSession()
                    // Do not remember the very end as a resume position:
                    // otherwise switching back would seek to the end and
                    // immediately end again (video could never be replayed).
                    positions[_currentIndex.value] = 0L
                    _ended.value = true
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                _playbackError.value = true
            }
        })
    }

    fun setVideos(list: List<VideoItem>) {
        _videos.value = list
        _currentIndex.value = 0
        _currentVideo.value = list.getOrNull(0)
        positions.clear()
        _ended.value = false
        _playbackError.value = false
    }

    /**
     * Switch to the video whose URI matches [uri]. Idempotent.
     * Records a click on the destination thumbnail for [SortMode.CLICKS].
     */
    fun selectVideo(uri: Uri) {
        val max = (_videos.value.size - 1).coerceAtLeast(0)
        val targetIdx = _videos.value.indexOfFirst { it.uri == uri }
        if (targetIdx < 0) return
        val safe = targetIdx.coerceIn(0, max)
        if (safe == _currentIndex.value) return
        val target = _videos.value.getOrNull(safe)
        if (target != null) {
            val updated = statsStore.recordClick(_stats.value, target.displayName)
            _stats.value = updated
        }
        positions[_currentIndex.value] =
            if (_ended.value || _playbackError.value) 0L else player.currentPosition
        _currentIndex.value = safe
        _currentVideo.value = target
        loadCurrent()
    }

    /**
     * Load the video at [currentIndex] into the player and start
     * playing from the saved position (or 0). Records the previous
     * play session before switching unless that session has already
     * been recorded at its natural end or failed with an error.
     */
    fun loadCurrent(recordPrevious: Boolean = true) {
        val item = _videos.value.getOrNull(_currentIndex.value) ?: return
        if (recordPrevious && !_ended.value && !_playbackError.value) {
            recordCurrentSession()
        }
        _ended.value = false
        _playbackError.value = false
        player.stop()
        player.setMediaItem(MediaItem.fromUri(item.uri))
        val resume = positions[_currentIndex.value] ?: 0L
        if (resume > 0L) player.seekTo(resume)
        player.prepare()
        player.play()
        sessionVideoFilename = item.displayName
        sessionStartPosition = if (resume > 0L) resume else 0L
    }

    /**
     * Replay the current video from the beginning after it ended.
     */
    fun replay() {
        if (_videos.value.isEmpty()) return
        _ended.value = false
        val idx = _currentIndex.value
        positions[idx] = 0L
        sessionVideoFilename = _videos.value.getOrNull(idx)?.displayName
        sessionStartPosition = 0L
        player.seekTo(0L)
        player.play()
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
            loadCurrent(recordPrevious = false)
            return
        }
        positions[_currentIndex.value] = if (_ended.value) 0L else player.currentPosition
        _currentIndex.value = next
        _currentVideo.value = list[next]
        loadCurrent()
    }

    fun pause() { player.playWhenReady = false }
    fun resume() { player.playWhenReady = true }

    fun currentVideo(): VideoItem? = _videos.value.getOrNull(_currentIndex.value)

    fun positionFor(index: Int): Long = positions[index] ?: 0L

    fun persistCurrentPosition() {
        if (_videos.value.isNotEmpty() && !_ended.value) {
            positions[_currentIndex.value] = player.currentPosition
        }
    }

    /** Cycle to the next sort mode. No persistence. */
    fun cycleSortMode() {
        _sortMode.value = _sortMode.value.next()
    }

    private fun recordCurrentSession() {
        val name = sessionVideoFilename ?: return
        val dur = (player.currentPosition - sessionStartPosition).coerceAtLeast(0L)
        if (dur <= 0L) return
        val updated = statsStore.recordPlaySession(_stats.value, name, dur)
        _stats.value = updated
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
                compareByDescending<VideoItem> { stats[it.displayName]?.clickCount ?: 0 }
                    .thenBy { rankOf(it) }
            )
            SortMode.DURATION -> videos.sortedWith(
                compareByDescending<VideoItem> { stats[it.displayName]?.avgSessionMs ?: 0L }
                    .thenBy { rankOf(it) }
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        recordCurrentSession()
        player.release()
    }
}