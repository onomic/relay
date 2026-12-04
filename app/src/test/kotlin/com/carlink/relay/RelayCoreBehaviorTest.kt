package com.carlink.relay

import android.content.Intent
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.carlink.CarlinkManager
import com.carlink.media.MediaSessionManager
import com.carlink.protocol.AdapterConfig
import com.carlink.protocol.CommandMapping
import com.carlink.protocol.FileAddress
import com.carlink.protocol.HEADER_SIZE
import com.carlink.protocol.MessageParser
import com.carlink.protocol.MessageSerializer
import com.carlink.protocol.MessageType
import com.carlink.protocol.PhoneType
import com.carlink.ui.settings.AdapterConfigPreference
import com.carlink.ui.settings.WiFiBandConfig
import com.carlink.ui.settings.WiFiChannelConfig
import com.carlink.util.LogCallback
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class RelayCoreBehaviorTest {
    @Test
    fun portraitAndLandscapeAndroidAutoTiersRecognized() {
        // Landscape AA tiers
        assertTrue(CarlinkManager.isAndroidAutoVideoTier(800, 480))
        assertTrue(CarlinkManager.isAndroidAutoVideoTier(1280, 720))
        assertTrue(CarlinkManager.isAndroidAutoVideoTier(1920, 1080))
        // Portrait AA tiers (768x820 FYT UIS7862 uses 720x1280 or 480x800)
        assertTrue(CarlinkManager.isAndroidAutoVideoTier(480, 800))
        assertTrue(CarlinkManager.isAndroidAutoVideoTier(720, 1280))
        assertTrue(CarlinkManager.isAndroidAutoVideoTier(1080, 1920))
        // Arbitrary CarPlay viewport is NOT an AA fixed tier
        assertFalse(CarlinkManager.isAndroidAutoVideoTier(768, 820))
    }

    @Test
    fun midSessionInferenceUsesPortraitTierThenDevListFallback() {
        // Portrait 720x1280 from AutoKit handoff must be Android Auto, never CarPlay
        assertEquals(
            PhoneType.ANDROID_AUTO,
            CarlinkManager.inferMidSessionPhoneType(720, 1280, knownDeviceType = null),
        )
        // Non-tier dimensions with known Android Auto DevList entry still resolve to Android Auto
        assertEquals(
            PhoneType.ANDROID_AUTO,
            CarlinkManager.inferMidSessionPhoneType(768, 820, knownDeviceType = PhoneType.ANDROID_AUTO),
        )
        // Non-tier dimensions with no DevList metadata fall back to CarPlay
        assertEquals(
            PhoneType.CARPLAY,
            CarlinkManager.inferMidSessionPhoneType(768, 820, knownDeviceType = null),
        )
    }

    @Test
    fun parseLinkTypeStringHandlesVariants() {
        assertEquals(PhoneType.ANDROID_AUTO, CarlinkManager.parseLinkTypeString("AndroidAuto"))
        assertEquals(PhoneType.ANDROID_AUTO, CarlinkManager.parseLinkTypeString("android_auto"))
        assertEquals(PhoneType.CARPLAY, CarlinkManager.parseLinkTypeString("CarPlay"))
        assertEquals(PhoneType.HI_CAR, CarlinkManager.parseLinkTypeString("HiCar"))
        assertNull(CarlinkManager.parseLinkTypeString(""))
        assertNull(CarlinkManager.parseLinkTypeString(null))
    }

    @Test
    fun noaaSolarSunriseSunsetMatchesChicagoWinterAndNycSummer() {
        // Chicago (41.88N, 87.63W) on Nov 30 (day 334), CST (-6h): sunrise ~6:58 AM, sunset ~4:21 PM
        val chicagoWinter =
            NightModeMonitor.computeSolarSunTimes(
                dayOfYear = 334,
                latitudeDeg = 41.88,
                longitudeDeg = -87.63,
                tzOffsetHours = -6.0,
            )
        assertFalse(chicagoWinter.isPolarNight)
        assertFalse(chicagoWinter.isPolarDay)
        assertTrue("Expected Chicago sunrise near 6:58 AM (418m), got ${chicagoWinter.sunriseMinutes}", chicagoWinter.sunriseMinutes in 410..426)
        assertTrue("Expected Chicago sunset near 4:21 PM (981m), got ${chicagoWinter.sunsetMinutes}", chicagoWinter.sunsetMinutes in 973..989)

        // New York (40.71N, 74.01W) on June 21 (day 172), EDT (-4h): sunrise ~5:25 AM, sunset ~8:30 PM
        val nycSummer =
            NightModeMonitor.computeSolarSunTimes(
                dayOfYear = 172,
                latitudeDeg = 40.71,
                longitudeDeg = -74.01,
                tzOffsetHours = -4.0,
            )
        assertTrue("Expected NYC sunrise near 5:25 AM (325m), got ${nycSummer.sunriseMinutes}", nycSummer.sunriseMinutes in 317..333)
        assertTrue("Expected NYC sunset near 8:30 PM (1230m), got ${nycSummer.sunsetMinutes}", nycSummer.sunsetMinutes in 1222..1238)
    }

    @Test
    fun customNightScheduleHandlesOvernightAndSameDaySpans() {
        // Overnight: 7:00 PM (1140) -> 7:00 AM (420)
        assertTrue(NightModeMonitor.isWithinNightSchedule(nowMinutes = 1140, nightStartMinutes = 1140, dayStartMinutes = 420))
        assertTrue(NightModeMonitor.isWithinNightSchedule(nowMinutes = 1380, nightStartMinutes = 1140, dayStartMinutes = 420))
        assertTrue(NightModeMonitor.isWithinNightSchedule(nowMinutes = 0, nightStartMinutes = 1140, dayStartMinutes = 420))
        assertTrue(NightModeMonitor.isWithinNightSchedule(nowMinutes = 419, nightStartMinutes = 1140, dayStartMinutes = 420))
        assertFalse(NightModeMonitor.isWithinNightSchedule(nowMinutes = 420, nightStartMinutes = 1140, dayStartMinutes = 420))
        assertFalse(NightModeMonitor.isWithinNightSchedule(nowMinutes = 720, nightStartMinutes = 1140, dayStartMinutes = 420))

        // Same-day range: 1:00 AM (60) -> 6:00 AM (360)
        assertTrue(NightModeMonitor.isWithinNightSchedule(nowMinutes = 120, nightStartMinutes = 60, dayStartMinutes = 360))
        assertFalse(NightModeMonitor.isWithinNightSchedule(nowMinutes = 500, nightStartMinutes = 60, dayStartMinutes = 360))

        // Formatting
        assertEquals("12:00 AM", NightModeMonitor.formatMinutes12h(0))
        assertEquals("7:00 AM", NightModeMonitor.formatMinutes12h(420))
        assertEquals("12:30 PM", NightModeMonitor.formatMinutes12h(750))
        assertEquals("7:15 PM", NightModeMonitor.formatMinutes12h(1155))
    }

    @Test
    fun steeringWheelVoiceKeyMatching() {
        assertTrue(SteeringWheelVoiceKey.FAST_FORWARD.matches(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))
        assertTrue(SteeringWheelVoiceKey.FAST_FORWARD.matches(KeyEvent.KEYCODE_VOICE_ASSIST))
        assertFalse(SteeringWheelVoiceKey.FAST_FORWARD.matches(KeyEvent.KEYCODE_MEDIA_REWIND))

        assertTrue(SteeringWheelVoiceKey.REWIND.matches(KeyEvent.KEYCODE_MEDIA_REWIND))
        assertFalse(SteeringWheelVoiceKey.REWIND.matches(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))

        assertTrue(SteeringWheelVoiceKey.VOICE_ASSIST.matches(KeyEvent.KEYCODE_VOICE_ASSIST))
        assertFalse(SteeringWheelVoiceKey.VOICE_ASSIST.matches(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))

        assertFalse(SteeringWheelVoiceKey.OFF.matches(KeyEvent.KEYCODE_MEDIA_FAST_FORWARD))
        assertFalse(SteeringWheelVoiceKey.OFF.matches(KeyEvent.KEYCODE_VOICE_ASSIST))
    }

    @Test
    fun initSequencePreSeedsNightModeBeforeWifiEnable() {
        val nightFrames =
            MessageSerializer.generateInitSequence(
                config = AdapterConfig(initialNightMode = true),
                initMode = "MINIMAL_ONLY",
            )
        val expectedNightFile = MessageSerializer.serializeBoolean(true, FileAddress.NIGHT_MODE)
        val expectedEnableCmd = MessageSerializer.serializeCommand(CommandMapping.ENABLE_NIGHT_MODE)
        val expectedWifiEnable = MessageSerializer.serializeCommand(CommandMapping.WIFI_ENABLE)

        val nightFileIdx = nightFrames.indexOfFirst { it.contentEquals(expectedNightFile) }
        val nightCmdIdx = nightFrames.indexOfFirst { it.contentEquals(expectedEnableCmd) }
        val wifiEnableIdx = nightFrames.indexOfFirst { it.contentEquals(expectedWifiEnable) }

        assertTrue("Expected /tmp/night_mode=1 in init sequence", nightFileIdx >= 0)
        assertTrue("Expected ENABLE_NIGHT_MODE in init sequence", nightCmdIdx >= 0)
        assertTrue("Expected night mode frames before WIFI_ENABLE", nightFileIdx < wifiEnableIdx && nightCmdIdx < wifiEnableIdx)

        val dayFrames =
            MessageSerializer.generateInitSequence(
                config = AdapterConfig(initialNightMode = false),
                initMode = "MINIMAL_ONLY",
            )
        val expectedDayFile = MessageSerializer.serializeBoolean(false, FileAddress.NIGHT_MODE)
        val expectedDisableCmd = MessageSerializer.serializeCommand(CommandMapping.DISABLE_NIGHT_MODE)
        assertTrue(dayFrames.any { it.contentEquals(expectedDayFile) })
        assertTrue(dayFrames.any { it.contentEquals(expectedDisableCmd) })
    }

    @Test
    fun headlightSignalDetectorLocksOnCleanBinaryToggleAndRejectsNoise() {
        val detector = HeadlightSignalDetector(baselineSettleMs = 1_500L)

        // Initial registration dump during baseline window (<1.5s)
        detector.record("syu:0:4", "0", 100L)
        detector.record("syu:0:114", "138", 120L) // battery voltage
        detector.record("syu:7:22", "0", 150L)
        detector.record("setting:system:next_alarm_formatted", "7:00", 200L)

        // Noisy battery voltage & ignored setting change after baseline window
        detector.record("syu:0:114", "139", 2_000L)
        detector.record("syu:0:114", "140", 3_000L)
        detector.record("syu:0:114", "138", 4_000L)
        detector.record("setting:system:next_alarm_formatted", "8:00", 3_000L)

        // User flips headlights ON at 3s, then OFF at 6s -> clean round-trip on U_LAMPLET (syu:0:4)
        detector.record("syu:0:4", "1", 3_000L)
        detector.record("syu:0:4", "0", 6_000L)

        assertTrue(detector.hasCleanRoundTripBinaryMatch())
        val winner = detector.pickBestCandidate()
        assertNotNull(winner)
        assertEquals("syu:0:4", winner!!.key)
        assertEquals("0", winner.offValue)
        assertEquals("1", winner.onValue)
        assertTrue(winner.isRoundTrip)
        assertEquals("FYT Main #4 (ON=1)", winner.label)
    }

    @Test
    fun headlightSignalDetectorFindsCanbusCodeWhenLampletSilent() {
        val detector = HeadlightSignalDetector(baselineSettleMs = 1_500L)
        detector.record("syu:0:4", "0", 100L)
        detector.record("syu:7:18", "0", 150L)

        // Only CANBUS #18 moves when Subaru headlights turn on/off
        detector.record("syu:7:18", "1", 3_500L)
        detector.record("syu:7:18", "0", 6_200L)

        val winner = detector.pickBestCandidate()
        assertNotNull(winner)
        assertEquals("syu:7:18", winner!!.key)
        assertEquals("1", winner.onValue)
        assertEquals("CANBUS #18 (ON=1)", winner.label)
    }

    @Test
    fun mediaSessionPlayPauseToggleAlwaysDispatchesOnPlayPause() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val noOpLog =
            object : LogCallback {
                override fun log(message: String) = Unit

                override fun log(
                    tag: String,
                    message: String,
                ) = Unit
            }
        var playPauseCount = 0
        var pauseOnlyCount = 0
        var playOnlyCount = 0

        val manager = MediaSessionManager(context, noOpLog)
        manager.initialize()
        manager.setMediaControlCallback(
            object : MediaSessionManager.MediaControlCallback {
                override fun onPlay() {
                    playOnlyCount++
                }

                override fun onPause() {
                    pauseOnlyCount++
                }

                override fun onPlayPause() {
                    playPauseCount++
                }

                override fun onStop() = Unit

                override fun onSkipToNext() = Unit

                override fun onSkipToPrevious() = Unit
            },
        )
        manager.setProjectionActive(connectingPhase = false)

        // Simulate two consecutive steering-wheel PLAY_PAUSE presses (DOWN + UP each)
        assertTrue(manager.handleMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertTrue(manager.handleMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertTrue(manager.handleMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))
        assertTrue(manager.handleMediaButtonEvent(KeyEvent(KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE)))

        // Both presses must dispatch native PLAY_PAUSE toggle, never stuck on PAUSE
        assertEquals(2, playPauseCount)
        assertEquals(0, pauseOnlyCount)
        assertEquals(0, playOnlyCount)

        // Explicit PLAY / PAUSE buttons still map to their dedicated callbacks
        assertTrue(manager.handleMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE)))
        assertTrue(manager.handleMediaButtonEvent(KeyEvent(KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY)))
        assertEquals(1, pauseOnlyCount)
        assertEquals(1, playOnlyCount)
        manager.release()
    }

    @Test
    fun initSequenceAlwaysEmitsMicAndAudioTransferBeforeWifiEnableWithoutDuplicates() {
        val modes =
            listOf(
                "MINIMAL_ONLY" to emptySet(),
                "MINIMAL_PLUS_CHANGES" to setOf(MessageSerializer.ConfigKey.MIC_SOURCE, MessageSerializer.ConfigKey.AUDIO_SOURCE),
                "FULL" to emptySet(),
            )
        val expectedCarMic = MessageSerializer.serializeCommand(CommandMapping.MIC)
        val expectedAdapterAudio = MessageSerializer.serializeCommand(CommandMapping.AUDIO_TRANSFER_OFF)
        val expectedWifiEnable = MessageSerializer.serializeCommand(CommandMapping.WIFI_ENABLE)

        for ((mode, pending) in modes) {
            val frames =
                MessageSerializer.generateInitSequence(
                    config = AdapterConfig(micType = "os", audioTransferMode = false),
                    initMode = mode,
                    pendingChanges = pending,
                )
            val micIndices = frames.mapIndexedNotNull { idx, bytes -> if (bytes.contentEquals(expectedCarMic)) idx else null }
            val audioIndices = frames.mapIndexedNotNull { idx, bytes -> if (bytes.contentEquals(expectedAdapterAudio)) idx else null }
            val wifiEnableIdx = frames.indexOfLast { it.contentEquals(expectedWifiEnable) }

            assertEquals("Expected exactly 1 MIC command in $mode", 1, micIndices.size)
            assertEquals("Expected exactly 1 AUDIO_TRANSFER_OFF command in $mode", 1, audioIndices.size)
            assertEquals("WIFI_ENABLE must remain final init message in $mode", frames.lastIndex, wifiEnableIdx)
            assertTrue("MIC must precede WIFI_ENABLE in $mode", micIndices.first() < wifiEnableIdx)
            assertTrue("AUDIO_TRANSFER_OFF must precede WIFI_ENABLE in $mode", audioIndices.first() < wifiEnableIdx)
        }

        // Box mic + Bluetooth audio path also respected in MINIMAL_ONLY
        val btFrames =
            MessageSerializer.generateInitSequence(
                config = AdapterConfig(micType = "box", audioTransferMode = true),
                initMode = "MINIMAL_ONLY",
            )
        val expectedBoxMic = MessageSerializer.serializeCommand(CommandMapping.BOX_MIC)
        val expectedBtAudio = MessageSerializer.serializeCommand(CommandMapping.AUDIO_TRANSFER_ON)
        assertEquals(1, btFrames.count { it.contentEquals(expectedBoxMic) })
        assertEquals(1, btFrames.count { it.contentEquals(expectedBtAudio) })
    }

    @Test
    fun adapterWifiNameRejectsPairedPhoneNames() {
        val paired = listOf("OnePlus Open", "Sarah's iPhone")
        assertFalse(CarlinkManager.shouldAcceptAdapterWifiName("OnePlus Open", paired))
        assertFalse(CarlinkManager.shouldAcceptAdapterWifiName("OnePlusOpen", paired))
        assertFalse(CarlinkManager.shouldAcceptAdapterWifiName("oneplusopen", paired))
        assertFalse(CarlinkManager.shouldAcceptAdapterWifiName("SarahsiPhone", paired))
        assertFalse(CarlinkManager.shouldAcceptAdapterWifiName("   ", paired))
        assertTrue(CarlinkManager.shouldAcceptAdapterWifiName("AutoKit", paired))
        assertTrue(CarlinkManager.shouldAcceptAdapterWifiName("RelayBox-5G", paired))
    }

    @Test
    fun relayPreferencesPersistsBootDelaysAndFallbackAssistant() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        val prefs = RelayPreferences.getInstance(context)
        prefs.resetAllToDefaults()

        for (sec in listOf(0, 1, 3, 5, 8)) {
            prefs.setBootDelaySeconds(sec)
            assertEquals(sec, prefs.current.bootDelaySeconds)
        }
        prefs.setBootDelaySeconds(99)
        assertEquals(5, prefs.current.bootDelaySeconds)

        prefs.setBackgroundVoiceMode(BackgroundVoiceMode.NONE)
        assertEquals(BackgroundVoiceMode.NONE, prefs.current.backgroundVoiceMode)

        prefs.setFallbackAssistant("com.google.android.apps.bard", "Gemini")
        assertEquals(BackgroundVoiceMode.ASSISTANT_APP, prefs.current.backgroundVoiceMode)
        assertEquals("com.google.android.apps.bard", prefs.current.fallbackAssistantPackage)
        assertEquals("Gemini", prefs.current.fallbackAssistantLabel)

        prefs.resetAllToDefaults()
    }

    @Test
    fun fallbackAssistantPreventsSelfLoopAndTracksForegroundState() {
        val context = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertFalse(FallbackAssistantResolver.launchAssistant(context, context.packageName))
        assertFalse(FallbackAssistantResolver.launchAssistant(context, ""))

        RelayAutomation.resetForegroundForTest()
        assertFalse(RelayAutomation.isRelayInForeground(nowElapsedMs = 10_000L))

        RelayAutomation.onMainActivityStarted()
        assertTrue(RelayAutomation.isRelayInForeground(nowElapsedMs = 10_000L))

        RelayAutomation.onMainActivityStopped()
        // Immediately after stop (within 350ms translucent handoff window) -> still foreground
        val nowAfterStop = android.os.SystemClock.elapsedRealtime()
        assertTrue(RelayAutomation.isRelayInForeground(nowElapsedMs = nowAfterStop + 100L))
        // Well after stop (>350ms) -> background
        assertFalse(RelayAutomation.isRelayInForeground(nowElapsedMs = nowAfterStop + 1_000L))

        val prefs = RelayPreferences.getInstance(context)
        prefs.resetAllToDefaults()
        prefs.setBackgroundVoiceMode(BackgroundVoiceMode.NONE)
        RelayAutomation.resetForegroundForTest()
        assertFalse(RelayAutomation.triggerVoiceAssistant(context, fromSystemAssist = true))
        prefs.resetAllToDefaults()
    }

    @Test
    fun wifiChannelOptionsFilterBoxChannelListAndExcludeDfs() {
        val reported = WiFiChannelConfig.parseChannelList("1,2,3,4,5,6,7,36,40,44,52,100,149,157,161")
        assertEquals(
            listOf(0, 36, 40, 44, 149, 157, 161),
            WiFiChannelConfig.optionsForBand(WiFiBandConfig.BAND_5GHZ, reported),
        )
        assertEquals(
            listOf(0, 1, 6),
            WiFiChannelConfig.optionsForBand(WiFiBandConfig.BAND_24GHZ, reported),
        )
        assertEquals("Default", WiFiChannelConfig.labelFor(WiFiChannelConfig.DEFAULT_CHANNEL))
        assertEquals("149", WiFiChannelConfig.labelFor(149))

        // Offline fallback when box has not reported ChannelList yet
        assertEquals(
            listOf(0, 36, 40, 44, 149, 157, 161),
            WiFiChannelConfig.optionsForBand(WiFiBandConfig.BAND_5GHZ, emptyList()),
        )
        assertEquals(
            listOf(0, 1, 6),
            WiFiChannelConfig.optionsForBand(WiFiBandConfig.BAND_24GHZ, emptyList()),
        )
    }

    @Test
    fun boxSettingsOmitsWifiChannelOnDefaultAndGuardsBandMismatch() {
        fun parseBoxSettingsJson(frame: ByteArray): JSONObject {
            val header = MessageParser.parseHeader(frame.copyOfRange(0, HEADER_SIZE))
            assertEquals(MessageType.BOX_SETTINGS, header.type)
            val jsonStr = String(frame, HEADER_SIZE, header.length, Charsets.US_ASCII)
            return JSONObject(jsonStr)
        }

        // Default (0) omits WiFiChannel so adapter keeps its own channel
        val defaultJson = parseBoxSettingsJson(MessageSerializer.serializeBoxSettings(AdapterConfig(wifiType = "5ghz", wifiChannel = 0)))
        assertFalse("Default should omit WiFiChannel", defaultJson.has("WiFiChannel"))

        // Explicit 5 GHz channel 149 is emitted
        val ch149Json = parseBoxSettingsJson(MessageSerializer.serializeBoxSettings(AdapterConfig(wifiType = "5ghz", wifiChannel = 149)))
        assertEquals(149, ch149Json.getInt("WiFiChannel"))

        // Explicit 2.4 GHz channel 6 is emitted
        val ch6Json = parseBoxSettingsJson(MessageSerializer.serializeBoxSettings(AdapterConfig(wifiType = "24ghz", wifiChannel = 6)))
        assertEquals(6, ch6Json.getInt("WiFiChannel"))

        // Band mismatch guard: 2.4 GHz with a 5 GHz channel (36) must NOT emit WiFiChannel
        val mismatchJson = parseBoxSettingsJson(MessageSerializer.serializeBoxSettings(AdapterConfig(wifiType = "24ghz", wifiChannel = 36)))
        assertFalse("2.4 GHz must not send 5 GHz WiFiChannel", mismatchJson.has("WiFiChannel"))

        // Band switch + explicit channel in MINIMAL_PLUS_CHANGES sends BoxSettings AFTER WIFI_5G
        val frames =
            MessageSerializer.generateInitSequence(
                config = AdapterConfig(wifiType = "5ghz", wifiChannel = 157),
                initMode = "MINIMAL_PLUS_CHANGES",
                pendingChanges = setOf(MessageSerializer.ConfigKey.WIFI_BAND, MessageSerializer.ConfigKey.WIFI_CHANNEL),
            )
        val wifi5gIdx = frames.indexOfFirst { it.contentEquals(MessageSerializer.serializeCommand(CommandMapping.WIFI_5G)) }
        val lastBoxSettingsIdx =
            frames.indexOfLast {
                it.size >= HEADER_SIZE && MessageParser.parseHeader(it.copyOfRange(0, HEADER_SIZE)).type == MessageType.BOX_SETTINGS
            }
        val wifiEnableIdx = frames.indexOfLast { it.contentEquals(MessageSerializer.serializeCommand(CommandMapping.WIFI_ENABLE)) }
        assertTrue("WIFI_5G should be present", wifi5gIdx >= 0)
        assertTrue("BoxSettings should be resent after WIFI_5G", lastBoxSettingsIdx > wifi5gIdx)
        assertEquals("WIFI_ENABLE must stay last", frames.lastIndex, wifiEnableIdx)
    }

    @Test
    fun adapterConfigPreferenceResetsIncompatibleChannelOnBandSwitch() =
        runBlocking {
            val context = ApplicationProvider.getApplicationContext<android.content.Context>()
            val adapterPref = AdapterConfigPreference.getInstance(context)
            adapterPref.resetToDefaults()

            assertEquals(WiFiChannelConfig.DEFAULT_CHANNEL, adapterPref.getWifiChannelSync())
            adapterPref.setWifiBand(WiFiBandConfig.BAND_5GHZ)
            adapterPref.setWifiChannel(149)
            assertEquals(149, adapterPref.getWifiChannelSync())

            // Switching to 2.4 GHz automatically resets incompatible 5 GHz channel back to Default (0)
            adapterPref.setWifiBand(WiFiBandConfig.BAND_24GHZ)
            assertEquals(WiFiBandConfig.BAND_24GHZ, adapterPref.getWifiBandSync())
            assertEquals(WiFiChannelConfig.DEFAULT_CHANNEL, adapterPref.getWifiChannelSync())

            adapterPref.setWifiChannel(6)
            assertEquals(6, adapterPref.getWifiChannelSync())
            adapterPref.setWifiBand(WiFiBandConfig.BAND_5GHZ)
            assertEquals(WiFiChannelConfig.DEFAULT_CHANNEL, adapterPref.getWifiChannelSync())

            adapterPref.resetToDefaults()
        }
}
