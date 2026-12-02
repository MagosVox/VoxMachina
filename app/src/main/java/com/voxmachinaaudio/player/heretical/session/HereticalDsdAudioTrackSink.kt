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

// AudioTrack sink for native DSD output via AudioFormat.ENCODING_DSD.
// Zero engine.* or audio.* imports (charter.H1).
package com.voxmachinaaudio.player.heretical.session

import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioRouting
import android.media.AudioTimestamp
import android.media.AudioTrack
import android.util.Log
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.RouteKind
import com.voxmachinaaudio.player.heretical.native.HereticalLuminousTap
import com.voxmachinaaudio.player.heretical.native.NativeLuminousBridge
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * [HereticalSink] implementation for native DSD output via `AudioFormat.ENCODING_DSD`.
 *
 * Constructs an [AudioTrack] at the **bit-clock** rate (DSD64 = 2,822,400 Hz,
 * DSD128 = 5,644,800 Hz, etc.) with the ENCODING_DSD format constant resolved by
 * [HereticalNativeDsdProbe.encodingDsdConstant]. The AudioTrack runs in [AudioTrack.MODE_STREAM]
 * blocking mode — AudioFlinger's buffer IS the reservoir; [writeBytes] blocks on write, providing
 * natural drain-backpressure to the pacing loop.
 *
 * ## Buffer sizing
 *
 * Buffer = `max(probedMinBytes × 4, 65_536)`. Raw probed minimum underruns at high bit-clock
 * rates (DSD256/512) when HAL DMA periods are large. The ×4 headroom and 64 KB floor follow
 * the burst-starvation fix. [HereticalAudioTrackSink.computeBufferSizeBytes]
 * is NOT called — it would call `getMinBufferSize(ENCODING_DSD)` which throws on standard frameworks.
 * The probed minimum is threaded in via the constructor, ensuring the allocator never re-calls
 * the unguarded API (probe returns min; `open()` applies headroom).
 *
 * ## ENCODING_DSD constant (value-drift caveat)
 *
 * `AudioFormat.ENCODING_DSD` (value 31 on current AOSP) is NOT normatively fixed. The reflected
 * integer is whatever the running framework defines. A mis-matching ROM would produce field-audible
 * hiss; the opt-in toggle is the user's escape hatch.
 *
 * ## writeFloat contract
 *
 * [writeFloat] always throws [IllegalStateException] — DSD is a 1-bit bitstream; the float API
 * has no place on this sink.
 *
 * ## Lifecycle (mirrors HereticalAudioTrackSink)
 *
 * open() → start() → [write() loop] → close()
 * DEAD_OBJECT recovery via [recreateForRecovery] (no Closed emission; btProfile=null — DSD is not BT).
 * Note: the pacing loop calls the concrete [write(ByteArray,Int,Int):Int] overload directly,
 * not the [HereticalSink.writeBytes] interface method.
 *
 * ## Hermetic wall (I-HERMETIC)
 *
 * Imports: android.*, kotlin.*, heretical.session.*, heretical.diagnostics.*, heretical.native.*. Zero engine.* or audio.*.
 *
 * @param bitClockHz DSD bit-clock rate in Hz (e.g. 2,822,400 for DSD64). AudioTrack is opened at
 *   this rate.
 * @param channelCount Source channel count (stereo expected — CHANNEL_OUT_STEREO; mono tolerated).
 * @param probedMinBytes Minimum buffer size in bytes as returned by the [HereticalNativeDsdProbe]
 *   before session construction. Stored so [open()] never re-calls the unguarded getMinBufferSize.
 * @param encodingDsd The reflected ENCODING_DSD constant value from [HereticalNativeDsdProbe].
 * @param preferredDevice Preferred wired output device. Production native-DSD construction passes
 *   a resolved wired device; null means "follow system output" only for tests/pre-wired callers.
 * @param onRoutingChanged Optional route-change callback (same contract as [HereticalAudioTrackSink]).
 * @param onDsdRouteViolation Optional callback fired when the LIVE routed device is DEFINITE and
 *   non-wired (i.e. [NativeDsdEligibility.shouldStopDsdOnRouteChange] returns true). The
 *   implementation must dispatch a stop to the pipeline without blocking the callback thread
 *   (e.g. `scope.launch { pipeline.stop() }`). Null disables runtime route enforcement (tests;
 *   pre-wired paths).
 */
