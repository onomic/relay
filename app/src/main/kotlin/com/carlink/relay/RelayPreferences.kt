package com.carlink.relay

import android.content.Context
import android.content.SharedPreferences
import android.view.KeyEvent
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ConnectionMode(
    val label: String,
    val subtitle: String,
) {
    AUTOMATIC("Automatic", "Connects to the last active phone on startup"),
    MANUAL("Manual", "Wait on Relay home so you pick who is driving"),
    ;

    companion object {
        fun fromName(name: String?): ConnectionMode = entries.find { it.name == name } ?: AUTOMATIC
    }
}

enum class NightModeSource(
    val label: String,
    val subtitle: String,
) {
    SUNSET_SUNRISE("Sunset", "Real local sunrise & sunset via GPS / timezone"),
    SCHEDULE("Schedule", "Custom daily night and day times"),
    HEADLIGHTS_ILL("Headlights", "Follows head-unit illumination & light sensors"),
    SYSTEM_THEME("System", "Follows head-unit Android dark theme"),
    ALWAYS_ON("Always Night", "Keeps Android Auto & CarPlay in dark mode"),
    ALWAYS_OFF("Always Day", "Keeps Android Auto & CarPlay in light mode"),
    ;

    companion object {
        fun fromName(name: String?): NightModeSource = entries.find { it.name == name } ?: SUNSET_SUNRISE
    }
}

enum class SteeringWheelVoiceKey(
    val label: String,
    val keyCodes: Set<Int>,
) {
    FAST_FORWARD(
        "Fast Forward",
        setOf(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD, KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH),
    ),
    REWIND(
        "Rewind",
        setOf(KeyEvent.KEYCODE_MEDIA_REWIND, KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH),
    ),
    VOICE_ASSIST(
        "Voice / Search",
        setOf(KeyEvent.KEYCODE_VOICE_ASSIST, KeyEvent.KEYCODE_SEARCH),
    ),
    OFF("Off", emptySet()),
    ;

    fun matches(keyCode: Int): Boolean = keyCode in keyCodes

    companion object {
        fun fromName(name: String?): SteeringWheelVoiceKey = entries.find { it.name == name } ?: FAST_FORWARD
    }
}

enum class BackgroundVoiceMode(
    val label: String,
) {
    ASSISTANT_APP("Assistant"),
    OPEN_RELAY("Open Relay"),
    NONE("Off"),
    ;

    companion object {
        fun fromName(name: String?): BackgroundVoiceMode = entries.find { it.name == name } ?: OPEN_RELAY
    }
}

enum class ImageScaleMode(
    val label: String,
) {
    AUTO("Auto Crop"),
    ORIGINAL("Original"),
    FULLSCREEN("Stretch"),
    ;

    companion object {
        fun fromName(name: String?): ImageScaleMode = entries.find { it.name == name } ?: AUTO
    }
}

enum class DecodingMethod(
    val label: String,
    val subtitle: String,
) {
    HARDWARE("Hardware (Recommended)", "Unisoc UIS7862 MediaCodec H.264 decoder"),
    SOFTWARE("Software Fallback", "CPU decoding if hardware surface glitches"),
    ;

    companion object {
        fun fromName(name: String?): DecodingMethod = entries.find { it.name == name } ?: HARDWARE
    }
}

