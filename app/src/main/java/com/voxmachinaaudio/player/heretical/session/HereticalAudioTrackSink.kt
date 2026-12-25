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

// Zero engine.* or audio.* imports.
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import com.voxmachinaaudio.player.bt.BtProfile
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.RouteKind
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.native.HereticalLuminousTap
import com.voxmachinaaudio.player.heretical.native.NativeLuminousBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * AudioTrack-based sink for the heretical pipeline. Implements [HereticalSink].
 *
 * ## Charter PE1
 *
 * This file contains the AudioTrack instantiation site for the heretical pipeline.
 * `heretical/session/` is a permitted package per charter.PE1 (see
 * [AudioFlingerOutputConfinementDetector]).
 *
 * ## Design
 *
 * One [AudioTrack] instance per [HereticalStreamingSession] lifetime.
 * [AudioTrack.MODE_STREAM] with [AudioAttributes.USAGE_MEDIA] / [AudioAttributes.CONTENT_TYPE_MUSIC].
 * Buffer is sized at construction time from [HereticalAudioFormat.bufferSizeBytes].
 *
 * When [preferredDevice] is non-null, [setPreferredDevice] routes output to that endpoint
 * via AudioFlinger. When null, the sink does NOT force any device; that case is reserved for
 * tests and pre-wired callers only — production always passes a factory-resolved device or
 * rejects upstream via [HereticalSessionFactory.RejectionReason.SPEAKER_DEVICE_NOT_FOUND].
 *
 * The pragmatic speaker-floor lives in
 * [HereticalSessionFactory.create], NOT here. The factory resolves a non-null
 * [TYPE_BUILTIN_SPEAKER] device under [HereticalRouteSelection.BuiltInSpeaker], satisfying
 * charter.H0 (Vox-owned routing) at the resolution seam.
 * The sink remains a simple pin-what-the-factory-gives-me layer.
 *
 * ## Thread safety
 * All public methods may be called from the heretical session pacing thread (IO).
 * [AudioTrack] is not thread-safe internally — callers are responsible for serialization.
 * [HereticalStreamingSession] owns the serialization contract.
 */
