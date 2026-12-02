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

package com.voxmachinaaudio.player.audio.transform

import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.source.SeekablePcmByteSource

/**
 * Wraps a mono [PcmByteSource] and emits interleaved stereo by duplicating each
 * mono frame's bytes into identical left/right pairs.
 *
 * Byte-domain mirror of [MonoToStereoPcmSource] for the integer bypass pipeline.
 * Activation criterion: [upstream] [PcmByteSource.channelCount] must be exactly 1.
 * Emits [channelCount] = 2. Sample rate, bit depth, and frame count are preserved;
 * only the byte layout changes (each upstream frame becomes one two-channel output
 * frame at the same content).
 *
 * Implements [SeekablePcmByteSource]: [seekTo] casts upstream to
 * [SeekablePcmByteSource] and delegates. At dispatch time the actual seek is
 * driven through the [com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline]
 * seek request mechanism rather than through this wrapper's [seekTo]; the seek
 * delegation here exists for standalone test use and symmetry with the
 * float-side [MonoToStereoPcmSource] lifecycle.
 *
 * ### Transformation law
 *
 * For each upstream frame `i` of [bytesPerSample] bytes `B₀…B_{bps-1}`:
 * - Output bytes `[2i·bps … 2i·bps + bps)` = `B₀…B_{bps-1}` (L channel)
 * - Output bytes `[(2i+1)·bps … (2i+1)·bps + bps)` = `B₀…B_{bps-1}` (R channel)
 *
 * No gain change. No normalization. Pure byte duplication. End-of-stream
 * propagated exactly. Closing the transform closes the upstream source exactly once.
 *
 * ### Buffer discipline
 *
 * Uses a separate mono scratch buffer grown as needed (parallel to
 * [MonoToStereoPcmSource.monoScratch]). Upstream [readBytes] writes into the
 * scratch; the wrapper writes interleaved L=R into the caller's target.
 * In-place expansion is NOT performed — the byte interface does not guarantee that
 * the caller's target can also serve as upstream input.
 *
 * ### Upstream visibility
 *
 * [upstream] is `internal` so [com.voxmachinaaudio.player.engine.session.IntegerPayloadAssembler.clearExhaustion]
 * can unwrap via `as? MonoToStereoByteSource` without a separate interface, mirroring
 * the drain-swap handle pattern on the swappable layer.
 *
 * ### Last-read mono bytes accessor
 *
 * [lastReadMonoBytes] returns a defensive copy of the mono scratch content populated
 * during the most recent [readBytes] call. Used by
 * [com.voxmachinaaudio.player.engine.session.IntegerPayloadAssembler] to build the
 * Kotlin source CRC for mono-dupe sessions:
 * the upstream mono bytes returned here are run through the
 * pipeline's own [com.voxmachinaaudio.player.audio.BytePassthroughFormatter] with a
 * 1-channel spec to produce a **modeled padded reference**, NOT hashed raw and NOT the
 * wrapper's own stereo output. This breaks the tautological self-witness of a
 * wrapper-local compare: Kotlin observes the wrapper's INPUT (modeled through the
 * padding it must carry); native observes the wrapper's OUTPUT through JNI through
 * interleave-stride, **post-gain**. The wrapper itself becomes one of the things being
 * witnessed, correctly, for every padded token — not just direct-pass.
 *
 * ### Peer reference
 *
 * Float-domain peer: [MonoToStereoPcmSource] (same package).
 * Byte-domain swappable carrier: [com.voxmachinaaudio.player.audio.source.SwappableByteSource].
 */
