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

import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.audio.diagnostics.RoomBuildFailure
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.session.PacedStreamingSession
import com.voxmachinaaudio.player.engine.session.SessionFactory
import com.voxmachinaaudio.player.ui.viewmodel.projectConvolverRow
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

/**
 * Rite of the Anchored Ceiling cure round (the Errant's P1-2): the SESSION-BUILD arm of G2b, executed on a device against the REAL native library, from the room build's catch to the published row state.
 *
 * Path (Law XIV): `DspChainManager.buildSessionConvolver` (the real REFIT / BUILD arms, the production ConvolverProcessor constructor and native bridge, `recordRoomBuildFailure`), the very call
 * SessionCreationDispatcher.buildFloat makes (pinned as text in RoomBuildFailureRowTest / RoomBuildFailureStateTest) -> the REAL `SessionFactory.createSession` with the result's processor and failure
 * (its `ConvolverDynamicState` seed) -> `SessionAssemblyResult.classificationInput` -> the REAL `projectConvolverRow` -> `ConvolverRowUiState.roomBuildFailure`; and, beside it, the manager's published
 * `buildLiveConvolverDynamicState().roomBuildFailure`.
 * DECLARED SEAMS (the RoomBuildFailureEntrypointInstrumentedTest idiom): the live session is an Unsafe-allocated PacedStreamingSession; the IR resample dispatcher is a controllable fake (the only way to make
 * the REFIT arm null on demand); the factory's UsbDevice and UsbDeviceConnection are Unsafe-allocated shells (the G8 has no DAC; the factory only builds the session object, it never opens the device, and
 * no session is started); the descriptor profile and the source are stated by hand. The dispatcher's own body up to this call (wake lock, resampler, the other stages) is not run.
 *
 * TA1 (what tested), WIDE policy, room enabled, a 64-tap mono IR stored at 48 kHz:
 *   (1) BUILD: channel count 3 (the session's wire), so the REAL ConvolverProcessor constructor throws (`require(channelCount in 1..2)`): the result is (null, RoomBuildFailure(48_000, BUILD)); the manager publishes
 *       the same fact; the factory's seed and the projected row carry RoomBuildFailure(48_000, BUILD), row not enabled.
 *   (2) REFIT: session rate 96,000 (the IR must be re-fitted) and the dispatcher answers null: (null, RoomBuildFailure(96_000, REFIT)) at the result, the manager, the seed and the row.
 *   (3) CLEAN: rate 48,000, 2 channels, the re-fit answers: a real processor (native handle live, 64 taps) and no failure; the factory seeds no failure and the row is enabled, 64 taps, roomBuildFailure null.
 *       The manager's record from step 2 is NOT cleared by a clean session build: it stays until an install or the session's adoption (adoptSessionProcessors) clears it, by design (RoomBuildFailureStateTest);
 *       adoption is not run here, so the manager still publishes REFIT at step 3, asserted as the stated lifetime.
 * TA2 (user-observable): a room that fails to build when a track starts is stated on the card with the rate and the cause; a room that builds shows as the room.
 * TA3 (semantics): AC-I6 at session build; campaign section 17 (Logis P1-2, the Errant's P1-2: the session-build arm executed, not only pinned).
 */
@RunWith(AndroidJUnit4::class)
class RoomBuildFailureSessionBuildInstrumentedTest {

    private val unsafe: sun.misc.Unsafe =
        sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as sun.misc.Unsafe

    private fun <T> shell(c: Class<T>): T = c.cast(unsafe.allocateInstance(c))!!

    private class Silence(override val sampleRateHz: Int, override val channelCount: Int) : PcmFloatSource {
        override val sourceBitDepth = 32
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int { java.util.Arrays.fill(target, 0, requestedFrames * channelCount, 0f); return requestedFrames }
        override fun close() {}
    }