data class RelaySettings(
    val connectionMode: ConnectionMode = ConnectionMode.AUTOMATIC,
    val startOnBoot: Boolean = true,
    val bootDelaySeconds: Int = 5,
    val backgroundConnect: Boolean = true,
    val backgroundControl: Boolean = true,
    val nightModeSource: NightModeSource = NightModeSource.SUNSET_SUNRISE,
    val scheduleNightStartMinutes: Int = 19 * 60,
    val scheduleDayStartMinutes: Int = 7 * 60,
    val brightnessDimThreshold: Int = 65,
    val imageScaleMode: ImageScaleMode = ImageScaleMode.AUTO,
    val decodingMethod: DecodingMethod = DecodingMethod.HARDWARE,
    val experimentalAaMultitouch: Boolean = false,
    val postCallAudioRecovery: Boolean = true,
    val steeringWheelVoiceBridge: Boolean = true,
    val steeringWheelVoiceKey: SteeringWheelVoiceKey = SteeringWheelVoiceKey.FAST_FORWARD,
    val backgroundVoiceMode: BackgroundVoiceMode = BackgroundVoiceMode.OPEN_RELAY,
    val fallbackAssistantPackage: String = "",
    val fallbackAssistantLabel: String = "",
    val volumeKeysSwitchTrack: Boolean = false,
    val updateCheckerEnabled: Boolean = false,
    val lastKnownAdapterFirmware: String = "",
    val lastKnownBoxType: String = "A15W",
    val lastKnownBoxMfd: String = "",
    val lastKnownAdapterBtName: String = "",
    val lastKnownAdapterWifiName: String = "",
    val lastKnownChannelList: String = "",
    val lastKnownWifiChannel: Int = 0,
    val driverProfileRevision: Int = 0,
    /** Learned FYT com.syu.ms headlight binding (-1 = use default MODULE_MAIN U_LAMPLET=4). */
    val syuHeadlightModule: Int = -1,
    val syuHeadlightCode: Int = -1,
    val syuHeadlightOnValue: Int = 1,
    /** Learned Android Settings headlight key (blank = none). */
    val customHeadlightSettingNamespace: String = "",
    val customHeadlightSettingKey: String = "",
    val customHeadlightSettingOnValue: String = "",
) {
    val isVoiceBridgeEnabled: Boolean
        get() = steeringWheelVoiceBridge && steeringWheelVoiceKey != SteeringWheelVoiceKey.OFF

    val hasLearnedHeadlightSignal: Boolean
        get() =
            (syuHeadlightModule >= 0 && syuHeadlightCode >= 0) ||
                (customHeadlightSettingNamespace.isNotBlank() && customHeadlightSettingKey.isNotBlank())

    val learnedHeadlightLabel: String
        get() =
            when {
                syuHeadlightModule >= 0 && syuHeadlightCode >= 0 -> {
                    val modName =
                        when (syuHeadlightModule) {
                            0 -> "FYT Main"
                            7 -> "CANBUS"
                            else -> "Mod$syuHeadlightModule"
                        }
                    "$modName #$syuHeadlightCode (ON=$syuHeadlightOnValue)"
                }

                customHeadlightSettingNamespace.isNotBlank() && customHeadlightSettingKey.isNotBlank() ->
                    "$customHeadlightSettingNamespace/$customHeadlightSettingKey=$customHeadlightSettingOnValue"

                else -> ""
            }
}

/**
 * Synchronous SharedPreferences-backed store for Relay-specific smart car features
 * and friendly driver profiles (custom names & colors keyed by Bluetooth MAC).
 */
