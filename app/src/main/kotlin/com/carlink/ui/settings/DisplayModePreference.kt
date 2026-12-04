package com.carlink.ui.settings

import android.content.Context
import com.carlink.logging.logInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Display mode options for controlling system UI visibility.
 */
enum class DisplayMode(
    val value: Int,
) {
    SYSTEM_UI_VISIBLE(0),
    STATUS_BAR_HIDDEN(1),
    FULLSCREEN_IMMERSIVE(2),
    NAV_BAR_HIDDEN(3),
    ;

    companion object {
        fun fromValue(value: Int): DisplayMode = entries.find { it.value == value } ?: STATUS_BAR_HIDDEN

        fun platformDefault(@Suppress("UNUSED_PARAMETER") context: Context): DisplayMode = STATUS_BAR_HIDDEN
    }
}

/**
 * Lightweight SharedPreferences-backed display mode store (zero DataStore overhead).
 */
@Suppress("StaticFieldLeak")
class DisplayModePreference private constructor(
    context: Context,
) {
    private val appContext: Context = context.applicationContext
    private val syncCache =
        appContext.getSharedPreferences(
            SYNC_CACHE_PREFS_NAME,
            Context.MODE_PRIVATE,
        )

    private val _displayModeFlow = MutableStateFlow(readDisplayMode())
    val displayModeFlow: StateFlow<DisplayMode> = _displayModeFlow.asStateFlow()

    private fun readDisplayMode(): DisplayMode =
        if (syncCache.contains(SYNC_CACHE_KEY_DISPLAY_MODE)) {
            DisplayMode.fromValue(syncCache.getInt(SYNC_CACHE_KEY_DISPLAY_MODE, DisplayMode.STATUS_BAR_HIDDEN.value))
        } else {
            DisplayMode.platformDefault(appContext)
        }

    fun getDisplayModeSync(): DisplayMode = _displayModeFlow.value

    suspend fun setDisplayMode(mode: DisplayMode) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_DISPLAY_MODE, mode.value).apply()
        _displayModeFlow.value = mode
        logInfo("Display mode preference saved: ${mode.name}", tag = "DisplayModePreference")
    }

    companion object {
        @Volatile
        private var instance: DisplayModePreference? = null

        fun getInstance(context: Context): DisplayModePreference =
            instance ?: synchronized(this) {
                instance ?: DisplayModePreference(context.applicationContext).also { instance = it }
            }

        private const val SYNC_CACHE_PREFS_NAME = "carlink_immersive_sync_cache"
        private const val SYNC_CACHE_KEY_DISPLAY_MODE = "display_mode"
    }
}
