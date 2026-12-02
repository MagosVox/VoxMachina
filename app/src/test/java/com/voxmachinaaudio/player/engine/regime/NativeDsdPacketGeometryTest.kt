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
import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.UsbIsoMath
import com.voxmachinaaudio.player.audio.UsbSpeedClass
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, native fixup gate A3-A4 (A5 struck by the Regent, F-AK): a native-DSD alternate is credited
 * and chosen on what its endpoint can actually carry. Two predicates and one record meet here and are pinned together because they share
 * one fact (the packet geometry of a native alternate):
 *  - A3: the widest packet a native rate needs must fit the endpoint (the admission filter's Stage 6,
 *    [UsbIsoMath.packetGeometryFits]) on BOTH native arms - the modulated creed's DAC leg
 *    ([modulatedRateDacRefusal]) and the DSD-FILE native arm of [RegimeClassifier] - and the scanner
 *    prefers a sibling RAW alternate that passes.
 *  - A4: the DSD rate a native alternate advertises is keyed by its slot width; only the 32-bit
 *    container the transport can send is credited.
 *  - F-AK: the Engine withholds an advertised capability ONLY on absolute certainty. The two certain causes
 *    (geometry, container) withhold and are RECORDED with their cause ([DsdCapabilityScanner.DacDsdProfile.withheldNativeRates]);
 *    a guess withholds nothing: DSD1024 is credited on the same evidence as DSD64-512, whether the rate list
 *    came from a read clock range or from the fallback probe list.
 *
 * Hand figures (high-speed, bInterval 1, 8000 packets/s, stereo, 4-byte slots = 8 bytes a frame):
 *  DSD512 packs to 705 600 Hz: ceil(705 600 / 8 000) = 89 frames = 712 bytes;
 *  DSD1024 packs to 1 411 200 Hz: ceil(1 411 200 / 8 000) = 177 frames = 1 416 bytes.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class NativeDsdPacketGeometryTest {

    private fun rawAlt(
        alt: Int,
        rates: Set<Int>,
        maxPacketSize: Int,
        subslotSize: Int = 4,
    ) = DescriptorProfile(
        interfaceNumber = 2, alternateSetting = alt, endpointAddress = 0x07,
        feedbackEndpointAddress = 0x87, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = subslotSize, bitResolution = subslotSize * 8,
        maxPacketSize = maxPacketSize, sampleRates = rates,
        formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA,
    )

    private fun dacWith(rate: DsdRate, profile: DescriptorProfile) = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = setOf(rate),
        nativeProfiles = mapOf(rate to profile),
    )

    private fun dsdSource(rate: DsdRate, channels: Int = 2) = SourceFormat(
        sampleRateHz = rate.bitRateHz.toInt(),
        channelCount = channels,
        sourceBitDepth = 1,
        encoding = SourceEncoding.DSD,
        dsdRateMultiplier = rate.multiplier,
    )

    // ---- the shared predicate ----

    /**
     * TA1 (what tested): [UsbIsoMath.packetGeometryFits] at the boundary: 712 bytes (DSD512 stereo) fits a
     *   712-byte endpoint and not a 711-byte one; a bInterval outside 1..16 never fits; the fractional-rate
     *   ceiling is what is checked (89 frames, not 88.2).
     * TA2 (user-observable): a rate an endpoint cannot carry is refused, and a rate it can carry just fits.
     * TA3 (semantics): the admission filter's Stage 6 ("largest possible packet must fit in maxPacketSize");
     *   USB 2.0 section 5.6.3 (isochronous bandwidth per microframe).
     */
    @Test
    fun `packet geometry fits at the byte and not one byte below`() {
        assertTrue(UsbIsoMath.packetGeometryFits(rawAlt(3, setOf(705_600), 712), 705_600, 2))
        assertFalse(UsbIsoMath.packetGeometryFits(rawAlt(3, setOf(705_600), 711), 705_600, 2))
        assertFalse(UsbIsoMath.packetGeometryFits(rawAlt(3, setOf(705_600), 712).copy(endpointInterval = 0), 705_600, 2))
        assertFalse(UsbIsoMath.packetGeometryFits(rawAlt(3, setOf(705_600), 712).copy(endpointInterval = 17), 705_600, 2))
    }

    /**
     * TA1 (what tested): at bInterval 14, 15 and 16 on a high-speed and a super-speed alternate the packet rate
     *   floors to 0 (8000 / 2^13 ...), and [UsbIsoMath.packetGeometryFits] returns false instead of throwing;
     *   bInterval 13 (1 packet a second... 8000 / 4096 = 1) still answers on its arithmetic. Through the
     *   shared predicate: [DsdCapabilityScanner.scan] over such an alternate does not throw and credits nothing,
     *   and [RegimeClassifier.classify] of a PCM request over it is Rejected with PACKET_GEOMETRY_EXCEEDED and its
     *   selection log names the alternate's exclusion as PACKET_GEOMETRY_EXCEEDED (the exclusion-reason mirror
     *   routes through the predicate; it no longer computes the packet rate itself).
     * TA2 (user-observable): a DAC whose descriptor carries an out-of-spec interval is refused by name; it does not
     *   make the whole device scan fail, which would leave the listener with no output at all.
     * TA3 (semantics): the finding "packetGeometryFits throws for HS/SS bInterval 14-16" (native fixup gate, item 9);
     *   USB 2.0 section 9.6.6 (bInterval is 1..16 and the service interval is 2^(bInterval-1) microframes, so the
     *   packet rate of a high-speed endpoint is 8000 / 2^(bInterval-1) per second, which is below one for 14..16).
     */
    @Test
    fun `an out of range packet rate answers false and never throws`() {
        for (speed in listOf(UsbSpeedClass.HIGH, UsbSpeedClass.SUPER)) {
            for (interval in 14..16) {
                val alt = rawAlt(3, setOf(705_600), 4096).copy(endpointInterval = interval, usbSpeedClass = speed)
                assertFalse("$speed bInterval $interval", UsbIsoMath.packetGeometryFits(alt, 705_600, 2))
                assertFalse("$speed bInterval $interval, PCM", UsbIsoMath.packetGeometryFits(alt, 48_000, 2))
                assertTrue(DsdRate.DSD512 !in DsdCapabilityScanner.scan(listOf(alt)).nativeDsdRates)
            }
        }
        // bInterval 13 at high speed is 8000 / 4096 = 1 packet a second: an arithmetic answer, not a refusal by range.
        val thirteen = rawAlt(3, setOf(48_000), 1_000_000).copy(endpointInterval = 13)
        assertTrue(UsbIsoMath.packetGeometryFits(thirteen, 48_000, 2))

        val bad = pcmAltForInterval(15)
        val rejected = RegimeClassifier.classify(listOf(bad), requestedSampleRateHz = 48_000, requestedChannelCount = 2)
        assertTrue(rejected is RegimeSelection.Rejected)
        rejected as RegimeSelection.Rejected
        assertEquals(TrackRejectionReason.PACKET_GEOMETRY_EXCEEDED, rejected.reason)
        assertTrue(rejected.selectionLog.toString(), rejected.selectionLog.any { it.contains("excluded (PACKET_GEOMETRY_EXCEEDED)") })
    }

    private fun pcmAltForInterval(interval: Int) = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
        feedbackEndpointAddress = 0, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 4, bitResolution = 32,
        maxPacketSize = 4096, sampleRates = setOf(48_000),
        endpointInterval = interval,
    )

    // ---- A3: the modulated creed's DAC leg ----

    /**
     * TA1 (what tested): [modulatedRateDacRefusal] refuses DSD512 with MODULATED_DSD_NO_NATIVE_ALT when the
     *   only native alternate's endpoint is 711 bytes (one under the 712 needed) and admits it at 712; the
     *   dropdown source [modulatedDacAdmissibleRates] lists the rate only at 712.
     * TA2 (user-observable): the rate picker does not offer a rate whose alternate cannot carry it, and a
     *   track is refused by name instead of being sent in clamped, short packets.
     * TA3 (semantics): A3 (the single predicate the picker and the classifier share); Stage 6 of the
     *   admission filter; ruling F-W (what the DAC cannot take is hidden).
     */
    @Test
    fun `the modulated DAC leg refuses a native alternate whose endpoint cannot carry the rate`() {
        val tooSmall = dacWith(DsdRate.DSD512, rawAlt(3, setOf(705_600), 711))
        val exact = dacWith(DsdRate.DSD512, rawAlt(3, setOf(705_600), 712))
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, modulatedRateDacRefusal(tooSmall, DsdRate.DSD512))
        assertNull(modulatedRateDacRefusal(exact, DsdRate.DSD512))
        assertTrue(modulatedDacAdmissibleRates(tooSmall).isEmpty())
        assertEquals(listOf(DsdRate.DSD512), modulatedDacAdmissibleRates(exact))
    }

    /**
     * TA1 (what tested): the classifier's modulated PCM arm, which asks [modulatedRateRefusal] (hence the DAC
     *   leg), refuses a 44 100 Hz source at DSD512 on the 711-byte alternate with
     *   MODULATED_DSD_NO_NATIVE_ALT and selects the 712-byte one.
     * TA2 (user-observable): a PCM track under the creed on such a DAC gets the named refusal, never a
     *   clamped stream.
     * TA3 (semantics): A3 on the classifier's modulated arm; the picker and the classifier cannot disagree.
     */
    @Test
    fun `the classifier's modulated arm refuses on the same geometry`() {
        val source = SourceFormat(sampleRateHz = 44_100, channelCount = 2, sourceBitDepth = 24)
        fun classify(maxPacket: Int): RegimeSelection {
            val profile = rawAlt(3, setOf(705_600), maxPacket)
            return RegimeClassifier.classify(
                profiles = listOf(profile),
                requestedSampleRateHz = 44_100,
                requestedChannelCount = 2,
                policy = FidelityPolicy.MODULATED_DSD,
                sourceFormat = source,
                codecClass = CodecClass.LOSSLESS,
                dacDsdProfile = dacWith(DsdRate.DSD512, profile),
                modulatedTargetRate = DsdRate.DSD512,
            )
        }
        val refused = classify(711)
        assertTrue(refused is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.MODULATED_DSD_NO_NATIVE_ALT, (refused as RegimeSelection.Rejected).reason)
        assertTrue(classify(712) is RegimeSelection.Selected)
    }

    // ---- A3: the native-file arm ----

    /**
     * TA1 (what tested): [RegimeClassifier.classify] of a DSD512 FILE on a DAC whose native alternate carries
     *   a 711-byte endpoint returns Rejected with PACKET_GEOMETRY_EXCEEDED (the existing typed Stage 6 reason),
     *   and on a 712-byte endpoint returns Selected with DSD_RAW at the 705 600 Hz packed rate; the same holds
     *   under BIT_PERFECT and SOURCE_MATCHING.
     * TA2 (user-observable): a DSD file the DAC's alternate cannot carry is refused by name instead of being
     *   played in clamped packets at the wrong rate.
     * TA3 (semantics): A3 on the native-file arm (no new reason; PACKET_GEOMETRY_EXCEEDED reused); Stage 6;
     *   `Doctrine/charter.md` fidelity truth.
     */
    @Test
    fun `the native file arm refuses a geometry the endpoint cannot carry with the existing typed reason`() {
        for (policy in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.SOURCE_MATCHING)) {
            fun classify(maxPacket: Int): RegimeSelection {
                val profile = rawAlt(3, setOf(705_600), maxPacket)
                return RegimeClassifier.classify(
                    profiles = listOf(profile),
                    requestedSampleRateHz = DsdRate.DSD512.bitRateHz.toInt(),
                    requestedChannelCount = 2,
                    policy = policy,
                    sourceFormat = dsdSource(DsdRate.DSD512),
                    dacDsdProfile = dacWith(DsdRate.DSD512, profile),
                )
            }
            val refused = classify(711)
            assertTrue("$policy", refused is RegimeSelection.Rejected)
            assertEquals("$policy", TrackRejectionReason.PACKET_GEOMETRY_EXCEEDED, (refused as RegimeSelection.Rejected).reason)
            val selected = classify(712)
            assertTrue("$policy", selected is RegimeSelection.Selected)
            selected as RegimeSelection.Selected
            assertEquals("$policy", PayloadFormat.DSD_RAW, selected.regime.payloadFormat)
            assertEquals("$policy", 705_600, selected.regime.sampleRateHz)
        }
    }

    // ---- A3: the scanner's alternate choice ----

    /**
     * TA1 (what tested): with two RAW alternates both carrying 705 600 Hz, [DsdCapabilityScanner.scan] credits
     *   the FIRST when it passes geometry, the SECOND when the first does not and the second does, and NOTHING
     *   when neither does (the rate is then absent from nativeDsdRates and nativeProfiles).
     * TA2 (user-observable): a DAC that offers a small and a large alternate at the same rate plays on the
     *   one that can carry it, instead of being refused or clamped on the first it listed.
     * TA3 (semantics): A3 (prefer a sibling RAW alternate that passes geometry over the first alternate
     *   carrying the rate).
     */
    @Test
    fun `the scanner prefers a sibling RAW alternate that passes geometry`() {
        val small = rawAlt(2, setOf(705_600), 511)
        val large = rawAlt(3, setOf(705_600), 1024)
        val firstFits = rawAlt(2, setOf(705_600), 1024)
        val alsoFits = rawAlt(3, setOf(705_600), 2048)
        val alsoSmall = rawAlt(3, setOf(705_600), 400)

        assertSame(large, DsdCapabilityScanner.scan(listOf(small, large)).nativeProfiles[DsdRate.DSD512])
        assertSame(firstFits, DsdCapabilityScanner.scan(listOf(firstFits, alsoFits)).nativeProfiles[DsdRate.DSD512])
        val neither = DsdCapabilityScanner.scan(listOf(small, alsoSmall))
        assertTrue(DsdRate.DSD512 !in neither.nativeDsdRates)
        assertNull(neither.nativeProfiles[DsdRate.DSD512])
    }

    // ---- A3 (cascade ruling): a rate no alternate can carry is a rate the DAC does not have ----

    private fun pcmAlt(rates: Set<Int>) = DescriptorProfile(
        interfaceNumber = 1, alternateSetting = 1, endpointAddress = 0x01,
        feedbackEndpointAddress = 0x81, feedbackMaxPacketSize = 4, syncType = SyncType.ASYNCHRONOUS,
        channelCount = 2, subslotSize = 3, bitResolution = 24, maxPacketSize = 2048,
        sampleRates = rates, endpointInterval = 1,
    )

    private fun classifyFile(policy: FidelityPolicy, profiles: List<DescriptorProfile>): RegimeSelection =
        RegimeClassifier.classify(
            profiles = profiles,
            requestedSampleRateHz = DsdRate.DSD512.bitRateHz.toInt(),
            requestedChannelCount = 2,
            policy = policy,
            sourceFormat = dsdSource(DsdRate.DSD512),
            dacDsdProfile = DsdCapabilityScanner.scan(profiles),
        )

    /**
     * TA1 (what tested): a DAC whose only RAW alternate carries DSD512 in a 711-byte endpoint (one under the 712
     *   needed) has an EMPTY nativeDsdRates and nativeProfiles after the scan; a DAC whose every native rate
     *   fails geometry (DSD512 at 711 and DSD256 at 351 against 352 needed) is empty likewise; one rate that
     *   passes (DSD256 at 352) is credited while the failing one is not.
     * TA2 (user-observable): a rate the DAC's endpoint cannot carry is never offered, so the rate picker hides
     *   it and the creed-witness trigger does not count it.
     * TA3 (semantics): Senioris ruling (cascade, one place: credit a native rate only through an alternate
     *   that passes stereo geometry); Stage 6 of the admission filter; ruling F-W (hidden, not greyed).
     */
    @Test
    fun `a DAC whose every native rate fails geometry has no native rates`() {
        val only512 = DsdCapabilityScanner.scan(listOf(rawAlt(3, setOf(705_600), 711)))
        assertTrue(only512.nativeDsdRates.isEmpty())
        assertTrue(only512.nativeProfiles.isEmpty())

        val bothFail = DsdCapabilityScanner.scan(listOf(rawAlt(3, setOf(705_600, 352_800), 351)))
        assertTrue(bothFail.nativeDsdRates.isEmpty())

        // DSD256 packs to 352 800 Hz: ceil(352 800 / 8 000) = 45 frames = 360 bytes; 352 fails, 360 passes.
        assertTrue(DsdCapabilityScanner.scan(listOf(rawAlt(3, setOf(352_800), 352))).nativeDsdRates.isEmpty())
        val mixed = DsdCapabilityScanner.scan(listOf(rawAlt(3, setOf(705_600, 352_800), 360)))
        assertEquals(setOf(DsdRate.DSD256), mixed.nativeDsdRates)
        assertTrue(modulatedDacAdmissibleRates(mixed).contains(DsdRate.DSD256))
        assertTrue(DsdRate.DSD512 !in modulatedDacAdmissibleRates(mixed))
    }

    /**
     * TA1 (what tested): under SOURCE_MATCHING, a DSD512 file on a DAC whose only native alternate fails geometry
     *   (711 bytes) is classified exactly as on the same DAC without that native alternate: the same
     *   Selected/Rejected kind, payload format, sample rate and alternate (here the PCM alternate that carries
     *   the DoP carrier, 1 411 200 Hz), never a PACKET_GEOMETRY_EXCEEDED refusal and never a native regime.
     * TA2 (user-observable): a DSD file the DAC's native alternate cannot carry plays by the fallback the DAC
     *   does have, as it would on a DAC that never offered the native alternate.
     * TA3 (semantics): Senioris ruling (a native alternate that cannot carry a rate is, for every reader, a DAC
     *   without that native rate); the existing cascade of DsdRegimeRouter.
     */
    @Test
    fun `source matching takes the no-native path when the native alternate fails geometry`() {
        val failing = rawAlt(3, setOf(705_600), 711)
        val pcm = pcmAlt(setOf(44_100, 1_411_200))
        val withFailingNative = classifyFile(FidelityPolicy.SOURCE_MATCHING, listOf(pcm, failing))
        val withoutNative = classifyFile(FidelityPolicy.SOURCE_MATCHING, listOf(pcm))
        assertTrue(withoutNative is RegimeSelection.Selected)
        withoutNative as RegimeSelection.Selected
        assertEquals(PayloadFormat.DOP_24, withoutNative.regime.payloadFormat)
        assertTrue(withFailingNative is RegimeSelection.Selected)
        withFailingNative as RegimeSelection.Selected
        assertEquals(withoutNative.regime.payloadFormat, withFailingNative.regime.payloadFormat)
        assertEquals(withoutNative.regime.sampleRateHz, withFailingNative.regime.sampleRateHz)
        assertEquals(withoutNative.regime.alternateSetting, withFailingNative.regime.alternateSetting)
    }

    /**
     * TA1 (what tested): under BIT_PERFECT, a DSD512 file on a DAC whose only native alternate fails geometry
     *   gets the same typed refusal as on a DAC without a native alternate (NO_NATIVE_DSD), not
     *   PACKET_GEOMETRY_EXCEEDED; with a passing alternate (712) it is Selected natively.
     * TA2 (user-observable): the listener is told the DAC has no native DSD for this rate, which is true of an
     *   alternate that cannot carry it, under the policy that forbids every fallback.
     * TA3 (semantics): Senioris ruling (same outcome as a no-native DAC); `Doctrine/charter.md` fidelity truth.
     */
    @Test
    fun `bit perfect gives the no-native refusal when the native alternate fails geometry`() {
        val pcm = pcmAlt(setOf(44_100, 1_411_200))
        val failing = classifyFile(FidelityPolicy.BIT_PERFECT, listOf(pcm, rawAlt(3, setOf(705_600), 711)))
        val none = classifyFile(FidelityPolicy.BIT_PERFECT, listOf(pcm))
        assertTrue(none is RegimeSelection.Rejected)
        assertTrue(failing is RegimeSelection.Rejected)
        assertEquals((none as RegimeSelection.Rejected).reason, (failing as RegimeSelection.Rejected).reason)
        assertEquals(TrackRejectionReason.NO_NATIVE_DSD, failing.reason)
        assertTrue(classifyFile(FidelityPolicy.BIT_PERFECT, listOf(pcm, rawAlt(3, setOf(705_600), 712))) is RegimeSelection.Selected)
    }

    // ---- A4: slot width ----

    /**
     * TA1 (what tested): a 16-bit-container RAW alternate advertising 1 411 200 Hz (DSD512 in 2-byte slots) is
     *   NOT credited DSD1024 (nor anything: only the 32-bit container is credited) and the rate it MEANS in
     *   that container (DSD512) is recorded as withheld with cause CONTAINER; a 32-bit alternate
     *   advertising 1 411 200 Hz IS credited DSD1024; a 32-bit alternate at 705 600 is still DSD512 (the
     *   existing crediting at four-byte slots is unchanged, and records nothing as withheld).
     * TA2 (user-observable): a DAC whose 16-bit DSD container cannot carry DSD1024 is not offered DSD1024, and
     *   the record says it was the container, not the DAC's rate list.
     * TA3 (semantics): A4 (the DSD rate is keyed by slot width: bit rate = packed rate x 8 x slot bytes);
     *   `NativeUsbByteSink` requires 4-byte slots for DSD_RAW.
     */
    @Test
    fun `a 16-bit container is not credited a rate its slot width does not mean`() {
        val sixteenBit = rawAlt(2, setOf(1_411_200), 4096, subslotSize = 2)
        val thirtyTwoBit = rawAlt(3, setOf(1_411_200), 4096, subslotSize = 4)
        val dsd512 = rawAlt(4, setOf(705_600), 4096, subslotSize = 4)

        val a = DsdCapabilityScanner.scan(listOf(sixteenBit))
        assertTrue(a.nativeDsdRates.isEmpty())
        assertTrue(a.nativeProfiles.isEmpty())
        assertEquals(mapOf(DsdRate.DSD512 to DsdCapabilityScanner.WithheldCause.CONTAINER), a.withheldNativeRates)
        assertTrue(a.advertisesOnlyUnsendableNativeDsd)

        val b = DsdCapabilityScanner.scan(listOf(thirtyTwoBit))
        assertEquals(setOf(DsdRate.DSD1024), b.nativeDsdRates)
        assertTrue(b.withheldNativeRates.isEmpty())
        assertFalse(b.advertisesOnlyUnsendableNativeDsd)

        val c = DsdCapabilityScanner.scan(listOf(dsd512))
        assertEquals(setOf(DsdRate.DSD512), c.nativeDsdRates)
        assertTrue(c.withheldNativeRates.isEmpty())

        // The mapping itself, both directions, at both widths.
        assertEquals(DsdRate.DSD1024, DsdCapabilityScanner.nativeDsdRateOf(1_411_200, 4))
        assertEquals(DsdRate.DSD512, DsdCapabilityScanner.nativeDsdRateOf(1_411_200, 2))
        assertEquals(1_411_200, DsdCapabilityScanner.packedRateHz(DsdRate.DSD1024, 4))
        assertEquals(1_411_200, DsdCapabilityScanner.packedRateHz(DsdRate.DSD512, 2))
    }

    // ---- F-AK: whatever the DAC advertises is respected, withheld only on certainty ----

    /**
     * TA1 (what tested): a RAW alternate whose rates are the fallback probe list (the clock range was not read)
     *   is credited DSD64, DSD128, DSD256, DSD512 AND DSD1024 on the same evidence, when the 32-bit container
     *   and the geometry hold; nothing is withheld. (A5, the DSD1024-only-on-a-read-range gate, was REMOVED by
     *   the Regent's ruling: it withheld on a guess.)
     * TA2 (user-observable): a DAC that advertises DSD1024 is offered DSD1024; the Engine does not second-guess
     *   its rate list, only what arithmetic or the sink proves it cannot send.
     * TA3 (semantics): F-AK, Regent 2026-10-24 ("Only absolute certainty. Otherwise, whatever it advertises, we
     *   respect."); `Doctrine/charter.md` fidelity truth. Mutation ma5 (the gate restored) is retired.
     */
    @Test
    fun `a fallback probe list credits DSD1024 like any other advertised rate`() {
        val fallback = rawAlt(3, UsbIsoMath.FALLBACK_PROBE_RATES.toSet(), 4096)
        val scanned = DsdCapabilityScanner.scan(listOf(fallback))
        assertEquals(
            setOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512, DsdRate.DSD1024),
            scanned.nativeDsdRates,
        )
        assertSame(fallback, scanned.nativeProfiles[DsdRate.DSD1024])
        assertTrue(scanned.withheldNativeRates.isEmpty())
    }

    /**
     * TA1 (what tested): every advertised native rate the scanner does not credit is recorded with its certain
     *   cause: a 32-bit alternate whose endpoint is 711 bytes (one under DSD512's 712) withholds DSD512 with
     *   GEOMETRY; a sibling alternate that passes removes the record (the rate is credited); an alternate in
     *   a 16-bit container withholds the rate it means there with CONTAINER; when one rate is advertised in
     *   both a 16-bit container and a too-small 32-bit one, GEOMETRY (the more specific cause) is recorded; a DAC
     *   with no native alternate records nothing. `advertisesOnlyUnsendableNativeDsd` is true exactly when
     *   nothing is credited and every withheld rate is CONTAINER.
     * TA2 (user-observable): the diagnostics export and the selection log can say WHY an advertised rate is not
     *   offered, instead of leaving a silent gap that reads as a missing capability.
     * TA3 (semantics): F-AK (the withheld causes are exactly GEOMETRY and CONTAINER); Ergonomicus P1 (a withheld
     *   rate left no cause). Mutation mf5 (the record dropped: an empty map) -> this test fails.
     */
    @Test
    fun `every withheld advertised rate is recorded with its certain cause`() {
        val tooSmall = rawAlt(3, setOf(705_600), 711)
        val geometry = DsdCapabilityScanner.scan(listOf(tooSmall))
        assertTrue(geometry.nativeDsdRates.isEmpty())
        assertEquals(mapOf(DsdRate.DSD512 to DsdCapabilityScanner.WithheldCause.GEOMETRY), geometry.withheldNativeRates)
        assertFalse(geometry.advertisesOnlyUnsendableNativeDsd)

        val rescued = DsdCapabilityScanner.scan(listOf(tooSmall, rawAlt(4, setOf(705_600), 712)))
        assertEquals(setOf(DsdRate.DSD512), rescued.nativeDsdRates)
        assertTrue(rescued.withheldNativeRates.isEmpty())

        val sixteen = rawAlt(2, setOf(705_600), 4096, subslotSize = 2)  // DSD256 in 2-byte slots
        val container = DsdCapabilityScanner.scan(listOf(sixteen))
        assertEquals(mapOf(DsdRate.DSD256 to DsdCapabilityScanner.WithheldCause.CONTAINER), container.withheldNativeRates)
        assertTrue(container.advertisesOnlyUnsendableNativeDsd)

        val sixteenFirst = DsdCapabilityScanner.scan(listOf(rawAlt(2, setOf(705_600), 4096, subslotSize = 2), tooSmall))
        assertEquals(DsdCapabilityScanner.WithheldCause.GEOMETRY, sixteenFirst.withheldNativeRates[DsdRate.DSD512])
        assertEquals(DsdCapabilityScanner.WithheldCause.CONTAINER, sixteenFirst.withheldNativeRates[DsdRate.DSD256])
        assertFalse(sixteenFirst.advertisesOnlyUnsendableNativeDsd)

        val none = DsdCapabilityScanner.scan(listOf(pcmAlt(setOf(44_100, 48_000))))
        assertTrue(none.withheldNativeRates.isEmpty())
        assertFalse(none.advertisesOnlyUnsendableNativeDsd)
    }
}
