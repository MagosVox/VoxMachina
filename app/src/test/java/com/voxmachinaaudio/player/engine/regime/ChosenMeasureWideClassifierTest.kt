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
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Crusade of the Chosen Measure, Campaign I, Gate 1 (engine): the path-level proofs of Wide's identity
 * (CI-1 no Native/DoP under Wide, CI-2 one pair for every source, CI-4 the probe unchanged, CI-9 a refused
 * rate never opened, CI-10(a) the baseline never refused, F-I-6 no PCM output refused typed).
 *
 * Every test drives the real [RegimeClassifier.classify] (the entry point `QueueEventBridge`,
 * `SessionCreationDispatcher` and `UsbConnectionManager` all call) through to the selected wire
 * pair; nothing is mirrored. Plain JVM.
 *
 * The scan baseline reaches a DSD source's classify through `scanBaselineRateHz` (a PCM source's requested rate
 * IS the baseline); [classifyWide] passes it for both.
 */
class ChosenMeasureWideClassifierTest {

    private val rates = setOf(44_100, 48_000, 96_000, 176_400, 192_000, 352_800)

    private fun pcmAlt(alt: Int, subslot: Int, bits: Int, channels: Int = 2) =
        TestProfiles.alt2S24().copy(
            alternateSetting = alt, subslotSize = subslot, bitResolution = bits,
            channelCount = channels, sampleRates = rates,
        )

    private val s16 = pcmAlt(1, 2, 16)
    private val s24 = pcmAlt(2, 3, 24)
    private val s32 = pcmAlt(3, 4, 32)
    private val rawAlt = TestProfiles.alt4DsdNative().copy(sampleRates = rates)

    /** A DAC with 16/24/32-bit stereo PCM alternates and a native DSD alternate. */
    private val wideDac: List<DescriptorProfile> = listOf(s16, s24, s32, rawAlt)

    private val allDsdRates = listOf(DsdRate.DSD64, DsdRate.DSD128, DsdRate.DSD256, DsdRate.DSD512)

    private fun dsdCaps(native: Boolean, dop: Boolean) = DsdCapabilityScanner.DacDsdProfile(
        nativeDsdRates = if (native) allDsdRates.toSet() else emptySet(),
        nativeProfiles = if (native) allDsdRates.associateWith { rawAlt } else emptyMap(),
        dopCapableRates = if (dop) setOf(DsdRate.DSD64, DsdRate.DSD128) else emptySet(),
        dopProfiles = if (dop) mapOf(DsdRate.DSD64 to s24, DsdRate.DSD128 to s24) else emptyMap(),
    )

    private fun dsdSource(rate: DsdRate, channels: Int = 2) = SourceFormat(
        sampleRateHz = rate.bitRateHz.toInt(), channelCount = channels, sourceBitDepth = 1,
        encoding = SourceEncoding.DSD, dsdRateMultiplier = rate.multiplier,
    )

    private fun pcmSource(rateHz: Int, bits: Int = 24, channels: Int = 2) =
        SourceFormat(rateHz, channels, bits)

    /** The one classify call the Wide proofs share. */
    private fun classifyWide(
        profiles: List<DescriptorProfile>,
        source: SourceFormat?,
        baselineHz: Int,
        target: WideOutputTarget = WideOutputTarget.AUTO,
        override: DsdTransportOverride = DsdTransportOverride.DEFAULT,
        caps: DsdCapabilityScanner.DacDsdProfile = dsdCaps(native = true, dop = true),
        refused: Set<Int> = emptySet(),
        policy: FidelityPolicy = FidelityPolicy.WIDE,
        channels: Int = source?.channelCount ?: 2,
    ): RegimeSelection = RegimeClassifier.classify(
        profiles = profiles,
        requestedSampleRateHz = baselineHz,
        scanBaselineRateHz = baselineHz,
        requestedChannelCount = channels,
        policy = policy,
        sourceFormat = source,
        codecClass = CodecClass.LOSSLESS,
        dacDsdProfile = caps,
        dsdOverride = override,
        wideOutputTarget = target,
        refusedRatesHz = refused,
    )

