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

package com.voxmachinaaudio.player.data.enrichment

import com.voxmachinaaudio.player.common.tagValuesAgree

/**
 * Pure matching/verdict engine.
 *
 * A plain top-level `object` — no I/O, no `Context`, no DAO/network
 * dependency — so the entire tier ladder and fill/conflict split are plain
 * JVM-testable pure functions, mirroring
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass]'s own
 * "logic takes plain parameters" posture one layer further (this class does
 * not even take suspend/DAO parameters — it is handed already-read values).
 *
 * **Compositional descendant of two existing idioms (not a fork of either):**
 *  - [com.voxmachinaaudio.player.data.rediscovery.vibe.VibeScoring]'s
 *    weighted-signal + sparse-evidence-penalty shape — this class's own tier
 *    ladder plays the analogous "penalise a thin/uncertain signal rather
 *    than trusting it at face value" role via [ATTESTED_SCORE_THRESHOLD].
 *  - [com.voxmachinaaudio.player.engine.regime.RegimeClassifier]'s
 *    ordered-predicate -> named-enum idiom
 *    ([com.voxmachinaaudio.player.engine.regime.RegimeClassifier]
 *    lines 770-777, `AdmissionCase`) — [classify]'s `when` block is that
 *    exact shape: an ORDERED sequence of predicates, each one assuming every
 *    earlier predicate was false, terminating in a named enum case.
 *
 * **Live-recomputed, never persisted.** The
 * verdict TIER itself carries no DB column — every call to [classify] is a
 * fresh derivation from the current [PendingEnrichmentEntity] fields plus
 * the current file tags. Only the AcoustID [PendingEnrichmentEntity.score]
 * input is durable, so this derivation has a truthful confidence signal to
 * read.
 */
object EnrichmentVerdictClassifier {

    /**
     * The AcoustID match-confidence floor a [ClassifierInput] must clear
     * (together with a resolved [ClassifierInput.releaseMbid] and no
     * hard-key conflict) to earn [EnrichmentVerdictTier.ATTESTED] rather
     * than [EnrichmentVerdictTier.SURMISED].
     *
     * **Initial calibration — tunable.** No field data backs
     * this exact value yet; it is a considered starting point, not a
     * measured threshold. Revisit once real AcoustID score distributions
     * are observed against listener agree/disagree signal.
     */
    const val ATTESTED_SCORE_THRESHOLD: Double = 0.85

    /** The field-key catalog an enrichment verdict is ever computed over.
     *  [isHardKey] distinguishes the four fields whose conflict escalates a
     *  track straight to [EnrichmentVerdictTier.CONTESTED] from the four
     *  "soft" fields where a
     *  differing fetched value is silently kept-mine rather than surfaced
     *  as a conflict. */
    enum class EnrichmentField(val isHardKey: Boolean) {
        /** Hard key — a title/artist/album/albumArtist conflict is the
         *  primary signal a fetched match might be WRONG, not merely
         *  incomplete; consent is required before ever overwriting one. */
        TITLE(isHardKey = true),
        ARTIST(isHardKey = true),
        ALBUM(isHardKey = true),
        ALBUM_ARTIST(isHardKey = true),

        /** Soft fields — genuinely useful to fill when absent, but a
         *  differing fetched value is ordinary edition/pressing variance
         *  (a different year printing, a reissue's disc/track renumbering,
         *  a higher-res cover), not evidence of a wrong match. Never
         *  escalates to CONTESTED; a FILE-present differing soft value is
         *  Keep-mine, not a conflict. */
        YEAR(isHardKey = false),
        /**
         * MusicBrainz fetches this field
         * (the `+media`-extended recording call,
         * [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.resolveConfidentTrackPosition]'s
         * own KDoc) — **confident-match-gated**: populated only
         * when the picked release's aggregate track count for this recording
         * is EXACTLY 1, honest-null on 0 or >1 (never a guessed position).
         * Release-grain, carried on
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity.fetchedDiscNumber],
         * compared in
         * [com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons]
         * against [com.voxmachinaaudio.player.data.db.SongEntity.discNumber].
         */
        DISC(isHardKey = false),
        /** Same MusicBrainz confident-match provenance as [DISC]'s own
         *  KDoc — [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity.fetchedTrackNumber]
         *  vs [com.voxmachinaaudio.player.data.db.SongEntity.trackNumber]. */
        TRACK(isHardKey = false),
        ART(isHardKey = false),