internal class HereticalAudioTrackSink(
    private val format: HereticalAudioFormat,
    private val preferredDevice: AudioDeviceInfo?,
    /**
     * Callback invoked with the witnessed [HereticalRoute] and the device product name
     * immediately after [android.media.AudioTrack.play] (initial query) and on every
     * subsequent [android.media.AudioRouting.OnRoutingChangedListener] notification.
     *
     * The [String?] parameter carries [android.media.AudioDeviceInfo.productName] coerced via
     * [toString], or null when the device is null. Callers null-coerce to blank so the card's
     * `ifBlank { "System default" }` guard stays load-bearing (W3 sentinel winner).
     *
     * May be called from the pacing thread (initial) or from an AudioRouting
     * callback thread (mid-session). Implementations MUST be thread-safe.
     *
     * Null disables live route witnessing. The two-arg lambda is backward-
     * compatible: null remains valid for callers that pass null positionally.
     */
    private val onRoutingChanged: ((HereticalRoute, String?) -> Unit)? = null,
    // No appContext param: resolveBuiltinSpeaker() lives in HereticalSessionFactory
    // (which already has appContext), so the sink has no context need.
    /**
     * Initial posture override for the PENITENT AudioTrack fallback path.
     *
     * When non-null, [postureFlow] is seeded with this value at construction and
     * [start] does NOT overwrite [postureFlow] with [HereticalPosture.Resigned] — the
     * PENITENT fallback badge must NEVER emit Resigned (it reads "PENITENT · DENIED").
     *
     * Null (default) → standard HERETICAL behaviour: [start] overwrites [postureFlow]
     * with [HereticalPosture.Resigned] carrying the witnessed [RouteKind].
     *
     * Seed at construction so the badge is correct from the
     * first collect, before [start] is ever called.
     */
    private val initialPosture: HereticalPosture? = null,
    /**
     * For a FLOAT output, the integer depth the signal ORIGINATED at
     * (the source truth the factory already holds), or 0 for a float origin / unknown / DSD. It lets the
     * Luminous tap flag the float image of a positive full-scale code (1 - 2^-(n-1)), which a bare
     * |x| >= 1.0 test never sees (L10 "full scale exactly"). Ignored for integer encodings.
     */
    originDepthBits: Int = 0,
) : HereticalSink {

    private var originDepthBits: Int = originDepthBits

    internal companion object {
        private const val TAG = "HereticalAudioTrackSink"

        private const val BUFFER_MULTIPLIER = 2

        /**
         * Buffer multiplier for high-rate sessions (sampleRate >= 96 kHz).
         *
         * AudioFlinger callback intervals shrink at high sample rates; the extra headroom
         * prevents underruns in the ISO-transfer chain at 88.2 kHz / 96 kHz and above.
         * ×4 at sampleRate >= 96 kHz.
         */
        private const val BUFFER_MULTIPLIER_HIRATE = 4
        private const val HIRATE_THRESHOLD_HZ = 96_000
        private const val MIN_BUFFER_BYTES = 4096

        /**
         * Compute [HereticalAudioFormat.bufferSizeBytes] for a given sample rate and encoding.
         *
         * Exposed for [HereticalSessionFactory] use — AudioTrack is confined to this file
         * per charter.PE1.
         *
         * Multiplier escalates to ×4 when sampleRateHz >= 96 kHz
         * to prevent underruns at high sample rates and with the wider float/24-bit encodings.
         */
        fun computeBufferSizeBytes(sampleRateHz: Int, encoding: Int): Int {
            val min = AudioTrack.getMinBufferSize(
                sampleRateHz,
                AudioFormat.CHANNEL_OUT_STEREO,
                encoding,
            )
            val multiplier =
                if (sampleRateHz >= HIRATE_THRESHOLD_HZ) BUFFER_MULTIPLIER_HIRATE
                else BUFFER_MULTIPLIER
            return maxOf(
                if (min == AudioTrack.ERROR || min == AudioTrack.ERROR_BAD_VALUE) MIN_BUFFER_BYTES
                else min * multiplier,
                MIN_BUFFER_BYTES,
            )
        }

        /**
         * Map an [AudioDeviceInfo] type constant to a [HereticalRoute].
         *
         * Covers all types that the heretical pipeline can route to. Unknown or unmapped
         * types fall through to [HereticalRoute.Speaker] (the speaker floor).
         *
         * `AudioDeviceInfo.TYPE_*` constants are available from API 23+; the app
         * min-SDK covers this.
         */
        internal fun mapDeviceInfoToRoute(
            info: AudioDeviceInfo?,
            btProfile: BtProfile?,
            btCodecDisplayName: String?,
        ): HereticalRoute {
            if (info == null) {
                Log.d(TAG, "mapDeviceInfoToRoute: null info — defaulting to Speaker floor")
                return HereticalRoute.Speaker
            }
            return when (info.type) {
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
                AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                -> HereticalRoute.Speaker

                AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_WIRED_HEADSET,
                AudioDeviceInfo.TYPE_USB_HEADSET,
                -> HereticalRoute.Wired

                AudioDeviceInfo.TYPE_USB_DEVICE,
                AudioDeviceInfo.TYPE_USB_ACCESSORY,
                -> HereticalRoute.UsbShared

                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
                AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
                -> HereticalRoute.Bluetooth(
                    codec = btCodecDisplayName,
                    profile = btProfile ?: BtProfile.A2DP,
                )

                AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> {
                    // SCO is a voice (phone-call) transport, not a music route.
                    // Fabricating A2DP for a null BtProfile on SCO is a lie; map to
                    // the Speaker floor.
                    Log.d(TAG, "mapDeviceInfoToRoute: TYPE_BLUETOOTH_SCO is voice transport — " +
                        "mapping to Speaker floor (not a music A2DP route)")
                    HereticalRoute.Speaker
                }

                else -> {
                    Log.d(TAG, "mapDeviceInfoToRoute: unknown type=${info.type} " +
                        "productName=${info.productName} — defaulting to Speaker floor")
                    HereticalRoute.Speaker
                }
            }
        }

        /** Sharing-mode sentinel for the AudioTrack path (always shared-mixer): spec SHARED = 1
         *  (NDK AAudio.h). Distinct from the no-AAudio-session default (-1). */
        private const val SHARING_MODE_SHARED_SENTINEL = 1

        /** Luminous presentation publish cadence: at most every 20 ms (50 Hz), from the pacing thread. */
        private const val LUMINOUS_PUBLISH_INTERVAL_NS = 20_000_000L
    }

    /**
     * The underlying [AudioTrack]. Created lazily at [open] and released at [close].
     * `@Volatile` for cross-thread visibility between the pacing IO thread and any thread
     * calling [setVolume] (GainController dispatch).
     */
    @Volatile private var audioTrack: AudioTrack? = null

    /** Registered routing-changed listener; held so it can be removed at [close]. */
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null

    // ── The Luminous tap ───────────────────
    //
    // Read-only: the tap reduces the samples this AudioTrack ACCEPTED (never the unaccepted tail of a short
    // write) and writes nothing back. Stamp domain: frames accepted since this track was created -- the domain
    // of playbackHeadPosition and getTimestamp().framePosition, so the reader can place content against what was
    // heard. Epoch: bumped in [recreateForRecovery] to mark the new track's frame-domain discontinuity
    // (a failed write is never tapped, so nothing is double-drawn). Taken at the first [start], released at
    // [close]. The R7 placement latch lives natively (Producer::PublishPlacement), reset at every epoch bump.
    private val luminousTap = HereticalLuminousTap()
    @Volatile private var lumPlaying = false
    private var lumLastPubNs = 0L
    private var lumPlayStartNs = 0L
    private var lumTimestamp: AudioTimestamp? = null


    // Seed with initialPosture when provided (PENITENT fallback path),
    // so the badge reads "PENITENT · DENIED" from the first collect.
    // On the standard HERETICAL path (initialPosture == null), Resigned(Unknown) is the
    // correct initial state until start() witnesses the real route.
    private val _postureFlow = MutableStateFlow<HereticalPosture>(
        initialPosture ?: HereticalPosture.Resigned(RouteKind.Unknown)
    )

    override val postureFlow: StateFlow<HereticalPosture> = _postureFlow.asStateFlow()


    override val routedDevice: AudioDeviceInfo?
        get() = audioTrack?.routedDevice

    /**
     * The id of the device this sink pins, or null when the
     * sink follows the current system output (no pin). The session's AudioTrack DEAD_OBJECT
     * recovery reads this to verify a rebuilt track landed on the intended endpoint — never a
     * silent re-route to another device (fidelity-truth).
     */
    val preferredDeviceId: Int? get() = preferredDevice?.id


    /**
     * Open (construct and initialize) the [AudioTrack].
     *
     * Must be called before any [writeFloat] / [writeBytes] / [pause] / [start] calls.
     * Idempotent if called while already open — existing track is retained.
     *
     * When [preferredDevice] is non-null, the track is pinned to that device via
     * [AudioTrack.setPreferredDevice]. A null device is reserved for tests and pre-wired callers;
     * production code never reaches this point with null — the factory rejects with
     * [HereticalSessionFactory.RejectionReason.SPEAKER_DEVICE_NOT_FOUND] before sink construction
     * when neither TYPE_BUILTIN_SPEAKER nor TYPE_BUILTIN_SPEAKER_SAFE resolves.
     * charter.PE2 / charter.H0 is satisfied at the factory seam upstream; the sink remains a
     * passive pinner.
     *
     * @return [Result.success] with [RealizedFormat] on success; [Result.failure] on
     *   AudioTrack construction failure.
     */
    override fun open(): Result<RealizedFormat> {
        if (audioTrack != null) {
            // Already open — return the realized format from the current track.
            val track = audioTrack!!
            return Result.success(
                RealizedFormat(
                    sampleRateHz = track.sampleRate,
                    encoding = format.encoding,
                    sharingMode = SHARING_MODE_SHARED_SENTINEL,
                    bytesPerFrame = format.bytesPerFrame,
                )
            )
        }

        val track = try {
            AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build()
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(format.sampleRateHz)
                        .setEncoding(format.encoding)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build()
                )
                .setBufferSizeInBytes(format.bufferSizeBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "AudioTrack.Builder.build() failed — " +
                "${format.sampleRateHz}Hz encoding=${format.encoding} buffer=${format.bufferSizeBytes}B", e)
            return Result.failure(
                IllegalStateException(
                    "HereticalAudioTrackSink.open(): AudioTrack construction failed for " +
                        "${format.sampleRateHz}Hz encoding=${format.encoding}", e,
                )
            )
        }

        // When preferredDevice is non-null, pin the track to that device. Factory production
        // paths resolve stale/missing selections to TYPE_BUILTIN_SPEAKER or reject before this
        // sink is constructed; null is retained only for tests/pre-wired callers.
        if (preferredDevice != null) {
            val routed = track.setPreferredDevice(preferredDevice)
            if (!routed) {
                track.release()
                return Result.failure(
                    IllegalStateException(
                        "HereticalAudioTrackSink.open(): setPreferredDevice failed for " +
                            "id=${preferredDevice.id} (${preferredDevice.productName})",
                    )
                )
            } else {
                Log.d(TAG, "setPreferredDevice: routed to ${preferredDevice.productName} (id=${preferredDevice.id})")
            }
        } else {
            Log.d(TAG, "open: no preferredDevice supplied; allowed only for tests/pre-wired callers")
        }

        audioTrack = track
        Log.d(TAG, "open: AudioTrack created — ${format.sampleRateHz}Hz " +
            "encoding=${format.encoding} buffer=${format.bufferSizeBytes}B")

        return Result.success(
            RealizedFormat(
                sampleRateHz = track.sampleRate,
                encoding = format.encoding,
                sharingMode = SHARING_MODE_SHARED_SENTINEL,
                bytesPerFrame = format.bytesPerFrame,
            )
        )
    }

    /**
     * Start playback on the underlying [AudioTrack].
     *
     * Must be called after [open]. No-op if track is null (defensive).
     *
     * After calling [AudioTrack.play], queries [AudioTrack.getRoutedDevice] for the initial
     * output route and registers an [AudioRouting.OnRoutingChangedListener] for live updates.
     * Both dispatch via [onRoutingChanged] (if non-null). Updates [postureFlow] to
     * [HereticalPosture.Resigned] with the witnessed route kind.
     *
     * @return [Result.success] on success; [Result.failure] on [AudioTrack.play] failure.
     */
    override fun start(): Result<Unit> = start(btProfile = null, btCodecDisplayName = null)

    /**
     * Start with BT metadata for route witnessing. Callers on the BT sub-path pass these
     * to [mapDeviceInfoToRoute] so the [HereticalRoute.Bluetooth] codec payload is populated.
     *
     * @throws IllegalStateException propagated from [AudioTrack.play] on failure.
     */
    fun start(
        btProfile: BtProfile? = null,
        btCodecDisplayName: String? = null,
    ): Result<Unit> {
        val track = audioTrack
        if (track == null) {
            Log.w(TAG, "start: audioTrack is null — open() must be called first")
            return Result.failure(IllegalStateException("start() called before open()"))
        }
        return try {
            lumPlayStartNs = System.nanoTime()   // a timestamp older than this predates play(): stale
            track.play()
            lumBegin()

            if (onRoutingChanged != null) {
                // Initial route query — getRoutedDevice() is available from API 23+.
                val initialDevice = track.routedDevice
                val initialRoute = mapDeviceInfoToRoute(initialDevice, btProfile, btCodecDisplayName)
                // Pass device name alongside route so handleRouteChanged can update
                // deviceProductName in the snapshot without a session rebuild.
                val initialDeviceName = initialDevice?.productName?.toString()
                Log.d(TAG, "start: initial routed device type=${initialDevice?.type} " +
                    "productName=$initialDeviceName → route=$initialRoute")
                onRoutingChanged.invoke(initialRoute, initialDeviceName)

                // Update postureFlow with the witnessed RouteKind.
                // When initialPosture is non-null (PENITENT AudioTrack fallback),
                // NEVER overwrite to Resigned — the badge must read "PENITENT · DENIED".
                if (initialPosture == null) {
                    _postureFlow.value = HereticalPosture.Resigned(initialRoute.toRouteKind())
                }

                // Register live-update listener — fires on any mid-session device change.
                val listener = AudioRouting.OnRoutingChangedListener { router ->
                    val device = router?.routedDevice
                    val route = mapDeviceInfoToRoute(device, btProfile, btCodecDisplayName)
                    // Pass device name alongside route.
                    val deviceName = device?.productName?.toString()
                    Log.d(TAG, "OnRoutingChangedListener: device type=${device?.type} " +
                        "productName=$deviceName → route=$route")
                    onRoutingChanged.invoke(route, deviceName)
                    // Same guard as above — PENITENT fallback stays at PenitentDenied.
                    if (initialPosture == null) {
                        _postureFlow.value = HereticalPosture.Resigned(route.toRouteKind())
                    }
                }
                track.addOnRoutingChangedListener(listener, null)
                routingListener = listener
            }

            Result.success(Unit)
        } catch (e: IllegalStateException) {
            Log.e(TAG, "AudioTrack.play() failed", e)
            Result.failure(e)
        }
    }

    /** Pause the [AudioTrack]. Safe to call from any state. */
    override fun pause(): Result<Unit> {
        return try {
            audioTrack?.pause()
            lumSetPlaying(false)
            Result.success(Unit)
        } catch (e: IllegalStateException) {
            Log.w(TAG, "AudioTrack.pause() threw — session will detect error on next write", e)
            Result.failure(e)
        }
    }

    /** Resume / stop for the AudioTrack path. On this sink, stop does not release. */
    override fun stop(): Result<Unit> {
        return try {
            audioTrack?.stop()
            lumSetPlaying(false)
            Result.success(Unit)
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack.stop() threw", e)
            Result.failure(e)
        }
    }

    /**
     * Stop playback and release the [AudioTrack].
     *
     * **Critical lifecycle contract:** every stop path MUST call this method. No zombie
     * [AudioTrack] instances survive after [close] returns. Calling [close] when the track
     * is already null is a safe no-op.
     *
     * Removes the [AudioRouting.OnRoutingChangedListener] before release.
     * Sets [postureFlow] to [HereticalPosture.Closed].
     */
    override fun close() {
        lumPlaying = false
        luminousTap.close()   // release the ring; idempotent
        val track = audioTrack ?: run {
            _postureFlow.value = HereticalPosture.Closed
            return
        }
        audioTrack = null
        // Remove routing listener before stop/release — prevents callbacks on a dead track.
        routingListener?.let { listener ->
            try {
                track.removeOnRoutingChangedListener(listener)
            } catch (t: Throwable) {
                Log.w(TAG, "close: removeOnRoutingChangedListener threw — suppressed", t)
            }
            routingListener = null
        }
        try {
            track.stop()
        } catch (e: Exception) {
            Log.w(TAG, "AudioTrack.stop() threw — still releasing", e)
        } finally {
            track.release()
            Log.d(TAG, "close: AudioTrack released")
        }
        _postureFlow.value = HereticalPosture.Closed
    }

    /**
     * Rebuild the underlying [AudioTrack] IN PLACE for
     * DEAD_OBJECT (-6) recovery, WITHOUT emitting a terminal [HereticalPosture.Closed] (the
     * session is recovering, not ending — a Closed blip would jar the UI and could be mistaken for
     * teardown by a posture observer). Quietly releases the dead track (listener removed, then
     * stop+release), then [open]s a fresh track from the stored [format]/[preferredDevice] and
     * [start]s it, re-registering the routing listener. The posture transitions Resigned(old) →
     * Resigned(new) with no Closed in between.
     *
     * Distinct from [close] precisely in the suppressed Closed emission; the release sequence is
     * otherwise identical (no zombie track survives — the dead track is released before the rebuild).
     *
     * @return [Result.success] when the fresh track is open and playing; [Result.failure] when
     *   [open] or [start] fails (the caller retries within its bounded loop, or stops).
     */
    fun recreateForRecovery(
        btProfile: BtProfile? = null,
        btCodecDisplayName: String? = null,
    ): Result<Unit> {
        // The new track's frame domain restarts at 0: bump the Luminous epoch to mark the discontinuity (a failed
        // write was never tapped; the re-issued chunk is tapped once, in the new domain).
        luminousTap.onRecreate()
        // Quiet release of the dead track — mirrors close() MINUS the Closed posture emission.
        audioTrack?.let { track ->
            audioTrack = null
            routingListener?.let { listener ->
                try {
                    track.removeOnRoutingChangedListener(listener)
                } catch (t: Throwable) {
                    Log.w(TAG, "recreateForRecovery: removeOnRoutingChangedListener threw — suppressed", t)
                }
                routingListener = null
            }
            try {
                track.stop()
            } catch (e: Exception) {
                Log.w(TAG, "recreateForRecovery: dead track stop() threw — still releasing", e)
            } finally {
                track.release()
                Log.d(TAG, "recreateForRecovery: dead AudioTrack released (no Closed posture emitted)")
            }
        }
        // Rebuild a fresh track from the stored format/preferredDevice (open() builds when
        // audioTrack is null, which it now is).
        val opened = open()
        if (opened.isFailure) {
            return Result.failure(
                opened.exceptionOrNull()
                    ?: IllegalStateException("recreateForRecovery: open() failed")
            )
        }
        return start(btProfile, btCodecDisplayName)
    }


    /**
     * Write float PCM samples to the [AudioTrack] in blocking mode. (HereticalSink interface)
     *
     * @param frames Float sample array (interleaved stereo; caller supplies full array).
     * @param frameCount Number of frames to write. Multiplied by 2 (stereo) to get sample count.
     * @return [WriteResult] — [WriteResult.Consumed], [WriteResult.Closed], or [WriteResult.Error].
     */
    override fun writeFloat(frames: FloatArray, frameCount: Int): WriteResult {
        val track = audioTrack ?: return WriteResult.Closed
        val sizeInFloats = frameCount * 2 // stereo: 2 samples per frame
        val written = track.write(frames, 0, sizeInFloats, AudioTrack.WRITE_BLOCKING)
        if (written > 0) lumTapFloats(frames, 0, written)
        return mapWriteResult(written / 2) // convert samples back to frames
    }

    /**
     * Write float PCM samples with explicit offset. (Legacy API for [HereticalStreamingSession]
     * partial-write discipline callers that pre-date the [HereticalSink] interface.)
     *
     * Returns raw sample count so the pacing loop can advance its offset pointer.
     *
     * @return Number of float SAMPLES written (not frames), or negative error code.
     */
    fun writeFloat(buffer: FloatArray, offsetInFloats: Int, sizeInFloats: Int): Int { // legacy
        val track = audioTrack ?: return AudioTrack.ERROR_INVALID_OPERATION
        val written = track.write(buffer, offsetInFloats, sizeInFloats, AudioTrack.WRITE_BLOCKING)
        if (written > 0) lumTapFloats(buffer, offsetInFloats, written) // Luminous: accepted samples only
        return written
    }

    /**
     * Write PCM bytes to the [AudioTrack] in blocking mode. (HereticalSink interface)
     *
     * @param bytes Packed PCM byte array.
     * @param offsetInBytes Starting offset within [bytes].
     * @param sizeInBytes Number of bytes to write.
     * @return [WriteResult] — [WriteResult.Consumed], [WriteResult.Closed], or [WriteResult.Error].
     */
    override fun writeBytes(bytes: ByteArray, offsetInBytes: Int, sizeInBytes: Int): WriteResult {
        val track = audioTrack ?: return WriteResult.Closed
        val written = track.write(bytes, offsetInBytes, sizeInBytes)
        if (written > 0) lumTapBytes(bytes, offsetInBytes, written)
        return mapWriteResult(written / format.bytesPerFrame)
    }

    /**
     * Write PCM bytes to the [AudioTrack] in blocking mode. (Legacy API for
     * [HereticalStreamingSession] partial-write discipline callers that pre-date the
     * [HereticalSink] interface.)
     *
     * @return Number of bytes written, 0 on busy (caller must retry), or negative error code.
     */
    fun write(buffer: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
        val track = audioTrack ?: return AudioTrack.ERROR_INVALID_OPERATION
        val written = track.write(buffer, offsetInBytes, sizeInBytes)
        if (written > 0) lumTapBytes(buffer, offsetInBytes, written) // Luminous: accepted bytes only
        return written
    }

    /** Resume playback by calling [AudioTrack.play] after a [pause]. */
    fun resume() {
        lumPlayStartNs = System.nanoTime()
        audioTrack?.play()
        lumSetPlaying(true)
    }

    /**
     * Set the output volume of the [AudioTrack].
     *
     * @param gain Linear gain in [0.0, 1.0]. Values outside this range are clamped by the platform.
     */
    fun setVolume(gain: Float) {
        val result = audioTrack?.setVolume(gain) ?: AudioTrack.ERROR_INVALID_OPERATION
        if (result != AudioTrack.SUCCESS) {
            Log.w(TAG, "setVolume($gain) returned error $result")
        }
    }

    /**
     * Return the current playback head position in frames, or 0 when no track is active.
     *
     * Delegates to [AudioTrack.getPlaybackHeadPosition], which returns a 32-bit unsigned
     * frame count that wraps at 2^31. Extended to [Long] here by zero-extending the
     * unsigned int (same pattern used by the USB pipeline via PacedStreamingSession).
     *
     * Wired into [HereticalLifecycleManager.buildSnapshot] so [positionFrames]
     * in the snapshot advances while the session is live, driving
     * [HereticalMediaSyncProjection] → [HereticalPipeline.mediaSyncState] → ViewModel
     * position display.
     */
    fun playbackHeadPositionFrames(): Long {
        val track = audioTrack ?: return 0L
        return track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
    }

    /** The frames the track can hold: its own figure, else the size it was asked for. */
    val bufferCapacityFrames: Int
        get() = audioTrack?.bufferSizeInFrames?.takeIf { it > 0 } ?: (format.bufferSizeBytes / format.bytesPerFrame)

    // ── Luminous tap helpers (control thread only: the pacing thread, never a real-time thread) ─────────

    /** A new song is heard: the Luminous tap is reopened when its source depth differs. Pacing thread only. */
    fun followOriginDepth(bits: Int) {
        if (bits == originDepthBits) return
        originDepthBits = bits
        if (format.encoding != AudioFormat.ENCODING_PCM_FLOAT || !luminousTap.isOpen) return
        luminousTap.close(sameTrack = true)
        lumBegin()
    }

    /** Take the ring for this sink (first start only) and mark the route playing. Never throws. */
    private fun lumBegin() {
        if (!luminousTap.isOpen) {
            val (kind, depth) = when (format.encoding) {
                AudioFormat.ENCODING_PCM_FLOAT -> NativeLuminousBridge.KIND_F32 to 32
                AudioFormat.ENCODING_PCM_16BIT -> NativeLuminousBridge.KIND_S16 to 16
                AudioFormat.ENCODING_PCM_24BIT_PACKED -> NativeLuminousBridge.KIND_S24_PACKED to 24
                AudioFormat.ENCODING_PCM_32BIT -> NativeLuminousBridge.KIND_S32 to 32
                else -> return   // an encoding the ring cannot read: no tap, playback untouched
            }
            val origin = if (format.encoding == AudioFormat.ENCODING_PCM_FLOAT) originDepthBits else 0
            if (!luminousTap.open(format.sampleRateHz, 2, kind, depth, origin)) return
        }
        lumSetPlaying(true)
    }

    private fun lumSetPlaying(playing: Boolean) {
        lumPlaying = playing
        lumPublish(force = true)
    }

    private fun lumTapFloats(buffer: FloatArray, offsetInFloats: Int, floatsAccepted: Int) {
        if (!luminousTap.isOpen) return
        luminousTap.onAcceptedFloats(buffer, offsetInFloats, floatsAccepted / 2) // stereo: 2 floats per frame
        lumPublish(force = false)
    }

    private fun lumTapBytes(buffer: ByteArray, offsetInBytes: Int, bytesAccepted: Int) {
        if (!luminousTap.isOpen) return
        luminousTap.onAcceptedBytes(buffer, offsetInBytes, bytesAccepted / format.bytesPerFrame)
        lumPublish(force = false)
    }

    /**
     * Publish the route's heard position, at most every 20 ms unless [force]. Gated on the ring's lease:
     * while no reader is watching, no timestamp is read ([HereticalLuminousTap.armedHint]); only a pause/stop edge
     * is still published, from native's placement latch. The latch itself is native: a timestamp is accepted
     * unless it predates [lumPlayStartNs] or runs backward; the playback head is offered only as the fallback
     * until the first timestamp of the epoch; at pause the last timestamp is extrapolated, never the head.
     */
    private fun lumPublish(force: Boolean) {
        if (!luminousTap.isOpen) return
        val armed = luminousTap.armedHint
        if (!armed && !(force && !lumPlaying)) return
        val track = audioTrack ?: return
        val now = System.nanoTime()
        if (!force && now - lumLastPubNs < LUMINOUS_PUBLISH_INTERVAL_NS) return
        lumLastPubNs = now
        var haveTs = false
        var tsFrame = 0L
        var tsTime = 0L
        var haveFb = false
        var fb = 0L
        if (armed) {
            try {
                if (lumPlaying) {
                    val ts = lumTimestamp ?: AudioTimestamp().also { lumTimestamp = it }
                    if (track.getTimestamp(ts)) {
                        haveTs = true
                        // AudioTimestamp.framePosition carries a 32-bit position: unwrap it exactly as the head is
                        // unwrapped (high word seeded from the tap's own cursor), or the latch freezes after a wrap.
                        val low = ts.framePosition and 0xFFFFFFFFL
                        tsFrame = ((((luminousTap.acceptedFrames - low + (1L shl 31)) shr 32) shl 32)) + low
                        tsTime = ts.nanoTime
                    }
                }
                // The 32-bit unsigned head wraps at 2^32; seed its high word from the tap's own frame cursor
                // (frames accepted), which cannot wrap: hi = ((cursor - head + 2^31) >> 32) << 32.
                val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                val hi = ((luminousTap.acceptedFrames - head + (1L shl 31)) shr 32) shl 32
                haveFb = true
                fb = hi + head
            } catch (t: IllegalStateException) {
                // The track was released under us (close racing a late write): nothing to read.
                Log.w(TAG, "lumPublish: track unavailable", t)
            }
        }
        luminousTap.publishPlacement(haveTs, tsFrame, tsTime, haveFb, fb, lumPlaying, now, lumPlayStartNs)
    }


    /**
     * Map AudioTrack raw write result (frames or negative error) to [WriteResult].
     *
     * AudioTrack mapping:
     * - Positive → [WriteResult.Consumed]
     * - Negative error codes → [WriteResult.Error]
     */
    private fun mapWriteResult(framesOrError: Int): WriteResult {
        return if (framesOrError >= 0) {
            WriteResult.Consumed(framesOrError)
        } else {
            WriteResult.Error(framesOrError)
        }
    }

    /** Map [HereticalRoute] to the lighter [RouteKind] used in [HereticalPosture.Resigned]. */
    private fun HereticalRoute.toRouteKind(): RouteKind = when (this) {
        is HereticalRoute.Speaker -> RouteKind.Speaker
        is HereticalRoute.Wired -> RouteKind.WiredHeadset
        is HereticalRoute.UsbShared -> RouteKind.UsbShared
        is HereticalRoute.Bluetooth -> RouteKind.Bluetooth
    }
}

