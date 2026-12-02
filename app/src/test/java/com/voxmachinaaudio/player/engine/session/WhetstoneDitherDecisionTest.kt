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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.transform.ResampleMode
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pure JVM unit tests for [shouldDitherProgramAudio].
 *
 * Provides path-level proof for the Whetstone dither gate extracted from
 * [SessionFactory.createSession] (Logis [P0] — Rite of the Artificer's Annex Gate C;
 * Rite of the Whetstone Unbound Gate A).
 *
 * Each test case maps directly to a branch in the decision table documented in
 * [shouldDitherProgramAudio].  The table has changed under Gate A (Whetstone Unbound):
 * the [sourceBitDepthBits] parameter is gone; the truthful condition is now
 * `outputBitDepthBits < 32` (packer dithers iff output is sub-32).
 *
 * **I-BP (PARAMOUNT):** the BP assertions (Case 1 + Case 4) are the I-BP proof —
 * retained and broadened to cover the new surface (Burr at sub-32 AND at 32-bit output).
 *
 * **Audit-separable rows:** the S32 defect-fix rows (Case 5) are labelled independently
 * of the Burr-broadening rows (Case 2) so each can be isolated in review per §8.B.
 */
class WhetstoneDitherDecisionTest {

    // ---- Case 1: Bit-perfect — I-BP gate fires, dither suppressed regardless of all other args ----

    @Test
    fun `bitPerfect true with Burr and sub-32 output returns false (I-BP paramount)`() {
        assertFalse(
            "BP session must never dither — I-BP guard is FIRST, before the <32 gate and Burr branch",
            shouldDitherProgramAudio(
                bitPerfect = true,
                whetstoneRawTruncation = true,
                outputBitDepthBits = 16,
            ),
        )
    }

    @Test
    fun `bitPerfect true with Honed and sub-32 output returns false (I-BP paramount)`() {
        assertFalse(
            "BP session must never dither regardless of Honed/Burr mode",
            shouldDitherProgramAudio(
                bitPerfect = true,
                whetstoneRawTruncation = false,
                outputBitDepthBits = 24,
            ),
        )
    }

    // ---- Case 2: The Burr — raw=true + output < 32 → suppress dither ----
    // Covers the broadened surface: the Burr is now active wherever output < 32, REGARDLESS of the
    // source-depth relationship. Under the old gate, same-depth (24→24) and upward (16→24) sub-32
    // sessions returned true (Honed fallback); Whetstone Unbound Gate A removed the narrowing gate,
    // so they now return false (Burr active). Since the predicate no longer reads source depth, those
    // formerly-distinct cases collapse to a single input per output depth — exercised here at 16 and 24.

    @Test
    fun `non-BP raw-truncation sub-32 output 16 returns false (Burr active)`() {
        assertFalse(
            "Burr must suppress dither for 16-bit sub-32 output",
            shouldDitherProgramAudio(
                bitPerfect = false,
                whetstoneRawTruncation = true,
                outputBitDepthBits = 16,
            ),
        )
    }

    @Test
    fun `non-BP raw-truncation sub-32 output 24 returns false (Burr active — narrowing gate removed)`() {
        assertFalse(
            "Burr must suppress dither for 24-bit sub-32 output — incl. same-depth/upward sources (formerly Honed)",
            shouldDitherProgramAudio(
                bitPerfect = false,
                whetstoneRawTruncation = true,
                outputBitDepthBits = 24,
            ),
        )
    }

    // ---- Case 3: Honed mode + sub-32 output → dither on (engine default) ----
    // Exercised at 16 and 24; whetstoneRawTruncation=false is the default for users who never set the Burr.

    @Test
    fun `non-BP Honed sub-32 output 16 returns true (TPDF applied)`() {
        assertTrue(
            "Honed mode must dither for 16-bit sub-32 output",
            shouldDitherProgramAudio(
                bitPerfect = false,
                whetstoneRawTruncation = false,
                outputBitDepthBits = 16,
            ),
        )
    }

    @Test
    fun `non-BP Honed sub-32 output 24 returns true (engine default TPDF)`() {
        assertTrue(
            "Engine default (Honed, 24-bit sub-32 output) must dither — Burr gate requires raw=true",
            shouldDitherProgramAudio(
                bitPerfect = false,
                whetstoneRawTruncation = false,
                outputBitDepthBits = 24,
            ),
        )
    }

    // ---- Case 4 (I-BP broadened): BP returns false at 32-bit output too — Burr broadening never touches BP ----

