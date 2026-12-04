# Relay (`com.relay.drive`)

Custom Android 11 host application for the **CarlinKit CPC200-CCPA** wireless Android Auto & CarPlay dongle, tailored for portrait **FYT Unisoc UIS7862** aftermarket head units (`768×820` usable viewport, e.g., 2014 Subaru Outback Tesla-style unit).

Forked from [`lvalen91/Carlink`](https://github.com/lvalen91/Carlink) and packaged independently (`com.relay.drive`) so it installs side-by-side alongside official **AutoKit** (`cn.manstep.phonemirrorBox`) and stock Carlink without conflicts.

---

## Key Changes & Features

### 1. Tuned FYT UIS7862 / Android 11 Baseline
* **Out-of-the-box defaults:** `768×820` portrait viewport, **Hide Top Bar** (`STATUS_BAR_HIDDEN` — preserves permanent FYT bottom dock), **30 FPS**, **720p** max Android Auto tier, **XS (140 DPI)** display density, **300 ms** media delay, **5 GHz** dongle Wi-Fi, **Adapter (Box)** USB audio, **Car Mic**, **Strong** USB charging, **Auto-Play OFF**.
* **Clean CPC200-CCPA init & safety:**
  * Preserves the dongle's existing `AutoKit` Bluetooth & Wi-Fi broadcast names by default (`overrideAdapterName = false`), with a dedicated **Rename & Reboot** option if you ever want to change them cleanly.
  * Never uploads GM CarPlay cluster binary patches (`ARMiPhoneIAP2.patched`) or shell-injection scripts (`aa_gps_fix.sh`).
  * Disables paired-device deletion in UI and `CarlinkManager.forgetDevice()` to prevent CPC200-CCPA `riddle.conf` corruption.
  * Adds 280 ms teardown settle + `drainStaleInput()` before `OPEN` for reliable reconnects after force-kills, plus 250 ms / 100 ms graceful teardown pacing.
* **Android 11 post-call / post-voice audio recovery:** Automatically clears stuck `focusDuckLevel == 0.0f` and resumes the `MEDIA` `AudioTrack` after phone calls or voice prompts end.
* **Stripped GM / AAOS hooks:** Removed `android.software.car.templates_host`, `CarAppActivity`, `CarlinkClusterService`, `NaviVideoSourceService`, `ClusterIconShimProvider`, and `com.android.automotive` manifest declarations.

### 2. Portrait Dashboard, Driver Cards & Back-Button Quick Sheet
* **Driver Cards:** Customize each paired phone with a friendly display name and one of 8 accent colors (stored locally by Bluetooth MAC). Tap any driver card at idle or mid-handshake to switch immediately.
* **Back-Button Quick Sheet:** Pressing Back during active projection opens a translucent overlay with **Switch Driver**, **Voice Assistant**, **Live Day/Night Toggle**, **Settings**, **Disconnect**, and **Resume**.
* **4-Section Grouped Settings:** *Connection & Drivers*, *Display & Appearance*, *Audio & Controls*, and *System & Maintenance* (plus an opt-in **Manual Update Checker** that stays strictly offline unless enabled and tapped, and an **Open AutoKit** handoff button for first-time pairing or box OTA firmware).

### 3. Smart Car Integrations (Zero Root)
* **Layered Headlight / Night Mode (`NightModeMonitor`):** Tracks FYT `com.syu.ms` / `com.fyt` illumination broadcasts, illumination system properties, Android `UI_MODE_NIGHT`, and a configurable `SCREEN_BRIGHTNESS` dimmer fallback — plus Sunset–Sunrise, System Theme, Always Night, Always Day, a 1.5 s post-`STREAMING` sync, and live **Test Day / Test Night** diagnostic buttons.
* **Boot / ACC-Resume Launcher (`BootReceiver`):** Optional auto-start with **3 s / 5 s / 8 s** USB settle delay.
* **Steering-Wheel Voice Assistant Bridge (`RelayVoiceActivity`):** Map your FYT steering-wheel Voice button to **Relay Voice Assistant** to wake Google Assistant / Siri over USB without leaving projection.
* **Automation Intents (`RelayCommandReceiver`):** Exported broadcast receiver for MacroDroid / Tasker:
  * `com.relay.drive.ACTION_CONNECT`
  * `com.relay.drive.ACTION_SWITCH_DRIVER` (extras: `mac` or `driver_name`)
  * `com.relay.drive.ACTION_DISCONNECT`
  * `com.relay.drive.ACTION_VOICE_ASSIST`
  * `com.relay.drive.ACTION_SET_NIGHT_MODE` (extra: `night` boolean)

---

## Building in Android Studio

1. Extract `relay.zip` and open the `relay/` folder in **Android Studio** (JDK 17+).
2. Select build variant **`sideloadDebug`** (for testing) or **`sideloadRelease`** (for daily driving).
3. Build APK: **Build → Build Bundle(s) / APK(s) → Build APK(s)** (or `./gradlew assembleSideloadDebug`).
4. Install on your FYT 7862 head unit via USB drive or Wireless ADB (`adb install -r app-sideload-debug.apk`).

### First-Run Checklist on the Head Unit
1. Pair your phones once inside official **AutoKit** (`cn.manstep.phonemirrorBox`), then turn **AutoKit → Automatic Start OFF** and force-stop AutoKit so it does not compete for USB.
2. Plug the CPC200-CCPA directly into its dedicated head-unit USB-A port (no hub).
3. Launch **Relay**, grant USB & Microphone permissions, and tap the **Edit** icon on each Driver Card to set friendly driver names and colors.
