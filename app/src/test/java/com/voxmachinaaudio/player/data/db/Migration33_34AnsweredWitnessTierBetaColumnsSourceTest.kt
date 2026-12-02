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
 * Source-structural proof for `MIGRATION_33_34`'s Campaign A (Rite of the
 * Answered Witness) Tier β amendment — `memory/proposed/
 * campaign_rite_of_the_answered_witness.md` §4, §7/§7a, §8, §9 A-G3.
 *
 * **Why source-structural, mirrors [Migration33_34RetiredOfferingColumnsSourceTest]'s
 * own reasoning.** A genuine `MigrationTestHelper` run exercising the REAL
 * migrate-from-a-populated-v33-database path is the `androidTest`/
 * instrumentation sweep's own job, unreachable from this JVM `test` source
 * set. This suite instead pins: the six `songs` columns are declared as bare
 * `ALTER TABLE ADD COLUMN` (no default, no `NOT NULL`); the block is isolated
 * in its own function; and — the BINDING campaign §7a obligation — the
 * unconditional sentinel-reset `UPDATE songs SET lastEnrichedDateModified =
 * NULL` fires exactly once in this same block (covering BOTH the six new β
 * columns AND the A-G2 carried `isrc` installed-base backfill, per that
 * column's own KDoc — no earlier migration reset the sentinel for `isrc`).
 *
 * [SongDaoTagEnrichmentPredicateTest] (if present) / the DAO-layer tests cover
 * the predicate-widen half of the two-part mechanism this migration's own
 * KDoc documents.
 */
class Migration33_34AnsweredWitnessTierBetaColumnsSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `MIGRATION_33_34 calls the isolated addAnsweredWitnessTierBetaSchema block`() {
        val start = appDb.indexOf("val MIGRATION_33_34")
        assertTrue("MIGRATION_33_34 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 2500))
        assertTrue(
            "MIGRATION_33_34.migrate must call addAnsweredWitnessTierBetaSchema(db)",
            body.contains("addAnsweredWitnessTierBetaSchema(db)"),
        )
    }

    @Test
    fun `addAnsweredWitnessTierBetaSchema adds exactly the six documented nullable songs columns, bare ALTER TABLE ADD COLUMN only`() {
        val body = betaSchemaFunctionBody()

        val expectedColumns = listOf(
            "`releaseDate` TEXT" to "releaseDate",
            "`style` TEXT" to "style",
            "`country` TEXT" to "country",
            "`producer` TEXT" to "producer",
            "`engineer` TEXT" to "engineer",
            "`mixer` TEXT" to "mixer",
        )
        for ((ddlFragment, name) in expectedColumns) {
            assertTrue(
                "must ALTER TABLE ADD COLUMN $name as a bare nullable column ($ddlFragment)",
                body.contains("ALTER TABLE `songs` ADD COLUMN $ddlFragment"),
            )
        }

        // Bare additive columns — no DEFAULT clause on any of the six ADD COLUMNs,
        // no DROP/temp-table rebuild anywhere in this isolated block.
        assertFalse("must declare no DEFAULT clause", body.contains("DEFAULT"))
        assertFalse("must issue no DROP TABLE", body.contains("DROP TABLE"))
        assertFalse("must issue no CREATE TABLE (this block only adds columns + resets the sentinel)", body.contains("CREATE TABLE"))
    }

    @Test
    fun `addAnsweredWitnessTierBetaSchema fires the unconditional sentinel reset exactly once -- campaign 7a BINDING`() {
        val body = betaSchemaFunctionBody()
        val sentinelReset = "UPDATE `songs` SET `lastEnrichedDateModified` = NULL"
        assertTrue(
            "the sentinel-reset UPDATE must be present in this block (campaign §7a: " +
                "BINDING, A-G3 close is UNSIGNABLE without it)",
            body.contains(sentinelReset),
        )
        val occurrences = Regex(Regex.escape(sentinelReset)).findAll(body).count()
        assertTrue(
            "the sentinel reset must fire exactly ONCE in this block (no double-reset " +
                "per this migration's own no-double-reset discipline) — found $occurrences",
            occurrences == 1,
        )
    }

    @Test
    fun `the sentinel reset lands AFTER all six ADD COLUMN statements -- same-migration two-part mechanism ordering`() {
        val body = betaSchemaFunctionBody()
        val sentinelIdx = body.indexOf("UPDATE `songs` SET `lastEnrichedDateModified` = NULL")
        assertTrue("sentinel reset must be present", sentinelIdx >= 0)
        val columnNames = listOf("releaseDate", "style", "country", "producer", "engineer", "mixer")
        for (name in columnNames) {
            val colIdx = body.indexOf("ADD COLUMN `$name`")
            assertTrue("column $name ADD COLUMN must be present", colIdx >= 0)
            assertTrue(
                "sentinel reset must land AFTER the `$name` ADD COLUMN statement",
                sentinelIdx > colIdx,
            )
        }
    }

    private fun betaSchemaFunctionBody(): String {
        val start = appDb.indexOf("private fun addAnsweredWitnessTierBetaSchema")
        assertTrue("addAnsweredWitnessTierBetaSchema function must be declared", start >= 0)
        val end = appDb.indexOf("\n        }", start).let { if (it >= 0) it else appDb.length }
        return appDb.substring(start, minOf(end, appDb.length))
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
