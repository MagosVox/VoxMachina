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

import com.voxmachinaaudio.player.audio.dsd.BufferedDsdPcmPipeline
import com.voxmachinaaudio.player.audio.dsd.DsdByteReader
import com.voxmachinaaudio.player.audio.dsd.DsdJoinKey
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.dsd.ModulatedStreamSpec
import com.voxmachinaaudio.player.audio.dsd.ModulatingDsdByteReader
import com.voxmachinaaudio.player.audio.source.BufferedByteSourcePipeline
import com.voxmachinaaudio.player.audio.source.BufferedSourcePipeline
import com.voxmachinaaudio.player.audio.source.SourceFormat
import java.util.concurrent.CountDownLatch

/**
 * Generic pipeline payload for prewarm handoff and queue commands.
 *
 * Two lifecycle shapes:
 * - [ProducerPayload] — float and integer. Backed by a producer thread + ring buffer.
 *   Has [readyLatch] (producer signals when buffer is primed), [requestStop] (stops
 *   producer thread), [requestSeek] (signals producer to seek).
 * - [StreamPayload] — DoP and DSD Native. Backed by a [DsdByteReader] (interface;
 *   widened from [DsdByteSource] to accommodate [HttpDsdByteSource]).
 *   No producer thread, no latch (stream is ready immediately after open+skip).
 *   Seekability is per-implementation: local [DsdByteSource] is seekable;
 *   [HttpDsdByteSource] (network DSD) is NOT seekable. Callers
 *   MUST consult [DsdByteReader.isSeekable] before issuing seek operations.
 *   Lifecycle: [StreamPayload.close] closes the underlying stream.
 *
 * - [ModulatedPayload] - the modulated DSD (PCM modulated to a native DSD
 *   wire). A SIBLING arm, deliberately NOT a [StreamPayload]: a [StreamPayload] carries a non-null
 *   [DsdStreamInfo] that the swap arm publishes as the active DSD stream info (driving the source
 *   metadata and `sourceIsDsd`), and a PCM source has no DSD file to describe - fabricating one would
 *   make the FLAC read as a DSD file everywhere. Every exhaustive `when` over this type names the
 *   modulated arm and every `is StreamPayload` / `is NativePayload` site declares its modulated
 *   handling (pinned by `ModulatedPayloadCensusTest`).
 *
 * - [DsdJoinPayload] - the same-format gapless DSD-to-PCM JOIN form: the next
 *   track as a canonicalised byte reader only, to be crossed to beneath the live track's ONE decimator. A SIBLING
 *   arm, not a [ProducerPayload]: it has no pipeline, no producer thread and no ring (the live track's own carry them),
 *   so nothing in the producer lifecycle (latch, stop, seek) applies to it. Every exhaustive `when` over this type
 *   names it, and every `is DsdPcmFloatPayload` site declares its join handling (pinned by the join census test).
 *
 * [PrewarmController][com.voxmachinaaudio.player.engine.queue.PrewarmController]
 * releases all four: [ProducerPayload] via [requestStop], [StreamPayload] via [close],
 * [ModulatedPayload] via [ModulatedPayload.close], [DsdJoinPayload] via [DsdJoinPayload.close].
 */
sealed interface SessionPayload {

    /**
     * Release this payload's resources. Dispatches to the correct lifecycle:
     * - [ProducerPayload]: stops the producer thread via bounded [ProducerPayload.stopAndJoin]
     * - [StreamPayload]: closes the DSD byte source via [StreamPayload.close]
     * - [ModulatedPayload]: closes the modulating reader (and with it the decoder and the unit)
     * - [DsdJoinPayload]: closes the canonicalised byte reader (idempotent; a crossed reader is the pipeline's)
     *
     * Uses stopAndJoin instead of requestStop to ensure the producer
     * thread exits before the payload is considered released. Prevents zombie threads.
     *
     * Safe to call on any payload type without knowing the concrete subtype.
     */
    fun release() {
        when (this) {
            is ProducerPayload -> stopAndJoin()
            is StreamPayload -> close()
            is ModulatedPayload -> close()
            is DsdJoinPayload -> close()
        }
    }


    /**
     * Payload backed by a producer thread + ring buffer pipeline.
     * Both float and integer bypass share this lifecycle shape.
     */
    sealed interface ProducerPayload : SessionPayload {
        val format: SourceFormat
        val readyLatch: CountDownLatch
        fun requestStop()
        fun stopAndJoin(timeoutMs: Long = 500)
        fun requestSeek(framePosition: Long)
    }

    /** Float32 pipeline — standard DSP domain (EQ, headroom, packing). */
    data class FloatPayload(val pipeline: BufferedSourcePipeline.Pipeline) : ProducerPayload {
        override val format: SourceFormat get() = pipeline.format
        override val readyLatch: CountDownLatch get() = pipeline.readyLatch
        override fun requestStop() = pipeline.requestStop()
        override fun stopAndJoin(timeoutMs: Long) = pipeline.stopAndJoin(timeoutMs)
        override fun requestSeek(framePosition: Long) = pipeline.requestSeek(framePosition)
    }

    /** Integer bypass pipeline — raw PCM bytes, no float conversion. */
    data class IntegerPayload(val pipeline: BufferedByteSourcePipeline.Pipeline) : ProducerPayload {
        override val format: SourceFormat get() = pipeline.format
        override val readyLatch: CountDownLatch get() = pipeline.readyLatch
        override fun requestStop() = pipeline.requestStop()
        override fun stopAndJoin(timeoutMs: Long) = pipeline.stopAndJoin(timeoutMs)
        override fun requestSeek(framePosition: Long) = pipeline.requestSeek(framePosition)
    }

