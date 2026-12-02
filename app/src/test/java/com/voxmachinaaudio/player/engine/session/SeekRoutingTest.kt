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

import com.voxmachinaaudio.player.engine.session.SeekRouting.Route
import com.voxmachinaaudio.player.audio.source.HotSwappableResamplerSource
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Test
import com.voxmachinaaudio.player.engine.session.SessionLifecycleManagerFixture as Fixture

/**
 * Coda of the Even Interval, I-C4: the PRODUCTION seek decision ([SeekRouting]) that
 * `SessionCreationDispatcher`'s `onSeekRequested` binder calls, tested directly (not a hand-mirrored copy).
 * Attestation standard: `Doctrine/test_attestation_charter.md`. Declared fakes (TA3): the `seek` cases use
 * [SessionLifecycleManagerFixture] pipelines (real Pipeline values over unstarted stub producers; the seek is read
 * from the test-held pending-seek cell) and pass no resampler, except the one installed-rate case
 * (`seek maps at the resampler's installed rate...`), which installs a real [HotSwappableResamplerSource] with an
 * identity kernel (no JNI); the full installed-rate path across a swap is driven by `CodaSeekProductionPathRigTest`;
 * the other cases are pure.
 */
class SeekRoutingTest {

    /**
     * TA1 (what tested): [SeekRouting.route] over all eight combinations of (installed float, installed DsdPcm,
     *   captured DsdPcm): float wins whenever present; else the installed DsdPcm; else the captured decimator;
     *   else NONE.
     * TA2 (user-observable): After DSD to PCM a seek reaches the live float pipeline, after PCM to DSD the live
     *   decimator, and a stopped captured decimator is never preferred over a live one.
     * TA3 (semantics): Campaign I-C2 "Seek routing": `float ?: dsdPcm ?: captured`; the captured pipeline serves
     *   only the window before the first install.
     */
    @Test
    fun `route selects float then installed decimator then captured then none`() {
        for (f in listOf(false, true)) for (d in listOf(false, true)) for (c in listOf(false, true)) {
            val expected = when {
                f -> Route.FLOAT
                d -> Route.DSD_PCM
                c -> Route.CAPTURED_DSD_PCM
                else -> Route.NONE
            }
            assertEquals("float=$f dsdPcm=$d captured=$c", expected, SeekRouting.route(f, d, c))
        }
    }

    /**
     * TA1 (what tested): [SeekRouting.sourceRateHz] precedence: a positive installed (resampler) input rate wins over
     *   the float pipeline's rate and the captured rate; null, zero and negative installed rates fall through to the
     *   float pipeline's rate, and with none to the captured rate.
     * TA2 (user-observable): A seek in the second track of a DSD session maps at the second track's own rate, not
     *   the first track's.
     * TA3 (semantics): Campaign I-C1: `sessionResampler.inputRateHz` when positive; the old
     *   `activeSessionPipeline?.format ?: captured` read remains only as the fallback for a non-positive rate.
     */
    @Test
    fun `sourceRateHz prefers the positive installed rate and falls through otherwise`() {
        assertEquals(705_600, SeekRouting.sourceRateHz(705_600, 352_800, 44_100))
        assertEquals(705_600, SeekRouting.sourceRateHz(705_600, null, 44_100))
        assertEquals(352_800, SeekRouting.sourceRateHz(null, 352_800, 44_100))
        assertEquals(352_800, SeekRouting.sourceRateHz(-1, 352_800, 44_100))
        assertEquals(352_800, SeekRouting.sourceRateHz(0, 352_800, 44_100))
        assertEquals(44_100, SeekRouting.sourceRateHz(-1, null, 44_100))
        assertEquals(44_100, SeekRouting.sourceRateHz(null, null, 44_100))
    }

    /**
     * TA1 (what tested): [SeekRouting.sourceFrames] on the worked DSD pairs at a 192 kHz output: a seek to 2:00 in
     *   track B (23,040,000 output frames) maps to 84,672,000 source frames at DSD256's 705,600 Hz (NOT the
     *   42,336,000 the first track's 352,800 Hz gives); the reverse pair maps 2:00 at 352,800 Hz to 42,336,000
     *   (NOT 84,672,000, which runs past the end); equal rates are the identity; zero maps to zero.
     * TA2 (user-observable): Seeking to 2:00 lands at 2:00 on a DSD64 to DSD256 queue (it landed at 1:00), and a
     *   DSD256 to DSD64 seek no longer runs past the end of the content.
     * TA3 (semantics): Campaign F1 and I-C1: output frames to source frames at the INSTALLED rate, multiply first.
     */
    @Test
    fun `sourceFrames maps the worked DSD pairs at the installed rate`() {
        val twoMinutes = 120L * 192_000L
        assertEquals(23_040_000L, twoMinutes)
        assertEquals(84_672_000L, SeekRouting.sourceFrames(twoMinutes, 705_600, 192_000))
        assertEquals(42_336_000L, SeekRouting.sourceFrames(twoMinutes, 352_800, 192_000))
        assertEquals(twoMinutes, SeekRouting.sourceFrames(twoMinutes, 192_000, 192_000))
        assertEquals(0L, SeekRouting.sourceFrames(0L, 705_600, 192_000))
    }

    private val twoMinutesOut = 120L * 192_000L

