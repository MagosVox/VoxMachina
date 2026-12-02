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

import androidx.room.testing.MigrationTestHelper
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Schema 33 → 34 EXECUTION validation of the Rite of the Trued Obverse, Gate 2
 * one-time `artResolved` re-arm — Scrutator [P0], Archmagos-ruled (Gate 2
 * Veritas cure round), WIDENED at the pre-merge cure round (Magos Errant
 * Charge 1 [P0], 2026-08-22). Companion to
 * [Migration33_34TruedObverseBackArtColumnsSourceTest] (JVM `test`,
 * string-matches the migration's SQL source) — THIS suite runs
 * [AppDatabase.MIGRATION_33_34] against a real, seeded, `MigrationTestHelper`-
 * backed v33 database, the thing the source-structural suite cannot do from
 * the JVM `test` source set. Mirrors [Migration33_34PathAnchorBackfillTest]'s
 * single-hop shape exactly.
 *
 * **What this validates:** a `songs` row that was already `artResolved = 1`
 * AND carried a non-null `apicOffset`/`apicSize` before the upgrade reads
 * `artResolved = 0` AND `apicOffset`/`apicSize` BOTH NULL immediately after
 * the 33→34 migration. The `artResolved` reset alone re-admits the row to
 * `resolveArt`, but a SURVIVING pre-rite `apicOffset` routes that row straight
 * down ARM 1 (`LibrarySyncManager.resolveArt`'s `row.apicOffset != null` gate)
 * — a re-bake of the SAME possibly-type-blind offset (for a back-first FLAC,
 * one that points at the file's BACK picture) — and the row never reaches
 * ARM 2's typed walk. Nulling both locator columns alongside `artResolved`
 * forces every fielded row through the typed walk exactly once, so back slots
 * populate AND type-blind-cached fronts are retroactively trued. Without this
 * wider reset, a row that was already resolved AND already locator-bearing
 * never satisfies `resolveArt`'s own `WHERE artResolved = 0` filter pre-fix,
 * and post-fix-without-the-widening would satisfy it only to be routed to the
 * SAME stale offset — the flagship cure inert for exactly this cohort.
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate]
 * with `validateDroppedTables = true` enforces the post-migration schema hash
 * matches `app/schemas/.../34.json`.
 */
@RunWith(AndroidJUnit4::class)
class Migration33_34ArtResolvedReArmTest {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): creates a v33 database directly from the exported
     * `33.json` schema, seeds one `songs` row with `artResolved = 1` AND a
     * non-null `apicOffset`/`apicSize` (a previously-resolved, locator-bearing
     * row — the dominant fielded-library shape for any file type
     * `resolveArt`'s RAF path already covers), runs
     * [AppDatabase.MIGRATION_33_34] with identity-hash validation against
     * `34.json`, then reads all three columns back.
     *
     * TA2 (user-observable): every listener's already-resolved, locator-bearing
     * library re-runs `resolveArt` through the TYPED walk exactly once on the
     * upgrade that ships this rite — back covers appear for multi-picture
     * files and type-blind-cached fronts (a pre-rite, possibly back-pointing
     * `apicOffset`) are retroactively corrected, without the listener doing
     * anything. Without the locator-nulling half of this cure, the row would
     * re-enter `resolveArt` only to be re-routed to its OWN stale offset.
     *
     * TA3 (semantics): the re-arm is a blanket, unconditional `UPDATE` — no
     * `WHERE` clause scoping it to rows that "need" it, since every
     * pre-existing row is a candidate for the retroactive front-truing cure
     * (source-structural test pins the exact widened three-column-SET shape).
     */
    @Test
    fun migration_33_to_34_resets_artResolved_and_nulls_apicOffset_apicSize_for_a_previously_resolved_locator_bearing_row() {
        val dbName = "migration-test-33-to-34-art-resolved-rearm"

        helper.createDatabase(dbName, 33).use { db ->
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "artResolved, canonicalLocation, dateAdded, dateModified, fileName, " +
                    "apicOffset, apicSize) " +
                    "VALUES (1, 'Track Y', 'Artist Y', 'Album Y', 3001, 210000, " +
                    "'content://media/external/audio/media/1', 1, '/Music/Y', " +
                    "1700000200, 1700000200, 'y.flac', 4096, 20480)"
            )
            db.close()
        }

        helper.runMigrationsAndValidate(
            dbName,
            34,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_33_34,
        ).use { db ->
            db.query("SELECT artResolved, apicOffset, apicSize FROM songs WHERE id = 1").use { c ->
                assertTrue(
                    "the seeded songs row must survive the 33->34 migration",
                    c.moveToFirst(),
                )
                assertEquals(
                    "a previously-resolved row (artResolved=1 pre-migration) must read " +
                        "artResolved=0 post-migration — the one-time re-arm",
                    0,
                    c.getInt(0),
                )
                assertTrue(
                    "a previously-resolved, locator-bearing row's apicOffset must read NULL " +
                        "post-migration — otherwise resolveArt's own ARM 1 (RAF) re-bakes the SAME " +
                        "pre-rite, possibly type-blind offset and the row never reaches ARM 2's " +
                        "typed walk (Magos Errant Charge 1 [P0])",
                    c.isNull(1),
                )
                assertTrue(
                    "a previously-resolved, locator-bearing row's apicSize must read NULL " +
                        "post-migration — the apicOffset/apicSize pair is nulled together, never split",
                    c.isNull(2),
                )
            }
        }
    }
}
