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
 * single row. The `SELECT *` [SongEntity] pages (36 columns: 576 B of cell headers, about 2.4 KB of text at
 * those widths, about 0.8 KB for the ten further text columns) are about 3.8 KB a row, 0.76 MB a page.
 * The narrower projections drained with the same size sit well under it.
 */
internal const val SONGS_PAGE_SIZE = 200

/**
 * Rows per page for the art work list ([SongDao.unresolvedArtPage]); same figure as [SONGS_PAGE_SIZE]
 * (about 2.5 KB per art row at the stated average widths, so about 0.5 MB). A multiple of
 * `LibrarySyncManager.ART_BATCH_SIZE` (50), so a page is whole chunks.
 */
internal const val ART_PAGE_SIZE = 200

/**
 * Reads a table in keyset pages: [page] is called with the id after which to read and the page
 * limit; each non-empty page goes to [onPage]; the next read starts after the last row's [idOf].
 * Ends after a page shorter than [pageSize]. A row handled is never read again by the same pass.
 */
internal suspend fun <T> forEachKeysetPage(
    pageSize: Int,
    idOf: (T) -> Long,
    page: suspend (afterId: Long, limit: Int) -> List<T>,
    onPage: suspend (List<T>) -> Unit,
) {
    require(pageSize > 0) { "pageSize must be positive: $pageSize" }
    var afterId = KEYSET_START_ID
    while (true) {
        val rows = page(afterId, pageSize)
        if (rows.isNotEmpty()) onPage(rows)
        if (rows.size < pageSize) return
        afterId = idOf(rows.last())
    }
}

/** [forEachKeysetPage], collected: every row present throughout the read, in id order. */
internal suspend fun <T> drainKeyset(
    pageSize: Int,
    idOf: (T) -> Long,
    page: suspend (afterId: Long, limit: Int) -> List<T>,
): List<T> {
    val all = ArrayList<T>()
    forEachKeysetPage(pageSize, idOf, page) { all.addAll(it) }
    return all
}

/**
 * One [read] per [ticker] emission, in order, every emission (no dedupe: never `distinctUntilChanged`,
 * never latest-only). The ticker re-runs after the last change to its table, so a read assembled across
 * a write converges on the next emission.
 */
internal fun <T> tickerDrain(ticker: Flow<*>, read: suspend () -> List<T>): Flow<List<T>> =
    ticker.map { read() }
