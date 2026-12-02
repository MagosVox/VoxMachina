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
 * Source-structural proof for `MIGRATION_36_37` — Native Tongues G2, Gate A
 * ("The Divided Trust", R-G2-3). `memory/proposed/
 * campaign_rite_of_the_second_tongue.md` §2.5 R-G2-3, §4 Gate A.
 *
 * **Why source-structural, not a runtime `MigrationTestHelper` DB test.**
 * `tls_pin` is CREATED FRESH inside `MIGRATION_36_37` (never `ALTER TABLE`d
 * against a real prior-version on-disk table — it did not exist before v37
 * at all). A genuine `MigrationTestHelper` run exercising the ACTUAL
 * migrate-from-v36 path would prove nothing beyond "a freshly-created table
 * has this shape", which [TlsPinDaoTest]'s real in-memory-Room round-trip
 * already covers more directly at the entity/DAO layer. This suite instead
 * pins the SQL shape itself and the lawful-fresh-hop posture (v36 is
 * SEALED, so this must NOT be an amendment of `MIGRATION_35_36`) — same
 * posture as [Migration34_35NativeTonguesFoundationsSourceTest].
 */
class Migration36_37TlsPinTableSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `AppDatabase has reached at least version 37 with a real MIGRATION_36_37, registered`() {
        val databaseAnnotationIdx = appDb.indexOf("@Database(")
        assertTrue("@Database(...) annotation must be present", databaseAnnotationIdx >= 0)
        val exportSchemaIdx = appDb.indexOf("exportSchema", databaseAnnotationIdx)
        assertTrue("exportSchema must follow @Database(...)", exportSchemaIdx >= 0)
        val versionMatch = Regex("version\\s*=\\s*(\\d+)\\s*,")
            .find(appDb.substring(databaseAnnotationIdx, exportSchemaIdx))
        assertTrue("AppDatabase must declare a version = <N>, field", versionMatch != null)
        val declaredVersion = versionMatch!!.groupValues[1].toInt()
        assertTrue(
            "AppDatabase's declared version ($declaredVersion) must be >= 37 — MIGRATION_36_37 " +
                "landed it there and no schema version ever regresses",
            declaredVersion >= 37,
        )
        assertTrue(
            "MIGRATION_36_37 must be declared as Migration(36, 37)",
            Regex("val\\s+MIGRATION_36_37\\s*=\\s*object\\s*:\\s*Migration\\(\\s*36\\s*,\\s*37\\s*\\)")
                .containsMatchIn(appDb),
        )
        val addMigrationsIdx = appDb.indexOf(".addMigrations(")
        assertTrue("addMigrations(...) must exist", addMigrationsIdx >= 0)
        val regBlock = appDb.substring(addMigrationsIdx, minOf(appDb.length, addMigrationsIdx + 18000))
        assertTrue(
            "MIGRATION_36_37 must be registered in addMigrations(...)",
            regBlock.contains("MIGRATION_36_37,") || regBlock.contains("MIGRATION_36_37\n"),
        )
    }

    @Test
    fun `MIGRATION_36_37 is a FRESH hop, not an amendment of the sealed MIGRATION_35_36 body`() {
        val m3536Start = appDb.indexOf("val MIGRATION_35_36")
        val endMarker = "ADD COLUMN `negotiatedScheme` TEXT\""
        val m3536End = appDb.indexOf(endMarker, m3536Start)
        assertTrue("MIGRATION_35_36 body must be present", m3536Start in 0 until m3536End)
        val m3536Body = appDb.substring(m3536Start, m3536End + endMarker.length)

        assertFalse(
            "MIGRATION_35_36 (sealed) must NOT be amended to carry the new tls_pin table",
            m3536Body.contains("tls_pin"),
        )
    }

    @Test
    fun `MIGRATION_36_37 declares CREATE TABLE tls_pin with serverId as the sole primary key`() {
        val start = appDb.indexOf("val MIGRATION_36_37")
        assertTrue("MIGRATION_36_37 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 1200))

        assertTrue(
            "must CREATE TABLE tls_pin",
            body.contains("CREATE TABLE IF NOT EXISTS `tls_pin`"),
        )
        assertTrue("serverId column must be declared TEXT NOT NULL", body.contains("`serverId` TEXT NOT NULL"))
        assertTrue("spkiSha256 column must be declared TEXT NOT NULL", body.contains("`spkiSha256` TEXT NOT NULL"))
        assertTrue("firstSeenAtMs column must be declared INTEGER NOT NULL", body.contains("`firstSeenAtMs` INTEGER NOT NULL"))
        assertTrue("lastConfirmedAtMs column must be declared INTEGER NOT NULL", body.contains("`lastConfirmedAtMs` INTEGER NOT NULL"))
        assertTrue("serverId must be the sole primary key", body.contains("PRIMARY KEY(`serverId`)"))
    }

    @Test
    fun `sanctum_events is never referenced by MIGRATION_36_37's own migrate() body`() {
        val start = appDb.indexOf("val MIGRATION_36_37")
        val endMarker = "PRIMARY KEY(`serverId`))"
        val endMarkerIdx = appDb.indexOf(endMarker, start)
        assertTrue("MIGRATION_36_37's CREATE TABLE statement must be present", endMarkerIdx > start)
        val body = appDb.substring(start, endMarkerIdx + endMarker.length)

        assertFalse(
            "MIGRATION_36_37 must not touch sanctum_events — not a Sanctum-surface change",
            body.contains("sanctum_events"),
        )
    }

    @Test
    fun `AppDatabase exposes a tlsPinDao accessor`() {
        assertTrue(
            "AppDatabase must declare abstract fun tlsPinDao(): TlsPinDao",
            Regex("abstract\\s+fun\\s+tlsPinDao\\(\\)\\s*:\\s*TlsPinDao").containsMatchIn(appDb),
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
