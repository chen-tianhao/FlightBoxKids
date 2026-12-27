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
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.media3.common.Player
import androidx.media3.ui.TimeBar
import androidx.media3.ui.TimeBar.OnScrubListener
import androidx.recyclerview.widget.LinearLayoutManager
import com.flightbox.FlightBoxApp
import com.flightbox.MainActivity
import com.flightbox.R
import com.flightbox.data.VideoItem
import com.flightbox.data.VideoScanner
import com.flightbox.databinding.ActivityPlayerBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Player - LANDSCAPE ONLY (Plan B: full-screen video + overlay chrome).
 *
 * Layout: the video fills the whole landscape screen (16:9 content is
 * letterboxed by "fit"). Tapping anywhere on the video toggles the
 * chrome layer: a large center play/pause button, back (top-left),
 * sort (top-right), title pill, and a bottom gradient layer holding
 * the transport row and the horizontal thumbnail rail.
 *
 * Chrome auto-hides after 5 seconds while playing. When paused, ended
 * or in an error state the chrome stays put; the end state shows an
 * "All done!" overlay with Watch again / Next, and playback errors
 * show a retry/back overlay instead of a black screen.
 *
 * The top-right button opens Settings (sort order lives there now and
 * is persisted in AppSettings).
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private val viewModel: PlayerViewModel by viewModels()

    private var scanJob: Job? = null
    private var autoHideJob: Job? = null
    private var progressJob: Job? = null

    /** True while the chrome layer (center button, top buttons, bottom rail) is visible. */
    private var chromeVisible: Boolean = false

    /** Incremented on each show/hide so stale end-actions cannot hide freshly shown chrome. */
    private var chromeAnimSeq: Int = 0

    /** True while the user is actively dragging the progress bar. */
    private var isScrubbing: Boolean = false

    /** Last sort mode rendered, to detect sort changes vs current-video changes. */
    private var previousSortMode: SortMode? = null

    /** Last highlighted video URI, to detect selection changes. */
    private var previousCurrentUri: Uri? = null

    /**
     * Set when the current-video change came from a thumbnail tap: the
     * tapped card is already on screen, so the rail must not scroll.
     */
    private var keepRailOnNextSelect: Boolean = false

    private lateinit var stripAdapter: ThumbnailStripAdapter

    private val playerListener = object : Player.Listener {
        override fun onIsPlayingChanged(isPlaying: Boolean) {
            updatePlayPauseIcon(isPlaying)
            if (isPlaying && chromeVisible) {
                scheduleAutoHide()
            } else if (!isPlaying) {
                autoHideJob?.cancel()
            }
        }
    }

    private val scrubListener = object : OnScrubListener {
        override fun onScrubStart(timeBar: TimeBar, position: Long) {
            isScrubbing = true
            autoHideJob?.cancel()
        }

        override fun onScrubMove(timeBar: TimeBar, position: Long) {
            viewModel.player.seekTo(position)
        }

        override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
            isScrubbing = false
            if (!canceled) {
                viewModel.player.seekTo(position)
            }
            scheduleAutoHide()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityPlayerBinding.inflate(layoutInflater)
        setContentView(binding.root)

        enterImmersiveMode()

        stripAdapter = ThumbnailStripAdapter(this) { clickedVideo ->
            val currentUri = viewModel.currentVideoFlow.value?.uri
            if (clickedVideo.uri != currentUri) {
                keepRailOnNextSelect = true
                viewModel.selectVideo(clickedVideo.uri)
            }
            showChrome()
        }

        // Tap anywhere on the video toggles chrome.
        binding.tapLayer.setOnClickListener { toggleChrome() }

        // Back button (top-left) - leave the player.
        binding.backButton.setOnClickListener { finish() }

        // Settings button (top-right) - opens the Settings page on top of
        // the player (sort order, language, folder, parent stats live there).
        binding.settingsButton.setOnClickListener {
            startActivity(
                Intent(this, MainActivity::class.java)
                    .putExtra(MainActivity.EXTRA_FROM_PLAYER, true)
            )
        }

        // Play/pause via center button or transport button.
        binding.centerButton.setOnClickListener { togglePlayPause() }
        binding.playPauseButton.setOnClickListener { togglePlayPause() }

        // End overlay actions.
        binding.replayButton.setOnClickListener {
            viewModel.replay()
            showChrome()
        }
        binding.nextButton.setOnClickListener {
            viewModel.selectNext()
            showChrome()
        }

        // Error overlay actions.
        binding.errorNextButton.setOnClickListener {
            viewModel.selectNext()
            showChrome()
        }
        binding.errorBackButton.setOnClickListener { finish() }

        // System back also leaves.
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() = finish()
        })

        // Any touch on interactive chrome surfaces resets the auto-hide timer.
        val touchResetter = View.OnTouchListener { _, ev ->
            if (ev.actionMasked == MotionEvent.ACTION_DOWN && chromeVisible) {
                scheduleAutoHide()
            }
            false
        }
        binding.progressBar.setOnTouchListener(touchResetter)
        binding.thumbPager.setOnTouchListener(touchResetter)

        viewModel.player.addListener(playerListener)

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { viewModel.stripState.collect { state -> renderStrip(state) } }
                launch { viewModel.ended.collect { ended -> onEndedChanged(ended) } }
                launch { viewModel.playbackError.collect { error -> onErrorChanged(error) } }
            }
        }

        if (viewModel.videos.value.isEmpty()) {
            loadVideosOrScan()
        } else {
            setupStrip()
        }
    }

    // ----- strip rendering --------------------------------------------------

    private fun renderStrip(state: StripState) {
        if (state.videos.isEmpty() || state.currentVideo == null) return

        stripAdapter.submit(
            state.videos,
            state.sortMode,
            state.stats,
            state.currentVideo?.uri
        )

        val sortChanged = previousSortMode != null && previousSortMode != state.sortMode
        val currentChanged = previousCurrentUri != state.currentVideo?.uri
        if (currentChanged) updateTitle(state.currentVideo)
        val targetPos = if (sortChanged) {
            0
        } else {
            state.videos.indexOf(state.currentVideo).coerceAtLeast(0)
        }
        val lm = binding.thumbPager.layoutManager as? LinearLayoutManager
        when {
            previousSortMode == null -> {
                keepRailOnNextSelect = false
                lm?.scrollToPositionWithOffset(targetPos, 0)
            }
            sortChanged -> {
                keepRailOnNextSelect = false
                lm?.scrollToPositionWithOffset(0, 0)
            }
            currentChanged && keepRailOnNextSelect -> {
                // Thumbnail tap: the card is already visible; keep the rail still.
                keepRailOnNextSelect = false
            }
            currentChanged -> {
                // Next / error-skip: bring the new current card into view,
                // aligned to the start where the list end allows it.
                keepRailOnNextSelect = false
                lm?.scrollToPositionWithOffset(targetPos, 0)
            }
        }
        previousSortMode = state.sortMode
        previousCurrentUri = state.currentVideo?.uri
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
     * Attach the player and rail, start playback, render the first
     * state and reveal the chrome once without animation.
     */
    private fun setupStrip() {
        binding.playerView.player = viewModel.player
        if (binding.thumbPager.adapter == null) {
            binding.thumbPager.layoutManager = LinearLayoutManager(
                this, LinearLayoutManager.HORIZONTAL, false
            )
            binding.thumbPager.adapter = stripAdapter
        }
        binding.progressBar.addListener(scrubListener)
        updatePlayPauseIcon(viewModel.player.isPlaying)
        startProgressUpdates()
        viewModel.loadCurrent()
        viewModel.recordShownIfNeeded()
        updateTitle(viewModel.currentVideo())
        showChrome(animate = false)
    }

    private fun updateTitle(video: VideoItem?) {
        if (video != null) binding.titleOverlay.text = video.displayName
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        val res = if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        binding.playPauseButton.setImageResource(res)
        binding.centerButton.setImageResource(res)
    }

    // ----- chrome visibility / animations -------------------------------------

    private fun togglePlayPause() {
        val p = viewModel.player
        if (p.playbackState == Player.STATE_ENDED) {
            viewModel.replay()
            showChrome()
            return
        }
        p.playWhenReady = !p.playWhenReady
        if (p.playWhenReady) {
            showChrome()
        } else {
            // Keep the chrome visible while paused so the child can resume.
            autoHideJob?.cancel()
            showChrome()
        }
    }

    private fun toggleChrome() {
        if (viewModel.ended.value || viewModel.playbackError.value) return
        if (chromeVisible) hideChrome() else showChrome()
    }

    private fun showChrome(animate: Boolean = true) {
        if (viewModel.ended.value || viewModel.playbackError.value) return
        val wasVisible = chromeVisible
        chromeVisible = true
        chromeAnimSeq++
        binding.chromeLayer.animate().cancel()
        binding.bottomLayer.animate().cancel()
        binding.centerButton.animate().cancel()
        binding.chromeLayer.visibility = View.VISIBLE

        if (animate && !wasVisible) {
            binding.chromeLayer.alpha = 0f
            binding.bottomLayer.translationY = dp(16)
            binding.centerButton.scaleX = 0.86f
            binding.centerButton.scaleY = 0.86f
            binding.chromeLayer.animate()
                .alpha(1f).setDuration(180).setInterpolator(EASE).start()
            binding.bottomLayer.animate()
                .translationY(0f).setDuration(220).setInterpolator(EASE).start()
            binding.centerButton.animate()
                .scaleX(1f).scaleY(1f).setDuration(180).setInterpolator(EASE).start()
        } else if (!wasVisible) {
            binding.chromeLayer.alpha = 1f
            binding.bottomLayer.translationY = 0f
            binding.centerButton.scaleX = 1f
            binding.centerButton.scaleY = 1f
        } else {
            // Settle any animation that was cancelled mid-flight.
            binding.chromeLayer.animate().alpha(1f).setDuration(120).start()
            binding.bottomLayer.animate().translationY(0f).setDuration(120).start()
            binding.centerButton.animate().scaleX(1f).scaleY(1f).setDuration(120).start()
        }
        scheduleAutoHide()
    }

    private fun hideChrome(animate: Boolean = true) {
        if (!chromeVisible) return
        chromeVisible = false
        autoHideJob?.cancel()
        val seq = ++chromeAnimSeq
        binding.chromeLayer.animate().cancel()
        binding.bottomLayer.animate().cancel()
        binding.centerButton.animate().cancel()
        if (animate) {
            binding.bottomLayer.animate()
                .translationY(dp(16)).setDuration(160).setInterpolator(EASE).start()
            binding.centerButton.animate()
                .scaleX(0.86f).scaleY(0.86f).setDuration(140).start()
            binding.chromeLayer.animate()
                .alpha(0f).setDuration(180).setInterpolator(EASE)
                .withEndAction {
                    if (seq == chromeAnimSeq && !chromeVisible) {
                        binding.chromeLayer.visibility = View.INVISIBLE
                    }
                }
                .start()
        } else {
            binding.chromeLayer.alpha = 0f
            binding.chromeLayer.visibility = View.INVISIBLE
            binding.bottomLayer.translationY = 0f
        }
    }

    private fun scheduleAutoHide() {
        autoHideJob?.cancel()
        if (!chromeVisible) return
        if (viewModel.ended.value || viewModel.playbackError.value) return
        if (!viewModel.player.isPlaying) return
        autoHideJob = lifecycleScope.launch {
            delay(AUTO_HIDE_DELAY_MS)
            if (chromeVisible && viewModel.player.isPlaying) hideChrome()
        }
    }

    // ----- end / error overlays ----------------------------------------------

    private fun onEndedChanged(ended: Boolean) {
        if (ended) {
            autoHideJob?.cancel()
            hideChrome(animate = false)
            binding.endSub.text = viewModel.currentVideo()?.displayName ?: ""
            binding.nextButton.isVisible = viewModel.videos.value.size > 1
            showLayer(binding.endLayer)
        } else {
            hideLayer(binding.endLayer)
        }
    }

    private fun onErrorChanged(error: Boolean) {
        if (error) {
            autoHideJob?.cancel()
            hideChrome(animate = false)
            binding.errorNextButton.isVisible = viewModel.videos.value.size > 1
            showLayer(binding.errorLayer)
        } else {
            hideLayer(binding.errorLayer)
        }
    }

    private fun showLayer(layer: View) {
        layer.animate().cancel()
        layer.visibility = View.VISIBLE
        if (layer.alpha < 1f) {
            layer.alpha = 0f
            layer.animate().alpha(1f).setDuration(240).setInterpolator(EASE).start()
        }
    }

    private fun hideLayer(layer: View) {
        layer.animate().cancel()
        if (layer.visibility != View.VISIBLE) return
        layer.animate().alpha(0f).setDuration(160).setInterpolator(EASE)
            .withEndAction {
                layer.visibility = View.GONE
                layer.alpha = 1f
            }
            .start()
    }

    // ----- progress polling / formatting ------------------------------------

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

    /**
     * Drive the progress bar + time text by polling the ExoPlayer
     * position. In Media3 1.4.1, DefaultTimeBar has no setPlayer();
     * the app is responsible for pushing position / duration /
     * buffered updates. We honour the bar's preferred redraw delay
     * and clamp to a sane range so the loop stays responsive.
     */
    private fun startProgressUpdates() {
        progressJob?.cancel()
        progressJob = lifecycleScope.launch {
            while (isActive) {
                val p = viewModel.player
                viewModel.onProgressTick(
                    p.currentPosition.coerceAtLeast(0L),
                    p.isPlaying
                )
                binding.progressBar.setDuration(p.duration.coerceAtLeast(0L))
                if (!isScrubbing) {
                    binding.progressBar.setPosition(p.currentPosition.coerceAtLeast(0L))
                }
                binding.progressBar.setBufferedPosition(p.bufferedPosition.coerceAtLeast(0L))
                binding.timeText.text = formatMmSs(p.currentPosition) + " / " + formatMmSs(p.duration)
                val next = binding.progressBar.preferredUpdateDelay.coerceIn(16L, 250L)
                delay(next)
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

    /**
     * Leaving the screen (Home, screen off, switching away, finish)
     * closes the current watching segment so its `view` event is durable
     * even if the process is later killed in the background.
     */
    override fun onStop() {
        viewModel.onActivityStopped()
        super.onStop()
    }

    override fun onResume() {
        super.onResume()
        // Pick up sort-order changes made in Settings while the player was
        // paused underneath.
        viewModel.syncSortModeFromSettings()
        if (viewModel.videos.value.isNotEmpty()) {
            viewModel.resume()
        }
        if (chromeVisible && !viewModel.ended.value && !viewModel.playbackError.value) {
            scheduleAutoHide()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        viewModel.player.removeListener(playerListener)
        binding.progressBar.removeListener(scrubListener)
        scanJob?.cancel()
        autoHideJob?.cancel()
        progressJob?.cancel()
    }

    private fun enterImmersiveMode() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }

    private fun dp(value: Int): Float = value * resources.displayMetrics.density

    companion object {
        private const val EXTRA_TREE_URI = "extra_tree_uri"
        private const val EXTRA_VIDEOS = "extra_videos"
        private const val AUTO_HIDE_DELAY_MS = 5_000L
        private val EASE = android.view.animation.PathInterpolator(0.2f, 0.8f, 0.2f, 1f)

        fun start(
            context: Context,
            treeUri: Uri,
            videos: List<VideoItem> = emptyList(),
            flags: Int = 0
        ) {
            val intent = Intent(context, PlayerActivity::class.java).apply {
                putExtra(EXTRA_TREE_URI, treeUri.toString())
                if (videos.isNotEmpty()) {
                    putParcelableArrayListExtra(EXTRA_VIDEOS, ArrayList(videos))
                }
                if (flags != 0) addFlags(flags)
            }
            context.startActivity(intent)
        }
    }
}
