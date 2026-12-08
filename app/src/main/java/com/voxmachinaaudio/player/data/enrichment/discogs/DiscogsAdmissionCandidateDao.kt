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

import androidx.room.Dao
import androidx.room.Query
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.WRITABLE_FORMAT_FENCE_SQL

/**
 * Admission work-list DAO for [DiscogsFetchPass].
 *
 * **What it does.** [DiscogsFetchPass.run] only WALKS existing rows
 * (`findByStage`), so something must insert the FIRST [PendingDiscogsEnrichmentEntity]
 * row at [DiscogsFetchStage.SEARCH]. This DAO is the producer-side read: every
 * song with usable keying tags (text tags only) and NO existing
 * `pending_discogs_enrichment` row of any kind (any stage — an
 * already-admitted song, however far along, is never re-admitted here).
 *
 * **The admission floor is artist AND title both non-blank, never album.**
 * Album is usually the exact field Discogs enrichment exists to FILL, so
 * requiring it would exclude precisely the songs most in need of enrichment
 * (album must never be a REQUIREMENT for admission, only a nice-to-have
 * search term once admitted). Artist + title is the real floor: essentially
 * every file carries both, so this is the genuine minimum Discogs search
 * key — the inverse case ("artist + album but no title") is a non-case not
 * worth admitting on its own.
 * [com.voxmachinaaudio.player.data.enrichment.network.DiscogsApiClient.search]'s
 * own "send everything present" posture (album/year included in the query
 * whenever non-blank, never required) is what makes this floor sufficient —
 * a song admitted on artist+title alone still sends its album/year to
 * Discogs if it happens to have them.
 *
 * **A dedicated `@Dao` interface, deliberately NOT a method added to
 * [com.voxmachinaaudio.player.data.db.SongDao]** — same Interface
 * Segregation rationale [FingerprintCandidateDao]'s own class KDoc gives:
 * [DiscogsFetchPass]'s
 * only dependency on raw `songs` data for admission is this ONE query, so it
 * depends on this ONE-method interface rather than the full [SongDao]
 * surface every hand-written test fake across this module would otherwise
 * need a new stub for.
 *
 * **Write-fence: the queue admits only files the Engine can write tags to.**
 * A match is saved by writing tags back to the file, so a song the tagger
 * cannot write could only ever be looked up, never saved. This DAO therefore
 * applies the same format fence as [FingerprintCandidateDao]
 * ([WRITABLE_FORMAT_FENCE_SQL]: the tagger's MIME table minus WAV, AIFF and DSD,
 * the WavPack-DSD compression types, and a WavPack MIME with an unknown
 * compression type). [PendingDiscogsEnrichmentDao.deleteWriteFenced] withdraws
 * rows already queued for a song that fails it.
 *
 * **`excluded_discogs_folders` exclusion.** The Discogs exclusion set is an
 * INDEPENDENT mechanism from `excluded_fingerprint_folders`: that set is
 * specifically an AUDIO-fingerprinting scope boundary, a materially different
 * question from "should this folder's EXISTING TEXT TAGS be looked up
 * against Discogs." It is
 * [com.voxmachinaaudio.player.data.db.ExcludedDiscogsFolderEntity]/
 * [com.voxmachinaaudio.player.data.db.ExcludedDiscogsFolderDao], wired here via the
 * same `NOT EXISTS` correlated-subquery shape
 * [FingerprintCandidateDao.fingerprintCandidates] uses: a song under
 * an excluded folder is never admitted to the Discogs pipeline at all — the
 * exclusion is evaluated at ADMISSION time. A song admitted BEFORE its folder was excluded simply never
 * gets a SECOND row (this DAO's own `LEFT JOIN ... IS NULL` guard already
 * prevents re-admission of any already-queued song, excluded folder or
 * not); a fresh exclusion only ever prevents FUTURE admission, it does not
 * retroactively purge an already-queued row (mirrors the fingerprint
 * sibling's own documented residual, `excluded_fingerprint_folders`' class
 * KDoc: "never cleaned up automatically").
 *
 * Unordered, `LIMIT`-bounded — mirrors [FingerprintCandidateDao]'s own
 * "derived, never latched" posture: no cursor, a fresh call always reflects
 * current library ∩ `pending_discogs_enrichment` ∩ `excluded_discogs_folders`
 * state. `LIMIT` bounds one admission sweep's write cost (a full-library
 * `INSERT` burst on a large library's first-ever consent-on pass), not a
 * correctness concern — [DiscogsFetchPass] re-calls this every pass, so an
 * unadmitted candidate left behind by one pass's `LIMIT` is picked up by
 * the next.
 */
