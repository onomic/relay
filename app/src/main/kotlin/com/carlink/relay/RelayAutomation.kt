package com.carlink.relay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.SystemClock
import android.view.KeyEvent
import com.carlink.CarlinkManager
import com.carlink.MainActivity
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.lang.ref.WeakReference

/**
 * In-process bridge + exported automation receiver for MacroDroid, Tasker, and FYT steering-wheel keys.
 *
 * Supported Intent actions:
 *  - com.relay.drive.ACTION_CONNECT
 *  - com.relay.drive.ACTION_SWITCH_DRIVER   (extras: "mac" OR "driver_name")
 *  - com.relay.drive.ACTION_DISCONNECT
 *  - com.relay.drive.ACTION_VOICE_ASSIST
 *  - com.relay.drive.ACTION_SET_NIGHT_MODE  (extra: "night" boolean)
 */
object RelayAutomation {
    const val ACTION_CONNECT = "com.relay.drive.ACTION_CONNECT"
    const val ACTION_SWITCH_DRIVER = "com.relay.drive.ACTION_SWITCH_DRIVER"
    const val ACTION_DISCONNECT = "com.relay.drive.ACTION_DISCONNECT"
    const val ACTION_VOICE_ASSIST = "com.relay.drive.ACTION_VOICE_ASSIST"
    const val ACTION_SET_NIGHT_MODE = "com.relay.drive.ACTION_SET_NIGHT_MODE"

    const val EXTRA_MAC = "mac"
    const val EXTRA_DRIVER_NAME = "driver_name"
    const val EXTRA_NIGHT = "night"
    const val EXTRA_LAUNCH_REASON = "relay_launch_reason"

    @Volatile
    private var managerRef: WeakReference<CarlinkManager>? = null

    @Volatile
    private var mainActivityStarted: Boolean = false

    @Volatile
    private var lastMainActivityStopElapsedMs: Long = 0L

    private const val FOREGROUND_GRACE_MS = 350L

    private val _lastHardwareKey = MutableStateFlow<String?>(null)
    val lastHardwareKeyFlow: StateFlow<String?> = _lastHardwareKey.asStateFlow()

    fun attachManager(manager: CarlinkManager?) {
        managerRef = manager?.let { WeakReference(it) }
    }

    fun currentManager(): CarlinkManager? = managerRef?.get()

    fun onMainActivityStarted() {
        mainActivityStarted = true
    }

    fun onMainActivityStopped() {
        mainActivityStarted = false
        lastMainActivityStopElapsedMs = SystemClock.elapsedRealtime()
    }

    internal fun resetForegroundForTest() {
        mainActivityStarted = false
        lastMainActivityStopElapsedMs = 0L
    }

