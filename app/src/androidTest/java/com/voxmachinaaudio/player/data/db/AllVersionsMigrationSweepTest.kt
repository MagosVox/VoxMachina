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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

/**
 * Cold-jump migration sweep — release gate for the AppDatabase schema chain.
 *
 * For every live entry version a deployed device could be sitting on, this test
 * creates a database at that version and walks the full registered migration chain
 * to HEAD ([TARGET_VERSION]), invoking `runMigrationsAndValidate` so Room asserts
 * the post-migration schema hash matches the exported `app/schemas/.../HEAD.json`.
 *
 * **Why this exists (load-bearing for the Sanctum):** the developer device walks
 * single-step migrations only — N → N+1 — and never personally executes a multi-step
 * cold jump like v17 → v25. A bug in any intermediate migration's identity hash will
 * not surface on the developer device, but WILL crash for any user upgrading across
 * the gap. `fallbackToDestructiveMigration(dropAllTables = true)` is configured on
 * AppDatabase; a registered-migration failure crashes loud (data survives), but a
 * gap in the registration chain falls through to the destructive switch — which
 * would silently nuke `sanctum_events` (the listener's lifetime history,
 * unrebuildable). This sweep is the only structural defense against that path.
 *
 * **Scope ([START_VERSIONS]):** v17..v38 (excluding v26) — every version with an
 * unbroken registered-migration chain to HEAD (currently v40). Versions 8..16 are intentionally excluded:
 * - v13→v14, v14→v15, v15→v16, v16→v17 have NO registered scripts (Regent-
 *   authorized destructive per [AppDatabase] builder KDoc, Census G1/G6 +
 *   Loosened Collation G1/G2). A device on those versions falls through to
 *   destructive fallback by design.
 * - v8..v13 chain together via MIGRATION_8_9..MIGRATION_12_13 but dead-end at
 *   v13 → no path to HEAD without crossing the destructive gap.
 *
 * **v26 explicitly excluded (Rite of the Sundered Pressing — Gate 1, 2026-07-03):**
 * v26 was a never-shipped experimental dev-only schema, reachable only via a since-
 * reverted dev build. Only [AppDatabase.MIGRATION_26_25] (a DOWNGRADE) is registered
 * for it — there is no forward `MIGRATION_26_27`. A naive `(17..(TARGET_VERSION-1))`
 * range would include entry-version 26 in this sweep and fail (no forward path
 * exists, by design — a real device on v26 downgrades to v25 first via
 * [AppDatabase.MIGRATION_26_25], THEN walks forward from v25). [START_VERSIONS]
 * therefore excludes 26 explicitly rather than deriving purely from a range.
 *
 * **Companion test:** [SanctumSurvivalSweepTest] proves the same paths preserve
 * `sanctum_events` row data, for the entry versions where the table exists (v23+).
 *
 * **Sanctum Stable-Anchor Recovery Gate 1 extension (2026-07-04):** TARGET_VERSION
 * bumped to 29; MIGRATION_28_29 added to ALL_MIGRATIONS. MIGRATION_28_29 adds one
 * nullable stable-anchor column (`songFingerprint`) to `sanctum_events`.
 *
 * **Rite of the Unbidden Level Gates 1+3 extension (2026-07-06):** TARGET_VERSION
 * bumped to 30; MIGRATION_29_30 added to ALL_MIGRATIONS. MIGRATION_29_30 creates
 * TWO new tables, `loudness_measurements` (G1, the per-file EBU R128 measurement
 * cache) and `loudness_scan_failures` (G3, the retry-parking ledger, campaign
 * §6.6/INV-17) — purely additive CREATE TABLE (+ one CREATE INDEX for
 * `loudness_measurements`), no existing table touched.
 *
 * **Amendment record (the schema-bump-at-release-tags discipline,
 * `feedback_schema_bumps_at_release_tags_only.md`).** G3 briefly declared its own
 * schema 30 → 31 hop (`MIGRATION_30_31`) for `loudness_scan_failures` before this
 * rite shipped. Per that discipline ("schema versions bump at RELEASE TAGS, not at
 * internal-dev commits") and the Quiet Forge §Amend-pre-release-migration
 * precedent, that hop was collapsed back into this v30 body pre-release — G4
 * sealed with the shipped floor still at v29, so no device ever ran v30 or
 * v31 in the field. No `31.json` and no `MIGRATION_30_31` exist anywhere in
 * this tree; see [AppDatabase.MIGRATION_29_30]'s own KDoc "Amendment record"
 * for the full account.
 *
 * **Rite of the Abiding Ledger Gate 2 extension (2026-08-06):** TARGET_VERSION
 * bumped to 33; MIGRATION_32_33 added to ALL_MIGRATIONS. Purely additive:
 * adds one nullable `orphanedSinceMs INTEGER` column to `enrichment_records`
 * (the orphan-onset clock [EnrichmentAnchorReconciler]'s time-based eviction
 * lifecycle needs) — no existing table shape otherwise touched, no
 * Sanctum-surface change.
 *
 * **Rite of the Rooted Sidecar Gate 1 extension (2026-08-06):** TARGET_VERSION
 * bumped to 34; MIGRATION_33_34 added to ALL_MIGRATIONS. Drop+recreate
 * re-key of `sidecar_art_backup` from the volatile `songId` PK to the
 * composite `(treeAuthority, parentDocId, backupFileName)` folder-location
 * PK — `memory/proposed/campaign_rite_of_the_rooted_sidecar.md`
 * §3/§4 G1. Regent-authorized: no data carried forward (drop+recreate, same
 * shape as [AppDatabase.MIGRATION_18_19]'s own reshape of
 * `filesystem_dir_cache`) — the enrichment feature has never left
 * default-DENY consent in the field, so no field sidecar backups exist to
 * lose. No Sanctum-surface change.
 *
 * **Rite of the Elected Ground Gate 1 amendment (2026-08-07):** still v34 —
 * `MIGRATION_33_34`'s still-pending body (never compiled into a build that
 * reached a device) is amended in place to also `CREATE TABLE
 * excluded_fingerprint_folders` (fingerprint-scope exclusion set, purely
 * additive, EG-INV-1/2). No Sanctum-surface change; no TARGET_VERSION bump.
 *
 * **Rite of the Marked Pressing Gate 1 SECOND amendment (2026-07-07):**
 * MIGRATION_29_30 is amended AGAIN, still pending, still v30 — no
 * `MIGRATION_30_31`, no new schema version. This amendment adds two nullable
 * `songs` columns (`albumBarcode`, `recordLabel`) and resets the tag-enrichment
 * staleness sentinel for every existing `songs` row.
 * [walksRegisteredChainToHeadAndValidatesSchema] gains a post-migrate
 * column-presence assertion for both new columns — the "existing pending-hop
 * test gains the column assertions, no new test version-pair" discipline the
 * campaign requires.
 *
 * **Rite of the Attested Identity Gate 1 extension (2026-08-02, P-5
 * authorized "additive schema migration, standard rules"):** TARGET_VERSION
 * bumped to 31; MIGRATION_30_31 added to ALL_MIGRATIONS. Unlike the prior
 * three amendments above (which all amended the still-pending v30 body per
 * the schema-bump-at-release-tags discipline), this IS a genuine new registered version — v30 had already
 * shipped as the trunk floor before this gate landed, so the hop cannot be
 * folded back. MIGRATION_30_31 creates TWO new tables, `enrichment_records`
 * (G1, applied overlay + complete original-tag backup) and
 * `pending_enrichment` (G1, work-queue rows) — purely additive CREATE TABLE
 * (+ their declared indices), no existing table touched, no Sanctum-surface
 * change. See [Migration30_31Test] for the dedicated per-hop Sanctum-survival
 * assertion the P-5 authorization mandates.
 *
 * **P0 identity-hash crash fix extension (2026-08-05):** TARGET_VERSION
 * bumped to 32; MIGRATION_31_32 added to ALL_MIGRATIONS. See [AppDatabase]'s
 * own class KDoc "Schema at v32" paragraph and [AppDatabase.MIGRATION_31_32]'s
 * own KDoc — MIGRATION_30_31 was amended eight times while `version` stayed
 * pinned at 31, and a real device ran several of those shapes, producing a
 * same-version `identityHash` divergence `fallbackToDestructiveMigration`
 * cannot rescue. MIGRATION_31_32 reconciles any of those eight shapes to the
 * final one; entry versions v17..v30 now all walk through the frozen
 * MIGRATION_30_31 body plus the new MIGRATION_31_32 reconciliation to reach
 * v32. See [Migration31_32Test] for the dedicated per-hop assertion,
 * including the intermediate-shape defensiveness case this cold-jump sweep
 * cannot itself construct (it only ever creates the CURRENT tree's v31 shape
 * via MIGRATION_30_31, never a stale one).
 *
 * **Rite of the Fuller Witness Gate 2 amendment (2026-08-08):** still v34 —
 * `MIGRATION_33_34`'s still-pending body is amended in place to also add
 * four nullable harvest columns (`pending_enrichment.fetchedGenre`/
 * `.fetchedIsrc`/`.fetchedComposer`, `songs.isrc`) via
 * [AppDatabase]'s own `addFullerWitnessHarvestSchema`. No Sanctum-surface
 * change; no TARGET_VERSION bump.
 *
 * **Rite of the Memento Mori Gate 1 extension (2026-09-19):** TARGET_VERSION
 * bumped to 40; MIGRATION_39_40 added to ALL_MIGRATIONS. Purely additive:
 * creates `sanctum_loss_ledger` (the append-only monotonic loss ledger) — no
 * existing table touched, no Sanctum-surface archive co-bump at G1 (the table is
 * not carried in the envelope until Memento Mori G4). A genuine new registered
 * version: v39 shipped, authored under explicit Regent authorization. Entry
 * version 39 now walks 39 -> 40. See [Migration39_40Test] for the dedicated
 * per-hop Sanctum-survival assertion.
 *
 * **Execution discipline (Regent ruling 2026-05-30):** this test MUST run green on
 * emulator/device before any tag that bumps the AppDatabase schema. CI does not run
 * androidTest automatically; the human gate is "the sweep is green" not "the file
 * exists." See [AppDatabase.Companion.getInstance] builder KDoc.
 */
