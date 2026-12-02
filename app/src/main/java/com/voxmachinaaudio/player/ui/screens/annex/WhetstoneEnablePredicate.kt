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

package com.voxmachinaaudio.player.ui.screens.annex

import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.engine.regime.WidePcmWitness

/**
 * Pure enable-predicate for the Wright's Whetstone UI chips.
 *
 * Mirrors the structure of [shouldDitherProgramAudio] (engine layer). No Android dependencies. JVM-testable.
 *
 * The offer is sourced from the playing render ([annexActive]).
 *
 * **Design:**
 * The Burr is offered exactly where the packer dithers — i.e. every WIDE/SOURCE_MATCHING
 * session whose output lands on a sub-32-bit container ([DescriptorProfile.bitResolution]
 * is the EFFECTIVE depth: S24_IN_32 → 24, not 32, matching [PcmPacker] dispatch and
 * [packerDitherActive]).  32-bit output is excluded because [PcmPacker.packS32_LE] never
 * dithers (§PK1).
 *
 * **Two layers.** [annexActive] is the ONE offer decision: under Source Matching, with a render built under Source Matching, it
 * READS the Engine's own fact (`PcmRender.packerDitherActive`, or a decimated render's output depth) and
 * re-derives nothing; with no such render it defers to [whetstoneEnabled], the capability heuristic below, which is the
 * SOLE UI-side rule left. [whetstoneEnabled] is therefore the no-render model, not the offer's only author.
 *
 * **I-BP (PARAMOUNT):** the [annexActive] guard is the I-BP-at-UI barrier.
 * [annexActive] opens only when the intent policy is WIDE or SOURCE_MATCHING —
 * BIT_PERFECT is excluded by construction.  [whetstoneEnabled] returns `false` for
 * its `annexActive = false` argument unconditionally and before any depth logic, so BIT_PERFECT
 * sessions can never reach the Burr through this predicate.
 *
 * **Under Wide the output depth is known from the Wide target**: the explicit depth
 * the listener set, else Wide Auto's, which is the highest depth the wire-carrying witnesses reach at the pair
 * rate (`RegimeRanker.rankWide` ranks by descending `bitResolution`). [wideOutputDepthBits] states it; no source
 * depth enters, since every Wide source plays at the one pair.
 *
 * **I-NOINERT soft-corner (accepted, §2.1):** under Source Matching with no live source known, the
 * Auto branch falls back to [admittedPairsIncludeSubThirtyTwo] — a capability
 * heuristic.  On a multi-depth DAC that advertises both sub-32 and 32-bit alts,
 * this may over-enable the Burr for a session that Auto-resolves to S32.  Engine
 * The engine still suppresses dither in that case (fidelity safe).
 * With a render built under Source Matching published, this heuristic
 * is never consulted under Source Matching: [annexActive] reads the render. A render built under another policy is
 * treated as no render: a DSD source is then hidden before the
 * heuristic is asked, and any other source takes the heuristic.
 */

/** True when the published source is a DSD file (DSF or DFF), by its decoder path. */
private fun PlaybackDiagnostics.sourceIsDsd(): Boolean = source?.decoderPath.let {
    it == DecoderPath.DSD_DSF_PARSER || it == DecoderPath.DSD_DFF_PARSER
}

/**
 * Whether the Whetstone is OFFERED: the Burr is offered iff the NEXT session would
 * pack PCM below 32 bits. Pure; derived on every read, never latched.
 *
 * [intentPolicy] is the CONFIGURED policy (what the next session is built under). [sessionPolicy] is the WITNESS, the policy
 * the PLAYING session was built under: the playing render witnesses the next build only when that render was built under
 * the same policy as the intent, because a render built under another policy says nothing of how the next one will pack.
 * The gate opens only for WIDE and SOURCE_MATCHING with a DAC ready ([dacReady]: connected, with an admissible PCM rate);
 * BIT_PERFECT and the wayward routes are excluded by construction (I-BP-at-UI).
 *
 * | Intent / witness | Rule |
 * |---|---|
 * | WIDE (render or none) | [whetstoneEnabled], the Wide-depth rule: the Wide target's depth decides, never the playing render, and WIDE never hides (a DSD source always packs PCM at the Wide pair; G-7 widened) |
 * | SOURCE_MATCHING, a render present built under SOURCE_MATCHING | a DECIMATED [RenderTruth.PcmRender] (`dsdOutputRateHz != null`) is offered iff `outputBitDepth < 32` (P-1(b), "Hidden at 32-bit"), through its own branch and never the source-depth heuristic; any other `PcmRender` reads `packerDitherActive` (the Engine's fact, Burr-independent; never `programDitherApplied`, never recomputed); a `DsdRender` or `ModulatedDsdRender` is hidden (it has no packer) |
 * | SOURCE_MATCHING, no render, or a render built under another policy (the pre-render window) | a DSD source is HIDDEN (P-1(a), "Hidden until the render": the source-only window under SOURCE_MATCHING fails closed); any other source, or none, defers to [whetstoneEnabled], the capability heuristic, which is the SOLE UI-side rule |
 *
 * A gapless swap leaves the previous render in place, so under SOURCE_MATCHING a DSD source over a stale `PcmRender` built
 * under SOURCE_MATCHING reads by the render. No decimation projection is built here: the render's own depth is the whole answer.
 *
 * @param diag                The live diagnostics (`source`, `render`).
 * @param intentPolicy        The configured policy (the Annex's `intentPolicy`).
 * @param sessionPolicy       The witness (the Annex's `sessionPolicy`); null with no render.
 * @param dacReady            A DAC is connected and has at least one admissible PCM rate.
 * @param wideOutputDepthBits The Wide output depth ([wideOutputDepthBits]); read only under Wide.
 * @param admitted            The pre-computed [AdmittedPairs] for the connected DAC.
 */
