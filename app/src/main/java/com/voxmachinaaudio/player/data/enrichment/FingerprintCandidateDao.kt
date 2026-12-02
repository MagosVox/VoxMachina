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

import androidx.room.Dao
import androidx.room.Query
import com.voxmachinaaudio.player.data.db.SongEntity

/**
 * Work-list DAO for [EnrichmentFingerprintWorker] — the independent,
 * guaranteed-coverage fingerprint-decode work class
 * ([com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass.ENRICHMENT_FINGERPRINT]).
 * Deliberately not hard-coupled to the loudness pass.
 *
 * **A dedicated `@Dao` interface, deliberately NOT a method added to
 * [com.voxmachinaaudio.player.data.db.SongDao].**
 * Room `@Query` methods are abstract with codegen-supplied
 * bodies — an interface addition to `SongDao` is a genuinely new abstract
 * member every hand-fake `SongDao` implementation across this suite (30+
 * files: `StubSongDao`, `FakeSongDao`, `NoopSongDao`, etc.) would need to
 * implement, purely to satisfy the compiler for tests that have nothing to do
 * with fingerprint candidates. Room supports multiple `@Dao` interfaces over
 * the same `songs` table with no schema cost — this is the Interface
 * Segregation fix: [EnrichmentFingerprintPass.run]'s only dependency on
 * "songs" data is this ONE query, so it depends on this ONE-method interface
 * rather than the full ~80-method [com.voxmachinaaudio.player.data.db.SongDao]
 * surface.
 *
 * **Keyed on ENRICHMENT coverage (`pending_enrichment`), NEVER on loudness
 * coverage — the exact axis [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates]
 * keys on.** A song with NO
 * `pending_enrichment` row has never had a fingerprint attempted, OR had one
 * cancelled mid-decode (the row is born only at the fingerprint OUTCOME,
 * [EnrichmentFingerprintRecorder.recordOutcome], never up-front; a
 * cancelled decode leaves no row at all). Independent of whatever
 * `loudness_measurements` state that song happens to carry. An
 * already-loudness-measured library therefore still surfaces every song
 * here.
 *
 * **Fingerprintable-format eligibility.** A row is
 * admitted only if its lowercased MIME is one our tagger maps
 * ([com.voxmachinaaudio.player.audio.tagworker.TaglibTagKind.KIND_BY_MIME_TYPE])
 * and is not a fidelity-policy format write-back refuses
 * ([com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]'s
 * `FENCED_WRITE_MIME_TYPES`: WAV/AIFF/DSD; the reason is given there), and
 * neither WavPack-DSD compressionType guard refuses it. This is the SQL form of
 * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.isFingerprintableFormat]
 * plus [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator.isFencedCompressionType]
 * and the third guard below. A Room `@Query` cannot reference a Kotlin `Map` or
 * `Set` constant, so the admitted MIMEs (the tagger's keys minus the policy set,
 * today all sixteen keys) are restated literally in SQL, identically in both
 * queries below, the same posture
 * [com.voxmachinaaudio.player.data.db.SongDao]'s own `countDsd` takes for
 * [SongEntity.DSD_MIME_TYPES]/[SongEntity.DSD_COMPRESSION_TYPES]. A change to
 * the tagger's table or to the policy set changes both lists.
 *
 * Every other MIME (one the tagger cannot write, such as WMA, Matroska, WebM,
 * the raw Dolby/DTS streams, bare AAC, TAK, TTA, Musepack, an unusual WAV or
 * AIFF spelling, or the wildcard MIME the folder walker stores when it
 * knows no better) is not selected: no match for such a row could ever be
 * saved
 * ([com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder]
 * finds no tag kind for it; the policy formats are refused by
 * [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackOutcome.AbortedFencedFormat]),
 * so fingerprinting one would spend a whole-file decode for nothing, AND would
 * starve every OTHER candidate behind it forever if the tap then refused it:
 * this table has no per-song "skip" bookkeeping, so such a row would reappear
 * at the head of every future pass's result set (`LIMIT`-bounded — see
 * [EnrichmentFingerprintPass]) with nothing ever advancing past it. The tap
 * ([EnrichmentFingerprintTapWiring]) admits exactly the same set, so no row
 * selected here is refused there.
 *
 * **A null MIME is not admitted.** No writer accepts one (an accept or a
 * revert of a null-MIME row is refused before any write), and SQLite's
 * `NULL IN (...)` is not true, so the `IN` clause excludes it with no extra
 * guard. `compressionType` is nullable too; its `IS NULL OR ...` guard below
 * keeps a null compressionType from being silently excluded by SQLite's
 * three-valued `NOT IN` logic (the WavPack third guard then decides those rows).
 *
 * **Third fenced-format guard — [TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown]
 * MIRRORED in SQL text.** The MIME admission and [isFencedCompressionType] alone
 * leave out the third fenced-format guard — a WavPack-family-MIME row
 * (`audio/x-wavpack` / `audio/wavpack`) whose `compressionType` is `null` is
 * an admitted MIME and NOT a DSD-4CC compressionType, so without this clause it
 * would still be SELECTED here, decoded, then refused at the Path B choke point
 * ([EnrichmentFingerprintTapWiring.measureWithOptionalFingerprintTap]) — but a
 * refused tap never reaches [EnrichmentFingerprintRecorder.recordOutcome], so
 * no `pending_enrichment` row is ever created and `pe.songId IS NULL`
 * re-selects the SAME row on every future pass: an unbounded whole-file-decode
 * livelock. **This null-`compressionType`
 * cohort is NOT one homogeneous "un-rescanned, will self-heal later" set — it
 * is two distinct populations, and the clause fences BOTH the same way:**
 * (a) rows genuinely awaiting (or missed by) a rescan that would otherwise
 * populate `compressionType`, and (b) rows that are null **permanently, by
 * design** — a genuine WavPack-**PCM** file. Per `LibrarySyncManager.kt`
 * (Tier 3 routing, ~:3262-3267) and `WavpackExtractor`, only WavPack-**DSD**
 * content ever receives `compressionType = "WVDSD"`; WavPack-PCM content
 * deliberately leaves `compressionType` `null` and no future rescan changes
 * that. Population (b) therefore never "resolves" or ages out of this guard —
 * it stays fenced for the life of the row. That is the correct, and only
 * safe, behavior here: this guard fences on "compressionType is unresolved,
 * whatever the reason," not on "compressionType will eventually be known," and
 * both populations are equally unenrichable via the identical writeback fence
 * ([TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown] refuses both the
 * same way, for the same reason — the write-back path cannot tell a permanently-
 * null PCM row from a transiently-null one either). The clause below MIRRORS
 * [TagWriteBackOrchestrator.isWavpackCompressionTypeUnknown] EXACTLY
 * (`mimeType.lowercase() in WAVPACK_SNIFFABLE_MIMES && compressionType == null`)
 * and MUST stay in lockstep with it — a change to that function's MIME set or
 * null-semantics that is not mirrored here reopens this same livelock.
 *
 * Unordered, `LIMIT`-bounded — each candidate triggers a whole-file decode (a
 * few seconds/song — the SAME decode a loudness measurement runs, which this
 * pass taps) and this query projects full [SongEntity] rows, so an unbounded
 * full-library projection is not the safe default here (contrast
 * [com.voxmachinaaudio.player.data.db.SongDao.backfillCandidates]'s
 * own unbounded fetch over a much narrower projection). **Derived, never
 * latched** — no cursor, a fresh call always reflects current
 * library ∩ `pending_enrichment` state.
 *
 * **Fingerprint-scope exclusion — SQL `WHERE`, never a Kotlin post-filter.**
 * The final
 * `NOT EXISTS` clause is the complement of
 * [com.voxmachinaaudio.player.data.LibrarySyncManager.isWithinGrantedScope]'s
 * trailing-slash-bounded `startsWith` primitive (one prefix-matcher
 * — no second prefix-match function is introduced), reimplemented in pure SQL
 * over [com.voxmachinaaudio.player.data.db.ExcludedFingerprintFolderEntity]:
 * `SUBSTR(songs.canonicalLocation || '/', 1, LENGTH(e.folderPath) + 1) =
 * (e.folderPath || '/')` is the exact SQL mirror of
 * `"$canonicalLocation/".startsWith("$folderPath/")` — a prefix comparison on
 * the concrete substring, deliberately NOT a `LIKE '...%'` pattern, so no
 * `%`/`_` wildcard-escaping question ever arises for a folder path that
 * happens to contain those characters (the Kotlin primitive it mirrors has no
 * such concern either). A folder excludes its own exact path too — when
 * `canonicalLocation == folderPath` the two sides are byte-identical. A
 * post-query Kotlin filter would instead reproduce the livelock this class's
 * own `LIMIT`-bounded/unordered posture documents above: a `LIMIT`-bounded
 * page entirely full of excluded rows would return zero *visible* candidates
 * every call while never advancing past them, because nothing marks an
 * excluded row as "seen" the way an admitted candidate's `pending_enrichment`
 * row does. The `WHERE`-clause form instead lets SQLite skip excluded rows
 * BEFORE the `LIMIT`, so the page is always filled from genuinely in-scope
 * candidates. [com.voxmachinaaudio.player.data.db.SongDao.tagEnrichmentCandidates]
 * (the local tag re-extraction pass) is deliberately NOT filtered here or
 * there — it is not a fingerprint source, and it has no `canonicalLocation`
 * projection to filter on; filtering it would be scope-creep.
 */
