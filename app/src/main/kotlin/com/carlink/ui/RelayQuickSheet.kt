package com.carlink.ui

import android.view.HapticFeedbackConstants
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.carlink.CarlinkManager
import com.carlink.protocol.PhoneType
import com.carlink.relay.NightModeMonitor
import com.carlink.relay.RelayPreferences
import com.carlink.ui.components.RelayIcons
import kotlinx.coroutines.delay

/**
 * Translucent bottom quick-sheet opened when pressing Back during active projection.
 * Features an 8-second safety auto-dismiss timer, direct 1-tap switching to the other paired
 * driver, Voice Assistant, Day/Night toggle, Dashboard/Settings access, Reconnect, and Disconnect.
 */
@Suppress("LongMethod", "LongParameterList")
@Composable
fun ProjectionQuickSheetOverlay(
    carlinkManager: CarlinkManager,
    nightModeMonitor: NightModeMonitor,
    onDismiss: () -> Unit,
    onSwitchDriver: (String) -> Unit,
    onOpenDashboard: () -> Unit,
    onOpenSettings: () -> Unit,
    onReconnect: () -> Unit,
) {
    val context = LocalContext.current
    val view = LocalView.current
    val relayPrefs = remember(context) { RelayPreferences.getInstance(context) }
    val relaySettings by relayPrefs.settingsFlow.collectAsState()
    val nightState by nightModeMonitor.signalState.collectAsState()
    val session by carlinkManager.sessionStateFlow.collectAsState()

    // 8-second mid-drive safety auto-dismiss countdown
    var secondsLeft by remember { mutableIntStateOf(8) }
    LaunchedEffect(Unit) {
        while (secondsLeft > 0) {
            delay(1_000L)
            secondsLeft--
        }
        onDismiss()
    }

    var pairedDevices by remember(carlinkManager) { mutableStateOf(carlinkManager.pairedDevices) }
    DisposableEffect(carlinkManager) {
        val listener = CarlinkManager.DeviceListener { updated -> pairedDevices = updated }
        carlinkManager.addDeviceListener(listener)
        pairedDevices = carlinkManager.pairedDevices
        onDispose { carlinkManager.removeDeviceListener(listener) }
    }

    val profileRev = relaySettings.driverProfileRevision
    val activeMac = session.connectedBtMac
    val activeDevice = pairedDevices.find { it.btMac.equals(activeMac, ignoreCase = true) }
    val otherDrivers =
        remember(pairedDevices, activeMac, profileRev) {
            pairedDevices.filter { dev ->
                activeMac == null || !dev.btMac.equals(activeMac, ignoreCase = true)
            }
        }

    val driverName =
        if (activeMac != null) {
            relayPrefs.getDriverDisplayName(activeMac, activeDevice?.name ?: "Connected Phone")
        } else {
            activeDevice?.name ?: "Active Session"
        }
    val accentColor =
        if (activeMac != null) {
            relayPrefs.getDriverAccentColor(activeMac)
        } else {
            MaterialTheme.colorScheme.primary
        }
    val phoneTypeLabel =
        when (session.phoneType) {
            PhoneType.ANDROID_AUTO -> "Android Auto"
            PhoneType.CARPLAY, PhoneType.CARPLAY_WIRELESS -> "CarPlay"
            else -> "Projection Active"
        }

    Box(
        modifier =
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.62f))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() },
                    indication = null,
                    onClick = onDismiss,
                ),
        contentAlignment = Alignment.BottomCenter,
    ) {
        Surface(
            modifier =
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 16.dp)
                    .windowInsetsPadding(WindowInsets.navigationBars)
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null,
                        onClick = { secondsLeft = 8 },
                    ),
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainer,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant),
            tonalElevation = 8.dp,
        ) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(
                        modifier =
                            Modifier
                                .size(12.dp)
                                .clip(CircleShape)
                                .background(accentColor),
                    )
                    Spacer(Modifier.width(12.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = driverName,
                            style = MaterialTheme.typography.titleLarge,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Text(
                            text = "$phoneTypeLabel • Resuming in ${secondsLeft}s",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Default.Close,
                            contentDescription = "Close quick sheet",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }

                otherDrivers.take(2).forEach { other ->
                    val otherFriendly = relayPrefs.getDriverDisplayName(other.btMac, other.name)
                    val otherAccent = relayPrefs.getDriverAccentColor(other.btMac)
                    Surface(
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onSwitchDriver(other.btMac)
                        },
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(18.dp),
                        color = otherAccent.copy(alpha = 0.16f),
                        border = BorderStroke(1.5.dp, otherAccent.copy(alpha = 0.75f)),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier =
                                    Modifier
                                        .size(44.dp)
                                        .clip(CircleShape)
                                        .background(otherAccent.copy(alpha = 0.24f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = RelayIcons.SwapHoriz,
                                    contentDescription = null,
                                    tint = otherAccent,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                            Spacer(Modifier.width(14.dp))
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Switch to $otherFriendly",
                                    style = MaterialTheme.typography.titleMedium,
                                    fontWeight = FontWeight.Bold,
                                    color = MaterialTheme.colorScheme.onSurface,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    text = "Disconnects $driverName and connects $otherFriendly",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    QuickSheetTile(
                        modifier = Modifier.weight(1f),
                        icon = RelayIcons.Dashboard,
                        title = "Dashboard",
                        subtitle = "All paired phones",
                        accent = MaterialTheme.colorScheme.primary,
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onOpenDashboard()
                        },
                    )
                    QuickSheetTile(
                        modifier = Modifier.weight(1f),
                        icon = RelayIcons.Mic,
                        title = "Voice Assistant",
                        subtitle = "Wake assistant",
                        accent = Color(0xFF34D399),
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            carlinkManager.triggerVoiceAssistant()
                            onDismiss()
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    QuickSheetTile(
                        modifier = Modifier.weight(1f),
                        icon = if (nightState.isNight) RelayIcons.LightMode else RelayIcons.DarkMode,
                        title = if (nightState.isNight) "Switch to Day" else "Switch to Night",
                        subtitle = if (nightState.isManualTestOverride) "Override active" else "Live theme toggle",
                        accent = Color(0xFFFBBF24),
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            nightModeMonitor.triggerLiveTest(!nightState.isNight)
                            onDismiss()
                        },
                    )
                    QuickSheetTile(
                        modifier = Modifier.weight(1f),
                        icon = Icons.Default.Settings,
                        title = "Settings",
                        subtitle = "Relay preferences",
                        accent = Color(0xFFA78BFA),
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onOpenSettings()
                        },
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FilledTonalButton(
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onReconnect()
                        },
                        modifier = Modifier.weight(1f).height(54.dp),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Icon(Icons.Default.Refresh, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Reconnect", fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }

                    Button(
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            carlinkManager.disconnectPhone()
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f).height(54.dp),
                        shape = RoundedCornerShape(16.dp),
                        colors =
                            ButtonDefaults.buttonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                            ),
                    ) {
                        Icon(RelayIcons.LinkOff, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(Modifier.width(6.dp))
                        Text("Disconnect", fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }

                    Button(
                        onClick = {
                            view.performHapticFeedback(HapticFeedbackConstants.KEYBOARD_TAP)
                            onDismiss()
                        },
                        modifier = Modifier.weight(1f).height(54.dp),
                        shape = RoundedCornerShape(16.dp),
                    ) {
                        Text("Resume", fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
        }
    }
}

@Composable
private fun QuickSheetTile(
    modifier: Modifier = Modifier,
    icon: ImageVector,
    title: String,
    subtitle: String,
    accent: Color,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        modifier = modifier.height(78.dp),
        shape = RoundedCornerShape(18.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.7f)),
    ) {
        Row(
            modifier = Modifier.fillMaxSize().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier =
                    Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(accent.copy(alpha = 0.16f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, tint = accent, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}
