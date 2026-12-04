package com.carlink.relay

import android.Manifest
import android.annotation.SuppressLint
import android.app.UiModeManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.database.ContentObserver
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.provider.Settings
import androidx.core.content.ContextCompat
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.reflect.Method
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tan

data class NightSignalState(
    val isNight: Boolean,
    val sourceLabel: String,
    val detail: String,
    val isManualTestOverride: Boolean = false,
    val diagnosticSummary: String = "",
)

data class SolarSunTimes(
    val sunriseMinutes: Int,
    val sunsetMinutes: Int,
    val isPolarNight: Boolean = false,
    val isPolarDay: Boolean = false,
)

/**
 * Multi-layer, zero-root Night Mode monitor for FYT UIS7862 head units.
 *
 * All periodic polling, SystemProperties reflection, location queries, and sensor
 * reads execute on a dedicated background [HandlerThread] so the UI thread stays smooth.
 *
 * Modes:
 *  - [NightModeSource.SUNSET_SUNRISE]: Real NOAA solar sunrise/sunset from cached GPS + local timezone (DST-aware).
 *  - [NightModeSource.SCHEDULE]: Custom daily night start & day start times.
 *  - [NightModeSource.HEADLIGHTS_ILL]: Multi-layer headlight detection (FYT broadcasts, sysprops,
 *    UiModeManager / Settings.Secure.ui_night_mode, virtual TYPE_LIGHT sensor, backlight dimmer)
 *    with a live diagnostic readout.
 *  - [NightModeSource.SYSTEM_THEME]: Standard Android UI_MODE_NIGHT_MASK / UiModeManager.
 *  - [NightModeSource.ALWAYS_ON] / [NightModeSource.ALWAYS_OFF]: Static overrides.
 */