internal open class HereticalDsdAudioTrackSink(
    private val bitClockHz: Int,
    private val channelCount: Int,
    private val probedMinBytes: Int,
    private val encodingDsd: Int,
    private val preferredDevice: AudioDeviceInfo?,
    private val onRoutingChanged: ((com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute, String?) -> Unit)? = null,
    private val onDsdRouteViolation: (() -> Unit)? = null,
) : HereticalSink {

    internal companion object {
        private const val TAG = "HereticalDsdSink"
        private const val MIN_BUFFER_BYTES = 65_536
        private const val BUFFER_MULTIPLIER = 4 // ×4 headroom

        /**
         * Compute the DSD AudioTrack buffer size: `max(probedMin × 4, 65_536)`.
         *
         * Exposed internal so tests can verify the sizing formula without constructing a sink.
         */
        internal fun computeDsdBufferSizeBytes(probedMin: Int): Int =
            maxOf(probedMin * BUFFER_MULTIPLIER, MIN_BUFFER_BYTES)

        /** Sharing-mode sentinel (DSD AudioTrack is always shared-mixer): spec SHARED = 1
         *  (NDK AAudio.h). Distinct from the no-AAudio-session default (-1). */
        private const val SHARING_MODE_SHARED_SENTINEL = 1

        /** Luminous presentation publish cadence: at most every 20 ms (50 Hz), from the pacing thread. */
        private const val LUMINOUS_PUBLISH_INTERVAL_NS = 20_000_000L
    }

    @Volatile private var audioTrack: AudioTrack? = null
    private var routingListener: AudioRouting.OnRoutingChangedListener? = null

    // -- The Luminous tap for ENCODING_DSD, mirroring HereticalAudioTrackSink's tap --
    // Read-only: reduces the DSD BYTES this AudioTrack ACCEPTED to pulse density (1 byte per channel per frame; the
    // stamp unit is the byte frame, so the point grid is the same 0.125 ms at every DSD rate). The AudioTrack's own
    // frame counters (head, getTimestamp) count BIT-CLOCK frames: they are divided by 8 into the byte-frame domain.
    // Epoch: bumped in [recreateForRecovery] (the new track's frame domain restarts at 0). Taken at the first
    // [start], released at [close]. The R7 placement latch is native (Producer::PublishPlacement).
    private val luminousTap = HereticalLuminousTap()
    @Volatile private var lumPlaying = false
    private var lumLastPubNs = 0L
    private var lumPlayStartNs = 0L
    private var lumTimestamp: AudioTimestamp? = null
    // Plausibility guard (the bit-clock/8 reading): after >= 1 s of playing, the head advance / 8 must run at the
    // byte rate within 2x, else no placement is published (the reader holds) for the epoch.
    private var lumRateRefNs = 0L
    private var lumRateRefBits = 0L
    private var lumRateSuspect = false
    private var lumRateWarned = false

    /** bytes-per-byte-rate-frame = channelCount (1 U8 byte per channel per byte-rate frame). */
    open val bytesPerFrame: Int get() = channelCount

    /**
     * Byte-rate (bit-clock ÷ 8) in Hz. Used by the session's `sampleRateHz` field and for
     * seek/duration math. NOT the AudioTrack's own sample rate (which is the bit-clock).
     */
    val byteRateHz: Int get() = bitClockHz / 8

    /**
     * Current AudioTrack playback head position IN BIT-CLOCK FRAMES (not byte-rate frames).
     *
     * The session's [HereticalDsdStreamingSession.playbackHeadPositionFrames] divides this by 8
     * to convert to byte-rate frames before adding seekBaseFrames (canonical formula).
     */
    open val headPosition_bitclock: Long
        get() {
            val track = audioTrack ?: return 0L
            return track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
        }


    private val _postureFlow = MutableStateFlow<HereticalPosture>(
        HereticalPosture.Resigned(RouteKind.Unknown)
    )
    override val postureFlow: StateFlow<HereticalPosture> = _postureFlow.asStateFlow()


    override val routedDevice: AudioDeviceInfo?
        get() = audioTrack?.routedDevice

    /** Preferred device id, or null for system-follow. Used by DEAD_OBJECT recovery guard. */
    open val preferredDeviceId: Int? get() = preferredDevice?.id


    /**
     * Open the DSD AudioTrack at [bitClockHz] with ENCODING_DSD.
     *
     * Buffer size = `max(probedMinBytes × 4, 65_536)`.
     * The build and `AudioFormat.Builder().setEncoding(encodingDsd)` are wrapped in try/catch
     * so any rejection by the framework surfaces as [Result.failure].
     *
     * @return [Result.success] with [RealizedFormat] where:
     *   - `sampleRateHz` = byte-rate (bit-clock ÷ 8) — the session-level accounting domain.
     *   - `encoding` = reflected ENCODING_DSD constant.
     *   - `bytesPerFrame` = channelCount (1 U8 byte per channel per byte-rate frame).
     */
    override fun open(): Result<RealizedFormat> {
        if (audioTrack != null) {
            return Result.success(
                RealizedFormat(
                    sampleRateHz = byteRateHz,
                    encoding = encodingDsd,
                    sharingMode = SHARING_MODE_SHARED_SENTINEL,
                    bytesPerFrame = bytesPerFrame,
                )
            )
        }

        val bufferSizeBytes = computeDsdBufferSizeBytes(probedMinBytes)
        val channelMask = if (channelCount == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO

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
                        .setSampleRate(bitClockHz)
                        .setEncoding(encodingDsd) // may throw NoSuchMethodException or IAE on some frameworks
                        .setChannelMask(channelMask)
                        .build()
                )
                .setBufferSizeInBytes(bufferSizeBytes)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
        } catch (e: Exception) {
            Log.e(TAG, "HereticalDsdAudioTrackSink.open(): AudioTrack build failed — " +
                "bitClockHz=$bitClockHz encodingDsd=$encodingDsd buffer=${bufferSizeBytes}B", e)
            return Result.failure(
                IllegalStateException(
                    "HereticalDsdAudioTrackSink.open(): AudioTrack construction failed for " +
                        "bitClockHz=$bitClockHz encodingDsd=$encodingDsd", e,
                )
            )
        }

        if (preferredDevice != null) {
            val routed = track.setPreferredDevice(preferredDevice)
            if (!routed) {
                track.release()
                return Result.failure(
                    IllegalStateException(
                        "HereticalDsdAudioTrackSink.open(): setPreferredDevice failed for " +
                            "id=${preferredDevice.id} (${preferredDevice.productName})",
                    )
                )
            } else {
                Log.d(TAG, "open: pinned to ${preferredDevice.productName} (id=${preferredDevice.id})")
            }
        }

        audioTrack = track
        Log.d(TAG, "open: DSD AudioTrack created — bitClock=$bitClockHz byteRate=$byteRateHz " +
            "encodingDsd=$encodingDsd buffer=${bufferSizeBytes}B channelCount=$channelCount")

        return Result.success(
            RealizedFormat(
                sampleRateHz = byteRateHz,
                encoding = encodingDsd,
                sharingMode = SHARING_MODE_SHARED_SENTINEL,
                bytesPerFrame = bytesPerFrame,
            )
        )
    }

    /** Start playback and register the routing listener. */
    override fun start(): Result<Unit> {
        val track = audioTrack
            ?: return Result.failure(IllegalStateException("start() called before open()"))
        return try {
            lumPlayStartNs = System.nanoTime()   // a timestamp older than this predates play(): stale
            track.play()
            lumBegin()

            // Register the routing listener when either callback needs it — onRoutingChanged
            // for diagnostics re-emit, OR onDsdRouteViolation for runtime wired-only enforcement.
            // In production both are always non-null; the union guard is a correctness insurance.
            if (onRoutingChanged != null || onDsdRouteViolation != null) {
                val initialDevice = track.routedDevice
                val initialRoute = HereticalAudioTrackSink.mapDeviceInfoToRoute(
                    initialDevice, btProfile = null, btCodecDisplayName = null,
                )
                val initialName = initialDevice?.productName?.toString()
                Log.d(TAG, "start: initial routed device type=${initialDevice?.type} " +
                    "productName=$initialName → route=$initialRoute")
                onRoutingChanged?.invoke(initialRoute, initialName)
                _postureFlow.value = HereticalPosture.Resigned(initialRoute.toRouteKind())
                if (NativeDsdEligibility.shouldStopDsdOnRouteChange(
                        deviceNonNull = initialDevice != null,
                        mappedRoute = initialRoute,
                    )
                ) {
                    Log.w(TAG, "start: DSD initial route is not WiredHeadset - " +
                        "route=$initialRoute device=${initialDevice?.type}; aborting before writes")
                    onDsdRouteViolation?.invoke()
                    return Result.failure(
                        IllegalStateException(
                            "HereticalDsdAudioTrackSink.start(): initial route is not WiredHeadset",
                        )
                    )
                }

                val listener = AudioRouting.OnRoutingChangedListener { router ->
                    val device = router?.routedDevice
                    val route = HereticalAudioTrackSink.mapDeviceInfoToRoute(
                        device, btProfile = null, btCodecDisplayName = null,
                    )
                    val name = device?.productName?.toString()
                    Log.d(TAG, "OnRoutingChangedListener: device type=${device?.type} name=$name → route=$route")
                    onRoutingChanged?.invoke(route, name)
                    _postureFlow.value = HereticalPosture.Resigned(route.toRouteKind())
                    // The wired-only contract is enforced at
                    // SELECTING time but NOT at runtime — a live route departure to BT/Speaker
                    // keeps writing ENCODING_DSD to an ineligible transducer (noise) and the badge
                    // asserts "NATIVE DSD · BLUETOOTH" (false fidelity claim).
                    // Fix: on a DEFINITE non-eligible route (device non-null AND route !is Wired),
                    // dispatch a stop. Null/unknown devices (transient async window) are ignored
                    // to avoid false-stops — mirrors the DEFINITE-mismatch-only discipline in
                    // recoverDeadAudioTrack. The callback dispatches on a non-blocking coroutine
                    // (scope.launch { pipeline.stop() }) so we never block the routing thread.
                    if (NativeDsdEligibility.shouldStopDsdOnRouteChange(
                            deviceNonNull = device != null,
                            mappedRoute = route,
                        )
                    ) {
                        Log.w(TAG, "OnRoutingChangedListener: DSD route departed WiredHeadset — " +
                            "route=$route device=${device?.type} → stopping session")
                        onDsdRouteViolation?.invoke()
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

    override fun pause(): Result<Unit> = try {
        audioTrack?.pause()
        lumSetPlaying(false)
        Result.success(Unit)
    } catch (e: IllegalStateException) {
        Log.w(TAG, "AudioTrack.pause() threw", e)
        Result.failure(e)
    }

    /**
     * Resume (un-pause) playback by calling [AudioTrack.play].
     *
     * Exposed because [HereticalDsdStreamingSession] needs to resume the track after its own
     * pause-poll loop exits, but [audioTrack] is private. Mirrors the pattern used by the
     * PCM sibling ([HereticalStreamingSession] calls `sink.audioTrack?.play()` via the
     * package-private field; the DSD sink provides this equivalent accessor).
     */
    open fun resumePlayback(): Result<Unit> = try {
        lumPlayStartNs = System.nanoTime()
        audioTrack?.play()
        lumSetPlaying(true)
        Result.success(Unit)
    } catch (e: IllegalStateException) {
        Log.w(TAG, "AudioTrack.play() (resume) threw", e)
        Result.failure(e)
    }

    override fun stop(): Result<Unit> = try {
        audioTrack?.stop()
        lumSetPlaying(false)
        Result.success(Unit)
    } catch (e: Exception) {
        Log.w(TAG, "AudioTrack.stop() threw", e)
        Result.failure(e)
    }

    override fun close() {
        lumPlaying = false
        luminousTap.close()   // release the ring; idempotent
        val track = audioTrack ?: run {
            _postureFlow.value = HereticalPosture.Closed
            return
        }
        audioTrack = null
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
            Log.d(TAG, "close: DSD AudioTrack released")
        }
        _postureFlow.value = HereticalPosture.Closed
    }

    /**
     * DEAD_OBJECT (-6) recovery: rebuild the AudioTrack IN PLACE without emitting [HereticalPosture.Closed].
     * Mirrors [HereticalAudioTrackSink.recreateForRecovery]; btProfile=null (DSD is not BT).
     */
    open fun recreateForRecovery(): Result<Unit> {
        // The new track's frame domain restarts at 0: bump the Luminous epoch to mark the discontinuity (a failed
        // write was never tapped; the re-issued chunk is tapped once, in the new domain).
        luminousTap.onRecreate()
        lumRateRefNs = 0L
        lumRateSuspect = false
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
                Log.d(TAG, "recreateForRecovery: dead DSD AudioTrack released (no Closed posture emitted)")
            }
        }
        val opened = open()
        if (opened.isFailure) {
            return Result.failure(
                opened.exceptionOrNull()
                    ?: IllegalStateException("recreateForRecovery: open() failed")
            )
        }
        return start()
    }


    /**
     * Write DSD bytes to the AudioTrack in blocking MODE_STREAM.
     *
     * @return Number of bytes written (positive), 0 (busy — caller retries), or negative error.
     */
    open fun write(buffer: ByteArray, offsetInBytes: Int, sizeInBytes: Int): Int {
        val track = audioTrack ?: return AudioTrack.ERROR_INVALID_OPERATION
        val written = track.write(buffer, offsetInBytes, sizeInBytes)
        if (written > 0) lumTapBytes(buffer, offsetInBytes, written) // Luminous: accepted bytes only
        return written
    }

    /**
     * [HereticalSink.writeBytes] implementation — delegates to the concrete [write] overload.
     */
    override fun writeBytes(bytes: ByteArray, offsetInBytes: Int, sizeInBytes: Int): WriteResult {
        val track = audioTrack ?: return WriteResult.Closed
        val written = track.write(bytes, offsetInBytes, sizeInBytes)
        if (written > 0) lumTapBytes(bytes, offsetInBytes, written)
        return if (written >= 0) WriteResult.Consumed(written) else WriteResult.Error(written)
    }

    /**
     * DSD is a 1-bit bitstream; float writes have no place on this sink.
     *
     * @throws IllegalStateException always.
     */
    override fun writeFloat(frames: FloatArray, frameCount: Int): WriteResult =
        throw IllegalStateException(
            "HereticalDsdAudioTrackSink.writeFloat() must never be called — DSD is a 1-bit bitstream; " +
                "use writeBytes() / write() only."
        )

    // ── Luminous tap helpers (control thread only: the pacing thread, never a real-time thread) ─────────

    /** Take the ring for this sink (first start only) and mark the route playing. Never throws. */
    private fun lumBegin() {
        if (!luminousTap.isOpen) {
            // Stamp domain = byte frames; stampsPerSecond = the byte rate (bit clock / 8).
            if (!luminousTap.open(byteRateHz, channelCount, NativeLuminousBridge.KIND_DSD_BYTE, 8, 0)) return
        }
        lumSetPlaying(true)
    }

    private fun lumSetPlaying(playing: Boolean) {
        lumPlaying = playing
        lumPublish(force = true)
    }

    private fun lumTapBytes(buffer: ByteArray, offsetInBytes: Int, bytesAccepted: Int) {
        if (!luminousTap.isOpen || channelCount <= 0) return
        luminousTap.onAcceptedBytes(buffer, offsetInBytes, bytesAccepted / channelCount)
        lumPublish(force = false)
    }

    /**
     * Publish the route's heard position, at most every 20 ms unless [force], lease-gated exactly as the PCM
     * sink (see HereticalAudioTrackSink.lumPublish). The AudioTrack's counters are BIT-CLOCK frames, so the
     * timestamp frame and the head are divided by 8 into the byte-frame stamp domain.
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
                        // AudioTimestamp.framePosition carries a 32-bit position (bit-clock frames: 190 s at DSD512):
                        // unwrap it as the head is unwrapped, from the tap's cursor in bit-clock frames, THEN divide by 8.
                        val low = ts.framePosition and 0xFFFFFFFFL
                        val cursorBitsTs = luminousTap.acceptedFrames * 8L
                        tsFrame = ((((cursorBitsTs - low + (1L shl 31)) shr 32) shl 32) + low) / 8L
                        tsTime = ts.nanoTime
                    }
                }
                // Seed the 32-bit head's high word from the tap's cursor (in bit-clock frames), then convert.
                val head = track.playbackHeadPosition.toLong() and 0xFFFFFFFFL
                val cursorBits = luminousTap.acceptedFrames * 8L
                val hi = ((cursorBits - head + (1L shl 31)) shr 32) shl 32
                val extBits = hi + head
                haveFb = true
                fb = extBits / 8L
                // Plausibility (see the fields): a head that does not run at byteRateHz within 2x means the /8
                // reading is wrong on this device; publish nothing while playing, once-logged, for the epoch.
                if (lumPlaying) {
                    if (lumRateRefNs == 0L) {
                        lumRateRefNs = now
                        lumRateRefBits = extBits
                    } else if (now - lumRateRefNs >= 1_000_000_000L) {
                        val rate = (extBits - lumRateRefBits) / 8.0 / ((now - lumRateRefNs) / 1e9)
                        if (rate > 2.0 * byteRateHz || rate < byteRateHz / 2.0) {
                            lumRateSuspect = true
                            if (!lumRateWarned) {
                                lumRateWarned = true
                                Log.w(TAG, "Luminous placement disabled: head/8 runs at $rate B/s, byte rate $byteRateHz")
                            }
                        }
                        lumRateRefNs = now
                        lumRateRefBits = extBits
                    }
                } else {
                    lumRateRefNs = 0L   // paused: the next play measures afresh
                }
                if (lumRateSuspect && lumPlaying) {
                    haveTs = false
                    haveFb = false
                }
            } catch (t: IllegalStateException) {
                Log.w(TAG, "lumPublish: track unavailable", t)
            }
        }
        luminousTap.publishPlacement(haveTs, tsFrame, tsTime, haveFb, fb, lumPlaying, now, lumPlayStartNs)
    }


    private fun com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute.toRouteKind(): RouteKind =
        when (this) {
            is com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute.Speaker -> RouteKind.Speaker
            is com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute.Wired -> RouteKind.WiredHeadset
            is com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute.UsbShared -> RouteKind.UsbShared
            is com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute.Bluetooth -> RouteKind.Bluetooth
        }
}