class MonoToStereoByteSource(
    internal val upstream: PcmByteSource,
) : SeekablePcmByteSource {

    init {
        require(upstream.channelCount == 1) {
            "MonoToStereoByteSource requires mono upstream, got channelCount=${upstream.channelCount}"
        }
    }

    override val sampleRateHz: Int get() = upstream.sampleRateHz
    override val channelCount: Int get() = 2
    override val bitDepth: Int get() = upstream.bitDepth
    override val bytesPerSample: Int get() = upstream.bytesPerSample

    // Output bytesPerFrame = 2 channels × bytesPerSample (always derived from upstream).
    override val bytesPerFrame: Int get() = 2 * upstream.bytesPerSample

    override val isExhausted: Boolean get() = upstream.isExhausted

    // Reusable mono scratch buffer for upstream reads, grown as needed.
    // Separate from the caller's target; never aliases it.
    // Pre-sized to cover up to 8192-frame chunks at 32-bit (8192 × 4 = 32 768 bytes).
    // If a larger chunk is requested at runtime, the existing forward-only growth path
    // applies (degrades gracefully — allocates once then stabilises, does not fail).
    private var monoScratch = ByteArray(8192 * 4)

    // Tracks how many mono bytes were populated in the most recent readBytes call.
    // Used by lastReadMonoBytes() to return a correctly-sized defensive copy.
    private var lastMonoBytesCount = 0

    override fun readBytes(target: ByteArray, requestedFrames: Int): Int {
        val bps = upstream.bytesPerSample
        val monoBytesNeeded = requestedFrames * bps

        // Grow scratch as needed (forward-only, never shrinks).
        if (monoScratch.size < monoBytesNeeded) {
            monoScratch = ByteArray(monoBytesNeeded)
        }

        val actualFrames = upstream.readBytes(monoScratch, requestedFrames)
        if (actualFrames == 0) {
            lastMonoBytesCount = 0
            return 0
        }

        // Record how many mono bytes were populated this call (for lastReadMonoBytes accessor).
        lastMonoBytesCount = actualFrames * bps

        // Forward iteration: duplicate each upstream mono frame into L and R slots.
        // Reverse-iteration is a float-specific optimization (see MonoToStereoPcmSource:70-74)
        // that does not transfer to the byte domain — in-place expansion is not guaranteed.
        for (i in 0 until actualFrames) {
            val srcOff = i * bps
            val dstOffL = i * 2 * bps
            val dstOffR = dstOffL + bps
            monoScratch.copyInto(target, dstOffL, srcOff, srcOff + bps)
            monoScratch.copyInto(target, dstOffR, srcOff, srcOff + bps)
        }

        return actualFrames
    }

    /**
     * Returns a defensive copy of the mono bytes populated during the most recent
     * [readBytes] call, or `null` if no read has occurred yet (or the last read
     * returned 0 frames).
     *
     * Used by [com.voxmachinaaudio.player.engine.session.IntegerPayloadAssembler]
     * for mono-dupe source CRC hashing:
     * Kotlin hashes a **modeled padded reference** built from these
     * upstream mono bytes (formatted through a 1-channel spec, not hashed raw); native
     * hashes the post-wrap interleaved stereo through interleave-stride, **post-gain**.
     * The two observation paths share no transformer, making the wrapper itself one of
     * the things being witnessed — including the gain stage.
     *
     * The copy is defensive: the `monoScratch` buffer is reused across calls; a
     * direct reference would alias live mutable state and produce non-deterministic
     * results if the assembler reads it after a subsequent `readBytes` call.
     */
    internal fun lastReadMonoBytes(): ByteArray? {
        if (lastMonoBytesCount == 0) return null
        return monoScratch.copyOf(lastMonoBytesCount)
    }

    /**
     * Seek to [framePosition] in the upstream source.
     *
     * Frame positions are 1:1 between this wrapper and upstream because
     * duplication is intra-frame (output frame count == input frame count).
     *
     * Upstream must implement [SeekablePcmByteSource]; throws [IllegalStateException]
     * if it does not. At dispatch time the seek is driven through the pipeline-level
     * seek request mechanism (not through this method); [seekTo] is exercised in
     * standalone unit tests and symmetry-by-precedent with the float-side peer.
     */
    override fun seekTo(framePosition: Long) {
        (upstream as? SeekablePcmByteSource)?.seekTo(framePosition)
            ?: error(
                "MonoToStereoByteSource.seekTo: upstream is not SeekablePcmByteSource " +
                    "(got ${upstream::class.simpleName})"
            )
    }

    override fun close() {
        upstream.close()
    }
}
