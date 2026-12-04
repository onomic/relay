package com.carlink

import android.content.Context
import android.hardware.usb.UsbManager
import android.os.PowerManager
import android.view.KeyEvent
import android.view.Surface
import androidx.core.content.edit
import com.carlink.BuildConfig
import com.carlink.audio.DualStreamAudioManager
import com.carlink.audio.MicrophoneCaptureManager
import com.carlink.gnss.GnssForwarder
import com.carlink.logging.Logger
import com.carlink.logging.logDebug
import com.carlink.logging.logError
import com.carlink.logging.logInfo
import com.carlink.logging.logVideoCodec
import com.carlink.logging.logVideoUsb
import com.carlink.logging.logWarn
import com.carlink.media.MediaSessionManager
import com.carlink.media.RelayConnectionService
import com.carlink.platform.AudioConfig
import com.carlink.platform.PlatformDetector
import com.carlink.protocol.AdapterConfig
import com.carlink.protocol.AdapterDriver
import com.carlink.protocol.AudioCommand
import com.carlink.protocol.AudioDataMessage
import com.carlink.protocol.BluetoothPairedListMessage
import com.carlink.protocol.BoxSettingsMessage
import com.carlink.protocol.CommandMapping
import com.carlink.protocol.CommandMessage
import com.carlink.protocol.InfoMessage
import com.carlink.protocol.MediaDataMessage
import com.carlink.protocol.MediaType
import com.carlink.protocol.Message
import com.carlink.protocol.MessageSerializer
import com.carlink.protocol.MultiTouchAction
import com.carlink.protocol.NaviFocusMessage
import com.carlink.protocol.PeerBluetoothAddressMessage
import com.carlink.protocol.PhaseMessage
import com.carlink.protocol.PhoneType
import com.carlink.protocol.PluggedMessage
import com.carlink.protocol.SessionTokenMessage
import com.carlink.protocol.StatusValueMessage
import com.carlink.protocol.AudioRoutingState
import com.carlink.protocol.StreamPurpose
import com.carlink.protocol.UnknownMessage
import com.carlink.protocol.UnpluggedMessage
import com.carlink.protocol.VideoStreamingSignal
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.ui.settings.MicSourceConfig
import com.carlink.ui.settings.SessionSnapshot
import com.carlink.ui.settings.WiFiBandConfig
import com.carlink.usb.UsbDeviceWrapper
import com.carlink.util.AppExecutors
import com.carlink.util.LogCallback
import com.carlink.video.H264Renderer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.util.Timer
import java.util.TimerTask
import java.util.concurrent.atomic.AtomicReference

/**
 * Main Carlink Manager
 *
 * Central orchestrator for the Relay native application:
 * - USB device lifecycle management
 * - Protocol communication via AdapterDriver
 * - Video rendering via H264Renderer
 * - Audio playback via DualStreamAudioManager
 * - Microphone capture for Siri/Google Assistant/calls
 * - Lightweight platform MediaSession for steering-wheel controls
 * - RelayConnectionService foreground-service lifecycle for background stability
 */
