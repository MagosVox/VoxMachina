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
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import com.voxmachinaaudio.player.engine.FidelityPolicyRefusal
import com.voxmachinaaudio.player.engine.fidelityPolicyRefusalFor
import com.voxmachinaaudio.player.ui.screens.settings.ModulatedRateInputs
import com.voxmachinaaudio.player.ui.screens.settings.modulatedPickerModel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, seal fixup gate, item A (Regent ruling F-SL-4, "Offer advertised only"): a native
 * rate credited ONLY through alternates whose rate list the Engine itself substituted
 * ([DescriptorProfile.sampleRatesFromFallback]: the clock-range query failed and
 * [UsbIsoMath.FALLBACK_PROBE_RATES] stood in) is recorded in
 * [DsdCapabilityScanner.DacDsdProfile.fallbackCreditedNativeRates] and is left out of the creed's target set;
 * the sacred three's [DsdCapabilityScanner.DacDsdProfile.nativeDsdRates] AND
 * [DsdCapabilityScanner.DacDsdProfile.nativeProfiles] (first alternate wins) are unchanged. An ADVERTISED rate is
 * offered, DSD1024 included, through the creed's own lookup
 * ([DsdCapabilityScanner.DacDsdProfile.creedNativeProfile], seal fixup-2 H3). Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 *
 * Hand figures (32-bit slots: packed rate = DSD bit rate / 32): DSD64 = 88 200, DSD128 = 176 400,
 * DSD256 = 352 800, DSD512 = 705 600, DSD1024 = 1 411 200 Hz; all five are in [UsbIsoMath.FALLBACK_PROBE_RATES].
 * An endpoint of 2048 bytes carries the widest of them (DSD1024 stereo: 177 frames x 8 bytes = 1416).
 */
class FallbackCreditedNativeRatesTest {

