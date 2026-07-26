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
import androidx.media3.ui.TimeBar
import androidx.media3.ui.TimeBar.OnScrubListener
import androidx.recyclerview.widget.LinearLayoutManager
import kotlinx.coroutines.flow.drop
import com.flightbox.FlightBoxApp
import com.flightbox.R
import com.flightbox.data.VideoItem
import com.flightbox.data.VideoScanner
import com.flightbox.databinding.ActivityPlayerBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Player - LANDSCAPE ONLY.
 *
 * Layout: top 2/3 is the current video, bottom 1/3 is a horizontal
 * carousel of 4:3 thumbnails.
 *
 * Tap on the top area toggles the strip + the controls overlay + the
 * chrome buttons (back at top-left, sort at top-right). They share a
 * single 5-second auto-hide timer.
 *
 * The sort button (top-right of the video area) cycles through
 * [SortMode.RANDOM] -> [SortMode.CLICKS] -> [SortMode.DURATION] ->
 * [SortMode.RANDOM]. The icon swaps on each click. The mode is not
 * persisted; every fresh entry to the player starts in RANDOM.
 */
class PlayerActivity : AppCompatActivity() {

    private lateinit var binding: ActivityPlayerBinding
    private val viewModel: PlayerViewModel by viewModels()

    private var scanJob: Job? = null
    private var autoHideJob: Job? = null

    /** Single show/hide flag for the strip, the controls overlay, and the two chrome buttons. */
    private var stripVisible: Boolean = true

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

        enterImmersiveMode()

        // Top 2/3 tap - toggle strip + controls + chrome buttons.
        binding.topArea.setOnClickListener { toggleStrip() }

        // Back button (top-left of the video area) - leave the player.
        binding.backButton.setOnClickListener { finish() }

        // Sort button (top-right of the video area) - cycle sort modes.
        binding.sortButton.setOnClickListener { viewModel.cycleSortMode() }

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

        // Re-render the strip whenever the combined strip state changes
        // (videos / sort mode / stats / current video). The first
        // emission is the initial state already rendered in setupStrip,
        // so drop it to avoid a needless rebuild.
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.stripState.drop(1).collect { state -> renderStrip(state) }
            }
        }

        if (viewModel.videos.value.isEmpty()) {
            loadVideosOrScan()
        } else {
            setupStrip()
        }
    }

    /**
     * Rebuild the adapter and update chrome icons for the given
     * combined strip state.
     */
    private fun renderStrip(state: StripState) {
        binding.thumbPager.adapter = ThumbnailStripAdapter(
            this,
            state.videos,
            state.sortMode,
            state.stats,
            state.currentVideo?.uri
        ) { clickedVideo ->
            val currentUri = viewModel.currentVideoFlow.value?.uri
            if (clickedVideo.uri != currentUri) {
                viewModel.selectVideo(clickedVideo.uri)
            } else {
                showStrip()
            }
        }
        val newPosition = if (state.currentVideo != null) {
            state.videos.indexOf(state.currentVideo).coerceAtLeast(0)
        } else 0
        binding.thumbPager.scrollToPosition(newPosition)
        updateSortButtonIcon(state.sortMode)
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
     * Layout manager, progress bar, and start playback. The strip
     * adapter is rendered up-front so the bottom 1/3 isn't briefly
     * empty between onCreate and the lifecycle collector subscribing.
     */
    private fun setupStrip() {
        binding.playerView.player = viewModel.player
        binding.thumbPager.layoutManager = LinearLayoutManager(
            this, LinearLayoutManager.HORIZONTAL, false
        )
        binding.progressBar.addListener(scrubListener)
        updatePlayPauseIcon(viewModel.player.isPlaying)
        viewModel.loadCurrent()
        updateTitle(viewModel.currentVideo())
        // Initial render with the current state; subsequent changes
        // come through stripState.drop(1).
        renderStrip(
            StripState(
                videos = viewModel.videos.value,
                sortMode = viewModel.sortMode.value,
                stats = viewModel.stats.value,
                currentVideo = viewModel.currentVideoFlow.value
            )
        )
        showStrip()
    }

    private fun updateTitle(video: VideoItem?) {
        if (video != null) binding.titleOverlay.text = video.displayName
    }

    private fun updatePlayPauseIcon(isPlaying: Boolean) {
        binding.playPauseButton.setImageResource(
            if (isPlaying) R.drawable.ic_pause else R.drawable.ic_play
        )
    }

    private fun updateSortButtonIcon(mode: SortMode) {
        binding.sortButton.setImageResource(
            when (mode) {
                SortMode.RANDOM -> R.drawable.ic_sort_random
                SortMode.CLICKS -> R.drawable.ic_sort_clicks
                SortMode.DURATION -> R.drawable.ic_sort_duration
            }
        )
    }

    // ----- strip + controls + chrome visibility -----------------------------

    private fun toggleStrip() {
        if (stripVisible) hideStrip() else showStrip()
    }

    private fun showStrip() {
        if (!stripVisible) {
            binding.stripContainer.visibility = View.VISIBLE
            binding.controlsOverlay.visibility = View.VISIBLE
            binding.sortButton.visibility = View.VISIBLE
            binding.backButton.visibility = View.VISIBLE
            stripVisible = true
        }
        scheduleAutoHide()
    }

    private fun hideStrip() {
        if (stripVisible) {
            binding.stripContainer.visibility = View.GONE
            binding.controlsOverlay.visibility = View.GONE
            binding.sortButton.visibility = View.GONE
            binding.backButton.visibility = View.GONE
            stripVisible = false
        }
        autoHideJob?.cancel()
        autoHideJob = null
    }

    private fun scheduleAutoHide() {
        autoHideJob?.cancel()
        autoHideJob = lifecycleScope.launch {
            delay(AUTO_HIDE_DELAY_MS)
            if (stripVisible) {
                binding.stripContainer.visibility = View.GONE
                binding.controlsOverlay.visibility = View.GONE
                binding.sortButton.visibility = View.GONE
                binding.backButton.visibility = View.GONE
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
        if (stripVisible) scheduleAutoHide()
    }

    override fun onDestroy() {
        super.onDestroy()
        binding.progressBar.removeListener(scrubListener)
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