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
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * SNC Step 8c — Logis P1 test-coverage closure (2026-05-18).
 *
 * Dedicated unit test for the Iron Seal restoration path on
 * [buildDsdPcmFallbackRegimeCore] — the pure-helper extraction of the dispatcher
 * method whose stamp-back invariant
 * (`Selected.copy(policy = userPolicy)`) is the load-bearing artifact of the
 * Rite of the Sealed Heresy (2026-05-16) and Iron Seal contract (2026-04-15).
 *
 * **Why a dedicated unit:** the prior body of [SealedHeresyRegimePolicyTest]
 * exercises the stamp-back arithmetic on the data class and the consumer
 * routing expression, but never invokes `buildDsdPcmFallbackRegime` itself —
 * the function's policy preservation was only proved transitively via
 * integration paths. Magos Juris signed off boundary correctness via those
 * integration paths, but the Logis substrate audit (Step 8) flagged the
 * missing direct proof artifact as P1. This test closes that gap.
 *
 * **Test seam (Step 8c refactor):** `buildDsdPcmFallbackRegime` (instance
 * method on [SessionCreationDispatcher]) was refactored to a thin wrapper
 * over a package-level pure helper [buildDsdPcmFallbackRegimeCore] taking
 * all inputs as parameters. The refactor preserves the public contract of
 * the instance method verbatim — the dispatcher reads its lambdas and
 * delegates to the helper. Existing integration tests are unchanged.
 *
 * **Case A** — BIT_PERFECT user policy: the returned `Selected.policy` carries
 *   `BIT_PERFECT` (user intent), NOT `SOURCE_MATCHING` (classifier-input
 *   expediency). This is the load-bearing Iron Seal invariant.
 *
 * **Case B** — SOURCE_MATCHING user policy: passes through unchanged
 *   (no Iron Seal needed because `userPolicy == effectivePcmPolicy` by branch).
 *
 * **Case C** — null DSD source dsdRate: returns null (precondition guard).
 *
 * **Case D** — empty profiles (no advertised PCM rates): returns null
 *   (DSD_NO_FALLBACK_RATE precondition guard).
 */
class SessionCreationDispatcherIronSealTest {

    // Standard DSD64 stream info (2,822,400 Hz, stereo, recognised DsdRate).
    private val dsd64Stereo = DsdStreamInfo(
        sampleRateHz = DsdRate.DSD64.bitRateHz,
        channelCount = 2,
        sampleCountPerChannel = 2_822_400L,
        dsdRate = DsdRate.DSD64,
        durationMs = 1_000L,
        blockSizePerChannel = 4096,
        dataOffset = 92L,
        dataSize = 705_600L,
    )

    // A two-channel PCM session spec — channel count is the only field the
    // helper reads (used to construct the synthetic PCM source format for
    // reclassification).
    private val stereoSpec: StreamSpec = StreamSpec(
        sampleRateHz = 88_200,
        channelCount = 2,
        subslotSize = 3,
        bitResolution = 24,
        payloadFormat = PayloadFormat.S24_3LE,
        endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81,
        syncType = SyncType.ASYNCHRONOUS,
        maxPacketSize = 1024,
    )

