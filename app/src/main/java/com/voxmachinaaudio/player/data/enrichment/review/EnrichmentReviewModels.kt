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

package com.voxmachinaaudio.player.data.enrichment.review

import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.ClassifierInput
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.FieldComparison
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity

/**
 * Review-domain read models.
 *
 * Bridges [PendingEnrichmentEntity] (the raw pipeline row) and
 * [SongEntity] (the live library row) into the shape the review screens
 * actually render — nothing here is a schema type; both are plain,
 * JVM-testable derivations of already-read rows.
 */

/**
 * One song ready to present in the review queue/detail — a terminal-stage
 * [PendingEnrichmentEntity] joined against its live [SongEntity] and run
 * through [EnrichmentVerdictClassifier.classify].
 */
data class EnrichmentCandidate(
    val songId: Long,
    val title: String,
    val artist: String,
    val verdict: EnrichmentVerdictClassifier.EnrichmentVerdict,
    /** Every field this candidate was classified over, in
     *  [EnrichmentField] declaration order — the Verdict Detail screen's
     *  field-comparison column reads this directly rather than re-deriving
     *  fills/conflicts/matches from [verdict] alone (which only carries the
     *  FILL/CONFLICT/MATCH subsets, not KEEP_MINE/NO_DATA fields the detail
     *  screen still needs to render, e.g. DISC/TRACK's "not checked" row). */
    val comparisons: List<FieldComparison>,
    val artLocator: String?,
    /** The raw AcoustID match [PendingEnrichmentEntity.score] (0.0-1.0),
     *  same source [EnrichmentVerdictClassifier.classify] itself read to
     *  derive [verdict] — carried onto the UI candidate directly, rather
     *  than requiring callers to reach into [verdict]`.score`: confidence
     *  and conflict are orthogonal, and a listener facing a
     *  [EnrichmentVerdictClassifier.EnrichmentVerdictTier.CONTESTED]
     *  verdict still deserves to see how confident the disagreeing match
     *  was. Null only when [verdict]'s tier is
     *  [EnrichmentVerdictClassifier.EnrichmentVerdictTier.SILENT] (no
     *  match at all — see [EnrichmentVerdictClassifier.classify] step 1). */
    val matchScore: Double?,
    /**
     * EVERY release candidate row written for this song, rank-ascending — the
     * full edition set the per-track picker renders. Each element's own
     * [EnrichmentCandidateEntity.artLocator]
     * is already a sealed LOCAL path (eager-seal write path) — the art-grid
     * never needs to fetch.
     * `emptyList()` when [candidateCount][EnrichmentVerdictClassifier.EnrichmentVerdict.candidateCount]
     * is 0 (no release resolved yet, or an honest absence). Reuses
     * [EnrichmentCandidateEntity] directly rather than a parallel UI-only DTO
     * — every field a picker needs (album/albumArtist/year/rank/releaseMbid/
     * artLocator) already lives on that entity (its own class KDoc).
     */
    val candidates: List<EnrichmentCandidateEntity> = emptyList(),
    /**
     * The song's OWN existing
     * embedded artwork — [SongEntity.albumArtUri] — carried onto the review
     * row itself so [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewQueueScreen]'s
     * leading art thumbnail can render the track's CURRENT art in every
     * verdict state (matched, contested, no-match), rather than the
     * FETCHED-candidate art ([artLocator], which is null/blank for a
     * no-match/pending song and would otherwise fall to a placeholder even
     * when the file already has its own cover). Mirrors
     * [com.voxmachinaaudio.player.ui.components.SongItem]'s own
     * `song.albumArtUri` read — same source, same "only the genuinely
     * art-less file falls to the vinyl placeholder" contract. `null` only
     * when the song truly carries no embedded art.
     */
    val existingAlbumArtUri: String? = null,
    /**
     * **Sort-mode plumbing.** The song's
     * OWN current [SongEntity.album]/[SongEntity.albumArtist] — threaded
     * onto the candidate for [MetadataSortMode.ALBUM]/[MetadataSortMode.ALBUM_ARTIST]
     * (via [rowAlbum]/[rowAlbumArtist]), mirroring [existingAlbumArtUri]'s
     * own "same source the row already renders from" discipline. [album]
     * defaults `""` and [albumArtist] defaults `null` for direct-construction
     * call sites (previews/tests) — [buildCandidate] always supplies the real
     * values.
     */
    val album: String = "",
    val albumArtist: String? = null,
)

