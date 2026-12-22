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


package com.voxmachinaaudio.player.data.db

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

/**
 * Bounded-read form: a list read larger than one CursorWindow is run as statements of one bounded
 * page each (`WHERE ... AND id > :afterId ORDER BY id LIMIT :limit`), so no statement's cursor ever
 * refills, and a concurrent write cannot shrink a result between refills.
 *
 * Contract of a drain. Each page is one statement and sees the table as of that statement. A row
 * that is present and keeps its key from the first page to the last is read exactly once. A row
 * written, deleted or re-keyed while the drain runs may be read twice, or missed, by that one drain:
 * a re-key (`TagWriteBackOrchestrator.rebind`, the reconcilers) moves a row's id mid-drain, and a
 * restore or rebuild commit can fall between two pages. Every consumer of a drain either tolerates
 * that (it is fail-safe for a row missed or seen twice in one pass) or is a ticker read
 * ([tickerDrain]), which re-reads after the last change to its table. Consumers that tolerate a miss
 * or a repeat: the enrichment revert lists (`RevertOrchestrator`: a row missed stays applied for a later
 * revert); the Rediscovery daily rollup (repaired at the next precompute); and the library list used for
 * the trusted availability verdict (repaired by the next ticker emission).
 *
 * Seed of the keyset. Filesystem ids are negative across the full 64-bit range
 * (`FilesystemScanPolicy.kt:180-186`) and MediaStore ids are positive, so the first page starts at
 * the smallest Long.
 */
internal const val KEYSET_START_ID: Long = Long.MIN_VALUE

/**
 * Rows per page for the library list ([SongDao.availableSongsPage]).
 *
 * Figure: rows x (16 B x columns + text bytes + one NUL per non-null string) <= 1 MB, half the 2 MB
 * CursorWindow. At the stated average widths (about 4 KB per `availableSongs` row) 200 rows is about
 * 0.8 MB. No ingest cap bounds string width, so the figure holds at the stated average, not at any
 * single row. The `SELECT *` [SongEntity] pages (54 columns: 864 B of cell headers, about 2.4 KB of text at
 * those widths, about 0.8 KB for the ten further text columns; 33 text columns in all) are about 4.1 KB a row, 0.82 MB a page,
 * still under 1 MB.
 * The narrower projections drained with the same size sit well under it, as do the `enrichment_records`
 * metadata pages ([com.voxmachinaaudio.player.data.enrichment.EnrichmentRecordRow], which leaves the tag
 * backup out).
 */
internal const val SONGS_PAGE_SIZE = 200

/**
 * Rows per page for the art work list ([SongDao.unresolvedArtPage]); same figure as [SONGS_PAGE_SIZE]
 * (about 2.5 KB per art row at the stated average widths, so about 0.5 MB). A multiple of
 * `LibrarySyncManager.ART_BATCH_SIZE` (50), so a page is whole chunks.
 */
internal const val ART_PAGE_SIZE = 200

/**
 * Rows per page for the sanctum reads wider than a narrow projection: the full event row
 * ([com.voxmachinaaudio.player.data.db.sanctum.SanctumArchiveDao.selectAllEvents]), the album groups, the
 * song-witness rows, and the fingerprint candidate pages (see each for its figure).
 *
 * Figure: the full `sanctum_events` row is 15 columns (240 B of cell headers) plus about 0.25 KB of text
 * at the stated average widths (day key, axis, value, artist id, device key, album display pair, song
 * fingerprint), about 0.5 KB a row, 0.5 MB a page. An album group row (4 columns and two display texts)
 * and a song-witness row (5 columns, a fingerprint and a title and artist) are about 0.35 KB, 0.35 MB a page.
 */
internal const val SANCTUM_PAGE_SIZE = 1000

/**
 * Rows per page for a narrow projection (at most about 150 B a row: a few numeric columns, one or two
 * short texts, or a fingerprint with a count or two beside it). Figure: 5000 rows x 150 B is 0.75 MB;
 * most users are about 100 B (0.5 MB). A fingerprint (`title|artist|duration bucket`,
 * [com.voxmachinaaudio.player.data.dedup.fingerprintOf]) is about 0.1 KB and no ingest cap bounds a
 * tag's width, so the figure holds at the stated average, not at any single row. Used by the
 * logical-song membership list (2 columns, no text, 32 B a row), the sanctum session, fidelity, fate-scan,
 * chunk, per-song count and per-play projections, the fingerprint lists and the submission poll list.
 */
internal const val NARROW_PAGE_SIZE = 5000

/**
 * Rows per page for the scan directory cache ([SongDao.allScanDirCache], [SongDao.allScanDirCacheKeys]).
 *
 * Figure: 3 columns (48 B of cell headers) plus two short texts, directory authority and document id,
 * about 0.2 KB a row, 2000 rows is 0.4 MB.
 */
internal const val DIR_CACHE_PAGE_SIZE = 2000