    @Test
    fun `Case A - BIT_PERFECT user policy is stamped back over classifier-internal SOURCE_MATCHING expediency`() {
        // Iron Seal contract: published policy must reflect user intent, NOT the
        // classifier-input expediency policy used to admit the non-bit-matching
        // PCM fallback rate. DspChainManager x4 BP-gates + all UI lockout sites +
        // Iron Seal projector read regimeSelection.policy as session-static user policy.
        val result = buildDsdPcmFallbackRegimeCore(
            spec = stereoSpec,
            userPolicy = FidelityPolicy.BIT_PERFECT,
            dsdInfo = dsd64Stereo,
            profiles = TestProfiles.weaklingDac(),
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )

        assertNotNull("Helper must return a non-null result for DSD64 on the weakling DAC", result)
        assertTrue(
            "Helper must return Selected (not Rejected) for DSD64 on the weakling DAC",
            result is RegimeSelection.Selected,
        )
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "Iron Seal: returned policy MUST be userPolicy (BIT_PERFECT)",
            FidelityPolicy.BIT_PERFECT,
            selected.policy,
        )
        assertNotEquals(
            "Iron Seal: classifier-internal SOURCE_MATCHING expediency MUST NOT leak into the published policy",
            FidelityPolicy.SOURCE_MATCHING,
            selected.policy,
        )
    }

    @Test
    fun `Case B - SOURCE_MATCHING user policy passes through unchanged`() {
        // When userPolicy == SOURCE_MATCHING the if-branch makes effectivePcmPolicy
        // == userPolicy, so the stamp-back is a no-op. We assert that the helper
        // does not corrupt the SOURCE_MATCHING case (no regression from the fix).
        val result = buildDsdPcmFallbackRegimeCore(
            spec = stereoSpec,
            userPolicy = FidelityPolicy.SOURCE_MATCHING,
            dsdInfo = dsd64Stereo,
            profiles = TestProfiles.weaklingDac(),
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )

        assertNotNull("Helper must return non-null for SOURCE_MATCHING + viable DAC", result)
        assertTrue(
            "Helper must return Selected for SOURCE_MATCHING + viable DAC",
            result is RegimeSelection.Selected,
        )
        val selected = result as RegimeSelection.Selected
        assertEquals(
            "SOURCE_MATCHING must pass through unchanged (no stamp-back needed)",
            FidelityPolicy.SOURCE_MATCHING,
            selected.policy,
        )
    }

    @Test
    fun `Case C - null dsdRate yields null (precondition guard)`() {
        // The active DSD source may carry a null dsdRate when the stream rate is
        // unrecognised. The helper must short-circuit to null rather than try to
        // construct a fallback at an undefined rate.
        val unknownDsd = dsd64Stereo.copy(
            sampleRateHz = 1_234_567L,  // not a DsdRate
            dsdRate = null,
        )
        val result = buildDsdPcmFallbackRegimeCore(
            spec = stereoSpec,
            userPolicy = FidelityPolicy.BIT_PERFECT,
            dsdInfo = unknownDsd,
            profiles = TestProfiles.weaklingDac(),
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )

        assertNull("Helper must return null when DsdStreamInfo.dsdRate is null", result)
    }

    /**
     * TA1 (what tested): RE-POINTED by the Rite of the Concordant Postures G1 (D6). `buildDsdPcmFallbackRegimeCore` over a DAC that advertises no
     *   PCM rate (empty profiles) under BIT_PERFECT returns the TYPED `RegimeSelection.Rejected(DSD_NO_FALLBACK_RATE)` stamped with the user policy,
     *   the classifier's own refusal, no longer a bare null.
     * TA2 (user-observable): a DSD track that cannot be played as PCM on such a DAC is skipped with the true cause named, not a generic failure.
     * TA3 (semantics): Concordant Postures G1 D6 (the dispatcher's bare null becomes the classifier's typed refusal); charter Anti-Pattern 1 (no silent fallback); `charter.B2`.
     */
    @Test
    fun `Case D - DAC advertising no PCM rates yields the typed DSD_NO_FALLBACK_RATE refusal`() {
        val result = buildDsdPcmFallbackRegimeCore(
            spec = stereoSpec,
            userPolicy = FidelityPolicy.BIT_PERFECT,
            dsdInfo = dsd64Stereo,
            profiles = emptyList(),
            quirkProfile = DeviceQuirkRegistry.DEFAULT,
        )

        val rejected = result as? com.voxmachinaaudio.player.engine.regime.RegimeSelection.Rejected
        assertNotNull("Helper must refuse typed when no PCM rates are advertised: $result", rejected)
        assertEquals(com.voxmachinaaudio.player.engine.regime.TrackRejectionReason.DSD_NO_FALLBACK_RATE, rejected!!.reason)
        assertEquals("the refusal carries the user policy", FidelityPolicy.BIT_PERFECT, rejected.policy)
    }
}
