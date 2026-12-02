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

// MIRROR: copied from audio/transform/DsdiffChannelOrderResolver.kt per charter.H1. Diff on DSP/transport changes. Zero
// audio.*/engine.* imports permitted in this file — see HereticalSegregationTest.
package com.voxmachinaaudio.player.heretical.transform

/**
 * Discriminates why a DSDIFF-declared channel order could not be resolved to a
 * canonical `{layout, permutation}`.
 *
 * **Parallel to, and deliberately SEPARATE from,
 * [com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdCause]**.
 * WavPack's cause enum discriminates THREE distinct native-ABI firing
 * sites (admission-time ceiling, native `open()`-time layout refusal, post-open count
 * divergence) — each backed by a distinct native `EngineError` marshalled across JNI.
 * This resolver has exactly ONE firing site: a pure-Kotlin table lookup against the
 * file-declared 4CC list. Folding the two enums together would let a Kotlin-only
 * DSDIFF refusal assert a native-open cause that never fired — a false confession
 * forbidden by charter §I.1 ("no layer may pretend to know more than it knows," in
 * both directions) — and would force every container's exhaustive `when` to carry
 * dead arms it can never hit.
 *
 * The member name is deliberately NOT `LAYOUT_UNNAMEABLE`
 * ([com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdCause.LAYOUT_UNNAMEABLE]):
 * a DSDIFF file that declares a non-canonical order has NAMED its order — it is
 * nameable-but-unhandled, not unnameable. Calling it "unnameable" would be a fresh lie
 * in the opposite direction (pretending to know LESS than the file told us).
 *
 * Mirror-duplicated from `audio/transform/` (charter.H1) — never shared, zero
 * cross-imports between the two arms.
 */
enum class DsdiffChannelOrderCause {
    /**
     * The declared 4CC role-set does not exactly match a recognized layout's role-set
     * at a matching channel count. Covers: an unrecognized 4CC, a duplicate declared
     * role, a missing required role, a channel count with no recognized layout, and
     * any other declared-but-uninterpretable shape.
     *
     * One member suffices where WavPack's cause needs three: every DSDIFF refusal
     * fires from the same single table-lookup site in [DsdiffChannelOrderResolver],
     * so there is no firing-site ambiguity for additional members to discriminate.
     */
    LAYOUT_DECLARED_NONCANONICAL,
}

/**
 * Result of resolving a DSDIFF CHNL-declared channel-ID list.
 *
 * The single source of resolved truth — both the reorder
 * wrapper and the Pipeline Card confession must derive from the SAME
 * resolution object, never re-derive independently.
 */
sealed class DsdiffChannelOrderResolution {
    /**
     * The declared role-set exactly matched a recognized layout. [permutation] maps
     * file channel index → canonical (WAVEX-order) channel index — i.e.
     * `permutation[fileIndex] == canonicalIndex` per [ChannelLayout] /
     * [DownmixCoefficients]'s documented index assumptions.
     */
    data class Resolved(
        val layout: ChannelLayout,
        val permutation: List<Int>,
    ) : DsdiffChannelOrderResolution()

    /** Honest rejection — see [DsdiffChannelOrderCause]. */
    data class Refused(val cause: DsdiffChannelOrderCause) : DsdiffChannelOrderResolution()
}

/**
 * Thrown by [wrapDsdiffChannelReorder] when [DsdiffChannelOrderResolution] is
 * [DsdiffChannelOrderResolution.Refused] at the reorder-wrap site — the
 * Engine refuses to play the file under an assumed (WAVEX) order rather than
 * fold a declared-but-unhandled layout.
 *
 * Deliberately its OWN exception type — NOT
 * [com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdUnsupportedException]
 * — the two
 * refusals fire from structurally different mechanisms (pure-Kotlin table
 * lookup here vs. native-ABI `EngineError` marshalling there) and sharing a
 * type would let a Kotlin-only DSDIFF refusal assert a native-open cause that
 * never fired.
 *
 * Mirror-duplicated from `audio/transform/` (charter.H1) — never shared,
 * zero cross-imports between the two arms.
 */
