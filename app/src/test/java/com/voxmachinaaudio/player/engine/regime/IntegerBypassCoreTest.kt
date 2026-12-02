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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Concordant Postures, G1 (C3, D5): the ONE integer-bypass eligibility predicate ([integerBypassEligible]) and its prewarm
 * wrapper ([prewarmAdmits] over [ActiveIntegerShape]). Pure value-in, verdict-out; plain JVM. The call-site halves (the classifier, the
 * build's two admission paths and the bridge's prewarm side all CALL the core) are the source pins in `AssemblyPolicySourceGrepTest`;
 * the build-arm adoption half is `IntegerBypassAdoptionTest`.
 */
class IntegerBypassCoreTest {

    private val tc44GripQuirk = DeviceQuirkRegistry.profileFor(0x3302, 0x43DB)

    private fun spec(channels: Int = 2, rate: Int = 44_100, depth: Int = 16) = StreamSpec(
        sampleRateHz = rate, channelCount = channels, subslotSize = depth / 8, bitResolution = depth,
        payloadFormat = PayloadFormat.S16_LE, endpointAddress = 0x01, feedbackEndpointAddress = 0,
        syncType = SyncType.ASYNCHRONOUS, maxPacketSize = 512,
    )

    private fun meta(
        channels: Int = 2,
        rate: Int = 44_100,
        depth: Int? = 16,
        codecClass: CodecClass = CodecClass.LOSSLESS,
    ) = SourceMetadata(
        codec = "FLAC", codecClass = codecClass, sampleRateHz = rate, bitDepth = depth, channelCount = channels,
        durationMs = null, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
    )

    /**
     * TA1 (what tested): [integerBypassEligible] over its clauses: every [FidelityPolicy] value (true only for BIT_PERFECT, a
     *   LOSSLESS or UNCOMPRESSED source that matches rate and bit depth); a null source; a null bit depth; LOSSY and UNKNOWN codec
     *   classes; a rate mismatch; a bit-depth mismatch; and the channel rule (equal, mono onto a stereo spec admitted, stereo onto a
     *   mono spec and 6 onto 2 refused).
     * TA2 (user-observable): only a Bit Perfect listener's lossless file whose rate, depth and channels the DAC can take is handed
     *   to the DAC as the file's own integer bytes; a mono file on a stereo-only DAC still is (duplicated, bit for bit); nothing
     *   else is.
     * TA3 (semantics): Concordant Postures G1 invariant I2 (one core predicate); `charter.md` bit-perfect = absence of pipeline
     *   contamination; the Mono Dupe precedent (Temple Phase D; Rite of the True Mirror: byte duplication is Faithful Container
     *   Class 0); Rite of Clemency (DVC plays no part).
     */
    @Test
    fun `the core admits integer bypass only for bit perfect lossless sources that fit the spec`() {
        val s = spec()
        for (p in FidelityPolicy.entries) {
            assertEquals("$p", p == FidelityPolicy.BIT_PERFECT, integerBypassEligible(p, meta(), s))
        }
        val bp = FidelityPolicy.BIT_PERFECT
        assertTrue(integerBypassEligible(bp, meta(codecClass = CodecClass.UNCOMPRESSED), s))
        assertFalse("no source", integerBypassEligible(bp, null, s))
        assertFalse("no bit depth", integerBypassEligible(bp, meta(depth = null), s))
        assertFalse("lossy", integerBypassEligible(bp, meta(codecClass = CodecClass.LOSSY), s))
        assertFalse("unknown codec class", integerBypassEligible(bp, meta(codecClass = CodecClass.UNKNOWN), s))
        assertFalse("rate mismatch", integerBypassEligible(bp, meta(rate = 48_000), s))
        assertFalse("depth mismatch", integerBypassEligible(bp, meta(depth = 24), s))
        assertTrue("equal channels", integerBypassEligible(bp, meta(channels = 2), spec(channels = 2)))
        assertTrue("equal channels (mono DAC)", integerBypassEligible(bp, meta(channels = 1), spec(channels = 1)))
        assertTrue("mono onto stereo is the lawful fan-out", integerBypassEligible(bp, meta(channels = 1), spec(channels = 2)))
        assertFalse("stereo onto mono is a downmix", integerBypassEligible(bp, meta(channels = 2), spec(channels = 1)))
        assertFalse("6 onto 2 is a downmix", integerBypassEligible(bp, meta(channels = 6), spec(channels = 2)))
    }

