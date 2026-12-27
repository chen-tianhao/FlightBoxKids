package com.flightbox.data

import android.content.Context

/**
 * Small, app-local settings for the Settings page (stored in
 * SharedPreferences "app_settings"). Separate from FolderPreference.
 *
 *  - sortMode: RANDOM / CLICKS / DURATION (default RANDOM)
 *  - language: "en" (default) / "zh-CN"
 */
class AppSettings(context: Context) {

    private val prefs = context.applicationContext.getSharedPreferences(
        PREFS_NAME, Context.MODE_PRIVATE
    )

    var sortMode: String
        get() = prefs.getString(KEY_SORT_MODE, SORT_RANDOM) ?: SORT_RANDOM
        set(value) {
            prefs.edit().putString(KEY_SORT_MODE, value).apply()
        }

    var language: String
        get() = prefs.getString(KEY_LANGUAGE, LANG_EN) ?: LANG_EN
        set(value) {
            prefs.edit().putString(KEY_LANGUAGE, value).apply()
        }

    companion object {
        private const val PREFS_NAME = "app_settings"
        private const val KEY_SORT_MODE = "sort_mode"
        private const val KEY_LANGUAGE = "language"

        const val SORT_RANDOM = "RANDOM"
        const val SORT_CLICKS = "CLICKS"
        const val SORT_DURATION = "DURATION"

        const val LANG_EN = "en"
        const val LANG_ZH = "zh-CN"

        fun isValidLanguage(tag: String): Boolean = tag == LANG_EN || tag == LANG_ZH

        fun normalizedLanguage(tag: String?): String =
            if (tag != null && isValidLanguage(tag)) tag else LANG_EN
    }
}
