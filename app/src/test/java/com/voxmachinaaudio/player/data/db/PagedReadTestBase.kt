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

import androidx.room.Room
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Before
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executor

/**
 * Shared fixture for the whole-table list read proofs: a real in-memory Room database, a direct-SQL
 * oracle, and the flow helper. A read is checked through its public name only, so a test holds
 * whether the read is paged or left as one statement.
 */
abstract class PagedReadTestBase {

    protected lateinit var db: AppDatabase

    /** Every SQL statement the database ran since the last [pagedRead] (or since open), in order. */
    private val statements = CopyOnWriteArrayList<String>()

    @Before
    fun openDb() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .setQueryCallback({ sql, _ -> statements += sql }, Executor { it.run() })
            .build()
    }

    @After
    fun closeDb() {
        if (::db.isInitialized) db.close()
    }

    protected fun exec(sql: String) = db.openHelper.writableDatabase.execSQL(sql)

    protected fun longs(sql: String): List<Long> =
        db.openHelper.readableDatabase.query(sql).use { c ->
            buildList { while (c.moveToNext()) add(c.getLong(0)) }
        }

    protected fun strings(sql: String): List<String> =
        db.openHelper.readableDatabase.query(sql).use { c ->
            buildList { while (c.moveToNext()) add(c.getString(0)) }
        }

    /**
     * More than two 200-row pages, negative and positive, the extremes of the Long range included
     * (filesystem ids run across the negative 64-bit range, MediaStore ids are positive).
     */
    protected val mixedIds: List<Long> = buildList {
        add(Long.MIN_VALUE + 1)
        add(Long.MAX_VALUE)
        for (i in 1..224) add(-(i * 40_000_000_007L))
        for (i in 1..224) add(i * 31L + 5L)
    }.also { check(it.size == 450 && it.toSet().size == 450) }

    /** The ids deleted between two reads: spread over both signs and every page. */
    protected fun every(n: Int, ids: List<Long> = mixedIds): List<Long> = ids.sorted().filterIndexed { i, _ -> i % n == 0 }

    protected fun song(id: Long, title: String = "t$id", album: String = "alb$id", artist: String = "ar$id"): SongEntity =
        SongEntity(
            id = id,
            title = title,
            artist = artist,
            album = album,
            albumId = id / 3,
            durationMs = 1000L,
            uri = "content://song/$id",
            albumArtUri = null,
            embeddedArtPath = null,
            artResolved = false,
            canonicalLocation = "loc/$id",
            treeAuthority = null,
            parentDocId = null,
            dateAdded = 0L,
            bitDepth = 24,
            sampleRate = 96000,
            albumArtist = "aa$id",
            fileName = "f$id",
            mimeType = "audio/flac",
            mbid = null,
            compressionType = null,
            containerFormat = null,
            codec = null,
        )

    /**
     * Runs [read] and asserts that it issued more than one `LIMIT` statement against [table]: the read
     * ran as pages, not as one unpaged statement. Call it with a read over more rows than its page
     * size. Returns what [read] returned.
     */
    protected suspend fun <T> pagedRead(table: String, read: suspend () -> T): T {
        statements.clear()
        val result = read()
        val pages = statements.filter {
            it.contains("LIMIT", ignoreCase = true) && it.contains(table, ignoreCase = true)
        }
        assertTrue("expected more than one LIMIT statement against $table, saw ${pages.size}: $pages", pages.size > 1)
        return result
    }

    /**
     * Collects [flow] on a background scope. Waits for its first emission, lets it settle, runs [write],
     * then waits for an emission after the write; returns the latest. Fails on timeout (a flow that does
     * not emit again after the write).
     */
    protected suspend fun <T> latestAfterWrite(flow: Flow<T>, write: () -> Unit): Pair<T, T> {
        val seen = CopyOnWriteArrayList<T>()
        val scope = CoroutineScope(Dispatchers.Default)
        val job = scope.launch { flow.collect { seen += it } }
        try {
            withTimeout(15_000) { while (seen.isEmpty()) delay(20) }
            delay(250)
            val before = seen.last()
            val n = seen.size
            db.runInTransaction { write() }
            withTimeout(15_000) { while (seen.size <= n) delay(20) }
            // Let a trailing re-run land, then take the latest.
            delay(250)
            return before to seen.last()
        } finally {
            job.cancel()
        }
    }
}
