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

// NOT a mirror: this is the ONLY PCM-domain DSDIFF channel reorder, and it serves the Wayward lane alone. The
// engine lane has no PCM-domain copy: it canonicalises
// the channel order in the byte domain (audio/dsd/CanonicalDsdByteReader). Wayward segregation still applies: zero
// audio.*/engine.* imports permitted in this file - see HereticalSegregationTest.
package com.voxmachinaaudio.player.heretical.transform

import com.voxmachinaaudio.player.heretical.dsd.DsdToPcmSource
import com.voxmachinaaudio.player.heretical.source.SeekablePcmSource

/**
 * Wraps a decimator [SeekablePcmSource] (production: always [DsdToPcmSource])
 * and permutes its per-frame interleaved PCM from file-declared channel order
 * into canonical (WAVEX) order, per the resolved `{layout, permutation}` from
 * [DsdiffChannelOrderResolver].
 *
 * **Typed against [SeekablePcmSource], not the concrete [DsdToPcmSource]**, so
 * this class can be exercised on the host JVM against a fake seekable source in
 * tests without pinning a real native decimator. Every production call site
 * passes a real [DsdToPcmSource] — the width-authority invariant below reads
 * [channelCount] off THAT real instance regardless of the static parameter type.
 *
 * The Engine's **first LIVE
 * channel permutation** (WavPack-DSD is refuse-only; the
 * WavPack reference encoder canonicalizes at encode time, so
 * no WavPack-side remap is needed).
 *
 * ## Placement
 *
 * Sits BETWEEN [DsdToPcmSource] (the decimator) and
 * `HereticalSessionFactory.conformChannels` (the multichannel→stereo downmix
 * entry point). [MultichannelToStereoPcmSource] and [DownmixCoefficients] stay
 * untouched downstream — they keep reading canonical-order channels exactly as
 * before; this wrapper is the only thing that changes.
 *
 * ## [SeekablePcmSource] — BINDING INVARIANT
 *
 * This class MUST implement [SeekablePcmSource], delegating [seekTo] to the
 * wrapped [DsdToPcmSource]. A plain `PcmFloatSource` decorator would erase the
 * concrete seekable type; the heretical seek path gates behind
 * `baseSource as? SeekablePcmSource` (`HereticalSessionFactory.kt` — the
 * comment there already documents this exact hazard for the pre-existing
 * conform wrapper). Without this, seek would silently drop on EVERY
 * multichannel DSD file this wrapper touches — including the identity/no-op
 * cohort, since [wrapDsdiffChannelReorder] always constructs this wrapper for
 * a [DsdiffChannelOrderResolution.Resolved] order, whether or not the
 * permutation happens to be identity.
 *
 * ## Width / order split — BINDING INVARIANT
 *
 * [channelCount] is read from the WRAPPED [upstream] source
 * ([DsdToPcmSource.channelCount]) — never from the
 * carrier. The [permutation] itself is the ONLY thing taken from
 * `DsdStreamInfo.declaredChannelOrder`. The constructor guard below refuses
 * (throws) when the permutation's length disagrees with the wrapped source's
 * authoritative channel count — this composes the reorder *on top of* the
 * Engine's channel-count authority, not around it.
 *
 * ## Identity no-op
 *
 * When [permutation] is the identity mapping (declared order already equals
 * canonical order), [readInterleaved] delegates straight through to [upstream]
 * with zero copying — byte-identical output.
 *
 * ## Scratch discipline
 *
 * The permutation scratch buffer follows [MultichannelToStereoPcmSource]'s
 * precedent shape — grown lazily to the largest
 * `requestedFrames` seen and never shrunk. The heretical DSP chain reads with
 * a single fixed chunk size (`CHUNK_FRAMES`) for the life of the session, so
 * in practice the buffer allocates once at first read and never again — no
 * pacing-thread per-chunk allocation.
 *
 * Mirror-duplicated from `audio/transform/` (charter.H1) — never shared,
 * zero cross-imports between the two arms; diff on DSP/transport changes.
 */
