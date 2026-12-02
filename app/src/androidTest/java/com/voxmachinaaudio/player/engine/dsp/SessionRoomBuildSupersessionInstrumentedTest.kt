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

package com.voxmachinaaudio.player.engine.dsp

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Anchored Ceiling, campaign close, B2 (the Errant's P2-4): `DspChainManager.buildSessionConvolver` when the loaded IR is SUPERSEDED while the session's
 * re-fit runs. Executed on a device against the REAL manager (constructor), the REAL resurrection guard of `reresampleIrIfNeeded`, the REAL peak-gain measurer and the
 * REAL ConvolverProcessor native build.
 *
 * DECLARED SEAMS (the RoomBuildFailureSessionBuildInstrumentedTest idiom): the live session is an Unsafe-allocated PacedStreamingSession; the IR resample dispatcher is a
 * scripted fake that answers 1:1 (the samples unchanged) or null, and that performs the CONCURRENT load or clear deterministically from INSIDE its call (the window the
 * guard exists for: a loadConvolverIr / clearConvolverIr landing while the resample runs). `roomBuildFailureRecord` is read by reflection, since the published
 * state hides any record while no IR is loaded. A fresh manager per case. The session rate is 96,000 Hz and every IR is stored at 48,000 Hz unless stated, so each
 * fit goes through the dispatcher (an IR already at the rate answers at once without it).
 *
 * TA1 (what tested), WIDE, room enabled, the IR `old` = 64 taps at 48 kHz, `newer` = 128 taps at 48 kHz:
 *   (a) The dispatcher answers null for the IR still loaded: the result is (null, REFIT at 96,000), the record is REFIT at 96,000; one dispatcher call.
 *   (b) `newer` is loaded during the fit of `old`: (b1) the fit of `old` answers its samples (the guard discards it), (b2) it answers null; in both the result is a real
 *       processor built from `newer` at the session rate (128 taps, the native handle live), no failure, no record; two dispatcher calls (old, then newer).
 *   (c) The IR is CLEARED during the fit: (null, null), no record; one call.
 *   (d) A same-IR fit to 96,000 Hz WON (a 64-tap IR already at 96,000 is loaded during the fit): a processor built from that winner (64 taps), no failure, no record,
 *       ONE dispatcher call (the winner is already at the rate: it answers at once); the winner is still the loaded IR afterwards.
 *   (e) Superseded AGAIN (a third IR loaded during the fit of `newer`): (null, null), no record; two calls.
 * TA2 (user-observable): a room that is replaced or switched off while a track starts is never stated as "its IR could not be fitted"; the newest room plays.
 * TA3 (semantics): the B2 contract (the buildSessionConvolver KDoc: "Only a re-fit of the IR still loaded that answers null is REFIT; superseded again, nothing is stated").
 */
@RunWith(AndroidJUnit4::class)
class SessionRoomBuildSupersessionInstrumentedTest {

    private val unsafe: sun.misc.Unsafe =
        sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as sun.misc.Unsafe
    private val session: PacedStreamingSession = unsafe.allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession

    private fun ir(taps: Int, rate: Int = 48_000, name: String = "room$taps"): ConvolverIr {
        val samples = FloatArray(taps).also { it[0] = 1f; if (taps > 1) it[taps - 1] = 0.25f }
        return ConvolverIr(
            samples = samples, taps = taps, channels = 1, originalRateHz = 48_000, finalRateHz = rate, peakGainDb = 0f,
            displayName = name, sourceUri = null, rawSamples = samples,
        )
    }

    /** A dispatcher whose n-th call runs `during[n]` (the concurrent load or clear) and answers `answer[n]` (true: the samples, false: null). */
    private class Scripted(val during: List<() -> Unit>, val answer: List<Boolean>) : IrResampleDispatcher {
        var calls = 0
        override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? {
            val i = calls++
            during.getOrNull(i)?.invoke()
            return if (answer.getOrElse(i) { true }) samples else null
        }
    }

    private class Case(val build: DspChainManager.SessionRoomBuild, val calls: Int, val record: RoomBuildFailure?, val m: DspChainManager)

    private fun record(m: DspChainManager): RoomBuildFailure? =
        DspChainManager::class.java.getDeclaredField("roomBuildFailureRecord").also { it.isAccessible = true }.get(m) as RoomBuildFailure?

    private fun case(scope: CoroutineScope, script: (DspChainManager) -> Scripted): Case {
        lateinit var d: Scripted
        val proxy = object : IrResampleDispatcher {
            override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int) = d.resample(samples, channels, sourceRate, targetRate)
        }
        val m = DspChainManager(scope, {}, {}, { session }, { FidelityPolicy.WIDE }, { 2 }, EngineDiagnosticsPublisher(), proxy)
        d = script(m)
        val old = ir(64)
        val config = ConvolverConfiguration(enabled = true)
        m.setRoomIntentForTest(config, old)  // the intent's one test seam (Rite of the Held Room); the setters are private
        m.activeDspProcessingRateHz = 96_000
        val b = m.buildSessionConvolver(config, old, 96_000, 2, refusesProcessorChain = false)
        return Case(b, d.calls, record(m), m)
    }

    @Test
    fun a_superseded_fit_is_not_a_failure_and_only_the_loaded_ir_failing_is_refit() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val built = ArrayList<ConvolverProcessor>()
        try {
            // (a)
            val a = case(scope) { Scripted(emptyList(), listOf(false)) }
            // The failure is keyed by the IR whose fit failed (an identity this test does not hold), so it is read by rate and reason.
            fun isRefit96(f: RoomBuildFailure?) = f != null && f.rateHz == 96_000 && f.reason == RoomBuildFailure.Reason.REFIT
            assertNull(a.build.processor); assertTrue("(a) result", isRefit96(a.build.failure))
            assertTrue("(a) recorded", isRefit96(a.record)); assertEquals(1, a.calls)

            // (b1), (b2)
            for (firstAnswers in listOf(true, false)) {
                val newer = ir(128)
                val b = case(scope) { m -> Scripted(listOf({ m.setRoomIntentForTest(m.convolverConfiguration, newer) }), listOf(firstAnswers, true)) }
                val p = b.build.processor
                assertNotNull("(b, first answers $firstAnswers) built from the newer IR", p); built += p!!
                assertNull(b.build.failure); assertNull("nothing recorded", b.record)
                assertEquals("the newer IR's taps", 128, p.irTaps)
                assertEquals("at the session rate", 96_000, p.committedIrFacts?.finalRateHz)
                assertEquals("old, then newer", 2, b.calls)
            }

            // (c)
            val c = case(scope) { m -> Scripted(listOf({ m.setRoomIntentForTest(m.convolverConfiguration, null) }), listOf(true)) }
            assertNull(c.build.processor); assertNull("(c) no failure", c.build.failure); assertNull("(c) nothing recorded", c.record); assertEquals(1, c.calls)

            // (d)
            val winner = ir(64, rate = 96_000, name = "winner")
            val d = case(scope) { m -> Scripted(listOf({ m.setRoomIntentForTest(m.convolverConfiguration, winner) }), listOf(true)) }
            val dp = d.build.processor
            assertNotNull("(d) built from the winner", dp); built += dp!!
            assertNull(d.build.failure); assertNull(d.record)
            assertEquals("(d) the winner answers at once: one call", 1, d.calls)
            assertEquals(64, dp.irTaps); assertEquals(96_000, dp.committedIrFacts?.finalRateHz)
            assertSame("the winner is still the loaded IR", winner, d.m.loadedConvolverIr)

            // (e)
            val newest = ir(256)
            val e = case(scope) { m ->
                val newer = ir(128)
                Scripted(listOf({ m.setRoomIntentForTest(m.convolverConfiguration, newer) }, { m.setRoomIntentForTest(m.convolverConfiguration, newest) }), listOf(true, true))
            }
            assertNull(e.build.processor); assertNull("(e) superseded again: nothing stated", e.build.failure); assertNull(e.record); assertEquals(2, e.calls)
        } finally {
            built.forEach { it.destroy() }
            scope.cancel()
        }
    }
}