@Dao
interface DiscogsAdmissionCandidateDao {

    /**
     * **Expression-index tripwire (KDoc only, no schema change).**
     * `TRIM(songs.artist)`/
     * `TRIM(songs.title)` on the predicate side mean SQLite cannot use a plain
     * index on either column for this query — a full `songs`-table scan is
     * paid on every call, exactly the [FingerprintCandidateDao.fingerprintCandidates]
     * twin's own non-sargable shape (that DAO's own `LOWER(...)`/`TRIM(...)`
     * predicates). The admission watermark ([com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner.admissionWatermarkArmed])
     * is the PRIMARY cure — it stops this query from re-running every
     * [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner.GOVERNOR_POLL_MS]
     * tick once nothing remains to admit. If this query's call frequency or a
     * library's `songs` row count ever makes the scan cost measurable on a
     * real device (`EXPLAIN QUERY PLAN` evidence, not a guess), the follow-on
     * fix is a SQLite expression index, mirroring
     * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByNormalizedArtist]'s
     * own recipe (`SongDao.kt:2114-2132`) verbatim in form:
     * ```sql
     * CREATE INDEX index_songs_lower_trim_artist ON songs(LOWER(TRIM(artist)))
     * CREATE INDEX index_songs_trim_title ON songs(TRIM(title))
     * ```
     * A RECIPE, not a commitment — adding it requires a real Room migration
     * (new `MIGRATION_x_y`, schema version bump), and schema bumps land only at a
     * release tag. MIGRATION TRIPWIRE:
     * this KDoc note deliberately performs NO schema change, NO version bump,
     * NO new index.
     */
    @Query(
        "SELECT songs.* FROM songs " +
            "LEFT JOIN pending_discogs_enrichment AS pde ON pde.songId = songs.id " +
            "WHERE pde.songId IS NULL " +
            "AND TRIM(songs.artist) != '' " +
            "AND TRIM(songs.title) != '' " +
            "AND " + WRITABLE_FORMAT_FENCE_SQL + " " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM excluded_discogs_folders e WHERE " +
            "SUBSTR(songs.canonicalLocation || '/', 1, LENGTH(e.folderPath) + 1) = (e.folderPath || '/')" +
            ") " +
            "LIMIT :limit"
    )
    suspend fun discogsAdmissionCandidates(limit: Int): List<SongEntity>

    /**
     * **The eligible-not-yet-admitted COUNT (Discogs leg).** The
     * EXACT SAME `WHERE`/`NOT EXISTS` predicate as
     * [discogsAdmissionCandidates] above, `LIMIT`/projection dropped for a
     * bare `COUNT(*)` — mirrors
     * [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao.countFingerprintCandidates]'s
     * own AcoustID-leg twin. Provably disjoint from every `pending_discogs_enrichment`
     * row (`pde.songId IS NULL` is this predicate's own first clause), so
     * summing this count against
     * [PendingDiscogsEnrichmentDao.count] can never double-count a song.
     *
     * Same non-sargable `TRIM(artist)`/`TRIM(title)` cost profile as
     * [discogsAdmissionCandidates] — same tripwire, not a new one; see that
     * method's own KDoc.
     */
    @Query(
        "SELECT COUNT(*) FROM songs " +
            "LEFT JOIN pending_discogs_enrichment AS pde ON pde.songId = songs.id " +
            "WHERE pde.songId IS NULL " +
            "AND TRIM(songs.artist) != '' " +
            "AND TRIM(songs.title) != '' " +
            "AND " + WRITABLE_FORMAT_FENCE_SQL + " " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM excluded_discogs_folders e WHERE " +
            "SUBSTR(songs.canonicalLocation || '/', 1, LENGTH(e.folderPath) + 1) = (e.folderPath || '/')" +
            ")"
    )
    suspend fun countDiscogsAdmissionCandidates(): Int
}