/**
 * Songs per page for the review candidate reads ([com.voxmachinaaudio.player.data.enrichment.review.ReviewProjectionDao]):
 * a page is every candidate row of the next [CANDIDATE_SONG_PAGE_SIZE] songs, at most
 * `MAX_CANDIDATES` rows each (5 Discogs, 6 MusicBrainz).
 *
 * Figure: a Discogs candidate row is 27 columns (432 B) plus about 0.7 KB of text, about 1.1 KB; 5 per
 * song, 100 songs is 0.55 MB. A MusicBrainz candidate row is 14 columns (224 B) plus about 0.4 KB,
 * about 0.6 KB; 6 per song, 100 songs is 0.36 MB.
 */
internal const val CANDIDATE_SONG_PAGE_SIZE = 100

/**
 * Bytes per piece of a payload read by [readPayloadInPieces]: half the 2 MB CursorWindow.
 */
internal const val PAYLOAD_PIECE_BYTES = 1024 * 1024

/**
 * Reads a BLOB that may be larger than one CursorWindow, one piece per statement. [length] is the
 * stored `length(col)`, null for no row or a NULL value. [piece] is `substr(col, start, count)`,
 * where `start` counts from 1; it is not called for an empty value. Call both inside one transaction,
 * so that every piece comes from the same stored value.
 *
 * @return the whole value, empty for an empty one; null for no row or a NULL value.
 */
internal suspend fun readPayloadInPieces(
    length: suspend () -> Long?,
    piece: suspend (start: Long, count: Int) -> ByteArray?,
): ByteArray? {
    val total = length() ?: return null
    val bytes = ByteArray(total.toInt())
    var offset = 0
    while (offset < bytes.size) {
        val count = minOf(PAYLOAD_PIECE_BYTES, bytes.size - offset)
        val part = piece(offset + 1L, count)
        check(part?.size == count) { "payload piece at ${offset + 1} is not $count bytes" }
        part.copyInto(bytes, offset)
        offset += count
    }
    return bytes
}

/**
 * Reads a table in keyset pages: [page] is called with the key after which to read ([startKey] for
 * the first page) and the page limit; each non-empty page goes to [onPage]; the next read starts
 * after the last row's [keyOf]. Ends after a page shorter than [pageSize]. A row handled is never
 * read again by the same pass. [startKey] must sort below every real key.
 */
internal suspend fun <T, K> forEachKeysetPageBy(
    pageSize: Int,
    startKey: K,
    keyOf: (T) -> K,
    page: suspend (afterKey: K, limit: Int) -> List<T>,
    onPage: suspend (List<T>) -> Unit,
) {
    require(pageSize > 0) { "pageSize must be positive: $pageSize" }
    var afterKey = startKey
    while (true) {
        val rows = page(afterKey, pageSize)
        if (rows.isNotEmpty()) onPage(rows)
        if (rows.size < pageSize) return
        afterKey = keyOf(rows.last())
    }
}

/** [forEachKeysetPageBy], collected: every row, in key order (see the contract above for a write mid-drain). */
internal suspend fun <T, K> drainKeysetBy(
    pageSize: Int,
    startKey: K,
    keyOf: (T) -> K,
    page: suspend (afterKey: K, limit: Int) -> List<T>,
): List<T> {
    val all = ArrayList<T>()
    forEachKeysetPageBy(pageSize, startKey, keyOf, page) { all.addAll(it) }
    return all
}

/** [forEachKeysetPageBy] on a `Long` key that starts at [KEYSET_START_ID]. */
internal suspend fun <T> forEachKeysetPage(
    pageSize: Int,
    idOf: (T) -> Long,
    page: suspend (afterId: Long, limit: Int) -> List<T>,
    onPage: suspend (List<T>) -> Unit,
) = forEachKeysetPageBy(pageSize, KEYSET_START_ID, idOf, page, onPage)

/** [drainKeysetBy] on a `Long` key that starts at [KEYSET_START_ID]. */
internal suspend fun <T> drainKeyset(
    pageSize: Int,
    idOf: (T) -> Long,
    page: suspend (afterId: Long, limit: Int) -> List<T>,
): List<T> = drainKeysetBy(pageSize, KEYSET_START_ID, idOf, page)

/**
 * Seed of a text keyset: the empty string sorts below every non-empty text. Valid for a column that
 * never holds an empty string (a logical-song fingerprint, a sanctum song fingerprint, a directory
 * authority).
 */
internal const val TEXT_KEYSET_START: String = ""

/**
 * One [read] per [ticker] emission, in order, every emission (no dedupe: never `distinctUntilChanged`,
 * never latest-only). The ticker re-runs after the last change to its table, so a read assembled across
 * a write converges on the next emission.
 */
internal fun <T> tickerDrain(ticker: Flow<*>, read: suspend () -> List<T>): Flow<List<T>> =
    ticker.map { read() }
