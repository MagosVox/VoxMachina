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
 * Source-structural proof for `MIGRATION_30_31`'s FOURTH amendment — the
 * `batchId` column (Gate 6 Phase A, Regent-ruled STRONG-FORM batch-undo).
 * `memory/proposed/campaign_rite_of_the_attested_identity.md` §6 G6, §11 G6
 * Phase A.
 *
 * **Why source-structural, not a runtime `MigrationTestHelper` DB test.**
 * `enrichment_records` is CREATED FRESH inside this same still-unreleased
 * `MIGRATION_30_31` (never `ALTER TABLE`d against a real prior-version
 * on-disk table — it did not exist before v31 at all). A genuine
 * `MigrationTestHelper` run exercising the ACTUAL migrate-from-v30 path
 * would prove nothing beyond "a freshly-created table has this column",
 * which [EnrichmentDaoBatchIdTest]'s real in-memory-Room round-trip already
 * covers more directly at the entity/DAO layer. This suite instead pins the
 * SQL shape itself — the load-bearing guarantee a reviewer must be able to
 * trust for an intra-dev schema amendment: the column is declared, inside
 * the correct migration body, and NULLABLE (no `NOT NULL`, so every
 * pre-amendment row — the "existing rows" case — reads back `NULL`, not a
 * migration failure). Same posture as [Migration26To25DowngradeSourceTest].
 */
class Migration30_31BatchIdAmendmentSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    /**
     * **Superseded by the P0 identity-hash crash fix (2026-08-05).** See
     * [Migration30_31CandidateGrainSplitSourceTest]'s own KDoc on its sibling
     * replacement test for the full account: the "no version bump, amend in
     * place" posture this test used to assert was correct for `batchId` AT THE
     * TIME, but stopped being safe once a real device ran an intermediate v31
     * shape. `AppDatabase` is now v32+ with a real, running `MIGRATION_31_32`
     * that reconciles every `MIGRATION_30_31` amendment shape — including this
     * one's `batchId` column, still asserted present and nullable by this
     * file's other tests below (that assertion is UNCHANGED — `MIGRATION_30_31`
     * itself is frozen, not rewritten, by the fix).
     *
     * **Rite of the Abiding Ledger — Gate 2 (2026-08-06):** `AppDatabase` is
     * now v33 (`MIGRATION_32_33` added on top, `enrichment_records` again
     * untouched by the version bump itself). This test's own assertion is
     * relaxed to "some version >= 32 is declared" — the load-bearing fact it
     * pins is that `MIGRATION_30_31`'s body stayed FROZEN and a real
     * `MIGRATION_31_32` exists, not the exact terminal version number, which
     * every subsequent additive gate is free to bump further.
     */
    @Test
    fun `AppDatabase is now version 32, with a real MIGRATION_31_32 reconciling every MIGRATION_30_31 amendment shape`() {
        assertTrue(
            "AppDatabase must declare a version >= 32 (P0 crash fix -- MIGRATION_30_31's body is now FROZEN, " +
                "never amended in place again)",
            Regex("version\\s*=\\s*(3[2-9]|[4-9]\\d)").containsMatchIn(appDb),
        )
        assertTrue(
            "MIGRATION_31_32 must exist -- it is the migration that actually RUNS and reconciles every " +
                "intermediate v31 shape a field device might hold, closing the same-version identity-hash gap",
            Regex("val\\s+MIGRATION_31_32\\s*=").containsMatchIn(appDb),
        )
    }

    @Test
    fun `enrichment_records CREATE TABLE declares a nullable batchId column`() {
        val start = appDb.indexOf("val MIGRATION_30_31")
        assertTrue("MIGRATION_30_31 body must be present", start >= 0)
        val enrichmentTableStart = appDb.indexOf("CREATE TABLE IF NOT EXISTS `enrichment_records`", start)
        assertTrue("enrichment_records CREATE TABLE must be inside MIGRATION_30_31", enrichmentTableStart in start..(start + 4000))
        val pendingTableStart = appDb.indexOf("CREATE TABLE IF NOT EXISTS `pending_enrichment`", start)
        assertTrue("pending_enrichment CREATE TABLE must follow (bounds the enrichment_records DDL slice)", pendingTableStart > enrichmentTableStart)

        val enrichmentDdl = appDb.substring(enrichmentTableStart, pendingTableStart)

        assertTrue("enrichment_records DDL must declare `batchId`", enrichmentDdl.contains("`batchId`"))
        assertTrue("batchId must be TEXT", enrichmentDdl.contains("`batchId` TEXT"))
        // Nullable: no "NOT NULL" immediately trailing the batchId declaration
        // (every other nullable column in this same table follows this exact
        // "`col` TYPE, " shape with no NOT NULL suffix -- e.g. `fingerprint`
        // IS "TEXT NOT NULL", batchId must NOT be).
        assertFalse(
            "batchId must be nullable -- existing/pre-amendment rows read back NULL, never a NOT NULL default fabrication",
            Regex("`batchId`\\s+TEXT\\s+NOT\\s+NULL").containsMatchIn(enrichmentDdl),
        )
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
