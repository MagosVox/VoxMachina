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

// V.6-field-fix: Rewritten for the RG-only HereticalGainStage (V.6-A slim).
// V.6-sweep-fix FIX 3: setRuntimeScalars + runtimeScalarsRef removed from production code
//   (dead in production; live path is updateGainState). Tests updated accordingly:
//   - Test 3 (liveness): now uses updateGainState directly (the only live update path).
//   - Test 4 (clear runtime override): rephrased as "second updateGainState supersedes first",
//     which is the meaningful invariant in the absence of a separate runtime-scalars branch.
package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.session.GainState
import com.voxmachinaaudio.player.heretical.session.HereticalGainStage
import com.voxmachinaaudio.player.heretical.source.PcmFloatSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Crusade of the Wayward Rite V.6-D12 — gain stage liveness (D6 / V.6-A RG-only).
 *
 * ## What these tests guard (V.6-sweep-fix FIX 3 revision)
 *
 * V.6-sweep-fix FIX 3 removed [HereticalGainStage.setRuntimeScalars] and the
 * [runtimeScalarsRef] dead-code path. [updateGainState] is now the sole live-update path.
 * Tests are updated to reflect the trimmed API surface.
 *
 * 1. **Symmetric application** — the RG scalar is applied equally to ALL samples:
 *    even-indexed (left channel) and odd-indexed (right channel) get the SAME factor.
 * 2. **RG boost (> 1.0) is applied** — a boost scalar is not clamped to 1.0 at the stage.
 * 3. **Live update via [updateGainState]** — pushing a new [GainState] before the next
 *    chunk changes the applied gain without a session restart (liveness).
 * 4. **Second [updateGainState] supersedes the first** — calling updateGainState twice
 *    applies only the most-recent [GainState] at the next chunk boundary.
 * 5. **Unity gain** — all samples numerically unchanged when rgLinear = 1.0.
 * 6. **Intra-chunk ramp** — the stage ramps from prevScalar to the new target; the last
 *    frame in the chunk is closest to the target.
 *
 * ## What was removed (V.6-sweep-fix FIX 3)
 *
 * - setRuntimeScalars calls (method removed from HereticalGainStage).
 * - runtimeScalarsRef-override branch assertions.
 * - Test 3 rewritten: liveness is now via updateGainState (the only live path).
 * - Test 4 rewritten: supersession of one updateGainState by another.
 *
 * Origin: Campaign V.6-D12 / V.6-field-fix rewrite / V.6-sweep-fix FIX 3 revision.
 */
class GainStageLivenessTest { // V.6-sweep-fix FIX 3: revised for trimmed API

    companion object {
        private const val FRAMES_PER_CHUNK = 512
    }

    // ── Fake upstream ─────────────────────────────────────────────────────────────────

