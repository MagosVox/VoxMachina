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

package com.voxmachinaaudio.player.audio.diagnostics

import com.voxmachinaaudio.player.audio.ResamplerDescription
import com.voxmachinaaudio.player.audio.ResamplerStageDescription
import com.voxmachinaaudio.player.audio.transform.ResamplePlan
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.SessionClipCounts
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Even Interval G2, the truth surfaces: [ResamplerConfiguration.of] derives every figure from an injected
 * description (no literal), and [filterRowText] / [line] / [passbandEdge] / [keptModeLine] / [persistedModeFallbackLine] /
 * [confessionText] turn those fields into the words the Pipeline Card, Advanced Diagnostics and the export show.
 *
 * The fake description is a three-stage cascade at 44,100 -> 48,000 (P/Q = 160/147) whose every figure is hand-checkable:
 *  - stage 0: FFT lowpass (kind 3), 1,687 taps, FFT block 4,096, cut 0.98 of its Nyquist at 44.1 kHz, delay 843 input samples;
 *  - stage 1: polyphase 160/147 (kind 2), 28 taps per phase = 4,480 in the table, 44.1 kHz in, 48 kHz out;
 *  - stage 2: halfband up (kind 0), 31 taps, 44.1 kHz -> 88.2 kHz... (a second halfband, kind 1, closes the cascade).
 * Group delay 2,000 source frames = 2000 * 1000 / 44100 = 45.35 ms; block latency 4,096 source frames = 92.88 ms.
 * passbandEdge = cut * rateIn / nl - 1, nl = min(44100, 48000) / 2 = 22,050: 0.98 * 44100 / 22050 - 1 = 0.96.
 */
class ResamplerConfigurationCopyTest {

    private fun stage(kind: Int, p: Int = 1, q: Int = 1, rin: Int, rout: Int, taps: Int, block: Int = 0, tpp: Int = 0, cut: Double = 0.0, beta: Double = 0.0, delay: Double = 0.0) =
        ResamplerStageDescription(kind, p, q, rin, rout, taps, block, tpp, cut, beta, delay, tableBytes = 0L)

    private fun description(status: Int = 0, stages: List<ResamplerStageDescription> = listOf(
        stage(3, rin = 44_100, rout = 44_100, taps = 1_687, block = 4_096, cut = 0.98, beta = 9.0, delay = 843.0),
        stage(2, p = 160, q = 147, rin = 44_100, rout = 48_000, taps = 4_480, tpp = 28, cut = 0.5, beta = 8.0),
        stage(0, rin = 48_000, rout = 96_000, taps = 31),
        stage(1, rin = 96_000, rout = 48_000, taps = 31),
    )) = ResamplerDescription(
        status = status, groupDelaySourceFrames = 2_000.0, blockLatencySourceFrames = 4_096.0, tableBytes = 1L,
        workingSetBytes = 1L, perChannelBytes = 1L, ceilingBytes = 1L, ratioP = 160, ratioQ = 147, stages = stages,
    )

    // Distinct rate pair per test: `described` caches by (source, target, mode, channels), process-wide.
    private fun plan(src: Int, tgt: Int, mode: ResamplerFilterMode = ResamplerFilterMode.MATHEMATICAL) =
        ResamplePlan(sourceRateHz = src, targetRateHz = tgt, filterMode = mode)

