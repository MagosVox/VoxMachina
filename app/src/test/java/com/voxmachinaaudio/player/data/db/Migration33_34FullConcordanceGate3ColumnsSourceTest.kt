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

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural proof for `MIGRATION_33_34`'s Gate 3 amendment — the
 * seven new blind-write `discogs_candidate` columns (`releaseDate`/
 * `barcode`/`media`/`composer`/`producer`/`engineer`/`mixer`). Rite of the
 * Full Concordance, Gate 3 (`memory/proposed/
 * campaign_rite_of_the_full_concordance.md` §6 G3, §15 ratified write-set).
 *
 * **Same source-structural posture as
 * [Migration33_34ExcludedFingerprintFoldersAmendmentSourceTest]'s own class
 * KDoc explains** — `discogs_candidate` is CREATED FRESH inside this same
 * still-unreleased `MIGRATION_33_34` (never `ALTER TABLE`d against a real
 * prior-version on-disk table), so a genuine `MigrationTestHelper` run would
 * prove nothing beyond "a freshly-created table has this shape" — the same
 * ground [DiscogsFetchPassTest]'s own in-memory Room round-trip already
 * covers more directly. This suite pins the SQL shape itself: the columns
 * are declared, all nullable (BLIND-WRITE by design — no `SongEntity`
 * readback for any of the seven, §15's own Regent-ratified posture), inside
 * the correct `addConcordantLedgerSchema` function body.
 */
class Migration33_34FullConcordanceGate3ColumnsSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `addConcordantLedgerSchema declares all seven Gate 3 discogs_candidate columns, nullable`() {
        val fnStart = appDb.indexOf("private fun addConcordantLedgerSchema")
        assertTrue("addConcordantLedgerSchema must be declared", fnStart >= 0)
        val fnBody = appDb.substring(fnStart, minOf(appDb.length, fnStart + 6000))

        val expectedColumns = listOf("releaseDate", "barcode", "media", "composer", "producer", "engineer", "mixer")
        for (column in expectedColumns) {
            assertTrue(
                "discogs_candidate must declare `$column` TEXT (nullable — blind-write, no readback)",
                fnBody.contains("\"`$column` TEXT, \""),
            )
        }
    }

    @Test
    fun `the seven Gate 3 columns land inside the discogs_candidate CREATE TABLE, before its PRIMARY KEY clause`() {
        val fnStart = appDb.indexOf("private fun addConcordantLedgerSchema")
        assertTrue("addConcordantLedgerSchema must be declared", fnStart >= 0)
        val tableStart = appDb.indexOf("CREATE TABLE IF NOT EXISTS `discogs_candidate`", fnStart)
        assertTrue("discogs_candidate CREATE TABLE must be present", tableStart >= 0)
        val primaryKeyIdx = appDb.indexOf("PRIMARY KEY(`songId`, `rank`)", tableStart)
        assertTrue("discogs_candidate's composite PK clause must be present", primaryKeyIdx >= 0)
        val tableBody = appDb.substring(tableStart, primaryKeyIdx)

        assertTrue("releaseDate must be inside discogs_candidate's own CREATE TABLE", tableBody.contains("`releaseDate` TEXT"))
        assertTrue("mixer must be inside discogs_candidate's own CREATE TABLE", tableBody.contains("`mixer` TEXT"))
    }

    private fun readSource(fileName: String): String {
        val rel = "app/src/main/java/com/voxmachinaaudio/player/data/db/$fileName"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val f = File(dir, rel)
            if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("$fileName not found from ${System.getProperty("user.dir")}")
    }
}