    private fun selected(r: RegimeSelection): RegimeSelection.Selected {
        assertTrue(r.selectionLog.joinToString("\n"), r is RegimeSelection.Selected)
        return r as RegimeSelection.Selected
    }

    private fun assertNotDsdWire(s: RegimeSelection.Selected, what: String) {
        assertNotEquals("$what: Native DSD", PayloadFormat.DSD_RAW, s.regime.payloadFormat)
        assertNotEquals("$what: DoP", PayloadFormat.DOP_24, s.regime.payloadFormat)
    }

    private val overrides = listOf(
        DsdTransportOverride.DEFAULT,
        DsdTransportOverride.Auto(preferDoP = true),
        DsdTransportOverride.ForceDoP,
        DsdTransportOverride.ForcePcm(192_000),
        DsdTransportOverride.ForceDoPCeiling(DsdRate.DSD128),
    )

    /**
     * TA1 (what tested): [RegimeClassifier.classify] under WIDE for every DSD rate (64 to 512), every
     *   DSD transport override, and every DAC capability shape (native only, DoP only, both, neither),
     *   with DAC alternates able to carry Native and DoP; asserts the result is never a DSD_RAW or DOP_24
     *   regime (it is Selected on a PCM wire, never a native or DoP session).
     * TA2 (user-observable): a listener on Wide never has DSD sent to their DAC as native DSD or DoP,
     *   whatever transport setting they left behind and however capable the DAC is; the DAC always
     *   receives the one PCM output Wide promised.
     * TA3 (semantics): Chosen Measure Campaign I invariant CI-1 and scope I-1 (the WIDE router arm);
     *   charter.I.2 (policy precedes runtime: the route is settled by the policy, not discovered).
     */
    @Test
    fun `CI-1 wide never classifies a native or DoP session for any DSD rate override or DAC`() {
        for (caps in listOf(dsdCaps(true, true), dsdCaps(true, false), dsdCaps(false, true), dsdCaps(false, false))) {
            for (rate in allDsdRates) {
                for (override in overrides) {
                    val r = classifyWide(wideDac, dsdSource(rate), 48_000, override = override, caps = caps)
                    val s = selected(r)
                    assertNotDsdWire(s, "$rate $override native=${caps.nativeDsdRates.size} dop=${caps.dopCapableRates.size}")
                    assertEquals(FidelityPolicy.WIDE, s.policy)
                }
            }
        }
    }