    // TA1: a fake describe with FOUR stages (the brief's "3 stages" plus the closing halfband so the card's "2 halfbands" figure is exercised) yields exactly four stage rows in signal order with the
    //   description's own figures; tapCount = 1687 + 4480 + 31 + 31 = 6229; phaseCount = 160 (the polyphase P); tapsPerPhase = 28; passbandFactor = the narrowest positive cut (0.5);
    //   kaiserBeta = the largest (9.0); windowType "Kaiser"; the ms figures hand-checked: 2000 src frames at 44.1 kHz = 45.35 ms, 4096 = 92.88 ms; ratio 160/147; described = true;
    //   the filterMode is the PLAN's mode (the running one). The control: a describe that answers null yields described = false, zero figures and no stages, but the TRUE rates and mode.
    // TA2: the card shows what was built; a figure from a retired kernel (8192 taps, Blackman-Harris, 0.95) can no longer be shown for a cascade that has none of them.
    // TA3: ResamplerConfiguration.of (the one builder replacing the three literal builders), campaign section 2.4.
    @Test
    fun `of derives every field from the injected description, and says so when there is none`() {
        val seen = ArrayList<List<Int>>()
        val c = ResamplerConfiguration.of(plan(44_101, 48_001, ResamplerFilterMode.BRICKWALL), channels = 2) { s, t, m, ch ->
            seen.add(listOf(s, t, m, ch)); description()
        }
        assertEquals("describe is asked as (source, target, nativeMode, channels)", listOf(listOf(44_101, 48_001, 3, 2)), seen)
        assertEquals(4, c.stages.size)
        assertEquals(listOf(3, 2, 0, 1), c.stages.map { it.kind })
        assertEquals("tapCount is the sum of the stages' taps", 6_229, c.tapCount)
        assertEquals(c.stages.sumOf { it.taps }, c.tapCount)
        // the retired scalars (phase count, taps per phase, passband factor, beta, window) are gone: the figures live on the STAGES
        assertEquals(listOf(0, 28, 0, 0), c.stages.map { it.tapsPerPhase })
        assertEquals(listOf(0.98, 0.5, 0.0, 0.0), c.stages.map { it.cut })
        assertEquals(listOf(9.0, 8.0, 0.0, 0.0), c.stages.map { it.beta })
        assertEquals(listOf(160), c.stages.filter { it.kind == 2 }.map { it.p })
        assertEquals("BRICKWALL", c.filterMode)
        assertEquals(2_000.0 * 1000.0 / 44_101.0, c.groupDelayMs, 1e-9)
        assertEquals(4_096.0 * 1000.0 / 44_101.0, c.blockLatencyMs, 1e-9)
        assertEquals(45.35, c.groupDelayMs, 0.01)
        assertEquals(92.88, c.blockLatencyMs, 0.01)
        assertEquals(160, c.ratioP); assertEquals(147, c.ratioQ)
        assertTrue(c.described)

        val none = ResamplerConfiguration.of(plan(44_102, 48_002, ResamplerFilterMode.APODIZING), channels = 2) { _, _, _, _ -> null }
        assertFalse(none.described)
        assertEquals(0, none.tapCount); assertTrue(none.stages.isEmpty())
        assertEquals(44_102, none.sourceRateHz); assertEquals(48_002, none.targetRateHz)
        assertEquals("APODIZING", none.filterMode)
    }

    // TA1: the Filter row for the hand-built cascade at 44.1 -> 48 kHz equals, character for character,
    //   "Linear-phase cascade · 1687-tap FFT stage + polyphase, 28 taps per phase + 2 halfbands · passband to 0.96 of the lower Nyquist · 93 ms block latency"
    //   (taps from stage 0, tapsPerPhase from stage 1, two halfbands counted, edge 0.96 and 92.88 -> "93 ms" by the derivation above). The same fields with different figures
    //   (a fake with 2049 taps, 24/phase, cut 0.99, 8.8 ms of latency) render THOSE figures: the row is built from the fields, not from literals. The cascade name follows the RUNNING mode
    //   (MINIMUM_PHASE: "Minimum-phase cascade"; APODIZING: "Apodizing minimum-phase cascade"; BRICKWALL: "Linear-phase cascade").
    //   An undescribed configuration names only the mode and claims no figure.
    // TA2: a listener reads the filter the Engine actually runs, with its true figures.
    // TA3: ResamplerConfiguration.filterRowText (Pipeline Card, Advanced Diagnostics, export share it); voice by text role (readout: plain).
    @Test
    fun `the Filter row is built from the fields, not from literals`() {
        val exact = ResamplerConfiguration.of(plan(44_100, 48_000), channels = 2) { _, _, _, _ -> description() }
        assertEquals(
            "Linear-phase cascade · 1687-tap FFT stage + polyphase, 28 taps per phase + 2 halfbands · passband to 0.96 of the lower Nyquist · 93 ms block latency",
            exact.filterRowText(),
        )
        assertEquals(0.96, exact.passbandEdge()!!, 1e-12)

        val other = exact.copy(
            stages = listOf(
                ResamplerStageInfo(3, 1, 1, 44_100, 44_100, 2_049, 8_192, 0, 0.995, 9.0, 1_000.0),
                ResamplerStageInfo(2, 160, 147, 44_100, 48_000, 3_840, 0, 24, 0.5, 8.0, 0.0),
            ),
            blockLatencyMs = 8.8,
        )
        assertEquals(
            "Linear-phase cascade · 2049-tap FFT stage + polyphase, 24 taps per phase · passband to 0.99 of the lower Nyquist · 8.8 ms block latency",
            other.filterRowText(),
        )
        assertEquals("Minimum-phase cascade", exact.copy(filterMode = "MINIMUM_PHASE").cascadeName())
        assertEquals("Apodizing minimum-phase cascade", exact.copy(filterMode = "APODIZING").cascadeName())
        assertEquals("Linear-phase cascade", exact.copy(filterMode = "BRICKWALL").cascadeName())
        assertTrue(exact.copy(filterMode = "MINIMUM_PHASE").filterRowText().startsWith("Minimum-phase cascade · "))

        val bare = ResamplerConfiguration.of(plan(44_104, 48_004, ResamplerFilterMode.BRICKWALL), channels = 2) { _, _, _, _ -> null }
        assertEquals("Brickwall · cascade", bare.filterRowText())
    }