@Suppress("LargeClass", "TooManyFunctions")
class CarlinkManager(
    private val context: Context,
    initialConfig: AdapterConfig = AdapterConfig.DEFAULT,
    injectedMediaSessionManager: MediaSessionManager? = null,
    private val initialNightModeProvider: (() -> Boolean)? = null,
) {
    // Config can be updated when actual surface dimensions are known
    private var config: AdapterConfig = initialConfig

    @Volatile private var lastSentNightMode: Boolean? = null

    @Volatile var reportedBtName: String = ""
        private set

    @Volatile var reportedWifiName: String = ""
        private set

    /** Live Wi-Fi channel reported by the adapter in BoxSettings #1 (0 = not yet reported). */
    @Volatile var reportedWifiChannel: Int = 0
        private set

    /** Raw comma-separated ChannelList reported by the adapter in BoxSettings #1 ("" = unknown). */
    @Volatile var reportedChannelList: String = ""
        private set

    @Volatile private var hasTriedAutoRebootRecovery: Boolean = false

    @Volatile private var lastVoiceTriggerMs: Long = 0L

    /** The live or configured WiFi/BT name the adapter advertises — what a phone connects to. */
    val adapterName: String
        get() =
            reportedBtName.ifBlank {
                reportedWifiName.ifBlank {
                    com.carlink.relay.RelayPreferences.getInstance(context).current.lastKnownAdapterBtName.ifBlank {
                        config.btName.ifBlank { config.boxName }
                    }
                }
            }

    @Volatile var statusText: String = ""
        private set

    companion object {
        private val startMutex = Mutex()

        private const val USB_WAIT_PERIOD_MS = 3000L
        private const val PAIR_TIMEOUT_MS = 15000L

        // Auto-reconnect constants
        private const val MAX_RECONNECT_ATTEMPTS = 5
        private const val INITIAL_RECONNECT_DELAY_MS = 2000L // Start with 2 seconds
        private const val MAX_RECONNECT_DELAY_MS = 30000L // Cap at 30 seconds

        // Surface debouncing - wait for size to stabilize before updating codec
        private const val SURFACE_DEBOUNCE_MS = 150L
        private const val VOICE_TRIGGER_DEBOUNCE_MS = 500L

        // AA MOVE rate-limit interval (~60 fps budget).
        private const val AA_TOUCH_THROTTLE_NS = 17_000_000L

        // Pattern C: STREAMING sessions shorter than this are "short-lived" (unstable adapter)
        private const val SHORT_SESSION_THRESHOLD_MS = 10_000L
        // Pattern C: this many consecutive short sessions → "connection unstable"
        private const val SHORT_SESSION_ESCALATION_COUNT = 2

        /**
         * Returns true if [width]x[height] matches any fixed Android Auto H.264 stream tier
         * in either landscape (800x480, 1280x720, 1920x1080) or portrait (480x800, 720x1280, 1080x1920).
         */
        internal fun isAndroidAutoVideoTier(
            width: Int,
            height: Int,
        ): Boolean =
            (width == 1920 && height == 1080) ||
                (width == 1280 && height == 720) ||
                (width == 800 && height == 480) ||
                (width == 1080 && height == 1920) ||
                (width == 720 && height == 1280) ||
                (width == 480 && height == 800)

        /** Parses adapter MDLinkType / DevList type strings into a [PhoneType]. */
        internal fun parseLinkTypeString(linkType: String?): PhoneType? {
            val normalized = linkType?.trim()?.lowercase() ?: return null
            if (normalized.isEmpty()) return null
            return when {
                normalized.contains("androidauto") || normalized.contains("android_auto") || normalized == "aa" ->
                    PhoneType.ANDROID_AUTO
                normalized.contains("carplay") -> PhoneType.CARPLAY
                normalized.contains("hicar") -> PhoneType.HI_CAR
                else -> null
            }
        }

        /**
         * Infers phone type on a mid-session rejoin when video arrives before PLUGGED.
         * Checks all 6 landscape + portrait Android Auto stream tiers first, then falls back
         * to known DevList/connected device metadata before defaulting to CarPlay.
         */
        internal fun inferMidSessionPhoneType(
            videoWidth: Int,
            videoHeight: Int,
            knownDeviceType: PhoneType?,
        ): PhoneType {
            if (isAndroidAutoVideoTier(videoWidth, videoHeight)) {
                return PhoneType.ANDROID_AUTO
            }
            if (knownDeviceType != null && knownDeviceType != PhoneType.UNKNOWN) {
                return knownDeviceType
            }
            return PhoneType.CARPLAY
        }

        /**
         * Guards against storing a connected phone's device name (e.g. "OnePlus Open" / "OnePlusOpen")
         * as the adapter's own Wi-Fi SSID.
         */
        internal fun shouldAcceptAdapterWifiName(
            candidateWifi: String,
            pairedDeviceNames: Iterable<String>,
        ): Boolean {
            val trimmed = candidateWifi.trim()
            if (trimmed.isEmpty()) return false
            val sanitizedCandidate = MessageSerializer.sanitizeAdapterName(trimmed)
            for (rawPeer in pairedDeviceNames) {
                val peerTrimmed = rawPeer.trim()
                if (peerTrimmed.isEmpty()) continue
                if (trimmed.equals(peerTrimmed, ignoreCase = true)) return false
                val sanitizedPeer = MessageSerializer.sanitizeAdapterName(peerTrimmed)
                if (sanitizedCandidate.isNotEmpty() &&
                    sanitizedPeer.isNotEmpty() &&
                    sanitizedCandidate.equals(sanitizedPeer, ignoreCase = true)
                ) {
                    return false
                }
            }
            return true
        }
    }

    /**
     * Connection state enum.
     */
    enum class State {
        DISCONNECTED,
        CONNECTING,
        DEVICE_CONNECTED,
        STREAMING,
    }

    /**
     * Media metadata information.
     */
    data class MediaInfo(
        val songTitle: String?,
        val songArtist: String?,
        val albumName: String?,
        val appName: String?,
        val albumCover: ByteArray?,
        val duration: Long,
        val position: Long,
        val isPlaying: Boolean,
    )

    /**
     * Information about a paired device from the adapter's DevList.
     */
    data class DeviceInfo(
        val btMac: String,
        val name: String,
        val type: String, // "CarPlay", "AndroidAuto", "HiCar"
        val lastConnected: String? = null, // timestamp (CarPlay only)
        val rfcomm: String? = null, // RFCOMM channel (CarPlay only)
    )

    /**
     * Callback interface for Carlink events.
     */
    interface Callback {
        fun onStateChanged(state: State)

        fun onStatusTextChanged(text: String)

        fun onHostUIPressed()

        /** Called when phone type becomes known (PLUGGED) or cleared (disconnect/error). */
        fun onPhoneTypeChanged(phoneType: PhoneType) {}

        /** Called when the adapter's paired device list changes. */
        fun onDeviceListChanged(devices: List<DeviceInfo>) {}
    }

    /**
     * Listener for device management events (device list changes, connection state).
     * Unlike [Callback], multiple listeners can be registered concurrently.
     */
    fun interface DeviceListener {
        fun onDeviceListChanged(devices: List<DeviceInfo>)
    }

    private val deviceListeners = mutableListOf<DeviceListener>()

    fun addDeviceListener(listener: DeviceListener) {
        synchronized(deviceListeners) { deviceListeners.add(listener) }
    }

    fun removeDeviceListener(listener: DeviceListener) {
        synchronized(deviceListeners) { deviceListeners.remove(listener) }
    }

    private fun notifyDeviceListeners() {
        val snapshot = synchronized(deviceListeners) { deviceListeners.toList() }
        snapshot.forEach { it.onDeviceListChanged(_deviceList) }
    }

    /**
     * AA center-crop parameters for SurfaceView oversize/clip layout and touch remapping.
     * Null when not applicable (CarPlay, 16:9 display, or no config yet).
     */
    data class AaCropParams(
        val tierWidth: Int,
        val tierHeight: Int,
        val contentWidth: Int,
        val contentHeight: Int,
        val cropLeft: Int,
        val cropTop: Int,
    )

    // Coroutine scope for async operations
    private val scope = CoroutineScope(Dispatchers.Main)

    // Current state
    private val currentState = AtomicReference(State.DISCONNECTED)
    val state: State get() = currentState.get()

    // Session-scoped unknown data counters — reset on connect, dumped on disconnect
    private var unknownMessageTypeCount = 0
    private var unknownMediaSubtypeCount = 0
    private var unknownCommandCount = 0
    private var unknownAudioCommandCount = 0
    private var unknownPhoneTypeCount = 0
    private var unknownBoxSettingsKeyCount = 0
    private val unknownMessageTypes = mutableSetOf<Int>()     // raw type IDs seen
    private val unknownMediaSubtypes = mutableSetOf<Int>()    // raw subtype IDs seen
    private val unknownCommandIds = mutableSetOf<Int>()       // raw command IDs seen
    private val unknownAudioCommandIds = mutableSetOf<Int>()  // raw audio cmd IDs seen

    // Video frame logging throttle — log every 30th frame to reduce logcat spam
    private var videoFrameCount = 0L

    // Callback
    private var callback: Callback? = null

    // USB
    private val usbManager = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private var usbDevice: UsbDeviceWrapper? = null

    // ---- start()/stop()/release() guard ----
    // start() runs on Dispatchers.IO and spends seconds building a session (findDevice,
    // permission, 200 ms settle, AdapterDriver.start's paced init sequence), while stop(),
    // release(), rebootAdapter() and handleError() can run on the main or USB read thread.
    // Without a guard, stop() during that window found no driver yet (or raced
    // AdapterDriver.start against AdapterDriver.stop, leaking the heartbeat timer and read
    // loop), and start() then left a live AdapterDriver on a stopped/released manager.
    //
    // Rule: while [setupInFlight], start() OWNS adapterDriver/usbDevice. Anyone else who wants
    // the session torn down records [setupAbort] instead of touching them, and start() tears
    // down what it built when its setup ends (finishSetup). Outside setup, teardown paths
    // detach both fields atomically so concurrent teardowns never stop/close the same objects.
    // The lock is only ever held for short non-suspending sections, never across USB init.
    private val lifecycleLock = Any()

    /** Set once by [release] (under [lifecycleLock]); read unlocked as a fast gate. */
    @Volatile private var released = false

    private var setupInFlight = false // guarded by lifecycleLock
    private var setupAbort = SetupAbort.NONE // guarded by lifecycleLock

    /** Teardown requested while start() owned the session; higher ordinal wins on merge. */
    private enum class SetupAbort { NONE, HARD, GRACEFUL, GRACEFUL_REBOOT }

    // Wake lock to prevent CPU sleep during USB streaming
    // PARTIAL_WAKE_LOCK keeps CPU running but allows screen to turn off
    private val powerManager = context.getSystemService(Context.POWER_SERVICE) as PowerManager
    private val wakeLock: PowerManager.WakeLock =
        powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "Carlink::UsbStreamingWakeLock",
        )

    // Protocol
    private var adapterDriver: AdapterDriver? = null

    // Video
    private var h264Renderer: H264Renderer? = null
    private var videoSurface: Surface? = null
    private var lastVideoDiscardWarningTime = 0L // Throttle discard warnings

    /** True once we've inferred phone type from video header (mid-session rejoin). */
    private var videoPhoneTypeInferred = false

    /** True when codec start is deferred until phone type is known (PLUGGED or video inference). */
    // Codec start decision sites — keep in sync:
    //   (1) initialize() debounce fires → startCodecIfDeferred (in the debounce callback
    //       around the `if (codecDeferred && currentPhoneType != null)` check).
    //   (2) PLUGGED CarPlay branch (~L1610-1612 — the `if (message.phoneType != ANDROID_AUTO)`
    //       guard before `startCodecIfDeferred()`).
    //   (3) videoProcessor fallback (~L2673-2675 — `if (codecDeferred) { startCodecIfDeferred() }`
    //       in createVideoProcessor.processVideoDirect). This is the actual codec-start path
    //       for mid-session rejoin; it fires earlier than the video-header keyframe-nudge block.
    //   (4) Keyframe nudge on video-header phone-type inference (~L2727 — the non-AA
    //       `scheduleDelayedKeyframe` branch). NOTE: this does NOT start the codec —
    //       scheduleDelayedKeyframe only schedules periodic FRAME commands on a timer.
    //       The codec has already been started by site (3) by the time this runs.
    //   (5) startCodecIfDeferred itself (the single implementation all the above call).
    // Any NEW codec-start trigger must be added to this list AND to the function it calls.
    private var codecDeferred = true

    /** Actual video surface dimensions (may differ from config due to Compose inset behavior). */
    private var actualSurfaceWidth = 0
    private var actualSurfaceHeight = 0

    // Video state from adapter header — tracked for AA touch flags (AutoKit packs these in touch payload)
    // encoderType: 1=H264, 2=H265(default/initial), 4=MJPEG
    // offScreen: 0=on-screen, 1=off-screen
    // Concurrency: read by sendMultiTouch on Dispatchers.IO when packing the AA touch-frame
    // flag word. Multiple writers: videoProcessor on USB read thread (primary), stop() on
    // main thread, handleError() on the call-site thread. All writes are simple constants
    // (not RMW), so @Volatile is still sufficient — single-writer claim was incorrect.
    @Volatile private var videoEncoderType = 2

    @Volatile private var videoOffScreen = 0

    // Audio
    private var audioManager: DualStreamAudioManager? = null
    private var audioInitialized = false

    // Microphone
    private var microphoneManager: MicrophoneCaptureManager? = null
    private var isMicrophoneCapturing = false
    private var currentMicDecodeType = 5 // 16kHz mono
    private var currentMicAudioType = 3 // Siri/voice input
    private var lastIncomingDecodeType = 5 // Track adapter's current audio format (from incoming AudioData)
    private var micSendTimer: Timer? = null

    /**
     * Voice mode tracking for proper microphone lifecycle management.
     *
     * CRITICAL: CarPlay sends PHONECALL_START before SIRI_STOP when making calls via Siri.
     * Without tracking, SIRI_STOP would kill the phone call's microphone.
     *
     * Observed sequence (from USB capture analysis):
     *   217.13s: PHONECALL_START  → mic should stay active
     *   217.26s: SIRI_STOP        → must NOT stop mic (phone call active)
     *
     * NOTE: the specific timestamps above were observed on real hardware during development;
     * the corresponding USB capture is not checked in to this repo. Treat them as anchoring
     * folklore — the *ordering* (PHONECALL_START before SIRI_STOP, ~130ms apart) is the load-
     * bearing invariant, not the absolute timestamps.
     */
    private enum class VoiceMode { NONE, SIRI, PHONECALL }

    private var activeVoiceMode = VoiceMode.NONE

    // Audio routing state flags for two-factor PCM routing (replaces currentStreamPurpose)
    @Volatile private var isSiriAudioActive = false
    @Volatile private var isPhoneCallAudioActive = false
    @Volatile private var isAlertAudioActive = false

    // GNSS
    private var gnssForwarder: GnssForwarder? = null

    // MediaSession
    // App-scope-owned (see constructor KDoc on [injectedMediaSessionManager]). This
    // CarlinkManager only borrows the reference — [initialize] attaches the transport
    // callback, [release] detaches it. The MediaLibrarySession itself is NEVER released
    // from here; that's MainActivity.onDestroy's job.
    private var mediaSessionManager: MediaSessionManager? = injectedMediaSessionManager

    // Timers
    private var pairTimeout: Timer? = null
    private var frameIntervalJob: Job? = null

    // Phone type tracking for keyframe request decisions
    /** Current phone type (CarPlay, Android Auto, etc.) from the PLUGGED message. Null when no phone connected. */
    @Volatile var currentPhoneType: PhoneType? = null
        private set

    // Auto-reconnect on USB disconnect
    private var reconnectJob: Job? = null
    private var reconnectAttempts: Int = 0

    // Status escalation: detect degraded adapter states and give actionable user feedback.
    // - hadPriorSession: true if PLUGGED was received at least once since last stop().
    //   Note: start() only resets it indirectly when it calls stop() internally (which
    //   requires an existing adapterDriver). After handleError() followed by a fresh
    //   start(), the flag can survive.
    //   Distinguishes "adapter broken after session died" from "normal waiting for first phone".
    // - consecutiveNoResponse: counts sequential "no initial response" errors (Pattern A: USB write dead).
    // - shortLivedStreamingCount: counts STREAMING sessions that die within SHORT_SESSION_THRESHOLD_MS
    //   (Pattern C: unstable rapid cycling from ZLP or firmware issue).
    // - lastStreamingStartMs: timestamp when STREAMING was entered, for short-session detection.
    private var hadPriorSession: Boolean = false
    private var consecutiveNoResponse: Int = 0
    private var shortLivedStreamingCount: Int = 0
    private var lastStreamingStartMs: Long = 0L

    // Phase 13 (negotiation_failed) — prevents auto-restart loop when iPhone rejects config
    private var negotiationRejected: Boolean = false

    // Targeted connect: when set, the next restart() cycle sends AutoConnect_By_BtAddress
    // instead of the normal WIFI_CONNECT (1002) auto-connect scan.
    @Volatile private var pendingConnectTarget: String? = null

    // Last targeted MAC — retained after pendingConnectTarget is consumed by start(),
    // so PLUGGED handler can set _connectedBtMac even if PeerBluetoothAddress never arrives.
    @Volatile private var lastConnectTargetMac: String? = null

    // Surface update debouncing - prevents repeated codec recreation during rapid surface size changes
    private var surfaceUpdateJob: Job? = null
    private var pendingSurface: Surface? = null
    private var pendingSurfaceWidth: Int = 0
    private var pendingSurfaceHeight: Int = 0
    private var pendingCallback: Callback? = null

    // Media metadata tracking
    private var lastMediaSongName: String? = null
    private var lastMediaArtistName: String? = null
    private var lastMediaAlbumName: String? = null
    private var lastMediaAppName: String? = null
    private var lastAlbumCover: ByteArray? = null
    private var lastDuration: Long = 0L
    private var lastPosition: Long = 0L
    private var lastIsPlaying: Boolean = true

    // Device identification and management
    // HAZARD: RMW race on _deviceList — three writers:
    //   (1) handleMessage on USB read thread — BoxSettings DevList broadcasts (~L1744) and
    //       PLUGGED "enrich" paths (~L1593).
    //   (2) handleMessage on USB read thread — BluetoothPairedListMessage handler (~L1892)
    //       merges existing entries with an incoming paired list.
    //   (3) forgetDevice on Dispatchers.IO scope (user-initiated, ~L1051).
    // @Volatile guards the visibility of the reference only; concurrent read-modify-write
    // (e.g. filter+reassign, merge-and-reassign) is NOT atomic. Today the window is narrow —
    // user-initiated forget is rare and adapter DevList/PairedList broadcasts are infrequent —
    // so the practical risk is low. Worth a lock or AtomicReference CAS if either cadence grows.
    @Volatile private var _deviceList: List<DeviceInfo> = emptyList()
    @Volatile private var _connectedBtMac: String? = null // from PeerBluetoothAddress or BoxSettings #2

    /** The adapter's list of paired wireless devices (from BoxSettings DevList). */
    val pairedDevices: List<DeviceInfo> get() = _deviceList

    @Volatile private var _adapterFirmwareVersion: String = ""
    /** Firmware version string reported by the CPC200-CCPA adapter (from BoxSettings "ver"). */
    val adapterFirmwareVersion: String get() = _adapterFirmwareVersion

    /** BT MAC of the currently connected phone (null if none). */
    val connectedBtMac: String? get() = _connectedBtMac

    /** WiFi status from PluggedMessage: 0=USB wired, 1=wireless, null=unknown. */
    @Volatile var currentWifi: Int? = null
        private set

    // Reactive snapshot flow for SettingsScreen / RelayQuickSheet (replaces 1 Hz polling).
    private val _sessionState: MutableStateFlow<SessionSnapshot> =
        MutableStateFlow(
            SessionSnapshot(
                state = State.DISCONNECTED,
                phoneType = null,
                wifi = -1,
                connectedBtMac = null,
                statusText = "",
                adapterName = config.btName.ifBlank { config.boxName },
            ),
        )
    val sessionStateFlow: StateFlow<SessionSnapshot> = _sessionState.asStateFlow()

    private fun healCachedWifiNameIfPeerName(pairedNames: List<String>) {
        if (pairedNames.isEmpty()) return
        val prefs = com.carlink.relay.RelayPreferences.getInstance(context)
        val cachedWifi = prefs.current.lastKnownAdapterWifiName
        val fallbackBt = reportedBtName.ifBlank { prefs.current.lastKnownAdapterBtName }
        if (reportedWifiName.isNotBlank() && !shouldAcceptAdapterWifiName(reportedWifiName, pairedNames)) {
            reportedWifiName = fallbackBt
        }
        if (cachedWifi.isNotBlank() && !shouldAcceptAdapterWifiName(cachedWifi, pairedNames) && fallbackBt.isNotBlank()) {
            prefs.cacheAdapterIdentity(wifiName = fallbackBt)
        }
    }

    private fun publishSessionState() {
        val next = SessionSnapshot.read(this)
        if (_sessionState.value != next) {
            _sessionState.value = next
        }
    }

    /** Clears cached media metadata to prevent stale data on reconnect. */
    private fun clearCachedMediaMetadata() {
        lastMediaSongName = null
        lastMediaArtistName = null
        lastMediaAlbumName = null
        lastMediaAppName = null
        lastAlbumCover = null
        lastDuration = 0L
        lastPosition = 0L
        lastIsPlaying = true
        _connectedBtMac = null
        currentWifi = null
        publishSessionState()
    }

    // Executors
    private val executors = AppExecutors()

    // LogCallback for Java components — routes to Logger with proper tags
    private val logCallback =
        object : LogCallback {
            override fun log(message: String) {
                this@CarlinkManager.log(message)
            }

            override fun log(
                tag: String,
                message: String,
            ) {
                Logger.d(message, tag)
            }

            override fun logPerf(
                tag: String,
                message: String,
            ) {
                if (Logger.isDebugLoggingEnabled() && Logger.isTagEnabled(tag)) {
                    Logger.d(message, tag)
                }
            }
        }

    /**
     * Initialize the manager with a Surface and actual surface dimensions.
     *
     * Uses SurfaceView's Surface directly for optimal HWC overlay rendering.
     * This bypasses GPU composition for lower latency and power consumption.
     *
     * Preconditions and call contract:
     * - Must be called from the main thread.
     * - Safe to call repeatedly (size changes go through a 150 ms debounce;
     *   see [SURFACE_DEBOUNCE_MS] and the [surfaceUpdateJob] path below).
     * - The callback reference is retained until the next initialize() call or [release].
     * - NOTE: the FIRST call (h264Renderer == null) BYPASSES the debounce — it proceeds
     *   immediately to build the renderer. Only subsequent calls (h264Renderer != null)
     *   use the debounce guard to coalesce rapid surface size changes from Compose layout.
     *
     * @param surface The Surface from SurfaceView to render video to
     * @param surfaceWidth Actual width of the surface in pixels
     * @param surfaceHeight Actual height of the surface in pixels
     * @param callback Callbacks for state changes and events
     *
     * Surface/codec/audio/USB bring-up sequence; one ordered path, refactoring risks the pipeline.
     */
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    fun initialize(
        surface: Surface,
        surfaceWidth: Int,
        surfaceHeight: Int,
        callback: Callback,
    ) {
        // Round to even numbers for H.264 compatibility
        val evenWidth = surfaceWidth and 1.inv()
        val evenHeight = surfaceHeight and 1.inv()

        // Track actual surface dims for AA crop/touch calculations
        val prevSurfaceWidth = actualSurfaceWidth
        val prevSurfaceHeight = actualSurfaceHeight
        actualSurfaceWidth = evenWidth
        actualSurfaceHeight = evenHeight

        // Config resolution was pre-computed from stable WindowMetrics in MainActivity.
        // Do NOT override with surface dimensions — SurfaceView size oscillates during
        // Compose layout (systemBars insets apply asynchronously on AAOS).
        if (config.userSelectedResolution) {
            logInfo(
                "[RES] Using pinned resolution ${config.width}x${config.height} (user pick or decoder clamp) " +
                    "(surface: ${evenWidth}x$evenHeight)",
                tag = Logger.Tags.VIDEO,
            )
        } else {
            logInfo(
                "[RES] Using pre-computed resolution ${config.width}x${config.height} " +
                    "(surface: ${evenWidth}x$evenHeight)",
                tag = Logger.Tags.VIDEO,
            )
        }

        // LIFECYCLE FIX: If renderer exists, always update surface via setOutputSurface().
        //
        // CRITICAL: Do NOT use reference equality (===) to check if Surface is "the same".
        // After app goes to background, the Surface Java object may be the same reference,
        // but the underlying native BufferQueue is DESTROYED and recreated.
        // The codec will be rendering to a dead buffer → "BufferQueue has been abandoned" error.
        //
        // Solution: Always call setOutputSurface() when initialize() is called with an existing
        // renderer. This ensures the codec always has a valid native surface.
        // See: https://developer.android.com/reference/android/media/MediaCodec#setOutputSurface
        //
        // DEBOUNCE FIX: Surface size changes rapidly during layout (996→960→965→969→992).
        // Each change triggers codec recreation. Debounce to wait for size stabilization.
        // NOTE: the FIRST initialize() call (h264Renderer == null) takes the un-debounced
        // fast path below this block — the renderer must exist before the debounce can
        // meaningfully coalesce size changes. Only subsequent calls go through the
        // debounced `surfaceUpdateJob` path.
        if (h264Renderer != null) {
            // Store pending values
            pendingSurface = surface
            pendingSurfaceWidth = evenWidth
            pendingSurfaceHeight = evenHeight
            pendingCallback = callback

            // Cancel any pending update
            surfaceUpdateJob?.cancel()

            // Debounce: wait for surface size to stabilize before updating codec
            surfaceUpdateJob =
                scope.launch {
                    delay(SURFACE_DEBOUNCE_MS)

                    // Use the latest pending values after debounce
                    val finalSurface = pendingSurface ?: return@launch
                    val finalCallback = pendingCallback ?: return@launch

                    logInfo(
                        "[LIFECYCLE] Surface stabilized at " +
                            "${pendingSurfaceWidth}x$pendingSurfaceHeight - updating codec",
                        tag = Logger.Tags.VIDEO,
                    )

                    // Persistent-divergence detector: the codec decodes at the pre-computed
                    // config (stable WindowMetrics, see L584-586); the surface dims above are the
                    // live UI area. A mismatch at first-init is an expected startup transient that
                    // the debounce coalesces away — but if it SURVIVES the debounce and lands here,
                    // the on-screen area genuinely disagrees with the projection area (visual
                    // scale/crop mismatch), not a layout artifact. Skip when the user pinned a
                    // custom resolution (config intentionally != surface then).
                    if (!config.userSelectedResolution &&
                        (pendingSurfaceWidth != config.width || pendingSurfaceHeight != config.height)
                    ) {
                        logWarn(
                            "[RES] Surface stabilized at ${pendingSurfaceWidth}x$pendingSurfaceHeight " +
                                "but codec is ${config.width}x${config.height} — persistent divergence " +
                                "(UI area != projection area, " +
                                "Δ=${config.width - pendingSurfaceWidth}x${config.height - pendingSurfaceHeight})",
                            tag = Logger.Tags.VIDEO,
                        )
                    }

                    this@CarlinkManager.callback = finalCallback
                    this@CarlinkManager.videoSurface = finalSurface

                    // If container dimensions genuinely changed while actively streaming AA
                    // (ignore minor <=8px startup inset jitter that would resend BoxSettings mid-boot),
                    // resend BoxSettings so the phone re-renders for the new content area.
                    val significantDimChange =
                        prevSurfaceWidth > 0 && prevSurfaceHeight > 0 &&
                            (
                                kotlin.math.abs(prevSurfaceWidth - pendingSurfaceWidth) > 8 ||
                                    kotlin.math.abs(prevSurfaceHeight - pendingSurfaceHeight) > 8
                            )
                    if (significantDimChange && state == State.STREAMING && currentPhoneType == PhoneType.ANDROID_AUTO) {
                        resendBoxSettings()
                        // Notify UI so oversized surface recalculates for new crop params
                        finalCallback.onPhoneTypeChanged(PhoneType.ANDROID_AUTO)
                    }

                    if (codecDeferred && currentPhoneType != null) {
                        // AA resize complete — start codec with the new oversized surface
                        startCodecIfDeferred()
                    } else if (!codecDeferred) {
                        // Resume with new surface - this calls setOutputSurface() internally
                        h264Renderer?.resume(finalSurface)
                    }
                }
            return
        }

        // First-time initialization - create new renderer
        this.callback = callback
        this.videoSurface = surface

        logInfo(
            "[RES] Initializing with surface ${evenWidth}x$evenHeight @ ${config.fps}fps, ${config.dpi}dpi",
            tag = Logger.Tags.VIDEO,
        )

        // Detect platform for optimal audio configuration
        // Pass user-configured sample rate from AdapterConfig (overrides platform default)
        val platformInfo = PlatformDetector.detect(context)
        val audioConfig = AudioConfig.forPlatform(platformInfo, userSampleRate = config.sampleRate)

        logInfo(
            "[PLATFORM] Using AudioConfig: sampleRate=${audioConfig.sampleRate}Hz, " +
                "bufferMult=${audioConfig.bufferMultiplier}x, prefill=${audioConfig.prefillThresholdMs}ms",
            tag = Logger.Tags.AUDIO,
        )
        val decodingMethod = com.carlink.relay.RelayPreferences.getInstance(context).current.decodingMethod
        val preferredDecoder =
            if (decodingMethod == com.carlink.relay.DecodingMethod.SOFTWARE) {
                PlatformDetector.detectSoftwareH264DecoderName() ?: "c2.android.avc.decoder"
            } else {
                platformInfo.hardwareH264DecoderName
            }

        logInfo(
            "[PLATFORM] Using VideoDecoder (${decodingMethod.name}): " +
                "${preferredDecoder ?: "generic (createDecoderByType)"}" +
                if (decodingMethod == com.carlink.relay.DecodingMethod.HARDWARE &&
                    platformInfo.requiresIntelMediaCodecFixes()
                ) {
                    " [Intel VPU workaround enabled]"
                } else {
                    ""
                },
            tag = Logger.Tags.VIDEO,
        )

        // Initialize H264 renderer with Surface for direct HWC rendering
        h264Renderer =
            H264Renderer(
                config.width,
                config.height,
                surface,
                logCallback,
                executors,
                preferredDecoder,
            )

        // Set keyframe callback - after codec reset, we need to request a new IDR frame
        // from the adapter. Without SPS/PPS + keyframe, the decoder cannot produce output.
        h264Renderer?.setKeyframeRequestCallback {
            logInfo("[KEYFRAME] Requesting keyframe after codec reset", tag = Logger.Tags.VIDEO)
            adapterDriver?.sendCommand(CommandMapping.FRAME)
        }

        // Set CSD extraction callback — persist SPS/PPS for future codec pre-warming (rev 75
        // pre-stage hook; a documented no-op for the sync-mode codec since rev 98, kept so the
        // hook survives). H264Renderer only fires this when the SPS/PPS bytes actually CHANGE
        // (compare-before-copy), and we compare again here before touching SharedPreferences:
        // CarPlay bundles SPS+PPS with every IDR and the app requests one every 30 s, so without
        // these guards this was a prefs disk write every 30 s on the feeder thread.
        h264Renderer?.setCsdExtractedCallback { sps, spsLen, pps, ppsLen ->
            val btMac = connectedBtMac ?: return@setCsdExtractedCallback
            val cacheKey = "${btMac}_${config.width}x${config.height}"
            val prefs = context.getSharedPreferences("carlink_csd_cache", Context.MODE_PRIVATE)

            val spsData = sps.copyOf(spsLen)
            val ppsData = if (pps != null && ppsLen > 0) pps.copyOf(ppsLen) else ByteArray(0)
            val spsB64 = android.util.Base64.encodeToString(spsData, android.util.Base64.NO_WRAP)
            val ppsB64 = android.util.Base64.encodeToString(ppsData, android.util.Base64.NO_WRAP)

            if (prefs.getString("sps_$cacheKey", null) == spsB64 && prefs.getString("pps_$cacheKey", null) == ppsB64) {
                logVideoCodec { "[DEVICE] CSD unchanged for $cacheKey (SPS=${spsLen}B, PPS=${ppsLen}B) — prefs write skipped" }
                return@setCsdExtractedCallback
            }

            prefs.edit {
                putString("sps_$cacheKey", spsB64)
                putString("pps_$cacheKey", ppsB64)
            }

            logInfo("[DEVICE] CSD cached for $cacheKey: SPS=${spsLen}B, PPS=${ppsLen}B", tag = Logger.Tags.VIDEO)
        }

        // Defer codec start until phone type is known (PLUGGED message).
        // For AA, the UI will resize the SurfaceView to tier AR first (oversized + clip),
        // which triggers surface destruction/creation. Starting the codec AFTER the resize
        // avoids the 60s black screen from losing the active decoder's IDR reference.
        // For CarPlay, the codec starts immediately at PLUGGED since no resize is needed.
        codecDeferred = true

        logInfo("Video subsystem initialized, codec deferred until phone type known", tag = Logger.Tags.VIDEO)

        // Initialize audio manager with platform-specific config
        audioManager =
            DualStreamAudioManager(
                context,
                logCallback,
                audioConfig,
            )

        // Initialize microphone manager
        microphoneManager =
            MicrophoneCaptureManager(
                context,
                logCallback,
            )

        // Initialize GNSS forwarder for GPS → adapter → CarPlay pipeline (only if enabled)
        if (config.gpsForwarding) {
            gnssForwarder =
                GnssForwarder(
                    context = context,
                    sendGnssData = { adapterDriver?.sendGnssData(it) ?: false },
                    logCallback = ::log,
                )
        }

        val session = mediaSessionManager
        if (session != null) {
            session.setMediaControlCallback(
                object : MediaSessionManager.MediaControlCallback {
                    override fun onPlay() {
                        sendKey(CommandMapping.PLAY)
                    }

                    override fun onPause() {
                        sendKey(CommandMapping.PAUSE)
                    }

                    override fun onPlayPause() {
                        sendKey(CommandMapping.PLAY_PAUSE)
                    }

                    override fun onStop() {
                        sendKey(CommandMapping.PAUSE)
                    }

                    override fun onSkipToNext() {
                        sendKey(CommandMapping.NEXT)
                    }

                    override fun onSkipToPrevious() {
                        sendKey(CommandMapping.PREV)
                    }

                    override fun onFastForward() {
                        handleConfiguredVoiceKey(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD)
                    }

                    override fun onRewind() {
                        handleConfiguredVoiceKey(KeyEvent.KEYCODE_MEDIA_REWIND)
                    }

                    override fun onMediaKeyDown(keyCode: Int): Boolean = handleConfiguredVoiceKey(keyCode)
                },
            )
            logInfo("MediaSession transport callback attached", tag = Logger.Tags.ADAPTR)
        } else {
            logInfo("MediaSession not provided (BLUETOOTH audio mode or owner skipped)", tag = Logger.Tags.ADAPTR)
        }

        logInfo("CarlinkManager initialized", tag = Logger.Tags.ADAPTR)
    }

    /**
     * Start connection to the adapter.
     *
     * Preconditions:
     * - Assumes [initialize] has run at least once so `h264Renderer` is available.
     *   If not, logs a warning and continues in audio-only mode (video data arriving before
     *   a Surface is ready will be discarded — see the guard at the top of this function
     *   and [createVideoProcessor] which warn-and-drops when `h264Renderer == null`).
     * - If an AdapterDriver already exists, calls [stop] internally before starting fresh,
     *   so it is safe to invoke repeatedly (e.g. after a user "reconnect" tap).
     *
     * Connection/handshake state machine; sequential, idempotent startup path.
     *
     * Concurrency: serialized process-wide by [startMutex]. A [stop]/[release]/
     * [rebootAdapter]/[handleError] that lands while setup is in flight does not touch the
     * half-built session; start() aborts at its next checkpoint and tears down what it built
     * (see [finishSetup]). After [release], start() is a no-op.
     */
    suspend fun start() {
        startMutex.withLock {
            if (released) {
                logWarn("[LIFECYCLE] start() ignored — manager already released", tag = Logger.Tags.ADAPTR)
                return
            }
            try {
                startSession()
            } finally {
                finishSetup()
            }
        }
    }

    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private suspend fun startSession() {
        // Guard: Ensure H264Renderer is initialized before starting connection
        // This prevents video data from being discarded when app starts via MediaBrowserService
        // before MainActivity/Surface is ready
        if (h264Renderer == null) {
            logWarn(
                "H264Renderer not initialized - Surface not ready. " +
                    "Video will be discarded until initialize() is called with valid Surface.",
                tag = Logger.Tags.VIDEO,
            )
        }

        // Stop any existing connection before entering CONNECTING state
        // so that FGS started at CONNECTING isn't immediately stopped by stop()→DISCONNECTED
        if (adapterDriver != null) {
            stop()
        }

        // Claim the session for setup. Atomic with release(): either this whole block (incl.
        // the CONNECTING dispatch, which starts the FGS + wake lock, and the renderer reset)
        // completes before release() can set `released` — and release()'s stop() then sees
        // setupInFlight and defers to us — or release() won and nothing here runs.
        synchronized(lifecycleLock) {
            if (released) return
            setupInFlight = true
            setupAbort = SetupAbort.NONE

            setState(State.CONNECTING)
            setStatusText("Searching for box...")
            resetUnknownCounters()

            // Reset video renderer (only if initialized and codec is active).
            // When codecDeferred=true (fresh init or reconnect), skip reset — the codec
            // will be started by startCodecIfDeferred() at PLUGGED time with the correct
            // surface. Calling reset() here would prematurely start the codec before the
            // surface has stabilized (Compose layout may destroy/recreate the SurfaceView).
            if (!codecDeferred) {
                h264Renderer?.reset()
            }
        }

        // Initialize audio. Under the lock so it cannot interleave with a concurrent stop()/
        // release() freeing the same DualStreamAudioManager (AudioTracks created after that
        // release would leak); skipped if a teardown was already requested.
        synchronized(lifecycleLock) {
            if (setupAbort == SetupAbort.NONE && !audioInitialized) {
                audioInitialized = audioManager?.initialize() ?: false
                if (audioInitialized) {
                    logInfo("Audio playback initialized", tag = Logger.Tags.AUDIO)
                }
            }
        }

        // Find device
        log("Searching for Carlinkit device...")
        val device = findDevice()
        if (setupAborted()) return
        if (device == null) {
            logError("Failed to find Carlinkit device", tag = Logger.Tags.USB)
            setState(State.DISCONNECTED)
            setStatusText("Box not found")
            return
        }

        log("Device found, opening")
        usbDevice = device
        setStatusText("Box found — opening...")

        if (!device.openWithPermission()) {
            logError("Failed to open USB device", tag = Logger.Tags.USB)
            setState(State.DISCONNECTED)
            setStatusText("USB permission denied")
            return
        }
        // openWithPermission can suspend up to 30 s on the permission dialog; a stop/release
        // in that window must not be followed by writes. finishSetup closes the device.
        if (setupAborted()) return

        // Clear any stale adapter session left by AutoKit or a prior force-kill/crash.
        // Pausing between DisconnectPhone and CloseDongle gives the adapter's phone bridge
        // time to tear down cleanly so it sends a fresh PLUGGED + BoxSettings handshake
        // instead of streaming leftover frames from another app (e.g. AutoKit → Relay).
        log("Clearing stale adapter session state")
        device.write(MessageSerializer.serializeDisconnectPhone())
        Thread.sleep(220)
        device.write(MessageSerializer.serializeCloseDongle())
        Thread.sleep(160)
        device.drainStaleInput(maxPackets = 32, timeoutMs = 20)
        if (setupAborted()) return

        // Create video processor for direct USB -> codec data flow
        // This bypasses message parsing for zero-copy performance (DIRECT_HANDOFF)
        val videoProcessor = createVideoProcessor()

        // Create and start adapter driver
        adapterDriver =
            AdapterDriver(
                usbDevice = device,
                messageHandler = ::handleMessage,
                errorHandler = ::handleError,
                logCallback = ::log,
                videoProcessor = videoProcessor,
            )

        // Determine initialization mode based on first-run state and pending changes
        val adapterConfigPref = AdapterConfigPreference.getInstance(context)
        val currentVersionCode = context.packageManager.getPackageInfo(context.packageName, 0).longVersionCode
        val initMode = adapterConfigPref.getInitializationMode(currentVersionCode)
        val pendingChanges = adapterConfigPref.getPendingChangesSync()

        // Refresh user-configurable settings from preference store before starting
        // This ensures changes made in Settings screen are applied on next connection
        // (display settings like width/height are kept from original config)
        val userConfig = adapterConfigPref.getUserConfigSync()
        val relaySettings = com.carlink.relay.RelayPreferences.getInstance(context).current
        val effectiveAutoConnect =
            relaySettings.connectionMode == com.carlink.relay.ConnectionMode.AUTOMATIC && userConfig.autoConnect
        val initialNightMode = initialNightModeProvider?.invoke() ?: config.initialNightMode
        val refreshedConfig =
            config.copy(
                dpi = adapterConfigPref.getEffectiveDpiSync(),
                audioTransferMode = userConfig.audioTransferMode,
                sampleRate = 48000,
                micType =
                    when (userConfig.micSource) {
                        MicSourceConfig.APP -> "os"
                        MicSourceConfig.PHONE -> "box"
                    },
                wifiType =
                    when (userConfig.wifiBand) {
                        WiFiBandConfig.BAND_5GHZ -> "5ghz"
                        WiFiBandConfig.BAND_24GHZ -> "24ghz"
                    },
                wifiChannel = userConfig.wifiChannel,
                callQuality = userConfig.callQuality.value,
                fps = userConfig.fps.fps,
                mediaDelay = userConfig.mediaDelay.delayMs,
                handDriveMode = userConfig.handDrive.value,
                gpsForwarding = userConfig.gpsForwarding,
                aaMaxTier = userConfig.aaResolutionTier.shortEdge,
                overrideAdapterName = userConfig.adapterNameMode == com.carlink.ui.settings.AdapterNameMode.CUSTOM,
                btName = userConfig.customBtName,
                wifiName = userConfig.customWifiName,
                chargeMode = userConfig.chargeMode.value,
                autoConnect = effectiveAutoConnect,
                autoPlay = userConfig.autoPlay,
                initialNightMode = initialNightMode,
            )
        config = refreshedConfig // Update stored config for other uses
        lastSentNightMode = initialNightMode

        log("[INIT] Mode: ${adapterConfigPref.getInitializationInfo(currentVersionCode)}")
        log("[INIT] Audio mode: ${if (refreshedConfig.audioTransferMode) "BLUETOOTH" else "ADAPTER"}")

        setStatusText("Initializing box...")
        val initSuccess = adapterDriver?.start(refreshedConfig, initMode.name, pendingChanges, actualSurfaceWidth, actualSurfaceHeight) ?: false
        // Teardown requested during the paced init sequence: skip the tail (targeted-connect
        // override, init bookkeeping, pair timer); finishSetup stops the driver it just started.
        if (setupAborted()) return

        // If a targeted connect was requested (user selected a specific device),
        // override the adapter's wifiConnect auto-connect timer with the target MAC.
        val targetMac = pendingConnectTarget
        if (targetMac != null) {
            pendingConnectTarget = null
            logInfo("[DEVICE_MGMT] Overriding auto-connect with targeted connect: $targetMac", tag = Logger.Tags.ADAPTR)
            adapterDriver?.overrideAutoConnectWithTarget(targetMac)
            setStatusText("Connecting to device...")
        } else {
            setStatusText("Waiting for phone...")
        }

        // Mark first init completed, store version, and clear pending changes
        // ONLY clear pending changes if all init messages were sent successfully —
        // otherwise the changes will be retried on next connection attempt.
        CoroutineScope(Dispatchers.IO).launch {
            if (initSuccess) {
                if (initMode == AdapterConfigPreference.InitMode.FULL) {
                    adapterConfigPref.markFirstInitCompleted()
                }
                adapterConfigPref.updateLastInitVersionCode(currentVersionCode)
                if (pendingChanges.isNotEmpty()) {
                    adapterConfigPref.clearPendingChanges()
                }
            } else {
                logWarn(
                    "[INIT] Init messages failed — pending changes preserved for retry",
                    tag = Logger.Tags.ADAPTR,
                )
            }
        }

        // Start pair/auto-connect fallback timeout
        clearPairTimeout()
        pairTimeout =
            Timer().apply {
                schedule(
                    object : TimerTask() {
                        override fun run() {
                            if (state != State.CONNECTING) return
                            if (_deviceList.isNotEmpty() && config.autoConnect) {
                                logInfo(
                                    "[DEVICE_MGMT] Pair timeout with ${_deviceList.size} paired device(s) — retrying WIFI_CONNECT",
                                    tag = Logger.Tags.ADAPTR,
                                )
                                adapterDriver?.sendCommand(CommandMapping.WIFI_CONNECT)
                            } else if (_deviceList.isEmpty()) {
                                adapterDriver?.sendCommand(CommandMapping.WIFI_PAIR)
                            }
                        }
                    },
                    PAIR_TIMEOUT_MS,
                )
            }
    }

    /** True if a stop/release/reboot/error asked the in-flight start() setup to abort. */
    private fun setupAborted(): Boolean = synchronized(lifecycleLock) { setupAbort != SetupAbort.NONE }

    /**
     * End of start()'s setup window (runs in start()'s finally, so also on exceptions and
     * coroutine cancellation). If a teardown was requested while setup owned the session,
     * tear down exactly what setup built — AdapterDriver.start and AdapterDriver.stop never
     * run concurrently on the same driver, because the requester never touched it.
     */
    private fun finishSetup() {
        var driver: AdapterDriver? = null
        var device: UsbDeviceWrapper? = null
        val abort =
            synchronized(lifecycleLock) {
                setupInFlight = false
                val requested = setupAbort
                setupAbort = SetupAbort.NONE
                if (requested != SetupAbort.NONE) {
                    driver = adapterDriver
                    device = usbDevice
                    adapterDriver = null
                    usbDevice = null
                }
                requested
            }
        if (abort == SetupAbort.NONE) return

        logInfo(
            "[LIFECYCLE] Teardown ($abort) requested during start() setup" +
                "${if (released) " (manager released)" else ""} — tearing down the half-built session",
            tag = Logger.Tags.ADAPTR,
        )
        clearPairTimeout()
        if (abort >= SetupAbort.GRACEFUL) {
            driver?.sendGracefulTeardown(reboot = abort == SetupAbort.GRACEFUL_REBOOT)
        }
        driver?.stop()
        device?.close()
        // The requester already set DISCONNECTED; repeat it in case setup re-published a
        // state in between (no-op dispatch when unchanged; allowed after release).
        setState(State.DISCONNECTED)
    }

    /**
     * Atomically detach adapterDriver/usbDevice for the caller to tear down. If start() is
     * mid-setup it owns both: record [mode] for [finishSetup] instead and return null.
     */
    private fun detachSessionOrDefer(mode: SetupAbort): Pair<AdapterDriver?, UsbDeviceWrapper?>? =
        synchronized(lifecycleLock) {
            if (setupInFlight) {
                if (mode > setupAbort) setupAbort = mode
                null
            } else {
                val detached = adapterDriver to usbDevice
                adapterDriver = null
                usbDevice = null
                detached
            }
        }

    /** Release session audio atomically with start()'s audio-init section. */
    private fun releaseSessionAudio(): Boolean =
        synchronized(lifecycleLock) {
            if (audioInitialized) {
                audioManager?.release()
                audioInitialized = false
                true
            } else {
                false
            }
        }

    /**
     * Stop and disconnect.
     *
     * @param reboot when true, issues `rebootAdapter()` (0xCD) in addition to the graceful
     *   teardown; used by the Misc-changed config path in AdapterConfigurationDialog so a
     *   settings change that requires a firmware re-init doesn't leave the adapter in a
     *   stale state. When false (default), sends only the graceful-teardown message.
     */
    fun stop(reboot: Boolean = false) {
        logDebug("[LIFECYCLE] stop() called - clearing keyframe schedule and phoneType", tag = Logger.Tags.VIDEO)
        clearPairTimeout()
        cancelDelayedKeyframe()
        cancelReconnect() // Cancel any pending auto-reconnect
        negotiationRejected = false // Clear rejection flag for fresh connection
        hadPriorSession = false // Reset escalation — user-initiated fresh start
        consecutiveNoResponse = 0
        shortLivedStreamingCount = 0
        currentPhoneType = null // Clear phone type on disconnect
        currentWifi = null
        lastSentNightMode = null
        videoPhoneTypeInferred = false
        codecDeferred = true // Reset for next connection
        videoEncoderType = 2 // Reset to H265/initial
        videoOffScreen = 0
        callback?.onPhoneTypeChanged(PhoneType.UNKNOWN)
        clearCachedMediaMetadata() // Clear stale metadata to prevent race conditions on reconnect
        activeVoiceMode = VoiceMode.NONE // Reset voice mode on disconnect
        isSiriAudioActive = false
        isPhoneCallAudioActive = false
        isAlertAudioActive = false // Reset purpose on disconnect
        audioManager?.isAndroidAutoSession = false
        stopMicrophoneCapture()

        // Take the driver/USB device for teardown — or, if start() is mid-setup and owns
        // them, hand the teardown (incl. the reboot request) to start()'s finishSetup.
        val detached = detachSessionOrDefer(if (reboot) SetupAbort.GRACEFUL_REBOOT else SetupAbort.GRACEFUL)
        val driver = detached?.first
        if (detached == null) {
            logInfo("[LIFECYCLE] stop() during start() setup — driver/USB teardown deferred to start()", tag = Logger.Tags.ADAPTR)
        }

        // Stop GPS forwarding before stopping adapter (only if forwarder was created)
        if (gnssForwarder != null) {
            driver?.sendCommand(CommandMapping.STOP_GNSS_REPORT)
            gnssForwarder?.stop()
        }

        // Graceful teardown: notify adapter before killing connection.
        // Must happen before driver.stop() (send() checks isRunning).
        driver?.sendGracefulTeardown(reboot = reboot)

        driver?.stop()
        detached?.second?.close()

        // Stop audio
        if (releaseSessionAudio()) {
            logInfo("Audio released on stop", tag = Logger.Tags.AUDIO)
        }

        dumpUnknownSummary()
        setState(State.DISCONNECTED)
    }

    /**
     * Disconnect the phone's CarPlay/AA session without stopping the adapter.
     * Sends protocol command 0x0F (DISCONNECT_PHONE) only.
     */
    fun disconnectPhone() {
        // NOTE: missing tag = Logger.Tags.* — intentional? All neighboring lifecycle logs
        // use tag='MAIN'; consider adding on next touch.
        logInfo("[LIFECYCLE] disconnectPhone() — sending 0x0F to end phone session")
        scope.launch(Dispatchers.IO) {
            adapterDriver?.disconnectPhone()
        }
    }

    // ==================== Device Management ====================

    /**
     * Request the adapter to send a fresh list of paired devices.
     * The adapter responds with BoxSettings (0x19) containing an updated DevList.
     * The UI is notified via [Callback.onDeviceListChanged].
     */
    fun refreshDeviceList() {
        logInfo("[DEVICE_MGMT] Requesting fresh device list", tag = Logger.Tags.ADAPTR)
        scope.launch(Dispatchers.IO) {
            adapterDriver?.sendGetBtOnlineList()
        }
    }

    /**
     * Connect to a specific paired device by BT MAC address.
     *
     * If currently streaming, disconnects the active phone first and waits for
     * the UNPLUGGED → restart cycle before sending the targeted connect.
     * If idle, sends the connect request immediately.
     *
     * @param btMac Target device BT MAC (format: "XX:XX:XX:XX:XX:XX")
     */
    fun connectToDevice(btMac: String) {
        logInfo("[DEVICE_MGMT] Switch/Connect to driver: $btMac (current state=$state, wifi=$currentWifi)", tag = Logger.Tags.ADAPTR)
        cancelReconnect()
        pendingConnectTarget = btMac
        lastConnectTargetMac = btMac
        setStatusText("Switching driver...")

        scope.launch(Dispatchers.IO) {
            if (state == State.STREAMING || state == State.DEVICE_CONNECTED) {
                logInfo("[DEVICE_MGMT] Disconnecting current phone before targeted connect to $btMac", tag = Logger.Tags.ADAPTR)
                adapterDriver?.disconnectPhone()
                // UNPLUGGED handler will call restart() which checks pendingConnectTarget
            } else {
                // Idle or mid-handshake: override immediately with AutoConnect_By_BtAddress
                val sent = adapterDriver?.sendAutoConnectByBtAddress(btMac) ?: false
                logInfo("[DEVICE_MGMT] AutoConnect_By_BtAddress($btMac) sent=$sent (immediate switch)", tag = Logger.Tags.ADAPTR)
                if (sent) {
                    pendingConnectTarget = null
                }
            }
        }
    }

    /**
     * Remove a device from the adapter's paired list (DevList → DeletedDevList).
     * The adapter will no longer auto-connect to this device.
     * Refreshes the device list after removal.
     *
     * @param btMac Target device BT MAC (format: "XX:XX:XX:XX:XX:XX")
     */
    fun forgetDevice(btMac: String) {
        // Intentionally disabled in Relay to prevent CPC200-CCPA riddle.conf corruption.
        logWarn("[DEVICE_MGMT] forgetDevice($btMac) blocked in Relay safety mode — use AutoKit to manage pairings", tag = Logger.Tags.ADAPTR)
    }

    /** Trigger Siri / Google Assistant over USB (steering-wheel voice button bridge). */
    fun triggerVoiceAssistant() {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastVoiceTriggerMs < VOICE_TRIGGER_DEBOUNCE_MS) {
            logDebug("[RELAY_VOICE] Debounced duplicate voice trigger", tag = Logger.Tags.ADAPTR)
            return
        }
        lastVoiceTriggerMs = now
        logInfo("[RELAY_VOICE] Sending SIRI down/up to adapter", tag = Logger.Tags.ADAPTR)
        scope.launch(Dispatchers.IO) {
            adapterDriver?.sendCommand(CommandMapping.SIRI)
            delay(120)
            adapterDriver?.sendCommand(CommandMapping.SIRI_BUTTON_UP)
        }
    }

    /** Check if a hardware/media keyCode matches the user's configured Steering-Wheel Voice Key. */
    fun handleConfiguredVoiceKey(keyCode: Int): Boolean {
        com.carlink.relay.RelayAutomation.reportHardwareKey(keyCode)
        val settings = com.carlink.relay.RelayPreferences.getInstance(context).current
        if (!settings.isVoiceBridgeEnabled || !settings.steeringWheelVoiceKey.matches(keyCode)) {
            return false
        }
        val inForeground = com.carlink.relay.RelayAutomation.isRelayInForeground()
        if (inForeground) {
            if (state == State.STREAMING) {
                logInfo(
                    "[RELAY_VOICE] Triggered by steering-wheel key ${KeyEvent.keyCodeToString(keyCode)}",
                    tag = Logger.Tags.ADAPTR,
                )
                triggerVoiceAssistant()
                return true
            }
            if (settings.backgroundVoiceMode == com.carlink.relay.BackgroundVoiceMode.ASSISTANT_APP &&
                settings.fallbackAssistantPackage.isNotBlank()
            ) {
                return com.carlink.relay.RelayAutomation.triggerVoiceAssistant(context, fromAutomationIntent = true)
            }
            return false
        }

        // Relay is in the background: route to configured fallback assistant if enabled.
        val isDedicatedVoiceKey = keyCode == KeyEvent.KEYCODE_VOICE_ASSIST || keyCode == KeyEvent.KEYCODE_SEARCH
        return when (settings.backgroundVoiceMode) {
            com.carlink.relay.BackgroundVoiceMode.ASSISTANT_APP -> {
                if (settings.fallbackAssistantPackage.isNotBlank()) {
                    com.carlink.relay.RelayAutomation.triggerVoiceAssistant(context, fromAutomationIntent = true)
                    true
                } else {
                    false
                }
            }

            com.carlink.relay.BackgroundVoiceMode.OPEN_RELAY -> {
                if (isDedicatedVoiceKey) {
                    com.carlink.relay.RelayAutomation.triggerVoiceAssistant(context, fromAutomationIntent = true)
                    true
                } else {
                    false
                }
            }

            com.carlink.relay.BackgroundVoiceMode.NONE -> false
        }
    }

    /** Send next/prev media track command (used by optional volume-key track switching). */
    fun sendMediaNext() {
        scope.launch(Dispatchers.IO) { adapterDriver?.sendCommand(CommandMapping.NEXT) }
    }

    fun sendMediaPrev() {
        scope.launch(Dispatchers.IO) { adapterDriver?.sendCommand(CommandMapping.PREV) }
    }

    /**
     * Cleanly rename the dongle's Bluetooth and Wi-Fi SSIDs, soft-reboot it,
     * and reconnect automatically once the adapter re-enumerates.
     */
    fun renameAdapter(
        btName: String,
        wifiName: String = btName,
        keepExistingOnFutureBoots: Boolean = false,
    ) {
        val cleanBt = MessageSerializer.sanitizeAdapterName(btName)
        val cleanWifi = MessageSerializer.sanitizeAdapterName(wifiName.ifBlank { cleanBt }).ifEmpty { cleanBt }
        if (cleanBt.isEmpty()) return

        scope.launch(Dispatchers.IO) {
            val adapterPref = AdapterConfigPreference.getInstance(context)
            if (keepExistingOnFutureBoots) {
                adapterPref.setKeepExistingAdapterName()
            } else {
                adapterPref.setCustomAdapterName(cleanBt, cleanWifi)
            }
            reportedBtName = cleanBt
            reportedWifiName = cleanWifi
            com.carlink.relay.RelayPreferences.getInstance(context).cacheAdapterIdentity(
                btName = cleanBt,
                wifiName = cleanWifi,
            )

            setStatusText("Renaming box to $cleanBt...")
            val sent = adapterDriver?.sendAdapterRename(cleanBt, cleanWifi) ?: false
            logInfo("[DEVICE_MGMT] Rename adapter BT=$cleanBt WiFi=$cleanWifi sent=$sent", tag = Logger.Tags.ADAPTR)
            if (sent) {
                stop()
                setStatusText("Rebooting adapter as $cleanBt...")
                delay(3500)
                if (!released && state == State.DISCONNECTED) {
                    start()
                }
            }
        }
    }

    /** One-tap helper to restore the adapter's Bluetooth & Wi-Fi broadcast name back to "AutoKit". */
    fun restoreAutoKitName() {
        renameAdapter(btName = "AutoKit", wifiName = "AutoKit", keepExistingOnFutureBoots = true)
    }

    /**
     * Restart the connection.
     * Uses Dispatchers.IO for stop()/start() — both do blocking USB I/O
     * (bulkTransfer, thread joins) that must never run on the main thread.
     */
    suspend fun restart() {
        setStatusText("Restarting...")
        withContext(Dispatchers.IO) { stop() }
        delay(800)
        withContext(Dispatchers.IO) { start() }
    }

    /**
     * Send a key command off the main thread so MediaSession callbacks never block on USB I/O.
     */
    private fun sendKey(command: CommandMapping) {
        scope.launch(Dispatchers.IO) {
            adapterDriver?.sendCommand(command)
        }
    }

    /**
     * Forward the AAOS day/night state to CarPlay mid-session via the night-mode command
     * (ENABLE_NIGHT_MODE 16 / DISABLE_NIGHT_MODE 17, H→A→P) so CarPlay's own UI follows the head
     * unit's theme. Pure protocol send — this does NOT affect this app's own Compose theme
     * ([com.carlink.ui.theme.CarlinkTheme] is always dark). Safe to call anytime — a no-op when
     * no adapter session is active (adapterDriver is null-checked). Driven by
     * [com.carlink.ui.MainScreen] off isSystemInDarkTheme(), so it fires when a session reaches
     * STREAMING and whenever the system theme toggles.
     */
    fun setNightMode(
        night: Boolean,
        force: Boolean = false,
    ) {
        val driver = adapterDriver ?: return
        if (!force && lastSentNightMode == night) {
            logDebug("[NIGHT] Skipping duplicate night=$night (already synced)", tag = Logger.Tags.ADAPTR)
            return
        }
        lastSentNightMode = night
        val cmd = if (night) CommandMapping.ENABLE_NIGHT_MODE else CommandMapping.DISABLE_NIGHT_MODE
        logInfo("[NIGHT] Sending night=$night (force=$force) → ${cmd.name}", tag = Logger.Tags.ADAPTR)
        scope.launch(Dispatchers.IO) { driver.sendCommand(cmd) }
    }

    // AA MOVE rate-limit timestamp. carlink_native skips a MOVE send when <17ms
    // elapsed since the previous one. See [AA_TOUCH_THROTTLE_NS] for the full
    // explanation — and the important distinction from AutoKit's use of the same
    // 17ms number (AutoKit's 17ms is a stationary-finger MOVE repeater, NOT a
    // rate limit).
    @Volatile private var lastAaTouchSendTimeNs = 0L

    /**
     * Send a multi-touch event (CarPlay) or single-touch event (Android Auto).
     * AA uses type 0x05 with 0..10000 ints; CarPlay uses type 0x17 with 0..1 floats.
     * Dispatched to IO — USB bulkTransfer must never block the UI thread.
     *
     * On the AA path, MOVE events are rate-limited to one per [AA_TOUCH_THROTTLE_NS]
     * window. DOWN and UP are always sent immediately. This is a carlink_native-side
     * rate limit, NOT an imitation of AutoKit; see the constant's KDoc for details.
     */
    fun sendMultiTouch(touches: List<MessageSerializer.TouchPoint>) {
        val driver = adapterDriver ?: return
        val isAA = currentPhoneType == PhoneType.ANDROID_AUTO
        val useExperimentalAaMulti =
            isAA &&
                touches.size > 1 &&
                com.carlink.relay.RelayPreferences.getInstance(context).current.experimentalAaMultitouch
        scope.launch(Dispatchers.IO) {
            if (isAA && touches.isNotEmpty() && !useExperimentalAaMulti) {
                // AA: send primary pointer as single-touch (type 0x05, 0..10000 ints)
                val primary = touches.first()

                // Rate-limit MOVE events to one per [AA_TOUCH_THROTTLE_NS] window.
                // Not an AutoKit-compatibility behavior — AutoKit sends every MOVE
                // immediately. See the constant's KDoc for the full comparison.
                if (primary.action == MultiTouchAction.MOVE) {
                    val now = System.nanoTime()
                    if (now - lastAaTouchSendTimeNs < AA_TOUCH_THROTTLE_NS) return@launch
                    lastAaTouchSendTimeNs = now
                }

                val xi = (primary.x * 10000).toInt()
                val yi = (primary.y * 10000).toInt()
                if (BuildConfig.DEBUG) {
                    logDebug(
                        "[AA_TOUCH] type=0x05 action=${primary.action} x=$xi y=$yi" +
                            " (norm=${primary.x},${primary.y})",
                        tag = Logger.Tags.TOUCH,
                    )
                }
                driver.sendSingleTouch(
                    x = xi,
                    y = yi,
                    action = primary.action,
                    encoderType = videoEncoderType,
                    offScreen = videoOffScreen,
                )
            } else {
                driver.sendMultiTouch(touches)
            }
        }
    }

    fun rebootAdapter() {
        logWarn("[LIFECYCLE] Reboot adapter requested", tag = Logger.Tags.ADAPTR)
        cancelReconnect()
        cancelDelayedKeyframe()
        stopMicrophoneCapture()
        val detached = detachSessionOrDefer(SetupAbort.GRACEFUL_REBOOT)
        detached?.first?.rebootAdapter()
        detached?.first?.stop()
        detached?.second?.close()
        releaseSessionAudio()
        codecDeferred = true // Reset for next connection
        videoPhoneTypeInferred = false
        currentPhoneType = null
        currentWifi = null
        lastSentNightMode = null
        pendingConnectTarget = null
        lastConnectTargetMac = null
        callback?.onPhoneTypeChanged(PhoneType.UNKNOWN)
        activeVoiceMode = VoiceMode.NONE
        isSiriAudioActive = false
        isPhoneCallAudioActive = false
        isAlertAudioActive = false
        audioManager?.isAndroidAutoSession = false
        clearCachedMediaMetadata()
        setState(State.DISCONNECTED)
        setStatusText("Rebooting adapter...")
        scope.launch(Dispatchers.IO) {
            delay(3500)
            if (!released && state == State.DISCONNECTED) {
                start()
            }
        }
    }

    /**
     * Release all resources.
     *
     * IRREVERSIBLE: cancels the coroutine scope via `scope.cancel()`. No coroutine launched
     * on [scope] can be revived afterwards — a new [CarlinkManager] instance must be created
     * for subsequent use. Must be the LAST call on this instance.
     *
     * Releases owned subsystems in LIFO order relative to initialization: stop() first (which
     * winds down the session and adapter driver), then H264Renderer, DualStreamAudioManager,
     * MicrophoneCaptureManager, GnssForwarder, MediaSessionManager, finally scope.cancel().
     *
     * Safe against an in-flight [start] on Dispatchers.IO and never blocks on it (callers
     * include the main thread): `released` is set first, so a start() that has not yet
     * claimed setup returns without touching anything, and one mid-setup sees the abort
     * recorded by stop() below and tears down the driver/USB device it built itself.
     * After this, the manager never re-enters an active state (see [setState]).
     */
    fun release() {
        synchronized(lifecycleLock) { released = true }
        stop()

        h264Renderer?.stop()
        h264Renderer = null

        audioManager?.release()
        audioManager = null

        microphoneManager?.stop()
        microphoneManager = null

        gnssForwarder?.stop()
        gnssForwarder = null

        // MediaSession is app-scope owned by MainActivity — do NOT release here.
        //
        // Detaching the transport callback is sufficient: this CarlinkManager instance
        // must stop receiving routed Play/Pause/Skip events (it's about to be garbage),
        // but the MediaLibrarySession itself must survive because CarLauncher's
        // homescreen Media card holds a MediaControllerCompat bound to the session
        // token. Releasing the session would fire onSessionDestroyed on every bound
        // controller; AOSP CarLauncher does not rebind to newly-minted tokens (see
        // MediaSessionManager KDoc "KNOWN OS DEFICIENCY" + documents/diagnostics/ diff
        // from 2026-04-23 which empirically demonstrates the blank-card failure mode).
        //
        // The app-scope MediaSessionManager is released exactly once from
        // MainActivity.onDestroy.
        mediaSessionManager?.setMediaControlCallback(null)
        mediaSessionManager = null

        // Cancel coroutine scope to stop any in-flight coroutines that hold
        // references to this manager and its context
        scope.cancel()

        logInfo("CarlinkManager released", tag = Logger.Tags.ADAPTR)
    }

    /**
     * Handle USB device detachment event.
     * Called by MainActivity when USB_DEVICE_DETACHED broadcast is received.
     *
     * This provides immediate detection of physical adapter removal,
     * rather than waiting for USB transfer errors.
     */
    fun onUsbDeviceDetached() {
        logWarn("[USB] Device detached broadcast received", tag = Logger.Tags.USB)

        // Only handle if we have an active connection
        if (state == State.DISCONNECTED) {
            logInfo("[USB] Already disconnected, ignoring detach", tag = Logger.Tags.USB)
            return
        }

        // Trigger recovery through the error handler path
        // This ensures consistent recovery behavior
        handleError("USB device physically disconnected")
    }

    /**
     * Resets the H.264 video decoder/renderer.
     *
     * This operation resets the MediaCodec decoder without disconnecting the USB device.
     * Useful for recovering from video decoding errors or codec issues.
     *
     */
    fun resetVideoDecoder() {
        logInfo("[DEVICE_OPS] Resetting H264 video decoder", tag = Logger.Tags.VIDEO)
        h264Renderer?.reset()
        logInfo("[DEVICE_OPS] H264 video decoder reset completed", tag = Logger.Tags.VIDEO)
        // reset() already sends a keyframe request via keyframeCallback — no additional FRAME needed
    }

    /**
     * Handle Surface destruction - pause codec IMMEDIATELY.
     *
     * CRITICAL: This is called when SurfaceView's Surface is destroyed, which happens
     * BEFORE onStop() is called. If we wait for onStop(), the codec will try to render
     * to a dead surface causing "BufferQueue has been abandoned" errors.
     *
     * Call this from VideoSurface's onSurfaceDestroyed callback.
     */
    fun onSurfaceDestroyed() {
        logInfo("[LIFECYCLE] Surface destroyed - pausing codec immediately", tag = Logger.Tags.VIDEO)

        // Cancel any pending surface updates
        surfaceUpdateJob?.cancel()
        surfaceUpdateJob = null
        pendingSurface = null

        // Clear surface reference - it's now invalid
        videoSurface = null

        // Stop codec immediately - surface is dead
        h264Renderer?.stop()
    }

    /**
     * Start the codec if it was deferred. Called when:
     * - PLUGGED(CarPlay): start immediately with current surface
     * - AA surface resize complete: new surface available at tier AR
     * - Video arrives before PLUGGED: fallback start with current surface
     */
    fun startCodecIfDeferred() {
        if (!codecDeferred) return
        val renderer = h264Renderer ?: return
        // Use CarlinkManager.videoSurface (updated by debounce) — NOT renderer's
        // internal surface, which may be null if surfaceDestroyed/Created happened
        // during Compose layout after initialize() but before PLUGGED arrived.
        val surface = videoSurface
        if (surface == null || !surface.isValid) {
            logWarn(
                "[LIFECYCLE] Deferred codec start skipped — no valid surface",
                tag = Logger.Tags.VIDEO,
            )
            return // Leave codecDeferred=true; debounce or resumeVideo() will retry
        }
        codecDeferred = false
        logInfo("[LIFECYCLE] Starting deferred codec", tag = Logger.Tags.VIDEO)
        renderer.resume(surface)
    }

    /**
     * Compute AA center-crop parameters from the current adapter config.
     * Returns null for CarPlay, 16:9 displays, or when config has no native dims.
     * Uses config.width/height (video surface dims) to match serializeBoxSettings AR calc.
     *
     * Aspect-ratio/crop math mirrors serializeBoxSettings; branch-heavy by design.
     */
    @Suppress("CyclomaticComplexMethod")
    fun getAaCropParams(): AaCropParams? {
        // Use actual surface dims (ground truth from Compose layout), not config dims
        // (which come from WindowMetrics and may differ due to AAOS dock inset behavior).
        val surfW = if (actualSurfaceWidth > 0) actualSurfaceWidth else config.width
        val surfH = if (actualSurfaceHeight > 0) actualSurfaceHeight else config.height
        if (surfW <= 0 || surfH <= 0) return null

        val maxShort = config.aaMaxTier
        val (tierWidth, tierHeight) =
            if (surfH > surfW) {
                when {
                    surfW >= 1080 && maxShort >= 1080 -> Pair(1080, 1920)
                    surfW >= 720 && maxShort >= 720 -> Pair(720, 1280)
                    else -> Pair(480, 800)
                }
            } else {
                when {
                    surfW >= 1920 && maxShort >= 1080 -> Pair(1920, 1080)
                    surfW >= 1280 && maxShort >= 720 -> Pair(1280, 720)
                    else -> Pair(800, 480)
                }
            }
        val displayAR = surfW.toFloat() / surfH.toFloat()
        val tierAR = tierWidth.toFloat() / tierHeight.toFloat()
        // Two-way fit: baked bars sit on whichever tier axis the display does NOT bind.
        // displayAR >= tierAR → bars top/bottom (crop vertically); else → bars left/right.
        return if (displayAR >= tierAR) {
            val contentHeight = ((tierWidth.toFloat() / displayAR).toInt() and 0xFFFE).coerceAtMost(tierHeight)
            if (contentHeight >= tierHeight) return null // exact AR match — no crop
            AaCropParams(tierWidth, tierHeight, tierWidth, contentHeight, 0, (tierHeight - contentHeight) / 2)
        } else {
            val contentWidth = ((tierHeight.toFloat() * displayAR).toInt() and 0xFFFE).coerceAtMost(tierWidth)
            if (contentWidth >= tierWidth) return null // exact AR match — no crop
            AaCropParams(tierWidth, tierHeight, contentWidth, tierHeight, (tierWidth - contentWidth) / 2, 0)
        }
    }

    /**
     * Resend BoxSettings to the adapter with current surface dimensions.
     * Called when display mode changes during an AA session so the phone
     * re-renders content for the new container size.
     */
    fun resendBoxSettings() {
        val driver = adapterDriver ?: return
        val w = actualSurfaceWidth
        val h = actualSurfaceHeight
        if (w <= 0 || h <= 0) return
        logInfo(
            "[LIFECYCLE] Resending BoxSettings for new surface ${w}x$h",
            tag = Logger.Tags.VIDEO,
        )
        val msg = MessageSerializer.serializeBoxSettings(config, surfaceWidth = w, surfaceHeight = h)
        scope.launch(Dispatchers.IO) { driver.send(msg) }
    }

    /**
     * Pause video decoding when app goes to background.
     *
     * On AAOS, when the app is covered by another app (e.g., Maps, Phone), the Surface
     * may remain valid but SurfaceFlinger stops consuming frames. This causes the
     * BufferQueue to fill up, stalling the decoder. When the user returns, video
     * appears blank while audio continues normally.
     *
     * This method flushes the codec to prevent BufferQueue stalls. The USB connection
     * and audio playback continue unaffected.
     *
     * NOTE: Surface destruction is handled separately by onSurfaceDestroyed() which
     * is called when the Surface is actually destroyed (may be before or after onStop).
     *
     * Call this from Activity.onStop().
     */
    fun pauseVideo() {
        logInfo("[LIFECYCLE] Pausing video for background", tag = Logger.Tags.VIDEO)
        cancelDelayedKeyframe()
        h264Renderer?.stop()
    }

    /**
     * Resume video decoding when app returns to foreground.
     *
     * After pauseVideo(), the codec is in a flushed state. This method restarts the
     * codec and requests a keyframe so video can resume immediately.
     *
     * NOTE: The main surface update happens in initialize() when the new Surface is created.
     * If onStart() is called before the Surface is ready, we skip resume here and let
     * initialize() handle it when the Surface becomes available.
     *
     * Call this from Activity.onStart().
     */
    fun resumeVideo() {
        logInfo("[LIFECYCLE] Resuming video for foreground", tag = Logger.Tags.VIDEO)

        // If surface is null (destroyed and not yet recreated), skip resume.
        // initialize() will handle resume when new Surface becomes available.
        val surface = videoSurface
        if (surface == null || !surface.isValid) {
            logInfo(
                "[LIFECYCLE] Surface not ready yet - resume will happen via initialize()",
                tag = Logger.Tags.VIDEO,
            )
            return
        }

        // Pass current surface to resume
        h264Renderer?.resume(surface)

        // Request keyframe so video recovers immediately after background
        if (state == State.STREAMING || state == State.DEVICE_CONNECTED) {
            if (currentPhoneType == PhoneType.ANDROID_AUTO) {
                // AA: single keyframe request (periodic FRAME commands reset phone UI)
                val sent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
                logInfo("[LIFECYCLE] AA resume keyframe sent=$sent", tag = Logger.Tags.VIDEO)
            } else {
                // CarPlay: restart the periodic keyframe timer (2.5s initial + 30s periodic)
                scheduleDelayedKeyframe()
            }
        }
    }

    /**
     * Recover video after settings overlay closes.
     * Flushes the codec to release stalled BufferQueue buffers, then requests
     * a keyframe (CarPlay only — AA keyframe resets phone UI).
     */
    fun recoverVideoFromOverlay() {
        if (state != State.STREAMING) return
        logInfo("[LIFECYCLE] Recovering video after overlay close (phoneType=$currentPhoneType)", tag = Logger.Tags.VIDEO)
        h264Renderer?.flushCodec()
        // Request one keyframe for both CarPlay and AA.
        // Periodic FRAME commands reset AA phone UI, but a single recovery keyframe
        // after overlay close is necessary — the user is already seeing a frozen frame.
        // Waiting for a natural IDR (~60s) leaves the UI visually unresponsive.
        val sent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
        logDebug("[LIFECYCLE] Post-overlay keyframe request sent=$sent", tag = Logger.Tags.VIDEO)
    }

    // ==================== Private Methods ====================

    private fun setState(newState: State) {
        if (released && newState != State.DISCONNECTED) return
        val oldState = currentState.getAndSet(newState)
        if (oldState != newState) {
            publishSessionState()
            callback?.onStateChanged(newState)
            updateMediaSessionState(newState)
        }
    }

    private fun setStatusText(text: String) {
        if (released) return
        statusText = text
        publishSessionState()
        callback?.onStatusTextChanged(text)
    }

    private fun updateMediaSessionState(state: State) {
        when (state) {
            State.CONNECTING -> {
                mediaSessionManager?.setProjectionActive(connectingPhase = true)
                RelayConnectionService.startConnectionForeground(context)
                acquireWakeLock()
            }

            State.DISCONNECTED -> {
                mediaSessionManager?.setInactive()
                RelayConnectionService.stopConnectionForeground(context)
                releaseWakeLock()
            }

            State.DEVICE_CONNECTED -> {
                mediaSessionManager?.setProjectionActive(connectingPhase = false)
                RelayConnectionService.startConnectionForeground(context)
            }

            State.STREAMING -> {
                RelayConnectionService.startConnectionForeground(context)
                acquireWakeLock()
                if (config.gpsForwarding) {
                    gnssForwarder?.start()
                }
            }
        }
    }

    /**
     * Acquires a partial wake lock to prevent CPU sleep during USB streaming.
     * This ensures USB transfers and heartbeats continue when the app is backgrounded.
     */
    private fun acquireWakeLock() {
        if (!wakeLock.isHeld) {
            wakeLock.acquire(2 * 60 * 60 * 1000L) // 2h safety timeout — released explicitly on DISCONNECTED
            logInfo("[WAKE_LOCK] Acquired partial wake lock for USB streaming", tag = Logger.Tags.USB)
        }
    }

    /**
     * Releases the wake lock, allowing CPU to sleep.
     */
    private fun releaseWakeLock() {
        if (wakeLock.isHeld) {
            wakeLock.release()
            logInfo("[WAKE_LOCK] Released wake lock", tag = Logger.Tags.USB)
        }
    }

    private suspend fun findDevice(): UsbDeviceWrapper? {
        var device: UsbDeviceWrapper? = null
        var attempts = 0

        // setupAborted(): a stop/release during the up-to-30 s poll ends it at the next
        // iteration instead of holding startMutex (and the replacement manager) for the rest.
        while (device == null && attempts < 10 && !setupAborted()) {
            device = UsbDeviceWrapper.findFirst(context, usbManager) { log(it) }

            if (device == null) {
                attempts++
                delay(USB_WAIT_PERIOD_MS)
            }
        }

        if (device != null) {
            log("Carlinkit device found!")
        }

        return device
    }

    // Core protocol dispatch: one big switch over message type. Forbidden-to-refactor per brief;
    // the branching IS the wire protocol.
    @Suppress("CyclomaticComplexMethod", "LongMethod", "NestedBlockDepth")
    private fun handleMessage(message: Message) {
        // HAZARD: runs on the USB read thread (single-threaded per AdapterDriver contract).
        // Several branches below do synchronous, non-trivial work that technically violates
        // AdapterDriver's "return quickly" contract:
        //   - `tryPrestageCodecCsd` performs a SharedPreferences read + Base64 decode.
        //   - `notifyDeviceListeners` invokes listener callbacks synchronously on this thread.
        //   - `audioManager?.writeAudio` can potentially block on AudioTrack state.
        // This survives today because SharedPreferences is effectively cached by the OS after
        // first read and AudioTrack writes rarely block in the non-blocking modes we use. Any
        // new work added here should either be trivial or dispatched to a background scope.
        when (message) {
            is PluggedMessage -> {
                // Store wifi status for UI (0=USB, 1=wireless)
                currentWifi = message.wifi

                logInfo(
                    "[PLUGGED] Device plugged: phoneType=${message.phoneType}, wifi=${message.wifi}",
                    tag = Logger.Tags.VIDEO,
                )
                if (message.phoneType == PhoneType.UNKNOWN) {
                    unknownPhoneTypeCount++
                    logWarn(
                        "[PLUGGED] Unknown phoneType raw id=${message.rawPhoneType} " +
                            "(0x${message.rawPhoneType.toString(16)})",
                        tag = Logger.Tags.PROTO_UNKNOWN,
                    )
                }
                clearPairTimeout()
                cancelDelayedKeyframe() // Stop any existing timer (clean slate)

                // Reset reconnect attempts and escalation on successful connection
                reconnectAttempts = 0
                consecutiveNoResponse = 0
                hasTriedAutoRebootRecovery = false
                shortLivedStreamingCount = 0
                hadPriorSession = true

                // Store phone type and reconcile renderer/UI if premature inference disagreed.
                val previousPhoneType = currentPhoneType
                currentPhoneType = message.phoneType
                videoPhoneTypeInferred = true
                logDebug("[PLUGGED] Stored currentPhoneType=$currentPhoneType (prev=$previousPhoneType)", tag = Logger.Tags.VIDEO)

                // Infer connected BT MAC if not yet known (adapter may not send
                // PeerBluetoothAddress or BoxSettings #2 in every session).
                if (_connectedBtMac == null) {
                    // Priority 1: user explicitly selected this device via connectToDevice()
                    val targetMac = lastConnectTargetMac
                    if (targetMac != null) {
                        _connectedBtMac = targetMac
                        lastConnectTargetMac = null
                        logInfo("[PLUGGED] Set connectedBtMac=$targetMac from user-selected target", tag = Logger.Tags.ADAPTR)
                    } else if (_deviceList.isNotEmpty()) {
                        // Priority 2: match PLUGGED phoneType against DevList entries by type
                        val typeMatch = when (message.phoneType) {
                            PhoneType.CARPLAY, PhoneType.CARPLAY_WIRELESS -> "CarPlay"
                            PhoneType.ANDROID_AUTO -> "AndroidAuto"
                            PhoneType.HI_CAR -> "HiCar"
                            else -> null
                        }
                        if (typeMatch != null) {
                            val matched = _deviceList.filter { it.type == typeMatch }
                            if (matched.size == 1) {
                                _connectedBtMac = matched[0].btMac
                                logInfo("[PLUGGED] Inferred connectedBtMac=${_connectedBtMac} from DevList (type=$typeMatch)", tag = Logger.Tags.ADAPTR)
                            } else {
                                logDebug("[PLUGGED] Cannot infer MAC: ${matched.size} devices match type=$typeMatch", tag = Logger.Tags.ADAPTR)
                            }
                        }
                    }
                } else {
                    // Already known — clear the target since connection succeeded
                    lastConnectTargetMac = null
                }

                // Enrich device list: if connected device has unknown type (came from
                // BluetoothPairedList which doesn't carry type), update it from PLUGGED phoneType.
                val connMac = _connectedBtMac
                if (connMac != null) {
                    val typeStr = when (message.phoneType) {
                        PhoneType.CARPLAY, PhoneType.CARPLAY_WIRELESS -> "CarPlay"
                        PhoneType.ANDROID_AUTO -> "AndroidAuto"
                        PhoneType.HI_CAR -> "HiCar"
                        else -> null
                    }
                    if (typeStr != null) {
                        val device = _deviceList.find { it.btMac == connMac }
                        if (device != null && device.type.isEmpty()) {
                            _deviceList = _deviceList.map {
                                if (it.btMac == connMac) it.copy(type = typeStr) else it
                            }
                            logInfo("[PLUGGED] Enriched device $connMac type → $typeStr", tag = Logger.Tags.ADAPTR)
                            callback?.onDeviceListChanged(_deviceList)
                            notifyDeviceListeners()
                        }
                    }
                }

                // Set AA mode on renderer for AA-specific behaviors:
                // first-frame skip, frame cache replay, crop scaling mode
                val isAA = message.phoneType == PhoneType.ANDROID_AUTO
                audioManager?.isAndroidAutoSession = isAA
                h264Renderer?.setAndroidAutoMode(isAA)

                // If premature video inference had started the codec in the wrong mode
                // (e.g., CarPlay on an Android Auto handoff from AutoKit), stop CarPlay's
                // periodic FRAME loop, reset the codec so scaling/crop mode applies, and
                // resend BoxSettings for Relay's viewport.
                val correctedFromWrongMode =
                    previousPhoneType != null && previousPhoneType != message.phoneType
                if (correctedFromWrongMode) {
                    logWarn(
                        "[PLUGGED] Correcting mismatched phoneType $previousPhoneType → ${message.phoneType}",
                        tag = Logger.Tags.VIDEO,
                    )
                    if (isAA) {
                        cancelDelayedKeyframe()
                        resendBoxSettings()
                    }
                    if (!codecDeferred) {
                        h264Renderer?.reset()
                    }
                }

                // For CarPlay: start codec now (no surface resize needed).
                // For AA: onPhoneTypeChanged triggers UI resize → surfaceDestroyed/Created →
                // debounce path calls startCodecIfDeferred() with the new oversized surface.
                if (!isAA) {
                    startCodecIfDeferred()
                }

                publishSessionState()
                callback?.onPhoneTypeChanged(message.phoneType)

                // Re-assert configured microphone source on phone connect so the adapter's
                // call bridge locks onto Car Mic (7) / Box Mic (15) from the very first call.
                val pluggedMicCmd = if (config.micType == "box") CommandMapping.BOX_MIC else CommandMapping.MIC
                adapterDriver?.sendCommand(pluggedMicCmd)

                // Enable GPS forwarding for CarPlay navigation (only if enabled in settings)
                if (config.gpsForwarding) {
                    adapterDriver?.sendCommand(CommandMapping.START_GNSS_REPORT)
                }

                setState(State.DEVICE_CONNECTED)
                setStatusText("Phone connected — starting session...")
            }

            is UnpluggedMessage -> {
                if (negotiationRejected) {
                    logDebug(
                        "[PHASE] Unplugged after negotiation rejection — not restarting",
                        tag = Logger.Tags.ADAPTR,
                    )
                } else {
                    setStatusText("Phone unplugged")
                    scope.launch {
                        restart()
                    }
                }
            }

            // VideoStreamingSignal indicates video data was processed directly by videoProcessor
            // No data to process here - just update state
            VideoStreamingSignal -> {
                clearPairTimeout()

                if (state != State.STREAMING) {
                    logInfo("Video streaming started (direct processing)", tag = Logger.Tags.VIDEO)
                    lastStreamingStartMs = System.currentTimeMillis()
                    setState(State.STREAMING)
                    setStatusText("Streaming")

                    if (currentPhoneType == PhoneType.ANDROID_AUTO) {
                        // Do NOT send an unsolicited FRAME (12) on AA startup: the adapter's
                        // initial H.264 stream already begins with SPS/PPS+IDR, and sending FRAME
                        // mid-boot can disrupt Coolwalk's embedded Google Maps OpenGL surface.
                        // Genuine codec recovery still requests FRAME via keyframeRequestCallback.
                        logInfo("[FRAME_INTERVAL] AA startup — using natural initial IDR (skipping unsolicited FRAME)", tag = Logger.Tags.VIDEO)
                    } else {
                        // CarPlay: delayed keyframe request 2.5s after first video.
                        // The adapter's natural SPS+PPS+IDR arrives at session start and decodes
                        // immediately. This delayed request serves as a safety net for cold-start
                        // decoder poisoning — empirically an Intel/MediaCodec-specific risk:
                        // - POTATO GM AAOS gminfo37 OMX.Intel.hw_vd.h264: 1-of-3 sessions had
                        //   Rx=48/Dec=0 zombie reset ~4min in, recovered via 2.5s IDR + 30s periodic.
                        // - macOS Carlink (VTDecompression/AVFoundation, firmware 2025.10.15.1127CAY):
                        //   0 resets across 24-minute session with ONLY 1 FRAME cmd at start.
                        // - AAOS emulator v120 (c2.goldfish.h264.decoder): 30s periodic FRAME
                        //   confirmed, 0 poisoning events across 3min.
                        // The 30s periodic is conservative defense for Intel MediaCodec; host-side
                        // FRAME cadence is policy, not firmware/iPhone requirement.
                        scheduleDelayedKeyframe()
                    }
                }
                // Video data already processed directly by videoProcessor (DIRECT_HANDOFF)
            }

            is AudioDataMessage -> {
                clearPairTimeout()
                processAudioData(message)
            }

            is MediaDataMessage -> {
                clearPairTimeout()
                processMediaMetadata(message)
            }

            is CommandMessage -> {
                if (message.command == CommandMapping.REQUEST_HOST_UI) {
                    callback?.onHostUIPressed()
                } else if (message.command == CommandMapping.WIFI_DISCONNECTED) {
                    // WiFi status notification - adapter's WiFi hotspot has no phone connected
                    // This is informational only, NOT a session termination signal
                    // Real disconnects come via UnpluggedMessage (0x04)
                    logDebug("[WIFI] Adapter WiFi status: not connected", tag = Logger.Tags.ADAPTR)
                } else if (message.command == CommandMapping.SCANNING_DEVICE) {
                    if (hadPriorSession && reconnectAttempts > 0) {
                        // Pattern B: adapter alive and scanning, but phone lost after a prior session.
                        // Adapter's wireless subsystem may be stuck.
                        setStatusText("Box scanning — phone not reconnecting")
                        logWarn(
                            "[ESCALATION] Pattern B: adapter scanning after prior session " +
                                "(reconnect attempt $reconnectAttempts)",
                            tag = Logger.Tags.ADAPTR,
                        )
                    } else {
                        setStatusText("Scanning for phone...")
                    }
                    logDebug("[CMD] SCANNING_DEVICE", tag = Logger.Tags.ADAPTR)
                } else if (message.command == CommandMapping.BT_CONNECTED ||
                    message.command == CommandMapping.DEVICE_FOUND
                ) {
                    setStatusText("Phone found — connecting...")
                    logDebug("[CMD] ${message.command.name}", tag = Logger.Tags.ADAPTR)
                } else if (message.command == CommandMapping.RELEASE_NAVI_FOCUS) {
                    logInfo("[NAVI] RELEASE_NAVI_FOCUS received — stopping nav audio", tag = Logger.Tags.AUDIO)
                    audioManager?.onNavStopped()
                } else if (message.command == CommandMapping.INVALID) {
                    unknownCommandCount++
                    unknownCommandIds.add(message.rawId)
                    logWarn(
                        "[CMD] Unknown command id=${message.rawId} (0x${message.rawId.toString(16)})",
                        tag = Logger.Tags.PROTO_UNKNOWN,
                    )
                } else {
                    logDebug(
                        "[CMD] ${message.command.name} (id=${message.rawId})",
                        tag = Logger.Tags.ADAPTR,
                    )
                }
            }

            is BoxSettingsMessage -> {
                if (message.isPhoneInfo) {
                    // BoxSettings #2: phone connected — has MDModel, btMacAddr, MDLinkType.
                    // Never read adapter btName/wifiName from phone-info frames.
                    val phoneModel = message.json.optString("MDModel", "").ifEmpty { null }
                    val btMac = message.json.optString("btMacAddr", "").ifEmpty { null }
                    if (btMac != null) {
                        _connectedBtMac = btMac
                        tryPrestageCodecCsd(btMac)
                    }
                    // Phone link metadata (sent after phone connects)
                    val linkType = message.json.optString("MDLinkType", "").ifEmpty { null }
                    val osVersion = message.json.optString("MDOSVersion", "").ifEmpty { null }
                    val linkVersion = message.json.optString("MDLinkVersion", "").ifEmpty { null }
                    val cpuTemp = message.json.optInt("cpuTemp", -1).takeIf { it >= 0 }
                    logInfo(
                        "[DEVICE] Phone identified: model=$phoneModel, bt=$btMac" +
                            (if (linkType != null) ", link=$linkType" else "") +
                            (if (osVersion != null) ", os=$osVersion" else "") +
                            (if (linkVersion != null) ", ver=$linkVersion" else "") +
                            (if (cpuTemp != null) ", cpuTemp=${cpuTemp}°C" else ""),
                        tag = Logger.Tags.ADAPTR,
                    )
                    val parsedLinkType = parseLinkTypeString(linkType)
                    if (parsedLinkType != null && currentPhoneType != parsedLinkType) {
                        reconcilePhoneType(parsedLinkType, reason = "BoxSettings MDLinkType=$linkType")
                    } else {
                        publishSessionState()
                    }
                } else {
                    // BoxSettings #1: adapter info — parse DevList first so peer phone names
                    // can be filtered out if firmware echoes a phone name in wifiName.
                    _deviceList = parseDevList(message.json)
                    val pairedNames = _deviceList.map { it.name }

                    val reportedVer = message.json.optString("ver", "").trim()
                    val boxType = message.json.optString("boxType", "").trim()
                    val mfd = message.json.optString("MFD", message.json.optString("mfd", "")).trim()
                    val jsonBt =
                        message.json
                            .optString("btName", message.json.optString("boxName", ""))
                            .trim()
                    val jsonWifi = message.json.optString("wifiName", "").trim()
                    if (reportedVer.isNotEmpty()) {
                        _adapterFirmwareVersion = reportedVer
                    }
                    if (jsonBt.isNotEmpty()) {
                        reportedBtName = jsonBt
                    }
                    val validWifi = jsonWifi.takeIf { shouldAcceptAdapterWifiName(it, pairedNames) } ?: ""
                    val resolvedWifi = validWifi.ifEmpty { reportedBtName }
                    if (resolvedWifi.isNotEmpty()) {
                        reportedWifiName = resolvedWifi
                    }
                    // Adapter capabilities
                    val hiCar = message.json.optInt("HiCar", -1).takeIf { it >= 0 }
                    val supportFeatures = message.json.optString("supportFeatures", "").ifEmpty { null }
                    val channelList =
                        message.json
                            .optString("ChannelList", "")
                            .trim()
                            .ifEmpty { null }
                    val boxWifiChannel =
                        message.json.optInt("WiFiChannel", -1).takeIf { it > 0 }
                            ?: message.json
                                .optString("WiFiChannel", "")
                                .trim()
                                .toIntOrNull()
                                ?.takeIf { it > 0 }
                    if (channelList != null) {
                        reportedChannelList = channelList
                    }
                    if (boxWifiChannel != null) {
                        reportedWifiChannel = boxWifiChannel
                    }
                    com.carlink.relay.RelayPreferences.getInstance(context).cacheAdapterIdentity(
                        firmware = reportedVer,
                        boxType = boxType,
                        mfd = mfd,
                        btName = jsonBt,
                        wifiName = resolvedWifi,
                        channelList = channelList,
                        wifiChannel = boxWifiChannel,
                    )
                    healCachedWifiNameIfPeerName(pairedNames)

                    callback?.onDeviceListChanged(_deviceList)
                    notifyDeviceListeners()
                    logInfo(
                        "[DEVICE] Paired devices: ${_deviceList.size}" +
                            (if (hiCar != null) ", HiCar=$hiCar" else "") +
                            (if (supportFeatures != null) ", features=$supportFeatures" else "") +
                            (if (boxWifiChannel != null) ", wifiCh=$boxWifiChannel" else "") +
                            (if (channelList != null) ", channels=$channelList" else ""),
                        tag = Logger.Tags.ADAPTR,
                    )
                    _deviceList.forEachIndexed { idx, dev ->
                        logDebug(
                            "[DEVICE] DevList[$idx]: mac=${dev.btMac}, name=${dev.name}, " +
                                "type=${dev.type}, last=${dev.lastConnected ?: "n/a"}",
                            tag = Logger.Tags.ADAPTR,
                        )
                    }
                    // Hot-rejoin: if exactly 1 paired device, try cache lookup now
                    // (adapter may skip BoxSettings #2 and PeerBluetoothAddress)
                    if (_deviceList.size == 1) {
                        val mac = _deviceList[0].btMac
                        _connectedBtMac = mac
                        tryPrestageCodecCsd(mac)
                    }
                    publishSessionState()
                }

                // Detect unknown JSON keys from adapter firmware updates
                val knownKeys = setOf(
                    "uuid", "MFD", "boxType", "OemName", "productType", "hwVersion",
                    "supportLinkType", "WiFiChannel", "DevList", "ver", "mfd",
                    "MDModel", "btMacAddr", "buildModel", "iOSVer", "linkType",
                    "boxName", "wifiName", "btName", "oemIconLabel", "wifiPasswd",
                    "androidWorkMode", "phoneMode", "DashboardInfo",
                    "AndroidAutoSizeW", "AndroidAutoSizeH", "naviScreenInfo",
                    "AdvancedFeatures", "GNSSCapability", "callQuality",
                    "HiCar", "supportFeatures", "CusCode", "ChannelList",
                    "MDLinkType", "MDOSVersion", "MDLinkVersion", "cpuTemp",
                )
                val unknownKeys = message.json.keys().asSequence()
                    .filter { it !in knownKeys }
                    .toList()
                if (unknownKeys.isNotEmpty()) {
                    unknownBoxSettingsKeyCount += unknownKeys.size
                    val preview = unknownKeys.joinToString { key ->
                        "$key=${message.json.opt(key)}"
                    }
                    logWarn(
                        "[BOX_SETTINGS] Unknown keys: $preview",
                        tag = Logger.Tags.PROTO_UNKNOWN,
                    )
                }
            }

            is PeerBluetoothAddressMessage -> {
                _connectedBtMac = message.macAddress
                publishSessionState()
                logInfo("[DEVICE] Peer BT address: ${message.macAddress}", tag = Logger.Tags.ADAPTR)
                tryPrestageCodecCsd(message.macAddress)
            }

            // Phase message — Phase 0 during STREAMING (with negotiationRejected=false) is
            // treated as a session termination that triggers restart(); Phase 0 in any other
            // state is normal session negotiation and is logged without action.
            is PhaseMessage -> {
                if (message.phase == 13) {
                    logWarn(
                        "[PHASE] Phase 13 (negotiation_failed) — Phone rejected configuration",
                        tag = Logger.Tags.ADAPTR,
                    )
                    negotiationRejected = true
                    setStatusText("Phone rejected configuration")
                } else if (message.phase == 0 && negotiationRejected) {
                    logDebug(
                        "[PHASE] Phase 0 after negotiation rejection — not restarting",
                        tag = Logger.Tags.ADAPTR,
                    )
                } else if (message.phase == 0 && state == State.STREAMING) {
                    logWarn(
                        "[PHASE] Phase 0 during STREAMING — session terminated by adapter",
                        tag = Logger.Tags.ADAPTR,
                    )
                    setStatusText("Session terminated — restarting...")
                    scope.launch { restart() }
                } else if (message.phase == 0) {
                    logDebug(
                        "[PHASE] Phase 0 during $state — ignoring (normal session negotiation)",
                        tag = Logger.Tags.ADAPTR,
                    )
                } else if (message.phase == 7) {
                    setStatusText("Phone connecting...")
                    logDebug("[PHASE] ${message.phase} (${message.phaseName})", tag = Logger.Tags.ADAPTR)
                } else {
                    logDebug("[PHASE] ${message.phase} (${message.phaseName})", tag = Logger.Tags.ADAPTR)
                }
            }

            // Navigation focus — echo back as recommended precaution
            is NaviFocusMessage -> {
                if (message.isRequest) {
                    logDebug("[NAVI] Navigation video focus requested — echoing 508", tag = Logger.Tags.ADAPTR)
                    adapterDriver?.sendCommand(CommandMapping.REQUEST_NAVI_SCREEN_FOCUS)
                } else {
                    logDebug("[NAVI] Navigation video focus released — echoing 509", tag = Logger.Tags.ADAPTR)
                    adapterDriver?.sendCommand(CommandMapping.RELEASE_NAVI_SCREEN_FOCUS)
                }
            }

            // Diagnostic messages — logged for protocol completeness and event correlation
            is StatusValueMessage -> {
                logDebug("[STATUS] Value=${message.value} (0x${message.value.toString(16)})", tag = Logger.Tags.ADAPTR)
            }

            is SessionTokenMessage -> {
                logDebug("[SESSION] Token received (${message.payloadSize}B encrypted)", tag = Logger.Tags.ADAPTR)
            }

            is BluetoothPairedListMessage -> {
                logInfo(
                    "[DEVICE] BluetoothPairedList: ${message.devices.size} devices (existing=${_deviceList.size})",
                    tag = Logger.Tags.ADAPTR,
                )
                if (message.devices.isNotEmpty()) {
                    // MERGE into existing list — 0x12 is sent multiple times:
                    // at init (all devices) and after BT connect (just the connecting device).
                    // Never shrink the list; only add/update entries.
                    // BoxSettings DevList (0x19) is the authoritative full list.
                    val existingByMac = _deviceList.associateBy { it.btMac }.toMutableMap()
                    var changed = false
                    for ((mac, name) in message.devices) {
                        val existing = existingByMac[mac]
                        if (existing != null) {
                            // Update name if changed
                            if (existing.name != name) {
                                existingByMac[mac] = existing.copy(name = name)
                                changed = true
                            }
                        } else {
                            // New device not in current list
                            existingByMac[mac] = DeviceInfo(
                                btMac = mac,
                                name = name,
                                type = "", // Unknown from 0x12 — enriched when BoxSettings arrives
                            )
                            changed = true
                        }
                    }
                    if (changed || _deviceList.isEmpty()) {
                        _deviceList = existingByMac.values.toList()
                        healCachedWifiNameIfPeerName(_deviceList.map { it.name })
                        _deviceList.forEachIndexed { idx, dev ->
                            logDebug(
                                "[DEVICE] PairedList[$idx]: mac=${dev.btMac}, name=${dev.name}, type=${dev.type.ifEmpty { "unknown" }}",
                                tag = Logger.Tags.ADAPTR,
                            )
                        }
                        callback?.onDeviceListChanged(_deviceList)
                        notifyDeviceListeners()
                    }
                }
            }

            is InfoMessage -> {
                val cleanVal = message.value.trim()
                when (message.label) {
                    "BluetoothDeviceName" -> {
                        if (cleanVal.isNotEmpty()) {
                            reportedBtName = cleanVal
                            if (reportedWifiName.isBlank()) {
                                reportedWifiName = cleanVal
                            }
                            val prefs = com.carlink.relay.RelayPreferences.getInstance(context)
                            val wifiToCache =
                                if (prefs.current.lastKnownAdapterWifiName.isBlank()) cleanVal else null
                            prefs.cacheAdapterIdentity(btName = cleanVal, wifiName = wifiToCache)
                            publishSessionState()
                        }
                    }

                    "WifiDeviceName" -> {
                        // On CPC200-CCPA firmware, 0x0E reports the connected peer phone's device name
                        // (e.g. "OnePlus Open"), NOT the adapter's Wi-Fi hotspot SSID. Log only.
                        logDebug("[INFO] PeerWifiDeviceName (0x0E): $cleanVal", tag = Logger.Tags.ADAPTR)
                    }

                    "SoftwareVersion" -> {
                        if (cleanVal.isNotEmpty()) {
                            _adapterFirmwareVersion = cleanVal
                            com.carlink.relay.RelayPreferences
                                .getInstance(context)
                                .cacheAdapterIdentity(firmware = cleanVal)
                        }
                    }
                }
                if (message.label != "WifiDeviceName") {
                    logDebug("[INFO] ${message.label}: ${message.value}", tag = Logger.Tags.ADAPTR)
                }
            }

            is UnknownMessage -> {
                unknownMessageTypeCount++
                unknownMessageTypes.add(message.header.rawType)
                logWarn(
                    "[UNKNOWN] Unrecognized message type=0x${message.header.rawType.toString(16)} " +
                        "(${message.header.length}B) payload=${message.hexPreview()}",
                    tag = Logger.Tags.PROTO_UNKNOWN,
                )
            }
        }

        // Handle audio commands for mic capture
        if (message is AudioDataMessage && message.command != null) {
            handleAudioCommand(message.command, message.decodeType, message.rawCommandId)
        }
    }

    private fun processAudioData(message: AudioDataMessage) {
        // Handle volume ducking
        message.volumeDuration?.let {
            audioManager?.setDucking(message.volume)
            return
        }

        // Skip command messages
        if (message.command != null) return

        // Skip if no audio data
        val audioData = message.data ?: return

        // Track adapter's current audio decodeType (for mic format negotiation)
        lastIncomingDecodeType = message.decodeType

        // Write audio with offset+length to avoid copy
        // Two-factor routing: state flags + format match (not purpose) to prevent transition artifacts
        audioManager?.writeAudio(
            audioData,
            message.audioDataOffset,
            message.audioDataLength,
            message.audioType,
            message.decodeType,
            AudioRoutingState(
                isSiriActive = isSiriAudioActive,
                isPhoneCallActive = isPhoneCallAudioActive,
                isAlertActive = isAlertAudioActive,
            ),
        )
    }

    // Audio command dispatch (play/pause/duck/route by command id); switch mirrors the protocol.
    @Suppress("CyclomaticComplexMethod", "LongMethod")
    private fun handleAudioCommand(command: AudioCommand, messageDecodeType: Int = 5, rawCommandId: Int = command.id) {
        logDebug(
            "[AUDIO_CMD] ${command.name} (id=${command.id} siri=$isSiriAudioActive call=$isPhoneCallAudioActive alert=$isAlertAudioActive)",
            tag = Logger.Tags.AUDIO,
        )

        when (command) {
            AudioCommand.AUDIO_TBT_START,
            AudioCommand.AUDIO_NAVI_START -> {
                // TBT_START (byte 15) and NAVI_START (byte 6) both start nav audio.
                // TBT_START arrives ~97ms before NAVI_START in turn-by-turn sequences.
                // Whichever arrives first prepares the nav path; the second is a no-op
                // since onNavStarted() is idempotent.
                val cmdName = if (command == AudioCommand.AUDIO_TBT_START) "TBT_START" else "NAVI_START"
                logInfo("[AUDIO_CMD] Navigation audio START ($cmdName)", tag = Logger.Tags.AUDIO)
                audioManager?.onNavStarted()
            }

            AudioCommand.AUDIO_NAVI_STOP -> {
                logInfo("[AUDIO_CMD] Navigation audio STOP command received", tag = Logger.Tags.AUDIO)
                // Signal nav stopped - stop accepting new packets, but don't flush yet
                // (NAVI_COMPLETE will handle final cleanup including focus abandon)
                audioManager?.onNavStopped()
            }

            AudioCommand.AUDIO_NAVI_COMPLETE -> {
                logInfo("[AUDIO_CMD] Navigation audio COMPLETE command received", tag = Logger.Tags.AUDIO)
                // Explicit end-of-prompt signal from adapter - clean shutdown + abandon nav focus
                audioManager?.stopNavTrack()
            }

            AudioCommand.AUDIO_SIRI_START -> {
                logInfo("[AUDIO_CMD] Siri started - enabling microphone (mode: SIRI)", tag = Logger.Tags.MIC)
                activeVoiceMode = VoiceMode.SIRI
                isSiriAudioActive = true
                setPurpose(StreamPurpose.SIRI, command)
                startMicrophoneCapture(decodeType = 5, audioType = 3)
            }

            AudioCommand.AUDIO_PHONECALL_START -> {
                val micDecodeType = lastIncomingDecodeType
                logInfo("[AUDIO_CMD] Phone call started - enabling microphone (mode: PHONECALL, decodeType=$micDecodeType)", tag = Logger.Tags.MIC)
                activeVoiceMode = VoiceMode.PHONECALL
                isPhoneCallAudioActive = true
                endPurpose(StreamPurpose.RINGTONE, command) // Call answered — ringtone is over
                setPurpose(StreamPurpose.PHONE_CALL, command)
                startMicrophoneCapture(decodeType = micDecodeType, audioType = 3)
            }

            AudioCommand.AUDIO_SIRI_STOP -> {
                // CRITICAL: Don't stop mic if phone call is active (Siri-initiated call scenario)
                // USB capture shows: PHONECALL_START arrives ~130ms BEFORE SIRI_STOP
                // NOTE: "~130ms" was observed on real hardware during development; the specific
                // USB capture is not checked in to this repo. The guard below is what matters:
                // if activeVoiceMode == PHONECALL, we keep the mic open regardless of ordering.
                // Always clear siri routing flag (audio routing is independent of mic lifecycle)
                isSiriAudioActive = false
                // Pause SIRI AudioTrack regardless of branch — the silence-write idle
                // path keeps it PLAYING otherwise, leaving the USAGE_ASSISTANT volume
                // context active and stealing volume routing from MEDIA after Siri ends.
                audioManager?.stopSiriTrack()
                if (activeVoiceMode == VoiceMode.PHONECALL) {
                    logInfo(
                        "[AUDIO_CMD] Siri stopped but phone call active - keeping mic for call",
                        tag = Logger.Tags.MIC,
                    )
                    logDebug(
                        "[AUDIO_PURPOSE] SIRI_STOP: siri routing cleared, keeping mic for PHONE_CALL",
                        tag = Logger.Tags.AUDIO_DEBUG,
                    )
                    // Don't stop mic or end SIRI AudioFocus — PHONE_CALL handles both
                } else {
                    logInfo("[AUDIO_CMD] Siri stopped - disabling microphone", tag = Logger.Tags.MIC)
                    activeVoiceMode = VoiceMode.NONE
                    endPurpose(StreamPurpose.SIRI, command)
                    stopMicrophoneCapture()
                    if (com.carlink.relay.RelayPreferences.getInstance(context).current.postCallAudioRecovery) {
                        audioManager?.recoverMediaAfterTransient()
                    }
                }
            }

            AudioCommand.AUDIO_PHONECALL_STOP -> {
                logInfo("[AUDIO_CMD] Phone call stopped - disabling microphone", tag = Logger.Tags.MIC)
                activeVoiceMode = VoiceMode.NONE
                isPhoneCallAudioActive = false
                audioManager?.stopPhoneCallTrack()
                endPurpose(StreamPurpose.PHONE_CALL, command)
                stopMicrophoneCapture()
                if (com.carlink.relay.RelayPreferences.getInstance(context).current.postCallAudioRecovery) {
                    audioManager?.recoverMediaAfterTransient()
                }
            }

            AudioCommand.AUDIO_MEDIA_START -> {
                logDebug("[AUDIO_CMD] Media audio START command received", tag = Logger.Tags.AUDIO)
                // Adapter signals media resuming — clear any residual adapter ducking from
                // a previous voice session (Siri/phone call). The adapter does not send an
                // explicit volume=1.0 restore packet; MEDIA_START is the session boundary.
                audioManager?.setDucking(1.0f)
                endPurpose(StreamPurpose.RINGTONE, command) // Safety net — abandon before MEDIA focus request
                setPurpose(StreamPurpose.MEDIA, command)
                mediaSessionManager?.updatePlaybackState(true)
            }

            AudioCommand.AUDIO_MEDIA_STOP -> {
                logDebug("[AUDIO_CMD] Media audio STOP command received", tag = Logger.Tags.AUDIO)
                endPurpose(StreamPurpose.MEDIA, command)
                mediaSessionManager?.updatePlaybackState(false)
            }

            AudioCommand.AUDIO_ALERT_START -> {
                logDebug("[AUDIO_CMD] Alert started", tag = Logger.Tags.AUDIO)
                isAlertAudioActive = true
                setPurpose(StreamPurpose.ALERT, command)
            }

            AudioCommand.AUDIO_ALERT_STOP -> {
                logDebug("[AUDIO_CMD] Alert stopped", tag = Logger.Tags.AUDIO)
                isAlertAudioActive = false
                endPurpose(StreamPurpose.ALERT, command)
                endPurpose(StreamPurpose.RINGTONE, command) // Call declined/missed — ringtone is over
            }

            AudioCommand.AUDIO_OUTPUT_START -> {
                logDebug("[AUDIO_CMD] Audio output START command received", tag = Logger.Tags.AUDIO)
            }

            AudioCommand.AUDIO_OUTPUT_STOP -> {
                logDebug("[AUDIO_CMD] Audio output STOP command received", tag = Logger.Tags.AUDIO)
            }

            AudioCommand.AUDIO_INCOMING_CALL_INIT -> {
                // No-op: RINGTONE has no AudioTrack slot and no audio data routing.
                // ALERT_START follows ~1s later and independently handles focus.
                // Previously this called setPurpose(RINGTONE) which acquired AUDIOFOCUS_GAIN_TRANSIENT
                // but was never abandoned (no INCOMING_CALL_STOP exists in the protocol), causing
                // permanent media silence after phone calls.
                logInfo("[AUDIO_CMD] Incoming call ring (AudioCmd 14)", tag = Logger.Tags.AUDIO)
            }

            AudioCommand.AUDIO_INPUT_CONFIG -> {
                logDebug("[AUDIO_CMD] AUDIO_INPUT_CONFIG received (decodeType=$messageDecodeType)", tag = Logger.Tags.AUDIO)
                lastIncomingDecodeType = messageDecodeType
                // If mic is active, restart capture at the adapter's requested format
                // (mirrors Autokit: case 3 → a.i = w.a → h.h(c(w.a, true)))
                if (isMicrophoneCapturing && currentMicDecodeType != messageDecodeType) {
                    logInfo("[AUDIO_CMD] INPUT_CONFIG: switching mic from decodeType=$currentMicDecodeType to $messageDecodeType", tag = Logger.Tags.MIC)
                    stopMicrophoneCapture()
                    startMicrophoneCapture(decodeType = messageDecodeType, audioType = currentMicAudioType)
                }
            }

            AudioCommand.UNKNOWN -> {
                unknownAudioCommandCount++
                unknownAudioCommandIds.add(rawCommandId)
                logWarn(
                    "[AUDIO_CMD] Unknown audio command rawId=$rawCommandId (0x${rawCommandId.toString(16)})",
                    tag = Logger.Tags.PROTO_UNKNOWN,
                )
            }
        }
    }

    /** Request AudioFocus for a stream purpose. */
    private fun setPurpose(purpose: StreamPurpose, trigger: AudioCommand) {
        if (!config.audioTransferMode) {
            audioManager?.onPurposeChanged(purpose)
        }
        logDebug(
            "[AUDIO_PURPOSE] → $purpose (trigger: ${trigger.name} voiceMode: $activeVoiceMode)",
            tag = Logger.Tags.AUDIO_DEBUG,
        )
    }

    /** Abandon AudioFocus for a stream purpose. */
    private fun endPurpose(purpose: StreamPurpose, trigger: AudioCommand) {
        if (!config.audioTransferMode) {
            audioManager?.onPurposeEnded(purpose)
        }
        logDebug(
            "[AUDIO_PURPOSE] Ended $purpose (trigger: ${trigger.name})",
            tag = Logger.Tags.AUDIO_DEBUG,
        )
    }

    /** Called when RECORD_AUDIO permission is granted mid-session; starts capture if voice/call is active. */
    fun onMicrophonePermissionGranted() {
        if (activeVoiceMode != VoiceMode.NONE && !isMicrophoneCapturing) {
            val decodeType = if (activeVoiceMode == VoiceMode.PHONECALL) lastIncomingDecodeType else 5
            logInfo("[MIC] Permission granted during active $activeVoiceMode — starting mic capture", tag = Logger.Tags.MIC)
            startMicrophoneCapture(decodeType = decodeType, audioType = 3)
        }
    }

    private fun startMicrophoneCapture(
        decodeType: Int,
        audioType: Int,
    ) {
        if (isMicrophoneCapturing) {
            if (currentMicDecodeType == decodeType && currentMicAudioType == audioType) {
                return
            }
            stopMicrophoneCapture()
        }

        val started = microphoneManager?.start(decodeType) ?: false
        if (started) {
            isMicrophoneCapturing = true
            currentMicDecodeType = decodeType
            currentMicAudioType = audioType

            // Start send loop
            // HAZARD: java.util.Timer.scheduleAtFixedRate silently terminates the Timer if
            // the TimerTask.run() throws an uncaught exception. If sendMicrophoneData ever
            // throws (e.g., adapterDriver?.sendAudio RuntimeException on concurrent close),
            // the mic pipeline dies permanently for this session — isMicrophoneCapturing
            // stays true, blocking restart. Wrap the run() body in try/catch if this becomes
            // a real failure mode. Compare to AdapterDriver.kt's HeartbeatTimer which does wrap.
            // 20ms period paired with the 320B/640B chunk sizes in sendMicrophoneData (both
            // derived from 20ms @ 8kHz/16kHz mono PCM). If either changes without the other,
            // the mic stream underruns.
            micSendTimer =
                Timer().apply {
                    scheduleAtFixedRate(
                        object : TimerTask() {
                            override fun run() {
                                sendMicrophoneData()
                            }
                        },
                        0,
                        20,
                    ) // 20ms interval
                }

            logInfo("Microphone capture started", tag = Logger.Tags.MIC)
        }
    }

    private fun stopMicrophoneCapture() {
        if (!isMicrophoneCapturing) return

        micSendTimer?.cancel()
        micSendTimer = null

        microphoneManager?.stop()
        isMicrophoneCapturing = false

        logInfo("Microphone capture stopped", tag = Logger.Tags.MIC)
    }

    private fun sendMicrophoneData() {
        if (!isMicrophoneCapturing) return

        val chunkSize = if (currentMicDecodeType == 3) 320 else 640 // 20ms at 8kHz or 16kHz mono
        val data = microphoneManager?.readChunk(maxBytes = chunkSize) ?: return
        if (data.isNotEmpty()) {
            adapterDriver?.sendAudio(
                data = data,
                decodeType = currentMicDecodeType,
                audioType = currentMicAudioType,
            )
        }
    }

    private fun processMediaMetadata(message: MediaDataMessage) {
        if (message.type == MediaType.NAVI_JSON ||
            message.type == MediaType.NAVI_IMAGE ||
            message.type == MediaType.ALBUM_COVER_AA
        ) {
            return
        }

        // CallStatus JSON (subtype 100) — iAP2 CallStateEngine forwarding.
        // Log at INFO for release troubleshooting. Not consumed for UI — CarPlay/AA
        // projection already shows call screen, and cluster requires system privilege.
        if (message.type == MediaType.CALL_STATUS) {
            val status = message.payload["CallStatus"] as? Int ?: -1
            val direction = message.payload["CallDirection"] as? Int
            val name = message.payload["CallName"] as? String
            val number = message.payload["CallNumber"] as? String
            val statusName = when (status) {
                0 -> "idle"
                1 -> "dialing"
                2 -> "ringing"
                3 -> "connected"
                4 -> "disconnecting"
                else -> "?$status"
            }
            val dirName = when (direction) {
                1 -> "incoming"
                2 -> "outgoing"
                else -> ""
            }
            val caller = name ?: number ?: ""
            logInfo(
                "[CALL_STATUS] $statusName $dirName${if (caller.isNotEmpty()) " caller=$caller" else ""}",
                tag = Logger.Tags.PHONE,
            )
            return
        }

        // Unknown MediaData subtype — log everything for protocol discovery
        if (message.type == MediaType.UNKNOWN) {
            unknownMediaSubtypeCount++
            val subtype = message.payload["_unknownSubtype"]
            if (subtype is Int) unknownMediaSubtypes.add(subtype)
            val hex = message.payload["_hexPreview"] ?: ""
            logWarn(
                "[MEDIA_UNKNOWN] Unrecognized MediaData subtype=$subtype " +
                    "(${message.header.length}B) payload=$hex",
                tag = Logger.Tags.PROTO_UNKNOWN,
            )
            return
        }

        val payload = message.payload
        val playStatus = (payload["MediaPlayStatus"] as? Number)?.toInt()
        val isPlaying = if (playStatus != null) playStatus == 1 else lastIsPlaying
        lastIsPlaying = isPlaying

        mediaSessionManager?.updatePlaybackState(playing = isPlaying)
    }

    /**
     * Error handler for adapter communication failures.
     *
     * Performs full session cleanup (matching stop()) so that start() called
     * from reconnect sees a clean slate. Without this, start() finds a non-null
     * adapterDriver, calls stop(), which calls cancelReconnect() — killing the
     * very coroutine that invoked start().
     *
     * For USB disconnects, schedules auto-reconnect with exponential backoff.
     */
    private fun handleError(error: String) {
        // NOTE: `hadPriorSession` is intentionally NOT reset here (it's only reset in
        // stop()). This preserves escalation context across mid-session failures so that
        // Pattern A/B/C status messages can correctly distinguish "adapter broken after a
        // prior session" from "never connected".
        clearPairTimeout()

        logError("Adapter error: $error", tag = Logger.Tags.ADAPTR)

        // Full session state reset (mirrors stop() minus cancelReconnect/graceful teardown)
        cancelDelayedKeyframe()
        negotiationRejected = false
        pendingConnectTarget = null
        lastConnectTargetMac = null
        currentPhoneType = null
        currentWifi = null
        lastSentNightMode = null
        videoPhoneTypeInferred = false
        codecDeferred = true
        videoEncoderType = 2
        videoOffScreen = 0
        callback?.onPhoneTypeChanged(PhoneType.UNKNOWN)
        clearCachedMediaMetadata()
        activeVoiceMode = VoiceMode.NONE
        isSiriAudioActive = false
        isPhoneCallAudioActive = false
        isAlertAudioActive = false
        audioManager?.isAndroidAutoSession = false
        stopMicrophoneCapture()
        gnssForwarder?.stop()

        // Stop adapter driver (heartbeat, reading loop) and close USB.
        // Skip graceful teardown — USB is likely dead. Mid-setup (incl. the synchronous
        // "USB device not opened" error from inside AdapterDriver.start), start() owns the
        // driver and tears it down in finishSetup.
        val detached = detachSessionOrDefer(SetupAbort.HARD)
        detached?.first?.stop()
        detached?.second?.close()

        releaseSessionAudio()

        // Pattern A: track consecutive "no initial response" errors (adapter USB write dead)
        // Pattern C: track short-lived STREAMING sessions (unstable adapter)
        val isNoResponse = error.contains("no initial response")
        if (isNoResponse) {
            consecutiveNoResponse++
        } else {
            consecutiveNoResponse = 0
        }

        if (lastStreamingStartMs > 0) {
            val sessionDuration = System.currentTimeMillis() - lastStreamingStartMs
            if (sessionDuration < SHORT_SESSION_THRESHOLD_MS) {
                shortLivedStreamingCount++
            }
            lastStreamingStartMs = 0L
        }

        setState(State.DISCONNECTED)

        // Schedule auto-reconnect for USB disconnect errors
        if (isUsbDisconnectError(error)) {
            // Escalate status based on observed patterns
            if (consecutiveNoResponse >= 2) {
                if (!hasTriedAutoRebootRecovery) {
                    hasTriedAutoRebootRecovery = true
                    setStatusText("Resetting unresponsive adapter...")
                    logWarn(
                        "[RECOVERY] Pattern A ($consecutiveNoResponse no-response) — issuing one-shot 0xCD soft reboot",
                        tag = Logger.Tags.USB,
                    )
                    scope.launch(Dispatchers.IO) {
                        val device = usbDevice
                        if (device != null && device.isOpened) {
                            device.write(MessageSerializer.serializeRebootAdapter())
                        }
                    }
                } else {
                    // Pattern A: adapter USB write dead — retrying won't help
                    setStatusText("Box not responding — reboot box")
                    logWarn("[ESCALATION] Pattern A: $consecutiveNoResponse consecutive no-response errors", tag = Logger.Tags.USB)
                }
            } else if (shortLivedStreamingCount >= SHORT_SESSION_ESCALATION_COUNT) {
                // Pattern C: sessions keep dying within seconds
                setStatusText("Connection unstable — reboot box")
                logWarn("[ESCALATION] Pattern C: $shortLivedStreamingCount short-lived sessions", tag = Logger.Tags.USB)
            } else if (isNoResponse) {
                setStatusText("Box not responding — reconnecting...")
            }
            scheduleReconnect()
        }
    }

    /**
     * Checks if an error indicates USB disconnect (physical or transfer failure).
     */
    private fun isUsbDisconnectError(error: String): Boolean {
        val lowerError = error.lowercase()
        return lowerError.contains("disconnect") ||
            lowerError.contains("detach") ||
            lowerError.contains("transfer") ||
            lowerError.contains("usb")
    }

    /**
     * Schedule an auto-reconnect attempt with exponential backoff.
     *
     * After USB disconnect, attempts to reconnect automatically:
     * - Attempt 1: 2 seconds delay
     * - Attempt 2: 4 seconds delay
     * - Attempt 3: 8 seconds delay
     * - Attempt 4: 16 seconds delay
     * - Attempt 5: 30 seconds delay (capped)
     *
     * Gives up after MAX_RECONNECT_ATTEMPTS to prevent infinite loops.
     */
    private fun scheduleReconnect() {
        // Cancel any existing reconnect attempt
        reconnectJob?.cancel()

        // A released manager's scope is cancelled (the job below would never run), but the
        // startConnectionForeground call below would still start the process-global FGS.
        if (released) return

        if (reconnectAttempts >= MAX_RECONNECT_ATTEMPTS) {
            logWarn(
                "[RECONNECT] Max attempts ($MAX_RECONNECT_ATTEMPTS) reached, giving up. " +
                    "noResponse=$consecutiveNoResponse shortSessions=$shortLivedStreamingCount hadPrior=$hadPriorSession",
                tag = Logger.Tags.USB,
            )
            val giveUpMessage = when {
                consecutiveNoResponse >= 2 -> "Box not responding — reboot box"
                shortLivedStreamingCount >= SHORT_SESSION_ESCALATION_COUNT -> "Connection unstable — reboot box"
                hadPriorSession -> "Phone not reconnecting — reboot box"
                else -> "Box not responding — unplug and replug box"
            }
            // After give-up: reconnectAttempts is reset to 0, but shortLivedStreamingCount
            // / consecutiveNoResponse are NOT reset. A user who manually taps reconnect
            // after give-up will immediately trip Pattern A/C escalation on the first
            // failure. Intentional so the escalation context survives the "give up" → "user
            // retries" boundary; but the UX can surprise.
            reconnectAttempts = 0
            setStatusText(giveUpMessage)
            // Stop FGS since we're no longer attempting to reconnect
            RelayConnectionService.stopConnectionForeground(context)
            return
        }

        // Maintain foreground priority during reconnect delay to prevent LMK kill
        RelayConnectionService.startConnectionForeground(context)

        // Calculate delay with exponential backoff, capped at max
        val delay =
            minOf(
                INITIAL_RECONNECT_DELAY_MS * (1L shl reconnectAttempts),
                MAX_RECONNECT_DELAY_MS,
            )
        reconnectAttempts++

        logInfo(
            "[RECONNECT] Scheduling attempt $reconnectAttempts/$MAX_RECONNECT_ATTEMPTS in ${delay}ms",
            tag = Logger.Tags.USB,
        )

        setStatusText("Reconnecting ($reconnectAttempts/$MAX_RECONNECT_ATTEMPTS)...")

        reconnectJob =
            scope.launch {
                delay(delay)

                // Only attempt if still disconnected
                if (state == State.DISCONNECTED) {
                    logInfo("[RECONNECT] Attempting reconnection...", tag = Logger.Tags.USB)
                    try {
                        withContext(Dispatchers.IO) { start() }
                    } catch (e: Exception) {
                        logError("[RECONNECT] Reconnection failed: ${e.message}", tag = Logger.Tags.USB)
                        // handleError will be called by start() failure, which will schedule next attempt
                    }
                } else {
                    logInfo("[RECONNECT] Already connected, cancelling reconnect", tag = Logger.Tags.USB)
                    reconnectAttempts = 0
                }
            }
    }

    /**
     * Cancel any pending reconnect attempt.
     */
    private fun cancelReconnect() {
        reconnectJob?.cancel()
        reconnectJob = null
        reconnectAttempts = 0
    }

    private fun clearPairTimeout() {
        pairTimeout?.cancel()
        pairTimeout = null
    }

    /**
     * Schedule keyframe requests for CarPlay sessions.
     *
     * 1. Initial delayed request (2.5s): The adapter sends a natural SPS+PPS+IDR at session
     *    start which the codec decodes immediately. This delayed request serves as a cold-start
     *    safety net — if the decoder is poisoned (observed on Intel hardware, first session only),
     *    the fresh IDR on a now-warm codec clears the poisoned state.
     *
     * 2. Periodic interval (30s): Passive self-healing against mid-session decoder corruption
     *    from platform instability. The GM Info 3.7 Intel Atom x7-A3960 platform has a
     *    poorly designed VPU/USB subsystem where silent decoder corruption can occur from
     *    USB bulk stalls, GHS hypervisor interrupts, or Intel VPU firmware bugs — factors
     *    outside the app's control. The watchdog only catches complete decode failure (Rx>0,
     *    Dec=0), NOT progressive quality degradation from corrupted reference frames.
     *    A periodic IDR is the only fix for silent corruption.
     *    NOTE: the GM Info 3.7 / Intel Atom x7-A3960 rationale was observed on real hardware
     *    during development; there is no in-tree capture or datasheet reference that proves
     *    the VPU/USB failure modes listed above. Treat it as the author's best explanation
     *    for why the periodic keyframe exists — the *behavior* (30s IDR cures silent
     *    corruption in the field) is what's load-bearing.
     *
     *    CarPlay encoder teardown is invisible to the user at any reasonable interval.
     *    The 30s value is configurable per-platform — 2s was used historically with no
     *    user-visible impact. Shorter intervals trade iPhone encoder overhead for faster
     *    corruption recovery. Adjust the delay value below as needed.
     *
     * Cancels any pending request first. AA must NOT use this — FRAME resets phone UI.
     */
    @Synchronized
    private fun scheduleDelayedKeyframe() {
        frameIntervalJob?.cancel()
        frameIntervalJob =
            scope.launch(Dispatchers.IO) {
                logInfo("[FRAME_INTERVAL] CarPlay keyframe scheduled (2.5s initial, 30s periodic)", tag = Logger.Tags.VIDEO)

                // Initial delayed keyframe — cold-start safety net
                delay(2500)
                val initialSent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
                logInfo("[FRAME_INTERVAL] CarPlay initial keyframe sent=$initialSent", tag = Logger.Tags.VIDEO)

                // Periodic keyframe — mid-session self-healing for unstable platforms (GM Intel VPU)
                var requestCount = 0
                while (isActive) {
                    delay(30000)
                    requestCount++
                    val sent = adapterDriver?.sendCommand(CommandMapping.FRAME) ?: false
                    logDebug("[FRAME_INTERVAL] CarPlay periodic keyframe #$requestCount sent=$sent", tag = Logger.Tags.VIDEO)
                }
            }
    }

    /**
     * Cancel any pending delayed keyframe request.
     */
    @Synchronized
    private fun cancelDelayedKeyframe() {
        val wasActive = frameIntervalJob?.isActive == true
        if (wasActive) {
            logDebug("[FRAME_INTERVAL] Cancelling pending delayed keyframe", tag = Logger.Tags.VIDEO)
            frameIntervalJob?.cancel()
        }
        frameIntervalJob = null
    }

    /**
     * Create a video processor for direct USB -> codec data flow.
     * [DIRECT_HANDOFF]: Data is already in a buffer. Feed codec directly or drop.
     *
     * Video header structure (20 bytes):
     * - offset 0: width (4 bytes)
     * - offset 4: height (4 bytes)
     * - offset 8: encoderState (4 bytes) - flags bitmask: bit 0=offScreen, bits 2-3=encoderType (raw→0=H265, 1=H264, 2=MJPEG; mapping verified against AutoKit source). Echoed in touch-payload flag word for AutoKit compat.
     * - offset 12: pts (4 bytes) - SOURCE PRESENTATION TIMESTAMP (milliseconds, logged only — codec uses elapsed-time PTS)
     * - offset 16: flags (4 bytes) - usually 0 (reserved)
     */
    /**
     * Resolves a known phone type from paired DevList metadata when PLUGGED hasn't arrived yet.
     */
    private fun resolveKnownDevicePhoneType(): PhoneType? {
        val targetMac = _connectedBtMac ?: lastConnectTargetMac
        if (targetMac != null) {
            val matched = _deviceList.find { it.btMac.equals(targetMac, ignoreCase = true) }
            parseLinkTypeString(matched?.type)?.let { return it }
        }
        val knownTypes = _deviceList.mapNotNull { parseLinkTypeString(it.type) }.distinct()
        return if (knownTypes.size == 1) knownTypes.first() else null
    }

    /**
     * Reconciles a phone type discovered from BoxSettings MDLinkType or video-header inference,
     * fixing renderer mode, keyframe timer, and AA crop layout if a prior guess disagreed.
     */
    private fun reconcilePhoneType(
        resolved: PhoneType,
        reason: String,
    ) {
        val previous = currentPhoneType
        val isAA = resolved == PhoneType.ANDROID_AUTO
        logInfo("[VIDEO] Resolved phoneType=$resolved (prev=$previous, reason=$reason)", tag = Logger.Tags.VIDEO)
        currentPhoneType = resolved
        videoPhoneTypeInferred = true
        audioManager?.isAndroidAutoSession = isAA
        h264Renderer?.setAndroidAutoMode(isAA)
        if (isAA) {
            cancelDelayedKeyframe()
            if (previous != null && previous != PhoneType.ANDROID_AUTO) {
                resendBoxSettings()
                if (!codecDeferred) {
                    h264Renderer?.reset()
                }
            }
        } else if (previous == null) {
            scheduleDelayedKeyframe()
        }
        publishSessionState()
        callback?.onPhoneTypeChanged(resolved)
    }

    private fun createVideoProcessor(): UsbDeviceWrapper.VideoDataProcessor {
        return object : UsbDeviceWrapper.VideoDataProcessor {
            override fun processVideoDirect(
                data: ByteArray,
                dataLength: Int,
                sourcePtsMs: Int,
            ) {
                val renderer =
                    h264Renderer ?: run {
                        // Data already read by UsbDeviceWrapper — just discard by returning
                        val now = System.currentTimeMillis()
                        if (now - lastVideoDiscardWarningTime > 2000) {
                            lastVideoDiscardWarningTime = now
                            logWarn("Video frame discarded - H264Renderer not initialized.", tag = Logger.Tags.VIDEO)
                        }
                        return
                    }

                // Infer phone type BEFORE starting deferred codec when PLUGGED was missed
                // (mid-session rejoin or AutoKit → Relay handoff), so AA mode & crop scaling
                // are configured before the codec opens.
                if (!videoPhoneTypeInferred && currentPhoneType == null && dataLength >= 8) {
                    val w =
                        (data[0].toInt() and 0xFF) or ((data[1].toInt() and 0xFF) shl 8) or
                            ((data[2].toInt() and 0xFF) shl 16) or ((data[3].toInt() and 0xFF) shl 24)
                    val h =
                        (data[4].toInt() and 0xFF) or ((data[5].toInt() and 0xFF) shl 8) or
                            ((data[6].toInt() and 0xFF) shl 16) or ((data[7].toInt() and 0xFF) shl 24)
                    val inferred = inferMidSessionPhoneType(w, h, resolveKnownDevicePhoneType())
                    reconcilePhoneType(inferred, reason = "video header ${w}x$h")
                }

                // Start codec on first video if still deferred.
                if (codecDeferred) {
                    startCodecIfDeferred()
                }

                if (++videoFrameCount % 30 == 0L) {
                    logVideoUsb { "processVideoDirect: frame=$videoFrameCount dataLength=$dataLength, pts=$sourcePtsMs" }
                }

                // Parse encoder state from video header for touch flags (AutoKit compatibility).
                if (dataLength >= 12) {
                    val flags =
                        (data[8].toInt() and 0xFF) or ((data[9].toInt() and 0xFF) shl 8) or
                            ((data[10].toInt() and 0xFF) shl 16) or ((data[11].toInt() and 0xFF) shl 24)
                    videoOffScreen = flags and 1
                    val rawEncoder = (flags shr 2) and 3
                    videoEncoderType =
                        when (rawEncoder) {
                            0 -> 2 // H265
                            1 -> 1 // H264
                            2 -> 4 // MJPEG
                            else -> 2
                        }
                }

                // Skip 20-byte video header, feed H.264 data directly to codec
                if (dataLength > 20) {
                    renderer.feedDirect(data, 20, dataLength - 20)
                }
            }
        }
    }

    private fun tryPrestageCodecCsd(btMac: String) {
        val cacheKey = "${btMac}_${config.width}x${config.height}"
        val prefs = context.getSharedPreferences("carlink_csd_cache", Context.MODE_PRIVATE)
        val spsB64 = prefs.getString("sps_$cacheKey", null) ?: return
        val ppsB64 = prefs.getString("pps_$cacheKey", null) ?: return

        val sps = android.util.Base64.decode(spsB64, android.util.Base64.NO_WRAP)
        val pps = android.util.Base64.decode(ppsB64, android.util.Base64.NO_WRAP)

        logInfo("[DEVICE] CSD cache hit for $cacheKey — pre-warming codec", tag = Logger.Tags.VIDEO)
        h264Renderer?.configureWithCsd(sps, pps)
    }

    private fun parseDevList(json: JSONObject): List<DeviceInfo> {
        val arr = json.optJSONArray("DevList") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val obj = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = obj.optString("id", "")
            if (id.isEmpty()) return@mapNotNull null
            DeviceInfo(
                btMac = id,
                name = obj.optString("name", id), // fallback to MAC if no name
                type = obj.optString("type", ""),
                lastConnected = obj.optString("time", "").ifEmpty { null },
                rfcomm = obj.optString("rfcomm", "").ifEmpty { null },
            )
        }
    }

    private fun log(message: String) {
        logDebug(message, tag = Logger.Tags.ADAPTR)
    }

    // NOTE: [dumpUnknownSummary] fires only from [stop]. Both [handleError] and
    // [rebootAdapter] silently discard the per-session unknown-message counters when they
    // reset state. If you ever need PROTO_UNKNOWN forensics from an error-recovery path
    // (e.g. debugging why a session died from an unrecognized command), add a
    // dumpUnknownSummary() call on those exit paths too — today only "clean" stops emit
    // the [SESSION_SUMMARY] log.
    private fun resetUnknownCounters() {
        unknownMessageTypeCount = 0
        unknownMediaSubtypeCount = 0
        unknownCommandCount = 0
        unknownAudioCommandCount = 0
        unknownPhoneTypeCount = 0
        unknownBoxSettingsKeyCount = 0
        unknownMessageTypes.clear()
        unknownMediaSubtypes.clear()
        unknownCommandIds.clear()
        unknownAudioCommandIds.clear()
        videoFrameCount = 0L
    }

    private fun dumpUnknownSummary() {
        val total = unknownMessageTypeCount + unknownMediaSubtypeCount +
            unknownCommandCount + unknownAudioCommandCount +
            unknownPhoneTypeCount + unknownBoxSettingsKeyCount
        if (total == 0) return

        val parts = mutableListOf<String>()
        if (unknownMessageTypeCount > 0)
            parts += "msgTypes=${unknownMessageTypeCount}x${unknownMessageTypes.map { "0x${it.toString(16)}" }}"
        if (unknownMediaSubtypeCount > 0)
            parts += "mediaSubtypes=${unknownMediaSubtypeCount}x$unknownMediaSubtypes"
        if (unknownCommandCount > 0)
            parts += "commands=${unknownCommandCount}x${unknownCommandIds.map { "0x${it.toString(16)}" }}"
        if (unknownAudioCommandCount > 0)
            parts += "audioCmds=${unknownAudioCommandCount}x$unknownAudioCommandIds"
        if (unknownPhoneTypeCount > 0)
            parts += "phoneTypes=${unknownPhoneTypeCount}x"
        if (unknownBoxSettingsKeyCount > 0)
            parts += "boxSettingsKeys=${unknownBoxSettingsKeyCount}x"
        logWarn(
            "[SESSION_SUMMARY] Unknown data received this session ($total total): ${parts.joinToString(", ")}",
            tag = Logger.Tags.PROTO_UNKNOWN,
        )
    }
}
