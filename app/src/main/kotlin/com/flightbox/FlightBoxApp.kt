package com.flightbox

import android.app.Application
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.os.LocaleListCompat
import com.flightbox.data.AppSettings
import com.flightbox.data.VideoItem

/**
 * Process-wide singleton holder.
 *
 * [videoCache] avoids serialising the video list through Intent extras
 * (which triggers TransactionTooLargeException beyond ~1 MB). Because
 * both [MainActivity] and [PlayerActivity] live in the same process,
 * a simple companion-object slot is safe and fast.
 *
 * The cache is a single-use slot:
 *  1. Writer sets it before starting [PlayerActivity].
 *  2. Reader consumes it in onCreate and immediately clears it.
 *
 * Language: the app defaults to English regardless of the system
 * locale; the chosen language is stored in [AppSettings] and applied
 * here before any activity is created, so fresh starts and restores
 * both land in the saved language.
 */
class FlightBoxApp : Application() {

    override fun onCreate() {
        super.onCreate()
        val savedLanguage = AppSettings(this).language
        val desired = LocaleListCompat.forLanguageTags(savedLanguage)
        if (AppCompatDelegate.getApplicationLocales() != desired) {
            AppCompatDelegate.setApplicationLocales(desired)
        }
    }

    companion object {
        @JvmStatic
        var videoCache: List<VideoItem>? = null
    }
}
