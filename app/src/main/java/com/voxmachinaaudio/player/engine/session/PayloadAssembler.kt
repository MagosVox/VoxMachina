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

import com.voxmachinaaudio.player.audio.PackedAudioBuffer

/**
 * Abstracts the source-read → DSP → pack path for the pacing loop.
 *
 * Each pipeline domain implements this interface. The unified pacing loop
 * in [PacedStreamingSession] delegates payload assembly to the assembler,
 * keeping timing/drift/pause/seek/snapshot logic in one place.
 *
 * Implementations: FloatPayloadAssembler, IntegerPayloadAssembler, DopPayloadAssembler, DsdNativePayloadAssembler.
 */
interface PayloadAssembler {

    /**
     * Read source data, apply DSP (if applicable), pack to transport format.
     *
     * @param chunkFrames Maximum frames to read this chunk.
     * @param packedBuf Pre-allocated output buffer (full chunk size). Used for
     *   zero-allocation hot path when [chunkFrames] equals the session's framesPerChunk.
     * @return [AssembleResult.Produced] with the packed buffer and the packed frame count,
     *   [AssembleResult.Exhausted] on source EOS, [AssembleResult.Starved] on transient
     *   empty read (decoder hasn't produced data yet), or [AssembleResult.Held] when a Passage's
     *   hold took the whole chunk.
     */
    fun assembleChunk(chunkFrames: Int, packedBuf: ByteArray): AssembleResult

    /**
     * Produce silence for pause maintenance and pre-roll.
     *
     * @param framesPerChunk Chunk size in frames.
     * @param bytesPerFrame Transport bytes per frame.
     * @param packedBuf Pre-allocated output buffer.
     * @return [PackedAudioBuffer] containing formatted silence.
     */
    fun assembleSilence(framesPerChunk: Int, bytesPerFrame: Int, packedBuf: ByteArray): PackedAudioBuffer

    /**
     * Seek to a frame position. Returns the actual frame the source landed on.
     *
     * Default: identity (returns requested frame). Override for DSD assemblers
     * where DSF block alignment may snap the position.
     *
     * @param frame Target frame position (0-based, session-domain frames).
     * @return Actual frame position after any alignment snap.
     */
    fun seekTo(frame: Long): Long = frame

    /** True when the underlying source has signaled end-of-stream. */
    val isExhausted: Boolean

    /**
     * True while the assembler still owes frames after the source's end: DSP stages that delay the stream (the
     * graphic EQ and the room convolver, each its block + taps - 1) hold the last program frames and their ring-out
     * until zeros are fed through them. The pacing loop must not take its end-of-stream exit while this is true. Default: nothing owed.
     */
    val owesTail: Boolean get() = false

    /**
     * A seek voids an armed end-of-stream tail: the stages may install their pending edges again, and a later end of stream
     * arms a fresh tail. The pacing loop calls it on every seek, whatever EOS clear it takes. Pacing thread only. Default:
     * nothing armed.
     */
    fun disarmTail() {}

    /** Clear exhaustion state so Phase 1 doesn't exit immediately after Phase 2 seek re-entry.
     *  The producer's async seek will reset the buffer properly; this just prevents the race. */
    fun clearExhaustion() {}
}

/** Result of a single chunk assembly attempt. */
sealed interface AssembleResult {
    /** Chunk produced successfully. [framesProduced] is the PACKED frame count (charter A4: bytes = frames x bpf). */
    data class Produced(
        val packed: PackedAudioBuffer,
        val framesProduced: Int,
    ) : AssembleResult

    /** Source has reached end-of-stream. */
    data object Exhausted : AssembleResult

    /** Source temporarily starved — decoder hasn't produced data yet. */
    data object Starved : AssembleResult

    /**
     * The chunk's frames entered the Passage's hold and none were packed (the hold
     * fills before it slides). Not a stall and not starvation: the read succeeded, so the loop refreshes its
     * read clock, writes nothing and reads on. Produced only by [FloatPayloadAssembler] with a host in HOLD, so
     * never off Wide.
     */
    data object Held : AssembleResult
}
