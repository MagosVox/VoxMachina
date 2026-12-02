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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.diagnostics.DistressCanaryGates
import com.voxmachinaaudio.player.audio.dsd.ModulatedTimeline
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-B (fixup) - the pure modulator-cost verdict ([evaluateModulatorCost],
 * [evaluatePreAdmission]) and the per-session window behind it ([ModulatorCostWatch]). No engine, no
 * clock, no I/O: samples are built by hand, so every figure below is arithmetic on the fixture (all
 * HAND-FIGURED in the TA1 notes). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatorCostVerdictTest {

    /** 100 ms in nanoseconds: the snapshot cadence. */
    private val step = 100_000_000L

    /**
     * A window of [count] samples [stepNanos] apart. Process time grows by [processPerSample], decoder
     * time by [decoderPerSample] and decoder zero-reads by [zeroReadsPerSample] per sample;
     * [starvingAt] decides each sample's witness.
     */
    private fun window(
        count: Int,
        stepNanos: Long = step,
        processPerSample: Long,
        decoderPerSample: Long = 0L,
        zeroReadsPerSample: Long = 0L,
        starvingAt: (Int) -> Boolean = { true },
    ): List<ModulatorCostSample> = List(count) { i ->
        ModulatorCostSample(
            wallNanos = 1_000_000_000L + i * stepNanos,
            starving = starvingAt(i),
            processNanos = i * processPerSample,
            decoderNanos = i * decoderPerSample,
            decoderZeroReads = i * zeroReadsPerSample,
            overloads = 0L,
        )
    }

    /** 27 samples 100 ms apart = 26 intervals = a 2.6 s span (above the 2.5 s minimum). */
    private fun full(
        processPerSample: Long,
        decoderPerSample: Long = 0L,
        zeroReadsPerSample: Long = 0L,
        starvingAt: (Int) -> Boolean = { true },
    ) = window(27, step, processPerSample, decoderPerSample, zeroReadsPerSample, starvingAt)

    // ---------------------------------------------------------------- the window verdict

    /**
     * TA1 (what tested): A 27-sample window (26 x 100 ms = 2.6 s span) starving in every sample with
     *   zero decoder time and 86 000 000 ns of process time per sample (26 x 86 000 000 =
     *   2 236 000 000 ns over 2 600 000 000 ns = 0.86, hand-figured) yields CostStarvation with load
     *   0.86; at 80 000 000 ns per sample (2 080 000 000 / 2 600 000 000 = 0.80 exactly) it is still
     *   CostStarvation; at 79 999 999 per sample (2 079 999 974 / 2 600 000 000, below 0.80) it is
     *   UncertainStarvation(MODULATOR_NOT_SATURATED).
     * TA2 (user-observable): The Engine lowers the rate only when the modulator is the certain limit;
     *   a transport starved by something else is a confession, never a surprise rate change.
     * TA3 (semantics): The Regent's certainty gate (2026-10-23) - silence inserted throughout AND busy
     *   fraction >= 0.80 AND zero decoder zero-reads; the boundary is inclusive at 0.80.
     */
    @Test
    fun `certain cost starvation needs the busy fraction at or above 0 point 80`() {
        val certain = evaluateModulatorCost(full(processPerSample = 86_000_000L))
        assertTrue(certain is ModulatorCostVerdict.CostStarvation)
        assertEquals(0.86, (certain as ModulatorCostVerdict.CostStarvation).modulatorLoad, 1e-9)

        assertTrue(
            "0.80 exactly is certain",
            evaluateModulatorCost(full(processPerSample = 80_000_000L)) is ModulatorCostVerdict.CostStarvation,
        )
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.MODULATOR_NOT_SATURATED),
            evaluateModulatorCost(full(processPerSample = 79_999_999L)),
        )
    }

    /**
     * TA1 (what tested): With every other fact certain (starving throughout, busy 0.86), one decoder
     *   zero-read in the window (the counter reads 1 at the last sample, 0 at the first) makes the
     *   verdict UncertainStarvation(DECODER_ZERO_READS), never CostStarvation.
     * TA2 (user-observable): A track whose decoder came up empty (a slow disk or network read) is not
     *   blamed on the modulator and does not lose a rate step.
     * TA3 (semantics): The decoder-empty conjunct of the certainty gate.
     */
    @Test
    fun `one decoder zero read in the window makes the cause uncertain`() {
        val base = full(processPerSample = 86_000_000L)
        val withZeroRead = base.mapIndexed { i, s -> if (i == base.lastIndex) s.copy(decoderZeroReads = 1L) else s }
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_ZERO_READS),
            evaluateModulatorCost(withZeroRead),
        )
    }

    /**
     * TA1 (what tested): The decoder-share bound over the 2.6 s span: a decoder taking 35 000 000 ns
     *   per sample (26 x 35 000 000 = 910 000 000 / 2 600 000 000 = 0.35 exactly) with process 60 000 000
     *   per sample (1 560 000 000 over the 1 690 000 000 the decoder left = 0.923) is CostStarvation;
     *   at 35 000 001 per sample (share 0.35000001, above the bound) the same window is
     *   UncertainStarvation(DECODER_TIME_SHARE); and a decoder that takes the whole span (100 000 000
     *   per sample: share 1.0) is DECODER_TIME_SHARE, not a division by zero. The decoder's time share
     *   catches a decoder that BLOCKS yet returns frames (zero decoder zero-reads throughout).
     * TA2 (user-observable): A slow decoder (a stalled network read that still returned frames) is
     *   never mistaken for a slow modulator.
     * TA3 (semantics): The decoder-share clause of the certainty gate (bound 0.35, inclusive).
     */
    @Test
    fun `a decoder holding the thread for more than 0 point 35 of the window makes the cause uncertain`() {
        assertTrue(
            evaluateModulatorCost(full(processPerSample = 60_000_000L, decoderPerSample = 35_000_000L))
                is ModulatorCostVerdict.CostStarvation,
        )
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_TIME_SHARE),
            evaluateModulatorCost(full(processPerSample = 60_000_000L, decoderPerSample = 35_000_001L)),
        )
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_TIME_SHARE),
            evaluateModulatorCost(full(processPerSample = 0L, decoderPerSample = 100_000_000L)),
        )
    }

    /**
     * TA1 (what tested): A window with one sample not starving (index 13 of 27) is Healthy; a window of
     *   9 samples (8 x 325 ms = 2.6 s span: long enough, too thin) is Healthy; a window of 10 samples
     *   at 300 ms (9 x 300 = 2.7 s) with process 270 000 000 per sample (9 x 270 000 000 = 2.43e9 over
     *   2.7e9 = 0.90) is CostStarvation; 26 samples at 100 ms (25 x 100 = 2.5 s, the minimum span
     *   exactly) with process 90 000 000 per sample (2.25e9 / 2.5e9 = 0.90) is CostStarvation; 25
     *   samples at 100 ms (2.4 s) is Healthy; counters that went backwards (a different reader) are
     *   Healthy; an empty window is Healthy.
     * TA2 (user-observable): A thin or short window, or a stream that recovered inside the window,
     *   never costs the listener a rate step.
     * TA3 (semantics): MIN_WINDOW_SAMPLES = 10, MIN_WINDOW_SPAN_NANOS = 2.5 s (inclusive), all-starving,
     *   monotonic counters.
     */
    @Test
    fun `the window must be thick long starving throughout and monotonic`() {
        assertEquals(
            ModulatorCostVerdict.Healthy,
            evaluateModulatorCost(full(processPerSample = 90_000_000L, starvingAt = { it != 13 })),
        )
        assertEquals(
            ModulatorCostVerdict.Healthy,
            evaluateModulatorCost(window(9, 325_000_000L, processPerSample = 300_000_000L)),
        )
        assertTrue(
            evaluateModulatorCost(window(10, 300_000_000L, processPerSample = 270_000_000L))
                is ModulatorCostVerdict.CostStarvation,
        )
        assertTrue(
            evaluateModulatorCost(window(26, step, processPerSample = 90_000_000L)) is ModulatorCostVerdict.CostStarvation,
        )
        assertEquals(
            ModulatorCostVerdict.Healthy,
            evaluateModulatorCost(window(25, step, processPerSample = 90_000_000L)),
        )
        val backwards = full(processPerSample = 90_000_000L).mapIndexed { i, s ->
            if (i == 0) s.copy(processNanos = 10_000_000_000L) else s
        }
        assertEquals(ModulatorCostVerdict.Healthy, evaluateModulatorCost(backwards))
        assertEquals(ModulatorCostVerdict.Healthy, evaluateModulatorCost(emptyList<ModulatorCostSample>()))
    }

    /**
     * TA1 (what tested): windowFigures of an empty list is all zero; of the 27-sample fixture it reports
     *   samples 27, span 2 600 000 000, process delta 26 x 86 000 000, decoder share 0 and busy fraction
     *   0.86; for a span fully taken by the decoder busyFraction is null and decoderShare 1.0.
     * TA2 (user-observable): The diagnostics export prints the same figures the verdict judged.
     * TA3 (semantics): The shared-figures function the verdict and the export both read.
     */
    @Test
    fun `the window figures are the arithmetic the verdict judges`() {
        val zero = windowFigures(emptyList())
        assertEquals(0, zero.samples)
        assertNull(zero.decoderShare)
        assertNull(zero.busyFraction)
        val f = windowFigures(full(processPerSample = 86_000_000L))
        assertEquals(27, f.samples)
        assertEquals(2_600_000_000L, f.spanNanos)
        assertEquals(26L * 86_000_000L, f.processDelta)
        assertEquals(0.0, f.decoderShare!!, 1e-12)
        assertEquals(0.86, f.busyFraction!!, 1e-9)
        val taken = windowFigures(full(processPerSample = 0L, decoderPerSample = 100_000_000L))
        assertEquals(1.0, taken.decoderShare!!, 1e-12)
        assertNull(taken.busyFraction)
    }

    /**
     * TA1 (what tested): The hand-figured decoder/modulator split at the boundary (S = the span): the
     *   decoder takes 0.35 S, the modulator at least 0.80 x (1 - 0.35) S = 0.52 S, the rest at most
     *   0.13 S (0.35 + 0.52 + 0.13 = 1.00); the unit is then 0.52 / 0.35 = 1.4857 times the decoder
     *   (the KDoc's "about 1.5"); FILL_OVERRUN_FACTOR 1.2 x the 0.5 s fill (dsdRate/16 bytes over
     *   dsdRate/8 per second) = 0.6 s; the gates are the canary's 2 000 ms.
     * TA2 (user-observable): The thresholds a listener's rate step rests on are the ones written in
     *   the doctrine, not drifted values.
     * TA3 (semantics): The constants of [ModulatorCostPolicy] and their arithmetic; the gates are READ
     *   from [DistressCanaryGates] so the two cannot drift.
     */
    @Test
    fun `the policy constants are the hand-figured ones`() {
        assertEquals(0.35, ModulatorCostPolicy.DECODER_SHARE_MAX, 0.0)
        assertEquals(0.80, ModulatorCostPolicy.BUSY_FRACTION_MIN, 0.0)
        val modulator = ModulatorCostPolicy.BUSY_FRACTION_MIN * (1.0 - ModulatorCostPolicy.DECODER_SHARE_MAX)
        assertEquals(0.52, modulator, 1e-12)
        assertEquals(0.13, 1.0 - ModulatorCostPolicy.DECODER_SHARE_MAX - modulator, 1e-12)
        assertEquals(1.4857, modulator / ModulatorCostPolicy.DECODER_SHARE_MAX, 1e-4)
        assertEquals(3_000_000_000L, ModulatorCostPolicy.WINDOW_NANOS)
        assertEquals(2_500_000_000L, ModulatorCostPolicy.MIN_WINDOW_SPAN_NANOS)
        assertEquals(10, ModulatorCostPolicy.MIN_WINDOW_SAMPLES)
        assertEquals(1.2, ModulatorCostPolicy.FILL_OVERRUN_FACTOR, 0.0)
        assertEquals(1.0, ModulatorCostPolicy.MODULATOR_LOAD_MIN, 0.0)
        assertEquals(3_000_000_000L, ModulatorCostPolicy.CONFESSION_COOLDOWN_NANOS)
        assertEquals(DistressCanaryGates.STARTUP_WINDOW_MS, ModulatorCostPolicy.STARTUP_WINDOW_MS)
        assertEquals(DistressCanaryGates.SEEK_WINDOW_MS, ModulatorCostPolicy.SEEK_WINDOW_MS)
        assertEquals(2_000L, ModulatorCostPolicy.STARTUP_WINDOW_MS)
    }

    // ---------------------------------------------------------------- the pre-admission verdict

    private val fillAudio = 500_000_000L

    /**
     * TA1 (what tested): ModulatedTimeline.nanosForBytes: 176 400 bytes at 2 822 400 Hz (DSD64) =
     *   176 400 x 8 x 10^9 / 2 822 400 = 500 000 000; 1 411 200 bytes at 22 579 200 Hz (DSD512) =
     *   500 000 000; zero bytes, a negative count and a zero rate each give 0.
     * TA2 (user-observable): The fill target is half a second of audio at every rate, so the overrun
     *   threshold is a statement about seconds of music.
     * TA3 (semantics): The multiply-first Long arithmetic of the shared timeline.
     */
    @Test
    fun `a byte count converts to audio nanoseconds on the shared timeline`() {
        assertEquals(500_000_000L, ModulatedTimeline.nanosForBytes(176_400L, 2_822_400L))
        assertEquals(500_000_000L, ModulatedTimeline.nanosForBytes(1_411_200L, 22_579_200L))
        assertEquals(0L, ModulatedTimeline.nanosForBytes(0L, 2_822_400L))
        assertEquals(0L, ModulatedTimeline.nanosForBytes(-5L, 2_822_400L))
        assertEquals(0L, ModulatedTimeline.nanosForBytes(176_400L, 0L))
    }

    /**
     * TA1 (what tested): evaluatePreAdmission with a 0.5 s fill (500 000 000 ns): an elapsed
     *   599 999 999 ns is Healthy (not over 1.2 x 0.5 s = 600 000 000); 600 000 001 ns with process
     *   500 000 000 over produced 500 000 000 (load 1.0) is CostStarvation(1.0); the same overrun with
     *   process 495 000 000 (load 0.99) is UncertainStarvation(MODULATOR_NOT_SATURATED); with one decoder
     *   zero-read, DECODER_ZERO_READS; with nothing produced, NOTHING_PRODUCED; a fill that did not
     *   overrun is Healthy whatever the load WHEN NO WARM-UP BASELINE EXISTS (the guarded fallback); a
     *   fillAudio of 0 is Healthy; an elapsed of -1 that is not a timeout is Healthy (no figure).
     * TA2 (user-observable): A launch is refused for the rate only when the first fill proved the unit
     *   slower than real time; a slow open or an empty read is never blamed on the modulator.
     * TA3 (semantics): The fallback truth table (overrun AND load >= 1.0 AND no empty reads) where no
     *   steady-state load can be measured; the baseline-measured rule is the next test.
     */
    @Test
    fun `the pre-admission verdict without a warm-up baseline is certain only for an overrun with a saturated modulator`() {
        fun v(elapsed: Long, timedOut: Boolean = false, process: Long = 500_000_000L, produced: Long = 500_000_000L, zero: Long = 0L) =
            evaluatePreAdmission(elapsed, timedOut, fillAudio, process, produced, zero)
        assertEquals(ModulatorCostVerdict.Healthy, v(599_999_999L))
        assertEquals(ModulatorCostVerdict.CostStarvation(1.0), v(600_000_001L))
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.MODULATOR_NOT_SATURATED),
            v(600_000_001L, process = 495_000_000L),
        )
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_ZERO_READS),
            v(600_000_001L, zero = 1L),
        )
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.NOTHING_PRODUCED),
            v(600_000_001L, produced = 0L),
        )
        assertEquals(ModulatorCostVerdict.Healthy, v(100_000_000L, process = 900_000_000L))
        assertEquals(ModulatorCostVerdict.Healthy, evaluatePreAdmission(900_000_000L, false, 0L, 1L, 1L, 0L))
        assertEquals(ModulatorCostVerdict.Healthy, v(-1L))
    }

    /**
     * TA1 (what tested): evaluatePreAdmission WITH the warm-up baseline (the counters at the first 200 ms of
     *   produced audio: process 200 000 000 / produced 200 000 000 in the steady rows) over a 0.5 s fill:
     *   (a) a steady load of 1.07 (process 200 000 000 + 321 000 000 over produced 200 000 000 + 300 000 000)
     *   with the fill NOT overrun (elapsed 560 000 000) is CostStarvation(1.07); (b) the same at elapsed
     *   250 000 000 (a warm-up-free unit that is nonetheless slower than real time) likewise; (c) a steady
     *   load of 0.95 with the fill not overrun is Healthy, and with an overrun UncertainStarvation(
     *   MODULATOR_NOT_SATURATED); (d) a COLD-INFLATED first 200 ms (the unit spent 300 000 000 ns on the
     *   first 200 000 000 ns of audio) over a 0.95 steady load (process 300 000 000 + 285 000 000 over
     *   produced 200 000 000 + 300 000 000, whole-fill load 1.17, elapsed 590 000 000, no overrun) is
     *   Healthy, while the same counters WITHOUT the baseline are CostStarvation-free only because of the
     *   missing overrun (the whole load alone is never certain); (e) a cold-inflated warm-up over an
     *   OVERRAN fill whose steady load is 0.95 is UncertainStarvation(MODULATOR_NOT_SATURATED), never a
     *   step-down; (f) decoder zero-reads, even at a steady load of 1.07, are never certain (Healthy
     *   without an overrun, UncertainStarvation(DECODER_ZERO_READS) with one); (g) a baseline whose
     *   remainder holds less than 100 ms of audio falls back to the overrun-conjoined rule.
     * TA2 (user-observable): A unit measurably slower than real time is refused at admission, not after
     *   about 81 s of buffer drains and 2.5 s of broken audio; a unit that is merely cold at first is
     *   never stepped down on a guess.
     * TA3 (semantics): the Regent's certainty law (a step-down only on a certain cause); the load measured
     *   over the fill EXCLUDING the warm-up. Mutation mf2 (the overrun conjunct restored on the baseline
     *   path) -> (a) and (b) fail.
     */
    @Test
    fun `the pre-admission verdict with a warm-up baseline is certain at a steady load of one and above, overrun or not`() {
        val warm = ModulatorWarmupBaseline(processNanos = 200_000_000L, producedAudioNanos = 200_000_000L)
        fun v(
            elapsed: Long,
            process: Long,
            zero: Long = 0L,
            baseline: ModulatorWarmupBaseline? = warm,
            produced: Long = 500_000_000L,
        ) = evaluatePreAdmission(elapsed, false, fillAudio, process, produced, zero, baseline)

        // (a) (b): 1.07 steady, with and without an overrun.
        val steady107 = v(560_000_000L, process = 521_000_000L)
        assertTrue(steady107.toString(), steady107 is ModulatorCostVerdict.CostStarvation)
        assertEquals(1.07, (steady107 as ModulatorCostVerdict.CostStarvation).modulatorLoad, 1e-9)
        val noOverrun = v(250_000_000L, process = 521_000_000L)
        assertTrue(noOverrun.toString(), noOverrun is ModulatorCostVerdict.CostStarvation)
        assertEquals(1.07, (noOverrun as ModulatorCostVerdict.CostStarvation).modulatorLoad, 1e-9)

        // (c): 0.95 steady is Healthy without an overrun, Uncertain with one.
        assertEquals(ModulatorCostVerdict.Healthy, v(560_000_000L, process = 485_000_000L))
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.MODULATOR_NOT_SATURATED),
            v(650_000_000L, process = 485_000_000L),
        )

        // (d): cold-inflated first 200 ms over a 0.95 steady load; whole-fill load 585/500 = 1.17.
        val cold = ModulatorWarmupBaseline(processNanos = 300_000_000L, producedAudioNanos = 200_000_000L)
        assertEquals(ModulatorCostVerdict.Healthy, v(590_000_000L, process = 585_000_000L, baseline = cold))
        // ...and without the baseline the whole load is not certain alone: it needs the overrun it lacks.
        assertEquals(ModulatorCostVerdict.Healthy, v(590_000_000L, process = 585_000_000L, baseline = null))

        // (e): the same cold counters over an overran fill are Uncertain, never a step-down.
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.MODULATOR_NOT_SATURATED),
            v(700_000_000L, process = 585_000_000L, baseline = cold),
        )

        // (f): a decoder that came up empty is never a certain cause.
        assertEquals(ModulatorCostVerdict.Healthy, v(560_000_000L, process = 521_000_000L, zero = 1L))
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_ZERO_READS),
            v(700_000_000L, process = 521_000_000L, zero = 1L),
        )

        // (g): a remainder under 100 ms is no steady figure: the overrun-conjoined fallback decides.
        val late = ModulatorWarmupBaseline(processNanos = 180_000_000L, producedAudioNanos = 450_000_000L)
        assertEquals(ModulatorCostVerdict.Healthy, v(560_000_000L, process = 600_000_000L, baseline = late))
        assertEquals(
            ModulatorCostVerdict.CostStarvation(1.2),
            v(700_000_000L, process = 600_000_000L, baseline = late),
        )
    }

    /**
     * TA1 (what tested): the admission DIAGNOSTIC ([preAdmissionDiagnostics]) publishes the load the verdict
     *   USED, with its window (coda C4), in both regimes. WITH a baseline: a steady 1.07 (process 521 000 000
     *   over produced 500 000 000, warm-up 200 000 000 / 200 000 000) is CostStarvation(1.07) and the
     *   diagnostic's load is that same 1.07 (exactly the verdict's own `modulatorLoad`), window
     *   `STEADY_EXCLUDING_WARMUP`, with the whole fill's 1.042 beside it; a cold-inflated warm-up over a
     *   steady 0.95 (process 585 000 000, baseline 300 000 000 / 200 000 000, whole fill 1.17) is Healthy and
     *   the diagnostic reads 0.95 STEADY - never 1.17 beside "HEALTHY". WITHOUT a baseline (the fallback):
     *   an overran fill at load 1.0 is CostStarvation(1.0), the diagnostic's load exactly that, window
     *   `WHOLE_FILL`; an un-overran 0.98 is Healthy and reads 0.98 `WHOLE_FILL`; a baseline with under
     *   100 ms of audio after it is the fallback too. Nothing produced: load, window and whole-fill load null.
     *   An elapsed of -1 publishes -1 ms, a figure otherwise in whole milliseconds.
     * TA2 (user-observable): the exported dossier never shows a load that disagrees with the verdict printed
     *   beside it: a tester reading "HEALTHY" or "COST_STARVATION" sees the very figure that decided it.
     * TA3 (semantics): `diag.Dev1` / the export doctrine (every exported field traces to what was used); the
     *   one derivation [preAdmissionLoadFigure] is read by the verdict and by the diagnostic alike.
     */
    @Test
    fun `the admission diagnostic carries the load the verdict used, with its window, in both regimes`() {
        val warm = ModulatorWarmupBaseline(processNanos = 200_000_000L, producedAudioNanos = 200_000_000L)
        val cold = ModulatorWarmupBaseline(processNanos = 300_000_000L, producedAudioNanos = 200_000_000L)
        val late = ModulatorWarmupBaseline(processNanos = 180_000_000L, producedAudioNanos = 450_000_000L)
        fun case(elapsed: Long, process: Long, produced: Long, baseline: ModulatorWarmupBaseline?, zero: Long = 0L) = Pair(
            evaluatePreAdmission(elapsed, false, fillAudio, process, produced, zero, baseline),
            preAdmissionDiagnostics(
                evaluatePreAdmission(elapsed, false, fillAudio, process, produced, zero, baseline),
                elapsed, false, process, produced, baseline,
            ),
        )

        val (steady, steadyDiag) = case(560_000_000L, 521_000_000L, 500_000_000L, warm)
        assertTrue(steady.toString(), steady is ModulatorCostVerdict.CostStarvation)
        assertEquals((steady as ModulatorCostVerdict.CostStarvation).modulatorLoad, steadyDiag.modulatorLoad!!, 0.0)
        assertEquals(1.07, steadyDiag.modulatorLoad!!, 1e-9)
        assertEquals("STEADY_EXCLUDING_WARMUP", steadyDiag.loadWindow)
        assertEquals(521.0 / 500.0, steadyDiag.wholeFillLoad!!, 1e-9)
        assertEquals("COST_STARVATION", steadyDiag.verdict)
        assertEquals(560L, steadyDiag.fillElapsedMs)

        val (coldVerdict, coldDiag) = case(590_000_000L, 585_000_000L, 500_000_000L, cold)
        assertEquals(ModulatorCostVerdict.Healthy, coldVerdict)
        assertEquals("the steady figure, not the cold-inflated whole fill", 0.95, coldDiag.modulatorLoad!!, 1e-9)
        assertEquals("STEADY_EXCLUDING_WARMUP", coldDiag.loadWindow)
        assertEquals(1.17, coldDiag.wholeFillLoad!!, 1e-9)
        assertEquals("HEALTHY", coldDiag.verdict)

        val (fallback, fallbackDiag) = case(600_000_001L, 500_000_000L, 500_000_000L, null)
        assertEquals(ModulatorCostVerdict.CostStarvation(1.0), fallback)
        assertEquals((fallback as ModulatorCostVerdict.CostStarvation).modulatorLoad, fallbackDiag.modulatorLoad!!, 0.0)
        assertEquals("WHOLE_FILL", fallbackDiag.loadWindow)
        assertEquals(fallbackDiag.modulatorLoad, fallbackDiag.wholeFillLoad)

        val (notOverran, notOverranDiag) = case(560_000_000L, 490_000_000L, 500_000_000L, null)
        assertEquals(ModulatorCostVerdict.Healthy, notOverran)
        assertEquals(0.98, notOverranDiag.modulatorLoad!!, 1e-9)
        assertEquals("WHOLE_FILL", notOverranDiag.loadWindow)

        val (lateVerdict, lateDiag) = case(700_000_000L, 600_000_000L, 500_000_000L, late)
        assertEquals(ModulatorCostVerdict.CostStarvation(1.2), lateVerdict)
        assertEquals("under 100 ms after the baseline is the fallback window", "WHOLE_FILL", lateDiag.loadWindow)
        assertEquals(1.2, lateDiag.modulatorLoad!!, 1e-9)

        val (_, nothingDiag) = case(-1L, 0L, 0L, warm)
        assertNull(nothingDiag.modulatorLoad)
        assertNull(nothingDiag.loadWindow)
        assertNull(nothingDiag.wholeFillLoad)
        assertEquals(-1L, nothingDiag.fillElapsedMs)
    }

    /**
     * TA1 (what tested): A fill that TIMED OUT (the latch did not release in its budget) is judged on the
     *   partial counters, never Healthy by default: with no elapsed figure (-1), process 400 000 000 over
     *   produced 300 000 000 (load 1.33) it is CostStarvation; with produced 0 it is
     *   UncertainStarvation(NOTHING_PRODUCED); with load 0.5 (process 150 000 000 over 300 000 000) it is
     *   UncertainStarvation(MODULATOR_NOT_SATURATED).
     * TA2 (user-observable): A modulator so slow that not even the half-second fill completed in the
     *   latch's budget is still recognised, and is not silently admitted.
     * TA3 (semantics): "a timeout is an overrun by definition" (the fix of the Healthy-on-timeout hole).
     */
    @Test
    fun `a fill that timed out is judged on its partial counters`() {
        val cost = evaluatePreAdmission(-1L, true, fillAudio, 400_000_000L, 300_000_000L, 0L)
        assertTrue(cost is ModulatorCostVerdict.CostStarvation)
        assertEquals(400.0 / 300.0, (cost as ModulatorCostVerdict.CostStarvation).modulatorLoad, 1e-9)
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.NOTHING_PRODUCED),
            evaluatePreAdmission(-1L, true, fillAudio, 0L, 0L, 0L),
        )
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.MODULATOR_NOT_SATURATED),
            evaluatePreAdmission(-1L, true, fillAudio, 150_000_000L, 300_000_000L, 0L),
        )
    }

    // ---------------------------------------------------------------- the stateful watch

    /**
     * A driver over [ModulatorCostWatch]: observation k is at `t0 + k x 100 ms` (wall) and at elapsed
     * `10 000 + k x 100` ms, the first frame at 0 (so the startup gate is clear), the starvation-silence
     * counter advancing by 480 frames on a starving observation and standing still otherwise.
     */
    private class Driver(val watch: ModulatorCostWatch = ModulatorCostWatch()) {
        var key: Any = Any()
        var k = 0
        var wall = 5_000_000_000L
        var elapsedMs = 10_000L
        var silence = 0L
        var seekSilence = 0L
        var process = 0L
        var decoder = 0L
        var zeroReads = 0L
        var overloads = 0L
        var clips = 0L
        var nonFinite = 0L
        var firstFrame: Long? = 0L

        fun next(
            starving: Boolean = true,
            processStep: Long = 86_000_000L,
            decoderStep: Long = 0L,
            zeroStep: Long = 0L,
            overloadStep: Long = 0L,
            clipStep: Long = 0L,
            nonFiniteStep: Long = 0L,
            seekStep: Long = 0L,
            advanceNanos: Long = 100_000_000L,
        ): ModulatorWatchObservation {
            if (k > 0) {
                wall += advanceNanos
                elapsedMs += advanceNanos / 1_000_000L
                if (starving) silence += 480L
                process += processStep
                decoder += decoderStep
                zeroReads += zeroStep
                overloads += overloadStep
                clips += clipStep
                nonFinite += nonFiniteStep
                seekSilence += seekStep
            }
            k++
            return watch.observe(
                ModulatorWatchInput(
                    readerKey = key,
                    wallNanos = wall,
                    elapsedMs = elapsedMs,
                    firstFrameArrivalMs = firstFrame,
                    seekSilenceFrames = seekSilence,
                    starvationSilenceFrames = silence,
                    processNanos = process,
                    decoderNanos = decoder,
                    decoderZeroReads = zeroReads,
                    overloads = overloads,
                    clips = clips,
                    nonFinite = nonFinite,
                ),
            )
        }
    }

    /**
     * TA1 (what tested): After a priming observation (k = 0, whose silence delta is unknown so it is a
     *   non-starving member), a sustained starvation (86 000 000 ns of process per 100 ms) yields no
     *   edge for observations 1..30 (the priming sample is still inside the 3.0 s horizon: Healthy),
     *   and at k = 31 (the primer evicted: 31 samples spanning 3.0 s all starving, busy = 30 x
     *   86 000 000 / 3 000 000 000 = 0.86, hand-figured) a CostStarvation with edge = true and figures of
     *   31 samples and a 3 000 000 000 ns span; k = 32..40 stay CostStarvation with edge = false.
     * TA2 (user-observable): One sustained fault produces one step-down, not one every 100 ms.
     * TA3 (semantics): The verdict is edge-triggered by kind; the window is time-based (3.0 s).
     */
    @Test
    fun `a sustained cost starvation fires its edge once at the first full window`() {
        val d = Driver()
        d.next(starving = false)
        for (k in 1..30) {
            val o = d.next()
            assertEquals("k=$k", ModulatorCostVerdict.Healthy, o.verdict)
            assertFalse("k=$k", o.edge)
        }
        val fire = d.next()
        assertTrue(fire.verdict is ModulatorCostVerdict.CostStarvation)
        assertTrue(fire.edge)
        assertEquals(31, fire.figures.samples)
        assertEquals(3_000_000_000L, fire.figures.spanNanos)
        assertEquals(0.86, (fire.verdict as ModulatorCostVerdict.CostStarvation).modulatorLoad, 1e-9)
        for (k in 32..40) {
            val o = d.next()
            assertTrue("k=$k", o.verdict is ModulatorCostVerdict.CostStarvation)
            assertFalse("k=$k", o.edge)
        }
    }

    /**
     * TA1 (what tested): Cost, then one observation with NO new silence (the stream recovered: the
     *   witness reads non-starving) turns the verdict Healthy at once (the window is no longer starving
     *   throughout) with edge = false; once that observation is older than 3.0 s a renewed sustained
     *   starvation fires a SECOND CostStarvation edge (Cost -> Healthy -> Cost re-fires).
     * TA2 (user-observable): A fault that recovers and returns steps down again; a cleared fault is not
     *   remembered as still firing.
     * TA3 (semantics): The edge state follows the verdict kind including Healthy; and the silence delta
     *   is strictly greater-than (an unchanged counter is never starving).
     */
    @Test
    fun `cost then healthy then cost fires again and an unchanged silence counter is not starving`() {
        val d = Driver()
        d.next(starving = false)
        var edges = 0
        repeat(40) { if (d.next().edge) edges++ }
        assertEquals(1, edges)
        val recovered = d.next(starving = false)
        assertEquals(ModulatorCostVerdict.Healthy, recovered.verdict)
        assertFalse(recovered.edge)
        // The non-starving sample leaves the window 3.0 s later: 30 further starving observations keep
        // it inside (Healthy), the 31st evicts it and the window is starving throughout again.
        for (k in 1..30) {
            val o = d.next()
            assertEquals("k=$k", ModulatorCostVerdict.Healthy, o.verdict)
        }
        val again = d.next()
        assertTrue(again.verdict is ModulatorCostVerdict.CostStarvation)
        assertTrue("the second Cost is a new edge", again.edge)
    }

    /**
     * TA1 (what tested): 60 observations whose silence counter never advances and whose process time
     *   runs at 100 % never produce a verdict other than Healthy and never an edge.
     * TA2 (user-observable): A modulator that is merely busy while the transport is fed never costs the
     *   listener a rate step.
     * TA3 (semantics): The witness is the audible fact (silence inserted), not busyness.
     */
    @Test
    fun `a busy modulator with no silence inserted is never a verdict`() {
        val d = Driver()
        repeat(60) {
            val o = d.next(starving = false, processStep = 100_000_000L)
            assertEquals(ModulatorCostVerdict.Healthy, o.verdict)
            assertFalse(o.edge)
        }
    }

    /**
     * TA1 (what tested): A window of starvation with decoder zero-reads advancing 1 per sample fires
     *   UncertainStarvation(DECODER_ZERO_READS) with edge = true exactly once over 45 observations; with
     *   the decoder taking 40 000 000 ns per 100 ms (share 0.40) it fires DECODER_TIME_SHARE.
     * TA2 (user-observable): The uncertain starvation is confessed once (one bubble), not every 100 ms.
     * TA3 (semantics): Edge-trigger covers the uncertain kind too.
     */
    @Test
    fun `an uncertain starvation fires its edge once`() {
        val zero = Driver()
        zero.next(starving = false)
        val kinds = (1..45).map { zero.next(zeroStep = 1L) }
        assertEquals(1, kinds.count { it.edge })
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_ZERO_READS),
            kinds.first { it.edge }.verdict,
        )
        val share = Driver()
        share.next(starving = false)
        val shared = (1..45).map { share.next(decoderStep = 40_000_000L, processStep = 50_000_000L) }
        assertEquals(
            ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_TIME_SHARE),
            shared.first { it.edge }.verdict,
        )
    }

    /**
     * TA1 (what tested): The startup gate: with the first frame at elapsed 0, observations at elapsed
     *   0..1 900 ms are gated (Healthy, window cleared: figures.samples 0) even with the silence counter
     *   moving; the observation at elapsed 2 000 ms is not gated and holds exactly ONE sample (the gated
     *   ones left nothing behind); a null first-frame arrival is gated at any elapsed.
     * TA2 (user-observable): The refill ramp at the start of a track is not evidence and never steps the
     *   rate down.
     * TA3 (semantics): The canary's startup gate (2 000 ms), reused, and window clearing under a gate.
     */
    @Test
    fun `the startup gate clears the window and a missing first frame is gated`() {
        val d = Driver()
        d.elapsedMs = 0L
        repeat(20) {
            val o = d.next()
            assertTrue("elapsed ${d.elapsedMs}", o.gated)
            assertEquals(0, o.figures.samples)
            assertEquals(ModulatorCostVerdict.Healthy, o.verdict)
        }
        assertEquals(1_900L, d.elapsedMs)
        val open = d.next()
        assertEquals(2_000L, d.elapsedMs)
        assertFalse(open.gated)
        assertEquals(1, open.figures.samples)

        val noFrame = Driver().apply { firstFrame = null }
        repeat(5) { assertTrue(noFrame.next().gated) }
    }

    /**
     * TA1 (what tested): The seek gate: after an ungated stream, an observation whose seek-silence
     *   counter advanced is gated with the window cleared (figures.samples 0) and starving
     *   observations at +100..+1 900 ms stay gated; the observation at +2 000 ms is ungated and holds one
     *   sample.
     * TA2 (user-observable): The silence a seek inserts, and the ramp after it, never step the rate down.
     * TA3 (semantics): The canary's seek gate (2 000 ms), reused, and window clearing under a gate.
     */
    @Test
    fun `the seek gate clears the window and holds for two seconds`() {
        val d = Driver()
        repeat(10) { d.next() }
        val seek = d.next(seekStep = 9_600L)
        assertTrue(seek.gated)
        assertEquals(0, seek.figures.samples)
        for (i in 1..19) {
            val o = d.next()
            assertTrue("+${i * 100} ms", o.gated)
            assertEquals(0, o.figures.samples)
        }
        val open = d.next()
        assertFalse(open.gated)
        assertEquals(1, open.figures.samples)
    }

    /**
     * TA1 (what tested): After a Cost edge, observations under a NEW reader key (a drain-swap installed a
     *   fresh reader whose counters restart near zero): the first observation holds exactly ONE sample
     *   (the old window is cleared), is not an edge, and an old-reader window never joins the new one;
     *   the session-scoped silence witness survives the key change, so the new reader's first observation,
     *   if silence advanced, is starving (allStarving).
     * TA2 (user-observable): A fault on the track that just ended never steps down the track that follows.
     * TA3 (semantics): Reader identity clears the window and the edge state, not the transport witnesses.
     */
    @Test
    fun `a new reader key restarts the window but not the transport witness`() {
        val d = Driver()
        d.next(starving = false)
        repeat(40) { d.next() }
        d.key = Any()
        d.process = 0L
        d.decoder = 0L
        d.zeroReads = 0L
        val first = d.next()
        assertEquals(1, first.figures.samples)
        assertTrue("silence advanced across the swap: starving", first.figures.allStarving)
        assertFalse(first.edge)
        assertEquals(ModulatorCostVerdict.Healthy, first.verdict)
    }

    /**
     * TA1 (what tested): Overload confessions: 5 loop resets gained at observation 3 give overloadDelta 5;
     *   2 more at the next observation (inside the 3.0 s cooldown) give 0; 1.0 s later still 0; once 3.0 s
     *   have passed since the confession the pending 2 are reported (overloadDelta 2); an observation with
     *   nothing gained reports 0; a new reader key whose counters restart at 0 leaves the cumulative total at
     *   7 and the confessed baseline where it was, and the 3.0 s cooldown keeps running across the change
     *   (the counters being session-cumulative, a new reader is not a new confession), so 3 events gained
     *   after the change are reported as 3 once 3.0 s have passed since the last confession.
     * TA2 (user-observable): Loop-stability resets reach the error inbox at most once per 3.0 s as the
     *   number gained, independent of any starvation verdict.
     * TA3 (semantics): CONFESSION_COOLDOWN_NANOS (3.0 s), cumulative-delta accounting.
     */
    @Test
    fun `overload confessions are rate limited and report the gain`() {
        val d = Driver()
        d.next(starving = false)
        d.next(starving = false)
        d.next(starving = false)
        val first = d.next(starving = false, overloadStep = 5L)
        assertEquals(5L, first.overloadDelta)
        assertEquals(0L, d.next(starving = false, overloadStep = 2L).overloadDelta)
        repeat(9) { assertEquals(0L, d.next(starving = false).overloadDelta) }
        // 1.0 s after the confession, then up to 2.9 s: still cooling.
        repeat(19) { assertEquals(0L, d.next(starving = false).overloadDelta) }
        // 3.0 s after the confession (30 observations of 100 ms; the cooldown is inclusive): reported.
        assertEquals(2L, d.next(starving = false).overloadDelta)
        assertEquals(0L, d.next(starving = false).overloadDelta)
        d.key = Any()
        d.overloads = 0L
        d.next(starving = false)
        // Still cooling: the cooldown is not reset by the new reader (this observation is 0.3 s after the confession).
        assertEquals(0L, d.next(starving = false, overloadStep = 3L).overloadDelta)
        repeat(26) { assertEquals(0L, d.next(starving = false).overloadDelta) }
        assertEquals(3L, d.next(starving = false).overloadDelta)
    }

    /**
     * TA1 (what tested): A reader change with an UNCONFESSED delta: 5 overloads, 4 clamped steps and 2
     *   non-finite samples are observed at observation 3 (the overload and non-finite deltas are
     *   confessed; the clamped steps have no delta at all); 2, 3 and 1 more arrive inside the cooldown and
     *   are observed; the reader key changes and the new reader's counters restart at 0. No delta is
     *   reported on the first observations of the new reader (cooling); 3.0 s after the confession
     *   (the 30th observation after it) the pending overload 2 and non-finite 1 are reported - the same
     *   numbers, from the cumulative baseline - and the session totals read 7, 7 and 3 (the clip total
     *   survives the reader change though it is never confessed).
     * TA2 (user-observable): A loop event counted just before a track change is still reported, and the
     *   clip count in the diagnostics export does not lose the old reader's steps.
     * TA3 (semantics): `ConfessionCursor` is session-cumulative (finished total + live value, baseline
     *   and cooldown clock kept across a reader change); seat E P1 F3; the clip total keeps that
     *   accumulation (`ConfessionCursor.track`) with no confession (Coda of the Shaped Bit, the Counted Clamp).
     */
    @Test
    fun `a reader change keeps an unconfessed delta pending and the clip total whole`() {
        val d = Driver()
        d.next(starving = false)
        d.next(starving = false)
        d.next(starving = false)
        val first = d.next(starving = false, overloadStep = 5L, clipStep = 4L, nonFiniteStep = 2L)
        assertEquals(Pair(5L, 2L), Pair(first.overloadDelta, first.nonFiniteDelta))
        assertEquals(ModulatorLoopEventTotals(5L, 4L, 2L), first.totals)
        val cooling = d.next(starving = false, overloadStep = 2L, clipStep = 3L, nonFiniteStep = 1L)
        assertEquals(Pair(0L, 0L), Pair(cooling.overloadDelta, cooling.nonFiniteDelta))
        d.key = Any()
        d.overloads = 0L; d.clips = 0L; d.nonFinite = 0L
        // The confession was observation 3; 3.0 s after it is observation 33, so observations 5..32 are cooling.
        repeat(28) {
            val o = d.next(starving = false)
            assertEquals(Pair(0L, 0L), Pair(o.overloadDelta, o.nonFiniteDelta))
            assertEquals(ModulatorLoopEventTotals(7L, 7L, 3L), o.totals)
        }
        val due = d.next(starving = false)
        assertEquals(Pair(2L, 1L), Pair(due.overloadDelta, due.nonFiniteDelta))
        assertEquals(ModulatorLoopEventTotals(7L, 7L, 3L), due.totals)
        val after = d.next(starving = false)
        assertEquals(Pair(0L, 0L), Pair(after.overloadDelta, after.nonFiniteDelta))
    }

    /**
     * TA1 (what tested): The two confessed cursors are independent and the clip counter confesses nothing:
     *   3 overloads gained at observation 4 are reported (overloadDelta 3, nonFiniteDelta 0); 3 clamped
     *   steps gained at the next observation produce NO delta of either kind and appear in the totals
     *   (clips 3); a non-finite sample gained then is reported at once although the overload cursor is
     *   cooling; 5 more overloads gained at the next observation are held until 3.0 s after the overload
     *   confession and then reported as 5; the clip total keeps climbing throughout.
     * TA2 (user-observable): A storm of one kind cannot spend the cooldown of another kind's confession,
     *   and a clamp never asks anything of the listener (it only moves the diagnostics count).
     * TA3 (semantics): One cursor per confessed counter, each with its own cooldown clock; the clip
     *   counter is only tracked (Coda of the Shaped Bit, the Counted Clamp).
     */
    @Test
    fun `each confessed counter has its own cursor and cooldown and the clip is only counted`() {
        val d = Driver()
        d.next(starving = false)
        d.next(starving = false)
        d.next(starving = false)
        val overload = d.next(starving = false, overloadStep = 3L)
        assertEquals(Pair(3L, 0L), Pair(overload.overloadDelta, overload.nonFiniteDelta))
        val clipOnly = d.next(starving = false, clipStep = 3L)
        assertEquals(Pair(0L, 0L), Pair(clipOnly.overloadDelta, clipOnly.nonFiniteDelta))
        assertEquals(ModulatorLoopEventTotals(3L, 3L, 0L), clipOnly.totals)
        val nonFinite = d.next(starving = false, nonFiniteStep = 1L)
        assertEquals(Pair(0L, 1L), Pair(nonFinite.overloadDelta, nonFinite.nonFiniteDelta))
        val held = d.next(starving = false, overloadStep = 5L, clipStep = 2L)
        assertEquals(0L, held.overloadDelta)
        assertEquals(ModulatorLoopEventTotals(8L, 5L, 1L), held.totals)
        // The overload confession was 3 observations ago; 3.0 s after it is the 30th observation after it.
        repeat(26) { assertEquals(0L, d.next(starving = false).overloadDelta) }
        assertEquals(5L, d.next(starving = false).overloadDelta)
        assertEquals(0L, d.next(starving = false).overloadDelta)
    }

    /**
     * TA1 (what tested): The session totals follow the cumulative counts across a reader change:
     *   after 3 overloads, 2 clamped steps and 1 non-finite sample the totals read (3, 2, 1); after a
     *   reader change and 4, 1 and 0 more on the new reader they read (7, 3, 1).
     * TA2 (user-observable): The diagnostics export states how many events the session has seen, not how
     *   many the last track saw.
     * TA3 (semantics): `ModulatorWatchObservation.totals` (finished total + live value).
     */
    @Test
    fun `the session totals are cumulative across readers`() {
        val d = Driver()
        d.next(starving = false)
        assertEquals(ModulatorLoopEventTotals(3L, 2L, 1L), d.next(starving = false, overloadStep = 3L, clipStep = 2L, nonFiniteStep = 1L).totals)
        d.key = Any()
        d.overloads = 0L; d.clips = 0L; d.nonFinite = 0L
        d.next(starving = false)
        assertEquals(ModulatorLoopEventTotals(7L, 3L, 1L), d.next(starving = false, overloadStep = 4L, clipStep = 1L).totals)
    }
}