class DsdiffChannelOrderRefusedException(
    val refusalCause: DsdiffChannelOrderCause,
) : RuntimeException(
    "This DSDIFF file declares a speaker channel order the Engine does not " +
        "recognize as a canonical layout. The Engine will not play it under an " +
        "assumed (WAVEX) order.",
)

/**
 * Resolves a DSDIFF CHNL chunk's declared 4CC channel-ID list (in file interleave
 * order) into a canonical `{layout, permutation}`, per its explicit
 * resolution table.
 *
 * **Mirror-duplicated from** `audio/transform/` (charter.H1) — never shared, zero
 * cross-imports between the two arms; diff on DSP/transport changes.
 *
 * **Wired live.** [DsdiffChannelOrderResolution] returned from [resolve] is
 * consumed by [wrapDsdiffChannelReorder] at the heretical decimator-construction site — a
 * `Resolved` non-identity order actively permutes file order into canonical order before
 * the downmix; a `Refused` order throws [DsdiffChannelOrderRefusedException] rather than
 * reaching the downmix at all. The live downmix stays on
 * [ChannelLayout.inferFromChannelCount]'s WAVEX assumption ONLY for the `null` cohort
 * (no CHNL order was witnessed) — every other cohort acts on this resolver's output.
 */
object DsdiffChannelOrderResolver {

    /** Physical speaker role, independent of the "S" vs "M" stereo-vs-multichannel prefix. */
    private enum class Role { L, R, C, LFE, LS, RS }

    /**
     * 4CC → role, per DSDIFF Philips 1.5 §3.2.2 speaker-position identifiers.
     *
     * `SLFT`/`MLFT` and `SRGT`/`MRGT` are treated as the SAME physical role — the
     * downmix cares about role (L/R), not the stereo-vs-multichannel-origin
     * distinction the "S" vs "M" prefixes otherwise carry.
     */
    private val ROLE_BY_4CC: Map<String, Role> = mapOf(
        "SLFT" to Role.L,
        "MLFT" to Role.L,
        "SRGT" to Role.R,
        "MRGT" to Role.R,
        "C   " to Role.C,
        "LFE " to Role.LFE,
        "LS  " to Role.LS,
        "RS  " to Role.RS,
    )

    private data class RecognizedLayout(
        val roles: Set<Role>,
        val canonicalIndex: Map<Role, Int>,
        val layout: ChannelLayout,
    )

    /**
     * Recognized layouts — canonical indices mirror [ChannelLayout]'s documented
     * ordering and [DownmixCoefficients]' `THREE_ZERO_*`/`FIVE_ONE_*` constants
     * exactly. The resolver must never diverge from the downmix's own index
     * assumptions (it must match ChannelLayout + DownmixCoefficients
     * index assumptions exactly).
     */
    private val RECOGNIZED_LAYOUTS: List<RecognizedLayout> = listOf(
        RecognizedLayout(
            roles = setOf(Role.L, Role.R, Role.C),
            canonicalIndex = mapOf(
                Role.L to DownmixCoefficients.THREE_ZERO_L,
                Role.R to DownmixCoefficients.THREE_ZERO_R,
                Role.C to DownmixCoefficients.THREE_ZERO_C,
            ),
            layout = ChannelLayout.THREE_POINT_ZERO,
        ),
        RecognizedLayout(
            roles = setOf(Role.L, Role.R, Role.C, Role.LFE, Role.LS, Role.RS),
            canonicalIndex = mapOf(
                Role.L to DownmixCoefficients.FIVE_ONE_L,
                Role.R to DownmixCoefficients.FIVE_ONE_R,
                Role.C to DownmixCoefficients.FIVE_ONE_C,
                Role.LFE to DownmixCoefficients.FIVE_ONE_LFE,
                Role.LS to DownmixCoefficients.FIVE_ONE_LS,
                Role.RS to DownmixCoefficients.FIVE_ONE_RS,
            ),
            layout = ChannelLayout.FIVE_POINT_ONE,
        ),
    )

    /**
     * Channel counts this Engine actually downmixes — the ONLY counts a declared
     * order can be judged against. Mirrors [RECOGNIZED_LAYOUTS]' role-set sizes
     * exactly; kept as its own set (rather than derived) so the count-gate below
     * reads as a single self-contained precondition.
     */
    private val DOWNMIX_TARGET_COUNTS: Set<Int> =
        RECOGNIZED_LAYOUTS.map { it.roles.size }.toSet()