    // TA1: the stage line: the FFT stage "FFT lowpass · 1687 taps · FFT 4096 · 44.1 kHz → 44.1 kHz"; the polyphase "Polyphase 160/147 · 28 taps per phase (4480 in the table) · 44.1 kHz → 48 kHz";
    //   a halfband "Halfband up · 31 taps · 48 kHz → 96 kHz". Rates drop trailing zeros (formatKhz). passbandEdge is null without a sharp stage and null when the figure leaves (0, 1]
    //   (a cut that would give 1.04). Edge cases of formatMs: 8.8 ms keeps one decimal, 92.88 rounds to 93.
    // TA2: the per-stage lines of the diagnostics are the as-built stages, readable.
    // TA3: ResamplerStageInfo.line / kindName / formatKhz / formatMs / passbandEdge.
    @Test
    fun `stage lines and the passband edge are derived from the stage fields`() {
        val base = ResamplerConfiguration.of(plan(44_100, 48_000, ResamplerFilterMode.APODIZING), channels = 2) { _, _, _, _ -> description() }
        assertEquals("the stage rows are the description's", 4, base.stages.size)
        val s0 = ResamplerStageInfo(3, 1, 1, 44_100, 44_100, 1_687, 4_096, 0, 0.98, 9.0, 843.0)
        assertEquals("FFT lowpass · 1687 taps · FFT 4096 · 44.1 kHz → 44.1 kHz", s0.line())
        val s1 = ResamplerStageInfo(2, 160, 147, 44_100, 48_000, 4_480, 0, 28, 0.5, 8.0, 0.0)
        assertEquals("Polyphase 160/147 · 28 taps per phase (4480 in the table) · 44.1 kHz → 48 kHz", s1.line())
        val s2 = ResamplerStageInfo(0, 1, 1, 48_000, 96_000, 31, 0, 0, 0.0, 0.0, 0.0)
        assertEquals("Halfband up · 31 taps · 48 kHz → 96 kHz", s2.line())
        assertEquals("8.8 ms", formatMs(8.8)); assertEquals("93 ms", formatMs(92.88)); assertEquals("45 ms", formatMs(45.35))

        assertNull("no sharp stage: no edge", base.copy(stages = listOf(s1, s2)).passbandEdge())
        val tooWide = ResamplerStageInfo(3, 1, 1, 44_100, 44_100, 1_687, 4_096, 0, 1.02, 9.0, 0.0)  // 1.02 * 2 - 1 = 1.04
        assertNull("an edge beyond Nyquist is not claimed", base.copy(stages = listOf(tooWide)).passbandEdge())
    }