    /**
     * Fake [PcmFloatSource] that emits a constant interleaved stereo signal.
     * Each frame: left = [leftValue], right = [rightValue].
     */
    private class ConstantStereoSource(
        private val leftValue: Float = 1.0f,
        private val rightValue: Float = 1.0f,
    ) : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = 2
        override val sourceBitDepth = 32
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int {
            for (f in 0 until requestedFrames) {
                target[f * 2]     = leftValue
                target[f * 2 + 1] = rightValue
            }
            return requestedFrames
        }
        override fun close() {}
    }

    // ── Helper: read one chunk from the stage ─────────────────────────────────────────

    private fun readChunk(stage: HereticalGainStage, frames: Int = FRAMES_PER_CHUNK): FloatArray {
        val buf = FloatArray(frames * 2)
        stage.readInterleaved(buf, frames)
        return buf
    }

    // ── Test 1: symmetric RG scalar — even and odd indices get the same factor ────────

    /**
     * With rgLinear = 0.5f (−6 dB attenuation), ALL samples must be scaled by 0.5.
     * Both even (left) and odd (right) indices must equal approximately 0.5 × input.
     *
     * This verifies the V.6-A symmetric application: no per-channel divergence.
     */
    @Test
    fun rgScalar_symmetric_evenAndOddIndicesEqualFactor() { // V.6-field-fix
        val rgLinear = 0.5f
        val inputValue = 1.0f
        val upstream = ConstantStereoSource(leftValue = inputValue, rightValue = inputValue)
        val stage = HereticalGainStage(
            upstream = upstream,
            initialGainState = GainState(rgLinear = rgLinear),
        )

        val buf = readChunk(stage, frames = FRAMES_PER_CHUNK)

        // Examine the last frame (ramp has converged to rgLinear at the end of the chunk).
        val lastBase = (FRAMES_PER_CHUNK - 1) * 2
        val lastLeft  = buf[lastBase]
        val lastRight = buf[lastBase + 1]

        // Both must be ≈ rgLinear * inputValue.
        assertEquals(
            "Symmetric RG scalar: left at end of ramp must ≈ rgLinear * input = ${rgLinear * inputValue}. Got $lastLeft.",
            rgLinear * inputValue, lastLeft, 0.02f,
        )
        assertEquals(
            "Symmetric RG scalar: right at end of ramp must ≈ rgLinear * input = ${rgLinear * inputValue}. Got $lastRight.",
            rgLinear * inputValue, lastRight, 0.02f,
        )

        // The two channels must be equal — symmetric application, no per-channel divergence.
        assertEquals(
            "V.6-A symmetric: even-index (L) and odd-index (R) outputs must be equal. " +
                "Got lastLeft=$lastLeft, lastRight=$lastRight.",
            lastLeft, lastRight, 1e-5f,
        )
    }

    // ── Test 2: RG boost (> 1.0) is applied and may exceed unity ─────────────────────

    /**
     * With rgLinear = 1.5f (a boost), output samples must exceed the input value.
     *
     * Guards that rgLinear > 1.0 is not silently clamped to 1.0 at the gain stage.
     * Clamping here would prevent normalisation boosts from reaching the AudioTrack.
     */
    @Test
    fun rgBoost_exceedsUnity_isApplied() { // V.6-field-fix
        val rgLinear = 1.5f
        val inputValue = 0.5f
        val upstream = ConstantStereoSource(leftValue = inputValue, rightValue = inputValue)
        val stage = HereticalGainStage(
            upstream = upstream,
            initialGainState = GainState(rgLinear = rgLinear),
        )

        val buf = readChunk(stage, frames = FRAMES_PER_CHUNK)

        val lastBase = (FRAMES_PER_CHUNK - 1) * 2
        val outLeft  = buf[lastBase]
        val outRight = buf[lastBase + 1]

        assertEquals(
            "RG boost: left at end of ramp must ≈ rgLinear * input = ${rgLinear * inputValue}. Got $outLeft.",
            rgLinear * inputValue, outLeft, 0.02f,
        )
        assertEquals(
            "RG boost: right at end of ramp must ≈ rgLinear * input = ${rgLinear * inputValue}. Got $outRight.",
            rgLinear * inputValue, outRight, 0.02f,
        )
        // Output must exceed input — boost must not be clamped.
        assertTrue(
            "RG boost ($rgLinear) must produce output > input ($inputValue). " +
                "If this fails, rgLinear is being clamped to 1.0. Got outLeft=$outLeft.",
            outLeft > inputValue,
        )
    }

    // ── Test 3: updateGainState liveness — changes gain on the next chunk boundary ────

    /**
     * [HereticalGainStage.updateGainState] must change the applied RG scalar on the
     * NEXT chunk boundary without a session restart (liveness via the sole live-update path).
     *
     * V.6-sweep-fix FIX 3: was "setRuntimeScalars liveness"; rewritten to use [updateGainState]
     * which is the only live update path now that [setRuntimeScalars] has been removed.
     *
     * Flow:
     * 1. Construct with unity gain (rgLinear = 1.0).
     * 2. Read chunk → output near 1.0.
     * 3. Push new state via [updateGainState(GainState(rgLinear = 0.3f))].
     * 4. Read second chunk → output must reflect 0.3 (not 1.0).
     */
    @Test
    fun updateGainState_liveness_changesGainOnNextChunk() { // V.6-sweep-fix FIX 3
        val inputValue = 1.0f
        val upstream = ConstantStereoSource(leftValue = inputValue, rightValue = inputValue)
        val stage = HereticalGainStage(
            upstream = upstream,
            initialGainState = GainState(rgLinear = 1.0f),
        )

        // First chunk: unity gain — both channels near 1.0.
        val chunk1 = readChunk(stage, frames = FRAMES_PER_CHUNK)
        val lastBase1 = (FRAMES_PER_CHUNK - 1) * 2
        assertEquals("First chunk, left near unity.", 1.0f, chunk1[lastBase1], 0.02f)
        assertEquals("First chunk, right near unity.", 1.0f, chunk1[lastBase1 + 1], 0.02f)

        // Push a new GainState via updateGainState — the only live update path (V.6-sweep-fix FIX 3).
        val newRg = 0.3f
        stage.updateGainState(GainState(rgLinear = newRg)) // V.6-sweep-fix FIX 3

        // Second chunk: must reflect the new scalar at end of ramp.
        val chunk2 = readChunk(stage, frames = FRAMES_PER_CHUNK)
        val lastBase2 = (FRAMES_PER_CHUNK - 1) * 2
        val outLeft2  = chunk2[lastBase2]
        val outRight2 = chunk2[lastBase2 + 1]

        assertEquals(
            "After updateGainState(0.3f): left at end of ramp must ≈ 0.3. Got $outLeft2.",
            newRg, outLeft2, 0.02f,
        )
        assertEquals(
            "After updateGainState(0.3f): right at end of ramp must ≈ 0.3. Got $outRight2.",
            newRg, outRight2, 0.02f,
        )
        // Both channels must be equal — symmetric scalar.
        assertEquals(
            "After updateGainState: L and R must be equal (symmetric RG). " +
                "Got outLeft2=$outLeft2, outRight2=$outRight2.",
            outLeft2, outRight2, 1e-5f,
        )
    }

    // ── Test 4: second updateGainState supersedes the first ──────────────────────────

    /**
     * Calling [HereticalGainStage.updateGainState] twice applies only the most-recent state
     * at the next chunk boundary.
     *
     * V.6-sweep-fix FIX 3: rephrased from "updateGainState clears runtimeScalars override"
     * (which tested a now-removed branch). The meaningful invariant is: the second
     * updateGainState wins over the first when both are applied before the next readInterleaved.
     */
    @Test
    fun updateGainState_secondCallSupersedes_firstCall() { // V.6-sweep-fix FIX 3
        val upstream = ConstantStereoSource(leftValue = 1.0f, rightValue = 1.0f)
        val stage = HereticalGainStage(
            upstream = upstream,
            initialGainState = GainState(rgLinear = 1.0f),
        )

        // First update: 0.5.
        stage.updateGainState(GainState(rgLinear = 0.5f))

        // Second update (supersedes): 0.25.
        stage.updateGainState(GainState(rgLinear = 0.25f))

        // The second state must apply on the next chunk.
        val buf = readChunk(stage, frames = FRAMES_PER_CHUNK)
        val lastBase = (FRAMES_PER_CHUNK - 1) * 2
        val outLeft  = buf[lastBase]
        val outRight = buf[lastBase + 1]

        // At end of ramp both channels ≈ 0.25 (from rgLinear = 0.25, input = 1.0).
        assertEquals(
            "After two updateGainState calls: left at end of ramp must ≈ 0.25 (the second call wins). Got $outLeft.",
            0.25f, outLeft, 0.02f,
        )
        assertEquals(
            "After two updateGainState calls: right at end of ramp must ≈ 0.25 (the second call wins). Got $outRight.",
            0.25f, outRight, 0.02f,
        )
        // Must NOT be 0.5 (the first, superseded call).
        assertTrue(
            "Second updateGainState must supersede first: output must not be near 0.5. " +
                "Got outLeft=$outLeft — first update was not superseded.",
            abs(outLeft - 0.5f) > 0.1f,
        )
    }

    // ── Test 5: unity gain — all samples numerically unchanged ───────────────────────

    /**
     * With rgLinear = 1.0, the stage is a pass-through. All samples must equal the
     * input within epsilon (the ramp is 1.0 → 1.0, so it is constant throughout).
     */
    @Test
    fun unityGain_outputEqualsInput() { // V.6-field-fix
        val inputLeft  = 0.7f
        val inputRight = 0.3f
        val upstream = ConstantStereoSource(leftValue = inputLeft, rightValue = inputRight)
        val stage = HereticalGainStage(
            upstream = upstream,
            initialGainState = GainState(rgLinear = 1.0f),
        )

        val buf = readChunk(stage, frames = FRAMES_PER_CHUNK)

        // Every sample should equal the input — ramp is constant at 1.0.
        for (frame in 0 until FRAMES_PER_CHUNK) {
            val base = frame * 2
            assertEquals(
                "Unity gain: left at frame $frame should equal input $inputLeft. Got ${buf[base]}.",
                inputLeft, buf[base], 1e-5f,
            )
            assertEquals(
                "Unity gain: right at frame $frame should equal input $inputRight. Got ${buf[base + 1]}.",
                inputRight, buf[base + 1], 1e-5f,
            )
        }
    }

    // ── Test 6: intra-chunk ramp — last frame closest to target ──────────────────────

    /**
     * TA1: a stage born at 0.2 over a constant 1.0: every sample of the first chunk, sample 0 included, is 0.2.
     * TA2: a levelled song begins at its level: no burst at full level on the first frames.
     * TA3: local contract of the gain stage: the initial state is the level already held, not a target.
     * Breaks caught: a first chunk ramping from unity to the song's level.
     */
    @Test
    fun firstFrameOfANewStage_isAlreadyAtTheInitialLevel() {
        val stage = HereticalGainStage(
            upstream = ConstantStereoSource(leftValue = 1.0f, rightValue = 1.0f),
            initialGainState = GainState(rgLinear = 0.2f),
        )

        val buf = readChunk(stage, frames = FRAMES_PER_CHUNK)

        assertEquals("sample 0", 0.2f, buf[0], 0f)
        assertEquals("sample 0, right", 0.2f, buf[1], 0f)
        for (i in buf.indices) assertEquals("sample $i", 0.2f, buf[i], 1e-6f)
    }

    /**
     * TA1: born at 0.2, updated to 0.8 after one chunk: the next chunk starts at 0.2, climbs, and the one after is 0.8.
     * TA2: a level change during a song slides, without a step.
     * TA3: local contract of the gain stage: an update is ramped over one chunk.
     * Breaks caught: the ramp removed together with the initial one.
     */
    @Test
    fun aLaterLevelChange_stillRamps() {
        val stage = HereticalGainStage(
            upstream = ConstantStereoSource(leftValue = 1.0f, rightValue = 1.0f),
            initialGainState = GainState(rgLinear = 0.2f),
        )
        readChunk(stage, frames = FRAMES_PER_CHUNK)

        stage.updateGainState(GainState(rgLinear = 0.8f))
        val ramped = readChunk(stage, frames = FRAMES_PER_CHUNK)
        val after = readChunk(stage, frames = FRAMES_PER_CHUNK)

        val last = (FRAMES_PER_CHUNK - 1) * 2
        assertEquals("the ramp starts at the old level", 0.2f, ramped[0], 1e-6f)
        assertEquals("half way", 0.5f, ramped[FRAMES_PER_CHUNK], 1e-3f)
        assertTrue("it ends near the new level, ${ramped[last]}", ramped[last] > 0.79f && ramped[last] < 0.8f)
        assertEquals("then holds it", 0.8f, after[0], 1e-6f)
    }
}
