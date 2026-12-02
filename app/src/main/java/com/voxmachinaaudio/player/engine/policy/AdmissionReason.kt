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

package com.voxmachinaaudio.player.engine.policy

/**
 * Human-readable, machine-matchable reasons for admission decisions.
 *
 * Each reason explains why a source was accepted, rejected, or marked
 * as requiring transformation. Used in diagnostics and future UI reporting.
 */
enum class AdmissionReason(val message: String) {


    /** Source is stereo, matches stereo session target. */
    STEREO_MATCH("Source is stereo, matches session target"),

    /** Source is mono, matches mono session target. */
    MONO_MATCH("Source is mono, matches mono session target"),

    /** Source channel count matches session target (generic). */
    CHANNEL_COUNT_MATCH("Source channel count matches session target"),

    /** Source sample rate matches session target. */
    SAMPLE_RATE_MATCH("Source sample rate matches session target"),

    /** Source bit depth indicates a PCM encoding normalizable to float32. */
    PCM_ENCODING_SUPPORTED("Source bit depth indicates normalizable PCM encoding"),

    /**
     * Source is assumed interleaved. No channel-layout metadata is
     * available from the decode path; all PCM is treated as simple interleaved.
     * Informational, not a gate.
     */
    INTERLEAVED_LAYOUT_ASSUMED("Source assumed interleaved; no channel layout metadata available"),


    /** Source reports zero channels; structurally invalid. */
    ZERO_CHANNELS("Source reports zero channels; invalid"),

    /** Source reports zero sample rate; structurally invalid. */
    ZERO_SAMPLE_RATE("Source reports zero sample rate; invalid"),

    /** Source bit depth is not 16 or 32; PCM normalization may fail. */
    UNSUPPORTED_BIT_DEPTH("Source bit depth is not 16 or 32; PCM normalization may fail"),

    /** Source channel layout is unknown or unsupported for downmix. */
    UNSUPPORTED_CHANNEL_LAYOUT("Source channel layout is unknown or unsupported for downmix"),

    /** Source has fewer channels than target; upmix not supported. */
    INSUFFICIENT_CHANNELS("Source has fewer channels than target; upmix not supported"),

    /**
     * The sample-rate conversion to the session target would need more working memory than the
     * resampler's per-handle ceiling (the sole refusal ground).
     * Reaches E23 SKIP_UNSUPPORTED as a typed refusal: [SourceAdmissionPolicy] returns it with a
     * [com.voxmachinaaudio.player.audio.transform.ResamplerBuildRefusedException] built from the two rates, and each
     * door that refuses a track (the cold-start probe, the queue's pipeline-build and prewarm probes, the transformation
     * factory) surfaces that exception: the cold-start door hands it to `SessionCreationDispatcher.humanizeSessionError`
     * directly; the pipeline-build and prewarm doors and the factory THROW it, their callers catch, and the cold-start
     * door re-probes and surfaces it the same way. The class is keyed to E23; no string inference is involved.
     */
    RESAMPLER_MEMORY_CEILING("resampler memory ceiling"),

    /**
     * The native layer answered a resampler build with no handle for a reason other than the memory ceiling
     * (an invalid argument or an allocation failure). Raised by the resampler's own constructor, never by admission;
     * a build that yields no handle is a typed refusal, not a source that yields zeros.
     */
    RESAMPLER_BUILD_FAILED("resampler could not be built"),


    /** Source is mono; requires duplication to stereo. */
    MONO_SOURCE("Source is mono; requires duplication to stereo"),

    /** Source has >2 channels; requires downmix to stereo. */
    MULTICHANNEL_SOURCE("Source has >2 channels; requires downmix to stereo"),

    /** Source is stereo on a Wide mono wire (a DAC with no stereo alternate); requires a fold to mono. */
    STEREO_SOURCE("Source is stereo; the DAC's one wire channel requires a fold to mono"),

    /** Source sample rate does not match session target; requires resampling. */
    SAMPLE_RATE_MISMATCH("Source sample rate does not match session target; requires resampling"),
}