@RunWith(Parameterized::class)
class AllVersionsMigrationSweepTest(private val startVersion: Int) {

    @get:Rule
    val helper: MigrationTestHelper = MigrationTestHelper(
        InstrumentationRegistry.getInstrumentation(),
        AppDatabase::class.java,
    )

    @Test
    fun walksRegisteredChainToHeadAndValidatesSchema() {
        val dbName = "migration-sweep-v$startVersion-to-v$TARGET_VERSION"

        // Phase 1: create an empty database at the legacy entry version. No row
        // seeding — schema-identity-hash validation is the load-bearing assertion;
        // row-survival assertions live in SanctumSurvivalSweepTest.
        helper.createDatabase(dbName, startVersion).close()

        // Phase 2: walk the registered chain to HEAD with hash validation against
        // app/schemas/.../$TARGET_VERSION.json. Room picks the needed migrations
        // from ALL_MIGRATIONS by source-version; passing the full set is harmless.
        // A schema-hash mismatch on ANY step throws IllegalStateException here,
        // failing this test row — which is the entire point.
        helper.runMigrationsAndValidate(
            dbName,
            TARGET_VERSION,
            /* validateDroppedTables = */ true,
            *ALL_MIGRATIONS,
        ).use { db ->
            // Rite of the Marked Pressing — Gate 1 (2026-07-07). Amended-pending-hop
            // column assertion: every cold-jump entry version must land at HEAD with
            // both new `songs` columns present, per the "existing pending-hop test
            // gains the column assertions, no new test version-pair" discipline.
            val songsColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(songs)").use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameIdx >= 0) songsColumns += c.getString(nameIdx)
                }
            }
            org.junit.Assert.assertTrue(
                "songs must have albumBarcode column after cold jump v$startVersion -> v$TARGET_VERSION",
                "albumBarcode" in songsColumns,
            )
            org.junit.Assert.assertTrue(
                "songs must have recordLabel column after cold jump v$startVersion -> v$TARGET_VERSION",
                "recordLabel" in songsColumns,
            )