    /**
     * TA1 (what tested): [prewarmAdmits] over the full table of [ActiveIntegerShape] (3 values) x next source (mono, stereo) on a stereo
     *   spec, with the core verdict true: STEREO_INTEGER + mono = DENY; STEREO_INTEGER + stereo = ADMIT; MONO_DUPE + mono = ADMIT;
     *   MONO_DUPE + stereo = DENY; NOT_INTEGER_OR_NONE + mono = ADMIT; NOT_INTEGER_OR_NONE + stereo = ADMIT. A false core verdict
     *   denies every shape. On a mono spec, a mono next source is admitted by STEREO_INTEGER (it carries its channels as they are).
     * TA2 (user-observable): a stereo track followed by a mono track on a stereo DAC is not joined gaplessly as raw bytes (the raw mono
     *   source would land unduplicated: one channel, wrong pitch); a mono track followed by a mono track, and any track following
     *   a float or DSD track (a regime break the build wraps), keep their gapless join.
     * TA3 (semantics): Concordant Postures G1 invariant I2 (prewarm admits a mono source to a stereo spec iff the active shape is
     *   MONO_DUPE or NOT_INTEGER_OR_NONE); I-SOURCE-SHAPE-REVALIDATED (Rite of the Re-Guarded Seam G2b: the integer swap re-checks no
     *   channels, so the STEREO deny is load-bearing); restates G2b-T6's "null means no deny" for the three shapes (a non-integer or
     *   absent session is `NOT_INTEGER_OR_NONE`, never a deny).
     */
    @Test
    fun `the prewarm wrapper decides the channel question per active shape`() {
        fun admits(core: Boolean, shape: ActiveIntegerShape, nextChannels: Int, specChannels: Int = 2) =
            prewarmAdmits(core, shape, nextChannels, specChannels)
        // (shape, next channels) -> verdict, on a stereo spec
        val table = mapOf(
            (ActiveIntegerShape.STEREO_INTEGER to 1) to false,
            (ActiveIntegerShape.STEREO_INTEGER to 2) to true,
            (ActiveIntegerShape.MONO_DUPE to 1) to true,
            (ActiveIntegerShape.MONO_DUPE to 2) to false,
            (ActiveIntegerShape.NOT_INTEGER_OR_NONE to 1) to true,
            (ActiveIntegerShape.NOT_INTEGER_OR_NONE to 2) to true,
        )
        assertEquals("the table covers the three shapes x mono/stereo", ActiveIntegerShape.entries.size * 2, table.size)
        for ((key, expected) in table) {
            assertEquals("${key.first} + next ${key.second}ch", expected, admits(true, key.first, key.second))
            assertFalse("${key.first} + next ${key.second}ch: a refusing core stands", admits(false, key.first, key.second))
        }
        assertTrue("mono next on a mono spec from a stereo-carrying integer session", admits(true, ActiveIntegerShape.STEREO_INTEGER, 1, specChannels = 1))
    }

    /**
     * TA1 (what tested): the classifier/core agreement. For a 48k/24 lossless source of 1, 2 and 6 channels, the Bit Perfect classifier on
     *   the weakling DAC (one stereo 24-bit alternate; no 1ch alternate) answers `Selected` exactly when the core's channel rule admits
     *   the source's channels onto the wire the classifier chose, and on every `Selected` the core admits the source against the
     *   classifier's own stream spec; the 6ch source is `Rejected` NO_EXACT_REGIME ("channel mismatch"). A mono-only DAC takes the mono
     *   source on its 1ch wire and the core agrees.
     * TA2 (user-observable): the file the Engine says it will play bit-perfect is the file the build then actually hands to the DAC as
     *   integer bytes; no track is promised integer bypass and then quietly played through the float path.
     * TA3 (semantics): Concordant Postures G1 invariant I2 (the classifier and the build admit integer bypass by one core predicate);
     *   Reductor P1 (classifier-agreement pin); Rite of the Single Voice (a mono source on a mono-only DAC plays mono).
     */
    @Test
    fun `the classifier and the core agree on which sources bypass`() {
        fun classify(profiles: List<com.voxmachinaaudio.player.audio.DescriptorProfile>, channels: Int, requested: Int) =
            RegimeClassifier.classify(
                profiles = profiles, requestedSampleRateHz = 48_000, requestedChannelCount = requested,
                policy = FidelityPolicy.BIT_PERFECT, quirkProfile = tc44GripQuirk,
                sourceFormat = SourceFormat(48_000, channels, 24), codecClass = CodecClass.LOSSLESS,
            )
        for ((channels, requested) in listOf(1 to 1, 2 to 2, 6 to 2)) {
            val result = classify(TestProfiles.weaklingDac(), channels, requested)
            val admitted = integerBypassChannelsAdmit(channels, 2)
            assertEquals("$channels ch on the stereo-only DAC", admitted, result is RegimeSelection.Selected)
            if (result is RegimeSelection.Selected) {
                assertEquals("the wire is the stereo alternate", 2, result.streamSpec.channelCount)
                assertTrue(
                    "$channels ch: the core admits what the classifier selected",
                    integerBypassEligible(FidelityPolicy.BIT_PERFECT, meta(channels, 48_000, 24), result.streamSpec),
                )
            } else {
                val rejected = result as RegimeSelection.Rejected
                assertEquals(TrackRejectionReason.NO_EXACT_REGIME, rejected.reason)
                assertTrue(rejected.selectionLog.any { it.contains("channel mismatch") })
                assertFalse(integerBypassChannelsAdmit(channels, 2))
            }
        }
        val mono = classify(TestProfiles.monoCapableDac(), 1, 1) as RegimeSelection.Selected
        assertEquals(1, mono.streamSpec.channelCount)
        assertTrue(integerBypassEligible(FidelityPolicy.BIT_PERFECT, meta(1, 48_000, 24), mono.streamSpec))
    }