/** One row the Review Queue list renders — either a fully classified
 *  [EnrichmentCandidate] or a still-mid-pipeline song (resolving skeleton).
 *  Never absent-and-silent for a song genuinely in the pipeline —
 *  vanishing reads as a bug. */
sealed class ReviewQueueRow {
    abstract val songId: Long

    data class Ready(val candidate: EnrichmentCandidate) : ReviewQueueRow() {
        override val songId: Long get() = candidate.songId
    }

    data class Resolving(
        override val songId: Long,
        val title: String,
        val artist: String,
        /** Which pipeline stage this song currently sits at — drives the
         *  stage-specific progress label. Never a terminal
         *  stage (DONE/FAILED present as [Ready] instead). */
        val stage: com.voxmachinaaudio.player.data.enrichment.EnrichmentStage,
        /** Same [SongEntity.albumArtUri] read as
         *  [EnrichmentCandidate.existingAlbumArtUri], so a still-resolving
         *  row's leading art also shows the track's current embedded art
         *  instead of a blank placeholder box. */
        val existingAlbumArtUri: String? = null,
        /** Sort-mode plumbing — same [SongEntity.album]/[SongEntity.albumArtist]
         *  read as [EnrichmentCandidate.album]/[EnrichmentCandidate.albumArtist],
         *  so a still-resolving row also sorts correctly under
         *  [MetadataSortMode.ALBUM]/[MetadataSortMode.ALBUM_ARTIST]. */
        val album: String = "",
        val albumArtist: String? = null,
    ) : ReviewQueueRow()
}

/**
 * In-memory sort over the review queue. Sort/filter stays IN-MEMORY, not
 * Paging-3/DB-`WHERE`.
 *
 * A distinct enum from `ManageDuplicatesScreen`'s own `DuplicateSortMode`
 * (that one is `private` to its own file) rather than promoting/reusing that
 * private type — the REUSE is the sort-chip INTERACTION shape, not this
 * specific enum's cases.
 *
 * [ALBUM]/[ALBUM_ARTIST] mirror `LibraryScreen`'s own track-sort axis set —
 * every mode here names a plain field a listener can recognize, the
 * same discipline [EnrichmentReviewCopy.sortModeLabel] already documents.
 *
 * **[STATUS]** — the "All" tab is a pipeline
 * monitor; sorting by [STATUS] CLUSTERS rows by where they sit in the pipeline
 * (fingerprinting / identifying / fetching details / fetching art, then the
 * resolved rows grouped by verdict tier). Not a metadata field like the others
 * — a process-state axis; see [statusOrder]. The grouping is expressed purely
 * as row ORDER (adjacent same-status rows), NOT section headers; each row
 * already carries its own stage/tier label, so the clusters read without a
 * separate header row.
 */
enum class MetadataSortMode { TITLE, ARTIST, ALBUM, ALBUM_ARTIST, STATUS }

/**
 * Sorts [rows] per [mode] — the pure logic half of the sort (the
 * chip UI itself, and the [collator]'s own construction site, live in the
 * UI layer; this function accepts a caller-supplied [java.text.Collator] so a
 * ViewModel-level caller can `remember`/cache one rather than allocating
 * fresh on every recomposition — the same locale-aware, case-insensitive
 * comparison discipline `ManageDuplicatesScreen`'s own sort already applies,
 * `strength = SECONDARY`).
 *
 * **[MetadataSortMode.ALBUM]/[MetadataSortMode.ALBUM_ARTIST]** mirror the
 * [TITLE]/[ARTIST] branches exactly — [rowAlbum]/[rowAlbumArtist] resolve
 * the same collator-compared `String` key, sourced from the song's CURRENT
 * metadata.
 *
 * **Whole-library scale.** A single
 * `sortedWith` pass over the FULL in-memory row list, O(n log n) — no
 * per-row I/O, no recomputation of [ReviewQueueRow.Ready.candidate]`.verdict`
 * (already carried on the row, never re-classified here). See
 * `EnrichmentReviewSortTest`'s own benchmark for the measured shape at
 * a realistic whole-library row count.
 */
