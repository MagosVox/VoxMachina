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

package com.voxmachinaaudio.player.data.enrichment.discogs

import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index

/**
 * Room entity for `discogs_candidate` — the release-scoped candidate half of
 * the Discogs candidate schema.
 *
 * **Mirrors [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity]'s
 * own composite-PK-idempotency shape** — one
 * row per (song, candidate release), PK `(songId, rank)` where [rank] is
 * Discogs' own `results[]` response order, making a retried SEARCH-stage
 * write naturally idempotent-on-resume via `OnConflictStrategy.REPLACE`
 * (same argument as that sibling class's own class KDoc).
 *
 * **Deliberately a SEPARATE table from `enrichment_candidate`** — there is no
 * source discriminator to reuse, and the design keeps review-queue tables
 * per-source parallel while the applied-overlay/backup stays shared.
 */
@Entity(
    tableName = "discogs_candidate",
    primaryKeys = ["songId", "rank"],
    foreignKeys = [
        ForeignKey(
            entity = PendingDiscogsEnrichmentEntity::class,
            parentColumns = ["songId"],
            childColumns = ["songId"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [
        // The foreign key column — mirrors EnrichmentCandidateEntity's own
        // FK-index-advisory rationale.
        Index(value = ["songId"]),
    ],
)
data class DiscogsCandidateEntity(
    /** The owning [PendingDiscogsEnrichmentEntity.songId] — cascade-delete
     *  relationship, class KDoc. */
    val songId: Long,
    /** Discogs' own numeric release id
     *  ([com.voxmachinaaudio.player.data.enrichment.network.DiscogsSearchCandidate.discogsReleaseId]) —
     *  the `/releases/{id}` resource key. */
    val discogsReleaseId: Long,
    /** Discogs' own composite display title (`"Artist - Album"`), raw and
     *  unsplit. Null on an honest absence. */
    val title: String?,
    /** 4-digit release year as a string — never a lossy `Int` parse, same
     *  provenance discipline as
     *  [com.voxmachinaaudio.player.data.enrichment.network.ReleaseCandidate.fetchedYear]. */
    val year: String?,
    /** Genre tags, comma-joined for storage (Room has no native `List<String>`
     *  column type without a TypeConverter; a small denormalized join is
     *  simpler than adding one for a display-only field). Empty
     *  string when Discogs carried none. */
    val genres: String,
    /** Style tags, same comma-joined storage shape as [genres]. */
    val styles: String,
    /** Label names, same comma-joined storage shape as [genres]. */
    val labels: String,
    /** Catalog number, when present. Null on an honest absence. */
    val catalogNumber: String?,
    /** Country string, Discogs' own free-text field. Null on an honest
     *  absence. */
    val country: String?,
    /**
     * **The match-confidence/relevance field.**
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine]'s
     * own derived `[0.0, 1.0]` blend of ordinal position and local
     * string-similarity — NEVER a Discogs-supplied score (Discogs'
     * `/database/search` carries none). The review UI surfaces
     * this alongside [isExactMatch] so a listener never ratifies a text
     * match as if identity were certain.
     */
    val relevance: Double,
    /** [com.voxmachinaaudio.player.data.enrichment.discogs.ScoredDiscogsCandidate.isExactMatch] —
     *  the "exact-vs-fuzzy flag", stored independent of the
     *  blended [relevance] number. */
    val isExactMatch: Boolean,
    /** Whether [DiscogsFetchStage.RESOLVE] has already fetched this
     *  candidate's full `/releases/{id}` resource and folded its fields
     *  (label/catalog/genre/style confirmation) into this row. `false` at
     *  the SEARCH-stage write; [PendingDiscogsEnrichmentDao]/[DiscogsCandidateDao]'s
     *  own RESOLVE-stage writer flips it true — never re-fetched once set
     *  (idempotent-on-resume, same posture as every other terminal write in
     *  this pipeline). */
    val resolved: Boolean = false,
    /** This candidate's 0-based position in Discogs' own `results[]`
     *  response order — the composite PK's second column. NOT a computed
     *  quality/relevance score (see [relevance] for that; mirrors
     *  [com.voxmachinaaudio.player.data.enrichment.network.ReleaseCandidate.rank]
     *  — this column preserves Discogs' OWN order, unrelated to this
     *  engine's derived confidence). */
    val rank: Int,
    /**
     * **Six columns, one matched-track detail per (songId, rank) row.
     * Append-at-tail (positional-constructor safety).** Written at
     * [DiscogsFetchStage.RESOLVE] time by [DiscogsFetchPass], the SAME
     * `/releases/{id}` fetch [resolved]'s own label/catalog/genre/style
     * confirmation already comes from — [DiscogsTrackMatcher.match] against
     * that response's own `tracklist[]`. All null / `false` until RESOLVE
     * runs (mirrors [catalogNumber]/[genres]'s own pre-resolve null/empty
     * default) — a song still at [DiscogsFetchStage.SEARCH] carries no
     * matched-track detail yet, honestly.
     *
     * **[matchedTrackIsConfident] is the fidelity guardrail's own PERSISTED
     * verdict** — [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewModels.discogsBuildFieldComparisons]
     * reads ONLY this flag to decide whether TITLE/ARTIST/TRACK/DISC are
     * even OFFERED as comparisons, never re-derives confidence from the
     * other five columns at review/accept time — a future change to
     * [DiscogsTrackMatcher]'s own confidence formula can never silently
     * reclassify an already-resolved row without a fresh RESOLVE fetch.
     */
    val matchedTrackTitle: String? = null,
    /** Comma-joined, same shape as [genres]/[styles]/[labels] — a matched
     *  tracklist row can carry more than one credited artist. */
    val matchedTrackArtist: String? = null,
    val matchedTrackNumber: Int? = null,
    val matchedTrackDiscNumber: Int? = null,
    /** [DiscogsMatchedTrack] carries no numeric confidence of its own
     *  (class KDoc there: "returns `null`... unless" — a binary confident/
     *  not-confident gate, not a graded score); this column exists for
     *  forward-compatibility with a future graded-confidence matcher
     *  revision and is currently always `1.0` when
     *  [matchedTrackIsConfident] is `true`, `null` otherwise. */
    val matchedTrackConfidence: Double? = null,
    val matchedTrackIsConfident: Boolean = false,
    /**
     * **Transient Discogs art preview — append-at-tail (positional-constructor
     * safety).** Discogs' own `cover_image`/`thumb`
     * URL for this candidate, captured for FREE off the SEARCH-stage
     * response ([com.voxmachinaaudio.player.data.enrichment.network.DiscogsSearchCandidate.imageUrl] —
     * zero extra API calls). Display-only: a governed, NON-CACHED fetch at
     * VIEW time renders a transient thumbnail from this URL
     * ([com.voxmachinaaudio.player.ui.components.DiscogsEditionPicker]'s
     * own class KDoc) — this column is NEVER read by any write/embed/persist
     * path, and the fetched bytes are NEVER passed to
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentArtCache].
     * Null on an honest absence (some releases carry no Discogs image at
     * all) — the picker/detail UI falls back to a placeholder tile.
     */
    val imageUrl: String? = null,
    /**
     * **Seven columns, append-at-tail (positional-constructor safety).** All
     * written at [DiscogsFetchStage.RESOLVE] time by [DiscogsFetchPass], the SAME
     * `/releases/{id}` fetch [resolved]'s own label/catalog/genre/style
     * confirmation already comes from. **BLIND-WRITE BY DESIGN — none of
     * these seven have a [com.voxmachinaaudio.player.data.db.SongEntity]
     * readback column**, so [com.voxmachinaaudio.player.data.enrichment.discogs.discogsBuildFieldComparisons]
     * builds their comparisons with `currentValue = null` always (fill-only,
     * never a conflict state).
     *
     * [releaseDate] — [com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient.parseReleasedDate]-
     * guarded full `YYYY-MM-DD`, `null` on any partial/placeholder shape
     * (never a fabricated day).
     *
     * [barcode] — `identifiers[]` type=Barcode, first value present.
     *
     * [media] — `formats[]` name+descriptions, joined by convention
     * (`"Vinyl (Album, Stereo)"`).
     *
     * [composer]/[producer]/[engineer]/[mixer] — `extraartists[]`, curated
     * role-normalized + release/track-scoped
     * ([com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsMatchEngine.normalizeCredits]),
     * multiple names joined `"; "` (the on-disk multi-value convention —
     * semicolon-space, distinct from [genres]/[styles]/[labels]'s
     * OWN plain comma storage-join, which is not retrofitted). [composer]
     * wires into the EXISTING shared `EnrichmentField.COMPOSER` row —
     * never a second field/code/native row.
     */
    val releaseDate: String? = null,
    val barcode: String? = null,
    val media: String? = null,
    val composer: String? = null,
    val producer: String? = null,
    val engineer: String? = null,
    val mixer: String? = null,
)
