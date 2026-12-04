package com.carlink.relay

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn

/**
 * Starts Relay cleanly after head-unit boot / ACC resume with a configurable USB-settle delay
 * (3s / 5s / 8s) so the FYT UIS7862 USB host controller finishes enumerating the CPC200-CCPA first.
 */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action !in SUPPORTED_ACTIONS) return

        val prefs = RelayPreferences.getInstance(context)
        if (!prefs.current.startOnBoot) {
            logInfo("[BOOT] Start-on-boot disabled; ignoring $action", tag = "MAIN")
            return
        }

        val delaySec = prefs.current.bootDelaySeconds
        val appContext = context.applicationContext
        if (delaySec <= 0) {
            logInfo("[BOOT] Received $action — launching Relay immediately (0s delay)", tag = "MAIN")
            try {
                RelayAutomation.launchMainActivity(appContext, reason = "boot")
            } catch (e: Exception) {
                logWarn("[BOOT] Failed to launch Relay on boot: ${e.message}", tag = "MAIN")
            }
            return
        }

        logInfo("[BOOT] Received $action — launching Relay in ${delaySec}s", tag = "MAIN")

        val pendingResult = goAsync()
        Handler(Looper.getMainLooper()).postDelayed(
            {
                try {
                    RelayAutomation.launchMainActivity(appContext, reason = "boot")
                } catch (e: Exception) {
                    logWarn("[BOOT] Failed to launch Relay on boot: ${e.message}", tag = "MAIN")
                } finally {
                    pendingResult.finish()
                }
            },
            delaySec * 1_000L,
        )
    }

    companion object {
        private val SUPPORTED_ACTIONS =
            setOf(
                Intent.ACTION_BOOT_COMPLETED,
                Intent.ACTION_LOCKED_BOOT_COMPLETED,
                "android.intent.action.QUICKBOOT_POWERON",
                "com.htc.intent.action.QUICKBOOT_POWERON",
                "com.fyt.boot.completed",
            )
    }
}
