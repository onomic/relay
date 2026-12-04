package com.carlink.relay

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class UpdateCheckResult(
    val checkedAtMs: Long,
    val upstreamBaseVersion: String,
    val upstreamCarlinkVersion: String,
    val upstreamHasUpdate: Boolean,
    val upstreamReleaseUrl: String?,
    val installedAutoKitVersion: String,
    val availableAutoKitVersion: String?,
    val autoKitHasUpdate: Boolean,
    val adapterFirmwareVersion: String,
    val availableAdapterFirmwareVersion: String?,
    val firmwareHasUpdate: Boolean,
    val statusNote: String,
) {
    val hasAnyUpdate: Boolean
        get() = autoKitHasUpdate || firmwareHasUpdate || upstreamHasUpdate
}

/**
 * Strictly opt-in, read-only update checker (OFF by default in RelayPreferences).
 *
 * Monitors:
 *  1. Official AutoKit APK (`cn.manstep.phonemirrorBox`) via `api.paplink.cn/a/upgrade/checkApp`
 *  2. CPC200-CCPA Box Firmware (`A15W`) via `api.paplink.cn/a/upgrade/check2Box`
 *  3. Upstream `lvalen91/Carlink` via GitHub Releases API (compared against fork base v161)
 *
 * SAFETY RULE: Never downloads APKs or flashes adapter firmware. Handoff opens official AutoKit.
 */
object UpdateChecker {
    private const val AUTOKIT_PACKAGE = "cn.manstep.phonemirrorBox"
    private const val PAPLINK_CHECK_APP_URL = "https://api.paplink.cn/a/upgrade/checkApp"
    private const val PAPLINK_CHECK_BOX_URL = "https://api.paplink.cn/a/upgrade/check2Box"
    private const val UPSTREAM_API_URL = "https://api.github.com/repos/lvalen91/Carlink/releases/latest"
    private const val UPSTREAM_RELEASES_PAGE = "https://github.com/lvalen91/Carlink/releases"
    const val UPSTREAM_BASE_TAG = "v161"
    private const val UPSTREAM_BASE_CODE = 161

    private val _lastResult = MutableStateFlow<UpdateCheckResult?>(null)
    val lastResult: StateFlow<UpdateCheckResult?> = _lastResult.asStateFlow()

