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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.BytePassthroughFormatter
import com.voxmachinaaudio.player.audio.PackedAudioBuffer
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.diagnostics.IntegrityLedger
import com.voxmachinaaudio.player.audio.source.PcmByteSource
import com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource

/**
 * Integer-domain payload assembler: readBytes → BytePassthroughFormatter.
 *
 * No headroom, no EQ — integer bypass is bit-perfect. The formatter handles
 * structural formatting only (e.g., 24-bit in 32-bit container zero-padding).
 *
 * Used by the unified pacing loop in [PacedStreamingSession] for
 * [PipelineDomain.INTEGER_PASSTHROUGH][com.voxmachinaaudio.player.audio.source.PipelineDomain.INTEGER_PASSTHROUGH] sessions.
 *
 * ### Mono-dupe source CRC semantics
 *
 * When [byteSource] is a [MonoToStereoByteSource] (mono-dupe session), [assembleChunk]
 * hashes a **modeled padded reference** into [sourceCrc]: the upstream mono bytes
 * ([MonoToStereoByteSource.lastReadMonoBytes]) run through [BytePassthroughFormatter]
 * with a 1-channel [StreamSpec] — NOT the raw un-padded mono bytes, and NOT the full
 * post-wrap stereo chunk. This conforms mono-dupe to the general integer BP pattern
 * (padded reference vs post-gain transport stride) while keeping the wrapper witnessed:
 * Kotlin observes the wrapper's INPUT (modeled through the padding it must carry);
 * native observes the wrapper's OUTPUT through interleave-stride, post-gain.
 * The [sourceBytesHashed] counter continues to advance by `packed.bytes.size` (stereo
 * size) to preserve ledger correlation semantics.
 *
 * For non-mono-dupe sessions, the existing full-chunk hash of post-format bytes
 * is unchanged.
 */