internal fun annexActive(
    diag: PlaybackDiagnostics,
    intentPolicy: FidelityPolicy?,
    sessionPolicy: FidelityPolicy?,
    dacReady: Boolean,
    wideOutputDepthBits: Int?,
    admitted: AdmittedPairs,
): Boolean {
    // I-BP-at-UI: only WIDE and SOURCE_MATCHING open the gate (BIT_PERFECT, HERETICAL and PENITENT never do).
    if (!dacReady) return false
    val underWide = intentPolicy == FidelityPolicy.WIDE
    if (!underWide && intentPolicy != FidelityPolicy.SOURCE_MATCHING) return false

    // The capability heuristic: the SOLE UI-side rule (no render of this policy to read). The gate is open here, so it is passed true.
    fun capabilityHeuristic() = whetstoneEnabled(
        annexActive = true,
        underWide = underWide,
        wideOutputDepthBits = wideOutputDepthBits,
        sourceBitDepthBits = diag.source?.bitDepth,
        admitted = admitted,
    )

    // Wide's depth is the Wide target's, whatever is playing; WIDE never hides.
    if (underWide) return capabilityHeuristic()

    // Source Matching. A render built under Source Matching witnesses the next build.
    val render = diag.render
    if (render != null && sessionPolicy == FidelityPolicy.SOURCE_MATCHING) {
        return when {
            // A decimated PCM render has its own branch (P-1(b)); never the source-depth heuristic.
            render is RenderTruth.PcmRender && render.dsdOutputRateHz != null -> render.outputBitDepth < 32
            // The Engine's own fact, read and never recomputed.
            render is RenderTruth.PcmRender -> render.packerDitherActive
            // A native or modulated DSD render has no packer: hidden.
            else -> false
        }
    }
    // The pre-render window (no render, or a render built under another policy): a DSD source fails closed (P-1(a)).
    return !diag.sourceIsDsd() && capabilityHeuristic()
}

/**
 * The output depth the Wide policy plays at: [explicitDepthBits] when the listener set one, else Wide
 * Auto's - the highest [bitResolution][com.voxmachinaaudio.player.audio.DescriptorProfile.bitResolution] among the
 * [witnesses] (the wire-carrying ones, [com.voxmachinaaudio.player.engine.regime.widePcmCapabilityWitnesses]) at
 * [pairRateHz]. When the pair rate is unknown (null): the chosen bit resolution of the current Wide regime selection
 * ([selectionDepthBits], which the caller supplies only when that selection is a Wide one - the scan-time probe's, or a Wide
 * session's), else the highest witnessed depth at any rate (the accepted soft corner: it may over-enable the Burr on a DAC
 * whose Wide Auto rate carries only 32-bit). Null when there is no witness to read.
 */
internal fun wideOutputDepthBits(
    explicitDepthBits: Int?,
    witnesses: List<WidePcmWitness>,
    pairRateHz: Int?,
    selectionDepthBits: Int? = null,
): Int? = explicitDepthBits
    ?: if (pairRateHz != null) witnesses.filter { it.rateHz == pairRateHz }.maxOfOrNull { it.profile.bitResolution }
    else selectionDepthBits ?: witnesses.maxOfOrNull { it.profile.bitResolution }

/**
 * The Wide pair's rate as far as the Annex can know it: the explicit (non-refused) target rate; else the rate of the PCM now
 * playing, but ONLY when that session was built under Wide ([sessionPolicy], the witness: the playing session's policy),
 * since a Source Matching or Bit Perfect session's rate is not the Wide pair; else null (unknown). Pure.
 */
internal fun wideAnnexPairRateHz(explicitRateHz: Int?, sessionPolicy: com.voxmachinaaudio.player.common.FidelityPolicy?, playingPcmRateHz: Int?): Int? =
    explicitRateHz ?: playingPcmRateHz.takeIf { sessionPolicy == com.voxmachinaaudio.player.common.FidelityPolicy.WIDE }

