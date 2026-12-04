package com.carlink.relay

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.IBinder
import android.os.IInterface
import android.os.Parcel
import android.os.SystemClock
import android.provider.Settings
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * Detected binary signal candidate produced by [HeadlightSignalDetector].
 *
 * Key formats:
 * - `"syu:<moduleId>:<updateCode>"` (e.g., `"syu:0:4"` for FYT `MODULE_MAIN` `U_LAMPLET`)
 * - `"setting:<namespace>:<key>"` (e.g., `"setting:system:fyt_ill_state"`)
 */
data class DetectedSignalCandidate(
    val key: String,
    val offValue: String,
    val onValue: String,
    val isRoundTrip: Boolean,
    val score: Int,
) {
    val label: String
        get() {
            val parts = key.split(":", limit = 3)
            return when (parts.getOrNull(0)) {
                "syu" -> {
                    val mod = parts.getOrNull(1)?.toIntOrNull() ?: -1
                    val code = parts.getOrNull(2)?.toIntOrNull() ?: -1
                    val modName =
                        when (mod) {
                            FytSyuToolkitClient.MODULE_MAIN -> "FYT Main"
                            FytSyuToolkitClient.MODULE_CANBUS -> "CANBUS"
                            else -> "Mod$mod"
                        }
                    "$modName #$code (ON=$onValue)"
                }

                "setting" -> "${parts.getOrNull(1).orEmpty()}/${parts.getOrNull(2).orEmpty()} (ON=$onValue)"
                else -> "$key (ON=$onValue)"
            }
        }
}

/**
 * Pure, JVM-testable binary toggle detector used by the 1-tap "Detect Headlights" scanner.
 *
 * Ignores initial dump values during [baselineSettleMs], disqualifies noisy signals with more
 * than 2 distinct values or excessive chatter, and ranks clean `OFF -> ON -> OFF` binary flips
 * ahead of one-way flips and generic settings keys.
 */
internal class HeadlightSignalDetector(
    private val baselineSettleMs: Long = 1_500L,
) {
    private val baseline = LinkedHashMap<String, String>()
    private val transitions = LinkedHashMap<String, MutableList<String>>()

    @Synchronized
    fun reset() {
        baseline.clear()
        transitions.clear()
    }

    @Synchronized
    fun record(
        key: String,
        value: String,
        elapsedMs: Long,
    ) {
        if (elapsedMs < baselineSettleMs) {
            baseline[key] = value
            return
        }
        val base = baseline[key]
        if (base == null) {
            baseline[key] = value
            return
        }
        val list = transitions.getOrPut(key) { mutableListOf() }
        val last = list.lastOrNull() ?: base
        if (value != last) {
            list.add(value)
        }
    }

    @Synchronized
    fun activeCandidateCount(): Int = scoreCandidates().size

    @Synchronized
    fun hasCleanRoundTripBinaryMatch(): Boolean =
        scoreCandidates().any { cand ->
            cand.isRoundTrip && isBinaryPair(cand.offValue, cand.onValue)
        }

    @Synchronized
    fun pickBestCandidate(): DetectedSignalCandidate? = scoreCandidates().maxByOrNull { it.score }

    private fun scoreCandidates(): List<DetectedSignalCandidate> {
        val results = mutableListOf<DetectedSignalCandidate>()
        for ((key, seq) in transitions) {
            if (seq.isEmpty()) continue
            val base = baseline[key] ?: continue
            if (isIgnoredKey(key)) continue

            val distinct = linkedSetOf(base).apply { addAll(seq) }
            // Headlight switches are strictly 2-state signals (OFF vs ON).
            // Reject clocks, battery voltage, RPM, speed, or continuously drifting sensors.
            if (distinct.size != 2) continue
            if (seq.size > MAX_TRANSITIONS) continue

            val onValue = seq.first()
            val isRoundTrip = seq.size >= 2 && seq.last() == base
            var score = if (isRoundTrip) 1000 else 400
            if (isBinaryPair(base, onValue)) {
                score += 200
            }
            // Prefer exact OFF(0) -> ON(1) polarity when tied
            if (base == "0" && onValue == "1") {
                score += 30
            }
            score +=
                when {
                    key == "syu:${FytSyuToolkitClient.MODULE_MAIN}:${FytSyuToolkitClient.U_LAMPLET}" -> 150
                    key.startsWith("syu:${FytSyuToolkitClient.MODULE_MAIN}:") -> 100
                    key.startsWith("syu:${FytSyuToolkitClient.MODULE_CANBUS}:") -> 80
                    key.startsWith("setting:") -> 40
                    else -> 10
                }
            results.add(
                DetectedSignalCandidate(
                    key = key,
                    offValue = base,
                    onValue = onValue,
                    isRoundTrip = isRoundTrip,
                    score = score,
                ),
            )
        }
        return results
    }

    private fun isBinaryPair(
        a: String,
        b: String,
    ): Boolean {
        val set = setOf(a.lowercase(), b.lowercase())
        return set == setOf("0", "1") || set == setOf("false", "true") || set == setOf("off", "on")
    }

    private fun isIgnoredKey(key: String): Boolean {
        if (!key.startsWith("setting:")) return false
        val lower = key.lowercase()
        return lower.contains("alarm") ||
            lower.contains("volume_") ||
            lower.contains("time_") ||
            lower.contains("boot_count") ||
            lower.contains("usb_") ||
            lower.contains("wifi_") ||
            lower.contains("bluetooth_")
    }

    companion object {
        private const val MAX_TRANSITIONS = 6
    }
}

