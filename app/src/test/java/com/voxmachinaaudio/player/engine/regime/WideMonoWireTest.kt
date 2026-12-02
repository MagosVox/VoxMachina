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
import com.voxmachinaaudio.player.audio.device.DeviceQuirkProfile
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Chosen Measure Campaign I, G1 fold 3 (Regent G-4, "Mix to mono instead"): Wide's one wire is MONO on a DAC with no
 * stereo alternate. T12 pins [wideWireChannelCount], the one predicate; T13 drives the real [RegimeClassifier.classify]
 * (the entry point the bridge, the dispatcher and the connection manager call) through to the selected wire. Plain JVM.
 * Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class WideMonoWireTest {

    private val stereo24 = TestProfiles.alt2S24().copy(alternateSetting = 2, channelCount = 2, sampleRates = setOf(44_100, 48_000))
    private val mono24 = TestProfiles.alt2S24().copy(alternateSetting = 7, channelCount = 1, sampleRates = setOf(44_100, 48_000))
    private val monoOnlyDac = listOf(mono24)

    private fun wire(
        profiles: List<DescriptorProfile>,
        rate: Int = 48_000,
        quirk: DeviceQuirkProfile = DeviceQuirkRegistry.DEFAULT,
    ) = wideWireChannelCount(allProfiles = profiles, rateHz = rate, quirkProfile = quirk)

    /**
     * TA1 (what tested): [wideWireChannelCount] (fold 4, Regent G-5 "Per DAC": keyed to the DAC's FULL profile list, never
     *   to the rate or the quirk) over: a stereo plus mono DAC (2), a stereo-only DAC (2), a mono-only DAC (1), a
     *   stereo-plus-mono DAC at a rate neither carries (2), a DAC whose only alternate declares channelCount 0 (the
     *   unspecified convention; 2), a DAC whose stereo alternate lacks the rate while a mono alternate carries it (NOW 2:
     *   a stereo alternate exists, so the classifier refuses the rate), the same with the stereo alternate blacklisted by
     *   the quirk (2), a mono-only DAC whose mono alternate is blacklisted or lacks the rate (2, the typed refusal still
     *   fires), and an empty list (2).
     * TA2 (user-observable): a DAC with any stereo path always plays Wide in stereo at every rate; only a DAC that can
     *   carry nothing but mono plays Wide as mono; a DAC that can carry neither is still refused by name rather than
     *   guessed at. A stereo-capable DAC is never silently turned to mono because one rate lacks a stereo alternate.
     * TA3 (semantics): Chosen Measure G-5 "Per DAC" (supersedes fold 3's per-rate keying of G-4) and G-1 (stereo
     *   otherwise); the one predicate shared by the classifier and the later picker.
     */
    @Test
    fun `T12 the wire is stereo for any DAC with a stereo alternate and mono only where no stereo alternate exists`() {
        assertEquals(2, wire(listOf(stereo24, mono24)))
        assertEquals(2, wire(listOf(stereo24)))
        assertEquals(1, wire(monoOnlyDac))
        assertEquals("neither viable at the rate", 2, wire(listOf(stereo24, mono24), rate = 96_000))
        assertEquals("unspecified-0 counts as stereo", 2, wire(listOf(mono24.copy(channelCount = 0))))
        val stereoLacksRate = stereo24.copy(sampleRates = setOf(44_100))
        assertEquals("rate-excluded stereo, viable mono: stereo wire (G-5)", 2, wire(listOf(stereoLacksRate, mono24)))
        val quirk = DeviceQuirkRegistry.DEFAULT.copy(blacklistedAlternateSettings = setOf(stereo24.alternateSetting))
        assertEquals("quirk-excluded stereo, viable mono: stereo wire (G-5)", 2, wire(listOf(stereo24, mono24), quirk = quirk))
        val monoQuirk = DeviceQuirkRegistry.DEFAULT.copy(blacklistedAlternateSettings = setOf(mono24.alternateSetting))
        assertEquals("mono-only, mono blacklisted: stays 2 so the typed refusal fires", 2, wire(monoOnlyDac, quirk = monoQuirk))
        assertEquals("mono-only, rate not carried: stays 2", 2, wire(monoOnlyDac, rate = 96_000))
        assertEquals(2, wire(emptyList()))
    }

    private val noDsd = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = emptySet(), nativeProfiles = emptyMap(), dopCapableRates = emptySet(), dopProfiles = emptyMap(),
    )

    private fun pcm(ch: Int) = SourceFormat(48_000, ch, 24)
    private fun dsd(ch: Int) = SourceFormat(
        sampleRateHz = DsdRate.DSD64.bitRateHz.toInt(), channelCount = ch, sourceBitDepth = 1,
        encoding = SourceEncoding.DSD, dsdRateMultiplier = DsdRate.DSD64.multiplier,
    )

    private fun classify(profiles: List<DescriptorProfile>, source: SourceFormat?, policy: FidelityPolicy = FidelityPolicy.WIDE) =
        RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = 48_000, scanBaselineRateHz = 48_000,
            requestedChannelCount = source?.channelCount ?: 2, policy = policy, sourceFormat = source,
            codecClass = CodecClass.LOSSLESS, dacDsdProfile = noDsd,
        )

    private fun selected(r: RegimeSelection): RegimeSelection.Selected {
        assertTrue(r.selectionLog.joinToString("\n"), r is RegimeSelection.Selected)
        return r as RegimeSelection.Selected
    }

    /**
     * TA1 (what tested): [RegimeClassifier.classify] under runtime WIDE (scan baseline supplied) on a mono-only DAC for a
     *   1-, 2-, 3- and 6-channel PCM source and a 2- and 6-channel DSD64 source and a null source; asserts every result is
     *   Selected at ONE channel, with the SAME regime and stream spec as the 1-channel source's; the log of a 6-channel
     *   source says "Wide: wire 1 channels"; a 4-channel and an 8-channel PCM and DSD source are Rejected
     *   WIDE_NO_STEREO_MIXDOWN (not NO_CHANNEL_MATCH).
     * TA2 (user-observable): on a mono-only DAC a Wide listener's every track (stereo, surround, DSD) is played as one mono
     *   format with no DAC re-clock between tracks, and a layout that cannot be folded is skipped by name.
     * TA3 (semantics): Chosen Measure G-4 and CI-2 (one pair for every source) with G-1's 4ch/8ch refusal unchanged.
     */
    @Test
    fun `T13 on a mono-only DAC every foldable source reaches the same mono regime and 4ch and 8ch are refused`() {
        val base = selected(classify(monoOnlyDac, pcm(1)))
        assertEquals(1, base.streamSpec.channelCount)
        assertEquals(1, base.regime.channelCount)
        for (source in listOf(pcm(2), pcm(3), pcm(6), dsd(2), dsd(6), null)) {
            val s = selected(classify(monoOnlyDac, source))
            assertEquals("$source regime", base.regime, s.regime)
            assertEquals("$source spec", base.streamSpec, s.streamSpec)
            assertEquals(FidelityPolicy.WIDE, s.policy)
        }
        assertTrue(selected(classify(monoOnlyDac, pcm(6))).selectionLog.any { it.contains("Wide: wire 1 channels") })
        for (ch in listOf(4, 8)) for (source in listOf(pcm(ch), dsd(ch))) {
            val r = classify(monoOnlyDac, source)
            assertTrue("${ch}ch ${source.encoding}: ${r.selectionLog}", r is RegimeSelection.Rejected)
            assertEquals(TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN, (r as RegimeSelection.Rejected).reason)
        }
    }

    /**
     * TA1 (what tested): the same classify calls on a stereo-plus-mono DAC and a stereo-only DAC under WIDE: every source
     *   count 1/2/3/6 (PCM) and 2/6 (DSD) selects 2 channels on the stereo alternate, one regime; the probe-shaped call (no
     *   scan baseline) on a mono-only DAC with a mono request keeps its pre-existing mono selection and with a stereo
     *   request keeps its pre-existing NO_CHANNEL_MATCH; SOURCE_MATCHING on a mono-only DAC with a stereo source is still
     *   NO_CHANNEL_MATCH (the mono wire is Wide's alone).
     * TA2 (user-observable): nothing changes for a listener whose DAC has a stereo path, and the mono wire is never offered
     *   to Source Matching or Bit Perfect listeners or to the scan.
     * TA3 (semantics): Chosen Measure CI-4 (the probe unchanged), CI-8 (other postures unchanged) and fold 2 (stereo wire).
     */
    @Test
    fun `T13 a stereo DAC is unchanged and the probe and other postures never see the mono wire`() {
        for (dac in listOf(listOf(stereo24, mono24), listOf(stereo24))) {
            val base = selected(classify(dac, pcm(2)))
            assertEquals(2, base.streamSpec.channelCount)
            assertEquals(stereo24.alternateSetting, base.regime.alternateSetting)
            for (source in listOf(pcm(1), pcm(3), pcm(6), dsd(2), dsd(6))) {
                val s = selected(classify(dac, source))
                assertEquals("$source regime", base.regime, s.regime)
                assertEquals("$source spec", base.streamSpec, s.streamSpec)
            }
        }
        val probeMono = selected(
            RegimeClassifier.classify(
                profiles = monoOnlyDac, requestedSampleRateHz = 48_000, requestedChannelCount = 1, policy = FidelityPolicy.WIDE,
            ),
        )
        assertEquals(1, probeMono.streamSpec.channelCount)
        val probeStereo = RegimeClassifier.classify(
            profiles = monoOnlyDac, requestedSampleRateHz = 48_000, requestedChannelCount = 2, policy = FidelityPolicy.WIDE,
        )
        assertEquals(TrackRejectionReason.NO_CHANNEL_MATCH, (probeStereo as RegimeSelection.Rejected).reason)
        val sm = classify(monoOnlyDac, pcm(2), FidelityPolicy.SOURCE_MATCHING)
        assertEquals(TrackRejectionReason.NO_CHANNEL_MATCH, (sm as RegimeSelection.Rejected).reason)
    }

    private val stereoLow = TestProfiles.alt2S24().copy(alternateSetting = 2, channelCount = 2, sampleRates = setOf(44_100, 48_000, 96_000))
    private val mono192 = TestProfiles.alt2S24().copy(alternateSetting = 7, channelCount = 1, sampleRates = setOf(192_000))

    private fun classifyAt(
        profiles: List<DescriptorProfile>,
        rate: Int,
        source: SourceFormat,
        target: com.voxmachinaaudio.player.common.WideOutputTarget = com.voxmachinaaudio.player.common.WideOutputTarget.AUTO,
    ) = RegimeClassifier.classify(
        profiles = profiles, requestedSampleRateHz = rate, scanBaselineRateHz = rate,
        requestedChannelCount = source.channelCount, policy = FidelityPolicy.WIDE, sourceFormat = source,
        codecClass = CodecClass.LOSSLESS, dacDsdProfile = noDsd, wideOutputTarget = target,
    )

    /**
     * TA1 (what tested): fold 4 T18 (Regent G-5). A DAC with a stereo alternate at 44.1/48/96 kHz and a MONO alternate
     *   carrying ONLY 192 kHz, asked for the 192 kHz pair with a stereo 192 kHz source: [wideWireChannelCount] is 2 (not
     *   1), and the real [RegimeClassifier.classify] returns Rejected, never Selected at one channel; the rejection's
     *   typed reason is pinned to WIDE_OUTPUT_TARGET_CONFLICT (G2: the runtime Wide remap of the admission's NO_CHANNEL_MATCH, reached naturally: no stereo alternate
     *   carries 192 kHz). The same DAC at 48 kHz selects the stereo alternate at 2 channels; a mono-only DAC (the mono
     *   alternate alone) at 192 kHz selects 1 channel on that alternate.
     * TA2 (user-observable): a Wide listener whose DAC is stereo up to 96 kHz and has a mono-only 192 kHz mode who pins
     *   192 kHz gets the track skipped by name, never a stereo album silently played as mono at 192 kHz; on a DAC that is
     *   mono at every rate, the mono wire plays.
     * TA3 (semantics): Chosen Measure G-5 "Per DAC" (a Wide rate only the mono alternate carries is refused typed on a DAC
     *   with a stereo alternate) and the never-hide-truth rule (no silent channel-shape change the DAC's own stereo
     *   support forbids).
     */
    @Test
    fun `T18 a Wide rate only a mono alternate carries is refused typed on a DAC that has a stereo alternate`() {
        val dac = listOf(stereoLow, mono192)
        assertEquals(2, wire(dac, rate = 192_000))
        val refused = classifyAt(dac, 192_000, SourceFormat(192_000, 2, 24))
        assertTrue("never Selected: ${refused.selectionLog}", refused is RegimeSelection.Rejected)
        assertEquals(
            refused.selectionLog.joinToString("\n"),
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, (refused as RegimeSelection.Rejected).reason,
        )
        val ok = selected(classifyAt(dac, 48_000, SourceFormat(48_000, 2, 24)))
        assertEquals(2, ok.streamSpec.channelCount)
        assertEquals(stereoLow.alternateSetting, ok.regime.alternateSetting)

        val monoOnly = selected(classifyAt(listOf(mono192), 192_000, SourceFormat(192_000, 2, 24)))
        assertEquals(1, monoOnly.streamSpec.channelCount)
        assertEquals(mono192.alternateSetting, monoOnly.regime.alternateSetting)
    }

    /**
     * TA1 (what tested): fold 4 T18 / Logis P2-1. A DAC with an alternate whose channel count the scanner only ASSUMED
     *   (`channelCountAssumed`, recorded as stereo) at 48 kHz plus a witnessed mono alternate at 48 kHz, under a CONSUMING
     *   Wide pin (WideOutputTarget(48_000, null), which drops the assumed alternate from the classifier's witnessed
     *   candidate pool): [wideWireChannelCount] over the FULL list is 2; the real classify never selects the mono
     *   alternate at one channel (the result is Rejected or a 2-channel selection).
     * TA2 (user-observable): pinning a Wide rate on a DAC whose stereo alternate is only assumed does not turn the
     *   listener's stereo into a mono mix; the track plays stereo or is skipped by name.
     * TA3 (semantics): Chosen Measure G-5 and fold 4 item 2 (the predicate reads the UNFILTERED profile list, curing the
     *   witness-filtered pool mis-keying, Logis P2-1); the assumed-channel doctrine (no pair rests on an assumed channel).
     */
    @Test
    fun `T18 an assumed-stereo alternate hidden by a consuming Wide pin still keeps the wire stereo`() {
        val assumedStereo = TestProfiles.alt2S24().copy(
            alternateSetting = 3, channelCount = 2, channelCountAssumed = true, sampleRates = setOf(48_000),
        )
        val witnessedMono = TestProfiles.alt2S24().copy(alternateSetting = 7, channelCount = 1, sampleRates = setOf(48_000))
        val dac = listOf(assumedStereo, witnessedMono)
        assertEquals(2, wire(dac))
        val r = classifyAt(dac, 48_000, SourceFormat(48_000, 2, 24), com.voxmachinaaudio.player.common.WideOutputTarget(48_000, null))
        val oneChannel = r is RegimeSelection.Selected && r.streamSpec.channelCount == 1
        assertFalse("must not be mono: ${r.selectionLog}", oneChannel)
    }
}