class DsdiffChannelReorderPcmSource(
    private val upstream: SeekablePcmSource,
    permutation: List<Int>,
) : SeekablePcmSource {

    init {
        require(permutation.size == upstream.channelCount) {
            "DSDIFF declared-order permutation length=${permutation.size} does not match " +
                "wrapped decimator channelCount=${upstream.channelCount} (G6 count authority)"
        }
    }

    /** `permutation[fileChannelIndex] == canonicalChannelIndex` (resolver contract). */
    private val permutation: IntArray = permutation.toIntArray()

    private val isIdentity: Boolean = this.permutation.withIndex().all { (fileIdx, canonicalIdx) ->
        fileIdx == canonicalIdx
    }

    // Same shape as MultichannelToStereoPcmSource's growable scratch: grows to the largest
    // requestedFrames seen, stable thereafter.
    // Unused entirely on the isIdentity fast path (no allocation ever occurs).
    private var scratch = FloatArray(0)

    override val sampleRateHz: Int get() = upstream.sampleRateHz
    override val channelCount: Int get() = upstream.channelCount
    override val sourceBitDepth: Int get() = upstream.sourceBitDepth
    override val isExhausted: Boolean get() = upstream.isExhausted

    override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
        if (isIdentity) {
            // Byte-identical pass-through — no permutation math, no scratch touch.
            return upstream.readInterleaved(target, requestedFrames)
        }

        val ch = channelCount
        val samplesNeeded = requestedFrames * ch
        if (scratch.size < samplesNeeded) {
            scratch = FloatArray(samplesNeeded)
        }

        val framesRead = upstream.readInterleaved(scratch, requestedFrames)
        if (framesRead == 0) return 0

        for (f in 0 until framesRead) {
            val base = f * ch
            for (fileIdx in 0 until ch) {
                target[base + permutation[fileIdx]] = scratch[base + fileIdx]
            }
        }
        return framesRead
    }

    override fun seekTo(framePosition: Long) {
        // Delegate to the wrapped decimator. This wrapper holds no
        // temporal state of its own (pure per-frame permutation) — nothing to reset.
        upstream.seekTo(framePosition)
    }

    override fun close() {
        upstream.close()
    }
}

/**
 * Apply the DSDIFF declared-channel-order resolution to [upstream] at the
 * decimator-construction site.
 *
 * - `null` (no CHNL order was witnessed — the overwhelming majority of the
 *   field, since the dominant ripper `sacd_extract` writes WAVEX with no CHNL
 *   ID list) → returns [upstream] UNCHANGED, no wrapper constructed at all.
 *   This is the unchanged path, byte-for-byte AND `===`-identical — no new
 *   object enters the chain, so any downstream reference-identity check stays
 *   exactly as true/false as it was before the wrapper existed.
 * - [DsdiffChannelOrderResolution.Resolved] → wraps in
 *   [DsdiffChannelReorderPcmSource], which internally no-ops when the
 *   permutation is identity but is still, per the seekable invariant, ALWAYS present
 *   and ALWAYS seekable-transparent.
 * - [DsdiffChannelOrderResolution.Refused] → throws
 *   [DsdiffChannelOrderRefusedException] — the Engine refuses the file rather
 *   than fold a guessed order. Callers propagate this to
 *   their existing session-failure surfacing path (never a silent downmix).
 */
fun wrapDsdiffChannelReorder(
    upstream: SeekablePcmSource,
    declaredChannelOrder: DsdiffChannelOrderResolution?,
): SeekablePcmSource = when (declaredChannelOrder) {
    null -> upstream
    is DsdiffChannelOrderResolution.Resolved ->
        DsdiffChannelReorderPcmSource(upstream, declaredChannelOrder.permutation)
    is DsdiffChannelOrderResolution.Refused -> throw DsdiffChannelOrderRefusedException(
        refusalCause = declaredChannelOrder.cause,
    )
}
