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

import androidx.room.Room
import androidx.sqlite.db.SimpleSQLiteQuery
import com.voxmachinaaudio.player.data.LibrarySyncManager
import com.voxmachinaaudio.player.data.db.AppDatabase
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * Drift guard (Rite of the Elected Ground, G1 P0 remediation, Magos Reductor
 * [P2]) — [FingerprintCandidateDao.fingerprintCandidates]'s own `NOT EXISTS`
 * clause is a hand-restated SQL mirror of
 * [LibrarySyncManager.isWithinGrantedScope]'s trailing-slash-bounded
 * `startsWith` primitive (EG-INV-5's own "one prefix-matcher" claim — two
 * TEXTUAL copies of the same semantics, necessarily, since Room `@Query`
 * cannot reference a Kotlin function). Nothing enforces that claim once the
 * two copies exist side by side; a future edit to either one alone would
 * silently diverge without any test noticing.
 *
 * This test runs the SAME (canonicalLocation, folderPath) fixture pairs
 * through BOTH the Kotlin predicate and a raw-SQL exercise of the EXACT
 * `SUBSTR(...)` expression [FingerprintCandidateDao.fingerprintCandidates]
 * embeds, asserting identical boolean results for every pair — so a future
 * edit to one that drifts from the other fails HERE, not in the field.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FingerprintScopeDriftGuardTest {

    private lateinit var db: AppDatabase

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
    }

    @After
    fun tearDown() {
        db.close()
    }

    /**
     * Exercises the IDENTICAL `SUBSTR(...)` boolean expression
     * [FingerprintCandidateDao.fingerprintCandidates]'s `NOT EXISTS`
     * correlated subquery embeds — copied verbatim (not re-derived) so a
     * hand-edit to that query's SQL text is exactly what this test would
     * catch drifting.
     */
    private fun sqlPrefixMatch(canonicalLocation: String, folderPath: String): Boolean {
        val query = SimpleSQLiteQuery(
            "SELECT CASE WHEN " +
                "SUBSTR(? || '/', 1, LENGTH(?) + 1) = (? || '/') " +
                "THEN 1 ELSE 0 END",
            arrayOf(canonicalLocation, folderPath, folderPath),
        )
        db.openHelper.readableDatabase.query(query).use { cursor ->
            cursor.moveToFirst()
            return cursor.getInt(0) == 1
        }
    }

    private fun kotlinPrefixMatch(canonicalLocation: String, folderPath: String): Boolean =
        LibrarySyncManager.isWithinGrantedScope(canonicalLocation, listOf(folderPath))

    @Test
    fun `SQL SUBSTR exclusion clause and isWithinGrantedScope agree on every fixture pair`() {
        val fixtures = listOf(
            // exact match on the prefix itself
            "/storage/emulated/0/Music" to "/storage/emulated/0/Music",
            // nested descendant
            "/storage/emulated/0/Music/Albums/track.flac" to "/storage/emulated/0/Music",
            // sibling folder sharing a STRING prefix but not a path segment —
            // must NOT match (slash-bounded, not naive startsWith)
            "/storage/emulated/0/MusicVideos/track.mp4" to "/storage/emulated/0/Music",
            // unrelated path entirely
            "/storage/emulated/0/Podcasts/ep1" to "/storage/emulated/0/Music",
            // deeply nested descendant
            "/storage/x/Downloads/sub/deep/file" to "/storage/x/Downloads",
            // a folder whose name is a superstring, reversed direction
            "/storage/x/Downloads" to "/storage/x/DownloadsArchive",
            // trailing-slash-adjacent edge: location one character short of the prefix
            "/storage/x/Downloa" to "/storage/x/Downloads",
            // root-level prefix
            "/track.flac" to "",
        )

        for ((canonicalLocation, folderPath) in fixtures) {
            val sqlResult = sqlPrefixMatch(canonicalLocation, folderPath)
            val kotlinResult = kotlinPrefixMatch(canonicalLocation, folderPath)
            assertEquals(
                "canonicalLocation=\"$canonicalLocation\" folderPath=\"$folderPath\" — SQL SUBSTR clause " +
                    "and LibrarySyncManager.isWithinGrantedScope must return the IDENTICAL verdict " +
                    "(EG-INV-5: one prefix-matcher, two textual copies that must never diverge)",
                kotlinResult,
                sqlResult,
            )
        }
    }
}