    // TA1: the kept confession: running BRICKWALL, chosen MATHEMATICAL, refused with a reason, reads exactly
    //   "The Engine kept Brickwall; the change to Mathematical was refused (memory ceiling)." and without a reason drops the parenthesis; an unknown name is shown as given.
    //   The F-RS-F confession: raw "FOO" falling back to MATHEMATICAL reads exactly
    //   "The stored filter mode “FOO” is not one the Engine knows; it plays in Mathematical until another is chosen."
    // TA2: a listener who chose a filter the Engine refused, or whose stored choice is unreadable, is told the truth in the Engine's voice.
    // TA3: keptModeLine / persistedModeFallbackLine (I15, F-RS-F); voice by text role (confessions elevated).
    @Test
    fun `the kept-mode and fallback confessions read exactly`() {
        assertEquals(
            "The Engine kept Brickwall; the change to Mathematical was refused (memory ceiling).",
            keptModeLine("BRICKWALL", "MATHEMATICAL", "memory ceiling"),
        )
        assertEquals("The Engine kept Brickwall; the change to Mathematical was refused.", keptModeLine("BRICKWALL", "MATHEMATICAL"))
        assertEquals("The Engine kept ZZZ; the change to Mathematical was refused.", keptModeLine("ZZZ", "MATHEMATICAL"))
        assertEquals(
            "The stored filter mode “FOO” is not one the Engine knows; it plays in Mathematical until another is chosen.",
            persistedModeFallbackLine("FOO", "MATHEMATICAL"),
        )
    }

    // TA1: the clip confession appears ONLY when nonzero: all-zero counts give null (no line); 12 clamps (dvc 9, packer 2 + heretical packer 1) read exactly
    //   "12 samples clamped (digital volume 9 · packer 3)" (the two packers are one voice, summed: 2 + 1); one sample reads "1 sample clamped (headroom 1)"; the four sites in order
    //   digital volume, headroom, packer, source conversion; thousands are grouped ("1,234 samples clamped (digital volume 1,234)").
    // TA2: a clean play carries no accusation; a clipped one says how many and where.
    // TA3: SessionClipCounts.confessionText; a confession, not a tier.
    @Test
    fun `the clip confession appears only when nonzero and names the sites`() {
        assertNull(SessionClipCounts().confessionText())
        assertEquals("12 samples clamped (digital volume 9 · packer 3)", SessionClipCounts(dvcClamps = 9, packerClamps = 2, hereticalPackerClamps = 1).confessionText())
        assertEquals("1 sample clamped (headroom 1)", SessionClipCounts(headroomClamps = 1).confessionText())
        assertEquals(
            "10 samples clamped (digital volume 1 · headroom 2 · packer 3 · source conversion 4)",
            SessionClipCounts(dvcClamps = 1, headroomClamps = 2, packerClamps = 3, hereticalSourceClamps = 4).confessionText(),
        )
        assertEquals("1,234 samples clamped (digital volume 1,234)", SessionClipCounts(dvcClamps = 1_234).confessionText())
    }

    // TA1: the picker's descriptions (the enum's own, which the picker shows) carry no retired kernel words ("Blackman-Harris", "92 dB", "8192", "120 dB", "150 dB", "tap" figures) and are
    //   mode-qualified: the two linear modes say "Linear phase", the two minimum-phase modes say "Minimum phase"; each is distinct from the others; and the labels are the four names.
    // TA2: a listener choosing a filter reads what it is.
    // TA3: ResamplerFilterMode.description (both trees are copies); campaign section 2.4.
    @Test
    fun `the picker descriptions are mode-qualified and carry no retired kernel word`() {
        val banned = listOf("Blackman-Harris", "92 dB", "8192", "8,192", "120 dB", "150 dB")
        for (m in ResamplerFilterMode.entries) {
            for (b in banned) assertFalse("${m.name}: '$b' in '${m.description}'", m.description.contains(b))
        }
        assertTrue(ResamplerFilterMode.MATHEMATICAL.description.startsWith("Linear phase"))
        assertTrue(ResamplerFilterMode.BRICKWALL.description.startsWith("Linear phase"))
        assertTrue(ResamplerFilterMode.MINIMUM_PHASE.description.startsWith("Minimum phase"))
        assertTrue(ResamplerFilterMode.APODIZING.description.startsWith("Minimum phase"))
        assertEquals(4, ResamplerFilterMode.entries.map { it.description }.toSet().size)
        assertEquals(listOf("Mathematical", "Minimum Phase", "Apodizing", "Brickwall"), ResamplerFilterMode.entries.map { it.label })
    }

