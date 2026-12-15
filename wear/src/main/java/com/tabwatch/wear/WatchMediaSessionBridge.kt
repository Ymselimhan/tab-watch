package com.tabwatch.wear

import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.tabwatch.protocol.TabletState

class WatchMediaSessionBridge(private val context: Context) {

    private val mainHandler = Handler(Looper.getMainLooper())
    private var mediaSession: MediaSession? = null
    private var volumeProvider: VolumeProvider? = null
    private var lastVolume: Int = -1
    private var lastSignature: String = ""
    @Volatile
    private var released = false

    fun ensureInitialized() {
        if (released || mediaSession != null) return
        mainHandler.post {
            if (released || mediaSession != null) return@post
            val sessionInfo = Bundle().apply {
                putString("BRIDGED_SESSION_PACKAGE_NAME", context.packageName)
                putString("BRIDGED_SESSION_APP_LABEL", "Tablet Medya")
            }
            val session = MediaSession(context, "TabWatchUnifiedMedia", sessionInfo)
            session.setExtras(sessionInfo)
            val mediaHubIntent = Intent("com.google.android.wearable.action.MEDIA_CONTROLS").apply {
                setClassName("com.mediahub.wear", "com.mediahub.wear.MainActivity")
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP)
            }
            val targetIntent = if (context.packageManager.resolveActivity(mediaHubIntent, 0) != null) {
                mediaHubIntent
            } else {
                Intent(context, MainActivity::class.java)
            }
            val pi = PendingIntent.getActivity(
                context,
                0,
                targetIntent,
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            session.setSessionActivity(pi)
            session.setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "media_play_pause")
                }

                override fun onPause() {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "media_play_pause")
                }

                override fun onSkipToNext() {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "media_next")
                }

                override fun onSkipToPrevious() {
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "media_prev")
                }

                override fun onCustomAction(action: String, extras: Bundle?) {
                    when (action) {
                        "TABLET_PLAY_PAUSE" -> WatchBleClientService.sendCommand(context, "media_play_pause")
                        "TABLET_NEXT" -> WatchBleClientService.sendCommand(context, "media_next")
                        "TABLET_PREV" -> WatchBleClientService.sendCommand(context, "media_prev")
                        "TABLET_SET_VOLUME" -> {
                            val vol = (extras?.getInt("volume", 50) ?: 50).coerceIn(0, 100)
                            volumeProvider?.currentVolume = vol
                            WatchRepository.updateTabletState(WatchRepository.tabletState.value.copy(volumePercent = vol))
                            WatchBleClientService.sendCommand(context, "set_volume", value = vol)
                            WatchBleClientService.refreshMediaNow()
                        }
                        "TABLET_STEP_VOLUME" -> {
                            val delta = extras?.getInt("delta", 0) ?: 0
                            if (delta != 0) {
                                val cur = WatchRepository.tabletState.value.volumePercent
                                val next = (cur + delta).coerceIn(0, 100)
                                volumeProvider?.currentVolume = next
                                WatchRepository.updateTabletState(WatchRepository.tabletState.value.copy(volumePercent = next))
                                WatchBleClientService.sendCommand(context, "step_volume", value = delta)
                                WatchBleClientService.refreshMediaNow()
                            }
                        }
                    }
                }
            }, mainHandler)

            val vp = object : VolumeProvider(VOLUME_CONTROL_ABSOLUTE, 100, 50) {
                override fun onSetVolumeTo(volume: Int) {
                    val clamped = volume.coerceIn(0, 100)
                    currentVolume = clamped
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "set_volume", value = clamped)
                }

                override fun onAdjustVolume(direction: Int) {
                    if (direction == 0) return
                    val step = if (direction > 0) 6 else -6
                    val next = (currentVolume + step).coerceIn(0, 100)
                    currentVolume = next
                    vibrateWatchTick(context)
                    WatchBleClientService.sendCommand(context, "step_volume", value = step)
                }
            }
            session.setPlaybackToRemote(vp)
            mediaSession = session
            volumeProvider = vp
        }
    }

    fun updateFromState(state: TabletState, nowBarEnabled: Boolean) {
        if (released) return
        ensureInitialized()
        mainHandler.post {
            if (released) return@post
            val session = mediaSession ?: return@post
            val vp = volumeProvider

            val targetVol = state.volumePercent.coerceIn(0, 100)
            if (vp != null && targetVol != lastVolume) {
                lastVolume = targetVol
                vp.currentVolume = targetVol
            }

            if (!nowBarEnabled) {
                if (session.isActive) session.isActive = false
                lastSignature = ""
                return@post
            }

            val title = if (state.mediaTitle.isNotBlank()) {
                "Tablet • ${state.mediaTitle}"
            } else {
                "Tablet • Ses %${state.volumePercent}"
            }
            val artist = when {
                state.mediaArtist.isNotBlank() && state.mediaApp.isNotBlank() ->
                    "${state.mediaArtist} • ${state.mediaApp}"
                state.mediaArtist.isNotBlank() -> "${state.mediaArtist} (Tablet)"
                state.mediaApp.isNotBlank() -> "${state.mediaApp} (Tablet)"
                else -> "Tab S10 Lite (%${state.batteryLevel})"
            }
            val album = "Tab S10 Lite"
            val isPlaying = state.mediaPlaying

            val sig = "$title|$artist|$album|$isPlaying|${state.mediaTitle}|${state.mediaArtist}|${state.mediaPlaying}|${state.volumePercent}|${state.batteryLevel}"
            if (sig == lastSignature && session.isActive) {
                return@post
            }
            lastSignature = sig

            val meta = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, artist)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, album)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, artist)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, 0L)
                .build()
            session.setMetadata(meta)
            session.setExtras(
                Bundle().apply {
                    putString("BRIDGED_SESSION_PACKAGE_NAME", context.packageName)
                    putString("BRIDGED_SESSION_APP_LABEL", "Tablet Medya")
                    putString("tablet_title", state.mediaTitle)
                    putString("tablet_artist", state.mediaArtist)
                    putString("tablet_app", state.mediaApp)
                    putBoolean("tablet_playing", state.mediaPlaying)
                    putInt("tablet_volume", state.volumePercent.coerceIn(0, 100))
                    putInt("tablet_battery", state.batteryLevel)
                }
            )

            val pbState = if (isPlaying) PlaybackState.STATE_PLAYING else PlaybackState.STATE_PAUSED
            val actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_SKIP_TO_NEXT or
                PlaybackState.ACTION_SKIP_TO_PREVIOUS

            session.setPlaybackState(
                PlaybackState.Builder()
                    .setActions(actions)
                    .setState(pbState, 0L, 1.0f)
                    .build()
            )
            if (!session.isActive) {
                session.isActive = true
            }
        }
    }

    fun release() {
        released = true
        mainHandler.post {
            runCatching {
                mediaSession?.isActive = false
                mediaSession?.release()
            }
            mediaSession = null
            volumeProvider = null
        }
    }
}