    /**
     * True while [MainActivity] is visible on screen (or stopped within [FOREGROUND_GRACE_MS]
     * during translucent [RelayVoiceActivity] handoff).
     */
    fun isRelayInForeground(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Boolean =
        mainActivityStarted ||
            (lastMainActivityStopElapsedMs > 0L && nowElapsedMs - lastMainActivityStopElapsedMs < FOREGROUND_GRACE_MS)

    fun reportHardwareKey(keyCode: Int) {
        val label = KeyEvent.keyCodeToString(keyCode).removePrefix("KEYCODE_")
        _lastHardwareKey.value = "$label ($keyCode)"
    }

    fun triggerVoiceAssistant(
        context: Context,
        fromAutomationIntent: Boolean = false,
        fromSystemAssist: Boolean = false,
    ): Boolean {
        val settings = RelayPreferences.getInstance(context).current
        if (!fromAutomationIntent && !fromSystemAssist && !settings.isVoiceBridgeEnabled) {
            logInfo("[RELAY_VOICE] Steering wheel voice bridge disabled in settings", tag = "MAIN")
            return false
        }
        val manager = currentManager()
        val inForeground = isRelayInForeground()
        val isStreaming = manager != null && manager.state == CarlinkManager.State.STREAMING

        if (inForeground && isStreaming) {
            logInfo("[RELAY_VOICE] Relay in foreground & streaming — forwarding voice trigger to projection", tag = "MAIN")
            manager.triggerVoiceAssistant()
            return true
        }

        logInfo(
            "[RELAY_VOICE] Routing voice trigger to background policy=${settings.backgroundVoiceMode} " +
                "(inForeground=$inForeground, isStreaming=$isStreaming)",
            tag = "MAIN",
        )
        return when (settings.backgroundVoiceMode) {
            BackgroundVoiceMode.ASSISTANT_APP -> {
                val pkg = settings.fallbackAssistantPackage
                if (pkg.isNotBlank()) {
                    val launched = FallbackAssistantResolver.launchAssistant(context, pkg)
                    if (!launched) {
                        logWarn("[RELAY_VOICE] Fallback assistant $pkg failed to launch", tag = "MAIN")
                    }
                    launched
                } else {
                    logWarn("[RELAY_VOICE] Background assistant mode active but no app chosen", tag = "MAIN")
                    false
                }
            }

            BackgroundVoiceMode.OPEN_RELAY -> {
                if (!inForeground) {
                    launchMainActivity(context, reason = "voice_assist")
                    true
                } else {
                    false
                }
            }

            BackgroundVoiceMode.NONE -> {
                logInfo("[RELAY_VOICE] Background voice mode is Off — ignoring", tag = "MAIN")
                false
            }
        }
    }

    fun launchMainActivity(
        context: Context,
        reason: String,
    ) {
        val launchIntent =
            Intent(context, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra(EXTRA_LAUNCH_REASON, reason)
            }
        context.startActivity(launchIntent)
    }

    fun handleCommandIntent(
        context: Context,
        intent: Intent,
    ) {
        val action = intent.action ?: return
        val manager = currentManager()
        logInfo("[RELAY_INTENT] Received action=$action (managerActive=${manager != null})", tag = "MAIN")

        when (action) {
            ACTION_VOICE_ASSIST -> {
                triggerVoiceAssistant(context, fromAutomationIntent = true)
            }

            ACTION_DISCONNECT -> {
                manager?.disconnectPhone()
            }

            ACTION_SET_NIGHT_MODE -> {
                val night = intent.getBooleanExtra(EXTRA_NIGHT, true)
                manager?.setNightMode(night, force = true)
            }

            ACTION_SWITCH_DRIVER -> {
                val rawMac = intent.getStringExtra(EXTRA_MAC)?.trim()
                val driverName = intent.getStringExtra(EXTRA_DRIVER_NAME)?.trim()
                val resolvedMac =
                    when {
                        !rawMac.isNullOrEmpty() -> rawMac
                        !driverName.isNullOrEmpty() -> {
                            RelayPreferences.getInstance(context).findMacByFriendlyName(driverName)
                                ?: manager?.pairedDevices?.find {
                                    it.name.equals(driverName, ignoreCase = true) ||
                                        it.name.contains(driverName, ignoreCase = true)
                                }?.btMac
                        }
                        else -> null
                    }
                if (resolvedMac != null && manager != null) {
                    manager.connectToDevice(resolvedMac)
                } else {
                    launchMainActivity(context, reason = "switch_driver")
                }
            }

            ACTION_CONNECT -> {
                if (manager != null) {
                    val firstMac = manager.pairedDevices.firstOrNull()?.btMac
                    if (firstMac != null) {
                        manager.connectToDevice(firstMac)
                    } else {
                        launchMainActivity(context, reason = "connect")
                    }
                } else {
                    launchMainActivity(context, reason = "connect")
                }
            }
        }
    }
}

class RelayCommandReceiver : BroadcastReceiver() {
    override fun onReceive(
        context: Context,
        intent: Intent,
    ) {
        RelayAutomation.handleCommandIntent(context, intent)
    }
}
