package com.carlink.ui

import android.app.Activity
import android.content.Intent
import android.provider.Settings
import android.view.HapticFeedbackConstants
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.VerticalDivider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.carlink.BuildConfig
import com.carlink.CarlinkManager
import com.carlink.logging.FileLogManager
import com.carlink.protocol.MessageSerializer
import com.carlink.protocol.PhoneType
import com.carlink.relay.BackgroundVoiceMode
import com.carlink.relay.ConnectionMode
import com.carlink.relay.DecodingMethod
import com.carlink.relay.FallbackAssistantResolver
import com.carlink.relay.HeadlightScanUiState
import com.carlink.relay.ImageScaleMode
import com.carlink.relay.NightModeMonitor
import com.carlink.relay.NightModeSource
import com.carlink.relay.RelayAutomation
import com.carlink.relay.RelayPreferences
import com.carlink.relay.RelaySettings
import com.carlink.relay.SteeringWheelVoiceKey
import com.carlink.relay.UpdateChecker
import com.carlink.ui.components.RelayConnectingPulse
import com.carlink.ui.components.RelayD3Badge
import com.carlink.ui.components.RelayIcons
import com.carlink.ui.settings.AaResolutionTier
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.ui.settings.AdapterNameMode
import com.carlink.ui.settings.AudioSourceConfig
import com.carlink.ui.settings.CallQualityConfig
import com.carlink.ui.settings.ChargeModeConfig
import com.carlink.ui.settings.DisplayMode
import com.carlink.ui.settings.DisplayModePreference
import com.carlink.ui.settings.DisplaySizeConfig
import com.carlink.ui.settings.FpsConfig
import com.carlink.ui.settings.HandDriveConfig
import com.carlink.ui.settings.LogsTabContent
import com.carlink.ui.settings.MediaDelayConfig
import com.carlink.ui.settings.MicSourceConfig
import com.carlink.ui.settings.SessionSnapshot
import com.carlink.ui.settings.WiFiBandConfig
import com.carlink.ui.settings.WiFiChannelConfig
import com.carlink.ui.settings.rememberSessionSnapshot
import kotlinx.coroutines.launch

private enum class RelayPage {
    DASHBOARD,
    SETTINGS,
    LOGS,
}

private enum class SettingsCategory(
    val label: String,
    val icon: ImageVector,
) {
    STARTUP("Startup", RelayIcons.Bolt),
    DISPLAY("Display", RelayIcons.Monitor),
    AUDIO("Audio", RelayIcons.VolumeUp),
    ADAPTER("Adapter", RelayIcons.Usb),
    TOOLS("Tools", Icons.Default.Build),
}

private val CyanAccent = Color(0xFF38BDF8)
private val EmeraldAccent = Color(0xFF34D399)
private val AmberAccent = Color(0xFFFBBF24)
private val LaunchGradientStart = Color(0xFF22D3EE)
private val LaunchGradientEnd = Color(0xFF10B981)
private val DeepTrackSurface = Color(0xFF0A0E15)
private val RailSurface = Color(0xFF0A0E14)
private val OnAccentInk = Color(0xFF051A26)

/**
 * Relay Cockpit UI — Minimalist 768×820 Hero Dashboard, Ergonomic Two-Pane Style 3B Settings
 * (left category rail + centered control cards clear of the right screen edge), and Logs.
 */
@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
fun SettingsScreen(
    carlinkManager: CarlinkManager,
    fileLogManager: FileLogManager?,
    nightModeMonitor: NightModeMonitor,
    initialOpenSettings: Boolean = false,
    onConsumedInitialSettings: () -> Unit = {},
    onReturnToProjection: (() -> Unit)? = null,
    onReinitForDisplayMode: (DisplayMode) -> Unit = {},
    onResetConnection: () -> Unit = {},
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()

    val relayPrefs = remember(context) { RelayPreferences.getInstance(context) }
    val adapterPrefs = remember(context) { AdapterConfigPreference.getInstance(context) }
    val displayModePrefs = remember(context) { DisplayModePreference.getInstance(context) }

    val relaySettings by relayPrefs.settingsFlow.collectAsState()
    val nightState by nightModeMonitor.signalState.collectAsState()
    val snapshot by rememberSessionSnapshot(carlinkManager)

    var activePage by remember(carlinkManager) {
        mutableStateOf(if (initialOpenSettings) RelayPage.SETTINGS else RelayPage.DASHBOARD)
    }
    LaunchedEffect(initialOpenSettings) {
        if (initialOpenSettings) {
            activePage = RelayPage.SETTINGS
            onConsumedInitialSettings()
        }
    }

    var devices by remember(carlinkManager) { mutableStateOf(carlinkManager.pairedDevices) }
    DisposableEffect(carlinkManager) {
        val listener = CarlinkManager.DeviceListener { updated -> devices = updated }
        carlinkManager.addDeviceListener(listener)
        devices = carlinkManager.pairedDevices
        onDispose { carlinkManager.removeDeviceListener(listener) }
    }
    LaunchedEffect(snapshot.state, snapshot.connectedBtMac) {
        if (carlinkManager.pairedDevices != devices) {
            devices = carlinkManager.pairedDevices
        }
    }

    var editingDriver by remember { mutableStateOf<CarlinkManager.DeviceInfo?>(null) }
    var showRenameAdapterDialog by remember { mutableStateOf(false) }
    var showCloseAppDialog by remember { mutableStateOf(false) }

    BackHandler(enabled = activePage != RelayPage.DASHBOARD) {
        activePage =
            when (activePage) {
                RelayPage.LOGS -> RelayPage.SETTINGS
                RelayPage.SETTINGS -> RelayPage.DASHBOARD
                RelayPage.DASHBOARD -> RelayPage.DASHBOARD
            }
    }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
    ) {
        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            when (activePage) {
                RelayPage.DASHBOARD -> {
                    RelayCockpitDashboard(
                        carlinkManager = carlinkManager,
                        snapshot = snapshot,
                        devices = devices,
                        relayPrefs = relayPrefs,
                        relaySettings = relaySettings,
                        nightModeSource = relaySettings.nightModeSource,
                        isNight = nightState.isNight,
                        isManualNightOverride = nightState.isManualTestOverride,
                        onToggleLiveNight = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            nightModeMonitor.triggerLiveTest(!nightState.isNight)
                        },
                        onReturnToProjection = onReturnToProjection,
                        onOpenSettings = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            activePage = RelayPage.SETTINGS
                        },
                        onEditDriver = { editingDriver = it },
                        onOpenAutoKit = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            UpdateChecker.openAutoKit(context)
                        },
                    )
                }

                RelayPage.SETTINGS -> {
                    RelaySplitSettingsView(
                        carlinkManager = carlinkManager,
                        relayPrefs = relayPrefs,
                        relaySettings = relaySettings,
                        adapterPrefs = adapterPrefs,
                        displayModePrefs = displayModePrefs,
                        nightModeMonitor = nightModeMonitor,
                        onBack = { activePage = RelayPage.DASHBOARD },
                        onOpenLogs = { activePage = RelayPage.LOGS },
                        onOpenRenameAdapter = { showRenameAdapterDialog = true },
                        onRequestCloseApp = { showCloseAppDialog = true },
                        onReinitForDisplayMode = onReinitForDisplayMode,
                        onApplyRestartNeeded = { onResetConnection() },
                    )
                }

                RelayPage.LOGS -> {
                    Column(modifier = Modifier.fillMaxSize()) {
                        RelayTopSubBar(
                            title = "Logs",
                            onBack = { activePage = RelayPage.SETTINGS },
                        )
                        Box(
                            modifier =
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .padding(end = 32.dp),
                        ) {
                            LogsTabContent(context = context, fileLogManager = fileLogManager)
                        }
                    }
                }
            }
        }
    }

    editingDriver?.let { dev ->
        DriverProfileEditorDialog(
            device = dev,
            initialName = relayPrefs.getCustomDriverName(dev.btMac),
            initialColorIndex = relayPrefs.getDriverColorIndex(dev.btMac),
            onSave = { name, colorIdx ->
                relayPrefs.setDriverProfile(dev.btMac, name, colorIdx)
                editingDriver = null
            },
            onDismiss = { editingDriver = null },
        )
    }

    if (showRenameAdapterDialog) {
        val currentCfg = remember { adapterPrefs.getUserConfigSync() }
        val liveBt =
            carlinkManager.reportedBtName
                .ifBlank { relaySettings.lastKnownAdapterBtName }
                .ifBlank { snapshot.adapterName }
        val liveWifi =
            carlinkManager.reportedWifiName
                .ifBlank { relaySettings.lastKnownAdapterWifiName }
                .ifBlank { liveBt }
        RenameAdapterDialog(
            liveBtName = liveBt,
            liveWifiName = liveWifi,
            initialBt = currentCfg.customBtName.ifBlank { liveBt },
            initialWifi = currentCfg.customWifiName.ifBlank { liveWifi },
            onConfirm = { bt, wifi ->
                val cleanBt = MessageSerializer.sanitizeAdapterName(bt)
                val cleanWifi = MessageSerializer.sanitizeAdapterName(wifi.ifBlank { cleanBt })
                if (cleanBt.isNotEmpty()) {
                    carlinkManager.renameAdapter(cleanBt, cleanWifi.ifEmpty { cleanBt })
                }
                showRenameAdapterDialog = false
            },
            onRestoreAutoKit = {
                carlinkManager.restoreAutoKitName()
                showRenameAdapterDialog = false
            },
            onKeepExisting = {
                scope.launch { adapterPrefs.setKeepExistingAdapterName() }
                showRenameAdapterDialog = false
            },
            onDismiss = { showRenameAdapterDialog = false },
        )
    }

    if (showCloseAppDialog) {
        AlertDialog(
            onDismissRequest = { showCloseAppDialog = false },
            title = { Text("Close Relay?") },
            text = { Text("This cleanly disconnects the adapter and exits Relay.") },
            confirmButton = {
                Button(
                    onClick = {
                        showCloseAppDialog = false
                        carlinkManager.stop()
                        (context as? Activity)?.finish()
                    },
                    colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error),
                ) {
                    Text("Close")
                }
            },
            dismissButton = {
                TextButton(onClick = { showCloseAppDialog = false }) { Text("Cancel") }
            },
        )
    }
}

// =================================================================================================
// 1. MINIMALIST COCKPIT HUB MAIN SCREEN (768×820 — Zero Right Reach, No Bottom Bar)
// =================================================================================================

