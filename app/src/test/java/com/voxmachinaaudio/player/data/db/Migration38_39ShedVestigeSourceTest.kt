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
 * Source-structural proof for `MIGRATION_38_39` — Rite of the Shed Vestige
 * (2026-09-14). `memory/proposed/campaign_rite_of_the_shed_vestige.md`.
 *
 * **Why source-structural, and what actually proves the runtime hop.** This test
 * pins the migration's SHAPE from source (same posture as the sibling
 * [Migration37_38NetworkTrackWitnessSourceTest]). The RUNTIME proof — that the
 * DROP+CREATE DDL actually produces a schema whose identityHash matches the
 * exported `39.json` — lives in the on-device [AllVersionsMigrationSweepTest] and
 * [SanctumSurvivalSweepTest], which run `MigrationTestHelper.runMigrationsAndValidate`
 * across the full chain to `TARGET_VERSION = 39` (the 38→39 hop and this index
 * included). The two together — source shape here, on-device hash-validation there
 * — are the pair; neither alone suffices.
 *
 * The hop began (2026-09-14) as a fresh `Migration(38, 39)` dropping the vestigial
 * `hostAuthority` index, then was AMENDED IN PLACE the same day to also CREATE a
 * `(lane, serverFingerprint)` index (the G6 fold,
 * `memory/proposed/campaign_rite_of_the_graven_fingerprint.md`; ratified in
 * principle at Walked Seam §13) — both steps ruled BY NAME by the Regent. These pins prove the migration runs the two index ops and
 * NOTHING else (no table/row touched, no `sanctum_events`), and that the entity's
 * `@Index` annotation moved in lockstep with the migration DDL — else Room's
 * schema-hash verification would diverge from the migrated shape.
 */