    private fun profile(rate: Int, channels: Int) = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4,
        syncType = SyncType.ASYNCHRONOUS, channelCount = channels, subslotSize = 3, bitResolution = 24, maxPacketSize = 1024,
        sampleRates = setOf(rate), endpointInterval = 1,
    )

    private fun spec(rate: Int, channels: Int) = StreamSpec(
        sampleRateHz = rate, channelCount = channels, subslotSize = 3, bitResolution = 24, payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x01, feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 1024,
    )

    /** The factory's seed and the card's row for one session build's result. */
    private fun row(rate: Int, channels: Int, build: DspChainManager.SessionRoomBuild) =
        SessionFactory.createSession(
            device = shell(UsbDevice::class.java), connection = shell(UsbDeviceConnection::class.java),
            profile = profile(rate, channels), spec = spec(rate, channels), source = Silence(rate, channels),
            sourceSampleRateHz = rate, targetFrames = rate.toLong(),
            convolverProcessor = build.processor, roomBuildFailure = build.failure, fidelityPolicy = FidelityPolicy.WIDE,
        ).let { r ->
            val snap = assertNotNullAndGet(r.classificationInput)
            Triple(snap.dynamic.convolver.roomBuildFailure, projectConvolverRow(snap), r)
        }

    private fun <T> assertNotNullAndGet(v: T?): T { assertNotNull("the float session carries its classification input", v); return v!! }

    @Test
    fun the_session_build_arm_states_a_failed_room_from_the_catch_to_the_row_and_a_clean_build_states_none() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val resampleNull = AtomicBoolean(true)
        val dispatcher = object : IrResampleDispatcher {
            override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray? =
                if (resampleNull.get()) null else samples
        }
        val session = shell(PacedStreamingSession::class.java)
        val m = DspChainManager(scope, {}, {}, { session }, { FidelityPolicy.WIDE }, { 2 }, EngineDiagnosticsPublisher(), dispatcher)
        var clean: ConvolverProcessor? = null
        try {
            val taps = 64
            val samples = FloatArray(taps).also { it[0] = 1f }
            val ir = ConvolverIr(
                samples = samples, taps = taps, channels = 1, originalRateHz = 48_000, finalRateHz = 48_000, peakGainDb = 0f,
                displayName = "session-build-witness", sourceUri = null, rawSamples = samples,
            )
            val config = ConvolverConfiguration(enabled = true)
            m.setRoomIntentForTest(config, ir)  // the intent's one test seam (Rite of the Held Room); the setters are private

            // (1) BUILD: a 3-channel session; the real constructor throws.
            m.activeDspProcessingRateHz = 48_000
            val b = m.buildSessionConvolver(config, ir, 48_000, 3, refusesProcessorChain = false)
            val wantBuild = RoomBuildFailure(48_000, RoomBuildFailure.Reason.BUILD)  // equal by rate and reason; the failed IR is the manager's private key
            assertNull(b.processor)
            assertEquals("the result", wantBuild, b.failure)
            assertEquals("the manager publishes it", wantBuild, m.buildLiveConvolverDynamicState().roomBuildFailure)
            val (bSeed, bRow, _) = row(48_000, 3, b)
            assertEquals("the factory seeds it", wantBuild, bSeed)
            assertEquals("the row states it", wantBuild, bRow.roomBuildFailure)
            assertFalse(bRow.masterEnabled)

            // (2) REFIT: the session runs at 96 kHz, the IR is stored at 48 kHz, the re-fit yields null.
            m.activeDspProcessingRateHz = 96_000
            val r = m.buildSessionConvolver(config, ir, 96_000, 2, refusesProcessorChain = false)
            val wantRefit = RoomBuildFailure(96_000, RoomBuildFailure.Reason.REFIT)
            assertNull(r.processor)
            assertEquals("the result", wantRefit, r.failure)
            assertEquals("the manager publishes it", wantRefit, m.buildLiveConvolverDynamicState().roomBuildFailure)
            val (rSeed, rRow, _) = row(96_000, 2, r)
            assertEquals("the factory seeds it", wantRefit, rSeed)
            assertEquals("the row states it", wantRefit, rRow.roomBuildFailure)
            assertFalse(rRow.masterEnabled)

            // (3) CLEAN: the IR's own rate, stereo, a real native build.
            m.activeDspProcessingRateHz = 48_000
            resampleNull.set(false)
            val c = m.buildSessionConvolver(config, ir, 48_000, 2, refusesProcessorChain = false)
            clean = c.processor
            assertNull("a clean build states no failure", c.failure)
            assertNotNull("a real processor", c.processor)
            assertFalse("the native handle is live", c.processor!!.isDestroyed)
            assertEquals(64, c.processor!!.irTaps)
            val (cSeed, cRow, _) = row(48_000, 2, c)
            assertNull("the factory seeds no failure for a built room", cSeed)
            assertNull("the row states no failure", cRow.roomBuildFailure)
            assertTrue("the row shows the room", cRow.masterEnabled)
            assertEquals("the row shows its taps", 64, cRow.irTaps)
            assertEquals("the manager keeps the REFIT record until an install or adoption clears it (by design)", wantRefit, m.buildLiveConvolverDynamicState().roomBuildFailure)

            // Control: a room not wanted is neither built nor failed.
            val off = m.buildSessionConvolver(ConvolverConfiguration(enabled = false), ir, 48_000, 2, refusesProcessorChain = false)
            assertNull(off.processor); assertNull(off.failure)
        } finally {
            clean?.destroy()
            scope.cancel()
        }
    }
}