        /**
         * Soft fields, same posture as [YEAR] — a differing fetched value is
         * ordinary edition/pressing/reissue variance (a different pressing's
         * catalog number, a genre tag a different tagger chose), never
         * evidence the MATCH itself is wrong; never escalates to CONTESTED.
         * **No AcoustID/MusicBrainz fetch producer exists for LABEL/
         * CATALOG_NUMBER — those two are Discogs-exclusive in practice**
         * (declared in the shared taxonomy, populated by only one source, as
         * DISC/TRACK were): a
         * [com.voxmachinaaudio.player.data.enrichment.review.FieldComparison]
         * built from the AcoustID pipeline will always carry
         * `fetchedValue = null` for these two -> `classifyField` NO_DATA.
         * See `taglib_native_bridge.cpp`'s
         * `FieldKeyTable` class KDoc for the per-container tag-key mapping
         * each of these three writes to. **GENRE is the exception — see
         * below: it also has an AcoustID/MusicBrainz producer.**
         *
         * **GENRE is not Discogs-exclusive** — MusicBrainz (`inc=genres`) is
         * a SECOND, fingerprint-keyed
         * producer, wired through this SAME [GENRE] entry (no new field/code/
         * native — [com.voxmachinaaudio.player.data.enrichment.review.buildFieldComparisons]
         * also builds a GENRE comparison off
         * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.fetchedGenre]).
         * No automatic merge between the two producers — whichever
         * leg's queue row the listener accepts first wins; a genuine
         * disagreement surfaces in each source's own review queue, not as a
         * cross-source conflict. LABEL/CATALOG_NUMBER remain Discogs-exclusive
         * in practice (no MusicBrainz producer for either).
         */
        LABEL(isHardKey = false),
        CATALOG_NUMBER(isHardKey = false),
        GENRE(isHardKey = false),

        /**
         * MusicBrainz `inc=isrcs` -> `TSRC`, recording-scoped, upstream-only
         * (no Discogs producer, no collision). Soft field, same posture
         * as [YEAR]/[GENRE] — a differing fetched ISRC is never evidence the
         * match itself is wrong (a reissue can carry a distinct ISRC from an
         * earlier pressing); never escalates to CONTESTED.
         */
        ISRC(isHardKey = false),

        /**
         * MusicBrainz `inc=work-rels`+
         * `artist-rels`+`work-level-rels`, recording-scoped. **The one field
         * shared with the Discogs producer** (Discogs
         * `extraartists`) — shared by design; there is NO automatic merge.
         * Soft field, same posture as every other field in this group.
         */
        COMPOSER(isHardKey = false),

        /**
         * Discogs `released` -> ORIGINALDATE/TDOR
         * (deliberately disjoint from [YEAR]'s own DATE/\251day/TDRC keys).
         * Soft field, same posture
         * as every other field in this group — a differing fetched value is
         * ordinary edition/pressing variance, never evidence the match
         * itself is wrong.
         *
         * **A second producer:**
         * MusicBrainz `releases[].date`, the SAME `date` string
         * [YEAR]'s own MB leg reads (via [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient]),
         * un-truncated. No automatic merge between the Discogs and
         * MusicBrainz producers — same dual-producer discipline as [GENRE].
         */
        RELEASE_DATE(isHardKey = false),

        /**
         * Discogs `styles` -> dedicated
         * STYLE tag (native TXXX:STYLE/Xiph STYLE/MP4 freeform/APE Style) —
         * NEVER folded into [GENRE]. Soft field.
         */
        STYLE(isHardKey = false),