fun sortReviewQueueRows(
    rows: List<ReviewQueueRow>,
    mode: MetadataSortMode,
    collator: java.text.Collator = defaultReviewSortCollator(),
): List<ReviewQueueRow> = when (mode) {
    MetadataSortMode.TITLE -> rows.sortedWith(compareBy(collator) { rowTitle(it) })
    MetadataSortMode.ARTIST -> rows.sortedWith(compareBy(collator) { rowArtist(it) })
    MetadataSortMode.ALBUM -> rows.sortedWith(compareBy(collator) { rowAlbum(it) })
    MetadataSortMode.ALBUM_ARTIST -> rows.sortedWith(compareBy(collator) { rowAlbumArtist(it) })
    // Group by pipeline stage (statusOrder), title as the stable secondary
    // key within each group so a status cluster still reads alphabetically.
    MetadataSortMode.STATUS ->
        rows.sortedWith(compareBy<ReviewQueueRow> { statusOrder(it) }.thenBy(collator) { rowTitle(it) })
}

/**
 * Pipeline-progress sort key for [MetadataSortMode.STATUS].
 * The "All" tab is a pipeline monitor; this key orders rows along
 * the WHOLE progression a listener thinks in:
 *
 * 1. In-progress rows first, clustered by how far they are through the pipeline
 *    ([EnrichmentStage] ordinal: FINGERPRINT < MBID < RELEASE < ART). A
 *    [ReviewQueueRow.Resolving] never carries a terminal stage (its own KDoc),
 *    so only the four in-flight stages are reachable; the coerce keeps the key
 *    total even if a future in-flight stage is added.
 * 2. Then the already-resolved [ReviewQueueRow.Ready] rows, grouped **by verdict
 *    tier** — NOT lumped into one undifferentiated block. Ordered by
 *    [EnrichmentVerdictClassifier.EnrichmentVerdictTier]
 *    ordinal, the SAME order the tier tabs present ([EnrichmentTierChipRow]
 *    iterates `EnrichmentVerdictTier.entries`), so the All-tab status grouping
 *    reads consistently with the tabs.
 *
 * Resolved tiers all sort strictly after ART (`ART.ordinal + 1 + tier.ordinal`),
 * so no resolved row ever interleaves with an in-flight one.
 */
internal fun statusOrder(row: ReviewQueueRow): Int = when (row) {
    is ReviewQueueRow.Resolving ->
        row.stage.ordinal.coerceAtMost(com.voxmachinaaudio.player.data.enrichment.EnrichmentStage.ART.ordinal)
    is ReviewQueueRow.Ready ->
        com.voxmachinaaudio.player.data.enrichment.EnrichmentStage.ART.ordinal + 1 + row.candidate.verdict.tier.ordinal
}

/** Locale-aware, case/accent-insensitive collator — same construction
 *  (`strength = SECONDARY`) `ManageDuplicatesScreen.kt`'s own sort uses,
 *  duplicated here rather than shared (that one is `private` to a Compose
 *  file this layer must not depend on). */
fun defaultReviewSortCollator(): java.text.Collator =
    java.text.Collator.getInstance(java.util.Locale.getDefault()).apply {
        strength = java.text.Collator.SECONDARY
    }

/** `internal`, not `private` — reused by [com.voxmachinaaudio.player.ui.screens.enrichment.EnrichmentReviewQueueScreen]'s
 *  own [com.voxmachinaaudio.player.ui.components.FastScrollSidebar] wiring
 *  to build the letter-index off the SAME
 *  display value the active [MetadataSortMode] sorts by, never a
 *  re-derived/divergent one. */
