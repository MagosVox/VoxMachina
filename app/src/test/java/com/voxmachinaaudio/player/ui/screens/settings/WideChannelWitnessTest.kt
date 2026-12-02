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
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.audio.device.DeviceQuirkRegistry
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.engine.regime.*
import com.voxmachinaaudio.player.ui.screens.annex.annexComputeAdmissiblePcmRates
import com.voxmachinaaudio.player.ui.screens.annex.enabledDepths
import com.voxmachinaaudio.player.ui.screens.annex.resolveRateAfterDepthChange
import org.junit.Assert.*
import org.junit.Test

class WideChannelWitnessTest {
    private val quirks = DeviceQuirkRegistry.DEFAULT
    private fun profile(channels: Int, alt: Int = 1) = TestProfiles.alt1S16().copy(
        channelCount = channels, alternateSetting = alt, sampleRates = setOf(48_000),
    )
    private fun classify(profiles: List<DescriptorProfile>, channels: Int,
        target: WideOutputTarget = WideOutputTarget(48_000, 16),
        policy: FidelityPolicy = FidelityPolicy.WIDE,
    ) = RegimeClassifier.classify(
        profiles, 48_000, channels, policy = policy, sourceFormat = SourceFormat(48_000, channels, 16),
        codecClass = CodecClass.LOSSLESS, wideOutputTarget = target,
    )