@Dao
interface FingerprintCandidateDao {

    /**
     * **Expression-index tripwire (KDoc only, no schema change).**
     * `LOWER(songs.mimeType)`/
     * `TRIM(songs.compressionType)` on the predicate side mean SQLite cannot
     * use a plain index on either column for this query — a full
     * `songs`-table scan is paid on every call, the AcoustID twin of
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAdmissionCandidateDao]'s
     * own non-sargable `TRIM(artist)`/`TRIM(title)` predicate. The scanner's
     * watermark ([com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]'s
     * `admissionWatermarkArmed`) is the PRIMARY cure — it stops this query
     * from re-running every
     * [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.GOVERNOR_POLL_MS]
     * tick once nothing remains to fingerprint. If this query's call
     * frequency or a library's `songs` row count ever makes the scan cost
     * measurable on a real device (`EXPLAIN QUERY PLAN` evidence, not a
     * guess), the follow-on fix is a SQLite expression index, mirroring
     * [com.voxmachinaaudio.player.data.db.SongDao.songIdsByNormalizedArtist]'s
     * own recipe (`SongDao.kt:2114-2132`) verbatim in form:
     * ```sql
     * CREATE INDEX index_songs_lower_mimetype ON songs(LOWER(mimeType))
     * CREATE INDEX index_songs_trim_compressiontype ON songs(TRIM(compressionType))
     * ```
     * A RECIPE, not a commitment — adding it requires a real Room migration
     * (new `MIGRATION_x_y`, schema version bump) at a release tag.
     * MIGRATION TRIPWIRE: this KDoc note deliberately performs NO schema
     * change, NO version bump, NO new index.
     */
    @Query(
        "SELECT songs.* FROM songs " +
            "LEFT JOIN pending_enrichment AS pe ON pe.songId = songs.id " +
            "WHERE pe.songId IS NULL " +
            "AND LOWER(songs.mimeType) IN (" +
            "'audio/mpeg','audio/mp3'," +
            "'audio/flac','audio/x-flac'," +
            "'audio/ogg','audio/vorbis','audio/opus','audio/speex','audio/x-speex'," +
            "'audio/mp4','audio/x-m4a','audio/mp4a-latm'," +
            "'audio/x-wavpack','audio/wavpack','audio/x-ape','audio/ape'" +
            ") " +
            "AND (songs.compressionType IS NULL OR TRIM(songs.compressionType) NOT IN ('WVDSD','DST','DSD')) " +
            // Third fenced-format guard — mirrors isWavpackCompressionTypeUnknown
            // EXACTLY (WavPack-family MIME + NULL compressionType is refused, not
            // silently admitted). See the class KDoc above for the livelock this
            // clause closes; keep in lockstep with that function.
            "AND NOT (songs.mimeType IS NOT NULL AND LOWER(songs.mimeType) IN " +
            "('audio/x-wavpack','audio/wavpack') AND songs.compressionType IS NULL) " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM excluded_fingerprint_folders e WHERE " +
            "SUBSTR(songs.canonicalLocation || '/', 1, LENGTH(e.folderPath) + 1) = (e.folderPath || '/')" +
            ") " +
            "LIMIT :limit"
    )
    suspend fun fingerprintCandidates(limit: Int): List<SongEntity>