    // TA1: `described` means status == 0: a description with status 2 (the memory-ceiling refusal, whose figures are still present) or any non-zero status yields described = false, the true rates and mode and an EMPTY stage list (asserted: the fake supplies a stage that must not appear), NOT a row of stages that were never built; a status-0
    //   description of the same figures is described = true (the control).
    // TA2: the card never names a cascade that was refused or failed to build.
    // TA3: ResamplerConfiguration.of (described = status == 0); campaign section 2.3.
    @Test
    fun `a description with a non-zero status is not described`() {
        fun desc(status: Int) = ResamplerDescription(status, 100.0, 200.0, 0L, 0L, 0L, 0L, 3, 2, listOf(stage(3, rin = 50_001, rout = 50_001, taps = 500, block = 1_024, cut = 0.9)))
        val refused = ResamplerConfiguration.of(plan(50_001, 48_000, ResamplerFilterMode.BRICKWALL), channels = 2) { _, _, _, _ -> desc(2) }
        assertFalse(refused.described)
        assertTrue("a refused description carries NO stages (the stage list the fake supplied was never built)", refused.stages.isEmpty())
        assertEquals("BRICKWALL", refused.filterMode)
        assertEquals(50_001, refused.sourceRateHz)
        val failed = ResamplerConfiguration.of(plan(50_002, 48_000), channels = 2) { _, _, _, _ -> desc(4) }
        assertFalse(failed.described)
        assertTrue("a failed build carries NO stages", failed.stages.isEmpty())
        val ok = ResamplerConfiguration.of(plan(50_003, 48_000), channels = 2) { _, _, _, _ -> desc(0) }
        assertTrue(ok.described)
        assertEquals(1, ok.stages.size)
    }

    // TA1: the DECLARED FIGURES travel from the native description to the card: a status-0 description for a MINIMUM_PHASE plan carrying ripple 0.0012 dB, a -3 dB point of 21900 Hz and a phase
    //   deviation of 326.608 degrees yields a configuration whose three fields equal them bit for bit, and whose declaredFiguresReadout() (the card's own "Measured" row) reads exactly
    //   "measured: ripple 0.001 dB, −3 dB at 21.90 kHz, phase deviation 326.6°" (a ripple under 0.0005 dB reads "ripple below 0.001 dB") while filterRowText() (the Filter row) carries none of them; the same description under a MATHEMATICAL plan keeps the fields but
    //   its readout is null (the linear-phase pair states its design, not a declaration); a description whose figures are NaN (a pair outside S) yields the readout "unmeasured for this pair" and NaN fields (never zero).
    // TA2: a listener who chose Minimum Phase reads what the filter does to the passband and to phase, as measured, on a row of its own; an unmeasured pair says so rather than "0.000 dB".
    // TA3: ResamplerConfiguration.of (declared figures); ResamplerConfigurationCopy declaredFiguresReadout / declaresFigures; describe v3 slots [15..17].
    @Test
    fun `the declared figures reach the configuration and the measured readout only for the minimum phase modes`() {
        fun desc(ripple: Double, f3: Double, phase: Double) = ResamplerDescription(
            0, 100.0, 200.0, 0L, 0L, 0L, 0L, 160, 147, listOf(stage(3, rin = 44_100, rout = 44_100, taps = 1687, block = 4096, cut = 0.98)),
            passbandRippleDb = ripple, minus3dBHz = f3, phaseDeviationDeg = phase,
        )
        val mp = ResamplerConfiguration.of(plan(50_011, 48_000, ResamplerFilterMode.MINIMUM_PHASE), channels = 2) { _, _, _, _ -> desc(0.0012, 21_900.0, 326.608) }
        assertEquals(0.0012, mp.passbandRippleDb, 0.0); assertEquals(21_900.0, mp.minus3dBHz, 0.0); assertEquals(326.608, mp.phaseDeviationDeg, 0.0)
        assertEquals("measured: ripple 0.001 dB, \u22123 dB at 21.90 kHz, phase deviation 326.6\u00b0", mp.declaredFiguresReadout())
        val flat = ResamplerConfiguration.of(plan(50_014, 48_000, ResamplerFilterMode.APODIZING), channels = 2) { _, _, _, _ -> desc(0.0003, 21_840.0, 350.1) }
        assertEquals("measured: ripple below 0.001 dB, \u22123 dB at 21.84 kHz, phase deviation 350.1\u00b0", flat.declaredFiguresReadout())   // a ripple under 0.0005 dB is stated as a bound, never as 0.000
        val row = mp.filterRowText()
        assertFalse("the figures left the Filter row: $row", row.contains("ripple") || row.contains("measured"))
        val lin = ResamplerConfiguration.of(plan(50_012, 48_000, ResamplerFilterMode.MATHEMATICAL), channels = 2) { _, _, _, _ -> desc(0.0012, 21_900.0, 326.608) }
        assertEquals(326.608, lin.phaseDeviationDeg, 0.0)
        assertNull(lin.declaredFiguresReadout())
        val unmeasured = ResamplerConfiguration.of(plan(50_013, 48_000, ResamplerFilterMode.MINIMUM_PHASE), channels = 2) { _, _, _, _ -> desc(Double.NaN, Double.NaN, Double.NaN) }
        assertTrue(unmeasured.passbandRippleDb.isNaN() && unmeasured.minus3dBHz.isNaN() && unmeasured.phaseDeviationDeg.isNaN())
        assertEquals("unmeasured for this pair", unmeasured.declaredFiguresReadout())
    }