class RelayPreferences private constructor(
    context: Context,
) {
    private val prefs: SharedPreferences =
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    private val _settings = MutableStateFlow(readSettings())
    val settingsFlow: StateFlow<RelaySettings> = _settings.asStateFlow()

    val current: RelaySettings get() = _settings.value

    private fun readSettings(): RelaySettings =
        RelaySettings(
            connectionMode = ConnectionMode.fromName(prefs.getString(KEY_CONNECTION_MODE, null)),
            startOnBoot = prefs.getBoolean(KEY_START_ON_BOOT, true),
            bootDelaySeconds = prefs.getInt(KEY_BOOT_DELAY_SEC, 5).let { if (it in VALID_BOOT_DELAYS) it else 5 },
            backgroundConnect = prefs.getBoolean(KEY_BG_CONNECT, true),
            backgroundControl = prefs.getBoolean(KEY_BG_CONTROL, true),
            nightModeSource = NightModeSource.fromName(prefs.getString(KEY_NIGHT_SOURCE, null)),
            scheduleNightStartMinutes = prefs.getInt(KEY_SCHEDULE_NIGHT_MIN, 19 * 60).coerceIn(0, 1439),
            scheduleDayStartMinutes = prefs.getInt(KEY_SCHEDULE_DAY_MIN, 7 * 60).coerceIn(0, 1439),
            brightnessDimThreshold = prefs.getInt(KEY_DIM_THRESHOLD, 65).coerceIn(10, 180),
            imageScaleMode = ImageScaleMode.fromName(prefs.getString(KEY_IMAGE_SCALE, null)),
            decodingMethod = DecodingMethod.fromName(prefs.getString(KEY_DECODING_METHOD, null)),
            experimentalAaMultitouch = prefs.getBoolean(KEY_AA_MULTITOUCH, false),
            postCallAudioRecovery = prefs.getBoolean(KEY_POST_CALL_RECOVERY, true),
            steeringWheelVoiceBridge = prefs.getBoolean(KEY_VOICE_BRIDGE, true),
            steeringWheelVoiceKey = SteeringWheelVoiceKey.fromName(prefs.getString(KEY_VOICE_KEY, null)),
            backgroundVoiceMode = BackgroundVoiceMode.fromName(prefs.getString(KEY_BG_VOICE_MODE, null)),
            fallbackAssistantPackage = prefs.getString(KEY_FALLBACK_ASSIST_PKG, "") ?: "",
            fallbackAssistantLabel = prefs.getString(KEY_FALLBACK_ASSIST_LABEL, "") ?: "",
            volumeKeysSwitchTrack = prefs.getBoolean(KEY_VOL_SWITCH_TRACK, false),
            updateCheckerEnabled = prefs.getBoolean(KEY_UPDATE_CHECKER, false),
            lastKnownAdapterFirmware = prefs.getString(KEY_LAST_FW, "") ?: "",
            lastKnownBoxType = prefs.getString(KEY_LAST_BOX_TYPE, "A15W") ?: "A15W",
            lastKnownBoxMfd = prefs.getString(KEY_LAST_BOX_MFD, "") ?: "",
            lastKnownAdapterBtName = prefs.getString(KEY_LAST_BT_NAME, "") ?: "",
            lastKnownAdapterWifiName = prefs.getString(KEY_LAST_WIFI_NAME, "") ?: "",
            lastKnownChannelList = prefs.getString(KEY_LAST_CHANNEL_LIST, "") ?: "",
            lastKnownWifiChannel = prefs.getInt(KEY_LAST_WIFI_CHANNEL, 0).coerceAtLeast(0),
            driverProfileRevision = prefs.getInt(KEY_DRIVER_REV, 0),
            syuHeadlightModule = prefs.getInt(KEY_SYU_ILL_MODULE, -1),
            syuHeadlightCode = prefs.getInt(KEY_SYU_ILL_CODE, -1),
            syuHeadlightOnValue = prefs.getInt(KEY_SYU_ILL_ON_VAL, 1),
            customHeadlightSettingNamespace = prefs.getString(KEY_CUSTOM_ILL_NS, "") ?: "",
            customHeadlightSettingKey = prefs.getString(KEY_CUSTOM_ILL_KEY, "") ?: "",
            customHeadlightSettingOnValue = prefs.getString(KEY_CUSTOM_ILL_ON_VAL, "") ?: "",
        )

    private fun emitUpdate() {
        _settings.value = readSettings()
    }

    fun setConnectionMode(mode: ConnectionMode) {
        prefs.edit().putString(KEY_CONNECTION_MODE, mode.name).apply()
        emitUpdate()
    }

    fun setStartOnBoot(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_START_ON_BOOT, enabled).apply()
        emitUpdate()
    }

    fun setBootDelaySeconds(seconds: Int) {
        val valid = if (seconds in VALID_BOOT_DELAYS) seconds else 5
        prefs.edit().putInt(KEY_BOOT_DELAY_SEC, valid).apply()
        emitUpdate()
    }

    fun setNightModeSource(source: NightModeSource) {
        prefs.edit().putString(KEY_NIGHT_SOURCE, source.name).apply()
        emitUpdate()
    }

    fun setScheduleNightStartMinutes(minutes: Int) {
        val clamped = ((minutes % 1440) + 1440) % 1440
        prefs.edit().putInt(KEY_SCHEDULE_NIGHT_MIN, clamped).apply()
        emitUpdate()
    }

    fun setScheduleDayStartMinutes(minutes: Int) {
        val clamped = ((minutes % 1440) + 1440) % 1440
        prefs.edit().putInt(KEY_SCHEDULE_DAY_MIN, clamped).apply()
        emitUpdate()
    }

    fun setBrightnessDimThreshold(threshold: Int) {
        prefs.edit().putInt(KEY_DIM_THRESHOLD, threshold.coerceIn(10, 180)).apply()
        emitUpdate()
    }

    fun setImageScaleMode(mode: ImageScaleMode) {
        prefs.edit().putString(KEY_IMAGE_SCALE, mode.name).apply()
        emitUpdate()
    }

    fun setDecodingMethod(method: DecodingMethod) {
        prefs.edit().putString(KEY_DECODING_METHOD, method.name).apply()
        emitUpdate()
    }

    fun setExperimentalAaMultitouch(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_AA_MULTITOUCH, enabled).apply()
        emitUpdate()
    }

    fun setPostCallAudioRecovery(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_POST_CALL_RECOVERY, enabled).apply()
        emitUpdate()
    }

    fun setSteeringWheelVoiceKey(key: SteeringWheelVoiceKey) {
        prefs
            .edit()
            .putString(KEY_VOICE_KEY, key.name)
            .putBoolean(KEY_VOICE_BRIDGE, key != SteeringWheelVoiceKey.OFF)
            .apply()
        emitUpdate()
    }

    fun setBackgroundVoiceMode(mode: BackgroundVoiceMode) {
        prefs.edit().putString(KEY_BG_VOICE_MODE, mode.name).apply()
        emitUpdate()
    }

    fun setFallbackAssistant(
        packageName: String,
        label: String,
    ) {
        val cleanPkg = packageName.trim()
        val cleanLabel = label.trim()
        prefs
            .edit()
            .apply {
                putString(KEY_FALLBACK_ASSIST_PKG, cleanPkg)
                putString(KEY_FALLBACK_ASSIST_LABEL, cleanLabel)
                if (cleanPkg.isNotEmpty()) {
                    putString(KEY_BG_VOICE_MODE, BackgroundVoiceMode.ASSISTANT_APP.name)
                }
            }.apply()
        emitUpdate()
    }

    fun setVolumeKeysSwitchTrack(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_VOL_SWITCH_TRACK, enabled).apply()
        emitUpdate()
    }

    fun setUpdateCheckerEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_UPDATE_CHECKER, enabled).apply()
        emitUpdate()
    }

    fun cacheAdapterIdentity(
        firmware: String? = null,
        boxType: String? = null,
        mfd: String? = null,
        btName: String? = null,
        wifiName: String? = null,
        channelList: String? = null,
        wifiChannel: Int? = null,
    ) {
        var changed = false
        val editor = prefs.edit()
        if (!firmware.isNullOrBlank()) {
            editor.putString(KEY_LAST_FW, firmware.trim())
            changed = true
        }
        if (!boxType.isNullOrBlank()) {
            editor.putString(KEY_LAST_BOX_TYPE, boxType.trim())
            changed = true
        }
        if (!mfd.isNullOrBlank()) {
            editor.putString(KEY_LAST_BOX_MFD, mfd.trim())
            changed = true
        }
        if (!btName.isNullOrBlank()) {
            editor.putString(KEY_LAST_BT_NAME, btName.trim())
            changed = true
        }
        if (!wifiName.isNullOrBlank()) {
            editor.putString(KEY_LAST_WIFI_NAME, wifiName.trim())
            changed = true
        }
        if (!channelList.isNullOrBlank()) {
            editor.putString(KEY_LAST_CHANNEL_LIST, channelList.trim())
            changed = true
        }
        if (wifiChannel != null && wifiChannel > 0) {
            editor.putInt(KEY_LAST_WIFI_CHANNEL, wifiChannel)
            changed = true
        }
        if (changed) {
            editor.apply()
            emitUpdate()
        }
    }

    // ==================== Cached GPS for Offline Sunrise/Sunset ====================

    fun saveLastLocation(
        latitude: Double,
        longitude: Double,
    ) {
        prefs
            .edit()
            .putString(KEY_LAST_LAT, latitude.toString())
            .putString(KEY_LAST_LON, longitude.toString())
            .apply()
    }

    fun getLastLocation(): Pair<Double, Double>? {
        val lat = prefs.getString(KEY_LAST_LAT, null)?.toDoubleOrNull() ?: return null
        val lon = prefs.getString(KEY_LAST_LON, null)?.toDoubleOrNull() ?: return null
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return null
        return lat to lon
    }

    // ==================== Learned FYT / Settings Headlight Signal ====================

    fun saveLearnedSyuHeadlight(
        moduleId: Int,
        updateCode: Int,
        onValue: Int,
    ) {
        prefs
            .edit()
            .putInt(KEY_SYU_ILL_MODULE, moduleId)
            .putInt(KEY_SYU_ILL_CODE, updateCode)
            .putInt(KEY_SYU_ILL_ON_VAL, onValue)
            .remove(KEY_CUSTOM_ILL_NS)
            .remove(KEY_CUSTOM_ILL_KEY)
            .remove(KEY_CUSTOM_ILL_ON_VAL)
            .apply()
        emitUpdate()
    }

    fun saveLearnedSettingHeadlight(
        namespace: String,
        key: String,
        onValue: String,
    ) {
        prefs
            .edit()
            .remove(KEY_SYU_ILL_MODULE)
            .remove(KEY_SYU_ILL_CODE)
            .remove(KEY_SYU_ILL_ON_VAL)
            .putString(KEY_CUSTOM_ILL_NS, namespace)
            .putString(KEY_CUSTOM_ILL_KEY, key)
            .putString(KEY_CUSTOM_ILL_ON_VAL, onValue)
            .apply()
        emitUpdate()
    }

    fun clearLearnedHeadlightSignal() {
        prefs
            .edit()
            .remove(KEY_SYU_ILL_MODULE)
            .remove(KEY_SYU_ILL_CODE)
            .remove(KEY_SYU_ILL_ON_VAL)
            .remove(KEY_CUSTOM_ILL_NS)
            .remove(KEY_CUSTOM_ILL_KEY)
            .remove(KEY_CUSTOM_ILL_ON_VAL)
            .apply()
        emitUpdate()
    }

    // ==================== Friendly Driver Profiles (keyed by BT MAC) ====================

    private fun normalizeMac(mac: String): String = mac.trim().uppercase()

    fun getDriverDisplayName(
        btMac: String,
        fallbackName: String,
    ): String {
        val custom = prefs.getString(KEY_DRIVER_NAME_PREFIX + normalizeMac(btMac), null)?.trim()
        return if (!custom.isNullOrEmpty()) custom else fallbackName.ifBlank { btMac }
    }

    fun getCustomDriverName(btMac: String): String =
        prefs.getString(KEY_DRIVER_NAME_PREFIX + normalizeMac(btMac), "") ?: ""

    fun getDriverColorIndex(btMac: String): Int {
        val key = KEY_DRIVER_COLOR_PREFIX + normalizeMac(btMac)
        return if (prefs.contains(key)) {
            prefs.getInt(key, 0).coerceIn(0, DRIVER_COLORS.lastIndex)
        } else {
            (normalizeMac(btMac).hashCode() and 0x7FFFFFFF) % DRIVER_COLORS.size
        }
    }

    fun getDriverAccentColor(btMac: String): Color = DRIVER_COLORS[getDriverColorIndex(btMac)]

    fun setDriverProfile(
        btMac: String,
        friendlyName: String,
        colorIndex: Int,
    ) {
        val norm = normalizeMac(btMac)
        val cleanName = friendlyName.trim().take(28)
        val clampedColor = colorIndex.coerceIn(0, DRIVER_COLORS.lastIndex)
        val nextRev = prefs.getInt(KEY_DRIVER_REV, 0) + 1
        prefs
            .edit()
            .apply {
                if (cleanName.isEmpty()) {
                    remove(KEY_DRIVER_NAME_PREFIX + norm)
                } else {
                    putString(KEY_DRIVER_NAME_PREFIX + norm, cleanName)
                }
                putInt(KEY_DRIVER_COLOR_PREFIX + norm, clampedColor)
                putInt(KEY_DRIVER_REV, nextRev)
            }.apply()
        emitUpdate()
    }

    fun findMacByFriendlyName(query: String): String? {
        val target = query.trim().lowercase()
        if (target.isEmpty()) return null
        for ((key, value) in prefs.all) {
            if (key.startsWith(KEY_DRIVER_NAME_PREFIX)) {
                val name = (value as? String)?.trim()?.lowercase() ?: continue
                if (name == target || name.contains(target)) {
                    return key.removePrefix(KEY_DRIVER_NAME_PREFIX)
                }
            }
        }
        return null
    }

    fun resetAllToDefaults() {
        prefs.edit().clear().apply()
        emitUpdate()
    }

    companion object {
        private const val PREFS_NAME = "relay_preferences"
        val VALID_BOOT_DELAYS: List<Int> = listOf(0, 1, 3, 5, 8)

        private const val KEY_CONNECTION_MODE = "connection_mode"
        private const val KEY_START_ON_BOOT = "start_on_boot"
        private const val KEY_BOOT_DELAY_SEC = "boot_delay_sec"
        private const val KEY_BG_CONNECT = "bg_connect"
        private const val KEY_BG_CONTROL = "bg_control"
        private const val KEY_NIGHT_SOURCE = "night_source"
        private const val KEY_SCHEDULE_NIGHT_MIN = "schedule_night_min"
        private const val KEY_SCHEDULE_DAY_MIN = "schedule_day_min"
        private const val KEY_DIM_THRESHOLD = "dim_threshold"
        private const val KEY_IMAGE_SCALE = "image_scale"
        private const val KEY_DECODING_METHOD = "decoding_method"
        private const val KEY_AA_MULTITOUCH = "aa_multitouch"
        private const val KEY_POST_CALL_RECOVERY = "post_call_recovery"
        private const val KEY_VOICE_BRIDGE = "voice_bridge"
        private const val KEY_VOICE_KEY = "voice_key"
        private const val KEY_BG_VOICE_MODE = "bg_voice_mode"
        private const val KEY_FALLBACK_ASSIST_PKG = "fallback_assist_pkg"
        private const val KEY_FALLBACK_ASSIST_LABEL = "fallback_assist_label"
        private const val KEY_VOL_SWITCH_TRACK = "vol_switch_track"
        private const val KEY_UPDATE_CHECKER = "update_checker"
        private const val KEY_LAST_FW = "last_fw"
        private const val KEY_LAST_BOX_TYPE = "last_box_type"
        private const val KEY_LAST_BOX_MFD = "last_box_mfd"
        private const val KEY_LAST_BT_NAME = "last_bt_name"
        private const val KEY_LAST_WIFI_NAME = "last_wifi_name"
        private const val KEY_LAST_CHANNEL_LIST = "last_channel_list"
        private const val KEY_LAST_WIFI_CHANNEL = "last_wifi_channel"
        private const val KEY_LAST_LAT = "last_gps_lat"
        private const val KEY_LAST_LON = "last_gps_lon"
        private const val KEY_DRIVER_REV = "driver_rev"
        private const val KEY_DRIVER_NAME_PREFIX = "driver_name_"
        private const val KEY_DRIVER_COLOR_PREFIX = "driver_color_"
        private const val KEY_SYU_ILL_MODULE = "syu_ill_module"
        private const val KEY_SYU_ILL_CODE = "syu_ill_code"
        private const val KEY_SYU_ILL_ON_VAL = "syu_ill_on_val"
        private const val KEY_CUSTOM_ILL_NS = "custom_ill_ns"
        private const val KEY_CUSTOM_ILL_KEY = "custom_ill_key"
        private const val KEY_CUSTOM_ILL_ON_VAL = "custom_ill_on_val"

        val DRIVER_COLORS: List<Color> =
            listOf(
                Color(0xFF38BDF8), // Sky Blue
                Color(0xFF34D399), // Emerald
                Color(0xFFFBBF24), // Warm Amber
                Color(0xFFFB7185), // Coral Rose
                Color(0xFFA78BFA), // Soft Violet
                Color(0xFF2DD4BF), // Outback Teal
                Color(0xFFFB923C), // Sunset Orange
                Color(0xFF60A5FA), // Cobalt
            )

        val DRIVER_COLOR_NAMES: List<String> =
            listOf("Sky", "Emerald", "Amber", "Coral", "Violet", "Teal", "Orange", "Cobalt")

        @Volatile
        private var instance: RelayPreferences? = null

        fun getInstance(context: Context): RelayPreferences =
            instance ?: synchronized(this) {
                instance ?: RelayPreferences(context.applicationContext).also { instance = it }
            }
    }
}