class IntegerPayloadAssembler(
    private val byteSource: PcmByteSource,
    private val spec: StreamSpec,
    private val framesPerChunk: Int,
    private val sourceBytesPerSample: Int,
    private val bytesPerFrame: Int,
    /** Ledger: ring buffer for source-to-transport checkpoint correlation. */
    val ledger: IntegrityLedger = IntegrityLedger(16),
) : PayloadAssembler {

    private val readByteBuf = ByteArray(framesPerChunk * byteSource.bytesPerFrame)

    /** Sealed Witness: running CRC32 of source bytes.
     *
     * For mono-dupe sessions ([byteSource] is [MonoToStereoByteSource]): hashes the
     * **modeled padded reference** — the upstream mono bytes (via
     * [MonoToStereoByteSource.lastReadMonoBytes]) run through [BytePassthroughFormatter]
     * with a 1-channel [StreamSpec] — NOT the raw un-padded mono bytes, and NOT the
     * post-wrap stereo chunk. This makes the Kotlin source CRC independent of the
     * wrapper's own output while matching the padded wire byte-for-byte, enabling the
     * native-side post-gain L/R comparison to witness the wrapper itself, correctly,
     * for every padded token.
     *
     * For all other integer sessions: hashes the full post-format stereo chunk
     * (same bytes that enter the reservoir — critical for checkpoint match).
     */
    val sourceCrc = java.util.zip.CRC32()
    var sourceBytesHashed = 0L

    /** Cached reference to the upstream [MonoToStereoByteSource], if present.
     *  Null for non-mono-dupe sessions. Used to tap [MonoToStereoByteSource.lastReadMonoBytes]
     *  without repeated `as?` casts in the hot path. */
    private val monoToStereoWrapper: MonoToStereoByteSource? = byteSource as? MonoToStereoByteSource

    /** Mono-channel variant of [spec], used to model the padded per-channel reference
     *  for mono-dupe sessions. Precomputed once — never per-chunk. */
    private val monoRefSpec: StreamSpec? = monoToStereoWrapper?.let { spec.copy(channelCount = 1) }

    /** Pre-allocated scratch for the mono-dupe modeled padded reference.
     *  Sized for the padded output of a full chunk's worth of mono samples — mirrors the
     *  [readByteBuf] discipline: allocated once, reused across [assembleChunk] calls, never
     *  a per-chunk allocation.
     *  Gated behind the mono-dupe wrapper like [monoRefSpec] —
     *  non-mono-dupe sessions do not allocate tens of KB of scratch they never touch. */
    private val monoRefScratch: ByteArray? =
        monoToStereoWrapper?.let { ByteArray(framesPerChunk * spec.subslotSize) }

    override fun assembleChunk(chunkFrames: Int, packedBuf: ByteArray): AssembleResult {
        val actualFrames = byteSource.readBytes(readByteBuf, chunkFrames)

        if (actualFrames == 0) {
            return if (byteSource.isExhausted) AssembleResult.Exhausted
            else AssembleResult.Starved
        }

        val packed = if (actualFrames == framesPerChunk) {
            BytePassthroughFormatter.formatInto(
                readByteBuf, sourceBytesPerSample, actualFrames, spec, packedBuf,
            )
        } else {
            val partialOutput = ByteArray(actualFrames * bytesPerFrame)
            BytePassthroughFormatter.formatInto(
                readByteBuf, sourceBytesPerSample, actualFrames, spec, partialOutput,
            )
        }

        // Sealed Witness — Ledger: hash source bytes.
        // For mono-dupe sessions, hash the MODELED
        // PADDED reference — the upstream mono bytes (pre-wrap) run through the pipeline's
        // own formatter with a 1-channel spec — instead of the raw un-padded mono bytes or
        // the post-wrap stereo chunk. This avoids the tautological self-witness of a
        // wrapper-local per-chunk compare AND conforms mono-dupe to the general
        // pattern's padded-reference-vs-post-gain-transport shape: Kotlin observes the
        // wrapper's INPUT (modeled through the padding it must carry); native observes the
        // wrapper's OUTPUT through JNI through interleave-stride, post-gain. The wrapper
        // itself becomes one of the things being witnessed — correctly, for every padded
        // token (S24_IN_32, S16_IN_S24_3LE, S16_IN_4BYTE_SUBSLOT), not just direct-pass.
        //
        // sourceBytesHashed MUST advance by packed.bytes.size (stereo size) regardless of
        // session type — it is the ledger correlation key: native
        // g_integrity_bytes_hashed counts stereo bytes; lookup() matches on cumulative
        // stereo position. Advancing by mono size would break every ledger correlation.
        val monoBytes = monoToStereoWrapper?.lastReadMonoBytes()
        if (monoBytes != null && monoRefSpec != null && monoRefScratch != null) {
            // Mono-dupe session: hash the modeled padded per-channel reference (wrapper
            // INPUT run through the formatter, not the wrapper's own OUTPUT).
            val monoFrames = monoBytes.size / sourceBytesPerSample
            val ref = BytePassthroughFormatter.formatInto(
                monoBytes, sourceBytesPerSample, monoFrames, monoRefSpec, monoRefScratch,
            )
            // monoRefScratch is pre-allocated at framesPerChunk*subslotSize and reused — its
            // .size is the SCRATCH capacity, not the bytes this call actually populated. Hash
            // only the produced span (monoFrames frames, 1 channel, subslotSize each).
            val refLen = ref.frameCount * monoRefSpec.channelCount * monoRefSpec.subslotSize
            sourceCrc.update(ref.bytes, 0, refLen)
        } else {
            // Standard integer session: hash full post-format stereo chunk.
            // For S24_IN_32, this hashes the 4-byte padded samples — same bytes
            // the native checkpoint hashes on drain. Critical for match correctness.
            sourceCrc.update(packed.bytes, 0, packed.bytes.size)
        }
        sourceBytesHashed += packed.bytes.size  // always stereo size — see kdoc above
        ledger.append(sourceBytesHashed, sourceCrc.value)

        return AssembleResult.Produced(packed, actualFrames)
    }

    /** Sealed Witness: reset source CRC + ledger on seek.
     *  Called by pacing thread after a single native FlushReservoir CRC reset
     *  (seek path). Ledger generation bumps by +1 in lockstep with native.
     *  Post-seek evidence covers the new playback segment only.
     *  For T14 double-flush paths, use [resetIntegrityCrcsToGeneration]. */
    fun resetIntegrityCrcs() {
        sourceCrc.reset()
        sourceBytesHashed = 0L
        ledger.clear()
    }

    /** Sealed Witness: reset source CRC + ledger, slaving ledger generation
     *  to the authoritative native checkpoint generation [target]. Use after
     *  any native FlushReservoir sequence whose increment count is not
     *  guaranteed to be exactly one (e.g., T14 double-flush). */
    fun resetIntegrityCrcsToGeneration(target: Int) {
        sourceCrc.reset()
        sourceBytesHashed = 0L
        ledger.resetToGeneration(target)
    }

    override fun assembleSilence(framesPerChunk: Int, bytesPerFrame: Int, packedBuf: ByteArray): PackedAudioBuffer {
        // For integer PCM, zero bytes ARE correctly formatted silence in all formats.
        packedBuf.fill(0)
        return PackedAudioBuffer(packedBuf, framesPerChunk, 0)
    }

    override val isExhausted: Boolean get() = byteSource.isExhausted

    override fun clearExhaustion() {
        // Unwrap MonoToStereoByteSource before the
        // SwappableByteSource / BufferedPcmByteSource cast-ladder. Without this unwrap,
        // a mono-dupe integer session's byteSource is MonoToStereoByteSource — neither
        // existing as? branch matches, Elvis bottoms to null, and post-seek EOS-clear silently
        // stops firing (stale-exhaustion-after-seek bug class).
        val unwrapped = (byteSource as? com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource)
            ?.upstream ?: byteSource
        (unwrapped as? com.voxmachinaaudio.player.audio.source.SwappableByteSource)?.clearBufferEos()
            ?: (unwrapped as? com.voxmachinaaudio.player.audio.source.BufferedPcmByteSource)?.buffer?.resetForSeek()
    }

    /** Returns true if this assembler is wrapping a [MonoToStereoByteSource]
     *  (mono-dupe session). Used by [PacedStreamingSession.buildIntegrity] to
     *  gate the native L/R CRC comparison. */
    fun isMonoDupeSession(): Boolean = monoToStereoWrapper != null
}
