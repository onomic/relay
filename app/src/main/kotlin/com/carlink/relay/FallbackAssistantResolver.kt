package com.carlink.relay

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.speech.RecognizerIntent
import com.carlink.logging.logInfo
import com.carlink.logging.logWarn

/**
 * Discovers and launches a user-selected fallback voice assistant when Relay is set as the
 * system Default Digital Assistant but is currently in the background (or disconnected).
 *
 * Strictly excludes Relay's own package (`com.relay.drive`) so launching a fallback assistant
 * can never re-enter [RelayVoiceActivity] in an infinite loop.
 */
object FallbackAssistantResolver {
    private const val ACTION_VOICE_ASSIST = "android.intent.action.VOICE_ASSIST"
    private const val ACTION_SEARCH_LONG_PRESS = "android.intent.action.SEARCH_LONG_PRESS"
    private const val ACTION_VOICE_INTERACTION_SERVICE = "android.service.voice.VoiceInteractionService"

    private val KNOWN_ASSISTANT_PACKAGES =
        setOf(
            "com.google.android.apps.googleassistant",
            "com.google.android.apps.bard",
            "com.google.android.googlequicksearchbox",
            "com.openai.chatgpt",
            "com.amazon.dee.app",
        )

    private val LAUNCHER_FIRST_ASSISTANTS =
        setOf(
            "com.google.android.apps.googleassistant",
            "com.google.android.apps.bard",
        )

    data class AssistantCandidate(
        val packageName: String,
        val label: String,
        val isVoiceAssistant: Boolean,
    )

    /**
     * Lists installed voice assistants (and optionally all launchable apps), excluding Relay itself.
     */
    fun listInstalledAssistants(
        context: Context,
        includeAllApps: Boolean = false,
    ): List<AssistantCandidate> {
        val pm = context.packageManager
        val selfPkg = context.packageName
        val discovered = LinkedHashMap<String, AssistantCandidate>()

        fun addCandidate(
            pkg: String,
            isVoiceAssistant: Boolean,
        ) {
            if (pkg.isBlank() || pkg == selfPkg) return
            val existing = discovered[pkg]
            if (existing != null) {
                if (isVoiceAssistant && !existing.isVoiceAssistant) {
                    discovered[pkg] = existing.copy(isVoiceAssistant = true)
                }
                return
            }
            val label = resolveAppLabel(pm, pkg)
            discovered[pkg] = AssistantCandidate(packageName = pkg, label = label, isVoiceAssistant = isVoiceAssistant)
        }

        // 1. VoiceInteractionService providers (standard Android Default Digital Assistants)
        safeQueryServices(pm, Intent(ACTION_VOICE_INTERACTION_SERVICE)).forEach { info ->
            addCandidate(info.serviceInfo.packageName, isVoiceAssistant = true)
        }

        // 2. Activities advertising voice/assist actions
        val voiceActions =
            listOf(
                Intent.ACTION_ASSIST,
                Intent.ACTION_VOICE_COMMAND,
                ACTION_VOICE_ASSIST,
                RecognizerIntent.ACTION_WEB_SEARCH,
            )
        for (action in voiceActions) {
            safeQueryActivities(pm, Intent(action)).forEach { info ->
                addCandidate(info.activityInfo.packageName, isVoiceAssistant = true)
            }
        }

        // 3. Well-known standalone assistant apps (e.g., Gemini, Google Assistant shortcut)
        for (pkg in KNOWN_ASSISTANT_PACKAGES) {
            if (isPackageInstalled(pm, pkg)) {
                addCandidate(pkg, isVoiceAssistant = true)
            }
        }

        // 4. Optional full launcher list for custom head-unit voice apps (Toppal, Dudu, etc.)
        if (includeAllApps) {
            val launcherIntent = Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER)
            safeQueryActivities(pm, launcherIntent).forEach { info ->
                addCandidate(info.activityInfo.packageName, isVoiceAssistant = false)
            }
        }

        return discovered.values.sortedWith(
            compareByDescending<AssistantCandidate> { it.isVoiceAssistant }
                .thenBy { it.label.lowercase() },
        )
    }

    /**
     * Explicitly launches [packageName] using a voice-first Intent waterfall, falling back to
     * its standard launcher activity. Never launches [selfPackage] to guarantee zero self-loops.
     */
    fun launchAssistant(
        context: Context,
        packageName: String,
        selfPackage: String = context.packageName,
    ): Boolean {
        val targetPkg = packageName.trim()
        if (targetPkg.isEmpty() || targetPkg == selfPackage) {
            logWarn("[RELAY_VOICE] Blocked fallback assistant launch for invalid/self package='$targetPkg'", tag = "MAIN")
            return false
        }

        val pm = context.packageManager
        val launchIntents = buildCandidateLaunchIntents(pm, targetPkg)
        for (candidate in launchIntents) {
            try {
                val resolved = pm.resolveActivity(candidate, 0) ?: continue
                if (resolved.activityInfo?.packageName != targetPkg) continue
                candidate.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(candidate)
                logInfo(
                    "[RELAY_VOICE] Launched fallback assistant $targetPkg via action=${candidate.action}",
                    tag = "MAIN",
                )
                return true
            } catch (e: Exception) {
                logWarn(
                    "[RELAY_VOICE] Fallback attempt failed for $targetPkg (${candidate.action}): ${e.message}",
                    tag = "MAIN",
                )
            }
        }

        logWarn("[RELAY_VOICE] Could not launch fallback assistant package=$targetPkg", tag = "MAIN")
        return false
    }

    internal fun buildCandidateLaunchIntents(
        pm: PackageManager,
        targetPkg: String,
    ): List<Intent> {
        val intents = mutableListOf<Intent>()
        val launcherIntent = pm.getLaunchIntentForPackage(targetPkg)
        if (targetPkg in LAUNCHER_FIRST_ASSISTANTS && launcherIntent != null) {
            intents.add(Intent(launcherIntent))
        }
        intents.add(Intent(ACTION_VOICE_ASSIST).setPackage(targetPkg))
        intents.add(Intent(Intent.ACTION_VOICE_COMMAND).setPackage(targetPkg))
        intents.add(Intent(ACTION_SEARCH_LONG_PRESS).setPackage(targetPkg))
        intents.add(Intent(Intent.ACTION_ASSIST).setPackage(targetPkg))
        intents.add(Intent(RecognizerIntent.ACTION_WEB_SEARCH).setPackage(targetPkg))
        if (targetPkg !in LAUNCHER_FIRST_ASSISTANTS && launcherIntent != null) {
            intents.add(Intent(launcherIntent))
        }
        return intents
    }

    private fun resolveAppLabel(
        pm: PackageManager,
        packageName: String,
    ): String =
        try {
            val appInfo = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(appInfo).toString().ifBlank { packageName }
        } catch (_: Exception) {
            packageName
        }

    private fun isPackageInstalled(
        pm: PackageManager,
        packageName: String,
    ): Boolean =
        try {
            pm.getApplicationInfo(packageName, 0)
            true
        } catch (_: Exception) {
            false
        }

    private fun safeQueryActivities(
        pm: PackageManager,
        intent: Intent,
    ) = try {
        pm.queryIntentActivities(intent, 0)
    } catch (_: Exception) {
        emptyList()
    }

    private fun safeQueryServices(
        pm: PackageManager,
        intent: Intent,
    ) = try {
        pm.queryIntentServices(intent, 0)
    } catch (_: Exception) {
        emptyList()
    }
}