    /**
     * **The eligible-not-yet-enrolled COUNT.**
     * The EXACT SAME
     * `WHERE`/`NOT EXISTS` predicate as [fingerprintCandidates] above, with
     * `LIMIT` and the row projection dropped for a bare `COUNT(*)` — this is
     * the "still-identifying gap"'s fingerprinting-front term: the
     * denominator is eligible-not-yet-enrolled songs + ALL pending rows.
     * Provably disjoint from every
     * `pending_enrichment` row (`pe.songId IS NULL` is this predicate's own
     * first clause), so summing this count against
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao.count]
     * can never double-count a song.
     *
     * **Same non-sargable cost profile as [fingerprintCandidates] — same
     * tripwire, not a new one.** This is a `COUNT` over the identical
     * `LOWER(mimeType)`/`TRIM(compressionType)` predicate that method's own
     * class KDoc already documents as unindexed-by-design; a `COUNT` pays a
     * cheaper full scan than materializing rows (no row projection), but is
     * still a full `songs`-table scan per call — the SAME expression-index
     * recipe documented there covers this query too if it is ever needed.
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentAcquisitionStatus]'s
     * own poll caller is responsible for not hammering this every tick once
     * the pipeline is complete (see that
     * class's KDoc for the poll-cadence discipline; this DAO method itself
     * performs no caching/watermarking of its own, mirroring
     * [fingerprintCandidates]'s identical "derived, never latched" posture).
     */
    @Query(
        "SELECT COUNT(*) FROM songs " +
            "LEFT JOIN pending_enrichment AS pe ON pe.songId = songs.id " +
            "WHERE pe.songId IS NULL " +
            "AND LOWER(songs.mimeType) IN (" +
            "'audio/mpeg','audio/mp3'," +
            "'audio/flac','audio/x-flac'," +
            "'audio/ogg','audio/vorbis','audio/opus','audio/speex','audio/x-speex'," +
            "'audio/mp4','audio/x-m4a','audio/mp4a-latm'," +
            "'audio/x-wavpack','audio/wavpack','audio/x-ape','audio/ape'" +
            ") " +
            "AND (songs.compressionType IS NULL OR TRIM(songs.compressionType) NOT IN ('WVDSD','DST','DSD')) " +
            "AND NOT (songs.mimeType IS NOT NULL AND LOWER(songs.mimeType) IN " +
            "('audio/x-wavpack','audio/wavpack') AND songs.compressionType IS NULL) " +
            "AND NOT EXISTS (" +
            "SELECT 1 FROM excluded_fingerprint_folders e WHERE " +
            "SUBSTR(songs.canonicalLocation || '/', 1, LENGTH(e.folderPath) + 1) = (e.folderPath || '/')" +
            ")"
    )
    suspend fun countFingerprintCandidates(): Int
}
