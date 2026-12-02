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
 * Source-structural proof for `MIGRATION_35_36` — Native Tongues G1 Gate C
 * ("The Opened Door"), R-G1-10/R-NT-3
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md` §4). Three
 * purely-additive `ALTER TABLE ... ADD COLUMN` statements — no CREATE TABLE
 * to round-trip, so a runtime `MigrationTestHelper` proof would add nothing
 * a JVM `ServerEnrollmentDaoTest`/`ServerEndpointDossierDaoTest` in-memory
 * round-trip does not already cover more directly. Same posture as
 * [Migration34_35NativeTonguesFoundationsSourceTest].
 */
class Migration35_36ServerEnrollmentFacadeColumnsSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `AppDatabase declares version 36 with a real MIGRATION_35_36, registered`() {
        val databaseAnnotationIdx = appDb.indexOf("@Database(")
        assertTrue("@Database(...) annotation must be present", databaseAnnotationIdx >= 0)
        val exportSchemaIdx = appDb.indexOf("exportSchema", databaseAnnotationIdx)
        val versionMatch = Regex("version\\s*=\\s*(\\d+)\\s*,")
            .find(appDb.substring(databaseAnnotationIdx, exportSchemaIdx))
        assertTrue("AppDatabase must declare a version = <N>, field", versionMatch != null)
        assertTrue(
            "AppDatabase's declared version must be >= 36 — MIGRATION_35_36 landed it there",
            versionMatch!!.groupValues[1].toInt() >= 36,
        )
        assertTrue(
            "MIGRATION_35_36 must be declared as Migration(35, 36)",
            Regex("val\\s+MIGRATION_35_36\\s*=\\s*object\\s*:\\s*Migration\\(\\s*35\\s*,\\s*36\\s*\\)")
                .containsMatchIn(appDb),
        )
        val addMigrationsIdx = appDb.indexOf(".addMigrations(")
        assertTrue("addMigrations(...) must exist", addMigrationsIdx >= 0)
        val regBlock = appDb.substring(addMigrationsIdx, minOf(appDb.length, addMigrationsIdx + 16000))
        assertTrue(
            "MIGRATION_35_36 must be registered in addMigrations(...)",
            regBlock.contains("MIGRATION_35_36,") || regBlock.contains("MIGRATION_35_36\n"),
        )
    }

    @Test
    fun `MIGRATION_35_36 is a FRESH hop, not an amendment of the sealed MIGRATION_34_35 body`() {
        val m3435Start = appDb.indexOf("val MIGRATION_34_35")
        val endMarker = "PRIMARY KEY(`serverId`, `endpointClass`))"
        val m3435End = appDb.indexOf(endMarker, m3435Start) + endMarker.length
        assertTrue("MIGRATION_34_35 body must be present", m3435Start in 0 until m3435End)
        val m3435Body = appDb.substring(m3435Start, m3435End)

        assertFalse(
            "MIGRATION_34_35 (sealed) must NOT be amended to carry the new Gate C columns",
            m3435Body.contains("needsCredentials") ||
                m3435Body.contains("credentialRejected") ||
                m3435Body.contains("negotiatedScheme"),
        )
    }

    @Test
    fun `MIGRATION_35_36 adds needsCredentials and credentialRejected to enrolled_server as NOT NULL DEFAULT 0`() {
        val body = migration3536Body()

        assertTrue(
            "must ALTER TABLE enrolled_server ADD COLUMN needsCredentials",
            body.contains("ALTER TABLE `enrolled_server` ADD COLUMN `needsCredentials` INTEGER NOT NULL DEFAULT 0"),
        )
        assertTrue(
            "must ALTER TABLE enrolled_server ADD COLUMN credentialRejected",
            body.contains("ALTER TABLE `enrolled_server` ADD COLUMN `credentialRejected` INTEGER NOT NULL DEFAULT 0"),
        )
    }

    @Test
    fun `MIGRATION_35_36 adds negotiatedScheme to server_endpoint_dossier as nullable TEXT`() {
        val body = migration3536Body()

        assertTrue(
            "must ALTER TABLE server_endpoint_dossier ADD COLUMN negotiatedScheme TEXT (nullable — no NOT NULL)",
            body.contains("ALTER TABLE `server_endpoint_dossier` ADD COLUMN `negotiatedScheme` TEXT"),
        )
        assertFalse(
            "negotiatedScheme must be nullable — never NOT NULL",
            body.contains("`negotiatedScheme` TEXT NOT NULL"),
        )
    }

    @Test
    fun `sanctum_events is never referenced by MIGRATION_35_36`() {
        val body = migration3536Body()

        assertFalse(
            "MIGRATION_35_36 must not touch sanctum_events — not a Sanctum-surface change",
            body.contains("sanctum_events"),
        )
    }

    /**
     * Slices `MIGRATION_35_36`'s own body: from its `val` binding through the
     * brace that closes its `object : Migration(35, 36) { ... }`.
     */
    private fun migration3536Body(): String {
        val start = appDb.indexOf("val MIGRATION_35_36")
        assertTrue("MIGRATION_35_36 body must be present", start >= 0)
        var depth = 0
        var i = appDb.indexOf('{', start)
        while (i < appDb.length) {
            when (appDb[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return appDb.substring(start, i + 1) }
            }
            i++
        }
        throw IllegalStateException("MIGRATION_35_36 body is not brace-closed")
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
