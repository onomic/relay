package com.carlink

import android.Manifest
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.carlink.logging.FileLogManager
import com.carlink.logging.LogPreset
import com.carlink.logging.Logger
import com.carlink.logging.LoggingPreferences
import com.carlink.logging.apply
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import com.carlink.media.MediaSessionManager
import com.carlink.platform.DecoderCompat
import com.carlink.platform.PlatformDetector
import com.carlink.protocol.AdapterConfig
import com.carlink.protocol.KnownDevices
import com.carlink.relay.ConnectionMode
import com.carlink.relay.DecodingMethod
import com.carlink.relay.NightModeMonitor
import com.carlink.relay.RelayAutomation
import com.carlink.relay.RelayPreferences
import com.carlink.ui.MainScreen
import com.carlink.ui.ProjectionQuickSheetOverlay
import com.carlink.ui.SettingsScreen
import com.carlink.ui.components.rememberVideoSurfaceState
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.ui.settings.AdapterNameMode
import com.carlink.ui.settings.DisplayMode
import com.carlink.ui.settings.DisplayModePreference
import com.carlink.ui.settings.MicSourceConfig
import com.carlink.ui.settings.VideoResolutionConfig
import com.carlink.ui.settings.WiFiBandConfig
import com.carlink.ui.theme.CarlinkTheme
import com.carlink.util.IconAssets
import com.carlink.util.LogCallback
import com.carlink.util.WindowMetricsCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Main Activity — Entry Point for Relay.
 */
@Suppress("TooManyFunctions")
class MainActivity : ComponentActivity() {
    private var carlinkManager: CarlinkManager? = null
    private var fileLogManager: FileLogManager? = null
    private var mediaSessionManager: MediaSessionManager? = null

    private val mediaSessionLogCallback =
        object : LogCallback {
            override fun log(message: String) {
                logInfo(message, tag = "MEDIA_SESSION")
            }

            override fun log(
                tag: String,
                message: String,
            ) {
                logInfo(message, tag = tag)
            }
        }

    private var currentDisplayMode: DisplayMode = DisplayMode.STATUS_BAR_HIDDEN

    private val carlinkManagerState = mutableStateOf<CarlinkManager?>(null)
    private val displayModeState = mutableStateOf(DisplayMode.STATUS_BAR_HIDDEN)

    private lateinit var nightModeMonitor: NightModeMonitor

    private var pendingReinitRunnable: Runnable? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private var managerInitGeneration = 0

    // Cached once per Activity lifetime so tier-2 reinits don't re-read APK assets
    private var cachedIcons: Triple<ByteArray?, ByteArray?, ByteArray?>? = null

    private val locationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { isGranted ->
            logInfo("Location permission ${if (isGranted) "granted" else "denied"}", tag = "MAIN")
            if (isGranted && ::nightModeMonitor.isInitialized) {
                nightModeMonitor.refreshNow()
            }
        }

