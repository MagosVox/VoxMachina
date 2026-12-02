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

import com.voxmachinaaudio.player.audio.StreamSpec
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.FidelityPolicy

/*
 * Integer-bypass eligibility: the ONE statement of the rule.
 *
 * Four readers decide "may this source reach the DAC as integer bytes": the classifier's BIT_PERFECT gate, the build's two admission paths
 * (a prewarmed pipeline, and the source metadata), and the prewarm side. Separate copies of the channel rule drift (a prewarm
 * copy demanding equal channel counts refuses a mono next track on a stereo spec that the build
 * would admit, losing the gapless join), so every reader asks here.
 *
 * The package sits at the foot of the layering: the classifier (this package), the dispatcher (session) and
 * the queue bridge (queue) all depend on the package already, and this file depends only on the audio value types and `common`.
 */

/**
 * The channel rule, and its single spelling: a mono source fanned out to a stereo wire is the one lawful
 * channel mismatch (byte duplication, bijective per channel, no arithmetic).
 */
internal fun monoDupeFanOut(sourceChannelCount: Int, wireChannelCount: Int): Boolean =
    sourceChannelCount == 1 && wireChannelCount == 2

/** True when the wire carries the source's channels as they are, or as the lawful mono fan-out ([monoDupeFanOut]). */
internal fun integerBypassChannelsAdmit(sourceChannelCount: Int, wireChannelCount: Int): Boolean =
    sourceChannelCount == wireChannelCount || monoDupeFanOut(sourceChannelCount, wireChannelCount)

/**
 * The shape clauses of integer bypass: the bit depth, the sample rate and the channel rule
 * ([integerBypassChannelsAdmit]) of a source (or of a prewarmed pipeline built from one) against the
 * session [spec]. [integerBypassEligible] is this plus the policy and the codec class. A prewarmed integer
 * pipeline exists only for a source that passed those at prewarm time, so the build's pipeline path asks
 * the shape alone.
 */
internal fun integerBypassShapeMatches(
    sampleRateHz: Int,
    bitDepth: Int,
    channelCount: Int,
    spec: StreamSpec,
): Boolean =
    bitDepth == spec.bitResolution &&
        sampleRateHz == spec.sampleRateHz &&
        integerBypassChannelsAdmit(channelCount, spec.channelCount)

/**
 * The core predicate: may [source] reach the DAC as integer bypass on [spec] under [policy]?
 *
 * BIT_PERFECT alone (identity: the integer path IS the bit-perfect path, decided by name); a source with a
 * known bit depth and a LOSSLESS or UNCOMPRESSED codec class; and the shape clauses ([integerBypassShapeMatches]).
 * The digital volume plays no part (DVC rides the post-reservoir gain stage).
 *
 * The build takes the session's `assemblyPolicy`; the prewarm side takes the active policy.
 */
internal fun integerBypassEligible(
    policy: FidelityPolicy,
    source: SourceMetadata?,
    spec: StreamSpec,
): Boolean {
    if (policy != FidelityPolicy.BIT_PERFECT || source == null) return false
    val bitDepth = source.bitDepth ?: return false
    if (source.codecClass != CodecClass.LOSSLESS && source.codecClass != CodecClass.UNCOMPRESSED) return false
    return integerBypassShapeMatches(source.sampleRateHz, bitDepth, source.channelCount, spec)
}

/**
 * The shape of the session that is playing when a prewarm is staged, as far as the integer swap cares.
 * A swap into an integer session lands in the active swappable with no channel re-check, so the prewarm
 * must decide the channel question up front, per shape.
 */
internal enum class ActiveIntegerShape {
    /** An integer session wrapping a mono-to-stereo fan-out (its swappable is the persistent wrapper). */
    MONO_DUPE,

    /**
     * An integer session carrying its channels as they are. The name follows the common stereo case; a mono
     * source carried 1:1 on a mono DAC is this shape too, and is treated alike (the next source must carry the
     * spec's channels as they are).
     */
    STEREO_INTEGER,

    /** A float, DSD, modulated or any other non-integer session, or no session: the next build is a regime break. */
    NOT_INTEGER_OR_NONE,
}

/**
 * The prewarm wrapper over the core verdict [eligible] ([integerBypassEligible]); the swap concern stays out of the core.
 *
 * - [ActiveIntegerShape.STEREO_INTEGER]: the raw source is swapped into the active swappable with no channel
 *   re-check, so the next source must carry the spec's channels as they are. A mono next track on a stereo
 *   spec is DENIED (it would land unwrapped).
 * - [ActiveIntegerShape.MONO_DUPE]: the swap lands inside the persistent mono-to-stereo wrapper, so only a mono
 *   next source is admitted (a stereo one would be staged under a mono-dupe wrapper).
 * - [ActiveIntegerShape.NOT_INTEGER_OR_NONE]: the transition is a regime break; the payload is adopted by the
 *   integer build, which wraps a mono source itself. The core verdict stands.
 */
internal fun prewarmAdmits(
    eligible: Boolean,
    activeShape: ActiveIntegerShape,
    sourceChannelCount: Int,
    specChannelCount: Int,
): Boolean = eligible && when (activeShape) {
    ActiveIntegerShape.MONO_DUPE -> sourceChannelCount == 1
    ActiveIntegerShape.STEREO_INTEGER -> sourceChannelCount == specChannelCount
    ActiveIntegerShape.NOT_INTEGER_OR_NONE -> true
}

/**
 * The swap-time channel re-check (defence in depth): a raw integer source may
 * replace the active swappable only when it carries the same raw channel count as the source it replaces
 * ([activeRawChannelCount], the swappable's current source). Equal counts keep a mono-dupe session mono under its
 * persistent wrapper and a stereo session stereo; a raw mono source in a stereo wire, or the reverse, is
 * corruption, so the swap is refused and the track takes the cold / regime-break path.
 */
internal fun integerSwapChannelsLawful(activeRawChannelCount: Int, incomingRawChannelCount: Int): Boolean =
    activeRawChannelCount == incomingRawChannelCount