        /**
         * Discogs `country` ->
         * RELEASECOUNTRY (TXXX/Xiph/MP4-freeform/APE). Soft field.
         *
         * **A second producer** — MusicBrainz
         * `releases[].country`, FREE on the SAME single recording call (no
         * confident-match gating, unlike DISC/TRACK — a release's country is
         * a property of the release itself). Same dual-producer,
         * no-auto-merge discipline as [GENRE]/[RELEASE_DATE].
         */
        COUNTRY(isHardKey = false),

        /**
         * Discogs `identifiers[]`
         * (type=Barcode) -> BARCODE (TXXX/Xiph/MP4-freeform/APE). Soft
         * field.
         *
         * **A second producer** — MusicBrainz
         * `releases[].barcode`, FREE, same posture as [COUNTRY]'s second
         * producer. Same dual-producer discipline.
         */
        BARCODE(isHardKey = false),

        /**
         * Discogs `formats[]` (name +
         * descriptions, joined) -> MEDIA (a real standard ID3v2 TMED frame,
         * not a TXXX fallback; Xiph MEDIA/MP4-freeform/APE Media). Soft
         * field.
         *
         * **A second producer** — MusicBrainz
         * `releases[].media[].format`, confident-match-gated the SAME way as
         * DISC/TRACK (a release can carry multiple media, so the
         * matched media's own format is only reported alongside a confident
         * single-track match). Same dual-producer discipline.
         */
        MEDIA(isHardKey = false),

        /**
         * Discogs `extraartists`
         * Producer role -> PRODUCER (independent TXXX/Xiph/MP4-freeform/APE
         * — deliberately NOT TIPL/IPLS, to avoid a same-atom collision with
         * a future involved-people-list writer). Soft field.
         *
         * **A second producer** — MusicBrainz
         * recording-level `relations[].type == "producer"`
         * ([com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.parseRecordingCredits]'s
         * own KDoc), RECORDING-scoped (unlike the six edition fields above,
         * which are release-scoped) — carried on
         * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity.fetchedProducer],
         * read straight off `pending` like GENRE/ISRC/COMPOSER, never
         * per-candidate. Same dual-producer, no-auto-merge
         * discipline — the SAME cross-source posture COMPOSER already
         * documents.
         */
        PRODUCER(isHardKey = false),

        /**
         * Discogs `extraartists`
         * Engineer role -> ENGINEER (same TXXX/Xiph/MP4-freeform/APE
         * posture as [PRODUCER]). Soft field.
         *
         * **A second producer** — MusicBrainz's
         * engineer umbrella (`relations[].type` in `{engineer, recording,
         * editor, balance, programming, sound, audio}`; see
         * [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.parseRecordingCredits]'s
         * own KDoc; `mastering-engineer` deliberately excluded, MB-deprecated
         * at recording level). RECORDING-scoped, same wiring/dual-producer
         * posture as [PRODUCER].
         */
        ENGINEER(isHardKey = false),

        /**
         * Discogs `extraartists`
         * Mixer role -> MIXER (same TXXX/Xiph/MP4-freeform/APE posture as
         * [PRODUCER]/[ENGINEER]). Soft field.
         *
         * **A second producer** — MusicBrainz
         * `relations[].type == "mix"` (**NOT `"mixer"`** — the exact-string
         * load-bearing note
         * [com.voxmachinaaudio.player.data.enrichment.network.MusicBrainzApiClient.parseRecordingCredits]'s
         * own KDoc carries). RECORDING-scoped, same wiring/dual-producer
         * posture as [PRODUCER]/[ENGINEER].
         */
        MIXER(isHardKey = false),
    }

    /** How one enrichable field compares between the file's own current
     *  value and AcoustID/MusicBrainz's fetched value, for one track.
     *  [existingFileValue] null or blank is treated as absent
     *  (FILE-blank + fetched-present -> FILL). */
    data class FieldComparison(
        val field: EnrichmentField,
        val existingFileValue: String?,
        val fetchedValue: String?,
    )

