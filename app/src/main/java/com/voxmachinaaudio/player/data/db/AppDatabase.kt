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

import android.content.Context
import androidx.annotation.VisibleForTesting
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase
import androidx.room.migration.Migration
import androidx.sqlite.db.SupportSQLiteDatabase
import com.voxmachinaaudio.player.data.db.sanctum.SanctumArchiveDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumLossLedgerEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumReconcilerMemoDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumReconcilerMemoEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumRelicArtEntity
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessDao
import com.voxmachinaaudio.player.data.db.sanctum.SanctumSongWitnessEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsAdmissionCandidateDao
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateDao
import com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsCandidateEntity
import com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentDao
import com.voxmachinaaudio.player.data.enrichment.discogs.PendingDiscogsEnrichmentEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementDao
import com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity
import com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao
import com.voxmachinaaudio.player.data.rediscovery.db.RediscoveryDao
import com.voxmachinaaudio.player.data.rediscovery.db.RediscoveryDebugDao
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfAppearanceEntity
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfMaterializationEntity
import com.voxmachinaaudio.player.data.rediscovery.db.ShelfMaterializationTraceEntity

/**
 * Room database for library cache. Android-edge (Charter §I.6).
 *
 * Library cache source of truth is MediaStore; most schema bumps can tolerate
 * destructive migration (cache rebuilds on next sync()). Where a migration
 * script is provided (e.g. MIGRATION_8_9 creates `filesystem_dir_cache`;
 * MIGRATION_22_23 performs the Sanctum table-set swap from the seven counter
 * tables to `sanctum_events` while leaving the library cache untouched), it is
 * wired via addMigrations() and takes precedence. Future bumps backed purely by
 * MediaStore-derived data may omit a script and rely on destructive migration,
 * but fallbackToDestructiveMigration() must be explicitly set in the builder if
 * that path is taken.
 */
@Database(
    entities = [
        SongEntity::class,
        ScanDirCacheEntity::class,
        LogicalSongEntity::class,
        SongLogicalMembershipEntity::class,
        SongSplitOverrideEntity::class,
        UserDedupOverrideEntity::class,
        LibraryRootEntity::class,
        // Sanctum Anamnesium event-log spine.
        // Replaces the seven denormalized counter tables dropped by MIGRATION_22_23
        // (engine_counters, dac_bindings, playback_intervals, daily_audible_marker,
        // track/album/artist_play_counts). MIGRATION_22_23 below performs the
        // table-set swap; library cache tables above are untouched.
        SanctumEventEntity::class,
        // Three Rediscovery tables for the materialization persistence substrate,
        // created as part of MIGRATION_23_24:
        //   shelf_materializations (daily/chunk materialized card snapshots),
        //   shelf_appearances (fatigue-decay ledger),
        //   shelf_materialization_trace (debug-only scoring trace; written only in
        //   debug builds — see RediscoveryDebugDao).
        // The CREATE statements are purely additive; sanctum_events and all library-cache
        // tables are UNTOUCHED by their introduction.
        ShelfMaterializationEntity::class,
        ShelfAppearanceEntity::class,
        ShelfMaterializationTraceEntity::class,
        // Three Sanctum-surface tables:
        //   sanctum_relic_art     — Tier-1 BLOB snapshot for cornerstone relics.
        //   sanctum_song_witness  — per-fingerprint denorm snapshot (keyed by fingerprint,
        //                           NOT by songId; survives MediaStore reassignment).
        //   sanctum_reconciler_memo — intermediate loss-watch state managed by
        //                           SanctumReconciler. NOT archived.
        // Three CREATE TABLE statements in the MIGRATION_23_24 body alongside the
        // Rediscovery tables.
        SanctumRelicArtEntity::class,
        SanctumSongWitnessEntity::class,
        SanctumReconcilerMemoEntity::class,
        // `sanctum_loss_ledger` — the append-only, monotonic ledger of confirmed losses
        // (the graduation sink for SanctumReconciler's loss-watch counters).
        // MIGRATION_39_40 below performs a purely-additive CREATE TABLE — no existing
        // table touched, sanctum_events untouched. **Sanctum-SURFACE table (earned
        // content), but NOT ARCHIVED at v40** — the SanctumArchive.CURRENT_SCHEMA_VERSION
        // co-bump (26 -> 27 + a paired Hop26to27 mapper step) and the union-merge
        // restore path came with backup integration, when the table was first carried
        // in the envelope. Until then it accrued on-device only, so the co-bump
        // correctly did not fire here.
        SanctumLossLedgerEntity::class,
        // `loudness_measurements` — per-file EBU R128 measurement cache. Own
        // table, NOT columns on SongEntity (library rows die on rebuild/re-key;
        // measurements must outlive them). PK = songId; anchor-stamp columns
        // (fingerprint/bitDepth/sampleRate/mimeType/fileSize) support the
        // read-time anchor-match remap (LoudnessAnchor) on songId churn.
        LoudnessMeasurementEntity::class,
        // `loudness_scan_failures` — retry-parking ledger. Own table, PK = songId,
        // no anchor-stamp remap (disposable retry bookkeeping, not a measured value
        // worth preserving across a re-key — see LoudnessScanFailureEntity KDoc).
        com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity::class,
        // `enrichment_records` (applied overlay + complete original-tag backup) and
        // `pending_enrichment` (work-queue rows, `stage`
        // FINGERPRINT→MBID→RELEASE→ART→DONE/FAILED). MIGRATION_30_31 below performs a
        // purely-additive CREATE TABLE for both — no existing table touched, Sanctum
        // untouched. Gated behind the default-false EnrichmentPreferenceStore flags.
        EnrichmentEntity::class,
        PendingEnrichmentEntity::class,
        // `sidecar_art_backup` (the CONFLICT-only backup of a replaced folder-art
        // sidecar file). MIGRATION_30_31 below performs a purely-additive CREATE TABLE —
        // no existing table touched, Sanctum untouched.
        com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupEntity::class,
        // `enrichment_candidate` — the release-scoped half of PendingEnrichmentEntity's
        // grain split (releaseMbid/fetchedAlbum/fetchedAlbumArtist/fetchedYear/artLocator
        // live here, not in `pending_enrichment` — see EnrichmentCandidateEntity's own
        // class KDoc). MIGRATION_30_31 below performs a purely-additive CREATE TABLE
        // alongside `pending_enrichment`'s own CREATE TABLE, which omits those columns —
        // no Sanctum table touched.
        EnrichmentCandidateEntity::class,
        // `excluded_fingerprint_folders` — the fingerprint-scope exclusion set
        // (blocklist of canonicalLocation-shaped folder prefixes). MIGRATION_33_34 below
        // performs a purely-additive CREATE TABLE — no existing table touched, Sanctum
        // untouched. See [ExcludedFingerprintFolderEntity] KDoc; consumed by
        // [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao.fingerprintCandidates]'s
        // `NOT EXISTS` correlated subquery.
        ExcludedFingerprintFolderEntity::class,
        // `pending_discogs_enrichment` (Discogs work-queue rows, parallel to
        // `pending_enrichment` — no source discriminator to reuse) and
        // `discogs_candidate` (the release-scoped candidate set, parallel to
        // `enrichment_candidate`). Created in the `MIGRATION_33_34` body — no existing
        // table touched, Sanctum untouched. Gated behind the default-false
        // EnrichmentPreferenceStore.discogsEgressConsentEnabled flag (see
        // DiscogsFetchWorker's own class KDoc).
        PendingDiscogsEnrichmentEntity::class,
        DiscogsCandidateEntity::class,
        // `excluded_discogs_folders` — mirrors `excluded_fingerprint_folders` exactly,
        // as a SEPARATE table (see ExcludedDiscogsFolderEntity's own class KDoc for
        // why). Created in the `MIGRATION_33_34` body via addConcordantLedgerSchema.
        ExcludedDiscogsFolderEntity::class,
        // `enrolled_server` and `server_endpoint_dossier`. MIGRATION_34_35 below
        // performs a purely-additive CREATE TABLE for both — no existing table touched,
        // Sanctum untouched. v34 is shipped, so this is a fresh v34 → v35 hop, NOT an
        // amend of MIGRATION_33_34's frozen body (once a migration body has been
        // compiled into a build that reached a real device, it is FROZEN — see the
        // schema notes below). See [ServerEnrollmentEntity]/[ServerEndpointDossierEntity]
        // KDoc.
        ServerEnrollmentEntity::class,
        ServerEndpointDossierEntity::class,
        // `tls_pin` (TOFU pin store). MIGRATION_36_37 below performs a purely-additive
        // CREATE TABLE — no existing table touched, Sanctum untouched. Pins are recorded
        // via
        // [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry.recordOrConfirmPin].
        // See [TlsPinEntity]/[TlsPinDao] KDoc.
        TlsPinEntity::class,
        // `network_track_witness` — the three-witness identity store.
        // MIGRATION_37_38 below performs a purely-additive CREATE TABLE (this table)
        // plus one ADD COLUMN on the EXISTING `enrolled_server` table (additive nullable
        // `serverFingerprint`) — no other existing table touched, Sanctum untouched.
        // See [NetworkTrackWitnessEntity]/[NetworkTrackWitnessDao] KDoc;
        // [ServerEnrollmentEntity.serverFingerprint] KDoc for the column.
        NetworkTrackWitnessEntity::class,
        // `abandoned_server_identity` — the reattachment dead-letter table, created by
        // MIGRATION_37_38. Its `hostAuthority` index is dropped, and a
        // `(lane, serverFingerprint)` index backing `byFingerprintAndLane` is added, by
        // MIGRATION_38_39. Net v39 posture: `hostAuthority` index gone,
        // `(lane, serverFingerprint)` index present. See
        // [AbandonedServerIdentityEntity]/[AbandonedServerIdentityDao] KDoc.
        AbandonedServerIdentityEntity::class,
    ],
    // Schema bump discipline: schema versions bump at RELEASE TAGS, not at
    // internal-dev commits. Within an unreleased dev cycle, schema mutations amend
    // the pending next-release migration body rather than declaring new versions.
    // That path is valid ONLY for a migration body that has never been compiled into
    // a build a device actually ran. Once a body has been compiled into a build that
    // reached a real device (dev device included), it is FROZEN: any further schema
    // change opens a fresh `MIGRATION_n_n+1` hop. A same-version body amendment after
    // a device ran it is forbidden (see v32 below).
    //
    // Sanctum-surface rule: any Sanctum-table change MUST update
    // `SanctumArchive.CURRENT_SCHEMA_VERSION` in the same commit and add a paired
    // `v_n → v_n+1` mapper step in `SanctumArchiveIo.preview`. "Sanctum-table change"
    // includes additions AND structural modifications (column type changes, renames,
    // removals, NOT NULL constraint changes). `sanctum_reconciler_memo` is NOT a
    // Sanctum-surface table for this purpose — it is managed by `SanctumReconciler`
    // but not archived, so its schema may evolve independently of
    // `CURRENT_SCHEMA_VERSION`. `sanctum_events` rows are byte-inviolate across every
    // migration below.
    //
    // Schema at v24: the internal-dev schema versions 24/25/26/27/28 are SQUASHED into
    // a single `MIGRATION_23_24` that performs the full delta from the last RELEASED
    // schema (v23, shipped as versionCode 58 / 1.4a). No user
    // traversed v24..v28 as discrete hops.
    //
    // **Aggregate delta v23 → v24:**
    //  - songs: 6 new nullable columns (lastEnrichedDateModified, genre, composer,
    //    compilation, bpm, initialKey) + 2 new indices (genre, compilation).
    //  - 3 new tables: shelf_materializations (19 cols), shelf_appearances (4 cols),
    //    shelf_materialization_trace (8 cols) with all final-shape indices.
    //  - sanctum_events: UNTOUCHED. INVIOLATE.
    //  - 3 new Sanctum-surface tables: sanctum_relic_art, sanctum_song_witness,
    //    sanctum_reconciler_memo.
    //  - All other library-cache tables: UNTOUCHED.
    //
    // Schema at v25: adds `volumeUuid TEXT` (nullable) to `library_root` via
    // MIGRATION_24_25.
    //
    // **v26 is retired/skipped** — it was a never-shipped experimental dev-only schema
    // (sanctum_relic_art title/artist columns, reverted by MIGRATION_26_25); reusing 26
    // would collide on Room's schema-identity hash for any device that transiently ran
    // that build.
    //
    // Schema at v27: adds four nullable discriminator columns (albumMbid, albumMedia,
    // albumVersion, albumCatalogNumber) to `songs` via MIGRATION_25_27. Strictly
    // additive — no other table touched, no existing column altered.
    //
    // Schema at v28: adds two nullable display columns (albumDisplayName,
    // albumDisplayArtist) to `sanctum_events` via MIGRATION_27_28. Strictly additive —
    // no other table touched, no existing column altered, no existing row rewritten.
    // This is a Sanctum-SURFACE change (it touches an archived table), so it co-bumps
    // `SanctumArchive.CURRENT_SCHEMA_VERSION` (24 → 25) and adds a paired mapper step
    // in `SanctumArchiveIo.preview` in the SAME change. The new columns
    // forward-denormalize the live album identity so the Refrain survives a future
    // album-identity re-key (re-splitting editions into new albumIds orphans the frozen
    // `sanctum_events.albumId`; the denormalized display string persists).
    // sanctum_events rows are byte-inviolate ACROSS this migration — it ADDS columns,
    // never rewrites or drops existing rows.
    //
    // Schema at v29: adds one nullable stable-anchor column (songFingerprint) to
    // `sanctum_events` via MIGRATION_28_29. Strictly additive — no other table touched,
    // no existing column altered, no existing row rewritten. This is a Sanctum-SURFACE
    // change, so it co-bumps `SanctumArchive.CURRENT_SCHEMA_VERSION` (25 → 26) and adds
    // a paired mapper step (`Hop25to26`) in `SanctumArchiveIo.preview` in the SAME
    // change. The new column forward-denormalizes the live song text-fingerprint (the
    // SAME primitive that keys `logical_song`) so the Refrain's song axis survives a
    // future `songId` re-key (archive restore onto a new device, MediaStore re-index, or
    // file move all reassign `songId`; the fingerprint stamp persists — see
    // `Doctrine/architecture.md` §"Sanctum Identity Persistence — Stable-Anchor
    // Recovery").
    //
    // Schema at v30 (MIGRATION_29_30): creates TWO new tables, `loudness_measurements`
    // (per-file EBU R128 measurement cache) and `loudness_scan_failures` (retry-parking
    // ledger) — purely additive. ALSO adds two nullable columns (`albumBarcode`,
    // `recordLabel`) to the EXISTING `songs` table and resets the tag-enrichment
    // staleness sentinel for every existing `songs` row (`lastEnrichedDateModified =
    // NULL`) — this half rewrites an existing column's value on every row (the sentinel
    // only; no tag data is altered). See [MIGRATION_29_30] KDoc for the full record.
    // Not a Sanctum-surface change — SanctumArchive.CURRENT_SCHEMA_VERSION is UNCHANGED
    // by this bump; no SanctumArchiveIo mapper step is required.
    //
    // Schema at v31 (MIGRATION_30_31): creates the enrichment tables
    // (`enrichment_records` — applied overlay + complete original-tag backup;
    // `pending_enrichment` — work-queue rows; `sidecar_art_backup`;
    // `enrichment_candidate`). Purely additive — no existing table touched, no existing
    // row rewritten, no DROP. Not a Sanctum-surface change
    // (SanctumArchive.CURRENT_SCHEMA_VERSION is UNCHANGED); sanctum_events remains
    // untouched and inviolate — see Migration30_31Test's Sanctum-survival assertion. The
    // flags gating admission (EnrichmentPreferenceStore.egressConsentEnabled /
    // enrichmentEnabled) default false.
    //
    // **Schema at v32 — identity-hash reconcile.** Room keys its data-integrity check
    // off (`user_version`, `identityHash`), not off `identityHash` alone. Two builds that
    // both declare `user_version = 31` but were compiled from DIFFERENT entity shapes
    // produce DIFFERENT `identityHash`es; Room finds `user_version` unchanged, skips
    // running any migration at all (there is nothing registered FOR 31→31), goes
    // straight to `checkIdentity`, finds the stored hash from the OLDER build mismatches
    // the compiled hash of THIS build, and throws `IllegalStateException: Room cannot
    // verify the data integrity` at every subsequent app launch.
    // `fallbackToDestructiveMigration` does NOT rescue this: that fallback only fires
    // when Room finds a version-number GAP with no migration path; a same-version
    // identity mismatch is a distinct failure mode `checkIdentity` raises before the
    // fallback logic is ever consulted.
    //
    // The fix: v31's final shape becomes the v32 shape — no entity or column changes,
    // purely a re-versioning so a REAL, RUNNING migration (`MIGRATION_31_32`, below)
    // reconciles every intermediate v31 shape a field device might hold to this one
    // final shape before `checkIdentity` ever runs. `MIGRATION_31_32` is written
    // DEFENSIVELY — it does not assume which intermediate shape it is migrating FROM
    // (see that migration's own KDoc for the per-table strategy).
    //
    // Schema 32 → 33 (MIGRATION_32_33): a single purely-additive
    // `ALTER TABLE enrichment_records ADD COLUMN orphanedSinceMs INTEGER` (nullable, no
    // default → SQLite NULL for every existing row) — the orphan-onset clock
    // [EnrichmentAnchorReconciler]'s time-based eviction lifecycle needs (see
    // [EnrichmentEntity.orphanedSinceMs] KDoc). This is a fresh hop, NOT an amend of
    // `MIGRATION_31_32`'s body: v32 is the settled reconcile target, and amending it
    // would re-open the same-version-body-amendment churn the v32 rule above forbids.
    //
    // Schema 33 → 34 (MIGRATION_33_34): drop+recreate re-key of `sidecar_art_backup`
    // from the volatile `songId` to the composite
    // `(treeAuthority, parentDocId, backupFileName)` folder-location key — see
    // MIGRATION_33_34's own KDoc for the full account. The body also carries these
    // purely-additive changes (v34 had not shipped when they were added, so they live in
    // the same body; not exhaustive, see each add*Schema helper's KDoc):
    //  - `CREATE TABLE excluded_fingerprint_folders` ([ExcludedFingerprintFolderEntity]
    //    KDoc).
    //  - TWO new tables, `pending_discogs_enrichment` and `discogs_candidate`, plus ONE
    //    NOT-NULL-DEFAULT-0 column on the EXISTING `songs` table:
    //    `enrichmentWriteBackGeneration` (the staleness marker,
    //    [SongEntity.enrichmentWriteBackGeneration]'s own KDoc).
    //  - FOUR nullable columns via [addFullerWitnessHarvestSchema]:
    //    `pending_enrichment.fetchedGenre` / `.fetchedIsrc` / `.fetchedComposer` TEXT,
    //    and `songs.isrc` TEXT.
    //  - THREE nullable columns via [addTruedObverseBackArtSchema]:
    //    `songs.embeddedArtPathBack` TEXT, `songs.apicOffsetBack` INTEGER,
    //    `songs.apicSizeBack` INTEGER.
    // No Sanctum-surface change.
    //
    // Schema 34 → 35 (MIGRATION_34_35): creates TWO new tables, `enrolled_server` (the
    // user-managed Subsonic/Jellyfin/Plex enrollment store, never-pruned lifetime — see
    // [ServerEnrollmentEntity] KDoc) and `server_endpoint_dossier` (per-`(serverId,
    // endpointClass)` Range-support attestation cache — see
    // [ServerEndpointDossierEntity] KDoc). Purely additive — no existing table touched,
    // no existing row rewritten. Not a Sanctum-surface change. A fresh hop, not an
    // amendment of `MIGRATION_33_34`: v34 is shipped and therefore FROZEN.
    //
    // Schema 35 -> 36 (MIGRATION_35_36): adds THREE nullable/defaulted columns --
    // `enrolled_server.needsCredentials` (BOOLEAN-as-INTEGER, NOT NULL DEFAULT 0),
    // `enrolled_server.credentialRejected` (same shape), and
    // `server_endpoint_dossier.negotiatedScheme` (nullable TEXT) -- see
    // [ServerEnrollmentEntity]/[ServerEndpointDossierEntity]'s own KDoc. Purely
    // additive -- no existing column touched, no existing row's OTHER columns rewritten,
    // no Sanctum-surface change. A fresh hop, not an amendment of `MIGRATION_34_35`
    // (v35 is shipped and FROZEN).
    // [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade] writes
    // all three new columns.
    //
    // Schema 36 -> 37 (MIGRATION_36_37): creates ONE new table, `tls_pin` (serverId PK
    // -> spkiSha256, firstSeenAtMs, lastConfirmedAtMs) -- the durable half of the TLS
    // trust-split ladder's TOFU pin store. Purely additive -- no existing table touched,
    // no existing row rewritten, no Sanctum-surface change. A fresh hop, not an
    // amendment of `MIGRATION_35_36` (v36 is shipped and FROZEN). See
    // [TlsPinEntity]/[TlsPinDao] KDoc.
    //
    // Schema 37 -> 38 (MIGRATION_37_38): creates `network_track_witness` (the
    // three-witness identity store: server-native id as session-cache-key only, metadata
    // shadow tuple + MBID, locator, witness tier, orphan clock, explicit ghost
    // discriminant) and `abandoned_server_identity` (the reattachment dead-letter
    // table), AND adds ONE nullable column to the EXISTING `enrolled_server` table,
    // `serverFingerprint` (corroborating server identity for re-enrollment
    // reattachment). Purely additive otherwise -- no existing row rewritten, no
    // Sanctum-surface change. A fresh hop, not an amendment of `MIGRATION_36_37` (v37 is
    // shipped and FROZEN). See [NetworkTrackWitnessEntity]/[NetworkTrackWitnessDao] KDoc
    // for the per-lane `toNetworkTrack` browse-time stamp sites, which are reachable only
    // once a caller threads a non-null DAO into
    // [com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource]'s/
    // [com.voxmachinaaudio.player.network.jellyfin.JellyfinLibrarySource]'s
    // nullable `witnessDao` constructor parameter.
    //
    // Schema 38 -> 39 (MIGRATION_38_39): index-only (no table/row/column touched). It
    // DROPs the vestigial `index_abandoned_server_identity_hostAuthority` (unused since
    // the reattachment read moved from address-keyed `byHostAuthority`, kept as a
    // test-only diagnostic, to identity-keyed `byFingerprintAndLane`) and CREATEs
    // `index_abandoned_server_identity_lane_serverFingerprint` on (`lane`,
    // `serverFingerprint`) to back that identity-keyed read. See `MIGRATION_38_39`'s own
    // KDoc.
    //
    // Schema 39 -> 40 (MIGRATION_39_40): purely-additive CREATE TABLE
    // `sanctum_loss_ledger`. v39 has shipped, so this is a genuine new registered
    // version, NOT an amend-in-place. A Sanctum-surface table, but NOT co-bumping
    // SanctumArchive.CURRENT_SCHEMA_VERSION here -- the table was not carried in the
    // archive envelope until backup integration. See `MIGRATION_39_40`'s own
    // KDoc.
    //
    // Schema 40 -> 41 (MIGRATION_40_41): purely additive -- twenty-six nullable REAL
    // columns and one nullable INTEGER column on `loudness_measurements`, the low-band
    // scan scalars. The loudness archive co-bumps to format v2 (LoudnessArchive KDoc).
    //
    // Schema 41 -> 42 (MIGRATION_41_42): one nullable TEXT column, `songs.codec`, plus
    // the tag-enrichment staleness sentinel reset. No data wiped; no protected table
    // touched.
    //
    // Schema 42 -> 43 (MIGRATION_42_43): one nullable BLOB column, `loudness_measurements.tempoGrid`,
    // the track's beat grid. Purely additive.
    version = 43,
    exportSchema = true,
)
abstract class AppDatabase : RoomDatabase() {