internal fun rowTitle(row: ReviewQueueRow): String = when (row) {
    is ReviewQueueRow.Ready -> row.candidate.title
    is ReviewQueueRow.Resolving -> row.title
}

internal fun rowArtist(row: ReviewQueueRow): String = when (row) {
    is ReviewQueueRow.Ready -> row.candidate.artist
    is ReviewQueueRow.Resolving -> row.artist
}

internal fun rowAlbum(row: ReviewQueueRow): String = when (row) {
    is ReviewQueueRow.Ready -> row.candidate.album
    is ReviewQueueRow.Resolving -> row.album
}

/** Same blank-falls-back-to-artist idiom as [com.voxmachinaaudio.player.data.Song.effectiveAlbumArtist]
 *  (that helper is scoped to the `Song` domain type, not [SongEntity] — this
 *  is the same rule applied at this layer's own type). */
internal fun rowAlbumArtist(row: ReviewQueueRow): String = when (row) {
    is ReviewQueueRow.Ready -> row.candidate.albumArtist?.takeUnless { it.isBlank() } ?: row.candidate.artist
    is ReviewQueueRow.Resolving -> row.albumArtist?.takeUnless { it.isBlank() } ?: row.artist
}

/**
 * Builds every [FieldComparison] a candidate is classified over from
 * [pending]'s recording-scoped `fetched*` columns and [candidates]' own
 * release-scoped fields, against [song]'s live tag values.
 *
 * **Grain split — [candidates] is the release-scoped source.**
 * ALBUM/ALBUM_ARTIST/YEAR/ART read from [EnrichmentCandidateEntity]
 * (that class's own KDoc), not `PendingEnrichmentEntity`.
 * [EnrichmentFetchPass.processReleaseStage] writes up to `MAX_CANDIDATES`
 * rows per song, so [candidates] routinely carries MORE
 * than one row in production.
 *
 * **The primary candidate is resolved via [selectedCandidate]:** [selectedRank]
 * (this function's own parameter, below) wins when it matches a candidate's
 * [EnrichmentCandidateEntity.rank], falling back to the lowest-rank element
 * only when [selectedRank] is `null` or names no surviving candidate — the
 * "rank 0 is primary" default. `null` when [candidates] is empty (no release
 * resolved yet, or an honest RELEASE-stage absence — same distinction
 * [EnrichmentFetchPass.processReleaseStage]'s own KDoc draws). Callers that
 * supply no picker selection pass `selectedRank = null`, so the observed
 * behavior is rank-0-primary; the read is [selectedRank]-aware BY
 * CONSTRUCTION.
 *
 * **DISC/TRACK.**
 * [SongEntity.discNumber]/[SongEntity.trackNumber] vs the
 * primary candidate's [EnrichmentCandidateEntity.fetchedDiscNumber]/
 * `fetchedTrackNumber` — release-grain, confident-match-gated,
 * same primary-candidate resolution as ALBUM/ALBUM_ARTIST/YEAR below.
 *
 * **The SIX release-grain edition fields (MEDIA/BARCODE/COUNTRY/
 * RELEASE_DATE, alongside DISC/TRACK above) — same primary-candidate
 * resolution.** `EnrichmentCandidateEntity.fetchedMediaFormat`/
 * `fetchedBarcode`/`fetchedCountry`/`fetchedReleaseDate` vs
 * [SongEntity.albumMedia]/[SongEntity.albumBarcode]/[SongEntity.country]/
 * [SongEntity.releaseDate] — the EXACT same `SongEntity` columns the
 * sibling Discogs leg's own `discogsBuildFieldComparisons` already compares
 * against (no merge between the two producers, each leg's own
 * review queue classifies independently against this SAME live file value).
 *
 * **The THREE recording-grain credit fields (PRODUCER/MIXER/ENGINEER) —
 * read straight off [pending], like GENRE/ISRC/COMPOSER below, never
 * per-candidate.** `PendingEnrichmentEntity.fetchedProducer`/`fetchedMixer`/
 * `fetchedEngineer` vs [SongEntity.producer]/[SongEntity.mixer]/
 * [SongEntity.engineer] — same `SongEntity` columns the Discogs leg already
 * compares against.
 *
 * **YEAR's existing-file value is [SongEntity.releaseYear]**, an
 * `Int?` column. Converted to the `String?` form the
 * other fields compare in, matching [EnrichmentCandidateEntity.fetchedYear]'s
 * own 4-digit-string shape — `null` (no release year on file) resolves
 * through [EnrichmentVerdictClassifier.classifyField] to FILL when
 * a fetched year exists; a NON-null
 * [SongEntity.releaseYear] resolves to MATCH (equal) or
 * KEEP_MINE (differing — YEAR is a soft field, so it never escalates to
 * CONFLICT), never silently treated as absent.
 *
 * **GENRE/ISRC/COMPOSER — all three
 * RECORDING-scoped, read straight off [pending] like TITLE/ARTIST, never
 * per-candidate like ALBUM/ALBUM_ARTIST/YEAR/ART** (ISRC/COMPOSER
 * share the same `pending_enrichment` recording-scoped columns as GENRE). Existing-file
 * values read [SongEntity.genre]/[SongEntity.isrc]/[SongEntity.composer] —
 * the same durable columns the Discogs leg's own `discogsBuildFieldComparisons`
 * already compares GENRE against (no merge between the two
 * producers; each leg's own review queue classifies independently against
 * this SAME live file value). `null`/blank [PendingEnrichmentEntity.fetchedGenre]/
 * `.fetchedIsrc`/`.fetchedComposer` resolves through [EnrichmentVerdictClassifier.classifyField]
 * to NO_DATA, same as every other genuinely-absent soft field
 * (absent is never a fabricated blank).
 */
