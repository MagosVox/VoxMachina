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
 * Source-structural proof for the **lossless v26 → v25 downgrade** (Reaching Hand G4
 * correction, 2026-06-27). An experimental v26 added `title`/`artist` columns to
 * `sanctum_relic_art` and reached a dev test device before being reverted (durable
 * names live in `sanctum_song_witness`, not here). `MIGRATION_26_25` returns that
 * device to canonical v25 WITHOUT data loss.
 *
 * A runtime `MigrationTestHelper` test is not reachable here: it would need a
 * `schemas/26.json` (deleted with the reverted migration, and its Room identity hash
 * cannot be hand-forged). This test instead pins the migration's SQL shape — the
 * load-bearing guarantees a reviewer must be able to trust:
 *  - it is a `Migration(26, 25)` and is registered in `addMigrations(...)`;
 *  - it COPIES exactly the four canonical v25 columns (relicKey, songId, thumbnailBlob,
 *    capturedTs) — every row preserved (data is sacred);
 *  - it DROPS the two experimental columns (title, artist) by rebuilding the table and
 *    NOT selecting them;
 *  - it DROPS the old table and RENAMEs the rebuilt one (the standard SQLite
 *    column-drop idiom — no DELETE, no data mutation).
 *
 * Rite of the Reaching Hand — Gate 4 (correction).
 */
class Migration26To25DowngradeSourceTest {

    private val appDb: String by lazy { readSource("AppDatabase.kt") }

    @Test
    fun `MIGRATION_26_25 is declared as a downgrade and registered`() {
        assertTrue(
            "AppDatabase must declare val MIGRATION_26_25 = object : Migration(26, 25)",
            Regex("val\\s+MIGRATION_26_25\\s*=\\s*object\\s*:\\s*Migration\\(\\s*26\\s*,\\s*25\\s*\\)")
                .containsMatchIn(appDb),
        )
        // Registered in addMigrations — without it Room would throw on a v26 device
        // (or fall through to destructive downgrade and wipe the Sanctum).
        val addMigrationsIdx = appDb.indexOf(".addMigrations(")
        assertTrue("addMigrations(...) must exist", addMigrationsIdx >= 0)
        val regBlock = appDb.substring(addMigrationsIdx, minOf(appDb.length, addMigrationsIdx + 2000))
        assertTrue(
            "MIGRATION_26_25 must be registered in addMigrations(...)",
            regBlock.contains("MIGRATION_26_25,") || regBlock.contains("MIGRATION_26_25\n"),
        )
    }

    @Test
    fun `MIGRATION_26_25 rebuilds preserving the four canonical columns and drops title artist`() {
        // Isolate the migration body.
        val start = appDb.indexOf("val MIGRATION_26_25")
        assertTrue("MIGRATION_26_25 body must be present", start >= 0)
        val body = appDb.substring(start, minOf(appDb.length, start + 1400))

        // Lossless rebuild idiom: create temp, copy, drop, rename.
        assertTrue("must CREATE a rebuild table", body.contains("CREATE TABLE IF NOT EXISTS `sanctum_relic_art_v25`"))
        assertTrue("must INSERT ... SELECT (copy rows)", body.contains("INSERT INTO `sanctum_relic_art_v25`") && body.contains("SELECT"))
        assertTrue("must DROP the v26 table", body.contains("DROP TABLE `sanctum_relic_art`"))
        assertTrue("must RENAME the rebuilt table back", body.contains("RENAME TO `sanctum_relic_art`"))

        // The four canonical v25 columns are copied — every row's real data preserved.
        listOf("relicKey", "songId", "thumbnailBlob", "capturedTs").forEach { col ->
            assertTrue("the lossless copy must carry `$col`", body.contains("`$col`"))
        }

        // The two experimental columns are DROPPED — they must NOT appear in the migration
        // (neither in the rebuilt table's definition nor in the copy projection).
        assertFalse("title column must be dropped (absent from the downgrade SQL)", body.contains("`title`"))
        assertFalse("artist column must be dropped (absent from the downgrade SQL)", body.contains("`artist`"))

        // No destructive row operation — data is sacred.
        assertFalse("must not DELETE rows", body.contains("DELETE FROM"))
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
