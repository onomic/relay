package com.carlink.ui.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import com.carlink.CarlinkManager
import com.carlink.protocol.PhoneType

/**
 * Point-in-time view of the connection-related [CarlinkManager] fields the settings
 * dashboard renders from. Immutable so Compose skips unchanged subtrees.
 */
@Immutable
data class SessionSnapshot(
    val state: CarlinkManager.State,
    val phoneType: PhoneType?,
    /** Adapter-reported transport: 1 = wireless, 0 = USB, -1 = not reported (treated as USB). */
    val wifi: Int,
    val connectedBtMac: String?,
    /** Live one-line phase string ("Searching for box...", "Streaming", ...); "" before start(). */
    val statusText: String,
    /** The WiFi/BT name the adapter advertises — what the dashboard tells the user to connect to. */
    val adapterName: String,
    /** Live Wi-Fi channel reported by the adapter (0 = not yet reported). */
    val reportedWifiChannel: Int = 0,
    /** Raw comma-separated ChannelList reported by the adapter ("" = not yet reported). */
    val reportedChannelList: String = "",
) {
    val isAdapterConnected: Boolean
        get() = state != CarlinkManager.State.DISCONNECTED

    /**
     * wifi=0 means explicit USB; wifi=-1 (null) with an active phoneType means the adapter
     * didn't send the wifi field — treat as USB since wireless always sends wifi=1 explicitly.
     */
    val isUsbPhoneConnected: Boolean
        get() = phoneType != null && wifi != 1

    /** The paired wireless device currently projecting, if any (btMac). */
    val activeWirelessMac: String?
        get() =
            connectedBtMac?.takeIf {
                wifi == 1 &&
                    (state == CarlinkManager.State.STREAMING || state == CarlinkManager.State.DEVICE_CONNECTED)
            }

    companion object {
        fun read(manager: CarlinkManager): SessionSnapshot =
            SessionSnapshot(
                state = manager.state,
                phoneType = manager.currentPhoneType,
                wifi = manager.currentWifi ?: -1,
                connectedBtMac = manager.connectedBtMac,
                statusText = manager.statusText,
                adapterName = manager.adapterName,
                reportedWifiChannel = manager.reportedWifiChannel,
                reportedChannelList = manager.reportedChannelList,
            )
    }
}

/**
 * Observes [CarlinkManager.sessionStateFlow] reactively with zero polling timers.
 */
@Composable
fun rememberSessionSnapshot(manager: CarlinkManager): State<SessionSnapshot> =
    manager.sessionStateFlow.collectAsState()
