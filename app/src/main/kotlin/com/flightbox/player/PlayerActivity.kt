package com.flightbox.player

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.View
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.viewModels
import androidx.appcompat.app.AppCompatActivity
import androidx.core.net.toUri
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.ui.TimeBar

import androidx.recyclerview.widget.LinearLayoutManager
import com.flightbox.FlightBoxApp
import com.flightbox.R
import com.flightbox.data.VideoItem
import com.flightbox.data.VideoScanner
import com.flightbox.databinding.ActivityPlayerBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Player - LANDSCAPE ONLY.
 *
 * The activity is locked to landscape by AndroidManifest. The screen
 * is split into a top 2/3 player area and a bottom 1/3 thumbnail
 * strip. The strip:
 *  - Is visible by default.
 *  - Toggles to hidden when the child taps the top 2/3 area, and
 *    toggles back to visible on a subsequent tap.
 *  - Auto-hides 5 seconds after the last touch anywhere on the
 *    screen.
 *
 * Tapping the top 2/3 also surfaces a controls overlay (play/pause
 * button + draggable progress bar) over the video. The overlay
 * shares its show/hide state with the bottom strip: tapping reveals
 * both; the 5-second timer hides both.
 *
 * The bottom strip is a horizontal carousel of 4:3 thumbnails.
 * Swiping the strip scrolls the carousel freely; tapping a
 * thumbnail is what actually switches videos. The back button
 * (top-left of the strip) is the only way to leave the player; the
 * system back key does the same.
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private val viewModel: PlayerViewModel by viewModels()

    private var scanJob: Job? = null
    private var autoHideJob: Job? = null
    private var progressJob: Job? = null

    /** Show/hide state shared by the bottom strip and the controls overlay. */
    private var stripVisible: Boolean = true

    /**
     * Reflects [Player.isPlaying] on the play/pause icon. Stored as
     * a field so [onDestroy] can remove it cleanly across config
     * changes (no listener accumulation on the long-lived player).
     */
    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayPauseIcon(isPlaying)
        }
    }

    /**
     * DefaultTimeBar does not seek on its own: the app is expected
     * to forward drag positions to the player. We preview during
     * the drag (onScrubMove) and confirm on release (onScrubStop).
     */
    private val scrubListener = object : TimeBar.OnScrubListener {
        override fun onScrubStart(timeBar: TimeBar, position: Long) {}
        override fun onScrubMove(timeBar: TimeBar, position: Long) {
            viewModel.player.seekTo(position)
        }
        override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
            if (!canceled) {
                viewModel.player.seekTo(position)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        // Always landscape. The manifest already locks it; this is a
        // belt-and-braces measure against weird OEM launch behaviours.
        enterImmersiveMode()

        // Top 2/3 tap - toggle the strip + the controls overlay
        // (they share state).
        binding.topArea.setOnClickListener { toggleStrip() }

        // Back button (top-left of the strip) - leave the player.
        binding.backButton.setOnClickListener { finish() }

        // Play/pause on the controls overlay - toggle playWhenReady.
        binding.playPauseButton.setOnClickListener {
            val p = viewModel.player
            p.playWhenReady = !p.playWhenReady
        }

        // System back also leaves.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finish()
        })

        // Any touch on a UI surface resets the auto-hide timer.
        // We listen on DOWN and MOVE so a long drag on the progress
        // bar keeps the overlay visible while the user is interacting.
        val touchListenerTouchResetter = View.OnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN ||
                ev.actionMasked == MotionEvent.ACTION_MOVE) {
                scheduleAutoHide()
            }
            false
        }
        binding.topArea.setOnTouchListener(touchListenerTouchResetter)
        binding.stripContainer.setOnTouchListener(touchListenerTouchResetter)
        binding.thumbPager.setOnTouchListener(touchListenerTouchResetter)
        binding.progressBar.setOnTouchListener(touchListenerTouchResetter)

        // Reflect isPlaying state on the play/pause icon.
        viewModel.player.addListener(playerListener)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.currentIndex.collect { index ->
                    updateTitle(index)
                    (binding.thumbPager.adapter as? ThumbnailStripAdapter)
                        ?.setSelectedIndex(index)
                    if (stripVisible) {
                        binding.thumbPager.smoothScrollToPosition(index)
                    }
                }
            }
        }

        if (viewModel.videos.value.isEmpty()) {
            loadVideosOrScan()
        } else {
            setupStrip()
        }
    }

    private fun loadVideosOrScan() {
        val cached = FlightBoxApp.videoCache
        FlightBoxApp.videoCache = null
        if (!cached.isNullOrEmpty()) {
            viewModel.setVideos(cached)
            setupStrip()
            return
        }
        @Suppress("DEPRECATION")
        val extras = intent.getParcelableArrayListExtra<VideoItem>(EXTRA_VIDEOS)
        if (!extras.isNullOrEmpty()) {
            viewModel.setVideos(extras)
            setupStrip()
            return
        }
        val treeUriString = intent.getStringExtra(EXTRA_TREE_URI)
        if (treeUriString == null) { finish(); return }
        val treeUri = treeUriString.toUri()
        scanJob = lifecycleScope.launch {
            val scanned = VideoScanner(this@PlayerActivity).scan(treeUri)
            if (scanned.isEmpty()) {
                Toast.makeText(
                    this@PlayerActivity,
                    R.string.player_no_videos,
                    Toast.LENGTH_LONG
                ).show()
                finish()
                return@launch
            }
            viewModel.setVideos(scanned)
            setupStrip()
        }
    }

    /**
     * Wire up the bottom strip (RecyclerView + adapter + tap routing)
     * and the controls overlay (draggable progress bar + play/pause).
     * Called once per video-list load; safe to call again on
     * configuration changes because listeners are removed in
     * [onDestroy].
     */
    private fun setupStrip() {
        val videos = viewModel.videos.value
        binding.playerView.player = viewModel.player
        binding.thumbPager.layoutManager = LinearLayoutManager(
            this, LinearLayoutManager.HORIZONTAL, false
        )
        binding.thumbPager.adapter = ThumbnailStripAdapter(this, videos) { position ->
            // Tap a thumbnail - switch to that video.
            if (position != viewModel.currentIndex.value) {
                viewModel.selectIndex(position)
            } else {
                showStrip()
            }
        }
        binding.thumbPager.scrollToPosition(viewModel.currentIndex.value)

        // Wire up the controls overlay: time bar driven by the same
        // ExoPlayer instance that PlayerView is rendering; play/pause
        // icon mirrors the current playback state.
        binding.progressBar.addListener(scrubListener)
        startProgressUpdates()
        updatePlayPauseIcon(viewModel.player.isPlaying)

        viewModel.loadCurrent()
        updateTitle(viewModel.currentIndex.value)
        showStrip()
    }

    /**
     * Drive the time bar by polling the ExoPlayer position. In Media3
     * 1.4.1, DefaultTimeBar has no `setPlayer` method; the app is
     * responsible for pushing position / duration / buffered updates.
     * We honour the bar's own [TimeBar.getPreferredUpdateDelay] for
     * redraw cadence and clamp to a sane range so the loop stays
     * responsive when the duration is still unknown.
     */
    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (isActive) {
                val p = viewModel.player
                binding.progressBar.setDuration(p.duration.coerceAtLeast(0L))
                binding.progressBar.setPosition(p.currentPosition.coerceAtLeast(0L))
                binding.progressBar.setBufferedPosition(p.bufferedPosition.coerceAtLeast(0L))
                binding.timeText.text = formatMmSs(p.currentPosition) + " / " + formatMmSs(p.duration)
                val next = binding.progressBar.preferredUpdateDelay.coerceIn(16L, 250L)
                delay(next)
            }
        }
    }

    private fun stopProgressUpdates() {
        progressJob?.cancel()
        progressJob = null
    }
    /**
     * Format a duration in milliseconds as `mm:ss` for clips under an
     * hour, and `mmm:ss` for longer videos (e.g. a 65 min video
     * becomes "065:23"). Padding the minute field keeps the text
     * width stable as the video plays.
     */
    private fun formatMmSs(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0L)
        val totalMin = totalSec / 60
        val s = totalSec % 60
        return if (totalMin >= 60) {
            String.format("%03d:%02d", totalMin, s)
        } else {
            String.format("%02d:%02d", totalMin, s)
        }
    }

    private fun updateTitle(index: Int) {
        val video = viewModel.videos.value.getOrNull(index) ?: return
        binding.titleOverlay.text = video.displayName
    }

    /**
     * Show "pause" when the player is actively rendering frames;
     * show "play" otherwise. The icon mirrors what tapping will do.
     */
    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        binding.playPauseButton.setImageResource(
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
    }

    // ----- strip + controls visibility --------------------------------------

    private fun toggleStrip() {
        if (stripVisible) hideStrip() else showStrip()
    }

    private fun showStrip() {
        if (!stripVisible) {
            binding.stripContainer.visibility = View.VISIBLE
            binding.controlsOverlay.visibility = View.VISIBLE
            stripVisible = true
        }
        scheduleAutoHide()
    }

    private fun hideStrip() {
        if (stripVisible) {
            binding.stripContainer.visibility = View.GONE
            binding.controlsOverlay.visibility = View.GONE
            stripVisible = false
        }
        autoHideJob?.cancel()
        autoHideJob = null
    }

    /**
     * (Re)start the 5-second auto-hide timer. Any touch anywhere on
     * the screen resets it; if no touch happens within 5 seconds, the
     * strip and the controls overlay are hidden together so the top
     * video gets the full screen.
     */
    private fun scheduleAutoHide() {
        autoHideJob?.cancel()
        autoHideJob = lifecycleScope.launch {
            delay(AUTO_HIDE_DELAY_MS)
            if (stripVisible) {
                binding.stripContainer.visibility = View.GONE
                binding.controlsOverlay.visibility = View.GONE
                stripVisible = false
            }
        }
    }

    // ----- lifecycle --------------------------------------------------------

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersiveMode()
    }

    override fun onPause() {
        super.onPause()
        autoHideJob?.cancel()
        viewModel.persistCurrentPosition()
        viewModel.pause()
    }

    override fun onResume() {
        super.onResume()
        if (viewModel.videos.value.isNotEmpty()) {
            viewModel.resume()
        }
        // If the strip was visible when we paused, keep it visible
        // (and restart the auto-hide timer). If it was hidden, leave
        // it hidden so the user comes back to full-screen.
        if (stripVisible) scheduleAutoHide()
    }

    override fun onDestroy() {
        super.onDestroy()
        // Detach listeners so a configuration change does not leak
        // them onto the long-lived player.
        viewModel.player.removeListener(playerListener)
        binding.progressBar.removeListener(scrubListener)
        stopProgressUpdates()
        scanJob?.cancel()
        autoHideJob?.cancel()
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    companion object {
        private const val EXTRA_TREE_URI = "extra_tree_uri"
        private const val EXTRA_VIDEOS = "extra_videos"
        private const val AUTO_HIDE_DELAY_MS = 5_000L

        fun start(context: Context, treeUri: Uri, videos: List<VideoItem> = emptyList()) {
            val intent = Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_TREE_URI, treeUri.toString())
                if (videos.isNotEmpty()) {
                    putParcelableArrayListExtra(EXTRA_VIDEOS, ArrayList(videos))
                }
            }
            context.startActivity(intent)
        }
    }
}