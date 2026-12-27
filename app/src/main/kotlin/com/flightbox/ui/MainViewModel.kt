package com.flightbox.ui

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.flightbox.data.FolderPreference
import com.flightbox.data.VideoCache
import com.flightbox.data.VideoItem
import com.flightbox.data.VideoRepository
import com.flightbox.data.VideoScanner
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch

/** UI state for the main (folder / scan) screen. */
data class ScanUiState(
    val isScanning: Boolean = false,
    val videos: List<VideoItem> = emptyList()
)

/**
 * Owns the scan pipeline and exposes a [StateFlow] the Activity
 * collects. The scan survives configuration changes (rotation) because
 * the ViewModel does, but is cancelled when the user clears the
 * folder or picks a different one.
 *
 * The last successful scan is mirrored to a JSON cache in
 * [VideoCache]; the [init] block restores it so MainActivity shows
 * the previous list immediately on next launch without forcing a
 * re-scan.
 */
class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val folderPref = FolderPreference(application)
    private val videoCache = VideoCache(application)
    private val repository = VideoRepository(
        application,
        VideoScanner(application)
    )

    private val _uiState = MutableStateFlow(ScanUiState())
    val uiState: StateFlow<ScanUiState> = _uiState.asStateFlow()

    private var scanJob: Job? = null

    init {
        // Restore the last cached scan so MainActivity can render the
        // previous list immediately on launch. The user can tap
        // Rescan (or pick a different folder) to refresh.
        // Caches from the older schema (no relativePath) return null;
        // in that case rescan once automatically if the folder grant is
        // still valid.
        val cached = videoCache.load()
        if (cached != null) {
            _uiState.value = ScanUiState(videos = cached)
        } else if (folderPref.folderUri != null && folderPref.isValid(application)) {
            rescan()
        }
    }

    /**
     * Start (or restart) a scan of the currently saved folder. If no
     * folder is saved, the state is reset and the cache is cleared.
     */
    fun rescan() {
        scanJob?.cancel()
        val uri = folderPref.folderUri ?: run {
            _uiState.value = ScanUiState()
            videoCache.clear()
            return
        }
        // Stale cache from a previous folder/scan; clear before
        // re-scanning so a process kill mid-scan doesn't leave us
        // with mismatched (URI != cached list) state.
        videoCache.clear()
        _uiState.update { it.copy(isScanning = true, videos = emptyList()) }
        scanJob = viewModelScope.launch {
            var lastList: List<VideoItem>? = null
            repository.videosInTree(uri).collect { list ->
                _uiState.update { ScanUiState(isScanning = false, videos = list) }
                lastList = list
            }
            // Flow completed naturally (not cancelled). Persist the
            // final, fully-enriched list.
            lastList?.let { videoCache.save(it) }
        }
    }

    fun cancelScan() {
        scanJob?.cancel()
        scanJob = null
        _uiState.value = ScanUiState()
        videoCache.clear()
    }
}