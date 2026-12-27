package com.flightbox

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.flightbox.data.AppSettings
import com.flightbox.data.FolderPreference
import com.flightbox.data.VideoCache
import com.flightbox.databinding.ActivityMainBinding
import com.flightbox.player.PlayerActivity
import com.flightbox.ui.MainViewModel
import com.flightbox.ui.ScanUiState
import kotlinx.coroutines.launch

/**
 * Launcher entry + Settings page.
 *
 * Startup routing: when the launcher opens this activity and a saved
 * folder URI still has a valid persisted permission plus a usable scan
 * cache (with relative paths), the player starts immediately and this
 * activity finishes; otherwise this activity stays and shows Settings.
 *
 * Settings page (single scrollable page):
 *  - Video folder: current folder, scan status, Choose/Change/Rescan/
 *    Clear, and the Play button.
 *  - Playback: sort order (Random / Most picked / Longest watched),
 *    persisted in [AppSettings]; Random keeps the hourly-seeded shuffle.
 *  - Language: English (default) / 简体中文, persisted and applied
 *    through AppCompat's per-app locale API.
 *  - Parent stats (only when bool/stats_enabled is true).
 *
 * The player's top-right button opens this page with
 * [EXTRA_FROM_PLAYER] = true so the back arrow returns to the player.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var folderPref: FolderPreference
    private lateinit var appSettings: AppSettings
    private val viewModel: MainViewModel by viewModels()

    private var fromPlayer = false
    private var launchedDirect = false

    private val pickFolder = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri -> if (uri != null) onFolderPicked(uri) }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        folderPref = FolderPreference(this)
        appSettings = AppSettings(this)
        fromPlayer = intent.getBooleanExtra(EXTRA_FROM_PLAYER, false)

        // Cold-start routing: valid folder + usable cache -> straight to play.
        // Skipped when this activity is being recreated (e.g. language change)
        // or when opened on top of the player from its settings button.
        if (savedInstanceState == null && !fromPlayer) {
            val uri = folderPref.folderUri
            val cached = VideoCache(this).load()
            if (uri != null && folderPref.isValid(this) && cached != null) {
                launchedDirect = true
                FlightBoxApp.videoCache = cached
                PlayerActivity.start(this, uri)
                finish()
                return
            }
        }

        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.settingsBackButton.isVisible = fromPlayer
        binding.settingsBackButton.setOnClickListener { finish() }

        // Parent stats entry: main only (the three flavors hide it).
        val statsEnabled = resources.getBoolean(R.bool.stats_enabled)
        binding.parentSection.isVisible = statsEnabled
        binding.statsRow.setOnClickListener {
            startActivity(Intent(this, ParentStatsActivity::class.java))
        }

        binding.sortModeRow.setOnClickListener { showSortDialog() }
        binding.languageRow.setOnClickListener { showLanguageDialog() }
        updateSettingsRows()

        binding.pickButton.setOnClickListener { pickFolder.launch(null) }
        binding.changeButton.setOnClickListener { pickFolder.launch(null) }
        binding.clearButton.setOnClickListener { confirmClearFolder() }
        binding.rescanButton.setOnClickListener { viewModel.rescan() }
        binding.playButton.setOnClickListener {
            val uri = folderPref.folderUri ?: return@setOnClickListener
            val videos = viewModel.uiState.value.videos
            if (videos.isEmpty()) return@setOnClickListener
            // Hand the enriched list through a process-level slot so
            // PlayerActivity does not re-scan and cannot hit
            // TransactionTooLargeException via the Intent.
            FlightBoxApp.videoCache = videos
            val flags = if (fromPlayer) Intent.FLAG_ACTIVITY_CLEAR_TOP else 0
            PlayerActivity.start(this, uri, flags = flags)
        }

        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                viewModel.uiState.collect { renderScanState(it) }
            }
        }
    }

    // ----- settings rows ------------------------------------------------------

    private fun updateSettingsRows() {
        val sortLabelRes = when (appSettings.sortMode) {
            AppSettings.SORT_CLICKS -> R.string.sort_mode_clicks
            AppSettings.SORT_DURATION -> R.string.sort_mode_duration
            else -> R.string.sort_mode_random
        }
        binding.sortModeValue.text = getString(sortLabelRes)
        val langLabelRes =
            if (appSettings.language == AppSettings.LANG_ZH) R.string.lang_chinese
            else R.string.lang_english
        binding.languageValue.text = getString(langLabelRes)
    }

    private fun confirmClearFolder() {
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_clear_folder_title)
            .setMessage(R.string.settings_clear_folder_message)
            .setPositiveButton(R.string.settings_clear_folder_confirm) { _, _ ->
                releaseCurrentPermission()
                folderPref.clear()
                viewModel.cancelScan()
                refreshUi()
            }
            .setNegativeButton(R.string.parent_stats_cancel, null)
            .show()
    }

    private fun showSortDialog() {
        val tags = arrayOf(
            AppSettings.SORT_RANDOM,
            AppSettings.SORT_CLICKS,
            AppSettings.SORT_DURATION
        )
        val labels = arrayOf(
            getString(R.string.sort_mode_random),
            getString(R.string.sort_mode_clicks),
            getString(R.string.sort_mode_duration)
        )
        val checked = tags.indexOf(appSettings.sortMode).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_sort_dialog_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                appSettings.sortMode = tags[which]
                updateSettingsRows()
                dialog.dismiss()
            }
            .setNegativeButton(R.string.parent_stats_cancel, null)
            .show()
    }

    private fun showLanguageDialog() {
        val tags = arrayOf(AppSettings.LANG_EN, AppSettings.LANG_ZH)
        val labels = arrayOf(
            getString(R.string.lang_english),
            getString(R.string.lang_chinese)
        )
        val checked = tags.indexOf(
            AppSettings.normalizedLanguage(appSettings.language)
        ).coerceAtLeast(0)
        AlertDialog.Builder(this)
            .setTitle(R.string.settings_language_dialog_title)
            .setSingleChoiceItems(labels, checked) { dialog, which ->
                dialog.dismiss()
                val chosen = tags[which]
                if (chosen != appSettings.language) {
                    appSettings.language = chosen
                    AppCompatDelegate.setApplicationLocales(
                        LocaleListCompat.forLanguageTags(chosen)
                    )
                }
            }
            .setNegativeButton(R.string.parent_stats_cancel, null)
            .show()
    }

    // ----- folder / scan state ------------------------------------------------

    override fun onResume() {
        super.onResume()
        if (launchedDirect || !::binding.isInitialized) return
        refreshUi()
        // No auto-scan on resume. Scans only run when the user
        // explicitly picks/changes the folder, or taps Rescan.
    }

    private fun onFolderPicked(newUri: Uri) {
        releaseCurrentPermission()
        try {
            contentResolver.takePersistableUriPermission(
                newUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (e: SecurityException) {
            Toast.makeText(this, R.string.error_persist_permission, Toast.LENGTH_LONG).show()
            return
        }
        folderPref.folderUri = newUri
        Toast.makeText(this, R.string.toast_folder_picked, Toast.LENGTH_SHORT).show()
        refreshUi()
        viewModel.rescan()
    }

    private fun releaseCurrentPermission() {
        val old = folderPref.folderUri ?: return
        try {
            contentResolver.releasePersistableUriPermission(
                old,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Best effort.
        }
    }

    private fun refreshUi() {
        val uri = folderPref.folderUri
        if (uri == null) {
            binding.emptyState.isVisible = true
            binding.filledState.isVisible = false
            binding.pickButton.isVisible = true
            binding.changeButton.isVisible = false
            binding.clearButton.isVisible = false
        } else {
            binding.emptyState.isVisible = false
            binding.filledState.isVisible = true
            binding.pickButton.isVisible = false
            binding.changeButton.isVisible = true
            binding.clearButton.isVisible = true

            binding.folderPath.text = describeTreePath(uri)
            binding.permissionWarning.isVisible = !folderPref.isValid(this)
        }
    }

    private fun renderScanState(state: ScanUiState) {
        binding.scanProgress.isVisible = state.isScanning
        binding.rescanButton.isEnabled = !state.isScanning
        binding.videoCount.text = when {
            state.isScanning -> getString(R.string.scan_scanning)
            state.videos.isEmpty() -> getString(R.string.scan_empty)
            else -> resources.getQuantityString(
                R.plurals.scan_count,
                state.videos.size,
                state.videos.size
            )
        }
        // Play only makes sense when there is at least one video.
        binding.playButton.isVisible = state.videos.isNotEmpty() && !state.isScanning
    }

    /**
     * Human-readable full path of the picked SAF tree, e.g.
     * "Internal storage / Download / FB-Video". The external-storage
     * provider encodes it in the tree document id as "<volume>:<path>";
     * non-primary volumes keep their volume id instead of "primary".
     */
    private fun describeTreePath(treeUri: Uri): String {
        val docId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: Exception) {
            return treeUri.lastPathSegment ?: ""
        }
        val colon = docId.indexOf(':')
        val volume = if (colon >= 0) docId.substring(0, colon) else ""
        val relative = if (colon >= 0) docId.substring(colon + 1) else docId
        val volumeLabel = when {
            volume.equals("primary", ignoreCase = true) ->
                getString(R.string.settings_storage_internal)
            volume.isEmpty() -> getString(R.string.settings_storage_other)
            else -> volume
        }
        val segments = relative.split('/').filter { it.isNotEmpty() }
        return if (segments.isEmpty()) {
            volumeLabel
        } else {
            (listOf(volumeLabel) + segments).joinToString(" / ")
        }
    }

    companion object {
        const val EXTRA_FROM_PLAYER = "extra_from_player"
    }
}
