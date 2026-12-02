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

package com.voxmachinaaudio.player.ui.screens.settings

import com.voxmachinaaudio.player.audio.DescriptorProfile
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.FidelityPolicyRefusal
import com.voxmachinaaudio.player.ui.components.ModulatedDsdCopy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 3 (ITEMS 1, 2, 10) - the creed's picker: the pure model the block
 * displays ([modulatedPickerModel]) and the source pins on where the block sits in the Fidelity Paths
 * list (the M1.1 divider before the creed's row, the next-track caption after the block, the M1.2
 * threshold rule the sole one above Heretical). Compose rendering is pinned by the screenshotTest previews
 * and the androidTest in `androidTest/.../DsdRateDropdownTest`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class ModulatedRatePickerTest {

    private fun profile(rate: DsdRate) = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = 1024, sampleRates = setOf((rate.bitRateHz / 32L).toInt()),
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    private fun dac(vararg rates: DsdRate) = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = rates.toSet(),
        nativeProfiles = rates.associateWith { profile(it) },
    )

    /**
     * TA1 (what tested): [modulatedPickerModel] with NO witnessed profile refuses the creed
     *   (NO_WITNESSED_NATIVE_DSD_ALT), greys it with the plain "needs a DAC" reason, lists no entries and
     *   shows no rate; with a witnessed profile that has NO native DSD it refuses identically but greys with
     *   the "no native DSD" reason (the fact, not a fault); with a profile that carries a native rate the
     *   refusal is null and the grey reason is null (the row is enabled).
     * TA2 (user-observable): The creed's row is greyed, with its reason beside it, unless the attached DAC
     *   is witnessed to carry native DSD; it never offers a choice the Engine would refuse.
     * TA3 (semantics): ruling F-N prime / F-Q (the row greys by the Engine's own typed admission,
     *   [fidelityPolicyRefusalFor]; the picker never re-spells the rule) and `registry.V` (the grey reason is
     *   a readout beside a control: plain).
     */
    @Test
    fun `the row is refused and greyed with its reason unless the DAC is witnessed native`() {
        val none = modulatedPickerModel(ModulatedRateInputs.Absent)
        assertEquals(FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT, none.refusal)
        assertEquals(ModulatedDsdCopy.GREYED_NO_DAC, none.greyedReason)
        assertTrue(none.entries.isEmpty())
        assertNull(none.effective)
        assertNull(none.confession)

        val noNative = modulatedPickerModel(ModulatedRateInputs(dsdProfile = dac()))
        assertEquals(FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT, noNative.refusal)
        assertEquals(ModulatedDsdCopy.GREYED_NO_NATIVE_DSD, noNative.greyedReason)
        assertTrue(noNative.entries.isEmpty())

        val capable = modulatedPickerModel(ModulatedRateInputs(dsdProfile = dac(DsdRate.DSD128)))
        assertNull(capable.refusal)
        assertNull(capable.greyedReason)
    }

    /**
     * TA1 (what tested): the model's entries are exactly the DAC's native modulator targets, lowest first
     *   (a DAC with DSD128 and DSD256 lists those two and NOT DSD64 or DSD512; a DAC whose native set also
     *   holds DSD2048 does not list it); the rate shown is the EFFECTIVE rate (stored DSD512 on that DAC
     *   shows DSD256; unset shows the DAC's lowest, DSD128; stored DSD64 below the floor shows none); and the
     *   confession is the plain line for the classification (clamp, unset, below-floor, held, in their
     *   final words); a DAC that carries native DSD only at rates the modulator does not produce (DSD2048
     *   alone, or a target-rate alternate without a profile) is REFUSED like a DAC with none - the row is
     *   greyed with the reason "The attached DAC offers no DSD rate the modulator produces." (true where "no
     *   native DSD" is not), no entries, no rate, no confession.
     * TA2 (user-observable): The dropdown offers only what will play, shows what is actually in force, and a
     *   line beneath states why it differs from the choice.
     * TA3 (semantics): ruling F-W (hidden, not greyed), ruling F-V (confess every derivation) and the
     *   one-derivation rule (the model reads `effectiveModulatedRate` / `modulatedRateConfession`).
     */
    @Test
    fun `the dropdown lists only admissible rates and shows the effective one`() {
        val mid = dac(DsdRate.DSD128, DsdRate.DSD256)
        val clamped = modulatedPickerModel(ModulatedRateInputs(stored = DsdRate.DSD512, dsdProfile = mid))
        assertEquals(listOf(DsdRate.DSD128, DsdRate.DSD256), clamped.entries)
        assertFalse(DsdRate.DSD64 in clamped.entries || DsdRate.DSD512 in clamped.entries)
        assertEquals(DsdRate.DSD256, clamped.effective)
        assertEquals("Using DSD256, the highest this DAC offers at or below DSD512.", clamped.confession)

        val unset = modulatedPickerModel(ModulatedRateInputs(stored = null, dsdProfile = mid))
        assertEquals(DsdRate.DSD128, unset.effective)
        assertEquals("No rate chosen: using DSD128, this DAC's lowest.", unset.confession)

        val below = modulatedPickerModel(ModulatedRateInputs(stored = DsdRate.DSD64, dsdProfile = mid))
        assertNull(below.effective)
        assertEquals("DSD64 is below this DAC's lowest, DSD128. No rate applies until one is selected.", below.confession)

        val held = modulatedPickerModel(ModulatedRateInputs(stored = DsdRate.DSD256, cap = DsdRate.DSD128, dsdProfile = mid))
        assertEquals(DsdRate.DSD128, held.effective)
        assertEquals(
            "Held to DSD128 by the Engine; a new connection or a rate selection releases the hold.",
            held.confession,
        )

        val exact = modulatedPickerModel(ModulatedRateInputs(stored = DsdRate.DSD256, dsdProfile = mid))
        assertEquals(DsdRate.DSD256, exact.effective)
        assertNull(exact.confession)

        val withBeyond = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD256, DsdRate.DSD2048),
            nativeProfiles = mapOf(DsdRate.DSD256 to profile(DsdRate.DSD256), DsdRate.DSD2048 to profile(DsdRate.DSD2048)),
        )
        assertEquals(listOf(DsdRate.DSD256), modulatedPickerModel(ModulatedRateInputs(dsdProfile = withBeyond)).entries)

        val noProfile = DsdCapabilityScanner.DacDsdProfile(nativeDsdRates = setOf(DsdRate.DSD128), nativeProfiles = emptyMap())
        for (profile in listOf(dac(DsdRate.DSD2048), noProfile)) {
            val disjoint = modulatedPickerModel(ModulatedRateInputs(stored = DsdRate.DSD256, dsdProfile = profile))
            assertEquals(FidelityPolicyRefusal.NO_WITNESSED_NATIVE_DSD_ALT, disjoint.refusal)
            assertEquals(ModulatedDsdCopy.GREYED_NO_MODULATOR_RATE, disjoint.greyedReason)
            assertTrue(disjoint.entries.isEmpty())
            assertNull(disjoint.effective)
            assertNull(disjoint.confession)
        }
    }

    private val block = ShapedBitSources.code(ShapedBitSources.source("ui/screens/settings/ModulatedRatePicker.kt"))
    private val section = ShapedBitSources.code(ShapedBitSources.source("ui/screens/settings/SettingsPlaybackSection.kt"))

    /**
     * TA1 (what tested): in the creed block's source the `LuxBodyDivider()` call precedes the creed's
     *   `PolicyOption(` (exactly one of each) and sits between two `Spacer(... spacerSm)` calls; the block's
     *   click is the single `onPolicyChanged(FidelityPolicy.MODULATED_DSD)` and the rate sub-block is guarded
     *   by `currentPolicy == FidelityPolicy.MODULATED_DSD`.
     * TA2 (user-observable): The creed's row sits below a divider that sets it apart from the three sacred
     *   policies, and its rate controls appear only while the creed is the policy in force.
     * TA3 (semantics): ruling F-Q (a) (the divider is a `registry.M1.1` body divider: Spacer(spacerSm),
     *   divider, Spacer(spacerSm)) and ruling F-W.
     */
    @Test
    fun `the divider precedes the creed row inside the block`() {
        val divider = block.indexOf("LuxBodyDivider()")
        val row = block.indexOf("PolicyOption(")
        assertTrue(divider in 0 until row)
        assertEquals(1, Regex("""LuxBodyDivider\(\)""").findAll(block).count())
        assertEquals(1, Regex("""PolicyOption\(""").findAll(block).count())
        val spacers = Regex("""Spacer\(modifier = Modifier\.height\(voxDims\.spacerSm\)\)""").findAll(block).map { it.range.first }.toList()
        assertTrue("spacer above the divider", spacers.any { it < divider && divider - it < 120 })
        assertTrue("spacer below the divider", spacers.any { it > divider && it < row })
        assertEquals(1, Regex("""onPolicyChanged\(FidelityPolicy\.MODULATED_DSD\)""").findAll(block).count())
        assertTrue(block.contains("if (currentPolicy == FidelityPolicy.MODULATED_DSD) {"))
    }

    /**
     * TA1 (what tested): in `SettingsPlaybackSection` the order is: the heading "The Sacred Paths", then the
     *   three sacred `PolicyOption`s (Wide, Source Matching, Bit Perfect), then `ModulatedDsdPolicyBlock(`, then
     *   the caption "Changes take effect at the next track.", then the `HereticalThresholdLuxRule()` CALL (not
     *   its later declaration), then the heading "The Wayward Paths", then the Heretical `PolicyOption`, then the
     *   Penitent `PolicyOption`, then a `LuxBodyDivider()` (the last one in the file), then "Transition Policy";
     *   `HereticalThresholdLuxRule()` is called exactly once in the whole main tree (the M1.2 threshold is
     *   the SOLE rule above Heretical) and `ModulatedDsdPolicyBlock(` is called exactly once.
     * TA2 (user-observable): The caption closes the four USB-engine policies, below the creed's row, the
     *   heresy threshold rule remains the single rule between those four and Heretical, "The Sacred Paths" opens
     *   the list above Wide, "The Wayward Paths" sits between that rule and Heretical, and a lesser divider sets
     *   Transition Policy apart from the Wayward rows above it.
     * TA3 (semantics): ruling F-Q (a) and `registry.M1.2` (the heresy-threshold rule is the sole M1.2 site
     *   above Heretical; the creed's divider is M1.1, a different register); Rite of the Parted Ways
     *   (`memory/proposed/campaign_rite_of_the_parted_ways.md`, invariant I1: rows and order untouched, the two
     *   headings and the closing lesser divider added, F-B).
     */
    @Test
    fun `the caption sits below the creed block and the threshold rule is the sole one above Heretical`() {
        fun at(needle: String): Int = section.indexOf(needle).also { assertTrue("'$needle' missing", it >= 0) }
        // The CALL of the rule, never its declaration (`fun HereticalThresholdLuxRule()` lies later in the file).
        val rule = Regex("""(?<!fun )\bHereticalThresholdLuxRule\(\)""").find(section)?.range?.first ?: -1
        assertTrue("'HereticalThresholdLuxRule()' call missing", rule >= 0)
        val sacredHeading = at(""""The Sacred Paths"""")
        val wide = at("""name = "Wide"""")
        val bitPerfect = at("""name = "Bit Perfect"""")
        val creed = at("ModulatedDsdPolicyBlock(")
        val caption = at(""""Changes take effect at the next track."""")
        val waywardHeading = at(""""The Wayward Paths"""")
        val heretical = at("""name = "Heretical"""")
        val penitent = at("""name = "Penitent"""")
        val closingDivider = section.lastIndexOf("LuxBodyDivider()")
        val transition = at(""""Transition Policy"""")
        assertTrue("'The Sacred Paths' above Wide", sacredHeading < wide)
        assertTrue(wide < at("""name = "Source Matching"""") && at("""name = "Source Matching"""") < bitPerfect)
        assertTrue("creed below the sacred three", bitPerfect < creed)
        assertTrue("caption BELOW the creed block", creed < caption)
        assertTrue("M1.2 rule after the caption", caption < rule)
        assertTrue("'The Wayward Paths' after the rule", rule < waywardHeading)
        assertTrue("Heretical after its heading", waywardHeading < heretical)
        assertTrue("Penitent after Heretical", heretical < penitent)
        assertTrue("the closing lesser divider is found", closingDivider >= 0)
        assertTrue("the closing lesser divider sits after Penitent", penitent < closingDivider)
        assertTrue("the closing lesser divider sits before Transition Policy", closingDivider < transition)

        val ruleCalls = ShapedBitSources.allMainKotlin().sumOf {
            Regex("""\bHereticalThresholdLuxRule\(\)""").findAll(ShapedBitSources.code(it.readText())).count()
        }
        // One call site plus the declaration `fun HereticalThresholdLuxRule()`.
        assertEquals(2, ruleCalls)
        assertEquals(1, Regex("""(?<!fun )\bModulatedDsdPolicyBlock\(""").findAll(section).count())
        assertNotNull(Regex("""fun HereticalThresholdLuxRule\(\)""").find(section))
    }

    /**
     * TA1 (what tested): the creed's rate sub-block is indented by `PolicyOptionTextIndent`, the one
     *   constant `PolicyOption` derives its own text offset from (the radio footprint plus the text gap):
     *   the constant is declared once in `SettingsPlaybackSection.kt` as `PolicyRadioFootprint +
     *   PolicyTextGap`, is `internal`, and the picker uses it - no `start = 52.dp` / `56.dp` literal remains
     *   in the picker; the rate label is `weight(1f, fill = false)` (it wraps rather than pushing the
     *   dropdown out of a narrow pane, and the dropdown stays beside it); the dropdown is given no
     *   `emptyLabel` (an unselected rate shows the dropdown's own placeholder).
     * TA2 (user-observable): The rate controls line up with the policy's name text above them on every
     *   screen class, and at the narrowest width the dropdown stays inside the pane.
     * TA3 (semantics): G3 Veritas R6 (Geometricus P1-2: the sub-block aligned to a hard-coded 52 dp that
     *   missed the name text by 4 dp); the Geometric Canon's one-constant-per-measure rule.
     */
    @Test
    fun `the rate sub-block aligns to the policy text through the one indent constant`() {
        assertEquals(
            1,
            Regex("""internal val PolicyOptionTextIndent: Dp = PolicyRadioFootprint \+ PolicyTextGap""")
                .findAll(section).count(),
        )
        assertEquals(1, Regex("""Modifier\.padding\(start = PolicyOptionTextIndent\)""").findAll(block).count())
        assertFalse(Regex("""start = \d+\.dp""").containsMatchIn(block))
        assertTrue(block.contains("modifier = Modifier.weight(1f, fill = false)"))
        assertFalse(block.contains("emptyLabel"))
    }

    /**
     * TA1 (what tested): the creed's row is enabled by `policyChangeEnabled && model.refusal == null` - the
     *   Engine's own typed admission gates the click, in the same expression that gates the other policies by
     *   `policyChangeEnabled` - its description is ALWAYS `ModulatedDsdCopy.DESCRIPTION` (the description is
     *   never replaced) and the grey reason travels in its own `disabledReason = model.greyedReason`
     *   parameter; `PolicyOption` draws that reason as its own `Text` at `DimWhite` WITHOUT the disabled
     *   `contentAlpha` (normal secondary contrast: a reason dimmed to 0.4 alpha is the least legible text
     *   on the row that exists to be read), between the name and the description; and the model asks
     *   `fidelityPolicyRefusalFor` with the published profile (no second rule).
     * TA2 (user-observable): The creed's row cannot be chosen while no DAC with native DSD is witnessed, and
     *   says why in a line of its own that is as legible as any secondary text, the description kept below.
     * TA3 (semantics): campaign invariant I8 (the row is enabled iff a native alternate is witnessed; the
     *   service refuses regardless), `registry.V` (a readout beside a control states its reason) and G3
     *   Veritas R6 (Geometricus P1: the reason had replaced the description and sat under 0.4 alpha).
     */
    @Test
    fun `the row is enabled only by the typed admission and states its reason when greyed`() {
        assertTrue(block.contains("enabled = policyChangeEnabled && model.refusal == null"))
        assertTrue(block.contains("description = ModulatedDsdCopy.DESCRIPTION"))
        assertFalse("the reason never replaces the description", block.contains("greyedReason ?: "))
        assertTrue(block.contains("disabledReason = model.greyedReason"))

        val option = section.substring(section.indexOf("internal fun PolicyOption("))
        val reasonDraw = option.substring(option.indexOf("if (disabledReason != null) {"))
            .substringBefore("Text(description")
        assertTrue("the reason is drawn at DimWhite", reasonDraw.contains("color = DimWhite)"))
        assertFalse("the reason is NOT under the disabled alpha", reasonDraw.contains("contentAlpha"))
        assertTrue(
            "the reason sits between the name and the description",
            option.indexOf("Text(name,") < option.indexOf("Text(disabledReason") &&
                option.indexOf("Text(disabledReason") < option.indexOf("Text(description"),
        )
        assertTrue(block.contains("fidelityPolicyRefusalFor(FidelityPolicy.MODULATED_DSD, inputs.dsdProfile)"))
        assertEquals(1, Regex("""\bfidelityPolicyRefusalFor\(""").findAll(block).count())
    }

    /**
     * TA1 (what tested): [modulatedPickerModel] over a DAC whose clock-range query failed (its native alternate carries
     *   the Engine's own probe list, so every rate is only guessed): the refusal is DAC_RATES_UNREAD (not
     *   NO_WITNESSED_NATIVE_DSD_ALT), the row is greyed with [ModulatedDsdCopy.GREYED_RATES_UNREAD] (not the "no native
     *   DSD" reason, which would be false), no entries are listed, no rate is shown and no confession is made; the same
     *   DAC with its clock range READ (an advertised DSD256) is admitted, with the advertised rate as its only entry.
     * TA2 (user-observable): On a DAC the Engine could not read, the creed's row is greyed with the plain line "The
     *   attached DAC's sample rates could not be read." beside it - it does not tell the listener the DAC has no native
     *   DSD, and offers no rate it only guessed.
     * TA3 (semantics): F-SL-4 / F-SL-5 (Regent 2026-10-25: the Engine does not offer a guessed rate and does not condemn
     *   what it has not read); `registry.V` (the grey reason is a readout beside a control: plain); the picker reads the
     *   Engine's own typed admission, never a second rule.
     */
    @Test
    fun `a DAC whose rates were never read is greyed with the unread reason and not as incapable`() {
        val unreadAlt = DescriptorProfile(
            interfaceNumber = 2, alternateSetting = 3, endpointAddress = 0x07,
            feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
            channelCount = 2, subslotSize = 4, bitResolution = 32,
            maxPacketSize = 2048, sampleRates = com.voxmachinaaudio.player.audio.UsbIsoMath.FALLBACK_PROBE_RATES.toSet(),
            formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
            sampleRatesFromFallback = true,
        )
        val unread = modulatedPickerModel(ModulatedRateInputs(stored = DsdRate.DSD256, dsdProfile = DsdCapabilityScanner.scan(listOf(unreadAlt))))
        assertEquals(FidelityPolicyRefusal.DAC_RATES_UNREAD, unread.refusal)
        assertEquals(ModulatedDsdCopy.GREYED_RATES_UNREAD, unread.greyedReason)
        assertTrue(unread.entries.isEmpty())
        assertNull(unread.effective)
        assertNull(unread.confession)

        val read = modulatedPickerModel(
            ModulatedRateInputs(
                stored = DsdRate.DSD256,
                dsdProfile = DsdCapabilityScanner.scan(listOf(unreadAlt.copy(sampleRates = setOf((DsdRate.DSD256.bitRateHz / 32L).toInt()), sampleRatesFromFallback = false))),
            ),
        )
        assertNull(read.refusal)
        assertNull(read.greyedReason)
        assertEquals(listOf(DsdRate.DSD256), read.entries)
    }

    /**
     * TA1 (what tested): `SettingsPlaybackSection.kt` source (comments blanked) contains literally
     *   `SectionHeader("FIDELITY PATHS")`, "The Sacred Paths", "These paths require a USB DAC.", "The Wayward
     *   Paths" and "These paths route through system audio, and do not require a USB DAC."; and contains
     *   neither `SectionHeader("PLAYBACK")` nor the old "Fidelity Policy" heading text.
     * TA2 (user-observable): The Settings list opens under FIDELITY PATHS; the USB-DAC policies sit under "The
     *   Sacred Paths" with the line that they require a USB DAC, and Heretical and Penitent sit under "The
     *   Wayward Paths" with the line that they route through system audio and need no USB DAC; no "PLAYBACK"
     *   header and no "Fidelity Policy" heading remain.
     * TA3 (semantics): `registry.V` section V1 amendment (Rite of the Parted Ways: heading and copy by text
     *   role) and `memory/proposed/campaign_rite_of_the_parted_ways.md` §B1 (R8: the Regent's words,
     *   verbatim); every needle is a literal here, never read from production.
     */
    @Test
    fun `the section carries the Fidelity Paths header and the two path headings with their lines`() {
        assertTrue(section.contains("""SectionHeader("FIDELITY PATHS")"""))
        assertTrue(section.contains(""""The Sacred Paths""""))
        assertTrue(section.contains(""""These paths require a USB DAC.""""))
        assertTrue(section.contains(""""The Wayward Paths""""))
        assertTrue(section.contains(""""These paths route through system audio, and do not require a USB DAC.""""))
        assertFalse(section.contains("""SectionHeader("PLAYBACK")"""))
        assertFalse(section.contains("Fidelity Policy"))
    }
}
