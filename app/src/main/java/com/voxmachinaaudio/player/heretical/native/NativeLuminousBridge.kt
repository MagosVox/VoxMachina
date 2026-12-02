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

// NOT A COPY: the PRODUCER-side JNI bridge to the Luminous ring. Its counterpart, audio/NativeLuminousBridge.kt, is the
// READER's bridge: a different set of native entry points with no shared body, so the pair is a counterpart and not a
// transcription, and carries no register row. Shaped after heretical/native/NativeConvolverBridge.kt: heretical code imports no audio.*.
// HERETICAL DELTA: direct System.loadLibrary instead of the UsbIsoJniBridge trampoline.
package com.voxmachinaaudio.player.heretical.native

/**
 * The heretical PRODUCER's JNI bridge to the Luminous ring (native
 * `luminous_ring.h`). Used by the AudioTrack sink, whose pacing thread taps the samples the track accepted. The
 * AAudio sink needs no bridge: its tap lives inside `aaudio_sink.cpp`'s data callback.
 *
 * A producer is a native handle: opening it takes the ring's owner token (displacing any prior owner), closing it
 * releases the token. Every call is non-real-time (the AudioTrack pacing thread); none blocks beyond a short
 * bounded wait inside the native taker. Every native entry point has a crash firewall: a native fault surfaces
 * as a failure return, never an exception.
 *
 * Library load is direct (same .so as the USB transport, EQ and resampler).
 */
internal object NativeLuminousBridge {

    /** Route ids (native `Route`). */
    const val ROUTE_AUDIO_TRACK = 3

    /** Sample containers (native `SampleKind`). */
    const val KIND_S16 = 1
    const val KIND_S24_PACKED = 2
    const val KIND_S32 = 3
    const val KIND_F32 = 4

    /** ENCODING_DSD: 1 byte (8 bits) per channel; reduced to pulse density. */
    const val KIND_DSD_BYTE = 7

    /**
     * Take the ring and configure the tap. [depthBits] is the EFFECTIVE depth (ignored for [KIND_F32]);
     * [msbJustified] says the effective bits sit at the top of the container; [originDepthBits] (for [KIND_F32]
     * only) is the integer depth the float originated at, or 0 for a float origin / unknown. Returns a handle > 0,
     * or 0 on an invalid format.
     */
    @JvmStatic
    external fun nativeProducerOpen(
        route: Int,
        sampleRateHz: Int,
        channelCount: Int,
        kind: Int,
        depthBits: Int,
        msbJustified: Boolean,
        originDepthBits: Int,
    ): Long

    /** Release the owner token and free the producer. Idempotent. */
    @JvmStatic
    external fun nativeProducerClose(handle: Long)

    /**
     * Tap [frames] float frames starting at [offsetFloats] of [buf]; the first frame sits at stream position
     * [cursorFrames] (frames accepted by this track since it was created). Read-only on [buf]. Returns without
     * touching [buf] when the ring is disarmed. Returns whether the ring is ARMED (a reader holds the lease).
     */
    @JvmStatic
    external fun nativeTapFloats(handle: Long, buf: FloatArray, offsetFloats: Int, frames: Int, cursorFrames: Long): Boolean

    /** As [nativeTapFloats] for packed integer bytes starting at [offsetBytes]. */
    @JvmStatic
    external fun nativeTapBytes(handle: Long, buf: ByteArray, offsetBytes: Int, frames: Int, cursorFrames: Long): Boolean

    /** Bump the ring epoch (track recreate). */
    @JvmStatic
    external fun nativeProducerBumpEpoch(handle: Long)

    /**
     * R7 placement with the native per-epoch latch (`Producer::PublishPlacement`). The timestamp pair and the
     * fallback clock (playback head) are offered together; native decides which to publish: a timestamp unless it
     * predates [playStartNs] or runs backward; the fallback only until the first timestamp of the epoch; at
     * pause the last timestamp extrapolated to [nowNs] and clamped to [writtenFrames]. All times are
     * `System.nanoTime`. Returns whether the ring is ARMED.
     */
    @JvmStatic
    external fun nativePublishPlacement(
        handle: Long,
        haveTimestamp: Boolean,
        tsFrame: Long,
        tsTimeNs: Long,
        haveFallback: Boolean,
        fallbackFrame: Long,
        playing: Boolean,
        nowNs: Long,
        writtenFrames: Long,
        playStartNs: Long,
    ): Boolean

    /** Whether a reader currently holds the lease (one relaxed load). */
    @JvmStatic
    external fun nativeIsArmed(handle: Long): Boolean

    // HERETICAL DELTA: Direct load -- no UsbIsoJniBridge trampoline.
    private val _loaded: Unit = run {
        System.loadLibrary("voxmachina_secundus_transport")
    }
}