    /**
     * TA1: Projects isolated mono, stereo and six-channel descriptors through picker and save predicate,
     *   then classifies matching sources and checks the exact admitted transport shape.
     * TA2: A DAC's supported format is selectable even when its transport is not stereo.
     * TA3: Channel Witness I1/I2: each displayed/accepted pair has one actual admitted descriptor.
     */
    @Test fun declared_shapes_reach_picker_save_door_and_real_source_admission() {
        // G2: a six-channel-only DAC has a stereo wire the 6ch alternate does not carry, so it offers no pair (below).
        for (channels in listOf(1, 2)) {
            val profiles = listOf(profile(channels))
            assertEquals(listOf(48_000 to 16), widePickerAdmittedPairs(profiles, quirks).pairs)
            assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget(48_000, 16), profiles))
            val selected = classify(profiles, channels) as RegimeSelection.Selected
            assertEquals(channels, selected.streamSpec.channelCount)
            assertEquals(1, selected.streamSpec.alternateSetting)
            assertEquals(48_000, selected.streamSpec.sampleRateHz)
            assertEquals(16, selected.streamSpec.bitResolution)
        }
    }

    /**
     * TA1: Projects a DAC whose only alternate is six-channel through the picker pairs and the save predicate; requires no
     *   pair, no admissible explicit target, and Auto still a lawful reset.
     * TA2: The Wide picker never offers a format the DAC carries only on a six-channel wire Wide does not use.
     * TA3: Chosen Measure G2 item 7 / I-6 (picker, door and classifier share `wideWireChannelCount`); Channel Witness I1/I2.
     */
    @Test fun a_six_channel_only_dac_offers_no_pair_because_its_wire_is_stereo() {
        val six = listOf(profile(6))
        assertTrue(widePickerAdmittedPairs(six, quirks).pairs.isEmpty())
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(48_000, 16), six))
        assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget.AUTO, six))
    }

    /**
     * TA1: Combines explicit mono with an unspecified (channel count 0) 24-bit alternate whose packet fits one channel
     *   but not stereo; checks the unspecified profile is never credited, under the mono probe or under any stereo
     *   convention (the second-coda removal of the `channelCount == 0 -> 2` branch), even with a packet that fits stereo.
     * TA2: Choices are not offered on the false assumption that an unspecified DAC supports mono or stereo.
     * TA3: Channel Witness I1 as amended by Second Coda P-E: no pair rests on an assumed channel count; an alternate whose
     *   channel count is unknown yields no witness at all.
     */
    @Test fun unspecified_channels_yield_no_witness_and_cannot_hitchhike_on_explicit_mono() {
        val unspecified = TestProfiles.alt2S24().copy(channelCount = 0, sampleRates = setOf(48_000), maxPacketSize = 18)
        assertTrue(RegimeAdmissionFilter.admit(listOf(unspecified), 48_000, 1, quirks).admitted.isNotEmpty())
        assertTrue(widePcmCapabilityWitnesses(listOf(unspecified)).isEmpty())
        val profiles = listOf(profile(1), unspecified)
        // G2: the unspecified-0 alternate counts as a stereo alternate for Wide's wire (wideWireChannelCount), so the wire is
        // stereo and the explicit mono alternate is off it: no witness and no pair, exactly as the classifier would refuse it.
        val witnesses = widePcmCapabilityWitnesses(profiles)
        assertTrue(witnesses.isEmpty())
        assertTrue(widePickerAdmittedPairs(profiles, quirks).pairs.isEmpty())
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(48_000, 16), profiles))
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(48_000, 24), profiles))
        val stereoFit = unspecified.copy(maxPacketSize = 36)
        assertTrue("the stereo convention is retired: no witness for an unspecified count", widePcmCapabilityWitnesses(listOf(stereoFit)).isEmpty())
        assertTrue(widePickerAdmittedPairs(listOf(stereoFit), quirks).pairs.isEmpty())
    }

    /**
     * TA1: Builds a UAC2-shaped alternate whose scanner recorded an assumed stereo count (`channelCountAssumed = true`,
     *   channelCount 2) beside a declared mono alternate; asks the witness projection, the picker pairs and the save
     *   predicate for the assumed alternate alone, then for the two together, and checks Auto remains a lawful reset.
     * TA2: The Wide picker never offers an output format that exists only because the Engine guessed the DAC's channel
     *   count; the formats the DAC really declares are still offered.
     * TA3: Second Coda I5/P-E ("only witnessed pairs are offered"); consumes the typed sentinel
     *   `DescriptorProfile.channelCountAssumed` that the scanner sets for hints of 0 or beyond 16.
     */
    @Test fun an_alternate_with_an_assumed_channel_count_yields_no_witness() {
        val assumed = profile(2).copy(channelCountAssumed = true)
        assertTrue(widePcmCapabilityWitnesses(listOf(assumed)).isEmpty())
        assertTrue(widePickerAdmittedPairs(listOf(assumed), quirks).pairs.isEmpty())
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(48_000, 16), listOf(assumed)))
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(depthBits = 16), listOf(assumed)))
        assertTrue("Auto stays a lawful reset", wideOutputTargetIsAdmissible(WideOutputTarget.AUTO, listOf(assumed)))

        val declared = profile(1, alt = 2).copy(sampleRates = setOf(44_100), bitResolution = 24, subslotSize = 3)
        val both = listOf(assumed, declared)
        // G2: the assumed-stereo alternate still makes the wire stereo (wideWireChannelCount reads the unfiltered list), so the
        // declared mono alternate is off the wire and offers nothing, as the classifier would refuse it.
        assertTrue(widePickerAdmittedPairs(both, quirks).pairs.isEmpty())
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(44_100, 24), both))
        assertFalse("the assumed alternate's pair is not borrowed", wideOutputTargetIsAdmissible(WideOutputTarget(48_000, 16), both))
        // Playback itself is not narrowed by the projection: the stereo source still plays through the assumed alternate.
        assertTrue(classify(listOf(assumed), 2, WideOutputTarget.AUTO) is RegimeSelection.Selected)
    }

    /**
     * TA1: Presents split mono16/48k and six-channel24/96k alternates; checks crossed pairs and a
     *   crossed Annex-effective target are refused at the same predicate used by the service.
     * TA2: Separate DAC capabilities cannot be combined into an impossible selected output format.
     * TA3: Channel Witness I1/I2: desired and Annex-effective constraints require a complete witness.
     */
    @Test fun mixed_shapes_never_synthesize_crossed_pairs() {
        val profiles = listOf(profile(1), TestProfiles.alt2S24().copy(channelCount = 6, sampleRates = setOf(96_000)))
        val pairs = widePickerAdmittedPairs(profiles, quirks).pairs
        // G2: the six-channel 96k/24 alternate is off the mono wire (the DAC has no stereo alternate, mono is viable only at 48k).
        assertEquals(setOf(48_000 to 16), pairs.toSet())
        for (rate in listOf(48_000, 96_000)) for (depth in listOf(16, 24)) {
            assertEquals((rate to depth) in pairs, wideOutputTargetIsAdmissible(WideOutputTarget(rate, depth), profiles))
        }
        val desired = WideOutputTarget(48_000, 16)
        val annexEffective = desired.copy(rateHz = 96_000)
        assertTrue(wideOutputTargetIsAdmissible(desired, profiles))
        assertFalse(wideOutputTargetIsAdmissible(annexEffective, profiles))
    }

    /**
     * TA1: Exercises blacklist, unknown packer, packet geometry, decode headroom and RAW_DATA
     *   exclusions through both picker and save predicate, and verifies Auto still resets invalid intent.
     * TA2: Unusable formats remain unavailable while stale saved preferences can be cleared.
     * TA3: Channel Witness I1/I2: every existing admission stage remains binding; recovery stays explicit.
     */
    @Test fun every_admission_stage_binds_projection_and_auto_remains_recoverable() {
        val rejected = listOf(
            profile(1).copy(subslotSize = 3, bitResolution = 16),
            profile(6).copy(maxPacketSize = 1),
            profile(64).copy(sampleRates = setOf(192_000), maxPacketSize = 65535),
            profile(1).copy(formatType = DescriptorProfile.FORMAT_TYPE_RAW_DATA),
            profile(2).copy(endpointInterval = 0),
        )
        assertEquals(TrackRejectionReason.INSUFFICIENT_BUFFER_HEADROOM,
            RegimeAdmissionFilter.admit(listOf(rejected[2]), 192_000, 64, quirks).rejectionReason)
        for (p in rejected) {
            assertTrue(widePickerAdmittedPairs(listOf(p), quirks).pairs.isEmpty())
            assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(depthBits = 16), listOf(p)))
            assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget.AUTO, listOf(p)))
        }
        val blacklisted = quirks.copy(blacklistedAlternateSettings = setOf(1))
        assertTrue(widePickerAdmittedPairs(listOf(profile(1)), blacklisted).pairs.isEmpty())
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(48_000, 16), listOf(profile(1)), blacklisted))
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(-1, 7), listOf(profile(1))))
    }

    /**
     * TA1: Adds saved 88.2k to a continuous mono16/24 capability view, queries enabled depths and
     *   resolves a depth edit; checks the rate survives, while out-of-range values remain unadmitted.
     * TA2: Editing depth does not erase a valid saved rate merely because it is outside the picker ladder.
     * TA3: Channel Witness I1/I2 and continuous-rate obligation: saved exact rates use admitted witnesses.
     */
    @Test fun saved_continuous_rate_participates_in_depth_queries_and_survives_edits() {
        val profiles = listOf(profile(1).copy(continuousRange = 44_100..96_000),
            TestProfiles.alt2S24().copy(channelCount = 1, sampleRates = setOf(48_000), continuousRange = 44_100..96_000))
        val pairs = widePickerAdmittedPairs(profiles, quirks, savedRateHz = 88_200)
        assertTrue(88_200 in pairs.advertisedRates)
        assertEquals(setOf(16, 24), enabledDepths(pairs, 88_200))
        assertEquals(88_200, resolveRateAfterDepthChange(pairs, 24, 88_200))
        assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget(88_200, 24), profiles))
        val otherLadder = profiles + profile(1, 3).copy(sampleRates = setOf(88_200))
        assertTrue((88_200 to 24) in widePickerAdmittedPairs(otherLadder, quirks).pairs)
        assertFalse(100_000 in widePickerAdmittedPairs(profiles, quirks, 100_000).advertisedRates)
        assertFalse(wideOutputTargetIsAdmissible(WideOutputTarget(100_000, 24), profiles))
    }

    /**
     * TA1: Selects a mono-only pair, rejects stereo content, checks explicit mono preference and
     *   stereo fanout, then checks non-Wide classification retains its source rules. (Chosen Measure G1: the DSD-origin row is deleted; a DSD-to-PCM re-entry is now classified exactly as a PCM source, so the row repeated the stereo-rejection assertion above it.)
     * TA2: An offered format does not promise playback for incompatible tracks; existing mono playback remains intact.
     * TA3: Channel Witness I3: capability presentation does not widen actual source admission or policy scope.
     */
    @Test fun capability_union_does_not_widen_runtime_or_annex_admission() {
        val mono = listOf(profile(1))
        assertTrue(wideOutputTargetIsAdmissible(WideOutputTarget(48_000, 16), mono))
        assertTrue(classify(mono, 2) is RegimeSelection.Rejected)
        assertEquals(1, (classify(mono + profile(2, 2), 1) as RegimeSelection.Selected).streamSpec.channelCount)
        assertEquals(2, (classify(listOf(profile(2)), 1) as RegimeSelection.Selected).streamSpec.channelCount)
        for (policy in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.SOURCE_MATCHING)) {
            val baseline = classify(mono, 1, WideOutputTarget.AUTO, policy) as RegimeSelection.Selected
            val dormant = classify(mono, 1, WideOutputTarget(96_000, 24), policy) as RegimeSelection.Selected
            assertEquals(baseline.streamSpec, dormant.streamSpec)
        }
        assertTrue(annexComputeAdmissiblePcmRates(mono, quirks).isEmpty())
    }
}