    abstract fun songDao(): SongDao

    abstract fun logicalSongDao(): LogicalSongDao

    abstract fun libraryRootDao(): LibraryRootDao


    abstract fun sanctumEventDao(): SanctumEventDao

    /**
     * Bulk read/replace primitives over the Sanctum event-log spine; sole
     * consumer is the archive Export/Import.
     */
    abstract fun sanctumArchiveDao(): SanctumArchiveDao


    /**
     * Rediscovery Augury materialization + appearance DAO.
     * Production and debug build paths both use this DAO.
     */
    abstract fun rediscoveryDao(): RediscoveryDao

    /**
     * Rediscovery Augury debug trace DAO.
     * Call sites MUST gate writes on BuildConfig.DEBUG — the table schema is
     * always present; rows are only written in debug builds.
     */
    abstract fun rediscoveryDebugDao(): RediscoveryDebugDao


    /**
     * Tier-1 cornerstone relic-art BLOB DAO.
     * Written by `SanctumWriter` relic-art snapshotter.
     * Bulk-replaced by `SanctumArchiveIo.commitRestore`.
     */
    abstract fun sanctumRelicArtDao(): SanctumRelicArtDao

    /**
     * Per-fingerprint song-witness snapshot DAO.
     * Upserted by `SanctumWriter` song-witness snapshotter.
     * `selectAllFingerprints()` consumed by `SanctumReconciler`.
     * Bulk-replaced by `SanctumArchiveIo.commitRestore`.
     */
    abstract fun sanctumSongWitnessDao(): SanctumSongWitnessDao

    /**
     * Loss-detection intermediate-state DAO.
     * Exclusively managed by `SanctumReconciler`.
     * NOT archived — memo state is intermediate observation, not record.
     */
    abstract fun sanctumReconcilerMemoDao(): SanctumReconcilerMemoDao


    /**
     * Append-only, monotonic loss-ledger DAO. The graduation sink for
     * `SanctumReconciler`'s loss-watch counters. Insert-only for life
     * (restore union-merges, never wholesale-replaces). See
     * `SanctumLossLedgerEntity` / `SanctumLossLedgerDao` KDoc.
     */
    abstract fun sanctumLossLedgerDao(): SanctumLossLedgerDao


    /**
     * Per-file EBU R128 measurement cache DAO. See `LoudnessMeasurementDao` KDoc.
     */
    abstract fun loudnessMeasurementDao(): LoudnessMeasurementDao

    /**
     * Retry-parking ledger DAO. See `LoudnessScanFailureEntity` KDoc.
     */
    abstract fun loudnessScanFailureDao(): LoudnessScanFailureDao


    /**
     * Applied-overlay + original-tag backup DAO. See `EnrichmentDao`/`EnrichmentEntity`
     * KDoc.
     */
    abstract fun enrichmentDao(): EnrichmentDao

    /**
     * Enrichment work-queue DAO. See `PendingEnrichmentDao`/`PendingEnrichmentEntity`
     * KDoc.
     */
    abstract fun pendingEnrichmentDao(): PendingEnrichmentDao

    /**
     * Release-candidate DAO — the release-scoped half of
     * `PendingEnrichmentEntity`'s grain split; see
     * `EnrichmentCandidateDao`/`EnrichmentCandidateEntity` KDoc. Live
     * producer: [com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass.processReleaseStage]
     * (writer) / `.processArtStage` (art-locator writer); live reader:
     * [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository].
     */
    abstract fun enrichmentCandidateDao(): EnrichmentCandidateDao

    /**
     * Work-list DAO — the independent, guaranteed-coverage
     * fingerprint-decode query
     * ([com.voxmachinaaudio.player.data.loudness.scan.ScanWorkClass.ENRICHMENT_FINGERPRINT]'s
     * live producer, [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintWorker]).
     * A dedicated `@Dao` interface rather than a
     * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao]/[SongDao]
     * method — see [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao]'s
     * own class KDoc for why (Interface Segregation; avoids a new abstract
     * member on the ~80-method `SongDao` that 30+ hand-fake test doubles
     * would otherwise need to implement).
     */
    abstract fun fingerprintCandidateDao(): com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao

    /**
     * Bounded review-projection DAO. The song/candidate-side read primitive both
     * [com.voxmachinaaudio.player.data.enrichment.discogs.DiscogsReviewRepository]
     * and [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentReviewRepository]
     * use, scoped to each pipeline's own `pending_*` table via `INNER
     * JOIN` rather than the whole `songs`/candidate tables. See
     * `ReviewProjectionDao`'s own class KDoc (same Interface Segregation
     * rationale as [fingerprintCandidateDao], immediately above).
     */
    abstract fun reviewProjectionDao(): com.voxmachinaaudio.player.data.enrichment.review.ReviewProjectionDao

    /**
     * Sidecar-art (`folder.jpg`-family) conflict-replace backup DAO, backing
     * [com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtWritePort].
     * See `SidecarArtBackupDao`/`SidecarArtBackupEntity` KDoc.
     */
    abstract fun sidecarArtBackupDao(): com.voxmachinaaudio.player.data.enrichment.writeback.SidecarArtBackupDao

    /**
     * Fingerprint-scope exclusion set DAO.
     * Write/observe surface for the scope-picker UI. Live consumer of the
     * exclusion table itself is [com.voxmachinaaudio.player.data.enrichment.FingerprintCandidateDao.fingerprintCandidates]'s
     * `NOT EXISTS` correlated subquery, which reads `excluded_fingerprint_folders`
     * directly in SQL rather than through this interface.
     */
    abstract fun excludedFingerprintFolderDao(): ExcludedFingerprintFolderDao

    /**
     * DAO over `pending_discogs_enrichment`. Gated behind
     * [com.voxmachinaaudio.player.persistence.EnrichmentPreferenceStore.discogsEgressConsentEnabled].
     * See `PendingDiscogsEnrichmentDao`/`PendingDiscogsEnrichmentEntity` KDoc.
     */
    abstract fun pendingDiscogsEnrichmentDao(): PendingDiscogsEnrichmentDao

    /**
     * DAO over `discogs_candidate` —
     * the release-scoped candidate half, parallel to `enrichment_candidate`.
     * See `DiscogsCandidateDao`/`DiscogsCandidateEntity` KDoc.
     */
    abstract fun discogsCandidateDao(): DiscogsCandidateDao

    /**
     * The Discogs admission work-list DAO — see [DiscogsAdmissionCandidateDao]'s
     * own class KDoc for why this is NOT a new [SongDao] member, same Interface
     * Segregation rationale as [FingerprintCandidateDao]'s own precedent.
     */
    abstract fun discogsAdmissionCandidateDao(): DiscogsAdmissionCandidateDao

    /**
     * DAO over `excluded_discogs_folders` — mirrors
     * [excludedFingerprintFolderDao] exactly; see
     * [ExcludedDiscogsFolderEntity]'s own class KDoc for why this is a
     * separate table.
     */
    abstract fun excludedDiscogsFolderDao(): ExcludedDiscogsFolderDao

    /**
     * The write-back staleness marker's
     * own dedicated, minimal DAO — see [SongEnrichmentGenerationDao]'s own
     * class KDoc for why this is NOT a new [SongDao] member.
     */
    abstract fun songEnrichmentGenerationDao(): SongEnrichmentGenerationDao


    /**
     * Enrolled native-tongue server DAO. See [ServerEnrollmentDao]/[ServerEnrollmentEntity]
     * KDoc.
     */
    abstract fun serverEnrollmentDao(): ServerEnrollmentDao

    /**
     * Server endpoint dossier DAO — persists Range-support
     * edge-detection across sessions, keyed `(serverId, endpointClass)`.
     * See [ServerEndpointDossierDao]/[ServerEndpointDossierEntity] KDoc.
     */
    abstract fun serverEndpointDossierDao(): ServerEndpointDossierDao


    /**
     * TOFU pin store DAO. Pins are recorded via
     * [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry.recordOrConfirmPin].
     * See [TlsPinDao]/[TlsPinEntity] KDoc.
     */
    abstract fun tlsPinDao(): TlsPinDao


    /**
     * Three-witness identity store DAO. Written by the per-lane browse-time stamp
     * sites. See [NetworkTrackWitnessDao]/[NetworkTrackWitnessEntity] KDoc.
     */
    abstract fun networkTrackWitnessDao(): NetworkTrackWitnessDao

    /**
     * Reattachment dead-letter DAO — see
     * [AbandonedServerIdentityEntity]/[AbandonedServerIdentityDao] KDoc.
     */
    abstract fun abandonedServerIdentityDao(): AbandonedServerIdentityDao