fun buildFieldComparisons(
    pending: PendingEnrichmentEntity,
    song: SongEntity,
    candidates: List<EnrichmentCandidateEntity> = emptyList(),
    /**
     * When non-null and
     * a matching [EnrichmentCandidateEntity.rank] exists in [candidates],
     * THAT candidate becomes primary instead of the rank-0 default — the
     * read-side half of "the fields compared/written are exactly the
     * user-picked candidate's". `null` (no picker selection)
     * preserves the rank-0-as-primary reading. An
     * out-of-range value (no candidate at that rank) falls back to rank-0
     * rather than silently comparing against nothing.
     */
    selectedRank: Int? = null,
): List<FieldComparison> {
    val primary = selectedCandidate(candidates, selectedRank)
    return listOf(
        FieldComparison(EnrichmentField.TITLE, song.title, pending.fetchedTitle),
        FieldComparison(EnrichmentField.ARTIST, song.artist, pending.fetchedArtist),
        FieldComparison(EnrichmentField.ALBUM, song.album, primary?.fetchedAlbum),
        FieldComparison(EnrichmentField.ALBUM_ARTIST, song.albumArtist, primary?.fetchedAlbumArtist),
        FieldComparison(EnrichmentField.YEAR, song.releaseYear?.toString(), primary?.fetchedYear),
        // Release-grain, confident-match-gated,
        // same primary-candidate resolution as ALBUM/YEAR above
        // (this function's own KDoc, "DISC/TRACK" section).
        FieldComparison(EnrichmentField.DISC, song.discNumber?.toString(), primary?.fetchedDiscNumber?.toString()),
        FieldComparison(EnrichmentField.TRACK, song.trackNumber?.toString(), primary?.fetchedTrackNumber?.toString()),
        // ART's existingFileValue reads the
        // song's own CURRENT cover with the same `embeddedArtPath ?: albumArtUri`
        // priority [SongEntity]'s own KDoc documents elsewhere (e.g.
        // `SongEntity.kt:803`) — an embedded picture wins over a folder-level
        // sidecar when both exist, matching [ArtCarrierDetector]'s own
        // "embedded is the canonical carrier once present" posture. Without
        // it an APPLIED cover would re-classify FILL forever. Soft
        // field ([EnrichmentField.ART.isHardKey] == false), so
        // [EnrichmentVerdictClassifier.classifyField] resolves a genuine
        // difference to KEEP_MINE, never CONFLICT — [isArtOffered] (below)
        // is the SIBLING signal that turns that KEEP_MINE case into an
        // opt-in replacement offer, without ever touching `verdict.fills`/
        // `verdict.conflicts`/`verdict.tier`.
        FieldComparison(EnrichmentField.ART, song.embeddedArtPath ?: song.albumArtUri, primary?.artLocator),
        // Recording-scoped, read
        // straight off `pending` (this function's own KDoc "GENRE/ISRC/
        // COMPOSER" section).
        FieldComparison(EnrichmentField.GENRE, song.genre, pending.fetchedGenre),
        FieldComparison(EnrichmentField.ISRC, song.isrc, pending.fetchedIsrc),
        FieldComparison(EnrichmentField.COMPOSER, song.composer, pending.fetchedComposer),
        // The remaining four release-grain edition
        // fields, same primary-candidate resolution as ALBUM/YEAR/DISC/TRACK
        // (this function's own KDoc, "SIX release-grain edition fields"
        // section). existingFileValue sources are the EXACT same SongEntity
        // columns the sibling Discogs leg's own buildFieldComparisons
        // already reads.
        FieldComparison(EnrichmentField.MEDIA, song.albumMedia, primary?.fetchedMediaFormat),
        FieldComparison(EnrichmentField.BARCODE, song.albumBarcode, primary?.fetchedBarcode),
        FieldComparison(EnrichmentField.COUNTRY, song.country, primary?.fetchedCountry),
        FieldComparison(EnrichmentField.RELEASE_DATE, song.releaseDate, primary?.fetchedReleaseDate),
        // The three recording-grain credit fields,
        // read straight off `pending` like GENRE/ISRC/COMPOSER above (this
        // function's own KDoc, "THREE recording-grain credit fields"
        // section) — deliberately EXCLUDED from withCandidateSelection's
        // per-candidate re-derive (that function's own KDoc).
        FieldComparison(EnrichmentField.PRODUCER, song.producer, pending.fetchedProducer),
        FieldComparison(EnrichmentField.MIXER, song.mixer, pending.fetchedMixer),
        FieldComparison(EnrichmentField.ENGINEER, song.engineer, pending.fetchedEngineer),
    )
}

