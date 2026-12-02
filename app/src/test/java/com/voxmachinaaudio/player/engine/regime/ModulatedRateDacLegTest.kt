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
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 3 (ITEM 3, F-V (a)+(c)) - the DAC leg of the ONE derivation of the creed's
 * effective target rate ([effectiveModulatedRate]), the picker's source-less views of it
 * ([modulatedDacAdmissibleRates], [modulatedPickerEffectiveRate]) and the confession classification
 * ([modulatedRateConfession]) with its plain-voice copy ([ModulatedDsdCopy.confessionLine]).
 * Pure: no Engine collaborator. Attestation standard: `Doctrine/test_attestation_charter.md`.
 *
 * The hand figures are written out in each test: a rate "on the DAC" means a witnessed native alternate
 * at that rate; "clamped down" means the highest on-DAC rate whose bit rate does not exceed the stored
 * one; the modulator's targets are DSD64 / 128 / 256 / 512 / 1024 (2 822 400 x 1, 2, 4, 8, 16 bit/s).
 */
class ModulatedRateDacLegTest {

    private fun profile(rate: DsdRate) = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = 2048, sampleRates = setOf((rate.bitRateHz / 32L).toInt()), // 2048: DSD1024 stereo needs 1416
        // bytes per interval (177 frames x 8), so a fixture alternate must be wide enough for every target.
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    private fun dac(vararg rates: DsdRate) = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = rates.toSet(),
        nativeProfiles = rates.associateWith { profile(it) },
    )

    private val mid = dac(DsdRate.DSD128, DsdRate.DSD256)
    private val full = dac(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512, DsdRate.DSD1024)

    /**
     * TA1 (what tested): on a DAC carrying DSD128 and DSD256 only: stored DSD512 resolves DOWN to DSD256
     *   (the highest on the DAC not above 22 579 200); stored DSD256 and DSD128 resolve to themselves; the
     *   source-less picker view ([modulatedPickerEffectiveRate]) agrees with the source-bearing derivation
     *   at a 44 100 Hz source; the stored value is an input only (the DAC leg is derived, never written).
     * TA2 (user-observable): A listener whose chosen rate the attached DAC cannot take hears (and is shown)
     *   the nearest rate below it that the DAC does carry - never a refusal when a lower rate would serve.
     * TA3 (semantics): ruling F-V (a) (a stored rate the DAC lacks clamps DOWN; the Engine never rewrites
     *   the stored value) and the one-derivation rule (every reader receives this value).
     */
    @Test
    fun `a stored rate the DAC lacks clamps down to the highest it carries`() {
        assertEquals(DsdRate.DSD256, effectiveModulatedRate(DsdRate.DSD512, null, mid, 44_100))
        assertEquals(DsdRate.DSD256, effectiveModulatedRate(DsdRate.DSD256, null, mid, 44_100))
        assertEquals(DsdRate.DSD128, effectiveModulatedRate(DsdRate.DSD128, null, mid, 44_100))
        assertEquals(DsdRate.DSD256, modulatedPickerEffectiveRate(DsdRate.DSD512, null, mid))
        // A gap inside the DAC's set: DSD64 and DSD256 only; stored DSD128 clamps to DSD64, not up to DSD256.
        assertEquals(DsdRate.DSD64, effectiveModulatedRate(DsdRate.DSD128, null, dac(DsdRate.DSD64, DsdRate.DSD256), 44_100))
    }

    /**
     * TA1 (what tested): the DAC's floor is ABOVE the stored rate - stored DSD64 on {DSD128, DSD256} -
     *   yields NULL (no rate), never DSD128; a DAC with no witnessed native rate, an empty profile and no
     *   profile at all yield null for every stored value including unset; the classifier-facing refusal for
     *   such a DAC is the DAC reason ([modulatedRateDacRefusal] = MODULATED_DSD_NO_NATIVE_ALT).
     * TA2 (user-observable): A listener who chose a rate below everything the DAC offers is not silently
     *   given a higher rate: no rate applies, tracks are refused by name, and the picker says so.
     * TA3 (semantics): ruling F-V (the Engine never clamps UP, `charter.I` - no transformation of the
     *   listener's intent crossing a seam uninspected) and campaign invariant I8 (typed refusal).
     */
    @Test
    fun `a stored rate below the DAC floor yields no rate - the Engine never clamps up`() {
        assertNull(effectiveModulatedRate(DsdRate.DSD64, null, mid, 44_100))
        assertNull(modulatedPickerEffectiveRate(DsdRate.DSD64, null, mid))
        assertNull(storedRateOnDac(DsdRate.DSD64, mid))
        for (stored in listOf(null) + DsdRate.entries.filter { it in listOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512, DsdRate.DSD1024) }) {
            assertNull("no profile, stored=$stored", effectiveModulatedRate(stored, null, null, 44_100))
            assertNull("empty profile, stored=$stored", effectiveModulatedRate(stored, null, DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = emptySet(), nativeProfiles = emptyMap()), 44_100))
        }
        assertEquals(
            TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT,
            modulatedRateDacRefusal(mid, DsdRate.DSD64),
        )
        assertNull(modulatedRateDacRefusal(mid, DsdRate.DSD128))
    }

    /**
     * TA1 (what tested): an UNSET store (null) resolves to the DAC's LOWEST modulator target: DSD128 on
     *   {DSD128, DSD256}, DSD64 on the full DAC, DSD256 on a DAC with DSD256 and DSD512 only - never the
     *   fixed DSD64 of the pre-Gate-3 default; with a 384 000 Hz source on the DSD64-lowest DAC the
     *   derivation still answers DSD64 (the ceiling is the DAC's lowest and nothing lies above it to lift
     *   to - the classifier then refuses that track typed, OSR floor).
     * TA2 (user-observable): A listener who never picked a rate gets the lowest rate the attached DAC
     *   offers, whichever DAC it is, and is told so.
     * TA3 (semantics): ruling F-V (c) (unset -> the DAC's lowest) and `charter.I.2` (the default is
     *   derived from witnessed facts, not a constant).
     */
    @Test
    fun `an unset store resolves to the DAC lowest`() {
        assertEquals(DsdRate.DSD128, effectiveModulatedRate(null, null, mid, 44_100))
        assertEquals(DsdRate.DSD64, effectiveModulatedRate(null, null, full, 44_100))
        assertEquals(DsdRate.DSD256, effectiveModulatedRate(null, null, dac(DsdRate.DSD256, DsdRate.DSD512), 44_100))
        assertEquals(DsdRate.DSD64, effectiveModulatedRate(null, null, full, 384_000))
        assertEquals(DsdRate.DSD128, modulatedPickerEffectiveRate(null, null, mid))
    }

    /**
     * TA1 (what tested): the cap leg composes with the DAC leg and NEVER raises: for every DAC subset of the
     *   five targets (32), every stored value (unset + five), every cap (none + five) and the source rates
     *   {none, 44 100, 48 000, 96 000, 384 000} the derived rate is either null or (a) on the DAC, (b) not
     *   above the stored rate when one is set, (c) not above the DAC-resolved stored rate, and null exactly
     *   when the DAC-resolved stored rate is null; a cap the DAC cannot carry is ignored (stored DSD512 on
     *   {DSD128, DSD256} with cap DSD64 stays DSD256); a cap that binds lowers (stored DSD512, cap DSD128 on
     *   the mid DAC = DSD128); a cap above the DAC-resolved value does not raise it (cap DSD512, DAC-resolved
     *   DSD256 = DSD256).
     * TA2 (user-observable): The Engine's relief for a struggling stream (the cap) and the DAC's limits
     *   together can only ever lower what plays below the listener's choice, never lift it above.
     * TA3 (semantics): the "min, never raise" rule of [effectiveModulatedRate] and ruling F-V (a); the
     *   exhaustive sweep is the guard against a clamp-UP or a cap-raise slipping in on any combination.
     */
    @Test
    fun `the cap and the DAC leg together never raise a rate`() {
        val targets = listOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512, DsdRate.DSD1024)
        val storedValues = listOf<DsdRate?>(null) + targets
        val capValues = listOf<DsdRate?>(null) + targets
        val sources = listOf<Int?>(null, 44_100, 48_000, 96_000, 384_000)
        var checked = 0
        for (mask in 0 until (1 shl targets.size)) {
            val rates = targets.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
            val d = if (rates.isEmpty()) DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = emptySet(), nativeProfiles = emptyMap()) else dac(*rates.toTypedArray())
            for (stored in storedValues) for (cap in capValues) for (src in sources) {
                val resolved = storedRateOnDac(stored, d)
                val got = effectiveModulatedRate(stored, cap, d, src)
                val tag = "dac=$rates stored=$stored cap=$cap src=$src"
                if (resolved == null) {
                    assertNull(tag, got)
                } else {
                    assertNotNull(tag, got)
                    got!!
                    assertTrue("$tag: $got is not on the DAC", got in rates)
                    assertTrue("$tag: $got above the DAC-resolved $resolved", got.bitRateHz <= resolved.bitRateHz)
                    if (stored != null) assertTrue("$tag: $got above stored", got.bitRateHz <= stored.bitRateHz)
                }
                checked++
            }
        }
        assertEquals(32 * 6 * 6 * 5, checked)
        assertEquals(DsdRate.DSD256, effectiveModulatedRate(DsdRate.DSD512, DsdRate.DSD64, mid, 44_100))
        assertEquals(DsdRate.DSD128, effectiveModulatedRate(DsdRate.DSD512, DsdRate.DSD128, mid, 44_100))
        assertEquals(DsdRate.DSD256, effectiveModulatedRate(DsdRate.DSD512, DsdRate.DSD512, mid, 44_100))
    }

    /**
     * TA1 (what tested): [modulatedDacAdmissibleRates] lists exactly the DAC's witnessed native modulator
     *   targets, lowest first - {DSD128, DSD256} for the mid DAC, all five for the full DAC, a DAC whose
     *   native set holds a rate the modulator cannot target (DSD2048) or lacks its profile entry lists
     *   neither, and nothing for no profile - so a rate the DAC cannot take is HIDDEN, not listed.
     * TA2 (user-observable): The dropdown offers only rates that will play; an entry that could only be
     *   refused is not there to be chosen.
     * TA3 (semantics): ruling F-W ("hidden": the Annex dropdown behaviour reused, nothing greyed) and the
     *   one-predicate rule ([modulatedRateDacRefusal] is the classifier's own DAC leg).
     */
    @Test
    fun `the admissible rates are the DAC native targets, lowest first, the rest hidden`() {
        assertEquals(listOf(DsdRate.DSD128, DsdRate.DSD256), modulatedDacAdmissibleRates(mid))
        assertEquals(
            listOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512, DsdRate.DSD1024),
            modulatedDacAdmissibleRates(full),
        )
        val withOutOfRange = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD128, DsdRate.DSD2048),
            nativeProfiles = mapOf(DsdRate.DSD128 to profile(DsdRate.DSD128), DsdRate.DSD2048 to profile(DsdRate.DSD2048)),
        )
        assertEquals(listOf(DsdRate.DSD128), modulatedDacAdmissibleRates(withOutOfRange))
        val missingProfile = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD64, DsdRate.DSD128),
            nativeProfiles = mapOf(DsdRate.DSD128 to profile(DsdRate.DSD128)),
        )
        assertEquals(listOf(DsdRate.DSD128), modulatedDacAdmissibleRates(missingProfile))
        assertTrue(modulatedDacAdmissibleRates(null).isEmpty())
    }

    /**
     * TA1 (what tested): [modulatedRateConfession] classifies: stored == effective -> None; unset on the mid
     *   DAC -> Unset(DSD128); stored DSD512 on the mid DAC -> ClampedToDac(DSD512, DSD256); stored DSD64 on
     *   the mid DAC -> BelowDacFloor(DSD64, DSD128); stored DSD256 with cap DSD128 on the mid DAC ->
     *   HeldByEngine(DSD128) and the hold OUTRANKS a coincident clamp (stored DSD512 + cap DSD128 on the mid
     *   DAC -> HeldByEngine(DSD128), not ClampedToDac); no DAC / unset on no DAC -> None; a cap the DAC
     *   cannot carry is not confessed.
     * TA2 (user-observable): The picker names the reason the rate in force differs from the listener's
     *   choice, whichever of the three causes holds, and names nothing when nothing differs.
     * TA3 (semantics): ruling F-V (confess every derivation: stored intent is never rewritten, the effective
     *   value is derived and confessed) and `charter.I` (nothing crosses a seam uninspected).
     */
    @Test
    fun `the confession names the cause the rate differs from the choice`() {
        assertEquals(ModulatedRateConfession.None, modulatedRateConfession(DsdRate.DSD128, null, mid))
        assertEquals(ModulatedRateConfession.Unset(DsdRate.DSD128), modulatedRateConfession(null, null, mid))
        assertEquals(ModulatedRateConfession.ClampedToDac(DsdRate.DSD512, DsdRate.DSD256), modulatedRateConfession(DsdRate.DSD512, null, mid))
        assertEquals(ModulatedRateConfession.BelowDacFloor(DsdRate.DSD64, DsdRate.DSD128), modulatedRateConfession(DsdRate.DSD64, null, mid))
        assertEquals(ModulatedRateConfession.HeldByEngine(DsdRate.DSD128), modulatedRateConfession(DsdRate.DSD256, DsdRate.DSD128, mid))
        assertEquals(ModulatedRateConfession.HeldByEngine(DsdRate.DSD128), modulatedRateConfession(DsdRate.DSD512, DsdRate.DSD128, mid))
        assertEquals(ModulatedRateConfession.None, modulatedRateConfession(null, null, null))
        assertEquals(ModulatedRateConfession.None, modulatedRateConfession(DsdRate.DSD256, DsdRate.DSD64, dac(DsdRate.DSD256)))
        assertEquals(ModulatedRateConfession.None, modulatedRateConfession(DsdRate.DSD256, DsdRate.DSD64, null))
    }

    /**
     * TA1 (what tested): a DAC that carries native DSD but at no rate the modulator produces (only DSD2048
     *   witnessed; the modulator's targets are DSD64/128/256/512/1024), a DAC whose only target-rate alternate lacks
     *   a witnessed profile, a DAC with no native DSD and a null DAC all share ONE verdict: the admissible set
     *   is empty, [fidelityPolicyRefusalFor] REFUSES the creed (NO_WITNESSED_NATIVE_DSD_ALT: the one predicate
     *   keys on the admissible set, not on `nativeDsdRates` being non-empty), there is no confession to make
     *   (None, whatever the stored rate and cap: the row is greyed, never enabled onto a state where no track
     *   can play) and no step-down exists from any rate.
     * TA2 (user-observable): The creed's row is never enabled for a DAC that could not play a single track
     *   under it, so the listener is never offered a policy that only produces refusals.
     * TA3 (semantics): Regent ruling F-X (a) (2026-10-23: enable the row on the admissible set, DAC native
     *   intersected with the modulator's targets); the one-predicate rule (picker, engine and witness trigger
     *   read the same verdict).
     */
    @Test
    fun `a DAC with no rate the modulator produces is refused by the one predicate`() {
        val disjoint = dac(DsdRate.DSD2048)
        val noProfile = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD128),
            nativeProfiles = emptyMap(),
        )
        val noNative = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = emptySet(), nativeProfiles = emptyMap())
        for (profile in listOf(disjoint, noProfile, noNative, null)) {
            assertTrue("$profile", modulatedDacAdmissibleRates(profile).isEmpty())
            assertEquals(
                "$profile",
                com.voxmachinaaudio.player.engine.FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT,
                com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor(
                    com.voxmachinaaudio.player.common.FidelityPolicy.MODULATED_DSD, profile,
                ),
            )
            for (stored in listOf<DsdRate?>(null, DsdRate.DSD256, DsdRate.DSD2048)) {
                for (cap in listOf<DsdRate?>(null, DsdRate.DSD128)) {
                    assertEquals(
                        "stored=$stored cap=$cap",
                        ModulatedRateConfession.None,
                        modulatedRateConfession(stored, cap, profile),
                    )
                }
            }
            assertNull(nextLowerModulatedRate(DsdRate.DSD512, profile, 44_100))
            assertNull(nextLowerModulatedRate(DsdRate.DSD512, profile, null))
        }
        assertNull(
            "a DAC with one admissible rate is admitted",
            com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor(
                com.voxmachinaaudio.player.common.FidelityPolicy.MODULATED_DSD, dac(DsdRate.DSD128, DsdRate.DSD2048),
            ),
        )
    }

    /**
     * TA1 (what tested): [ModulatedDsdCopy.confessionLine] renders each classification as one plain
     *   sentence naming the rates by their display names - None -> null; HeldByEngine(DSD128) -> "Held to
     *   DSD128 by the Engine; a new connection or a rate selection releases the hold."; ClampedToDac(DSD512,
     *   DSD256) -> "Using DSD256, the highest this DAC offers at or below DSD512."; Unset(DSD128) -> "No rate
     *   chosen: using DSD128, this DAC's lowest."; BelowDacFloor(DSD64, DSD128) -> "DSD64 is below this DAC's
     *   lowest, DSD128. No rate applies until one is selected." - and none of the lines blames the device or
     *   the phone, claims an audible effect, or asks the listener for anything beyond the stated recourse of
     *   selecting a rate.
     * TA2 (user-observable): The line beneath the dropdown is a short, plain statement of fact in the
     *   readout voice, with the one recourse the Engine offers named.
     * TA3 (semantics): `registry.V` (readouts beside a control are plain), the standing rules against
     *   blaming hardware and against audibility claims, and ruling F-V's confession duty.
     */
    @Test
    fun `the confession copy is plain, exact and blames nothing`() {
        assertNull(ModulatedDsdCopy.confessionLine(ModulatedRateConfession.None))
        assertEquals(
            "Held to DSD128 by the Engine; a new connection or a rate selection releases the hold.",
            ModulatedDsdCopy.confessionLine(ModulatedRateConfession.HeldByEngine(DsdRate.DSD128)),
        )
        assertEquals(
            "Using DSD256, the highest this DAC offers at or below DSD512.",
            ModulatedDsdCopy.confessionLine(ModulatedRateConfession.ClampedToDac(DsdRate.DSD512, DsdRate.DSD256)),
        )
        assertEquals(
            "No rate chosen: using DSD128, this DAC's lowest.",
            ModulatedDsdCopy.confessionLine(ModulatedRateConfession.Unset(DsdRate.DSD128)),
        )

        assertEquals(
            "DSD64 is below this DAC's lowest, DSD128. No rate applies until one is selected.",
            ModulatedDsdCopy.confessionLine(ModulatedRateConfession.BelowDacFloor(DsdRate.DSD64, DsdRate.DSD128)),
        )
        val all = listOf(
            ModulatedRateConfession.HeldByEngine(DsdRate.DSD128),
            ModulatedRateConfession.ClampedToDac(DsdRate.DSD512, DsdRate.DSD256),
            ModulatedRateConfession.Unset(DsdRate.DSD128),
            ModulatedRateConfession.BelowDacFloor(DsdRate.DSD64, DsdRate.DSD128),
        ).mapNotNull { ModulatedDsdCopy.confessionLine(it) }
        for (line in all) {
            for (banned in listOf("phone", "faulty", "broken", "sound", "audible", "hear", "better", "please")) {
                assertTrue("'$line' says '$banned'", !line.lowercase().contains(banned))
            }
        }
    }
}
