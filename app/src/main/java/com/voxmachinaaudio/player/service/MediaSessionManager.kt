/*
 * Vox Machina
 * Copyright (C) 2026 MagosVox
 *
 * This file is part of Vox Machina. Vox Machina is free software: you can
 * redistribute it and/or modify it under the terms of the GNU General
 * Public License, version 3 only, as published by the Free Software
 * Foundation, with the additional terms and the additional permission in
 * ADDITIONAL-TERMS.md.
 *
 * Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
 * warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * SPDX-License-Identifier: GPL-3.0-only
 */

package com.voxmachinaaudio.player.service

import android.content.Context
import android.graphics.Bitmap
import android.media.AudioAttributes
import android.media.MediaMetadata
import android.media.VolumeProvider
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.support.v4.media.session.MediaSessionCompat
import android.util.Log
import androidx.annotation.RequiresApi

/**
 * Manages the framework [MediaSession] for lockscreen controls, notification integration,
 * and volume routing (Contained Heresy).
 *
 * Uses framework APIs (not compat) for reliable volume routing on Android 16+.
 * Compat token bridge for [NotificationCompat.MediaStyle] notification integration.
 *
 * Android-edge adapter. Transport callbacks route to engine via lambdas.
 */
class MediaSessionManager(
    private val context: Context,
    private val onPlay: () -> Unit,
    private val onPause: () -> Unit,
    private val onStop: () -> Unit,
    private val onSkipNext: () -> Unit,
    private val onSkipPrevious: () -> Unit,
    private val onSeekTo: (Long) -> Unit,
) {

    companion object {
        private const val TAG = "MediaSessionMgr"
    }

    private var mediaSession: MediaSession? = null
    // Cached compat token. The framework MediaSession.sessionToken is stable for the
    // session's lifetime, so the compat wrapper must be minted once and reused.
    // Re-wrapping per notification rebuild caused a BinderProxy double-decStrong UAF
    // crash on Xiaomi/MIUI-derived ROMs (LineageOS 23.2 on ginkgo, fault in
    // ReferenceQueueDaemon -> BinderProxy_destroy -> RefBase::decStrong).
    private var compatToken: MediaSessionCompat.Token? = null

    // Reference to the installed absolute-mode
    // VolumeProvider, hoisted out of setPlaybackToRemote's local scope so the engine's
    // live hvcVolumeDbFlow can reconcile the Android system volume panel from OUTSIDE the
    // provider's own callbacks (the write-back channel). Reassigned on every
    // (re-)install and nulled on setPlaybackToLocal/release. [updateRemoteVolume] always
    // reads this field freshly — never a closure-captured provider — so a call arriving
    // just after a re-install targets the CURRENT provider, not a detached one.
    private var volumeProvider: VolumeProvider? = null

    @Suppress("DEPRECATION")
    fun initialize() {
        if (mediaSession != null) {
            Log.w(TAG, "initialize() called while session already active — releasing prior session")
            release()
        }
        val session = MediaSession(context, "VoxMachina").apply {
            setFlags(
                MediaSession.FLAG_HANDLES_MEDIA_BUTTONS or
                    MediaSession.FLAG_HANDLES_TRANSPORT_CONTROLS
            )
            setCallback(object : MediaSession.Callback() {
                override fun onPlay() {
                    Log.i(TAG, "MediaSession: onPlay")
                    this@MediaSessionManager.onPlay()
                }
                override fun onPause() {
                    Log.i(TAG, "MediaSession: onPause")
                    this@MediaSessionManager.onPause()
                }
                override fun onStop() {
                    Log.i(TAG, "MediaSession: onStop")
                    this@MediaSessionManager.onStop()
                }
                override fun onSkipToNext() {
                    Log.i(TAG, "MediaSession: onSkipToNext")
                    this@MediaSessionManager.onSkipNext()
                }
                override fun onSkipToPrevious() {
                    Log.i(TAG, "MediaSession: onSkipToPrevious")
                    this@MediaSessionManager.onSkipPrevious()
                }
                override fun onSeekTo(pos: Long) {
                    Log.i(TAG, "MediaSession: onSeekTo($pos ms)")
                    this@MediaSessionManager.onSeekTo(pos)
                }
            })
            isActive = true
        }
        mediaSession = session
        compatToken = MediaSessionCompat.Token.fromToken(session.sessionToken)
        Log.i(TAG, "MediaSession initialized (framework)")
    }

    /**
     * Update the published playback state.
     *
     * @param playing True if actively streaming, false if paused.
     * @param positionMs Current position in milliseconds.
     * @param durationMs Total duration in milliseconds (-1 if unknown).
     */
    fun updatePlaybackState(playing: Boolean, positionMs: Long, durationMs: Long) {
        val state = if (playing) PlaybackState.STATE_PLAYING
            else PlaybackState.STATE_PAUSED

        val actions = PlaybackState.ACTION_PLAY or
            PlaybackState.ACTION_PAUSE or
            PlaybackState.ACTION_STOP or
            PlaybackState.ACTION_SKIP_TO_NEXT or
            PlaybackState.ACTION_SKIP_TO_PREVIOUS or
            PlaybackState.ACTION_SEEK_TO

        val stateBuilder = PlaybackState.Builder()
            .setActions(actions)
            .setState(state, positionMs, if (playing) 1.0f else 0.0f)

        mediaSession?.setPlaybackState(stateBuilder.build())
    }

    /**
     * Update the published metadata (track info for lockscreen/notification).
     */
    fun updateMetadata(title: String?, artist: String?, albumArt: Bitmap?, durationMs: Long = -1L) {
        val builder = MediaMetadata.Builder()
        title?.let { builder.putString(MediaMetadata.METADATA_KEY_TITLE, it) }
        artist?.let { builder.putString(MediaMetadata.METADATA_KEY_ARTIST, it) }
        albumArt?.let { builder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, it) }
        if (durationMs > 0) builder.putLong(MediaMetadata.METADATA_KEY_DURATION, durationMs)
        mediaSession?.setMetadata(builder.build())
    }

    /**
     * Get a compat-wrapped session token for [NotificationCompat.MediaStyle] integration.
     *
     * The notification layer uses AndroidX NotificationCompat which expects a compat token.
     * This bridges the framework session token for that purpose.
     */
    fun getSessionToken(): MediaSessionCompat.Token? = compatToken

    /** Set remote volume control via framework VolumeProvider (Contained Heresy).
     * @param onAdjustVolume receives direction (-1/+1), returns the new volume level for UI sync. */
    fun setPlaybackToRemote(maxVolume: Int, currentVolume: Int,
                            onSetVolumeTo: (Int) -> Unit, onAdjustVolume: (Int) -> Int) {
        val provider = object : VolumeProvider(
            VOLUME_CONTROL_ABSOLUTE, maxVolume, currentVolume
        ) {
            override fun onSetVolumeTo(volume: Int) {
                onSetVolumeTo(volume)
                setCurrentVolume(volume)
            }
            override fun onAdjustVolume(direction: Int) {
                val newVolume = onAdjustVolume(direction)
                setCurrentVolume(newVolume)
            }
        }
        // Ordering: publish the field BEFORE attaching to the session, so a
        // concurrent updateRemoteVolume during a re-install lands on the new (correctly
        // seeded) provider rather than the outgoing one.
        volumeProvider = provider
        mediaSession?.setPlaybackToRemote(provider)
    }

    /**
     * Push a corrected absolute volume onto the installed [VolumeProvider] from OUTSIDE its
     * own callbacks — the write-back channel.
     *
     * The engine's live `hvcVolumeDbFlow` is the SOLE authority for the HVC system-panel
     * value: both a physical rocker press and an in-app slider drag mutate that flow, and a
     * `serviceScope` collector projects the new dB to a step index and calls this method to
     * reconcile the Android volume panel. Without this channel the in-app slider could never
     * update the panel (the provider's callbacks only fire for hardware-key events).
     *
     * Reads [volumeProvider] freshly on every call (never a closure-captured reference), so a
     * call arriving just after a granularity-driven re-install targets the current provider.
     * No-op when no remote provider is installed (DVC-local or no-DAC state).
     *
     * `setCurrentVolume` is idempotent and does not re-enter `onAdjustVolume`, so the
     * collector and the rocker-return path writing the same projected index cannot loop.
     */
    fun updateRemoteVolume(currentVolume: Int) {
        volumeProvider?.setCurrentVolume(currentVolume)
    }

    /**
     * True iff a remote [VolumeProvider] is currently the installed routing (i.e. the last
     * routing call was [setPlaybackToRemote], not [setPlaybackToLocal]/[release]).
     *
     * This field IS the single source of truth for "is a remote provider installed" — it is
     * nulled at EVERY teardown site ([setPlaybackToLocal], [release]) including the direct
     * source-flip calls in PlaybackService.acquireHeretical/acquireUsb. PlaybackService's HVC
     * collectors gate on this (plus the live HVC-only cohort check) rather than a separately
     * latched Service-side flag, so no drift is possible on a software Usb↔Heretical flip.
     */
    fun isRemoteVolumeActive(): Boolean = volumeProvider != null

    /** Set local volume control (default — system handles volume).
     * Accepts stream type for API compatibility; internally builds AudioAttributes.
     *
     * The built AudioAttributes
     * declare SPATIALIZATION_BEHAVIOR_NEVER on API 32+ to suppress the framework
     * spatializer's engagement on Vox's media stream. Mic-bearing USB headset
     * cohort otherwise triggers recurring 30-32s spatializer-eligibility
     * re-evaluation that drives a framework-side shadow AudioTrack and disrupts
     * native USB ISO delivery.
     *
     * Set ONLY the behavioral directive; never call
     * setIsContentSpatialized(true) — that content-claim flag crashed Samsung
     * audioserver on first playback (the lie about content layout met a
     * code path that assumed multichannel; segfault). Behavior directive is
     * wrapped in @RequiresApi(S_V2) nested helper so ART defers verification.
     *
     * USAGE_MEDIA + CONTENT_TYPE_MUSIC remain unchanged — required for
     * lockscreen "Now Playing" classification, media-key routing, and
     * STREAM_MUSIC volume-key targeting. Same approach as
     * DaemonAudioAttributes' framework-quiet posture, applied to the MediaSession
     * policy seam. */
    @Suppress("UNUSED_PARAMETER")
    fun setPlaybackToLocal(streamType: Int) {
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .also {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S_V2) {
                    SpatializerNeverHelper.applyTo(it)
                }
            }
            .build()
        volumeProvider = null  // leaving remote mode — drop the write-back target.
        mediaSession?.setPlaybackToLocal(attrs)
    }

    /** Release the MediaSession. Call in service onDestroy. */
    fun release() {
        mediaSession?.isActive = false
        mediaSession?.release()
        mediaSession = null
        compatToken = null
        volumeProvider = null
        Log.i(TAG, "MediaSession released")
    }

    /**
     * API-32-only spatializer suppression helper. Nested + private so ART
     * defers verification of the `setSpatializationBehavior` reference until
     * the helper is first touched — which is gated by the SDK_INT check
     * at the call site. Devices below API 32 never load this object and
     * therefore never resolve the API-32 symbol.
     */
    @RequiresApi(Build.VERSION_CODES.S_V2)
    private object SpatializerNeverHelper {
        fun applyTo(builder: AudioAttributes.Builder) {
            builder.setSpatializationBehavior(
                AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER
            )
        }
    }
}