            // Rite of the Rooted Sidecar — Gate 1 (2026-08-06). Every cold-jump
            // entry version must land at HEAD with `sidecar_art_backup` shaped
            // by its NEW composite folder-location PK, never the old `songId`
            // PK — a stale shape here would mean some entry version's chain
            // still routes through the retired MIGRATION_30_31/31_32 sidecar
            // shape without ever reaching MIGRATION_33_34's drop+recreate.
            val sidecarColumns = mutableSetOf<String>()
            var sidecarHasSongIdColumn = false
            db.query("PRAGMA table_info(sidecar_art_backup)").use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameIdx >= 0) {
                        val name = c.getString(nameIdx)
                        sidecarColumns += name
                        if (name == "songId") sidecarHasSongIdColumn = true
                    }
                }
            }
            org.junit.Assert.assertTrue(
                "sidecar_art_backup must have treeAuthority after cold jump v$startVersion -> v$TARGET_VERSION",
                "treeAuthority" in sidecarColumns,
            )
            org.junit.Assert.assertTrue(
                "sidecar_art_backup must have parentDocId after cold jump v$startVersion -> v$TARGET_VERSION",
                "parentDocId" in sidecarColumns,
            )
            org.junit.Assert.assertFalse(
                "sidecar_art_backup must NOT retain the old songId column after cold jump v$startVersion -> v$TARGET_VERSION",
                sidecarHasSongIdColumn,
            )

            // Rite of the Fuller Witness — Gate 2 ("Harvest substrate",
            // 2026-08-08). Every cold-jump entry version must land at HEAD
            // with the four new harvest columns present — the "existing
            // pending-hop test gains the column assertions, no new test
            // version-pair" discipline (class KDoc).
            val pendingEnrichmentColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(pending_enrichment)").use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameIdx >= 0) pendingEnrichmentColumns += c.getString(nameIdx)
                }
            }
            org.junit.Assert.assertTrue(
                "pending_enrichment must have fetchedGenre column after cold jump v$startVersion -> v$TARGET_VERSION",
                "fetchedGenre" in pendingEnrichmentColumns,
            )
            org.junit.Assert.assertTrue(
                "pending_enrichment must have fetchedIsrc column after cold jump v$startVersion -> v$TARGET_VERSION",
                "fetchedIsrc" in pendingEnrichmentColumns,
            )
            org.junit.Assert.assertTrue(
                "pending_enrichment must have fetchedComposer column after cold jump v$startVersion -> v$TARGET_VERSION",
                "fetchedComposer" in pendingEnrichmentColumns,
            )

            val songsColumnsFullerWitness = mutableSetOf<String>()
            db.query("PRAGMA table_info(songs)").use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) {
                    if (nameIdx >= 0) songsColumnsFullerWitness += c.getString(nameIdx)
                }
            }
            org.junit.Assert.assertTrue(
                "songs must have isrc column after cold jump v$startVersion -> v$TARGET_VERSION",
                "isrc" in songsColumnsFullerWitness,
            )

            // Rite of the Trued Obverse — Gate 2 amendment (2026-08-22): still v34 —
            // MIGRATION_33_34's still-pending body is amended in place to also add
            // THREE nullable `songs` columns (embeddedArtPathBack, apicOffsetBack,
            // apicSizeBack) via addTruedObverseBackArtSchema. Same "existing
            // pending-hop test gains the column assertions" discipline.
            org.junit.Assert.assertTrue(
                "songs must have embeddedArtPathBack column after cold jump v$startVersion -> v$TARGET_VERSION",
                "embeddedArtPathBack" in songsColumnsFullerWitness,
            )
            org.junit.Assert.assertTrue(
                "songs must have apicOffsetBack column after cold jump v$startVersion -> v$TARGET_VERSION",
                "apicOffsetBack" in songsColumnsFullerWitness,
            )
            org.junit.Assert.assertTrue(
                "songs must have apicSizeBack column after cold jump v$startVersion -> v$TARGET_VERSION",
                "apicSizeBack" in songsColumnsFullerWitness,
            )

            // Rite of the Memento Mori — Gate 1 (2026-09-19). Every cold-jump entry
            // version must land at HEAD with `sanctum_loss_ledger` present (created
            // by MIGRATION_39_40). The hash validation above already enforces its
            // exact shape against 40.json; this is an explicit presence guard so a
            // future chain break that skips MIGRATION_39_40 fails loudly here.
            val loudnessColumns = mutableSetOf<String>()
            db.query("PRAGMA table_info(loudness_measurements)").use { c ->
                val nameIdx = c.getColumnIndex("name")
                while (c.moveToNext()) loudnessColumns += c.getString(nameIdx)
            }
            org.junit.Assert.assertTrue(
                "the tempo column must exist after cold jump v$startVersion -> v$TARGET_VERSION",
                "tempoGrid" in loudnessColumns,
            )

            db.query(
                "SELECT name FROM sqlite_master WHERE type='table' AND name='sanctum_loss_ledger'"
            ).use { c ->
                org.junit.Assert.assertTrue(
                    "sanctum_loss_ledger must exist after cold jump v$startVersion -> v$TARGET_VERSION",
                    c.moveToFirst(),
                )
            }
        }
    }

    companion object {
        // Rite of the Witnessed Wire (2026-05-31): the un-released internal-dev schema
        // versions 24..28 squashed into a single MIGRATION_23_24. TARGET_VERSION drops
        // back to 24 — the next user-facing schema bump from the last released schema
        // (v23 / versionCode 58 / 1.4a @ 53e08f841).
        // Rite of the Ephemeral Census — Gate 2 (2026-06-06): bumped to 25.
        // MIGRATION_24_25 adds `volumeUuid TEXT` (nullable) to `library_root`.
        // Rite of the Sundered Pressing — Gate 1 (2026-07-03): bumped to 27 (v26
        // retired/skipped — see class KDoc v26 note). MIGRATION_25_27 adds four
        // nullable discriminator columns to `songs` + resets the tag-enrichment
        // staleness sentinel.
        // Rite of the Sundered Pressing — Gate 3 (2026-07-03): bumped to 28.
        // MIGRATION_27_28 adds two nullable display columns (albumDisplayName,
        // albumDisplayArtist) to `sanctum_events`.
        // Sanctum Stable-Anchor Recovery — Gate 1 (2026-07-04): bumped to 29.
        // MIGRATION_28_29 adds one nullable stable-anchor column (songFingerprint)
        // to `sanctum_events`.
        // Rite of the Unbidden Level — Gates 1+3 (2026-07-06): bumped to 30.
        // MIGRATION_29_30 creates the new `loudness_measurements` (G1) and
        // `loudness_scan_failures` (G3) tables (no existing table touched).
        // G3's own schema 30 → 31 hop was collapsed back into this v30 body
        // pre-release per the schema-bump-at-release-tags discipline — see class KDoc "Amendment record".
        // Rite of the Marked Pressing — Gate 1 (2026-07-07): SECOND amendment
        // of the still-pending MIGRATION_29_30 body — TARGET_VERSION stays 30.
        // Adds two nullable `songs` columns (albumBarcode, recordLabel) + resets
        // the tag-enrichment staleness sentinel. See class KDoc "SECOND amendment".
        // Rite of the Attested Identity — Gate 1 (2026-08-02): bumped to 31.
        // MIGRATION_30_31 creates `enrichment_records` and `pending_enrichment`
        // (no existing table touched). See class KDoc "Gate 1 extension".
        // P0 identity-hash crash fix (2026-08-05): bumped to 32. MIGRATION_31_32
        // reconciles every MIGRATION_30_31 amendment shape to the final one.
        // See class KDoc "P0 identity-hash crash fix extension".
        // Rite of the Abiding Ledger — Gate 2 (2026-08-06): bumped to 33.
        // MIGRATION_32_33 adds one nullable `orphanedSinceMs` column to
        // `enrichment_records` (no existing table shape otherwise touched).
        // See class KDoc "Gate 2 extension".
        // Rite of the Rooted Sidecar — Gate 1 (2026-08-06): bumped to 34.
        // MIGRATION_33_34 drop+recreates `sidecar_art_backup` re-keyed to
        // the composite (treeAuthority, parentDocId, backupFileName)
        // folder-location PK. See class KDoc "Gate 1 extension".
        // Crusade of the Native Tongues G0-G6 (2026-08-28 … 2026-09-14): bumped to 39.
        // MIGRATION_34_35 (Opened Gate G0: enrolled_server + server_endpoint_dossier),
        // _35_36 (First Tongue: 3 ADD COLUMN), _36_37 (Second Tongue G2: tls_pin),
        // _37_38 (Abiding Name G3: network_track_witness + abandoned_server_identity
        // + enrolled_server ADD COLUMN), _38_39 (Shed Vestige drop of the vestigial
        // hostAuthority index + Graven Fingerprint add of the (lane, serverFingerprint)
        // index). This bump discharges the long-carried release-gate obligation:
        // the whole v34→v39 chain is now on-device hash-validated against its
        // exported schemas. See `campaign_rite_of_the_graven_fingerprint.md`.
        // Rite of the Memento Mori — Gate 1 (2026-09-19): bumped to 40.
        // MIGRATION_39_40 creates `sanctum_loss_ledger` (no existing table
        // touched). See class KDoc "Gate 1 extension".
        // Rite of the Tempered Foundation — Gate 1 (2026-11-11): bumped to 41 (MIGRATION_40_41).
        // Rite of the Kept Witness — G1 (2026-11-23): bumped to 42 (MIGRATION_41_42).
        private const val TARGET_VERSION = 43

        /**
         * Entry versions with an unbroken registered-migration chain to
         * [TARGET_VERSION]. See class KDoc for why v8..v16 are excluded and why v26
         * is excluded despite falling inside the naive range.
         */
        private val START_VERSIONS: List<Int> = (17..(TARGET_VERSION - 1)).toList() - 26

        /**
         * Every registered migration on [AppDatabase], in the order declared by
         * `addMigrations(...)` in [AppDatabase.Companion.getInstance]. When a new
         * MIGRATION_n_n+1 is registered, append it here AND bump [TARGET_VERSION]
         * — both pre-release-gate axes per [AppDatabase] builder KDoc.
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
            // Single user-facing migration body absorbing the un-released
            // intermediate dev versions (Patient Witness / Wider Witness /
            // Rediscovery Augury G1+G5 / Knowing Auguries G1).
            AppDatabase.MIGRATION_23_24,
            // Rite of the Ephemeral Census — Gate 2 (2026-06-06).
            // Adds `volumeUuid TEXT` (nullable) to `library_root`.
            AppDatabase.MIGRATION_24_25,
            // Rite of the Sundered Pressing — Gate 1 (2026-07-03). Adds four nullable
            // discriminator columns to `songs` + resets the tag-enrichment sentinel.
            // Hops 25 → 27 directly (v26 retired/skipped).
            AppDatabase.MIGRATION_25_27,
            // Rite of the Sundered Pressing — Gate 3 (2026-07-03). Adds two nullable
            // display columns (albumDisplayName, albumDisplayArtist) to `sanctum_events`.
            AppDatabase.MIGRATION_27_28,
            // Sanctum Stable-Anchor Recovery — Gate 1 (2026-07-04). Adds one nullable
            // stable-anchor column (songFingerprint) to `sanctum_events`.
            AppDatabase.MIGRATION_28_29,
            // Rite of the Unbidden Level — Gates 1+3 (2026-07-06); AMENDED by Rite of
            // the Marked Pressing — Gate 1 (2026-07-07). Creates the new
            // `loudness_measurements` (G1) and `loudness_scan_failures` (G3) tables,
            // AND now also adds two nullable `songs` columns (albumBarcode,
            // recordLabel) + resets the tag-enrichment staleness sentinel. G3's own
            // schema 30 → 31 hop was collapsed back into this migration pre-release
            // per the schema-bump-at-release-tags discipline — no MIGRATION_30_31 existed AT THAT TIME.
            AppDatabase.MIGRATION_29_30,
            // Rite of the Attested Identity — Gate 1 (2026-08-02). Creates
            // `enrichment_records` and `pending_enrichment` (no existing table
            // touched). A genuine new version — v30 had already shipped as the
            // trunk floor, so this hop is NOT folded back per the schema-bump-at-release-tags discipline.
            AppDatabase.MIGRATION_30_31,
            // P0 identity-hash crash fix (2026-08-05). Reconciles any of
            // MIGRATION_30_31's eight in-place amendment shapes to the final
            // v31/v32 shape — see class KDoc "P0 identity-hash crash fix
            // extension".
            AppDatabase.MIGRATION_31_32,
            // Rite of the Abiding Ledger — Gate 2 (2026-08-06). Adds one
            // nullable `orphanedSinceMs` column to `enrichment_records` (no
            // existing table shape otherwise touched).
            AppDatabase.MIGRATION_32_33,
            // Rite of the Rooted Sidecar — Gate 1 (2026-08-06). Drop+recreate
            // re-key of `sidecar_art_backup` to the composite
            // (treeAuthority, parentDocId, backupFileName) folder-location PK.
            AppDatabase.MIGRATION_33_34,
            // Rite of the Opened Gate — Native Tongues G0 (2026-08-28). Additive:
            // creates `enrolled_server` + `server_endpoint_dossier`.
            AppDatabase.MIGRATION_34_35,
            // Rite of the First Tongue — Gate C (2026-08-28). Additive: three ADD COLUMN.
            AppDatabase.MIGRATION_35_36,
            // Rite of the Second Tongue — Native Tongues G2 (2026-08-29). Additive:
            // creates `tls_pin`.
            AppDatabase.MIGRATION_36_37,
            // Rite of the Abiding Name — Native Tongues G3 (2026-08-30 … 08-31).
            // Additive: creates `network_track_witness`, adds a nullable column on
            // `enrolled_server` (D4), and (amended in place) creates
            // `abandoned_server_identity` (Gate C Leg 4 dead-letter table).
            AppDatabase.MIGRATION_37_38,
            // Rite of the Shed Vestige (drop vestigial hostAuthority index) +
            // Rite of the Graven Fingerprint (add the (lane, serverFingerprint)
            // index) — 2026-09-14, both index-only, ruled BY NAME by the Regent.
            AppDatabase.MIGRATION_38_39,
            // Rite of the Memento Mori — Gate 1 (2026-09-19). Additive: creates
            // `sanctum_loss_ledger` (the append-only monotonic loss ledger). No
            // Sanctum-surface archive co-bump at G1 (carried at G4).
            AppDatabase.MIGRATION_39_40,
            // Rite of the Tempered Foundation — Gate 1 (2026-11-11). Additive: eight
            // nullable REAL columns on loudness_measurements; no Sanctum table touched.
            AppDatabase.MIGRATION_40_41,
            // Rite of the Kept Witness — G1 (2026-11-23). Adds nullable `songs.codec` and
            // resets the Patient Witness sentinel; no Sanctum or protected table touched.
            AppDatabase.MIGRATION_41_42,
            // Adds the nullable tempo column to loudness_measurements; no other table touched.
            AppDatabase.MIGRATION_42_43,
        )

        @JvmStatic
        @Parameterized.Parameters(name = "v{0} -> v$TARGET_VERSION")
        fun parameters(): List<Array<Any>> =
            START_VERSIONS.map { arrayOf<Any>(it) }
    }
}
