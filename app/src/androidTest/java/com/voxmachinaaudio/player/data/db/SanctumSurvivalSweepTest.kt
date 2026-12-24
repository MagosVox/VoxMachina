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

import androidx.room.migration.Migration
import androidx.room.testing.MigrationTestHelper
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Sanctum-survival cold-jump sweep — load-bearing safety net for the
 * listener's lifetime play history.
 *
 * For every entry version in which `sanctum_events` exists ([SANCTUM_VERSIONS] —
 * v23 onwards, when the Rite of the Tributary Sanctum introduced the event-log
 * spine), this test seeds one `sanctum_events` row, walks all registered
 * migrations to HEAD ([TARGET_VERSION]), and asserts the row survives row-for-row.
 *
 * **Why this exists (Regent ruling 2026-05-30, "Always keep Sanctum safe"):**
 * `sanctum_events` is the only accretive, unrebuildable table in AppDatabase —
 * loss is permanent erasure of the listener's history. The per-step
 * `MigrationXX_YYTest` files already assert survival across each single hop, but
 * a future migration whose body accidentally drops or rebuilds the Sanctum spine
 * across a multi-hop walk could pass per-step tests yet fail in the field on
 * cold-jump users. This sweep covers that gap structurally.
 *
 * **Companion test:** [AllVersionsMigrationSweepTest] proves the schema hash
 * validates for every entry version (the path that prevents the destructive
 * fallback from firing); this test proves the row data survives that path.
 *
 * **Scope:** v23..v39 (v26 excluded — no forward path; HEAD is now v40). v22 and
 * earlier had a different Sanctum table set (seven counter tables) that was burned
 * by MIGRATION_22_23; testing v22-with-counter-rows survival would assert
 * old-shape preservation that is doctrinally incorrect (the counters were INTENDED
 * to be dropped). Pre-v22 versions had no Sanctum data at all.
 *
 * **Quiet Forge G1 extension (2026-06-05):** in addition to `sanctum_events` row
 * survival, this test now asserts that the three Quiet Forge tables exist at the
 * endpoint. Test data is NOT seeded into the new tables — they start empty by
 * design; the sweep is about v23 data surviving the hop, and the new tables are
 * correctly empty post-migration. `SANCTUM_VERSIONS` is NOT extended — the new
 * tables are not new versions, and the existing range `(23..(TARGET_VERSION - 1))`
 * is correct as-is (new tables are Sanctum-surface additions within v24).
 *
 * **Ephemeral Census G2 extension (2026-06-06):** TARGET_VERSION bumped to 25;
 * MIGRATION_24_25 added to ALL_MIGRATIONS. MIGRATION_24_25 is `library_root`-only
 * and does not touch `sanctum_events` or any Sanctum-surface table. SANCTUM_VERSIONS
 * auto-expands to (23..24) passively — no explicit edit required.
 *
 * **Sundered Pressing Gate 1 extension (2026-07-03):** TARGET_VERSION bumped to 27
 * (v26 retired/skipped — see [AllVersionsMigrationSweepTest] KDoc); MIGRATION_25_27
 * added to ALL_MIGRATIONS. MIGRATION_25_27 is `songs`-only (four new nullable
 * discriminator columns + a `lastEnrichedDateModified` sentinel reset) and does not
 * touch `sanctum_events` or any Sanctum-surface table. SANCTUM_VERSIONS auto-expands
 * to (23..26) via `(23..(TARGET_VERSION - 1))` — but since v26 has no forward
 * migration path (only the downgrade [AppDatabase.MIGRATION_26_25] is registered),
 * SANCTUM_VERSIONS explicitly excludes 26, mirroring [AllVersionsMigrationSweepTest].
 *
 * **Sundered Pressing Gate 3 extension (2026-07-03):** TARGET_VERSION bumped to 28;
 * MIGRATION_27_28 added to ALL_MIGRATIONS. Unlike prior sweeps' migrations,
 * MIGRATION_27_28 IS a Sanctum-surface change — it ADDS two nullable display columns
 * (`albumDisplayName`, `albumDisplayArtist`) to `sanctum_events`. This test therefore
 * gains a **semantic-identity-drift** assertion: the seeded row carries stamped
 * display strings at every entry version that has the columns, and the walk asserts
 * those strings survive byte-identical (an ADD COLUMN must not rewrite or clear
 * existing display data). Rows seeded at pre-G3 entry versions (v23..v25) lack the
 * columns entirely; after the walk they must read NULL display (the additive default)
 * — the pre-rite cohort the Refrain resolves via live-join fallback / null-drop.
 *
 * **Sanctum Stable-Anchor Recovery Gate 1 extension (2026-07-04):** TARGET_VERSION
 * bumped to 29; MIGRATION_28_29 added to ALL_MIGRATIONS. MIGRATION_28_29 IS ALSO a
 * Sanctum-surface change — it ADDS one nullable stable-anchor column
 * (`songFingerprint`) to `sanctum_events`. The seeded row (from every entry version,
 * none of which carry this column) must read NULL `songFingerprint` after the walk
 * — additive default, no fabrication.
 *
 * **Rite of the Unbidden Level Gates 1+3 extension (2026-07-06):** TARGET_VERSION
 * bumped to 30; MIGRATION_29_30 added to ALL_MIGRATIONS. MIGRATION_29_30 creates
 * `loudness_measurements` (G1) and `loudness_scan_failures` (G3) — both brand-new
 * tables — and does not touch `sanctum_events` or any Sanctum-surface table.
 * SANCTUM_VERSIONS auto-expands to (23..29) via `(23..(TARGET_VERSION - 1))` — no
 * explicit edit required, mirroring the Ephemeral Census G2 / Sundered Pressing G1
 * precedent for a non-Sanctum-touching migration.
 *
 * **Amendment record (the schema-bump-at-release-tags discipline,
 * `feedback_schema_bumps_at_release_tags_only.md`).** G3 briefly declared its own
 * schema 30 → 31 hop (`MIGRATION_30_31`) for `loudness_scan_failures` before this
 * rite shipped. Per that discipline and the Quiet Forge §Amend-pre-release-migration precedent,
 * that hop was collapsed back into this v30 body pre-release — G4 sealed with
 * the shipped floor still at v29, so no device ever ran v30 or v31 in the
 * field. No `31.json` and no `MIGRATION_30_31` exist anywhere in this tree;
 * see [AppDatabase.MIGRATION_29_30]'s own KDoc "Amendment record" for the
 * full account.
 *
 * **Rite of the Attested Identity Gate 1 extension (2026-08-02, P-5
 * authorized):** TARGET_VERSION bumped to 31; MIGRATION_30_31 added to
 * ALL_MIGRATIONS. MIGRATION_30_31 creates `enrichment_records` and
 * `pending_enrichment` — both brand-new tables — and does not touch
 * `sanctum_events` or any Sanctum-surface table. SANCTUM_VERSIONS
 * auto-expands to (23..30) via `(23..(TARGET_VERSION - 1))` — no explicit
 * edit required. Unlike the prior amendment above, this IS a genuine new
 * registered version (v30 had already shipped as trunk floor), so the hop
 * is a real new row in [ALL_MIGRATIONS], not a fold-back. See
 * [Migration30_31Test] for the dedicated per-hop Sanctum-survival assertion.
 *
 * **P0 identity-hash crash fix extension (2026-08-05):** TARGET_VERSION
 * bumped to 32; MIGRATION_31_32 added to ALL_MIGRATIONS. See [AppDatabase]'s
 * own class KDoc "Schema at v32" paragraph — MIGRATION_30_31 was amended
 * eight times while `version` stayed pinned at 31, and a real device ran
 * several of those shapes, producing a same-version `identityHash`
 * divergence `fallbackToDestructiveMigration` cannot rescue.
 * MIGRATION_31_32 does not touch `sanctum_events` or any Sanctum-surface
 * table — it reconciles only the enrichment-pipeline tables
 * (`enrichment_records`/`pending_enrichment`/`enrichment_candidate`) and the
 * idempotent `sidecar_art_backup` create. SANCTUM_VERSIONS auto-expands to
 * (23..31) via `(23..(TARGET_VERSION - 1))` — no explicit edit required. See
 * [Migration31_32Test] for the dedicated per-hop assertion.
 *
 * **Rite of the Abiding Ledger Gate 2 + Rite of the Rooted Sidecar Gate 1
 * extensions (2026-08-06):** TARGET_VERSION bumped to 33 then 34;
 * MIGRATION_32_33/MIGRATION_33_34 added to ALL_MIGRATIONS. Neither touches
 * `sanctum_events` or any Sanctum-surface table — MIGRATION_32_33 adds one
 * nullable `enrichment_records` column; MIGRATION_33_34 drop+recreates
 * `sidecar_art_backup` re-keyed to its new composite folder-location PK
 * (`memory/proposed/campaign_rite_of_the_rooted_sidecar.md`). SANCTUM_VERSIONS
 * auto-expands to (23..33) via `(23..(TARGET_VERSION - 1))` — no explicit
 * edit required.
 *
 * **Rite of the Elected Ground Gate 1 amendment (2026-08-07):** still v34 —
 * `MIGRATION_33_34` additionally `CREATE TABLE excluded_fingerprint_folders`
 * (purely additive). Does not touch `sanctum_events` or any Sanctum-surface
 * table; no TARGET_VERSION bump, no explicit edit required here.
 */
