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
 * Source-structural proof for `MIGRATION_34_35` — Rite of the Opened Gate,
 * Native Tongues G0, Clave C (deliverables d/f). `memory/proposed/
 * crusade_of_the_native_tongues.md` §G0; `memory/proposed/
 * campaign_rite_of_the_opened_gate.md` §3 Clave C.
 *
 * **Why source-structural, not a runtime `MigrationTestHelper` DB test.**
 * Both `enrolled_server` and `server_endpoint_dossier` are CREATED FRESH
 * inside `MIGRATION_34_35` (never `ALTER TABLE`d against a real prior-version
 * on-disk table — neither existed before v35 at all). A genuine
 * `MigrationTestHelper` run exercising the ACTUAL migrate-from-v34 path
 * would prove nothing beyond "a freshly-created table has this shape", which
 * [ServerEnrollmentDaoTest] / [ServerEndpointDossierDaoTest]'s real
 * in-memory-Room round-trips already cover more directly at the entity/DAO
 * layer. This suite instead pins the SQL shape itself and the lawful-fresh-
 * hop posture (v34 is SEALED, so this must NOT be an amendment of
 * `MIGRATION_33_34`) — the load-bearing guarantee a reviewer must be able to
 * trust for a schema bump: the tables are declared, inside the correct
 * migration body, with the correct primary keys, and the migration is
 * registered. Same posture as
 * [Migration33_34ExcludedFingerprintFoldersAmendmentSourceTest].
 *
 * The full round-trip proof that Room actually opens a v35 database built
 * via [AppDatabase.MIGRATION_34_35] with both tables live is the
 * real-device/`androidTest` `MigrationTestHelper` sweep
 * (`AllVersionsMigrationSweepTest`, `SanctumSurvivalSweepTest` per
 * [AppDatabase]'s own class KDoc) — not reachable from this JVM `test`
 * source set.
 */
class Migration34_35NativeTonguesFoundationsSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `AppDatabase has reached at least version 35 with a real MIGRATION_34_35, registered`() {
        // Native Tongues G1 Gate C amendment: this pin originally asserted the
        // LIVE `version = 35,` field, which is inherently a snapshot-in-time
        // claim — Gate C's own MIGRATION_35_36 legitimately advances the
        // declared version past 35. Generalized to "reached at least 35"
        // (the schema declaration never regresses) so this Gate B pin keeps
        // proving what it always meant to prove (MIGRATION_34_35 was real
        // and wired) without going stale on every subsequent lawful bump.
        val databaseAnnotationIdx = appDb.indexOf("@Database(")
        assertTrue("@Database(...) annotation must be present", databaseAnnotationIdx >= 0)
        val exportSchemaIdx = appDb.indexOf("exportSchema", databaseAnnotationIdx)
        assertTrue("exportSchema must follow @Database(...)", exportSchemaIdx >= 0)
        // The live `version = <N>,` field sits between the annotation open and
        // `exportSchema` — bounding the search window this way (rather than
        // matching the first "version = <digits>," anywhere in the file)
        // avoids any coincidental match inside prose/KDoc elsewhere in this
        // large file.
        val versionMatch = Regex("version\\s*=\\s*(\\d+)\\s*,")
            .find(appDb.substring(databaseAnnotationIdx, exportSchemaIdx))
        assertTrue("AppDatabase must declare a version = <N>, field", versionMatch != null)
        val declaredVersion = versionMatch!!.groupValues[1].toInt()
        assertTrue(
            "AppDatabase's declared version ($declaredVersion) must be >= 35 — MIGRATION_34_35 " +
                "landed it there and no schema version ever regresses",
            declaredVersion >= 35,
        )
        assertTrue(
            "MIGRATION_34_35 must be declared as Migration(34, 35)",
            Regex("val\\s+MIGRATION_34_35\\s*=\\s*object\\s*:\\s*Migration\\(\\s*34\\s*,\\s*35\\s*\\)")
                .containsMatchIn(appDb),
        )
        val addMigrationsIdx = appDb.indexOf(".addMigrations(")
        assertTrue("addMigrations(...) must exist", addMigrationsIdx >= 0)
        val regBlock = appDb.substring(addMigrationsIdx, minOf(appDb.length, addMigrationsIdx + 14000))
        assertTrue(
            "MIGRATION_34_35 must be registered in addMigrations(...)",
            regBlock.contains("MIGRATION_34_35,") || regBlock.contains("MIGRATION_34_35\n"),
        )
    }

    @Test
    fun `MIGRATION_34_35 is a FRESH hop, not an amendment of the sealed MIGRATION_33_34 body`() {
        val m3334Start = appDb.indexOf("val MIGRATION_33_34")
        // End the window at the NEXT declaration after MIGRATION_33_34's own
        // migrate() body — `private fun addRetiredOfferingColumns` is the
        // first thing that follows it in the file — rather than at
        // `val MIGRATION_34_35`. The latter boundary would also sweep in
        // this file's own KDoc paragraph describing MIGRATION_34_35 (which
        // legitimately mentions `enrolled_server`/`server_endpoint_dossier`
        // by name as PROSE, sitting textually BEFORE the `val MIGRATION_34_35`
        // token), producing a false positive unrelated to the actual
        // MIGRATION_33_34 migrate() body this test means to inspect.
        val m3334End = appDb.indexOf("private fun addRetiredOfferingColumns")
        assertTrue("MIGRATION_33_34 must appear before its own addRetiredOfferingColumns helper", m3334Start in 0 until m3334End)
        val m3334Body = appDb.substring(m3334Start, m3334End)

        assertFalse(
            "MIGRATION_33_34 (sealed) must NOT be amended to create the new Native Tongues tables",
            m3334Body.contains("enrolled_server") || m3334Body.contains("server_endpoint_dossier"),
        )
    }

    @Test
    fun `MIGRATION_34_35 declares CREATE TABLE enrolled_server with serverId as the sole primary key`() {
        val start = appDb.indexOf("val MIGRATION_34_35")
        assertTrue("MIGRATION_34_35 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 3000))

        assertTrue(
            "must CREATE TABLE enrolled_server",
            body.contains("CREATE TABLE IF NOT EXISTS `enrolled_server`"),
        )
        val tableStart = body.indexOf("CREATE TABLE IF NOT EXISTS `enrolled_server`")
        val ddl = body.substring(tableStart, minOf(body.length, tableStart + 400))

        assertTrue("serverId column must be declared TEXT NOT NULL", ddl.contains("`serverId` TEXT NOT NULL"))
        assertTrue("lane column must be declared TEXT NOT NULL", ddl.contains("`lane` TEXT NOT NULL"))
        assertTrue("hostAuthority column must be declared TEXT NOT NULL", ddl.contains("`hostAuthority` TEXT NOT NULL"))
        assertTrue("createdAt column must be declared INTEGER NOT NULL", ddl.contains("`createdAt` INTEGER NOT NULL"))
        assertTrue("serverId must be the sole primary key", ddl.contains("PRIMARY KEY(`serverId`)"))

        assertTrue(
            "a non-unique index on hostAuthority must exist (R-NT-1 dual-mouth servers share hostAuthority across lanes)",
            body.contains("CREATE INDEX IF NOT EXISTS `index_enrolled_server_hostAuthority`") &&
                !body.contains("CREATE UNIQUE INDEX IF NOT EXISTS `index_enrolled_server_hostAuthority`"),
        )
    }

    @Test
    fun `MIGRATION_34_35 declares CREATE TABLE server_endpoint_dossier keyed (serverId, endpointClass)`() {
        val start = appDb.indexOf("val MIGRATION_34_35")
        assertTrue("MIGRATION_34_35 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 3000))

        assertTrue(
            "must CREATE TABLE server_endpoint_dossier",
            body.contains("CREATE TABLE IF NOT EXISTS `server_endpoint_dossier`"),
        )
        val tableStart = body.indexOf("CREATE TABLE IF NOT EXISTS `server_endpoint_dossier`")
        // Window widened 500 -> 900 — this reads the SOURCE TEXT (Kotlin
        // string-concatenation syntax: quotes/`" +`/indentation), not the
        // executed SQL, so the per-column source lines consume far more than
        // 500 chars before reaching `witnessCount`/the composite PRIMARY KEY.
        val ddl = body.substring(tableStart, minOf(body.length, tableStart + 900))

        assertTrue("serverId column must be declared TEXT NOT NULL", ddl.contains("`serverId` TEXT NOT NULL"))
        assertTrue("endpointClass column must be declared TEXT NOT NULL", ddl.contains("`endpointClass` TEXT NOT NULL"))
        assertTrue(
            "serverVersionOrBuild must be nullable TEXT (no NOT NULL suffix)",
            ddl.contains("`serverVersionOrBuild` TEXT, ") && !ddl.contains("`serverVersionOrBuild` TEXT NOT NULL"),
        )
        assertTrue(
            "rangeSupported must be nullable INTEGER (Boolean-or-unknown, no NOT NULL suffix)",
            ddl.contains("`rangeSupported` INTEGER, ") && !ddl.contains("`rangeSupported` INTEGER NOT NULL"),
        )
        assertTrue("attestationSource column must be declared TEXT NOT NULL", ddl.contains("`attestationSource` TEXT NOT NULL"))
        assertTrue("witnessCount column must be declared INTEGER NOT NULL", ddl.contains("`witnessCount` INTEGER NOT NULL"))
        assertTrue(
            "composite primary key must be (serverId, endpointClass)",
            ddl.contains("PRIMARY KEY(`serverId`, `endpointClass`)"),
        )
    }

    @Test
    fun `sanctum_events is never referenced by MIGRATION_34_35's own migrate() body — Sanctum spine untouched`() {
        val start = appDb.indexOf("val MIGRATION_34_35")
        // Bounded at MIGRATION_34_35's own final CREATE TABLE statement's
        // PRIMARY KEY clause (the last content its migrate() body emits —
        // Test 3 in this same suite proves this marker sits inside
        // MIGRATION_34_35's body), not a fixed 3000-char slice. Native
        // Tongues G1 Gate C added `val MIGRATION_35_36` immediately after
        // this migration in the file, and ITS OWN KDoc paragraph (which
        // precedes the `val MIGRATION_35_36` token itself, so bounding on
        // that token would NOT have excluded it either) legitimately
        // mentions `sanctum_events` in the same "Load-bearing" boilerplate
        // warning every migration's KDoc in this file carries — a
        // fixed-width window swept that unrelated prose in as a false
        // positive. Bounding on the true migration boundary keeps this test
        // honestly scoped to MIGRATION_34_35's own migrate() body, the thing
        // it actually means to pin.
        val endMarker = "PRIMARY KEY(`serverId`, `endpointClass`))"
        val endMarkerIdx = appDb.indexOf(endMarker, start)
        assertTrue("MIGRATION_34_35's final CREATE TABLE statement must be present", endMarkerIdx > start)
        val body = appDb.substring(start, endMarkerIdx + endMarker.length)

        assertFalse(
            "MIGRATION_34_35 must not touch sanctum_events — not a Sanctum-surface change",
            body.contains("sanctum_events"),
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
