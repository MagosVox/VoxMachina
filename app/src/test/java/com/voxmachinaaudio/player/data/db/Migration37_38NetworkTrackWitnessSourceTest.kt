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
 * Source-structural proof for `MIGRATION_37_38` — Rite of the Abiding Name,
 * Native Tongues G3, Gate B ("The Three Witnesses"). `memory/proposed/
 * campaign_rite_of_the_abiding_name.md` §4 Gate B, §6 D1/D4.
 *
 * **Why source-structural, not a runtime `MigrationTestHelper` DB test.**
 * `network_track_witness` is CREATED FRESH inside `MIGRATION_37_38` (never
 * `ALTER TABLE`d against a real prior-version on-disk table — it did not
 * exist before v38 at all). A genuine `MigrationTestHelper` run exercising
 * the ACTUAL migrate-from-v37 path would prove nothing beyond "a
 * freshly-created table has this shape" — same posture as
 * [Migration36_37TlsPinTableSourceTest]/[Migration34_35NativeTonguesFoundationsSourceTest].
 */
class Migration37_38NetworkTrackWitnessSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `AppDatabase has reached at least version 38 with a real MIGRATION_37_38, registered`() {
        val databaseAnnotationIdx = appDb.indexOf("@Database(")
        assertTrue("@Database(...) annotation must be present", databaseAnnotationIdx >= 0)
        val exportSchemaIdx = appDb.indexOf("exportSchema", databaseAnnotationIdx)
        assertTrue("exportSchema must follow @Database(...)", exportSchemaIdx >= 0)
        val versionMatch = Regex("version\\s*=\\s*(\\d+)\\s*,")
            .find(appDb.substring(databaseAnnotationIdx, exportSchemaIdx))
        assertTrue("AppDatabase must declare a version = <N>, field", versionMatch != null)
        val declaredVersion = versionMatch!!.groupValues[1].toInt()
        assertTrue(
            "AppDatabase's declared version ($declaredVersion) must be >= 38 — MIGRATION_37_38 " +
                "landed it there and no schema version ever regresses",
            declaredVersion >= 38,
        )
        assertTrue(
            "MIGRATION_37_38 must be declared as Migration(37, 38)",
            Regex("val\\s+MIGRATION_37_38\\s*=\\s*object\\s*:\\s*Migration\\(\\s*37\\s*,\\s*38\\s*\\)")
                .containsMatchIn(appDb),
        )
        val addMigrationsIdx = appDb.indexOf(".addMigrations(")
        assertTrue("addMigrations(...) must exist", addMigrationsIdx >= 0)
        val regBlock = appDb.substring(addMigrationsIdx, minOf(appDb.length, addMigrationsIdx + 19000))
        assertTrue(
            "MIGRATION_37_38 must be registered in addMigrations(...)",
            regBlock.contains("MIGRATION_37_38,") || regBlock.contains("MIGRATION_37_38\n"),
        )
    }

    @Test
    fun `MIGRATION_37_38 is a FRESH hop, not an amendment of the sealed MIGRATION_36_37 body`() {
        val m3637Start = appDb.indexOf("val MIGRATION_36_37")
        val endMarker = "PRIMARY KEY(`serverId`))"
        val m3637End = appDb.indexOf(endMarker, m3637Start)
        assertTrue("MIGRATION_36_37 body must be present", m3637Start in 0 until m3637End)
        val m3637Body = appDb.substring(m3637Start, m3637End + endMarker.length)

        assertFalse(
            "MIGRATION_36_37 (sealed) must NOT be amended to carry the new network_track_witness table",
            m3637Body.contains("network_track_witness"),
        )
    }

    @Test
    fun `MIGRATION_37_38 declares CREATE TABLE network_track_witness with the full witness column set`() {
        val start = appDb.indexOf("val MIGRATION_37_38")
        assertTrue("MIGRATION_37_38 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 3200))

        assertTrue("must CREATE TABLE network_track_witness", body.contains("CREATE TABLE IF NOT EXISTS `network_track_witness`"))
        assertTrue("rowId must be the autoincrement primary key", body.contains("`rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL"))
        assertTrue("serverId column must be declared TEXT NOT NULL", body.contains("`serverId` TEXT NOT NULL"))
        assertTrue("lane column must be declared TEXT NOT NULL", body.contains("`lane` TEXT NOT NULL"))
        assertTrue("nativeId column must be declared TEXT NOT NULL", body.contains("`nativeId` TEXT NOT NULL"))
        assertTrue("artist column must be nullable TEXT", body.contains("`artist` TEXT,"))
        assertTrue("album column must be nullable TEXT", body.contains("`album` TEXT,"))
        assertTrue("title column must be nullable TEXT", body.contains("`title` TEXT,"))
        assertTrue("trackNumber column must be nullable INTEGER", body.contains("`trackNumber` INTEGER,"))
        assertTrue("durationSec column must be nullable INTEGER", body.contains("`durationSec` INTEGER,"))
        assertTrue("mbid column must be nullable TEXT", body.contains("`mbid` TEXT,"))
        assertTrue("locatorPath column must be nullable TEXT", body.contains("`locatorPath` TEXT,"))
        assertTrue("locatorBasename column must be nullable TEXT", body.contains("`locatorBasename` TEXT,"))
        assertTrue("witnessTier column must be declared TEXT NOT NULL", body.contains("`witnessTier` TEXT NOT NULL"))
        assertTrue("orphanedSinceMs column must be nullable INTEGER", body.contains("`orphanedSinceMs` INTEGER,"))
        assertTrue("ghost column must be declared INTEGER NOT NULL", body.contains("`ghost` INTEGER NOT NULL"))
        assertTrue("lastWitnessedAtMs column must be declared INTEGER NOT NULL", body.contains("`lastWitnessedAtMs` INTEGER NOT NULL"))

        assertTrue(
            "must create a UNIQUE index on (serverId, nativeId)",
            body.contains("CREATE UNIQUE INDEX IF NOT EXISTS `index_network_track_witness_serverId_nativeId`"),
        )
        assertTrue(
            "must create an index on (serverId, mbid)",
            body.contains("CREATE INDEX IF NOT EXISTS `index_network_track_witness_serverId_mbid`"),
        )
        assertTrue(
            "must create an index on (serverId, locatorBasename)",
            body.contains("CREATE INDEX IF NOT EXISTS `index_network_track_witness_serverId_locatorBasename`"),
        )
    }

    @Test
    fun `MIGRATION_37_38 adds the D4 serverFingerprint column to the EXISTING enrolled_server table`() {
        val start = appDb.indexOf("val MIGRATION_37_38")
        assertTrue("MIGRATION_37_38 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 3200))

        assertTrue(
            "must ALTER TABLE enrolled_server ADD COLUMN serverFingerprint (D4 schema support)",
            body.contains("ALTER TABLE `enrolled_server` ADD COLUMN `serverFingerprint` TEXT"),
        )
        assertFalse(
            "the D4 column must be nullable (no NOT NULL) — no default is honest for an existing row",
            body.contains("`serverFingerprint` TEXT NOT NULL"),
        )
    }

    @Test
    fun `sanctum_events is never referenced by MIGRATION_37_38's own migrate() body`() {
        val start = appDb.indexOf("val MIGRATION_37_38")
        val endMarker = "ON `abandoned_server_identity` (`hostAuthority`)\""
        val endMarkerIdx = appDb.indexOf(endMarker, start)
        assertTrue("MIGRATION_37_38's full body must be present", endMarkerIdx > start)
        val body = appDb.substring(start, endMarkerIdx + endMarker.length)

        assertFalse(
            "MIGRATION_37_38 must not touch sanctum_events — not a Sanctum-surface change",
            body.contains("sanctum_events"),
        )
    }

    @Test
    fun `AppDatabase exposes a networkTrackWitnessDao accessor`() {
        assertTrue(
            "AppDatabase must declare abstract fun networkTrackWitnessDao(): NetworkTrackWitnessDao",
            Regex("abstract\\s+fun\\s+networkTrackWitnessDao\\(\\)\\s*:\\s*NetworkTrackWitnessDao").containsMatchIn(appDb),
        )
    }

    // -------------------------------------------------------------------
    // Gate C Leg 4 AMENDMENT (2026-08-31) — D4 reattachment dead-letter
    // table. The schema-bump-at-release-tags discipline: v38 unshipped/branch-local,
    // amend-in-place lawful (same path MIGRATION_29_30 already used) for THIS
    // table's own creation. NOTE: the Rite of the Shed Vestige (2026-09-14) later
    // opened a fresh MIGRATION_38_39 to DROP this table's hostAuthority index — an
    // explicit Regent override of that discipline, NOT an in-place amend; its own
    // source test is Migration38_39ShedVestigeSourceTest.
    // -------------------------------------------------------------------

    @Test
    fun `MIGRATION_37_38 declares CREATE TABLE abandoned_server_identity with the full column set`() {
        val start = appDb.indexOf("val MIGRATION_37_38")
        assertTrue("MIGRATION_37_38 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 4200))

        assertTrue(
            "must CREATE TABLE abandoned_server_identity",
            body.contains("CREATE TABLE IF NOT EXISTS `abandoned_server_identity`"),
        )
        assertTrue("hostAuthority column must be declared TEXT NOT NULL", body.contains("`hostAuthority` TEXT NOT NULL"))
        assertTrue(
            "serverFingerprint column must be nullable TEXT (no NOT NULL) — legacy rows carry none",
            body.contains("`serverFingerprint` TEXT,"),
        )
        assertTrue("lane column must be declared TEXT NOT NULL", body.contains("`lane` TEXT NOT NULL"))
        assertTrue("unenrolledAtMs column must be declared INTEGER NOT NULL", body.contains("`unenrolledAtMs` INTEGER NOT NULL"))
        assertTrue("serverId must be the PRIMARY KEY", body.contains("PRIMARY KEY(`serverId`))"))
        assertTrue(
            "must create an index on hostAuthority (37_38 still CREATEs it; the Rite of the " +
                "Shed Vestige later DROPs it in MIGRATION_38_39 as vestigial — the create here " +
                "stays, its drop is a fresh hop, see Migration38_39ShedVestigeSourceTest)",
            body.contains("CREATE INDEX IF NOT EXISTS `index_abandoned_server_identity_hostAuthority`"),
        )
    }

    @Test
    fun `AppDatabase exposes an abandonedServerIdentityDao accessor`() {
        assertTrue(
            "AppDatabase must declare abstract fun abandonedServerIdentityDao(): AbandonedServerIdentityDao",
            Regex("abstract\\s+fun\\s+abandonedServerIdentityDao\\(\\)\\s*:\\s*AbandonedServerIdentityDao").containsMatchIn(appDb),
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