    /** The classification the fill/conflict split of one [FieldComparison]
     *  resolves to. [FILL] and [CONFLICT] are the two outcomes that end up
     *  in [EnrichmentVerdict.fills] / [EnrichmentVerdict.conflicts]
     *  respectively; [MATCH] ends up in [EnrichmentVerdict.matches].
     *  [KEEP_MINE] and [NO_DATA] are both omitted from all three lists
     *  (Keep-mine is NOT a fill, NOT a conflict).
     *
     *  [MATCH] and [NO_DATA] are two
     *  distinct outcomes a listener reads very differently: [MATCH] (the
     *  file already carries the fetched value — an explicit, positive
     *  confirmation) and [NO_DATA] (there is genuinely nothing fetched to
     *  compare against). Values that agree under the comparison fold (ART raw),
     *  both non-blank, MUST render as [MATCH], never as "not checked yet". */
    enum class FieldOutcome { FILL, CONFLICT, KEEP_MINE, MATCH, NO_DATA }

    /** The two distinct reasons a verdict can land at
     *  [EnrichmentVerdictTier.CONTESTED] — structured data
     *  so the review UI can tell them apart without re-deriving
     *  from [EnrichmentVerdict.candidateCount]/[EnrichmentVerdict.conflicts]
     *  itself. Deliberately NOT a new [EnrichmentVerdictTier] case — CONTESTED
     *  stays the single tier; this is orthogonal structured metadata on WHY. */
    enum class ContestedReason {
        /** A hard-key [FieldComparison] conflicts with the file's own value. */
        HARD_KEY_CONFLICT,
        /** More than one release candidate survived resolution — the
         *  mechanized gate: multiple candidates can NEVER auto-pick
         *  into a batch-approvable tier, even with zero field conflicts. */
        MULTIPLE_CANDIDATES,
    }

    /** Every input [classify] needs for one track. [recordingMbid] /
     *  [score] null (either one) forces [EnrichmentVerdictTier.SILENT]
     *  regardless of [fields] — tier ladder step 1. */
    data class ClassifierInput(
        val recordingMbid: String?,
        val score: Double?,
        val releaseMbid: String?,
        val artLocator: String?,
        val fields: List<FieldComparison>,
        /** The number of surviving
         *  release candidates for this track —
         *  tier-classification-load-bearing (see [classify]). Defaults to
         *  `1` when [releaseMbid] is non-null and `0` otherwise (a single
         *  resolved release, or none). */
        val candidateCount: Int = if (releaseMbid != null) 1 else 0,
    )

    /** The four-tier outcome of the matching/verdict engine.
     *  Ordered here from least to most resolved for [aggregateAlbumTier]
     *  and the review queue's ordering to reference, but [classify] itself never
     *  relies on this declaration order (its own `when` is the ordered
     *  ladder). */
    enum class EnrichmentVerdictTier { SILENT, ATTESTED, SURMISED, CONTESTED }

    /** The classified result for one track: which [EnrichmentVerdictTier]
     *  it lands in, plus the field-level [fills] / [conflicts] the tier
     *  derivation already computed as a side effect (the review-queue UI
     *  consumes both directly — no second pass over [ClassifierInput.fields]
     *  needed).
     *
     *  **Carries no score.** Match confidence — the raw AcoustID
     *  [ClassifierInput.score] — is orthogonal to the tier and is surfaced to
     *  the listener from ONE source:
     *  [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentCandidate.matchScore],
     *  threaded there straight off the durable [PendingEnrichmentEntity.score].
     *  This verdict is a pure tier/fill/conflict derivation and deliberately
     *  not a second carrier of the same value (the candidate reads
     *  the pending row directly). */
    data class EnrichmentVerdict(
        val tier: EnrichmentVerdictTier,
        val fills: List<EnrichmentField>,
        val conflicts: List<EnrichmentField>,
        /** Every field where
         *  [classifyField] resolved [FieldOutcome.MATCH] — the file already
         *  carries the fetched value. Sibling to [fills]/[conflicts]; a
         *  field is in AT MOST one of the three lists. */
        val matches: List<EnrichmentField> = emptyList(),
        /** Non-null exactly when [tier] is
         *  [EnrichmentVerdictTier.CONTESTED] — which of the two mechanized
         *  causes ([ContestedReason]) put it there. Null for every other
         *  tier. */
        val contestedReason: ContestedReason? = null,
        /** The [ClassifierInput.candidateCount] this verdict was
         *  derived from — carried through so the review UI can render "N
         *  editions found" without re-threading the raw input alongside the
         *  verdict. */
        val candidateCount: Int = 0,
    )