    /**
     * TA1 (what tested): the classifier/core agreement on RATE and DEPTH (Logis P2-3). For stereo lossless sources at 48k/24, 44.1k/24 and
     *   48k/16 through the Bit Perfect classifier on the weakling DAC: every `Selected` is admitted by the core against the classifier's own
     *   stream spec; every `Rejected` is refused by the core against the DAC's 48k/24 stereo wire (the source differs from it in rate or depth).
     * TA2 (user-observable): a track whose rate or depth the DAC cannot carry bit-perfect is never promised integer bypass and then played
     *   through the float path; a track the DAC can carry is never refused by the build after the Engine promised it.
     * TA3 (semantics): Concordant Postures G1 invariant I2 (the classifier and the build admit integer bypass by one predicate, on rate and
     *   depth as on channels); Reductor P1 (classifier-agreement pin); Logis P2-3.
     */
    @Test
    fun `the classifier and the core agree on rate and depth`() {
        val wire = spec(channels = 2, rate = 48_000, depth = 24)
        for ((rate, depth) in listOf(48_000 to 24, 44_100 to 24, 48_000 to 16)) {
            val result = RegimeClassifier.classify(
                profiles = TestProfiles.weaklingDac(), requestedSampleRateHz = rate, requestedChannelCount = 2,
                policy = FidelityPolicy.BIT_PERFECT, quirkProfile = tc44GripQuirk,
                sourceFormat = SourceFormat(rate, 2, depth), codecClass = CodecClass.LOSSLESS,
            )
            val m = meta(2, rate, depth)
            when (result) {
                is RegimeSelection.Selected ->
                    assertTrue("$rate/$depth: selected, so the core admits", integerBypassEligible(FidelityPolicy.BIT_PERFECT, m, result.streamSpec))
                is RegimeSelection.Rejected ->
                    assertFalse("$rate/$depth: rejected, so the core refuses the DAC wire", integerBypassEligible(FidelityPolicy.BIT_PERFECT, m, wire))
            }
        }
        // at least the 48k/24 row is selected (the control that the loop is not vacuous)
        assertTrue(
            RegimeClassifier.classify(
                profiles = TestProfiles.weaklingDac(), requestedSampleRateHz = 48_000, requestedChannelCount = 2,
                policy = FidelityPolicy.BIT_PERFECT, quirkProfile = tc44GripQuirk,
                sourceFormat = SourceFormat(48_000, 2, 24), codecClass = CodecClass.LOSSLESS,
            ) is RegimeSelection.Selected,
        )
    }

    /**
     * TA1 (what tested): [integerSwapChannelsLawful], the swap-time channel re-check, over a real [com.voxmachinaaudio.player.audio.source.SwappableByteSource]:
     *   a swappable over a MONO raw source (a mono-dupe session's) accepts a mono incoming raw source and REFUSES a stereo one; a swappable over a STEREO raw
     *   source accepts stereo and REFUSES raw mono (the corruption case: raw mono landing unduplicated in a stereo wire); the verdict reads the swappable's
     *   CURRENT source, so after a lawful swap the next compare is against the new one.
     * TA2 (user-observable): a mono track is never swapped raw into the stereo stream of the track before it (one channel in one ear at the wrong pitch);
     *   the boundary falls back to a clean cold start of the mono track instead.
     * TA3 (semantics): Concordant Postures G1 Veritas cure C1 (the swap and the immediate cut re-check channels); I-SOURCE-SHAPE-REVALIDATED (Re-Guarded Seam G2b).
     */
    @Test
    fun `the swap time channel re-check refuses raw mono into a stereo swappable and the reverse`() {
        fun raw(channels: Int) = object : com.voxmachinaaudio.player.audio.source.PcmByteSource {
            override val sampleRateHz = 44_100
            override val channelCount = channels
            override val bitDepth = 16
            override val bytesPerSample = 2
            override val isExhausted = false
            override fun readBytes(target: ByteArray, requestedFrames: Int) = 0
            override fun close() {}
        }
        val mono = com.voxmachinaaudio.player.audio.source.SwappableByteSource(raw(1))
        assertTrue(integerSwapChannelsLawful(mono.channelCount, 1))
        assertFalse(integerSwapChannelsLawful(mono.channelCount, 2))
        val stereo = com.voxmachinaaudio.player.audio.source.SwappableByteSource(raw(2))
        assertTrue(integerSwapChannelsLawful(stereo.channelCount, 2))
        assertFalse("raw mono into a stereo swappable", integerSwapChannelsLawful(stereo.channelCount, 1))
        assertFalse(integerSwapChannelsLawful(6, 2))
    }
}
