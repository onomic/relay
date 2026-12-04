package com.carlink.media

import android.content.Context
import android.content.Intent
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.view.KeyEvent
import com.carlink.util.LogCallback

/**
 * Lightweight built-in Android platform [MediaSession] for steering-wheel media key routing
 * (Play/Pause, Next, Prev, Fast-Forward, Rewind).
 *
 * Replaces the heavy Media3 MediaLibraryService + UsbAdapterPlayer + AlbumArtCache stack
 * with zero external dependencies while preserving FYT 7862 steering-wheel media controls
 * and custom Fast-Forward/Rewind voice-assistant triggers.
 */
class MediaSessionManager(
    private val context: Context,
    private val logCallback: LogCallback,
) {
    interface MediaControlCallback {
        fun onPlay()

        fun onPause()

        fun onPlayPause() {
            onPlay()
        }

        fun onStop()

        fun onSkipToNext()

        fun onSkipToPrevious()

        fun onFastForward() {}

        fun onRewind() {}

        /** Raw media button keycode hook (ACTION_DOWN only). Return true if consumed. */
        fun onMediaKeyDown(keyCode: Int): Boolean = false
    }

    private var mediaSession: MediaSession? = null
    private val sessionLock = Any()

    @Volatile
    private var mediaControlCallback: MediaControlCallback? = null

    private var lastPlayingState: Boolean? = null

    fun initialize() {
        synchronized(sessionLock) {
            if (mediaSession != null) return
            try {
                val session =
                    MediaSession(context.applicationContext, "RelayMediaSession").apply {
                        setCallback(
                            object : MediaSession.Callback() {
                                override fun onMediaButtonEvent(mediaButtonIntent: Intent): Boolean {
                                    val event =
                                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                            mediaButtonIntent.getParcelableExtra(
                                                Intent.EXTRA_KEY_EVENT,
                                                KeyEvent::class.java,
                                            )
                                        } else {
                                            @Suppress("DEPRECATION")
                                            mediaButtonIntent.getParcelableExtra(Intent.EXTRA_KEY_EVENT)
                                        }
                                    if (event != null && handleMediaButtonEvent(event)) {
                                        return true
                                    }
                                    return super.onMediaButtonEvent(mediaButtonIntent)
                                }

                                override fun onPlay() {
                                    updatePlaybackState(true)
                                    mediaControlCallback?.onPlay()
                                }

                                override fun onPause() {
                                    updatePlaybackState(false)
                                    mediaControlCallback?.onPause()
                                }

                                override fun onStop() {
                                    updatePlaybackState(false)
                                    mediaControlCallback?.onStop()
                                }

                                override fun onSkipToNext() {
                                    mediaControlCallback?.onSkipToNext()
                                }

                                override fun onSkipToPrevious() {
                                    mediaControlCallback?.onSkipToPrevious()
                                }

                                override fun onFastForward() {
                                    mediaControlCallback?.onFastForward()
                                }

                                override fun onRewind() {
                                    mediaControlCallback?.onRewind()
                                }
                            },
                        )
                        setPlaybackState(buildPlaybackState(PlaybackState.STATE_PAUSED))
                    }
                mediaSession = session
                logCallback.log("MEDIA_SESSION", "Lightweight platform MediaSession initialized")
            } catch (e: Exception) {
                logCallback.log("MEDIA_SESSION", "Failed to initialize MediaSession: ${e.message}")
            }
        }
    }

    fun setMediaControlCallback(callback: MediaControlCallback?) {
        mediaControlCallback = callback
    }

    internal fun handleMediaButtonEvent(event: KeyEvent): Boolean {
        val isInitialDown = event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0
        if (isInitialDown && mediaControlCallback?.onMediaKeyDown(event.keyCode) == true) {
            return true
        }
        return when (event.keyCode) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_HEADSETHOOK,
            -> {
                // Intercept directly instead of falling through to MediaSession.Callback.onMediaButtonEvent,
                // which maps PLAY_PAUSE using Android's cached PlaybackState and gets stuck sending PAUSE
                // repeatedly when Android Auto omits play status from MEDIA_DATA.
                if (isInitialDown) {
                    val nextPlaying = !(lastPlayingState ?: true)
                    updatePlaybackState(nextPlaying)
                    mediaControlCallback?.onPlayPause()
                }
                true
            }

            KeyEvent.KEYCODE_MEDIA_PLAY -> {
                if (isInitialDown) {
                    updatePlaybackState(true)
                    mediaControlCallback?.onPlay()
                }
                true
            }

            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (isInitialDown) {
                    updatePlaybackState(false)
                    mediaControlCallback?.onPause()
                }
                true
            }

            else -> false
        }
    }

    fun setProjectionActive(connectingPhase: Boolean = false) {
        synchronized(sessionLock) {
            val session = mediaSession ?: return
            lastPlayingState = if (connectingPhase) null else true
            val state = if (connectingPhase) PlaybackState.STATE_BUFFERING else PlaybackState.STATE_PLAYING
            session.setPlaybackState(buildPlaybackState(state))
            if (!session.isActive) {
                session.isActive = true
            }
        }
    }

    fun setInactive() {
        synchronized(sessionLock) {
            val session = mediaSession ?: return
            lastPlayingState = null
            session.setPlaybackState(buildPlaybackState(PlaybackState.STATE_STOPPED))
            if (session.isActive) {
                session.isActive = false
            }
        }
    }

    fun updatePlaybackState(playing: Boolean) {
        synchronized(sessionLock) {
            if (lastPlayingState == playing) return
            lastPlayingState = playing
            val session = mediaSession ?: return
            val state = if (playing) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
            session.setPlaybackState(buildPlaybackState(state))
            if (!session.isActive) {
                session.isActive = true
            }
        }
    }

    fun release() {
        synchronized(sessionLock) {
            mediaControlCallback = null
            lastPlayingState = null
            try {
                mediaSession?.isActive = false
                mediaSession?.release()
            } catch (_: Exception) {
            }
            mediaSession = null
        }
    }

    private fun buildPlaybackState(state: Int): PlaybackState =
        PlaybackState
            .Builder()
            .setActions(SUPPORTED_ACTIONS)
            .setState(state, PlaybackState.PLAYBACK_POSITION_UNKNOWN, if (state == PlaybackState.STATE_PLAYING) 1f else 0f)
            .build()

    companion object {
        private const val SUPPORTED_ACTIONS =
            PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS or
                PlaybackState.ACTION_FAST_FORWARD or
                PlaybackState.ACTION_REWIND
    }
}