/**
 * Classifies [pending]/[song]/[candidates] into a full [EnrichmentCandidate].
 *
 * **[candidateCount] is the REAL per-song candidate row count**
 * (`candidates.size`), not a `releaseMbid != null` presence proxy — the
 * `candidateCount > 1` heresy-mechanization
 * ([EnrichmentVerdictClassifier.classify] step 2) keys off it.
 */
fun buildCandidate(
    pending: PendingEnrichmentEntity,
    song: SongEntity,
    candidates: List<EnrichmentCandidateEntity> = emptyList(),
    /** See [buildFieldComparisons]'s own KDoc for this parameter's
     *  contract; threaded through unchanged so [EnrichmentCandidate.comparisons]/
     *  [EnrichmentCandidate.artLocator] agree with whichever candidate this
     *  call resolved as primary. Does NOT affect [EnrichmentVerdict.candidateCount][EnrichmentVerdictClassifier.EnrichmentVerdict.candidateCount]
     *  — the surviving-candidate COUNT is orthogonal to WHICH one is primary. */
    selectedRank: Int? = null,
): EnrichmentCandidate {
    val comparisons = buildFieldComparisons(pending, song, candidates, selectedRank)
    val primary = selectedCandidate(candidates, selectedRank)
    val verdict = EnrichmentVerdictClassifier.classify(
        ClassifierInput(
            recordingMbid = pending.recordingMbid,
            score = pending.score,
            releaseMbid = primary?.releaseMbid,
            artLocator = primary?.artLocator,
            fields = comparisons,
            candidateCount = candidates.size,
        ),
    )
    return EnrichmentCandidate(
        songId = pending.songId,
        title = song.title,
        artist = song.artist,
        verdict = verdict,
        comparisons = comparisons,
        artLocator = primary?.artLocator,
        matchScore = pending.score,
        candidates = candidates,
        existingAlbumArtUri = song.albumArtUri,
        album = song.album,
        albumArtist = song.albumArtist,
    )
}

