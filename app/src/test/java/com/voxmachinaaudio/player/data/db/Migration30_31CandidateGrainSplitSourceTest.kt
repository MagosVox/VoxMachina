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
 * Source-structural proof for `MIGRATION_30_31`'s SEVENTH amendment — the
 * `enrichment_candidate` grain-split (Rite of the Attested Identity:
 * Review-UI Remediation, Gate R7-B). `memory/proposed/
 * campaign_rite_of_the_attested_identity_review_remediation.md` §3, §6 R7-B,
 * §7 INV-R2.
 *
 * **Why source-structural, not a runtime `MigrationTestHelper` DB test.**
 * Same posture as [Migration30_31BatchIdAmendmentSourceTest] (that class's
 * own KDoc, verbatim rationale): `enrichment_candidate` and the amended
 * `pending_enrichment` shape are both CREATED FRESH inside this same
 * still-unreleased `MIGRATION_30_31` (never `ALTER TABLE`d against a real
 * prior-version on-disk table). A genuine `MigrationTestHelper` run
 * exercising the v30-path would prove nothing beyond "a freshly-created
 * table has this shape" — [EnrichmentCandidateDaoTest]'s real in-memory-Room
 * round-trip already covers that more directly at the entity/DAO layer. This
 * suite pins the SQL shape itself: INV-R2 requires that `pending_enrichment`
 * no longer declares the five release-scoped columns AT ALL (grep-provable
 * absence), and that `enrichment_candidate` declares them instead.
 */
class Migration30_31CandidateGrainSplitSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    /**
     * **Superseded by the P0 identity-hash crash fix (2026-08-05).** This test
     * originally asserted "no version bump, no `MIGRATION_31_32`" — the exact
     * "amend the still-pending body in place" posture that every one of
     * `MIGRATION_30_31`'s eight amendments (including the grain-split this file
     * is named for) correctly followed AT THE TIME. That posture stopped being
     * safe the moment this repo's own dev device actually ran one of those
     * intermediate v31 shapes: Room then found `user_version = 31` unchanged
     * across builds and skipped straight to `checkIdentity`, which throws on
     * the resulting stale-hash mismatch — see [AppDatabase]'s own class KDoc
     * "Schema at v32" paragraph for the full field-observed account. The fix
     * FREEZES `MIGRATION_30_31`'s body exactly as this file's other tests still
     * pin it (no further amendment, ever) and reconciles every possible
     * intermediate shape via a new, real `MIGRATION_31_32` — this test now
     * asserts THAT end state instead of the superseded one.
     *
     * **Rite of the Abiding Ledger — Gate 2 (2026-08-06):** `AppDatabase` is
     * now v33 (`MIGRATION_32_33` added on top, `enrichment_records` again
     * untouched by the version bump itself beyond the new `orphanedSinceMs`
     * column `MIGRATION_32_33` itself adds). This test's own assertion is
     * relaxed to "some version >= 32 is declared" — see the sibling
     * [Migration30_31BatchIdAmendmentSourceTest]'s own updated KDoc for the
     * identical rationale.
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

    /** Isolates the `pending_enrichment` CREATE TABLE DDL slice inside
     *  `MIGRATION_30_31`'s body, bounded by the FOLLOWING `enrichment_candidate`
     *  CREATE TABLE this same gate adds immediately after it. **Comment lines
     *  (`//`) are stripped** — the surrounding KDoc/inline-comment prose
     *  legitimately NAMES the removed columns (e.g. "`releaseMbid` ... were
     *  REMOVED from this CREATE TABLE"), which would otherwise false-positive
     *  a substring search meant to inspect only the actual quoted SQL. */
    private fun pendingEnrichmentDdl(): String {
        val migrationStart = appDb.indexOf("val MIGRATION_30_31")
        assertTrue("MIGRATION_30_31 body must be present", migrationStart >= 0)
        val pendingStart = appDb.indexOf("CREATE TABLE IF NOT EXISTS `pending_enrichment`", migrationStart)
        assertTrue("pending_enrichment CREATE TABLE must be inside MIGRATION_30_31", pendingStart >= migrationStart)
        val candidateStart = appDb.indexOf("CREATE TABLE IF NOT EXISTS `enrichment_candidate`", pendingStart)
        assertTrue("enrichment_candidate CREATE TABLE must follow pending_enrichment (bounds the DDL slice)", candidateStart > pendingStart)
        return appDb.substring(pendingStart, candidateStart).lineSequence()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
    }

    @Test
    fun `pending_enrichment no longer declares any of the five release-scoped columns -- INV-R2`() {
        val ddl = pendingEnrichmentDdl()
        for (removedColumn in listOf("`releaseMbid`", "`fetchedAlbum`", "`fetchedAlbumArtist`", "`fetchedYear`", "`artLocator`")) {
            assertFalse(
                "pending_enrichment must no longer declare $removedColumn -- it moved to enrichment_candidate (INV-R2, exactly ONE place)",
                ddl.contains(removedColumn),
            )
        }
    }

    @Test
    fun `pending_enrichment still declares its recording-scoped fetched columns`() {
        val ddl = pendingEnrichmentDdl()
        assertTrue("fetchedTitle stays recording-scoped", ddl.contains("`fetchedTitle` TEXT"))
        assertTrue("fetchedArtist stays recording-scoped", ddl.contains("`fetchedArtist` TEXT"))
    }

    @Test
    fun `enrichment_candidate declares the composite PK, the release-scoped columns, the FK, and its songId index`() {
        val migrationStart = appDb.indexOf("val MIGRATION_30_31")
        val candidateStart = appDb.indexOf("CREATE TABLE IF NOT EXISTS `enrichment_candidate`", migrationStart)
        assertTrue("enrichment_candidate CREATE TABLE must be inside MIGRATION_30_31", candidateStart >= migrationStart)
        // Bound the slice at the next execSQL call after this table's own
        // index creation (or end of string if none found within a generous window).
        val sliceEnd = (appDb.indexOf("db.execSQL(", candidateStart + 200).takeIf { it > 0 } ?: (candidateStart + 2000))
            .coerceAtMost(appDb.length)
        val ddl = appDb.substring(candidateStart, sliceEnd)

        assertTrue("releaseMbid is NOT NULL on enrichment_candidate", ddl.contains("`releaseMbid` TEXT NOT NULL"))
        assertTrue(ddl.contains("`fetchedAlbum` TEXT"))
        assertTrue(ddl.contains("`fetchedAlbumArtist` TEXT"))
        assertTrue(ddl.contains("`fetchedYear` TEXT"))
        assertTrue(ddl.contains("`artLocator` TEXT"))
        // R7-C — the release-group id used by processArtStage's fallback leg.
        assertTrue("releaseGroupMbid (R7-C's release-group fallback key)", ddl.contains("`releaseGroupMbid` TEXT"))
        assertTrue("composite PRIMARY KEY (songId, rank) -- no surrogate autogen id", ddl.contains("PRIMARY KEY(`songId`, `rank`)"))
        assertTrue(
            "declared FOREIGN KEY to pending_enrichment.songId with ON DELETE CASCADE",
            ddl.contains("FOREIGN KEY(`songId`) REFERENCES `pending_enrichment`(`songId`)") && ddl.contains("ON DELETE CASCADE"),
        )
        assertTrue(
            "the songId index (FK-index-advisory) must be declared",
            appDb.indexOf("CREATE INDEX IF NOT EXISTS `index_enrichment_candidate_songId`", candidateStart) in candidateStart..(candidateStart + 2500),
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