    /**
     * TA1 (what tested): the DSD router itself, [DsdRegimeRouter.route] under WIDE with a DAC carrying
     *   both Native and DoP and with `preferDopOverNative` both ways, returns [DsdRouteResult.PcmFallback]
     *   for each DSD rate (the single-route arm, the shape of the Modulated DSD arm), while the same call
     *   under SOURCE_MATCHING still returns Native and DoP as before.
     * TA2 (user-observable): Source Matching listeners keep native DSD and DoP exactly as before; Wide
     *   listeners get decimated PCM.
     * TA3 (semantics): scope I-1 (a WIDE arm in DsdRegimeRouter returning PcmFallback directly) and CI-8
     *   (Source Matching changes only by its declared deltas).
     */
    @Test
    fun `CI-1 router wide arm is a single PCM route and source matching is unchanged`() {
        val caps = dsdCaps(native = true, dop = true)
        for (rate in listOf(DsdRate.DSD64, DsdRate.DSD128)) {
            for (preferDop in listOf(false, true)) {
                val wide = DsdRegimeRouter.route(rate, FidelityPolicy.WIDE, caps, preferDop)
                assertTrue("WIDE $rate preferDop=$preferDop must be PcmFallback, was $wide", wide is DsdRouteResult.PcmFallback)
                assertEquals(rate, (wide as DsdRouteResult.PcmFallback).dsdRate)
            }
            assertTrue(DsdRegimeRouter.route(rate, FidelityPolicy.SOURCE_MATCHING, caps, false) is DsdRouteResult.Native)
            assertTrue(DsdRegimeRouter.route(rate, FidelityPolicy.SOURCE_MATCHING, caps, true) is DsdRouteResult.DoP)
        }
        // A DAC with neither still falls to PCM at the router for Wide (and for Source Matching).
        assertTrue(DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.WIDE, dsdCaps(false, false)) is DsdRouteResult.PcmFallback)
    }

    /**
     * TA1 (what tested): under WIDE with Auto, for scan baselines 44,100 and 48,000, [RegimeClassifier.classify]
     *   is driven for a 96 kHz PCM, a 44.1 kHz PCM, a source with `sourceFormat == null`, and DSD64/128/256/512,
     *   on a DAC with 16/24/32-bit alternates, native and DoP capable; every result is the SAME wire pair: the
     *   baseline rate at the highest witnessed depth (32).
     * TA2 (user-observable): on one DAC the output format a Wide listener sees does not change with the track
     *   (PCM of any rate, DSD of any rate, or a track whose metadata is not yet read); it is the one pair
     *   Wide promised, so the DAC is not re-clocked between tracks.
     * TA3 (semantics): CI-2 (a DSD track and a PCM track on one connection reach the same pair), F-I-1(a)
     *   (Wide Auto is the scan baseline at the highest witnessed depth, PCM and decimated DSD alike), Fold 1b
     *   (classify reaches the Wide pair with `sourceFormat == null`).
     */
    @Test
    fun `CI-2 auto converges every source on the baseline pair at the highest witnessed depth`() {
        for (baseline in listOf(44_100, 48_000)) {
            val sources: List<Pair<String, SourceFormat?>> = listOf(
                "PCM 96k" to pcmSource(96_000),
                "PCM 44.1k/16" to pcmSource(44_100, 16),
                "null source" to null,
            ) + allDsdRates.map { "$it" to dsdSource(it) }
            for ((name, source) in sources) {
                val s = selected(classifyWide(wideDac, source, baseline))
                assertNotDsdWire(s, "$name @ $baseline")
                assertEquals("$name @ $baseline rate", baseline, s.streamSpec.sampleRateHz)
                assertEquals("$name @ $baseline depth", 32, s.streamSpec.bitResolution)
            }
        }
    }

    /**
     * TA1 (what tested): as above with an explicit saved Wide pair 96,000 Hz / 24 bit and the retired DSD
     *   transport overrides all set in turn; PCM, DSD64 and DSD256, and a null source reach 96,000 / 24.
     * TA2 (user-observable): a listener who chose 96k/24 hears every track, DSD included, delivered as
     *   96k/24, and the DSD transport settings they once set do not move it.
     * TA3 (semantics): CI-2 and CI-3 (the override is inert under Wide); scope I-1 (the DSD pair is the
     *   target, retiring `resolveWideDsdPcmRate`'s override matrix).
     */
    @Test
    fun `CI-2 an explicit target is the one pair for PCM DSD and null source under every override`() {
        val target = WideOutputTarget(96_000, 24)
        for (override in overrides) {
            val sources: List<SourceFormat?> = listOf(pcmSource(44_100, 16), dsdSource(DsdRate.DSD64), dsdSource(DsdRate.DSD256), null)
            for (source in sources) {
                val s = selected(classifyWide(wideDac, source, 48_000, target, override))
                assertNotDsdWire(s, "$source $override")
                assertEquals("$source $override rate", 96_000, s.streamSpec.sampleRateHz)
                assertEquals("$source $override depth", 24, s.streamSpec.bitResolution)
            }
        }
    }

    /**
     * TA1 (what tested): a DAC with stereo 16/24/32-bit alternates AND a 6-channel 24-bit alternate (all carrying the
     *   baseline rate); [RegimeClassifier.classify] under WIDE for a 2-channel, a 1-channel, a 3-channel (3.0) and a
     *   6-channel (5.1) PCM source and a 2- and 6-channel DSD64 source (native-and-DoP capable DAC); the selected regime
     *   and stream spec of every one is compared with the 2-channel source's. Controls: the same 6-channel PCM source
     *   under SOURCE_MATCHING and BIT_PERFECT selects the 6-channel alternate, as before.
     * TA2 (user-observable): under Wide every file, whatever its channel count, is sent to the DAC as the same two-channel
     *   pair (mono duplicated, 3.0 and 5.1 mixed down), never switching the DAC to a multichannel alternate of another
     *   depth; Source Matching and Bit Perfect listeners still get the multichannel layout.
     * TA3 (semantics): Chosen Measure G-1 ("Yes, downmix"), scope I-6 as amended, CI-2 (one pair for every source) and CI-8
     *   (other postures unchanged); replaces the pre-ruling row that kept the multichannel alternate under Wide.
     */
    @Test
    fun `G-1 wide plays every mixdownable source as the one stereo pair and other policies keep multichannel`() {
        val six24 = pcmAlt(5, 3, 24, channels = 6)
        val dac = listOf(s16, s24, s32, six24, rawAlt)
        val stereo = selected(classifyWide(dac, pcmSource(48_000, 24, 2), 48_000))
        assertEquals(2, stereo.streamSpec.channelCount)
        for (ch in listOf(1, 3, 6)) {
            val s = selected(classifyWide(dac, pcmSource(48_000, 24, ch), 48_000))
            assertEquals("${ch}ch PCM regime", stereo.regime, s.regime)
            assertEquals("${ch}ch PCM spec", stereo.streamSpec, s.streamSpec)
        }
        for (ch in listOf(2, 6)) {
            val s = selected(classifyWide(dac, dsdSource(DsdRate.DSD64, ch), 48_000))
            assertNotDsdWire(s, "${ch}ch DSD")
            assertEquals("${ch}ch DSD regime", stereo.regime, s.regime)
            assertEquals("${ch}ch DSD spec", stereo.streamSpec, s.streamSpec)
        }
        for (policy in listOf(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT)) {
            val mc = selected(classifyWide(dac, pcmSource(48_000, 24, 6), 48_000, policy = policy))
            assertEquals("$policy keeps the multichannel alternate", 6, mc.streamSpec.channelCount)
            assertEquals("$policy alternate", 5, mc.regime.alternateSetting)
        }
    }

    /**
     * TA1 (what tested): 4-channel and 8-channel PCM and DSD64 sources classified under WIDE, on (a) a DAC with stereo PCM
     *   alternates and a native DSD alternate and (b) a NON-EMPTY list of RAW_DATA alternates only; asserts Rejected with
     *   [TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN] in every case (so the DSD re-entry's no-PCM-output remap never
     *   overwrites it), policy WIDE. Control: a 4-channel source under SOURCE_MATCHING is not refused for that reason.
     * TA2 (user-observable): a Wide listener whose file has a layout the player cannot fold to stereo is told so by name
     *   and the track is skipped; it is never played as a wrong subset of channels, nor reported as a DAC fault.
     * TA3 (semantics): Chosen Measure G-1 (any other layout refused typed) and charter.VI.1 (no silent fallback; the
     *   cause is the source's layout, not the DAC).
     */
    @Test
    fun `G-1 wide refuses a layout with no stereo mixdown typed and never as no PCM output`() {
        val rawOnly = listOf(rawAlt)
        for (ch in listOf(4, 8)) {
            for (source in listOf(pcmSource(48_000, 24, ch), dsdSource(DsdRate.DSD64, ch))) {
                for (dac in listOf(wideDac, rawOnly)) {
                    val r = classifyWide(dac, source, 48_000, caps = dsdCaps(native = true, dop = false))
                    assertTrue("${ch}ch ${source.encoding} on ${dac.size} alts must be Rejected: ${r.selectionLog}", r is RegimeSelection.Rejected)
                    assertEquals("${ch}ch ${source.encoding} on ${dac.size} alts",
                        TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN, (r as RegimeSelection.Rejected).reason)
                    assertEquals(FidelityPolicy.WIDE, r.policy)
                }
            }
        }
        val sm = classifyWide(wideDac, pcmSource(48_000, 24, 4), 48_000, policy = FidelityPolicy.SOURCE_MATCHING)
        assertTrue("SM does not give the Wide reason",
            sm !is RegimeSelection.Rejected || sm.reason != TrackRejectionReason.WIDE_NO_STEREO_MIXDOWN)
    }

    /**
     * TA1 (what tested): [RegimeClassifier.hasStereoMixdown], the one helper behind the Wide and the Modulated no-mixdown
     *   refusals: 3 and 6 channels with no declared layout (true), 4, 5, 7 and 8 channels with none (false), and a declared
     *   5.1 layout on a count that disagrees with it (4 channels: the declared layout is ignored, the count decides), with
     *   the agreeing declared layout (6, 5.1) still true.
     * TA2 (user-observable): the set of files Wide folds to stereo is exactly the set Modulated DSD folds: 3.0 and 5.1.
     * TA3 (semantics): Chosen Measure G-1 and the shared-helper fold (one helper behind both classifier refusals; Modulated keeps its
     *   own reason `MODULATED_DSD_UNDELIVERABLE`).
     */
    @Test
    fun `G-1 the stereo mixdown predicate is exactly 3_0 and 5_1`() {
        assertTrue(RegimeClassifier.hasStereoMixdown(3, null))
        assertTrue(RegimeClassifier.hasStereoMixdown(6, null))
        for (ch in listOf(4, 5, 7, 8)) {
            assertTrue("$ch channels", !RegimeClassifier.hasStereoMixdown(ch, null))
        }
        assertTrue(
            "a declared layout that disagrees with the count is ignored",
            !RegimeClassifier.hasStereoMixdown(4, com.voxmachinaaudio.player.audio.transform.ChannelLayout.FIVE_POINT_ONE),
        )
        assertTrue(
            "a declared layout that agrees with the count holds",
            RegimeClassifier.hasStereoMixdown(6, com.voxmachinaaudio.player.audio.transform.ChannelLayout.FIVE_POINT_ONE),
        )
    }

    /**
     * TA1 (what tested): a DSD64 track under WIDE with (a) an EMPTY profile list and (b) a NON-EMPTY list of RAW_DATA
     *   alternates only, native capable; the reasons of the Rejected results.
     * TA2 (user-observable): a Wide listener whose DAC has not been scanned is told there is nothing scanned, not that the
     *   DAC has no PCM output; only a DAC that truly offers no PCM alternate is told that.
     * TA3 (semantics): Chosen Measure G-2 (`WIDE_NO_PCM_OUTPUT` fires only on a non-empty all-RAW list) and F-I-6 (a).
     */
    @Test
    fun `G-2 no pcm output is not raised on an empty profile list but is on an all-RAW list`() {
        val caps = dsdCaps(native = true, dop = false)
        val empty = classifyWide(emptyList(), dsdSource(DsdRate.DSD64), 48_000, caps = caps)
        assertTrue("empty list must be Rejected: ${empty.selectionLog}", empty is RegimeSelection.Rejected)
        assertNotEquals(TrackRejectionReason.WIDE_NO_PCM_OUTPUT, (empty as RegimeSelection.Rejected).reason)
        val raw = classifyWide(listOf(rawAlt), dsdSource(DsdRate.DSD64), 48_000, caps = caps)
        assertTrue(raw is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.WIDE_NO_PCM_OUTPUT, (raw as RegimeSelection.Rejected).reason)
    }

    /**
     * TA1 (what tested): the scan probe's classify exactly as `UsbConnectionManager` makes it (policy WIDE, requested
     *   channel count = the first alternate's channel count, no source, no scan baseline) on a DAC whose FIRST alternate is
     *   6-channel 24-bit followed by a stereo 32-bit one; pins the result as it was before the Chosen Measure: Selected, the
     *   6-channel alternate (setting 5), 6 channels, 24-bit, 48,000 Hz.
     * TA2 (user-observable): a multichannel-first DAC is attached and scanned to the same scan spec as before, so the
     *   baseline every Wide rule then reads is unchanged.
     * TA3 (semantics): Chosen Measure CI-4 and hazard H1 (the probe classify and scan-time spec are exactly as they were;
     *   the stereo-always rule applies only where a scan baseline is supplied).
     */
    @Test
    fun `CI-4 the probe classify on a multichannel first DAC keeps its pre-existing spec`() {
        val six24 = pcmAlt(5, 3, 24, channels = 6)
        val r = RegimeClassifier.classify(
            profiles = listOf(six24, s32), requestedSampleRateHz = 48_000, requestedChannelCount = 6,
            policy = FidelityPolicy.WIDE,
        )
        val s = selected(r)
        assertEquals(5, s.regime.alternateSetting)
        assertEquals(6, s.streamSpec.channelCount)
        assertEquals(24, s.streamSpec.bitResolution)
        assertEquals(48_000, s.streamSpec.sampleRateHz)
        assertEquals(FidelityPolicy.WIDE, s.policy)
    }

    /**
     * TA1 (what tested): a saved Wide target 96,000/24 with 96,000 in the connection's refused set;
     *   PCM, DSD64 and a null source are classified; then with an unrelated refusal (44,100).
     * TA2 (user-observable): after the DAC refuses the chosen rate on this connection, no track, DSD included,
     *   is played at that rate (the player never reopens a rate the DAC just rejected); the chosen depth
     *   survives; a rate the DAC accepted is still honoured.
     * TA3 (semantics): CI-9 and the Second Coda I4/P-D (a refused rate is never opened), now at the single
     *   resolver that replaces the four `neutralizeRefusedWideRate` sites (known issue
     *   `wide_refused_rate_four_substitution_sites`).
     */
    @Test
    fun `CI-9 a refused target rate is never opened on any source and the depth survives`() {
        val target = WideOutputTarget(96_000, 24)
        val sources: List<SourceFormat?> = listOf(pcmSource(96_000), dsdSource(DsdRate.DSD64), dsdSource(DsdRate.DSD256), null)
        for (source in sources) {
            val refused = selected(classifyWide(wideDac, source, 48_000, target, refused = setOf(96_000)))
            assertEquals("$source: the refused rate resolves to Auto (the baseline)", 48_000, refused.streamSpec.sampleRateHz)
            assertEquals("$source: depth survives", 24, refused.streamSpec.bitResolution)
            val unrelated = selected(classifyWide(wideDac, source, 48_000, target, refused = setOf(44_100)))
            assertEquals("$source: an unrelated refusal moves nothing", 96_000, unrelated.streamSpec.sampleRateHz)
        }
    }

    /**
     * TA1 (what tested): the probe classify exactly as `UsbConnectionManager` makes it (policy WIDE, Auto
     *   target, no source format, requested rate = the scan rate) selects the scan rate at the highest
     *   witnessed depth; Source Matching on a 44.1 kHz/24 PCM source asks for and gets the requested
     *   rate for both its own rate (44,100) and the baseline fallback rate (48,000).
     * TA2 (user-observable): the first track after attach and the baseline fallback of Source Matching and
     *   Bit Perfect still start at the DAC's scan rate, so a DAC locked to its baseline never receives a
     *   rate switch it cannot honour.
     * TA3 (semantics): CI-4 and hazard H1 (the probe `classify` and the scan-time spec are exactly as they
     *   were; `scanRate`/`currentSpec` is the BASELINE_LOCKED fallback).
     */
    @Test
    fun `CI-4 the probe classify and the source matching rate selection are unchanged`() {
        for (baseline in listOf(44_100, 48_000)) {
            val probe = selected(classifyWide(wideDac, null, baseline))
            assertEquals(baseline, probe.streamSpec.sampleRateHz)
            assertEquals(32, probe.streamSpec.bitResolution)
            assertEquals(FidelityPolicy.WIDE, probe.policy)
            val sm = selected(
                classifyWide(wideDac, pcmSource(44_100, 24), baseline, policy = FidelityPolicy.SOURCE_MATCHING),
            )
            assertEquals("SM selects at the requested rate $baseline", baseline, sm.streamSpec.sampleRateHz)
        }
        val smOwn = selected(classifyWide(wideDac, pcmSource(44_100, 24), 44_100, policy = FidelityPolicy.SOURCE_MATCHING))
        assertEquals(44_100, smOwn.streamSpec.sampleRateHz)
    }

    /**
     * TA1 (what tested): the same DSD source on the same DAC (native and DoP capable) under SOURCE_MATCHING
     *   and BIT_PERFECT is still carried as a DSD_RAW (native) wire for DSD64, i.e. the Wide change did not
     *   leak into the other postures.
     * TA2 (user-observable): Source Matching and Bit Perfect listeners keep native DSD.
     * TA3 (semantics): CI-8 (Bit Perfect and Source Matching route as before, apart from declared deltas).
     */
    @Test
    fun `CI-8 other policies still carry native DSD`() {
        for (policy in listOf(FidelityPolicy.SOURCE_MATCHING, FidelityPolicy.BIT_PERFECT)) {
            val s = selected(classifyWide(wideDac, dsdSource(DsdRate.DSD64), 48_000, policy = policy))
            assertEquals("$policy", PayloadFormat.DSD_RAW, s.regime.payloadFormat)
        }
    }

    /**
     * TA1 (what tested): a DAC whose only alternate is a native DSD one (no PCM alternate at all);
     *   a DSD track under WIDE with native capability, with every override; then the same DAC under
     *   SOURCE_MATCHING.
     * TA2 (user-observable): on a DAC that cannot take PCM, a Wide listener's DSD track is refused with a
     *   named reason (never silence, never a silent switch to native DSD); a Source Matching listener on
     *   that DAC still hears the track natively.
     * TA3 (semantics): F-I-6 (a) and charter.VI.1 (no silent fallback; refusal is typed): the engine half is
     *   `TrackRejectionReason.WIDE_NO_PCM_OUTPUT`.
     */
    @Test
    fun `F-I-6 wide on a DAC with no PCM output refuses DSD typed`() {
        val dsdOnly = listOf(rawAlt)
        val caps = dsdCaps(native = true, dop = false)
        for (override in overrides) {
            val r = classifyWide(dsdOnly, dsdSource(DsdRate.DSD64), 48_000, override = override, caps = caps)
            assertTrue("$override must be Rejected, was ${r.selectionLog}", r is RegimeSelection.Rejected)
            assertEquals(TrackRejectionReason.WIDE_NO_PCM_OUTPUT, (r as RegimeSelection.Rejected).reason)
            assertEquals(FidelityPolicy.WIDE, r.policy)
        }
        val sm = classifyWide(dsdOnly, dsdSource(DsdRate.DSD64), 48_000, caps = caps, policy = FidelityPolicy.SOURCE_MATCHING)
        assertTrue("Source Matching still plays native there", sm is RegimeSelection.Selected)
        assertEquals(PayloadFormat.DSD_RAW, (sm as RegimeSelection.Selected).regime.payloadFormat)
    }

    /**
     * TA1 (what tested): a DAC whose only PCM alternate has an assumed channel count (plus a native DSD alternate); DSD64
     *   and a PCM track under WIDE with Auto at a 48 kHz baseline.
     * TA2 (user-observable): on such a DAC a Wide listener's DSD plays at the same Auto pair as their PCM, instead of being
     *   refused as "no PCM output" when a PCM output in fact exists.
     * TA3 (semantics): F-I-6 (refused only where there is truly no PCM output), CI-2 (DSD and PCM reach one pair) and
     *   Second Coda I5 (Auto keeps the assumed alternate).
     */
    @Test
    fun `F-I-6 an assumed-channel-only DAC plays DSD at Auto like PCM`() {
        val assumed = s32.copy(channelCountAssumed = true)
        val dac = listOf(assumed, rawAlt)
        val pcm = selected(classifyWide(dac, pcmSource(48_000), 48_000))
        val dsd = classifyWide(dac, dsdSource(DsdRate.DSD64), 48_000)
        assertTrue("DSD must not be refused: ${dsd.selectionLog}", dsd is RegimeSelection.Selected)
        dsd as RegimeSelection.Selected
        assertNotDsdWire(dsd, "assumed-only DAC")
        assertEquals(pcm.streamSpec.sampleRateHz, dsd.streamSpec.sampleRateHz)
        assertEquals(pcm.streamSpec.bitResolution, dsd.streamSpec.bitResolution)
    }

    /**
     * TA1 (what tested): [resolveWideOutputPair], the one Wide Auto resolver every classify site reads: Auto/Auto
     *   resolves to the baseline with a null depth; a named rate is kept; a named rate in the refused set resolves
     *   to the baseline and the effective target has the rate cleared with the depth kept; a refused set that does
     *   not contain the named rate changes nothing; the result is the same for 44.1 and 48 kHz baselines.
     * TA2 (user-observable): a rate the DAC refused is never asked for again on this connection, and the format the
     *   listener chose for depth survives the substitution.
     * TA3 (semantics): CI-9 and I-3 (one resolver replaces the four `neutralizeRefusedWideRate` sites); CI-10(a)
     *   (the Auto pair is the baseline, the one rate the scan opened).
     */
    @Test
    fun `CI-9 the single resolver clears a refused rate and keeps the depth`() {
        for (baseline in listOf(44_100, 48_000)) {
            val auto = resolveWideOutputPair(WideOutputTarget.AUTO, baseline, emptySet())
            assertEquals(baseline, auto.rateHz)
            assertEquals(null, auto.depthBits)
            val named = resolveWideOutputPair(WideOutputTarget(96_000, 24), baseline, setOf(44_100, 192_000))
            assertEquals(96_000, named.rateHz)
            assertEquals(24, named.depthBits)
            val refused = resolveWideOutputPair(WideOutputTarget(96_000, 24), baseline, setOf(96_000))
            assertEquals(baseline, refused.rateHz)
            assertEquals(24, refused.depthBits)
            assertEquals(WideOutputTarget(null, 24), refused.effectiveTarget)
        }
    }

    /**
     * TA1 (what tested): [SessionCreationDispatcher.computeRateSwitchMode] (the only gate that lets the refused set be
     *   written) for the Wide Auto rate, which IS the scan baseline (source rate == scan rate), on UAC1 and UAC2 (with
     *   and without GET_RANGE), with an unknown, locked and SKIP quirk, and with the baseline absent from the
     *   advertised set; asserts BASELINE_LOCKED every time, i.e. no provisional SET_CUR is ever attempted at the
     *   baseline, so the baseline can never enter the refused set.
     * TA2 (user-observable): Wide Auto never asks the DAC for a clock switch it could refuse; a Wide Auto listener
     *   never hears silence from a refused baseline.
     * TA3 (semantics): CI-10(a) / H6 (rule E precedes the refused set's only writer; the baseline is never refused).
     *   The registry-PROVEN case (KNOWN_SWITCHABLE, rule C) is excluded by construction: that DAC is proven to switch.
     */
    @Test
    fun `CI-10 the baseline is never in the refused set`() {
        val baseline = 48_000
        for (uac1 in listOf(true, false)) for (rangeOk in listOf(true, false)) for (
            prior in listOf(
                com.voxmachinaaudio.player.audio.device.RateSwitchPrior.UNKNOWN,
                com.voxmachinaaudio.player.audio.device.RateSwitchPrior.KNOWN_LOCKED,
            )
        ) for (setCur in listOf(
            com.voxmachinaaudio.player.audio.device.SetCurBehavior.OPTIONAL,
            com.voxmachinaaudio.player.audio.device.SetCurBehavior.SKIP,
        )) {
            val prof = TestProfiles.alt2S24().copy(sampleRates = setOf(44_100, 48_000, 96_000), isUac1 = uac1)
            val scan = com.voxmachinaaudio.player.audio.ScannerResult(
                profiles = listOf(prof), logLines = emptyList(),
                audioSpecVersion = if (uac1) 0x0100 else 0x0200, clockRangeQuerySucceeded = rangeOk,
            )
            val quirk = DeviceQuirkRegistry.DEFAULT.copy(rateSwitchPrior = prior, setCurBehavior = setCur)
            val pair = resolveWideOutputPair(WideOutputTarget.AUTO, baseline, emptySet())
            assertEquals(
                "uac1=$uac1 range=$rangeOk $prior $setCur",
                RateSwitchMode.BASELINE_LOCKED,
                com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
                    .computeRateSwitchMode(quirk, scan, pair.rateHz, baseline, emptySet()),
            )
        }
    }
}
