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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.audio.transform.ChannelLayout
import com.voxmachinaaudio.player.engine.policy.TransformationRequirement

/**
 * Pure CHANNEL CONFORM display-copy derivation for the sacred Pipeline Card.
 *
 * Extracted so the mapping from session-static
 * `channelTransforms` truth to the row's label/value/caveat is exercised directly by a unit
 * test against the REAL function the composable calls (path-level proof;
 * primitive-helper tests prove nothing about the boundary),
 * mirroring the precedent set by [HereticalSourceDecodeCopy.kt] and [PenitentPostureCopy.kt]
 * for the heretical card's copy seams.
 *
 * The unsuffixed strings are NOT new copy — they mirror the already-shipped heretical CHANNEL CONFORM
 * row strings (`HereticalChannelConformCopy.kt`) verbatim; the Wide rows add a fixed-gain suffix
 * that the heretical path has no counterpart for. That mirroring is truthful
 * for the sacred path, not merely convenient: [com.voxmachinaaudio.player.audio.transform
 * .TransformationFactory] (`:85`) infers channel layout via the same
 * [ChannelLayout.inferFromChannelCount] the heretical factory uses, and
 * [com.voxmachinaaudio.player.audio.transform.MultichannelToStereoPcmSource] applies the
 * same [com.voxmachinaaudio.player.audio.transform.DownmixCoefficients] — including the
 * same explicit LFE drop on 5.1 — as the heretical downmix. Same inference, same coefficients,
 * same LFE law: the same words are true on both paths.
 *
 * **Mutual exclusivity (both-flavors-impossible).** [TransformationRequirement
 * .DUPLICATE_MONO_TO_STEREO] and [TransformationRequirement.DOWNMIX_TO_STEREO] can never both
 * appear in the same session's `channelTransforms`: `SourceAdmissionPolicy.evaluateChannelCount`
 * (`:105-136`) is a single exhaustive `when` over `(sourceChannels, targetChannels)` whose
 * mono-dupe branch (`sourceChannels == 1 && targetChannels == 2`) and downmix branch
 * (`sourceChannels > targetChannels`) are structurally disjoint conditions on the same
 * `sourceChannels` value — a source is either exactly 1-channel-into-stereo or
 * wider-than-target, never both in the same evaluation. [deriveSacredChannelConform] checks
 * the mono-dupe transform first and returns early, so even a (structurally unreachable) list
 * containing both requirements would report only the mono-dupe row — an honest degradation,
 * not a crash.
 */

/**
 * Derived CHANNEL CONFORM row content for the sacred Pipeline Card.
 *
 * @property label Row label — "Duplicate" for the lossless mono fan-out, "Downmix" for the
 *   lossy multichannel-to-stereo downmix.
 * @property value Row value — the conform action, e.g. "Mono → stereo",
 *   "5.1 → stereo · LFE dropped".
 * @property showOrderCaveat Whether the "Order" caveat sub-row should render at all. True only
 *   for multichannel downmix — the mono fan-out (a single channel duplicated to two) carries no
 *   order to assume or witness.
 * @property orderWitnessed Confession collapse:
 *   true iff [showOrderCaveat] AND the layout above was derived from a WITNESSED DSDIFF
 *   declared channel order, never the count-only [ChannelLayout.inferFromChannelCount]
 *   assumption. Drives the caveat row TEXT (not its visibility): `true` → "Witnessed (declared
 *   in file)"; `false` → unchanged "Assumed (channel count only)". Always `false` when
 *   [showOrderCaveat] is `false` (no row rendered, so the flag is moot). DSDIFF-only — every
 *   other multichannel cohort (DSF, WavPack, or a DFF with no witnessed order) keeps the
 *   "Assumed" wording.
 */
internal data class SacredChannelConform(
    val label: String,
    val value: String,
    val showOrderCaveat: Boolean,
    val orderWitnessed: Boolean = false,
)