    companion object {
        @Volatile
        private var instance: AppDatabase? = null

        /**
         * Test-only teardown seam.
         *
         * **Why this exists.** [getInstance] is a true process-lifetime singleton by
         * design (production never tears it down). Robolectric gives each test CLASS a
         * fresh `Application`/shadow-SQLite environment, but this raw JVM `@Volatile`
         * static survives that reset unchanged — so a SECOND Robolectric test class in
         * the same JVM fork that calls [getInstance] receives the FIRST class's
         * [AppDatabase] instance, which internally still references a connection pool
         * tied to the torn-down shadow environment. This intermittently surfaces as
         * `IllegalStateException: Illegal connection pointer` from
         * `ShadowLegacySQLiteConnection` on the next `clearAllTables()` / query. See the
         * companion seam [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.resetForTest]
         * (the same class of gap on the sibling process singleton).
         *
         * **What this does.** Closes the current instance and clears the static
         * reference, so the NEXT [getInstance] call builds a fresh [AppDatabase] bound
         * to whatever Robolectric shadow environment is current. Test-only: no
         * production call site exists or should ever be added — production relies on
         * [AppDatabase] living for the process lifetime.
         *
         * **Call from `@After`, AFTER [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.resetForTest]**
         * (the writer holds a reference into this database and must release it first),
         * in any Robolectric test that uses this real singleton.
         */
        @VisibleForTesting
        internal fun resetForTest() {
            synchronized(this) {
                instance?.close()
                instance = null
            }
        }

        val MIGRATION_8_9 = object : Migration(8, 9) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS filesystem_dir_cache " +
                    "(canonicalPath TEXT NOT NULL PRIMARY KEY, mtime INTEGER NOT NULL)"
                )
            }
        }

        /**
         * Additive schema bump.
         *
         * Four new tables, all initially empty. Existing `songs` and
         * `filesystem_dir_cache` rows are untouched. SQL mirrors Room's
         * canonical generation (Long -> INTEGER, NOT NULL on non-nullable
         * Kotlin properties, AUTOINCREMENT on the autoGenerate=true PK,
         * FOREIGN KEY clauses inline). After this migration runs the four
         * new tables are queryable but empty until the grouping pass writes
         * memberships.
         */
        val MIGRATION_9_10 = object : Migration(9, 10) {
            override fun migrate(database: SupportSQLiteDatabase) {
                // SQL mirrors Room's canonical createSql output verbatim from
                // schemas/.../10.json so MigrationTestHelper.validate's identity
                // hash matches.
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `logical_song` " +
                        "(`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`fingerprint` TEXT NOT NULL)"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `song_logical_membership` " +
                        "(`songId` INTEGER NOT NULL, " +
                        "`logicalSongId` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`), " +
                        "FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) " +
                            "ON UPDATE NO ACTION ON DELETE CASCADE , " +
                        "FOREIGN KEY(`logicalSongId`) REFERENCES `logical_song`(`id`) " +
                            "ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_song_logical_membership_logicalSongId` " +
                        "ON `song_logical_membership` (`logicalSongId`)"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `song_split_override` " +
                        "(`songId` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`), " +
                        "FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) " +
                            "ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                database.execSQL(
                    "CREATE TABLE IF NOT EXISTS `user_dedup_overrides` " +
                        "(`fingerprint` TEXT NOT NULL, " +
                        "`canonicalSongId` INTEGER, " +
                        "PRIMARY KEY(`fingerprint`), " +
                        "FOREIGN KEY(`canonicalSongId`) REFERENCES `songs`(`id`) " +
                            "ON UPDATE NO ACTION ON DELETE SET NULL )"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_user_dedup_overrides_canonicalSongId` " +
                        "ON `user_dedup_overrides` (`canonicalSongId`)"
                )
            }
        }

        /**
         * Additive column on `songs`.
         *
         * Adds `fileSize INTEGER` (nullable) so the Canonical Preference
         * `LargestFile` rung has a real signal to compare. Existing rows
         * carry NULL until the next sync re-upserts them with
         * `MediaStore.Audio.Media.SIZE` / `File.length()`. Schema-only;
         * no data migration.
         */
        val MIGRATION_10_11 = object : Migration(10, 11) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `songs` ADD COLUMN `fileSize` INTEGER")
            }
        }

        /**
         * Additive nullable columns on `songs`.
         *
         * Adds `apicOffset INTEGER` and `apicSize INTEGER` (both nullable). Existing rows
         * carry NULL for both until the extraction pass re-upserts
         * [SOURCE_FILESYSTEM] rows with real APIC locator data. [SOURCE_MEDIASTORE]
         * rows permanently carry NULL — they use MMR + albumArtUri. Schema-only;
         * no data migration required.
         */
        val MIGRATION_11_12 = object : Migration(11, 12) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `songs` ADD COLUMN `apicOffset` INTEGER")
                database.execSQL("ALTER TABLE `songs` ADD COLUMN `apicSize` INTEGER")
            }
        }

        /**
         * Additive column + indexes on `songs`.
         *
         * Adds `releaseYear INTEGER` (nullable) so the filter dialog's
         * Year facet has a real signal to bucket on. Adds five new indexes
         * (`mimeType`, `bitDepth`, `sampleRate`, `durationMs`, `releaseYear`) for
         * the filter-facet GROUP BY queries.
         *
         * **Why a script-backed migration, not destructive fallback:** the AppDatabase
         * contains six tables, only two of which
         * are disposable scan caches (`songs`, `filesystem_dir_cache`). The other four —
         * `logical_song`, `song_logical_membership`, `song_split_override`,
         * `user_dedup_overrides` — carry user-authored or derived state that must survive
         * schema bumps. `song_split_override` and `user_dedup_overrides` in particular
         * capture the listener's manual split/canonical decisions; destructive fallback
         * would silently erase them. The "cache rebuilds on schema bump" rationale in
         * `SongEntity.kt` applies to the songs table alone, not the whole database.
         *
         * **14 → 15 exception:**
         * schema 15 keeps the structural shape unchanged, but the
         * Tier-2/Tier-3 ingest realignment means every row re-ingests through the new path on
         * first post-upgrade sync. Destructive bump is the cheapest correct option — the
         * resulting fidelity backfill is meaningful (no silent-null bitDepth/sampleRate
         * left behind from prior schema's ingest path). All six tables are wiped; user-authored
         * dedup/split choices are a tolerable reset cost on this single bump, matching
         * the 13 → 14 precedent.
         *
         * **13 → 14 exception:**
         * schema 14 changes the composite unique index on `songs` from `(sourceType,
         * folderPath, fileName)` to `(folderPath, fileName)`. Room cannot ALTER an index
         * in-place and SQLite's ALTER TABLE is too limited to accomplish this as a
         * script-backed migration without recreating the table — which is equivalent in
         * disruption to destructive fallback. Destructive migration is therefore
         * used for schema 14: all six tables (including
         * `song_split_override` and `user_dedup_overrides`) are wiped, because every
         * row re-ingests naturally on the first post-upgrade sync and the user-authored
         * dedup/split choices are a tolerable one-time reset cost. The protection principle
         * (script-backed migration for user-authored tables) stands for all other schema
         * bumps.
         *
         * Schema 12 → 13 affects ONLY the `songs` table. All other tables remain
         * structurally unchanged; this migration is purely additive ALTER TABLE +
         * CREATE INDEX statements. User-authored data preserved.
         *
         * Existing `songs` rows carry NULL for `releaseYear` until the next
         * `LibrarySyncManager.sync()` filesystem phase re-upserts them with year data
         * extracted by `MediaAnnalist` or read from `MediaStore.Audio.Media.YEAR`.
         */
        val MIGRATION_12_13 = object : Migration(12, 13) {
            override fun migrate(database: SupportSQLiteDatabase) {
                database.execSQL("ALTER TABLE `songs` ADD COLUMN `releaseYear` INTEGER")
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_songs_mimeType` ON `songs` (`mimeType`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_songs_bitDepth` ON `songs` (`bitDepth`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_songs_sampleRate` ON `songs` (`sampleRate`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_songs_durationMs` ON `songs` (`durationMs`)"
                )
                database.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_songs_releaseYear` ON `songs` (`releaseYear`)"
                )
            }
        }

        /**
         * Additive: creates `library_root`
         * table for persisted SAF tree-URI grants. No existing data touched.
         */
        val MIGRATION_17_18 = object : Migration(17, 18) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `library_root` " +
                        "(`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`treeUri` TEXT NOT NULL, " +
                        "`displayName` TEXT NOT NULL, " +
                        "`authority` TEXT NOT NULL, " +
                        "`grantedAt` INTEGER NOT NULL, " +
                        "`lastScanAt` INTEGER)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "`index_library_root_treeUri` ON `library_root` (`treeUri`)"
                )
            }
        }

        /**
         * Schema reshape — drops the legacy
         * `folderPath` column on `songs` and the legacy String-keyed
         * `filesystem_dir_cache` table, then recreates every song-side table to
         * land the (canonicalLocation, fileName) unique index and the
         * (treeAuthority, parentDocId) coordinate columns + secondary index.
         *
         * **Drop-and-recreate posture.** Schema-18 carries six tables: `songs`,
         * `filesystem_dir_cache`, `logical_song`, `song_logical_membership`,
         * `song_split_override`, `user_dedup_overrides`, plus `library_root`
         * which is structurally unchanged at schema-19. Every song-side row
         * naturally re-ingests on the first post-upgrade sync through the new
         * SAF/canonical-location path — destructive on `songs` is therefore
         * the cheapest correct option. We DROP and RECREATE the song-side
         * tables (six) explicitly here so Room's IDENTITY_HASH check passes
         * on first launch.
         *
         * The CREATE statements for the structurally-unchanged tables are
         * pulled verbatim from `app/schemas/.../18.json` (Room's canonical
         * output). The new `songs` and `filesystem_dir_cache` CREATEs are
         * written to match what Room's schema generator emits for the
         * rewritten entities — verify against the schema-19 json once it is
         * generated by the next clean build.
         */
        val MIGRATION_18_19 = object : Migration(18, 19) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // Drop in dependency order: child rows referencing songs first.
                db.execSQL("DROP TABLE IF EXISTS `user_dedup_overrides`")
                db.execSQL("DROP TABLE IF EXISTS `song_split_override`")
                db.execSQL("DROP TABLE IF EXISTS `song_logical_membership`")
                db.execSQL("DROP TABLE IF EXISTS `logical_song`")
                db.execSQL("DROP TABLE IF EXISTS `filesystem_dir_cache`")
                db.execSQL("DROP TABLE IF EXISTS `songs`")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `songs` (" +
                        "`id` INTEGER NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`artist` TEXT NOT NULL, " +
                        "`album` TEXT NOT NULL, " +
                        "`albumId` INTEGER NOT NULL, " +
                        "`durationMs` INTEGER NOT NULL, " +
                        "`uri` TEXT NOT NULL, " +
                        "`albumArtUri` TEXT, " +
                        "`embeddedArtPath` TEXT, " +
                        "`artResolved` INTEGER NOT NULL, " +
                        "`canonicalLocation` TEXT NOT NULL, " +
                        "`treeAuthority` TEXT, " +
                        "`parentDocId` TEXT, " +
                        "`dateAdded` INTEGER NOT NULL, " +
                        "`bitDepth` INTEGER, " +
                        "`sampleRate` INTEGER, " +
                        "`dateModified` INTEGER NOT NULL, " +
                        "`mimeType` TEXT, " +
                        "`trackNumber` INTEGER, " +
                        "`discNumber` INTEGER, " +
                        "`albumArtist` TEXT, " +
                        "`mbid` TEXT, " +
                        "`fileName` TEXT NOT NULL, " +
                        "`sourceType` INTEGER NOT NULL DEFAULT 0, " +
                        "`fileSize` INTEGER, " +
                        "`apicOffset` INTEGER, " +
                        "`apicSize` INTEGER, " +
                        "`releaseYear` INTEGER, " +
                        "PRIMARY KEY(`id`))"
                )
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_artist` ON `songs` (`artist`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_albumId` ON `songs` (`albumId`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_artResolved` ON `songs` (`artResolved`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_dateAdded` ON `songs` (`dateAdded`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_mimeType` ON `songs` (`mimeType`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_bitDepth` ON `songs` (`bitDepth`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_sampleRate` ON `songs` (`sampleRate`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_durationMs` ON `songs` (`durationMs`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_releaseYear` ON `songs` (`releaseYear`)")
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_songs_canonicalLocation_fileName` " +
                        "ON `songs` (`canonicalLocation`, `fileName`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_songs_treeAuthority_parentDocId` " +
                        "ON `songs` (`treeAuthority`, `parentDocId`)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `filesystem_dir_cache` (" +
                        "`treeAuthority` TEXT NOT NULL, " +
                        "`parentDocId` TEXT NOT NULL, " +
                        "`latestMtime` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`treeAuthority`, `parentDocId`))"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `logical_song` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`fingerprint` TEXT NOT NULL)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `song_logical_membership` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`logicalSongId` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`), " +
                        "FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) " +
                            "ON UPDATE NO ACTION ON DELETE CASCADE , " +
                        "FOREIGN KEY(`logicalSongId`) REFERENCES `logical_song`(`id`) " +
                            "ON UPDATE NO ACTION ON DELETE CASCADE )"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_song_logical_membership_logicalSongId` " +
                        "ON `song_logical_membership` (`logicalSongId`)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `song_split_override` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`), " +
                        "FOREIGN KEY(`songId`) REFERENCES `songs`(`id`) " +
                            "ON UPDATE NO ACTION ON DELETE CASCADE )"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `user_dedup_overrides` (" +
                        "`fingerprint` TEXT NOT NULL, " +
                        "`canonicalSongId` INTEGER, " +
                        "PRIMARY KEY(`fingerprint`), " +
                        "FOREIGN KEY(`canonicalSongId`) REFERENCES `songs`(`id`) " +
                            "ON UPDATE NO ACTION ON DELETE SET NULL )"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_user_dedup_overrides_canonicalSongId` " +
                        "ON `user_dedup_overrides` (`canonicalSongId`)"
                )
            }
        }

        /**
         * Schema 19 → 20.
         *
         * Additive `compressionType TEXT` column on `songs`. Schema-only column add;
         * no table rebuild and no value backfill (see below). The migration is
         * crash-loud on SQL failure — no try/catch wraps the body.
         * `fallbackToDestructiveMigration(dropAllTables = true)` is
         * configured on this AppDatabase, but the in-tree doctrine block at the
         * builder explicitly states it does NOT rescue a registered-migration
         * identity-hash mismatch. Migration19_20Test
         * is the authority that the body's post-state hashes to `20.json`.
         *
         * **Statement 1 — column add.** `ALTER TABLE songs ADD COLUMN compressionType TEXT`.
         * Defaults to NULL on every existing row; matches the Kotlin entity's
         * `val compressionType: String? = null`.
         *
         * **Body is the single `ALTER TABLE` schema change.** No data-mutation
         * statements: they would be structurally inert
         * (MIGRATION_18_19 destructively recreates the `songs` table, leaving 19→20
         * to act on an empty table), and inert SQL does not belong in immutable
         * migration history.
         *
         * No `DEFAULT NULL` clause: Room's canonical
         * CREATE TABLE for nullable TEXT columns omits the explicit default, so
         * retaining it risks `validateMigration` schema-identity-hash failure
         * against 20.json.
         */
        val MIGRATION_19_20 = object : Migration(19, 20) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `compressionType` TEXT")
            }
        }

        /**
         * Schema 21.
         *
         * **Statement 1 — column add.** `ALTER TABLE songs ADD COLUMN containerFormat TEXT`.
         * Defaults to NULL on every existing row; matches the Kotlin entity's
         * `val containerFormat: String? = null`.
         *
         * **Single-statement additive only.** No backfill, no UPDATE statements, no
         * `dateModified=-1` invalidation. Existing rows render envelope as null and
         * elide cleanly at the UI render seam (mixed-provenance benign-degrade).
         *
         * **No `DEFAULT NULL` clause** — Room's canonical CREATE TABLE for nullable
         * TEXT columns omits the explicit default; retaining `DEFAULT NULL` here
         * would fail `validateMigration` schema-identity-hash against 21.json.
         *
         * **Body not wrapped in try/catch** (crash-loud discipline) — SQLite errors
         * propagate as `IllegalStateException`, not silent destructive cascade.
         */
        val MIGRATION_20_21 = object : Migration(20, 21) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `containerFormat` TEXT")
            }
        }

        /**
         * Sanctum Anamnesium substrate (schema 22).
         *
         * Creates seven new tables backing the Sanctum diagnostic surface. No existing
         * tables are modified; no ALTER TABLE statements are issued (ALTER TABLE ADD
         * COLUMN must NOT carry DEFAULT clauses, but CREATE TABLE may — and does here
         * for counter columns).
         *
         * Tables:
         *  - `playback_intervals` — interval ledger; row per closed audible interval
         *  - `dac_bindings` — per-DAC accumulator keyed by VID:PID
         *  - `engine_counters` — single-row lifetime aggregate (id always 1)
         *  - `daily_audible_marker` — one row per calendar-day with audible playback
         *  - `track_play_counts` — per-track Refrain accumulator
         *  - `album_play_counts` — per-album Refrain accumulator
         *  - `artist_play_counts` — per-artist Refrain accumulator
         *
         * All CREATE TABLE statements include DEFAULT clauses for non-nullable counter
         * columns (lawful here — the no-DEFAULT constraint applies only to ALTER TABLE
         * ADD COLUMN).
         * Column names are camelCase to match Room's default entity-field → column-name
         * mapping (no @ColumnInfo overrides on these entities).
         */
        val MIGRATION_21_22 = object : Migration(21, 22) {
            override fun migrate(db: SupportSQLiteDatabase) {

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `playback_intervals` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`startTs` INTEGER NOT NULL, " +
                        "`endTs` INTEGER NOT NULL, " +
                        "`audibleMs` INTEGER NOT NULL, " +
                        "`badgeState` TEXT NOT NULL, " +
                        "`formatBucket` TEXT NOT NULL, " +
                        "`depthBits` INTEGER, " +
                        "`dacVidPid` TEXT, " +
                        "`trackId` INTEGER, " +
                        "`albumId` TEXT, " +
                        "`artistId` TEXT, " +
                        "`endCause` TEXT NOT NULL, " +
                        "`eqMasterOn` INTEGER NOT NULL DEFAULT 0, " +
                        "`convolverActive` INTEGER NOT NULL DEFAULT 0, " +
                        "`hourBucketLocal` TEXT NOT NULL, " +
                        "`dayKey` TEXT NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playback_intervals_trackId` " +
                        "ON `playback_intervals` (`trackId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playback_intervals_albumId` " +
                        "ON `playback_intervals` (`albumId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playback_intervals_artistId` " +
                        "ON `playback_intervals` (`artistId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playback_intervals_dayKey` " +
                        "ON `playback_intervals` (`dayKey`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_playback_intervals_dacVidPid` " +
                        "ON `playback_intervals` (`dacVidPid`)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `dac_bindings` (" +
                        "`vidPid` TEXT NOT NULL, " +
                        "`friendlyName` TEXT, " +
                        "`firstSeenTs` INTEGER NOT NULL, " +
                        "`lastSeenTs` INTEGER NOT NULL, " +
                        "`bindCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`totalAudibleMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`bpAudibleMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`nativeDsdAudibleMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`dsdAudibleMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`hiResAudibleMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`tailoredAudibleMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`convolverTailCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`recoverableFaultCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`mostHeardFormatBucket` TEXT, " +
                        "`formatBucketCountsJson` TEXT, " +
                        "PRIMARY KEY(`vidPid`))"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `engine_counters` (" +
                        "`id` INTEGER NOT NULL, " +
                        "`installFirstRunTs` INTEGER NOT NULL, " +
                        "`totalAudibleMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`tracksStarted` INTEGER NOT NULL DEFAULT 0, " +
                        "`tracksHeardWhole` INTEGER NOT NULL DEFAULT 0, " +
                        "`calendarDayStreakCurrent` INTEGER NOT NULL DEFAULT 0, " +
                        "`calendarDayStreakBest` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastAudibleDayKey` TEXT, " +
                        "`longestSessionMs` INTEGER NOT NULL DEFAULT 0, " +
                        "`bpCompletionCountLifetime` INTEGER NOT NULL DEFAULT 0, " +
                        "`bpStreakCurrent` INTEGER NOT NULL DEFAULT 0, " +
                        "`bpStreakBest` INTEGER NOT NULL DEFAULT 0, " +
                        "`recoverableFaultCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`integrityOpenCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`codexViewCount` INTEGER NOT NULL DEFAULT 0, " +
                        "`integrityLastCountTs` INTEGER NOT NULL DEFAULT 0, " +
                        "`codexLastCountTs` INTEGER NOT NULL DEFAULT 0, " +
                        "`lifetimeMaxLibrarySize` INTEGER NOT NULL DEFAULT 0, " +
                        "`lifetimeMaxLosslessRatioX10000` INTEGER NOT NULL DEFAULT 0, " +
                        "`lifetimeMaxDsdRatioX10000` INTEGER NOT NULL DEFAULT 0, " +
                        "`oneShotLosslessCatalogAtTs` INTEGER, " +
                        "`oneShotDsdRichCatalogAtTs` INTEGER, " +
                        "`oneShotFirstWatchAtTs` INTEGER, " +
                        "`oneShotTenTapsAtTs` INTEGER, " +
                        "PRIMARY KEY(`id`))"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `daily_audible_marker` (" +
                        "`dayKey` TEXT NOT NULL, " +
                        "`firstAudibleTs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`dayKey`))"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `track_play_counts` (" +
                        "`trackId` INTEGER NOT NULL, " +
                        "`returns` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastReturnedDay` TEXT NOT NULL, " +
                        "`lastReturnedTs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`trackId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_track_play_counts_returns_lastReturnedTs` " +
                        "ON `track_play_counts` (`returns` DESC, `lastReturnedTs` DESC)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `album_play_counts` (" +
                        "`albumId` TEXT NOT NULL, " +
                        "`returns` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastReturnedDay` TEXT NOT NULL, " +
                        "`lastReturnedTs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`albumId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_album_play_counts_returns_lastReturnedTs` " +
                        "ON `album_play_counts` (`returns` DESC, `lastReturnedTs` DESC)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `artist_play_counts` (" +
                        "`artistId` TEXT NOT NULL, " +
                        "`returns` INTEGER NOT NULL DEFAULT 0, " +
                        "`lastReturnedDay` TEXT NOT NULL, " +
                        "`lastReturnedTs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`artistId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_artist_play_counts_returns_lastReturnedTs` " +
                        "ON `artist_play_counts` (`returns` DESC, `lastReturnedTs` DESC)"
                )
            }
        }

        /**
         * Sanctum-table swap (schema 23).
         *
         * Drops the seven denormalized counter
         * tables built by MIGRATION_21_22 and creates the event-log spine
         * `sanctum_events`. The
         * library cache (songs, scan-dir cache, logical-song memberships,
         * dedup overrides, library roots) is UNTOUCHED.
         *
         * **Crash failure mode:** any schema-hash
         * mismatch between this script's resulting state and Room's expected
         * v23 hash will throw IllegalStateException at app startup for any
         * device upgrading from v22. `fallbackToDestructiveMigration` does
         * NOT rescue from a registered-migration validation failure (see the
         * post-addMigrations doctrine block below). Library cache survives
         * the crash; resolution is to fix the script and redeploy.
         *
         * CREATE TABLE column order, NOT NULL discipline, and the five
         * declared indices mirror Room's canonical output for
         * [SanctumEventEntity]. Note: `idx_session_start_ts` is a plain prefix
         * index on `(axis, startTs)`, not a SQLite partial index
         * (`WHERE axis = 'session'`), because Room's `@Index` annotation cannot
         * express partial indices; both the entity and this migration declare
         * the plain index, so Room's identity-hash check sees identical schemas.
         */
        val MIGRATION_22_23 = object : Migration(22, 23) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `engine_counters`")
                db.execSQL("DROP TABLE IF EXISTS `dac_bindings`")
                db.execSQL("DROP TABLE IF EXISTS `playback_intervals`")
                db.execSQL("DROP TABLE IF EXISTS `daily_audible_marker`")
                db.execSQL("DROP TABLE IF EXISTS `track_play_counts`")
                db.execSQL("DROP TABLE IF EXISTS `album_play_counts`")
                db.execSQL("DROP TABLE IF EXISTS `artist_play_counts`")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sanctum_events` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`startTs` INTEGER NOT NULL, " +
                        "`endTs` INTEGER NOT NULL, " +
                        "`dayKey` TEXT NOT NULL, " +
                        "`axis` TEXT NOT NULL, " +
                        "`value` TEXT NOT NULL, " +
                        "`intValue` INTEGER, " +
                        "`songId` INTEGER, " +
                        "`albumId` INTEGER, " +
                        "`artistId` TEXT, " +
                        "`deviceKey` TEXT, " +
                        "`localHour` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_axis_value` " +
                        "ON `sanctum_events` (`axis`, `value`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_dayKey` " +
                        "ON `sanctum_events` (`dayKey`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_deviceKey` " +
                        "ON `sanctum_events` (`deviceKey`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_songId` " +
                        "ON `sanctum_events` (`songId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_session_start_ts` " +
                        "ON `sanctum_events` (`axis`, `startTs`)"
                )
            }
        }

        /**
         * Squashed schema 23 → 24.
         *
         * **Squash rationale:** the five prior internal-dev schema versions 24/25/26/27/28
         * were never released. Last shipped version was 1.4a (versionCode 58, schema 23).
         * Every intermediate "schema bump" was internal-dev bookkeeping
         * that would otherwise have required full release discipline (per-step Migration test,
         * sweep-test release-gate bump, Sanctum survival guard, cascade-grep) for zero users on
         * intermediate versions. This squash collapses the five-hop chain into the one migration
         * body an actual upgrading user executes (v23 → v24). v24 was staged but unshipped when
         * three Sanctum-surface tables were added to this body; the field cohort is on v23, so
         * users see one clean 23 → 24 hop.
         *
         * **Aggregate delta:**
         *
         * 1. songs:
         *    - ADD `lastEnrichedDateModified` INTEGER — idempotency gate for the tag-enrichment pass.
         *    - ADD `genre` TEXT, `composer` TEXT, `compilation` INTEGER, `bpm` INTEGER,
         *      `initialKey` TEXT.
         *    - CREATE INDEX on `genre` and `compilation` (SongEntity declares @Index for both;
         *      identity-hash validation requires them, so every declared index needs its explicit
         *      CREATE INDEX here).
         *    - The sentinel-reset `UPDATE songs SET lastEnrichedDateModified = NULL` is OMITTED:
         *      at v23, no row has `lastEnrichedDateModified` at all (column doesn't exist), so the
         *      ALTER TABLE ADD COLUMN above lands every row at NULL by default. A reset would be
         *      meaningful only for users who had been on an unreleased v24; no such cohort exists.
         *
         * 2. CREATE TABLE shelf_materializations (all 19 final-shape columns, including the 9
         *    context-snapshot columns: matchedVibeSlug, composerForTitle, genreForTitle,
         *    anchorAlbumCount; topFateCountAtMaterialization, topAnchorDensityAtMaterialization,
         *    composerPlays30d, longestLapseDaysAtMaterialization, genrePlays30d), plus
         *    shelf_appearances and shelf_materialization_trace, and all declared indices
         *    (slug+dayKey+chunk UNIQUE, slug+songId, dayKey, slug+dayKey on trace).
         *
         * 3. CREATE TABLE sanctum_relic_art, sanctum_song_witness and sanctum_reconciler_memo
         *    (the Sanctum-surface cornerstone-art snapshot, per-fingerprint witness snapshot and
         *    loss-detection intermediate state).
         *
         * **Sanctum safety:** `sanctum_events` is UNTOUCHED. INVIOLATE. The squashed
         * body issues zero statements that name `sanctum_events`. Migration23_24Test
         * seeds a `sanctum_events` row pre-migration and asserts it survives row-for-row.
         *
         * **Body not wrapped in try/catch** (crash-loud discipline): SQLite errors propagate
         * as `IllegalStateException`, not silent destructive cascade.
         *
         * **CREATE statements verbatim** from app/schemas/.../24.json (Room-exported on
         * post-squash clean build). Identity-hash mismatch on first launch = crash.
         */
        val MIGRATION_23_24 = object : Migration(23, 24) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `lastEnrichedDateModified` INTEGER")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `genre` TEXT")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `composer` TEXT")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `compilation` INTEGER")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `bpm` INTEGER")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `initialKey` TEXT")

                // songs: 2 new indices (load-bearing per Room identity-hash)
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_genre` ON `songs` (`genre`)")
                db.execSQL("CREATE INDEX IF NOT EXISTS `index_songs_compilation` ON `songs` (`compilation`)")

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `shelf_materializations` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`slug` TEXT NOT NULL, " +
                        "`dayKey` TEXT NOT NULL, " +
                        "`chunk` TEXT NOT NULL, " +
                        "`songIds` TEXT NOT NULL, " +
                        "`hidden` INTEGER NOT NULL, " +
                        "`hiddenReason` TEXT, " +
                        "`materializedAtMs` INTEGER NOT NULL, " +
                        "`wagerModeBySongId` TEXT, " +
                        "`firstRenderDayKey` TEXT, " +
                        "`matchedVibeSlug` TEXT, " +
                        "`composerForTitle` TEXT, " +
                        "`genreForTitle` TEXT, " +
                        "`anchorAlbumCount` INTEGER, " +
                        "`topFateCountAtMaterialization` INTEGER, " +
                        "`topAnchorDensityAtMaterialization` INTEGER, " +
                        "`composerPlays30d` INTEGER, " +
                        "`longestLapseDaysAtMaterialization` INTEGER, " +
                        "`genrePlays30d` INTEGER)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS " +
                        "`index_shelf_materializations_slug_dayKey_chunk` " +
                        "ON `shelf_materializations` (`slug`, `dayKey`, `chunk`)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `shelf_appearances` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`slug` TEXT NOT NULL, " +
                        "`songId` INTEGER NOT NULL, " +
                        "`dayKey` TEXT NOT NULL)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_shelf_appearances_slug_songId` " +
                        "ON `shelf_appearances` (`slug`, `songId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_shelf_appearances_dayKey` " +
                        "ON `shelf_appearances` (`dayKey`)"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `shelf_materialization_trace` (" +
                        "`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`slug` TEXT NOT NULL, " +
                        "`dayKey` TEXT NOT NULL, " +
                        "`songId` INTEGER NOT NULL, " +
                        "`componentScores` TEXT NOT NULL, " +
                        "`fatigue` REAL NOT NULL, " +
                        "`finalScore` REAL NOT NULL, " +
                        "`dropReason` TEXT)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_shelf_materialization_trace_slug_dayKey` " +
                        "ON `shelf_materialization_trace` (`slug`, `dayKey`)"
                )


                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sanctum_relic_art` (" +
                        "`relicKey` TEXT NOT NULL, " +
                        "`songId` INTEGER, " +
                        "`thumbnailBlob` BLOB, " +
                        "`capturedTs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`relicKey`))"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sanctum_song_witness` (" +
                        "`fingerprint` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`artist` TEXT, " +
                        "`lastWitnessTs` INTEGER NOT NULL, " +
                        "`lastWitnessedSongId` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`fingerprint`))"
                )

                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sanctum_reconciler_memo` (" +
                        "`fingerprint` TEXT NOT NULL, " +
                        "`firstMissingTs` INTEGER NOT NULL, " +
                        "`consecutiveMissingScans` INTEGER NOT NULL, " +
                        "`lastScanTs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`fingerprint`))"
                )
            }
        }

        /**
         * Schema 24 → 25.
         *
         * Strictly additive ALTER TABLE ADD COLUMN on `library_root`. Adds
         * `volumeUuid TEXT` (nullable) — the stable `StorageVolume.uuid` for
         * each SAF grant, supporting mount-rotation recovery and identity
         * anchoring for hub-connected external storage.
         *
         * **UUID-null first-class:** every pre-migration row lands with NULL
         * (implicit SQLite default for added nullable columns). No row is
         * deleted, updated, or inferred as corrupt on this basis. NULL rows
         * anchor by `treeUri` alone — which is the existing correct behaviour.
         *
         * **No sanctum_events touch:** this migration operates exclusively on
         * `library_root`. All Sanctum-surface tables (`sanctum_events`,
         * `sanctum_relic_art`, `sanctum_song_witness`) and all library-cache
         * tables are structurally unchanged.
         *
         * **Wiring is load-bearing:** this migration is appended to
         * `addMigrations(...)` below. Omitting that append causes Room to find
         * no v24→v25 path and fall through to
         * `fallbackToDestructiveMigration(dropAllTables = true)`, which would
         * nuke `sanctum_events` — the listener's unrebuildable lifetime history.
         */
        val MIGRATION_24_25 = object : Migration(24, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE library_root ADD COLUMN volumeUuid TEXT")
            }
        }

        /**
         * Schema 25 → 27.
         *
         * **Version-number note:** targets v27, NOT v26. Version 26 is permanently
         * retired — it was a never-shipped experimental dev-only schema (`sanctum_relic_art`
         * title/artist columns, reverted by [MIGRATION_26_25]). Reusing 26 for this
         * unrelated `songs`-table change would collide on Room's schema-identity hash for
         * any device that transiently ran the old experimental build. This migration
         * hops 25 → 27 directly; devices on the reverted-to-25 state (the [MIGRATION_26_25]
         * downgrade target) traverse this hop normally.
         *
         * Strictly additive `ALTER TABLE ADD COLUMN` on `songs`: four nullable
         * discriminator columns feeding the release-level album-identity cascade
         * (`albumMbid`/`albumMedia`/`albumVersion`/`albumCatalogNumber` — MusicBrainz
         * release id / release-media / release-version-or-subtitle / catalog-number,
         * ranked 1..4). No other table touched; `sanctum_events` untouched.
         *
         * **Sentinel reset is REQUIRED — not merely the four new `IS NULL` arms.**
         * An already-fully-enriched row has `lastEnrichedDateModified ==
         * dateModified` (sentinel MATCHED). [SongDao.tagEnrichmentCandidates]'s
         * predicate is `sentinelGate(...) AND tagAxisClause(...)` — **both** clauses
         * must fire. A matched sentinel makes `sentinelGate` false regardless of how
         * many tag-axis arms (including the four new ones) would fire — the row is
         * excluded from `AND` short-circuit BEFORE the widened tag-axis clause is ever
         * consulted. Without resetting the sentinel, the four new `IS NULL` arms alone
         * are inert for the already-enriched cohort: silent, permanent non-delivery,
         * closed here at the migration layer. Precedent: the squashed `MIGRATION_23_24`
         * used the identical mechanism for its five-axis tag widening (a column that
         * didn't previously exist lands every pre-existing row's sentinel at NULL by
         * construction — this migration makes that reset explicit since
         * `lastEnrichedDateModified` already exists as a column here).
         *
         * **Null-first-class for the four new columns:** every pre-migration row
         * lands with NULL (implicit SQLite default for added nullable columns). No
         * row is deleted or its tag values altered — only the staleness sentinel is
         * reset, which is the documented re-eligibility mechanism (see
         * [SongEntity.lastEnrichedDateModified] KDoc).
         *
         * **Wiring is load-bearing:** this migration is appended to
         * `addMigrations(...)` below. Omitting that append causes Room to find no
         * v25→v27 path and fall through to
         * `fallbackToDestructiveMigration(dropAllTables = true)`, which would nuke
         * `sanctum_events` — the listener's unrebuildable lifetime history.
         */
        val MIGRATION_25_27 = object : Migration(25, 27) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `albumMbid` TEXT")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `albumMedia` TEXT")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `albumVersion` TEXT")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `albumCatalogNumber` TEXT")
                // Sentinel reset — required for already-enriched rows to re-enter the
                // tagEnrichmentCandidates predicate (see KDoc above).
                db.execSQL("UPDATE `songs` SET `lastEnrichedDateModified` = NULL")
            }
        }

        /**
         * Schema 27 → 28.
         *
         * Strictly additive `ALTER TABLE ADD COLUMN` on `sanctum_events`: two nullable
         * display columns (`albumDisplayName` TEXT, `albumDisplayArtist` TEXT) that
         * forward-denormalize the live album identity at session-open. The album-identity
         * discriminator cascade re-keys `songs.albumId` so retagged editions split into
         * distinct albumIds; that orphans the FROZEN, denormalized `sanctum_events.albumId`
         * — a Refrain entry for a re-split cohort would vanish under the live-join. These
         * two columns let the Refrain resolve display from the stored string instead, so it
         * survives a future re-key. Rows from before this migration carry NULL (the column
         * did not exist) and degrade to a live-join fallback, then null-drop — never
         * misattribution (historical loss for those rows is accepted).
         *
         * **Sanctum inviolate ACROSS the migration:** this is an ADD COLUMN on the Sanctum
         * spine. Every existing `sanctum_events` row is byte-preserved — SQLite `ALTER TABLE
         * ADD COLUMN` mutates only the table schema, filling the new columns with NULL on
         * existing rows without rewriting them. No row is dropped, no value altered.
         *
         * **No `DEFAULT NULL` clause** — Room's canonical CREATE TABLE for nullable TEXT
         * columns omits the explicit default; retaining `DEFAULT NULL` would fail
         * `validateMigration` schema-identity-hash against 28.json.
         *
         * **Body not wrapped in try/catch** (crash-loud discipline): SQLite errors propagate
         * as `IllegalStateException`, not silent destructive cascade.
         *
         * **Co-bump discipline (load-bearing):** because this touches an archived
         * Sanctum-surface table, `SanctumArchive.CURRENT_SCHEMA_VERSION` bumps 24 → 25 and a
         * paired named mapper step (`Hop24to25`) is added to `SanctumArchiveIo.preview` in
         * the same change. See the `SanctumArchive.CURRENT_SCHEMA_VERSION` KDoc.
         *
         * **Wiring is load-bearing:** appended to `addMigrations(...)` below. Omitting that
         * append causes Room to find no v27→v28 path and fall through to
         * `fallbackToDestructiveMigration(dropAllTables = true)`, which would nuke
         * `sanctum_events` — the listener's unrebuildable lifetime history.
         */
        val MIGRATION_27_28 = object : Migration(27, 28) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `sanctum_events` ADD COLUMN `albumDisplayName` TEXT")
                db.execSQL("ALTER TABLE `sanctum_events` ADD COLUMN `albumDisplayArtist` TEXT")
            }
        }

        /**
         * **Schema 28 → 29.**
         *
         * Adds ONE nullable column to `sanctum_events`: `songFingerprint TEXT`. Mirrors
         * [MIGRATION_27_28]'s ALTER TABLE ADD COLUMN shape exactly — strictly additive,
         * no existing column altered, no existing row rewritten (Sanctum-inviolate).
         * Also creates the `idx_songFingerprint` index declared on
         * [com.voxmachinaaudio.player.data.db.sanctum.SanctumEventEntity] — Room
         * migrations must materialize every index declared in the target-version entity
         * shape; omitting the CREATE INDEX here would leave the on-disk schema hash
         * mismatched against `29.json` and fail Room's identity-hash validation at
         * startup.
         *
         * **Body not wrapped in try/catch** (crash-loud discipline, same posture as
         * [MIGRATION_27_28]): SQLite errors propagate as [IllegalStateException], not
         * silent destructive cascade.
         *
         * **Co-bump discipline (load-bearing):** because this touches an archived
         * Sanctum-surface table, `SanctumArchive.CURRENT_SCHEMA_VERSION` bumps 25 → 26
         * and a paired named mapper step (`Hop25to26`) is added to
         * `SanctumArchiveIo.preview` in the same change. See the
         * `SanctumArchive.CURRENT_SCHEMA_VERSION` KDoc.
         *
         * **Wiring is load-bearing:** appended to `addMigrations(...)` below. Omitting
         * that append causes Room to find no v28→v29 path and fall through to
         * `fallbackToDestructiveMigration(dropAllTables = true)`, which would nuke
         * `sanctum_events` — the listener's unrebuildable lifetime history.
         */
        val MIGRATION_28_29 = object : Migration(28, 29) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `sanctum_events` ADD COLUMN `songFingerprint` TEXT")
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `idx_songFingerprint` " +
                        "ON `sanctum_events` (`songFingerprint`)"
                )
            }
        }

        /**
         * **Schema 29 → 30.**
         *
         * Creates TWO new tables:
         *  - `loudness_measurements` — the per-file EBU R128 measurement
         *    cache backing Loudness Normalization.
         *  - `loudness_scan_failures` — the retry-parking ledger backing
         *    the BACKFILL work-list's unreadable-file exclusion.
         *
         * This body ALSO: (a) adds two nullable columns to the EXISTING
         * `songs` table — `albumBarcode` (rank 2 of the album-identity discriminator
         * cascade) and `recordLabel` (display-only, never enters the identity path);
         * (b) resets the tag-enrichment staleness sentinel
         * (`UPDATE songs SET lastEnrichedDateModified = NULL`) so the
         * installed base actually re-enters [SongDao.tagEnrichmentCandidates] and
         * receives the two new columns — same two-part mechanism (arms + sentinel
         * reset) as [MIGRATION_25_27], same reason: the predicate's two top-level
         * clauses are AND-ed, so widened `IS NULL` arms alone are inert against an
         * already-matched sentinel. So this migration is NOT purely additive to new
         * tables only.
         *
         * `loudness_scan_failures` is part of this v30 body rather than a hop of its own:
         * schema versions bump at release tags, and no device ever ran a separate hop for it
         * in the field (shipped floor v29).
         *
         * **Table-shape delta:** the two new tables (`loudness_measurements`,
         * `loudness_scan_failures`) are purely additive CREATE TABLE with no
         * existing-row impact. The `songs` ALTER TABLE ADD COLUMN pair is also
         * additive at the column level (no existing column altered, no row
         * dropped) — but the accompanying sentinel-reset UPDATE DOES rewrite
         * every existing `songs` row's `lastEnrichedDateModified` value to NULL.
         * This is the same class of mutation [MIGRATION_25_27] performs on
         * `songs` and does not touch `sanctum_events`.
         *
         * **Not a Sanctum-surface change.** None of the touched tables is
         * `sanctum_events` or one of its archived siblings (`sanctum_relic_art` /
         * `sanctum_song_witness` / `sanctum_reconciler_memo`) —
         * `SanctumArchive.CURRENT_SCHEMA_VERSION` is UNCHANGED by this bump
         * and no `SanctumArchiveIo.preview` mapper step is added.
         * `sanctum_events` remains untouched and inviolate.
         *
         * **CREATE TABLE column order / NOT NULL discipline:**
         *  - `loudness_measurements` mirrors [LoudnessMeasurementEntity]'s
         *    declared shape: `songId` PK (INTEGER NOT NULL, no
         *    AUTOINCREMENT — the id is supplied by the caller, the live
         *    library's own `songs.id`); `fingerprint` NOT NULL; the four
         *    remaining anchor columns nullable per the entity;
         *    `integratedLufs`/`truePeakDbtp`/`measuredAtMs` NOT NULL
         *    (non-nullable Kotlin properties); `provenance` stored as TEXT
         *    (Room's canonical enum-name mapping); `reverifyPending` INTEGER
         *    NOT NULL (Room's canonical Boolean mapping).
         *  - `loudness_scan_failures` mirrors `LoudnessScanFailureEntity`'s
         *    declared shape: `songId` PK (INTEGER NOT NULL, same
         *    caller-supplied-id convention); `failCount` INTEGER NOT NULL;
         *    `lastFailedAtMs` INTEGER NOT NULL; `parked` INTEGER NOT NULL
         *    (Room's canonical Boolean mapping). No indices beyond the
         *    implicit PK index — every production read is a PK point-lookup
         *    (`findBySongId`) or an unindexed `COUNT(*) WHERE parked = 1`
         *    aggregate over what is expected to be a small table (the
         *    unreadable-file cohort, not the library).
         *
         * Both are brand-new empty tables, not ALTER TABLE ADD COLUMN, so
         * there is no pre-existing-row default-value concern for either.
         *
         * **Index:** the composite `(fingerprint, bitDepth, sampleRate, mimeType)`
         * index declared on [LoudnessMeasurementEntity] is created explicitly
         * here — Room's identity-hash validation requires every index declared
         * in the target-version entity shape to exist on-disk (house rule: a
         * Room `@Index` annotation requires the matching explicit `CREATE INDEX`
         * in the migration SQL, or the schema drifts — precedent
         * [MIGRATION_28_29]'s `idx_songFingerprint`).
         *
         * **Body not wrapped in try/catch** (crash-loud discipline, same posture
         * as every migration above): SQLite errors propagate as
         * [IllegalStateException], not silent destructive cascade.
         *
         * **`songs` ALTER TABLE + sentinel reset:**
         * two nullable `ALTER TABLE songs ADD COLUMN` statements
         * (`albumBarcode`, `recordLabel`) plus the unconditional
         * `UPDATE songs SET lastEnrichedDateModified = NULL` sentinel reset —
         * the same shape as [MIGRATION_25_27]. Every pre-migration
         * `songs` row lands with NULL on both new columns (implicit SQLite
         * default for `ADD COLUMN`); no row is dropped, no other column
         * altered — only the staleness sentinel is reset, which is the
         * documented re-eligibility mechanism (see
         * [SongEntity.lastEnrichedDateModified] KDoc,
         * [SongDao.tagEnrichmentCandidates] KDoc).
         *
         * **Wiring is load-bearing:** appended to `addMigrations(...)` below.
         * Omitting that append causes Room to find no v29→v30 path and fall
         * through to `fallbackToDestructiveMigration(dropAllTables = true)`,
         * which would nuke `sanctum_events` — the listener's unrebuildable
         * lifetime history.
         *
         * **Dev-device warning:** any dev/test device that already ran an earlier
         * v30 body (one that left `songs` untouched) will NOT re-run this
         * migration — Room keys strictly on version-number transitions, not
         * migration-body content. Such a device's on-disk schema no longer
         * matches this file's exported `30.json`, so Room's identity-hash
         * validation fails at startup. `fallbackToDestructiveMigration
         * (dropAllTables = true)` IS configured below but does NOT fire on a
         * same-version identity-hash mismatch (see the note at
         * `fallbackToDestructiveMigration` below) — the failure mode is a crash
         * ([IllegalStateException]), not a silent Sanctum nuke. Remediation:
         * uninstall/reinstall any dev-fleet device that ran the earlier
         * v30 build.
         */
        val MIGRATION_29_30 = object : Migration(29, 30) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `loudness_measurements` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`fingerprint` TEXT NOT NULL, " +
                        "`bitDepth` INTEGER, " +
                        "`sampleRate` INTEGER, " +
                        "`mimeType` TEXT, " +
                        "`fileSize` INTEGER, " +
                        "`integratedLufs` REAL NOT NULL, " +
                        "`truePeakDbtp` REAL NOT NULL, " +
                        "`measuredAtMs` INTEGER NOT NULL, " +
                        "`provenance` TEXT NOT NULL, " +
                        "`reverifyPending` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_loudness_measurements_fingerprint_bitDepth_sampleRate_mimeType` " +
                        "ON `loudness_measurements` (`fingerprint`, `bitDepth`, `sampleRate`, `mimeType`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `loudness_scan_failures` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`failCount` INTEGER NOT NULL, " +
                        "`lastFailedAtMs` INTEGER NOT NULL, " +
                        "`parked` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`))"
                )
                // Two nullable columns on the EXISTING `songs` table (same shape as
                // MIGRATION_25_27); the sentinel reset follows below.
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `albumBarcode` TEXT")
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `recordLabel` TEXT")
                // Sentinel reset — required for already-enriched rows to re-enter the
                // tagEnrichmentCandidates predicate (see KDoc above and
                // MIGRATION_25_27's identical precedent).
                db.execSQL("UPDATE `songs` SET `lastEnrichedDateModified` = NULL")
            }
        }

        /**
         * **Schema 30 → 31 — storage and provenance schema for tag enrichment.**
         *
         * Additive-only: no DROP, existing Sanctum rows untouched. See
         * [Migration30_31Test] for the required Sanctum-survival assertion.
         *
         * Creates THREE new tables (a fourth, `sidecar_art_backup`,
         * is documented at its own site further down in this method body):
         *  - `enrichment_records` (the applied-overlay + complete original-tag
         *    backup record) — mirrors
         *    [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity]'s
         *    declared shape: `songId` PK (INTEGER NOT NULL, no AUTOINCREMENT —
         *    caller-supplied `songs.id`, same convention as
         *    `loudness_measurements`); `fingerprint` NOT NULL; the four remaining
         *    anchor columns nullable; `backupTagBlob` BLOB NOT NULL (Room's
         *    canonical `ByteArray` mapping); `backupCapturedAtMs` INTEGER NOT
         *    NULL; `appliedFieldsJson`/`appliedProvenanceJson`/`appliedAtMs`/
         *    `lastRevertedAtMs` all nullable (class KDoc: null until the write
         *    lands / revert). Also carries nullable `batchId` TEXT — the
         *    batch-undo group key
         *    ([com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity.batchId]
         *    KDoc). Rows written before it existed read back NULL.
         *  - `pending_enrichment` (the work-queue row) — mirrors
         *    [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity]'s
         *    declared shape: `songId` PK (INTEGER NOT NULL, same caller-supplied-id
         *    convention); `stage` TEXT NOT NULL (Room's canonical enum-name
         *    mapping); `recordingMbid`/`lastAttemptAtMs`/`failureReason` nullable;
         *    `attemptCount` INTEGER NOT NULL (defaults 0 in Kotlin, no SQL DEFAULT
         *    clause per the ALTER-TABLE-vs-CREATE-TABLE distinction below);
         *    `createdAtMs`/`updatedAtMs` INTEGER NOT NULL; nullable TEXT
         *    `fetchedTitle`/`fetchedArtist` — the MusicBrainz recording-level metadata
         *    `EnrichmentVerdictClassifier`'s `FieldComparison.fetchedValue` needs
         *    for TITLE/ARTIST. No disc/track columns. The release-scoped fields
         *    (`releaseMbid`, `fetchedAlbum`/`fetchedAlbumArtist`/`fetchedYear`/
         *    `artLocator`) live on `enrichment_candidate` below, the release-scoped half
         *    of the grain split — see
         *    [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity]'s
         *    own class KDoc (release-scoped fields live in exactly ONE place).
         *  - `enrichment_candidate` — mirrors
         *    [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity]'s
         *    declared shape: composite PRIMARY KEY `(songId, rank)` (no surrogate
         *    autogen id — that class's own idempotent-on-resume argument);
         *    `releaseMbid` TEXT NOT NULL; `fetchedAlbum`/`fetchedAlbumArtist`/
         *    `fetchedYear`/`artLocator` nullable; a declared FOREIGN KEY to
         *    `pending_enrichment.songId` with `ON DELETE CASCADE` (Room's canonical
         *    shape for `@ForeignKey(onDelete = CASCADE)`).
         *
         * All three are brand-new empty tables — CREATE TABLE, not ALTER TABLE ADD
         * COLUMN — so there is no pre-existing-row default-value concern for
         * any of them (the "no DEFAULT clause on ALTER TABLE ADD COLUMN" constraint
         * does not apply here; CREATE TABLE may declare defaults freely, but
         * Room's own canonical output for these entities does not use SQL-level
         * defaults for non-nullable Kotlin-defaulted fields like `attemptCount`,
         * matching precedent e.g. `loudness_scan_failures.failCount`).
         *
         * **Indices:** the composite `(fingerprint, bitDepth, sampleRate, mimeType)`
         * index declared on [com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity]
         * (same four-column leading edge as `loudness_measurements`' own index), the
         * single-column `(stage)` index declared on
         * [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity],
         * and the single-column `(songId)` index declared on
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentCandidateEntity]
         * (the FK column — Room's own FK-index-advisory) are all created explicitly
         * here — Room's identity-hash validation requires every index declared in
         * the target-version entity shape to exist on-disk (house rule, precedent
         * [MIGRATION_28_29]'s `idx_songFingerprint`).
         *
         * **Not a Sanctum-surface change.** None of the new tables is `sanctum_events`
         * or one of its archived siblings; `SanctumArchive.CURRENT_SCHEMA_VERSION`
         * is UNCHANGED by this bump and no `SanctumArchiveIo.preview` mapper step
         * is added. `sanctum_events` remains untouched and inviolate —
         * [Migration30_31Test] asserts a seeded `sanctum_events` row survives this
         * migration byte-for-byte unchanged.
         *
         * **Body not wrapped in try/catch** (crash-loud discipline, same posture
         * as every migration above): SQLite errors propagate as
         * [IllegalStateException], not silent destructive cascade.
         *
         * **Wiring is load-bearing:** appended to `addMigrations(...)` below.
         * Omitting that append causes Room to find no v30→v31 path and fall
         * through to `fallbackToDestructiveMigration(dropAllTables = true)`,
         * which would nuke `sanctum_events` — the listener's unrebuildable
         * lifetime history.
         */
        val MIGRATION_30_31 = object : Migration(30, 31) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `enrichment_records` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`fingerprint` TEXT NOT NULL, " +
                        "`bitDepth` INTEGER, " +
                        "`sampleRate` INTEGER, " +
                        "`mimeType` TEXT, " +
                        "`fileSize` INTEGER, " +
                        // `backupTagBlob`/`backupCapturedAtMs` are nullable: a sidecar-carrier ART
                        // accept mints a minimal anchoring row with NO text-tag backup (there is
                        // nothing to back up), and fabricating one would be dishonest. See
                        // EnrichmentEntity.backupTagBlob's own KDoc for the full "why".
                        "`backupTagBlob` BLOB, " +
                        "`backupCapturedAtMs` INTEGER, " +
                        "`appliedFieldsJson` TEXT, " +
                        "`appliedProvenanceJson` TEXT, " +
                        "`appliedAtMs` INTEGER, " +
                        "`lastRevertedAtMs` INTEGER, " +
                        // `batchId` is the batch-undo group key EnrichmentEntity.batchId declares.
                        // Nullable: rows written before it existed get NULL, matching every other
                        // forward-path column's own absent-until-written posture.
                        "`batchId` TEXT, " +
                        "PRIMARY KEY(`songId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_enrichment_records_fingerprint_bitDepth_sampleRate_mimeType` " +
                        "ON `enrichment_records` (`fingerprint`, `bitDepth`, `sampleRate`, `mimeType`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_enrichment` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`stage` TEXT NOT NULL, " +
                        "`fingerprint` TEXT, " +
                        "`recordingMbid` TEXT, " +
                        // `score` — AcoustID's match-confidence (PendingEnrichmentEntity.score).
                        "`score` REAL, " +
                        // PendingEnrichmentEntity `fetched*` columns — the MusicBrainz
                        // recording-level metadata (title/artist) EnrichmentVerdictClassifier's
                        // FieldComparison.fetchedValue needs.
                        //
                        // The release-scoped fields (`releaseMbid`, `fetchedAlbum`,
                        // `fetchedAlbumArtist`, `fetchedYear`, `artLocator`) live on the
                        // `enrichment_candidate` table below, not here. See
                        // EnrichmentCandidateEntity's own class KDoc for the grain-split
                        // rationale (release-scoped fields live in exactly ONE place). Disc/track
                        // have no columns.
                        "`fetchedTitle` TEXT, " +
                        "`fetchedArtist` TEXT, " +
                        "`attemptCount` INTEGER NOT NULL, " +
                        "`lastAttemptAtMs` INTEGER, " +
                        "`failureReason` TEXT, " +
                        "`createdAtMs` INTEGER NOT NULL, " +
                        "`updatedAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pending_enrichment_stage` " +
                        "ON `pending_enrichment` (`stage`)"
                )
                // `enrichment_candidate`, the release-scoped half of the grain split
                // (EnrichmentCandidateEntity's own class KDoc). Composite PRIMARY KEY
                // (songId, rank) — no surrogate autogen id; see that class's own
                // idempotent-on-resume argument. A declared FOREIGN KEY to
                // pending_enrichment.songId with ON DELETE CASCADE (Room's own generated
                // shape for @ForeignKey(onDelete = CASCADE)) — a deleted pending_enrichment
                // row takes its candidate set with it. Purely additive — no existing table
                // touched, Sanctum untouched.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `enrichment_candidate` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`releaseMbid` TEXT NOT NULL, " +
                        "`fetchedAlbum` TEXT, " +
                        "`fetchedAlbumArtist` TEXT, " +
                        "`fetchedYear` TEXT, " +
                        // `releaseGroupMbid` — this release's PARENT release-group id, so the ART
                        // stage can run the release→release-group art fallback
                        // (EnrichmentCandidateEntity's own class KDoc). Nullable: honest absence;
                        // rows written before it existed read NULL, matching every other
                        // forward-path column's own absent-until-written posture.
                        "`releaseGroupMbid` TEXT, " +
                        "`artLocator` TEXT, " +
                        "`rank` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`, `rank`), " +
                        "FOREIGN KEY(`songId`) REFERENCES `pending_enrichment`(`songId`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_enrichment_candidate_songId` " +
                        "ON `enrichment_candidate` (`songId`)"
                )
                // `sidecar_art_backup` — SidecarArtBackupEntity's own table, the
                // CONFLICT-only backup of a replaced folder-art sidecar file. Purely
                // additive CREATE TABLE — no existing table touched, no existing row
                // rewritten, no DROP. Not a Sanctum-surface change.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sidecar_art_backup` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`backupArtBytes` BLOB NOT NULL, " +
                        "`backupFileName` TEXT NOT NULL, " +
                        "`backupCapturedAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`))"
                )
            }
        }

        /**
         * **Schema 31 → 32 — the identity-hash crash fix.** See
         * [AppDatabase]'s own class KDoc "Schema at v32" paragraph for the full
         * field-observed failure account. This migration's job is narrow but
         * load-bearing: reconcile ANY of the intermediate shapes [MIGRATION_30_31]'s
         * body amended through — a field device may hold ANY of them, keyed only by
         * `user_version = 31` — to the one final v31 shape (== the v32 shape;
         * no entities changed) that `32.json` was exported from, so that
         * `checkIdentity` finds a match regardless of which intermediate shape
         * the device's prior install actually ran.
         *
         * **Per-table strategy (why each table is handled differently):**
         *
         * `pending_enrichment` and `enrichment_candidate` are **disposable
         * pipeline bookkeeping** — [PendingEnrichmentEntity]'s own class KDoc:
         * "disposable, re-derivable by re-admitting the song to the pipeline"
         * (mirrors [com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureEntity]'s
         * posture); [EnrichmentCandidateEntity]'s own class KDoc draws the same
         * durable/disposable line the other way ("the durable backup is
         * [EnrichmentEntity], not this table"). Nothing durable is lost by
         * dropping and recreating them in the final shape. Note this is a
         * SUPERSET of the recovery a crash mid-pipeline already takes: a crash
         * only loses IN-FLIGHT rows, but this `DROP` also clears any TERMINAL
         * (`DONE`/`FAILED`) rows a device happens to hold — those persist
         * indefinitely under normal operation today (`PendingEnrichmentDao.
         * deleteBySongId` has zero callers) — so an already-resolved song can
         * be re-fingerprinted/re-fetched after this migration runs. This is
         * benign: the durable [EnrichmentEntity]/`enrichment_records` row is
         * untouched, and re-processing terminal rows is exactly the re-drain
         * recovery wanted for dead-key/meta-bug victims. This sidesteps
         * entirely the "which intermediate column set does THIS
         * device have" question for these two tables — a `DROP` + fresh
         * `CREATE` is correct regardless.
         *
         * `sidecar_art_backup` has had exactly ONE shape since it was introduced —
         * no amendment ever touched its columns after creation — so a plain idempotent
         * `CREATE TABLE IF NOT EXISTS` covers both "device never had this table
         * yet" (an intermediate shape from before it was added) and
         * "device already has it in the correct shape" in one statement, with
         * nothing to reconcile.
         *
         * `enrichment_records` is the ONE genuinely **durable** table here — the
         * accept-time tag/art backup and the revert source ([EnrichmentEntity]'s
         * own class KDoc: "the write is FORBIDDEN and honestly skipped
         * without a committed backup"). Dropping it would be a fidelity-truth
         * violation in its own right (it would silently strand any row already
         * written-and-backed-up on a dev device, making a genuine revert
         * unreachable) — so this migration REBUILDS it via SQLite's own
         * create-copy-swap idiom (same idiom [MIGRATION_26_25] already uses for a
         * lossless downgrade) rather than dropping it. Column presence is probed
         * at runtime via `PRAGMA table_info` — the intermediate shapes differ in the
         * nullability of `backupTagBlob`/`backupCapturedAtMs` and in the presence of
         * `batchId`, so no single static `ALTER TABLE` sequence is correct for
         * every intermediate shape: a column absent entirely reads back `NULL`
         * (matching every other forward-path column's own "absent-until-written"
         * posture, per [EnrichmentEntity.batchId]'s own KDoc); a column already
         * present copies its actual values across untouched — old data that
         * satisfied a stricter NOT NULL constraint trivially satisfies the
         * relaxed nullable one. No row is ever fabricated and no row is ever
         * dropped.
         *
         * **Not wrapped in try/catch** — same crash-loud discipline as
         * [MIGRATION_30_31]'s own body: a SQLite error here propagates as
         * [IllegalStateException] rather than a silent destructive cascade.
         *
         * **Wiring is load-bearing:** appended to `addMigrations(...)` below.
         * Omitting that append leaves Room with no registered 31→32 path, which
         * is the EXACT failure mode this migration exists to close — Room would
         * fall through to `checkIdentity` and reproduce the crash this fix repairs.
         */
        val MIGRATION_31_32 = object : Migration(31, 32) {
            override fun migrate(db: SupportSQLiteDatabase) {
                // ---- Disposable pipeline tables: unconditional drop + recreate
                // in the final shape. `enrichment_candidate` first (its FOREIGN
                // KEY references `pending_enrichment`; dropping the referencing
                // table before the referenced one avoids relying on SQLite's
                // (default-off) foreign-key-enforcement ordering). ----
                db.execSQL("DROP TABLE IF EXISTS `enrichment_candidate`")
                db.execSQL("DROP TABLE IF EXISTS `pending_enrichment`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `pending_enrichment` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`stage` TEXT NOT NULL, " +
                        "`fingerprint` TEXT, " +
                        "`recordingMbid` TEXT, " +
                        "`score` REAL, " +
                        "`fetchedTitle` TEXT, " +
                        "`fetchedArtist` TEXT, " +
                        "`attemptCount` INTEGER NOT NULL, " +
                        "`lastAttemptAtMs` INTEGER, " +
                        "`failureReason` TEXT, " +
                        "`createdAtMs` INTEGER NOT NULL, " +
                        "`updatedAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_pending_enrichment_stage` " +
                        "ON `pending_enrichment` (`stage`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `enrichment_candidate` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`releaseMbid` TEXT NOT NULL, " +
                        "`fetchedAlbum` TEXT, " +
                        "`fetchedAlbumArtist` TEXT, " +
                        "`fetchedYear` TEXT, " +
                        "`releaseGroupMbid` TEXT, " +
                        "`artLocator` TEXT, " +
                        "`rank` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`, `rank`), " +
                        "FOREIGN KEY(`songId`) REFERENCES `pending_enrichment`(`songId`) " +
                        "ON UPDATE NO ACTION ON DELETE CASCADE)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_enrichment_candidate_songId` " +
                        "ON `enrichment_candidate` (`songId`)"
                )

                // ---- sidecar_art_backup: single shape since introduction
                // — idempotent create covers both "table missing" and "table
                // already correct" in one statement. ----
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sidecar_art_backup` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`backupArtBytes` BLOB NOT NULL, " +
                        "`backupFileName` TEXT NOT NULL, " +
                        "`backupCapturedAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`songId`))"
                )

                // ---- enrichment_records: DURABLE — create-copy-swap, never a
                // bare DROP. Probe which columns the incoming (possibly
                // intermediate-v31-shaped) table actually has. ----
                val existingColumns = mutableSetOf<String>()
                db.query("PRAGMA table_info(`enrichment_records`)").use { c ->
                    val nameIdx = c.getColumnIndex("name")
                    while (c.moveToNext()) {
                        if (nameIdx >= 0) existingColumns += c.getString(nameIdx)
                    }
                }
                val finalEnrichmentRecordsCreateSql =
                    "CREATE TABLE `enrichment_records` (" +
                        "`songId` INTEGER NOT NULL, " +
                        "`fingerprint` TEXT NOT NULL, " +
                        "`bitDepth` INTEGER, " +
                        "`sampleRate` INTEGER, " +
                        "`mimeType` TEXT, " +
                        "`fileSize` INTEGER, " +
                        "`backupTagBlob` BLOB, " +
                        "`backupCapturedAtMs` INTEGER, " +
                        "`appliedFieldsJson` TEXT, " +
                        "`appliedProvenanceJson` TEXT, " +
                        "`appliedAtMs` INTEGER, " +
                        "`lastRevertedAtMs` INTEGER, " +
                        "`batchId` TEXT, " +
                        "PRIMARY KEY(`songId`))"
                if (existingColumns.isEmpty()) {
                    // No enrichment_records table at all on this device (an earlier
                    // intermediate shape) — nothing to preserve, a straight CREATE suffices.
                    db.execSQL(finalEnrichmentRecordsCreateSql)
                } else {
                    // Durable rebuild: rename the incoming table aside, create the
                    // final shape fresh, copy every row across column-by-column
                    // (a column absent on the OLD table reads back NULL — the
                    // same "absent-until-written" posture every nullable column
                    // on this entity already documents), then drop the renamed
                    // original. Every row survives; no value is fabricated.
                    db.execSQL("ALTER TABLE `enrichment_records` RENAME TO `enrichment_records_v31_reconcile`")
                    db.execSQL(finalEnrichmentRecordsCreateSql)
                    val finalColumns = listOf(
                        "songId", "fingerprint", "bitDepth", "sampleRate", "mimeType",
                        "fileSize", "backupTagBlob", "backupCapturedAtMs", "appliedFieldsJson",
                        "appliedProvenanceJson", "appliedAtMs", "lastRevertedAtMs", "batchId",
                    )
                    val selectClause = finalColumns.joinToString(", ") { column ->
                        if (column in existingColumns) "`$column`" else "NULL AS `$column`"
                    }
                    val insertClause = finalColumns.joinToString(", ") { "`$it`" }
                    db.execSQL(
                        "INSERT INTO `enrichment_records` ($insertClause) " +
                            "SELECT $selectClause FROM `enrichment_records_v31_reconcile`"
                    )
                    db.execSQL("DROP TABLE `enrichment_records_v31_reconcile`")
                }
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS " +
                        "`index_enrichment_records_fingerprint_bitDepth_sampleRate_mimeType` " +
                        "ON `enrichment_records` (`fingerprint`, `bitDepth`, `sampleRate`, `mimeType`)"
                )
            }
        }

        /**
         * Schema 32 → 33. Strictly additive: adds one nullable
         * `orphanedSinceMs INTEGER` column to `enrichment_records` — no
         * existing column touched, no data backfilled (a never-orphaned or
         * pre-existing row lands `NULL`, the honest default — see
         * [EnrichmentEntity.orphanedSinceMs]'s own KDoc). NOT a Sanctum-
         * surface change — no `SanctumArchive` co-bump. **Wiring is
         * load-bearing:** appended to `addMigrations(...)` below. Omitting
         * that entry leaves Room with no registered 32→33 path — it falls
         * through to `fallbackToDestructiveMigration` and nukes
         * `sanctum_events`, the exact failure mode every sibling migration
         * in this file exists to close.
         */
        val MIGRATION_32_33 = object : Migration(32, 33) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `enrichment_records` ADD COLUMN `orphanedSinceMs` INTEGER"
                )
            }
        }

        /**
         * **Schema 33 → 34.** Re-keys `sidecar_art_backup` from the volatile `songId`
         * (its original shape) to the sidecar's own STABLE folder
         * location — composite `(treeAuthority, parentDocId, backupFileName)` —
         * mirroring [MIGRATION_18_19]'s own drop+recreate reshape of
         * `filesystem_dir_cache` from a legacy path-string key to the SAME
         * `(treeAuthority, parentDocId)` coordinate pair (see
         * [ScanDirCacheEntity]'s own class KDoc). See [SidecarArtBackupEntity]'s
         * own class KDoc for the full "why" (an ordinary library re-key
         * orphaned the backup forever under the old `songId` key — the
         * reconciler cannot heal it, it carries no fingerprint/anchor stamp).
         *
         * **Drop+recreate, NO data carried forward.**
         * Existing `sidecar_art_backup` rows are
         * DROPPED; they re-capture lazily on the next conflict-replace. A
         * `songId`→folder join to carry rows forward would be unreliable
         * anyway (it fails exactly for the re-keyed/deleted rows this
         * migration exists to cure) and the enrichment feature has never left
         * default-DENY consent in the field — no field sidecar backups exist
         * to lose; the dev-device population is negligible. NOT a
         * Sanctum-surface change — no SanctumArchive co-bump. **Wiring is
         * load-bearing:** appended to `addMigrations(...)` below. Omitting
         * that entry leaves Room with no registered 33→34 path — it falls
         * through to `fallbackToDestructiveMigration` and nukes
         * `sanctum_events`, the exact failure mode every sibling migration in
         * this file exists to close.
         */
        val MIGRATION_33_34 = object : Migration(33, 34) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("DROP TABLE IF EXISTS `sidecar_art_backup`")
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sidecar_art_backup` (" +
                        "`treeAuthority` TEXT NOT NULL, " +
                        "`parentDocId` TEXT NOT NULL, " +
                        "`backupArtBytes` BLOB NOT NULL, " +
                        "`backupFileName` TEXT NOT NULL, " +
                        "`backupCapturedAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`treeAuthority`, `parentDocId`, `backupFileName`))"
                )
                // `excluded_fingerprint_folders` — the fingerprint-scope exclusion
                // set. Purely additive; no existing table touched.
                // See [ExcludedFingerprintFolderEntity] KDoc.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `excluded_fingerprint_folders` (" +
                        "`folderPath` TEXT NOT NULL, " +
                        "PRIMARY KEY(`folderPath`))"
                )
                addRetiredOfferingColumns(db)
                addConcordantLedgerSchema(db)
                addFullerWitnessHarvestSchema(db)
                addAnsweredWitnessTierBetaSchema(db)
                addEvenHandMbHarvestSchema(db)
                addPatientWitnessReadmitSchema(db)
                addSettledLedgerReviewedSchema(db)
                addSettledLedgerPathAnchorSchema(db)
                addTruedObverseBackArtSchema(db)
            }
        }

        /**
         * Adds the four state-model columns to
         * `pending_enrichment`: [PendingEnrichmentEntity.attestedAtMs],
         * [PendingEnrichmentEntity.submittedAtMs],
         * [PendingEnrichmentEntity.submissionId],
         * [PendingEnrichmentEntity.submissionStatus] — ALL nullable, no
         * `DEFAULT` clause, every pre-existing row reads `NULL` for all four
         * post-migration.
         *
         * **Strictly additive/nondestructive, enforced here:**
         * - ONLY four `ALTER TABLE ... ADD COLUMN` statements. No drop/
         *   recreate, no temp-table copy, no `UPDATE` of any existing row.
         * - Touches NO other column — `stage`, `fingerprint`, `attemptCount`,
         *   `lastAttemptAtMs`, `failureReason`, `createdAtMs`, `updatedAtMs`
         *   are byte-identical for every pre-existing row after this runs.
         *   `attemptCount`/`lastAttemptAtMs` are REUSED (not reset, not
         *   touched by this migration) by the Contribution Engine's own poll
         *   bound — the two existing idle columns are reused.
         * - Triggers nothing — no Force Rescan, no re-fingerprint, no
         *   re-derivation of any kind. Adding these columns is invisible to
         *   the running pipeline except that the columns now exist and read
         *   `NULL` on every pre-existing row.
         *
         * **Deliberately factored as its own top-level function, called from
         * [MIGRATION_33_34]'s body, rather than inlined** — kept trivially
         * relocatable to a future additive migration hop should a device already
         * at v34 need a fresh migration step rather than an amend-in-place
         * (amended into the v34 body before any build that ran it reached a device, the same "amend in place" posture
         * every sibling column-add here has used). Relocating it to a future
         * migration's own `.migrate` body is a pure cut-paste, no re-derivation.
         */
        private fun addRetiredOfferingColumns(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `attestedAtMs` INTEGER")
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `submittedAtMs` INTEGER")
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `submissionId` TEXT")
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `submissionStatus` TEXT")
        }

        /**
         * Creates `pending_discogs_enrichment` and `discogs_candidate` (both
         * purely additive, no existing table touched) and adds ONE
         * NOT-NULL-DEFAULT-0 column to the EXISTING `songs` table —
         * `enrichmentWriteBackGeneration INTEGER NOT NULL DEFAULT 0` — the
         * staleness marker (see [SongEntity.enrichmentWriteBackGeneration]
         * KDoc). `DEFAULT 0` seeds every pre-existing row explicitly, matching
         * [PendingDiscogsEnrichmentEntity.admittedAtGeneration]'s own `0L`
         * default so a song never touched by
         * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]
         * never false-positives as stale on either side of that comparison.
         *
         * **Deliberately factored as its own top-level function** — same
         * isolation rationale [addRetiredOfferingColumns]'s own KDoc gives
         * immediately above (trivially relocatable to a future clean hop
         * without re-derivation, should that ever become necessary).
         *
         * Also adds `excluded_discogs_folders` — a Discogs folder-scope that mirrors
         * `excluded_fingerprint_folders`'s mechanism. Purely additive, no existing table
         * touched, no existing row rewritten. See
         * [ExcludedDiscogsFolderEntity]'s own class KDoc for why this is a
         * SEPARATE table from `excluded_fingerprint_folders` (also created
         * inside this SAME `MIGRATION_33_34` body, a few lines above this
         * function's own call site) rather than a reuse.
         *
         * **Six `matchedTrack*` columns on `discogs_candidate`:** the per-song
         * matched-track detail [DiscogsTrackMatcher] derives at RESOLVE time
         * (title/artist/track/disc/confidence + the fidelity-guardrail's own
         * persisted boolean verdict).
         *
         * **ONE nullable column, `discogs_candidate.imageUrl` TEXT.**
         * Purely additive (this table itself is newly-created within THIS SAME
         * MIGRATION_33_34). Captured for free off the SEARCH-stage response
         * ([com.voxmachinaaudio.player.data.enrichment.network.DiscogsSearchCandidate.imageUrl]) —
         * display-only, a governed NON-CACHED fetch at view time, NEVER
         * embedded/persisted (see [DiscogsCandidateEntity.imageUrl]'s own
         * class KDoc for the full hard-rule set).
         */
        private fun addConcordantLedgerSchema(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `enrichmentWriteBackGeneration` INTEGER NOT NULL DEFAULT 0")
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `excluded_discogs_folders` (" +
                    "`folderPath` TEXT NOT NULL, " +
                    "PRIMARY KEY(`folderPath`))"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `pending_discogs_enrichment` (" +
                    "`songId` INTEGER NOT NULL, " +
                    "`stage` TEXT NOT NULL, " +
                    "`attemptCount` INTEGER NOT NULL, " +
                    "`lastAttemptAtMs` INTEGER, " +
                    "`failureReason` TEXT, " +
                    "`createdAtMs` INTEGER NOT NULL, " +
                    "`updatedAtMs` INTEGER NOT NULL, " +
                    "`admittedAtGeneration` INTEGER NOT NULL, " +
                    "PRIMARY KEY(`songId`))"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_pending_discogs_enrichment_stage` " +
                    "ON `pending_discogs_enrichment` (`stage`)"
            )
            db.execSQL(
                "CREATE TABLE IF NOT EXISTS `discogs_candidate` (" +
                    "`songId` INTEGER NOT NULL, " +
                    "`discogsReleaseId` INTEGER NOT NULL, " +
                    "`title` TEXT, " +
                    "`year` TEXT, " +
                    "`genres` TEXT NOT NULL, " +
                    "`styles` TEXT NOT NULL, " +
                    "`labels` TEXT NOT NULL, " +
                    "`catalogNumber` TEXT, " +
                    "`country` TEXT, " +
                    "`relevance` REAL NOT NULL, " +
                    "`isExactMatch` INTEGER NOT NULL, " +
                    "`resolved` INTEGER NOT NULL, " +
                    "`rank` INTEGER NOT NULL, " +
                    // Matched-track detail this candidate's RESOLVE-stage
                    // fetch derived via DiscogsTrackMatcher, stored alongside
                    // the release-level fields above (this table's own
                    // pre-existing shape, no new table — a release candidate
                    // and its one matched track are the same row's own two
                    // halves for THIS song). `matchedTrackIsConfident` is the
                    // fidelity guardrail's own persisted verdict — the review/
                    // accept path reads ONLY this flag, never re-derives
                    // confidence from the other five columns, so a future
                    // change to the matcher's own confidence formula cannot
                    // silently reclassify an already-resolved row. Column
                    // order matches DiscogsCandidateEntity's own Kotlin field
                    // order (Room's runtime schema validation is column-SET
                    // based, not order-based, but matching keeps the raw SQL
                    // legible against the entity it amends).
                    "`matchedTrackTitle` TEXT, " +
                    "`matchedTrackArtist` TEXT, " +
                    "`matchedTrackNumber` INTEGER, " +
                    "`matchedTrackDiscNumber` INTEGER, " +
                    "`matchedTrackConfidence` REAL, " +
                    "`matchedTrackIsConfident` INTEGER NOT NULL DEFAULT 0, " +
                    // `imageUrl`: nullable, no default needed beyond SQLite's own implicit NULL
                    // for an added column with no rows yet (this table is newly-created in
                    // THIS SAME migration).
                    "`imageUrl` TEXT, " +
                    // Seven nullable columns, BLIND-WRITE by design
                    // (no SongEntity readback for any of the seven — see
                    // DiscogsCandidateEntity's own class KDoc).
                    "`releaseDate` TEXT, " +
                    "`barcode` TEXT, " +
                    "`media` TEXT, " +
                    "`composer` TEXT, " +
                    "`producer` TEXT, " +
                    "`engineer` TEXT, " +
                    "`mixer` TEXT, " +
                    "PRIMARY KEY(`songId`, `rank`), " +
                    "FOREIGN KEY(`songId`) REFERENCES `pending_discogs_enrichment`(`songId`) " +
                    "ON UPDATE NO ACTION ON DELETE CASCADE)"
            )
            db.execSQL(
                "CREATE INDEX IF NOT EXISTS `index_discogs_candidate_songId` " +
                    "ON `discogs_candidate` (`songId`)"
            )
        }

        /**
         * Amended into the v34 body (`MIGRATION_33_34`, never compiled
         * into a build that reached a device), like
         * [addRetiredOfferingColumns]/[addConcordantLedgerSchema] immediately above.
         *
         * Four `ALTER TABLE ... ADD COLUMN` statements, ALL nullable, no
         * `DEFAULT` clause, every pre-existing row reads `NULL`:
         *  - `pending_enrichment.fetchedGenre` / `.fetchedIsrc` /
         *    `.fetchedComposer` TEXT — the recording-scoped MusicBrainz
         *    harvest fields, same grain/write-site as `fetchedTitle`/
         *    `fetchedArtist` (see [PendingEnrichmentEntity.fetchedGenre] KDoc).
         *  - `songs.isrc` TEXT — the durable library-side home the write-back
         *    path lands the accepted ISRC on (see
         *    [SongEntity.isrc] KDoc).
         *
         * **Columns only — no writer for `songs.isrc` is introduced here.** Touches
         * no other column; triggers no re-derivation of any kind.
         */
        private fun addFullerWitnessHarvestSchema(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `fetchedGenre` TEXT")
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `fetchedIsrc` TEXT")
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `fetchedComposer` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `isrc` TEXT")
        }

        /**
         * Amended into the v34 body (`MIGRATION_33_34`, never compiled
         * into a build that reached a device), like
         * [addRetiredOfferingColumns]/[addConcordantLedgerSchema]/[addFullerWitnessHarvestSchema]
         * immediately above.
         *
         * Six `ALTER TABLE songs ADD COLUMN ... TEXT` statements, ALL nullable, no
         * `DEFAULT` clause — [SongEntity.releaseDate]/[SongEntity.style]/
         * [SongEntity.country]/[SongEntity.producer]/[SongEntity.engineer]/
         * [SongEntity.mixer]. Every pre-existing row reads `NULL` for all six
         * post-migration.
         *
         * **Sentinel reset — `UPDATE songs SET lastEnrichedDateModified = NULL` fires
         * ONCE here, unconditionally, for every row.** This is the SAME two-part mechanism
         * documented at [com.voxmachinaaudio.player.data.db.SongDao.tagEnrichmentCandidates]'s
         * own KDoc: the six new `IS NULL` predicate arms alone are inert against the
         * installed base unless the sentinel is also reset in the SAME migration that adds
         * the columns — this statement is that reset. It ALSO covers
         * [SongDao.tagEnrichmentCandidates]'s `isrc IS NULL` arm (added alongside the six
         * arms), which was structurally inert without a sentinel reset since `songs.isrc`
         * shipped schema-only with no reset of its own. ONE reset statement covers both
         * the ISRC installed-base backfill AND the six new columns — not duplicated (see
         * [addFullerWitnessHarvestSchema] KDoc — that function deliberately does NOT reset:
         * columns only, no writer). Local-only re-enrollment — no egress; enrichment
         * egress stays DORMANT throughout.
         */
        private fun addAnsweredWitnessTierBetaSchema(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `releaseDate` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `style` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `country` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `producer` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `engineer` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `mixer` TEXT")
            db.execSQL("UPDATE `songs` SET `lastEnrichedDateModified` = NULL")
        }

        /**
         * Amended into the v34 body (`MIGRATION_33_34`, never compiled
         * into a build that reached a device), like
         * [addRetiredOfferingColumns]/[addConcordantLedgerSchema]/
         * [addFullerWitnessHarvestSchema]/[addAnsweredWitnessTierBetaSchema]
         * immediately above.
         *
         * **Nine `ALTER TABLE ... ADD COLUMN` statements, ALL nullable, no
         * `DEFAULT` clause — every pre-existing row reads `NULL` for all
         * nine post-migration.** The grain split puts six on `enrichment_candidate`
         * (release-grain — the candidate release's own disc/track/media/barcode/
         * country/release-date) and three on `pending_enrichment` (recording-grain —
         * producer/mixer/engineer, mirroring `fetchedGenre`/`fetchedIsrc`/
         * `fetchedComposer`'s own column shape, see
         * [PendingEnrichmentEntity.fetchedProducer] KDoc for why these three
         * live here and not on `enrichment_candidate`). No other column
         * touched; triggers no re-derivation of any kind — both tables are
         * disposable pipeline bookkeeping (their own class KDocs), not a
         * durable library value that needs a staleness-sentinel reset the
         * way [addAnsweredWitnessTierBetaSchema]'s `songs` amendment did.
         */
        private fun addEvenHandMbHarvestSchema(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `enrichment_candidate` ADD COLUMN `fetchedDiscNumber` INTEGER")
            db.execSQL("ALTER TABLE `enrichment_candidate` ADD COLUMN `fetchedTrackNumber` INTEGER")
            db.execSQL("ALTER TABLE `enrichment_candidate` ADD COLUMN `fetchedMediaFormat` TEXT")
            db.execSQL("ALTER TABLE `enrichment_candidate` ADD COLUMN `fetchedBarcode` TEXT")
            db.execSQL("ALTER TABLE `enrichment_candidate` ADD COLUMN `fetchedCountry` TEXT")
            db.execSQL("ALTER TABLE `enrichment_candidate` ADD COLUMN `fetchedReleaseDate` TEXT")
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `fetchedProducer` TEXT")
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `fetchedMixer` TEXT")
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `fetchedEngineer` TEXT")
        }

        /**
         * Amended into the v34 body (`MIGRATION_33_34`, never compiled
         * into a build that reached a device), like
         * [addRetiredOfferingColumns]/[addConcordantLedgerSchema]/
         * [addFullerWitnessHarvestSchema]/[addAnsweredWitnessTierBetaSchema]/
         * [addEvenHandMbHarvestSchema] immediately above.
         *
         * **ONE `ALTER TABLE ... ADD COLUMN` statement — `readmitCount
         * INTEGER NOT NULL DEFAULT 0` on `pending_enrichment`.** Every
         * pre-existing row reads `0` post-migration — the lifetime re-admit
         * counter [PendingEnrichmentEntity.readmitCount]'s own KDoc
         * documents. `NOT NULL DEFAULT 0` (unlike every OTHER column this v34
         * body has added, all nullable-no-default) because this column is a
         * COUNTER consumed by arithmetic comparisons — a `NULL` reading would need a
         * `COALESCE`/null-check at every call site instead of a single
         * schema-level default. (The column is retained: schema bumps are
         * release-tag-only.) No other column touched; triggers no
         * re-derivation of any kind — this table is disposable pipeline
         * bookkeeping (its own class KDoc), not a durable library value.
         *
         * **The SECOND, symmetric `readmitCount` column
         * (`pending_discogs_enrichment`).** Same `NOT NULL DEFAULT 0` counter
         * shape as the `pending_enrichment` column immediately above (this
         * function's own KDoc rationale applies verbatim —
         * [PendingDiscogsEnrichmentEntity.readmitCount]'s own KDoc). Folded
         * into this SAME function (rather than a sibling
         * function) — both statements are one-line `ALTER TABLE ... ADD
         * COLUMN`s over disjoint tables, no shared derivation, isolating them
         * into two functions would add ceremony without adding safety.
         */
        private fun addPatientWitnessReadmitSchema(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `readmitCount` INTEGER NOT NULL DEFAULT 0")
            db.execSQL("ALTER TABLE `pending_discogs_enrichment` ADD COLUMN `readmitCount` INTEGER NOT NULL DEFAULT 0")
        }

        /**
         * Amended into the v34 body (`MIGRATION_33_34`, never compiled
         * into a build that reached a device), like
         * [addRetiredOfferingColumns]/[addConcordantLedgerSchema]/
         * [addFullerWitnessHarvestSchema]/[addAnsweredWitnessTierBetaSchema]/
         * [addEvenHandMbHarvestSchema]/[addPatientWitnessReadmitSchema]
         * immediately above.
         *
         * **ONE `ALTER TABLE ... ADD COLUMN` statement — `reviewedAtMs
         * INTEGER` (nullable, no `DEFAULT`) on `pending_enrichment`.** Every
         * pre-existing row reads `NULL` post-migration —
         * [PendingEnrichmentEntity.reviewedAtMs]'s own KDoc documents the
         * full mechanism (the review queue's soft, reversible "leave the
         * queue" marker). No other column touched; triggers no
         * re-derivation of any kind — this table is disposable pipeline
         * bookkeeping (its own class KDoc), not a durable library value.
         */
        private fun addSettledLedgerReviewedSchema(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `pending_enrichment` ADD COLUMN `reviewedAtMs` INTEGER")
        }

        /**
         * Amended into the v34 body (`MIGRATION_33_34`, never compiled into a build that reached a device), like every
         * sibling function above. [EnrichmentEntity]'s
         * ONLY match-cascade key ([EnrichmentEntity.fingerprint], mutable —
         * `title|artist|durationMs`) is precisely what a successful
         * enrichment write rewrites, permanently defeating
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentAnchorReconciler]'s
         * re-anchor for exactly the rows it exists to protect. This adds the
         * path-stable alternative key.
         *
         * **Two `ALTER TABLE ... ADD COLUMN` statements — `canonicalLocation
         * TEXT` and `fileName TEXT` on `enrichment_records`, both nullable,
         * no `DEFAULT`.** Mirrors [EnrichmentEntity.canonicalLocation]'s own
         * KDoc for the full column contract.
         *
         * **Backfill — currently-live rows only, via an exact
         * `songId → songs` join.** Every row whose `songId` STILL names a
         * live `songs` row at migration time gets its `canonicalLocation`/
         * `fileName` populated from that live song — protecting rows
         * enriched BEFORE this migration runs (their capture-time path was
         * never recorded) from orphaning with no path anchor the very next
         * time they re-key AFTER this migration. A row whose `songId` is
         * ALREADY orphaned at migration time (no live `songs` row to join
         * against) is left `NULL` — there is no path to honestly backfill;
         * it falls through to the [EnrichmentEntity.fingerprint] cascade
         * unchanged. No fabricated path, no guessed re-anchor.
         */
        private fun addSettledLedgerPathAnchorSchema(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `enrichment_records` ADD COLUMN `canonicalLocation` TEXT")
            db.execSQL("ALTER TABLE `enrichment_records` ADD COLUMN `fileName` TEXT")
            db.execSQL(
                "UPDATE `enrichment_records` SET " +
                    "`canonicalLocation` = (SELECT `canonicalLocation` FROM `songs` WHERE `songs`.`id` = `enrichment_records`.`songId`), " +
                    "`fileName` = (SELECT `fileName` FROM `songs` WHERE `songs`.`id` = `enrichment_records`.`songId`) " +
                    "WHERE `songId` IN (SELECT `id` FROM `songs`)"
            )
        }

        /**
         * Amended into the v34 body (`MIGRATION_33_34`, never compiled into a
         * build that reached a device), like every sibling function above.
         *
         * **Three `ALTER TABLE ... ADD COLUMN` statements on the EXISTING `songs`
         * table** — `embeddedArtPathBack TEXT`, `apicOffsetBack INTEGER`,
         * `apicSizeBack INTEGER`, all nullable, no `DEFAULT` clause. Every
         * pre-existing row reads `NULL` for all three post-migration. Mirrors the
         * shape of the pre-existing front triad ([SongEntity.embeddedArtPath] /
         * [SongEntity.apicOffset] / [SongEntity.apicSize]) exactly — see
         * [SongEntity.embeddedArtPathBack] / [SongEntity.apicOffsetBack] /
         * [SongEntity.apicSizeBack] KDoc for the full column contract.
         *
         * No other column touched; no existing row's DATA is rewritten (the sentinel
         * reset below touches only `artResolved`, never a tag/art-locator column). Back
         * triad values are populated by the next
         * [com.voxmachinaaudio.player.data.LibrarySyncManager.resolveArt] pass.
         *
         * **One-time `artResolved` re-arm.**
         * `UPDATE songs SET artResolved = 0, apicOffset = NULL,
         * apicSize = NULL` fires ONCE here, unconditionally, for every row — the
         * entire pre-existing library re-enters the `resolveArt` pass once, off-scan,
         * so back slots populate AND type-blind-cached fronts (rows whose
         * `embeddedArtPath`/`albumArtUri` was baked before the decoder-layer
         * front-preference and typed-back-slot capture existed) are retroactively
         * trued through the typed path. Without this reset, `resolveArt`'s own
         * `WHERE artResolved = 0` filter
         * ([com.voxmachinaaudio.player.data.db.SongDao.unresolvedArtPage])
         * never re-admits an already-resolved row — the dominant fielded cohort (every
         * row resolved before this migration ran) would receive NEITHER cure until some
         * unrelated re-arm event (re-tag, migration, liveness sweep) happened to fire.
         * Same two-part "columns alone are inert without a sentinel reset" mechanism
         * [addAnsweredWitnessTierBetaSchema]'s own KDoc documents for
         * `lastEnrichedDateModified` — this is that pattern applied to `artResolved`.
         * `resolveArt` is idempotent and this is a single one-cycle sweep (not a
         * recurring cost): every row re-bakes its cache-file path (front unchanged in
         * the common case, back newly populated where a typed back exists), then
         * `artResolved` flips back to `1` and the row is not revisited again until the
         * next genuine re-arm event.
         *
         * **`apicOffset`/`apicSize` are ALSO nulled here — NOT an incidental
         * widening, the load-bearing half of this cure.** `resolveArt`'s own arm split
         * ([com.voxmachinaaudio.player.data.LibrarySyncManager.resolveArt]`:3706`,
         * `row.apicOffset != null && row.apicSize != null`) routes a row with a
         * non-null persisted front locator down ARM 1 (the RAF re-bake of that
         * EXISTING offset) — it never reaches ARM 2's typed walk. A row scanned
         * BEFORE the decoder-layer front-preference existed can carry a
         * pre-existing, type-blind `apicOffset` — for a back-first FLAC that offset
         * points at the file's BACK picture. Resetting `artResolved` alone would
         * re-admit that row to `resolveArt`, but ARM 1 would then re-bake the SAME
         * stale, wrong-typed offset it already had — the flagship cure inert for
         * the entire locator-bearing fielded cohort, and the row never reaches the
         * typed walk that would correct it. Nulling `apicOffset`/`apicSize`
         * alongside `artResolved` forces EVERY fielded row through ARM 2 exactly
         * once: the typed walk re-derives an honest, correctly-typed offset from
         * the file itself and persists it fresh (`resolveArt`'s typed-find branch,
         * `writeApicLocator = true`).
         * **`embeddedArtPath` is deliberately UNTOUCHED** — display continuity: a row's
         * existing cache-file path keeps serving the (possibly still-wrong) cover until its
         * own re-bake lands, never a blank/placeholder mid-pass regression. The new
         * `embeddedArtPathBack`/`apicOffsetBack`/`apicSizeBack` columns need no
         * statement here — the three `ALTER TABLE` calls above already leave every
         * pre-existing row reading fresh `NULL` for all three.
         */
        private fun addTruedObverseBackArtSchema(db: SupportSQLiteDatabase) {
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `embeddedArtPathBack` TEXT")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `apicOffsetBack` INTEGER")
            db.execSQL("ALTER TABLE `songs` ADD COLUMN `apicSizeBack` INTEGER")
            db.execSQL("UPDATE `songs` SET `artResolved` = 0, `apicOffset` = NULL, `apicSize` = NULL")
        }

        /**
         * **Schema 34 → 35.** [AppDatabase]'s own class KDoc "Schema 34 →
         * 35" paragraph carries the full account. Two purely-additive CREATE
         * TABLE statements — `enrolled_server` ([ServerEnrollmentEntity]) and
         * `server_endpoint_dossier` ([ServerEndpointDossierEntity]) — no
         * existing table touched. **Load-bearing:** appended to
         * `addMigrations(...)` below; omitting that entry leaves Room with no
         * registered 34→35 path — it falls through to
         * `fallbackToDestructiveMigration` and nukes `sanctum_events`, the
         * exact failure mode every sibling migration in this file exists to
         * close.
         */
        val MIGRATION_34_35 = object : Migration(34, 35) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `enrolled_server` (" +
                        "`serverId` TEXT NOT NULL, " +
                        "`lane` TEXT NOT NULL, " +
                        "`hostAuthority` TEXT NOT NULL, " +
                        "`friendlyName` TEXT NOT NULL, " +
                        "`createdAt` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`serverId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_enrolled_server_hostAuthority` " +
                        "ON `enrolled_server` (`hostAuthority`)"
                )
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `server_endpoint_dossier` (" +
                        "`serverId` TEXT NOT NULL, " +
                        "`lane` TEXT NOT NULL, " +
                        "`endpointClass` TEXT NOT NULL, " +
                        "`serverVersionOrBuild` TEXT, " +
                        "`rangeSupported` INTEGER, " +
                        "`attestationSource` TEXT NOT NULL, " +
                        "`lastAttestedAtMs` INTEGER NOT NULL, " +
                        "`witnessCount` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`serverId`, `endpointClass`))"
                )
            }
        }

        /**
         * **Schema 35 → 36.** [AppDatabase]'s own class KDoc "Schema 35 →
         * 36" paragraph carries the full account. Three purely-additive
         * `ALTER TABLE ... ADD COLUMN` statements — no existing column
         * touched, no existing row's other columns rewritten. **Load-bearing:**
         * appended to `addMigrations(...)` below; omitting that entry leaves
         * Room with no registered 35→36 path — it falls through to
         * `fallbackToDestructiveMigration` and nukes `sanctum_events`, the
         * exact failure mode every sibling migration in this file exists to
         * close.
         */
        val MIGRATION_35_36 = object : Migration(35, 36) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "ALTER TABLE `enrolled_server` ADD COLUMN `needsCredentials` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `enrolled_server` ADD COLUMN `credentialRejected` INTEGER NOT NULL DEFAULT 0"
                )
                db.execSQL(
                    "ALTER TABLE `server_endpoint_dossier` ADD COLUMN `negotiatedScheme` TEXT"
                )
            }
        }

        /**
         * **Schema 36 → 37.** [AppDatabase]'s own
         * class KDoc "Schema 36 → 37" paragraph carries the full account.
         * One purely-additive `CREATE TABLE` — no existing table touched, no
         * existing row rewritten. **Load-bearing:** appended to
         * `addMigrations(...)` below; omitting that entry leaves Room with
         * no registered 36→37 path — it falls through to
         * `fallbackToDestructiveMigration` and nukes `sanctum_events`, the
         * exact failure mode every sibling migration in this file exists to
         * close.
         */
        val MIGRATION_36_37 = object : Migration(36, 37) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `tls_pin` (" +
                        "`serverId` TEXT NOT NULL, " +
                        "`spkiSha256` TEXT NOT NULL, " +
                        "`firstSeenAtMs` INTEGER NOT NULL, " +
                        "`lastConfirmedAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`serverId`))"
                )
            }
        }

        /**
         * **Schema 37 → 38.** [AppDatabase]'s own
         * class KDoc "Schema 37 → 38" paragraph carries the full account.
         * ONE `CREATE TABLE network_track_witness` + ONE `ALTER TABLE
         * enrolled_server ADD COLUMN serverFingerprint` (D4 schema support)
         * + ONE `CREATE TABLE abandoned_server_identity` (D4
         * reattachment dead-letter table) — no
         * existing row rewritten, no other existing table touched.
         * **Amend-in-place was LAWFUL for THIS hop's own additions (the
         * project's schema-bump-at-release-tags discipline):**
         * the dead-letter table was amended into this body before any device ran it
         * rather than opening a fresh hop — the identical path MIGRATION_29_30
         * used. A later index-drop did NOT follow that path: it opens a fresh
         * `MIGRATION_38_39`. See that migration's own KDoc.
         * **Load-bearing:** appended to `addMigrations(...)` below; omitting
         * that entry leaves Room with no registered 37→38 path — it falls
         * through to `fallbackToDestructiveMigration` and nukes
         * `sanctum_events`, the exact failure mode every sibling migration in
         * this file exists to close. **Dev caveat:** a bench device that
         * already ran an earlier v38 body needs a clear-data/reinstall
         * — Room's own `identityHash` check on `addMigrations` registration
         * has no way to distinguish "same version number, different body";
         * this is a documented dev-time cost, not a code fix.
         */
        val MIGRATION_37_38 = object : Migration(37, 38) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `network_track_witness` (" +
                        "`rowId` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, " +
                        "`serverId` TEXT NOT NULL, " +
                        "`lane` TEXT NOT NULL, " +
                        "`nativeId` TEXT NOT NULL, " +
                        "`artist` TEXT, " +
                        "`album` TEXT, " +
                        "`title` TEXT, " +
                        "`trackNumber` INTEGER, " +
                        "`durationSec` INTEGER, " +
                        "`mbid` TEXT, " +
                        "`locatorPath` TEXT, " +
                        "`locatorBasename` TEXT, " +
                        "`witnessTier` TEXT NOT NULL, " +
                        "`orphanedSinceMs` INTEGER, " +
                        "`ghost` INTEGER NOT NULL, " +
                        "`lastWitnessedAtMs` INTEGER NOT NULL)"
                )
                db.execSQL(
                    "CREATE UNIQUE INDEX IF NOT EXISTS `index_network_track_witness_serverId_nativeId` " +
                        "ON `network_track_witness` (`serverId`, `nativeId`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_network_track_witness_serverId_mbid` " +
                        "ON `network_track_witness` (`serverId`, `mbid`)"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_network_track_witness_serverId_locatorBasename` " +
                        "ON `network_track_witness` (`serverId`, `locatorBasename`)"
                )
                // D4 schema support — additive nullable corroborating
                // server-identity fingerprint on the EXISTING enrolled_server table.
                // Schema-only: no reattachment MECHANICS here, so the migration chain
                // does not reopen when they are built.
                db.execSQL(
                    "ALTER TABLE `enrolled_server` ADD COLUMN `serverFingerprint` TEXT"
                )
                // D4 reattachment dead-letter table. See AbandonedServerIdentityEntity KDoc.
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `abandoned_server_identity` (" +
                        "`serverId` TEXT NOT NULL, " +
                        "`hostAuthority` TEXT NOT NULL, " +
                        "`serverFingerprint` TEXT, " +
                        "`lane` TEXT NOT NULL, " +
                        "`unenrolledAtMs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`serverId`))"
                )
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_abandoned_server_identity_hostAuthority` " +
                        "ON `abandoned_server_identity` (`hostAuthority`)"
                )
            }
        }

        /**
         * **Schema 38 → 39.**
         * TWO index-only operations, no table/row/column touched:
         *   1. DROP the vestigial `index_abandoned_server_identity_hostAuthority` —
         *      unused since the dead-letter reattachment
         *      read moved from address-keyed (`byHostAuthority`) to identity-keyed
         *      (`byFingerprintAndLane`). The `hostAuthority` column is retained
         *      (unenroll-time provenance) and the `byHostAuthority` read is KEPT
         *      as a test-only diagnostic — an unindexed scan, the
         *      by-design shape for so few rows; only the index was vestigial.
         *   2. CREATE `index_abandoned_server_identity_lane_serverFingerprint` on
         *      (`lane`, `serverFingerprint`) — backs the reattachment trigger's
         *      read `byFingerprintAndLane`. The `@Index` on
         *      [AbandonedServerIdentityEntity] is the schema authority; this DDL's
         *      name + column order match it exactly (else 38→39 `checkIdentity` fails).
         *
         * **A fresh hop, not an in-place amend of `MIGRATION_37_38`** (see its KDoc for
         * the amend-in-place path that discipline would otherwise allow for an
         * a body no device has run).
         *
         * **Load-bearing:** appended to `addMigrations(...)` below; absent that
         * entry Room finds no 38→39 path and falls through to
         * `fallbackToDestructiveMigration`, nuking `sanctum_events`.
         *
         * **Device-state matrix for this hop (two disjoint states, do NOT conflate):**
         * - A device at `user_version = 38` runs `MIGRATION_38_39` normally (38 ≠ 39)
         *   and lands at v39 cleanly. The `IF EXISTS` / `IF NOT EXISTS` guards make
         *   each DDL statement safe to re-apply if a prior attempt partially ran —
         *   idempotency covers this RETRY case, not the SKIP case below.
         * - **DEV CAVEAT (do NOT drop):** a device that already ran an earlier
         *   (drop-only) v39 body persists `user_version = 39` with the old
         *   identityHash. On opening a build carrying THIS body Room finds
         *   `user_version` unchanged (39 == 39), runs NO migration at all, and
         *   `checkIdentity` fails on the hash mismatch → `IllegalStateException` at
         *   open — NOT rescued by `fallbackToDestructiveMigration` (which fires only
         *   on a version CHANGE). Idempotent DDL cannot help: the migration is never
         *   invoked. Such a device needs one clear-app-data / reinstall — identical to
         *   the sibling `MIGRATION_37_38` dev caveat, and the "installs that ran the
         *   pending version need one clear-app-data" rule for amended pending bodies.
         */
        val MIGRATION_38_39 = object : Migration(38, 39) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "DROP INDEX IF EXISTS `index_abandoned_server_identity_hostAuthority`"
                )
                // ADD the `(lane, serverFingerprint)` index backing the reattachment read
                // AbandonedServerIdentityDao.byFingerprintAndLane. Name + column
                // order MUST match Room's @Index-derived schema exactly, or
                // checkIdentity fails on a 38->39 device. `IF NOT EXISTS` keeps a
                // bench device that already ran an earlier v39 body idempotent.
                db.execSQL(
                    "CREATE INDEX IF NOT EXISTS `index_abandoned_server_identity_lane_serverFingerprint` " +
                        "ON `abandoned_server_identity` (`lane`, `serverFingerprint`)"
                )
            }
        }

        /**
         * **Schema 39 → 40.** Purely-additive
         * `CREATE TABLE sanctum_loss_ledger` — the append-only, monotonic ledger of
         * confirmed losses (the graduation sink for `SanctumReconciler`'s loss-watch
         * counters). No existing table touched; `sanctum_events` untouched.
         *
         * **A genuine new registered version.** v39 has SHIPPED, so the
         * schema-bump-at-release-tags discipline makes a fresh v39 -> v40 hop the
         * correct rung, NOT an amend-in-place of `MIGRATION_38_39`.
         *
         * **Sanctum-surface, but NO SanctumArchive co-bump here.** `sanctum_loss_ledger`
         * is earned Sanctum-surface content, but it is NOT carried in the
         * `SanctumArchive` envelope yet — the envelope co-bump
         * ([com.voxmachinaaudio.player.share.SanctumArchive.CURRENT_SCHEMA_VERSION]
         * 26 -> 27 + a paired `Hop26to27` mapper step) and the union-merge restore path
         * land with the backup integration, when the table is first
         * archived. Per the `CURRENT_SCHEMA_VERSION` KDoc rule the co-bump tracks tables
         * the archive CONSUMES; until carriage is wired, this table is not consumed, so
         * the envelope correctly stays at 26. The split (schema first, carriage later) is
         * deliberate — recorded here so the un-bumped envelope is not read as a
         * silent omission.
         *
         * **CREATE TABLE shape** must match Room's generated identity hash for
         * `sanctum_loss_ledger` exactly (column order fingerprint/title/artist/
         * firstHeldTs/detectedTs, NOT NULL on title + detectedTs, nullable artist +
         * firstHeldTs, PK(fingerprint)) — validated against `schemas/40.json` by
         * [Migration39_40Test] and the cold-jump sweep. `IF NOT EXISTS` keeps a bench
         * device that already ran an earlier v40 body idempotent.
         *
         * **Load-bearing:** appended to `addMigrations(...)` below; absent that entry
         * Room finds no 39 -> 40 path and falls through to
         * `fallbackToDestructiveMigration`, nuking `sanctum_events`.
         */
        val MIGRATION_39_40 = object : Migration(39, 40) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sanctum_loss_ledger` (" +
                        "`fingerprint` TEXT NOT NULL, " +
                        "`title` TEXT NOT NULL, " +
                        "`artist` TEXT, " +
                        "`firstHeldTs` INTEGER, " +
                        "`detectedTs` INTEGER NOT NULL, " +
                        "PRIMARY KEY(`fingerprint`))"
                )
            }
        }

        /**
         * **v40 -> v41.** Adds the low-band scan
         * scalars to `loudness_measurements` as twenty-six nullable REAL columns and one nullable INTEGER column, no defaults
         * (`lowBandLevelDb`, `lowCornerHz`, `lowPeakDbtp`, `sourceEnvelopePeakDbtp`; four
         * shelf ratios `shelfLowCross`, `shelfLowPower`, `shelfLoudnessCross`,
         * `shelfLoudnessPower`; the tier inputs `emptyBand40Db` … `emptyBand80Db`,
         * `synthBand40Db` … `synthBand80Db` and `shapingPeakDbtp`; the net-level inputs
         * `bandReferenceDb`, `shapingLoudnessCross`, `shapingShelfLoudnessCross` and
         * `shapingLoudnessPower`; `scanSampleRateHz`
         * (INTEGER, the rate the low-band scan ran at, tier 2's rate-term key); and the five upper-band columns `upperPeakDbtp`,
         * `upperLoudnessCross`, `upperShelfLoudnessCross`, `upperShapingLoudnessCross` and `upperLoudnessPower` (REAL, the peak and
         * four K products of the first-order 3 kHz high-pass). `sourceEnvelopePeakDbtp` holds `P_A`, the peak of the phase-halving
         * divider's envelope, not `P_band`. A device that ran an earlier v41 build
         * clears app data (the standing rule) and `schemas/41.json` regenerates. See [com.voxmachinaaudio.player.data.loudness.LoudnessMeasurementEntity].) Every
         * existing row reads them as NULL, which is the "not yet measured" state: the
         * backfill re-measures each row once (SongDao.lowBandUnmeasuredCandidates) and the
         * stored loudness figure stays in force meanwhile. No row, table or index is
         * otherwise touched. Validated against `schemas/41.json` by `Migration40_41Test`
         * and the cold-jump sweep.
         */
        val MIGRATION_40_41 = object : Migration(40, 41) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `lowBandLevelDb` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `lowCornerHz` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `lowPeakDbtp` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `sourceEnvelopePeakDbtp` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `shelfLowCross` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `shelfLowPower` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `shelfLoudnessCross` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `shelfLoudnessPower` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `emptyBand40Db` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `emptyBand50Db` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `emptyBand63Db` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `emptyBand80Db` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `synthBand40Db` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `synthBand50Db` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `synthBand63Db` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `synthBand80Db` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `shapingPeakDbtp` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `bandReferenceDb` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `shapingLoudnessCross` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `shapingShelfLoudnessCross` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `shapingLoudnessPower` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `scanSampleRateHz` INTEGER")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `upperPeakDbtp` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `upperLoudnessCross` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `upperShelfLoudnessCross` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `upperShapingLoudnessCross` REAL")
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `upperLoudnessPower` REAL")
            }
        }

        /**
         * **v41 -> v42.** Adds `songs.codec` (nullable TEXT, no
         * default): the codec our own readers find in a file, in FFmpeg's names, which the
         * library's codec-priority classification reads (`codecClassOf`). Every existing row
         * reads it as NULL, which classifies by MIME exactly as before.
         *
         * Then resets the tag-enrichment staleness sentinel (`lastEnrichedDateModified = NULL`) on every
         * `songs` row, the same two-part mechanism as [MIGRATION_25_27] and [MIGRATION_29_30]:
         * the `codec IS NULL` arm of [SongDao.tagEnrichmentCandidates] sits inside the group
         * AND-ed with the sentinel, so without the reset no existing row would be read for its
         * codec. The pass that follows reads each row once (one background tag pass; for
         * `.wma`/`.mka`/`.webm`, one FFmpeg open; also one for a `.wav` whose reader names no codec or `pcm_s16le`
         * and for an `.m4a`/`.mp4` whose reader names none) and stamps the sentinel again.
         *
         * Touches no other column and no other table (`user_dedup_overrides`,
         * `song_split_override` and the Sanctum tables are untouched). Validated against
         * `schemas/42.json` by `Migration41_42JvmTest`.
         */
        val MIGRATION_41_42 = object : Migration(41, 42) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `songs` ADD COLUMN `codec` TEXT")
                db.execSQL("UPDATE `songs` SET `lastEnrichedDateModified` = NULL")
            }
        }

        /**
         * **v42 -> v43.** Adds the beat grid to `loudness_measurements` as one nullable BLOB column, `tempoGrid`, no
         * default. Every existing row reads it as NULL, "never tried"; the backfill fills it while tempo is wanted
         * (SongDao.tempoUnmeasuredCandidates). No row, table or index is otherwise touched.
         */
        val MIGRATION_42_43 = object : Migration(42, 43) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL("ALTER TABLE `loudness_measurements` ADD COLUMN `tempoGrid` BLOB")
            }
        }

        /**
         * **Lossless DOWNGRADE 26 → 25.**
         *
         * An experimental schema v26 briefly added `title`/`artist` columns to
         * `sanctum_relic_art` (a durable-cornerstone-name attempt). It **never shipped to
         * Play** — it reached only a dev test device. The approach was reverted: durable
         * names live in `sanctum_song_witness` (existing infra), not here. This downgrade
         * returns any device that installed the v26 build to the canonical v25 schema
         * **without data loss** — SQLite's standard rebuild idiom drops only the two empty
         * columns while copying every row of the four canonical columns. Data is sacred:
         * no row is lost, no value altered. No-op for devices never at v26 (Room only
         * applies this when DB version > configured version 25). The recreated table
         * matches the v25 identity hash exactly (createSql copied from `schemas/25.json`).
         */
        val MIGRATION_26_25 = object : Migration(26, 25) {
            override fun migrate(db: SupportSQLiteDatabase) {
                db.execSQL(
                    "CREATE TABLE IF NOT EXISTS `sanctum_relic_art_v25` " +
                        "(`relicKey` TEXT NOT NULL, `songId` INTEGER, `thumbnailBlob` BLOB, " +
                        "`capturedTs` INTEGER NOT NULL, PRIMARY KEY(`relicKey`))"
                )
                db.execSQL(
                    "INSERT INTO `sanctum_relic_art_v25` " +
                        "(`relicKey`, `songId`, `thumbnailBlob`, `capturedTs`) " +
                        "SELECT `relicKey`, `songId`, `thumbnailBlob`, `capturedTs` " +
                        "FROM `sanctum_relic_art`"
                )
                db.execSQL("DROP TABLE `sanctum_relic_art`")
                db.execSQL("ALTER TABLE `sanctum_relic_art_v25` RENAME TO `sanctum_relic_art`")
            }
        }

        fun getInstance(context: Context): AppDatabase =
            instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    AppDatabase::class.java,
                    "voxmachina_library",
                )
                    .addMigrations(
                        MIGRATION_8_9,
                        MIGRATION_9_10,
                        MIGRATION_10_11,
                        MIGRATION_11_12,
                        MIGRATION_12_13,
                        MIGRATION_17_18,
                        MIGRATION_18_19,
                        MIGRATION_19_20,
                        MIGRATION_20_21,
                        MIGRATION_21_22,
                        MIGRATION_22_23,
                        // Squashed schema 23 → 24: single user-facing migration body subsuming the
                        // unreleased intermediate dev schema versions 24/25/26/27/28.
                        // See MIGRATION_23_24 KDoc above for the full aggregate delta.
                        MIGRATION_23_24,
                        // Schema 24 → 25. Strictly additive: adds `volumeUuid TEXT` (nullable) to
                        // `library_root`. Load-bearing: absent this entry Room falls
                        // through to fallbackToDestructiveMigration and nukes sanctum_events.
                        MIGRATION_24_25,
                        // LOSSLESS downgrade returning a dev test device from the reverted-and-
                        // never-shipped experimental v26 back to canonical v25 (drops the
                        // two empty relic title/artist columns; preserves every row). No-op
                        // on devices never at v26.
                        MIGRATION_26_25,
                        // Schema 25 → 27. Strictly
                        // additive: adds four nullable discriminator columns to `songs`.
                        // Hops 25 → 27 directly (v26 retired/skipped — see MIGRATION_25_27
                        // KDoc). Load-bearing: absent this entry Room falls through to
                        // fallbackToDestructiveMigration and nukes sanctum_events.
                        MIGRATION_25_27,
                        // Schema 27 → 28. Strictly
                        // additive: adds two nullable display columns (albumDisplayName,
                        // albumDisplayArtist) to `sanctum_events` — a Sanctum-SURFACE change
                        // (co-bumps SanctumArchive.CURRENT_SCHEMA_VERSION + adds a mapper
                        // step). Existing sanctum_events rows are byte-preserved (ADD COLUMN
                        // only). Load-bearing: absent this entry Room falls through to
                        // fallbackToDestructiveMigration and nukes sanctum_events.
                        MIGRATION_27_28,
                        // Schema 28 → 29. Strictly
                        // additive: adds one nullable stable-anchor column (songFingerprint)
                        // to `sanctum_events` — a Sanctum-SURFACE change (co-bumps
                        // SanctumArchive.CURRENT_SCHEMA_VERSION + adds a mapper step).
                        // Existing sanctum_events rows are byte-preserved (ADD COLUMN only).
                        // Load-bearing: absent this entry Room falls through to
                        // fallbackToDestructiveMigration and nukes sanctum_events.
                        MIGRATION_28_29,
                        // Schema 29 → 30. Creates the
                        // new `loudness_measurements` and `loudness_scan_failures`
                        // tables (no existing table touched by that half) AND also
                        // adds two nullable `songs` columns (`albumBarcode`,
                        // `recordLabel`) + resets the tag-enrichment staleness sentinel
                        // for every existing `songs` row — an existing-table change, per
                        // MIGRATION_29_30's KDoc. NOT a Sanctum-surface change either way — no
                        // SanctumArchive co-bump. `loudness_scan_failures` is part of this
                        // v29→v30 migration (no separate hop). Load-bearing: absent this
                        // entry Room falls through to fallbackToDestructiveMigration and
                        // nukes sanctum_events.
                        MIGRATION_29_30,
                        // Schema 30 → 31. Strictly
                        // additive: creates `enrichment_records` and `pending_enrichment`
                        // (no existing table touched). NOT a Sanctum-surface change — no
                        // SanctumArchive co-bump. Load-bearing: absent this entry Room
                        // falls through to fallbackToDestructiveMigration and nukes
                        // sanctum_events.
                        MIGRATION_30_31,
                        // Schema 31 → 32 identity-hash crash fix — [AppDatabase]'s
                        // own class KDoc "Schema at v32" paragraph + MIGRATION_31_32's
                        // own KDoc. Reconciles any of MIGRATION_30_31's
                        // intermediate-shape amendments a field device might already
                        // hold to the one final v31/v32 shape. Load-bearing: absent
                        // this entry Room finds no 31→32 path and falls through to
                        // fallbackToDestructiveMigration, nuking sanctum_events.
                        MIGRATION_31_32,
                        // Schema 32 → 33. Strictly additive: adds one nullable
                        // `orphanedSinceMs` column to `enrichment_records` (no
                        // existing table shape otherwise touched). NOT a
                        // Sanctum-surface change — no SanctumArchive co-bump.
                        // Load-bearing: absent this entry Room finds no 32→33
                        // path and falls through to fallbackToDestructiveMigration,
                        // nuking sanctum_events.
                        MIGRATION_32_33,
                        // Schema 33 → 34. Drop+recreate
                        // re-key of `sidecar_art_backup` from `songId` to the composite
                        // `(treeAuthority, parentDocId, backupFileName)` folder-location key
                        // — no data carried forward (see MIGRATION_33_34's
                        // own KDoc). NOT a Sanctum-surface change — no SanctumArchive
                        // co-bump. Load-bearing: absent this entry Room finds no 33→34 path
                        // and falls through to fallbackToDestructiveMigration, nuking
                        // sanctum_events.
                        // This SAME `MIGRATION_33_34` body also
                        // creates `pending_discogs_enrichment` and
                        // `discogs_candidate` (no existing table touched by
                        // that half) AND adds one NOT-NULL-DEFAULT-0 `songs`
                        // column (`enrichmentWriteBackGeneration`, the
                        // staleness marker). See that val's own
                        // KDoc and `addConcordantLedgerSchema`'s own KDoc. No separate
                        // migration entry — still v33→v34, one hop.
                        MIGRATION_33_34,
                        // Schema 34 → 35. Strictly additive: creates
                        // `enrolled_server` and `server_endpoint_dossier` (no
                        // existing table touched). NOT a Sanctum-surface
                        // change — no SanctumArchive co-bump. Load-bearing:
                        // absent this entry Room finds no 34→35 path and falls
                        // through to fallbackToDestructiveMigration, nuking
                        // sanctum_events.
                        MIGRATION_34_35,
                        // Schema 35 → 36.
                        // Strictly additive: three ADD COLUMN statements (no
                        // existing column touched). NOT a Sanctum-surface
                        // change — no SanctumArchive co-bump. Load-bearing:
                        // absent this entry Room finds no 35→36 path and
                        // falls through to fallbackToDestructiveMigration,
                        // nuking sanctum_events.
                        MIGRATION_35_36,
                        // Schema 36 → 37. Strictly additive: creates `tls_pin`
                        // (no existing table touched). NOT a Sanctum-surface
                        // change — no SanctumArchive co-bump. Load-bearing:
                        // absent this entry Room finds no 36→37 path and
                        // falls through to fallbackToDestructiveMigration,
                        // nuking sanctum_events.
                        MIGRATION_36_37,
                        // Schema 37 → 38. Strictly additive: creates
                        // `network_track_witness` + one nullable ADD COLUMN
                        // on `enrolled_server` (D4 schema support) + the D4 reattachment
                        // dead-letter table. NOT a Sanctum-surface change — no SanctumArchive co-bump.
                        // Load-bearing: absent this entry Room finds no 37→38
                        // path and falls through to
                        // fallbackToDestructiveMigration, nuking
                        // sanctum_events.
                        MIGRATION_37_38,
                        // Schema 38 → 39. Index-only, two ops: DROP INDEX
                        // index_abandoned_server_identity_hostAuthority (vestigial
                        // since the reattachment read became identity-keyed) + CREATE INDEX
                        // index_abandoned_server_identity_lane_serverFingerprint
                        // (backs byFingerprintAndLane). NOT a
                        // Sanctum-surface change — no SanctumArchive co-bump. See the migration's own
                        // KDoc. Load-bearing: absent this entry Room finds no
                        // 38→39 path and falls through to
                        // fallbackToDestructiveMigration, nuking sanctum_events.
                        MIGRATION_38_39,
                        // Schema 39 → 40. Purely
                        // additive: creates `sanctum_loss_ledger` (the append-only
                        // monotonic loss ledger — no existing table touched). A genuine
                        // new registered version: v39 shipped, so a fresh 39 -> 40 hop
                        // is the correct rung (schema-bump-at-release-tags discipline).
                        // No SanctumArchive co-bump yet — the table is
                        // not archived (see MIGRATION_39_40 KDoc).
                        // Load-bearing: absent this entry Room finds no 39 -> 40 path
                        // and falls through to fallbackToDestructiveMigration, nuking
                        // sanctum_events.
                        MIGRATION_39_40,
                        // v41: twenty-six nullable REAL columns and one nullable
                        // INTEGER column, the low-band scan scalars, on loudness_measurements (see
                        // MIGRATION_40_41 KDoc). Load-bearing for the same reason as
                        // every rung above.
                        MIGRATION_40_41,
                        // v42: one nullable TEXT column,
                        // songs.codec, and the tag-enrichment sentinel reset (see
                        // MIGRATION_41_42 KDoc). Load-bearing for the same reason as every
                        // rung above.
                        MIGRATION_41_42,
                        // v43: one nullable BLOB column, the beat grid, on loudness_measurements
                        // (see MIGRATION_42_43 KDoc). Load-bearing for the same reason as every rung above.
                        MIGRATION_42_43,
                    )
                    // Migration posture:
                    //  - 12 → 13 has a script (MIGRATION_12_13 above) — preserves
                    //    user-authored tables (song_split_override, user_dedup_overrides)
                    //    for the single-step 12 → 13 hop only.
                    //  - 13 → 14 has NO script — destructive. Falls through to destructive fallback.
                    //  - 14 → 15 has NO script — destructive. Falls through to destructive fallback.
                    //  - 15 → 16 has NO script — destructive. Falls through to destructive
                    //    fallback. Fingerprint loosened six → four axes; existing
                    //    `logical_song` / `song_logical_membership` rows are dropped
                    //    and rebuilt by GroupingPass on first post-upgrade sync.
                    //  - 16 → 17 has NO script — destructive. Field
                    //    evidence: MediaStore on at least one OEM-ROM populates `album`
                    //    from the parent folder name; one physical FLAC copy-pasted into
                    //    two genre folders surfaced as two rows with divergent `album`
                    //    values, splitting the four-axis fingerprint despite identical
                    //    bytes. The fingerprint loosens further to three axes
                    //    (title|artist|durationBucket10ms): `album` is dropped (the most
                    //    fragile tag axis) and the duration bucket tightens from 100ms
                    //    to 10ms to restore the discrimination a stale album axis would
                    //    have provided. Different masters/remasters of the same title
                    //    typically differ by tens of ms in mastering edits, so they
                    //    do not collide; byte-identical copies do. Same rebuild-on-
                    //    first-sync mechanic.
                    //
                    // No-op Migration markers must not be registered: Room validates each
                    // registered Migration's resulting schema hash against the target
                    // version's expected hash. A no-op body leaves the database at the
                    // prior hash → IllegalStateException at startup → app crash for any
                    // device on the source schema attempting to upgrade.
                    // `fallbackToDestructiveMigration` does NOT rescue from a registered-
                    // migration validation failure. Leaving the markers out lets Room route
                    // through the destructive-fallback path as designed.
                    //
                    // Multi-jump ≤12 → 17: MIGRATION_12_13 runs first and preserves user
                    // tables for that hop only, then no migration is registered for
                    // 13 → 17, so fallbackToDestructiveMigration fires for the remaining
                    // gap and wipes them. The 12 → 13 preservation guarantee is
                    // hop-scoped, not cross-jump — the user-authored tables
                    // (song_split_override, user_dedup_overrides) are accepted-loss
                    // beyond schema 13 across the 13 → 14 / 14 → 15 /
                    // 15 → 16 / 16 → 17 bumps. Every row re-ingests on first
                    // post-upgrade sync.
                    //
                    // dropAllTables = true: explicit form of the deprecated no-arg
                    // fallbackToDestructiveMigration() — equivalent semantics.
                    //
                    // **This fallback does NOT cover same-version identity drift
                    // (see [AppDatabase]'s own class KDoc "Schema
                    // at v32" paragraph).** It fires ONLY when Room finds a
                    // version-number GAP with no registered migration path. A
                    // device whose `user_version` already equals the compiled
                    // target version but whose stored `identityHash` diverges
                    // (because the SAME version number was amended in place across
                    // multiple builds a device actually ran) never reaches this
                    // fallback at all — Room's `checkIdentity` throws first. The
                    // only durable fix is: once a `MIGRATION_n_n+1` body has been
                    // compiled into ANY build that reached a real device (dev
                    // device included), it is FROZEN — the next schema mutation
                    // bumps `version` and adds a new migration, never amends that
                    // body in place again, however small the change.
                    //
                    // RELEASE GATE — load-bearing safety net for sanctum_events:
                    // The destructive fallback above silently nukes sanctum_events
                    // (lifetime play history, unrebuildable) on any UNREGISTERED
                    // version gap. Per-step MigrationXX_YYTest files catch single-hop
                    // breakage but cannot catch multi-hop cold-jump bugs — the
                    // developer device never executes those paths. Two parameterized
                    // androidTest sweeps cover the gap structurally:
                    //   - AllVersionsMigrationSweepTest: walks every live entry
                    //     version (v17..v24) through the full registered chain to
                    //     HEAD, asserting Room's schema-identity-hash validates at
                    //     each cold-jump endpoint. Catches the failure mode that
                    //     ships a schema-hash mismatch to users (would crash, not
                    //     nuke — but inflicts a hotfix scramble).
                    //   - SanctumSurvivalSweepTest: seeds a sanctum_events row at
                    //     v23 and v24, walks to HEAD, asserts row data survives.
                    //     Catches the failure mode that would silently drop or
                    //     rebuild the Sanctum spine across a multi-hop walk.
                    // Both MUST run green on emulator/device before any release tag
                    // that bumps `version` above. A per-step migration test that was
                    // written but never executed on an emulator can let a schema-hash
                    // mismatch ship (a missed CREATE INDEX is the typical case).
                    // The per-step five-axis migration discipline is necessary
                    // but not sufficient — these sweeps are the sixth axis.
                    .fallbackToDestructiveMigration(dropAllTables = true)
                    .build()
                    .also { instance = it }
            }
    }
}
