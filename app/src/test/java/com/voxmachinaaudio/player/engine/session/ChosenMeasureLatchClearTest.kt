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

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.device.effectiveDsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.honoursDsdTransportOverride
import com.voxmachinaaudio.player.engine.regime.RegimeClassifier
import com.voxmachinaaudio.player.engine.regime.RegimeSelection
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, Gate 1: the pure contracts of I-2 (the DSD transport override acts only under Source
 * Matching: [honoursDsdTransportOverride], [effectiveDsdTransportOverride]) and of the H7 cure at the predicate
 * ([structuralLatchClearable]'s new first parameter `policyClassifiedUnder`). Plain JVM; the dispatcher-level flip is in
 * [ChosenMeasureFlipRaceTest] and the engine-level detector in `ChosenMeasureDsdOverrideEngineTest`.
 */
class ChosenMeasureLatchClearTest {

    private val auto = DsdTransportOverride.DEFAULT
    private val engineFour = listOf(
        FidelityPolicy.WIDE, FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT, FidelityPolicy.MODULATED_DSD,
    )
    private val overrides = listOf(
        DsdTransportOverride.DEFAULT, DsdTransportOverride.Auto(preferDoP = true), DsdTransportOverride.ForceDoP,
        DsdTransportOverride.ForcePcm(96_000), DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128),
    )

    private fun clearable(
        classifiedUnder: FidelityPolicy,
        live: FidelityPolicy,
        overrideLive: DsdTransportOverride = auto,
        overrideAtStart: DsdTransportOverride = auto,
        rateLive: DsdRate? = DsdRate.DSD64,
        rateAtStart: DsdRate? = DsdRate.DSD64,
    ) = structuralLatchClearable(classifiedUnder, live, overrideLive, overrideAtStart, rateLive, rateAtStart)

    /**
     * TA1 (what tested): [honoursDsdTransportOverride] over every [FidelityPolicy] value.
     * TA2 (user-observable): only a Source Matching listener has a DSD transport setting that does anything; the
     *   Annex tells no other listener a setting applies when it does not.
     * TA3 (semantics): Chosen Measure I-2 / CI-3 (true only for SOURCE_MATCHING; sibling of `refusesProcessorChain`).
     */
    @Test
    fun `only source matching honours the dsd transport override`() {
        for (p in FidelityPolicy.entries) {
            assertEquals("$p", p == FidelityPolicy.SOURCE_MATCHING, p.honoursDsdTransportOverride())
        }
    }

    /**
     * TA1 (what tested): [effectiveDsdTransportOverride] for each policy and each override variant: under
     *   SOURCE_MATCHING the very stored object is returned; under every other policy the collapsed Auto(false)
     *   ([DsdTransportOverride.DEFAULT]) is returned; the function is deterministic and does not depend on call order.
     * TA2 (user-observable): a stored DSD transport setting is preserved untouched for the day the listener returns to
     *   Source Matching, and never acts under another policy.
     * TA3 (semantics): CI-3 ("a collapse never writes its stored value"; the effective value is derived) and I-2.
     */
    @Test
    fun `the effective override is the stored value under source matching and Auto elsewhere`() {
        for (o in overrides) {
            assertSame(o, effectiveDsdTransportOverride(FidelityPolicy.SOURCE_MATCHING, o))
            for (p in engineFour + listOf(FidelityPolicy.HERETICAL, FidelityPolicy.PENITENT)) {
                if (p == FidelityPolicy.SOURCE_MATCHING) continue
                assertEquals("$p $o", DsdTransportOverride.DEFAULT, effectiveDsdTransportOverride(p, o))
            }
        }
    }

    /**
     * TA1 (what tested): for WIDE, SOURCE_MATCHING, BIT_PERFECT and MODULATED_DSD and each override, classifies a DSD64
     *   source on a native+DoP capable DAC with the stored override and again with `effectiveDsdTransportOverride`'s
     *   value; the two selections (type, wire spec or typed reason) must be identical.
     * TA2 (user-observable): the pure function names exactly what the Engine plays; the Annex and the divergence
     *   detector can never disagree with the classifier about whether a setting is in force.
     * TA3 (semantics): CI-3 / H3 (one derivation: the extracted function is the classifier's own collapse, rewired at
     *   all three collapse sites).
     */
    @Test
    fun `the effective override equals what the classifier actually applies`() {
        val native = TestProfiles.alt4DsdNative()
        val dop = TestProfiles.alt2S24().copy(sampleRates = setOf(48_000, 176_400, 352_800))
        val caps = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64), nativeProfiles = mapOf(DsdRate.DSD64 to native),
            dopCapableRates = setOf(DsdRate.DSD64), dopProfiles = mapOf(DsdRate.DSD64 to dop),
        )
        val profiles: List<DescriptorProfile> = listOf(TestProfiles.alt1S16(), dop, native)
        val src = SourceFormat(2_822_400, 2, 1, encoding = SourceEncoding.DSD, dsdRateMultiplier = 64)
        fun run(p: FidelityPolicy, o: DsdTransportOverride): RegimeSelection = RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = p,
            quirkProfile = DeviceQuirkRegistry.DEFAULT, sourceFormat = src, codecClass = CodecClass.UNCOMPRESSED,
            dacDsdProfile = caps, dsdOverride = o, modulatedTargetRate = DsdRate.DSD64,
        )
        for (p in engineFour) for (o in overrides) {
            val stored = run(p, o)
            val effective = run(p, effectiveDsdTransportOverride(p, o))
            when (stored) {
                is RegimeSelection.Selected -> assertEquals("$p $o", stored.streamSpec, (effective as RegimeSelection.Selected).streamSpec)
                is RegimeSelection.Rejected -> assertEquals("$p $o", stored.reason, (effective as RegimeSelection.Rejected).reason)
            }
        }
    }

    /**
     * TA1 (what tested): [structuralLatchClearable] with `policyClassifiedUnder` != the live policy, for every
     *   ordered pair of the four engine policies, with the overrides and the creed rate EQUAL (the other legs would
     *   clear); the predicate must be false. With the two equal it must keep its old answer (true here).
     * TA2 (user-observable): a policy change while the next track is prepared always rebuilds the transport at the
     *   next boundary under the new policy, in both directions.
     * TA3 (semantics): H7 / CI-1 (policy capture and compare), charter.B6 (the latch is monotonic: a clear must not
     *   erase a forcer).
     */
    @Test
    fun `a classified-under policy that differs from the live policy never clears`() {
        for (a in engineFour) for (b in engineFour) {
            assertEquals("classified=$a live=$b", a == b, clearable(a, b))
        }
    }

    /**
     * TA1 (what tested): the null-classified case, AMENDED by the Rite of the Concordant Postures (C2; was "`policyClassifiedUnder = null`
     *   compares as matching the live policy"). A scan-probe-stamped spec (the first track after attach, a meta-less cold track) now carries the
     *   dispatcher's `assemblyPolicy`, the live policy captured at assembly start, as its classified-under policy: the predicate takes a NON-null
     *   policy. For each ordered pair (captured, live) of the four engine policies, with equal overrides and rates: the predicate is true exactly
     *   when the live policy is still the captured one (so a probe spec with no flip clears under every policy) and FALSE after a flip, in
     *   both directions. With the creed's rate changed the creed row is still false.
     * TA2 (user-observable): a Bit Perfect or Source Matching listener's first track does not leave a standing rebuild request, so the
     *   transport is not cycled at every track boundary afterwards; and a listener who changes policy while that first track is prepared is
     *   rebuilt under the new policy at the next boundary (the first track is not special).
     * TA3 (semantics): Concordant Postures G1 invariant I1 (the latch-clear's classified-under input is `assemblyPolicy`, never null; Logis P0);
     *   H7 part 1 as amended (the probe carries no classified-under policy of its own, so it takes the capture); the infinite-rebuild guard of the
     *   Rite of the Re-Guarded Seam G1; the creed's rate leg is unchanged.
     */
    @Test
    fun `a probe-stamped spec takes the captured policy and clears only while the live policy still equals it`() {
        for (captured in engineFour) for (live in engineFour) {
            assertEquals("probe captured=$captured live=$live", captured == live, clearable(captured, live))
        }
        assertFalse(
            "the creed's rate leg still holds the latch",
            clearable(FidelityPolicy.MODULATED_DSD, FidelityPolicy.MODULATED_DSD, rateAtStart = DsdRate.DSD64, rateLive = DsdRate.DSD128),
        )
        // the other legs still answer under the captured policy: a Source Matching probe spec with an edited override is held; a Bit Perfect one is not
        assertFalse(clearable(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.SOURCE_MATCHING, overrideLive = DsdTransportOverride.ForceDoP))
        assertTrue(clearable(FidelityPolicy.BIT_PERFECT, FidelityPolicy.BIT_PERFECT, overrideLive = DsdTransportOverride.ForceDoP))
    }

    /**
     * TA1 (what tested): the creed with classified-under == live == MODULATED_DSD: equal rate clears, a changed rate
     *   (DSD64 -> DSD256) does not, an unset rate pair (null, null) clears; a stored Force override on either side
     *   neither holds nor rescues it.
     * TA2 (user-observable): choosing another DSD rate mid-assembly still lands at the next boundary.
     * TA3 (semantics): Constraint of scope I-1 ("the creed's rate leg of `structuralLatchClearable` stays as it is");
     *   Rite of the Shaped Bit G0 F-7.
     */
    @Test
    fun `the creed's rate leg is unchanged under the new parameter`() {
        val c = FidelityPolicy.MODULATED_DSD
        assertTrue(clearable(c, c))
        assertFalse(clearable(c, c, rateAtStart = DsdRate.DSD64, rateLive = DsdRate.DSD256))
        assertTrue(clearable(c, c, rateAtStart = null, rateLive = null))
        assertTrue(clearable(c, c, overrideLive = DsdTransportOverride.ForceDoP, overrideAtStart = auto))
        assertFalse(
            clearable(c, c, overrideLive = DsdTransportOverride.ForceDoP, overrideAtStart = DsdTransportOverride.ForceDoP,
                rateAtStart = DsdRate.DSD64, rateLive = DsdRate.DSD256),
        )
    }

    /**
     * TA1 (what tested): the call-site composition under WIDE: the predicate is fed the EFFECTIVE override on both
     *   sides (`effectiveDsdTransportOverride(WIDE, x)`), the live override having been edited ForceDoP while the
     *   snapshot is Auto; it must clear. The same composition under SOURCE_MATCHING (the edit is in force) must not.
     * TA2 (user-observable): a Wide listener's DSD transport setting, which does nothing for them, never schedules a
     *   transport rebuild; a Source Matching listener's edit does.
     * TA3 (semantics): CI-3 (an override edit under another policy causes no transport cycle), H3 (compare the
     *   effective value on both sides), and the infinite-rebuild guard.
     */
    @Test
    fun `wide - an inert override edit never holds the latch`() {
        fun composed(p: FidelityPolicy) = structuralLatchClearable(
            p, p,
            effectiveDsdTransportOverride(p, DsdTransportOverride.ForceDoP),
            effectiveDsdTransportOverride(p, auto),
            null, null,
        )
        assertTrue(composed(FidelityPolicy.WIDE))
        assertTrue(composed(FidelityPolicy.BIT_PERFECT))
        assertFalse(composed(FidelityPolicy.SOURCE_MATCHING))
        // and the predicate itself, handed RAW values that differ (a mid-assembly toggle), clears under Wide:
        // the override is inert there, so no edit of it is a divergence (the infinite-rebuild guard).
        assertTrue(clearable(FidelityPolicy.WIDE, FidelityPolicy.WIDE, DsdTransportOverride.ForceDoP, auto))
        assertFalse(clearable(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.SOURCE_MATCHING, DsdTransportOverride.ForceDoP, auto))
    }
}
