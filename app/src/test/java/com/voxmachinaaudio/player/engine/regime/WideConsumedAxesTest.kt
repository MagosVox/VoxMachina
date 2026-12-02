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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Second Coda of the Wide Measure, D1 and D2: the one statement of which Wide axes a source consumes
 * (`wideConsumedAxes`), and its use by the real classifier on the DSD-to-PCM fallback. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class WideConsumedAxesTest {

    private val refusedNone = emptySet<Int>()
    private val rate = 48_000
    private val assumed16: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(rate, 96_000), channelCountAssumed = true)
    private val declared16: DescriptorProfile = TestProfiles.alt1S16()
    private val witnessed24: DescriptorProfile = TestProfiles.alt2S24()
    private val dsd = SourceFormat(2_822_400, 2, 1, encoding = SourceEncoding.DSD, dsdRateMultiplier = 64)

    /**
     * TA1 (what tested): Calls `wideConsumedAxes(target, refusedRatesHz)` directly: Auto/Auto, a full pair, a
     *   refused Wide rate, a rate-only target whose rate is refused, a rate-only and a depth-only target.
     *   (Modified by Chosen Measure Campaign I G1: the Annex pin parameters and the `sourceIsPcm`/`resolvedRateHz`
     *   parameters are gone; every source consumes the saved pair alike.)
     * TA2 (user-observable): The runtime skip and the picker's "tracks are skipped" line read this one answer; it says an
     *   axis is consulted only when the listener's saved choice (not a refused rate) is what plays.
     * TA3 (semantics): Second Coda I5 (one gate) as carried by the Chosen Measure I-1/I-4. The deleted rows (pin
     *   sovereignty over Wide, rite L14) are retired with the pins (I-4); the deleted DSD-fallback rows
     *   (`sourceIsPcm = false`, Second Coda P-L) are superseded by I-1 and re-covered by the two classifier-level
     *   tests below.
     */
    @Test
    fun `a source consumes each saved axis unless a refusal overrides it`() {
        assertEquals(WideConsumedAxes.NONE, wideConsumedAxes(target = WideOutputTarget.AUTO, refusedRatesHz = refusedNone))
        assertEquals(WideConsumedAxes(rate = true, depth = true), wideConsumedAxes(target = WideOutputTarget(96_000, 24), refusedRatesHz = refusedNone))
        assertEquals(WideConsumedAxes(rate = false, depth = true), wideConsumedAxes(target = WideOutputTarget(96_000, 24), refusedRatesHz = setOf(96_000)))
        assertEquals(WideConsumedAxes(rate = true, depth = false), wideConsumedAxes(target = WideOutputTarget(96_000, null), refusedRatesHz = setOf(48_000)))
        assertEquals(WideConsumedAxes(rate = false, depth = true), wideConsumedAxes(target = WideOutputTarget(null, 24), refusedRatesHz = refusedNone))
        assertFalse(wideConsumedAxes(target = WideOutputTarget(96_000, null), refusedRatesHz = setOf(96_000)).any)
    }

    private fun fallback(
        profiles: List<DescriptorProfile>, target: WideOutputTarget, resolvedRateHz: Int = rate,
    ): RegimeSelection = RegimeClassifier.classify(
        profiles = profiles, requestedSampleRateHz = resolvedRateHz, requestedChannelCount = 2,
        policy = FidelityPolicy.WIDE, userPolicy = FidelityPolicy.WIDE,
        sourceFormat = SourceFormat(resolvedRateHz, 2, 24), codecClass = CodecClass.UNCOMPRESSED,
        wideOutputTarget = target,
    )

    /**
     * TA1 (what tested): Runs the real classifier on the DSD-to-PCM re-entry (original encoding DSD) with a Wide depth
     *   16 on a DAC whose only 16-bit alternate has an assumed channel count (a witnessed 24-bit alternate also exists).
     *   Requires WIDE_OUTPUT_TARGET_CONFLICT, the refusal the PCM case earns (`WideAssumedChannelRuntimeTest`).
     *   Controls: Auto/Auto keeps the assumed alternate; the same 16-bit alternate DECLARED is selected.
     * TA2 (user-observable): DSD that is converted to PCM is refused on a guessed channel count exactly as PCM is; the
     *   listener's Wide choice is not honoured on a guess for one kind of file and not the other.
     * TA3 (semantics): Second Coda D1/I5 (one gate for PCM and the fallback). Guards the depth clause of
     *   `wideConsumedAxes` and the classifier's `candidateProfiles` filter on
     *   `wideConsumed.any`.
     */
    @Test
    fun `a wide depth on the dsd fallback refuses an assumed channel alternate like the pcm case`() {
        val refused = fallback(listOf(assumed16, witnessed24), WideOutputTarget(null, 16))
        assertTrue("$refused", refused is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, (refused as RegimeSelection.Rejected).reason)

        val auto = fallback(listOf(assumed16), WideOutputTarget.AUTO)
        assertTrue("Auto keeps the assumed alternate: $auto", auto is RegimeSelection.Selected)
        assertEquals(1, (auto as RegimeSelection.Selected).regime.alternateSetting)

        val declared = fallback(listOf(declared16, witnessed24), WideOutputTarget(null, 16))
        assertTrue("a declared alternate plays: $declared", declared is RegimeSelection.Selected)
        assertEquals(1, (declared as RegimeSelection.Selected).regime.alternateSetting)
    }

    /**
     * TA1 (what tested): Runs the real classifier through its DSD entry (DSD source, a DAC with no DSD capability, so the
     *   PCM fallback, default transport override) with the same Wide depth 16 and assumed-only 16-bit alternate.
     *   Requires the same WIDE_OUTPUT_TARGET_CONFLICT as the direct re-entry.
     * TA2 (user-observable): The refusal is reached by a real DSD track, not only by the helper shape.
     * TA3 (semantics): Second Coda D1 (`classifyDsd` PcmFallback passes the original DSD encoding into the gate).
     */
    @Test
    fun `a dsd source falling back to pcm reaches the same refusal through the dsd entry`() {
        val selection = RegimeClassifier.classify(
            profiles = listOf(assumed16, witnessed24), requestedSampleRateHz = rate, scanBaselineRateHz = rate, requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE, sourceFormat = dsd, codecClass = CodecClass.UNCOMPRESSED,
            wideOutputTarget = WideOutputTarget(null, 16), dacDsdProfile = DsdCapabilityScanner.DacDsdProfile(),
        )
        assertTrue("$selection", selection is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, (selection as RegimeSelection.Rejected).reason)
    }

    /**
     * TA1 (what tested): Runs the real classifier through its DSD entry on a DAC whose only alternate is
     *   assumed-channel, with a rate-only Wide target 48k and the baseline 96k requested: the Wide pair is the
     *   target, so the rate axis is consumed and the track is refused (WIDE_OUTPUT_TARGET_CONFLICT); the Auto
     *   control keeps the assumed alternate.
     * TA2 (user-observable): A DSD track under Wide is held to the same witnessed-channel rule as PCM, because it
     *   is converted to the very pair PCM is.
     * TA3 (semantics): Chosen Measure I-1 (`wideConsumedAxes` drops `sourceIsPcm`/`resolvedRateHz`: a DSD fallback
     *   under Wide consumes both axes), superseding Second Coda P-L. Replaces `a rate only wide target is not
     *   consumed by a fallback that does not take the wide rate` (its premise, a DSD override landing elsewhere,
     *   is retired by I-2).
     */
    @Test
    fun `a rate only wide target is consumed by the dsd fallback`() {
        // The only alternate carrying 48k is assumed-channel (no witness); the witnessed one carries 44.1k only. The scan
        // baseline is 44.1k, so Wide has a pair (witnessed PCM output exists) and the 48k rate target is what is refused.
        val witnessed44k = TestProfiles.alt2S24().copy(sampleRates = setOf(44_100))
        fun run(target: WideOutputTarget) = RegimeClassifier.classify(
            profiles = listOf(assumed16, witnessed44k), requestedSampleRateHz = 44_100, scanBaselineRateHz = 44_100,
            requestedChannelCount = 2, policy = FidelityPolicy.WIDE, sourceFormat = dsd, codecClass = CodecClass.UNCOMPRESSED,
            wideOutputTarget = target, dacDsdProfile = DsdCapabilityScanner.DacDsdProfile(),
        )
        val consumed = run(WideOutputTarget(rate, null))
        assertTrue("rate consumed: $consumed", consumed is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, (consumed as RegimeSelection.Rejected).reason)
        val auto = run(WideOutputTarget.AUTO)
        assertTrue("Auto plays at the baseline: $auto", auto is RegimeSelection.Selected)
    }
}