    /**
     * Classify one track's [ClassifierInput] into an [EnrichmentVerdict].
     *
     * Ordered predicate ladder (mirrors
     * [com.voxmachinaaudio.player.engine.regime.RegimeClassifier]'s
     * `isCaseA`/`isCaseB`/... "each case assumes every earlier case is
     * false" idiom, here expressed as an ordered `when` rather than a chain
     * of boolean vals since there is no log/diagnostic side channel to
     * populate per branch):
     *  1. [ClassifierInput.recordingMbid] == null OR [ClassifierInput.score]
     *     == null -> [EnrichmentVerdictTier.SILENT]. Nothing resolved to
     *     offer — dominates even a multi-candidate/conflicting [fields] set
     *     that should never occur alongside it in practice.
     *  2. Else, [ClassifierInput.candidateCount] > 1 ->
     *     [EnrichmentVerdictTier.CONTESTED] with
     *     [ContestedReason.MULTIPLE_CANDIDATES]. Evaluated AHEAD of the
     *     hard-key-conflict check — the mechanized gate:
     *     a multi-candidate track can NEVER land in a batch-approvable
     *     tier, even with a blank file (zero conflicts) and a high score.
     *  3. Else, any hard-key [FieldComparison] with a non-blank
     *     [FieldComparison.existingFileValue] that does not agree with (under
     *     the comparison fold) a non-null
     *     [FieldComparison.fetchedValue] -> [EnrichmentVerdictTier.CONTESTED]
     *     with [ContestedReason.HARD_KEY_CONFLICT] (consented-conflict
     *     gate; attention dominates independent of [ClassifierInput.score]).
     *  4. Else (no multi-candidate escalation, no hard-key conflict, both
     *     guaranteed by steps 2/3 having fallen through),
     *     [ClassifierInput.score] >= [ATTESTED_SCORE_THRESHOLD] AND
     *     [ClassifierInput.candidateCount] >= 1 (release-scoped
     *     "≥1 resolved candidate exists", since release identity is
     *     candidate-set-scoped) ->
     *     [EnrichmentVerdictTier.ATTESTED]. Confident, complete, unambiguous.
     *  5. Else -> [EnrichmentVerdictTier.SURMISED]. A resolved match below
     *     the Attested bar, or an incomplete resolution (no release yet).
     */
    fun classify(input: ClassifierInput): EnrichmentVerdict {
        val fills = mutableListOf<EnrichmentField>()
        val conflicts = mutableListOf<EnrichmentField>()
        val matches = mutableListOf<EnrichmentField>()
        for (comparison in input.fields) {
            when (classifyField(comparison)) {
                FieldOutcome.FILL -> fills += comparison.field
                FieldOutcome.CONFLICT -> conflicts += comparison.field
                FieldOutcome.MATCH -> matches += comparison.field
                FieldOutcome.KEEP_MINE, FieldOutcome.NO_DATA -> Unit
            }
        }

        val tier: EnrichmentVerdictTier
        val contestedReason: ContestedReason?
        when {
            input.recordingMbid == null || input.score == null -> {
                tier = EnrichmentVerdictTier.SILENT
                contestedReason = null
            }
            // MUST be evaluated before the hard-key-conflict check: a
            // multi-candidate track never lands in a batch-approvable tier.
            input.candidateCount > 1 -> {
                tier = EnrichmentVerdictTier.CONTESTED
                contestedReason = ContestedReason.MULTIPLE_CANDIDATES
            }
            conflicts.isNotEmpty() -> {
                tier = EnrichmentVerdictTier.CONTESTED
                contestedReason = ContestedReason.HARD_KEY_CONFLICT
            }
            input.score >= ATTESTED_SCORE_THRESHOLD && input.candidateCount >= 1 -> {
                tier = EnrichmentVerdictTier.ATTESTED
                contestedReason = null
            }
            else -> {
                tier = EnrichmentVerdictTier.SURMISED
                contestedReason = null
            }
        }

        return EnrichmentVerdict(
            tier = tier,
            fills = fills,
            conflicts = conflicts,
            matches = matches,
            contestedReason = contestedReason,
            candidateCount = input.candidateCount,
        )
    }

