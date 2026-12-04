package com.carlink.relay

import android.app.Activity
import android.os.Bundle

/**
 * Invisible voice-assistant bridge Activity.
 *
 * Map the FYT UIS7862 steering-wheel Voice button (or Android Default Digital Assistant)
 * to "Relay Voice Assistant". Pressing the steering-wheel button immediately forwards a
 * Siri / Google Assistant command (CommandMapping.SIRI) over USB to the active Android Auto
 * or CarPlay session without disrupting projection video.
 */
class RelayVoiceActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        RelayAutomation.triggerVoiceAssistant(applicationContext, fromSystemAssist = true)
        finish()
    }
}