@Suppress("LongMethod", "LongParameterList")
@Composable
private fun RelayCockpitDashboard(
    carlinkManager: CarlinkManager,
    snapshot: SessionSnapshot,
    devices: List<CarlinkManager.DeviceInfo>,
    relayPrefs: RelayPreferences,
    relaySettings: RelaySettings,
    nightModeSource: NightModeSource,
    isNight: Boolean,
    isManualNightOverride: Boolean,
    onToggleLiveNight: () -> Unit,
    onReturnToProjection: (() -> Unit)?,
    onOpenSettings: () -> Unit,
    onEditDriver: (CarlinkManager.DeviceInfo) -> Unit,
    onOpenAutoKit: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val autoKitInstalled = remember(context) { UpdateChecker.isAutoKitInstalled(context) }
    val profileRev = relaySettings.driverProfileRevision

    val lastUpdateCheck by UpdateChecker.lastResult.collectAsState()
    val showUpdateDot = relaySettings.updateCheckerEnabled && lastUpdateCheck?.hasAnyUpdate == true

    val orderedDevices =
        remember(devices, snapshot.activeWirelessMac, profileRev) {
            devices.sortedWith(
                compareByDescending<CarlinkManager.DeviceInfo> { it.btMac == snapshot.activeWirelessMac }
                    .thenBy { relayPrefs.getDriverDisplayName(it.btMac, it.name).lowercase() },
            )
        }

    val isSearchingEmpty = onReturnToProjection == null && orderedDevices.isEmpty()

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isCompact = maxWidth < 600.dp

        Column(
            modifier =
                Modifier
                    .fillMaxSize()
                    .padding(
                        horizontal = if (isCompact) 18.dp else 28.dp,
                        vertical = if (isCompact) 16.dp else 22.dp,
                    ),
            verticalArrangement = Arrangement.SpaceBetween,
        ) {
            // Minimal Top Bar — Settings & Auto Night placed comfortably on TOP-LEFT (zero right-edge reach!)
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isCompact) 8.dp else 12.dp),
            ) {
                RelayD3Badge(size = if (isCompact) 36.dp else 44.dp, showGlassContainer = true)

                Text(
                    text = "Relay",
                    fontSize = if (isCompact) 21.sp else 27.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    letterSpacing = (-0.4).sp,
                )

                // Quiet status dot beside Relay when drivers are available or projecting
                if (!isSearchingEmpty) {
                    val (dotColor, shortStatus) =
                        when (snapshot.state) {
                            CarlinkManager.State.STREAMING -> EmeraldAccent to "Active"
                            CarlinkManager.State.DEVICE_CONNECTED -> CyanAccent to "Connecting"
                            CarlinkManager.State.CONNECTING -> EmeraldAccent to "Ready"
                            CarlinkManager.State.DISCONNECTED -> Color(0xFF64748B) to "Standby"
                        }
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        modifier = Modifier.padding(start = 1.dp),
                    ) {
                        Box(
                            modifier =
                                Modifier
                                    .size(if (isCompact) 7.dp else 8.dp)
                                    .clip(CircleShape)
                                    .background(dotColor),
                        )
                        Text(
                            text = shortStatus,
                            fontSize = if (isCompact) 12.sp else 14.sp,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                        )
                    }
                }

                Spacer(Modifier.width(if (isCompact) 2.dp else 4.dp))

                // Top-left Settings Icon Button (no far-right reach!)
                Box {
                    Surface(
                        onClick = onOpenSettings,
                        modifier = Modifier.size(if (isCompact) 38.dp else 44.dp),
                        shape = RoundedCornerShape(if (isCompact) 11.dp else 13.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(
                                imageVector = Icons.Default.Settings,
                                contentDescription = "Settings",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(if (isCompact) 18.dp else 21.dp),
                            )
                        }
                    }
                    if (showUpdateDot) {
                        Box(
                            modifier =
                                Modifier
                                    .size(9.dp)
                                    .align(Alignment.TopEnd)
                                    .clip(CircleShape)
                                    .background(AmberAccent)
                                    .border(2.dp, MaterialTheme.colorScheme.background, CircleShape),
                        )
                    }
                }

                // Compact Night/Day pill sits directly beside Settings (still left/center-left!)
                if (!isSearchingEmpty) {
                    val nightPillText =
                        when {
                            isManualNightOverride -> if (isNight) "Night" else "Day"
                            nightModeSource == NightModeSource.HEADLIGHTS_ILL ||
                                nightModeSource == NightModeSource.SUNSET_SUNRISE ||
                                nightModeSource == NightModeSource.SCHEDULE ->
                                if (isNight) "Auto Night" else "Auto Day"
                            else -> if (isNight) "Night" else "Day"
                        }
                    Surface(
                        onClick = onToggleLiveNight,
                        shape = RoundedCornerShape(999.dp),
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Row(
                            modifier =
                                Modifier.padding(
                                    horizontal = if (isCompact) 10.dp else 14.dp,
                                    vertical = if (isCompact) 8.dp else 10.dp,
                                ),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(if (isCompact) 5.dp else 7.dp),
                        ) {
                            Icon(
                                imageVector = if (isNight) RelayIcons.DarkMode else RelayIcons.LightMode,
                                contentDescription = "Theme mode",
                                tint = if (isNight) CyanAccent else AmberAccent,
                                modifier = Modifier.size(if (isCompact) 14.dp else 16.dp),
                            )
                            Text(
                                text = nightPillText,
                                fontSize = if (isCompact) 12.sp else 14.sp,
                                fontWeight = FontWeight.Medium,
                                color = MaterialTheme.colorScheme.onSurface,
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // Main Center Stage (fills screen cleanly — NO bottom 4-tile bar!)
            Box(
                modifier =
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(vertical = if (isCompact) 16.dp else 22.dp),
                contentAlignment = Alignment.Center,
            ) {
                when {
                    // STATE 1: Mid-Drive Session Running Underneath
                    onReturnToProjection != null -> {
                        ActiveProjectionHub(
                            snapshot = snapshot,
                            orderedDevices = orderedDevices,
                            relayPrefs = relayPrefs,
                            isCompact = isCompact,
                            onReturnToProjection = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onReturnToProjection()
                            },
                            onSwitchDriver = { mac ->
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                carlinkManager.connectToDevice(mac)
                            },
                            onDisconnect = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                carlinkManager.disconnectPhone()
                            },
                        )
                    }

                    // STATE 2: Serene Unplugged / Connecting / Ready-to-Pair Empty State (Zero Clutter!)
                    orderedDevices.isEmpty() -> {
                        MinimalConnectingStage(
                            isAdapterConnected = snapshot.isAdapterConnected,
                            autoKitInstalled = autoKitInstalled,
                            isCompact = isCompact,
                            onOpenAutoKit = onOpenAutoKit,
                            onRefresh = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                carlinkManager.refreshDeviceList()
                            },
                        )
                    }

                    // STATE 3: Hero 2-Column Driver Cards (Proportionally scaled across wide & compact screens!)
                    else -> {
                        HeroDriversStage(
                            orderedDevices = orderedDevices,
                            snapshot = snapshot,
                            relayPrefs = relayPrefs,
                            isCompact = isCompact,
                            onLaunchOrSwitch = { device ->
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                carlinkManager.connectToDevice(device.btMac)
                            },
                            onEditDriver = { device ->
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                onEditDriver(device)
                            },
                        )
                    }
                }
            }

            // Whisper-quiet footer — plain English, zero boxes or clutter
            val whisperMode =
                when {
                    isManualNightOverride -> if (isNight) "Night Preview" else "Day Preview"
                    nightModeSource == NightModeSource.HEADLIGHTS_ILL -> "Auto Headlights"
                    nightModeSource == NightModeSource.SUNSET_SUNRISE -> "Auto Sunset"
                    nightModeSource == NightModeSource.SCHEDULE -> "Scheduled Theme"
                    nightModeSource == NightModeSource.SYSTEM_THEME -> "System Theme"
                    nightModeSource == NightModeSource.ALWAYS_ON -> "Night Mode"
                    else -> "Day Mode"
                }
            val whisperText =
                if (isSearchingEmpty) {
                    whisperMode
                } else {
                    "$whisperMode  •  Ready"
                }
            Text(
                text = whisperText,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.58f),
                textAlign = TextAlign.Center,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

@Composable
private fun MinimalConnectingStage(
    isAdapterConnected: Boolean,
    autoKitInstalled: Boolean,
    isCompact: Boolean,
    onOpenAutoKit: () -> Unit,
    onRefresh: () -> Unit,
) {
    Column(
        modifier = Modifier.fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isCompact) 16.dp else 20.dp),
    ) {
        RelayConnectingPulse(diameter = if (isCompact) 220.dp else 272.dp)

        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Text(
                text = if (isAdapterConnected) "Ready to Pair" else "Connecting…",
                fontSize = if (isCompact) 24.sp else 28.sp,
                fontWeight = FontWeight.SemiBold,
                color = MaterialTheme.colorScheme.onSurface,
                letterSpacing = (-0.4).sp,
            )
            Text(
                text = if (isAdapterConnected) "Pair a phone to begin" else "Waiting for wireless adapter",
                fontSize = if (isCompact) 14.sp else 15.sp,
                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.72f),
            )
        }

        if (isAdapterConnected) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (autoKitInstalled) {
                    Surface(
                        onClick = onOpenAutoKit,
                        shape = RoundedCornerShape(999.dp),
                        color = CyanAccent.copy(alpha = 0.16f),
                        border = BorderStroke(1.dp, CyanAccent.copy(alpha = 0.55f)),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 20.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(
                                imageVector = RelayIcons.OpenInNew,
                                contentDescription = null,
                                tint = CyanAccent,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Open AutoKit",
                                style = MaterialTheme.typography.labelLarge,
                                color = CyanAccent,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
                Surface(
                    onClick = onRefresh,
                    shape = RoundedCornerShape(999.dp),
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 18.dp, vertical = 11.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Default.Refresh,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(16.dp),
                        )
                        Text(
                            text = "Refresh",
                            style = MaterialTheme.typography.labelLarge,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroDriversStage(
    orderedDevices: List<CarlinkManager.DeviceInfo>,
    snapshot: SessionSnapshot,
    relayPrefs: RelayPreferences,
    isCompact: Boolean,
    onLaunchOrSwitch: (CarlinkManager.DeviceInfo) -> Unit,
    onEditDriver: (CarlinkManager.DeviceInfo) -> Unit,
) {
    val activeMac = snapshot.activeWirelessMac
    val primaryHighlightMac = activeMac ?: orderedDevices.firstOrNull()?.btMac

    if (orderedDevices.size == 1) {
        val device = orderedDevices.first()
        val friendlyName = relayPrefs.getDriverDisplayName(device.btMac, device.name)
        val accent = relayPrefs.getDriverAccentColor(device.btMac)
        val isActive = device.btMac == activeMac
        val isConnecting =
            !isActive &&
                snapshot.connectedBtMac == device.btMac &&
                snapshot.state == CarlinkManager.State.DEVICE_CONNECTED

        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            HeroDriverCard(
                modifier =
                    Modifier
                        .widthIn(max = if (isCompact) 310.dp else 390.dp)
                        .fillMaxWidth()
                        .heightIn(
                            min = if (isCompact) 320.dp else 430.dp,
                            max = if (isCompact) 380.dp else 510.dp,
                        ),
                device = device,
                friendlyName = friendlyName,
                accent = accent,
                isPrimaryVisual = true,
                isActive = isActive,
                isConnecting = isConnecting,
                isCompact = isCompact,
                onConnect = { onLaunchOrSwitch(device) },
                onEdit = { onEditDriver(device) },
            )
        }
    } else if (orderedDevices.size == 2) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .heightIn(
                        min = if (isCompact) 315.dp else 440.dp,
                        max = if (isCompact) 370.dp else 520.dp,
                    ),
            horizontalArrangement = Arrangement.spacedBy(if (isCompact) 12.dp else 22.dp),
        ) {
            orderedDevices.forEach { device ->
                val friendlyName = relayPrefs.getDriverDisplayName(device.btMac, device.name)
                val accent = relayPrefs.getDriverAccentColor(device.btMac)
                val isActive = device.btMac == activeMac
                val isPrimaryVisual = device.btMac == primaryHighlightMac
                val isConnecting =
                    !isActive &&
                        snapshot.connectedBtMac == device.btMac &&
                        snapshot.state == CarlinkManager.State.DEVICE_CONNECTED

                HeroDriverCard(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    device = device,
                    friendlyName = friendlyName,
                    accent = accent,
                    isPrimaryVisual = isPrimaryVisual,
                    isActive = isActive,
                    isConnecting = isConnecting,
                    isCompact = isCompact,
                    onConnect = { onLaunchOrSwitch(device) },
                    onEdit = { onEditDriver(device) },
                )
            }
        }
    } else {
        // 3+ paired phones: scrollable proportional 2-column grid
        val gridScroll = rememberScrollState()
        Column(
            modifier = Modifier.fillMaxSize().verticalScroll(gridScroll),
            verticalArrangement = Arrangement.spacedBy(if (isCompact) 12.dp else 18.dp),
        ) {
            orderedDevices.chunked(2).forEach { rowDevices ->
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(if (isCompact) 12.dp else 18.dp),
                ) {
                    rowDevices.forEach { device ->
                        val friendlyName = relayPrefs.getDriverDisplayName(device.btMac, device.name)
                        val accent = relayPrefs.getDriverAccentColor(device.btMac)
                        val isActive = device.btMac == activeMac
                        val isPrimaryVisual = device.btMac == primaryHighlightMac
                        val isConnecting =
                            !isActive &&
                                snapshot.connectedBtMac == device.btMac &&
                                snapshot.state == CarlinkManager.State.DEVICE_CONNECTED

                        HeroDriverCard(
                            modifier = Modifier.weight(1f).height(if (isCompact) 275.dp else 340.dp),
                            device = device,
                            friendlyName = friendlyName,
                            accent = accent,
                            isPrimaryVisual = isPrimaryVisual,
                            isActive = isActive,
                            isConnecting = isConnecting,
                            isCompact = isCompact,
                            onConnect = { onLaunchOrSwitch(device) },
                            onEdit = { onEditDriver(device) },
                        )
                    }
                    if (rowDevices.size == 1) {
                        Spacer(Modifier.weight(1f))
                    }
                }
            }
        }
    }
}

