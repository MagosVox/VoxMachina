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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural proof for `MIGRATION_33_34`'s Settled Ledger Gate C
 * amendment — `enrichment_records.canonicalLocation`/`.fileName`, the
 * path-stable re-anchor key. `memory/proposed/
 * campaign_rite_of_the_settled_ledger.md` §11 Gate C, INV-C2, INV-C3.
 *
 * **Why source-structural, mirrors [Migration33_34RetiredOfferingColumnsSourceTest]'s
 * own reasoning.** `enrichment_records` already exists pre-v34 (created at
 * `MIGRATION_30_31`) — a genuine `MigrationTestHelper` run exercising the
 * REAL migrate-from-a-populated-v33-database path is the `androidTest`/
 * instrumentation sweep's own job ([AllVersionsMigrationSweepTest],
 * unreachable from this JVM `test` source set). This suite instead pins:
 * the two columns are declared as bare `ALTER TABLE ADD COLUMN` (no
 * default, nullable); the backfill `UPDATE` joins `enrichment_records` to
 * `songs` by `songId = id` and is gated to currently-live rows only
 * (INV-C3); and the block is isolated in its own function, called from
 * `MIGRATION_33_34`'s body.
 *
 * [EnrichmentAnchorReconcilerTest]'s Gate C cases cover the entity/
 * reconciler-layer end state (the path tier actually resolving a
 * re-anchor) via a real in-memory Room round-trip.
 */
class Migration33_34SettledLedgerPathAnchorColumnsSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `MIGRATION_33_34 calls the isolated addSettledLedgerPathAnchorSchema block`() {
        val start = appDb.indexOf("val MIGRATION_33_34")
        assertTrue("MIGRATION_33_34 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 2500))
        assertTrue(
            "MIGRATION_33_34.migrate must call addSettledLedgerPathAnchorSchema(db)",
            body.contains("addSettledLedgerPathAnchorSchema(db)"),
        )
    }

    @Test
    fun `addSettledLedgerPathAnchorSchema adds canonicalLocation and fileName as bare nullable ALTER TABLE ADD COLUMNs`() {
        val fnBody = functionBody("addSettledLedgerPathAnchorSchema")

        assertTrue(
            "must ALTER TABLE enrichment_records ADD COLUMN canonicalLocation TEXT (nullable, no DEFAULT)",
            fnBody.contains("ALTER TABLE `enrichment_records` ADD COLUMN `canonicalLocation` TEXT"),
        )
        assertTrue(
            "must ALTER TABLE enrichment_records ADD COLUMN fileName TEXT (nullable, no DEFAULT)",
            fnBody.contains("ALTER TABLE `enrichment_records` ADD COLUMN `fileName` TEXT"),
        )
        assertFalse(
            "the two ADD COLUMN statements themselves must declare no DEFAULT clause",
            Regex("ADD COLUMN `(canonicalLocation|fileName)` TEXT[^,)\\n]*DEFAULT").containsMatchIn(fnBody),
        )
        assertFalse("must issue no DROP TABLE", fnBody.contains("DROP TABLE"))
        assertFalse("must issue no CREATE TABLE (this block only adds columns + backfills)", fnBody.contains("CREATE TABLE"))
    }

    @Test
    fun `the backfill UPDATE joins enrichment_records to songs by songId = id, scoped to currently-live rows only (INV-C3)`() {
        val fnBody = functionBody("addSettledLedgerPathAnchorSchema")

        assertTrue("must UPDATE enrichment_records", fnBody.contains("UPDATE `enrichment_records` SET"))
        assertTrue(
            "canonicalLocation must be backfilled via a correlated subquery joining songs.id = enrichment_records.songId",
            fnBody.contains("(SELECT `canonicalLocation` FROM `songs` WHERE `songs`.`id` = `enrichment_records`.`songId`)"),
        )
        assertTrue(
            "fileName must be backfilled via the same correlated join",
            fnBody.contains("(SELECT `fileName` FROM `songs` WHERE `songs`.`id` = `enrichment_records`.`songId`)"),
        )
        assertTrue(
            "the backfill must be scoped to songId IN (SELECT id FROM songs) -- an already-orphaned " +
                "row (songId not live) must land NULL, never a fabricated/guessed path (INV-C3)",
            fnBody.contains("WHERE `songId` IN (SELECT `id` FROM `songs`)"),
        )
    }

    private fun functionBody(functionName: String): String {
        val fnStart = appDb.indexOf("private fun $functionName")
        assertTrue("$functionName must be declared", fnStart >= 0)
        val end = appDb.indexOf("\n        }", fnStart).let { if (it >= 0) it else appDb.length }
        return appDb.substring(fnStart, minOf(end, appDb.length))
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