/**
 * Derive the CHANNEL CONFORM row content from session-static truth, or `null` when the stage
 * is inoperative (no channel-shape transform was applied — the composable must
 * compose nothing in this case, so the card stays unchanged for BP/stereo-direct
 * /DSD sessions).
 *
 * @param channelTransforms `RenderTruth.PcmRender.channelTransforms` — the phase-0 channel-shape
 *   transforms [com.voxmachinaaudio.player.audio.transform.TransformationFactory] applied,
 *   named by `SourceAdmissionPolicy`.
 * @param sourceChannelCount `SourceMetadata.channelCount` — the untransformed source's channel
 *   count, read BEFORE conform (mirrors `HereticalSessionFactory`'s capture-before-conform
 *   discipline — after conform the channel count is always 2, so the pre-conform count must be
 *   threaded in separately, not re-derived from the post-conform render).
 * @param dsdiffChannelOrderWitnessed `RenderTruth.PcmRender.dsdiffChannelOrderWitnessed`
 *   true iff this session's declared DSDIFF channel order was WITNESSED (resolved),
 *   never assumed from channel count alone. Mirrors `HereticalSessionFactory`'s
 *   `channelOrderWitnessed` collapse for the heretical arm.
 * @param wideFixedGain true iff the session was classified under Wide. Wide mixes
 *   3.0 and 5.1 down with a FIXED per-layout gain that never clips; Source Matching's downmix is the unscaled
 *   BS.775 sum with a counted clamp, and `channelTransforms` alone cannot tell the two apart. The downmix row
 *   therefore names its gain only when this is true. The fold to mono exists only under Wide (the mono wire),
 *   so its gain is always named.
 */
internal fun deriveSacredChannelConform(
    channelTransforms: List<TransformationRequirement>,
    sourceChannelCount: Int,
    dsdiffChannelOrderWitnessed: Boolean = false,
    wideFixedGain: Boolean = false,
): SacredChannelConform? {
    // Wide on a DAC with no stereo alternate folds to the one mono wire channel (Chosen Measure G-4). The fixed
    // gains are hand-figured: the fold is (L + R) * 0.5 = -6.0 dB; a 3.0 mixdown is 1/(1 + sqrt(1/2)) = 0.5858 = -4.6 dB
    // and a 5.1 mixdown 1/(1 + 2 * sqrt(1/2)) = 0.4142 = -7.7 dB, so 3.0 -> mono is -10.7 dB and 5.1 -> mono -13.7 dB.
    if (channelTransforms.contains(TransformationRequirement.FOLD_TO_MONO)) {
        val value = when (ChannelLayout.inferFromChannelCount(sourceChannelCount)) {
            ChannelLayout.THREE_POINT_ZERO -> "3.0 → mono · −10.7 dB"
            ChannelLayout.FIVE_POINT_ONE -> "5.1 → mono · LFE dropped · −13.7 dB"
            else -> "Stereo → mono · −6.0 dB"
        }
        return SacredChannelConform(
            label = "Fold",
            value = value,
            showOrderCaveat = channelTransforms.contains(TransformationRequirement.DOWNMIX_TO_STEREO),
            orderWitnessed = dsdiffChannelOrderWitnessed,
        )
    }
    if (channelTransforms.contains(TransformationRequirement.DUPLICATE_MONO_TO_STEREO)) {
        return SacredChannelConform(label = "Duplicate", value = "Mono → stereo", showOrderCaveat = false)
    }
    if (channelTransforms.contains(TransformationRequirement.DOWNMIX_TO_STEREO)) {
        val layout = ChannelLayout.inferFromChannelCount(sourceChannelCount)
        val value = when (layout) {
            ChannelLayout.THREE_POINT_ZERO -> if (wideFixedGain) "3.0 → stereo · −4.6 dB" else "3.0 → stereo"
            ChannelLayout.FIVE_POINT_ONE ->
                if (wideFixedGain) "5.1 → stereo · LFE dropped · −7.7 dB" else "5.1 → stereo · LFE dropped"
            // Any other layout inferFromChannelCount resolves (none currently) or an
            // unsupported count (structurally unreachable here — DownmixSupport already
            // gated DOWNMIX_TO_STEREO emission on a supported layout) — truthful fallback.
            else -> "${sourceChannelCount}ch → stereo"
        }
        return SacredChannelConform(
            label = "Downmix",
            value = value,
            showOrderCaveat = true,
            orderWitnessed = dsdiffChannelOrderWitnessed,
        )
    }
    return null
}