    /**
     * Resolve [declaredChannelIds] (in file interleave order) into a canonical
     * `{layout, permutation}`.
     *
     * **Count gate:** before
     * any role-table lookup, [declaredChannelIds]' SIZE is gated against
     * [DOWNMIX_TARGET_COUNTS] — the only counts (3, 6) this Engine ever downmixes to
     * a canonical layout. A declared count outside that set (critically STEREO (2)
     * and mono (1), but also any other non-downmix count such as 4/5/7) has no
     * layout for this resolver to witness OR refuse — it returns `null`, deferring
     * to the WAVEX-assumption path, exactly as if no CHNL order had been
     * declared at all. Without this gate, a spec-conformant STEREO DSDIFF file that
     * declares its CHNL roles (`SLFT`,`SRGT` — legal per DSDIFF Philips 1.5 §3.2.2)
     * fell through to the role-table lookup, found no 2-channel
     * [RecognizedLayout], and was wrongly `Refused` — a production regression on
     * the dominant stereo-DSD cohort (fails at [wrapDsdiffChannelReorder], which
     * throws [DsdiffChannelOrderRefusedException] on ANY `Refused`, for a count the
     * Engine was never refusing anything AT). Charter §I.1: stereo has no layout to
     * witness or refuse in the first place — there's only one physical order for two
     * channels, and this resolver's job is downmix-order truth, not stereo
     * gatekeeping.
     *
     * This mirrors the WavPack-native precedent exactly (audio-side arm — see the
     * audio-side mirror KDoc for the full `wv_file_engine.cpp` citation): stereo
     * (2ch) never reaches the native layout-refusal lookup either
     * (same fix shape, ported from the native ABI
     * into this pure-Kotlin table lookup).
     *
     * @return `null` when [declaredChannelIds] is null — "no declared order was
     *   witnessed" (either the file omitted CHNL IDs, or the audio-side DFF parser
     *   fail-soft'd on a malformed CHNL body — see the audio-side mirror KDoc) —
     *   **or** when [declaredChannelIds]' size is not a downmix-target count (see
     *   the count-gate above). The caller keeps the WAVEX assumption
     *   unchanged in both cases.
     *   Otherwise [DsdiffChannelOrderResolution.Resolved] when the declared role-set
     *   EXACTLY matches a recognized layout's role-set at a matching (downmix-target)
     *   count, else [DsdiffChannelOrderResolution.Refused] — at a downmix-target
     *   count, ANY deviation (unknown 4CC, duplicate role, missing role, mixed set)
     *   refuses; the resolver never guesses. Refusal is reserved
     *   for downmix-target counts ONLY — a non-downmix count is never a "wrong"
     *   layout, it is simply not this resolver's business.
     */
    fun resolve(declaredChannelIds: List<String>?): DsdiffChannelOrderResolution? {
        if (declaredChannelIds == null) return null
        if (declaredChannelIds.size !in DOWNMIX_TARGET_COUNTS) return null

        val roles = ArrayList<Role>(declaredChannelIds.size)
        for (id in declaredChannelIds) {
            val role = ROLE_BY_4CC[id]
                ?: return DsdiffChannelOrderResolution.Refused(
                    DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
                )
            roles.add(role)
        }

        val roleSet = roles.toSet()
        if (roleSet.size != roles.size) {
            // Duplicate declared role (e.g. two SLFT entries) — the file names two
            // channels the same physical role. Refuse rather than guess which is truthful.
            return DsdiffChannelOrderResolution.Refused(
                DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
            )
        }

        val recognized = RECOGNIZED_LAYOUTS.firstOrNull {
            it.roles.size == roles.size && it.roles == roleSet
        } ?: return DsdiffChannelOrderResolution.Refused(
            DsdiffChannelOrderCause.LAYOUT_DECLARED_NONCANONICAL,
        )

        val permutation = roles.map { role -> recognized.canonicalIndex.getValue(role) }
        return DsdiffChannelOrderResolution.Resolved(recognized.layout, permutation)
    }
}