class Migration38_39ShedVestigeSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }
    private val entity: String by lazy { readSource("AbandonedServerIdentityEntity.kt") }
    private val dao: String by lazy { readSource("AbandonedServerIdentityDao.kt") }

    @Test
    fun `AppDatabase has reached at least version 39 with a real MIGRATION_38_39, registered`() {
        val databaseAnnotationIdx = appDb.indexOf("@Database(")
        assertTrue("@Database(...) annotation must be present", databaseAnnotationIdx >= 0)
        val exportSchemaIdx = appDb.indexOf("exportSchema", databaseAnnotationIdx)
        assertTrue("exportSchema must follow @Database(...)", exportSchemaIdx >= 0)
        val versionMatch = Regex("version\\s*=\\s*(\\d+)\\s*,")
            .find(appDb.substring(databaseAnnotationIdx, exportSchemaIdx))
        assertTrue("AppDatabase must declare a version = <N>, field", versionMatch != null)
        val declaredVersion = versionMatch!!.groupValues[1].toInt()
        assertTrue(
            "AppDatabase's declared version ($declaredVersion) must be >= 39 — MIGRATION_38_39 " +
                "landed it there and no schema version ever regresses",
            declaredVersion >= 39,
        )
        assertTrue(
            "MIGRATION_38_39 must be declared as Migration(38, 39)",
            Regex("val\\s+MIGRATION_38_39\\s*=\\s*object\\s*:\\s*Migration\\(\\s*38\\s*,\\s*39\\s*\\)")
                .containsMatchIn(appDb),
        )
        val addMigrationsIdx = appDb.indexOf(".addMigrations(")
        assertTrue("addMigrations(...) must exist", addMigrationsIdx >= 0)
        val regBlock = appDb.substring(addMigrationsIdx, minOf(appDb.length, addMigrationsIdx + 20000))
        assertTrue(
            "MIGRATION_38_39 must be registered in addMigrations(...) — absent it, Room finds no " +
                "38→39 path and falls through to destructive fallback",
            regBlock.contains("MIGRATION_38_39,") || regBlock.contains("MIGRATION_38_39\n"),
        )
    }

    @Test
    fun `MIGRATION_38_39's migrate body swaps the hostAuthority index for the lane+serverFingerprint index and touches nothing else`() {
        val start = appDb.indexOf("val MIGRATION_38_39")
        assertTrue("MIGRATION_38_39 body must be present", start >= 0)
        // Bounded to the object itself: from the `val` (so the preceding KDoc,
        // which mentions sanctum_events in its load-bearing note, is excluded) to
        // the object's own 8-space-indented closing brace. `"\n        }"` (8
        // spaces) matches the object close, not the 12-space migrate() close, so
        // the window is exactly this migration's body — no overrun into the next
        // declaration (whose DDL would false-trip the guards below).
        val objClose = appDb.indexOf("\n        }", start)
        assertTrue("MIGRATION_38_39 closing brace must be present", objClose > start)
        val body = appDb.substring(start, objClose)

        assertTrue(
            "must DROP INDEX IF EXISTS the vestigial hostAuthority index",
            body.contains("DROP INDEX IF EXISTS `index_abandoned_server_identity_hostAuthority`"),
        )
        // The migration's CREATE INDEX DDL is split across two concatenated source
        // string literals, so assert its two source-contiguous fragments rather
        // than the runtime-joined form. Together they pin the exact index name and
        // the exact (lane, serverFingerprint) column order Room's @Index derives.
        assertTrue(
            "must CREATE the (lane, serverFingerprint) index backing byFingerprintAndLane — " +
                "index name must match Room's @Index-derived schema exactly",
            body.contains("CREATE INDEX IF NOT EXISTS `index_abandoned_server_identity_lane_serverFingerprint`"),
        )
        assertTrue(
            "the CREATE INDEX must target abandoned_server_identity on (`lane`, `serverFingerprint`) " +
                "in that exact column order",
            body.contains("ON `abandoned_server_identity` (`lane`, `serverFingerprint`)"),
        )
        assertFalse(
            "index-only hop: must not ALTER/DROP a table or touch a row",
            body.contains("ALTER TABLE") || body.contains("DROP TABLE") ||
                body.contains("DELETE FROM") || body.contains("UPDATE "),
        )
        assertFalse(
            "MIGRATION_38_39 must not touch sanctum_events — not a Sanctum-surface change",
            body.contains("sanctum_events"),
        )
    }

    @Test
    fun `the entity annotation carries the lane+serverFingerprint index in lockstep with the migration DDL`() {
        // Room verifies the compiled schema hash against the @Entity shape; if the
        // migration creates the index but the entity does not declare it (or vice
        // versa), the migrated DB and the expected schema diverge. This pins the
        // annotation side of the swap: the old hostAuthority index is gone and the
        // new composite is declared.
        assertTrue(
            "AbandonedServerIdentityEntity must import androidx.room.Index",
            entity.contains("import androidx.room.Index"),
        )
        assertTrue(
            "AbandonedServerIdentityEntity must declare the (lane, serverFingerprint) index — " +
                "the schema authority MIGRATION_38_39's CREATE INDEX mirrors",
            Regex("indices\\s*=\\s*\\[\\s*Index\\(value\\s*=\\s*\\[\\s*\"lane\"\\s*,\\s*\"serverFingerprint\"\\s*\\]")
                .containsMatchIn(entity),
        )
        assertFalse(
            "the old hostAuthority index must not be re-declared on the entity (it was shed)",
            Regex("Index\\(value\\s*=\\s*\\[\\s*\"hostAuthority\"").containsMatchIn(entity),
        )
    }

    @Test
    fun `byHostAuthority is KEPT -- the drop is index-only, not a query excision`() {
        // Regent ruling (2026-09-14): only the index is vestigial. byHostAuthority
        // stays as the sole read that can see a null-fingerprint row
        // (byFingerprintAndLane cannot: SQLite `serverFingerprint = NULL` never
        // matches and its param is non-null) plus the cross-lane count reads.
        assertTrue(
            "byHostAuthority must remain declared on AbandonedServerIdentityDao",
            Regex("fun\\s+byHostAuthority\\s*\\(").containsMatchIn(dao),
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
