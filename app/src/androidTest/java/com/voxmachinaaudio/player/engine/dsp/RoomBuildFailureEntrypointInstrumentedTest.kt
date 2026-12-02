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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Anchored Ceiling G2b, section 17 (Logis P1-2, Scrutator P1-B), on a device against the REAL native library: the failure-to-fact chain, executed.
 *
 * Path (Law XIV): entrypoint `DspChainManager.applyConvolverHotSwap()` (the real manager; the production ConvolverProcessor constructor and native bridge; the production peak measurer) ->
 * `launchConvolverBuild` on Dispatchers.Default -> `failConvolverBuild` / `installNewConvolver` -> `buildLiveConvolverDynamicState()` (the published `ConvolverDynamicState.roomBuildFailure`).
 * DECLARED SEAMS: the live session is an Unsafe-allocated PacedStreamingSession (the StageEdgeFsmTest idiom: the manager only compares it by identity and assigns its processor field); the IR resample
 * dispatcher is a controllable fake (it is the only way to make the REFIT arm null on demand; production keeps NativeIrResampleDispatcher); the channel count is the manager's own injected lambda.
 *
 * TA1 (what tested), three steps on one manager (WIDE policy, room enabled, a 64-tap mono IR stored at 48 kHz, session rate 48,000):
 *   (1) BUILD: the channel-count lambda answers 3, so the REAL ConvolverProcessor constructor throws (`require(channelCount in 1..2)`): the published state carries RoomBuildFailure(48_000, BUILD), masterEnabled false.
 *   (2) REFIT: the session rate becomes 96,000 (the IR is stored at 48 kHz, so it must be re-fitted) and the dispatcher answers null: RoomBuildFailure(96_000, REFIT) (the rate is the SESSION's, the reason the arm's).
 *   (3) CLEAR: rate 48,000, channel count 2, the real native build succeeds and installs: roomBuildFailure is null, masterEnabled true, and the processor is real (native handle live), then destroyed.
 * TA2 (user-observable): the card's Room row appears with the rate and the cause of a failed build, and goes when a build succeeds.
 * TA3 (semantics): AC-I6 / campaign section 16 (lifetime: record gives the reason, live state decides, cleared by a successful install).
 */
@RunWith(AndroidJUnit4::class)
class RoomBuildFailureEntrypointInstrumentedTest {

    private fun unsafeSession(): PacedStreamingSession {
        val f = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }
        return (f.get(null) as sun.misc.Unsafe).allocateInstance(PacedStreamingSession::class.java) as PacedStreamingSession
    }

    private fun waitFor(what: String, cond: () -> Boolean) {
        val deadline = System.currentTimeMillis() + 10_000
        while (!cond()) {
            if (System.currentTimeMillis() > deadline) throw AssertionError("timed out waiting for $what")
            Thread.sleep(20)
        }
    }

    @Test
    fun a_failed_room_build_is_published_with_rate_and_reason_and_a_successful_build_clears_it() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val resampleNull = AtomicBoolean(true)
        val channels = AtomicInteger(3)
        val dispatcher = object : IrResampleDispatcher {
            override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? =
                if (resampleNull.get()) null else samples
        }
        val session = unsafeSession()
        val m = DspChainManager(scope, {}, {}, { session }, { FidelityPolicy.WIDE }, { channels.get() }, EngineDiagnosticsPublisher(), dispatcher)
        try {
            val taps = 64
            val samples = FloatArray(taps).also { it[0] = 1f }
            // The intent is private to the engine since the Rite of the Held Room: the one test seam writes it, with no reconcile (this test calls applyConvolverHotSwap itself).
            m.setRoomIntentForTest(
                ConvolverConfiguration(enabled = true),
                ConvolverIr(
                    samples = samples, taps = taps, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000, peakGainDb = 0f,
                    displayName = "entrypoint-witness", sourceUri = null, rawSamples = samples,
                ),
            )

            // (1) BUILD: the real constructor throws.
            m.activeDspProcessingRateHz = 48_000
            m.applyConvolverHotSwap()
            waitFor("the BUILD failure to publish") { m.buildLiveConvolverDynamicState().roomBuildFailure != null }
            val build = m.buildLiveConvolverDynamicState()
            assertEquals(48_000, build.roomBuildFailure?.rateHz)
            assertEquals(RoomBuildFailure.Reason.BUILD, build.roomBuildFailure?.reason)
            assertFalse(build.masterEnabled)
            assertNull(m.activeConvolverProcessor)

            // (2) REFIT: the session rate differs from the IR's stored rate and the re-fit yields null.
            m.activeDspProcessingRateHz = 96_000
            channels.set(2)
            m.applyConvolverHotSwap()
            waitFor("the REFIT failure to publish") {
                m.buildLiveConvolverDynamicState().roomBuildFailure.let { it?.rateHz == 96_000 && it.reason == RoomBuildFailure.Reason.REFIT }
            }
            assertFalse(m.buildLiveConvolverDynamicState().masterEnabled)

            // (3) CLEAR: a real native build at the IR's own rate installs and the failure is gone.
            m.activeDspProcessingRateHz = 48_000
            resampleNull.set(false)
            m.applyConvolverHotSwap()
            waitFor("the real room to install") { m.activeConvolverProcessor != null }
            val ok = m.buildLiveConvolverDynamicState()
            assertNull("a successful build clears the failure", ok.roomBuildFailure)
            assertTrue(ok.masterEnabled)
            assertFalse("the processor is the real native one", m.activeConvolverProcessor!!.isDestroyed)
            assertNotNull(m.activeConvolverProcessor)
        } finally {
            m.activeConvolverProcessor?.destroy()
            scope.cancel()
        }
    }
}