    private fun rawAlt(
        alt: Int,
        rates: Set<Int>,
        fromFallback: Boolean,
        maxPacketSize: Int = 2048,
    ) = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = alt, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = maxPacketSize, sampleRates = rates, endpointInterval = 1,
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
        sampleRatesFromFallback = fromFallback,
    )

    private val allFive = setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512, DsdRate.DSD1024)

    /** An alternate whose rate list is the Engine's whole probe list (the clock-range query failed). */
    private fun fallbackAlt(alt: Int = 3, maxPacketSize: Int = 2048) =
        rawAlt(alt, UsbIsoMath.FALLBACK_PROBE_RATES.toSet(), fromFallback = true, maxPacketSize = maxPacketSize)

    /** An alternate that advertises exactly [rates] (its clock range was read). */
    private fun advertisedAlt(alt: Int, vararg rates: DsdRate, maxPacketSize: Int = 2048) =
        rawAlt(alt, rates.map { (it.bitRateHz / 32L).toInt() }.toSet(), fromFallback = false, maxPacketSize = maxPacketSize)

    /**
     * TA1 (what tested): [DsdCapabilityScanner.scan] over one fallback alternate (the whole probe list) and one
     *   advertised alternate carrying DSD256 only, in BOTH orders: nativeDsdRates is all five rates in both
     *   orders and identical to the same scan with the fallback flag cleared (the sacred three's crediting is
     *   unchanged); fallbackCreditedNativeRates is {DSD64, DSD128, DSD512, DSD1024} (DSD256 is advertised, so
     *   not a guess); nativeProfiles (the sacred three's lookup) holds the FIRST alternate in scan order for every
     *   rate, in both orders - identical, rate by rate, to the same scan with the flag cleared; the creed's own
     *   lookup (`creedNativeProfile`) answers the ADVERTISED alternate for DSD256 whichever came first, and a
     *   fallback-only rate keeps the fallback alternate; with the flag cleared on every alternate
     *   fallbackCreditedNativeRates is empty.
     * TA2 (user-observable): A DAC whose rate query failed is not credited by guess in the creed's rate list,
     *   while a rate it did advertise is still offered; the sacred three keep every rate they were given AND
     *   the alternate they were given it on, so no listener's Bit Perfect / Source Matching / Wide route changes.
     * TA3 (semantics): F-SL-4 (Regent 2026-10-25); F-AK (withhold only on absolute certainty: the sacred three's
     *   crediting is unchanged); Law XXVII (no silent narrowing of the sacred three); campaign section 9 (no
     *   behavioural change to the sacred three: `nativeProfiles` first-alternate-wins is restored, seal fixup-2 H3).
     */
    @Test
    fun `the scanner separates guessed native rates from advertised ones across mixed alternates`() {
        val fb = fallbackAlt(alt = 3)
        val adv = advertisedAlt(alt = 4, DsdRate.DSD256)
        val unflagged = fb.copy(sampleRatesFromFallback = false)
        for ((label, order) in listOf("fallback first" to listOf(fb, adv), "advertised first" to listOf(adv, fb))) {
            val scanned = DsdCapabilityScanner.scan(order)
            assertEquals(label, allFive, scanned.nativeDsdRates)
            assertEquals(
                "$label: the sacred three's set is identical to the unflagged scan",
                DsdCapabilityScanner.scan(order.map { if (it === fb) unflagged else it }).nativeDsdRates,
                scanned.nativeDsdRates,
            )
            assertEquals(
                label,
                setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD512, DsdRate.DSD1024),
                scanned.fallbackCreditedNativeRates,
            )
            val unflaggedScan = DsdCapabilityScanner.scan(order.map { if (it === fb) unflagged else it })
            for (rate in allFive) {
                assertEquals(
                    "$label: the sacred three's alternate for $rate is the first one, flagged or not",
                    unflaggedScan.nativeProfiles.getValue(rate).alternateSetting,
                    scanned.nativeProfiles.getValue(rate).alternateSetting,
                )
            }
            assertEquals(
                "$label: nativeProfiles[DSD256] is the first alternate in scan order",
                order.first().alternateSetting,
                scanned.nativeProfiles.getValue(DsdRate.DSD256).alternateSetting,
            )
            assertSame("$label: the creed reads the advertised alternate for DSD256", adv, scanned.creedNativeProfile(DsdRate.DSD256))
            assertSame("$label: a fallback-only rate keeps the fallback alternate", fb, scanned.creedNativeProfile(DsdRate.DSD512))
            assertTrue(label, scanned.withheldNativeRates.isEmpty())
            assertTrue(
                "$label: nothing is fallback-credited when no alternate is flagged",
                DsdCapabilityScanner.scan(order.map { if (it === fb) unflagged else it }).fallbackCreditedNativeRates.isEmpty(),
            )
        }
    }

    /**
     * TA1 (what tested): when the ADVERTISED alternate for a rate fails the packet geometry (too small an
     *   endpoint: 711 bytes against DSD512's 712) while a fallback alternate carries the same rate, the rate is
     *   still fallback-credited (no advertised alternate credits it) and its profile is the fallback
     *   alternate; when two alternates both advertise a rate, neither is fallback-credited and the first wins.
     * TA2 (user-observable): A DSD rate that the DAC lists only on an alternate too small to carry it is not offered
     *   to the listener in the creed's rate list (it would be a guess), and a rate that two alternates both
     *   advertise is offered, once.
     * TA3 (semantics): F-SL-4; the A3 geometry gate (`UsbIsoMath.packetGeometryFits`, certain cause) applies
     *   before either set is filled.
     */
    @Test
    fun `an advertised alternate that cannot carry the rate does not vouch for it`() {
        val fb = fallbackAlt(alt = 3)
        val tooSmall = advertisedAlt(alt = 4, DsdRate.DSD512, maxPacketSize = 711)
        val scanned = DsdCapabilityScanner.scan(listOf(fb, tooSmall))
        assertTrue(DsdRate.DSD512 in scanned.fallbackCreditedNativeRates)
        assertSame(fb, scanned.nativeProfiles[DsdRate.DSD512])

        val adv1 = advertisedAlt(alt = 5, DsdRate.DSD128)
        val adv2 = advertisedAlt(alt = 6, DsdRate.DSD128)
        val both = DsdCapabilityScanner.scan(listOf(adv1, adv2))
        assertTrue(both.fallbackCreditedNativeRates.isEmpty())
        assertSame(adv1, both.nativeProfiles[DsdRate.DSD128])
    }

    /**
     * TA1 (what tested): on the mixed DAC (fallback alternate with the whole probe list + advertised alternate
     *   carrying DSD256 and DSD1024), the creed's admissible set ([modulatedDacAdmissibleRates]) is exactly
     *   {DSD256, DSD1024} - the guessed DSD64 / 128 / 512 are absent - and every reader of that one predicate
     *   agrees: [modulatedRateDacRefusal] names MODULATED_DSD_NO_NATIVE_ALT for the guessed rates and null for
     *   the advertised; [modulatedRateRefusal] likewise; [storedRateOnDac] clamps a stored DSD512 DOWN to DSD256
     *   and resolves an unset store to DSD256; [nextLowerModulatedRate] from DSD1024 is DSD256 (not DSD512),
     *   and from DSD256 is null; [effectiveModulatedRate] and the picker model list the same two rates and the
     *   picker is enabled. The sacred three's nativeDsdRates still holds all five.
     * TA2 (user-observable): A listener sees (and is offered, and is stepped down onto) only the DSD rates the
     *   DAC itself advertised; an advertised DSD1024 is offered.
     * TA3 (semantics): F-SL-4 (Regent 2026-10-25, "Offer advertised only"); the one-predicate rule of
     *   [modulatedRateDacRefusal] (picker, classifier, step-down and the witness trigger cannot disagree).
     */
    @Test
    fun `the creed's admissible set excludes fallback-only rates and every reader agrees`() {
        val fb = fallbackAlt(alt = 3)
        val adv = advertisedAlt(alt = 4, DsdRate.DSD256, DsdRate.DSD1024)
        val dac = DsdCapabilityScanner.scan(listOf(fb, adv))

        assertEquals(allFive, dac.nativeDsdRates)
        assertEquals(listOf(DsdRate.DSD256, DsdRate.DSD1024), modulatedDacAdmissibleRates(dac))
        for (guessed in listOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD512)) {
            assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, modulatedRateDacRefusal(dac, guessed))
            assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, modulatedRateRefusal(dac, 44_100, guessed))
        }
        assertNull(modulatedRateDacRefusal(dac, DsdRate.DSD256))
        assertNull(modulatedRateRefusal(dac, 44_100, DsdRate.DSD1024))

        assertEquals(DsdRate.DSD256, storedRateOnDac(DsdRate.DSD512, dac))
        assertEquals(DsdRate.DSD256, storedRateOnDac(null, dac))
        assertNull("DSD128 is below the lowest advertised rate", storedRateOnDac(DsdRate.DSD128, dac))
        assertEquals(DsdRate.DSD256, nextLowerModulatedRate(DsdRate.DSD1024, dac, sourceRateHz = 44_100))
        assertNull(nextLowerModulatedRate(DsdRate.DSD256, dac, sourceRateHz = 44_100))
        assertEquals(DsdRate.DSD1024, effectiveModulatedRate(DsdRate.DSD1024, null, dac, 44_100))

        val picker = modulatedPickerModel(ModulatedRateInputs(stored = DsdRate.DSD1024, dsdProfile = dac))
        assertNull(picker.refusal)
        assertEquals(listOf(DsdRate.DSD256, DsdRate.DSD1024), picker.entries)
    }

    /**
     * TA1 (what tested): a DAC whose ONLY native rates are fallback-credited (one fallback alternate, nothing
     *   advertised) keeps all five in nativeDsdRates but its creed admissible set is EMPTY: the typed policy
     *   verdict [fidelityPolicyRefusalFor] is DAC_RATES_UNREAD (the cause is that the rates were never read,
     *   NOT that the DAC lacks native DSD - F-SL-5), the picker model is refused with the same typed cause and
     *   lists no entries, [storedRateOnDac] is null for every stored value, and [RegimeClassifier.classify] of a
     *   44.1 kHz source under MODULATED_DSD at DSD256 (the DAC carries it in the sacred three's sense) is
     *   Rejected with MODULATED_DSD_NO_NATIVE_ALT whose selection log says the rates could not be read and
     *   does not say the DAC has no native alternate; the same DAC under BIT_PERFECT is not refused by the
     *   policy predicate (the sacred three are admitted unconditionally).
     * TA2 (user-observable): The creed's row is greyed with the reason that the DAC's rates could not be read
     *   (and a creed track refused by name) on a DAC whose rate list the Engine only guessed, rather than
     *   offering a rate the DAC never advertised or saying the DAC cannot do native DSD.
     * TA3 (semantics): F-SL-4; F-SL-5 (a guessed rate is not condemned either: the cause is typed once); I8
     *   (typed refusal, never a silent fallback); I9 (the sacred three unchanged).
     */
    @Test
    fun `a DAC whose only native rates are guessed is refused the creed typed`() {
        val fb = fallbackAlt(alt = 3)
        val dac = DsdCapabilityScanner.scan(listOf(fb))

        assertEquals(allFive, dac.nativeDsdRates)
        assertEquals(allFive, dac.fallbackCreditedNativeRates)
        assertTrue(modulatedDacAdmissibleRates(dac).isEmpty())
        assertEquals(FidelityPolicyRefusal.DAC_RATES_UNREAD, fidelityPolicyRefusalFor(FidelityPolicy.MODULATED_DSD, dac))
        assertTrue(modulatedCreedRefusedOnlyForUnreadRates(dac))
        assertNull(fidelityPolicyRefusalFor(FidelityPolicy.BIT_PERFECT, dac))
        for (stored in listOf<DsdRate?>(null) + allFive) assertNull("stored=$stored", storedRateOnDac(stored, dac))

        val picker = modulatedPickerModel(ModulatedRateInputs(dsdProfile = dac))
        assertEquals(FidelityPolicyRefusal.DAC_RATES_UNREAD, picker.refusal)
        assertTrue(picker.entries.isEmpty())

        val selection = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac() + fb,
            requestedSampleRateHz = 44_100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.MODULATED_DSD,
            sourceFormat = SourceFormat(sampleRateHz = 44_100, channelCount = 2, sourceBitDepth = 24),
            codecClass = CodecClass.LOSSLESS,
            dacDsdProfile = dac,
            modulatedTargetRate = DsdRate.DSD256,
        )
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, (selection as RegimeSelection.Rejected).reason)
        val log = selection.selectionLog.joinToString("\n")
        assertTrue(log, log.contains("sample rates could not be read"))
        assertFalse(log, log.contains("has no native DSD alternate"))
    }

    /**
     * TA1 (what tested): the unread predicate is exactly the one cause: [modulatedCreedRefusedOnlyForUnreadRates] is
     *   false for no DAC, for a DAC with no native DSD, for a DAC whose only native rate is above the modulator's
     *   targets, for a DAC with an advertised modulator rate (the creed is admitted), and for a mixed DAC whose
     *   advertised alternate carries a modulator rate; true for the all-guessed DAC.
     * TA2 (user-observable): The "rates could not be read" wording is spoken only for a DAC whose rates were never
     *   read; a DAC that truly lacks native DSD still hears that it lacks it.
     * TA3 (semantics): F-SL-5; I8 (the cause is typed once, by the one predicate the refusal, the picker, the
     *   witness trigger and the classifier all read).
     */
    @Test
    fun `the unread predicate is true only for a DAC whose offered rates are all guessed`() {
        assertFalse(modulatedCreedRefusedOnlyForUnreadRates(null))
        assertFalse(modulatedCreedRefusedOnlyForUnreadRates(DsdCapabilityScanner.scan(emptyList())))
        val above = DsdCapabilityScanner.DacDsdProfile(
            nativeDsdRates = setOf(DsdRate.DSD2048),
            nativeProfiles = mapOf(DsdRate.DSD2048 to advertisedAlt(alt = 4, DsdRate.DSD256)),
        )
        assertFalse("a rate above the targets is not an unread DAC", modulatedCreedRefusedOnlyForUnreadRates(above))
        val advertised = DsdCapabilityScanner.scan(listOf(advertisedAlt(alt = 4, DsdRate.DSD256)))
        assertFalse(modulatedCreedRefusedOnlyForUnreadRates(advertised))
        val mixed = DsdCapabilityScanner.scan(listOf(fallbackAlt(alt = 3), advertisedAlt(alt = 4, DsdRate.DSD256)))
        assertFalse(modulatedCreedRefusedOnlyForUnreadRates(mixed))
        assertTrue(modulatedCreedRefusedOnlyForUnreadRates(DsdCapabilityScanner.scan(listOf(fallbackAlt(alt = 3)))))
    }

    /**
     * TA1 (what tested): the creed's alternate and the sacred three's alternate are SEPARATE reads of one scan. On
     *   the mixed DAC with the fallback alternate FIRST: [DsdRegimeRouter.route] under BIT_PERFECT, SOURCE_MATCHING
     *   and WIDE returns the FIRST alternate (the fallback alt 3) for DSD256 - the alternate they were given before
     *   the creed existed - while under MODULATED_DSD it returns the ADVERTISED alternate (alt 4); the classifier's
     *   modulated regime for DSD256 selects alt 4. A source pin shows the sacred three's router arms still read
     *   `nativeProfiles` and never `creedNativeProfile`, and the creed's reads (router arm, classifier, the DAC
     *   leg predicate) read `creedNativeProfile` and never `nativeProfiles`.
     * TA2 (user-observable): A listener on Bit Perfect, Source Matching or Wide hears no change from the creed's
     *   existence on a DAC whose rates were partly guessed; the creed sends its stream through an alternate the
     *   DAC advertised.
     * TA3 (semantics): campaign section 9 (the sacred three's behaviour unchanged except the F-SL-2 cure); F-SL-4
     *   (Regent 2026-10-25: the creed offers advertised only); Law XXVII (no silent narrowing of the sacred three).
     */
    @Test
    fun `the sacred three keep the first alternate and the creed reads the advertised one`() {
        val fb = fallbackAlt(alt = 3)
        val adv = advertisedAlt(alt = 4, DsdRate.DSD256)
        val dac = DsdCapabilityScanner.scan(listOf(fb, adv))

        // Chosen Measure G1: WIDE leaves this row (it never routes Native, I-1); the first-alternate read is the
        // sacred two's (Bit Perfect, Source Matching). TA1/TA2/TA3 of this test are otherwise unchanged; the Wide
        // single-route arm is proven in DsdRegimeRouterTest and ChosenMeasureWideClassifierTest.
        for (policy in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.SOURCE_MATCHING)) {
            val routed = DsdRegimeRouter.route(DsdRate.DSD256, policy, dac) as DsdRouteResult.Native
            assertSame("$policy keeps the first alternate", fb, routed.profile)
        }
        assertTrue(DsdRegimeRouter.route(DsdRate.DSD256, FidelityPolicy.WIDE, dac) is DsdRouteResult.PcmFallback)
        val creed = DsdRegimeRouter.route(DsdRate.DSD256, FidelityPolicy.MODULATED_DSD, dac) as DsdRouteResult.Native
        assertSame("the creed reads the advertised alternate", adv, creed.profile)

        val selection = RegimeClassifier.classify(
            profiles = TestProfiles.weaklingDac() + fb + adv,
            requestedSampleRateHz = 44_100,
            requestedChannelCount = 2,
            policy = FidelityPolicy.MODULATED_DSD,
            sourceFormat = SourceFormat(sampleRateHz = 44_100, channelCount = 2, sourceBitDepth = 24),
            codecClass = CodecClass.LOSSLESS,
            dacDsdProfile = dac,
            modulatedTargetRate = DsdRate.DSD256,
        )
        assertEquals(adv.alternateSetting, (selection as RegimeSelection.Selected).regime.alternateSetting)

        val router = ShapedBitSources.code(ShapedBitSources.source("engine/regime/DsdRegimeRouter.kt"))
        assertTrue(router.contains("val profile = dacProfile.nativeProfiles[dsdRate]"))
        assertEquals("only the creed's arm reads the creed lookup", 1, router.split("creedNativeProfile(").size - 1)
        assertTrue(router.contains("dacProfile.creedNativeProfile(dsdRate)"))
        val classifier = ShapedBitSources.code(ShapedBitSources.source("engine/regime/RegimeClassifier.kt"))
        assertTrue(classifier.contains("dacDsdProfile?.creedNativeProfile(target)"))
        assertFalse(classifier.contains("nativeProfiles"))
        val cap = ShapedBitSources.code(ShapedBitSources.source("engine/regime/ModulatedRateCap.kt"))
        assertTrue(cap.contains("?.creedNativeProfile(target)"))
        assertFalse(cap.contains("nativeProfiles["))
    }

    /**
     * TA1 (what tested): the PRODUCER link of the flag (seal fixup-2 H1; the consumer side is every test above, which
     *   hand-builds the flag). In `DescriptorScanner.assemble` (comments stripped): `ratesFromFallback` is declared
     *   `false` ONCE, per alternate (after the alternate's own `resolvedSelectorControls` state and before the UAC2
     *   branch), is assigned ONLY from `!rangeResult` - the result of this alternate's own `querySampleRateRange` call,
     *   immediately after the aggregate `clockRangeSucceeded` update - is assigned nowhere else (so the reliable-query
     *   skip branch, the UAC1 branch and an alternate with advertised rates all keep `false`), and is the value written
     *   to `sampleRatesFromFallback` when the profile is built. Inverting the assignment (`= rangeResult`) or writing
     *   the aggregate instead fails here.
     * TA2 (user-observable): A DAC whose clock-range query failed is the one whose rates are treated as guessed, and a
     *   DAC whose query succeeded is never treated so; the flag is true exactly when the Engine substituted the list.
     * TA3 (semantics): F-SL-4 (Regent 2026-10-25, "Offer advertised only"); the dispatcher and the scanner are not
     *   constructible on the JVM (USB types), so the producer is pinned at source (the tier of `ShapedBitPinsTest`);
     *   `DescriptorProfile.sampleRatesFromFallback` KDoc (the flag is set from the query's result, never from the list's
     *   content).
     */
    @Test
    fun `the scanner sets the fallback flag per alternate from its own range query result`() {
        val code = ShapedBitSources.code(ShapedBitSources.source("audio/DescriptorScanner.kt"))
        val declaration = code.indexOf("var ratesFromFallback = false")
        assertTrue("the flag is declared", declaration >= 0)
        assertEquals("declared once", 1, code.split("var ratesFromFallback = false").size - 1)
        assertTrue(
            "per alternate: after the alternate's own resolved state, before the UAC2 branch",
            code.indexOf("var resolvedSelectorControls") in 0 until declaration &&
                declaration < code.indexOf("val isUac2 = parseResult.audioSpecVersion >= UAC2_SPEC_VERSION"),
        )
        assertEquals("the only assignment is from the range result", 1, code.split("ratesFromFallback = !rangeResult").size - 1)
        assertEquals(
            "no other write to the flag (declaration + the one assignment)",
            2,
            code.split(Regex("""\bratesFromFallback\s*=(?!=)""")).size - 1,
        )
        val query = code.indexOf("val rangeResult = querySampleRateRange(")
        val aggregate = code.indexOf("if (rangeResult) clockRangeSucceeded = true")
        val assignment = code.indexOf("ratesFromFallback = !rangeResult")
        assertTrue("the assignment follows this alternate's own query and the aggregate update", query in 0 until aggregate && aggregate < assignment)
        assertEquals("the profile carries the flag", 1, code.split("sampleRatesFromFallback = ratesFromFallback,").size - 1)
    }
}