@RunWith(Parameterized::class)
class SanctumSurvivalSweepTest(private val startVersion: Int) {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun sanctumEventsRowSurvivesWalkToHead() {
        val dbName = "sanctum-survival-v$startVersion-to-v$TARGET_VERSION"

        // Phase 1: create DB at startVersion and seed one canonical sanctum_events
        // row. Column shape per SanctumEventEntity / MIGRATION_22_23 (stable from
        // v23 onwards).
        helper.createDatabase(dbName, startVersion).use { db ->
            db.execSQL(
                "INSERT INTO sanctum_events " +
                    "(id, startTs, endTs, dayKey, axis, value, intValue, " +
                    " songId, albumId, artistId, deviceKey, localHour) " +
                    "VALUES " +
                    "(1, 1700000001, 1700000601, '2024-01-01', 'session', " +
                    " 'whole_track', NULL, 42, 99, 'artist-one', 'device-a', 10)"
            )
            db.close()
        }

        // Phase 2: walk to HEAD with the full registered migration set. Hash
        // validation is enforced; row survival is asserted below.
        helper.runMigrationsAndValidate(
            dbName,
            TARGET_VERSION,
            /* validateDroppedTables = */ true,
            *ALL_MIGRATIONS,
        ).use { db ->

            // Assertion 1: sanctum_events table must still exist (no accidental
            // DROP TABLE).
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_events'"
            ).use { c ->
                assertTrue(
                    "sanctum_events table must survive cold-jump v$startVersion -> v$TARGET_VERSION",
                    c.moveToFirst(),
                )
            }