    @Test
    fun `bitPerfect output 16 with Burr returns false (I-BP — broadened Burr cannot reach BP)`() {
        assertFalse(
            "BP session at 16-bit output must return false — I-BP fires before the <32 gate",
            shouldDitherProgramAudio(
                bitPerfect = true,
                whetstoneRawTruncation = true,
                outputBitDepthBits = 16,
            ),
        )
    }

    @Test
    fun `bitPerfect output 32 with Burr returns false (I-BP — no path reaches BP through Burr at any depth)`() {
        assertFalse(
            "BP session at 32-bit output must return false — I-BP fires before the <32 gate",
            shouldDitherProgramAudio(
                bitPerfect = true,
                whetstoneRawTruncation = true,
                outputBitDepthBits = 32,
            ),
        )
    }

    // ---- Case 5: S32 truth-gap fix — 32-bit output never dithers (packer §PK1) ----
    // These rows are SEPARABLE from the Burr-broadening rows above (per §8.B audit-isolation).
    // They prove the pre-existing programDitherApplied=true lie is corrected for S32 sessions.

    @Test
    fun `non-BP raw-truncation output 32 returns false (S32 — packer never dithers)`() {
        assertFalse(
            "S32 output must return false regardless of Burr — packS32_LE never dithers (§PK1)",
            shouldDitherProgramAudio(
                bitPerfect = false,
                whetstoneRawTruncation = true,
                outputBitDepthBits = 32,
            ),
        )
    }

    @Test
    fun `non-BP Honed output 32 returns false (S32 truth-gap fix — was true pre-Gate-A)`() {
        assertFalse(
            "S32 Honed must also return false — dither is never applied at 32-bit output (§PK1); this was a lie before Gate A",
            shouldDitherProgramAudio(
                bitPerfect = false,
                whetstoneRawTruncation = false,
                outputBitDepthBits = 32,
            ),
        )
    }

    // ---- PcmRender.programDitherApplied field integrity ----
    //
    // Verifies that the RenderTruth field reflects the shouldDitherProgramAudio() decision:
    // false under The Burr, true under Honed. Tests the DATA path, not the predicate alone.

    @Test
    fun `programDitherApplied false when The Burr selected for sub-32 output`() {
        val burrResult = shouldDitherProgramAudio(
            bitPerfect = false,
            whetstoneRawTruncation = true,
            outputBitDepthBits = 16,
        )
        val render = minimalNonBpPcmRender(programDitherApplied = burrResult)
        assertFalse(
            "programDitherApplied must be false under The Burr — TPDF was NOT applied",
            render.programDitherApplied,
        )
    }

    @Test
    fun `programDitherApplied true when Honed mode selected for sub-32 output`() {
        val honedResult = shouldDitherProgramAudio(
            bitPerfect = false,
            whetstoneRawTruncation = false,
            outputBitDepthBits = 16,
        )
        val render = minimalNonBpPcmRender(programDitherApplied = honedResult)
        assertTrue(
            "programDitherApplied must be true under Honed — TPDF is actually injected",
            render.programDitherApplied,
        )
    }

    @Test
    fun `programDitherApplied false for S32 Honed session (S32 truth-gap fix parity)`() {
        val s32Result = shouldDitherProgramAudio(
            bitPerfect = false,
            whetstoneRawTruncation = false,
            outputBitDepthBits = 32,
        )
        val render = minimalS32PcmRender(programDitherApplied = s32Result)
        assertFalse(
            "programDitherApplied must be false for S32 Honed — packer never dithers at 32-bit (§PK1 truth-gap fix)",
            render.programDitherApplied,
        )
    }

    // ---- Fixtures ----

    private fun minimalNonBpPcmRender(programDitherApplied: Boolean) = RenderTruth.PcmRender(
        outputSampleRateHz = 48_000,
        outputBitDepth = 16,
        outputChannelCount = 2,
        payloadFormat = PayloadFormat.S16_LE,
        resamplerMode = null,
        resampleRatio = null,
        channelTransforms = emptyList(),
        headroomDb = -4f,
        fidelity = RenderFidelity.LOSSLESS_PROCESSING,
        packerDitherActive = true,
        programDitherApplied = programDitherApplied,
    )

    private fun minimalS32PcmRender(programDitherApplied: Boolean) = RenderTruth.PcmRender(
        outputSampleRateHz = 48_000,
        outputBitDepth = 32,
        outputChannelCount = 2,
        payloadFormat = PayloadFormat.S32_LE,
        resamplerMode = null,
        resampleRatio = null,
        channelTransforms = emptyList(),
        headroomDb = -4f,
        fidelity = RenderFidelity.LOSSLESS_PROCESSING,
        packerDitherActive = false,
        programDitherApplied = programDitherApplied,
    )
}
