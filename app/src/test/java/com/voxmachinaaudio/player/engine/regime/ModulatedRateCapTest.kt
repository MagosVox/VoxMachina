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
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.engine.EngineError
import com.voxmachinaaudio.player.engine.ErrorCode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-B (fixup) - the Engine-held step-down cap: the effective-rate
 * derivation ([effectiveModulatedRate]), the next-lower selection ([nextLowerModulatedRate]), the one
 * admissibility predicate ([modulatedRateRefusal]), the decisions the Engine makes on a verdict
 * ([ModulatorStepDown]) and the typed errors. Pure: every Engine collaborator is a lambda captured by
 * the test. Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class ModulatedRateCapTest {

    private fun profile(rate: DsdRate) = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = 1024, sampleRates = setOf((rate.bitRateHz / 32L).toInt()),
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    /** A DAC with a witnessed native alternate for each of [rates]. */
    private fun dac(vararg rates: DsdRate) = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = rates.toSet(),
        nativeProfiles = rates.associateWith { profile(it) },
    )

    private val fullDac = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512)

    // ---------------------------------------------------------------- effectiveModulatedRate

    /**
     * TA1 (what tested): effectiveModulatedRate(stored, cap, dac, 44 100) on a DAC carrying all four
     *   rates: (DSD256, DSD64) = DSD64 (2 822 400 < 11 289 600); (DSD256, null) = DSD256; (DSD256,
     *   DSD512) = DSD256 (a cap above the stored choice never raises it); (DSD128, DSD128) = DSD128.
     * TA2 (user-observable): The listener's choice is only ever lowered by the Engine, never raised
     *   past it, and with no cap it is exactly what they chose.
     * TA3 (semantics): The effective rate is the min by bit rate (never enum order) of the stored
     *   value and the cap; the stored value is not rewritten.
     */
    @Test
    fun `the effective rate is the lower of the stored choice and the cap by bit rate`() {
        assertEquals(DsdRate.DSD64, effectiveModulatedRate(DsdRate.DSD256, DsdRate.DSD64, fullDac, 44_100))
        assertEquals(DsdRate.DSD256, effectiveModulatedRate(DsdRate.DSD256, null, fullDac, 44_100))
        assertEquals(DsdRate.DSD256, effectiveModulatedRate(DsdRate.DSD256, DsdRate.DSD512, fullDac, 44_100))
        assertEquals(DsdRate.DSD128, effectiveModulatedRate(DsdRate.DSD128, DsdRate.DSD128, fullDac, 44_100))
    }

    /**
     * TA1 (what tested): A 384 000 Hz source (48 kHz family, x8) under a DSD64 cap with stored DSD256:
     *   DSD64 fails modulatedRateRefusal (2 822 400 < 8 x 384 000 = 3 072 000, OSR_BELOW_MINIMUM) so the
     *   effective rate is DSD128 (5 644 800 >= 3 072 000, the lowest admissible rate in [cap, stored]),
     *   not DSD64; a 705 600 Hz source likewise lands on DSD128; with a DAC lacking DSD128 natively the
     *   lift lands on DSD256 (lowest ADMISSIBLE, not merely next); with the source rate null it stays
     *   DSD64 (no source, no lift); with a source rate in neither family (1 411 200 Hz) no rate in the
     *   span is admissible so it stays at the cap; stored equal to the cap is never lifted.
     * TA2 (user-observable): A cap placed to relieve a stall never turns the high-rate track into a
     *   typed refusal (E36): it plays one rung up instead.
     * TA3 (semantics): The cap's lift clause; the answer never exceeds the stored value and is the
     *   lowest admissible rate at or above the cap.
     */
    @Test
    fun `a cap never turns a stall into a skip - the effective rate lifts to the lowest admissible`() {
        assertEquals(
            DsdRate.DSD128,
            effectiveModulatedRate(DsdRate.DSD256, DsdRate.DSD64, fullDac, 384_000),
        )
        assertEquals(
            DsdRate.DSD128,
            effectiveModulatedRate(DsdRate.DSD256, DsdRate.DSD64, fullDac, 705_600),
        )
        assertEquals(
            DsdRate.DSD256,
            effectiveModulatedRate(DsdRate.DSD256, DsdRate.DSD64, dac(DsdRate.DSD64, DsdRate.DSD256), 384_000),
        )
        assertEquals(DsdRate.DSD64, effectiveModulatedRate(DsdRate.DSD256, DsdRate.DSD64, fullDac, null))
        assertEquals(
            DsdRate.DSD64,
            effectiveModulatedRate(DsdRate.DSD128, DsdRate.DSD64, fullDac, 1_411_200),
        )
        assertEquals(DsdRate.DSD64, effectiveModulatedRate(DsdRate.DSD64, DsdRate.DSD64, fullDac, 384_000))
    }

    // ---------------------------------------------------------------- modulatedRateRefusal

    /**
     * TA1 (what tested): modulatedRateRefusal on a DAC carrying DSD64/128: (44 100, DSD64) = null;
     *   (44 100, DSD256) = MODULATED_DSD_NO_NATIVE_ALT (not carried); a DAC listing DSD256 natively with
     *   no profile for it = NO_NATIVE_ALT; (100 000, DSD64) = SOURCE_RATE_FAMILY (in neither family);
     *   (705 600, DSD64) = OVERSAMPLING_FLOOR (2 822 400 < 8 x 705 600); a null DAC = NO_NATIVE_ALT.
     * TA2 (user-observable): One rule decides whether a track can play at a rate, so the classifier,
     *   the step-down and the lift can never disagree about it.
     * TA3 (semantics): The DAC leg is read first, then the unit's reasons in the classifier's order.
     */
    @Test
    fun `the one admissibility predicate reports the first failing leg`() {
        val d = dac(DsdRate.DSD64, DsdRate.DSD128)
        assertNull(modulatedRateRefusal(d, 44_100, DsdRate.DSD64))
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, modulatedRateRefusal(d, 44_100, DsdRate.DSD256))
        val noProfile = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64, DsdRate.DSD256),
            nativeProfiles = mapOf(DsdRate.DSD64 to profile(DsdRate.DSD64)),
        )
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, modulatedRateRefusal(noProfile, 44_100, DsdRate.DSD256))
        assertEquals(TrackRejectionReason.MODULATED_DSD_SOURCE_RATE_FAMILY, modulatedRateRefusal(d, 100_000, DsdRate.DSD64))
        assertEquals(TrackRejectionReason.MODULATED_DSD_OVERSAMPLING_FLOOR, modulatedRateRefusal(d, 705_600, DsdRate.DSD64))
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, modulatedRateRefusal(null, 44_100, DsdRate.DSD64))
    }

    // ---------------------------------------------------------------- nextLowerModulatedRate

    /**
     * TA1 (what tested): From DSD512 with a DAC carrying DSD64/128/256 natively and a 44 100 Hz source
     *   the next lower rate is DSD256; with the DAC lacking DSD256 it is DSD128; with a DSD256 native
     *   rate listed but no profile for it, it is DSD64; a DAC listing DSD2048 never yields DSD2048 (not
     *   a modulator target, and not lower); effective DSD64 (the floor) and a null DAC give null.
     * TA2 (user-observable): The step lands on a rate the connected DAC can actually receive
     *   natively; at the lowest rate there is no step, so the Engine does not invent one.
     * TA3 (semantics): Next-lower = max over (strictly lower by bit rate) AND (modulator target) AND
     *   (DAC native rate with a witnessed profile) AND (reachable from the source).
     */
    @Test
    fun `the next lower rate is the highest eligible one the DAC carries natively`() {
        assertEquals(
            DsdRate.DSD256,
            nextLowerModulatedRate(DsdRate.DSD512, dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256), 44_100),
        )
        assertEquals(
            DsdRate.DSD128,
            nextLowerModulatedRate(DsdRate.DSD512, dac(DsdRate.DSD64, DsdRate.DSD128), 44_100),
        )
        val noProfileFor256 = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64, DsdRate.DSD256),
            nativeProfiles = mapOf(DsdRate.DSD64 to profile(DsdRate.DSD64)),
        )
        assertEquals(DsdRate.DSD64, nextLowerModulatedRate(DsdRate.DSD512, noProfileFor256, 44_100))
        assertEquals(
            DsdRate.DSD256,
            nextLowerModulatedRate(DsdRate.DSD512, dac(DsdRate.DSD256, DsdRate.DSD2048), 44_100),
        )
        assertNull(nextLowerModulatedRate(DsdRate.DSD64, dac(DsdRate.DSD64, DsdRate.DSD128), 44_100))
        assertNull(nextLowerModulatedRate(DsdRate.DSD256, null, 44_100))
    }

    /**
     * TA1 (what tested): For a 705 600 Hz source from DSD256: DSD128 (5 644 800 Hz = 8 x 705 600, the
     *   minimum oversampling ratio, allowed) is chosen, and DSD64 (2 822 400 < 8 x 705 600 =
     *   5 644 800) is never chosen: from DSD128 the next lower is null (the floor for this track),
     *   though the DAC carries DSD64. With the source rate unknown (null) DSD64 is eligible. For a
     *   source in neither family (100 000 Hz) every rate is refused, so the next lower is null.
     * TA2 (user-observable): A step-down never lands on a rate the classifier would refuse for the
     *   playing track, so a stall never becomes a skip.
     * TA3 (semantics): The source-reach clause of the selection ([modulatedRateRefusal], the
     *   modulator's minimum oversampling ratio 8) - the clause the `supports(...)` filter implements.
     */
    @Test
    fun `the next lower rate never lands on a rate the source cannot reach`() {
        val all = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256)
        assertEquals(DsdRate.DSD128, nextLowerModulatedRate(DsdRate.DSD256, all, 705_600))
        assertNull(nextLowerModulatedRate(DsdRate.DSD128, all, 705_600))
        assertEquals(DsdRate.DSD64, nextLowerModulatedRate(DsdRate.DSD128, all, null))
        assertNull(nextLowerModulatedRate(DsdRate.DSD256, all, 100_000))
    }

    // ---------------------------------------------------------------- ModulatorStepDown

    /**
     * The step-down harness. [sessionRate] is the starving SESSION's rate; [effective] is what the
     * Engine's effective-rate derivation would answer (the lambda ignores the source rate here: the
     * derivation itself is pinned above).
     */
    private class Harness(
        var creed: Boolean = true,
        var sessionModulated: Boolean = true,
        var sessionRate: DsdRate = DsdRate.DSD256,
        var effective: DsdRate = DsdRate.DSD256,
        var dacProfile: DsdCapabilityScanner.DacDsdProfile? = null,
        var sourceHz: Int? = 44_100,
    ) {
        val caps = mutableListOf<DsdRate>()
        val confessed = mutableListOf<EngineError>()
        val restarts = mutableListOf<String>()

        val stepDown = ModulatorStepDown(
            creedActive = { creed },
            sessionIsModulated = { sessionModulated },
            sessionRate = { sessionRate },
            effectiveRate = { effective },
            dacProfile = { dacProfile },
            sourceRateHz = { sourceHz },
            applyCap = { caps += it; effective = it },
            confess = { confessed += it },
        )
    }

    /**
     * TA1 (what tested): A certain CostStarvation under the creed, session DSD256, DAC carrying
     *   DSD64/128/256, gives Outcome.STEPPED_DOWN; the cap is set exactly once, to DSD128; one E18 error
     *   is confessed whose summary names both "DSD256" and "DSD128"; the restart lambda is invoked
     *   exactly once with a reason naming DSD128.
     * TA2 (user-observable): When the modulator is certainly the limit the listener hears one lower
     *   rate (the track restarted at the audible position) and is told, once, by an error bubble.
     * TA3 (semantics): The Regent's ruling (2026-10-23): auto step-down, only on certainty, with an
     *   error bubble; the restart is the Living Volume mid-track mechanism (lambda here).
     */
    @Test
    fun `a certain cost starvation steps down once with a bubble and one restart`() {
        val h = Harness(dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256))
        val outcome = h.stepDown.onVerdict(ModulatorCostVerdict.CostStarvation(0.9)) { h.restarts += it }
        assertEquals(ModulatorStepDown.Outcome.STEPPED_DOWN, outcome)
        assertEquals(listOf(DsdRate.DSD128), h.caps)
        assertEquals(1, h.confessed.size)
        assertEquals(ErrorCode.MODULATOR_STEPPED_DOWN, h.confessed.single().code)
        assertTrue(h.confessed.single().summary.contains("DSD256"))
        assertTrue(h.confessed.single().summary.contains("DSD128"))
        assertEquals(1, h.restarts.size)
        assertTrue(h.restarts.single().contains("DSD128"))
    }

    /**
     * TA1 (what tested): COUNTEREXAMPLE A. The session is DSD256 and starving; the listener has since
     *   selected DSD512 (effective now DSD512). A certain verdict steps from the SESSION's DSD256 to
     *   DSD128 (not from the effective DSD512 to DSD256): the cap is DSD128, the bubble names DSD256 and
     *   DSD128 and never DSD512, the restart reason names DSD128.
     * TA2 (user-observable): The bubble tells the listener what was actually playing and starving, not
     *   a rate they had only just chosen; the new rate is one below the starving one.
     * TA3 (semantics): The step starts from the session's rate - the one the evidence is about.
     */
    @Test
    fun `counterexample A - a listener selection after the session started does not move the step`() {
        val h = Harness(
            sessionRate = DsdRate.DSD256,
            effective = DsdRate.DSD512,
            dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512),
        )
        val outcome = h.stepDown.onVerdict(ModulatorCostVerdict.CostStarvation(0.9)) { h.restarts += it }
        assertEquals(ModulatorStepDown.Outcome.STEPPED_DOWN, outcome)
        assertEquals(listOf(DsdRate.DSD128), h.caps)
        val summary = h.confessed.single().summary
        assertTrue(summary.contains("DSD256"))
        assertTrue(summary.contains("DSD128"))
        assertFalse(summary.contains("DSD512"))
        assertTrue(h.restarts.single().contains("DSD128"))
    }

    /**
     * TA1 (what tested): COUNTEREXAMPLE B. The session is DSD256 and starving; the stored rate was
     *   lowered to DSD128 meanwhile (effective DSD128). The step is still from the session's DSD256 to
     *   DSD128 - NOT from the effective DSD128 to DSD64: the bubble says "DSD256" and "DSD128", the
     *   effective rate stays DSD128 (the cap is never set below it: no cap list entry lower than 128),
     *   and one restart is requested.
     * TA2 (user-observable): A listener who had already lowered the rate does not have it lowered a
     *   second time by a verdict about the rate they just left.
     * TA3 (semantics): The step is session-relative and a cap never rises or sinks past the effective
     *   rate it did not need to change.
     */
    @Test
    fun `counterexample B - a stored rate lowered meanwhile is not stepped a second time`() {
        val h = Harness(
            sessionRate = DsdRate.DSD256,
            effective = DsdRate.DSD128,
            dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256),
        )
        val outcome = h.stepDown.onVerdict(ModulatorCostVerdict.CostStarvation(0.9)) { h.restarts += it }
        assertEquals(ModulatorStepDown.Outcome.STEPPED_DOWN, outcome)
        assertTrue(h.caps.none { it.bitRateHz < DsdRate.DSD128.bitRateHz })
        assertEquals(DsdRate.DSD128, h.effective)
        val summary = h.confessed.single().summary
        assertTrue(summary.contains("DSD256"))
        assertTrue(summary.contains("DSD128"))
        assertFalse(summary.contains("DSD64"))
        assertEquals(1, h.restarts.size)
    }

    /**
     * TA1 (what tested): COUNTEREXAMPLE C (E18 truthfulness). The session is DSD256 and starving; the
     *   stored rate was lowered meanwhile to DSD64 (effective DSD64), and the DAC carries DSD64/128/256.
     *   The step from DSD256 is DSD128, which is NOT below the effective DSD64, so no cap is applied
     *   (`caps` stays empty, the effective rate stays DSD64). The restart will classify at DSD64, so the
     *   bubble names "DSD256" and "DSD64" and never "DSD128", the restart reason names DSD64, and the
     *   returned resume rate of `stepDown` is DSD64. The same sequence with the effective rate ABOVE the
     *   step (effective DSD512) still caps to DSD128 and names DSD128 (the rate the restart will use).
     * TA2 (user-observable): The bubble tells the listener the rate playback actually resumes at; a
     *   listener who had chosen DSD64 is never told playback resumes at a DSD128 it will not use.
     * TA3 (semantics): Error-bubble truthfulness (`MODULATOR_STEPPED_DOWN`, E18: the confession names the
     *   rate the restart will classify at) and the cap law (a cap never rises: it is applied only below
     *   the effective rate).
     */
    @Test
    fun `counterexample C - the confession names the rate the restart will actually use`() {
        val h = Harness(
            sessionRate = DsdRate.DSD256,
            effective = DsdRate.DSD64,
            dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256),
        )
        val outcome = h.stepDown.onVerdict(ModulatorCostVerdict.CostStarvation(0.9)) { h.restarts += it }
        assertEquals(ModulatorStepDown.Outcome.STEPPED_DOWN, outcome)
        assertTrue("no cap is applied when the step is not below the effective rate", h.caps.isEmpty())
        assertEquals(DsdRate.DSD64, h.effective)
        val summary = h.confessed.single().summary
        assertTrue(summary.contains("DSD256"))
        assertTrue(summary.contains("DSD64"))
        assertFalse("the confession must not name a rate the restart will not use", summary.contains("DSD128"))
        assertTrue(h.restarts.single().contains("DSD64"))
        assertFalse(h.restarts.single().contains("DSD128"))

        val above = Harness(
            sessionRate = DsdRate.DSD256,
            effective = DsdRate.DSD512,
            dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512),
        )
        assertEquals(DsdRate.DSD128, above.stepDown.stepDown(DsdRate.DSD256))
        assertEquals(listOf(DsdRate.DSD128), above.caps)
        assertTrue(above.confessed.single().summary.contains("DSD128"))
        assertEquals(DsdRate.DSD64, h.stepDown.stepDown(DsdRate.DSD256))
    }

    /**
     * TA1 (what tested): UncertainStarvation (each cause) returns CONFESSED_UNCERTAIN and confesses
     *   exactly one E40 error per verdict (four verdicts, four confessions, each with the constant
     *   "cause could not be determined" text and no cap, no restart); Healthy returns IGNORED and says
     *   nothing; a verdict (certain or uncertain) on a session that is NOT the modulated family returns
     *   NOT_CREED and says nothing; a certain verdict at the floor (session DSD64) returns
     *   CONFESSED_AT_FLOOR with one E40 error whose summary names "DSD64", sets no cap and requests no
     *   restart.
     * TA2 (user-observable): A starvation whose cause is not certainly the modulator never changes the
     *   rate or restarts the track - and is never silent: it reaches the error bubble. A session that is
     *   not the modulated one has nothing here to act on.
     * TA3 (semantics): The certainty gate and the no-silence law (Regent, 2026-10-23); the floor is
     *   confessed, not logged.
     */
    @Test
    fun `uncertain and floor verdicts confess typed and change nothing - healthy and off-creed say nothing`() {
        val h = Harness(dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256))
        for (cause in UncertainCause.values()) {
            assertEquals(
                ModulatorStepDown.Outcome.CONFESSED_UNCERTAIN,
                h.stepDown.onVerdict(ModulatorCostVerdict.UncertainStarvation(cause)) { h.restarts += it },
            )
        }
        assertEquals(UncertainCause.values().size, h.confessed.size)
        assertTrue(h.confessed.all { it.code == ErrorCode.MODULATED_STARVATION })
        assertTrue(h.confessed.all { it.summary.contains("could not be determined") })
        assertTrue(h.confessed.none { it.summary.contains("modulator", ignoreCase = true) })

        h.confessed.clear()
        assertEquals(
            ModulatorStepDown.Outcome.IGNORED,
            h.stepDown.onVerdict(ModulatorCostVerdict.Healthy) { h.restarts += it },
        )
        h.sessionModulated = false
        assertEquals(
            ModulatorStepDown.Outcome.NOT_CREED,
            h.stepDown.onVerdict(ModulatorCostVerdict.CostStarvation(0.9)) { h.restarts += it },
        )
        assertEquals(
            ModulatorStepDown.Outcome.NOT_CREED,
            h.stepDown.onVerdict(ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_TIME_SHARE)) { h.restarts += it },
        )
        assertTrue(h.confessed.isEmpty())

        h.sessionModulated = true
        h.sessionRate = DsdRate.DSD64
        h.effective = DsdRate.DSD64
        assertEquals(
            ModulatorStepDown.Outcome.CONFESSED_AT_FLOOR,
            h.stepDown.onVerdict(ModulatorCostVerdict.CostStarvation(0.9)) { h.restarts += it },
        )
        assertEquals(1, h.confessed.size)
        assertEquals(ErrorCode.MODULATED_STARVATION, h.confessed.single().code)
        assertTrue(h.confessed.single().summary.contains("DSD64"))
        assertTrue(h.caps.isEmpty())
        assertTrue(h.restarts.isEmpty())
    }

    /**
     * TA1 (what tested): the left-creed-mid-track matrix. The session is the modulated family and the LIVE policy has
     *   since left the creed (`creed = false`, `sessionModulated = true`): an UncertainStarvation (each cause) returns
     *   CONFESSED_UNCERTAIN with one E40 "could not be determined" confession per verdict; a CostStarvation returns
     *   CONFESSED_POLICY_LEFT with exactly one E40 confession that names the session's rate (DSD256), states that the
     *   policy was changed, does NOT claim an undetermined cause and does NOT claim there is no lower rate; in every
     *   cell no cap is set, no restart is requested and the effective rate is untouched. The same two verdicts with
     *   the creed live (`creed = true`) behave as before: the uncertain one confesses, the certain one steps down once
     *   (cap DSD128, one E18, one restart).
     * TA2 (user-observable): A starvation that begins after the listener changed the fidelity policy mid-track is
     *   still told to the listener, with the true cause and the true state of the rate, and the Engine does not tear
     *   the playing track down to act on a policy that no longer holds the creed. Under the creed nothing changed.
     * TA3 (semantics): the no-silence law for sustained starvation (the Regent, 2026-10-23; F-SL-3, 2026-10-25) and
     *   F-M (a policy change takes effect at the next track); Primus P1-2 (the confession is keyed on the session).
     */
    @Test
    fun `a starvation after the creed was left mid-track is confessed truthfully and acts on nothing`() {
        val left = Harness(creed = false, dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256))
        for (cause in UncertainCause.values()) {
            assertEquals(
                ModulatorStepDown.Outcome.CONFESSED_UNCERTAIN,
                left.stepDown.onVerdict(ModulatorCostVerdict.UncertainStarvation(cause)) { left.restarts += it },
            )
        }
        assertEquals(UncertainCause.values().size, left.confessed.size)
        assertTrue(left.confessed.all { it.code == ErrorCode.MODULATED_STARVATION && it.summary.contains("could not be determined") })

        left.confessed.clear()
        assertEquals(
            ModulatorStepDown.Outcome.CONFESSED_POLICY_LEFT,
            left.stepDown.onVerdict(ModulatorCostVerdict.CostStarvation(0.9)) { left.restarts += it },
        )
        val error = left.confessed.single()
        assertEquals(ErrorCode.MODULATED_STARVATION, error.code)
        assertTrue(error.summary.contains("DSD256"))
        assertTrue(error.summary.contains("has since been changed"))
        assertFalse("the cause IS known", error.summary.contains("could not be determined"))
        assertFalse("a lower rate exists", error.summary.contains("no lower DSD rate"))
        assertTrue(left.caps.isEmpty())
        assertTrue(left.restarts.isEmpty())
        assertEquals(DsdRate.DSD256, left.effective)

        val live = Harness(creed = true, dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256))
        assertEquals(
            ModulatorStepDown.Outcome.CONFESSED_UNCERTAIN,
            live.stepDown.onVerdict(ModulatorCostVerdict.UncertainStarvation(UncertainCause.DECODER_TIME_SHARE)) { live.restarts += it },
        )
        live.confessed.clear()
        assertEquals(
            ModulatorStepDown.Outcome.STEPPED_DOWN,
            live.stepDown.onVerdict(ModulatorCostVerdict.CostStarvation(0.9)) { live.restarts += it },
        )
        assertEquals(listOf(DsdRate.DSD128), live.caps)
        assertEquals(ErrorCode.MODULATOR_STEPPED_DOWN, live.confessed.single().code)
        assertEquals(1, live.restarts.size)
    }

    /**
     * TA1 (what tested): [ModulatorStepDown.step] distinguishes its two non-lowering results in ONE evaluation:
     *   with the creed live and the session at the floor (DSD64 on a DAC carrying DSD64/128) it is AtFloor; with the
     *   creed left (same rate, same DAC) it is CreedLeft - and in both nothing is capped and nothing is confessed;
     *   with the creed live and a lower rate it is Lowered; `stepDown` still answers null for both non-lowering
     *   results and the resume rate for Lowered.
     * TA2 (user-observable): The listener is never told "no lower DSD rate is available" about a track whose
     *   only problem is that they changed the fidelity policy while it was starting.
     * TA3 (semantics): no false cause in any message (Primus P2-1); the floor's voice (E17) is reserved for a floor.
     */
    @Test
    fun `step tells the floor from a creed that was left`() {
        val floor = Harness(sessionRate = DsdRate.DSD64, effective = DsdRate.DSD64, dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128))
        assertEquals(ModulatorStepDown.Step.AtFloor, floor.stepDown.step(DsdRate.DSD64))
        val left = Harness(creed = false, sessionRate = DsdRate.DSD64, effective = DsdRate.DSD64, dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128))
        assertEquals(ModulatorStepDown.Step.CreedLeft, left.stepDown.step(DsdRate.DSD64))
        val leftWithLowerRate = Harness(creed = false, dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256))
        assertEquals(ModulatorStepDown.Step.CreedLeft, leftWithLowerRate.stepDown.step(DsdRate.DSD256))
        for (h in listOf(floor, left, leftWithLowerRate)) {
            assertTrue(h.caps.isEmpty())
            assertTrue(h.confessed.isEmpty())
            assertNull(h.stepDown.stepDown(h.sessionRate))
        }
        val lowered = Harness(dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256))
        assertEquals(ModulatorStepDown.Step.Lowered(DsdRate.DSD128), lowered.stepDown.step(DsdRate.DSD256))
    }

    /**
     * TA1 (what tested): With the playing source at 44 100 Hz (which would allow DSD64) but an override
     *   of 705 600 Hz (the track being launched), stepDown from DSD128 returns null, sets no cap and
     *   says nothing (DSD64 is below the minimum oversampling ratio for 705 600 Hz); with no override
     *   and the 44 100 Hz source it returns DSD64, sets the cap and confesses once.
     * TA2 (user-observable): The pre-admission step-down judges the track being launched, not the one
     *   that was playing before it.
     * TA3 (semantics): [ModulatorStepDown.stepDown]'s source override.
     */
    @Test
    fun `the admission step-down judges the launching source`() {
        val h = Harness(
            sessionRate = DsdRate.DSD128,
            effective = DsdRate.DSD128,
            dacProfile = dac(DsdRate.DSD64, DsdRate.DSD128),
            sourceHz = 44_100,
        )
        assertNull(h.stepDown.stepDown(DsdRate.DSD128, sourceRateHzOverride = 705_600))
        assertTrue(h.caps.isEmpty())
        assertTrue(h.confessed.isEmpty())
        assertEquals(DsdRate.DSD64, h.stepDown.stepDown(DsdRate.DSD128))
        assertEquals(listOf(DsdRate.DSD64), h.caps)
        assertEquals(1, h.confessed.size)
    }

    // ---------------------------------------------------------------- the typed errors

    /**
     * TA1 (what tested): modulatorSteppedDownError(DSD256, DSD128) has code E18, a summary containing
     *   "[E18]", "DSD256" and "DSD128" and the sentence "The rate you selected is kept", and a detail
     *   "from DSD256 to DSD128" (no ASCII arrow); two calls with different ids
     *   have equal summary and equal detail (so repeats fold); modulatorOverloadError() has code E19, a
     *   summary containing "[E19]" and "exceeded its stable range" (and no "loop"), and a count-free
     *   detail; neither code is a track rejection.
     * TA2 (user-observable): The bubbles carry their codes and stay in the inbox as ordinary (foldable)
     *   errors, never as a track skip.
     * TA3 (semantics): The register: E18/E19 are coordinator errors, outside the E20-E39 rejection range
     *   (a deviation from the brief's E37/E38, which are inside it).
     */
    @Test
    fun `the step-down and overload errors carry their codes and are not track rejections`() {
        val a = modulatorSteppedDownError(DsdRate.DSD256, DsdRate.DSD128, id = 1L)
        val b = modulatorSteppedDownError(DsdRate.DSD256, DsdRate.DSD128, id = 2L)
        assertEquals(ErrorCode.MODULATOR_STEPPED_DOWN, a.code)
        assertTrue(a.summary.contains("[E18]"))
        assertEquals("from DSD256 to DSD128", a.detail)
        assertTrue(a.summary.contains("The rate you selected is kept"))
        assertEquals(a.detail, b.detail)
        assertEquals(a.summary, b.summary)

        val o = modulatorOverloadError(id = 3L)
        val o2 = modulatorOverloadError(id = 4L)
        assertEquals(ErrorCode.MODULATOR_OVERLOAD, o.code)
        assertTrue(o.summary.contains("[E19]"))
        assertTrue(o.summary.contains("exceeded its stable range"))
        assertFalse(o.summary.lowercase().contains("loop"))
        assertEquals(o.detail, o2.detail)
        assertEquals(o.summary, o2.summary)

        assertFalse(ErrorCode.isTrackRejection(ErrorCode.MODULATOR_STEPPED_DOWN))
        assertFalse(ErrorCode.isTrackRejection(ErrorCode.MODULATOR_OVERLOAD))
    }

    /**
     * TA1 (what tested): The two E40 errors: uncertain has code E40, summary contains "[E40]" and
     *   "could not be determined" and does NOT contain "modulator" (no cause claimed); at-floor names
     *   its rate (DSD64 vs DSD128 give different summaries and details, so a different floor folds
     *   separately) and contains "[E40]"; two uncertain errors with different ids fold (equal summary
     *   and detail); E40 is not a track rejection; the admission-floor summary names the rate and
     *   neither names the device nor the phone.
     * TA2 (user-observable): The listener is never told something the Engine does not know, and is
     *   never told the device or the phone is at fault.
     * TA3 (semantics): The no-silence law with the certainty gate; the blame law.
     */
    @Test
    fun `the starvation confessions claim no cause they cannot prove and blame no hardware`() {
        val u1 = modulatorUncertainStarvationError(id = 1L)
        val u2 = modulatorUncertainStarvationError(id = 2L)
        assertEquals(ErrorCode.MODULATED_STARVATION, u1.code)
        assertTrue(u1.summary.contains("[E40]"))
        assertTrue(u1.summary.contains("could not be determined"))
        assertFalse(u1.summary.contains("modulator", ignoreCase = true))
        assertEquals(u1.summary, u2.summary)
        assertEquals(u1.detail, u2.detail)

        val f64 = modulatorStarvationAtFloorError(DsdRate.DSD64, id = 3L)
        val f128 = modulatorStarvationAtFloorError(DsdRate.DSD128, id = 4L)
        assertTrue(f64.summary.contains("[E40]"))
        assertTrue(f64.summary.contains("DSD64"))
        assertFalse(f64.summary == f128.summary)
        assertFalse(f64.detail == f128.detail)

        assertFalse(ErrorCode.isTrackRejection(ErrorCode.MODULATED_STARVATION))

        val floor = modulatedAdmissionFloorSummary("DSD256")
        assertTrue(floor.contains("DSD256"))
        for (text in listOf(u1.summary, f64.summary, floor, a18(), modulatorOverloadError().summary)) {
            assertFalse(text, text.contains("your DAC", ignoreCase = true))
            assertFalse(text, text.contains("your phone", ignoreCase = true))
            assertFalse(text, text.contains("sounds better", ignoreCase = true))
        }
    }

    private fun a18() = modulatorSteppedDownError(DsdRate.DSD256, DsdRate.DSD128).summary

    /**
     * TA1 (what tested): admissionFloorRateNameIn("<stall marker>: DSD256 <floor marker>") = "DSD256";
     *   a raw text naming no rate gives the generic phrase "the DSD rate in use" (never "chosen": the
     *   stored rate may be unset, and the rate in force is the Engine's).
     * TA2 (user-observable): The coordinator's raw-text humanizer names the rate that could not be
     *   sustained, or says so generically - never a blank or a crash.
     * TA3 (semantics): The text round-trip between the dispatcher's raw and the humanizer.
     */
    @Test
    fun `the admission floor raw text round-trips its rate name`() {
        val raw = "${ErrorCode.MODULATED_STALL_MARKER}: DSD256 ${ErrorCode.MODULATED_ADMISSION_FLOOR_MARKER}"
        assertEquals("DSD256", admissionFloorRateNameIn(raw))
        assertEquals("the DSD rate in use", admissionFloorRateNameIn(ErrorCode.MODULATED_STALL_MARKER))
    }
}