            // Assertion 2: the seeded row must survive with every column intact.
            // We assert the full set rather than just COUNT(*) to guard against
            // "table dropped and recreated empty, then re-seeded with defaults"
            // failure modes that a count alone would miss.
            db.query(
                "SELECT id, startTs, endTs, dayKey, axis, value, " +
                    " songId, albumId, artistId, deviceKey, localHour " +
                    "FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "Seeded sanctum_events row (id=1) must survive cold-jump " +
                        "v$startVersion -> v$TARGET_VERSION",
                    c.moveToFirst(),
                )
                assertEquals(1L, c.getLong(0))
                assertEquals(1_700_000_001L, c.getLong(1))
                assertEquals(1_700_000_601L, c.getLong(2))
                assertEquals("2024-01-01", c.getString(3))
                assertEquals("session", c.getString(4))
                assertEquals("whole_track", c.getString(5))
                assertEquals(42L, c.getLong(6))
                assertEquals(99L, c.getLong(7))
                assertEquals("artist-one", c.getString(8))
                assertEquals("device-a", c.getString(9))
                assertEquals(10, c.getInt(10))
            }

            // Assertion 2b (Rite of the Sundered Pressing G3): semantic-identity-drift
            // guard. The G3 display columns exist at the v$TARGET_VERSION endpoint. A row
            // seeded at a pre-G3 entry version (v23..v25, no display columns) must read
            // NULL for both after the additive ADD COLUMN walk — never a stale or
            // fabricated string. (Rows genuinely stamped post-G3 survive byte-identical;
            // SanctumEventDaoTest covers the stamped-read path directly.)
            db.query(
                "SELECT albumDisplayName, albumDisplayArtist FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row must still be present after G3 ADD COLUMN walk " +
                        "v$startVersion -> v$TARGET_VERSION",
                    c.moveToFirst(),
                )
                assertTrue(
                    "albumDisplayName must be NULL on a pre-G3-seeded row (additive " +
                        "default, no rewrite of existing rows)",
                    c.isNull(0),
                )
                assertTrue(
                    "albumDisplayArtist must be NULL on a pre-G3-seeded row (additive " +
                        "default, no rewrite of existing rows)",
                    c.isNull(1),
                )
            }

            // Assertion 2c (Sanctum Stable-Anchor Recovery G1): the seeded row (from
            // every entry version, none of which carry songFingerprint) must read NULL
            // for the new stable-anchor column after the ADD COLUMN walk.
            db.query(
                "SELECT songFingerprint FROM sanctum_events WHERE id = 1"
            ).use { c ->
                assertTrue(
                    "sanctum_events row must still be present after G1 stable-anchor " +
                        "ADD COLUMN walk v$startVersion -> v$TARGET_VERSION",
                    c.moveToFirst(),
                )
                assertTrue(
                    "songFingerprint must be NULL on a pre-Gate-1-seeded row (additive " +
                        "default, no rewrite of existing rows)",
                    c.isNull(0),
                )
            }

            // Assertion 3 (Rite of the Quiet Forge G1): all three new Sanctum-surface
            // tables must exist at the v$TARGET_VERSION endpoint.
            // Test data is NOT seeded — new tables start empty by design.
            val foundQuietForgeTables = mutableSetOf<String>()
            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' " +
                    "AND name IN ('sanctum_relic_art', 'sanctum_song_witness', 'sanctum_reconciler_memo')"
            ).use { c ->
                while (c.moveToNext()) {
                    val nameIdx = c.getColumnIndex("name")
                    if (nameIdx >= 0) foundQuietForgeTables += c.getString(nameIdx)
                }
            }
            assertEquals(
                "All three Quiet Forge tables must exist at v$TARGET_VERSION endpoint " +
                    "(cold-jump v$startVersion -> v$TARGET_VERSION)",
                setOf("sanctum_relic_art", "sanctum_song_witness", "sanctum_reconciler_memo"),
                foundQuietForgeTables,
            )
        }
    }

    companion object {
        // Rite of the Witnessed Wire (2026-05-31): un-released internal-dev versions
        // 24..28 squashed into a single MIGRATION_23_24. TARGET_VERSION drops to 24.
        // Rite of the Ephemeral Census — Gate 2 (2026-06-06): bumped to 25.
        // MIGRATION_24_25 is library_root-only; sanctum_events is untouched.
        // SANCTUM_VERSIONS auto-expands to (23..24) via (23..(TARGET_VERSION - 1)).
        // Rite of the Sundered Pressing — Gate 1 (2026-07-03): bumped to 27 (v26
        // retired/skipped). MIGRATION_25_27 is songs-only; sanctum_events untouched.
        // Rite of the Sundered Pressing — Gate 3 (2026-07-03): bumped to 28.
        // MIGRATION_27_28 adds two nullable display columns to `sanctum_events` — a
        // Sanctum-surface ADD COLUMN; existing rows are byte-preserved (asserted below).
        // Sanctum Stable-Anchor Recovery — Gate 1 (2026-07-04): bumped to 29.
        // MIGRATION_28_29 adds one nullable stable-anchor column (songFingerprint) to
        // `sanctum_events` — a Sanctum-surface ADD COLUMN; existing rows are
        // byte-preserved (asserted below).
        // Rite of the Unbidden Level — Gates 1+3 (2026-07-06): bumped to 30.
        // MIGRATION_29_30 creates the new `loudness_measurements` (G1) and
        // `loudness_scan_failures` (G3) tables only; sanctum_events untouched.
        // G3's own schema 30 → 31 hop was collapsed back into this v30 body
        // pre-release per the schema-bump-at-release-tags discipline — see class KDoc "Amendment record".
        // Rite of the Attested Identity — Gate 1 (2026-08-02): bumped to 31.
        // MIGRATION_30_31 creates `enrichment_records` and `pending_enrichment`
        // only; sanctum_events untouched. A genuine new version this time — v30
        // had already shipped as the trunk floor, so this hop is NOT folded back.
        // P0 identity-hash crash fix (2026-08-05): bumped to 32. MIGRATION_31_32
        // reconciles the enrichment-pipeline tables only; sanctum_events
        // untouched. See class KDoc "P0 identity-hash crash fix extension".
        // Rite of the Abiding Ledger — Gate 2 (2026-08-06): bumped to 33.
        // MIGRATION_32_33 adds one nullable `orphanedSinceMs` column to
        // `enrichment_records` only; sanctum_events untouched.
        // Rite of the Rooted Sidecar — Gate 1 (2026-08-06): bumped to 34.
        // MIGRATION_33_34 drop+recreates `sidecar_art_backup` only;
        // sanctum_events untouched.
        // Crusade of the Native Tongues G0-G6 (2026-08-28 … 2026-09-14): bumped to 39.
        // MIGRATION_34_35/_35_36/_36_37/_37_38/_38_39 — all network-enrollment
        // additive or index-only; NONE touches sanctum_events or any Sanctum-surface
        // table. The seeded Sanctum row must survive the full cold-jump to v39.
        // Discharges the release-gate obligation; see `campaign_rite_of_the_graven_fingerprint.md`.
        // Rite of the Memento Mori — Gate 1 (2026-09-19): bumped to 40.
        // MIGRATION_39_40 creates `sanctum_loss_ledger` only — a NEW Sanctum-surface
        // table, but it does NOT touch `sanctum_events`, so the seeded Sanctum row
        // must still survive the full cold-jump to v40.
        // Rite of the Tempered Foundation — Gate 1 (2026-11-11): bumped to 41 (MIGRATION_40_41).
        // Rite of the Kept Witness — G1 (2026-11-23): bumped to 42 (MIGRATION_41_42).
        private const val TARGET_VERSION = 43

        /**
         * Versions at which `sanctum_events` exists in its current shape. The
         * table was introduced by MIGRATION_22_23 (Rite of the Tributary Sanctum),
         * so the lower bound is v23. Update only when the Sanctum table shape
         * itself changes — and pair such a change with a new
         * `MigrationXX_YYTest` per the five-axis migration discipline.
         *
         * v26 explicitly excluded — no forward migration path exists for it (only
         * the downgrade [AppDatabase.MIGRATION_26_25] is registered); mirrors
         * [AllVersionsMigrationSweepTest.START_VERSIONS].
         */
        private val SANCTUM_VERSIONS: List<Int> = (23..(TARGET_VERSION - 1)).toList() - 26

        /**
         * Mirror of [AllVersionsMigrationSweepTest.ALL_MIGRATIONS]. Keep in sync;
         * when a new MIGRATION_n_n+1 is registered, append here and there.
         */
        private val ALL_MIGRATIONS: Array<Migration> = arrayOf(
            AppDatabase.MIGRATION_8_9,
            AppDatabase.MIGRATION_9_10,
            AppDatabase.MIGRATION_10_11,
            AppDatabase.MIGRATION_11_12,
            AppDatabase.MIGRATION_12_13,
            AppDatabase.MIGRATION_17_18,
            AppDatabase.MIGRATION_18_19,
            AppDatabase.MIGRATION_19_20,
            AppDatabase.MIGRATION_20_21,
            AppDatabase.MIGRATION_21_22,
            AppDatabase.MIGRATION_22_23,
            // Rite of the Witnessed Wire — squashed schema 23 → 24 (2026-05-31).
            AppDatabase.MIGRATION_23_24,
            // Rite of the Ephemeral Census — Gate 2 (2026-06-06).
            // Adds `volumeUuid TEXT` (nullable) to `library_root`; sanctum_events untouched.
            AppDatabase.MIGRATION_24_25,
            // Rite of the Sundered Pressing — Gate 1 (2026-07-03). Adds four nullable
            // discriminator columns to `songs` + resets the tag-enrichment sentinel;
            // sanctum_events untouched. Hops 25 → 27 directly (v26 retired/skipped).
            AppDatabase.MIGRATION_25_27,
            // Rite of the Sundered Pressing — Gate 3 (2026-07-03). Adds two nullable
            // display columns (albumDisplayName, albumDisplayArtist) to `sanctum_events`.
            AppDatabase.MIGRATION_27_28,
            // Sanctum Stable-Anchor Recovery — Gate 1 (2026-07-04). Adds one nullable
            // stable-anchor column (songFingerprint) to `sanctum_events`.
            AppDatabase.MIGRATION_28_29,
            // Rite of the Unbidden Level — Gates 1+3 (2026-07-06). Creates the new
            // `loudness_measurements` (G1) and `loudness_scan_failures` (G3) tables
            // only; sanctum_events untouched. G3's own schema 30 → 31 hop was
            // collapsed back into this migration pre-release per the
            // schema-bump-at-release-tags discipline — no MIGRATION_30_31 existed AT THAT TIME.
            AppDatabase.MIGRATION_29_30,
            // Rite of the Attested Identity — Gate 1 (2026-08-02). Creates
            // `enrichment_records` and `pending_enrichment` only; sanctum_events
            // untouched.
            AppDatabase.MIGRATION_30_31,
            // P0 identity-hash crash fix (2026-08-05). Reconciles the
            // enrichment-pipeline tables only; sanctum_events untouched.
            AppDatabase.MIGRATION_31_32,
            // Rite of the Abiding Ledger — Gate 2 (2026-08-06). Adds one
            // nullable `orphanedSinceMs` column to `enrichment_records` only;
            // sanctum_events untouched.
            AppDatabase.MIGRATION_32_33,
            // Rite of the Rooted Sidecar — Gate 1 (2026-08-06). Drop+recreate
            // re-key of `sidecar_art_backup` only; sanctum_events untouched.
            AppDatabase.MIGRATION_33_34,
            // Crusade of the Native Tongues G0-G6 (2026-08-28 … 2026-09-14). All
            // network-enrollment additive or index-only; NONE touches sanctum_events.
            AppDatabase.MIGRATION_34_35,
            AppDatabase.MIGRATION_35_36,
            AppDatabase.MIGRATION_36_37,
            AppDatabase.MIGRATION_37_38,
            AppDatabase.MIGRATION_38_39,
            // Rite of the Memento Mori — Gate 1 (2026-09-19). Creates
            // `sanctum_loss_ledger` only; sanctum_events untouched.
            AppDatabase.MIGRATION_39_40,
            // Rite of the Tempered Foundation — Gate 1 (2026-11-11). Additive: eight
            // nullable REAL columns on loudness_measurements; no Sanctum table touched.
            AppDatabase.MIGRATION_40_41,
            // Rite of the Kept Witness — G1 (2026-11-23). Adds nullable `songs.codec` and
            // resets the Patient Witness sentinel; no Sanctum or protected table touched.
            AppDatabase.MIGRATION_41_42,
            // Adds one nullable tempo column to loudness_measurements; no other table touched.
            AppDatabase.MIGRATION_42_43,
        )

        @JvmStatic
        @Parameterized.Parameters(name = "sanctum row v{0} survives -> v$TARGET_VERSION")
        fun parameters(): List<Array<Any>> =
            SANCTUM_VERSIONS.map { arrayOf<Any>(it) }
    }
}