/**
 * **The ART opt-in replacement
 * signal, SIBLING to [EnrichmentVerdictClassifier.classify], never routed
 * through it.** It mirrors the Discogs soft-conflict shape
 * ([com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsFieldComparison.isConflict]
 * — a plain derived property off the raw
 * comparison values, computed independently of the tier/fills/conflicts
 * machinery).
 *
 * `true` exactly when the ART [FieldComparison] on [comparisons] carries a
 * non-blank [FieldComparison.existingFileValue] (the song already has a
 * cover) AND a non-blank
 * [FieldComparison.fetchedValue] (a candidate cover was actually resolved)
 * that DIFFER — the same raw-value shape
 * [EnrichmentVerdictClassifier.classifyField] would resolve to KEEP_MINE for
 * a soft field, but read here directly off the comparison rather than by
 * calling that function, so this signal can never accidentally ride along
 * with a future change to the shared classifier's table. An art-LESS song
 * (existingFileValue blank) is never "offered" here — it stays the ordinary
 * FILL path [EnrichmentVerdictClassifier.classify] already produces
 * unchanged. `false` when [comparisons] carries no ART entry (should not
 * occur — [buildFieldComparisons] always emits one — but fails closed rather
 * than throwing).
 */
val EnrichmentCandidate.isArtOffered: Boolean
    get() {
        val art = comparisons.find { it.field == EnrichmentField.ART } ?: return false
        val existing = art.existingFileValue?.takeIf { it.isNotBlank() }
        val fetched = art.fetchedValue?.takeIf { it.isNotBlank() }
        return existing != null && fetched != null && existing != fetched
    }

/**
 * Resolves the primary [EnrichmentCandidateEntity] out of [candidates] — the
 * shared rank-selection rule [buildFieldComparisons] and [buildCandidate]
 * both apply. [selectedRank] non-null and matching some element's
 * [EnrichmentCandidateEntity.rank] wins; otherwise (or on no match) falls
 * back to the lowest-rank element — the "rank 0 is primary" default. `null`
 * when [candidates] is empty.
 *
 * **Public, not `private`.**
 * [EnrichmentReviewViewModel.performAccept][com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]
 * reuses this SAME rule against [EnrichmentCandidate.candidates] — the
 * in-memory candidate list already carried on the [EnrichmentCandidate] the
 * user is looking at — rather than re-querying
 * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao]
 * fresh at accept time. Re-reading the DB there would break every offline
 * [buildCandidate]-constructed test candidate not also
 * seeded into the DB's `enrichment_candidate` table (an established test
 * pattern throughout this codebase), and — more importantly — sourcing from
 * the SAME object the listener is currently viewing is the more honest
 * WYSIWYG read: no possible race with a concurrent candidate-row write
 * landing between this read and the dispatch.
 */
fun selectedCandidate(candidates: List<EnrichmentCandidateEntity>, selectedRank: Int?): EnrichmentCandidateEntity? {
    val byRank = selectedRank?.let { rank -> candidates.find { it.rank == rank } }
    return byRank ?: candidates.minByOrNull { it.rank }
}

