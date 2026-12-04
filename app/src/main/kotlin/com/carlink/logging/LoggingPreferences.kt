package com.carlink.logging

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Lightweight SharedPreferences-backed persistence for file logging preferences
 * (replaces AndroidX DataStore with zero protobuf/coroutine disk-lock overhead).
 */
@Suppress("StaticFieldLeak")
class LoggingPreferences private constructor(
    context: Context,
) {
    private val prefs =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _logLevelFlow =
        MutableStateFlow(LogPreset.fromIndex(prefs.getInt(KEY_LOG_LEVEL, LogPreset.SILENT.ordinal)))
    val logLevelFlow: StateFlow<LogPreset> = _logLevelFlow.asStateFlow()

    private val _loggingEnabledFlow =
        MutableStateFlow(prefs.getBoolean(KEY_LOGGING_ENABLED, false))
    val loggingEnabledFlow: StateFlow<Boolean> = _loggingEnabledFlow.asStateFlow()

    suspend fun setLogLevel(level: LogPreset) {
        prefs.edit().putInt(KEY_LOG_LEVEL, level.ordinal).apply()
        _logLevelFlow.value = level
    }

    suspend fun setLoggingEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_LOGGING_ENABLED, enabled).apply()
        _loggingEnabledFlow.value = enabled
    }

    companion object {
        private const val PREFS_NAME = "carlink_logging_prefs"
        private const val KEY_LOG_LEVEL = "carlink_log_level"
        private const val KEY_LOGGING_ENABLED = "carlink_logging_enabled"

        @Volatile
        private var instance: LoggingPreferences? = null

        fun getInstance(context: Context): LoggingPreferences =
            instance ?: synchronized(this) {
                instance ?: LoggingPreferences(context.applicationContext).also { instance = it }
            }
    }
}