/**
 * Returns `true` iff the Whetstone chips (Honed / The Burr) should be **enabled**.
 *
 * The no-render capability model of the offer ([annexActive] consults it only there, and under Wide where the Wide
 * target's depth decides). Under Wide the output depth is [wideOutputDepthBits] (the Wide target's); a null one means no
 * witnessed Wide output, so the chips stay off. Under Source Matching the resolve-aware Auto branch avoids the I-NOINERT
 * lying surface when a live source is known; the capability heuristic is the accepted soft-corner fallback.
 *
 * @param annexActive            `true` when the Annex gate is open (WIDE or SOURCE_MATCHING intent, DAC present; [annexActive]
 *                               passes `true` after checking that).  **I-BP-at-UI guard — must not be dropped.**
 * @param underWide              `true` when the intent policy is Wide.
 * @param wideOutputDepthBits    The Wide output depth ([wideOutputDepthBits]); read only under Wide.
 * @param sourceBitDepthBits     `diag.source?.bitDepth` — the live source bit depth, or
 *                               `null` when nothing is playing / source unknown. Read only under Source Matching.
 * @param admitted               The pre-computed [AdmittedPairs] for the connected
 *                               DAC (effective depths via [DescriptorProfile.bitResolution]).
 * @return `true` if the Whetstone chips should be enabled; `false` otherwise.
 */
internal fun whetstoneEnabled(
    annexActive: Boolean,
    underWide: Boolean,
    wideOutputDepthBits: Int?,
    sourceBitDepthBits: Int?,
    admitted: AdmittedPairs,
): Boolean {
    // I-BP-at-UI: annexActive excludes BIT_PERFECT by construction. Never drop this guard.
    if (!annexActive) return false

    return when {
        // Wide: the output depth is the Wide target's; the Burr acts below 32 bits.
        underWide -> wideOutputDepthBits?.let { it < 32 } ?: false

        // Source Matching, Auto + live source: resolve-aware. Ask whether Auto would land >=32 for THIS source.
        // If yes, the Burr would be inert at the engine (§PK1), so withhold the chip.
        sourceBitDepthBits != null -> !autoResolvesToS32(sourceBitDepthBits, admitted)

        // Source Matching, Auto + no live source: capability heuristic. Fall back to "does the DAC advertise
        // ANY sub-32-bit alt?" — accepted I-NOINERT soft-corner (§2.1); the engine is
        // the fidelity net.
        else -> admittedPairsIncludeSubThirtyTwo(admitted)
    }
}

/**
 * Returns `true` iff the DAC's admitted pairs include at least one advertised depth < 32.
 *
 * Used as the capability heuristic fallback when no live source is known.
 * [AdmittedPairs.advertisedDepths] is sourced from [DescriptorProfile.bitResolution],
 * which is the EFFECTIVE depth (S24_IN_32 → 24, not 32) — the same convention as
 * [PcmPacker]'s `spec.bitResolution` discriminator and [packerDitherActive].
 *
 * @param admitted The pre-computed [AdmittedPairs] for the connected DAC.
 * @return `true` if any advertised depth is < 32.
 */
internal fun admittedPairsIncludeSubThirtyTwo(admitted: AdmittedPairs): Boolean =
    admitted.advertisedDepths.any { it < 32 }

/**
 * Heuristic model of "would the Auto depth resolver land on a ≥32-bit output for this source?"
 *
 * **HEURISTIC — not an exact engine simulation.**  Grounded in [RegimeClassifier]'s
 * tight-pack preference (the WIDE/SOURCE_MATCHING depth ranker prefers an alt whose
 * `bitResolution` equals the source bit depth).  This predicate models that preference
 * conservatively (it does not re-run the ranker; it bounds the S32-landing cases):
 *
 * Returns `true` (Auto resolves to S32, Burr would be inert) iff:
 * - The admitted pairs include NO sub-32-bit depth at all (every alt is ≥32, so there is
 *   no sub-32 landing possible regardless of source), OR
 * - The source depth is ≥32 AND the admitted pairs include a 32-bit depth
 *   (tight-pack picks the 32-bit alt; sub-32 alts may exist but they are not preferred).
 *
 * Returns `false` otherwise — the Burr is likely effective; enable the chips.
 *
 * **Accepted soft-corner:** this model may over-enable (return `false`) for edge cases
 * where the classifier's actual selection logic would pick a 32-bit alt despite a
 * sub-32-bit source (e.g., quirk-filtered sub-32 alts).  The engine is the fidelity
 * net; the UI over-enabling the Burr chip is an I-NOINERT cosmetic miss, not a fidelity
 * lie (I-BP and I-DEFAULT are unaffected).
 *
 * @param sourceBitDepthBits Bit depth of the live source (must be non-null at call site).
 * @param admitted           The pre-computed [AdmittedPairs] for the connected DAC.
 * @return `true` if Auto would plausibly resolve to a ≥32-bit output for this source.
 */
internal fun autoResolvesToS32(sourceBitDepthBits: Int, admitted: AdmittedPairs): Boolean {
    val hasNoSubThirtyTwo = admitted.advertisedDepths.none { it < 32 }
    if (hasNoSubThirtyTwo) return true  // all alts are ≥32 — no sub-32 landing possible

    val sourceIsThirtyTwoOrWider = sourceBitDepthBits >= 32
    val hasThirtyTwoBitDepth = admitted.advertisedDepths.any { it == 32 }
    return sourceIsThirtyTwoOrWider && hasThirtyTwoBitDepth  // tight-pack prefers S32 for S32 source
}