    /**
     * TA1 (what tested): [SeekRouting.seek] with no installed pointer and a captured decimator (the window before
     *   the first install): returns CAPTURED_DSD_PCM, the captured decimator receives the seek at the captured
     *   rate (2:00 at 352,800 Hz = 42,336,000 frames).
     * TA2 (user-observable): A seek issued before the first track change still reaches the decimator that is playing.
     * TA3 (semantics): Campaign I-C2 "captured pipeline serves only the window before the first install"; I-C1
     *   fallback to the captured rate when no resampler/float rate exists.
     */
    @Test
    fun `seek reaches the captured decimator only when both installed pointers are null`() {
        val captured = Fixture.dsdPcmProbe(352_800)
        val route = SeekRouting.seek(null, null, null, captured.pipeline, 352_800, 192_000, twoMinutesOut)
        assertEquals(Route.CAPTURED_DSD_PCM, route)
        assertEquals(42_336_000L, captured.seekFrame.get())
    }

    /**
     * TA1 (what tested): [SeekRouting.seek] with nothing installed and no captured decimator returns NONE and
     *   delivers to no pipeline (the unrelated probes' cells stay -1).
     * TA2 (user-observable): A seek with no live pipeline does nothing rather than reaching a stopped one.
     * TA3 (semantics): Campaign I-C2 "Seek routing" NONE arm.
     */
    @Test
    fun `seek with nothing to seek returns NONE and delivers nothing`() {
        val bystander = Fixture.dsdPcmProbe(352_800)
        val route = SeekRouting.seek(null, null, null, null, 352_800, 192_000, twoMinutesOut)
        assertEquals(Route.NONE, route)
        assertEquals(-1L, bystander.seekFrame.get())
    }

    /**
     * TA1 (what tested): [SeekRouting.seek] with an installed decimator and a stale captured one: returns DSD_PCM,
     *   the installed decimator receives 2:00 at its rate (no resampler: the rate is the captured 705,600 Hz),
     *   the captured one receives nothing.
     * TA2 (user-observable): After a track change a seek reaches the live decimator, not the stopped first one.
     * TA3 (semantics): Campaign I-C2 installed-before-captured selection.
     */
    @Test
    fun `seek prefers the installed decimator over the captured one`() {
        val installed = Fixture.dsdPcmProbe(705_600)
        val captured = Fixture.dsdPcmProbe(352_800)
        val route = SeekRouting.seek(null, null, installed.pipeline, captured.pipeline, 705_600, 192_000, twoMinutesOut)
        assertEquals(Route.DSD_PCM, route)
        assertEquals(84_672_000L, installed.seekFrame.get())
        assertEquals(-1L, captured.seekFrame.get())
    }

    /**
     * TA1 (what tested): [SeekRouting.seek] with an installed float pipeline (44,100 Hz), a transient installed
     *   decimator and a captured one, no resampler: returns FLOAT; the float pipeline receives 2:00 at its own
     *   format rate (5,292,000 frames); the decimators receive nothing.
     * TA2 (user-observable): After a DSD to FLAC change the seek lands in the FLAC track at the FLAC rate.
     * TA3 (semantics): Campaign I-C2 float-first selection with the transient declared; I-C1 float-format fallback.
     */
    @Test
    fun `seek prefers the installed float pipeline and maps at its format rate`() {
        val float = Fixture.floatProbe(44_100)
        val dsd = Fixture.dsdPcmProbe(352_800)
        val captured = Fixture.dsdPcmProbe(352_800)
        val route = SeekRouting.seek(null, float.pipeline, dsd.pipeline, captured.pipeline, 352_800, 192_000, twoMinutesOut)
        assertEquals(Route.FLOAT, route)
        assertEquals(5_292_000L, float.seekFrame.get())
        assertEquals(-1L, dsd.seekFrame.get())
        assertEquals(-1L, captured.seekFrame.get())
    }

    /**
     * TA1 (what tested): [SeekRouting.seek] with a REAL [HotSwappableResamplerSource] installed at 705,600 Hz and a
     *   float pipeline whose format still says 44,100 Hz (a stale or not-yet-rebound pipeline): the resampler's
     *   installed rate wins, 2:00 maps to 84,672,000 frames (not 5,292,000), delivered to the float pipeline
     *   (route FLOAT is unchanged by the rate).
     * TA2 (user-observable): A seek maps by the rate actually playing, never by a pipeline description that lags it.
     * TA3 (semantics): Campaign I-C1 "installed rate first; the float format only as the fallback for a
     *   non-positive rate". Declared fake: the resampler's kernel is an identity pass-through (no JNI), the
     *   installed-rate field under test is the real one.
     */
    @Test
    fun `seek maps at the resampler's installed rate before the float pipeline's format`() {
        val inner = Fixture.FiniteFloatSource(705_600, 1_000)
        val resampler = HotSwappableResamplerSource(
            inner = inner,
            inputRateHz = 705_600,
            outputRateHz = 192_000,
            filterMode = ResamplerFilterMode.MATHEMATICAL,
            resamplerFactory = { up, _ -> up },
            replayWindow = { _, _, _, _ -> null },
            stageExecutor = java.util.concurrent.Executor { it.run() },
        )
        try {
            assertEquals(705_600, resampler.inputRateHz)
            val float = Fixture.floatProbe(44_100)
            val route = SeekRouting.seek(resampler, float.pipeline, null, null, 44_100, 192_000, twoMinutesOut)
            assertEquals(Route.FLOAT, route)
            assertEquals(84_672_000L, float.seekFrame.get())
        } finally {
            resampler.close()
        }
    }
}