    /**
     * DSD→PCM decimator pipeline — sovereign decimator wrapped in producer thread + ring buffer.
     * Float domain output, but backed by [BufferedDsdPcmPipeline] (synchronous seek for
     * DSF block-aligned truth). Carries [targetFrames] settled at prewarm time (§PS5).
     * [dsdiffChannelOrderWitnessed]: the file's declared DSDIFF channel order was resolved (the reorder wrapper
     * consumed it), carried so the readout of a swapped-in track says "Witnessed" only when it was.
     */
    data class DsdPcmFloatPayload(
        val pipeline: BufferedDsdPcmPipeline.Pipeline,
        override val format: SourceFormat,
        val targetFrames: Long,
        val dsdiffChannelOrderWitnessed: Boolean = false,
    ) : ProducerPayload {
        override val readyLatch: CountDownLatch get() = pipeline.readyLatch
        override fun requestStop() = pipeline.requestStop()
        override fun stopAndJoin(timeoutMs: Long) = pipeline.stopAndJoin(timeoutMs)
        override fun requestSeek(framePosition: Long) { pipeline.requestSeek(framePosition) }
    }


    /**
     * Payload backed by a raw DSD byte stream. No producer thread — the pacing
     * loop's assembler reads directly from [dsdByteSource] on each chunk.
     * Ready immediately after construction (stream already open + skipped to dataOffset).
     *
     * [dsdByteSource] is a [DsdByteReader], so [HttpDsdByteSource], which implements
     * [DsdByteReader] directly, fits. All consumers ([BufferedDsdByteSourcePipeline],
     * [SwappableDsdByteSource], [DopPayloadAssembler], [DsdNativePayloadAssembler],
     * [PacedStreamingSession]) accept [DsdByteReader].
     */
    sealed interface StreamPayload : SessionPayload {
        val dsdByteSource: DsdByteReader
        val streamInfo: DsdStreamInfo
        val dsdRate: DsdRate
        fun close() = dsdByteSource.close()
    }

    /** DoP payload — DSD-over-PCM at carrier rate. */
    data class DopPayload(
        override val dsdByteSource: DsdByteReader,
        override val streamInfo: DsdStreamInfo,
        override val dsdRate: DsdRate,
    ) : StreamPayload

    /** DSD Native payload — raw DSD bytes to RAW_DATA alt. */
    data class NativePayload(
        override val dsdByteSource: DsdByteReader,
        override val streamInfo: DsdStreamInfo,
        override val dsdRate: DsdRate,
    ) : StreamPayload


    /**
     * Modulated-DSD payload: the prewarmed / staged next track of a
     * modulated session - a fresh, UNSTARTED [ModulatingDsdByteReader] (one reader per track; the swap
     * arm wraps it in its own pipeline, exactly as it wraps a native payload's byte source), the
     * [ModulatedStreamSpec] describing the chain it modulates through (its target is [dsdRate]).
     *
     * A sibling of [SessionPayload.StreamPayload], not a member: it has no `DsdStreamInfo` (the source is
     * PCM) and must never be treated as a DSD file. [close] releases the reader and, through it, the
     * decoder and the native unit; it is idempotent.
     */
    data class ModulatedPayload(
        val reader: ModulatingDsdByteReader,
        val spec: ModulatedStreamSpec,
    ) : SessionPayload {
        /** The DSD rate this track is modulated to: the spec's target, never a second copy of it. */
        val dsdRate: DsdRate get() = spec.target

        fun close() = reader.close()
    }

    // --- Join payload (same-format gapless DSD-to-PCM, one decimator across tracks) ---

    /**
     * Join-form DSD-to-PCM payload. The prewarm builds it INSTEAD of a
     * [DsdPcmFloatPayload] only when there is a live engine DSD-to-PCM pipeline whose decimator key matches [joinKey]
     * (the pipeline exposes it; `activeDsdStreamInfo` is not consulted). It carries:
     *  - [reader]: the track's CANONICALISED byte reader ([com.voxmachinaaudio.player.audio.dsd.CanonicalDsdByteReader]
     *    over the declared-count clamp), opened and positioned at the first byte, its first chunk already pre-read by the prewarm ([primedDsdReader]) - no decimator, no thread, no ring;
     *  - [durationMs] and [targetFrames] (frames at the decimator output [format] rate, floor(S / R));
     *  - [joinKey] (dsdRateHz, channelCount) - bit order and DSDIFF channel order are not keys;
     *  - [format]: the decimated PCM shape the track will have (the readout, the session resampler staging and the Wide
     *    conform stages read it, exactly as for [DsdPcmFloatPayload]);
     *  - [dsdiffChannelOrderWitnessed]: the file declared DSDIFF channel order was resolved (the adapter consumed it),
     *    carried per segment into the commit so the readout says "Witnessed" only when it was.
     *
     * The bridge stages it as a continuation ticket on the live pipeline; if that is refused at stage time (the pipeline
     * went terminal, ended its hold or declared no successor, or the swappable is gone) the bridge builds the LEGACY
     * [DsdPcmFloatPayload] over this same reader and stages that (a stage-time fallback builds the legacy
     * handle; it never releases to a cold start). A join
     * payload that reaches a cold start or an immediate cut is never adopted: it is released and built cold.
     * [close] is idempotent.
     */
    data class DsdJoinPayload(
        val reader: DsdByteReader,
        val joinKey: DsdJoinKey,
        val format: SourceFormat,
        val durationMs: Long,
        val targetFrames: Long,
        val dsdiffChannelOrderWitnessed: Boolean,
    ) : SessionPayload {
        fun close() = reader.close()
    }
}