    // TA1: the resampler's lost input reaches the listener's words on its own row: SessionClipCounts(resamplerDroppedInputFrames = 1_234).droppedInputText() is "1,234 input frames" ("1 input frame" at 1,
    //   null at 0); the clamp confession does NOT carry it (confessionText() is null for a carrier holding only dropped frames, and unchanged "2 samples clamped (digital volume 2)" beside them); the
    //   dropped frames are NOT part of total.
    // TA2: a listener told only of clamped samples would never learn that the resampler dropped a block of the file; a clamp sentence that swallowed the count would blur two different harms.
    // TA3: SessionClipCounts.droppedInputText / confessionText; SessionClipLedger.resamplerDroppedInputFrames; nativeDroppedFrames.
    @Test
    fun `lost resampler input has its own words apart from the clamps and is not part of the total`() {
        assertEquals("1,234 input frames", SessionClipCounts(resamplerDroppedInputFrames = 1_234).droppedInputText())
        assertEquals("1 input frame", SessionClipCounts(resamplerDroppedInputFrames = 1).droppedInputText())
        assertNull(SessionClipCounts().droppedInputText())
        assertNull(SessionClipCounts(resamplerDroppedInputFrames = 5).confessionText())
        assertEquals("2 samples clamped (digital volume 2)", SessionClipCounts(dvcClamps = 2, resamplerDroppedInputFrames = 3).confessionText())
        assertEquals(2L, SessionClipCounts(dvcClamps = 2, resamplerDroppedInputFrames = 3).total)
    }

    // TA1: the sharp stage can be the FFT xN stage (kind 5, StageKind 5 in resampler_cascade.h): a configuration whose only FFT stage is kind 5 (p = 3, 2,000 taps, cut 0.98 at 44.1 kHz into a 44.1/48 pair: edge 0.96) states its passband edge (0.96), and its Filter
    //   row carries "2000-tap FFT x3 stage" AND "passband to 0.96 of the lower Nyquist" -- the edge is not dropped because the stage is not kind 3 or 4. The stage line names it "FFT x3".
    // TA2: the card states the edge for every cascade the native can build.
    // TA3: ResamplerConfigurationCopy sharpStage / passbandEdge / filterRowText / kindName (kind 5).
    @Test
    fun `the FFT xN stage is the sharp stage`() {
        val c = ResamplerConfiguration(
            mode = com.voxmachinaaudio.player.audio.transform.ResampleMode.POLYPHASE_WINDOWED_SINC, sourceRateHz = 44_100, targetRateHz = 48_000,
            filterMode = "MATHEMATICAL", described = true,
            stages = listOf(ResamplerStageInfo(5, 3, 1, 44_100, 132_300, 2_000, 4_096, 0, 0.98, 9.0, 0.0), ResamplerStageInfo(1, 1, 1, 132_300, 48_000, 31, 0, 0, 0.0, 0.0, 0.0)),
            blockLatencyMs = 40.0,
        )
        assertEquals(0.96, c.passbandEdge()!!, 1e-12)
        val row = c.filterRowText()
        assertTrue(row, row.contains("2000-tap FFT x3 stage") && row.contains("passband to 0.96 of the lower Nyquist"))
        assertTrue(c.stages[0].line(), c.stages[0].kindName().startsWith("FFT") && c.stages[0].line().contains("2000 taps"))
    }
}
