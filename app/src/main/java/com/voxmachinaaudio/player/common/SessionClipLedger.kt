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

package com.voxmachinaaudio.player.common

import java.util.concurrent.atomic.AtomicLong

/**
 * The ONE per-session carrier of clip counts, with a per-site
 * breakdown. It lives in `common/` because it is shared by the engine lane, the heretical lane and the
 * publisher, and `common/` is the only Vox surface the heretical lane may import (Segregation Rules 1-2).
 *
 * ## What a count means (one definition across every site)
 *
 * A sample is counted when **the clamp's out-of-range arm was taken for it**: its value, taken at the
 * clamp's own comparison -- after any gain and after any dither that precedes the clamp, and after the
 * rounding the clamp site itself performs -- lay outside the representable range of the clamp's target.
 * The count therefore equals "the clamp acted", never "the pre-clamp input looked loud":
 *
 * - **Dither counts.** TPDF dither is added before the clamp at every dithering site, so dither-induced
 *   saturation of a sample just inside full scale (a gain just below unity, say) is a clamp and is counted.
 *   The basis is not a pre-dither `abs(sample) > 1.0f` test (which would also count in-range samples);
 *   the actual clamp is the audible event.
 * - **Sub-LSB window (declared).** The native digital volume control compares the float value before
 *   truncation, the Kotlin sites compare the rounded integer. A native value in (max, max + 1) is counted
 *   although its truncation equals max, and a packer value that rounds to exactly max is not counted. The
 *   window is under one least-significant bit wide and moves no bit.
 * - **Not counted:** the multichannel downmixes (they run before the resampler; known issue)
 *   -- their per-stage `TransformDiagnostics.clippedSamples` is a separate, unread
 *   figure and never enters this ledger.
 * - A sample is counted at most once per site. [SessionClipCounts.total] sums clamp events across sites: a
 *   sample an earlier site clamped arrives in range at the next, but a later integer stage (the native
 *   volume control) can clamp a sample the packer left in range, so the sites are not exclusive.
 *
 * ## Roles (FORCER / DETECTOR)
 *
 * Every clamp this ledger counts is a FORCER (it changes the output). Every count is a DETECTOR (it reads
 * what the FORCER did and changes nothing). **No clamp depends on its count.** The counts are COUNT-ONLY:
 * no limiter, no level change, no output-bit change.
 *
 * ## What a nonzero count does not do
 *
 * It is a confession, not a tier. It does NOT move `LOSSLESS_PROCESSING` and does NOT enter the `diag.F2`
 * aggregation: the fidelity tier is decided before runtime, and a clamp met at runtime is witnessed here,
 * never reclassified.
 *
 * ## Ownership
 *
 * One instance per playback session, created with the session and handed to the publisher at session start
 * (a fresh instance IS the reset). The Kotlin sites add by value (the `object` singletons [packer, applier]
 * hold no per-session state); the native digital-volume-control count arrives through the transport
 * diagnostics (index 36) and is folded in by the publisher via [snapshot]. Writers are the pacing thread;
 * the reader is the publisher tick -- hence atomics.
 */
class SessionClipLedger {

    private val headroom = AtomicLong()
    private val packer = AtomicLong()
    private val hereticalPacker = AtomicLong()
    private val hereticalSource = AtomicLong()
    private val resamplerDroppedInput = AtomicLong()

    /** Engine lane: `HeadroomApplier.applyInPlace` float clamp to [-1, 1] (non-EQ float sessions). */
    fun addHeadroom(count: Long) { if (count > 0L) headroom.addAndGet(count) }

    /** Engine lane: `PcmPacker` integer clamp. */
    fun addPacker(count: Long) { if (count > 0L) packer.addAndGet(count) }

    /** Heretical lane: `HereticalPcmPacker` integer clamp (AAudio Arm 2). */
    fun addHereticalPacker(count: Long) { if (count > 0L) hereticalPacker.addAndGet(count) }

    /** Heretical lane: `HereticalPcmSource` S16 / S24 integer clamp. */
    fun addHereticalSource(count: Long) { if (count > 0L) hereticalSource.addAndGet(count) }

    /**
     * Both lanes: input frames the resampler had to DROP (a block its native side could not hold). Not a clamp: a confession of
     * lost content, carried here because this is the session's one confession carrier. It is not part of [SessionClipCounts.total].
     */
    fun addResamplerDroppedInput(count: Long) { if (count > 0L) resamplerDroppedInput.addAndGet(count) }

    /**
     * The coherent reading. [dvcClamps] is the native digital-volume-control count read from the transport
     * diagnostics at the same publication; the Kotlin sites are read here.
     */
    fun snapshot(dvcClamps: Long = 0L): SessionClipCounts = SessionClipCounts(
        dvcClamps = dvcClamps,
        headroomClamps = headroom.get(),
        packerClamps = packer.get(),
        hereticalPackerClamps = hereticalPacker.get(),
        hereticalSourceClamps = hereticalSource.get(),
        resamplerDroppedInputFrames = resamplerDroppedInput.get(),
    )
}

/**
 * The published reading of a [SessionClipLedger] (see its KDoc for the count definition and the roles).
 * Per-session; reset at session start (a new ledger). All zero means no clamp was met at any counted site.
 */
data class SessionClipCounts(
    /** Native digital volume control (`ApplyGain`) saturations, all five subslot arms. */
    val dvcClamps: Long = 0L,
    /** `HeadroomApplier` float clamp to [-1, 1] (engine lane). */
    val headroomClamps: Long = 0L,
    /** `PcmPacker` integer clamp (engine lane). */
    val packerClamps: Long = 0L,
    /** `HereticalPcmPacker` integer clamp (heretical lane). */
    val hereticalPackerClamps: Long = 0L,
    /** `HereticalPcmSource` S16 / S24 integer clamp (heretical lane). */
    val hereticalSourceClamps: Long = 0L,
    /** Input frames the resampler dropped (either lane): lost content, confessed beside the clamps; NOT part of [total]. */
    val resamplerDroppedInputFrames: Long = 0L,
) {
    /** Sum of every counted site. */
    val total: Long
        get() = dvcClamps + headroomClamps + packerClamps + hereticalPackerClamps + hereticalSourceClamps
}
