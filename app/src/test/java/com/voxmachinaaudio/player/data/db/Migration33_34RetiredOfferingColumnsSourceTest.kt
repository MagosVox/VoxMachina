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
 * Source-structural proof for `MIGRATION_33_34`'s Retired Offering amendment
 * — Rite of the Retired Offering, Gate 1 ("The Durable Contribution Engine").
 * `memory/proposed/campaign_rite_of_the_retired_offering.md` §2 G1, RO-INV-8.
 *
 * **Why source-structural, mirrors [Migration33_34ExcludedFingerprintFoldersAmendmentSourceTest]'s
 * own reasoning, PLUS the Regent's own mid-build strictly-additive
 * constraint.** `pending_enrichment` already exists pre-v34 (created at
 * `MIGRATION_30_31`) — a genuine `MigrationTestHelper` run exercising the
 * REAL migrate-from-a-populated-v33-database path is the `androidTest`/
 * instrumentation sweep's own job ([AllVersionsMigrationSweepTest],
 * unreachable from this JVM `test` source set, per that sibling test's own
 * documented constraint). This suite instead pins: the four columns are
 * declared as bare `ALTER TABLE ADD COLUMN` (no default, no `NOT NULL`); the
 * block is isolated in its own function (the Regent's own "trivially
 * relocatable to a future `MIGRATION_34_35`" requirement); and — the
 * strictly-additive/nondestructive guarantee itself — the migration body
 * contains NO `UPDATE`, `DROP`, or temp-table rebuild touching
 * `pending_enrichment`.
 *
 * [PendingEnrichmentDaoSubmittableCandidateTest]/[com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionRepositoryTest]
 * cover the entity/DAO-layer end state (the four columns readable, nullable,
 * read `null` on a fresh row) via a real in-memory Room round-trip.
 */
class Migration33_34RetiredOfferingColumnsSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `MIGRATION_33_34 calls the isolated addRetiredOfferingColumns block`() {
        val start = appDb.indexOf("val MIGRATION_33_34")
        assertTrue("MIGRATION_33_34 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 2500))
        assertTrue(
            "MIGRATION_33_34.migrate must call addRetiredOfferingColumns(db)",
            body.contains("addRetiredOfferingColumns(db)"),
        )
    }

    @Test
    fun `addRetiredOfferingColumns adds exactly the four documented nullable columns, bare ALTER TABLE ADD COLUMN only`() {
        val start = appDb.indexOf("private fun addRetiredOfferingColumns")
        assertTrue("addRetiredOfferingColumns function must be declared", start >= 0)
        val end = appDb.indexOf("\n        }", start).let { if (it >= 0) it else appDb.length }
        val body = appDb.substring(start, minOf(end, appDb.length))

        val expectedColumns = listOf(
            "`attestedAtMs` INTEGER" to "attestedAtMs",
            "`submittedAtMs` INTEGER" to "submittedAtMs",
            "`submissionId` TEXT" to "submissionId",
            "`submissionStatus` TEXT" to "submissionStatus",
        )
        for ((ddlFragment, name) in expectedColumns) {
            assertTrue(
                "must ALTER TABLE ADD COLUMN $name as a bare nullable column ($ddlFragment)",
                body.contains("ALTER TABLE `pending_enrichment` ADD COLUMN $ddlFragment"),
            )
        }

        // Strictly-additive/nondestructive — the Regent's own mid-build
        // constraint. No DEFAULT clause (every ADD COLUMN above is bare),
        // no UPDATE/DROP/temp-table rebuild anywhere in this isolated block.
        assertFalse("must declare no DEFAULT clause", body.contains("DEFAULT"))
        assertFalse("must issue no UPDATE against pending_enrichment", body.contains("UPDATE"))
        assertFalse("must issue no DROP TABLE", body.contains("DROP TABLE"))
        assertFalse("must issue no CREATE TABLE (this block only adds columns)", body.contains("CREATE TABLE"))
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