/**
 * Codec-target format descriptor for [HereticalAudioTrackSink].
 *
 * Captured at session-construction time. The format
 * is locked for the session lifetime — mid-session codec changes are not applied.
 *
 * [encoding] is negotiated at session construction by [HereticalSessionFactory.resolveFormatAndDiagnostics]:
 * PCM_FLOAT when the device supports it, falling back to PCM_16BIT.
 *
 * [bytesPerFrame] is derived from [encoding] — critical for correct pacing-loop frame
 * accounting in [HereticalStreamingSession].
 */
internal data class HereticalAudioFormat(
    /** Output sample rate in Hz (e.g. 44100, 48000). Locked at session construction. */
    val sampleRateHz: Int,
    /**
     * PCM encoding. Negotiated at session construction:
     * [AudioFormat.ENCODING_PCM_FLOAT] when device supports hi-res output,
     * [AudioFormat.ENCODING_PCM_16BIT] as the fallback.
     */
    val encoding: Int,
    /**
     * AudioTrack streaming buffer size in bytes. Sized via [HereticalAudioTrackSink.computeBufferSizeBytes];
     * multiplier is ×4 at sampleRateHz >= 96 kHz, ×2 otherwise. Minimum 4096.
     */
    val bufferSizeBytes: Int,
) {
    /**
     * Bytes per output frame (stereo). Derived from [encoding].
     *
     * - [AudioFormat.ENCODING_PCM_FLOAT]         → 4 bytes/sample × 2 channels = 8
     * - [AudioFormat.ENCODING_PCM_24BIT_PACKED]  → 3 bytes/sample × 2 channels = 6
     * - [AudioFormat.ENCODING_PCM_32BIT]         → 4 bytes/sample × 2 channels = 8
     * - [AudioFormat.ENCODING_PCM_16BIT]         → 2 bytes/sample × 2 channels = 4
     *
     * Used by the pacing loop to derive chunkBytes and to account frames written.
     * Mis-deriving this halves or garbles frame counting.
     * NOTE: AudioTrack on this path is not currently opened with ENCODING_PCM_32BIT, but the
     * arm is explicit (not folded into else→4) so a future 32-bit AudioTrack cannot silently
     * mis-count frames.
     */
    val bytesPerFrame: Int get() = when (encoding) {
        AudioFormat.ENCODING_PCM_FLOAT        -> 4 * 2
        AudioFormat.ENCODING_PCM_32BIT        -> 4 * 2
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3 * 2
        else                                   -> 2 * 2  // ENCODING_PCM_16BIT
    }
}
