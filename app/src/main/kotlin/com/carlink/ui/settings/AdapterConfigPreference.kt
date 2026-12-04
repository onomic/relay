package com.carlink.ui.settings

import android.content.Context
import com.carlink.logging.logInfo
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class AudioSourceConfig {
    BLUETOOTH,
    ADAPTER,
    ;

    companion object {
        val DEFAULT = ADAPTER
    }
}

enum class MicSourceConfig(
    val commandCode: Int,
) {
    APP(7),
    PHONE(15),
    ;

    companion object {
        val DEFAULT = APP
    }
}

enum class WiFiBandConfig(
    val commandCode: Int,
) {
    BAND_5GHZ(25),
    BAND_24GHZ(24),
    ;

    companion object {
        val DEFAULT = BAND_5GHZ
    }
}

enum class CallQualityConfig(
    val value: Int,
) {
    NORMAL(0),
    CLEAR(1),
    HD(2),
    ;

    companion object {
        val DEFAULT = HD
    }
}

enum class MediaDelayConfig(
    val delayMs: Int,
) {
    LOW(300),
    MEDIUM(500),
    STANDARD(1000),
    HIGH(2000),
    ;

    companion object {
        val DEFAULT = LOW
    }
}

enum class FpsConfig(
    val fps: Int,
) {
    FPS_30(30),
    FPS_60(60),
    ;

    companion object {
        val DEFAULT = FPS_30
    }
}

/** Display density presets mapped to CPC200-CCPA FileAddress.DPI. */
enum class DisplaySizeConfig(
    val dpi: Int,
    val label: String,
) {
    XS(140, "XS (140 DPI)"),
    S(160, "S (160 DPI)"),
    DEFAULT(180, "Default (180 DPI)"),
    L(210, "L (210 DPI)"),
    CUSTOM(0, "Custom"),
    ;

    companion object {
        val DEFAULT_PRESET = XS

        fun fromName(name: String?): DisplaySizeConfig = entries.find { it.name == name } ?: DEFAULT_PRESET
    }
}

/** Max Android Auto stream tier (aspect-fit preserves portrait proportions). */
enum class AaResolutionTier(
    val shortEdge: Int,
    val label: String,
) {
    P480(480, "480p"),
    P720(720, "720p"),
    P1080(1080, "1080p"),
    ;

    companion object {
        val DEFAULT = P720

        fun fromShortEdge(value: Int): AaResolutionTier = entries.find { it.shortEdge == value } ?: DEFAULT
    }
}

/** Adapter Bluetooth/Wi-Fi broadcast name policy. */
enum class AdapterNameMode {
    KEEP_EXISTING,
    CUSTOM,
    ;

    companion object {
        val DEFAULT = KEEP_EXISTING

        fun fromName(name: String?): AdapterNameMode = entries.find { it.name == name } ?: DEFAULT
    }
}

enum class ChargeModeConfig(
    val value: Int,
) {
    WEAK(0),
    STRONG(1),
    ;

    companion object {
        val DEFAULT = STRONG

        fun fromValue(v: Int): ChargeModeConfig = entries.find { it.value == v } ?: DEFAULT
    }
}

enum class HandDriveConfig(
    val value: Int,
) {
    LEFT(0),
    RIGHT(1),
    ;

    companion object {
        val DEFAULT = LEFT
    }
}

data class VideoResolutionConfig(
    val width: Int,
    val height: Int,
) {
    val isAuto: Boolean get() = width == 0 && height == 0

    fun toStorageString(): String = if (isAuto) "AUTO" else "${width}x$height"

    companion object {
        val AUTO = VideoResolutionConfig(0, 0)

        fun fromStorageString(value: String?): VideoResolutionConfig {
            if (value == null || value == "AUTO") return AUTO
            val parts = value.split("x")
            return if (parts.size == 2) {
                try {
                    VideoResolutionConfig(parts[0].toInt(), parts[1].toInt())
                } catch (_: NumberFormatException) {
                    AUTO
                }
            } else {
                AUTO
            }
        }

        fun calculateOptions(
            displayWidth: Int,
            displayHeight: Int,
        ): List<VideoResolutionConfig> {
            val scaleFactors = listOf(0.9375, 0.833, 0.729, 0.625)
            return scaleFactors.map { scale ->
                val w = ((displayWidth * scale).toInt() and 1.inv())
                val h = ((displayHeight * scale).toInt() and 1.inv())
                VideoResolutionConfig(w, h)
            }
        }
    }
}

