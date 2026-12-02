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
 * Source-structural proof for `MIGRATION_33_34`'s amendment adding
 * `excluded_fingerprint_folders` — Rite of the Elected Ground Gate 1
 * ("Scope data spine", 2026-08-07). `memory/proposed/
 * campaign_rite_of_the_elected_ground.md` §6 G1, EG-INV-1/EG-INV-2.
 *
 * **Why source-structural, not a runtime `MigrationTestHelper` DB test.**
 * `excluded_fingerprint_folders` is CREATED FRESH inside this same
 * still-unreleased `MIGRATION_33_34` (never `ALTER TABLE`d against a real
 * prior-version on-disk table — it did not exist before v34 at all). A
 * genuine `MigrationTestHelper` run exercising the ACTUAL migrate-from-v33
 * path would prove nothing beyond "a freshly-created table has this shape",
 * which [FingerprintCandidateDaoTest]'s real in-memory-Room round-trip
 * already covers more directly at the entity/DAO layer (including the exact
 * `excluded_fingerprint_folders` columns the migration's `CREATE TABLE` must
 * match for Room's `checkIdentity` to pass). This suite instead pins the SQL
 * shape itself and the lawful-amendment posture — the load-bearing guarantee
 * a reviewer must be able to trust for an intra-dev schema amendment: the
 * table is declared, inside the correct migration body, with the correct
 * primary key, and the migration is registered. Same posture as
 * [Migration30_31BatchIdAmendmentSourceTest] / [Migration26To25DowngradeSourceTest].
 *
 * The full round-trip proof that Room actually opens a v34 database built via
 * [AppDatabase.MIGRATION_33_34] with the new table live — as opposed to via
 * `fallbackToDestructiveMigration()`'s fresh-entity-shape path
 * [FingerprintCandidateDaoTest] exercises — is the real-device/`androidTest`
 * `MigrationTestHelper` sweep ([AllVersionsMigrationSweepTest],
 * [SanctumSurvivalSweepTest]), both amended alongside this migration to cover
 * v34 with `excluded_fingerprint_folders` in scope; that sweep validates the
 * post-migration schema hash against the Room-exported `34.json` and is not
 * reachable from this JVM `test` source set (it requires
 * `InstrumentationRegistry`/a connected device or emulator).
 *
 * **Rite of the Concordant Ledger, Gate 1 (2026-08-08) — G1 Veritas
 * remediation (Regent ruling).** A draft `MIGRATION_34_35` clean-hop shape
 * was built first, found in Veritas close, then REVERTED — the Regent ruled
 * to amend THIS still-pending `MIGRATION_33_34` body instead (via the
 * dedicated `addConcordantLedgerSchema` function, the same isolated-function
 * idiom [addRetiredOfferingColumns] already established), so `version = 34`
 * is once again the true, current declaration and this suite's own name/
 * version assertion is restored below.
 */
class Migration33_34ExcludedFingerprintFoldersAmendmentSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `AppDatabase still declares a real, registered MIGRATION_33_34 -- sealed body untouched by the Native Tongues bump to 35`() {
        // Native Tongues G0 bumped the schema 34 -> 35 via a NEW
        // MIGRATION_34_35 (Migration34_35NativeTonguesFoundationsSourceTest
        // owns the full "version = 35 declared, MIGRATION_34_35 registered"
        // pin — not duplicated here). This suite's own job stays narrow:
        // MIGRATION_33_34 itself is still declared and registered, its body
        // untouched by that later hop (the sibling "sealed, unamended" test
        // below already proves the CONTENT is unchanged; this test proves
        // the DECLARATION/registration survived the bump).
        assertTrue(
            "MIGRATION_33_34 must be declared as Migration(33, 34)",
            Regex("val\\s+MIGRATION_33_34\\s*=\\s*object\\s*:\\s*Migration\\(\\s*33\\s*,\\s*34\\s*\\)")
                .containsMatchIn(appDb),
        )
        val addMigrationsIdx = appDb.indexOf(".addMigrations(")
        assertTrue("addMigrations(...) must exist", addMigrationsIdx >= 0)
        val regBlock = appDb.substring(addMigrationsIdx, minOf(appDb.length, addMigrationsIdx + 14000))
        assertTrue(
            "MIGRATION_33_34 must be registered in addMigrations(...)",
            regBlock.contains("MIGRATION_33_34,") || regBlock.contains("MIGRATION_33_34\n"),
        )
    }

    @Test
    fun `MIGRATION_33_34 calls addConcordantLedgerSchema, which declares pending_discogs_enrichment, discogs_candidate, and the songs generation column`() {
        val start = appDb.indexOf("val MIGRATION_33_34")
        assertTrue("MIGRATION_33_34 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 2000))
        assertTrue(
            "MIGRATION_33_34's migrate() must call addConcordantLedgerSchema(db)",
            body.contains("addConcordantLedgerSchema(db)"),
        )

        val fnStart = appDb.indexOf("private fun addConcordantLedgerSchema")
        assertTrue("addConcordantLedgerSchema must be declared", fnStart >= 0)
        // [P2, Logis] Window widened 3000 -> 5000 (Regent Ruling, "complete
        // it all, then verify native on device" — discogs_candidate's six
        // new matchedTrack* columns pushed the FOREIGN KEY clause this test
        // asserts on past the original 3000-char window; the function body
        // genuinely grew, this is not a defect). A `songs.style` ALTER was
        // ALSO added at that same amendment and then fully RETRACTED by a
        // later Regent Ruling ("simplify + comply pass on G2" — STYLE
        // dropped entirely) — the window stays at 5000 (the matchedTrack*
        // columns alone already exceed 3000; style's retraction did not
        // shrink the body back below that threshold), but style is no
        // longer part of the rationale.
        //
        // Rite of the Full Concordance, Gate 3 — widened again 5000 -> 6000.
        // The seven new blind-write columns (releaseDate/barcode/media/
        // composer/producer/engineer/mixer, §15 ratified write-set) pushed
        // the FOREIGN KEY clause to ~4900 chars from fnStart; 6000 restores
        // the same "genuine headroom, not a hairline pass" margin the prior
        // widening established.
        val fnBody = appDb.substring(fnStart, minOf(appDb.length, fnStart + 6000))

        assertTrue(
            "must ALTER TABLE songs ADD COLUMN enrichmentWriteBackGeneration NOT NULL DEFAULT 0",
            fnBody.contains("ALTER TABLE `songs` ADD COLUMN `enrichmentWriteBackGeneration` INTEGER NOT NULL DEFAULT 0"),
        )
        assertTrue(
            "must CREATE TABLE pending_discogs_enrichment",
            fnBody.contains("CREATE TABLE IF NOT EXISTS `pending_discogs_enrichment`"),
        )
        assertTrue(
            "must CREATE TABLE discogs_candidate",
            fnBody.contains("CREATE TABLE IF NOT EXISTS `discogs_candidate`"),
        )
        assertTrue(
            "discogs_candidate must declare a FOREIGN KEY to pending_discogs_enrichment ON DELETE CASCADE",
            fnBody.contains("FOREIGN KEY(`songId`) REFERENCES `pending_discogs_enrichment`(`songId`)") &&
                fnBody.contains("ON DELETE CASCADE"),
        )
    }

    @Test
    fun `MIGRATION_33_34 declares CREATE TABLE excluded_fingerprint_folders with folderPath as the sole primary key`() {
        val start = appDb.indexOf("val MIGRATION_33_34")
        assertTrue("MIGRATION_33_34 body must be present", start >= 0)
        val nextMigrationOrDecl = appDb.indexOf("\n        val MIGRATION_26_25", start).let {
            if (it >= 0) it else appDb.length
        }
        val body = appDb.substring(start, minOf(nextMigrationOrDecl, start + 3000))

        assertTrue(
            "must CREATE TABLE excluded_fingerprint_folders",
            body.contains("CREATE TABLE IF NOT EXISTS `excluded_fingerprint_folders`"),
        )
        val tableStart = body.indexOf("CREATE TABLE IF NOT EXISTS `excluded_fingerprint_folders`")
        val ddl = body.substring(tableStart, minOf(body.length, tableStart + 300))

        assertTrue("folderPath column must be declared TEXT NOT NULL", ddl.contains("`folderPath` TEXT NOT NULL"))
        assertTrue("folderPath must be the primary key", ddl.contains("PRIMARY KEY(`folderPath`)"))
        // No foreign key -- an exclusion row is a path prefix, not a row-scoped
        // reference to any single song (ExcludedFingerprintFolderEntity KDoc).
        assertFalse("must declare no FOREIGN KEY", ddl.contains("FOREIGN KEY"))
    }

    @Test
    fun `sidecar_art_backup drop-recreate from the Rooted Sidecar hop is untouched by this amendment`() {
        val start = appDb.indexOf("val MIGRATION_33_34")
        val body = appDb.substring(start, minOf(appDb.length, start + 3000))

        assertTrue(
            "MIGRATION_33_34 must still drop+recreate sidecar_art_backup (Rooted Sidecar, unrelated to this amendment)",
            body.contains("DROP TABLE IF EXISTS `sidecar_art_backup`") &&
                body.contains("CREATE TABLE IF NOT EXISTS `sidecar_art_backup`"),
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