class NightModeMonitor(
    context: Context,
    private val onNightModeChanged: (isNight: Boolean, force: Boolean) -> Unit,
) {
    private val appContext = context.applicationContext
    private val prefs = RelayPreferences.getInstance(appContext)

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null

    @Volatile private var started = false
    @Volatile private var lastBroadcastIll: Boolean? = null
    @Volatile private var manualTestOverride: Boolean? = null
    @Volatile private var latestLux: Float? = null
    @Volatile private var seenUiModeNight: Boolean = false

    private var sensorManager: SensorManager? = null
    private var lightSensor: Sensor? = null
    private var syuToolkitClient: FytSyuToolkitClient? = null

    private val _headlightScanState = MutableStateFlow<HeadlightScanUiState>(HeadlightScanUiState.Idle)
    val headlightScanState: StateFlow<HeadlightScanUiState> = _headlightScanState.asStateFlow()

    private val sysPropGetMethod: Method? by lazy {
        try {
            Class.forName("android.os.SystemProperties")
                .getMethod("get", String::class.java, String::class.java)
        } catch (_: Exception) {
            null
        }
    }

    private val _signalState =
        MutableStateFlow(
            NightSignalState(
                isNight = false,
                sourceLabel = "Initializing",
                detail = "Waiting for signal",
            ),
        )
    val signalState: StateFlow<NightSignalState> = _signalState.asStateFlow()

    private val illBroadcastReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val action = intent?.action ?: return
                val ill = extractIlluminationFlag(intent)
                if (ill != null) {
                    lastBroadcastIll = ill
                    logInfo("[NIGHT_MONITOR] Broadcast $action -> ILL=${if (ill) "ON" else "OFF"}", tag = "NIGHT")
                }
                scheduleEvaluate(forceNotify = false)
            }
        }

    private var settingsObserver: ContentObserver? = null

    private val lightSensorListener =
        object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent?) {
                val lux = event?.values?.firstOrNull() ?: return
                val prev = latestLux
                latestLux = lux
                if (prev == null || (prev <= LIGHT_SENSOR_DARK_LUX) != (lux <= LIGHT_SENSOR_DARK_LUX)) {
                    scheduleEvaluate(forceNotify = false)
                }
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }

    private val periodicPollRunnable =
        object : Runnable {
            override fun run() {
                if (!started) return
                evaluateAndDispatch(forceNotify = false)
                workerHandler?.postDelayed(this, POLL_INTERVAL_MS)
            }
        }

    fun start() {
        if (started) return
        started = true

        val thread = HandlerThread("RelayNightMonitor").apply { start() }
        val handler = Handler(thread.looper)
        workerThread = thread
        workerHandler = handler

        val filter =
            IntentFilter().apply {
                addAction(Intent.ACTION_CONFIGURATION_CHANGED)
                addAction(Intent.ACTION_TIME_CHANGED)
                addAction(Intent.ACTION_TIMEZONE_CHANGED)
                addAction("android.app.action.ENTER_CAR_MODE")
                addAction("android.app.action.EXIT_CAR_MODE")
                addAction("com.syu.ms.action.ILL")
                addAction("com.syu.ms.action.LAMP")
                addAction("com.syu.canbus.ill")
                addAction("com.fyt.action.ILL")
                addAction("com.fyt.car.ill")
                addAction("com.car.ill.state")
                addAction("com.android.fyt.illumination")
            }
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                appContext.registerReceiver(illBroadcastReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                @Suppress("UnspecifiedRegisterReceiverFlag")
                appContext.registerReceiver(illBroadcastReceiver, filter)
            }
        } catch (e: Exception) {
            logWarn("[NIGHT_MONITOR] Failed to register ILL receiver: ${e.message}", tag = "NIGHT")
        }

        val observer =
            object : ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    evaluateAndDispatch(forceNotify = false)
                }
            }
        settingsObserver = observer
        try {
            appContext.contentResolver.registerContentObserver(
                Settings.System.getUriFor(Settings.System.SCREEN_BRIGHTNESS),
                false,
                observer,
            )
            appContext.contentResolver.registerContentObserver(
                Settings.Secure.getUriFor("ui_night_mode"),
                false,
                observer,
            )
        } catch (e: Exception) {
            logWarn("[NIGHT_MONITOR] Settings observer unavailable: ${e.message}", tag = "NIGHT")
        }

        try {
            val sm = appContext.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val sensor = sm?.getDefaultSensor(Sensor.TYPE_LIGHT)
            if (sm != null && sensor != null) {
                sensorManager = sm
                lightSensor = sensor
                sm.registerListener(lightSensorListener, sensor, SensorManager.SENSOR_DELAY_NORMAL, handler)
                logInfo("[NIGHT_MONITOR] Registered TYPE_LIGHT sensor: ${sensor.name}", tag = "NIGHT")
            }
        } catch (e: Exception) {
            logWarn("[NIGHT_MONITOR] Light sensor unavailable: ${e.message}", tag = "NIGHT")
        }

        syuToolkitClient =
            FytSyuToolkitClient(
                appContext = appContext,
                workerHandler = handler,
                prefs = prefs,
                onHeadlightStateUpdated = { scheduleEvaluate(forceNotify = false) },
                onScanStateChanged = { _headlightScanState.value = it },
            ).also { it.start() }

        handler.post {
            evaluateAndDispatch(forceNotify = true)
            handler.postDelayed(periodicPollRunnable, POLL_INTERVAL_MS)
        }
    }

    fun stop() {
        if (!started) return
        started = false
        workerHandler?.removeCallbacksAndMessages(null)
        syuToolkitClient?.stop()
        syuToolkitClient = null
        _headlightScanState.value = HeadlightScanUiState.Idle
        try {
            appContext.unregisterReceiver(illBroadcastReceiver)
        } catch (_: Exception) {
        }
        try {
            settingsObserver?.let { appContext.contentResolver.unregisterContentObserver(it) }
        } catch (_: Exception) {
        }
        settingsObserver = null
        try {
            sensorManager?.unregisterListener(lightSensorListener)
        } catch (_: Exception) {
        }
        sensorManager = null
        lightSensor = null
        workerThread?.quitSafely()
        workerThread = null
        workerHandler = null
    }

    fun onConfigurationChanged(newConfig: Configuration) {
        val copy = Configuration(newConfig)
        scheduleEvaluate(forceNotify = false, overrideConfig = copy)
    }

    /**
     * Sync current night state to adapter after streaming settles.
     * When [onlyIfChanged] is true (default), [CarlinkManager] skips sending if the state already
     * matches the initial Day/Night written to `/tmp/night_mode` during dongle init.
     */
    fun syncCurrentStateToAdapter(onlyIfChanged: Boolean = true) {
        val force = !onlyIfChanged
        val handler = workerHandler
        if (handler != null) {
            handler.post {
                val state =
                    manualTestOverride?.let { override ->
                        NightSignalState(
                            isNight = override,
                            sourceLabel = "Manual Override",
                            detail = if (override) "Night preview active" else "Day preview active",
                            isManualTestOverride = true,
                            diagnosticSummary = buildDiagnosticSummary(overrideConfig = null),
                        )
                    } ?: evaluate(overrideConfig = null)
                _signalState.value = state
                logInfo(
                    "[NIGHT_MONITOR] Session-settled sync: night=${state.isNight} force=$force (${state.sourceLabel})",
                    tag = "NIGHT",
                )
                onNightModeChanged(state.isNight, force)
            }
        } else {
            val state = evaluate(overrideConfig = null)
            _signalState.value = state
            onNightModeChanged(state.isNight, force)
        }
    }

    /** Live diagnostic toggle from Settings to verify dongle night-mode switching on-car. */
    fun triggerLiveTest(night: Boolean) {
        manualTestOverride = night
        val prevDiag = _signalState.value.diagnosticSummary
        val state =
            NightSignalState(
                isNight = night,
                sourceLabel = "Manual Override",
                detail = if (night) "Night preview active" else "Day preview active",
                isManualTestOverride = true,
                diagnosticSummary = prevDiag,
            )
        _signalState.value = state
        logInfo("[NIGHT_MONITOR] Live test override: night=$night", tag = "NIGHT")
        onNightModeChanged(night, true)
    }

    fun clearLiveTestOverride() {
        if (manualTestOverride != null) {
            manualTestOverride = null
            scheduleEvaluate(forceNotify = true)
        }
    }

    fun refreshNow() {
        scheduleEvaluate(forceNotify = true)
    }

    fun startHeadlightScan() {
        syuToolkitClient?.startHeadlightScan()
    }

    fun cancelHeadlightScan() {
        syuToolkitClient?.cancelHeadlightScan()
    }

    fun clearLearnedHeadlightSignal() {
        prefs.clearLearnedHeadlightSignal()
        syuToolkitClient?.clearScanBanner()
        syuToolkitClient?.refreshSubscriptions()
        scheduleEvaluate(forceNotify = true)
    }

    private fun scheduleEvaluate(
        forceNotify: Boolean,
        overrideConfig: Configuration? = null,
    ) {
        val handler = workerHandler
        if (handler != null && started) {
            handler.post { evaluateAndDispatch(forceNotify, overrideConfig) }
        } else {
            evaluateAndDispatch(forceNotify, overrideConfig)
        }
    }

    private fun evaluateAndDispatch(
        forceNotify: Boolean,
        overrideConfig: Configuration? = null,
    ) {
        if (manualTestOverride != null) return
        val prev = _signalState.value
        val next = evaluate(overrideConfig)
        _signalState.value = next
        if (forceNotify || prev.isNight != next.isNight) {
            logInfo(
                "[NIGHT_MONITOR] Mode -> ${if (next.isNight) "NIGHT" else "DAY"} via ${next.sourceLabel} (${next.detail})",
                tag = "NIGHT",
            )
            onNightModeChanged(next.isNight, forceNotify)
        }
    }

    private fun evaluate(overrideConfig: Configuration?): NightSignalState {
        val settings = prefs.current
        return when (settings.nightModeSource) {
            NightModeSource.ALWAYS_ON ->
                NightSignalState(true, "Always Night", "Static preference")

            NightModeSource.ALWAYS_OFF ->
                NightSignalState(false, "Always Day", "Static preference")

            NightModeSource.SYSTEM_THEME -> {
                val sysNight = readSystemNightMode(overrideConfig)
                NightSignalState(
                    isNight = sysNight,
                    sourceLabel = "System Theme",
                    detail = if (sysNight) "Head-unit dark theme active" else "Head-unit light theme active",
                )
            }

            NightModeSource.SUNSET_SUNRISE -> evaluateSolarSunsetSunrise()

            NightModeSource.SCHEDULE -> evaluateSchedule(settings)

            NightModeSource.HEADLIGHTS_ILL -> evaluateFytHeadlights(settings.brightnessDimThreshold, overrideConfig)
        }
    }

    private fun evaluateSolarSunsetSunrise(): NightSignalState {
        val nowMs = System.currentTimeMillis()
        val cal = Calendar.getInstance().apply { timeInMillis = nowMs }
        val dayOfYear = cal.get(Calendar.DAY_OF_YEAR)
        val nowMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val tz = TimeZone.getDefault()
        val tzOffsetHours = tz.getOffset(nowMs) / 3_600_000.0

        val (lat, lon, sourceTag) = resolveSolarLocation(tz)
        val times = computeSolarSunTimes(dayOfYear, lat, lon, tzOffsetHours)
        val isNight =
            when {
                times.isPolarNight -> true
                times.isPolarDay -> false
                else -> isWithinNightSchedule(nowMinutes, times.sunsetMinutes, times.sunriseMinutes)
            }
        val detail =
            when {
                times.isPolarNight -> "Polar night ($sourceTag)"
                times.isPolarDay -> "Midnight sun ($sourceTag)"
                else ->
                    "Sunrise ${formatMinutes12h(times.sunriseMinutes)} • Sunset ${formatMinutes12h(times.sunsetMinutes)} ($sourceTag)"
            }
        return NightSignalState(
            isNight = isNight,
            sourceLabel = "Sunset – Sunrise",
            detail = detail,
        )
    }

    private fun evaluateSchedule(settings: RelaySettings): NightSignalState {
        val cal = Calendar.getInstance()
        val nowMinutes = cal.get(Calendar.HOUR_OF_DAY) * 60 + cal.get(Calendar.MINUTE)
        val nightStart = settings.scheduleNightStartMinutes
        val dayStart = settings.scheduleDayStartMinutes
        val isNight = isWithinNightSchedule(nowMinutes, nightStart, dayStart)
        return NightSignalState(
            isNight = isNight,
            sourceLabel = "Schedule",
            detail = "Night ${formatMinutes12h(nightStart)} – ${formatMinutes12h(dayStart)}",
        )
    }

    private fun resolveSolarLocation(tz: TimeZone): Triple<Double, Double, String> {
        val liveFix = readLastKnownLocation()
        if (liveFix != null) {
            prefs.saveLastLocation(liveFix.latitude, liveFix.longitude)
            return Triple(liveFix.latitude, liveFix.longitude, "GPS")
        }
        val cached = prefs.getLastLocation()
        if (cached != null) {
            return Triple(cached.first, cached.second, "Cached GPS")
        }
        // Fallback before first GPS fix: estimate longitude from standard timezone meridian (15 deg/hr)
        val stdOffsetHours = tz.rawOffset / 3_600_000.0
        val estimatedLon = (stdOffsetHours * 15.0).coerceIn(-180.0, 180.0)
        return Triple(DEFAULT_FALLBACK_LATITUDE, estimatedLon, "Timezone est.")
    }

    @SuppressLint("MissingPermission")
    private fun readLastKnownLocation(): Location? {
        val hasFine =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        val hasCoarse =
            ContextCompat.checkSelfPermission(appContext, Manifest.permission.ACCESS_COARSE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        if (!hasFine && !hasCoarse) return null

        val lm = appContext.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return null
        val providers =
            listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER,
            )
        var best: Location? = null
        for (provider in providers) {
            val loc =
                try {
                    lm.getLastKnownLocation(provider)
                } catch (_: Exception) {
                    null
                }
            if (loc != null && (loc.latitude != 0.0 || loc.longitude != 0.0)) {
                if (best == null || loc.time > best.time) {
                    best = loc
                }
            }
        }
        return best
    }

    private fun evaluateFytHeadlights(
        dimThreshold: Int,
        overrideConfig: Configuration?,
    ): NightSignalState {
        val settings = prefs.current
        val syuResult = syuToolkitClient?.readHeadlightState()
        val syuDiag = syuToolkitClient?.diagnosticToken() ?: "Syu:off"
        val learnedSettingResult = readLearnedCustomSetting(settings)
        val propResult = readFytIllSystemProp()
        val uiManager = appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        val uiModeNightVal = uiManager?.nightMode ?: -1
        val secureUiNight = readSecureUiNightMode()
        val configNight = readSystemNightMode(overrideConfig)
        val lux = latestLux
        val brightness = readScreenBrightness()
        val diag =
            formatDiagnosticSummary(
                syuDiag = syuDiag,
                broadcastIll = lastBroadcastIll,
                propResult = propResult,
                uiModeNightVal = uiModeNightVal,
                secureUiNight = secureUiNight,
                configNight = configNight,
                lux = lux,
                brightness = brightness,
            )

        // Layer 0: Direct FYT com.syu.ms Binder IPC (MODULE_MAIN U_LAMPLET=4 or user-detected CANBUS/Main code)
        if (syuResult != null) {
            val (syuSource, illOn) = syuResult
            return NightSignalState(
                isNight = illOn,
                sourceLabel = "Headlights ($syuSource)",
                detail = if (illOn) "Headlights on" else "Headlights off",
                diagnosticSummary = diag,
            )
        }

        // Layer 0b: User-detected Android Settings key from 1-tap scanner
        if (learnedSettingResult != null) {
            val (keyLabel, illOn) = learnedSettingResult
            return NightSignalState(
                isNight = illOn,
                sourceLabel = "Headlights ($keyLabel)",
                detail = if (illOn) "Headlights on" else "Headlights off",
                diagnosticSummary = diag,
            )
        }

        // Layer 1: Direct FYT MCU / CANBUS illumination broadcast
        lastBroadcastIll?.let { illOn ->
            return NightSignalState(
                isNight = illOn,
                sourceLabel = "Headlights (MCU)",
                detail = if (illOn) "Headlights on" else "Headlights off",
                diagnosticSummary = diag,
            )
        }

        // Layer 2: FYT illumination system property
        if (propResult != null) {
            val (propKey, illOn) = propResult
            return NightSignalState(
                isNight = illOn,
                sourceLabel = "Headlights ($propKey)",
                detail = if (illOn) "Headlights on" else "Headlights off",
                diagnosticSummary = diag,
            )
        }

        // Layer 3: Android UiModeManager / Settings.Secure.ui_night_mode / Configuration
        val systemSaysNight =
            uiModeNightVal == UiModeManager.MODE_NIGHT_YES ||
                secureUiNight == UiModeManager.MODE_NIGHT_YES ||
                configNight
        if (systemSaysNight) {
            seenUiModeNight = true
            return NightSignalState(
                isNight = true,
                sourceLabel = "Headlights (System UI)",
                detail = "Night mode active",
                diagnosticSummary = diag,
            )
        }
        val systemExplicitDay =
            seenUiModeNight &&
                (uiModeNightVal == UiModeManager.MODE_NIGHT_NO || secureUiNight == UiModeManager.MODE_NIGHT_NO) &&
                !configNight
        if (systemExplicitDay) {
            return NightSignalState(
                isNight = false,
                sourceLabel = "Headlights (System UI)",
                detail = "Headlights off",
                diagnosticSummary = diag,
            )
        }

        // Layer 4: Virtual FYT / Android Light Sensor (used by Headunit Reloaded on FYT UIS7862)
        if (lux != null) {
            val dark = lux <= LIGHT_SENSOR_DARK_LUX
            return NightSignalState(
                isNight = dark,
                sourceLabel = "Headlights (Light Sensor)",
                detail = if (dark) "Low light (${lux.roundToInt()} lux)" else "Bright (${lux.roundToInt()} lux)",
                diagnosticSummary = diag,
            )
        }

        // Layer 5: Backlight dimmer step fallback (FYT com.syu.ms drops SCREEN_BRIGHTNESS on ILL+)
        if (brightness >= 0) {
            val dimmed = brightness <= dimThreshold
            return NightSignalState(
                isNight = dimmed,
                sourceLabel = "Headlights (Dimmer)",
                detail = "Dashboard brightness $brightness / 255",
                diagnosticSummary = diag,
            )
        }

        return NightSignalState(
            isNight = false,
            sourceLabel = "Headlights",
            detail = "No active illumination signal",
            diagnosticSummary = diag,
        )
    }

    private fun buildDiagnosticSummary(overrideConfig: Configuration?): String {
        val uiManager = appContext.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
        return formatDiagnosticSummary(
            syuDiag = syuToolkitClient?.diagnosticToken() ?: "Syu:off",
            broadcastIll = lastBroadcastIll,
            propResult = readFytIllSystemProp(),
            uiModeNightVal = uiManager?.nightMode ?: -1,
            secureUiNight = readSecureUiNightMode(),
            configNight = readSystemNightMode(overrideConfig),
            lux = latestLux,
            brightness = readScreenBrightness(),
        )
    }

    private fun formatDiagnosticSummary(
        syuDiag: String,
        broadcastIll: Boolean?,
        propResult: Pair<String, Boolean>?,
        uiModeNightVal: Int,
        secureUiNight: Int,
        configNight: Boolean,
        lux: Float?,
        brightness: Int,
    ): String {
        val uiStr =
            when {
                uiModeNightVal == UiModeManager.MODE_NIGHT_YES || secureUiNight == 2 || configNight -> "Night"
                uiModeNightVal == UiModeManager.MODE_NIGHT_NO || secureUiNight == 1 -> "Day"
                uiModeNightVal == UiModeManager.MODE_NIGHT_AUTO || secureUiNight == 0 -> "Auto"
                else -> "n/a"
            }
        val brightStr = if (brightness >= 0) "$brightness/255" else "n/a"
        val propStr =
            when {
                broadcastIll != null -> "bcast:${if (broadcastIll) "ON" else "OFF"}"
                propResult != null -> "${propResult.first}=${if (propResult.second) "1" else "0"}"
                else -> "none"
            }
        return buildString {
            append(syuDiag)
            append(" • UI:")
            append(uiStr)
            if (lux != null) {
                append(" • Lux:")
                append(lux.roundToInt())
            }
            append(" • Bright:")
            append(brightStr)
            if (propStr != "none") {
                append(" • ILL:")
                append(propStr)
            }
        }
    }

    private fun readLearnedCustomSetting(settings: RelaySettings): Pair<String, Boolean>? {
        val ns = settings.customHeadlightSettingNamespace
        val key = settings.customHeadlightSettingKey
        val onVal = settings.customHeadlightSettingOnValue
        if (ns.isBlank() || key.isBlank() || onVal.isBlank()) return null
        val current =
            try {
                when (ns) {
                    "system" -> Settings.System.getString(appContext.contentResolver, key)
                    "secure" -> Settings.Secure.getString(appContext.contentResolver, key)
                    "global" -> Settings.Global.getString(appContext.contentResolver, key)
                    else -> null
                }
            } catch (_: Exception) {
                null
            } ?: return null
        return key to (current == onVal)
    }

    private fun readSystemNightMode(overrideConfig: Configuration?): Boolean {
        val cfg = overrideConfig ?: appContext.resources.configuration
        return (cfg.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun readSecureUiNightMode(): Int =
        try {
            Settings.Secure.getInt(appContext.contentResolver, "ui_night_mode", -1)
        } catch (_: Exception) {
            -1
        }

    private fun readScreenBrightness(): Int =
        try {
            Settings.System.getInt(appContext.contentResolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        } catch (_: Exception) {
            -1
        }

    private fun extractIlluminationFlag(intent: Intent): Boolean? {
        val extras = intent.extras ?: return null
        val keys = listOf("ill", "ILL", "lamp", "light", "state", "status", "night", "headlight")
        for (k in keys) {
            if (!extras.containsKey(k)) continue
            @Suppress("DEPRECATION")
            val raw = extras.get(k)
            when (raw) {
                is Boolean -> return raw
                is Int -> return raw != 0
                is String -> {
                    val lower = raw.trim().lowercase(Locale.US)
                    if (lower in listOf("1", "true", "on", "night")) return true
                    if (lower in listOf("0", "false", "off", "day")) return false
                }
            }
        }
        return null
    }

    private fun readFytIllSystemProp(): Pair<String, Boolean>? {
        val method = sysPropGetMethod ?: return null
        val candidates =
            listOf(
                "sys.fyt.ill",
                "persist.fyt.ill",
                "sys.car.ill",
                "persist.sys.fyt.ill",
                "sys.syu.ill",
                "sys.fyt.lamp",
                "sys.car.headlight",
            )
        return try {
            for (key in candidates) {
                val value = (method.invoke(null, key, "") as? String)?.trim().orEmpty()
                if (value == "1" || value.equals("true", ignoreCase = true) || value.equals("on", ignoreCase = true)) {
                    return key to true
                }
                if (value == "0" || value.equals("false", ignoreCase = true) || value.equals("off", ignoreCase = true)) {
                    return key to false
                }
            }
            null
        } catch (_: Exception) {
            null
        }
    }

    companion object {
        private const val POLL_INTERVAL_MS = 10_000L
        private const val LIGHT_SENSOR_DARK_LUX = 10f
        private const val DEFAULT_FALLBACK_LATITUDE = 43.0
        private const val SOLAR_ZENITH_DEG = 90.833

        /**
         * NOAA solar sunrise/sunset algorithm (offline, DST-aware via [tzOffsetHours]).
         * Accurate within ~1–2 minutes across non-polar latitudes.
         */
        internal fun computeSolarSunTimes(
            dayOfYear: Int,
            latitudeDeg: Double,
            longitudeDeg: Double,
            tzOffsetHours: Double,
        ): SolarSunTimes {
            val gamma = (2.0 * PI / 365.0) * (dayOfYear - 1)
            val eqTimeMinutes =
                229.18 * (
                    0.000075 +
                        0.001868 * cos(gamma) -
                        0.032077 * sin(gamma) -
                        0.014615 * cos(2.0 * gamma) -
                        0.040849 * sin(2.0 * gamma)
                )
            val declRad =
                0.006918 -
                    0.399912 * cos(gamma) +
                    0.070257 * sin(gamma) -
                    0.006758 * cos(2.0 * gamma) +
                    0.000907 * sin(2.0 * gamma) -
                    0.002697 * cos(3.0 * gamma) +
                    0.00148 * sin(3.0 * gamma)

            val latRad = Math.toRadians(latitudeDeg.coerceIn(-89.9, 89.9))
            val cosHa =
                (cos(Math.toRadians(SOLAR_ZENITH_DEG)) / (cos(latRad) * cos(declRad))) -
                    tan(latRad) * tan(declRad)

            if (cosHa > 1.0) {
                return SolarSunTimes(sunriseMinutes = 0, sunsetMinutes = 0, isPolarNight = true)
            }
            if (cosHa < -1.0) {
                return SolarSunTimes(sunriseMinutes = 0, sunsetMinutes = 0, isPolarDay = true)
            }

            val haDeg = Math.toDegrees(acos(cosHa))
            val solarNoonUtcMin = 720.0 - 4.0 * longitudeDeg - eqTimeMinutes
            val tzMinutes = tzOffsetHours * 60.0
            val sunriseLocal = normalizeMinutes((solarNoonUtcMin - 4.0 * haDeg + tzMinutes).roundToInt())
            val sunsetLocal = normalizeMinutes((solarNoonUtcMin + 4.0 * haDeg + tzMinutes).roundToInt())
            return SolarSunTimes(sunriseMinutes = sunriseLocal, sunsetMinutes = sunsetLocal)
        }

        /**
         * Returns true if [nowMinutes] (0..1439) falls inside the night window from
         * [nightStartMinutes] until [dayStartMinutes], handling overnight wrap-around.
         */
        internal fun isWithinNightSchedule(
            nowMinutes: Int,
            nightStartMinutes: Int,
            dayStartMinutes: Int,
        ): Boolean {
            val now = normalizeMinutes(nowMinutes)
            val start = normalizeMinutes(nightStartMinutes)
            val end = normalizeMinutes(dayStartMinutes)
            if (start == end) return false
            return if (start > end) {
                now >= start || now < end
            } else {
                now in start until end
            }
        }

        fun formatMinutes12h(totalMinutes: Int): String {
            val normalized = normalizeMinutes(totalMinutes)
            val hour24 = normalized / 60
            val minute = normalized % 60
            val amPm = if (hour24 < 12) "AM" else "PM"
            val hour12 =
                when (val h = hour24 % 12) {
                    0 -> 12
                    else -> h
                }
            return String.format(Locale.US, "%d:%02d %s", hour12, minute, amPm)
        }

        private fun normalizeMinutes(minutes: Int): Int = ((minutes % 1440) + 1440) % 1440
    }
}
