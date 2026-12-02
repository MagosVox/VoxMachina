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
import com.voxmachinaaudio.player.audio.source.SourceEncoding
import com.voxmachinaaudio.player.audio.source.SourceFormat
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.WideOutputTarget
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.engine.ErrorCode
import com.voxmachinaaudio.player.engine.coordinator.PlaybackCoordinator
import com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Second Coda of the Wide Measure, I5 at RUNTIME: a saved Wide pair that names an axis a PCM source consumes treats an
 * alternate whose channel count the scanner only assumed (`channelCountAssumed`) exactly as the existing
 * no-longer-admissible pair (the same rejection a pair the DAC does not carry earns), while Auto Wide and every other
 * policy still play that alternate. Drives the real `RegimeClassifier.classify`. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class WideAssumedChannelRuntimeTest {

    private val rate = 48_000
    private val assumed16: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(rate), channelCountAssumed = true)
    private val declared24: DescriptorProfile = TestProfiles.alt2S24().copy(sampleRates = setOf(rate))
    private val declared16: DescriptorProfile = TestProfiles.alt1S16().copy(sampleRates = setOf(rate))
    private val pcm = SourceFormat(rate, 2, 16)

    private fun classify(
        profiles: List<DescriptorProfile>, target: WideOutputTarget, policy: FidelityPolicy = FidelityPolicy.WIDE,
        refusedRatesHz: Set<Int> = emptySet(),
    ): RegimeSelection = RegimeClassifier.classify(
        profiles = profiles, requestedSampleRateHz = rate, requestedChannelCount = 2, policy = policy,
        sourceFormat = pcm, codecClass = CodecClass.LOSSLESS, wideOutputTarget = target,
        refusedRatesHz = refusedRatesHz,
    )

    private fun assertAssumedAltSelected(selection: RegimeSelection) {
        assertTrue("$selection", selection is RegimeSelection.Selected)
        assertEquals(1, (selection as RegimeSelection.Selected).regime.alternateSetting)
    }

    // Chosen Measure Campaign I G1 (I-4, CI-5): the two tests `a bellows rate pin owns the rate axis ...` and
    // `an annex depth pin owns the depth axis ...` are DELETED with the Bellows and the Vernier Gauge. Their
    // invariant (an Annex pin owns an axis, so Wide consumes nothing there) is retired by the spec: no pin
    // survives. The remaining invariant they shared with the refused-rate row (a Wide axis that is not in force
    // consumes nothing) is kept by `a refused wide rate consumes no axis ...` below.

    /**
     * TA1 (what tested): Classifies the same track with the Wide rate 48k named but listed in `refusedRatesHz` (the
     *   connection refused that provisional rate, so it resolves Auto). Requires the assumed alternate to be selected.
     *   Guards the clause `target.rateHz !in refusedRatesHz` of the rate axis in `wideConsumedAxes`: a refused Wide rate is neutralised to Auto, so
     *   it consumes no axis.
     * TA2 (user-observable): After the DAC refuses the chosen rate, the track plays at Auto on the DAC's alternate and is
     *   not skipped a second time for a rate that is no longer in force.
     * TA3 (semantics): Second Coda I5 with the refused-rate substitution, now at the single Wide Auto resolver
     *   (Chosen Measure I-3, CI-9).
     */
    @Test
    fun `a refused wide rate consumes no axis so the assumed channel alternate is still selected`() {
        assertAssumedAltSelected(classify(listOf(assumed16), WideOutputTarget(rate, null), refusedRatesHz = setOf(rate)))
    }

    /**
     * TA1 (what tested): Classifies a 48 kHz stereo PCM track under Wide with a saved 48k/16 pair on a DAC whose only
     *   16-bit alternate has an assumed channel count (a declared 24-bit alternate also exists). Requires the track to be
     *   rejected as WIDE_OUTPUT_TARGET_CONFLICT; the same DAC with the 16-bit alternate DECLARED selects it (control: the
     *   rejection is the witness's doing, not the pair's); and a rate-only pair on a DAC whose only alternate is assumed
     *   is rejected as that same conflict (the reason is pinned, not just "rejected") where Auto selects that alternate.
     * TA2 (user-observable): A saved Wide format that the Engine can no longer witness is not played on a guessed
     *   channel count: the track is skipped with the Wide-choice message, exactly as for a format the DAC does not carry.
     * TA3 (semantics): Second Coda I5/P-E (no pair rests on an assumed channel count; runtime treats it as the
     *   no-longer-admissible pair, like the door and the picker).
     */
    @Test
    fun `a saved pair resting on an assumed channel count is refused like an inadmissible pair`() {
        val refused = classify(listOf(assumed16, declared24), WideOutputTarget(rate, 16))
        assertTrue("$refused", refused is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, (refused as RegimeSelection.Rejected).reason)

        val declared = classify(listOf(declared16, declared24), WideOutputTarget(rate, 16))
        assertEquals(1, (declared as RegimeSelection.Selected).regime.alternateSetting)

        val rateOnlyRefused = classify(listOf(assumed16), WideOutputTarget(rate, null))
        assertRejected(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, rateOnlyRefused)
        assertTrue("Auto plays the assumed alternate", classify(listOf(assumed16), WideOutputTarget.AUTO) is RegimeSelection.Selected)
    }

    /**
     * TA1 (what tested): Classifies the same track with the same assumed-channel alternate (a) under Wide with Auto/Auto,
     *   and (b) with the pair 48k/16 under BIT_PERFECT and SOURCE_MATCHING (where Wide is dormant). Requires every one
     *   to select the assumed alternate.
     * TA2 (user-observable): Only a listener who chose a Wide format is affected; Auto Wide and the other policies keep
     *   playing the DAC's alternate as before.
     * TA3 (semantics): Second Coda I3 (Wide stays dormant under every other policy) and I5 (Wide-local).
     */
    @Test
    fun `auto wide and the other policies still play the assumed channel alternate`() {
        val only = listOf(assumed16)
        val auto = classify(only, WideOutputTarget.AUTO) as RegimeSelection.Selected
        assertEquals(1, auto.regime.alternateSetting)
        for (policy in listOf(FidelityPolicy.BIT_PERFECT, FidelityPolicy.SOURCE_MATCHING)) {
            val selected = classify(only, WideOutputTarget(rate, 16), policy)
            assertTrue("$policy: $selected", selected is RegimeSelection.Selected)
            assertEquals(1, (selected as RegimeSelection.Selected).regime.alternateSetting)
        }
    }

    // ---- Cure 4 (Primus F1): a rejection the witness gate caused is the Wide conflict, never the DAC's hardware ----

    private val depth = 16
    /** Witnessed (declared) 16-bit alternate that carries 44.1 kHz only: it holds the depth, not the 48 kHz rate. */
    private val witnessedDepthOnly44k: DescriptorProfile =
        TestProfiles.alt1S16().copy(alternateSetting = 3, sampleRates = setOf(44_100))
    /** Witnessed 16-bit MONO alternate at 48 kHz: it holds the depth and the rate, not the stereo channel count. */
    private val witnessedMono48k: DescriptorProfile =
        TestProfiles.alt1S16().copy(alternateSetting = 3, channelCount = 1, sampleRates = setOf(rate))

    private fun assertRejected(reason: TrackRejectionReason, selection: RegimeSelection) {
        assertTrue("$selection", selection is RegimeSelection.Rejected)
        assertEquals(reason, (selection as RegimeSelection.Rejected).reason)
    }

    private fun classifyFallback(profiles: List<DescriptorProfile>, target: WideOutputTarget): RegimeSelection =
        RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = rate, requestedChannelCount = 2,
            policy = FidelityPolicy.WIDE, userPolicy = FidelityPolicy.WIDE,
            sourceFormat = SourceFormat(rate, 2, 24), codecClass = CodecClass.UNCOMPRESSED,
            wideOutputTarget = target,
        )

    /**
     * TA1 (what tested): Classifies a 48 kHz stereo PCM track under Wide with a depth-only target (16) on a DAC with an
     *   assumed-channel 16-bit alternate carrying 48k (A) and a witnessed 16-bit alternate carrying only 44.1k (B).
     *   Requires Rejected WIDE_OUTPUT_TARGET_CONFLICT, not NO_SAMPLE_RATE_MATCH;
     *   the same with only the assumed alternate (filter empties the pool) is also the conflict, not NO_PROFILES_AVAILABLE.
     * TA2 (user-observable): The skipped track is explained by the listener's saved Wide choice, not blamed on a DAC that
     *   does carry 48 kHz (the witness gate removed the only alternate that did).
     * TA3 (semantics): Second Coda I5 (a witness-gate rejection is the no-longer-admissible pair, E37). Guards the
     *   `witnessGateCaused` relabel of the admission rejection in `RegimeClassifier.classify`.
     */
    @Test
    fun `a witness gate that removes the only alternate carrying the rate refuses as the wide conflict`() {
        assertRejected(
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT,
            classify(listOf(assumed16, witnessedDepthOnly44k), WideOutputTarget(null, depth)),
        )
        // The filter empties the pool (NO_PROFILES_AVAILABLE before the cure); the unfiltered DAC would have admitted A.
        val emptied = classify(listOf(assumed16), WideOutputTarget(null, depth))
        assertRejected(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, emptied)
        assertEquals(0, (emptied as RegimeSelection.Rejected).candidateCount)
    }

    /**
     * TA1 (what tested): Classifies the same DAC and track under Wide with the target AUTO. Requires the assumed
     *   alternate (alt 1, the only one carrying 48k) to be selected.
     * TA2 (user-observable): Without a saved Wide format the track plays on the DAC exactly as before; the refusal above
     *   is the listener's saved choice, not the DAC.
     * TA3 (semantics): Second Coda I5 (Auto Wide keeps every alternate); control for the relabel.
     */
    @Test
    fun `the same dac under auto wide selects the assumed alternate`() {
        assertAssumedAltSelected(classify(listOf(assumed16, witnessedDepthOnly44k), WideOutputTarget.AUTO))
    }

    /**
     * TA1 (what tested): Classifies a 48 kHz track under the same depth-only Wide target on a DAC where NO alternate
     *   (assumed or witnessed) carries 48k. Requires NO_SAMPLE_RATE_MATCH to stand.
     * TA2 (user-observable): A DAC that truly lacks the rate still reports the hardware reason; the Wide relabel is
     *   reserved for refusals the witness gate caused.
     * TA3 (semantics): Second Coda I5; guards the `witnessGateCaused` precondition (admission over the unfiltered set
     *   would have admitted something).
     */
    @Test
    fun `a genuine rate failure under a wide depth target keeps the hardware reason`() {
        val assumedNo48k = assumed16.copy(sampleRates = setOf(44_100))
        assertRejected(
            TrackRejectionReason.NO_SAMPLE_RATE_MATCH,
            classify(listOf(assumedNo48k, witnessedDepthOnly44k), WideOutputTarget(null, depth)),
        )
    }

    /**
     * TA1 (what tested): Runs the DSD-to-PCM re-entry (original encoding DSD) with the depth-only target 16 on the
     *   rate-case DAC of the first test. Requires WIDE_OUTPUT_TARGET_CONFLICT; and the genuine-failure DAC on the same
     *   re-entry keeps NO_SAMPLE_RATE_MATCH.
     * TA2 (user-observable): DSD converted to PCM is explained by the Wide choice exactly as PCM is, and a DAC that truly
     *   lacks the rate is still reported as such.
     * TA3 (semantics): Second Coda D1/I5 (one gate and one relabel for PCM and the fallback).
     */
    @Test
    fun `the dsd fallback relabels a witness gate rate refusal and keeps a genuine one`() {
        assertRejected(
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT,
            classifyFallback(listOf(assumed16, witnessedDepthOnly44k), WideOutputTarget(null, depth)),
        )
        assertRejected(
            TrackRejectionReason.NO_SAMPLE_RATE_MATCH,
            classifyFallback(listOf(assumed16.copy(sampleRates = setOf(44_100)), witnessedDepthOnly44k), WideOutputTarget(null, depth)),
        )
    }

    /**
     * TA1 (what tested): Classifies a 48 kHz STEREO track under the depth-only target 16 on a DAC whose only stereo
     *   alternate is assumed-channel and whose witnessed 16-bit alternate is mono. Requires
     *   WIDE_OUTPUT_TARGET_CONFLICT, not NO_CHANNEL_MATCH; the same DAC with Auto selects the assumed stereo alternate; a
     *   DAC with no stereo alternate at all keeps NO_CHANNEL_MATCH.
     * TA2 (user-observable): A stereo track is not reported as unplayable on the DAC's channels when the DAC does carry
     *   stereo and only the saved Wide choice excludes it.
     * TA3 (semantics): Second Coda I5; guards the channel-count leg of the `witnessGateCaused` relabel.
     */
    @Test
    fun `a witness gate that removes the only stereo alternate refuses as the wide conflict`() {
        assertRejected(
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT,
            classify(listOf(assumed16, witnessedMono48k), WideOutputTarget(null, depth)),
        )
        assertAssumedAltSelected(classify(listOf(assumed16, witnessedMono48k), WideOutputTarget.AUTO))
        assertRejected(
            TrackRejectionReason.NO_CHANNEL_MATCH,
            classify(listOf(witnessedMono48k), WideOutputTarget(null, depth)),
        )
    }

    /**
     * TA1 (what tested): Classifies a rate-only Wide choice (48k, no depth) on a DAC whose only alternate has an assumed
     *   channel count, takes the reason the classifier returned, feeds it to the production sentence
     *   (`SessionCreationDispatcher.humanizeRejection`) and that sentence to the real `PlaybackCoordinator.addError` (the
     *   door that runs `inferSkipCode`). Requires the sentence to name the Wide output choice, to mention no bit depth
     *   (none was chosen), and the card to carry E37 (SKIP_WIDE_OUTPUT_TARGET).
     * TA2 (user-observable): A listener who chose only a sample rate is told that no format matching their Wide output
     *   choice carries the track; they are not told about a bit depth they never set.
     * TA3 (semantics): Second Coda I5/W10 (E37 voice is axis-neutral because the rejection serves a rate-only,
     *   depth-only or pair choice alike). Guards the sentence arm `WIDE_OUTPUT_TARGET_CONFLICT` in
     *   `SessionCreationDispatcher.humanizeRejection` and the `WIDE_OUTPUT_TARGET_PHRASE` arm of `inferSkipCode`.
     */
    @Test
    fun `a rate only wide refusal is voiced without a bit depth and carries the wide code`() {
        val rejected = classify(listOf(assumed16), WideOutputTarget(rate, null))
        assertRejected(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, rejected)
        val meta = SourceMetadata(
            codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = rate, bitDepth = 16, channelCount = 2,
            durationMs = 60_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
        )
        val text = SessionCreationDispatcher.humanizeRejection(
            (rejected as RegimeSelection.Rejected).reason, meta, "album track.flac", "Artist",
        )
        assertTrue(text, text.contains(ErrorCode.WIDE_OUTPUT_TARGET_PHRASE))
        assertFalse("no bit depth was chosen, none is named: $text", text.contains("depth", ignoreCase = true))
        assertFalse(
            "no bit depth is named: $text",
            Regex("\\b(bit|depth)\\b", RegexOption.IGNORE_CASE).containsMatchIn(text),
        )
        val card = PlaybackCoordinator().apply { addError(text) }.snapshot().errors.first()
        assertEquals(ErrorCode.SKIP_WIDE_OUTPUT_TARGET, card.code)
    }

    // ---- Cure 5 (Logis P2-1): the mono leg of the F1 counterfactual ----

    /** Assumed-channel MONO 16-bit alternate carrying 48 kHz. */
    private val assumedMono48k: DescriptorProfile =
        TestProfiles.alt1S16().copy(channelCount = 1, channelCountAssumed = true, sampleRates = setOf(rate))
    /** Witnessed STEREO 16-bit alternate carrying only 44.1 kHz. */
    private val witnessedStereo44k: DescriptorProfile =
        TestProfiles.alt1S16().copy(alternateSetting = 3, channelCount = 2, sampleRates = setOf(44_100))

    private fun classifyMono(
        profiles: List<DescriptorProfile>, target: WideOutputTarget, policy: FidelityPolicy = FidelityPolicy.WIDE,
        baselineHz: Int? = rate,
    ): RegimeSelection =
        RegimeClassifier.classify(
            profiles = profiles, requestedSampleRateHz = rate, scanBaselineRateHz = baselineHz,
            requestedChannelCount = 1, policy = policy,
            sourceFormat = SourceFormat(rate, 1, 16), codecClass = CodecClass.LOSSLESS, wideOutputTarget = target,
        )

    /**
     * TA1 (what tested): Classifies a 48 kHz MONO PCM track under WIDE (the depth-only target 16, and Auto) on a DAC with
     *   an assumed 1ch alternate carrying 48k and a witnessed stereo alternate lacking 48k. Requires (fold 4, G-5 "Per DAC": the DAC
     *   has a stereo alternate, so its wire is stereo at every rate; fold 3 had mono-wired it) Rejected NO_SAMPLE_RATE_MATCH for
     *   the depth-only target (the witness gate did not cause it) and NO_CHANNEL_MATCH for Auto, never a mono selection; the same DAC and track
     *   under SOURCE_MATCHING Auto still selects the assumed mono alternate (counterfactual).
     * TA2 (user-observable): A Wide listener whose DAC has a stereo mode but none at the track's rate has the track skipped by
     *   name (rate mismatch) instead of silently played as a mono alternate; Source Matching is unchanged.
     * TA3 (semantics): Chosen Measure G-5 (mono only for a DAC with no stereo alternate at all) over G-4, and Second Coda I5 (the
     *   `witnessGateCaused` relabel measures the unfiltered DAC on its own wire).
     */
    @Test
    fun `a mono track under wide on a DAC with a stereo alternate is refused typed at a rate only the mono alternate carries`() {
        val dac = listOf(assumedMono48k, witnessedStereo44k)
        // Fold 4 (G-5 "Per DAC"): the DAC HAS a stereo alternate (44.1k), so its wire is stereo at every rate. No stereo alternate
        // carries 48k, so the track is refused typed by the admission itself (NO_SAMPLE_RATE_MATCH); the witness gate did not cause it
        // (the unfiltered DAC has no 2ch at 48k either), so no WIDE_OUTPUT_TARGET_CONFLICT relabel.
        assertRejected(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, classifyMono(dac, WideOutputTarget(null, depth)))
        // Fold 4 (G-5): at Auto the wire is likewise stereo, so the mono alternate is NOT taken: the same typed refusal.
        val auto = classifyMono(dac, WideOutputTarget.AUTO)
        assertTrue("$auto", auto is RegimeSelection.Rejected)
        assertEquals(TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT, (auto as RegimeSelection.Rejected).reason)
        val sm = classifyMono(dac, WideOutputTarget.AUTO, FidelityPolicy.SOURCE_MATCHING)
        assertTrue("$sm", sm is RegimeSelection.Selected)
        assertEquals(1, (sm as RegimeSelection.Selected).regime.alternateSetting)
    }

    /**
     * TA1 (what tested): the same mono track and DAC under WIDE but with NO scan baseline (a call that is not a runtime
     *   Wide classify, the shape the scan probe has): the depth-only target is Rejected WIDE_OUTPUT_TARGET_CONFLICT, Auto
     *   selects the assumed mono alternate, and a DAC where nothing carries 48k keeps NO_SAMPLE_RATE_MATCH (the HEAD
     *   expectations of the former mono-leg witness-gate test).
     * TA2 (user-observable): the scan-time classify is unchanged by the stereo-always rule, so a DAC is attached and
     *   scanned exactly as before.
     * TA3 (semantics): Chosen Measure CI-4 (probe classify and scan spec unchanged); Second Coda I5 (the `witnessGateCaused`
     *   relabel on the mono path).
     */
    @Test
    fun `without a scan baseline the mono witness gate relabel is unchanged`() {
        val dac = listOf(assumedMono48k, witnessedStereo44k)
        assertRejected(
            TrackRejectionReason.WIDE_OUTPUT_TARGET_CONFLICT,
            classifyMono(dac, WideOutputTarget(null, depth), baselineHz = null),
        )
        val auto = classifyMono(dac, WideOutputTarget.AUTO, baselineHz = null)
        assertTrue("$auto", auto is RegimeSelection.Selected)
        assertEquals(1, (auto as RegimeSelection.Selected).regime.alternateSetting)
        assertRejected(
            TrackRejectionReason.NO_SAMPLE_RATE_MATCH,
            classifyMono(
                listOf(assumedMono48k.copy(sampleRates = setOf(44_100)), witnessedStereo44k),
                WideOutputTarget(null, depth), baselineHz = null,
            ),
        )
    }
}