    /**
     * Resolve one [FieldComparison] to its [FieldOutcome] — silence never
     * overwrites, and a FILE-witnessed field is never overwritten except via a
     * consented conflict:
     *  - existing blank/absent + fetched present -> [FieldOutcome.FILL]
     *    (any field, hard or soft).
     *  - existing present + fetched differs + hard key ->
     *    [FieldOutcome.CONFLICT].
     *  - existing present + fetched differs + soft field ->
     *    [FieldOutcome.KEEP_MINE] (edition/pressing variance, not a
     *    wrong-match signal — never escalates to CONTESTED).
     *  - existing present + fetched present + the two agree under the
     *    comparison fold (both non-blank; ART compared raw) ->
     *    [FieldOutcome.MATCH] (an explicit positive confirmation,
     *    never "not checked yet"). "Differs" above means the two do not agree
     *    under that same test, so a difference only of case, edge spaces,
     *    or accents is a MATCH.
     *  - fetched null/blank (existing present or absent) ->
     *    [FieldOutcome.NO_DATA] (genuinely nothing fetched to compare).
     *
     * Its own testable function (not inlined into [classify]) so every
     * branch of this table can be asserted directly against a bare
     * [FieldComparison], independent of tier-ladder plumbing.
     */
    fun classifyField(comparison: FieldComparison): FieldOutcome {
        val existing = comparison.existingFileValue?.takeIf { it.isNotBlank() }
        // fetched-side blank normalization symmetric with existing — an
        // empty/whitespace fetched value is "no data", never fills the field with a blank.
        val fetched = comparison.fetchedValue?.takeIf { it.isNotBlank() }

        if (existing == null) return if (fetched != null) FieldOutcome.FILL else FieldOutcome.NO_DATA
        if (fetched == null) return FieldOutcome.NO_DATA

        // ART is a path/URI, compared raw; every text field compares under the comparison fold.
        val agree = if (comparison.field == EnrichmentField.ART) {
            existing == fetched
        } else {
            tagValuesAgree(existing, fetched)
        }
        return when {
            agree -> FieldOutcome.MATCH
            comparison.field.isHardKey -> FieldOutcome.CONFLICT
            else -> FieldOutcome.KEEP_MINE
        }
    }

    /**
     * Aggregate an album's member-track [EnrichmentVerdictTier]s into the
     * single tier that drives the review queue's ordering (album bucket =
     * its most-attention-needing member tier). Ordering, most- to
     * least-attention-needing:
     * CONTESTED > SURMISED > ATTESTED > SILENT — a single contested track
     * pulls the whole album's row to the top of the review queue, ahead of
     * an album that is merely incompletely resolved, ahead of one that is
     * confidently resolved, ahead of one that resolved to nothing at all.
     *
     * [memberTiers] empty -> [EnrichmentVerdictTier.SILENT] (an album with
     * no tracked members has nothing to review).
     */
    fun aggregateAlbumTier(memberTiers: List<EnrichmentVerdictTier>): EnrichmentVerdictTier {
        for (tier in ALBUM_TIER_ATTENTION_ORDER) {
            if (tier in memberTiers) return tier
        }
        return EnrichmentVerdictTier.SILENT
    }

    /** Most- to least-attention-needing order for [aggregateAlbumTier].
     *  Deliberately distinct from
     *  [EnrichmentVerdictTier]'s own declaration order (which is
     *  least-to-most RESOLVED, a different axis than "needs attention"). */
    private val ALBUM_TIER_ATTENTION_ORDER = listOf(
        EnrichmentVerdictTier.CONTESTED,
        EnrichmentVerdictTier.SURMISED,
        EnrichmentVerdictTier.ATTESTED,
        EnrichmentVerdictTier.SILENT,
    )
}