    private val micPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission(),
        ) { isGranted ->
            logInfo("Microphone permission ${if (isGranted) "granted" else "denied"}", tag = "MAIN")
            if (isGranted) {
                carlinkManager?.onMicrophonePermissionGranted()
            }
            requestLocationPermission()
        }

    private val usbDetachReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(
                context: Context,
                intent: Intent,
            ) {
                if (UsbManager.ACTION_USB_DEVICE_DETACHED == intent.action) {
                    val device =
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
                        } else {
                            @Suppress("DEPRECATION")
                            intent.getParcelableExtra(UsbManager.EXTRA_DEVICE)
                        }

                    device?.let {
                        if (KnownDevices.isKnownDevice(it.vendorId, it.productId)) {
                            logWarn(
                                "[USB_DETACH] Carlinkit device detached: VID=0x${it.vendorId.toString(16)} " +
                                    "PID=0x${it.productId.toString(16)} path=${it.deviceName}",
                                tag = "MAIN",
                            )
                            carlinkManager?.onUsbDeviceDetached()
                        }
                    }
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        enableEdgeToEdge()
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        initializeLogging()

        nightModeMonitor =
            NightModeMonitor(this) { isNight, force ->
                carlinkManager?.setNightMode(isNight, force = force)
            }
        nightModeMonitor.start()

        loadAndApplyDisplayMode()

        // Create CarlinkManager immediately on next decorView tick (fast path skips MediaCodec probe
        // on normal/7862 resolutions <= 1920x1088 so UI paints on frame 1 with zero black delay).
        window.decorView.post {
            if (!isDestroyed && !isFinishing) {
                initializeCarlinkManager()
            }
        }

        requestMicrophonePermission()
        registerUsbDetachReceiver()

        setContent {
            val manager = carlinkManagerState.value
            val displayMode = displayModeState.value
            CarlinkTheme {
                Surface(modifier = Modifier.fillMaxSize(), color = Color.Black) {
                    if (manager != null) {
                        CarlinkApp(
                            carlinkManager = manager,
                            fileLogManager = fileLogManager,
                            displayMode = displayMode,
                            nightModeMonitor = nightModeMonitor,
                            onReinitForDisplayMode = ::reinitializeForDisplayMode,
                            onResetConnection = { reinitializeForDisplayMode(currentDisplayMode) },
                        )
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        applyDisplayMode(currentDisplayMode)
    }

    override fun onStart() {
        super.onStart()
        RelayAutomation.onMainActivityStarted()
        logInfo("[LIFECYCLE] onStart - resuming video", tag = "MAIN")
        carlinkManager?.resumeVideo()
    }

    override fun onStop() {
        super.onStop()
        RelayAutomation.onMainActivityStopped()
        logInfo("[LIFECYCLE] onStop - pausing video", tag = "MAIN")
        carlinkManager?.pauseVideo()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::nightModeMonitor.isInitialized) {
            nightModeMonitor.onConfigurationChanged(newConfig)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val keyCode = event.keyCode
        val isTrackOrVoiceCandidate =
            keyCode == KeyEvent.KEYCODE_MEDIA_FAST_FORWARD ||
                keyCode == KeyEvent.KEYCODE_MEDIA_REWIND ||
                keyCode == KeyEvent.KEYCODE_VOICE_ASSIST ||
                keyCode == KeyEvent.KEYCODE_SEARCH ||
                keyCode == KeyEvent.KEYCODE_MEDIA_NEXT ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PREVIOUS ||
                keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE ||
                keyCode == KeyEvent.KEYCODE_VOLUME_UP ||
                keyCode == KeyEvent.KEYCODE_VOLUME_DOWN

        if (isTrackOrVoiceCandidate && event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
            RelayAutomation.reportHardwareKey(keyCode)
        }

        val manager = carlinkManager
        val relaySettings = RelayPreferences.getInstance(this).current
        if (manager != null && manager.state == CarlinkManager.State.STREAMING) {
            if (relaySettings.isVoiceBridgeEnabled && relaySettings.steeringWheelVoiceKey.matches(keyCode)) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                    manager.handleConfiguredVoiceKey(keyCode)
                }
                return true
            }
            if (relaySettings.volumeKeysSwitchTrack) {
                if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        manager.sendMediaNext()
                    }
                    return true
                }
                if (keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) {
                    if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) {
                        manager.sendMediaPrev()
                    }
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            val manager = carlinkManager
            if (manager != null && manager.state == CarlinkManager.State.DISCONNECTED) {
                logInfo("[LIFECYCLE] Manager disconnected — auto-starting connection", tag = "MAIN")
                CoroutineScope(Dispatchers.IO).launch {
                    manager.start()
                }
            }
        } else if (intent.action?.startsWith("com.relay.drive.") == true) {
            RelayAutomation.handleCommandIntent(this, intent)
        }
    }

    override fun onDestroy() {
        super.onDestroy()

        managerInitGeneration++
        pendingReinitRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReinitRunnable = null

        if (::nightModeMonitor.isInitialized) {
            nightModeMonitor.stop()
        }
        RelayAutomation.onMainActivityStopped()
        RelayAutomation.attachManager(null)

        unregisterUsbDetachReceiver()

        carlinkManager?.release()
        carlinkManager = null
        mediaSessionManager?.release()
        mediaSessionManager = null
        fileLogManager?.release()

        logInfo("MainActivity destroyed", tag = "MAIN")
    }

    private fun initializeLogging() {
        val packageInfo = packageManager.getPackageInfo(packageName, 0)
        val appVersion = "${packageInfo.versionName}+${packageInfo.longVersionCode}"

        fileLogManager =
            FileLogManager(
                context = this,
                sessionPrefix = "carlink",
                appVersion = appVersion,
            )

        val isDebugBuild = BuildConfig.DEBUG
        Logger.setDebugLoggingEnabled(isDebugBuild)
        if (!isDebugBuild) {
            LogPreset.SILENT.apply()
        }

        val prefs = LoggingPreferences.getInstance(this)
        val preset = prefs.logLevelFlow.value
        preset.apply()
        if (prefs.loggingEnabledFlow.value) {
            CoroutineScope(Dispatchers.IO).launch {
                fileLogManager?.enable()
            }
        }

        logInfo("Relay starting - version $appVersion", tag = "MAIN")
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun initializeCarlinkManager() {
        val bounds = WindowMetricsCompat.displayBounds(windowManager)
        val windowInsets = WindowMetricsCompat.stableWindowInsets(windowManager, window.decorView)

        val systemBarInsets =
            windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
        val cutoutInsets =
            windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.displayCutout())
        val chromeInsets =
            windowInsets.getInsetsIgnoringVisibility(
                WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout(),
            )

        val videoWidth: Int
        val videoHeight: Int
        val safeInsetTop: Int
        val safeInsetBottom: Int
        val safeInsetLeft: Int
        val safeInsetRight: Int

        when (currentDisplayMode) {
            DisplayMode.SYSTEM_UI_VISIBLE -> {
                videoWidth = bounds.width() - chromeInsets.left - chromeInsets.right
                videoHeight = bounds.height() - chromeInsets.top - chromeInsets.bottom
                safeInsetTop = 0
                safeInsetBottom = 0
                safeInsetLeft = 0
                safeInsetRight = 0
            }

            DisplayMode.STATUS_BAR_HIDDEN -> {
                videoWidth = bounds.width() - systemBarInsets.left - systemBarInsets.right
                videoHeight = bounds.height() - systemBarInsets.bottom
                safeInsetTop = cutoutInsets.top
                safeInsetBottom = 0
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }

            DisplayMode.NAV_BAR_HIDDEN -> {
                videoWidth = bounds.width()
                videoHeight = bounds.height() - systemBarInsets.top
                safeInsetTop = maxOf(0, cutoutInsets.top - systemBarInsets.top)
                safeInsetBottom = cutoutInsets.bottom
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }

            DisplayMode.FULLSCREEN_IMMERSIVE -> {
                videoWidth = bounds.width()
                videoHeight = bounds.height()
                safeInsetTop = cutoutInsets.top
                safeInsetBottom = cutoutInsets.bottom
                safeInsetLeft = cutoutInsets.left
                safeInsetRight = cutoutInsets.right
            }
        }

        val evenWidth = videoWidth and 1.inv()
        val evenHeight = videoHeight and 1.inv()

        val (icon120, icon180, icon256) =
            cachedIcons ?: IconAssets.loadIcons(this).also { cachedIcons = it }

        val userConfig = AdapterConfigPreference.getInstance(this).getUserConfigSync()
        val userSelectedResolution = !userConfig.videoResolution.isAuto
        val (requestedWidth, requestedHeight) =
            if (userConfig.videoResolution.isAuto) {
                Pair(evenWidth, evenHeight)
            } else {
                Pair(userConfig.videoResolution.width, userConfig.videoResolution.height)
            }

        val generation = ++managerInitGeneration

        fun completeInit(
            configWidth: Int,
            configHeight: Int,
        ) {
            val decoderClamped = configWidth != requestedWidth || configHeight != requestedHeight
            val configPinned = userSelectedResolution || decoderClamped

            val viewAreaData = buildViewAreaData(configWidth, configHeight)
            val safeAreaData =
                if (configPinned && evenWidth > 0 && evenHeight > 0) {
                    val scaleX = configWidth.toFloat() / evenWidth.toFloat()
                    val scaleY = configHeight.toFloat() / evenHeight.toFloat()
                    buildSafeAreaData(
                        configWidth,
                        configHeight,
                        (safeInsetTop * scaleY).toInt(),
                        (safeInsetBottom * scaleY).toInt(),
                        (safeInsetLeft * scaleX).toInt(),
                        (safeInsetRight * scaleX).toInt(),
                    )
                } else {
                    buildSafeAreaData(configWidth, configHeight, safeInsetTop, safeInsetBottom, safeInsetLeft, safeInsetRight)
                }

            val micType =
                when (userConfig.micSource) {
                    MicSourceConfig.APP -> "os"
                    MicSourceConfig.PHONE -> "box"
                }
            val wifiType =
                when (userConfig.wifiBand) {
                    WiFiBandConfig.BAND_5GHZ -> "5ghz"
                    WiFiBandConfig.BAND_24GHZ -> "24ghz"
                }

            val adapterPref = AdapterConfigPreference.getInstance(this)
            val relaySettings = RelayPreferences.getInstance(this).current
            val effectiveDpi = adapterPref.getEffectiveDpiSync()
            val effectiveAutoConnect =
                relaySettings.connectionMode == ConnectionMode.AUTOMATIC && userConfig.autoConnect

            val config =
                AdapterConfig(
                    width = configWidth,
                    height = configHeight,
                    fps = userConfig.fps.fps,
                    dpi = effectiveDpi,
                    userSelectedResolution = configPinned,
                    icon120Data = icon120,
                    icon180Data = icon180,
                    icon256Data = icon256,
                    gpsFixScriptData = null,
                    patchedIap2BinaryData = null,
                    oemIconVisible = true,
                    audioTransferMode = userConfig.audioTransferMode,
                    sampleRate = 48000,
                    micType = micType,
                    wifiType = wifiType,
                    wifiChannel = userConfig.wifiChannel,
                    callQuality = userConfig.callQuality.value,
                    mediaDelay = userConfig.mediaDelay.delayMs,
                    viewAreaData = viewAreaData,
                    safeAreaData = safeAreaData,
                    gpsForwarding = userConfig.gpsForwarding,
                    aaMaxTier = userConfig.aaResolutionTier.shortEdge,
                    overrideAdapterName = userConfig.adapterNameMode == AdapterNameMode.CUSTOM,
                    btName = userConfig.customBtName,
                    wifiName = userConfig.customWifiName,
                    chargeMode = userConfig.chargeMode.value,
                    autoConnect = effectiveAutoConnect,
                    autoPlay = userConfig.autoPlay,
                    initialNightMode = nightModeMonitor.signalState.value.isNight,
                )

            logInfo(
                "[WINDOW] Bounds: ${bounds.width()}x${bounds.height()}, Video: ${evenWidth}x$evenHeight, " +
                    "DisplayMode: ${currentDisplayMode.name}, Config: ${config.width}x${config.height}@${config.fps}fps ${config.dpi}dpi",
                tag = "MAIN",
            )

            applyAudioTransferModeToMediaSession(config.audioTransferMode)

            val sessionForManager = if (config.audioTransferMode) null else mediaSessionManager
            carlinkManager =
                CarlinkManager(
                    context = this,
                    initialConfig = config,
                    injectedMediaSessionManager = sessionForManager,
                    initialNightModeProvider = { nightModeMonitor.signalState.value.isNight },
                )
            RelayAutomation.attachManager(carlinkManager)
            carlinkManagerState.value = carlinkManager
            displayModeState.value = currentDisplayMode
        }

        // Fast startup path: resolutions <= 1920x1088 (including FYT UIS7862 768x820) are well
        // within every H.264 hardware decoder's 8192-macroblock ceiling — skip the throwaway
        // MediaCodec HAL probe so the Relay cockpit renders immediately on frame 1.
        val needsDecoderProbe = requestedWidth.toLong() * requestedHeight.toLong() > 1920L * 1088L
        if (!needsDecoderProbe) {
            completeInit(requestedWidth, requestedHeight)
            return
        }

        val platformInfo = PlatformDetector.detect(this)
        val selectedDecoderName =
            if (RelayPreferences.getInstance(this).current.decodingMethod == DecodingMethod.SOFTWARE) {
                PlatformDetector.detectSoftwareH264DecoderName() ?: "c2.android.avc.decoder"
            } else {
                platformInfo.hardwareH264DecoderName
            }

        DecoderCompat.adjustAsync(
            requestedWidth,
            requestedHeight,
            selectedDecoderName,
            mainHandler,
        ) { (configWidth, configHeight) ->
            if (generation != managerInitGeneration || isDestroyed || isFinishing) {
                return@adjustAsync
            }
            completeInit(configWidth, configHeight)
        }
    }

    private fun applyAudioTransferModeToMediaSession(audioTransferMode: Boolean) {
        if (!audioTransferMode) {
            if (mediaSessionManager == null) {
                mediaSessionManager =
                    MediaSessionManager(applicationContext, mediaSessionLogCallback).apply {
                        initialize()
                    }
            }
        } else {
            mediaSessionManager?.setInactive()
        }
    }

    fun reinitializeForDisplayMode(newMode: DisplayMode) {
        pendingReinitRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingReinitRunnable = null

        val displayModeChanged = newMode != currentDisplayMode
        logInfo(
            "[DISPLAY_REINIT] Begin — switching from ${currentDisplayMode.name} to ${newMode.name}" +
                " (displayModeChanged=$displayModeChanged)",
            tag = "MAIN",
        )

        if (displayModeChanged) {
            val adapterConfigPref = AdapterConfigPreference.getInstance(this)
            val currentRes = adapterConfigPref.getUserConfigSync().videoResolution
            if (!currentRes.isAuto) {
                adapterConfigPref.setVideoResolutionSync(VideoResolutionConfig.AUTO)
            }
        }

        managerInitGeneration++
        val oldManager = carlinkManager
        if (oldManager != null) {
            carlinkManagerState.value = null
            oldManager.release()
            carlinkManager = null
        }

        currentDisplayMode = newMode
        applyDisplayMode(newMode)

        val reinitRunnable =
            Runnable {
                if (!isDestroyed && !isFinishing) {
                    initializeCarlinkManager()
                }
                pendingReinitRunnable = null
            }
        pendingReinitRunnable = reinitRunnable
        mainHandler.postDelayed(reinitRunnable, 200)
    }

    private fun buildViewAreaData(
        width: Int,
        height: Int,
    ): ByteArray =
        ByteBuffer
            .allocate(24)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(width)
            .putInt(height)
            .putInt(width)
            .putInt(height)
            .putInt(0)
            .putInt(0)
            .array()

    @Suppress("LongParameterList")
    private fun buildSafeAreaData(
        videoW: Int,
        videoH: Int,
        insetTop: Int,
        insetBottom: Int,
        insetLeft: Int,
        insetRight: Int,
    ): ByteArray {
        val safeW = videoW - insetLeft - insetRight
        val safeH = videoH - insetTop - insetBottom
        val hasInsets = (insetTop or insetBottom or insetLeft or insetRight) != 0
        return ByteBuffer
            .allocate(20)
            .order(ByteOrder.LITTLE_ENDIAN)
            .putInt(safeW)
            .putInt(safeH)
            .putInt(insetLeft)
            .putInt(insetTop)
            .putInt(if (hasInsets) 1 else 0)
            .array()
    }

    private fun requestMicrophonePermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        ) {
            requestLocationPermission()
        } else {
            micPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    private fun requestLocationPermission() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            locationPermissionLauncher.launch(Manifest.permission.ACCESS_FINE_LOCATION)
        }
    }

    private fun loadAndApplyDisplayMode() {
        currentDisplayMode = DisplayModePreference.getInstance(this).getDisplayModeSync()
        displayModeState.value = currentDisplayMode
        applyDisplayMode(currentDisplayMode)
    }

    private fun applyDisplayMode(mode: DisplayMode) {
        val windowInsetsController = WindowCompat.getInsetsController(window, window.decorView)
        val lp = window.attributes
        val edgeToEdgeCutoutMode =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            } else {
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }

        when (mode) {
            DisplayMode.SYSTEM_UI_VISIBLE -> {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
                window.attributes = lp
                windowInsetsController.show(WindowInsetsCompat.Type.systemBars())
            }

            DisplayMode.STATUS_BAR_HIDDEN -> {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.hide(WindowInsetsCompat.Type.statusBars())
                windowInsetsController.show(WindowInsetsCompat.Type.navigationBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }

            DisplayMode.NAV_BAR_HIDDEN -> {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.show(WindowInsetsCompat.Type.statusBars())
                windowInsetsController.hide(WindowInsetsCompat.Type.navigationBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }

            DisplayMode.FULLSCREEN_IMMERSIVE -> {
                WindowCompat.setDecorFitsSystemWindows(window, false)
                lp.layoutInDisplayCutoutMode = edgeToEdgeCutoutMode
                window.attributes = lp
                windowInsetsController.hide(WindowInsetsCompat.Type.systemBars())
                windowInsetsController.systemBarsBehavior =
                    WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        }
    }

    private fun registerUsbDetachReceiver() {
        val filter = IntentFilter(UsbManager.ACTION_USB_DEVICE_DETACHED)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(usbDetachReceiver, filter, RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(usbDetachReceiver, filter)
        }
    }

    private fun unregisterUsbDetachReceiver() {
        try {
            unregisterReceiver(usbDetachReceiver)
        } catch (_: IllegalArgumentException) {
        }
    }
}

@Suppress("LongParameterList", "LongMethod")
@Composable
fun CarlinkApp(
    carlinkManager: CarlinkManager,
    fileLogManager: FileLogManager?,
    displayMode: DisplayMode,
    nightModeMonitor: NightModeMonitor,
    onReinitForDisplayMode: (DisplayMode) -> Unit = {},
    onResetConnection: () -> Unit = {},
) {
    var connectionState by remember(carlinkManager) { mutableStateOf(carlinkManager.state) }
    var projectionDismissed by remember(carlinkManager) { mutableStateOf(false) }
    var openSettingsDirectly by remember(carlinkManager) { mutableStateOf(false) }
    var showQuickSheet by remember(carlinkManager) { mutableStateOf(false) }

    val streaming = connectionState == CarlinkManager.State.STREAMING
    val showProjection = streaming && !projectionDismissed

    LaunchedEffect(streaming) {
        if (streaming) {
            // Initial Day/Night is pre-seeded via /tmp/night_mode during dongle init so
            // Android Auto Coolwalk boots cleanly without a mid-startup uiMode restart.
            // After Coolwalk has settled, only transmit if the state actually changed
            // while the phone was connecting.
            delay(4_500L)
            nightModeMonitor.syncCurrentStateToAdapter(onlyIfChanged = true)
        } else {
            showQuickSheet = false
            if (projectionDismissed) {
                projectionDismissed = false
            }
        }
    }

    val surfaceState = rememberVideoSurfaceState()

    val hostUiRequested: () -> Unit =
        remember(carlinkManager) {
            {
                if (connectionState == CarlinkManager.State.STREAMING && !projectionDismissed) {
                    logInfo("[UI_NAV] Host UI requested: revealing dashboard", tag = "UI")
                    projectionDismissed = true
                }
            }
        }

    val returnToProjection: () -> Unit =
        remember(carlinkManager) {
            {
                logInfo("[UI_NAV] Returning to projection", tag = "UI")
                projectionDismissed = false
                carlinkManager.recoverVideoFromOverlay()
            }
        }

    BackHandler(enabled = showProjection && !showQuickSheet) {
        showQuickSheet = true
    }

    BackHandler(enabled = showProjection && showQuickSheet) {
        showQuickSheet = false
    }

    BackHandler(enabled = streaming && projectionDismissed) {
        openSettingsDirectly = false
        returnToProjection()
    }

    Box(modifier = Modifier.fillMaxSize()) {
        MainScreen(
            carlinkManager = carlinkManager,
            displayMode = displayMode,
            onConnectionStateChanged = { connectionState = it },
            onHostUiRequested = hostUiRequested,
            surfaceState = surfaceState,
        )

        if (showProjection && showQuickSheet) {
            ProjectionQuickSheetOverlay(
                carlinkManager = carlinkManager,
                nightModeMonitor = nightModeMonitor,
                onDismiss = { showQuickSheet = false },
                onSwitchDriver = { targetBtMac ->
                    showQuickSheet = false
                    openSettingsDirectly = false
                    projectionDismissed = true
                    carlinkManager.connectToDevice(targetBtMac)
                },
                onOpenDashboard = {
                    showQuickSheet = false
                    openSettingsDirectly = false
                    projectionDismissed = true
                },
                onOpenSettings = {
                    showQuickSheet = false
                    openSettingsDirectly = true
                    projectionDismissed = true
                },
                onReconnect = {
                    showQuickSheet = false
                    CoroutineScope(Dispatchers.IO).launch { carlinkManager.restart() }
                },
            )
        }

        if (!showProjection) {
            SettingsScreen(
                carlinkManager = carlinkManager,
                fileLogManager = fileLogManager,
                nightModeMonitor = nightModeMonitor,
                initialOpenSettings = openSettingsDirectly,
                onConsumedInitialSettings = { openSettingsDirectly = false },
                onReturnToProjection =
                    if (streaming) {
                        {
                            openSettingsDirectly = false
                            returnToProjection()
                        }
                    } else {
                        null
                    },
                onReinitForDisplayMode = onReinitForDisplayMode,
                onResetConnection = onResetConnection,
            )
        }
    }
}