@Composable
private fun HeroDriverCard(
    modifier: Modifier = Modifier,
    device: CarlinkManager.DeviceInfo,
    friendlyName: String,
    accent: Color,
    isPrimaryVisual: Boolean,
    isActive: Boolean,
    isConnecting: Boolean,
    isCompact: Boolean,
    onConnect: () -> Unit,
    onEdit: () -> Unit,
) {
    val platformBadge =
        when {
            device.type.equals("AndroidAuto", ignoreCase = true) -> "Android Auto"
            device.type.equals("CarPlay", ignoreCase = true) -> "CarPlay"
            device.type.isNotBlank() -> device.type
            else -> "Wireless"
        }
    val initials = remember(friendlyName) { computeDriverInitials(friendlyName) }
    val shape = RoundedCornerShape(if (isCompact) 22.dp else 26.dp)

    val cardBrush =
        if (isPrimaryVisual) {
            Brush.verticalGradient(
                colors = listOf(accent.copy(alpha = 0.14f), Color(0xFF121823), Color(0xFF0E141D)),
            )
        } else {
            Brush.verticalGradient(
                colors = listOf(Color(0xFF161E2B), Color(0xFF101620)),
            )
        }

    Surface(
        onClick = onConnect,
        modifier = modifier,
        shape = shape,
        color = Color.Transparent,
        border =
            BorderStroke(
                width = if (isPrimaryVisual) 1.75.dp else 1.dp,
                color = if (isPrimaryVisual) accent.copy(alpha = 0.85f) else MaterialTheme.colorScheme.outlineVariant,
            ),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxSize()
                    .background(cardBrush)
                    .padding(
                        horizontal = if (isCompact) 14.dp else 22.dp,
                        vertical = if (isCompact) 16.dp else 24.dp,
                    ),
        ) {
            // Subtle edit icon placed top-LEFT of card (never hugs the far-right screen edge!)
            IconButton(
                onClick = onEdit,
                modifier = Modifier.align(Alignment.TopStart).size(if (isCompact) 30.dp else 36.dp),
            ) {
                Icon(
                    imageVector = Icons.Default.Edit,
                    contentDescription = "Customize driver",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.55f),
                    modifier = Modifier.size(if (isCompact) 15.dp else 17.dp),
                )
            }

            Column(
                modifier = Modifier.fillMaxSize(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.SpaceBetween,
            ) {
                Spacer(Modifier.height(if (isCompact) 8.dp else 10.dp))

                // Glowing circular monogram avatar ring (proportionally scaled on compact screens)
                Box(
                    modifier =
                        Modifier
                            .size(if (isCompact) 76.dp else 116.dp)
                            .drawBehind {
                                drawCircle(
                                    brush =
                                        Brush.radialGradient(
                                            colors =
                                                listOf(
                                                    accent.copy(alpha = if (isPrimaryVisual) 0.34f else 0.22f),
                                                    Color.Transparent,
                                                ),
                                            center = Offset(size.width / 2f, size.height / 2f),
                                            radius = size.minDimension * 0.78f,
                                        ),
                                    radius = size.minDimension * 0.78f,
                                )
                            }
                            .clip(CircleShape)
                            .background(accent.copy(alpha = 0.10f))
                            .border(
                                width = if (isCompact) 3.5.dp else 4.5.dp,
                                color = accent,
                                shape = CircleShape,
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = initials,
                        fontSize =
                            if (isCompact) {
                                if (initials.length > 1) 24.sp else 30.sp
                            } else {
                                if (initials.length > 1) 34.sp else 42.sp
                            },
                        fontWeight = FontWeight.Bold,
                        color = accent,
                        maxLines = 1,
                    )
                }

                // Driver Name + Platform Pill
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(if (isCompact) 6.dp else 8.dp),
                ) {
                    Text(
                        text = friendlyName,
                        fontSize = if (isCompact) 19.sp else 27.sp,
                        fontWeight = FontWeight.Bold,
                        color = MaterialTheme.colorScheme.onSurface,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        textAlign = TextAlign.Center,
                    )
                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = Color.White.copy(alpha = 0.04f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
                    ) {
                        Text(
                            text = platformBadge,
                            fontSize = if (isCompact) 11.sp else 12.sp,
                            fontWeight = FontWeight.Medium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            modifier =
                                Modifier.padding(
                                    horizontal = if (isCompact) 10.dp else 14.dp,
                                    vertical = if (isCompact) 4.dp else 5.dp,
                                ),
                        )
                    }
                }

                // Primary Tactile CTA Pill
                val ctaLabel =
                    when {
                        isConnecting -> "Connecting…"
                        isActive || isPrimaryVisual -> "Launch"
                        else -> "Switch"
                    }

                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(if (isCompact) 44.dp else 54.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .then(
                                if (isPrimaryVisual) {
                                    Modifier.background(
                                        Brush.horizontalGradient(
                                            colors = listOf(LaunchGradientStart, LaunchGradientEnd),
                                        ),
                                    )
                                } else {
                                    Modifier
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                        .border(
                                            width = 1.dp,
                                            color = MaterialTheme.colorScheme.outlineVariant,
                                            shape = RoundedCornerShape(999.dp),
                                        )
                                },
                            ),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(if (isCompact) 6.dp else 8.dp),
                    ) {
                        if (isConnecting) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(if (isCompact) 15.dp else 18.dp),
                                strokeWidth = 2.dp,
                                color = if (isPrimaryVisual) OnAccentInk else accent,
                            )
                        }
                        Text(
                            text = ctaLabel,
                            fontSize = if (isCompact) 14.sp else 17.sp,
                            fontWeight = FontWeight.Bold,
                            color = if (isPrimaryVisual) OnAccentInk else MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ActiveProjectionHub(
    snapshot: SessionSnapshot,
    orderedDevices: List<CarlinkManager.DeviceInfo>,
    relayPrefs: RelayPreferences,
    isCompact: Boolean,
    onReturnToProjection: () -> Unit,
    onSwitchDriver: (String) -> Unit,
    onDisconnect: () -> Unit,
) {
    val activeMac = snapshot.activeWirelessMac ?: snapshot.connectedBtMac
    val activeDevice = orderedDevices.find { it.btMac == activeMac }
    val activeName =
        activeDevice?.let { relayPrefs.getDriverDisplayName(it.btMac, it.name) }
            ?: "Connected Phone"
    val platformTitle =
        when (snapshot.phoneType) {
            PhoneType.ANDROID_AUTO -> "Android Auto"
            PhoneType.CARPLAY -> "CarPlay"
            else -> "Projection"
        }
    val nextDriver = orderedDevices.firstOrNull { it.btMac != activeMac }

    Column(
        modifier = Modifier.widthIn(max = 520.dp).fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (isCompact) 14.dp else 18.dp),
    ) {
        Surface(
            onClick = onReturnToProjection,
            modifier = Modifier.fillMaxWidth(),
            shape = RoundedCornerShape(if (isCompact) 22.dp else 26.dp),
            color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.94f),
            border = BorderStroke(1.75.dp, CyanAccent.copy(alpha = 0.85f)),
        ) {
            Column(
                modifier =
                    Modifier
                        .fillMaxWidth()
                        .padding(
                            horizontal = if (isCompact) 20.dp else 28.dp,
                            vertical = if (isCompact) 24.dp else 32.dp,
                        ),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(if (isCompact) 12.dp else 16.dp),
            ) {
                Text(
                    text = "ACTIVE SESSION",
                    style = MaterialTheme.typography.labelMedium,
                    color = CyanAccent,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 1.2.sp,
                )
                Text(
                    text = activeName,
                    fontSize = if (isCompact) 24.sp else 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Box(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .height(if (isCompact) 50.dp else 58.dp)
                            .clip(RoundedCornerShape(999.dp))
                            .background(Brush.horizontalGradient(listOf(LaunchGradientStart, LaunchGradientEnd))),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(RelayIcons.Cast, contentDescription = null, tint = OnAccentInk, modifier = Modifier.size(20.dp))
                        Text(
                            text = "Return to $platformTitle",
                            fontSize = if (isCompact) 16.sp else 18.sp,
                            fontWeight = FontWeight.Bold,
                            color = OnAccentInk,
                        )
                    }
                }
                TextButton(onClick = onDisconnect) {
                    Icon(
                        imageVector = RelayIcons.LinkOff,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(Modifier.width(6.dp))
                    Text(
                        text = "Disconnect",
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }

        if (nextDriver != null) {
            val otherName = relayPrefs.getDriverDisplayName(nextDriver.btMac, nextDriver.name)
            val otherAccent = relayPrefs.getDriverAccentColor(nextDriver.btMac)
            Surface(
                onClick = { onSwitchDriver(nextDriver.btMac) },
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(22.dp),
                color = MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.92f),
                border = BorderStroke(1.dp, otherAccent.copy(alpha = 0.55f)),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 22.dp, vertical = 18.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(16.dp),
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(48.dp)
                                .clip(CircleShape)
                                .background(otherAccent.copy(alpha = 0.16f))
                                .border(2.dp, otherAccent, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(RelayIcons.SwapHoriz, contentDescription = null, tint = otherAccent, modifier = Modifier.size(24.dp))
                    }
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Switch to $otherName",
                            style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.Bold,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "1-tap handoff",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun computeDriverInitials(name: String): String {
    val clean = name.trim()
    if (clean.isEmpty()) return "D"
    val parts = clean.split(Regex("\\s+")).filter { it.isNotEmpty() }
    return when {
        parts.size >= 2 -> {
            val second = parts[1]
            if (second.first().isDigit()) {
                "${parts[0].first().uppercaseChar()}${second.first()}"
            } else {
                parts[0].first().uppercaseChar().toString()
            }
        }
        else -> clean.first().uppercaseChar().toString()
    }
}

// =================================================================================================
// 2. ERGONOMIC TWO-PANE STYLE 3B SETTINGS (Left Rail + Centered Control Cards, Clear Right Edge)
// =================================================================================================

@Suppress("LongMethod", "LongParameterList", "CyclomaticComplexMethod")
@Composable
private fun RelaySplitSettingsView(
    carlinkManager: CarlinkManager,
    relayPrefs: RelayPreferences,
    relaySettings: RelaySettings,
    adapterPrefs: AdapterConfigPreference,
    displayModePrefs: DisplayModePreference,
    nightModeMonitor: NightModeMonitor,
    onBack: () -> Unit,
    onOpenLogs: () -> Unit,
    onOpenRenameAdapter: () -> Unit,
    onRequestCloseApp: () -> Unit,
    onReinitForDisplayMode: (DisplayMode) -> Unit,
    onApplyRestartNeeded: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val scope = rememberCoroutineScope()
    val nightState by nightModeMonitor.signalState.collectAsState()
    val headlightScanState by nightModeMonitor.headlightScanState.collectAsState()
    val sessionSnapshot by rememberSessionSnapshot(carlinkManager)

    var selectedCategory by remember { mutableStateOf(SettingsCategory.DISPLAY) }
    var userConfig by remember { mutableStateOf(adapterPrefs.getUserConfigSync()) }
    var displayMode by remember { mutableStateOf(displayModePrefs.getDisplayModeSync()) }
    var customDpiSlider by remember { mutableFloatStateOf(userConfig.customDpi.toFloat()) }
    var dimSlider by remember { mutableFloatStateOf(relaySettings.brightnessDimThreshold.toFloat()) }
    var needsSessionReinit by remember { mutableStateOf(false) }

    var showAdvancedVideo by remember { mutableStateOf(false) }
    var showAdvancedAudio by remember { mutableStateOf(false) }
    var showFallbackAssistantPicker by remember { mutableStateOf(false) }

    var checkingUpdates by remember { mutableStateOf(false) }
    val cachedUpdateResult by UpdateChecker.lastResult.collectAsState()
    var updateResult by remember(cachedUpdateResult) { mutableStateOf(cachedUpdateResult) }

    fun reloadAdapterConfig() {
        userConfig = adapterPrefs.getUserConfigSync()
    }

    BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
        val isCompact = maxWidth < 600.dp
        val railWidth = if (maxWidth >= 700.dp) 200.dp else 176.dp
        val rightEdgeSafePad = if (maxWidth >= 700.dp) 76.dp else 40.dp
        val paneListState = rememberLazyListState()
        LaunchedEffect(selectedCategory) { paneListState.scrollToItem(0) }

        val settingsCategoryItems: LazyListScope.() -> Unit = {
            when (selectedCategory) {
                SettingsCategory.STARTUP -> {
                    item(key = "startup_mode") {
                        CenteredChoiceCard(
                            caption = "STARTUP MODE",
                            options = ConnectionMode.entries.map { it to it.label },
                            selected = relaySettings.connectionMode,
                            onSelect = {
                                relayPrefs.setConnectionMode(it)
                                needsSessionReinit = true
                            },
                        )
                    }
                    item(key = "launch_on_ignition") {
                        CenteredToggleTile(
                            title = "Launch on Ignition",
                            subtitle = "Opens Relay automatically when car starts",
                            checked = relaySettings.startOnBoot,
                            onToggle = { relayPrefs.setStartOnBoot(it) },
                        )
                    }
                    if (relaySettings.startOnBoot) {
                        item(key = "boot_delay") {
                            CenteredChoiceCard(
                                caption = "BOOT USB DELAY",
                                options = listOf(0 to "Instant", 1 to "1s", 3 to "3s", 5 to "5s", 8 to "8s"),
                                selected = relaySettings.bootDelaySeconds,
                                onSelect = { relayPrefs.setBootDelaySeconds(it) },
                            )
                        }
                    }
                    item(key = "auto_connect") {
                        CenteredToggleTile(
                            title = "Auto-Connect Phone",
                            subtitle = "Allow automatic wireless handshake",
                            checked = userConfig.autoConnect,
                            onToggle = { enabled ->
                                scope.launch {
                                    adapterPrefs.setAutoConnect(enabled)
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }
                    item(key = "auto_play") {
                        CenteredToggleTile(
                            title = "Auto-Play Music",
                            subtitle = "Start playback automatically on connect",
                            checked = userConfig.autoPlay,
                            onToggle = { enabled ->
                                scope.launch {
                                    adapterPrefs.setAutoPlay(enabled)
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }
                    item(key = "driver_seat_side") {
                        CenteredChoiceCard(
                            caption = "DRIVER SEAT SIDE",
                            options = listOf(HandDriveConfig.LEFT to "Left-Hand", HandDriveConfig.RIGHT to "Right-Hand"),
                            selected = userConfig.handDrive,
                            onSelect = { hd ->
                                scope.launch {
                                    adapterPrefs.setHandDrive(hd)
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }
                }

                SettingsCategory.DISPLAY -> {
                    item(key = "night_mode_source") {
                        CenteredChoiceCard(
                            caption = "NIGHT MODE",
                            options = NightModeSource.entries.map { it to it.label },
                            selected = relaySettings.nightModeSource,
                            onSelect = {
                                nightModeMonitor.clearLiveTestOverride()
                                relayPrefs.setNightModeSource(it)
                                nightModeMonitor.refreshNow()
                            },
                        )
                    }

                    if (relaySettings.nightModeSource == NightModeSource.SCHEDULE) {
                        item(key = "night_schedule_times") {
                            CenteredCardContainer {
                                Text(
                                    text = "DAILY SCHEDULE",
                                    style = MaterialTheme.typography.labelSmall,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    letterSpacing = 1.sp,
                                )
                                ScheduleTimeAdjustRow(
                                    label = "Night starts",
                                    minutes = relaySettings.scheduleNightStartMinutes,
                                    onAdjust = { delta ->
                                        relayPrefs.setScheduleNightStartMinutes(
                                            relaySettings.scheduleNightStartMinutes + delta,
                                        )
                                        nightModeMonitor.refreshNow()
                                    },
                                )
                                ScheduleTimeAdjustRow(
                                    label = "Day starts",
                                    minutes = relaySettings.scheduleDayStartMinutes,
                                    onAdjust = { delta ->
                                        relayPrefs.setScheduleDayStartMinutes(
                                            relaySettings.scheduleDayStartMinutes + delta,
                                        )
                                        nightModeMonitor.refreshNow()
                                    },
                                )
                            }
                        }
                    }

                    item(key = "theme_preview") {
                        CenteredCardContainer {
                            Text(
                                text = "THEME PREVIEW",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                letterSpacing = 1.sp,
                            )
                            Text(
                                text = "${if (nightState.isNight) "Night" else "Day"}  •  ${nightState.sourceLabel}",
                                style = MaterialTheme.typography.titleSmall,
                                color = CyanAccent,
                                textAlign = TextAlign.Center,
                            )
                            if (nightState.detail.isNotBlank()) {
                                Text(
                                    text = nightState.detail,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                            }
                            CenteredPillRow(
                                options =
                                    buildList {
                                        add("day" to "Test Day")
                                        add("night" to "Test Night")
                                        if (nightState.isManualTestOverride) {
                                            add("auto" to "Auto")
                                        }
                                    },
                                selected =
                                    if (!nightState.isManualTestOverride) {
                                        null
                                    } else if (nightState.isNight) {
                                        "night"
                                    } else {
                                        "day"
                                    },
                                onSelect = { choice ->
                                    when (choice) {
                                        "day" -> nightModeMonitor.triggerLiveTest(false)
                                        "night" -> nightModeMonitor.triggerLiveTest(true)
                                        else -> nightModeMonitor.clearLiveTestOverride()
                                    }
                                },
                            )

                            if (relaySettings.nightModeSource == NightModeSource.HEADLIGHTS_ILL) {
                                if (nightState.diagnosticSummary.isNotBlank()) {
                                    Text(
                                        text = nightState.diagnosticSummary,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.85f),
                                        textAlign = TextAlign.Center,
                                    )
                                }
                                if (relaySettings.hasLearnedHeadlightSignal) {
                                    Text(
                                        text = "Locked signal: ${relaySettings.learnedHeadlightLabel}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = EmeraldAccent,
                                        textAlign = TextAlign.Center,
                                    )
                                }

                                Spacer(Modifier.height(4.dp))
                                when (val scan = headlightScanState) {
                                    is HeadlightScanUiState.Scanning -> {
                                        val seenSuffix =
                                            if (scan.candidatesSeen > 0) {
                                                " • ${scan.candidatesSeen} change${if (scan.candidatesSeen == 1) "" else "s"} seen"
                                            } else {
                                                ""
                                            }
                                        Text(
                                            text = "Scanning (${scan.remainingSeconds}s)$seenSuffix — Start OFF, turn headlights ON for 2s, then OFF",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = CyanAccent,
                                            textAlign = TextAlign.Center,
                                        )
                                        CenteredPillRow<String>(
                                            options = listOf("cancel" to "Cancel Scan"),
                                            selected = null,
                                            onSelect = { nightModeMonitor.cancelHeadlightScan() },
                                        )
                                    }

                                    is HeadlightScanUiState.Detected -> {
                                        Text(
                                            text = "Detected: ${scan.label}",
                                            style = MaterialTheme.typography.bodySmall,
                                            color = EmeraldAccent,
                                            textAlign = TextAlign.Center,
                                        )
                                        CenteredPillRow<String>(
                                            options =
                                                buildList {
                                                    add("scan" to "Re-Detect")
                                                    if (relaySettings.hasLearnedHeadlightSignal) {
                                                        add("reset" to "Reset")
                                                    }
                                                },
                                            selected = null,
                                            onSelect = { action ->
                                                if (action == "scan") {
                                                    nightModeMonitor.clearLiveTestOverride()
                                                    nightModeMonitor.startHeadlightScan()
                                                } else {
                                                    nightModeMonitor.clearLearnedHeadlightSignal()
                                                }
                                            },
                                        )
                                    }

                                    is HeadlightScanUiState.NotFound -> {
                                        Text(
                                            text = scan.reason,
                                            style = MaterialTheme.typography.bodySmall,
                                            color = AmberAccent,
                                            textAlign = TextAlign.Center,
                                        )
                                        CenteredPillRow<String>(
                                            options =
                                                buildList {
                                                    add("scan" to "Retry Detect")
                                                    if (relaySettings.hasLearnedHeadlightSignal) {
                                                        add("reset" to "Reset")
                                                    }
                                                },
                                            selected = null,
                                            onSelect = { action ->
                                                if (action == "scan") {
                                                    nightModeMonitor.clearLiveTestOverride()
                                                    nightModeMonitor.startHeadlightScan()
                                                } else {
                                                    nightModeMonitor.clearLearnedHeadlightSignal()
                                                }
                                            },
                                        )
                                    }

                                    HeadlightScanUiState.Idle -> {
                                        CenteredPillRow<String>(
                                            options =
                                                buildList {
                                                    add("scan" to "Detect Headlights")
                                                    if (relaySettings.hasLearnedHeadlightSignal) {
                                                        add("reset" to "Reset")
                                                    }
                                                },
                                            selected = null,
                                            onSelect = { action ->
                                                if (action == "scan") {
                                                    nightModeMonitor.clearLiveTestOverride()
                                                    nightModeMonitor.startHeadlightScan()
                                                } else {
                                                    nightModeMonitor.clearLearnedHeadlightSignal()
                                                }
                                            },
                                        )
                                    }
                                }

                                if (nightState.sourceLabel.contains("Dimmer")) {
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = "Dimmer Threshold: ${dimSlider.toInt()} / 255",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    )
                                    Slider(
                                        value = dimSlider,
                                        onValueChange = { dimSlider = it },
                                        onValueChangeFinished = {
                                            relayPrefs.setBrightnessDimThreshold(dimSlider.toInt())
                                            nightModeMonitor.refreshNow()
                                        },
                                        valueRange = 15f..160f,
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                }
                            }
                        }
                    }

                    item(key = "screen_bars") {
                        CenteredChoiceCard(
                            caption = "SCREEN BARS",
                            options =
                                listOf(
                                    DisplayMode.STATUS_BAR_HIDDEN to "Hide Top",
                                    DisplayMode.FULLSCREEN_IMMERSIVE to "Fullscreen",
                                    DisplayMode.SYSTEM_UI_VISIBLE to "Show Both",
                                ),
                            selected = displayMode,
                            onSelect = { mode ->
                                displayMode = mode
                                scope.launch {
                                    displayModePrefs.setDisplayMode(mode)
                                    onReinitForDisplayMode(mode)
                                }
                            },
                        )
                    }

                    item(key = "portrait_fit") {
                        CenteredChoiceCard(
                            caption = "PORTRAIT FIT",
                            options = ImageScaleMode.entries.map { it to it.label },
                            selected = relaySettings.imageScaleMode,
                            onSelect = { relayPrefs.setImageScaleMode(it) },
                        )
                    }

                    item(key = "advanced_video") {
                        val dpiSummary =
                            if (userConfig.displaySize == DisplaySizeConfig.CUSTOM) {
                                "${userConfig.customDpi} DPI"
                            } else {
                                "${userConfig.displaySize.name} DPI"
                            }
                        CenteredAccordionCard(
                            title = "Advanced Video & DPI",
                            summary = "${userConfig.aaResolutionTier.label} • ${userConfig.fps.fps} FPS • $dpiSummary",
                            expanded = showAdvancedVideo,
                            onToggle = { showAdvancedVideo = !showAdvancedVideo },
                        ) {
                            CenteredChoiceCard(
                                caption = "DISPLAY SIZE (DPI)",
                                options =
                                    listOf(
                                        DisplaySizeConfig.XS to "XS (140)",
                                        DisplaySizeConfig.S to "S (160)",
                                        DisplaySizeConfig.DEFAULT to "Std (180)",
                                        DisplaySizeConfig.L to "L (210)",
                                        DisplaySizeConfig.CUSTOM to "Custom",
                                    ),
                                selected = userConfig.displaySize,
                                onSelect = { preset ->
                                    scope.launch {
                                        adapterPrefs.setDisplaySize(preset, customDpiSlider.toInt())
                                        reloadAdapterConfig()
                                        needsSessionReinit = true
                                    }
                                },
                            )

                            if (userConfig.displaySize == DisplaySizeConfig.CUSTOM) {
                                CenteredCardContainer {
                                    Text(
                                        text = "Custom DPI: ${customDpiSlider.toInt()}",
                                        style = MaterialTheme.typography.labelLarge,
                                        color = CyanAccent,
                                    )
                                    Slider(
                                        value = customDpiSlider,
                                        onValueChange = { customDpiSlider = it },
                                        onValueChangeFinished = {
                                            scope.launch {
                                                adapterPrefs.setDisplaySize(
                                                    DisplaySizeConfig.CUSTOM,
                                                    customDpiSlider.toInt(),
                                                )
                                                reloadAdapterConfig()
                                                needsSessionReinit = true
                                            }
                                        },
                                        valueRange = 100f..320f,
                                        steps = 21,
                                    )
                                }
                            }

                            CenteredChoiceCard(
                                caption = "MAX RESOLUTION",
                                options = AaResolutionTier.entries.map { it to it.label },
                                selected = userConfig.aaResolutionTier,
                                onSelect = { tier ->
                                    scope.launch {
                                        adapterPrefs.setAaResolutionTier(tier)
                                        reloadAdapterConfig()
                                        needsSessionReinit = true
                                    }
                                },
                            )

                            CenteredChoiceCard(
                                caption = "FRAME RATE",
                                options = listOf(FpsConfig.FPS_30 to "30 FPS", FpsConfig.FPS_60 to "60 FPS"),
                                selected = userConfig.fps,
                                onSelect = { fps ->
                                    scope.launch {
                                        adapterPrefs.setFps(fps)
                                        reloadAdapterConfig()
                                        needsSessionReinit = true
                                    }
                                },
                            )
                        }
                    }
                }

                SettingsCategory.AUDIO -> {
                    item(key = "steering_wheel_voice_key") {
                        CenteredChoiceCard(
                            caption = "STEERING-WHEEL VOICE KEY",
                            options = SteeringWheelVoiceKey.entries.map { it to it.label },
                            selected = relaySettings.steeringWheelVoiceKey,
                            onSelect = { relayPrefs.setSteeringWheelVoiceKey(it) },
                        )
                    }

                    item(key = "background_voice_assistant") {
                        CenteredCardContainer {
                            Text(
                                text = "WHEN RELAY IS IN BACKGROUND",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                letterSpacing = 1.sp,
                                textAlign = TextAlign.Center,
                            )
                            CenteredPillRow(
                                options = BackgroundVoiceMode.entries.map { it to it.label },
                                selected = relaySettings.backgroundVoiceMode,
                                onSelect = { mode ->
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    relayPrefs.setBackgroundVoiceMode(mode)
                                    if (mode == BackgroundVoiceMode.ASSISTANT_APP &&
                                        relaySettings.fallbackAssistantPackage.isBlank()
                                    ) {
                                        showFallbackAssistantPicker = true
                                    }
                                },
                            )
                            val modeDescription =
                                when (relaySettings.backgroundVoiceMode) {
                                    BackgroundVoiceMode.ASSISTANT_APP -> {
                                        val chosen = relaySettings.fallbackAssistantLabel
                                        if (chosen.isNotBlank()) {
                                            "Fallback assistant: $chosen"
                                        } else {
                                            "Choose which assistant opens when Relay isn't on screen"
                                        }
                                    }

                                    BackgroundVoiceMode.OPEN_RELAY ->
                                        "Brings Relay to the front when voice is pressed in background"

                                    BackgroundVoiceMode.NONE ->
                                        "Ignores voice button while Relay is in the background"
                                }
                            Text(
                                text = modeDescription,
                                style = MaterialTheme.typography.bodySmall,
                                color =
                                    if (relaySettings.backgroundVoiceMode == BackgroundVoiceMode.ASSISTANT_APP &&
                                        relaySettings.fallbackAssistantPackage.isNotBlank()
                                    ) {
                                        CyanAccent
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    },
                                textAlign = TextAlign.Center,
                            )
                            if (relaySettings.backgroundVoiceMode == BackgroundVoiceMode.ASSISTANT_APP) {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    FilledTonalButton(
                                        onClick = {
                                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                            showFallbackAssistantPicker = true
                                        },
                                        shape = RoundedCornerShape(999.dp),
                                        contentPadding = PaddingValues(horizontal = 18.dp, vertical = 8.dp),
                                    ) {
                                        Text(
                                            text =
                                                if (relaySettings.fallbackAssistantPackage.isNotBlank()) {
                                                    "Change Assistant"
                                                } else {
                                                    "Choose Assistant"
                                                },
                                            fontWeight = FontWeight.SemiBold,
                                        )
                                    }
                                    if (relaySettings.fallbackAssistantPackage.isNotBlank()) {
                                        OutlinedButton(
                                            onClick = {
                                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                                val ok =
                                                    FallbackAssistantResolver.launchAssistant(
                                                        context,
                                                        relaySettings.fallbackAssistantPackage,
                                                    )
                                                if (!ok) {
                                                    Toast
                                                        .makeText(
                                                            context,
                                                            "Could not launch ${relaySettings.fallbackAssistantLabel.ifBlank { "assistant" }}",
                                                            Toast.LENGTH_SHORT,
                                                        ).show()
                                                }
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                            contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                                        ) {
                                            Text("Test", fontWeight = FontWeight.SemiBold)
                                        }
                                    }
                                }
                            }
                        }
                    }

                    item(key = "voice_key_tester") {
                        val lastKey by RelayAutomation.lastHardwareKeyFlow.collectAsState()
                        CenteredCardContainer {
                            Text(
                                text = "DEFAULT ASSISTANT & WHEEL TEST",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                letterSpacing = 1.sp,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text =
                                    if (lastKey != null) {
                                        "Last button detected: $lastKey"
                                    } else {
                                        "Press your steering-wheel button here to verify its key code"
                                    },
                                style = MaterialTheme.typography.bodySmall,
                                color = if (lastKey != null) CyanAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = "Set Relay as Default Digital Assistant to use your voice button everywhere",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                                textAlign = TextAlign.Center,
                            )
                            FilledTonalButton(
                                onClick = {
                                    val intents =
                                        listOf(
                                            Intent(Settings.ACTION_VOICE_INPUT_SETTINGS),
                                            Intent(Settings.ACTION_MANAGE_DEFAULT_APPS_SETTINGS),
                                            Intent(Settings.ACTION_SETTINGS),
                                        )
                                    for (candidate in intents) {
                                        try {
                                            candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                            context.startActivity(candidate)
                                            break
                                        } catch (_: Exception) {
                                        }
                                    }
                                },
                                shape = RoundedCornerShape(999.dp),
                                contentPadding = PaddingValues(horizontal = 20.dp, vertical = 8.dp),
                            ) {
                                Text("Open Assist Settings", fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    item(key = "post_call_recovery") {
                        CenteredToggleTile(
                            title = "Post-Call Audio Recovery",
                            subtitle = "Unmutes media if audio sticks after calls",
                            checked = relaySettings.postCallAudioRecovery,
                            onToggle = { relayPrefs.setPostCallAudioRecovery(it) },
                        )
                    }

                    item(key = "audio_output") {
                        CenteredChoiceCard(
                            caption = "AUDIO OUTPUT",
                            options = listOf(AudioSourceConfig.ADAPTER to "USB Box", AudioSourceConfig.BLUETOOTH to "Car BT"),
                            selected = userConfig.audioSource,
                            onSelect = { src ->
                                scope.launch {
                                    adapterPrefs.setAudioSource(src)
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }

                    item(key = "microphone") {
                        CenteredChoiceCard(
                            caption = "MICROPHONE",
                            options = listOf(MicSourceConfig.APP to "Car Mic", MicSourceConfig.PHONE to "Phone"),
                            selected = userConfig.micSource,
                            onSelect = { mic ->
                                scope.launch {
                                    adapterPrefs.setMicSource(mic)
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }

                    item(key = "vol_keys_track") {
                        CenteredToggleTile(
                            title = "Volume Keys Switch Track",
                            subtitle = "Remap volume up/down to next/previous track",
                            checked = relaySettings.volumeKeysSwitchTrack,
                            onToggle = { relayPrefs.setVolumeKeysSwitchTrack(it) },
                        )
                    }

                    item(key = "advanced_audio") {
                        CenteredAccordionCard(
                            title = "Advanced Audio & Touch",
                            summary = "${userConfig.mediaDelay.delayMs}ms • ${userConfig.callQuality.name} Calls",
                            expanded = showAdvancedAudio,
                            onToggle = { showAdvancedAudio = !showAdvancedAudio },
                        ) {
                            CenteredChoiceCard(
                                caption = "MEDIA SYNC BUFFER",
                                options =
                                    listOf(
                                        MediaDelayConfig.LOW to "300ms",
                                        MediaDelayConfig.MEDIUM to "500ms",
                                        MediaDelayConfig.STANDARD to "1000ms",
                                        MediaDelayConfig.HIGH to "2000ms",
                                    ),
                                selected = userConfig.mediaDelay,
                                onSelect = { md ->
                                    scope.launch {
                                        adapterPrefs.setMediaDelay(md)
                                        reloadAdapterConfig()
                                        needsSessionReinit = true
                                    }
                                },
                            )

                            CenteredChoiceCard(
                                caption = "CALL AUDIO QUALITY",
                                options =
                                    listOf(
                                        CallQualityConfig.NORMAL to "Normal",
                                        CallQualityConfig.CLEAR to "Clear",
                                        CallQualityConfig.HD to "HD",
                                    ),
                                selected = userConfig.callQuality,
                                onSelect = { cq ->
                                    scope.launch {
                                        adapterPrefs.setCallQuality(cq)
                                        reloadAdapterConfig()
                                        needsSessionReinit = true
                                    }
                                },
                            )

                            CenteredToggleTile(
                                title = "Pinch-Zoom Multitouch",
                                subtitle = "Experimental multi-finger touch for maps",
                                checked = relaySettings.experimentalAaMultitouch,
                                onToggle = { relayPrefs.setExperimentalAaMultitouch(it) },
                            )
                        }
                    }
                }

                SettingsCategory.ADAPTER -> {
                    item(key = "wifi_band") {
                        CenteredChoiceCard(
                            caption = "WIRELESS BAND",
                            options = listOf(WiFiBandConfig.BAND_5GHZ to "5 GHz", WiFiBandConfig.BAND_24GHZ to "2.4 GHz"),
                            selected = userConfig.wifiBand,
                            onSelect = { band ->
                                scope.launch {
                                    adapterPrefs.setWifiBand(band)
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }

                    item(key = "wifi_channel") {
                        val rawChannels =
                            sessionSnapshot.reportedChannelList.ifBlank { relaySettings.lastKnownChannelList }
                        val channelOptions =
                            WiFiChannelConfig.optionsForBand(
                                band = userConfig.wifiBand,
                                reportedChannels = WiFiChannelConfig.parseChannelList(rawChannels),
                            )
                        val selectedChannel =
                            if (userConfig.wifiChannel in channelOptions) {
                                userConfig.wifiChannel
                            } else {
                                WiFiChannelConfig.DEFAULT_CHANNEL
                            }
                        val liveChannel =
                            if (sessionSnapshot.reportedWifiChannel > 0) {
                                sessionSnapshot.reportedWifiChannel
                            } else {
                                relaySettings.lastKnownWifiChannel
                            }
                        val channelSub =
                            when {
                                liveChannel > 0 && selectedChannel == WiFiChannelConfig.DEFAULT_CHANNEL ->
                                    "Active on box: Ch $liveChannel  •  Default keeps box setting"

                                liveChannel > 0 && selectedChannel == liveChannel ->
                                    "Active on box: Ch $liveChannel"

                                liveChannel > 0 ->
                                    "Active on box: Ch $liveChannel  •  Reconnect to apply Ch $selectedChannel"

                                userConfig.wifiBand == WiFiBandConfig.BAND_5GHZ ->
                                    "Default keeps box setting  •  149–161 recommended"

                                else ->
                                    "Default keeps box setting  •  1 or 6 recommended"
                            }
                        CenteredCardContainer {
                            Text(
                                text = "WI-FI CHANNEL",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = FontWeight.Bold,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                letterSpacing = 1.sp,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = channelSub,
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                            CenteredPillRow(
                                options = channelOptions.map { ch -> ch to WiFiChannelConfig.labelFor(ch) },
                                selected = selectedChannel,
                                onSelect = { ch ->
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    scope.launch {
                                        adapterPrefs.setWifiChannel(ch)
                                        reloadAdapterConfig()
                                        needsSessionReinit = true
                                    }
                                },
                            )
                        }
                    }

                    item(key = "adapter_name") {
                        val liveBtDisplay =
                            carlinkManager.reportedBtName
                                .ifBlank { relaySettings.lastKnownAdapterBtName }
                                .ifBlank { "Standby" }
                        val renameSub =
                            if (userConfig.adapterNameMode == AdapterNameMode.CUSTOM && userConfig.customBtName.isNotBlank()) {
                                "Active: $liveBtDisplay  •  Custom: ${userConfig.customBtName}"
                            } else {
                                "Current name: $liveBtDisplay"
                            }
                        CenteredActionCard(
                            caption = "ADAPTER NAME",
                            subtitle = renameSub,
                            actionLabel = "Rename Adapter",
                            onClick = onOpenRenameAdapter,
                        )
                    }

                    item(key = "video_decoder") {
                        CenteredChoiceCard(
                            caption = "VIDEO DECODER",
                            options = DecodingMethod.entries.map { it to it.label.substringBefore(" ") },
                            selected = relaySettings.decodingMethod,
                            onSelect = {
                                relayPrefs.setDecodingMethod(it)
                                needsSessionReinit = true
                            },
                        )
                    }

                    item(key = "usb_charging") {
                        CenteredChoiceCard(
                            caption = "USB CHARGING",
                            options = listOf(ChargeModeConfig.STRONG to "Strong", ChargeModeConfig.WEAK to "Weak"),
                            selected = userConfig.chargeMode,
                            onSelect = { cm ->
                                scope.launch {
                                    adapterPrefs.setChargeMode(cm)
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }

                    item(key = "gps_forwarding") {
                        CenteredToggleTile(
                            title = "Forward Head-Unit GPS",
                            subtitle = "Off lets your phone use its own GPS",
                            checked = userConfig.gpsForwarding,
                            onToggle = { enabled ->
                                scope.launch {
                                    adapterPrefs.setGpsForwarding(enabled)
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }
                }

                SettingsCategory.TOOLS -> {
                    item(key = "pairing_ota") {
                        CenteredActionCard(
                            caption = "PAIRING & BOX OTA",
                            subtitle = "Official AutoKit (${UpdateChecker.getInstalledAutoKitVersion(context)})",
                            actionLabel = "Open AutoKit",
                            isAccent = true,
                            onClick = { UpdateChecker.openAutoKit(context) },
                        )
                    }

                    item(key = "reconnect_session") {
                        CenteredActionCard(
                            caption = "SESSION CONNECTION",
                            subtitle = "Restart the wireless projection session",
                            actionLabel = "Reconnect Session",
                            onClick = onApplyRestartNeeded,
                        )
                    }

                    item(key = "diagnostics_logs") {
                        CenteredActionCard(
                            caption = "DIAGNOSTICS",
                            subtitle = "Inspect or export capture logs",
                            actionLabel = "Open Logs",
                            onClick = onOpenLogs,
                        )
                    }

                    item(key = "update_checker_toggle") {
                        CenteredToggleTile(
                            title = "Manual Update Checker",
                            subtitle = "Zero background internet use",
                            checked = relaySettings.updateCheckerEnabled,
                            onToggle = { relayPrefs.setUpdateCheckerEnabled(it) },
                        )
                    }

                    if (relaySettings.updateCheckerEnabled) {
                        item(key = "update_checker_card") {
                            CenteredCardContainer {
                                Row(
                                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Button(
                                        onClick = {
                                            checkingUpdates = true
                                            scope.launch {
                                                updateResult =
                                                    UpdateChecker.checkNow(
                                                        context = context,
                                                        liveAdapterFirmware = carlinkManager.adapterFirmwareVersion,
                                                    )
                                                checkingUpdates = false
                                            }
                                        },
                                        enabled = !checkingUpdates,
                                        shape = RoundedCornerShape(999.dp),
                                    ) {
                                        if (checkingUpdates) {
                                            CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                        } else {
                                            Icon(RelayIcons.SystemUpdate, contentDescription = null, modifier = Modifier.size(16.dp))
                                            Spacer(Modifier.width(6.dp))
                                            Text("Check Now")
                                        }
                                    }
                                    if (updateResult?.upstreamReleaseUrl != null) {
                                        OutlinedButton(
                                            onClick = {
                                                UpdateChecker.openReleasesPage(context, updateResult!!.upstreamReleaseUrl!!)
                                            },
                                            shape = RoundedCornerShape(999.dp),
                                        ) {
                                            Text("GitHub")
                                        }
                                    }
                                }

                                updateResult?.let { res ->
                                    Spacer(Modifier.height(6.dp))
                                    Text(
                                        text = "Relay v${BuildConfig.VERSION_NAME}  •  Box ${res.adapterFirmwareVersion}",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurface,
                                        textAlign = TextAlign.Center,
                                    )
                                    Text(
                                        text = res.statusNote,
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        }
                    }

                    item(key = "reset_defaults") {
                        CenteredActionCard(
                            caption = "DEFAULTS",
                            subtitle = "Restores defaults without deleting pairings",
                            actionLabel = "Reset Preferences",
                            onClick = {
                                scope.launch {
                                    relayPrefs.resetAllToDefaults()
                                    adapterPrefs.resetToDefaults()
                                    displayModePrefs.setDisplayMode(DisplayMode.STATUS_BAR_HIDDEN)
                                    displayMode = DisplayMode.STATUS_BAR_HIDDEN
                                    reloadAdapterConfig()
                                    needsSessionReinit = true
                                }
                            },
                        )
                    }

                    item(key = "close_relay") {
                        val fw = carlinkManager.adapterFirmwareVersion.ifBlank { relaySettings.lastKnownAdapterFirmware }
                        CenteredActionCard(
                            caption = "RELAY v${BuildConfig.VERSION_NAME}",
                            subtitle = "Box ${fw.ifBlank { "Standby" }}",
                            actionLabel = "Close Relay",
                            isDanger = true,
                            onClick = onRequestCloseApp,
                        )
                    }
                }
            }
        }

        Column(modifier = Modifier.fillMaxSize()) {
            // Top Bar: Back + Settings + inline Apply pill (+ compact Reboot Box pill on < 600dp screens!)
            RelayTopSubBar(
                title = "Settings",
                onBack = onBack,
                inlineAction =
                    if (needsSessionReinit) {
                        {
                            Surface(
                                onClick = {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    needsSessionReinit = false
                                    onApplyRestartNeeded()
                                },
                                shape = RoundedCornerShape(999.dp),
                                color = CyanAccent,
                            ) {
                                Text(
                                    text = if (isCompact) "Apply" else "Apply Changes",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.Bold,
                                    color = OnAccentInk,
                                    modifier =
                                        Modifier.padding(
                                            horizontal = if (isCompact) 13.dp else 16.dp,
                                            vertical = 8.dp,
                                        ),
                                )
                            }
                        }
                    } else {
                        null
                    },
                trailingAction =
                    if (isCompact) {
                        {
                            Surface(
                                onClick = {
                                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                    carlinkManager.rebootAdapter()
                                },
                                shape = RoundedCornerShape(999.dp),
                                color = MaterialTheme.colorScheme.surfaceContainer,
                                border = BorderStroke(1.dp, AmberAccent.copy(alpha = 0.42f)),
                            ) {
                                Row(
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                                ) {
                                    Icon(
                                        imageVector = RelayIcons.RestartAlt,
                                        contentDescription = null,
                                        tint = AmberAccent,
                                        modifier = Modifier.size(16.dp),
                                    )
                                    Text(
                                        text = if (needsSessionReinit) "Reboot" else "Reboot Box",
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = FontWeight.SemiBold,
                                        color = AmberAccent,
                                        maxLines = 1,
                                    )
                                }
                            }
                        }
                    } else {
                        null
                    },
            )

            if (isCompact) {
                // Compact (< 600dp): Scrollable Top Category Strip + Full-Width Centered Style 3B Cards
                val tabScroll = rememberScrollState()
                Row(
                    modifier =
                        Modifier
                            .fillMaxWidth()
                            .background(RailSurface)
                            .horizontalScroll(tabScroll)
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SettingsCategory.entries.forEach { cat ->
                        val active = cat == selectedCategory
                        Surface(
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                selectedCategory = cat
                            },
                            shape = RoundedCornerShape(13.dp),
                            color =
                                if (active) {
                                    CyanAccent.copy(alpha = 0.14f)
                                } else {
                                    MaterialTheme.colorScheme.surfaceContainer
                                },
                            border =
                                BorderStroke(
                                    width = if (active) 1.25.dp else 1.dp,
                                    color =
                                        if (active) {
                                            CyanAccent.copy(alpha = 0.58f)
                                        } else {
                                            MaterialTheme.colorScheme.outlineVariant
                                        },
                                ),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = cat.icon,
                                    contentDescription = null,
                                    tint = if (active) CyanAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                                Text(
                                    text = cat.label,
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                    color = if (active) CyanAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
                HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))

                LazyColumn(
                    state = paneListState,
                    modifier =
                        Modifier
                            .weight(1f)
                            .fillMaxWidth(),
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                    content = settingsCategoryItems,
                )
            } else {
                // Wide (>= 600dp): Two-Pane Left Category Rail + Centered Right Pane clear of far-right edge
                Row(modifier = Modifier.weight(1f).fillMaxWidth()) {
                    Column(
                        modifier =
                            Modifier
                                .width(railWidth)
                                .fillMaxHeight()
                                .background(RailSurface)
                                .padding(horizontal = 12.dp, vertical = 16.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SettingsCategory.entries.forEach { cat ->
                                val active = cat == selectedCategory
                                Surface(
                                    onClick = {
                                        view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                        selectedCategory = cat
                                    },
                                    modifier = Modifier.fillMaxWidth().height(54.dp),
                                    shape = RoundedCornerShape(15.dp),
                                    color = if (active) CyanAccent.copy(alpha = 0.14f) else Color.Transparent,
                                    border =
                                        if (active) {
                                            BorderStroke(1.25.dp, CyanAccent.copy(alpha = 0.55f))
                                        } else {
                                            null
                                        },
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                                    ) {
                                        Icon(
                                            imageVector = cat.icon,
                                            contentDescription = null,
                                            tint = if (active) CyanAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                                            modifier = Modifier.size(20.dp),
                                        )
                                        Text(
                                            text = cat.label,
                                            style = MaterialTheme.typography.titleSmall,
                                            fontWeight = if (active) FontWeight.Bold else FontWeight.Medium,
                                            color = if (active) CyanAccent else MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                        )
                                    }
                                }
                            }
                        }

                        // Pinned quick Reboot Box button on bottom-left of rail
                        Surface(
                            onClick = {
                                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                                carlinkManager.rebootAdapter()
                            },
                            modifier = Modifier.fillMaxWidth().height(50.dp),
                            shape = RoundedCornerShape(14.dp),
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            border = BorderStroke(1.dp, AmberAccent.copy(alpha = 0.38f)),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxSize(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.Center,
                            ) {
                                Icon(
                                    imageVector = RelayIcons.RestartAlt,
                                    contentDescription = null,
                                    tint = AmberAccent,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = "Reboot Box",
                                    style = MaterialTheme.typography.labelLarge,
                                    fontWeight = FontWeight.SemiBold,
                                    color = AmberAccent,
                                )
                            }
                        }
                    }

                    VerticalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f))

                    LazyColumn(
                        state = paneListState,
                        modifier =
                            Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        contentPadding = PaddingValues(start = 24.dp, end = rightEdgeSafePad, top = 20.dp, bottom = 28.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                        content = settingsCategoryItems,
                    )
                }
            }
        }
    }

    if (showFallbackAssistantPicker) {
        FallbackAssistantPickerDialog(
            selectedPackage = relaySettings.fallbackAssistantPackage,
            onSelect = { pkg, label ->
                relayPrefs.setFallbackAssistant(pkg, label)
                showFallbackAssistantPicker = false
            },
            onDismiss = { showFallbackAssistantPicker = false },
        )
    }
}

// =================================================================================================
// 3. STYLE 3B CENTERED REUSABLE COMPONENTS & DIALOGS
// =================================================================================================

@Composable
private fun RelayTopSubBar(
    title: String,
    onBack: () -> Unit,
    inlineAction: (@Composable () -> Unit)? = null,
    trailingAction: (@Composable () -> Unit)? = null,
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        tonalElevation = 1.dp,
    ) {
        Row(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .height(66.dp)
                    .padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Surface(
                onClick = onBack,
                modifier = Modifier.size(42.dp),
                shape = RoundedCornerShape(12.dp),
                color = MaterialTheme.colorScheme.surfaceContainer,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Filled.ArrowBack,
                        contentDescription = "Back",
                        tint = MaterialTheme.colorScheme.onSurface,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
            Text(
                text = title,
                fontSize = 21.sp,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.onSurface,
            )
            if (inlineAction != null) {
                inlineAction()
            }
            if (trailingAction != null) {
                Spacer(Modifier.weight(1f))
                trailingAction()
            }
        }
    }
}

@Composable
private fun CenteredCardContainer(
    modifier: Modifier = Modifier,
    borderColor: Color = MaterialTheme.colorScheme.outlineVariant,
    containerColor: Color = MaterialTheme.colorScheme.surfaceContainer,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(
        modifier = modifier.widthIn(max = 412.dp).fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color = containerColor,
        border = BorderStroke(1.dp, borderColor),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(10.dp),
            content = content,
        )
    }
}

@Composable
private fun <T> CenteredChoiceCard(
    caption: String,
    options: List<Pair<T, String>>,
    selected: T,
    onSelect: (T) -> Unit,
) {
    val view = LocalView.current
    CenteredCardContainer {
        Text(
            text = caption,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            letterSpacing = 1.sp,
            textAlign = TextAlign.Center,
        )
        CenteredPillRow(
            options = options,
            selected = selected,
            onSelect = { value ->
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onSelect(value)
            },
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun <T> CenteredPillRow(
    options: List<Pair<T, String>>,
    selected: T?,
    onSelect: (T) -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = DeepTrackSurface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
    ) {
        FlowRow(
            modifier = Modifier.padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterHorizontally),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            options.forEach { (value, label) ->
                val isSelected = value == selected
                Surface(
                    onClick = { onSelect(value) },
                    shape = RoundedCornerShape(10.dp),
                    color = if (isSelected) CyanAccent else Color.Transparent,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                        color = if (isSelected) OnAccentInk else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(horizontal = 13.dp, vertical = 9.dp),
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun ScheduleTimeAdjustRow(
    label: String,
    minutes: Int,
    onAdjust: (Int) -> Unit,
) {
    val view = LocalView.current
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Column {
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Text(
                text = NightModeMonitor.formatMinutes12h(minutes),
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.Bold,
                color = CyanAccent,
            )
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Surface(
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onAdjust(-15)
                },
                shape = RoundedCornerShape(10.dp),
                color = DeepTrackSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Text(
                    text = "-15m",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                )
            }
            Surface(
                onClick = {
                    view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                    onAdjust(15)
                },
                shape = RoundedCornerShape(10.dp),
                color = DeepTrackSurface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            ) {
                Text(
                    text = "+15m",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                )
            }
        }
    }
}

/**
 * Style 3B Whole-Card Centered Tap Toggle Tile — tap anywhere in the center, zero tiny edge switches!
 */
@Composable
private fun CenteredToggleTile(
    title: String,
    subtitle: String,
    checked: Boolean,
    onToggle: (Boolean) -> Unit,
) {
    val view = LocalView.current
    Surface(
        onClick = {
            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
            onToggle(!checked)
        },
        modifier = Modifier.widthIn(max = 412.dp).fillMaxWidth(),
        shape = RoundedCornerShape(20.dp),
        color =
            if (checked) {
                CyanAccent.copy(alpha = 0.09f)
            } else {
                MaterialTheme.colorScheme.surfaceContainer
            },
        border =
            BorderStroke(
                width = if (checked) 1.4.dp else 1.dp,
                color = if (checked) CyanAccent.copy(alpha = 0.50f) else MaterialTheme.colorScheme.outlineVariant,
            ),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(9.dp),
            ) {
                Box(
                    modifier =
                        Modifier
                            .size(9.dp)
                            .clip(CircleShape)
                            .background(if (checked) CyanAccent else Color(0xFF475569)),
                )
                Text(
                    text = "$title  •  ${if (checked) "ON" else "OFF"}",
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.onSurface,
                    textAlign = TextAlign.Center,
                )
            }
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center,
            )
        }
    }
}

@Composable
private fun CenteredActionCard(
    caption: String,
    subtitle: String,
    actionLabel: String,
    isAccent: Boolean = false,
    isDanger: Boolean = false,
    onClick: () -> Unit,
) {
    val view = LocalView.current
    CenteredCardContainer(
        borderColor =
            if (isDanger) {
                MaterialTheme.colorScheme.error.copy(alpha = 0.4f)
            } else {
                MaterialTheme.colorScheme.outlineVariant
            },
    ) {
        Text(
            text = caption,
            style = MaterialTheme.typography.labelSmall,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            letterSpacing = 1.sp,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            textAlign = TextAlign.Center,
        )
        FilledTonalButton(
            onClick = {
                view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                onClick()
            },
            shape = RoundedCornerShape(999.dp),
            contentPadding = PaddingValues(horizontal = 24.dp, vertical = 10.dp),
            colors =
                when {
                    isDanger ->
                        ButtonDefaults.filledTonalButtonColors(
                            containerColor = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.7f),
                            contentColor = MaterialTheme.colorScheme.onErrorContainer,
                        )
                    isAccent ->
                        ButtonDefaults.filledTonalButtonColors(
                            containerColor = CyanAccent.copy(alpha = 0.18f),
                            contentColor = CyanAccent,
                        )
                    else -> ButtonDefaults.filledTonalButtonColors()
                },
        ) {
            if (isDanger) {
                Icon(RelayIcons.PowerSettingsNew, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(Modifier.width(6.dp))
            }
            Text(actionLabel, fontWeight = FontWeight.SemiBold)
        }
    }
}

@Composable
private fun CenteredAccordionCard(
    title: String,
    summary: String,
    expanded: Boolean,
    onToggle: () -> Unit,
    content: @Composable ColumnScope.() -> Unit,
) {
    val borderCol = MaterialTheme.colorScheme.outlineVariant
    Column(
        modifier = Modifier.widthIn(max = 412.dp).fillMaxWidth(),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Box(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(MaterialTheme.colorScheme.surfaceContainer.copy(alpha = 0.55f))
                    .drawBehind {
                        drawRoundRect(
                            color = borderCol,
                            cornerRadius = CornerRadius(18.dp.toPx()),
                            style =
                                Stroke(
                                    width = 1.2.dp.toPx(),
                                    pathEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 8f)),
                                ),
                        )
                    }
                    .clickable(onClick = onToggle)
                    .padding(horizontal = 18.dp, vertical = 14.dp),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Icon(
                        imageVector = if (expanded) RelayIcons.ExpandLess else RelayIcons.ExpandMore,
                        contentDescription = null,
                        tint = CyanAccent,
                        modifier = Modifier.size(18.dp),
                    )
                }
                Text(
                    text = summary,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }

        if (expanded) {
            content()
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun DriverProfileEditorDialog(
    device: CarlinkManager.DeviceInfo,
    initialName: String,
    initialColorIndex: Int,
    onSave: (String, Int) -> Unit,
    onDismiss: () -> Unit,
) {
    var nameText by remember(device.btMac) { mutableStateOf(initialName) }
    var selectedColor by remember(device.btMac) { mutableIntStateOf(initialColorIndex) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Customize Driver") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text(
                    text = "Paired phone: ${device.name}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = nameText,
                    onValueChange = { nameText = it.take(28) },
                    label = { Text("Driver Name") },
                    placeholder = { Text(device.name) },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    text = "Ring Color",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.onSurface,
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    RelayPreferences.DRIVER_COLORS.forEachIndexed { idx, color ->
                        val picked = idx == selectedColor
                        Box(
                            modifier =
                                Modifier
                                    .size(40.dp)
                                    .clip(CircleShape)
                                    .background(color)
                                    .border(
                                        width = if (picked) 3.dp else 1.dp,
                                        color = if (picked) Color.White else Color.Transparent,
                                        shape = CircleShape,
                                    )
                                    .clickable { selectedColor = idx },
                            contentAlignment = Alignment.Center,
                        ) {
                            if (picked) {
                                Icon(
                                    imageVector = Icons.Default.Check,
                                    contentDescription = RelayPreferences.DRIVER_COLOR_NAMES.getOrNull(idx),
                                    tint = OnAccentInk,
                                    modifier = Modifier.size(20.dp),
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(onClick = { onSave(nameText, selectedColor) }) {
                Text("Save")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("Cancel") }
        },
    )
}

@Composable
private fun RenameAdapterDialog(
    liveBtName: String,
    liveWifiName: String,
    initialBt: String,
    initialWifi: String,
    onConfirm: (String, String) -> Unit,
    onRestoreAutoKit: () -> Unit,
    onKeepExisting: () -> Unit,
    onDismiss: () -> Unit,
) {
    var btText by remember { mutableStateOf(MessageSerializer.sanitizeAdapterName(initialBt)) }
    var useSeparateWifi by remember {
        mutableStateOf(initialWifi.isNotBlank() && !initialWifi.equals(initialBt, ignoreCase = true))
    }
    var wifiText by remember { mutableStateOf(MessageSerializer.sanitizeAdapterName(initialWifi)) }
    val previewBt = MessageSerializer.sanitizeAdapterName(btText)
    val previewWifi =
        if (useSeparateWifi) {
            MessageSerializer.sanitizeAdapterName(wifiText.ifBlank { btText })
        } else {
            previewBt
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Adapter Name") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "Current: $liveBtName\nLetters, numbers, hyphens, and underscores only. Renaming restarts the box.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )

                OutlinedButton(
                    onClick = onRestoreAutoKit,
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                ) {
                    Text("Restore \"AutoKit\"", fontWeight = FontWeight.SemiBold)
                }

                OutlinedTextField(
                    value = btText,
                    onValueChange = { btText = MessageSerializer.sanitizeAdapterName(it) },
                    label = { Text(if (useSeparateWifi) "Bluetooth Name" else "Bluetooth & Wi-Fi Name") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Separate Wi-Fi name",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Switch(
                        checked = useSeparateWifi,
                        onCheckedChange = { useSeparateWifi = it },
                    )
                }
                if (useSeparateWifi) {
                    OutlinedTextField(
                        value = wifiText,
                        onValueChange = { wifiText = MessageSerializer.sanitizeAdapterName(it) },
                        label = { Text("Wi-Fi Name") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(previewBt, previewWifi.ifEmpty { previewBt }) },
                enabled = previewBt.isNotEmpty(),
            ) {
                Text("Save & Reboot")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                TextButton(onClick = onKeepExisting) { Text("Keep Existing") }
                TextButton(onClick = onDismiss) { Text("Cancel") }
            }
        },
    )
}

@Composable
private fun FallbackAssistantPickerDialog(
    selectedPackage: String,
    onSelect: (String, String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val voiceOnlyList = remember(context) { FallbackAssistantResolver.listInstalledAssistants(context, includeAllApps = false) }
    var showAllApps by remember(voiceOnlyList) { mutableStateOf(voiceOnlyList.isEmpty()) }
    val candidates =
        remember(context, showAllApps, voiceOnlyList) {
            if (showAllApps) {
                FallbackAssistantResolver.listInstalledAssistants(context, includeAllApps = true)
            } else {
                voiceOnlyList
            }
        }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Background Voice Assistant") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    text = "Opens when you press Voice while Relay is in the background or disconnected.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Show all apps",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Switch(
                        checked = showAllApps,
                        onCheckedChange = { showAllApps = it },
                    )
                }
                if (candidates.isEmpty()) {
                    Text(
                        text = "No compatible assistant apps found on this head unit.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                } else {
                    Column(
                        modifier =
                            Modifier
                                .fillMaxWidth()
                                .heightIn(max = 320.dp)
                                .verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        candidates.forEach { cand ->
                            val isSelected = cand.packageName == selectedPackage
                            Surface(
                                onClick = { onSelect(cand.packageName, cand.label) },
                                modifier = Modifier.fillMaxWidth(),
                                shape = RoundedCornerShape(12.dp),
                                color =
                                    if (isSelected) {
                                        CyanAccent.copy(alpha = 0.14f)
                                    } else {
                                        MaterialTheme.colorScheme.surfaceContainerHigh
                                    },
                                border =
                                    BorderStroke(
                                        width = if (isSelected) 1.5.dp else 1.dp,
                                        color =
                                            if (isSelected) {
                                                CyanAccent.copy(alpha = 0.7f)
                                            } else {
                                                MaterialTheme.colorScheme.outlineVariant
                                            },
                                    ),
                            ) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = cand.label,
                                            style = MaterialTheme.typography.bodyMedium,
                                            fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Medium,
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                        Text(
                                            text =
                                                if (cand.isVoiceAssistant) {
                                                    "Voice assistant  •  ${cand.packageName}"
                                                } else {
                                                    cand.packageName
                                                },
                                            style = MaterialTheme.typography.labelSmall,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (isSelected) {
                                        Spacer(Modifier.width(8.dp))
                                        Icon(
                                            imageVector = Icons.Default.Check,
                                            contentDescription = "Selected",
                                            tint = CyanAccent,
                                            modifier = Modifier.size(18.dp),
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss) { Text("Close") }
        },
    )
}