    fun getInstalledAutoKitVersion(context: Context): String =
        try {
            val pm = context.packageManager
            val info =
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    pm.getPackageInfo(AUTOKIT_PACKAGE, PackageManager.PackageInfoFlags.of(0))
                } else {
                    @Suppress("DEPRECATION")
                    pm.getPackageInfo(AUTOKIT_PACKAGE, 0)
                }
            info.versionName ?: "Installed"
        } catch (_: Exception) {
            "Not installed"
        }

    fun isAutoKitInstalled(context: Context): Boolean =
        try {
            context.packageManager.getLaunchIntentForPackage(AUTOKIT_PACKAGE) != null
        } catch (_: Exception) {
            false
        }

    /** Handoff to official AutoKit for first-time Bluetooth pairing or box firmware OTA. */
    fun openAutoKit(context: Context): Boolean {
        val intent = context.packageManager.getLaunchIntentForPackage(AUTOKIT_PACKAGE) ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        return true
    }

    fun openReleasesPage(
        context: Context,
        url: String = UPSTREAM_RELEASES_PAGE,
    ) {
        try {
            val intent =
                Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
            context.startActivity(intent)
        } catch (_: Exception) {
        }
    }

    suspend fun checkNow(
        context: Context,
        liveAdapterFirmware: String,
    ): UpdateCheckResult =
        withContext(Dispatchers.IO) {
            val relaySettings = RelayPreferences.getInstance(context).current
            val autoKitVer = getInstalledAutoKitVersion(context)
            val fw =
                liveAdapterFirmware.ifBlank {
                    relaySettings.lastKnownAdapterFirmware.ifBlank { "Connect dongle to read" }
                }

            val notes = mutableListOf<String>()

            // 1. Check Official AutoKit APK (read-only)
            val hasValidLocalAutoKit = autoKitVer != "Not installed" && autoKitVer != "Installed"
            val remoteAutoKit =
                if (hasValidLocalAutoKit) {
                    queryPaplinkVersion(
                        endpoint = PAPLINK_CHECK_APP_URL,
                        params =
                            mapOf(
                                "ver" to autoKitVer,
                                "lang" to "en",
                                "code" to "37",
                            ),
                    )
                } else {
                    null
                }
            val autoKitUpdate =
                hasValidLocalAutoKit &&
                    !remoteAutoKit.isNullOrBlank() &&
                    isVersionNewer(current = autoKitVer, candidate = remoteAutoKit)

            // 2. Check CPC200-CCPA Box Firmware (read-only)
            val hasValidBoxFw = fw.any { it.isDigit() }
            val remoteBoxFw =
                if (hasValidBoxFw) {
                    queryPaplinkVersion(
                        endpoint = PAPLINK_CHECK_BOX_URL,
                        params =
                            buildMap {
                                put("ver", fw)
                                put("boxType", relaySettings.lastKnownBoxType.ifBlank { "A15W" })
                                put("lang", "en")
                                if (relaySettings.lastKnownBoxMfd.isNotBlank()) {
                                    put("mfd", relaySettings.lastKnownBoxMfd)
                                }
                            },
                    )
                } else {
                    null
                }
            val fwUpdate =
                hasValidBoxFw &&
                    !remoteBoxFw.isNullOrBlank() &&
                    isVersionNewer(current = fw, candidate = remoteBoxFw)

            // 3. Check Upstream lvalen91/Carlink on GitHub (read-only)
            var upstreamTag = "Unavailable (offline)"
            var releaseUrl: String? = UPSTREAM_RELEASES_PAGE
            var upstreamUpdate = false

            try {
                val conn =
                    (URL(UPSTREAM_API_URL).openConnection() as HttpURLConnection).apply {
                        requestMethod = "GET"
                        connectTimeout = 5_000
                        readTimeout = 5_000
                        setRequestProperty("Accept", "application/vnd.github+json")
                        setRequestProperty("User-Agent", "Relay-Android-HeadUnit")
                    }
                val code = conn.responseCode
                if (code in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    val json = JSONObject(body)
                    upstreamTag = json.optString("tag_name", "Unknown")
                    releaseUrl = json.optString("html_url", UPSTREAM_RELEASES_PAGE)
                    val remoteCode = upstreamTag.filter { it.isDigit() }.toIntOrNull()
                    upstreamUpdate =
                        if (remoteCode != null) {
                            remoteCode > UPSTREAM_BASE_CODE
                        } else {
                            upstreamTag != "Unknown" && !upstreamTag.equals(UPSTREAM_BASE_TAG, ignoreCase = true)
                        }
                    notes.add("GitHub checked")
                } else {
                    notes.add("GitHub HTTP $code")
                }
                conn.disconnect()
            } catch (e: Exception) {
                notes.add("Offline / GitHub unreachable (${e.javaClass.simpleName})")
            }

            if (remoteAutoKit != null || remoteBoxFw != null) {
                notes.add("CarlinKit server checked")
            } else {
                notes.add("CarlinKit server unreachable or up to date — use Open AutoKit to verify")
            }

            val result =
                UpdateCheckResult(
                    checkedAtMs = System.currentTimeMillis(),
                    upstreamBaseVersion = UPSTREAM_BASE_TAG,
                    upstreamCarlinkVersion = upstreamTag,
                    upstreamHasUpdate = upstreamUpdate,
                    upstreamReleaseUrl = releaseUrl,
                    installedAutoKitVersion = autoKitVer,
                    availableAutoKitVersion = remoteAutoKit,
                    autoKitHasUpdate = autoKitUpdate,
                    adapterFirmwareVersion = fw,
                    availableAdapterFirmwareVersion = remoteBoxFw,
                    firmwareHasUpdate = fwUpdate,
                    statusNote = notes.joinToString(" • "),
                )
            _lastResult.value = result
            result
        }

    private fun queryPaplinkVersion(
        endpoint: String,
        params: Map<String, String>,
    ): String? =
        try {
            val formBody =
                params.entries.joinToString("&") { (k, v) ->
                    "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
                }
            val payloadBytes = formBody.toByteArray(Charsets.UTF_8)
            val conn =
                (URL(endpoint).openConnection() as HttpURLConnection).apply {
                    requestMethod = "POST"
                    doOutput = true
                    connectTimeout = 5_000
                    readTimeout = 5_000
                    setRequestProperty("Content-Type", "application/x-www-form-urlencoded; charset=UTF-8")
                    setRequestProperty("User-Agent", "AutoKit/Android")
                    setFixedLengthStreamingMode(payloadBytes.size)
                }
            conn.outputStream.use { it.write(payloadBytes) }
            val code = conn.responseCode
            val extracted =
                if (code in 200..299) {
                    val body = conn.inputStream.bufferedReader().use { it.readText() }
                    extractVersionFromPaplinkJson(body)
                } else {
                    null
                }
            conn.disconnect()
            extracted
        } catch (_: Exception) {
            null
        }

    private fun extractVersionFromPaplinkJson(rawBody: String): String? =
        try {
            val root = JSONObject(rawBody)
            val dataObj = root.optJSONObject("data")
            val candidates =
                listOfNotNull(
                    dataObj?.optString("ver", ""),
                    dataObj?.optString("version", ""),
                    dataObj?.optString("newVer", ""),
                    dataObj?.optString("appVer", ""),
                    dataObj?.optString("boxVer", ""),
                    root.optString("ver", ""),
                    root.optString("version", ""),
                    root.optString("newVer", ""),
                )
            candidates
                .map { it.trim() }
                .firstOrNull { candidate ->
                    candidate.length >= 6 &&
                        candidate.any { it.isDigit() } &&
                        !candidate.equals("null", ignoreCase = true)
                }
        } catch (_: Exception) {
            null
        }

    /** Compare dotted CarlinKit version timestamps like `2025.03.19.1126` vs `2026.07.31.1733`. */
    internal fun isVersionNewer(
        current: String,
        candidate: String,
    ): Boolean {
        val curParts = Regex("\\d+").findAll(current).mapNotNull { it.value.toLongOrNull() }.toList()
        val candParts = Regex("\\d+").findAll(candidate).mapNotNull { it.value.toLongOrNull() }.toList()
        if (curParts.isEmpty() || candParts.isEmpty()) return false
        val maxLen = maxOf(curParts.size, candParts.size)
        for (i in 0 until maxLen) {
            val c = curParts.getOrElse(i) { 0L }
            val n = candParts.getOrElse(i) { 0L }
            if (n > c) return true
            if (n < c) return false
        }
        return false
    }
}