/**
 * SharedPreferences-backed adapter configuration store.
 * Preserves existing `carlink_adapter_config_sync_cache` keys with zero DataStore overhead.
 */
@Suppress("StaticFieldLeak", "TooManyFunctions")
class AdapterConfigPreference private constructor(
    context: Context,
) {
    private val syncCache =
        context.applicationContext.getSharedPreferences(
            SYNC_CACHE_PREFS_NAME,
            Context.MODE_PRIVATE,
        )

    private val _userConfigFlow = MutableStateFlow(readUserConfig())
    val userConfigFlow: StateFlow<UserConfig> = _userConfigFlow.asStateFlow()

    private fun emitUpdate() {
        _userConfigFlow.value = readUserConfig()
    }

    fun getAudioSourceSync(): AudioSourceConfig =
        if (syncCache.getBoolean(SYNC_CACHE_KEY_AUDIO_BLUETOOTH, false)) {
            AudioSourceConfig.BLUETOOTH
        } else {
            AudioSourceConfig.ADAPTER
        }

    suspend fun setAudioSource(config: AudioSourceConfig) {
        val isBluetooth = config == AudioSourceConfig.BLUETOOTH
        syncCache.edit().putBoolean(SYNC_CACHE_KEY_AUDIO_BLUETOOTH, isBluetooth).apply()
        addPendingChange(ConfigKey.AUDIO_SOURCE)
        emitUpdate()
        logInfo("Audio source preference saved: $config", tag = "AdapterConfig")
    }

    fun getMicSourceSync(): MicSourceConfig {
        val code = syncCache.getInt(SYNC_CACHE_KEY_MIC_SOURCE, MicSourceConfig.DEFAULT.commandCode)
        return MicSourceConfig.entries.find { it.commandCode == code } ?: MicSourceConfig.DEFAULT
    }

    suspend fun setMicSource(config: MicSourceConfig) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_MIC_SOURCE, config.commandCode).apply()
        addPendingChange(ConfigKey.MIC_SOURCE)
        emitUpdate()
        logInfo("Mic source preference saved: $config", tag = "AdapterConfig")
    }

    fun getWifiBandSync(): WiFiBandConfig {
        val code = syncCache.getInt(SYNC_CACHE_KEY_WIFI_BAND, WiFiBandConfig.DEFAULT.commandCode)
        return WiFiBandConfig.entries.find { it.commandCode == code } ?: WiFiBandConfig.DEFAULT
    }

    suspend fun setWifiBand(config: WiFiBandConfig) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_WIFI_BAND, config.commandCode).apply()
        addPendingChange(ConfigKey.WIFI_BAND)
        emitUpdate()
        logInfo("WiFi band preference saved: $config", tag = "AdapterConfig")
    }

    fun getCallQualitySync(): CallQualityConfig {
        val value = syncCache.getInt(SYNC_CACHE_KEY_CALL_QUALITY, CallQualityConfig.DEFAULT.value)
        return CallQualityConfig.entries.find { it.value == value } ?: CallQualityConfig.DEFAULT
    }

    suspend fun setCallQuality(config: CallQualityConfig) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_CALL_QUALITY, config.value).apply()
        addPendingChange(ConfigKey.CALL_QUALITY)
        emitUpdate()
        logInfo("Call quality preference saved: $config", tag = "AdapterConfig")
    }

    fun getMediaDelaySync(): MediaDelayConfig {
        val value = syncCache.getInt(SYNC_CACHE_KEY_MEDIA_DELAY, MediaDelayConfig.DEFAULT.delayMs)
        return MediaDelayConfig.entries.find { it.delayMs == value } ?: MediaDelayConfig.DEFAULT
    }

    suspend fun setMediaDelay(config: MediaDelayConfig) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_MEDIA_DELAY, config.delayMs).apply()
        addPendingChange(ConfigKey.MEDIA_DELAY)
        emitUpdate()
        logInfo("Media delay preference saved: $config (${config.delayMs}ms)", tag = "AdapterConfig")
    }

    fun getVideoResolutionSync(): VideoResolutionConfig =
        VideoResolutionConfig.fromStorageString(syncCache.getString(SYNC_CACHE_KEY_VIDEO_RESOLUTION, "AUTO"))

    suspend fun setVideoResolution(config: VideoResolutionConfig) {
        setVideoResolutionSync(config)
    }

    fun setVideoResolutionSync(config: VideoResolutionConfig) {
        val storageValue = config.toStorageString()
        syncCache.edit().putString(SYNC_CACHE_KEY_VIDEO_RESOLUTION, storageValue).apply()
        addPendingChange(ConfigKey.VIDEO_RESOLUTION)
        emitUpdate()
        logInfo("Video resolution updated: $storageValue", tag = "AdapterConfig")
    }

    fun getFpsSync(): FpsConfig {
        val value = syncCache.getInt(SYNC_CACHE_KEY_FPS, FpsConfig.DEFAULT.fps)
        return FpsConfig.entries.find { it.fps == value } ?: FpsConfig.DEFAULT
    }

    suspend fun setFps(config: FpsConfig) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_FPS, config.fps).apply()
        addPendingChange(ConfigKey.FPS)
        emitUpdate()
        logInfo("FPS preference saved: ${config.fps}", tag = "AdapterConfig")
    }

    fun getHandDriveSync(): HandDriveConfig {
        val value = syncCache.getInt(SYNC_CACHE_KEY_HAND_DRIVE, HandDriveConfig.DEFAULT.value)
        return HandDriveConfig.entries.find { it.value == value } ?: HandDriveConfig.DEFAULT
    }

    suspend fun setHandDrive(config: HandDriveConfig) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_HAND_DRIVE, config.value).apply()
        addPendingChange(ConfigKey.HAND_DRIVE)
        emitUpdate()
        logInfo("Hand drive preference saved: $config (${config.value})", tag = "AdapterConfig")
    }

    fun getGpsForwardingSync(): Boolean = syncCache.getBoolean(SYNC_CACHE_KEY_GPS_FORWARDING, false)

    suspend fun setGpsForwarding(enabled: Boolean) {
        syncCache.edit().putBoolean(SYNC_CACHE_KEY_GPS_FORWARDING, enabled).apply()
        addPendingChange(ConfigKey.GPS_FORWARDING)
        emitUpdate()
        logInfo("GPS forwarding preference saved: $enabled", tag = "AdapterConfig")
    }

    // ==================== Relay 7862 Extensions ====================

    fun getDisplaySizeSync(): DisplaySizeConfig =
        DisplaySizeConfig.fromName(syncCache.getString(SYNC_CACHE_KEY_DISPLAY_SIZE, null))

    fun getCustomDpiSync(): Int =
        syncCache.getInt(SYNC_CACHE_KEY_CUSTOM_DPI, DisplaySizeConfig.XS.dpi).coerceIn(100, 320)

    fun getEffectiveDpiSync(): Int {
        val preset = getDisplaySizeSync()
        return if (preset == DisplaySizeConfig.CUSTOM) getCustomDpiSync() else preset.dpi
    }

    suspend fun setDisplaySize(
        preset: DisplaySizeConfig,
        customDpi: Int = getCustomDpiSync(),
    ) {
        val clamped = customDpi.coerceIn(100, 320)
        syncCache
            .edit()
            .putString(SYNC_CACHE_KEY_DISPLAY_SIZE, preset.name)
            .putInt(SYNC_CACHE_KEY_CUSTOM_DPI, clamped)
            .apply()
        emitUpdate()
        logInfo("Display size saved: ${preset.name} (effective=${getEffectiveDpiSync()} DPI)", tag = "AdapterConfig")
    }

    fun getAaResolutionTierSync(): AaResolutionTier =
        AaResolutionTier.fromShortEdge(syncCache.getInt(SYNC_CACHE_KEY_AA_TIER, AaResolutionTier.DEFAULT.shortEdge))

    suspend fun setAaResolutionTier(tier: AaResolutionTier) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_AA_TIER, tier.shortEdge).apply()
        emitUpdate()
        logInfo("AA resolution tier saved: ${tier.label}", tag = "AdapterConfig")
    }

    fun getAdapterNameModeSync(): AdapterNameMode =
        AdapterNameMode.fromName(syncCache.getString(SYNC_CACHE_KEY_ADAPTER_NAME_MODE, null))

    fun getCustomBtNameSync(): String =
        syncCache.getString(SYNC_CACHE_KEY_CUSTOM_BT_NAME, "") ?: ""

    fun getCustomWifiNameSync(): String =
        syncCache.getString(SYNC_CACHE_KEY_CUSTOM_WIFI_NAME, "") ?: ""

    suspend fun setCustomAdapterName(
        btName: String,
        wifiName: String = btName,
    ) {
        syncCache
            .edit()
            .putString(SYNC_CACHE_KEY_ADAPTER_NAME_MODE, AdapterNameMode.CUSTOM.name)
            .putString(SYNC_CACHE_KEY_CUSTOM_BT_NAME, btName)
            .putString(SYNC_CACHE_KEY_CUSTOM_WIFI_NAME, wifiName.ifEmpty { btName })
            .apply()
        addPendingChange(ConfigKey.BOX_NAME)
        emitUpdate()
        logInfo("Custom adapter name saved: BT=$btName WiFi=$wifiName", tag = "AdapterConfig")
    }

    suspend fun setKeepExistingAdapterName() {
        syncCache
            .edit()
            .putString(SYNC_CACHE_KEY_ADAPTER_NAME_MODE, AdapterNameMode.KEEP_EXISTING.name)
            .apply()
        addPendingChange(ConfigKey.BOX_NAME)
        emitUpdate()
    }

    fun getChargeModeSync(): ChargeModeConfig =
        ChargeModeConfig.fromValue(syncCache.getInt(SYNC_CACHE_KEY_CHARGE_MODE, ChargeModeConfig.DEFAULT.value))

    suspend fun setChargeMode(mode: ChargeModeConfig) {
        syncCache.edit().putInt(SYNC_CACHE_KEY_CHARGE_MODE, mode.value).apply()
        addPendingChange(ConfigKey.CHARGE_MODE)
        emitUpdate()
        logInfo("Charge mode saved: ${mode.name}", tag = "AdapterConfig")
    }

    fun getAutoConnectSync(): Boolean = syncCache.getBoolean(SYNC_CACHE_KEY_AUTO_CONNECT, true)

    suspend fun setAutoConnect(enabled: Boolean) {
        syncCache.edit().putBoolean(SYNC_CACHE_KEY_AUTO_CONNECT, enabled).apply()
        addPendingChange(ConfigKey.MEDIA_DELAY)
        emitUpdate()
        logInfo("Auto-connect saved: $enabled", tag = "AdapterConfig")
    }

    fun getAutoPlaySync(): Boolean = syncCache.getBoolean(SYNC_CACHE_KEY_AUTO_PLAY, false)

    suspend fun setAutoPlay(enabled: Boolean) {
        syncCache.edit().putBoolean(SYNC_CACHE_KEY_AUTO_PLAY, enabled).apply()
        addPendingChange(ConfigKey.MEDIA_DELAY)
        emitUpdate()
        logInfo("Auto-play saved: $enabled", tag = "AdapterConfig")
    }

    data class UserConfig(
        val audioTransferMode: Boolean,
        val micSource: MicSourceConfig,
        val wifiBand: WiFiBandConfig,
        val callQuality: CallQualityConfig,
        val mediaDelay: MediaDelayConfig,
        val videoResolution: VideoResolutionConfig,
        val fps: FpsConfig,
        val handDrive: HandDriveConfig,
        val gpsForwarding: Boolean = false,
        val displaySize: DisplaySizeConfig = DisplaySizeConfig.DEFAULT_PRESET,
        val customDpi: Int = DisplaySizeConfig.XS.dpi,
        val aaResolutionTier: AaResolutionTier = AaResolutionTier.DEFAULT,
        val adapterNameMode: AdapterNameMode = AdapterNameMode.DEFAULT,
        val customBtName: String = "",
        val customWifiName: String = "",
        val chargeMode: ChargeModeConfig = ChargeModeConfig.DEFAULT,
        val autoConnect: Boolean = true,
        val autoPlay: Boolean = false,
    ) {
        val audioSource: AudioSourceConfig
            get() = if (audioTransferMode) AudioSourceConfig.BLUETOOTH else AudioSourceConfig.ADAPTER

        companion object {
            val DEFAULT =
                UserConfig(
                    audioTransferMode = false,
                    micSource = MicSourceConfig.DEFAULT,
                    wifiBand = WiFiBandConfig.DEFAULT,
                    callQuality = CallQualityConfig.DEFAULT,
                    mediaDelay = MediaDelayConfig.DEFAULT,
                    videoResolution = VideoResolutionConfig.AUTO,
                    fps = FpsConfig.DEFAULT,
                    handDrive = HandDriveConfig.DEFAULT,
                    gpsForwarding = false,
                )
        }
    }

    private fun readUserConfig(): UserConfig =
        UserConfig(
            audioTransferMode = getAudioSourceSync() == AudioSourceConfig.BLUETOOTH,
            micSource = getMicSourceSync(),
            wifiBand = getWifiBandSync(),
            callQuality = getCallQualitySync(),
            mediaDelay = getMediaDelaySync(),
            videoResolution = getVideoResolutionSync(),
            fps = getFpsSync(),
            handDrive = getHandDriveSync(),
            gpsForwarding = getGpsForwardingSync(),
            displaySize = getDisplaySizeSync(),
            customDpi = getCustomDpiSync(),
            aaResolutionTier = getAaResolutionTierSync(),
            adapterNameMode = getAdapterNameModeSync(),
            customBtName = getCustomBtNameSync(),
            customWifiName = getCustomWifiNameSync(),
            chargeMode = getChargeModeSync(),
            autoConnect = getAutoConnectSync(),
            autoPlay = getAutoPlaySync(),
        )

    fun getUserConfigSync(): UserConfig = _userConfigFlow.value

    suspend fun resetToDefaults() {
        syncCache.edit().clear().apply()
        emitUpdate()
        logInfo("Adapter config preferences reset to defaults", tag = "AdapterConfig")
    }

    enum class InitMode {
        FULL,
        MINIMAL_PLUS_CHANGES,
        MINIMAL_ONLY,
    }

    fun hasCompletedFirstInitSync(): Boolean = syncCache.getBoolean(SYNC_CACHE_KEY_HAS_COMPLETED_FIRST_INIT, false)

    suspend fun markFirstInitCompleted() {
        syncCache.edit().putBoolean(SYNC_CACHE_KEY_HAS_COMPLETED_FIRST_INIT, true).apply()
        logInfo("First initialization marked as completed", tag = "AdapterConfig")
    }

    fun getLastInitVersionCode(): Long = syncCache.getLong(SYNC_CACHE_KEY_LAST_INIT_VERSION_CODE, 0L)

    suspend fun updateLastInitVersionCode(versionCode: Long) {
        syncCache.edit().putLong(SYNC_CACHE_KEY_LAST_INIT_VERSION_CODE, versionCode).apply()
    }

    fun getPendingChangesSync(): Set<String> = syncCache.getStringSet(SYNC_CACHE_KEY_PENDING_CHANGES, emptySet()) ?: emptySet()

    private fun addPendingChange(configKey: String) {
        val current = syncCache.getStringSet(SYNC_CACHE_KEY_PENDING_CHANGES, emptySet()) ?: emptySet()
        syncCache.edit().putStringSet(SYNC_CACHE_KEY_PENDING_CHANGES, current + configKey).apply()
        logInfo("Added pending change: $configKey", tag = "AdapterConfig")
    }

    suspend fun clearPendingChanges() {
        syncCache.edit().remove(SYNC_CACHE_KEY_PENDING_CHANGES).apply()
        logInfo("Pending changes cleared", tag = "AdapterConfig")
    }

    fun getInitializationMode(currentVersionCode: Long): InitMode {
        val hasCompletedFirstInit = hasCompletedFirstInitSync()
        val pendingChanges = getPendingChangesSync()
        val lastInitVersion = getLastInitVersionCode()
        return when {
            !hasCompletedFirstInit -> InitMode.FULL
            lastInitVersion != currentVersionCode -> InitMode.FULL
            pendingChanges.isNotEmpty() -> InitMode.MINIMAL_PLUS_CHANGES
            else -> InitMode.MINIMAL_ONLY
        }
    }

    fun getInitializationInfo(currentVersionCode: Long): String {
        val mode = getInitializationMode(currentVersionCode)
        val pendingChanges = getPendingChangesSync()
        val lastInitVersion = getLastInitVersionCode()
        return when (mode) {
            InitMode.FULL ->
                if (!hasCompletedFirstInitSync()) {
                    "FULL (first launch)"
                } else {
                    "FULL (version $lastInitVersion → $currentVersionCode)"
                }
            InitMode.MINIMAL_PLUS_CHANGES -> "MINIMAL + changes: $pendingChanges"
            InitMode.MINIMAL_ONLY -> "MINIMAL (no changes)"
        }
    }

    companion object {
        @Volatile
        private var instance: AdapterConfigPreference? = null

        fun getInstance(context: Context): AdapterConfigPreference =
            instance ?: synchronized(this) {
                instance ?: AdapterConfigPreference(context.applicationContext).also { instance = it }
            }

        private const val SYNC_CACHE_PREFS_NAME = "carlink_adapter_config_sync_cache"
        private const val SYNC_CACHE_KEY_AUDIO_BLUETOOTH = "audio_source_bluetooth"
        private const val SYNC_CACHE_KEY_MIC_SOURCE = "mic_source"
        private const val SYNC_CACHE_KEY_WIFI_BAND = "wifi_band"
        private const val SYNC_CACHE_KEY_CALL_QUALITY = "call_quality"
        private const val SYNC_CACHE_KEY_MEDIA_DELAY = "media_delay"
        private const val SYNC_CACHE_KEY_VIDEO_RESOLUTION = "video_resolution"
        private const val SYNC_CACHE_KEY_FPS = "fps"
        private const val SYNC_CACHE_KEY_HAND_DRIVE = "hand_drive_mode"
        private const val SYNC_CACHE_KEY_GPS_FORWARDING = "gps_forwarding"
        private const val SYNC_CACHE_KEY_HAS_COMPLETED_FIRST_INIT = "has_completed_first_init"
        private const val SYNC_CACHE_KEY_LAST_INIT_VERSION_CODE = "last_init_version_code"
        private const val SYNC_CACHE_KEY_PENDING_CHANGES = "pending_changes"
        private const val SYNC_CACHE_KEY_DISPLAY_SIZE = "relay_display_size"
        private const val SYNC_CACHE_KEY_CUSTOM_DPI = "relay_custom_dpi"
        private const val SYNC_CACHE_KEY_AA_TIER = "relay_aa_tier"
        private const val SYNC_CACHE_KEY_ADAPTER_NAME_MODE = "relay_adapter_name_mode"
        private const val SYNC_CACHE_KEY_CUSTOM_BT_NAME = "relay_custom_bt_name"
        private const val SYNC_CACHE_KEY_CUSTOM_WIFI_NAME = "relay_custom_wifi_name"
        private const val SYNC_CACHE_KEY_CHARGE_MODE = "relay_charge_mode"
        private const val SYNC_CACHE_KEY_AUTO_CONNECT = "relay_auto_connect"
        private const val SYNC_CACHE_KEY_AUTO_PLAY = "relay_auto_play"

        object ConfigKey {
            const val AUDIO_SOURCE = "audio_source"
            const val MIC_SOURCE = "mic_source"
            const val WIFI_BAND = "wifi_band"
            const val CALL_QUALITY = "call_quality"
            const val MEDIA_DELAY = "media_delay"
            const val VIDEO_RESOLUTION = "video_resolution"
            const val FPS = "fps"
            const val HAND_DRIVE = "hand_drive_mode"
            const val GPS_FORWARDING = "gps_forwarding"
            const val CHARGE_MODE = "charge_mode"
            const val BOX_NAME = "box_name"
        }
    }
}
