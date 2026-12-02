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
 * Schema 33 → 34 EXECUTION validation of the Settled Ledger Gate C path-anchor
 * backfill — `memory/proposed/campaign_rite_of_the_settled_ledger.md` §11
 * Gate C, INV-C3. Companion to [Migration33_34SettledLedgerPathAnchorColumnsSourceTest]
 * (JVM `test`, string-matches the migration's SQL source) — THIS suite runs
 * [AppDatabase.MIGRATION_33_34] against a real, seeded, `MigrationTestHelper`-
 * backed v33 database, the thing the source-structural suite cannot do from
 * the JVM `test` source set.
 *
 * **What this validates (INV-C3):** a currently-LIVE `enrichment_records` row
 * (its `songId` names a real `songs` row) is backfilled with that song's
 * `canonicalLocation`/`fileName` at migration time. An already-ORPHANED row
 * (its `songId` names no `songs` row) is left `NULL` — never a fabricated or
 * guessed path — and degrades gracefully to [EnrichmentAnchorReconciler]'s
 * fingerprint fallback tier (INV-C4).
 *
 * **Schema-hash discipline:** [MigrationTestHelper.runMigrationsAndValidate]
 * with `validateDroppedTables = true` enforces the post-migration schema hash
 * matches `app/schemas/.../34.json`.
 */
@RunWith(AndroidJUnit4::class)
class Migration33_34PathAnchorBackfillTest {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    /**
     * TA1 (what tested): Creates a v33 database directly from the exported
     * `33.json` schema (helper.createDatabase materializes the schema at that
     * version, no need to walk the full registered chain here — the ambiguity
     * [Migration31_32Test] guards against does not apply to a single,
     * already-settled v33 shape). Seeds one live `songs` row (id=1,
     * canonicalLocation='/Music/X', fileName='x.flac') and two
     * `enrichment_records` rows: one keyed to the live song (songId=1) and one
     * keyed to an id no `songs` row holds (songId=999, an already-orphaned
     * row). Runs [AppDatabase.MIGRATION_33_34] with identity-hash validation
     * against `34.json`.
     *
     * TA2 (user-observable): a listener upgrading from v33 to v34 sees their
     * live, still-anchored enrichment rows gain a path-stable re-anchor key
     * for free — no data loss, no re-derivation — while an already-orphaned
     * row (which names no live song to backfill FROM) is left honestly NULL
     * rather than assigned a guessed path.
     *
     * TA3 (semantics): the backfill `UPDATE` is a correlated join scoped to
     * `songId IN (SELECT id FROM songs)` (INV-C3) — it must never write a
     * non-NULL `canonicalLocation`/`fileName` for a row whose `songId` is not
     * currently live.
     */
    @Test
    fun migration_33_to_34_backfills_path_anchor_for_live_rows_and_leaves_orphans_null() {
        val dbName = "migration-test-33-to-34-path-anchor-backfill"

        helper.createDatabase(dbName, 33).use { db ->
            db.execSQL(
                "INSERT INTO songs (id, title, artist, album, albumId, durationMs, uri, " +
                    "artResolved, canonicalLocation, dateAdded, dateModified, fileName) " +
                    "VALUES (1, 'Track X', 'Artist X', 'Album X', 2001, 200000, " +
                    "'content://media/external/audio/media/1', 0, '/Music/X', " +
                    "1700000100, 1700000100, 'x.flac')"
            )

            // (a) live row -- songId=1 names the songs row seeded above.
            db.execSQL(
                "INSERT INTO enrichment_records (songId, fingerprint) " +
                    "VALUES (1, 'fp-live-track-x')"
            )
            // (b) already-orphaned row -- songId=999 names no songs row.
            db.execSQL(
                "INSERT INTO enrichment_records (songId, fingerprint) " +
                    "VALUES (999, 'fp-orphan-ghost')"
            )
            db.close()
        }

        helper.runMigrationsAndValidate(
            dbName,
            34,
            /* validateDroppedTables = */ true,
            AppDatabase.MIGRATION_33_34,
        ).use { db ->
            // ---- Assertion A: the live row (songId=1) is backfilled. ----
            db.query(
                "SELECT canonicalLocation, fileName FROM enrichment_records WHERE songId = 1"
            ).use { c ->
                assertTrue(
                    "the live enrichment_records row must survive the 33->34 migration",
                    c.moveToFirst(),
                )
                assertEquals(
                    "a currently-live row's canonicalLocation must be backfilled from songs (INV-C3)",
                    "/Music/X",
                    c.getString(0),
                )
                assertEquals(
                    "a currently-live row's fileName must be backfilled from songs (INV-C3)",
                    "x.flac",
                    c.getString(1),
                )
            }

            // ---- Assertion B: the already-orphaned row (songId=999) is left NULL. ----
            db.query(
                "SELECT canonicalLocation, fileName FROM enrichment_records WHERE songId = 999"
            ).use { c ->
                assertTrue(
                    "the already-orphaned enrichment_records row must survive the migration",
                    c.moveToFirst(),
                )
                assertTrue(
                    "an already-orphaned row's canonicalLocation must land NULL -- never a " +
                        "fabricated/guessed path (INV-C3)",
                    c.isNull(0),
                )
                assertTrue(
                    "an already-orphaned row's fileName must land NULL -- never a " +
                        "fabricated/guessed path (INV-C3)",
                    c.isNull(1),
                )
            }
        }
    }
}