/**
 * **Display-side re-derivation for the
 * per-track edition picker.** [EnrichmentReviewRepository.observeQueueRows]
 * always builds [EnrichmentCandidate] with `selectedRank = null` (rank-0
 * primary) — the picker itself is UI-owned state
 * ([com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel]'s
 * `selectedCandidateRank`), so once a listener picks a different edition the
 * release-scoped field rows (ALBUM/ALBUM_ARTIST/YEAR/ART) must visibly swap
 * to THAT candidate's own values — otherwise the picker would read as inert
 * (pick a cover, watch nothing on screen change).
 *
 * **TEN release-scoped
 * [FieldComparison.fetchedValue]s are patched** (ALBUM/ALBUM_ARTIST/
 * YEAR/ART plus DISC/TRACK/MEDIA/BARCODE/
 * COUNTRY/RELEASE_DATE). TITLE/ARTIST/GENRE/ISRC/
 * COMPOSER/PRODUCER/MIXER/ENGINEER are recording-scoped — unaffected by
 * which release is picked, [buildFieldComparisons]'s own KDoc (so they are
 * deliberately EXCLUDED from this re-derive) — and
 * re-classifies each patched comparison via [EnrichmentVerdictClassifier.classifyField]
 * to recompute [EnrichmentVerdict.fills]/[EnrichmentVerdict.conflicts]/
 * [EnrichmentVerdict.matches] for DISPLAY. **Deliberately leaves [EnrichmentVerdict.tier]/
 * [EnrichmentVerdict.contestedReason]/[EnrichmentVerdict.candidateCount]
 * untouched** — a `candidateCount > 1` row is forced CONTESTED
 * regardless of WHICH candidate is currently previewed (the heresy-
 * mechanization step keys off the COUNT, never the picked identity), so the
 * tier must not flicker as the listener browses the grid before picking.
 *
 * A no-op (`this`, unchanged) when [selectedRank] is `null` or [candidates]
 * is empty — the rank-0 reading the repository already built.
 * The ACCEPT-time write is independently re-sourced by
 * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]'s
 * own [selectedCandidate] read — this function only ever
 * feeds what the screen shows, never what gets written.
 */
fun EnrichmentCandidate.withCandidateSelection(selectedRank: Int?): EnrichmentCandidate {
    if (selectedRank == null || candidates.isEmpty()) return this
    val effective = selectedCandidate(candidates, selectedRank) ?: return this
    val patchedComparisons = comparisons.map { comparison ->
        when (comparison.field) {
            EnrichmentField.ALBUM -> comparison.copy(fetchedValue = effective.fetchedAlbum)
            EnrichmentField.ALBUM_ARTIST -> comparison.copy(fetchedValue = effective.fetchedAlbumArtist)
            EnrichmentField.YEAR -> comparison.copy(fetchedValue = effective.fetchedYear)
            EnrichmentField.ART -> comparison.copy(fetchedValue = effective.artLocator)
            EnrichmentField.DISC -> comparison.copy(fetchedValue = effective.fetchedDiscNumber?.toString())
            EnrichmentField.TRACK -> comparison.copy(fetchedValue = effective.fetchedTrackNumber?.toString())
            EnrichmentField.MEDIA -> comparison.copy(fetchedValue = effective.fetchedMediaFormat)
            EnrichmentField.BARCODE -> comparison.copy(fetchedValue = effective.fetchedBarcode)
            EnrichmentField.COUNTRY -> comparison.copy(fetchedValue = effective.fetchedCountry)
            EnrichmentField.RELEASE_DATE -> comparison.copy(fetchedValue = effective.fetchedReleaseDate)
            else -> comparison
        }
    }
    val fills = mutableListOf<EnrichmentField>()
    val conflicts = mutableListOf<EnrichmentField>()
    val matches = mutableListOf<EnrichmentField>()
    for (comparison in patchedComparisons) {
        when (EnrichmentVerdictClassifier.classifyField(comparison)) {
            EnrichmentVerdictClassifier.FieldOutcome.FILL -> fills += comparison.field
            EnrichmentVerdictClassifier.FieldOutcome.CONFLICT -> conflicts += comparison.field
            EnrichmentVerdictClassifier.FieldOutcome.MATCH -> matches += comparison.field
            EnrichmentVerdictClassifier.FieldOutcome.KEEP_MINE, EnrichmentVerdictClassifier.FieldOutcome.NO_DATA -> Unit
        }
    }
    return copy(
        comparisons = patchedComparisons,
        artLocator = effective.artLocator,
        verdict = verdict.copy(fills = fills, conflicts = conflicts, matches = matches),
    )
}