sealed class HeadlightScanUiState {
    data object Idle : HeadlightScanUiState()

    data class Scanning(
        val remainingSeconds: Int,
        val candidatesSeen: Int,
        val syuConnected: Boolean,
    ) : HeadlightScanUiState()

    data class Detected(
        val label: String,
    ) : HeadlightScanUiState()

    data class NotFound(
        val reason: String,
    ) : HeadlightScanUiState()
}

/**
 * Zero-root Binder IPC client for FYT UIS7862 `com.syu.ms` (`app.ToolkitService`).
 *
 * Reads the MCU headlight/illumination flag directly from `MODULE_MAIN` (`U_LAMPLET = 4`)
 * or a user-learned `(moduleId, updateCode)` discovered by the 1-tap Headlight Signal Scanner.
 *
 * Automatically adapts to both known FYT `com.syu.ipc.IRemoteModule` Binder transaction layouts:
 * - **TX3_4**: `cmd=1, get=2, register=3, unregister=4`
 * - **TX2_3**: `cmd=1, register=2, unregister=3`
 *
 * Strictly read-only (never issues `cmd` transactions to the MCU) and 100% defensive so
 * non-FYT head units degrade cleanly with zero crashes.
 */
class FytSyuToolkitClient(
    private val appContext: Context,
    private val workerHandler: Handler,
    private val prefs: RelayPreferences,
    private val onHeadlightStateUpdated: () -> Unit,
    private val onScanStateChanged: (HeadlightScanUiState) -> Unit = {},
) {
    private enum class SyuModuleAbi(
        val registerTx: Int,
        val unregisterTx: Int,
        val tag: String,
    ) {
        TX3_4(registerTx = 3, unregisterTx = 4, tag = "tx3"),
        TX2_3(registerTx = 2, unregisterTx = 3, tag = "tx2"),
    }

    private inner class ModuleCallbackBinder(
        private val moduleId: Int,
        private val isScanProbe: Boolean,
    ) : Binder(),
        IInterface {
        init {
            attachInterface(this, DESCRIPTOR_CALLBACK)
        }

        override fun asBinder(): IBinder = this

        override fun onTransact(
            code: Int,
            data: Parcel,
            reply: Parcel?,
            flags: Int,
        ): Boolean =
            when (code) {
                INTERFACE_TRANSACTION -> {
                    reply?.writeString(DESCRIPTOR_CALLBACK)
                    true
                }

                FIRST_CALL_TRANSACTION -> {
                    data.enforceInterface(DESCRIPTOR_CALLBACK)
                    val updateCode = data.readInt()
                    val ints = data.createIntArray()
                    val flts = data.createFloatArray()
                    val strs = data.createStringArray()
                    if ((flags and FLAG_ONEWAY) == 0) {
                        reply?.writeNoException()
                    }
                    handleIncomingUpdate(moduleId, updateCode, ints, flts, strs, isScanProbe)
                    true
                }

                else -> super.onTransact(code, data, reply, flags)
            }
    }

    private val mainCallback = ModuleCallbackBinder(MODULE_MAIN, isScanProbe = false)
    private val canbusCallback = ModuleCallbackBinder(MODULE_CANBUS, isScanProbe = false)
    private val mainScanCallback = ModuleCallbackBinder(MODULE_MAIN, isScanProbe = true)
    private val canbusScanCallback = ModuleCallbackBinder(MODULE_CANBUS, isScanProbe = true)

    @Volatile private var started = false
    @Volatile private var serviceBound = false
    @Volatile private var serviceConnected = false
    @Volatile private var activeAbi: SyuModuleAbi = SyuModuleAbi.TX3_4
    @Volatile private var mainModuleBinder: IBinder? = null
    @Volatile private var canbusModuleBinder: IBinder? = null
    @Volatile private var lastError: String? = null
    private val callbacksReceived = AtomicInteger(0)

    private val latestModuleValues = ConcurrentHashMap<String, Int>()
    private val registeredMainCodes = mutableSetOf<Int>()
    private val registeredCanbusCodes = mutableSetOf<Int>()

    // Scanner state
    @Volatile private var scanning = false
    private var scanStartElapsedMs = 0L
    private val scanDetector = HeadlightSignalDetector()
    private val scanRegisteredMainCodes = mutableSetOf<Int>()
    private val scanRegisteredCanbusCodes = mutableSetOf<Int>()

    private val _scanState = MutableStateFlow<HeadlightScanUiState>(HeadlightScanUiState.Idle)
    val scanState: StateFlow<HeadlightScanUiState> = _scanState.asStateFlow()

    private fun updateScanState(state: HeadlightScanUiState) {
        _scanState.value = state
        onScanStateChanged(state)
    }

    private val abiFallbackRunnable =
        Runnable {
            if (!started || !serviceConnected) return@Runnable
            if (callbacksReceived.get() == 0 && activeAbi == SyuModuleAbi.TX3_4) {
                logInfo("[SYU_IPC] No callbacks on tx3 — switching to tx2 ABI", tag = "NIGHT")
                activeAbi = SyuModuleAbi.TX2_3
                registeredMainCodes.clear()
                registeredCanbusCodes.clear()
                registerCoreSubscriptions()
                onHeadlightStateUpdated()
            }
        }

    private val scanTickRunnable =
        object : Runnable {
            override fun run() {
                if (!scanning || !started) return
                val elapsedMs = SystemClock.elapsedRealtime() - scanStartElapsedMs
                pollAndroidSettingsForScan(elapsedMs)

                val remainingSec = ((SCAN_DURATION_MS - elapsedMs + 999L) / 1000L).toInt().coerceAtLeast(0)
                val candidates = scanDetector.activeCandidateCount()

                // Auto-finish early once we have a clean OFF -> ON -> OFF round-trip match
                val earlyComplete =
                    elapsedMs >= MIN_EARLY_FINISH_MS && scanDetector.hasCleanRoundTripBinaryMatch()
                if (remainingSec <= 0 || earlyComplete) {
                    finishHeadlightScan(cancelled = false)
                } else {
                    updateScanState(
                        HeadlightScanUiState.Scanning(
                            remainingSeconds = remainingSec,
                            candidatesSeen = candidates,
                            syuConnected = serviceConnected,
                        ),
                    )
                    workerHandler.postDelayed(this, SCAN_TICK_MS)
                }
            }
        }

    private val serviceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(
                name: ComponentName?,
                service: IBinder?,
            ) {
                if (!started || service == null) return
                workerHandler.post {
                    onToolkitBinderReady(service)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                workerHandler.post {
                    logWarn("[SYU_IPC] Disconnected from com.syu.ms ($name)", tag = "NIGHT")
                    serviceConnected = false
                    mainModuleBinder = null
                    canbusModuleBinder = null
                    registeredMainCodes.clear()
                    registeredCanbusCodes.clear()
                    onHeadlightStateUpdated()
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                workerHandler.post {
                    logWarn("[SYU_IPC] Binding died for com.syu.ms ($name)", tag = "NIGHT")
                    serviceConnected = false
                    mainModuleBinder = null
                    canbusModuleBinder = null
                    registeredMainCodes.clear()
                    registeredCanbusCodes.clear()
                    onHeadlightStateUpdated()
                }
            }
        }

    fun start() {
        if (started) return
        started = true
        workerHandler.post { bindToToolkitService() }
    }

    fun stop() {
        if (!started) return
        started = false
        workerHandler.removeCallbacks(abiFallbackRunnable)
        workerHandler.removeCallbacks(scanTickRunnable)
        if (scanning) {
            scanning = false
            unregisterScanProbes()
            updateScanState(HeadlightScanUiState.Idle)
        }
        unregisterCoreSubscriptions()
        if (serviceBound) {
            try {
                appContext.unbindService(serviceConnection)
            } catch (_: Exception) {
            }
            serviceBound = false
        }
        serviceConnected = false
        mainModuleBinder = null
        canbusModuleBinder = null
        latestModuleValues.clear()
    }

    fun refreshSubscriptions() {
        workerHandler.post {
            if (started && serviceConnected) {
                registerCoreSubscriptions()
            }
        }
    }

    fun startHeadlightScan() {
        workerHandler.post {
            if (!started) return@post
            if (scanning) return@post
            scanning = true
            scanStartElapsedMs = SystemClock.elapsedRealtime()
            scanDetector.reset()

            // Capture baseline of Android Settings right away
            pollAndroidSettingsForScan(elapsedMs = 0L)

            // Subscribe temporarily across FYT MAIN + CANBUS code ranges
            if (serviceConnected) {
                registerScanProbes()
            } else if (!serviceBound) {
                bindToToolkitService()
            }

            updateScanState(
                HeadlightScanUiState.Scanning(
                    remainingSeconds = (SCAN_DURATION_MS / 1000L).toInt(),
                    candidatesSeen = 0,
                    syuConnected = serviceConnected,
                ),
            )
            logInfo(
                "[SYU_SCAN] Started 15s headlight signal scan (syuConnected=$serviceConnected, abi=${activeAbi.tag})",
                tag = "NIGHT",
            )
            workerHandler.removeCallbacks(scanTickRunnable)
            workerHandler.postDelayed(scanTickRunnable, SCAN_TICK_MS)
        }
    }

    fun cancelHeadlightScan() {
        workerHandler.post {
            if (scanning) {
                finishHeadlightScan(cancelled = true)
            } else {
                updateScanState(HeadlightScanUiState.Idle)
            }
        }
    }

    fun clearScanBanner() {
        if (!scanning) {
            updateScanState(HeadlightScanUiState.Idle)
        }
    }

    /**
     * Returns the active FYT headlight state (`true` = headlights ON / Night, `false` = OFF / Day),
     * or `null` if no FYT MCU headlight update has been received yet.
     */
    fun readHeadlightState(): Pair<String, Boolean>? {
        val settings = prefs.current
        if (settings.syuHeadlightModule >= 0 && settings.syuHeadlightCode >= 0) {
            val raw = latestModuleValues[moduleKey(settings.syuHeadlightModule, settings.syuHeadlightCode)] ?: return null
            val isOn = raw == settings.syuHeadlightOnValue
            val modName =
                when (settings.syuHeadlightModule) {
                    MODULE_MAIN -> "FYT Main"
                    MODULE_CANBUS -> "CANBUS"
                    else -> "Mod${settings.syuHeadlightModule}"
                }
            return "$modName #${settings.syuHeadlightCode}" to isOn
        }

        // Default FYT UIS7862 lamp signal: MODULE_MAIN (0), U_LAMPLET (4), non-zero = ON
        val rawLamplet = latestModuleValues[moduleKey(MODULE_MAIN, U_LAMPLET)] ?: return null
        return "FYT MCU" to (rawLamplet != 0)
    }

    /** Compact diagnostic badge for Display Settings. */
    fun diagnosticToken(): String {
        val settings = prefs.current
        val targetMod = if (settings.syuHeadlightModule >= 0) settings.syuHeadlightModule else MODULE_MAIN
        val targetCode = if (settings.syuHeadlightCode >= 0) settings.syuHeadlightCode else U_LAMPLET
        val rawVal = latestModuleValues[moduleKey(targetMod, targetCode)]
        val cbCount = callbacksReceived.get()
        return when {
            serviceConnected && rawVal != null -> "Syu:OK(${activeAbi.tag} m${targetMod}#${targetCode}=$rawVal)"
            serviceConnected && cbCount > 0 -> "Syu:OK(${activeAbi.tag} ${cbCount}cb)"
            serviceConnected -> "Syu:wait(${activeAbi.tag})"
            serviceBound -> "Syu:binding"
            lastError != null -> "Syu:err"
            else -> "Syu:none"
        }
    }

    private fun bindToToolkitService() {
        if (serviceBound || !started) return
        val explicitIntent =
            Intent(TOOLKIT_ACTION).setComponent(ComponentName(TOOLKIT_PACKAGE, TOOLKIT_SERVICE_CLASS))
        var accepted = tryBind(explicitIntent)
        if (!accepted) {
            val packageIntent = Intent(TOOLKIT_ACTION).setPackage(TOOLKIT_PACKAGE)
            accepted = tryBind(packageIntent)
        }
        serviceBound = accepted
        logInfo("[SYU_IPC] bindService(com.syu.ms) accepted=$accepted", tag = "NIGHT")
        if (!accepted) {
            onHeadlightStateUpdated()
        }
    }

    private fun tryBind(intent: Intent): Boolean =
        try {
            appContext.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName
            logWarn("[SYU_IPC] bindService exception: ${e.message}", tag = "NIGHT")
            false
        }

    private fun onToolkitBinderReady(toolkitBinder: IBinder) {
        if (!started) return
        serviceConnected = true
        lastError = null
        callbacksReceived.set(0)
        registeredMainCodes.clear()
        registeredCanbusCodes.clear()

        mainModuleBinder = queryRemoteModule(toolkitBinder, MODULE_MAIN)
        canbusModuleBinder = queryRemoteModule(toolkitBinder, MODULE_CANBUS)

        logInfo(
            "[SYU_IPC] Connected to com.syu.ms (main=${mainModuleBinder != null}, canbus=${canbusModuleBinder != null})",
            tag = "NIGHT",
        )

        activeAbi = SyuModuleAbi.TX3_4
        val ok = registerCoreSubscriptions()
        if (!ok && activeAbi == SyuModuleAbi.TX3_4) {
            logInfo("[SYU_IPC] tx3 register threw — immediately switching to tx2 ABI", tag = "NIGHT")
            activeAbi = SyuModuleAbi.TX2_3
            registeredMainCodes.clear()
            registeredCanbusCodes.clear()
            registerCoreSubscriptions()
        } else {
            workerHandler.removeCallbacks(abiFallbackRunnable)
            workerHandler.postDelayed(abiFallbackRunnable, ABI_PROBE_TIMEOUT_MS)
        }

        if (scanning) {
            registerScanProbes()
        }
        onHeadlightStateUpdated()
    }

    private fun registerCoreSubscriptions(): Boolean {
        val settings = prefs.current
        val mainTargetCodes = mutableSetOf(U_APP_ID, U_LAMPLET, U_ACC_ON)
        val canbusTargetCodes = mutableSetOf<Int>()

        if (settings.syuHeadlightModule == MODULE_MAIN && settings.syuHeadlightCode >= 0) {
            mainTargetCodes.add(settings.syuHeadlightCode)
        } else if (settings.syuHeadlightModule == MODULE_CANBUS && settings.syuHeadlightCode >= 0) {
            canbusTargetCodes.add(settings.syuHeadlightCode)
        }

        var allOk = true
        val main = mainModuleBinder
        if (main != null) {
            for (code in mainTargetCodes) {
                if (code !in registeredMainCodes) {
                    if (transactRegister(main, activeAbi, mainCallback, code, NOTIFY_CURRENT_VALUE)) {
                        registeredMainCodes.add(code)
                    } else {
                        allOk = false
                    }
                }
            }
        }
        val canbus = canbusModuleBinder
        if (canbus != null) {
            for (code in canbusTargetCodes) {
                if (code !in registeredCanbusCodes) {
                    if (transactRegister(canbus, activeAbi, canbusCallback, code, NOTIFY_CURRENT_VALUE)) {
                        registeredCanbusCodes.add(code)
                    } else {
                        allOk = false
                    }
                }
            }
        }
        return allOk
    }

    private fun unregisterCoreSubscriptions() {
        val main = mainModuleBinder
        if (main != null) {
            for (code in registeredMainCodes.toList()) {
                transactUnregister(main, activeAbi, mainCallback, code)
            }
        }
        registeredMainCodes.clear()

        val canbus = canbusModuleBinder
        if (canbus != null) {
            for (code in registeredCanbusCodes.toList()) {
                transactUnregister(canbus, activeAbi, canbusCallback, code)
            }
        }
        registeredCanbusCodes.clear()
    }

    private fun registerScanProbes() {
        val main = mainModuleBinder
        if (main != null) {
            for (code in 0..SCAN_MAX_CODE) {
                if (code !in scanRegisteredMainCodes) {
                    if (transactRegister(main, activeAbi, mainScanCallback, code, NOTIFY_CURRENT_VALUE)) {
                        scanRegisteredMainCodes.add(code)
                    }
                }
            }
        }
        val canbus = canbusModuleBinder
        if (canbus != null) {
            for (code in 0..SCAN_MAX_CODE) {
                if (code !in scanRegisteredCanbusCodes) {
                    if (transactRegister(canbus, activeAbi, canbusScanCallback, code, NOTIFY_CURRENT_VALUE)) {
                        scanRegisteredCanbusCodes.add(code)
                    }
                }
            }
        }
    }

    private fun unregisterScanProbes() {
        val main = mainModuleBinder
        if (main != null) {
            for (code in scanRegisteredMainCodes.toList()) {
                transactUnregister(main, activeAbi, mainScanCallback, code)
            }
        }
        scanRegisteredMainCodes.clear()

        val canbus = canbusModuleBinder
        if (canbus != null) {
            for (code in scanRegisteredCanbusCodes.toList()) {
                transactUnregister(canbus, activeAbi, canbusScanCallback, code)
            }
        }
        scanRegisteredCanbusCodes.clear()
    }

    private fun handleIncomingUpdate(
        moduleId: Int,
        updateCode: Int,
        ints: IntArray?,
        @Suppress("UNUSED_PARAMETER") flts: FloatArray?,
        @Suppress("UNUSED_PARAMETER") strs: Array<String>?,
        isScanProbe: Boolean,
    ) {
        val count = callbacksReceived.incrementAndGet()
        if (count == 1) {
            logInfo(
                "[SYU_IPC] First callback confirmed on ${activeAbi.tag}: mod=$moduleId code=$updateCode ints=${ints?.contentToString()}",
                tag = "NIGHT",
            )
        }
        val intVal = ints?.firstOrNull() ?: return
        val key = moduleKey(moduleId, updateCode)

        if (scanning) {
            val elapsed = SystemClock.elapsedRealtime() - scanStartElapsedMs
            scanDetector.record(key, intVal.toString(), elapsed)
        }

        if (!isScanProbe) {
            val prev = latestModuleValues.put(key, intVal)
            if (prev != intVal) {
                val settings = prefs.current
                val isWatched =
                    (settings.syuHeadlightModule == moduleId && settings.syuHeadlightCode == updateCode) ||
                        (settings.syuHeadlightModule < 0 && moduleId == MODULE_MAIN && updateCode == U_LAMPLET)
                if (isWatched || count == 1) {
                    if (isWatched) {
                        logInfo(
                            "[SYU_IPC] Headlight signal $key changed: $prev -> $intVal",
                            tag = "NIGHT",
                        )
                    }
                    onHeadlightStateUpdated()
                }
            }
        }
    }

    private fun pollAndroidSettingsForScan(elapsedMs: Long) {
        snapshotSettingsTable("system", Settings.System.CONTENT_URI, elapsedMs)
        snapshotSettingsTable("secure", Settings.Secure.CONTENT_URI, elapsedMs)
        snapshotSettingsTable("global", Settings.Global.CONTENT_URI, elapsedMs)
    }

    private fun snapshotSettingsTable(
        namespace: String,
        uri: Uri,
        elapsedMs: Long,
    ) {
        try {
            appContext.contentResolver
                .query(uri, arrayOf("name", "value"), null, null, null)
                ?.use { cursor ->
                    val nameIdx = cursor.getColumnIndex("name")
                    val valIdx = cursor.getColumnIndex("value")
                    if (nameIdx < 0 || valIdx < 0) return
                    while (cursor.moveToNext()) {
                        val name = cursor.getString(nameIdx) ?: continue
                        val value = cursor.getString(valIdx) ?: continue
                        if (value.length <= 16) {
                            scanDetector.record("setting:$namespace:$name", value, elapsedMs)
                        }
                    }
                }
        } catch (_: Exception) {
        }
    }

    private fun finishHeadlightScan(cancelled: Boolean) {
        workerHandler.removeCallbacks(scanTickRunnable)
        scanning = false
        unregisterScanProbes()

        if (cancelled) {
            updateScanState(HeadlightScanUiState.Idle)
            logInfo("[SYU_SCAN] Scan cancelled by user", tag = "NIGHT")
            return
        }

        val best = scanDetector.pickBestCandidate()
        if (best == null) {
            val reason =
                if (serviceConnected) {
                    "No signal changed during scan (${diagnosticToken()}). Check ILL wire / CANBUS."
                } else {
                    "No signal changed (com.syu.ms unavailable on this head unit)."
                }
            logWarn("[SYU_SCAN] $reason", tag = "NIGHT")
            updateScanState(HeadlightScanUiState.NotFound(reason))
            return
        }

        val parts = best.key.split(":", limit = 3)
        when (parts.getOrNull(0)) {
            "syu" -> {
                val mod = parts.getOrNull(1)?.toIntOrNull() ?: MODULE_MAIN
                val code = parts.getOrNull(2)?.toIntOrNull() ?: U_LAMPLET
                val onInt = best.onValue.toIntOrNull() ?: 1
                prefs.saveLearnedSyuHeadlight(mod, code, onInt)
                registerCoreSubscriptions()
                // Force an immediate state push for the newly bound code
                val binder = if (mod == MODULE_CANBUS) canbusModuleBinder else mainModuleBinder
                val cb = if (mod == MODULE_CANBUS) canbusCallback else mainCallback
                if (binder != null) {
                    transactUnregister(binder, activeAbi, cb, code)
                    transactRegister(binder, activeAbi, cb, code, NOTIFY_CURRENT_VALUE)
                }
            }

            "setting" -> {
                val ns = parts.getOrNull(1).orEmpty()
                val key = parts.getOrNull(2).orEmpty()
                if (ns.isNotEmpty() && key.isNotEmpty()) {
                    prefs.saveLearnedSettingHeadlight(ns, key, best.onValue)
                }
            }
        }

        logInfo(
            "[SYU_SCAN] Locked headlight signal: ${best.key} (off=${best.offValue}, on=${best.onValue}, roundTrip=${best.isRoundTrip})",
            tag = "NIGHT",
        )
        updateScanState(HeadlightScanUiState.Detected(best.label))
        onHeadlightStateUpdated()
    }

    private fun queryRemoteModule(
        toolkitBinder: IBinder,
        moduleId: Int,
    ): IBinder? {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR_TOOLKIT)
            data.writeInt(moduleId)
            toolkitBinder.transact(TX_GET_REMOTE_MODULE, data, reply, 0)
            if (reply.dataSize() > 0) {
                reply.readException()
                reply.readStrongBinder()
            } else {
                null
            }
        } catch (e: Exception) {
            lastError = e.javaClass.simpleName
            logWarn("[SYU_IPC] getRemoteModule($moduleId) failed: ${e.message}", tag = "NIGHT")
            null
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactRegister(
        moduleBinder: IBinder,
        abi: SyuModuleAbi,
        callback: IBinder,
        updateCode: Int,
        notifyFlag: Int,
    ): Boolean {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(DESCRIPTOR_MODULE)
            data.writeStrongBinder(callback)
            data.writeInt(updateCode)
            data.writeInt(notifyFlag)
            val ok = moduleBinder.transact(abi.registerTx, data, reply, 0)
            if (ok && reply.dataSize() > 0) {
                reply.readException()
            }
            ok
        } catch (e: Exception) {
            logWarn("[SYU_IPC] register(${abi.tag}, code=$updateCode) failed: ${e.message}", tag = "NIGHT")
            false
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    private fun transactUnregister(
        moduleBinder: IBinder,
        abi: SyuModuleAbi,
        callback: IBinder,
        updateCode: Int,
    ) {
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            data.writeInterfaceToken(DESCRIPTOR_MODULE)
            data.writeStrongBinder(callback)
            data.writeInt(updateCode)
            moduleBinder.transact(abi.unregisterTx, data, reply, 0)
            if (reply.dataSize() > 0) {
                reply.readException()
            }
        } catch (_: Exception) {
        } finally {
            reply.recycle()
            data.recycle()
        }
    }

    companion object {
        private const val TOOLKIT_PACKAGE = "com.syu.ms"
        private const val TOOLKIT_SERVICE_CLASS = "app.ToolkitService"
        private const val TOOLKIT_ACTION = "com.syu.ms.toolkit"

        private const val DESCRIPTOR_TOOLKIT = "com.syu.ipc.IRemoteToolkit"
        private const val DESCRIPTOR_MODULE = "com.syu.ipc.IRemoteModule"
        private const val DESCRIPTOR_CALLBACK = "com.syu.ipc.IModuleCallback"

        private const val TX_GET_REMOTE_MODULE = IBinder.FIRST_CALL_TRANSACTION
        private const val NOTIFY_CURRENT_VALUE = 1

        const val MODULE_MAIN = 0
        const val MODULE_CANBUS = 7

        // Verified FYT UIS7862 FinalMain update codes
        const val U_APP_ID = 0
        const val U_LAMPLET = 4
        const val U_ACC_ON = 50

        private const val ABI_PROBE_TIMEOUT_MS = 1_200L
        private const val SCAN_DURATION_MS = 15_000L
        private const val MIN_EARLY_FINISH_MS = 4_000L
        private const val SCAN_TICK_MS = 700L
        private const val SCAN_MAX_CODE = 150

        internal fun moduleKey(
            moduleId: Int,
            updateCode: Int,
        ): String = "syu:$moduleId:$updateCode"
    }
}
