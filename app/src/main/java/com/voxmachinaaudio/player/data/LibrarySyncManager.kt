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

package com.voxmachinaaudio.player.data

import android.app.ActivityManager
import android.content.ContentResolver
import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.CancellationSignal
import android.os.Looper
import android.provider.MediaStore
import android.util.Log
import com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge
import com.voxmachinaaudio.player.audio.mp4.Mp4AtomWalker
import com.voxmachinaaudio.player.common.asValidYear
import com.voxmachinaaudio.player.common.foldForIdentity
import com.voxmachinaaudio.player.data.saf.SafConstants
import com.voxmachinaaudio.player.data.enrichment.writeback.SafChildLister
import com.voxmachinaaudio.player.data.enrichment.writeback.SafDirEntry
import com.voxmachinaaudio.player.data.enrichment.writeback.SongDaoParentDocumentUriResolver
import com.voxmachinaaudio.player.data.lyrics.LyricAssembly
import com.voxmachinaaudio.player.data.lyrics.LyricCandidate
import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer
import com.voxmachinaaudio.player.data.lyrics.SidecarLrcReader
import com.voxmachinaaudio.player.data.lyrics.SidecarLrcResult
import com.voxmachinaaudio.player.data.lyrics.toCandidate
import com.voxmachinaaudio.player.data.db.ArtLivenessCandidate
import com.voxmachinaaudio.player.data.db.ART_PAGE_SIZE
import com.voxmachinaaudio.player.data.db.ArtUpdate
import com.voxmachinaaudio.player.data.db.ScanDirCacheEntity
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.db.TagEnrichmentUpdate
import com.voxmachinaaudio.player.data.db.UnresolvedArtWithApic
import com.voxmachinaaudio.player.data.db.forEachKeysetPage
import com.voxmachinaaudio.player.data.db.toSong
import java.util.Locale
import java.util.UUID
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference

/**
 * Coerces DSD-MIME rows to bitDepth=null at MediaStore cursor extraction.
 * The DSF spec's `bits_per_sample` field is a byte-order indicator (1=LSB-first,
 * 8=MSB-first), not a per-sample bit depth. Storing the MS value (typically 1)
 * would surface as a "1-bit" Bit-Depth filter chip, which would misstate the file
 * (Charter B3). DSD has no per-sample bit depth.
 *
 * Top-level so unit tests can exercise it without instantiating LibrarySyncManager
 * (row-iteration tests in pure JVM are not possible without Robolectric).
 */
internal fun derivedBitDepth(mimeType: String?, raw: Int?): Int? =
    if (mimeType?.lowercase() in SongEntity.DSD_MIME_TYPES) null else raw

/**
 * Witnessed MIME correction at MediaStore cursor extraction.
 *
 * Many ROMs label an unambiguous niche extension with a generic container MIME — the
 * dominant case being `.opus` reported as `audio/ogg` (Opus is Ogg-contained). For the
 * unambiguous niche set the file extension is the truer witness, so prefer
 * [FilesystemScanPolicy.NICHE_EXTENSIONS] over the OEM MIME. This applies the same
 * NICHE-first precedence the incapable MS-seed path already uses at
 * `MediaAnnalist.buildFromMediaStoreSeed` (the `NICHE_EXTENSIONS[ext] ?: entity.mimeType`
 * guard; `arbitrateMsSeed` then carries that value forward), and the `containerFormat`
 * extension witness applied on the same cursor row. Tier 1/2 capable rows bypass the
 * Annalist and so would otherwise persist the raw OEM MIME unwitnessed.
 *
 * Idempotent for rows MediaStore already labelled canonically. `.ogg` / `.oga` are
 * intentionally absent from [FilesystemScanPolicy.NICHE_EXTENSIONS] (ambiguous container —
 * Vorbis / FLAC / Opus / Speex) and correctly fall through to the OEM MIME.
 *
 * Top-level so unit tests can exercise it without instantiating LibrarySyncManager
 * (row-iteration tests in pure JVM are not possible without Robolectric).
 *
 * @param fileName the row's display name / DATA basename; extension is read from it.
 * @param rawMime the MediaStore `MIME_TYPE` cursor value (may be null).
 */
internal fun witnessedMimeType(fileName: String?, rawMime: String?): String? =
    FilesystemScanPolicy.NICHE_EXTENSIONS[
        (fileName ?: "").substringAfterLast('.', "").lowercase()
    ] ?: rawMime

/**
 * Sidecar-cultured ownership predicate. Single source of truth for the
 * Precedence rule: extensions in [LibrarySyncManager.SIDECAR_AUTHORITATIVE_EXTENSIONS]
 * (currently `dsf`, `dff`, `wv`) route by SAF (folder-witness) authority, not by source-temporal
 * precedence. Called from BOTH enforcement seams — the MS-phase Arbiter
 * ([applySidecarCulturedArbiterExemption]) and the SAF-phase dedup gate
 * ([applySidecarCulturedDedupGate]) — so the set membership check has exactly one home.
 *
 * Top-level so unit tests can exercise it without instantiating LibrarySyncManager
 * (precedent: [derivedBitDepth], [applySidecarCulturedDedupGate]).
 */
internal fun isSidecarAuthoritative(fileName: String): Boolean =
    fileName.substringAfterLast('.', "").lowercase() in LibrarySyncManager.SIDECAR_AUTHORITATIVE_EXTENSIONS

/**
 * Pre-filter predicate. Returns `true` when
 * [entity] should be EXCLUDED from the MS-leg new-row demux ([LibrarySyncManager.buildSeedEntitiesParallel]
 * at the `newIds` site) because it is sidecar-cultured ([isSidecarAuthoritative]) AND a live SAF
 * twin already covers it — i.e. its `(canonicalLocation, fileName)` is present in [fsKeys] (the keys
 * of the per-sync `fsRowMap`). Such a row would be discarded by the Arbiter exemption
 * ([applySidecarCulturedArbiterExemption]) after a wasted FD-open + DSDIFF/DSF header parse; this
 * predicate skips the demux entirely.
 *
 * Pure (no I/O, no clock, no mutation) and keyed on the SAME pair the exemption consults, so the
 * verdict matches and self-healing holds: a missing SAF twin (cold-start, grant-revoked,
 * DSD-without-grant) yields `false` here ⇒ the row proceeds to normal SOURCE_MEDIASTORE ingest.
 *
 * Top-level so unit tests can exercise it without instantiating LibrarySyncManager
 * (precedent: [isSidecarAuthoritative], [applyQuietAnnalistGate], [derivedBitDepth]).
 */
internal fun isSparedSidecarSeed(
    entity: SongEntity,
    fsKeys: Set<Pair<String, String>>,
): Boolean =
    isSidecarAuthoritative(entity.fileName) &&
        (entity.canonicalLocation to entity.fileName) in fsKeys

/**
 * Sidecar-cultured dedup gate. Returns true if [entity] should pass into the SAF upsert
 * batch; false to filter it out. When the key collides with an MS row AND the extension is
 * sidecar-cultured (per [isSidecarAuthoritative]), repossesses the MS-seed row (SAF wins) — see
 * the sidecar branch below.
 *
 * Defensive backstop in the SAF phase: with the Arbiter exemption
 * ([applySidecarCulturedArbiterExemption]) closing the cross-source migration loop in the
 * MS phase, this gate also clears any pre-existing cached MS rows in the same sync —
 * paired enforcement at both seams.
 *
 * Top-level so unit tests can exercise it without instantiating LibrarySyncManager.
 *
 * **Return-path enumeration (three, NOT a tri-state — the byte-for-byte untouched paths and the
 * adapted sidecar branch just happen to share the boolean domain):**
 *  - `key !in mediaStoreKeys` → `true` (no collision; normal upsert). Untouched.
 *  - collision but NOT sidecar-authoritative → `false` (MS remains authoritative; SAF entity
 *    dropped, nothing upserted here). Untouched.
 *  - collision AND sidecar-authoritative (the branch below) → `false`, but for a DIFFERENT
 *    reason: the entity is upserted INSIDE [SongDao.repossessCanonicalKeyAndUpsert], so the
 *    caller's batch must exclude it to avoid a redundant (benign, Room `@Upsert` no-op) second
 *    upsert.
 *
 * The sidecar branch routes the MS-seed repossession through
 * [SongDao.repossessCanonicalKeyAndUpsert] instead of a bare delete, so a manual
 * `song_split_override` on the MS-seed loser survives the SAF authority handoff instead of
 * silently CASCADE-evaporating. MANDATORY `runCatching` wrap (this predicate runs inside the
 * caller's `.filter{}` over the whole SAF batch): on
 * failure the `@Transaction` rolls back (stale MS row survives) and this call still returns
 * `false` — SAF loses this cycle's row (self-heals next sync; the surviving MS row keeps serving
 * the file in the meantime, so no data loss, just a one-cycle authority-handoff delay).
 */
internal suspend fun applySidecarCulturedDedupGate(
    songDao: com.voxmachinaaudio.player.data.db.SongDao,
    entity: SongEntity,
    key: Pair<String, String>,
    mediaStoreKeys: Set<Pair<String, String>>,
    mediaStoreCanonicalKeyToId: Map<Pair<String, String>, Long>,
    deleteArt: ((Long) -> Unit)? = null,
    // Re-arm seam: fired exactly once, ONLY when the repossess call
    // below actually COMMITS the MS-seed→SAF authority handoff (the
    // `.onSuccess` branch) — never on the plain pass-through `true` branches
    // (no collision, or the defensive msRowId==null branch) and never on
    // `.onFailure` (the `@Transaction` rolled back). Defaults to a no-op so
    // existing callers (unit tests exercising this top-level function directly)
    // are unaffected.
    onRepossessed: (() -> Unit)? = null,
): Boolean {
    if (key !in mediaStoreKeys) return true
    if (!isSidecarAuthoritative(entity.fileName)) return false
    val msRowId = mediaStoreCanonicalKeyToId[key]
    if (msRowId != null) {
        runCatching {
            songDao.repossessCanonicalKeyAndUpsert(msRowId, SongEntity.SOURCE_MEDIASTORE, entity)
        }.onSuccess {
            onRepossessed?.invoke()
            // art-delete wrapped: it runs outside the outer runCatching (onSuccess), so
            // contain its own throw to preserve the filter's batch-safety invariant.
            runCatching { deleteArt?.invoke(msRowId) }
        }.onFailure {
            android.util.Log.w("LibrarySyncManager", "ms-row-replace failed for $key", it)
        }
        // Single true→false flip: the entity is now
        // upserted (on success) INSIDE repossessCanonicalKeyAndUpsert, or skipped-this-cycle
        // (on failure) — either way the caller's batch must exclude it.
        return false
    }
    // msRowId == null is unreachable when this branch is reached (both maps
    // derive from the same mediaStoreKeysList pass, LSM:~4631-4639); defensive null-guard
    // leaves the entity passing through with no delete.
    return true
}

/**
 * Arbiter-seam complement to [applySidecarCulturedDedupGate]: when the MS newIds
 * loop finds an existing FS row at the same canonical key for a sidecar-cultured
 * extension, the MS candidate is dropped before it can re-promote authority.
 * Closes the MS↔SAF churn loop that would otherwise re-flip every sync.
 *
 * Enforcement seam (paired with [applySidecarCulturedDedupGate]).
 *
 * Returns `true` when the Arbiter should SKIP this MS row entirely (no migration,
 * no upsert). Returns `false` for non-sidecar-cultured extensions or when no FS
 * row covers the file.
 */
internal fun applySidecarCulturedArbiterExemption(
    fsRowId: Long?,
    entity: SongEntity,
): Boolean = fsRowId != null && isSidecarAuthoritative(entity.fileName)

/**
 * Quiet Annalist gate. Returns `true` if the scan item can be SKIPPED — its cached
 * row's `(dateModified, uri)` matches the SAF cursor witness — so the heavy
 * [MediaAnnalist.buildEntity] (lineage attestation phase at LSM:681-685) does NOT
 * need to fire on this item. Returns `false` to keep the item lineage-bound (fan-out
 * proceeds as usual).
 *
 * Pure: no I/O, no logging, no clock, no random, no mutation of inputs.
 * Top-level so unit tests can exercise it without instantiating LibrarySyncManager.
 *
 * Invariants:
 * - **docid-rotation:** when SAF re-issues a different docId for the same physical
 *   file, the URI-mismatch precondition forces a `buildEntity` so refresh-in-place at
 *   `LSM:2888-2892` still fires.
 * - **partition + predicate** execute synchronously inside `rescanMutex.withLock`
 *   (production path; the `internal` test-path bypass at `LSM:275-284` is by design).
 * - **purity** (above).
 * - **stable contract:** signature + purity are stable; the
 *   partition altitude is movable within `LSM:2816-2849` but should not be relocated
 *   above `LSM:2836` (breaks the overlay domain) nor at/after `LSM:2850` (the
 *   `supervisorScope` fan-out site).
 */
internal fun applyQuietAnnalistGate(
    item: com.voxmachinaaudio.player.data.scan.ScanItem,
    canonicalKey: Pair<String, String>?,
    cached: com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection?,
): Boolean {
    if (canonicalKey == null) return false                          // opaque-authority edge
    if (cached == null) return false                                // first-sync ⇒ no cache ⇒ bound
    if (item.lastModified <= 0L) return false                       // broken-mtime degradation
    if (item.lastModified != cached.dateModified) return false      // changed ⇒ bound
    if (cached.uri != item.documentUri.toString()) return false     // docid-rotation safety
    return true                                                      // skip — no buildEntity, no upsert, no dedup pass
}

/**
 * True when the SAF scan item's file changed since the prior sync, the key that
 * re-admits a retry-parked track to the loudness scan. It is never "[applyQuietAnnalistGate] returned false": that gate
 * also returns false for a missing key or cache, a broken modification time and a URI rotation. A prior
 * `dateModified` of 0 is never a change: the one-time niche sentinel zeroes the value (`runNicheTagSchemaSentinel`,
 * `SongDao.zeroDateModifiedByIds`) and a later sync restores it, and that restore re-admits nothing.
 * Pure.
 */
internal fun isSafFileChangedSincePriorSync(
    item: com.voxmachinaaudio.player.data.scan.ScanItem,
    cached: com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection?,
): Boolean =
    cached != null && cached.dateModified != 0L && item.lastModified > 0L && item.lastModified != cached.dateModified

/**
 * Of the MediaStore ids whose `DATE_MODIFIED` changed, those whose prior cached
 * value was not 0 (a restore from the sentinel's 0 is not a change). Pure.
 */
internal fun mediaStoreChangedIdsToReadmit(changedIds: Collection<Long>, cachedIdMap: Map<Long, Long>): List<Long> =
    changedIds.filter { cachedIdMap[it] != 0L }

/**
 * Re-arm seam decision. Pure
 * extraction of "should [LibrarySyncManager.syncFilesystem] fire the
 * consolidated admission-watermark nudge" — the reduction that function's own
 * three admission-creating write paths (SAF-scan new-song upsert,
 * [applySidecarCulturedDedupGate] MS-seed repossession,
 * docid-rotation [SongDao.repossessCanonicalKeyAndUpsert] repossession) feed
 * into before consulting [LibrarySyncManager.nudgeEnrichmentAdmissionWatermarks].
 * `syncFilesystem` tracks each path's per-cycle outcome as its own local
 * `Boolean` (a path can fire zero-to-many times across the batch; the local
 * folds that down to "did it fire at least once this cycle") and calls this
 * function once, at the `finally` fire point, instead of consulting a single
 * running OR'd flag directly — so the decision itself is unit-testable
 * without a `LibrarySyncManagerTest` harness (Room/SAF/Context fakes).
 *
 * Top-level so unit tests can exercise it directly (precedent: [shouldRun]
 * in [com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner]).
 */
internal fun shouldRearmAdmission(
    didUpsert: Boolean,
    didDedupRepossess: Boolean,
    didDocidRepossess: Boolean,
): Boolean = didUpsert || didDedupRepossess || didDocidRepossess

/**
 * Diff-based library sync between MediaStore and Room cache.
 * Owns the library lifecycle: sync, art extraction, rescan.
 *
 * Android-edge (Charter §I.6). Engine untouched.
 *
 * Cold start: emit cached songs instantly → diff against MediaStore → upsert/delete →
 * background art extraction for unresolved tracks.
 */
open class LibrarySyncManager(
    // Constructor param is `ctx` to avoid shadowing the private `context` property below.
    // Default-value expressions for `sourceFidelityProbe` + `mediaAnnalist` reference `ctx` (the param,
    // resolvable in constructor scope); class-body references use `context` (the
    // property assigned from `ctx` at line ~513).
    ctx: Context?,
    private val songDao: SongDao,
    /**
     * Optional source-fidelity probe used by both Tier 2 (probe-only ingest of capable
     * MS rows missing fidelity fields) and Tier 3 (Annalist standard-format path).
     * Default wires to the real [ContentResolver] when [ctx] is non-null. Tests
     * may pass null explicitly.
     *
     * Declared BEFORE [mediaAnnalist] so the latter's default expression can reference it
     * (Kotlin: default-value expressions may reference earlier parameters only).
     */
    internal val sourceFidelityProbe: SourceFidelityProbe? =
        ctx?.contentResolver?.let { SourceFidelityProbe(it) },
    /**
     * LSM-owned [FolderCueFinder]; lifecycle
     * is one LSM instance, cache lifetime is one scan (cleared adjacent to
     * [FolderArtFinder.clearCache] at scan-end ceremony). Threaded into [mediaAnnalist]
     * ctor so Annalist's lazy `extractorCtx` block can capture it inside the
     * `findFolderCueByUri` closure.
     *
     * Declared BEFORE [mediaAnnalist] so the latter's default expression can reference it
     * (Kotlin: default-value expressions may reference earlier parameters only).
     * Default `ctx?.let { FolderCueFinder(it) }` mirrors the [sourceFidelityProbe] shape;
     * tests may pass null explicitly.
     */
    internal val folderCueFinder: FolderCueFinder? = ctx?.let { FolderCueFinder(it) },
    // MediaAnnalist MUST receive Context — its SAF `buildEntity(scanItem)` path
    // returns null on null context (MediaAnnalist.kt:890), which would silently drop
    // every SAF-discovered row before upsert. Granted Tree SAF leg depends on this.
    private val mediaAnnalist: MediaAnnalist = MediaAnnalist(
        sourceFidelityProbe = sourceFidelityProbe,
        context = ctx,
        folderCueFinder = folderCueFinder,
    ),
    private val upgradeStateStore: com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore,
    private val accessor: FileSystemAccessor = DefaultFileSystemAccessor(),
    /** Injectable for unit tests — overrides [System.nanoTime] for log-throttle determinism. */
    internal val nanoTime: () -> Long = System::nanoTime,
    /** Injectable for unit tests — overrides [Build.VERSION.SDK_INT] for gate condition testing. */
    internal val sdkInt: Int = Build.VERSION.SDK_INT,
    /**
     * Injectable for unit tests — overrides [ActivityManager.isLowRamDevice] when non-null.
     * Null (default) in production: the lazy property reads the real [ActivityManager].
     */
    internal val isLowRamDeviceOverride: Boolean? = null,
    /**
     * Injected runtime store for device-specific sync state (MediaStore version map).
     * Null-default for test compatibility: when null, all read/write operations are no-ops
     * (reads return empty map; writes are discarded). Production callers MUST pass a real
     * instance; null is only valid for existing tests that do not exercise the health logic.
     *
     * Excluded from Auto Backup — see `data_extraction_rules.xml` and `backup_rules.xml`.
     */
    internal val librarySyncRuntimeStore: com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore? = null,
    /**
     * Test-seam abstraction for mounted-volume enumeration used in sync-time UUID
     * re-resolve ([reconcileVolumeUuids]). Defaults to the Android production wrapper;
     * tests may inject [com.voxmachinaaudio.player.data.saf.FakeStorageVolumeProvider].
     *
     * Construction is wrapped in [runCatching] so that null-base
     * [android.content.ContextWrapper] test harnesses (which NPE on framework calls)
     * fall through to the empty-fallback object literal; production wiring is unchanged.
     */
    internal val storageVolumeProvider: com.voxmachinaaudio.player.data.saf.StorageVolumeProvider =
        ctx?.let { runCatching { com.voxmachinaaudio.player.data.saf.AndroidStorageVolumeProvider(it) }.getOrNull() }
            ?: com.voxmachinaaudio.player.data.saf.NullStorageVolumeProvider,
    /**
     * Test-seam abstraction for sync-time SAF permission verification used in
     * [reconcileVolumeUuids]. Defaults to the Android production wrapper backed by
     * `context.contentResolver`; tests may inject
     * [com.voxmachinaaudio.player.data.saf.FakePersistableUriPermissionProbe].
     *
     * Construction via [android.content.Context.getContentResolver] is
     * wrapped in [runCatching] so that null-base [android.content.ContextWrapper] test
     * harnesses fall through to the false-returning fallback object literal; production
     * wiring is unchanged.
     */
    internal val permissionProbe: com.voxmachinaaudio.player.data.saf.PersistableUriPermissionProbe =
        ctx?.let { runCatching { com.voxmachinaaudio.player.data.saf.AndroidPersistableUriPermissionProbe(it.contentResolver) }.getOrNull() }
            ?: com.voxmachinaaudio.player.data.saf.NullPersistableUriPermissionProbe,
    /**
     * Injectable [LibraryRootDao] override for unit tests of [reconcileVolumeUuids].
     *
     * In production this is null; [reconcileVolumeUuids] obtains the DAO from
     * [com.voxmachinaaudio.player.data.db.AppDatabase.getInstance] (the same
     * pattern used by [reconcileGrants], [revokeLibraryRoot], and other sync methods).
     * Tests that cannot instantiate a real [AppDatabase] supply a
     * [com.voxmachinaaudio.player.data.db.LibraryRootDao] fake here to exercise
     * the five reconcile branches end-to-end via pure JVM.
     */
    internal val libraryRootDaoOverride: com.voxmachinaaudio.player.data.db.LibraryRootDao? = null,
    /**
     * Runtime-only reachability witness.
     *
     * When non-null, [syncFilesystem] probes all roots at sync-entry and then filters
     * the walk-set to exclude unreachable roots before calling [SafFilesystemScanner].
     * Null in tests that do not exercise this behaviour (null → walk all roots, fail-open).
     *
     * Written by PlaybackService; injected here so LibrarySyncManager reads the single
     * shared StateFlow (no independent mount probe inside LSM). NOT LSM-internal
     * (LSM is sync-scoped; coordinator is service-lifetime).
     */
    internal val mountWitnessCoordinator: com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator? = null,
    /**
     * Injectable for unit tests — [reReadSingleDocument]'s [SafFilesystemScanner].
     * Null (default) in production: [reReadSingleDocument] constructs its own
     * `SafFilesystemScanner(ctx)`, mirroring [syncFilesystem]'s own local
     * construction (no shared/stored scanner instance). Tests inject a stub subclass overriding
     * [SafFilesystemScanner.discoverSingleDocument] so the DAO-repossession-vs-
     * plain-upsert branching in [reReadSingleDocument] can be exercised in
     * pure JVM without a real `content://` provider.
     */
    internal val singleDocumentScannerOverride: SafFilesystemScanner? = null,
    /**
     * The SAME process-wide instance
     * ([com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock.shared])
     * [com.voxmachinaaudio.player.data.enrichment.writeback.TagWriteBackOrchestrator]
     * holds across its crash-atomic swap motion (capture→commit→write→swap→
     * re-read→rebind) — see that class's own KDoc's "WIRED" section for the
     * full account of the race this closes. `syncFilesystem`'s per-file
     * deletion prune consults [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock.isLocked]
     * before flagging a currently-write-locked document a deletion
     * candidate — a document transiently absent mid-swap must never be read
     * as "genuinely deleted." Null (default) means no lock is consulted and no
     * document is ever excluded — only a caller that explicitly supplies the
     * shared lock (production: `PlaybackViewModel`'s own construction) gets
     * the guard. Passing a caller-local `WriteBackLock()` instead of
     * [com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock.shared]
     * would silently defeat this guard (that class's own KDoc: "invisible to
     * every other subsystem").
     */
    private val writeBackLock: com.voxmachinaaudio.player.data.enrichment.writeback.WriteBackLock? = null,
    /**
     * The loudness failure ledger whose rows a changed file clears
     * ([readmitChangedSongs]). Null (default) in production: the DAO is resolved lazily from [AppDatabase] through the
     * context, only when a changed song exists, as [libraryRootDaoOverride] is. Tests inject a fake.
     */
    internal val loudnessScanFailureDaoOverride: com.voxmachinaaudio.player.data.loudness.LoudnessScanFailureDao? = null,
) {
    /**
     * Application context. Non-null in production. Nullable only for unit-testing
     * [syncFilesystem] in isolation.
     *
     * Passing null for context is ONLY valid if the caller will exclusively call
     * [syncFilesystem] directly (internal test use). Calling [sync], [resolveArt],
     * [fullRescan], or [registerObserver] with a null context will throw
     * [NullPointerException] at the first context access, not at construction.
     * A runtime construction guard is intentionally omitted here to preserve the
     * null-context test path. The structural improvement (extracting [syncFilesystem]
     * to a separate testable class) is deferred.
     */
    private val context: Context? = ctx

    /**
     * Per-directory sidecar art finder. Cache lifetime = one scan.
     *
     * Cleared at the end of [sync] via [FolderArtFinder.clearCache] (after [reapOrphanArt]).
     * Allocated once per [LibrarySyncManager] instance; reused across successive sync() calls.
     */
    // FolderArtFinder requires Context for SAF-based sidecar walks.
    // Lazy so context-null test paths can construct LSM without immediate instantiation.
    private val folderArtFinder: FolderArtFinder by lazy { FolderArtFinder(context!!) }

    /**
     * Per-scan grant-snapshot cache. Populated lazily on the first
     * [resolveTreeUriFor] call within a scan; cleared at scan-end ceremony adjacent
     * to [folderArtFinder.clearCache] / [FolderCueFinder.clearCache], and on demand by [clearGrantSnapshot]. Reading
     * `library_root` once per scan rather than once per row trims O(rows) DAO trips
     * to O(1) for SAF-heavy libraries.
     */
    @Volatile
    private var grantSnapshot: List<com.voxmachinaaudio.player.data.db.LibraryRootEntity>? = null

    /**
     * Drops the cached [grantSnapshot] so the next [resolveTreeUriFor] re-reads
     * `library_root`. Callers that hold a long-lived instance outside a scan (the
     * review screens' re-read instance) call this before each resolution so a folder
     * granted after the instance was built is seen.
     */
    internal fun clearGrantSnapshot() {
        grantSnapshot = null
    }

    /**
     * Per-sync scope-prefix snapshot for cross-leg admission control.
     *
     * Derived once at the top of [sync] (inside `rescanMutex`) from
     * [libraryRootDao.all()] via
     * [com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.canonicalPrefixForTreeUri].
     * Consumed by [isWithinGrantedScope] at the three MS-leg persistence seams
     * ([sync]'s Arbiter loop, the FS→MS migration branch, and the
     * `toUpsertChanged` assembly).
     *
     * NOT consumed by the SAF leg: [syncFilesystem] (SAF filter site 4) and
     * [registerSafObserversAsync] (SAF filter site 5) BOTH re-derive their own
     * filter inline from `libraryRootDao.all()` via
     * [com.voxmachinaaudio.player.data.saf.SafAdmissionPolicy.isAdmissibleAuthority].
     * This redundancy is intentional — `syncFilesystem` is also reached via a
     * standalone test seam (null-context path) where `currentScopePrefixes` is not
     * populated. Two DAO reads per `sync()` is the cost of the standalone testability
     * seam.
     *
     * This list is MS-leg only: it contains filesystem-shaped prefixes derived from
     * [com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.canonicalPrefixForTreeUri]
     * and covers only [com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY]
     * grants. SAF-leg admission lives in [com.voxmachinaaudio.player.data.saf.SafAdmissionPolicy]
     * and is evaluated independently at the two SAF filter sites.
     *
     * Empty list ⇒ MS-leg admits nothing (no grants, post-revoke, or all grants are
     * vendor-authority — opaque-authority grants contribute no MS-leg prefix). SAF-leg
     * may still admit opaque-authority grants via [SafAdmissionPolicy.isAdmissibleAuthority].
     */
    @Volatile
    private var currentScopePrefixes: List<String> = emptyList()

    init {
        // Late-bind the Annalist resolver
        // after construction. ctor-default expressions cannot reference unbound instance
        // methods on the constructing class; assignment here closes the gap. Test paths
        // that pass an explicit `mediaAnnalist =` override accept the post-bind no-op
        // (their stub Annalist's `resolveTreeUri` stays null, cascade arm skips cleanly).
        mediaAnnalist.resolveTreeUri = { authority, parentDocId ->
            resolveTreeUriFor(authority, parentDocId)
        }
    }

    /**
     * SAF-grant resolver for a row's (treeAuthority, parentDocId) pair.
     *
     * Extracted from [findSidecarForRow]'s inline grant-match block
     * so [MediaAnnalist] can share the same resolution logic at extract time. Uses
     * the per-scan [grantSnapshot] cache to avoid repeated `library_root` reads
     * across a scan-batch.
     *
     * Disambiguation precedence (preserved from [findSidecarForRow]):
     *  1. Hierarchical authorities — prefix-or-equal match between `parentDocId` and
     *     the grant's `rootDocId`.
     *  2. Opaque authorities — single-grant fallback via [opaqueSingleGrantFallback].
     *
     * Returns null when no grant matches (revoked grant, opaque-disambig miss,
     * MS-only row with null SAF coords), when context is null (test path), or when
     * `treeAuthority`/`parentDocId` is blank.
     *
     * **Visibility:** `internal` so [com.voxmachinaaudio.player.data.enrichment.writeback.SongDaoParentDocumentUriResolver]
     * can reuse this SAME grant-match logic verbatim (do NOT build a second resolver) for
     * MediaStore-origin rows that carry
     * `(treeAuthority, parentDocId)` coordinates but no document-shaped `uri`.
     */
    internal suspend fun resolveTreeUriFor(treeAuthority: String, parentDocId: String): Uri? {
        val ctx = context ?: return null
        if (treeAuthority.isBlank() || parentDocId.isBlank()) return null
        val roots = grantSnapshot ?: run {
            val fresh = com.voxmachinaaudio.player.data.db.AppDatabase
                .getInstance(ctx).libraryRootDao().all()
            grantSnapshot = fresh
            fresh
        }
        val parsedRoots = roots.map { Uri.parse(it.treeUri) }
        return parsedRoots
            .filter { it.authority == treeAuthority }
            .firstOrNull { rootUri ->
                val rootDocId = runCatching {
                    android.provider.DocumentsContract.getTreeDocumentId(rootUri)
                }.getOrNull()
                rootDocId != null && docIdEqualsOrIsUnderRoot(parentDocId, rootDocId)
            }
            ?: opaqueSingleGrantFallback(parsedRoots, treeAuthority)
    }

    /**
     * The time bound of the sidecar leg, as an instance figure so the tests can shorten it.
     * Start figure 3 s. Each caller of [readLyricCandidatesForSong] holds its OWN bound.
     */
    @androidx.annotation.VisibleForTesting
    internal var sidecarLegTimeoutMs: Long = SIDECAR_LEG_TIMEOUT_MS

    /**
     * The folder listing the sidecar leg calls — [SafChildLister.list] in production; a test
     * seam (an `internal var`, as [MediaAnnalist.resolveTreeUri] is) so a stalled or throwing
     * provider can be stood in for without a real storage provider. The [CancellationSignal]
     * is the one the listing's slot entry owns (see [SidecarListing]).
     */
    @androidx.annotation.VisibleForTesting
    internal var sidecarChildLister: (ContentResolver, Uri, CancellationSignal) -> List<SafDirEntry>? =
        SafChildLister::list

    /**
     * What the sidecar leg's ONE-ENTRY slot holds: a folder's listing is a fact about the
     * FOLDER, not about the track, so the
     * slot is keyed on the parent document URI and holds either the completed names
     * ([SidecarListed]) or the listing still on its way ([SidecarListing]).
     */
    private sealed interface SidecarSlot {
        val parent: Uri
    }

    /** A completed, non-null listing of [parent]. */
    private class SidecarListed(override val parent: Uri, val entries: List<SafDirEntry>) : SidecarSlot

    /**
     * A listing of [parent] in flight: [listing] runs on [safOrchestrationScope] (never a
     * caller's scope), so it outlives any one caller's deadline; [signal] is its own
     * `CancellationSignal`.
     */
    private class SidecarListing(
        override val parent: Uri,
        val signal: CancellationSignal,
        val listing: Deferred<List<SafDirEntry>?>,
    ) : SidecarSlot

    private val sidecarSlotLock = Any()

    /**
     * The one-entry sidecar listing slot ([SidecarSlot]), guarded by [sidecarSlotLock].
     * **Single-flight per parent:** a call for the parent already in the slot JOINS what the
     * slot holds; a call for a DIFFERENT parent replaces it, and the superseded listing is
     * left to drain with its signal cancelled. **A late listing still populates the slot** —
     * when the in-flight listing completes (even after every joiner's deadline) its non-null
     * result replaces the in-flight entry, so a slow-but-finishing provider is not
     * permanently `Undetermined`; a `null` result (a failed or malformed answer) clears the
     * slot, and is never cached. **Lifetime: this manager's** — it lives behind the facade,
     * where the view model cannot reach it. **Staleness, declared:** a `.lrc` dropped
     * into the folder mid-album is seen at the next parent change.
     */
    private var sidecarSlot: SidecarSlot? = null

    /**
     * The folder's children for the sidecar leg, through the one-entry [sidecarSlot]: the
     * names when the slot holds them, else the in-flight listing awaited. The await is a
     * suspension, so each caller's own `withTimeoutOrNull` releases THAT caller at its
     * deadline; a cancelled caller cancels only its join, never the shared listing.
     */
    private suspend fun listSidecarParent(resolver: ContentResolver, parent: Uri): List<SafDirEntry>? {
        var superseded: SidecarListing? = null
        val held = synchronized(sidecarSlotLock) {
            val current = sidecarSlot
            if (current != null && current.parent == parent) {
                current
            } else {
                superseded = current as? SidecarListing
                startSidecarListing(resolver, parent).also { sidecarSlot = it }
            }
        }
        // Cancelled outside the lock; the superseded listing drains and settles to nothing.
        superseded?.signal?.cancel()
        return when (held) {
            is SidecarListed -> held.entries
            is SidecarListing -> held.listing.await()
        }
    }

    /**
     * Starts the listing of [parent] on [safOrchestrationScope]. Called under
     * [sidecarSlotLock]; the body settles the slot through the same lock, so it cannot run
     * ahead of the caller's slot assignment.
     */
    private fun startSidecarListing(resolver: ContentResolver, parent: Uri): SidecarListing {
        val signal = CancellationSignal()
        val listing = safOrchestrationScope.async {
            val names = try {
                sidecarChildLister(resolver, parent, signal)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "sidecar listing failed for $parent", e)
                null
            }
            settleSidecarListing(parent, signal, names)
            names
        }
        return SidecarListing(parent, signal, listing)
    }

    /**
     * A listing finished: if its entry is still the slot's, a non-null [names] becomes the
     * slot's completed content and a `null` clears the slot; a superseded listing settles to
     * nothing.
     */
    private fun settleSidecarListing(parent: Uri, signal: CancellationSignal, names: List<SafDirEntry>?) {
        synchronized(sidecarSlotLock) {
            val current = sidecarSlot
            if (current is SidecarListing && current.signal === signal) {
                sidecarSlot = names?.let { SidecarListed(parent, it) }
            }
        }
    }

    /**
     * The sidecar leg of the play-time lyric reader, wired from this manager's own parts:
     * the parent-document resolver is constructed with
     * [resolveTreeUriFor] (REUSE, no second grant matcher), the folder listing is the read-side
     * [SafChildLister] behind the one-entry [sidecarSlot], the read is
     * [FolderCueFinder.readBoundedBytes] at [FolderCueFinder.MAX_CUE_BYTES]. Lazy: a
     * null-context test manager never builds it.
     */
    private val sidecarLrcReader: SidecarLrcReader by lazy {
        val resolver = context!!.contentResolver
        val parents = SongDaoParentDocumentUriResolver(songDao, ::resolveTreeUriFor)
        SidecarLrcReader(
            parentDocumentUriFor = parents::resolve,
            listChildren = { parent -> listSidecarParent(resolver, parent) },
            readBytes = { sidecar ->
                val stream = resolver.openInputStream(sidecar)
                    ?: throw java.io.IOException("no stream for the sidecar")
                stream.use { FolderCueFinder.readBoundedBytes(it, FolderCueFinder.MAX_CUE_BYTES) }
            },
        )
    }

    /**
     * Reads the lyrics of the library row [songId] — both legs on one pass: the sibling `.lrc`
     * first, then the file's own embedded candidates, ranked and classified by [LyricAssembly]. The
     * first source yielding a non-empty line is `primary`; `alternate` is the file's own
     * (embedded) text, present only against a sidecar primary and only when it does not render
     * identically (see [LyricAssembly.assemble]). The read is `null` when no source
     * yields a line, the row is gone (or its read failed), or this manager has no context.
     *
     * **Settled or not.** The answer says whether it is a fact ([LyricReadAnswer.settled]).
     * It is settled when the sidecar leg actually looked (found or absent) and the row and context were
     * readable, or when the row is simply not in the library (nothing to read: confirmed absent). It is
     * NOT settled when the sidecar leg could not look ([SidecarLrcResult.Undetermined]: a listing
     * unanswered at the bound, a throw, an unresolved parent), when the row read failed, or when there is
     * no context; an unsettled `null` is "not known yet", and an unsettled non-null read is the embedded
     * text standing in. The caller never caches an unsettled answer. The embedded leg's own failure still
     * fails closed to no candidates and does not make the answer unsettled (it opens the file the player
     * opens; there is no bound to have missed).
     *
     * **Sole lawful caller of [MediaAnnalist.extractLyricCandidates]** (the
     * `extractTagsOnly` KDoc discipline), and the owner of the sidecar leg; the view model
     * holds neither a Context, a resolver nor a port — it calls this. File IO runs on
     * [Dispatchers.IO].
     *
     * **The two legs run CONCURRENTLY:** the embedded read never
     * waits behind the sidecar bound, and assembly awaits both (the primary depends on the
     * sidecar, and showing embedded text then swapping lines under the reader's eye is worse).
     * **Each leg fails closed on its own:** a failed sidecar leg ([readSidecarLeg])
     * leaves the embedded candidates standing, a failed embedded read ([readEmbeddedLeg])
     * never withholds a sidecar that was found, and a failed row read is a `null`
     * read, logged. Only cancellation propagates.
     *
     * **Bound and slot:** the per-parent
     * listing slot ([sidecarSlot]: LSM lifetime, single-flight)
     * and the caller's time bound ([readSidecarLeg]: around the sidecar leg ALONE) live here,
     * not in the view model; the caller owns the trigger, the `trackKey` guard and the
     * ratified figure only.
     */
    suspend fun readLyricCandidatesForSong(songId: Long): LyricReadAnswer = withContext(Dispatchers.IO) {
        context ?: return@withContext LyricReadAnswer(null, settled = false)
        val row = try {
            songDao.findSongById(songId)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "readLyricCandidatesForSong: row read failed for songId=$songId", e)
            return@withContext LyricReadAnswer(null, settled = false)
        } ?: return@withContext LyricReadAnswer(null, settled = true) // no such row: nothing to read, a fact

        coroutineScope {
            val sidecar = async { readSidecarLeg(songId, row.fileName) }
            val embedded = async { readEmbeddedLeg(songId, Uri.parse(row.uri), row.fileName) }
            val sidecarResult = sidecar.await()
            LyricReadAnswer(
                read = LyricAssembly.assemble(listOfNotNull(sidecarResult.toCandidate()) + embedded.await()),
                settled = sidecarResult !is SidecarLrcResult.Undetermined,
            )
        }
    }

    /**
     * The embedded leg: the file's own lyric candidates, failing closed to none (a failed
     * embedded read never withholds a sidecar that was found). Unbounded in time: it opens
     * the file the player itself opens.
     */
    private suspend fun readEmbeddedLeg(songId: Long, uri: Uri, fileName: String): List<LyricCandidate> =
        try {
            mediaAnnalist.extractLyricCandidates(uri, fileName)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "readLyricCandidatesForSong: embedded read failed for songId=$songId", e)
            emptyList()
        }

    /**
     * The sidecar leg under the caller's time bound and its own fail-closed net. Any failure — a throw
     * from the reader, a listing still not
     * answered at [sidecarLegTimeoutMs] — is [SidecarLrcResult.Undetermined] for THIS track
     * (never cached: the per-track result is not a fact about the folder); a genuine
     * cancellation of the caller is rethrown. The bound wraps THIS LEG ALONE, never the
     * embedded read.
     *
     * **The caller is released at the deadline whatever the provider does:** the folder
     * listing is a [Deferred] on [safOrchestrationScope] (see [listSidecarParent]), so
     * `withTimeoutOrNull` times out the caller's suspension on the `await` even when a
     * signal-blind provider keeps its blocking `ContentResolver.query` running
     * (an `invokeOnCompletion` handler cannot cancel a blocking body). **At the deadline the
     * listing is NOT cancelled:** the slot's
     * listing drains, and if it completes late it still populates the slot (a listing is a
     * fact about the folder), so a slow-but-finishing provider answers the next track from the
     * slot; its signal is cancelled only when a DIFFERENT parent supersedes it. A cooperative
     * (signal-honouring) provider's thread is therefore released at the next folder; a
     * signal-blind hung provider is NOT released by the signal and holds one `Dispatchers.IO`
     * pool thread per distinct parent visited until it answers (the accepted trade of leaving a
     * superseded listing to drain). **Residual:** the bounded
     * read of the matched `.lrc` (256 KiB, after a listing that answered) is a blocking call
     * the deadline cannot interrupt.
     */
    private suspend fun readSidecarLeg(songId: Long, fileName: String): SidecarLrcResult =
        try {
            withTimeoutOrNull(sidecarLegTimeoutMs) {
                sidecarLrcReader.read(songId, fileName)
            } ?: SidecarLrcResult.Undetermined.also {
                Log.w(TAG, "readLyricCandidatesForSong: sidecar leg timed out for songId=$songId")
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "readLyricCandidatesForSong: sidecar leg failed for songId=$songId", e)
            SidecarLrcResult.Undetermined
        }

    /**
     * Case-insensitive
     * volume-UUID comparison for [resolveTreeUriFor]'s hierarchical-authority
     * root match.
     *
     * `docIdForFilesystemPath` ([com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer])
     * synthesizes `parentDocId` from the PATH's own volume-segment case
     * (`remainder.substring(0, slashIdx)`, `CanonicalLocationSynthesizer.kt:149`)
     * after confirming the volume is KNOWN via a case-insensitive
     * `VolumeSnapshot.uuid` match (`ignoreCase = true`, `:152`) — the known-ness
     * check is case-insensitive, but the synthesized docId string itself is not
     * re-cased to match. On SD cards, an OEM's SAF
     * provider can hand back a covering grant's root docId
     * ([android.provider.DocumentsContract.getTreeDocumentId]) in a DIFFERENT
     * case than the path segment the OS reports for the same volume (a real,
     * field-evidenced OEM quirk). A
     * bare case-sensitive `==`/`startsWith` here would then perpetually
     * fail-closed for that cohort: the write never mis-fires,
     * but never succeeds either.
     *
     * Compares ONLY the `<segment>:` volume-UUID prefix case-insensitively;
     * the `<path>` portion after the colon stays exact-case (a real relpath
     * case difference IS a different file/directory — loosening that would
     * risk cross-matching distinct paths). Malformed docIds (no `:` in either
     * argument) fall back to the original exact-match behavior, unchanged.
     */
    private fun docIdEqualsOrIsUnderRoot(parentDocId: String, rootDocId: String): Boolean {
        val parentColonIdx = parentDocId.indexOf(':')
        val rootColonIdx = rootDocId.indexOf(':')
        if (parentColonIdx < 0 || rootColonIdx < 0) {
            // Malformed / no volume-segment separator — original exact-match behavior.
            return parentDocId == rootDocId || parentDocId.startsWith("$rootDocId/")
        }
        val parentSegment = parentDocId.substring(0, parentColonIdx)
        val rootSegment = rootDocId.substring(0, rootColonIdx)
        if (!parentSegment.equals(rootSegment, ignoreCase = true)) return false
        // Re-cast rootDocId onto parentDocId's own segment case so the equality/
        // prefix check below compares identically-cased volume segments — the
        // relpath portion (after the colon) is carried through byte-for-byte,
        // never loosened.
        val rootDocIdNormalized = parentSegment + rootDocId.substring(rootColonIdx)
        return parentDocId == rootDocIdNormalized || parentDocId.startsWith("$rootDocIdNormalized/")
    }

    /**
     * Cross-leg scope predicate. Returns `true` iff [canonicalLocation] lies under
     * any prefix in [scopePrefixes], using trailing-slash-bounded `startsWith`
     * comparison so sibling-prefix shadows (e.g. `/Music` vs `/MusicVideos`)
     * cannot leak.
     *
     * Empty [scopePrefixes] returns `false` (admit-none). Blank
     * [canonicalLocation] returns `false` by construction.
     *
     * Instance-method delegate over [Companion.isWithinGrantedScope] — the underlying predicate is
     * pure (no instance state), so it lives on the companion object so
     * call sites with no live [LibrarySyncManager] instance (e.g.
     * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring],
     * a lightweight `object` with no reason to construct this heavyweight,
     * DI-laden class) can reuse the SAME one prefix-matcher instead
     * of a second copy.
     */
    internal fun isWithinGrantedScope(
        canonicalLocation: String,
        scopePrefixes: List<String>,
    ): Boolean = Companion.isWithinGrantedScope(canonicalLocation, scopePrefixes)

    /**
     * Read the granted-tree DAO and map each [com.voxmachinaaudio.player.data.db.LibraryRootEntity]
     * through [com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.canonicalPrefixForTreeUri].
     * Drop entries whose tree-URI does not yield a parseable canonical prefix
     * (non-externalstorage authorities + malformed tree-URIs contribute null here).
     *
     * This function computes MS-leg scope prefixes only. Non-externalstorage
     * (vendor-USB) authorities and malformed tree-URIs are dropped from the
     * MS-leg scope list — this does NOT mean they are rejected from SAF-leg
     * admission. SAF-leg admission is governed by
     * [com.voxmachinaaudio.player.data.saf.SafAdmissionPolicy.isAdmissibleAuthority]
     * at the two SAF filter sites; a vendor authority admitted there simply
     * contributes no MS-leg filesystem prefix.
     *
     * Emits a single logcat breadcrumb describing the filter result
     * (`scope=$filtered/$total grants`). Surfaces the difference between
     * "no grants" and "all grants dropped by the filter" without paying for
     * richer telemetry.
     *
     * Defensive: every `DocumentsContract.getTreeDocumentId` call is wrapped
     * in `runCatching` because a malformed tree-URI would throw and abort
     * the whole sync.
     */
    private suspend fun deriveScopePrefixes(): List<String> {
        val ctx = context ?: return emptyList()
        val daoRoots = try {
            com.voxmachinaaudio.player.data.db.AppDatabase
                .getInstance(ctx).libraryRootDao().all()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "sync: scope-derive dao read failed", e)
            return emptyList()
        }
        val prefixes = daoRoots.mapNotNull { root ->
            val rootDocId = runCatching {
                android.provider.DocumentsContract.getTreeDocumentId(Uri.parse(root.treeUri))
            }.getOrNull() ?: return@mapNotNull null
            com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
                .canonicalPrefixForTreeUri(root.authority, rootDocId)
        }
        Log.i(TAG, "sync: scope=${prefixes.size}/${daoRoots.size} grants")
        return prefixes
    }

    companion object {
        private const val TAG = "LibrarySyncManager"

        /** The sidecar leg's time bound, start figure. */
        internal const val SIDECAR_LEG_TIMEOUT_MS = 3_000L

        /**
         * The codecs whose loudness failure row is
         * cleared at the write that first stores one of them on a row. TrueHD and MLP open as the stereo sources they
         * are, so the scan measures them, and a failure mark left from a refused multichannel scan is stale. The rule clears a row's mark at the first store of truehd/mlp, and
         * again after a Force Rescan, which wipes the rows.
         */
        private val RELEASED_LOUDNESS_CODECS = setOf("truehd", "mlp")

        /** True when a write storing [stored] over [previous] is the first store of a [RELEASED_LOUDNESS_CODECS] codec. */
        internal fun firstStoresReleasedLoudnessCodec(previous: String?, stored: String?): Boolean =
            stored in RELEASED_LOUDNESS_CODECS && previous !in RELEASED_LOUDNESS_CODECS

        private val ALBUM_ART_URI = Uri.parse("content://media/external/audio/albumart")

        /**
         * Cross-leg scope predicate, callable with NO [LibrarySyncManager] instance. Pure — depends
         * only on its arguments, never on instance state; the instance-method
         * [LibrarySyncManager.isWithinGrantedScope] delegates here.
         *
         * Returns `true` iff [canonicalLocation] lies under any prefix in
         * [scopePrefixes], using trailing-slash-bounded `startsWith`
         * comparison so sibling-prefix shadows (e.g. `/Music` vs
         * `/MusicVideos`) cannot leak. [scopePrefixes] plays a dual role
         * across this codebase's two callers: the MS-leg GRANTED-scope list
         * at this class's own call sites (`true` = admitted), and the
         * fingerprint-scope EXCLUDED-folder list at
         * [com.voxmachinaaudio.player.data.enrichment.EnrichmentFingerprintTapWiring]'s
         * call site (`true` = excluded) — the predicate itself is neutral
         * ("does this prefix set cover this location"); the caller supplies
         * the semantics via which list it passes (one
         * prefix-matcher, two callers, no second copy).
         *
         * Empty [scopePrefixes] returns `false` (admit/exclude-none). Blank
         * [canonicalLocation] returns `false` by construction.
         */
        internal fun isWithinGrantedScope(
            canonicalLocation: String,
            scopePrefixes: List<String>,
        ): Boolean {
            if (canonicalLocation.isBlank()) return false
            if (scopePrefixes.isEmpty()) return false
            val withSlash = "$canonicalLocation/"
            for (prefix in scopePrefixes) {
                if (withSlash.startsWith("$prefix/")) return true
            }
            return false
        }

        /**
         * Extensions for which a SAF entity wins MS dedup (sidecar-cultured formats).
         */
        internal val SIDECAR_AUTHORITATIVE_EXTENSIONS: Set<String> = setOf("dsf", "dff", "wv")

        /** Sub-batch size for art resolution writes. One Room transaction per batch. */
        private const val ART_BATCH_SIZE = 50

        /**
         * MP4-family extensions routed through [com.voxmachinaaudio.player.audio.mp4.Mp4Extractor] /
         * [Mp4AtomWalker] at ingest — mirrors the extension set [MediaAnnalist] dispatches
         * on (`"m4a", "mp4", "aac"`). Consulted by `resolveBackApicSlot` to gate the
         * persisted-vs-reparsed defensive check to exactly the positional-convention
         * containers — non-MP4 back covers carry a real typed picture (ID3v2
         * APIC type 4 / FLAC PICTURE type 4 / APEv2 `Cover Art (Back)`) and need no
         * re-verification.
         */
        private val MP4_BACK_COVER_EXTENSIONS: Set<String> = setOf("m4a", "mp4", "aac")

        /**
         * Sub-batch size for tag-enrichment write-back. One Room transaction per batch.
         *
         * Mirrors [ART_BATCH_SIZE] — same rationale (bound [allSongs] Flow re-emissions
         * to ceil(N / TAG_BATCH_SIZE) during the enrichment pass).
         *
         * Exposed `internal` so the test suite can verify batch-count without magic numbers.
         */
        internal const val TAG_BATCH_SIZE = 50

        /**
         * Hard cap on raw art-bytes ingested by any extraction path (APIC,
         * MMR-embedded, sidecar file, SAF-sidecar PFD). A pathological cover
         * (corrupt header declaring multi-GB dimensions, accidental video file
         * named cover.jpg, malicious payload) must not OOM the art pass. 16 MB
         * is generous for legitimate audiophile cover art (highest-quality
         * 4000×4000 24-bit JPEGs come in well under this); anything above is
         * either malformed or not actually cover art.
         */
        private const val ART_BYTES_MAX = 16_000_000

        /**
         * Emission stride for [_artScanProgress] during the art-resolution phase.
         *
         * Stride-gates emissions to avoid
         * ~25× excess Compose recompositions on large libraries. Only every 25th completion
         * (and the `done == total` terminal-non-null) emits a non-null progress value.
         * The terminal `null` reset at the end of [resolveArt] is always emitted unconditionally.
         *
         * Internal (not private) so tests can compute expected emission counts precisely
         * without hardcoding a magic 25.
         */
        internal const val PROGRESS_EMIT_STRIDE = 25

        /**
         * Age threshold for the orphan `*.tmp` reaper ([reapOrphanArt]). A [writeArtAtomic] temp file
         * (`{songId}.{uuid}.tmp`) younger
         * than this is presumed a write genuinely in flight and is never touched; only a temp
         * file that has outlived any plausible write duration (i.e. its writer died — process
         * kill mid-compress/mid-rename) is reaped. 5 minutes is generously above the
         * milliseconds a JPEG compress+rename takes.
         */
        internal const val TMP_REAP_AGE_MS = 5 * 60_000L

        // PROJECTION is built at class-load time. YEAR is unconditional (API 29+).
        // "bits_per_sample" and "samplerate" use string literals (not SDK constants) because
        // MediaStore.Audio.AudioColumns.BITS_PER_SAMPLE / SAMPLERATE are absent in android-35.jar
        // (javap-verified). String literals compile regardless of SDK-jar
        // drift; runtime ContentProvider behavior (column present/absent) is what matters.
        // Both columns are gated on API 31+. Two complementary degradations exist:
        // (a) on API < 31 and on stock-AOSP API 31+ providers that omit the columns, the cursor
        //     opens normally and getColumnIndex() returns -1 at the read site (degrades to null
        //     via readNullablePositiveInt);
        // (b) on custom-DAP ROMs that reject the extended projection at IPC parcel time
        //     (HiBy RS8 confirmed — see BASE_PROJECTION), the IAE is caught in
        //     openMediaStoreSongsCursor and the query is retried with BASE_PROJECTION.
        private val PROJECTION: Array<String> = buildList {
            add(MediaStore.Audio.Media._ID)
            add(MediaStore.Audio.Media.TITLE)
            add(MediaStore.Audio.Media.ARTIST)
            add(MediaStore.Audio.Media.ALBUM)
            add(MediaStore.Audio.Media.ALBUM_ID)
            add(MediaStore.Audio.Media.DURATION)
            add(MediaStore.Audio.Media.DATA)
            add(MediaStore.Audio.Media.DATE_ADDED)
            add(MediaStore.Audio.Media.DATE_MODIFIED)
            add(MediaStore.Audio.Media.MIME_TYPE)
            add(MediaStore.Audio.Media.TRACK)
            add(MediaStore.Audio.Media.SIZE)
            add(MediaStore.Audio.Media.YEAR)       // Release year — unconditional (API 29+)
            // RELATIVE_PATH + VOLUME_NAME for the canonical
            // location funnel. Both available since API 29 (minSdk). On OEM MediaProviders
            // that omit these columns, the row read-site (`getColumnIndex == -1`) degrades
            // gracefully to DATA-parent synthesis via CanonicalLocationSynthesizer.fromMediaStore.
            add(MediaStore.Audio.Media.RELATIVE_PATH)
            add(MediaStore.Audio.Media.VOLUME_NAME)
            if (android.os.Build.VERSION.SDK_INT >= 31) {
                // NOTE: if a future engineer adds a third
                // optional/OEM-strippable column inside this API-gate block, also append its string
                // literal to BASE_PROJECTION's filter list below. Mandatory columns (always present
                // on every provider) need no such coupling. See BASE_PROJECTION KDoc.
                add("bits_per_sample")             // String literal — constant absent in SDK-35 jar
                add("samplerate")                  // String literal — constant absent in SDK-35 jar
            }
        }.toTypedArray()

        /**
         * Base projection for OEM ContentProviders that reject the extended fidelity columns
         * (`bits_per_sample`, `samplerate`). Custom DAP ROMs (HiBy RS8 confirmed) marshal
         * IllegalArgumentException inside the binder reply parcel when these columns are
         * projected — the cursor never opens, so the read-site `getColumnIndex == -1` guard
         * cannot fire. We probe with PROJECTION on first call; on rejection, cache the verdict
         * and degrade to BASE_PROJECTION for the rest of the process lifetime.
         *
         * `bitDepth` / `sampleRate` are already nullable downstream (per `readNullablePositiveInt`
         * at LSM:185-190) — degradation populates rows with both as null. The Arbiter
         * (`MediaStoreCapability.isCapable`) then routes them through `MediaAnnalist`
         * for fidelity-correct fill on capable formats.
         *
         * On API < 31, `PROJECTION` does not include the two fidelity columns (gated by the
         * `if (Build.VERSION.SDK_INT >= 31)` block), so `BASE_PROJECTION` filtering them is
         * a no-op — `BASE_PROJECTION == PROJECTION` structurally. The latch is structurally
         * inert on API < 31 because the IAE-prone columns were never projected.
         */
        private val BASE_PROJECTION: Array<String> = PROJECTION
            .filter { it != "bits_per_sample" && it != "samplerate" }
            .toTypedArray()

        /** Exposed for unit-test inspection of SELECTION content. Not used in production paths. */
        @JvmStatic internal fun selectionForTest(): String = SELECTION

        /**
         * Read a nullable positive Int from a Cursor with column-absence tolerance.
         *
         * Three-layer null-safety used by the cursor-read pattern
         * for `releaseYear`, `bitDepth`, `sampleRate`:
         *   - `columnIndex == -1` (column absent from cursor) → null
         *   - column present but value is `<= 0` (MediaStore "absent" sentinel) → null
         *   - column present with positive value → that value
         *
         * Centralized here so the cursor-read guard is testable and uniform across the
         * three fidelity columns.
         */
        @androidx.annotation.VisibleForTesting
        internal fun readNullablePositiveInt(
            cursor: android.database.Cursor,
            columnIndex: Int,
        ): Int? =
            if (columnIndex >= 0) cursor.getInt(columnIndex).takeIf { it > 0 } else null

        // IS_MUSIC catches standard audio formats (FLAC/MP3/AAC/M4A/OGG/WAV). Standard
        // formats are intentionally retained under IS_MUSIC gating — those formats are
        // commonly used for ringtones, notification sounds, alarms, and voice memos where
        // IS_MUSIC = 0 is a legitimate "not music" classification. Widening to include them
        // would pollute the library with system audio.
        //
        // The MIME OR-clause is reserved for niche formats that are music-by-convention:
        // DSD (.dsf/.dff), WavPack, APE/Monkey's Audio, AIFF, Opus — niche-format MIME fallback for rows
        // MediaStore classifies IS_MUSIC=0 by convention. The SELECTION fragment is an
        // invariant (see LibrarySyncManagerSelectionTest.kt).
        private const val SELECTION = "${MediaStore.Audio.Media.IS_MUSIC} != 0" +
            " OR ${MediaStore.Audio.Media.MIME_TYPE} IN (" +
            // DSD formats — must mirror SongEntity.DSD_MIME_TYPES so the ingest filter
            // does not silently drop rows the rest of the engine treats as canonical DSD
            // (Charter B3: single DSD MIME doctrine ingress→playback). `audio/x-dsd` is admitted here.
            "'audio/dsf','audio/x-dsf','application/dsf'," +
            "'audio/dff','audio/x-dff','application/dff'," +
            "'audio/dsd','audio/x-dsd'," +
            "'audio/x-wavpack','audio/wavpack'," +
            "'audio/x-ape','audio/ape'," +
            "'audio/aiff','audio/x-aiff'," +
            // Opus (bare .opus container, not Ogg-wrapped)
            "'audio/opus'" +
            ")"
    }

    data class ArtScanProgress(val current: Int, val total: Int)

    /**
     * Progress snapshot for the tag-enrichment pass.
     *
     * Emitted by [enrichTagsParallel]; null when the pass is idle.
     *
     * **Forward-watch:** [artScanProgress] has zero UI consumers in the current
     * codebase. [tagScanProgress] is declared as a parallel sibling StateFlow with the
     * same shape. Wiring to a UI indicator is deferred; the consumer owns the unified
     * progress surface.
     */
    data class TagScanProgress(val current: Int, val total: Int)

    /** Reactive song list from Room cache, mapped to domain model. */
    val songs: Flow<List<Song>> = songDao.allSongs().map { rows ->
        rows.map { it.toSong() }
    }

    private val _artScanProgress = MutableStateFlow<ArtScanProgress?>(null)
    val artScanProgress: StateFlow<ArtScanProgress?> = _artScanProgress.asStateFlow()

    /**
     * Progress snapshot for the tag-enrichment pass.
     *
     * Null when the pass is idle. Emits during [enrichTagsParallel] via direct
     * `_tagScanProgress.value = …` assignment (no stride-gate; the tag pass runs far
     * fewer rows than the art pass on initial sync and does not need emission throttling).
     *
     * **Forward-watch:** [artScanProgress] has zero UI consumers in the current
     * codebase. No existing
     * consumer of [artScanProgress] assumes it is the sole non-null scan indicator.
     * [tagScanProgress] is therefore wired as a parallel sibling with no current UI
     * consumer; a future unified progress surface may wire both.
     */
    private val _tagScanProgress = MutableStateFlow<TagScanProgress?>(null)
    val tagScanProgress: StateFlow<TagScanProgress?> = _tagScanProgress.asStateFlow()

    /**
     * Single dispatch point for all [_artScanProgress] writes in [resolveArt].
     *
     * **Test seam** (emission-count testing).
     * Declared `open` so [LibrarySyncManagerLeanCensusTest.CountingLsm] can subclass and
     * count emissions without reflection. A StateFlow-collection approach was rejected:
     * [StateFlow] conflates equal-valued emissions, making it impossible to
     * distinguish "emitted twice with value X" from "emitted once" — the stride-gate tests
     * assert exact call counts including the seed [ArtScanProgress](0, n) and terminal null.
     *
     * **Invariant:** all [_artScanProgress] assignments in production code MUST route through
     * this function. Writing `_artScanProgress.value = …` directly anywhere else breaks the
     * test seam and will cause the emission-count tests to under-count silently.
     */
    @androidx.annotation.VisibleForTesting
    internal open fun emitArtScanProgress(value: ArtScanProgress?) {
        _artScanProgress.value = value
    }

    /**
     * Flipped true after the first successful [sync] call. Never reset.
     * Consumed by LibraryScreen to distinguish "scan not yet completed" from
     * "scan completed, library genuinely empty" so the empty-state body text
     * can switch from the permission/welcome prompt to "The Archives are empty".
     */
    private val _syncCompletedAtLeastOnce = MutableStateFlow(false)
    val syncCompletedAtLeastOnce: StateFlow<Boolean> = _syncCompletedAtLeastOnce.asStateFlow()

    /**
     * Optional hook invoked at the unconditional tail of every [sync] call
     * (after syncFilesystem + art-finder cache clear, before rescanMutex release).
     *
     * Consumed by `SanctumWriter.recordLibraryScan`
     * to land three `axis='library_scan_*'` rows on the `sanctum_events` spine
     * (total / lossless-ratio / dsd-ratio basis points). Null by default; set
     * once by calling [setSanctumHook] from the application initialisation
     * path. The callback receives a suspend lambda to keep it off the calling
     * thread; callers that do not need suspend can wrap in a no-op.
     *
     * Audio path untouched; this hook only fires AFTER the full scan completes.
     */
    @Volatile
    private var sanctumScanHook: (suspend () -> Unit)? = null

    /**
     * Registers the Sanctum scan-completion hook.
     *
     * Call from [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService]
     * after constructing the [LibrarySyncManager] instance. Subsequent calls are no-ops
     * (once-set pattern matching [registerObserver] doctrine).
     */
    fun setSanctumHook(hook: suspend () -> Unit) {
        if (sanctumScanHook == null) sanctumScanHook = hook
    }

    /**
     * Monotonically-increasing scan generation. Increments on every [sync]
     * completion (success path). Never decrements; never resets.
     *
     * **Consumer:**
     * [com.voxmachinaaudio.player.data.sanctum.SanctumReconciler]
     * observes this flow (with `.drop(1)` to suppress the initial
     * [kotlinx.coroutines.flow.StateFlow] replay-value) to trigger a
     * per-scan loss-detection reconcile pass over `sanctum_reconciler_memo`.
     * The generation increment fires AFTER the songs table has been updated,
     * so the reconciler's `LogicalSongDao.selectAllFingerprints()` query
     * reflects the freshly-scanned library state.
     *
     * Exists alongside [syncCompletedAtLeastOnce] (a one-shot signal,
     * unsuitable for repeated invalidation): the generation is the correct
     * primitive for cache-keying if a future consumer requires one.
     *
     * **Where it advances:** once, at the END of the
     * success path of [sync], AFTER the MediaStore-phase diff, AFTER [syncFilesystem] (the SAF
     * phase) and AFTER the orphan-art sweeps; not between the MediaStore and SAF phases. A throw or
     * `CancellationException` anywhere before it (the MediaStore leg, [syncFilesystem], the sweeps)
     * leaves the generation UNadvanced, so the SanctumReconciler does not run against a table whose
     * SAF phase did not complete; the next successful scan advances it.
     */
    private val _scanGeneration = MutableStateFlow(0L)
    val scanGeneration: StateFlow<Long> = _scanGeneration.asStateFlow()

    /**
     * Reference-counted scanning flag. `sync()` and `fullRescan()` each enter the scan
     * window; `fullRescan` calls `sync()` internally so the depth survives nesting.
     * The flag emits `false` only after the outermost scan body terminates (including
     * cancellation, via try/finally).
     */
    private val _scanDepth = AtomicInteger(0)
    private val _isScanning = MutableStateFlow(false)
    val isScanning: StateFlow<Boolean> = _isScanning.asStateFlow()

    /**
     * True while [fullRescan] has emptied the songs table and [sync] has not yet refilled it: from
     * just before `songDao.deleteAll()` until [sync] returns. In that window
     * the table is empty, then MediaStore-only, then complete when the filesystem (SAF/DSD) cohort
     * lands, so a surface that resolves playlist entries against it would read every song not yet
     * reinserted as "unavailable". Such a surface withholds its verdict while this is true and
     * until it has read the table again after it falls.
     *
     * **Why none of the neighbouring signals is this one.** [isScanning] spans EVERY sync, including
     * the art and enrichment passes that leave the table whole, and every observer-fired sync that
     * only diffs it; it would hold the surfaces pending for most of an app session. [syncCompletedAtLeastOnce]
     * is monotonic (set once, before the SAF phase) and never falls, so it cannot mark a second
     * window. [scanGeneration] advances once, at the END of a successful [sync], after the SAF phase
     * and the art sweeps, so it marks a point at the close of a refill, not a span, and it advances on a
     * sync that wiped nothing. Only the span from the wipe to the end of [sync] is a table-rebuild
     * window.
     *
     * A depth count, not a Boolean: two [fullRescan] calls can overlap, because the first releases
     * [rescanMutex] before its own [sync] (a second can wipe in that gap), and the flag must stay
     * true until the LAST of them ends. [revokeLibraryRoot]'s revoke-to-zero wipe is deliberately NOT
     * a window: it empties the table with no refill coming, so "unavailable" is true there.
     *
     * If [sync] throws or is cancelled the window still closes (the `finally` in [fullRescan]) and
     * the surfaces then show the table as it truly is; a rescan that never succeeds must not blank
     * playlists for ever. That is a residual of a double fault, recorded and not chased.
     */
    private val _rebuildDepth = AtomicInteger(0)
    private val _rebuildEpoch = AtomicLong(0L)
    private val _tableRebuilding = MutableStateFlow(false)
    val tableRebuilding: StateFlow<Boolean> = _tableRebuilding.asStateFlow()

    /**
     * How many rebuild windows have been opened, ever (monotone, never reset). A consumer that read
     * the table at epoch N and now sees epoch M > N knows a window opened in between even if the
     * [tableRebuilding] flag rose and fell between its two looks: a StateFlow conflates, a counter
     * does not.
     */
    val tableRebuildEpoch: Long get() = _rebuildEpoch.get()

    /** Opens (or deepens) a table-rebuild window. The epoch advances before the flag rises. */
    internal fun enterRebuild() {
        synchronized(_rebuildDepth) {
            _rebuildEpoch.incrementAndGet()
            _rebuildDepth.incrementAndGet()
            _tableRebuilding.value = true
        }
    }

    /** Leaves one window; the flag falls only when the outermost has ended. */
    internal fun exitRebuild() {
        synchronized(_rebuildDepth) {
            if (_rebuildDepth.decrementAndGet() == 0) _tableRebuilding.value = false
        }
    }


    /**
     * Payload emitted on [regrantToastEvents] when sync-time reconciliation detects
     * a stale grant that requires user re-grant action.
     *
     * @property displayName Human-readable volume name (from the persisted
     *   [com.voxmachinaaudio.player.data.db.LibraryRootEntity.displayName]).
     * @property persistedTreeUri The persisted treeUri from the DAO row at reconcile time.
     *   Carried as a forward-flag for future deep-link UX (e.g. launching the SAF picker
     *   pre-seeded with the known root). No current consumer reads this field; the toast
     *   text uses only [displayName]. Do not remove without verifying no consumer has been
     *   added.
     */
    data class RegrantToastEvent(
        val displayName: String,
        val persistedTreeUri: String,
    )

    private val _regrantToastEvents = MutableSharedFlow<RegrantToastEvent>(
        replay = 0,
        extraBufferCapacity = 8,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )

    /**
     * Emits [RegrantToastEvent] when sync-time volume reconciliation detects a stale
     * or unusable grant: an unparseable persisted tree-URI, or a permission-probe
     * failure on an otherwise-parseable grant. Root-shape grants and current-URI
     * sub-tree grants are quiet by construction (Branch 3 exemption); see
     * [reconcileVolumeUuids] for the full branch structure.
     *
     * Collectors (typically [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]
     * via `viewModelScope`) surface a toast on the Library Roots screen prompting the
     * user to re-grant access to the drive.
     *
     * Toast text is [com.voxmachinaaudio.player.ui.screens.GrantedTreeStrings.TOAST_REGRANT_PERMISSION_DENIED],
     * carrying %s for displayName interpolation.
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService] collects this
     * flow and routes to Toast.makeText via String.format(event.displayName).
     *
     * A malformed persisted URI feeds this same path via probe-failure routing.
     * Emission is gated by the
     * threshold + latch discipline in [handleRegrantFailure] — a genuinely broken
     * covenant still toasts exactly once per un-re-armed condition, never on the
     * first transient failure. See [reconcileVolumeUuids]'s KDoc for the full
     * discipline.
     */
    val regrantToastEvents: SharedFlow<RegrantToastEvent> = _regrantToastEvents.asSharedFlow()


    /**
     * Consecutive reconcile-cycle failures required, per
     * [com.voxmachinaaudio.player.data.db.LibraryRootEntity.treeUri] key, before
     * [reconcileVolumeUuids] surfaces the FIRST re-grant toast for that key (debounce-in /
     * threshold discipline).
     *
     * A single transient failure — e.g. the binder-transport `RemoteException` case
     * [com.voxmachinaaudio.player.data.saf.PersistableUriPermissionProbe.probe]'s
     * own KDoc names as transient — self-heals on the next sync and must never toast
     * in isolation. This honors the transient-tolerance discipline already
     * established at [reconcileGrants]'s throw-as-no-op treatment of a failed
     * `persistedUriPermissions` read ("treating as no-op reconcile this cycle") and
     * [com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator.probeOneRoot]'s
     * fail-open discipline (insufficient evidence never condemns a root on a
     * single pass).
     *
     * Named `regrantToastFailureThreshold` (not `const val`) because `const val` is
     * illegal on a non-companion class member in Kotlin; this is a plain immutable
     * `private val`, matching the house convention already used for sibling tuning
     * constants in this class ([safDebounceMs], [msDebounceMs]).
     */
    private val regrantToastFailureThreshold: Int = 2

    /**
     * Per-[com.voxmachinaaudio.player.data.db.LibraryRootEntity.treeUri]
     * consecutive-failure counter feeding [regrantToastFailureThreshold] (debounce-in).
     * A malformed/unparseable persisted treeUri (null
     * [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractTreeDocId])
     * counts identically to a genuine permission-probe failure — both routes converge
     * on [handleRegrantFailure].
     *
     * Keyed on `treeUri`, NOT `volumeUuid` — a re-grant of a
     * different folder on the same physical volume mints a NEW row sharing the UUID
     * with its orphaned predecessor; UUID-keying would cross-suppress
     * the new grant's genuine alarms. `treeUri` is a stable natural key
     * (nothing rewrites it; `OnConflictStrategy.IGNORE` enforces uniqueness).
     *
     * **`ConcurrentHashMap`, not a plain `MutableMap`.**
     * [reconcileVolumeUuids] runs at the TOP of [sync], BEFORE [rescanMutex]
     * acquisition (see that field's KDoc) — and [triggerDebouncedMsSync] /
     * [triggerDebouncedSafSync] each independently launch a fresh [sync] invocation
     * on debounce-fire; [triggerDebouncedMsSync]'s own KDoc states "Concurrent syncs
     * that still overlap serialize on `rescanMutex` (queued, not dropped)" — but
     * `reconcileVolumeUuids` runs BEFORE that mutex is acquired, so two overlapping
     * `sync()` calls (e.g. a MediaStore-leg debounce firing while a SAF-leg debounce's
     * sync is still in flight, plausible given the 60-90 min cold-scan window) CAN
     * both reach `reconcileVolumeUuids` concurrently. A plain `HashMap` here would be
     * a real data race, not a theoretical one. This mirrors the existing
     * [safObserverFireCounts] / [safObservers] `ConcurrentHashMap` convention in this
     * same class for exactly this per-key concurrent-state shape.
     *
     * **Two bounded overlap races (accepted residuals, not cured;
     * production ordering makes them rare, and both self-correct):**
     * 1. Two overlapping `reconcileVolumeUuids` passes can each independently
     *    increment the same key's counter for what is really ONE underlying
     *    transient blip observed twice — the key can reach threshold and toast one
     *    cycle earlier than a strictly-serial reading of "N consecutive cycles"
     *    would suggest. Bounded: at most one cycle early, never more, and the
     *    covenant genuinely IS failing whenever this fires (never a false alarm on a
     *    healthy grant).
     * 2. A 3-way interleaving of "clear" (re-arm, e.g. probe success or Branch 2 on
     *    one overlapping pass) against "fail" (another pass's [handleRegrantFailure]
     *    concurrently incrementing/latching the same key) can produce one spurious
     *    EXTRA re-toast — a key re-arms and then immediately re-latches from a
     *    failure count that had already been building on the other thread. Bounded:
     *    one extra toast, never a runaway loop; the key's state converges to correct
     *    on the next uncontended cycle.
     *
     * Entries for rows no longer present in the DAO are swept at the same chokepoint
     * as [safObserverFireCounts] — [revokeLibraryRoot] calls [clearRegrantAlarmState]
     * beside [unregisterSafObserverFor], so a
     * revoked-then-identically-re-granted `treeUri` does not inherit its prior
     * incarnation's latched/counting state. Residual unbounded-but-small growth
     * remains only for rows that fail their probe but are NEVER revoked — bounded by
     * the live library-root count (small n), matching [safObserverFireCounts]'s own
     * residual-growth profile now that both maps are swept at the identical revoke
     * chokepoint.
     */
    private val regrantFailureCounts: ConcurrentHashMap<String, AtomicInteger> = ConcurrentHashMap()

    /**
     * Per-[com.voxmachinaaudio.player.data.db.LibraryRootEntity.treeUri] latch
     * (dedupe-out): presence of a key means a re-grant toast has been emitted
     * (`tryEmit(...)` invoked) for that key since its last re-arm; further failures
     * for that key are suppressed until re-arm.
     *
     * **"Arm on confirmed emission only" does NOT protect against a dropped or
     * pre-subscription `tryEmit` for the shipped flow configuration** (checked
     * against kotlinx-coroutines 1.10.2 sources):
     *
     * (a) `_regrantToastEvents` is a `MutableSharedFlow(replay = 0,
     *     extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST)`.
     *     Under DROP_OLDEST (unlike `SUSPEND`), `tryEmit` NEVER returns `false` — on
     *     overflow it silently evicts the oldest buffered value and still reports
     *     success, with or without a subscribed collector. [handleRegrantFailure]'s
     *     `if (!emitted) { regrantToastLatchedKeys.remove(key) }` rollback is
     *     therefore structurally unreachable today. It is retained DELIBERATELY as a
     *     defensive contract, not a dead branch —
     *     should this flow's overflow policy ever change to `SUSPEND`, the rollback
     *     is already correct and load-bearing.
     * (b) The ACTUAL protection today is NOT the rollback — it is (i) the
     *     `bindLibrarySync` ordering invariant: the collector subscribes SYNCHRONOUSLY,
     *     in-line, via `Dispatchers.Main.immediate`, before the `Dispatchers.IO`-
     *     dispatched sync coroutine that could emit anything is even launched (see
     *     [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]'s
     *     `bindLibrarySync`); and (ii) buffer headroom — capacity 8 against a realistic
     *     1-3 distinct library-root cohort, so even a burst of simultaneous failures
     *     across every granted root does not approach saturation in practice.
     * (c) If the buffer WERE saturated (would require 8+ distinct keys' toasts
     *     queued before any collector ever subscribes — not reachable under the
     *     ordering invariant in (b)): the EVICTED
     *     toast's key would have its latch PERMANENTLY set (since `tryEmit` reports
     *     success even for the value it evicts) even though that specific toast
     *     never reaches the user. This is a known, accepted residual, not cured here;
     *     curing it would require restructuring emission to check subscriber
     *     presence/backpressure.
     * (d) See
     *     [com.voxmachinaaudio.player.data.LibrarySyncManagerVolumeReconcileTest]'s
     *     test-section header comment for the JVM-test-side account of the same
     *     behavior.
     *
     * **Presence-as-latch via `ConcurrentHashMap.putIfAbsent` doubles as the atomic
     * check-and-set gate** for the overlapping-`sync()`-invocations race documented on
     * [regrantFailureCounts]: under a genuine overlap, at most one of two concurrent
     * callers wins `putIfAbsent` and proceeds to `tryEmit`; the other returns
     * immediately without emitting. This gate is unaffected by (a)-(c) above — it
     * governs which caller ATTEMPTS emission, not whether `tryEmit` itself can fail.
     *
     * Re-armed (entry removed) on: (a) probe success — clear-on-recovery, mirroring
     * [com.voxmachinaaudio.player.audio.hvc.HvcStallSuppressor.recordPerChannelOutcome]'s
     * per-channel counter+latch reset-together idiom; (b) Branch 2 volume-not-mounted
     * — mount-cycle re-arm, a persistently broken drive re-nags once per replug; (c)
     * [revokeLibraryRoot] — a revoked-then-identically-re-granted `treeUri` starts
     * clean rather than inheriting its prior incarnation's latch; (d) process restart — in-memory
     * only, no persistence by design (a transient, recoverable condition; wrong tier
     * for a DataStore latch). App-foreground re-arm is declined.
     */
    private val regrantToastLatchedKeys: ConcurrentHashMap<String, Boolean> = ConcurrentHashMap()

    /**
     * Threshold + latch discipline for a re-grant-toast-worthy failure detected in
     * [reconcileVolumeUuids] — the single site both the malformed-URI arm and the
     * permission-probe-failure arm funnel through, so the debounce/dedupe
     * discipline lives in exactly one place.
     *
     * Always logs [reasonLog] (diagnostic; unthrottled — only the user-facing TOAST is
     * debounced). Increments [regrantFailureCounts] for [root]'s treeUri; below
     * [regrantToastFailureThreshold] returns without emitting (debounce-in). At or
     * above threshold, attempts to win [regrantToastLatchedKeys]'s `putIfAbsent` gate;
     * losing (already latched) returns without emitting (dedupe-out). Winning, calls
     * `_regrantToastEvents.tryEmit`.
     *
     * **The `if (!emitted) { regrantToastLatchedKeys.remove(key) }` line below is
     * structurally unreachable under the shipped flow configuration** — see
     * [regrantToastLatchedKeys]'s KDoc, point (a), for the full account
     * (`tryEmit` never returns `false` under
     * `BufferOverflow.DROP_OLDEST`). Retained as a deliberate defensive contract for
     * a possible future `SUSPEND`-policy change, not a dead branch.
     */
    private fun handleRegrantFailure(
        root: com.voxmachinaaudio.player.data.db.LibraryRootEntity,
        reasonLog: String,
    ) {
        Log.w(TAG, reasonLog)
        val key = root.treeUri
        val count = regrantFailureCounts.computeIfAbsent(key) { AtomicInteger(0) }.incrementAndGet()
        if (count < regrantToastFailureThreshold) return
        if (regrantToastLatchedKeys.putIfAbsent(key, true) != null) return
        val emitted = _regrantToastEvents.tryEmit(
            RegrantToastEvent(displayName = root.displayName, persistedTreeUri = root.treeUri),
        )
        if (!emitted) {
            regrantToastLatchedKeys.remove(key)
            Log.w(TAG, "regrant toast dropped on saturated buffer for ${root.displayName}")
        }
    }

    /**
     * Re-arm: clears both the consecutive-failure counter and the emitted-toast
     * latch for [treeUri]. Invoked on probe success (clear-on-recovery), on
     * Branch 2's volume-not-mounted no-op (mount-cycle re-arm), and on
     * [revokeLibraryRoot] (so a re-grant of the same treeUri starts clean). See
     * [regrantToastLatchedKeys]'s KDoc for the full re-arm rationale.
     */
    private fun clearRegrantAlarmState(treeUri: String) {
        regrantFailureCounts.remove(treeUri)
        regrantToastLatchedKeys.remove(treeUri)
    }

    private fun enterScan() {
        _scanDepth.incrementAndGet()
        _isScanning.value = true
    }

    private fun exitScan() {
        if (_scanDepth.decrementAndGet() == 0) {
            _isScanning.value = false
        }
    }

    private var observer: ContentObserver? = null

    /**
     * Latched true once any extended-projection query has been rejected by this device's
     * MediaStore ContentProvider. Process-lifetime; never reset (including across `fullRescan()`,
     * which intentionally does NOT reset this latch — once a provider has demonstrated rejection,
     * the verdict is process-stable; recovery from a hypothetical mid-lifetime ROM update that
     * adds the columns requires process restart). Affected-cohort behavior is
     * fidelity-complete for **niche containers** (DSF/DFF — Annalist's dedicated parsers fill
     * `bitDepth`/`sampleRate` directly from the file header) and also for **standard formats**
     * (FLAC/MP3/AAC/M4A/OGG/WAV) via the [SourceFidelityProbe] single-demux path inside
     * `extractViaFfmpeg`.
     *
     * Subsequent queries skip the doomed extended projection and use BASE_PROJECTION directly.
     * A fresh process (cold start) re-probes once — acceptable cost (the IAE is marshalled
     * before the cursor opens, so the probe is cheap).
     *
     * `@VisibleForTesting internal` visibility to satisfy the test harness's flag-state
     * assertion. This is the first `internal AtomicBoolean` instance
     * field in LSM (existing `internal` LSM seams `sdkInt`/`nanoTime` are constructor-injected
     * lambdas/scalars, not mutable atomics).
     */
    @androidx.annotation.VisibleForTesting
    internal val extendedProjectionRejected: AtomicBoolean = AtomicBoolean(false)


    /**
     * Fast-path guard: once the sentinel pass completes for this process, subsequent
     * [sync] calls pay only a @Volatile read (~ns). Reset by [fullRescan] so that a
     * force-rescan starts the Niche tag schema sentinel from a clean baseline.
     * Combined with [sentinelMutex] + double-check for concurrent-caller safety.
     */
    @Volatile private var sentinelComplete: Boolean = false

    /**
     * Serializes the sentinel pass under contention. First caller does the work;
     * subsequent callers block until the lock is released, then see [sentinelComplete]=true
     * on their double-check and return immediately.
     */
    private val sentinelMutex: Mutex = Mutex()


    /**
     * Process-scoped coroutine scope for SAF observer orchestration: registering per-tree
     * [ContentObserver]s ([registerSafObserversAsync]) and dispatching their debounced
     * sync callbacks ([triggerDebouncedSafSync]). Decoupled from ViewModel lifecycle so SAF
     * observers survive Activity destruction and config changes. Cancelled exactly once in
     * [unregisterObserver] (same lifecycle hook the persistent MediaStore observer uses for
     * process-shutdown cleanup).
     *
     * General library sync work ([sync] / [fullRescan]) does NOT run on this scope — those
     * paths use `withContext(Dispatchers.IO)` for their structured-concurrency guarantees.
     */
    private val safOrchestrationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    /**
     * Mutex serializing concurrent [fullRescan] invocations. Concurrent calls (UI button-mash,
     * observer-rescue collision) queue behind the lock and execute sequentially — each acquires
     * the lock in turn and runs the full wipe+sync cycle. This prevents two fullRescans from
     * interleaving (which would race on [clearLastSeenMediaStoreVersionMap] and Room state).
     *
     * It does NOT deduplicate — N concurrent calls produce N sequential executions. If
     * deduplication is desired in a future rev, replace `withLock` with `tryLock` + early-return.
     */
    private val rescanMutex: Mutex = Mutex()

    /**
     * Register a ContentObserver to trigger re-sync on MediaStore changes.
     * Call once during initialization.
     *
     * ContentObserver fires on main thread (Handler on Looper.getMainLooper()).
     * [onSync] is NOT invoked directly on change — the MediaStore observer
     * routes through [triggerDebouncedMsSync] (3-second
     * trailing-edge debounce launched on [safOrchestrationScope]), mirroring the SAF
     * observer. An OS MediaStore reindex storm (e.g. a folder rename) fires onChange
     * dozens-to-hundreds of times; the debounce collapses the burst into a single
     * trailing sync. [onSync] is stored as [safOnSyncCallback] (the shared trigger for
     * both observer legs) and invoked after the delay. The caller's [onSync] is itself
     * responsible for launching its suspend work in a coroutine scope.
     */
    fun registerObserver(onSync: () -> Unit) {
        // Assign the shared
        // callback BEFORE registering the observer. [triggerDebouncedMsSync] reads
        // [safOnSyncCallback]; setting the field first closes the microscopic init window where an
        // onChange racing registration would hit the `?: return` guard and drop the fire.
        safOnSyncCallback = onSync
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                triggerDebouncedMsSync()
            }
        }
        observer = obs
        context!!.contentResolver.registerContentObserver(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, obs
        )
        // Register per-tree SAF observers so changes inside
        // granted folders trigger a debounced re-sync. Silent-no-fire fallback (lastFire
        // timestamp + on-resume probe) is not implemented — minimum-viable shape only.
        registerSafObserversAsync()
    }

    fun unregisterObserver() {
        observer?.let { context!!.contentResolver.unregisterContentObserver(it) }
        observer = null
        // Unregister SAF observers.
        val ctx = context
        if (ctx != null) {
            // Snapshot before iterate-and-clear to prevent concurrent
            // registerSafObserversAsync from inserting an observer that escapes
            // the unregister sweep but still gets cleared from the map.
            val snapshot = safObservers.values.toList()
            safObservers.clear()
            for (obs in snapshot) {
                // Typed catches instead of bare Throwable.
                // IAE fires if the observer was already unregistered (idempotent).
                // SecurityException can fire on OEM revocation races. Other throws
                // are unexpected and should propagate.
                try {
                    ctx.contentResolver.unregisterContentObserver(obs)
                } catch (_: IllegalArgumentException) {
                } catch (e: SecurityException) {
                    Log.w(TAG, "unregisterContentObserver SecurityException", e)
                }
            }
        } else {
            safObservers.clear()
        }
        safDebounceJob.getAndSet(null)?.cancel()
        // Parity cancel for the MediaStore debounce.
        // The safOrchestrationScope teardown below also covers it; this is explicit clarity.
        msDebounceJob.getAndSet(null)?.cancel()
        safOnSyncCallback = null
        // Cancel SAF observer-orchestration coroutines on process shutdown.
        // Tears down any in-flight registerSafObserversAsync / triggerDebouncedSafSync work
        // launched on [safOrchestrationScope]. The cancelled
        // scope cannot be re-used after onCleared. This is fine for the normal Activity-VM
        // lifecycle (the manager instance is replaced when the VM is recreated) but a future
        // caller that holds a stale manager reference and calls `registerObserver` again would
        // get silent no-ops from `safOrchestrationScope.launch`.
        safOrchestrationScope.coroutineContext[Job]?.cancel()
    }


    private val safObservers: ConcurrentHashMap<String, ContentObserver> = ConcurrentHashMap()
    // Per-tree observer fire counter — diagnostic surface
    // for observer-storm investigation.
    private val safObserverFireCounts: ConcurrentHashMap<String, AtomicLong> = ConcurrentHashMap()
    private val safDebounceMs: Long = 3_000L
    private val safDebounceJob: AtomicReference<Job?> = AtomicReference(null)
    @Volatile private var safOnSyncCallback: (() -> Unit)? = null

    // Trailing-edge debounce for the
    // MediaStore ContentObserver, mirroring the SAF observer's [safDebounceMs]/[safDebounceJob].
    // Without it an OS reindex storm would produce one full sync per fire. 3s matches the SAF window.
    private val msDebounceMs: Long = 3_000L
    private val msDebounceJob: AtomicReference<Job?> = AtomicReference(null)

    /**
     * Unregister the [ContentObserver] held for [treeUri] and drop the entry from
     * [safObservers]. Called by the UI when a [LibraryRootEntity] grant is revoked.
     *
     * Idempotent: a missing entry is a no-op.
     */
    fun unregisterSafObserverFor(treeUri: String) {
        val ctx = context ?: return
        // `computeIfPresent` runs the lambda at most once per
        // key under ConcurrentHashMap's internal segment lock, so concurrent
        // callers (user-driven revoke + reconcile's orphan-sweep targeting the
        // same URI) cannot double-unregister the same observer instance and
        // generate spurious Binder warnings in logcat.
        //
        // Catch is widened to Throwable. If `unregisterContentObserver`
        // throws anything other than IAE/SecurityException (RemoteException, OEM
        // RuntimeException), the lambda must still return null to drop the dead
        // observer; otherwise computeIfPresent preserves the entry on exception.
        safObservers.computeIfPresent(treeUri) { _, observer ->
            try {
                ctx.contentResolver.unregisterContentObserver(observer)
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.w(TAG, "unregisterSafObserverFor failed for $treeUri", e)
            }
            null // remove from map
        }
        // Prune the fire-count entry so
        // (a) the map cannot grow unbounded across grant/revoke cycles, and (b)
        // a re-grant of the same treeUri starts at zero instead of inheriting
        // the prior incarnation's count.
        safObserverFireCounts.remove(treeUri)
    }

    /**
     * Atomic revoke choreography. Orders the teardown steps to close the race
     * with [refreshSafObservers] and the lifecycle-leak hazard:
     *
     *  1. Unregister the per-tree SAF observer FIRST (UAF prevention — registered
     *     observer outliving its grant is a binder leak).
     *  2. Remove the [LibraryRootDao] row IMMEDIATELY (closes the race window with
     *     concurrent [refreshSafObservers] that reads `dao.all()`).
     *  3. Release the persistable URI permission.
     *  4. Cascade-delete songs rows whose (treeAuthority, parentDocId) is under
     *     the revoked tree, using the OR-arm + BETWEEN predicate.
     *  5. Cascade-delete `filesystem_dir_cache` rows under the revoked tree.
     *  6. Revoke-to-zero wipe: if the
     *     `dao.remove()` succeeded AND `libraryRootDao.all()` is now empty,
     *     wipe the `songs` table, scan-dir cache, MS version map, and art
     *     cache. Library stays empty until next grant — DO NOT call `sync()`
     *     afterward. Partial revoke (other grants remain) does NOT trigger
     *     this path.
     *
     * Runs on `viewModelScope` via [PlaybackViewModel.onLibraryRootRevoked], not a
     * Composable scope: cancellation mid-revoke would orphan FS rows.
     */
    suspend fun revokeLibraryRoot(treeUri: String) = withContext(Dispatchers.IO) {
        val ctx = context ?: return@withContext

        // Wrap the entire body in rescanMutex so cascade-deletes
        // cannot interleave with sync()'s three-way diff (which also takes
        // rescanMutex). A concurrent observer-fired sync mid-three-way-diff against
        // an inconsistent dir-cache is the hazard.
        rescanMutex.withLock {
            // Observer unregister + DAO row removal happen FIRST
            // and unconditionally, BEFORE any authority-derived work. A malformed
            // treeUri (Uri.parse returns null authority) would otherwise skip the
            // entire revoke. Both steps tolerate malformed input.
            unregisterSafObserverFor(treeUri)
            // Re-arm the
            // threshold/latch state for this key on revoke: without this, a treeUri revoked while latched
            // would inherit its prior incarnation's counter/latch on an identical
            // re-grant (same treeUri), silently suppressing a genuinely new alarm.
            clearRegrantAlarmState(treeUri)
            val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(ctx)
            // dao.remove failure poisons the peer-count gate;
            // authority-sweep must be conditional on remove success, or the failed remove and
            // the peer-count check compound into permanent orphan shielding.
            val libraryRootDao = db.libraryRootDao()
            var removeSucceeded = false
            try {
                libraryRootDao.remove(treeUri)
                removeSucceeded = true
            } catch (e: Throwable) {
                // Re-throw CancellationException so the
                // viewModelScope cancellation propagates cooperatively instead
                // of being swallowed as a generic DAO failure.
                if (e is CancellationException) throw e
                Log.w(TAG, "revokeLibraryRoot: dao.remove failed for $treeUri", e)
            }

            // Authority-derived steps. Skip with diagnostic if URI is malformed.
            val parsedUri = try { Uri.parse(treeUri) } catch (_: Throwable) { null }
            val authority = parsedUri?.authority
            if (parsedUri == null || authority == null) {
                Log.w(TAG, "revokeLibraryRoot: malformed treeUri, skipping cascade for $treeUri")
                return@withLock
            }

            try {
                ctx.contentResolver.releasePersistableUriPermission(
                    parsedUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                )
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "revokeLibraryRoot: release IAE for $treeUri", e)
            } catch (e: SecurityException) {
                Log.w(TAG, "revokeLibraryRoot: release SecurityException for $treeUri", e)
            }

            // 4 + 5. Cascade delete songs rows + dir-cache rows under the revoked tree.
            // Authority-aware cascade. The path-rooted
            // BETWEEN predicate (`rangeLow = rootDocId/`, `rangeHigh = rootDocId0`)
            // assumes hierarchical docIds. Third-party providers with opaque-token
            // rootDocIds may not bound real descendants — orphan rows would survive.
            // For hierarchical authorities (externalstorage), use the path-bounded
            // cascade. For non-hierarchical, fall back to authority-only sweep:
            // delete every row whose treeAuthority+parentDocId matches the rootDocId
            // exactly (no descendants discoverable without path semantics).
            try {
                val rootDocId = android.provider.DocumentsContract
                    .getTreeDocumentId(parsedUri)
                // The hierarchical-vs-opaque branch asymmetry is intentional.
                // Hierarchical authorities discover descendants via string-prefix cascade;
                // opaque authorities cannot, so they require the last-grant authority-wide
                // sweep below to avoid permanent orphan rows. Do NOT unify these arms.
                if (authority in SafConstants.HIERARCHICAL_DOCID_AUTHORITIES) {
                    val rangeLow = "$rootDocId/"
                    val rangeHigh = rootDocId + "0"
                    songDao.deleteByTreeAndPrefix(authority, rootDocId, rangeLow, rangeHigh)
                    songDao.deleteScanDirCacheByTreePrefix(authority, rootDocId, rangeLow, rangeHigh)
                } else {
                    // Non-hierarchical authority. Drop only the
                    // root row (parentDocId == rootDocId) via a degenerate prefix
                    // range that matches nothing past the root. Descendants under
                    // opaque-token providers are not discoverable by string-prefix
                    // semantics.
                    // U+FFFF sentinel — see SafConstants.EMPTY_RANGE_SENTINEL.
                    // Last-grant revoke under opaque-token authority —
                    // descendants are not discoverable by docId string prefix, and no future SAF
                    // leg will run, so orphan rows would persist forever. Sweep by authority when
                    // no peer grant remains.
                    val emptyRangeLow = SafConstants.EMPTY_RANGE_SENTINEL
                    val emptyRangeHigh = SafConstants.EMPTY_RANGE_SENTINEL
                    songDao.deleteByTreeAndPrefix(
                        authority, rootDocId, emptyRangeLow, emptyRangeHigh,
                    )
                    songDao.deleteScanDirCacheByTreePrefix(
                        authority, rootDocId, emptyRangeLow, emptyRangeHigh,
                    )
                    // Single acquisition surface: libraryRootDao is hoisted to the head of the withLock block.
                    //
                    // Gate the authority-sweep on removeSucceeded.
                    // If dao.remove failed, the to-be-revoked URI still appears in all(), so the
                    // peer-count check sees it present → remainingOnAuthority is non-empty →
                    // no sweep fires → orphan rows are shielded forever.
                    if (!removeSucceeded) {
                        Log.w(TAG, "revokeLibraryRoot: dao.remove did not succeed for $treeUri — " +
                            "authority-sweep skipped; caller should retry revokeLibraryRoot")
                    } else {
                        // Check whether any other grant shares this authority. The
                        // libraryRootDao.remove(treeUri) call above already fired, so all() returns
                        // the surviving set; an empty filter means this was the last grant.
                        val remainingOnAuthority = libraryRootDao.all()
                            // Malformed surviving treeUri rows
                            // are silently mis-classified — runCatching errs toward not-counting (which biases
                            // toward sweep, the safer cleanup direction).
                            .filter { runCatching { Uri.parse(it.treeUri).authority }.getOrNull() == authority }
                        if (remainingOnAuthority.isEmpty()) {
                            songDao.deleteAuthorityCascade(authority)
                            Log.i(TAG, "revokeLibraryRoot: non-hierarchical authority $authority — " +
                                "last grant removed; authority-wide sweep performed")
                        } else {
                            Log.i(TAG, "revokeLibraryRoot: non-hierarchical authority $authority — " +
                                "root row dropped; ${remainingOnAuthority.size} peer grant(s) remain, " +
                                "descendants deferred to next sync's stale-delete pass")
                        }
                    }
                }
            } catch (e: Throwable) {
                if (e is CancellationException) throw e
                Log.w(TAG, "revokeLibraryRoot: cascade-delete failed for $treeUri", e)
            }

            // 6. Revoke-to-zero wipe.
            // When this was the last surviving LibraryRoot grant, empty the songs
            // table + caches so the library presents as empty until the next grant.
            // DO NOT call sync() afterward — sync()'s admit-none predicate
            // would no-op anyway, but skipping the call saves a wasted cycle.
            //
            // Gated on removeSucceeded so a failed dao.remove() doesn't accidentally
            // wipe the library based on a stale-empty all() read.
            //
            // Known narrow race (documented, not defended): a concurrent
            // libraryRootDao.add() landing between dao.remove() above and the
            // all().isEmpty() check below would suppress the wipe. Window is
            // Dispatchers.IO-cross-coroutine; consequence is acceptable — the next
            // sync sees the new grant's scope correctly.
            if (removeSucceeded) {
                val remaining = try {
                    libraryRootDao.all()
                } catch (e: Throwable) {
                    if (e is CancellationException) throw e
                    Log.w(TAG, "revokeLibraryRoot: revoke-to-zero all() read failed", e)
                    null
                }
                if (remaining != null && remaining.isEmpty()) {
                    try {
                        songDao.deleteAll()
                        songDao.deleteAllScanDirCache()
                        runCatching {
                            librarySyncRuntimeStore?.clearLastSeenMediaStoreVersionMap()
                        }.onFailure {
                            if (it is CancellationException) throw it
                            Log.w(TAG, "revokeLibraryRoot: clearLastSeenMediaStoreVersionMap " +
                                "failed (non-fatal): ${it.message}")
                        }
                        val artDir = File(ctx.cacheDir, "art")
                        if (artDir.exists()) artDir.deleteRecursively()
                        Log.i(TAG, "revokeLibraryRoot: revoke-to-zero wipe complete — " +
                            "library empty until next grant")
                    } catch (e: Throwable) {
                        if (e is CancellationException) throw e
                        Log.w(TAG, "revokeLibraryRoot: revoke-to-zero wipe failed", e)
                    }
                }
            }
        }
    }

    // HIERARCHICAL_DOCID_AUTHORITIES lives in
    // [com.voxmachinaaudio.player.data.saf.SafConstants]: single source of
    // truth shared with SafFilesystemScanner, so the two cannot drift.

    /**
     * Re-run [registerSafObserversAsync] so that newly-granted trees gain an observer.
     * Idempotent — [registerSafObserversAsync] skips trees that already have a
     * registered observer via the [safObservers.containsKey] guard. Pair with
     * [unregisterSafObserverFor] on revoke.
     */
    fun refreshSafObservers() {
        registerSafObserversAsync()
    }

    /**
     * Standalone reconcile pass.
     *
     * **Contract:** returns a point-in-time snapshot of DAO grant rows that
     * survived the OS-persisted-permissions check. Not a live view. Callers
     * that iterate the result depend on the snapshot semantics — re-querying
     * mid-iteration is unnecessary and would widen the lock-ordering surface
     * (see [safRegisterMutex] doc).
     *
     * **Side effects:**
     *  - Drops orphan `safObservers` entries whose treeUri is not in the
     *    validated root set (executed inside this function under the caller's
     *    [safRegisterMutex] window — safe; unregister is local state mutation).
     *  - Returns `reapedRoots` via [ReconcileResult.reapedTreeUris]; the caller
     *    MUST invoke [revokeLibraryRoot] on each AFTER releasing
     *    [safRegisterMutex]: revokeLibraryRoot itself takes [rescanMutex], and any
     *    sync-path coroutine holding rescanMutex while triggering registerSafObservers
     *    would deadlock (rescanMutex → safRegisterMutex → rescanMutex circular) if the
     *    revoke ran inside the safRegisterMutex window.
     *    Deferring the revoke outside the safRegisterMutex window inverts the
     *    order and breaks the cycle.
     *
     * **Failure modes:**
     *  - DAO read failure → returns empty result (no reconcile this cycle).
     *  - `persistedUriPermissions` throw (TransactionTooLargeException etc.
     *    observed on OEM ContentProviders under binder stress) → returns ALL
     *    roots as valid, NO reaping. Treating the throw as empty set would
     *    silently revoke the entire library; the conservative path is "this
     *    cycle is a no-op reconcile" and try again next cycle.
     *  - When `persistedUriPermissions` throws, legitimately-revoked-
     *    but-not-yet-reaped trees stay in `safObservers` for one extra cycle — their
     *    observer will fire `triggerDebouncedSafSync` for a tree the OS no longer
     *    grants (harmless; query rejects). Next successful reconcile reaps. Acceptable
     *    trade-off vs. mass-revoking on transient API failure.
     */
    private suspend fun reconcileGrants(ctx: Context): ReconcileResult {
        val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(ctx)
        val roots = try { db.libraryRootDao().all() } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "reconcile: dao read failed", e)
            return ReconcileResult(emptyList(), emptyList())
        }
        val persistedUris: Set<String>? = try {
            ctx.contentResolver.persistedUriPermissions.map { it.uri.toString() }.toSet()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            // A throw here would fall through with emptySet(),
            // which classifies every DAO root as reaped and cascades a full
            // library wipe. Treat as no-op reconcile this cycle.
            Log.w(TAG, "reconcile: persistedUriPermissions read failed — treating as no-op reconcile this cycle", e)
            null
        }
        val reapedRoots = mutableListOf<com.voxmachinaaudio.player.data.db.LibraryRootEntity>()
        val validRoots = mutableListOf<com.voxmachinaaudio.player.data.db.LibraryRootEntity>()
        if (persistedUris == null) {
            validRoots.addAll(roots)
        } else {
            for (root in roots) {
                if (root.treeUri in persistedUris) validRoots += root
                else reapedRoots += root
            }
        }
        // Sweep orphan safObservers (no DAO row). Note: predicated against the
        // validated set, not the raw DAO set, so an in-flight reaped row is
        // also unregistered here. The actual revoke choreography for those
        // rows is deferred to the caller (see contract above).
        val daoTreeUris = validRoots.map { it.treeUri }.toSet()
        val orphanObserverKeys = safObservers.keys.filter { it !in daoTreeUris }
        for (orphanKey in orphanObserverKeys) {
            Log.w(TAG, "reconcile: dropping orphan SAF observer for $orphanKey")
            unregisterSafObserverFor(orphanKey)
        }
        return ReconcileResult(
            validRoots = validRoots,
            reapedTreeUris = reapedRoots.map { it.treeUri },
        )
    }

    /**
     * Reconcile output split into validated roots + reaped URIs whose
     * revoke choreography must run OUTSIDE [safRegisterMutex] to avoid the
     * lock-ordering deadlock with [rescanMutex].
     */
    private data class ReconcileResult(
        val validRoots: List<com.voxmachinaaudio.player.data.db.LibraryRootEntity>,
        val reapedTreeUris: List<String>,
    )


    /**
     * Clear the loudness failure rows of [songIds], songs whose file changed,
     * so a set-aside track is re-admitted when its file changes, and only then. Called BEFORE the upsert that records
     * the new modification time (delete-first fails safe: a crash between the two leaves the old time cached, and the
     * next sync detects the change again). With no resolvable DAO (a null-context test harness) it does nothing.
     */
    internal suspend fun readmitChangedSongs(songIds: Collection<Long>) {
        if (songIds.isEmpty()) return
        val dao = loudnessScanFailureDaoOverride
            ?: context?.let {
                runCatching { com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(it).loudnessScanFailureDao() }
                    .onFailure { e -> Log.w(TAG, "readmitChangedSongs: failure DAO unresolved", e) }
                    .getOrNull()
            }
        if (dao == null) {
            Log.w(TAG, "readmitChangedSongs: ${songIds.size} changed song(s) not re-admitted: no failure DAO resolved")
            return
        }
        songIds.chunked(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS).forEach { dao.deleteForSongs(it) }
    }

    /**
     * Sync-entry pass that verifies UUID-anchored library roots' SAF grants are still
     * usable, and surfaces a re-grant toast for any that are not.
     *
     * Called at the TOP of [sync] BEFORE [safRegisterMutex] acquisition, per the
     * lock-ordering discipline documented on the [safRegisterMutex] field's KDoc. Runs on the
     * `Dispatchers.IO`-bound coroutine inherited from [sync]; the `persistedUriPermissions`
     * pre-check is non-blocking, and `contentResolver.query` does a binder round-trip
     * that is IO-safe.
     *
     * **Branches for each [com.voxmachinaaudio.player.data.db.LibraryRootEntity]:**
     *
     * 1. **UUID-null row** — entry guard: no-op. Row anchors by treeUri alone.
     * 2. **Volume not found** — drive genuinely disconnected; row stays as-is; no-op.
     * 3. **Candidate root-document URI equals the persisted treeUri** — quiet exit,
     *    probe not invoked. Root-document grants always
     *    match here; sub-tree grants never can.
     * 4. **[com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractTreeDocId]
     *    of the persisted treeUri returns null** (malformed/unparseable persisted URI)
     *    — treated as a probe FAILURE, not a silent skip: an unparseable grant
     *    reference means the scan of that root will fail, and the listener's only
     *    recovery is a re-grant. [RegrantToastEvent] emitted. This is the
     *    malformed-URI corruption cohort.
     * 5. **Otherwise — permission probe on the FULL tree docId.** Probe failure →
     *    [RegrantToastEvent] emitted; no DAO write; row stays un-resolved. Probe
     *    success → quiet exit; no DAO write.
     *
     * **Why there is no docId-rotation or silent-URI-refresh branch.**
     * A docId rotation (persisted UUID segment != candidate UUID
     * segment) is unreachable absent DB corruption or manual edit: grant-time
     * and backfill both write `volumeUuid == extractVolumeSegment(treeUri)` by
     * construction, and nothing rewrites `treeUri`. A silent URI refresh
     * (same rootDocId + probe passes → rewrite treeUri to
     * the root-document shape) would be reachable ONLY by sub-tree grants — its sole
     * possible act would be rewriting a valid sub-tree grant to a root URI the OS never
     * granted for that volume (and, on Android 11+, cannot grant for SD cards at
     * all). The probe's docId
     * argument is the full tree docId
     * ([com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractTreeDocId]),
     * not the bare volume segment: the provider rejects a
     * colon-less docId, which would toast every sync for every sub-tree grant on a
     * UUID-anchored volume despite a fully valid grant.
     *
     * Invariants:
     * - No DAO write occurs anywhere in this pass.
     * - UUID-null rows are never touched.
     * - Lock ordering: runs BEFORE [safRegisterMutex]; no DB writes inside mutex.
     * - The permission probe receives the FULL tree docId via
     *   [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractTreeDocId],
     *   not the bare volume segment. Cached-list-only probe remains forbidden.
     *
     * **Threshold + latch discipline.** Branches 4 and 5's toast-worthy failures (malformed URI; probe
     * failure) do not emit unconditionally — both funnel through
     * [handleRegrantFailure], which applies:
     * - **Debounce-in (threshold).** The FIRST toast for a given `treeUri` key
     *   requires [regrantToastFailureThreshold] (2) CONSECUTIVE reconcile-cycle
     *   failures. A single transient failure — binder fault, momentary provider
     *   hiccup — self-heals next sync and never toasts, honoring the same
     *   transient-tolerance discipline as [reconcileGrants] and
     *   [com.voxmachinaaudio.player.data.saf.MountWitnessCoordinator]'s
     *   fail-open. The malformed-URI arm counts identically to a probe failure —
     *   both are "this key is currently unusable" from the discipline's perspective.
     * - **Latch-out (dedupe).** Once threshold is reached and `tryEmit` is called,
     *   no further emission for that key until re-arm — a genuinely broken covenant
     *   toasts exactly once per un-re-armed condition, not on every sync. Under the
     *   shipped `BufferOverflow.DROP_OLDEST`
     *   flow policy, `tryEmit` never returns `false`, so there is no reachable
     *   "dropped tryEmit" case to protect against today; the real-world protection
     *   is the `bindLibrarySync` collector-subscribes-before-sync-launches ordering
     *   invariant plus buffer headroom. See [regrantToastLatchedKeys]'s KDoc for the
     *   full account, including the accepted residual (a buffer-evicted toast's latch
     *   would stay permanently set) and the two bounded concurrency races documented
     *   on [regrantFailureCounts].
     * - **Re-arm (quadruple).** (a) Probe success clears the key's counter + latch
     *   (clear-on-recovery, [clearRegrantAlarmState]); (b) Branch 2
     *   volume-not-mounted clears the key's counter + latch (mount-cycle re-arm — a
     *   persistently broken drive re-nags once per replug); (c) [revokeLibraryRoot]
     *   clears the key's counter + latch (a revoked-then-re-granted
     *   `treeUri` starts clean); (d) process restart clears inherently (in-memory
     *   state only, no persistence).
     * - Keyed on `treeUri`, not `volumeUuid` — see [regrantFailureCounts]'s KDoc.
     */
    internal suspend fun reconcileVolumeUuids() {
        // Use the injected override when present (unit-test path).
        // In production, obtain from AppDatabase via context (same pattern as reconcileGrants).
        val dao: com.voxmachinaaudio.player.data.db.LibraryRootDao = if (libraryRootDaoOverride != null) {
            libraryRootDaoOverride
        } else {
            val ctx = context ?: return
            com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(ctx).libraryRootDao()
        }
        val roots = try {
            dao.all()
        } catch (e: Throwable) {
            if (e is CancellationException) throw e
            Log.w(TAG, "reconcileVolumeUuids: DAO read failed; skipping this cycle", e)
            return
        }

        val mountedVolumes = storageVolumeProvider.getStorageVolumes()

        for (root in roots) {
            // Branch 1: UUID-null row — anchor by treeUri alone.
            val uuid = root.volumeUuid ?: continue

            // Defensive: UUID anchoring is externalstorage-only. Opaque
            // vendor authority rows should not have volumeUuid populated, but if any
            // sneaks in via false-positive backfill or manual DB edit, skip rather
            // than rewrite to externalstorage authority.
            // Authority sourced from SafConstants.HIERARCHICAL_DOCID_AUTHORITIES
            // (single source of truth — no literal duplication).
            if (SafConstants.HIERARCHICAL_DOCID_AUTHORITIES.none { root.treeUri.startsWith("content://$it/") }) continue

            // Branch 2: volume not found — drive disconnected; no-op. Mount-cycle
            // re-arm: clears this key's failure counter + latch so a
            // persistently broken drive re-nags once per replug rather than staying
            // silenced across a reconnect.
            if (mountedVolumes.none { it.uuid == uuid }) {
                clearRegrantAlarmState(root.treeUri)
                continue
            }

            // Derive the candidate root-document treeUri for the mounted volume via the
            // single-source-of-truth URI-shape helper.
            val candidateUri = com.voxmachinaaudio.player.data.saf.SafTreeUriParsing
                .buildExternalStorageTreeUri(uuid)

            // Branch 3: candidate (root-document shape) equals the persisted treeUri.
            // Root-document grants always match here; sub-tree grants never can, and
            // fall through to the probe below.
            if (candidateUri == root.treeUri) continue

            // Full tree docId for the PERSISTED URI: the probe needs the complete docId
            // ("XXXX-XXXX:Music"), not the bare volume segment ("XXXX-XXXX") —
            // a colon-less docId is not a descendant document of the tree and the
            // provider rejects it, producing a false "permission denied" every sync.
            val fullDocId = com.voxmachinaaudio.player.data.saf.SafTreeUriParsing
                .extractTreeDocId(root.treeUri)

            if (fullDocId == null) {
                // Malformed/unparseable persisted URI — the grant reference is unusable
                // regardless of what the OS reports; treated as a probe FAILURE (not a
                // silent skip) so the malformed-URI cohort keeps its truthful alarm.
                // Threshold + latch discipline applied via handleRegrantFailure —
                // this arm and the probe-failure arm below funnel through the same
                // helper.
                handleRegrantFailure(
                    root,
                    "reconcileVolumeUuids: unparseable persisted treeUri for ${root.displayName} " +
                        "(treeUri=${root.treeUri}) — re-grant required",
                )
                continue
            }

            // Permission probe: the FULL docId is required — see the
            // rationale above.
            // Pass the raw treeUri string — probe() parses it internally on Android.
            // Avoids Uri.parse() at the call site, which returns null in JVM unit tests.
            val probeResult = permissionProbe.probe(root.treeUri, fullDocId)
            if (!probeResult) {
                // Genuine permission failure — Samsung MyFiles stale-cache documented
                // scenario, or an authentically revoked grant. Threshold + latch
                // discipline applied via handleRegrantFailure.
                handleRegrantFailure(
                    root,
                    "reconcileVolumeUuids: permission probe failed for ${root.displayName} " +
                        "(uuid=$uuid, persistedUri=${root.treeUri}) — re-grant required",
                )
                continue
            }

            // Probe succeeded — grant is valid and usable. Quiet exit; no DAO write.
            // The row's treeUri is not rewritten; it remains the sub-tree grant the
            // user actually holds.
            // Re-arm: clear-on-recovery — this key's failure counter + latch reset.
            clearRegrantAlarmState(root.treeUri)
        }
    }

    /**
     * Serializes `registerSafObserversAsync` so the reconcile
     * orphan-sweep cannot reap an observer freshly registered by a parallel call.
     * Two concurrent calls could otherwise interleave: A's sweep runs before
     * B's `putIfAbsent`, A then walks safObservers.keys (snapshot pre-B), finds
     * B's freshly-added entry as "orphan" (because A's `validRoots` view was
     * before B's register), and unregisters B's brand-new observer.
     *
     * **Lock ordering:** [safRegisterMutex] is the OUTER lock; [rescanMutex]
     * is the INNER lock. The only callers that need both must acquire
     * safRegisterMutex first and release it before acquiring rescanMutex
     * (concretely: [reconcileGrants] returns the reaped-URI list inside
     * safRegisterMutex; the [revokeLibraryRoot] cascade — which takes
     * rescanMutex — runs AFTER safRegisterMutex is released).
     */
    private val safRegisterMutex: Mutex = Mutex()

    private fun registerSafObserversAsync() {
        val ctx = context ?: return
        safOrchestrationScope.launch {
            val reconcile = safRegisterMutex.withLock {
                val r = reconcileGrants(ctx)
                // SAF-leg admission filter site: apply
                // the admission filter at the post-`reconcileGrants` consumption point,
                // NOT inside reconcileGrants (filtering there would mis-classify
                // denied-admission rows as REAPED and trigger revokeLibraryRoot
                // on every such row — wrong semantics). Filter
                // here correctly skips observer registration while leaving the DAO
                // rows untouched.
                //
                // The predicate is SafAdmissionPolicy.isAdmissibleAuthority — cloud providers and MTP
                // are denied; vendor-USB authorities (Samsung MyFiles, Sony Files, etc.)
                // are admitted. No rootDocId extraction required since admission is
                // authority-only.
                val validRoots = r.validRoots.filter { root ->
                    com.voxmachinaaudio.player.data.saf.SafAdmissionPolicy
                        .isAdmissibleAuthority(root.authority)
                }
                if (validRoots.size >= 100) {
                    Log.w(TAG, "saf-observer-register: ${validRoots.size} granted roots approaches OEM ~128 cap")
                }
                for (root in validRoots) {
                    if (safObservers.containsKey(root.treeUri)) continue
                    val uri = try { Uri.parse(root.treeUri) } catch (_: Throwable) { continue }
                    val treeUri = root.treeUri
                    val observer = object : ContentObserver(Handler(Looper.getMainLooper())) {
                        override fun onChange(selfChange: Boolean, changedUri: Uri?) {
                            // Guard against late OEM Binder one-way
                            // fires after unregister — prevents stranded fire-count
                            // entries. On some OEM kernels, Binder one-way callbacks
                            // queued before unregisterContentObserver() can land
                            // after it returns, re-creating a counter that the prune
                            // already removed.
                            if (!safObservers.containsKey(treeUri)) return
                            // Per-tree fire counter — visible
                            // observability for field diagnostics on observer-storm
                            // patterns.
                            safObserverFireCounts
                                .computeIfAbsent(treeUri) { AtomicLong(0L) }
                                .incrementAndGet()
                            Log.d(TAG, "saf-observer fired: tree=$treeUri changedUri=$changedUri")
                            triggerDebouncedSafSync()
                        }
                    }
                    // Atomic register-then-track.
                    try {
                        ctx.contentResolver.registerContentObserver(uri, true, observer)
                    } catch (e: SecurityException) {
                        Log.w(TAG, "saf-observer-register: ${root.treeUri} security-denied", e)
                        continue
                    } catch (e: Throwable) {
                        Log.w(TAG, "saf-observer-register: ${root.treeUri} failed", e)
                        continue
                    }
                    val existing = safObservers.putIfAbsent(root.treeUri, observer)
                    if (existing != null) {
                        try { ctx.contentResolver.unregisterContentObserver(observer) }
                        catch (_: Throwable) {}
                    }
                }
                r
            }
            // Run reaped-URI revoke choreography AFTER releasing safRegisterMutex.
            // revokeLibraryRoot acquires rescanMutex; running it inside the
            // safRegisterMutex window would open a safRegisterMutex⊃rescanMutex
            // ordering hazard against any sync-path coroutine holding rescanMutex.
            //
            // supervisorScope contains per-iter CE so a single
            // revoke cancellation doesn't strand the tail. Under supervisorScope,
            // a CE from revokeLibraryRoot scopes to the sequential iteration step
            // and does not propagate to the enclosing safOrchestrationScope.launch. All
            // Throwables (including CE) are caught and logged; the loop continues.
            supervisorScope {
                for (reapedUri in reconcile.reapedTreeUris) {
                    Log.w(TAG, "reconcile: revoking reaped grant $reapedUri")
                    try { revokeLibraryRoot(reapedUri) } catch (e: Throwable) {
                        Log.w(TAG, "reconcile: revokeLibraryRoot failed for $reapedUri", e)
                    }
                }
            }
        }
    }

    private fun triggerDebouncedSafSync() {
        // sync() is wrapped in rescanMutex.withLock, so a second debounce-fire whose
        // delay completes while the first sync is still running queues on the mutex
        // rather than racing in parallel.
        //
        // Theoretical hazard: newJob is .set() AFTER launch(),
        // so the launched coroutine could theoretically complete + CAS-null before
        // the .set() runs, leaving a stale completed-job reference in the
        // AtomicReference until the next fire. Practically impossible (3s delay
        // gates the coroutine). Fix shape if needed: use CoroutineStart.LAZY + start().
        val cb = safOnSyncCallback ?: return
        val prev = safDebounceJob.getAndSet(null)
        prev?.cancel()
        val newJob = safOrchestrationScope.launch {
            try {
                delay(safDebounceMs)
                cb.invoke()
            } catch (_: CancellationException) {
                // Replaced by a later fire — no-op.
            } finally {
                safDebounceJob.compareAndSet(coroutineContext[Job], null)
            }
        }
        safDebounceJob.set(newJob)
    }

    /**
     * Trailing-edge debounce for the MediaStore
     * ContentObserver, mirroring [triggerDebouncedSafSync] exactly. Cancel-and-replace:
     * each onChange cancels the pending timer and arms a new one, so a reindex storm
     * collapses into a single sync fired [msDebounceMs] after the LAST fire — observing
     * the fully-settled MediaStore state. Concurrent syncs that still overlap serialize
     * on `rescanMutex` (queued, not dropped). Reuses [safOnSyncCallback] (the shared
     * trigger set in [registerObserver]); the `?: return` guard absorbs the microscopic
     * window between observer registration and callback assignment. The launched job is
     * cancelled by both the explicit cancel in [unregisterObserver] and the
     * [safOrchestrationScope] teardown there.
     */
    private fun triggerDebouncedMsSync() {
        val cb = safOnSyncCallback ?: return
        val prev = msDebounceJob.getAndSet(null)
        prev?.cancel()
        val newJob = safOrchestrationScope.launch {
            try {
                delay(msDebounceMs)
                cb.invoke()
            } catch (_: CancellationException) {
                // Replaced by a later fire — no-op.
            } finally {
                msDebounceJob.compareAndSet(coroutineContext[Job], null)
            }
        }
        msDebounceJob.set(newJob)
    }

    /**
     * **The re-arm seam.** Both
     * enrichment poll loops' own admission-fast-path watermarks
     * ([com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentScanner.fingerprintAdmissionWatermarkArmed]/
     * [com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsScanner.admissionWatermarkArmed])
     * can only self-disarm — they have no way to notice a library mutation
     * grew a fresh admission candidate on their own.
     *
     * **Reaches the controllers the SAME decoupled way `MainActivity` does —
     * a fully-qualified call to each `internal object` singleton, no new
     * import, no constructor-injected dependency.** Both controllers are
     * already app-lifetime singletons reachable from anywhere in this module
     * (`MainActivity.kt`'s own `EnrichmentAcquisitionController.start`/`stop`/
     * `startAndNudge` call sites use the identical FQN-inline idiom); this
     * introduces no new dependency cycle into [LibrarySyncManager] — [nudge]
     * on either controller is a no-op before that controller's own first
     * [start], so a nudge landing before either loop has ever started is
     * simply dropped, exactly as every other pre-start nudge already is
     * (both controllers' own `nudge` KDoc).
     *
     * **Consolidated call sites — every admission-creating write path fires this ONCE per
     * enclosing function rather than once per upsert site, so a future 6th
     * write path added inside an already-covered function cannot silently
     * ship uncovered:**
     * - [sync] — ONE call, fired from a `finally` wrapping the MS-diff block
     *   (a later statement in the block
     *   throwing after an earlier write already flipped the flag does not
     *   lose the fire; the throw itself still propagates unchanged to the
     *   outer `try { ... } finally { exitScan() }`), gated on a single
     *   `admissionCandidatesMayHaveChanged` local flip by any of: the
     *   `toUpsertNew` batch upsert, the [SongDao.migrateFsRowToMediaStore]
     *   FS→MS migrate branch, the changed-cohort
     *   [SongDao.repossessCanonicalKeyAndUpsert] collision branch, or the
     *   `plainUpsertChanged` batch upsert. Deletes do NOT set the flag — a
     *   deletion can never CREATE a fresh admission candidate.
     * - [syncFilesystem] — ONE call, likewise fired from a `finally`, gated on
     *   [shouldRearmAdmission] reducing three separate per-path locals — each
     *   folding that path's zero-to-many per-cycle outcomes to "fired at
     *   least once" — for ALL THREE admission-creating write paths in that
     *   function. The reduction is a pure top-level function
     *   rather than a single running OR'd flag, so the
     *   decision is unit-testable without a `LibrarySyncManagerTest` harness.
     *   The three paths:
     *   the SAF-scan new-song `toUpsert` batch upsert (the niche-format
     *   DSF/DFF/APE/WavPack/AIFF ingest phase, this engine's core hi-res
     *   cohort); [applySidecarCulturedDedupGate]'s MS-seed→SAF repossession
     *   (fired via its `onRepossessed` callback, ONLY on the branch that
     *   actually commits — the routine path for the DSD/WavPack hi-res
     *   cohort whose MediaStore tags are poor, not a rare edge); and the
     *   docid-rotation [SongDao.repossessCanonicalKeyAndUpsert] repossession
     *   (fired only on `.onSuccess` — the entity carries freshly-parsed tags,
     *   so a tag edit coinciding with a docid rotation is admission-relevant).
     * - [reReadSingleDocument] — ONE call gated on the write-back re-read
     *   upsert actually running (covers both its plain-upsert and its
     *   [SongDao.repossessCanonicalKeyAndUpsert] docid-rotation branch).
     *
     * Never on a plain diff-found-nothing tick; idempotent to call more than
     * once per `sync()` (both controllers' own `nudge` KDoc), so folding per-branch
     * calls into one post-block call changes no observable
     * behavior.
     */
    private fun nudgeEnrichmentAdmissionWatermarks() {
        com.voxmachinaaudio.player.data.enrichment.scan.EnrichmentAcquisitionController.nudge()
        com.voxmachinaaudio.player.data.enrichment.discogs.scan.DiscogsAcquisitionController.nudge()
    }

    /**
     * Three-way diff MediaStore against Room cache.
     * Inserts new tracks, deletes removed tracks, upserts changed tracks.
     * Changed = MediaStore DATE_MODIFIED differs from cached value.
     * Room's reactive Flow auto-re-emits on mutation.
     *
     * **Sequencing invariant:** [sync] internally awaits
     * [syncFilesystem] before any caller-visible completion; callers (e.g., [fullRescan],
     * `MainActivity` boot, ContentObserver triggers) MUST sequence subsequent
     * [resolveArt] AFTER [sync] returns — they MUST NOT run [sync] and [resolveArt]
     * concurrently. Both operations cap parallelism at `Semaphore(4)` (or `Semaphore(2)`
     * on `isLowRamDevice()`) for their respective workloads (Annalist parallel ingest
     * inside [sync]; APIC/MMR art extraction inside [resolveArt]). Sequential composition
     * keeps the device at 4 concurrent IO permits at any instant; concurrent composition
     * would silently double the in-flight permit count to 8 with no enforcement, risking
     * IO contention on storage and GC pressure on low-RAM devices. Verified call sites
     * at [fullRescan] (LSM:1027-1028) and ContentObserver path are sequential.
     */
    suspend fun sync() = withContext(Dispatchers.IO) {
        // Sync-entry UUID re-resolve pass.
        // Runs BEFORE safRegisterMutex / rescanMutex acquisition per the lock-ordering
        // at [LibrarySyncManager]:2345-2351. Verifies UUID-anchored grants are still usable — root-shape
        // grants exit quietly; sub-tree grants are probed with the full tree docId;
        // an unusable or malformed grant reference surfaces the re-grant toast. No
        // DAO writes occur anywhere in this pass. See reconcileVolumeUuids KDoc
        // at ~2141-2222 for the full branch structure.
        reconcileVolumeUuids()

        // Serialize sync() through rescanMutex so observer-driven
        // syncs cannot interleave with fullRescan's body or with each other.
        // fullRescan releases rescanMutex before invoking sync() to
        // avoid re-entrance (Kotlin Mutex is non-reentrant). The brief window
        // between fullRescan's pre-clean release and its own sync() call is
        // race-tolerant: if an observer-driven sync slips in there, it sees the
        // wiped cache, does a fresh sync; fullRescan's queued sync then runs an
        // idempotent diff.
        rescanMutex.withLock {
        // Derive the cross-leg scope-prefix
        // list ONCE per sync invocation, inside rescanMutex so it cannot drift
        // mid-diff. Both legs (MS persistence-seam predicate + SAF roots filter)
        // consume the same list. Single source of truth; single mapping pass.
        currentScopePrefixes = deriveScopePrefixes()
        try {
            enterScan()
            // Await first-critical-phase reconciler.
            try {
                com.voxmachinaaudio.player.data.scan.FirstCriticalPhase.complete.await()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.w(TAG, "Phase 2 sub-phase 2a failed; proceeding with partial reconciliation", e)
            }
        // Niche-tag schema-version sentinel:
        // MUST complete before syncFilesystem() — zeroes dateModified on pre-existing
        // niche fallback rows so the next diff-step re-extracts them.
        runNicheTagSchemaSentinel()

        // MediaStore Source Health Sentinel.
        // queryMediaStoreIdModified() returns Map<Long,Long>? — null distinguishes
        // IPC failure (null cursor) from genuine zero rows.
        val mediaStoreIdMapNullable: Map<Long, Long>? = queryMediaStoreIdModified()
        val msQueryIpcFailed = mediaStoreIdMapNullable == null
        val mediaStoreIdMap = mediaStoreIdMapNullable ?: emptyMap()

        val cachedMediaStoreRows = songDao.allMediaStoreIdsWithModified()
        val cachedIdMap = cachedMediaStoreRows.associate { it.id to it.dateModified }

        val mediaStoreIds = mediaStoreIdMap.keys
        val cachedIds = cachedIdMap.keys

        val msHealth = mediaStoreHealth(mediaStoreIds, cachedIds, msQueryIpcFailed)

        // Re-arm seam consolidation (nudgeEnrichmentAdmissionWatermarks'
        // own KDoc) — set by any admission-creating write inside the MS-diff
        // block below; fired ONCE after the block closes rather than once per
        // write site.
        var admissionCandidatesMayHaveChanged = false

        // The MS-diff
        // block below is wrapped in its OWN try/finally so a throw from a LATER
        // statement in the block (e.g. the documented SQLiteConstraintException
        // rename-swap edge) after an EARLIER write already flipped the flag still
        // fires the nudge on the way out — instead of the throw propagating past
        // the fire point and silently losing a committed
        // write's re-arm. The exception itself is NOT swallowed — it continues to
        // propagate to the outer `try { ... } finally { exitScan() }` unchanged.
        try {
        if (msHealth.healthy) {
            val newIds = mediaStoreIds - cachedIds
            val deletedIds = cachedIds - mediaStoreIds

            // Changed: existing IDs where DATE_MODIFIED differs
            val changedIds = (mediaStoreIds intersect cachedIds).filter { id ->
                mediaStoreIdMap[id] != cachedIdMap[id]
            }.toSet()

            // Hoist allFilesystemCanonicalLocationAndFileNames
            // above the newIds merge loop. One DAO call replaces O(newIds) per-row round-trips.
            // Issued inside the msHealth.healthy block to preserve the MS-Phase-1 / SAF-Phase-2
            // structural boundary — the SAF leg's separate filesystem-row read (now
            // [SongDao.allFilesystemCanonicalProjection]) at
            // LSM:~4620 is a distinct invocation for a separate phase; this is not a reuse of it.
            val fsRowMap: HashMap<Pair<String, String>, Long> = if (newIds.isNotEmpty()) {
                val entries = songDao.allFilesystemCanonicalLocationAndFileNames()
                HashMap<Pair<String, String>, Long>(entries.size * 2).apply {
                    for (e in entries) put(e.canonicalLocation to e.fileName, e.id)
                }
            } else hashMapOf()

            if (newIds.isNotEmpty()) {
                val rawNewSongs = queryMediaStoreSongs(newIds)
                // Arbiter: partition into capable/incapable. Forward sdkInt explicitly so the
                // injectable test seam propagates into the predicate.
                val (capableNew, incapableNew) = rawNewSongs.partition {
                    MediaStoreCapability.isCapable(it, sdkInt)
                }
                // Further partition capable rows into Tier 1 (direct upsert), Tier 2
                // (probe-only fidelity backfill), Tier 3 route-up (full Annalist).
                val capableTiers = partitionCapableForTier2(capableNew)
                val tier2Filled = probeOnlyIngestParallel(capableTiers.tier2Candidates)
                // Parallel-extract Tier 3 (incapable + capable-route-up) entities via Annalist.
                //
                // Pre-filter sidecar-cultured
                // rows ({dsf,dff,wv}) that already carry a LIVE SAF twin OUT of the demux below.
                // Without this, every sync re-opens an FD and parses the DSDIFF/DSF container
                // header for the entire DSD collection, then the Arbiter exemption (loop below)
                // discards every result — the dominant per-sync cost, paid on every sync because
                // these MS ids never enter cachedIds (the exemption skips their upsert) and so are
                // perpetually re-surfaced in newIds. Keyed on the SAME live [fsRowMap] the exemption
                // consults (rebuilt every sync above), so the verdict matches and self-healing holds:
                // no SAF twin ⇒ fsRowMap miss ⇒ row falls through to normal SOURCE_MEDIASTORE ingest
                // (cold-start, grant-revoked, DSD-without-grant all ingest correctly). The post-build
                // exemption at the Arbiter loop is RETAINED as defence-in-depth (catches a concurrent
                // SAF upsert landing between fsRowMap build and the loop). This SPARED-seed pre-filter
                // (isSparedSidecarSeed, a demux skip) applies HERE ONLY (newIds).
                //
                // The changedIds path has a different mechanism: this pre-filter is an
                // unconditional demux skip; the changedIds exemption fires ONLY on an actual
                // collision with a cached authoritative FS/SAF twin. The invariant this comment
                // protects — "the legitimate pre-grant transient MS ingest must not be suppressed"
                // — still holds: in that transient no cached twin exists, so the changed-path
                // collision check finds nothing and the row upserts normally, unsuppressed.
                val arbitratedNew = buildSeedEntitiesParallel(
                    (incapableNew + capableTiers.tier3RouteUp).filter { entity ->
                        !isSparedSidecarSeed(entity, fsRowMap.keys)
                    }
                )
                // Cross-source merge: for each new MS row, check if a FS row already exists at
                // the same (folderPath, fileName). Routing depends on witness-quality class:
                //   - Mainstream rows (mp3/mp4/flac/...): MS authority on collision — migrate FS→MS atomically.
                //   - Sidecar-cultured rows ({dsf, dff, wv}): SAF authority when a FS
                //     twin exists — MS candidate is dropped via [applySidecarCulturedArbiterExemption].
                //     This closes the MS↔SAF churn loop that would otherwise re-flip every sync
                //     (MediaStore keeps re-surfacing deleted MS ids as
                //     "new"; without the exemption, Arbiter migrates FS→MS here and SAF Phase 2's
                //     dedup gate flips it back, perpetually).
                val toUpsertNew = mutableListOf<SongEntity>()
                // Tier 1 direct + Tier 2 fidelity-filled + Tier 3 arbitrated.
                for (entity in capableTiers.tier1Direct + tier2Filled + arbitratedNew) {
                    // MS-leg filter site: drop
                    // out-of-scope MS rows at the Arbiter loop entry — they never
                    // enter Tier 1/2/3 partitioning, the migrate path, or the upsert.
                    // Predicate ordering: scope-filter FIRST, then sidecar exemption.
                    if (!isWithinGrantedScope(entity.canonicalLocation, currentScopePrefixes)) {
                        continue
                    }
                    // Lookup by canonicalLocation.
                    // O(1) map lookup via hoisted
                    // fsRowMap replaces per-row DAO round-trip. Map built once above this loop.
                    val fsRowId = fsRowMap[entity.canonicalLocation to entity.fileName]
                    if (applySidecarCulturedArbiterExemption(fsRowId, entity)) {
                        // SAF row covers this sidecar-cultured file; MS does not
                        // re-enter the cache. Pre-existing cached MS rows are cleared in the
                        // same-call Phase 2 via applySidecarCulturedDedupGate.
                        Log.i(TAG, "Arbiter: skipped sidecar-cultured ${entity.fileName} (SAF twin authoritative)")
                        continue
                    }
                    if (fsRowId != null) {
                        // MS-leg filter site:
                        // even when an in-scope MS row has a same-key FS twin to
                        // migrate, suppress the migrate when the new MS canonical
                        // location is out of scope. (Unreachable under the first filter's
                        // continue above when it is in-scope-and-same-key; the
                        // explicit gate here is defence-in-depth — keeps the
                        // migrate seam honest if the first predicate is ever
                        // narrowed without touching this branch.)
                        if (!isWithinGrantedScope(entity.canonicalLocation, currentScopePrefixes)) {
                            continue
                        }
                        // Delete FS row + upsert MS row atomically (closes concurrent-sync race window).
                        songDao.migrateFsRowToMediaStore(fsRowId, entity)
                        // Re-arm seam (consolidated — see
                        // nudgeEnrichmentAdmissionWatermarks' own KDoc) — the
                        // migrated row may have just grown a fresh admission
                        // candidate; fired once, after the MS-diff block.
                        admissionCandidatesMayHaveChanged = true
                        // Art-file delete outside the transaction — file I/O cannot participate.
                        deleteArtFiles(setOf(fsRowId))
                        Log.i(TAG, "Arbiter: migrated FS→MS for ${entity.fileName}")
                    } else {
                        toUpsertNew += entity
                    }
                }
                if (toUpsertNew.isNotEmpty()) {
                    songDao.upsert(toUpsertNew)
                    // Re-arm seam (consolidated — see
                    // nudgeEnrichmentAdmissionWatermarks' own KDoc) — a
                    // genuinely non-empty insert may have just grown a fresh
                    // admission candidate for either enrichment pipeline.
                    admissionCandidatesMayHaveChanged = true
                }
                Log.i(TAG, "Synced: ${rawNewSongs.size} new tracks (${incapableNew.size} arbitrated)")
            }

            if (changedIds.isNotEmpty()) {
                // A changed file re-enters the loudness scan. Its failure rows
                // are deleted BEFORE any upsert below, so a crash between the two leaves the old dateModified cached and
                // the next sync detects the change again. A prior dateModified of 0 (the niche sentinel's restore) is
                // not a change.
                readmitChangedSongs(mediaStoreChangedIdsToReadmit(changedIds, cachedIdMap))
                // Cross-source collision handling is present here: a changedId can collide with a
                // different-id row under MediaStore _ID reuse. The OS
                // recycles a freed _ID onto a DIFFERENT file whose (canonicalLocation, fileName) a
                // different-id row already holds. The changedIds upsert call then throws
                // SQLiteConstraintException BEFORE the SAF-phase Phase 2 (applySidecarCulturedDedupGate) can run —
                // Phase 2 cannot pre-empt a same-sync upsert collision. The per-entity repossession below
                // handles it.
                //
                // This differs from the newIds-only pre-filter (see applySidecarCultured*
                // block): repossession suppresses ONLY on an actual collision with a cached
                // authoritative FS/SAF sidecar twin (SAF wins). The legitimate no-collision
                // pre-grant transient (MS ingest correct, must not be suppressed) is untouched —
                // findAnyRowHoldingCanonicalKey returns null there, so the row upserts normally.
                //
                // The cursor rebuild
                // knows no codec, so a changed row keeps the codec stored on it (from the same
                // read that found it changed), but only when the stored row's fileName AND
                // mimeType equal the rebuilt row's: under MediaStore _ID reuse (above) the _ID can
                // name another file, and a codec carried across files would outrank that file's
                // MIME in the class. A row whose name or MIME differs lands with no codec. The
                // Tier-2 probe and the arbiter cascade over the carried codec (`?: entity.codec`).
                // A Tier-1 row lands with its sentinel cleared (the cursor sets none), so the next
                // tag-enrichment pass re-reads it: a reader that names a codec (MP4, Ogg Vorbis,
                // Ogg-FLAC, WAV, AIFF, the FFmpeg open for .wma/.mka/.webm, or the FFmpeg open
                // for a WAV/MP4 read) overwrites the
                // carried one; one that names none leaves it by the cascade.
                val storedRowById = cachedMediaStoreRows
                    .filter { it.codec != null }
                    .associateBy { it.id }
                val rawChangedSongs = queryMediaStoreSongs(changedIds).map { entity ->
                    val stored = storedRowById[entity.id]
                    if (stored != null && stored.fileName == entity.fileName && stored.mimeType == entity.mimeType) {
                        entity.copy(codec = stored.codec)
                    } else {
                        entity
                    }
                }
                val (capableChanged, incapableChanged) = rawChangedSongs.partition {
                    MediaStoreCapability.isCapable(it, sdkInt)
                }
                val capableChangedTiers = partitionCapableForTier2(capableChanged)
                val tier2ChangedFilled = probeOnlyIngestParallel(capableChangedTiers.tier2Candidates)
                val arbitratedChanged = buildSeedEntitiesParallel(
                    incapableChanged + capableChangedTiers.tier3RouteUp
                )
                // MS-leg filter site (assembly seam).
                // Filter the assembled changed list BEFORE the empty-guard at the upsert
                // call below — replace the val with a scope-filtered version. Heals
                // previously-leaked rows whose canonicalLocation now falls outside any
                // grant (e.g. user revoked /Download grant; a row whose DATE_MODIFIED
                // bumped this cycle would otherwise be re-upserted under the wider
                // older contract).
                val toUpsertChanged = (capableChangedTiers.tier1Direct +
                    tier2ChangedFilled +
                    arbitratedChanged).filter {
                    isWithinGrantedScope(it.canonicalLocation, currentScopePrefixes)
                }
                // Before upserting, repossess any (canonicalLocation, fileName)
                // key currently held by a DIFFERENT-id row. This is the changed-path collision that
                // crashes on MediaStore _ID reuse — a cached _ID silently repointed onto a file
                // another row already holds (SQLiteConstraintException at the upsert). The newIds
                // path (migrateFsRowToMediaStore) and the SAF guard already
                // repossess; the changed path must too.
                //
                // NOTE (not handled): a true intra-batch SWAP — two DIFFERENT changed
                // ids each re-deriving onto the OTHER's currently-held key within ONE sync — is
                // the rare rename-swap case (needs cycle-resolution) and is NOT
                // solved here. What IS solved by seenInBatch below: two DIFFERENT changed ids
                // converging on the SAME free key that no persisted row holds yet (two MediaStore
                // rows for one file, or an NFC-path collision) — both would otherwise pass the
                // per-entity findAnyRowHoldingCanonicalKey check with holder==null (nothing
                // persisted holds the key while the first's upsert is only deferred, not yet
                // written) and both land in plainUpsertChanged, so the final batch upsert throws
                // SQLiteConstraintException. This mirrors the SAF leg's intra-batch dedup
                // guard (the `seenInBatch` set in the newIds SAF-ingest `toUpsert` filter).
                val seenInBatch = HashSet<Pair<String, String>>()
                val plainUpsertChanged = mutableListOf<SongEntity>()
                val repossessedChangedArtIds = mutableSetOf<Long>()
                for (changedEntity in toUpsertChanged) {
                    val key = changedEntity.canonicalLocation to changedEntity.fileName
                    if (!seenInBatch.add(key)) {
                        // Intra-batch duplicate: an earlier changedEntity this cycle already
                        // claimed this (canonicalLocation, fileName) key — via plain upsert OR
                        // repossession. First-writer-wins (matches SAF seenInBatch policy); a
                        // single row per file is scripture, so one entity must lose, and dropping
                        // the later duplicate is the crash-safe resolution. Do NOT upsert, do NOT
                        // repossess.
                        Log.w(
                            TAG,
                            "Dropped intra-batch duplicate changed " +
                                "row ${changedEntity.fileName} (id=${changedEntity.id}) — key " +
                                "already claimed this batch",
                        )
                        continue
                    }
                    val holder = songDao.findAnyRowHoldingCanonicalKey(
                        changedEntity.canonicalLocation, changedEntity.fileName, changedEntity.id,
                    )
                    when {
                        holder == null ->
                            // No collision — the common case, and also the legitimate pre-grant
                            // transient described in the "Reconciled with the newIds-only
                            // pre-filter invariant" comment above (no cached twin exists →
                            // nothing suppressed).
                            plainUpsertChanged += changedEntity
                        holder.sourceType == SongEntity.SOURCE_FILESYSTEM &&
                            isSidecarAuthoritative(changedEntity.fileName) ->
                            // Sidecar-authoritative filesystem/SAF twin holds the key — SAF wins
                            // (Charter sidecar-cultured authority; mirrors the newIds arbiter
                            // exemption applySidecarCulturedArbiterExemption). Drop the MS change,
                            // do NOT repossess. SOURCE-GATED: fires only for an FS loser — an
                            // MS-vs-MS DSD collision (both sourceType 0) must repossess, never go
                            // silently stale.
                            Log.i(TAG, "Dropped changed MS row ${changedEntity.fileName} — sidecar-authoritative FS twin holds the key")
                        else -> {
                            // Repossess the colliding different-id row (scoped delete dispatched by
                            // its sourceType inside repossessCanonicalKeyAndUpsert) and upsert the
                            // changed row in one transaction.
                            //
                            // This per-entity sequential DB round-trip
                            // (findAnyRowHoldingCanonicalKey then repossessCanonicalKeyAndUpsert) is
                            // an ACCEPTED tradeoff, NOT because changedIds is always small — a
                            // desktop batch re-tag (Picard/mp3tag) bumps DATE_MODIFIED across the
                            // whole library and lands the entire collection in changedIds, so this
                            // loop can run at full-library scale. It's accepted because each query
                            // is an indexed `LIMIT 1` (microsecond-class, not O(library)) and
                            // sync() runs off-main under WorkManager — a bounded per-row latency
                            // cost, not an ANR risk. Not a correctness issue. Possible optimization:
                            // hoist a source-agnostic collision map ahead of this
                            // loop, mirroring the newIds leg's fsRowMap, to collapse the per-row
                            // round-trip into one O(1) lookup against a pre-built map.
                            songDao.repossessCanonicalKeyAndUpsert(holder.id, holder.sourceType, changedEntity)
                            repossessedChangedArtIds += holder.id
                            // Re-arm seam (consolidated — see
                            // nudgeEnrichmentAdmissionWatermarks' own KDoc) —
                            // the repossessed row's changed tags may have just
                            // grown a fresh admission candidate.
                            admissionCandidatesMayHaveChanged = true
                        }
                    }
                }
                if (plainUpsertChanged.isNotEmpty()) {
                    songDao.upsert(plainUpsertChanged)
                    // Re-arm seam (consolidated — see
                    // nudgeEnrichmentAdmissionWatermarks' own KDoc). A changed
                    // row's tags may have just BECOME usable admission-
                    // candidate keys (e.g. a blank artist/title tag freshly
                    // filled) — a candidate row a scanner's own watermark
                    // could have gone stale for.
                    admissionCandidatesMayHaveChanged = true
                }
                // Art-file cleanup for repossessed losers — OUTSIDE any transaction (file I/O
                // cannot join a SQLite transaction), mirroring the newIds migrate path's
                // deleteArtFiles(setOf(fsRowId)). Self-healing via resolveArt if it throws.
                // NOTE: "self-healing" here is ART-ONLY. The loser's
                // song_split_override (genuine user data — the split decision)
                // is NOT self-healing; repossessCanonicalKeyAndUpsert transfers it to the
                // winner id INSIDE its own @Transaction, before this art cleanup ever runs.
                if (repossessedChangedArtIds.isNotEmpty()) deleteArtFiles(repossessedChangedArtIds)
                Log.i(TAG, "Synced: ${rawChangedSongs.size} changed tracks (${incapableChanged.size} arbitrated)")
            }

            if (deletedIds.isNotEmpty()) {
                // An id here MAY have already been repossessed+
                // deleted by the changedIds leg above (under MediaStore _ID reuse). Safe
                // ONLY because deleteMediaStoreSongsByIds and deleteArtFiles are both idempotent
                // on an already-absent row; a future non-idempotent refactor of either would
                // reintroduce a crash here.
                deletedIds.toList().chunked(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS).forEach { chunk ->
                    songDao.deleteMediaStoreSongsByIds(chunk)
                }
                deleteArtFiles(deletedIds)
                Log.i(TAG, "Synced: ${deletedIds.size} removed tracks")
            }

            // First launch: cache is empty, seed everything
            if (cachedIds.isEmpty() && mediaStoreIds.isNotEmpty()) {
                Log.i(TAG, "First sync: seeded ${mediaStoreIds.size} tracks")
            }

            // Persist version map AFTER successful diff.
            // Conditional write: only if version map actually changed.
            // msHealth.lastSeenMap is the value read inside mediaStoreHealth(); using it
            // here eliminates the second DataStore read and the TOCTOU window between the
            // two reads.
            if (msHealth.currentVersionMap != msHealth.lastSeenMap) {
                runCatching {
                    librarySyncRuntimeStore?.setLastSeenMediaStoreVersionMap(msHealth.currentVersionMap)
                }.onFailure {
                    if (it is CancellationException) throw it
                    Log.w(TAG, "Failed to persist version map; will retry next sync: ${it.message}")
                }
            }
        } else {
            Log.w(TAG, "ms-phase-skipped: ${msHealth.reason}. " +
                "ms_size=${mediaStoreIds.size} cache_size=${cachedIds.size} " +
                "ipc_failed=$msQueryIpcFailed " +
                "device=${Build.MANUFACTURER}/${Build.MODEL}/${Build.VERSION.SDK_INT} " +
                "fingerprint=${Build.FINGERPRINT}")
            // Pure deferral. Do NOT persist version on unhealthy — preserves the mismatch
            // signal so subsequent observer-driven sync after recovery reconverges
            // (gap-finder N5: persist-after-diff prevents process-death-poison-pill).
        }

        } finally {
            // Re-arm seam — ONE consolidated fire for the whole MS-diff
            // block above (nudgeEnrichmentAdmissionWatermarks' own KDoc lists the
            // write sites that can flip this flag), exception-safe: fires
            // even when a later statement in the block throws after an earlier
            // write already flipped the flag. Does not swallow the throw.
            if (admissionCandidatesMayHaveChanged) {
                nudgeEnrichmentAdmissionWatermarks()
            }
        }

        // ===== Existing sync tail — runs UNCONDITIONALLY (rev3.1 invariant). =====
        // Flip the scan-completed flag so LibraryScreen's empty state can
        // switch from the welcome/permission prompt to "The Archives are empty".
        _syncCompletedAtLeastOnce.value = true

        // Phase 2: filesystem scan for niche formats not indexed by MediaStore.
        // Scoped to directories already containing indexed music (bounds the walk).
        syncFilesystem()
        // reapOrphanArt and sweepDeadArt
        // both need the raw `cacheDir/art` file listing; a single shared File.listFiles()
        // scan here feeds both, rather than each re-globbing the directory back-to-back
        // inside the same rescanMutex window.
        val artDirListing: Array<File>? = File(context!!.cacheDir, "art")
            .takeIf { it.isDirectory }
            ?.listFiles()
        reapOrphanArt(artDirListing)
        // Liveness sweep runs adjacent to the reaper, same once-per-sync() cadence, inside
        // the same rescanMutex window (serialized with the reaper and with syncFilesystem's
        // writes — see sweepDeadArt KDoc).
        sweepDeadArt(artDirListing)

        // Increment generation AFTER syncFilesystem, so a consumer of the
        // generation flow cannot observe the new generation while SAF rows are
        // still being walked/upserted.
        _scanGeneration.update { it + 1 }

        // Reset sidecar finder cache after scan completes. Folder contents may change
        // between scans; the cache must not survive to the next sync(). Runs unconditionally —
        // clearCache() is a no-op on an already-empty map (stable library case).
        folderArtFinder.clearCache()
        // Clear FolderCueFinder cache and
        // grant snapshot adjacent to the art-finder cache clear so the next scan reflects
        // any sidecar-CUE additions and any grant changes.
        folderCueFinder?.clearCache()
        grantSnapshot = null

        // Notify SanctumWriter of scan completion.
        // Runs AFTER all library mutations are committed; the hook lands three
        // axis='library_scan_*' rows on the sanctum_events spine (total /
        // lossless-ratio / dsd-ratio basis points). No-op when sanctumScanHook
        // is null (tests / pre-bind paths).
        sanctumScanHook?.invoke()

        } finally {
            exitScan()
        }
        } // close rescanMutex.withLock
    }

    /**
     * Wraps `sync() + resolveArt() + fireEnrichmentIfCandidates()` as a single scan window so
     * the cog stays visible across all three passes. Used by boot and ContentObserver paths.
     * Note: `sync()` itself also calls `enterScan()` — the counter survives nesting
     * (depth becomes 2 then 1 then 0).
     *
     * **Enrichment composition:** [enrichTagsParallel] runs SERIALLY after
     * [resolveArt] completes, dispatched via the [fireEnrichmentIfCandidates] canonical
     * trigger (shared with [fullRescan]) — not interleaved. This preserves [resolveArt]'s
     * timing contract.
     *
     * **Scope bifurcation:** Tier 2/3
     * rows persist the five wider tag axes inline at sync time via
     * [MediaAnnalist.buildEntity] / [MediaAnnalist.arbitrateMsSeed] and set
     * `lastEnrichedDateModified = dateModified` — the [SongDao.tagEnrichmentCandidates]
     * predicate short-circuits them, so they never reach [enrichTagsParallel] (except a
     * folder-walk row [MediaAnnalist.wouldAskFfmpeg] leaves unstamped, which the pass reads once and stamps). The
     * sibling-pass remains live for Tier 1 capable rows (which never reach
     * [MediaAnnalist.buildEntity]) and schema-upgrade backfill. The Tier 1 second
     * file-open per row is the acknowledged cost of favoring UX over architectural
     * purity; Tier 2/3 rows pay zero second-open.
     *
     * **isScanning window:** the enrichment pass stays inside the existing
     * `enterScan`/`exitScan` nesting so the "library is syncing" cog remains visible
     * during the post-sync tag walk. The walk's duration varies with cohort —
     * phone+SD libraries (Tier 1 dominant) pay the most, USB-hub libraries (Tier 3
     * dominant) only seconds of residual Tier-1 work.
     */
    suspend fun syncAndResolveArt() {
        try {
            enterScan()
            sync()
            resolveArt()
            fireEnrichmentIfCandidates()
        } finally {
            exitScan()
        }
    }

    /**
     * Schema-version sentinel — one-shot pass on first launch after the niche-tag schema upgrade.
     * Forces re-extraction of pre-existing niche fallback rows by zeroing their
     * dateModified, so the next sync's mtime-cache miss puts them in changedIds.
     *
     * Synchronous prerequisite: MUST complete before syncFilesystem() — otherwise a sync
     * invocation could race the zeroing pass and miss freshly-zeroed rows.
     *
     * Concurrent-caller safety (feedback_claves_before_committing): @Volatile + Mutex +
     * double-check pattern. First caller does the work; subsequent calls past completion
     * pay only a @Volatile read (~ns).
     */
    internal suspend fun runNicheTagSchemaSentinel() = withContext(Dispatchers.IO) {
        if (sentinelComplete) return@withContext
        sentinelMutex.withLock {
            if (sentinelComplete) return@withLock
            val current = upgradeStateStore.nicheTagSchemaVersion()
            if (current >= 1) { sentinelComplete = true; return@withLock }

            val candidates: List<com.voxmachinaaudio.player.data.db.FallbackCandidateRow> =
                songDao.fallbackCandidates()

            // Niche fallback-row signature: title equals filename-stem.
            // Kotlin filter — SQLite RTRIM character-class trim is unsuitable here.
            val matchingIds: List<Long> = candidates.filter { row ->
                row.title == File(row.fileName).nameWithoutExtension
            }.map { it.songId }

            if (matchingIds.isNotEmpty()) {
                matchingIds.chunked(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS).forEach { chunk ->
                    songDao.zeroDateModifiedByIds(chunk)
                }
            }

            upgradeStateStore.setNicheTagSchemaVersion(1)
            sentinelComplete = true
        }
    }

    /**
     * True when the device reports low-RAM via [ActivityManager.isLowRamDevice].
     * Evaluated once at first use (lazy); stable across the process lifetime.
     * Used to select a reduced [Semaphore] cap for both the MS-phase Annalist fan-out
     * ([buildSeedEntitiesParallel]) and the parallel art resolution ([resolveArt]),
     * bounding peak memory pressure on constrained devices.
     *
     * [isLowRamDeviceOverride] short-circuits the [ActivityManager] query in unit tests.
     */
    private val isLowRamDevice: Boolean by lazy {
        isLowRamDeviceOverride
            ?: (context?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager)
                ?.isLowRamDevice
            ?: false
    }

    /**
     * Shared concurrency cap for MS-leg native-demux paths: Tier 2 probe-only ingest
     * (capable rows missing fidelity), Tier 3 Annalist seed extraction
     * ([buildSeedEntitiesParallel]). One semaphore bounds cross-phase stacking within
     * the MS leg — under load we don't want 4 parallel native-demux calls per phase
     * × N phases concurrent.
     *
     * The SAF leg fan-out uses per-[RootKey]
     * semaphores at `LSM:~4709` — see the per-root fan-out KDoc there. This singleton
     * governs MS leg only.
     *
     * Cap selection: 2 on low-RAM / ≤3 GB devices,
     * 4 elsewhere. [computeIngestCap] consults [ActivityManager.MemoryInfo.totalMem]
     * when available; the [isLowRamDevice] check is the authoritative override.
     */
    private val ingestSemaphore: Semaphore by lazy { Semaphore(computeIngestCap(context)) }

    private fun computeIngestCap(ctx: Context?): Int {
        if (isLowRamDevice) return 2
        val activityManager = ctx?.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        if (activityManager != null) {
            val memInfo = ActivityManager.MemoryInfo()
            runCatching { activityManager.getMemoryInfo(memInfo) }
            val totalBytes = memInfo.totalMem
            // ≤3 GB devices route to the conservative cap to bound peak memory pressure.
            if (totalBytes in 1L..(3L * 1024L * 1024L * 1024L)) return 2
        }
        return 4
    }

    /**
     * Tier 2 probe-only ingest. Capable MS rows that are nevertheless missing fidelity
     * fields (bitDepth/sampleRate null/zero) get a single native-demux probe which fills
     * the deficient fields IN PLACE. Tags from the MS seed are preserved — only fidelity
     * is overwritten. On probe failure the row is returned untouched.
     *
     * Cooperative-cancellation: the body checks [coroutineContext.ensureActive] at entry.
     * Concurrency: bounded by [ingestSemaphore] so this fan-out shares its cap with the
     * Tier 3 Annalist path (avoid stacking).
     *
     * **`lastEnrichedDateModified` is deliberately NOT stamped on the returned entity
     * (Charter §I.1 Build for truth, not for surrogate).** Probe-only ingest fills FIDELITY ONLY — `bitDepth`,
     * `sampleRate`, `containerFormat` and `codec`. Tag axes (`albumArtist`, `genre`, `composer`,
     * `compilation`, `bpm`, `initialKey`) remain MS-seeded from the ingest step; this
     * function does not touch them.
     *
     * Sentinel-NULL preservation is load-bearing: [SongDao.tagEnrichmentCandidates]'s
     * first AND-conjunct at `SongDao.kt:1707` requires
     * `lastEnrichedDateModified IS NULL OR lastEnrichedDateModified != dateModified`
     * for a row to enter the sibling-pass enrichment queue. Stamping
     * `lastEnrichedDateModified = entity.dateModified` here would freeze the tag axes
     * permanently null for all Tier 2 probe-only rows — they would never re-enter the
     * tag enrichment pass and would never receive extractor-witnessed tag
     * values.
     */
    private suspend fun probeOnlyIngest(entity: SongEntity): SongEntity {
        coroutineContext.ensureActive()
        val probe = sourceFidelityProbe ?: return entity
        val result = ingestSemaphore.withPermit {
            try {
                probe.probe(Uri.parse(entity.uri), entity.mimeType)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "tier2-probe-failed: ${entity.fileName}", e)
                null
            }
        }
        return if (result == null) entity else entity.copy(
            bitDepth = result.bitDepth ?: entity.bitDepth,
            sampleRate = result.sampleRateHz.takeIf { it > 0 } ?: entity.sampleRate,
            // FFmpeg/FLAC-witnessed containerFormat wins
            // over the Tier 1 extension-derived seed; absence falls back to that seed.
            containerFormat = result.containerFormat ?: entity.containerFormat,
            // The FFmpeg decoder's name, when the probe gave one;
            // absence keeps the row's codec (a changed row carries its stored one).
            codec = result.codecName ?: entity.codec,
        )
    }

    /**
     * Partitions a capable-MS-row cohort into (tier2Candidates, tier1Direct, tier3Routeup).
     * - Tier 2: SDK ≤ 30, non-DSD, non-blank fileName/mimeType, fidelity fields deficient
     *   (bitDepth null/0 OR sampleRate null/0), and not a .dsf/.dff extension.
     * - Tier 3 route-up (conservative superset): rows with blank fileName/mimeType or
     *   .dsf/.dff extension are sent to the full Annalist instead of a quick probe — those
     *   formats need DSD container parsing which the probe cannot supply.
     * - Tier 1 direct: everything else (already complete fidelity, or SDK ≥ 31).
     *
     * **Canonical tier vocabulary:**
     *
     * The canonical code vocabulary is the four-name mapping below:
     *
     * | Code field | Canonical name |
     * |---|---|
     * | `tier1Direct` | **Tier 1 capable-bypass** — zero per-row Annalist work; MS fields complete + fidelity complete |
     * | `tier2Candidates` | **Tier 2 probe-only fidelity-fill** — API ≤ 30, capable rows with deficient fidelity; native probe only, tags remain MS-seeded |
     * | `tier3RouteUp` | **Tier 3 capable-route-up** — DSD ext or blank metadata; full Annalist required |
     * | `incapable` (partitioned upstream at LSM:1759-1761) | **Tier 3 incapable** — full Annalist required |
     *
     * Tier 1 performs zero Annalist work.
     */
    private data class CapableTierPartition(
        val tier1Direct: List<SongEntity>,
        val tier2Candidates: List<SongEntity>,
        val tier3RouteUp: List<SongEntity>,
    )

    private fun partitionCapableForTier2(capable: List<SongEntity>): CapableTierPartition {
        val direct = mutableListOf<SongEntity>()
        val tier2 = mutableListOf<SongEntity>()
        val routeUp = mutableListOf<SongEntity>()
        for (entity in capable) {
            val mt = entity.mimeType
            val fn = entity.fileName
            val mtBlank = mt.isNullOrBlank()
            val fnBlank = fn.isBlank()
            val isDsfExt = fn.endsWith(".dsf", ignoreCase = true)
            val isDffExt = fn.endsWith(".dff", ignoreCase = true)
            // WavPack (.wv) is routed to Tier 3 (Annalist) alongside .dsf/.dff.
            // MediaStore cannot determine whether a .wv file contains PCM or DSD audio;
            // it always reports a non-DSD MIME (audio/x-wavpack). Tier 1 direct persists
            // compressionType=null, so isDsd=false for WavPack-DSD rows — asymmetric with
            // the Annalist path (WavpackExtractor sets compressionType="WVDSD"). Routing
            // all .wv to Tier 3 means WavpackExtractor decides: it sets "WVDSD" for DSD
            // content and leaves compressionType null for PCM — both tiers now agree.
            // .wv is already SIDECAR_AUTHORITATIVE_EXTENSIONS; the Arbiter exemption at
            // applySidecarCulturedArbiterExemption continues to apply to SAF-twin rows.
            val isWvExt = fn.endsWith(".wv", ignoreCase = true)
            // Conservative-superset route-up: blank metadata or DSD-capable ext → Tier 3.
            if (fnBlank || mtBlank || isDsfExt || isDffExt || isWvExt) {
                routeUp += entity
                continue
            }
            val isDsdMime = mt!!.lowercase() in SongEntity.DSD_MIME_TYPES
            val deficientFidelity =
                (entity.bitDepth == null || entity.bitDepth == 0) ||
                (entity.sampleRate == null || entity.sampleRate == 0)
            val tier2Eligible = sdkInt <= 30 && !isDsdMime && deficientFidelity
            if (tier2Eligible) tier2 += entity else direct += entity
        }
        return CapableTierPartition(direct, tier2, routeUp)
    }

    /**
     * Parallel Tier 2 probe-only ingest fan-out, mirrors [buildSeedEntitiesParallel] shape.
     */
    private suspend fun probeOnlyIngestParallel(entities: List<SongEntity>): List<SongEntity> {
        if (entities.isEmpty()) return emptyList()
        return supervisorScope {
            entities.map { entity ->
                async {
                    try {
                        probeOnlyIngest(entity)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Log.w(TAG, "tier2-probe-async-failed: ${entity.fileName}", e); entity
                    }
                }
            }.awaitAll()
        }
    }

    /**
     * Parallel Annalist fan-out for the MediaStore incapable-row cohort.
     *
     * Shape mirrors [buildEntitiesParallel] (supervisorScope, typed-catch ladder,
     * CancellationException re-throw first, Error propagation uncaught).
     *
     * Concurrency cap:
     *  - [Semaphore](4) on standard devices.
     *  - [Semaphore](2) on [isLowRamDevice] devices to bound peak memory pressure
     *    (each Annalist coroutine may hold an APIC read buffer up to 16 MB).
     *
     * [entities] MUST be pre-filtered to incapable rows only — callers partition via
     * [MediaStoreCapability.isCapable] before reaching this helper.
     */
    private suspend fun buildSeedEntitiesParallel(entities: List<SongEntity>): List<SongEntity> {
        if (entities.isEmpty()) return emptyList()
        // Single shared cap via [ingestSemaphore].
        return supervisorScope {
            entities.map { entity ->
                async {
                    try {
                        ingestSemaphore.withPermit {
                            mediaAnnalist.buildFromMediaStoreSeed(entity)
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: java.io.IOException) {
                        Log.w(TAG, "annalist-seed-failed (io): ${entity.fileName}", e); entity
                    } catch (e: IllegalStateException) {
                        Log.w(TAG, "annalist-seed-failed (state): ${entity.fileName}", e); entity
                    } catch (e: IllegalArgumentException) {
                        Log.w(TAG, "annalist-seed-failed (arg): ${entity.fileName}", e); entity
                    } catch (e: Exception) {
                        Log.w(TAG, "annalist-seed-failed (other): ${entity.fileName}", e); entity
                    }
                }
            }.awaitAll()
        }
    }


    /**
     * Parallel tag-enrichment pass.
     *
     * For each [candidate] row (queried via [SongDao.tagEnrichmentCandidates]):
     *  1. Opens the file via [MediaAnnalist.extractTagsOnly] — the in-house readers with a
     *     null [SourceFidelityProbe] (no FFmpeg fidelity/APIC read), which also yield the
     *     codec where a reader knows it. For `.wma`, `.mka` and `.webm` only (no in-house
     *     reader) it opens the file once through FFmpeg for the codec name alone;
     *     the native library is loaded once, serially,
     *     before the fan-out. For a `.wav` whose reader named no codec or `pcm_s16le`, and an
     *     `.m4a`/`.mp4` whose reader named none, it takes the same open
     *     ([MediaAnnalist.extractTagsOnly] says what is kept); a `.wav`, `.m4a` or
     *     `.mp4` candidate also triggers the serial load.
     *  2. Writes every tag axis, the codec (cascaded: `result.codec ?: candidate.codec`) and
     *     `lastEnrichedDateModified` via [SongDao.batchUpdateTagEnrichment] in sub-batches of
     *     [TAG_BATCH_SIZE]. When `TagWitnessResult.tagsRead` is false it writes only the
     *     codec and the sentinel; every tag axis stays as stored.
     *     Two write disciplines apply:
     *     — `albumArtist` + `genre`: WHOLESALE-WRITE (`result.X` directly, no fallback).
     *       These axes carry decoder-boundary censoring sentinels — `WatermarkSentinels.
     *       {albumArtist,genre}OrNull` and (for albumArtist) `PlaceholderSentinels.
     *       albumArtistOrNull` — whose null returns are CENSORING acts, not silences.
     *       Cascading would silently restore MS-seeded watermarks/placeholders.
     *     — `composer`, `compilation`, `bpm`, `initialKey`: CASCADE
     *       (`result.X ?: candidate.X`). No decoder-boundary censoring sentinel covers
     *       these four axes (per `PlaceholderSentinels` KDoc: "Composer / conductor /
     *       sort-keys / replaygain sentinels remain unfiled — surface at need").
     *       Extractor null on these axes genuinely means "nothing to say";
     *       honor-or-fallthrough preserves any prior MS-seeded value.
     *
     * **Concurrency contract:** runs SERIALLY after [resolveArt] completes.
     * Uses the same [ingestSemaphore] cap (4 standard / 2 low-RAM) shared with Tier 2
     * probe-only ingest, Tier 3 Annalist seed extraction, and art resolution. Contention
     * is lower here because the pass runs post-[resolveArt] with an idle semaphore.
     *
     * **Structured concurrency shape mirrors [buildSeedEntitiesParallel]:**
     * supervisorScope + async per row + typed-catch ladder with CancellationException
     * re-throw first. Failed rows are silently skipped (not retried); they re-enter the
     * candidate set on the next sync if `lastEnrichedDateModified` was not written.
     *
     * **Idempotency:** the `@Transaction` write in [SongDao.batchUpdateTagEnrichment]
     * ensures all six tag axes and `lastEnrichedDateModified` land atomically.
     * A crash after the write excludes the row from the next candidate set; a crash
     * before leaves it eligible for re-extraction on the next sync.
     */
    internal suspend fun enrichTagsParallel(
        candidates: List<SongDao.TagEnrichmentCandidate>,
    ) = withContext(Dispatchers.IO) {
        if (candidates.isEmpty()) return@withContext

        _tagScanProgress.value = TagScanProgress(0, candidates.size)
        val completedCount = AtomicInteger(0)

        // Load the FFmpeg library once, serially, before the fan-out opens
        // `.wma`/`.mka`/`.webm` (and `.wav`/`.m4a`/`.mp4`) files through it in parallel.
        // Called for its load side effect only; the per-file probe decides on its own.
        if (candidates.any {
                MediaAnnalist.needsFfmpegCodecWitness(it.fileName) ||
                    MediaAnnalist.wouldAskFfmpeg(it.fileName, null)
            }
        ) {
            FfmpegNativeBridge.isAvailable()
        }

        for (chunk in candidates.chunked(TAG_BATCH_SIZE)) {
            val batch: List<TagEnrichmentUpdate> = supervisorScope {
                chunk.map { candidate ->
                    async {
                        try {
                            ingestSemaphore.withPermit {
                                val uri = Uri.parse(candidate.uri)
                                val result = mediaAnnalist.extractTagsOnly(
                                    uri = uri,
                                    displayName = candidate.fileName,
                                    mimeType = candidate.mimeType ?: "",
                                )
                                TagEnrichmentUpdate(
                                    songId = candidate.id,
                                    // Two disciplines apply across these six axes:
                                    //
                                    // albumArtist + genre — WHOLESALE-WRITE. WatermarkSentinels.albumArtistOrNull /
                                    // WatermarkSentinels.genreOrNull (+ PlaceholderSentinels.albumArtistOrNull) treat
                                    // extractor-null as a censoring act at the decoder boundary (C-I8). A ?:-cascade
                                    // would silently reverse that censoring for the DJ-pool cohort on capable-bypass rows.
                                    //
                                    // composer + compilation + bpm + initialKey — Charter A1.3 ?:-cascade. No
                                    // decoder-boundary censoring sentinel exists for these axes; extractor null means
                                    // "nothing to say." Regression guard: EnrichTagsCascadeNonIdentityArmTest.
                                    albumArtist = result.albumArtist,
                                    genre = result.genre,
                                    composer = result.composer ?: candidate.composer,
                                    compilation = result.compilation ?: candidate.compilation,
                                    bpm = result.bpm ?: candidate.bpm,
                                    initialKey = result.initialKey ?: candidate.initialKey,
                                    // Wholesale-write (same discipline as albumArtist/genre above):
                                    // TagEnrichmentCandidate carries no stored discriminator columns to
                                    // cascade-fallback onto, so the extractor result writes through verbatim.
                                    albumMbid = result.albumMbid,
                                    albumMedia = result.albumMedia,
                                    albumVersion = result.albumVersion,
                                    albumCatalogNumber = result.albumCatalogNumber,
                                    // Wholesale-write (same discipline as the four discriminators above):
                                    // TagEnrichmentCandidate carries no stored carrier for these two axes
                                    // either, so the extractor result writes through verbatim.
                                    albumBarcode = result.albumBarcode,
                                    recordLabel = result.recordLabel,
                                    // Wholesale-write (same discipline as the two axes above):
                                    // TagEnrichmentCandidate carries no stored carrier for this axis either,
                                    // so the extractor result writes through verbatim.
                                    isrc = result.isrc,
                                    // Wholesale-write, same discipline as isrc above.
                                    releaseDate = result.releaseDate,
                                    style = result.style,
                                    country = result.country,
                                    producer = result.producer,
                                    engineer = result.engineer,
                                    mixer = result.mixer,
                                    // Cascade: a failed or reader-less read never erases a codec already found.
                                    codec = result.codec ?: candidate.codec,
                                    lastEnrichedDateModified = candidate.dateModified,
                                    // False: only the codec and the sentinel are written;
                                    // every tag axis stays as stored.
                                    tagsRead = result.tagsRead,
                                )
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: IOException) {
                            Log.w(TAG, "enrich-tags-failed (io): ${candidate.fileName}", e)
                            null
                        } catch (e: IllegalStateException) {
                            Log.w(TAG, "enrich-tags-failed (state): ${candidate.fileName}", e)
                            null
                        } catch (e: IllegalArgumentException) {
                            Log.w(TAG, "enrich-tags-failed (arg): ${candidate.fileName}", e)
                            null
                        } catch (e: Exception) {
                            Log.w(TAG, "enrich-tags-failed (other): ${candidate.fileName}", e)
                            null
                        }.also {
                            val done = completedCount.incrementAndGet()
                            val total = candidates.size
                            _tagScanProgress.value = TagScanProgress(done, total)
                        }
                    }
                }.awaitAll().filterNotNull()
            }
            if (batch.isNotEmpty()) {
                // The pass is where an upgraded row first stores its codec.
                val storedCodecs = chunk.associate { it.id to it.codec }
                readmitChangedSongs(
                    batch.filter { firstStoresReleasedLoudnessCodec(storedCodecs[it.songId], it.codec) }.map { it.songId },
                )
                songDao.batchUpdateTagEnrichment(batch)
            }
        }

        _tagScanProgress.value = null
        Log.i(TAG, "Tag enrichment complete: ${candidates.size} candidates processed")
    }

    /**
     * Tag-enrichment trigger surface: invokes [enrichTagsParallel] iff the
     * `tagEnrichmentCandidates` predicate admits at least one row. Called from
     * the two full-sync entry points — [syncAndResolveArt] (cold-launch +
     * ContentObserver-driven wrapper) and [fullRescan] (user-triggered Force
     * Rescan after cache wipe). Canonical call site + named-call-sites KDoc so
     * a future third entry point (manual nav refresh, scheduled worker) can
     * follow the pattern by analogy; the `FullRescanFiresEnrichmentSourceGrepTest`
     * source-grep guard enforces presence at both existing sites and ABSENCE
     * at [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]'s
     * `refreshLibrary` (ladder-floor anti-upgrade guard).
     *
     * **Same-session delivery.** After
     * [enrichTagsParallel] completes and its writes land ([SongDao.batchUpdateTagEnrichment]),
     * [recomputeAlbumIdentities] is re-invoked here. Rationale: the sole existing call site
     * ([syncFilesystem], inside [sync]) runs BEFORE this function — the freshly-enriched
     * `albumArtist` values are not yet in Room when that sweep's 100%-cohort-enrichment
     * admission gate ([SongDao.identityRecomputeCandidates]) evaluates, so a cohort recovered
     * by THIS enrichment pass would otherwise not re-key until a future sync. This second
     * call re-runs the sweep now that the enrichment write has landed, so the enriched cohort
     * passes the admission gate and re-keys in the SAME session.
     *
     * **Concurrency contract:** wrapped in [rescanMutex] — this is [recomputeAlbumIdentities]'
     * first call site OUTSIDE [sync]'s own lock. Deadlock-safe: neither [syncAndResolveArt] nor
     * [fullRescan] holds [rescanMutex] at the point each calls this function (each released it
     * when its own [sync] call returned; [fullRescan] additionally releases its own pre-clean
     * `withLock` before calling [sync]) — see the lock-ordering notes at [sync] and
     * [fullRescan]. [rescanMutex] is a plain non-reentrant `kotlinx.coroutines.sync.Mutex`, so
     * re-acquiring it here from a lock-free caller is safe, not a re-entrant no-op.
     *
     * Idempotent (same guarantee as the in-sync call): a no-op recompute (nothing admitted, or
     * admitted cohorts already converged) leaves `songs.albumId` unchanged.
     */
    private suspend fun fireEnrichmentIfCandidates() {
        val candidates = songDao.tagEnrichmentCandidates()
        if (candidates.isNotEmpty()) {
            enrichTagsParallel(candidates)
            rescanMutex.withLock {
                recomputeAlbumIdentities()
            }
        }
    }

    /**
     * Parallel-2 fan-out for niche metadata extraction (FS-phase).
     * See Performance Discipline §0/§0a:
     * - supervisorScope (NOT coroutineScope) — failure isolation is structural.
     * - [ingestSemaphore] — shared cap (4 on standard devices, 2 on isLowRamDevice or ≤3 GB RAM). Shared across Tier 2 probe-only ingest, Tier 3 Annalist seed extraction, and art resolution.
     * - per-async typed-catch ladder with CancellationException re-throw FIRST,
     *   named-Exception cases for diagnostic logging, catch-all Exception for
     *   unwhitelisted-type isolation (without the catch-all, an unwhitelisted Exception
     *   aborts awaitAll() and the whole scan).
     * - Error subclasses (OOM, StackOverflow) propagate UNCAUGHT and abort the
     *   scan cleanly rather than producing 5000 retry-and-fail entries.
     */
    // SAF-walker entities are built inline in syncFilesystem via buildEntity(scanItem).

    /**
     * Background art extraction for tracks without resolved embedded art.
     * Writes JPEGs to cacheDir/art/{id}.jpg.
     *
     * Per-row dispatch:
     *  - Row with non-null apicOffset/apicSize → RAF path: seek to apicOffset, read apicSize
     *    bytes, decode via [decodeAndDownsample]. Applies to SOURCE_FILESYSTEM rows and to
     *    arbitrated SOURCE_MEDIASTORE rows where MediaAnnalist persisted an APIC locator at
     *    ingest time (MediaStore was incapable for that row).
     *  - All other rows → existing MMR + albumArtUri path (unchanged).
     *  - After embedded/albumArtUri art returns null → folder-art sidecar fallback via
     *    [FolderArtFinder.findSidecar] (SOURCE_FS: after embedded null; SOURCE_MES: after
     *    albumArtUri null).
     *  - Phantom-URI same-cycle re-evaluation: when SOURCE_MEDIASTORE albumArtUri
     *    resolves to phantom (shouldNullifyAlbumArt = true) AND sidecar finds art, the
     *    ArtUpdate records sidecarPath as artPath AND sets nullifyAlbumArt = true.
     *    Both happen in ONE cycle — no second resolveArt pass required.
     *
     * Writes are batched: art results accumulate in memory and are committed to Room
     * in sub-batches of [ART_BATCH_SIZE] via a single @Transaction per batch.
     * This bounds [allSongs] Flow re-emissions to ceil(N / ART_BATCH_SIZE) during
     * art resolution rather than one per song.
     *
     * Crash safety: at most [ART_BATCH_SIZE] songs need re-scan on next launch
     * (those whose in-flight batch did not commit before the crash).
     *
     * Parallelism:
     * Extraction is parallelized within each [ART_BATCH_SIZE] chunk via [Semaphore].
     * Concurrency cap mirrors [buildSeedEntitiesParallel]:
     *  - [Semaphore](4) on standard devices.
     *  - [Semaphore](2) on [isLowRamDevice] devices to bound peak memory pressure.
     * [supervisorScope] isolates per-row failures; a failing row produces
     * ArtUpdate(songId, artPath = null, nullifyAlbumArt = false) so [artResolved]
     * flips to true and the row is not retried indefinitely.
     * Progress counter uses [AtomicInteger] for thread-safe increments across parallel slots;
     * emissions may arrive out of order — the UI layer should apply monotonic coercion if needed.
     */
    suspend fun resolveArt() = withContext(Dispatchers.IO) {
        val total = songDao.unresolvedArtCount()
        if (total == 0) return@withContext

        val artDir = File(context!!.cacheDir, "art")
        if (!artDir.exists()) artDir.mkdirs()

        // This seed write happens-before the first
        // parallel slot emission below. Under Kotlin coroutine structured-concurrency, async {}
        // construction happens-before slot body execution, and MutableStateFlow.value= carries
        // release semantics (AtomicRef.compareAndSet-backed). A future refactor that hoists slot
        // construction above this seed write would break the happens-before invariant.
        emitArtScanProgress(ArtScanProgress(0, total))

        val completedCount = AtomicInteger(0)

        // The work list is read in bounded pages (one statement, one window each), each page resolved
        // in its ART_BATCH_SIZE chunks and committed before the next page is read after its last id.
        forEachKeysetPage(ART_PAGE_SIZE, { it.songId }, songDao::unresolvedArtPage) { page ->
            for (chunk in page.chunked(ART_BATCH_SIZE)) {
                // Shared [ingestSemaphore].
                val batch: List<ArtUpdate> = supervisorScope {
                    chunk.map { row ->
                        async {
                            // Try-catch result captured to a local val so the post-block progress
                            // update fires for every non-cancellation completion (success path AND
                            // all named-exception catches). The previous `.also` form bound only to
                            // the last catch's expression under Kotlin's parser, leaving success and
                            // named-exception completions silently un-counted.
                            val artUpdate = try {
                                ingestSemaphore.withPermit {
                                    resolveArtForRow(row, artDir)
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: IOException) {
                                Log.w(TAG, "resolve-art-failed (io): ${row.songId}", e)
                                ArtUpdate(songId = row.songId, artPath = null, nullifyAlbumArt = false)
                            } catch (e: IllegalStateException) {
                                Log.w(TAG, "resolve-art-failed (state): ${row.songId}", e)
                                ArtUpdate(songId = row.songId, artPath = null, nullifyAlbumArt = false)
                            } catch (e: IllegalArgumentException) {
                                Log.w(TAG, "resolve-art-failed (arg): ${row.songId}", e)
                                ArtUpdate(songId = row.songId, artPath = null, nullifyAlbumArt = false)
                            } catch (e: Exception) {
                                Log.w(TAG, "resolve-art-failed (other): ${row.songId}", e)
                                ArtUpdate(songId = row.songId, artPath = null, nullifyAlbumArt = false)
                            }
                            // Progress update: atomic increment so parallel slots don't race.
                            // Stride-gated
                            // (PROGRESS_EMIT_STRIDE = 25); up to 24 consecutive completions may not
                            // emit. Emissions may also arrive out-of-order due to parallelism. The
                            // terminal null reset is always emitted unconditionally. UI layer applies
                            // coercion if needed.
                            val done = completedCount.incrementAndGet()
                            if (done % PROGRESS_EMIT_STRIDE == 0 || done == total) {
                                emitArtScanProgress(ArtScanProgress(done.coerceAtMost(total), total))
                            }
                            artUpdate
                        }
                    }.awaitAll()
                }
                songDao.batchUpdateArt(batch)
            }
        }

        emitArtScanProgress(null)
        Log.i(TAG, "Art resolution complete: ${completedCount.get()} tracks scanned")
    }

    /**
     * Resolves art for a single [UnresolvedArtWithApic] row.
     *
     * Extracted from the [resolveArt] loop body so the parallel fan-out in [resolveArt]
     * can delegate per-row work without capturing mutable loop state.
     *
     * Decision tree (three arms):
     *  1. APIC locator present → RAF path → sidecar fallback on RAF null.
     *  2. No APIC locator → typed complement walk runs UNCONDITIONALLY, for every
     *     sourceType ([MediaAnnalist.extractPictureLocators]) — NOT gated to Tier-1
     *     MediaStore rows (a
     *     SOURCE_FILESYSTEM row can ALSO reach this branch with `apicOffset=null`
     *     post-decoder-change — the decoders now refuse a type-4 as front — and
     *     gating the typed walk to MediaStore-only would let such an FS row fall
     *     straight to MMR, which is type-blind and would bake the back as the front:
     *     the very fault this walk exists to prevent. Unconditional,
     *     the typed walk rediscovers `backPresent=true` and nullifies instead):
     *     typed-front find + bake → RAF-style write with persisted offsets;
     *     bake failure or back-only → nullify (never MMR); extraction
     *     throw/null → falls to arm 3.
     *  3. Typed complement found nothing typed at all (locators null, or a typed
     *     front was found but bake failed with no back present) → MMR path →
     *     albumArtUri probe → phantom-URI nullification with same-cycle sidecar;
     *     sidecar fallback if no URI.
     *
     * Returns an [ArtUpdate] for every input row. A row whose extraction fails returns
     * ArtUpdate(songId, artPath = null, nullifyAlbumArt = false) — [artResolved] flips to
     * true and the row is not retried indefinitely;
     * the typed complement's clean-null settle (arm 2 falling to arm 3, or arm 3 itself
     * finding nothing) settles the same way.
     *
     * Callers MUST wrap in the typed catch ladder (see [resolveArt]) — this function does
     * not catch its own exceptions at the top level, with ONE exception: the typed walk in
     * arm 2 owns its own try/catch (`CancellationException` re-thrown per structured
     * concurrency; any other failure falls open to arm 3, never worse than baseline).
     */
    private suspend fun resolveArtForRow(
        row: UnresolvedArtWithApic,
        artDir: File,
    ): ArtUpdate {
        if (row.apicOffset != null && row.apicSize != null) {
            // RAF path: row with persisted APIC locator.
            // Applies to SOURCE_FILESYSTEM rows, arbitrated SOURCE_MEDIASTORE rows
            // where MediaAnnalist persisted an APIC locator at ingest time, AND
            // Tier-1 rows the typed complement (arm 2 below) persisted on a prior cycle.
            //
            // DATA-empty runtime guard: an empty-DATA
            // MS row produces canonicalLocation="" and fileName="" — without this guard,
            // downstream MMR open would receive a blank URI fragment. The guard fires for
            // any row that lacks usable canonicalLocation/fileName regardless of URI scheme.
            if (row.canonicalLocation.isBlank() || row.fileName.isBlank()) {
                // Fall through to the MMR path below — DATA was inaccessible at ingest.
                // No back-cover attempt here either — the same blank-URI-fragment hazard
                // applies to any PFD open on this row.
                val mmrPath = extractEmbeddedArtFromUri(row.uri, row.songId, artDir)
                return ArtUpdate(songId = row.songId, artPath = mmrPath, nullifyAlbumArt = false)
            }
            // Derive bytes via PFD on the row's URI.
            // SAF rows carry content:// URIs; legacy file:// rows still work via the same PFD path.
            // The front RAF read goes through the SHARED resolveOneApicSlot helper (a
            // hand-inlined second arm for the back slot is where front/back locator
            // arithmetic drifts apart).
            val rafPath: String? = resolveOneApicSlot(
                uri = Uri.parse(row.uri),
                offset = row.apicOffset,
                size = row.apicSize,
                artDir = artDir,
                songId = row.songId,
                slotSuffix = "",
            )

            // Sidecar fallback after RAF null. SAF-origin rows resolve their grant; MS-origin
            // rows skip — downstream consequence at the art path of the dedup-enforcement
            // chain (Arbiter exemption is the first enforcement line; the SAF dedup gate is
            // the defensive backstop; this site only sees the resulting routing).
            val finalPath: String? = rafPath ?: findSidecarForRow(row, artDir)

            // Back-cover resolution is INDEPENDENT of the front outcome above — a
            // Picard-tagged file can carry a back-only typed picture alongside a typed
            // front, and this row's own back offset was already persisted at ingest time
            // (FS-walker / arbitrated-MS paths) or on a prior resolveArt cycle — so the
            // back slot is attempted once, unconditionally, whenever a persisted back
            // locator exists. No writeApicLocatorBack: the offset itself is unchanged,
            // only the cache-file path is (re)written.
            val artPathBack: String? = resolveBackApicSlot(row, artDir)

            // Rows reaching the RAF path do not have a valid albumArtUri to nullify —
            // SOURCE_FILESYSTEM rows never have one; arbitrated MS rows that reached the
            // Annalist had incapable MediaStore metadata and no reliable albumArtUri; Tier-1
            // rows re-resolving through this arm on a later cycle carry a live offset, not
            // a live albumArtUri either (the hardcoded false remains correct for all three).
            return ArtUpdate(
                songId = row.songId,
                artPath = finalPath,
                nullifyAlbumArt = false,
                artPathBack = artPathBack,
            )
        } else {
            // Typed complement, UNCONDITIONAL
            // (no sourceType gate, see KDoc
            // above). Capable MS rows never reach any extractor at ingest time —
            // MMR was their only file open. Post-decoder-change, a back-only FS row
            // can ALSO carry apicOffset=null at ingest (the decoders now refuse a
            // type-4 as front) — the typed walk is this cohort's only chance to
            // rediscover backPresent and nullify instead of MMR baking the back.
            // Own try; CancellationException re-thrown (structured
            // concurrency); any other failure falls open to the legacy MMR path (arm
            // 3, below) — a row never resolves worse than baseline.
            val locators: PictureLocators? = try {
                mediaAnnalist.extractPictureLocators(Uri.parse(row.uri), row.fileName)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                null
            }

            if (locators?.frontOffset != null && locators.frontSize != null) {
                val bitmap = readApicBytesViaPfdBitmap(Uri.parse(row.uri), locators.frontOffset, locators.frontSize)
                val written = bitmap?.let {
                    val w = writeArtAtomic(it, artDir, row.songId)
                    it.recycle()
                    w
                }
                // Bake the back slot in the SAME
                // file visit, from the SAME typed walk that just found the front — a
                // fresh (this-cycle) locator, not a persisted one. Independent of the
                // front outcome (bake success/failure below): back-bake failure leaves
                // back fields null (absence) and never affects the front outcome.
                val backBake = resolveTypedBackApicSlot(row, locators, artDir)
                if (written != null) {
                    // TO-4: offsets persisted ONLY on a positive typed find + successful bake.
                    return ArtUpdate(
                        songId = row.songId,
                        artPath = written,
                        nullifyAlbumArt = false,
                        apicOffset = locators.frontOffset,
                        apicSize = locators.frontSize,
                        writeApicLocator = true,
                        artPathBack = backBake.path,
                        apicOffsetBack = backBake.offset,
                        apicSizeBack = backBake.size,
                        writeApicLocatorBack = backBake.writeLocator,
                    )
                }
                // GV-19′ (bake failure): back present → honest absence + nullify the
                // type-blind OS pick; never MMR (GV-17). No back known → MMR may
                // legitimately decode the front (arm 3, below).
                return if (locators.backPresent) {
                    ArtUpdate(
                        songId = row.songId,
                        artPath = findSidecarForRow(row, artDir),
                        nullifyAlbumArt = true,
                        artPathBack = backBake.path,
                        apicOffsetBack = backBake.offset,
                        apicSizeBack = backBake.size,
                        writeApicLocatorBack = backBake.writeLocator,
                    )
                } else {
                    resolveArtViaMmrPath(row, artDir)
                }
            }
            if (locators != null && locators.backPresent) {
                // Back-only (or taint-suppressed front on a known multi-picture file) —
                // No MMR reintroduction, nullify the OS pick, sidecar
                // permitted (SAF-origin only; no-op for MS). Attempt the back bake from
                // this SAME typed walk.
                val backBake = resolveTypedBackApicSlot(row, locators, artDir)
                return ArtUpdate(
                    songId = row.songId,
                    artPath = findSidecarForRow(row, artDir),
                    nullifyAlbumArt = true,
                    artPathBack = backBake.path,
                    apicOffsetBack = backBake.offset,
                    apicSizeBack = backBake.size,
                    writeApicLocatorBack = backBake.writeLocator,
                )
            }
            return resolveArtViaMmrPath(row, artDir)
        }
    }

    /**
     * Result of a typed back-slot bake attempt within [resolveArtForRow]'s arm 2 (the
     * fresh, this-cycle typed walk) — carries the cache-file path plus the offsets to
     * persist (written ONLY on a positive find + successful bake).
     */
    private data class TypedBackBakeResult(
        val path: String?,
        val offset: Long?,
        val size: Int?,
        val writeLocator: Boolean,
    )

    /**
     * Bakes the back slot from a FRESH (this-cycle) [PictureLocators] — the typed walk
     * [resolveArtForRow]'s arm 2 already ran to resolve the front. The MP4 positional
     * defensive check is a no-op here: [locators] was JUST parsed from the file's
     * current on-disk state, so there is nothing stale to diff against — the check
     * exists for [resolveBackApicSlot]'s PERSISTED-offset case, not this one.
     */
    private fun resolveTypedBackApicSlot(
        row: UnresolvedArtWithApic,
        locators: PictureLocators,
        artDir: File,
    ): TypedBackBakeResult {
        val offset = locators.backOffset
        val size = locators.backSize
        if (offset == null || size == null) return TypedBackBakeResult(null, null, null, false)
        val path = resolveOneApicSlot(
            uri = Uri.parse(row.uri),
            offset = offset,
            size = size,
            artDir = artDir,
            songId = row.songId,
            slotSuffix = "_back",
        )
        return if (path != null) {
            TypedBackBakeResult(path, offset, size, writeLocator = true)
        } else {
            TypedBackBakeResult(null, null, null, false)
        }
    }

    /**
     * Shared front/back APIC-slot resolver. RAF/PFD-reads [size] bytes at [offset] from
     * [uri], decodes to a bitmap, and atomically writes it to
     * `artDir/{songId}{slotSuffix}.jpg` via [writeArtAtomic]. Returns null when either
     * locator half is null (no picture at this slot — literal absence), the PFD
     * read fails, or the bitmap fails to decode.
     *
     * **Shared by construction:** both [resolveArtForRow]'s front arm and
     * [resolveBackApicSlot]'s back arm call this ONE function — a hand-inlined second
     * arm duplicating the RAF-read-then-write shape is exactly where front/back locator
     * arithmetic drifts apart over time.
     */
    private fun resolveOneApicSlot(
        uri: Uri,
        offset: Long?,
        size: Int?,
        artDir: File,
        songId: Long,
        slotSuffix: String,
    ): String? {
        if (offset == null || size == null) return null
        val bitmap = readApicBytesViaPfdBitmap(uri, offset, size) ?: return null
        val written = writeArtAtomic(bitmap, artDir, songId, slotSuffix)
        bitmap.recycle()
        return written
    }

    /**
     * Back-cover slot resolver — the back-arm sibling of the front RAF branch in
     * [resolveArtForRow] (arm 1: a row with a PERSISTED front locator). Two divergences
     * from the front arm, both deliberate:
     *  - **No sidecar fallback.** Back-cover acquisition rides ONLY the embedded-carrier
     *    path — there is no `folder-back.jpg` sidecar convention, so a null RAF result
     *    here is final absence, not a fallback trigger.
     *  - **MP4 defensive check.** For MP4-family rows ([MP4_BACK_COVER_EXTENSIONS]),
     *    the persisted [UnresolvedArtWithApic.apicOffsetBack] is diffed against a FRESH
     *    re-parse of the file's `covr` entry[1] via [Mp4AtomWalker] before the RAF read.
     *    A mismatch (external reorder between scan time and now — the one accepted MP4
     *    fragility) collapses to absence rather than risking a mis-displayed
     *    picture. Non-MP4 containers carry a real typed picture, so they need no
     *    positional re-verification — the check is MP4-specific by construction.
     */
    private fun resolveBackApicSlot(row: UnresolvedArtWithApic, artDir: File): String? {
        val offset = row.apicOffsetBack
        val size = row.apicSizeBack
        if (offset == null || size == null) return null
        val ext = row.fileName.substringAfterLast('.', "").lowercase()
        if (ext in MP4_BACK_COVER_EXTENSIONS) {
            val reparsedOffset = reparseMp4CovrBackOffset(Uri.parse(row.uri))
            if (reparsedOffset == null || reparsedOffset != offset) {
                Log.d(
                    TAG,
                    "trued-obverse-gv5-mismatch: songId=${row.songId} " +
                        "persisted=$offset reparsed=$reparsedOffset — treating back cover as absent",
                )
                return null
            }
        }
        return resolveOneApicSlot(
            uri = Uri.parse(row.uri),
            offset = offset,
            size = size,
            artDir = artDir,
            songId = row.songId,
            slotSuffix = "_back",
        )
    }

    /**
     * Fresh re-parse of an MP4 file's `covr` entry[1] absolute byte offset, for the
     * persisted-vs-reparsed defensive check in [resolveBackApicSlot]. Opens its OWN PFD
     * (independent of any [readApicBytesViaPfd] call) and re-walks the atom tree via
     * [Mp4AtomWalker] — a genuine re-derivation from the file's current on-disk state,
     * not a stateless trust of the persisted offset. Returns null on any PFD/walk
     * failure (fail-closed to absence, never a guess).
     */
    private fun reparseMp4CovrBackOffset(uri: Uri): Long? {
        val ctx = context ?: return null
        return try {
            ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
                val fis = java.io.FileInputStream(pfd.fileDescriptor)
                Mp4AtomWalker.walk(fis.channel, pfd.statSize)?.covrPayloadAbsoluteFileOffsetBack
            }
        } catch (_: Throwable) {
            null
        }
    }

    /**
     * Standard MMR + albumArtUri path — the [resolveArtForRow] else-branch,
     * shared by the RAF-locator-absent, non-Tier-1 arm AND by the Tier-1
     * typed-complement's fall-open arms (typed extraction failed/threw, or a typed
     * front was found but bake failed with no back present).
     */
    private suspend fun resolveArtViaMmrPath(row: UnresolvedArtWithApic, artDir: File): ArtUpdate {
        val artPath: String?
        val shouldNullifyAlbumArt: Boolean

        // Reconstruct SongEntity fields we need from the UnresolvedArtWithApic row.
        // We cannot call extractEmbeddedArt directly with entity fields since we only
        // have a narrow projection. Retrieve the full entity for the albumArtUri.
        // Note: we still call extractEmbeddedArtFromUri with the uri — it uses MMR internally.
        val mmrPath = extractEmbeddedArtFromUri(row.uri, row.songId, artDir)

        if (mmrPath != null) {
            artPath = mmrPath
            shouldNullifyAlbumArt = false
        } else {
            // MMR returned null. For SOURCE_MEDIASTORE, probe albumArtUri (carried in the
            // UnresolvedArtWithApic projection; no secondary DAO fetch required).
            val albumArtUri: String? = if (row.sourceType == SongEntity.SOURCE_MEDIASTORE) {
                row.albumArtUri
            } else null

            val phantom: Boolean = albumArtUri != null && !probeContentUriLive(albumArtUri)

            if (phantom) {
                // Phantom URI — nullify it AND attempt sidecar same cycle.
                // SAF-native sidecar lookup via row coords.
                val sidecarPath: String? = findSidecarForRow(row, artDir)
                artPath = sidecarPath  // may be null — phantom cleared regardless
                shouldNullifyAlbumArt = true
            } else if (albumArtUri != null) {
                // albumArtUri is present and not phantom (resolves fine) — use it.
                // The art bytes came from the resolved URI; MMR returned null for embedded,
                // but albumArtUri itself resolves. For visual purposes the row's existing
                // albumArtUri is what the UI consults; we don't write a JPEG for this case
                // (that is existing behavior — albumArtUri rows don't need a cached JPEG).
                // folderPathById is NOT called — sidecar fallback is not the last resort here.
                artPath = null
                shouldNullifyAlbumArt = false
            } else {
                // No albumArtUri (SOURCE_FILESYSTEM without apicOffset, or FS with MMR null).
                // SAF-native sidecar lookup via row coords.
                artPath = findSidecarForRow(row, artDir)
                shouldNullifyAlbumArt = false
            }
        }

        return ArtUpdate(
            songId = row.songId,
            artPath = artPath,
            nullifyAlbumArt = shouldNullifyAlbumArt,
        )
    }

    /**
     * Phantom-URI liveness probe — attempts to open [uriString] via the content resolver.
     * Returns true iff the stream opens (the URI is still live). Shared idiom between the
     * [resolveArtForRow] phantom-MediaStore-URI check and the [sweepDeadArt] liveness
     * probe.
     *
     * `internal open` (not `private`) so the test suite can drive a "live URI" case:
     * `ContentResolver.openInputStream` is `final` in the Android stub jar (cannot be
     * overridden on an anonymous `ContentResolver` subclass — verified against
     * `unitTests.isReturnDefaultValues = true`), so a test-only subclass of
     * [LibrarySyncManager] overrides this seam instead, mirroring the existing
     * `queryMediaStoreIdModified` / `queryMediaStoreSongs` override idiom
     * ([LibrarySyncManagerGate1Test.buildSyncManager]). No production call site is
     * affected — [sweepDeadArt] and [resolveArtForRow] still call this exact function.
     */
    internal open fun probeContentUriLive(uriString: String): Boolean = try {
        context!!.contentResolver.openInputStream(Uri.parse(uriString))?.use { true } ?: false
    } catch (_: Exception) { false }

    /**
     * The data-layer liveness sweep.
     *
     * Runs once per [sync], called adjacent to [reapOrphanArt] inside the same [rescanMutex]
     * window (same call site, immediately after — see [sync]'s body). For each resolved row
     * claiming a restorable art locator ([SongDao.resolvedArtForLivenessSweep]), probes
     * whether that locator is still live:
     *
     *  - [ArtLivenessCandidate.embeddedArtPath] non-null (local cache-file case): dead IFF
     *    `{id}.jpg` is absent from — or present but zero-length within — the present-files
     *    set built from a SINGLE [File.listFiles] scan of `cacheDir/art/`. This mirrors
     *    [reapOrphanArt]'s O(M) `listFiles` neighborhood: the local-file liveness check is an
     *    in-memory map lookup, not a per-row `File.exists()` stat.
     *  - [ArtLivenessCandidate.embeddedArtPath] null AND [ArtLivenessCandidate.albumArtUri]
     *    non-null (MediaStore live-URI case): dead IFF [probeContentUriLive] returns false —
     *    the phantom-URI probe idiom shared with [resolveArtForRow]. Gated on
     *    `embeddedArtPath == null`: a dual-locator row is NEVER
     *    probed on its vestigial `albumArtUri` — [SongDao.resolvedArtForLivenessSweep]'s
     *    projection shape plus this branch order enforce the gate.
     *
     * Dead rows are re-armed (`artResolved = 0`) via [SongDao.rearmArtForLivenessSweep], so
     * the SAME [syncAndResolveArt] cycle's [resolveArt] call (which already runs after
     * [sync] — see [syncAndResolveArt]) re-extracts them through the atomic writers,
     * restoring `{id}.jpg`. Every one of the four consumer surfaces reads that same file, so
     * all four heal uniformly with no surface-specific code.
     *
     * **Convergence:** a row whose source is truly gone re-extracts to
     * `embeddedArtPath = null` — [SongDao.updateArtSync] (driven by [SongDao.batchUpdateArt])
     * unconditionally sets `embeddedArtPath = :path` including null — so the row drops out of
     * [SongDao.resolvedArtForLivenessSweep]'s candidate set on the next sweep. Bounded: no
     * infinite re-arm loop.
     *
     * **Silent:** emits nothing to [_artScanProgress] or any other UI-facing channel
     * — that channel belongs solely to [resolveArt]'s own extraction loop, which already runs
     * and already emits.
     *
     * **Concurrency contract:** caller MUST hold [rescanMutex] — this function does not
     * acquire it itself (mirrors [reapOrphanArt]'s contract; called adjacent to it inside
     * [sync]'s locked window, so it is serialized against a concurrent reaper pass / art
     * writer for the same cycle).
     *
     * **Parallel URI probe:** the MediaStore live-URI branch fans out
     * across [ingestSemaphore] (same cap shared with ingest / tag-enrichment / art
     * resolution — mirrors [enrichTagsParallel]'s `chunk.map { async { ... } }.awaitAll()`
     * idiom), rather than probing one `openInputStream` IPC at a time inside [rescanMutex].
     * The local cache-file branch stays a sequential in-memory map lookup — it is already
     * cheap and needs no fan-out.
     *
     * **Shared scan:** [precomputedListing], when supplied, is the
     * SAME `cacheDir/art` [File.listFiles] result [reapOrphanArt] already produced this
     * cycle (see [sync]'s call site) — this function does not re-glob the directory.
     * `internal` (not `private`) so the test suite can also drive it standalone (omitting
     * [precomputedListing], in which case it performs its own scan), mirroring
     * [reapOrphanArt]'s test convention.
     *
     * **Named residual:**
     * back-cover cache-file liveness is NOT independently watched here — [candidates]
     * (via [ArtLivenessCandidate]) carries only the FRONT locator columns
     * (`embeddedArtPath` / `albumArtUri`); `embeddedArtPathBack` is not swept. A dead
     * back-cover file (deleted out-of-band, or orphaned by a write that failed
     * partway) self-heals ONLY via a front-liveness re-arm (this sweep flips
     * `artResolved = 0` when the FRONT locator dies) or another re-arm event (re-tag,
     * migration, [reapOrphanArt]'s own knownIds-based file-level reap). Acceptable because
     * back-cover display is a best-effort reveal, not a load-bearing library surface;
     * widening this sweep is deferred, not silently dropped.
     */
    internal suspend fun sweepDeadArt(precomputedListing: Array<File>? = null) {
        val candidates: List<ArtLivenessCandidate> = songDao.resolvedArtForLivenessSweep()
        if (candidates.isEmpty()) return

        val artDir = File(context!!.cacheDir, "art")
        val allFiles: Array<File> = precomputedListing
            ?: (if (artDir.isDirectory) artDir.listFiles() else null)
            ?: emptyArray()
        // Present-files map built from the (possibly shared) listing — mirrors reapOrphanArt's
        // O(M) neighborhood so the local-file liveness check below is an in-memory map lookup,
        // not a per-row File.exists() stat.
        val presentFiles: Map<Long, File> = allFiles
            .asSequence()
            .filter { it.isFile && it.name.endsWith(".jpg") }
            .mapNotNull { f -> f.nameWithoutExtension.toLongOrNull()?.let { id -> id to f } }
            .toMap()

        val localDeadIds = mutableListOf<Long>()
        val uriCandidates = mutableListOf<ArtLivenessCandidate>()
        for (row in candidates) {
            when {
                row.embeddedArtPath != null -> {
                    // Local cache-file case: dead if {id}.jpg is missing from the
                    // present-files set, or present but zero-length (a torn/incomplete
                    // write that somehow bypassed writeArtAtomic's rename discipline).
                    val f = presentFiles[row.id]
                    if (f == null || f.length() == 0L) localDeadIds += row.id
                }
                row.albumArtUri != null -> {
                    // MediaStore live-URI case. Reached ONLY when embeddedArtPath is null
                    // (this `when` branch order + the DAO WHERE clause together enforce the
                    // dual-locator gate). Probed in parallel below.
                    uriCandidates += row
                }
                else -> Unit // Unreachable — DAO WHERE clause excludes both-null rows.
            }
        }

        val uriDeadIds: List<Long> = if (uriCandidates.isEmpty()) {
            emptyList()
        } else {
            supervisorScope {
                uriCandidates.map { row ->
                    async {
                        val uri = row.albumArtUri!!
                        val live = ingestSemaphore.withPermit { probeContentUriLive(uri) }
                        if (live) null else row.id
                    }
                }.awaitAll().filterNotNull()
            }
        }

        // Deterministic ordering regardless of the URI fan-out's completion order — the
        // rearm chunking below must not vary run-to-run for the same dead-row set.
        val deadIds = (localDeadIds + uriDeadIds).distinct().sorted()

        if (deadIds.isNotEmpty()) {
            deadIds.chunked(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS).forEach { chunk ->
                songDao.rearmArtForLivenessSweep(chunk)
            }
            Log.i(TAG, "art-liveness-sweep: ${deadIds.size} row(s) re-armed")
        }
    }

    /**
     * Atomically write [bitmap] to `artDir/{songId}{slotSuffix}.jpg`.
     *
     * [slotSuffix] defaults to `""` (front slot); the back-cover slot passes
     * `"_back"` so front and
     * back cache files never collide on the same songId.
     *
     * All four art writers (RAF path in
     * [resolveArtForRow], [extractEmbeddedArtFromUri], [copyArtFile], [findSidecarForRow])
     * route through this single helper. Compresses to a **per-attempt-unique** temp file
     * (`{songId}.{UUID}.tmp` — a shared `{songId}.jpg.tmp` name would itself be corruptible
     * by two concurrent writers), then [File.renameTo]s it onto the final `{songId}.jpg`.
     * `renameTo` is an atomic replace on the app-private cache filesystem, so any concurrent
     * writer for the same songId is made CORRECT by construction — last complete rename wins,
     * never a partial/interleaved JPEG. Falls back to delete-then-rename if `renameTo` reports
     * failure (some filesystems refuse to rename onto an existing file); cleans up the temp
     * file and returns null on any failure. Does NOT recycle [bitmap] — callers already do.
     *
     * `internal` (not `private`) — the existing file convention for seams that unit tests
     * must reach directly (see `claimedByHealthyRoot` comment below) — so
     * [LibrarySyncManagerGate1Test] can exercise the atomic-rename contract without driving
     * a full resolveArt()/sync() pass.
     */
    internal fun writeArtAtomic(bitmap: Bitmap, artDir: File, songId: Long, slotSuffix: String = ""): String? {
        val finalFile = File(artDir, "$songId$slotSuffix.jpg")
        val tempFile = File(artDir, "$songId$slotSuffix.${UUID.randomUUID()}.tmp")
        // Captured BEFORE the overwrite below so [evictCoilArtCacheEntry] can name the
        // EXACT key any live Coil entry for the OLD content is stored under (the
        // freshness Keyer folds this file's mtime into its cache key — see that
        // class's own KDoc).
        val preWriteMtime = if (finalFile.isFile) finalFile.lastModified() else null
        return try {
            FileOutputStream(tempFile).use { fos ->
                bitmap.compress(Bitmap.CompressFormat.JPEG, 85, fos)
                fos.flush()
            }
            val renamed = tempFile.renameTo(finalFile) ||
                (finalFile.delete() && tempFile.renameTo(finalFile))
            if (renamed) {
                evictCoilArtCacheEntry(finalFile.absolutePath, preWriteMtime)
                finalFile.absolutePath
            } else {
                tempFile.delete()
                Log.w(TAG, "art-atomic-write-failed: $songId")
                null
            }
        } catch (e: Exception) {
            tempFile.delete()
            Log.w(TAG, "art-atomic-write-failed: $songId", e)
            null
        }
    }

    /**
     * Coil cache-key freshness, the PRIMARY correctness
     * arm — [ArtCacheFreshnessKeyer]'s own mtime-fold key-mutation makes an OLD entry
     * unreachable the moment [writeArtAtomic] rewrites this same-named file (a future
     * load computes a NEW composite key), which is already correctness-sufficient —
     * but the orphaned OLD-keyed entry would otherwise only be reclaimed by Coil's own
     * size-bounded LRU eviction, not immediately.
     * Evicts BOTH the bare path (the never-
     * loaded-under-a-mtime-key cohort — [ArtCacheFreshnessKeyer] falls through to
     * Coil's own [coil3.key.UriKeyer] for a request with no [preWriteMtime], which
     * keys on the bare path string) and the exact composite key the freshness Keyer
     * would have minted for the file's PRE-write mtime, when known.
     *
     * ALL FOUR [writeArtAtomic] call sites funnel through this one choke point — no
     * per-call-site duplication needed. Best-effort — a Coil eviction failure never
     * blocks or fails the art write itself (same catch-all posture [writeArtAtomic]
     * already uses for its own I/O).
     */
    private fun evictCoilArtCacheEntry(path: String, preWriteMtime: Long?) {
        val ctx = context ?: return
        try {
            val loader = coil3.SingletonImageLoader.get(ctx)
            val keysToEvict = buildList {
                add(path)
                if (preWriteMtime != null) add("$path-$preWriteMtime")
            }
            keysToEvict.forEach { key ->
                loader.memoryCache?.remove(coil3.memory.MemoryCache.Key(key))
                loader.diskCache?.remove(key)
            }
        } catch (e: Exception) {
            Log.w(TAG, "coil-evict-failed: $path", e)
        }
    }

    /**
     * Extract embedded cover art from an audio URI using [MediaMetadataRetriever].
     *
     * Factored from [extractEmbeddedArt] to accept only a URI string + songId + artDir,
     * which is what [resolveArt] has available from the narrow [UnresolvedArtWithApic] projection.
     * Semantics are identical to the original [extractEmbeddedArt].
     */
    private fun extractEmbeddedArtFromUri(uriString: String, songId: Long, artDir: File): String? {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(context, Uri.parse(uriString))
            val artBytes = mmr.embeddedPicture ?: return null
            // Match APIC discipline: a pathological embedded cover (e.g. 50 MB JPEG)
            // must not propagate OOM into the art pass. 16 MB cap mirrors
            // readApicBytesViaPfdBitmap; OOM caught explicitly because the
            // bare Exception arm does not cover Error.
            if (artBytes.size > ART_BYTES_MAX) {
                Log.w(TAG, "Art extraction skipped for $songId: ${artBytes.size} bytes exceeds $ART_BYTES_MAX cap")
                return null
            }
            val bitmap = decodeAndDownsample(artBytes) ?: return null
            val written = writeArtAtomic(bitmap, artDir, songId)
            bitmap.recycle()
            written
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "Art extraction OOM for $songId", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "Art extraction failed for $songId: ${e.message}")
            null
        } finally {
            mmr.release()
        }
    }

    /**
     * Decode a raw image [ByteArray] to a [Bitmap], downsampling to fit within 512×512.
     *
     * Shared by [extractEmbeddedArtFromUri] (MMR embeddedPicture bytes) and
     * [readApicBytesViaPfdBitmap] (PFD-read APIC bytes). Uses the same
     * [BitmapFactory.Options.inSampleSize] pipeline as the original [extractEmbeddedArt] —
     * JPEG at 85% quality, peak ~16 MB for 4000×4000 source (Performance §8).
     */
    private fun decodeAndDownsample(bytes: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options()
        opts.inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        opts.inSampleSize = calculateInSampleSize(opts, 512, 512)
        opts.inJustDecodeBounds = false
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
    }

    /**
     * Copy a sidecar art file to the art cache directory as {songId}.jpg.
     *
     * Decodes the sidecar via [decodeAndDownsample] (same 512×512 JPEG-85% pipeline as
     * embedded art) to ensure uniform quality across all art paths.
     *
     * Returns the absolute path of the written cache file, or null on any failure.
     */
    private fun copyArtFile(sidecar: File, artDir: File, songId: Long): String? {
        return try {
            if (!sidecar.isFile) return null
            // Cap sidecar slurp at 16 MB to match the APIC + MMR-embedded discipline.
            // An oversized cover.jpg (corrupt header, accidental video file) must not
            // OOM the art pass. OOM caught explicitly — Error is outside Exception.
            val sidecarLen = sidecar.length()
            if (sidecarLen > ART_BYTES_MAX) {
                Log.w(TAG, "sidecar-art-skipped: ${sidecar.absolutePath} songId=$songId size=$sidecarLen exceeds $ART_BYTES_MAX cap")
                return null
            }
            val bytes = sidecar.readBytes()
            val bitmap = decodeAndDownsample(bytes) ?: return null
            val written = writeArtAtomic(bitmap, artDir, songId)
            bitmap.recycle()
            written
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "sidecar-art-copy OOM: ${sidecar.absolutePath} songId=$songId", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "sidecar-art-copy-failed: ${sidecar.absolutePath} songId=$songId", e)
            null
        }
    }

    /**
     * Wipe all cached library state and re-sync from scratch.
     *
     * **Re-entrance guard:** body wrapped in [rescanMutex] — concurrent calls from UI
     * button-mash or observer-rescue collision queue behind the lock; only the first
     * caller runs the wipe+sync cycle (gap-finder N8).
     *
     * **Version baseline reset:** [librarySyncRuntimeStore.clearLastSeenMediaStoreVersionMap]
     * is called after [songDao.deleteAll] and before [sync]. This ensures the post-rescan sync
     * starts from a clean baseline. Rationale: fullRescan is used when the user suspects the
     * library is corrupt; the old version map is definitionally stale at that point.
     * After deleteAll the cache is empty, so arm (e) ("no-baseline with non-empty cache")
     * cannot fire — the post-rescan sync proceeds via the healthy path against fresh MS state
     * (gap-finder N4).
     */
    suspend fun fullRescan() = withContext(Dispatchers.IO) {
        try {
            enterScan()
            // R5: pre-clean under rescanMutex; release before sync()/resolveArt()
            // which acquire rescanMutex internally. Kotlin Mutex is non-reentrant,
            // so we MUST release before re-acquiring.
            rescanMutex.withLock {
                // R4-3: reset the Niche tag schema sentinel so fullRescan actually
                // re-runs it. Without this, sentinelComplete stays true for the
                // process lifetime and the sentinel pass is skipped on every subsequent
                // sync — defeating fullRescan's "start from a clean baseline" semantics.
                sentinelComplete = false

                // D-RESCAN-GHOST-FLASH: the table-rebuild window opens HERE, inside the mutex and
                // before the wipe, so no reader can see the emptied table with the flag still down.
                // It closes in the `finally` around sync() below; if the wipe itself fails the
                // window closes before the failure leaves, so a failed wipe never leaves it raised.
                enterRebuild()
                try {
                    songDao.deleteAll()
                    songDao.deleteAllScanDirCache()
                    val artDir = File(context!!.cacheDir, "art")
                    if (artDir.exists()) artDir.deleteRecursively()
                    Log.i(TAG, "Full rescan: cache cleared")

                    runCatching {
                        librarySyncRuntimeStore?.clearLastSeenMediaStoreVersionMap()
                    }.onFailure {
                        if (it is CancellationException) throw it
                        Log.w(TAG, "fullRescan: clearLastSeenMediaStoreVersionMap failed (non-fatal): ${it.message}")
                    }
                } catch (t: Throwable) {
                    exitRebuild()
                    throw t
                }
            }
            // Mutex released. sync() + resolveArt() now re-acquire it through
            // sync()'s own rescanMutex.withLock. An observer-driven sync() that
            // sneaks into this window sees the cleared cache, does a fresh sync;
            // our queued sync() then runs an idempotent diff.
            //
            // The rebuild window spans exactly sync(): resolveArt() and enrichment leave the table's
            // rows whole, so they are not part of it.
            try {
                sync()
            } finally {
                exitRebuild()
            }
            resolveArt()
            fireEnrichmentIfCandidates()
        } finally {
            exitScan()
        }
    }


    /**
     * Phase 2 of [sync]: discover niche audio files (DSF, DFF, APE, WavPack, AIFF, OPUS)
     * that Android MediaStore does not reliably index, and diff them against the cached
     * SOURCE_FILESYSTEM entries in Room.
     *
     * Three-way diff mirrors the MediaStore phase:
     *  - New on disk, absent in cache → insert via [MediaAnnalist.buildEntity]
     *  - Present in cache, file lastModified changed → re-extract and upsert
     *  - Present in cache, file no longer on disk → delete via [SongDao.deleteFilesystemByIds]
     *
     * Dedup guard: files whose (canonicalLocation, fileName) already exist in Room under
     * SOURCE_MEDIASTORE are skipped to prevent duplicate library entries when an OEM
     * MediaStore version happens to index a niche file.
     *
     * Directory listing
     * flows through [SafFilesystemScanner] over LibraryRoot tree-URIs; this method returns
     * early when no roots are granted.
     *
     * Never throws — any exception is caught and logged as a warning.
     */
    internal suspend fun syncFilesystem() = withContext(Dispatchers.IO) {
        // Three admission-creating write paths live in this function — the SAF-scan
        // new-song `toUpsert` batch, the sidecar-cultured dedup gate's MS-seed
        // repossession ([applySidecarCulturedDedupGate], routine for the DSD/
        // WavPack hi-res cohort with poor MediaStore tags), and the docid-
        // rotation repossession below. Each is tracked as its own local
        // (a path can fire zero-to-many times across the batch; each local folds
        // that to "did it fire at least once this cycle") and reduced through the
        // pure [shouldRearmAdmission] extraction at the fire point below, rather
        // than a single running OR'd flag — so the decision itself is
        // unit-testable in isolation. The inner try/finally fires the consolidated
        // nudge exactly once whether the body completes normally or a later
        // statement throws.
        var safUpsertCommitted = false
        var dedupRepossessCommitted = false
        var docidRepossessCommitted = false
        try {
        try {
            // The per-row mtime + URI projection flows through `safByCanonical`
            // below (LSM:~4651), feeding the Annalist gate predicate.

            // One-time backfill (before the filesystem reachability gate): SOURCE_FILESYSTEM rows
            // written by older versions carried albumId = 0L. Recompute the
            // synthetic album ID from stored albumArtist (when present), artist, and album fields
            // so that existing library entries gain Cantor Obscura access without requiring a file
            // rescan. Mirrors the keying at MediaAnnalist.kt:1016 — albumArtist preferred over
            // per-track artist for album identity. Pure Room work — no filesystem access required
            // — must not be bypassed by filesystem reachability gates.
            val staleAlbumRows = songDao.getSourceFilesystemRowsWithZeroAlbumId()
            if (staleAlbumRows.isNotEmpty()) {
                val backfilled = staleAlbumRows.map { row ->
                    row.copy(
                        albumId = FilesystemScanPolicy.syntheticAlbumId(
                            row.album,
                            row.albumArtist?.takeUnless { it.isBlank() } ?: row.artist,
                        ),
                    )
                }
                songDao.backfillFilesystemAlbumIds(backfilled)
            }

            // General identity-recompute sweep.
            // Widens the 0L-backfill above (single-field zero-detection) into a cohort-aware
            // re-key that runs on EVERY sync (not one-time) — see [recomputeAlbumIdentities]
            // KDoc for the full cascade/deferral contract. Pure Room work — no
            // filesystem access required — must not be bypassed by filesystem reachability
            // gates, mirroring the 0L-backfill's placement.
            recomputeAlbumIdentities()

            // MANDATORY HEAL (do not remove).
            //
            // Idempotent cleanup of playlist rows that were admitted by an older
            // walker. Keyed on persisted mimeType + fileName extension; safe to run
            // every sync because rows matching either predicate cannot be created now
            // (the admission gate at SafFilesystemScanner.acceptAudioDocument refuses
            // them before ScanItem construction).
            //
            // This call is unconditional across every syncFilesystem invocation. The
            // dir-key stale-delete pass below cannot heal these rows because it keys on
            // DirKey(treeAuthority, parentDocId) — a playlist row in a still-active
            // directory survives that pass indefinitely. Removing this invocation
            // re-opens the field-confirmed defect. Hoisted ABOVE the `roots.isEmpty()`
            // early-return at the SAF leg so heal occurs even when the user has revoked
            // all grants but older playlist rows remain in the DB.
            songDao.deletePlaylistContamination(
                playlistMimes = FilesystemScanPolicy.PLAYLIST_MIME_TYPES,
                playlistExtensions = FilesystemScanPolicy.PLAYLIST_EXTENSIONS,
            )

            // The SAF leg's reachability check is solely "is a LibraryRoot
            // tree grant present?" — handled below.

            // SAF-native walk.
            //
            // Read the granted LibraryRoot tree-URIs from the DAO. Empty → SAF leg skipped,
            // MediaStore leg already ran above. Non-empty → SafFilesystemScanner walks the
            // granted trees; MediaAnnalist.buildEntity(scanItem) builds rows.
            val ctx = context ?: return@withContext
            val db = com.voxmachinaaudio.player.data.db.AppDatabase.getInstance(ctx)
            val libraryRootDao = db.libraryRootDao()
            // SAF-leg filter site 4: admit any LibraryRoot whose authority passes
            // SafAdmissionPolicy BEFORE feeding `discoverAllAudioPaths`.
            //
            // Deny-list rejects cloud DocumentProviders (Drive, Dropbox, OneDrive,
            // Box, MEGA) and MTP (FD path unreliable). All other authorities —
            // including vendor-USB providers (Samsung MyFiles, Sony Files, OEM USB
            // DocumentsProviders) — are admitted. `roots.isEmpty()` early-return
            // below fires naturally when all grants filter out — intended. No
            // rootDocId extraction required; admission is authority-only under the
            // two-predicate cleavage.
            //
            // ALL admitted roots — kept for allGrantedRootKeys (the grant table the stale-delete
            // pass reads). MUST NOT be filtered by reachability here: removing an unreachable root
            // from the grant table would trigger wrong-DELETE on the two-opaque-roots-one-authority
            // case (healthy sibling makes rootsOnAuthority.all{healthy}=true → unreachable root's
            // dirs enter staleDirKeys → rows deleted, violating LR4). The walk-set (below) is
            // filtered; the grant table is not.
            val allAdmittedRoots = libraryRootDao.all().filter { root ->
                com.voxmachinaaudio.player.data.saf.SafAdmissionPolicy
                    .isAdmissibleAuthority(root.authority)
            }
            if (allAdmittedRoots.isEmpty()) {
                Log.i(TAG, "sync: no LibraryRoot grants; SAF leg skipped")
                return@withContext
            }

            // Sync-entry probe: probeRoots MUST complete and update unreachableRoots BEFORE
            // the walk-set filter reads it (probe-then-filter ordering invariant, spec §Step 3).
            // Null coordinator → walk all roots (fail-open, LR3).
            mountWitnessCoordinator?.probeRoots(allAdmittedRoots)

            // Walk-set filter: exclude unreachable roots. The coordinator returns an empty set on
            // cold-start or when all probes pass; fail-open (LR3) when set is empty → walk all.
            val unreachableRootKeys: Set<com.voxmachinaaudio.player.data.saf.RootKey> =
                mountWitnessCoordinator?.unreachableRoots?.value ?: emptySet()
            val roots: List<com.voxmachinaaudio.player.data.db.LibraryRootEntity> =
                if (unreachableRootKeys.isEmpty()) {
                    allAdmittedRoots
                } else {
                    allAdmittedRoots.filter { root ->
                        val treeUri = Uri.parse(root.treeUri)
                        val auth = treeUri?.authority ?: return@filter true // malformed → keep (LR3)
                        val rootDocId = runCatching {
                            android.provider.DocumentsContract.getTreeDocumentId(treeUri)
                        }.getOrNull() ?: return@filter true // parse error → keep (LR3)
                        com.voxmachinaaudio.player.data.saf.RootKey(auth, rootDocId) !in unreachableRootKeys
                    }.also { filtered ->
                        val skippedCount = allAdmittedRoots.size - filtered.size
                        if (skippedCount > 0) {
                            Log.i(TAG, "Skipped $skippedCount unreachable root(s) from walk")
                        }
                    }
                }

            val safScanner = SafFilesystemScanner(ctx)
            // Load the dir-mtime cache so the walker can skip unchanged subtrees
            // instead of re-walking every directory every sync. Cache is keyed by
            // (treeAuthority, parentDocId); value is the dir's own mtime as observed
            // by its parent in the previous sync. Empty on first sync → full walk.
            val dirMtimeCache: Map<com.voxmachinaaudio.player.data.scan.DirKey, Long> =
                songDao.allScanDirCache().associate {
                    com.voxmachinaaudio.player.data.scan.DirKey(it.treeAuthority, it.parentDocId) to it.latestMtime
                }
            val scanResult = try {
                // Admit every audio file under the granted tree,
                // not just niche, EXCEPT playlist-class extensions/MIMEs which are
                // refused at the SAF admission gate —
                // playlists are content references, not content. Standard formats
                // inside non-MediaStore-indexed folders (Audiobooks/, .nomedia subdirs,
                // OEM-excluded paths) would otherwise be missed by every leg of the
                // census. The dedup pass below collapses any overlap with MediaStore-
                // already-indexed rows.
                safScanner.discoverAllAudioPaths(
                    treeUris = roots.map { Uri.parse(it.treeUri) },
                    dirMtimeCache = dirMtimeCache,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "saf-scan-failed: ${e.message}", e)
                return@withContext
            }

            // Build entities (URI-native MediaAnnalist) and dedup against MediaStore + existing SAF.
            // Parallelize the three independent DAO reads.
            // They take ~tens of ms each on 5k-row libraries; sequential is ~3x the
            // latency they need to be.
            val msKeysDeferred = async { songDao.allMediaStoreCanonicalLocationAndFileNames() }
            // The SAF leg reads the wider `allFilesystemCanonicalProjection()`, which carries the
            // `dateModified` and `uri` fields the Quiet Annalist gate needs. The MS-leg
            // consumer at LSM:1704-1714 still consumes the older DAO method
            // `allFilesystemCanonicalLocationAndFileNames()` (sidecar-cultured Arbiter block).
            val safCanonicalDeferred = async { songDao.allFilesystemCanonicalProjection() }
            val dateAddedDeferred = async { songDao.allFilesystemIdsAndDateAdded() }
            // Tripwire: the sidecar
            // dedup gate's atomicity relies on this MS-phase snapshot (`mediaStoreKeysList` /
            // `mediaStoreCanonicalKeyToId`, both derived below) having ALREADY completed
            // before the SAF `.filter{}` reads it — the MS leg is not re-queried mid-filter.
            // Not a defect today (`msKeysDeferred.await()` above forces the join), but a
            // future concurrency refactor that lets the SAF filter race a still-running MS
            // phase would silently stale this map (a since-changed/deleted MS row id) and
            // corrupt the repossession target. If the phases are ever decoupled, re-snapshot
            // (or re-derive) this map immediately before the SAF filter runs.
            val mediaStoreKeysList = msKeysDeferred.await()
            val existingSafList = safCanonicalDeferred.await()
            val existingDateAddedList = dateAddedDeferred.await()
            val mediaStoreKeys: Set<Pair<String, String>> =
                mediaStoreKeysList.map { it.canonicalLocation to it.fileName }.toSet()
            // Sidecar-cultured dedup flip: also map keys → MS row id so the sidecar
            // branch can repossess the MS-seed row before the SAF entity upserts.
            val mediaStoreCanonicalKeyToId: Map<Pair<String, String>, Long> =
                mediaStoreKeysList.associate { (it.canonicalLocation to it.fileName) to it.id }
            // Overlapping-roots dedup AND Quiet Annalist gate cache. Same physical
            // file reached through two granted tree URIs synthesises different PKs
            // (FNV-1a of documentUri.toString()) but identical (canonicalLocation,
            // fileName) — and the unique index on that pair throws
            // SQLiteConstraintException on the second upsert.
            //
            // The map value is the full [SongDao.SafCanonicalProjection]. Carries
            // `(id, dateModified, uri)` so the per-row mtime gate at LSM:~4724 can
            // decide whether the scan item can be SKIPPED without invoking
            // MediaAnnalist.buildEntity. The stale-PK fallback at LSM:~4770 reads
            // `.id` from the projection.
            val safByCanonical: Map<Pair<String, String>, com.voxmachinaaudio.player.data.db.SongDao.SafCanonicalProjection> =
                existingSafList.associateBy { it.canonicalLocation to it.fileName }
            // Preserve dateAdded across rescans. Annalist re-stamps
            // with current time on every build; without this overlay, sort-by-recently-
            // added degrades into sort-by-last-sync.
            val existingDateAdded: Map<Long, Long> =
                existingDateAddedList.associate { it.id to it.dateAdded }

            // Pre-compute scanItem → existingDateAdded mapping
            // BEFORE buildEntity so the Annalist receives the overlay directly.
            // ScanItem.documentUri.toString() → FNV-1a → synthetic PK, matches
            // existingDateAdded map keys (which are FS-row PKs).
            //
            // Docid-rotation fallback. When SAF re-issues a
            // different docId for the same physical file (revoke+re-grant), the
            // new PK is not in existingDateAdded (which was keyed on the OLD
            // PK). Two-key lookup: first try the new PK; on miss, resolve the
            // OLD PK via the (canonicalLocation, fileName) ↔ stale-PK map
            // already built upstream (safByCanonical). Without this fallback,
            // every rotation silently reset dateAdded to now.
            //
            // The overlay is computed on `lineageBound` only (post-partition, below).
            // Skipped items never reach buildEntity and never consume the overlay.

            // Partition `scanResult.itemsByRoot` into per-root (skippable, lineageBound)
            // pairs BEFORE the supervisorScope fan-out. The predicate
            // `applyQuietAnnalistGate` is pure and lives at top-level for
            // unit testability; per-root partition iteration preserves identical
            // (item, canonicalKey, cached) triples.
            // Partition altitude is movable but must precede LSM:~4779
            // (the supervisorScope) and follow the SAF DAO-read site above.
            // Executes synchronously inside `rescanMutex.withLock` (production
            // callers reach syncFilesystem through `sync()`).
            //
            // Pre-evaluate `computeIngestCap` ONCE per sync (not per-root) to avoid N system IPCs
            // into ActivityManager.MemoryInfo.
            val ingestCap = computeIngestCap(context)

            // Sync-scoped transient per-RootKey semaphores. ConcurrentHashMap (not
            // plain HashMap) is defensive against a future streaming walker that may emit
            // per-root semaphore-allocation requests concurrently. The outer
            // flatMap iteration is sequential today so plain HashMap would suffice; the
            // defensive choice keeps the contract stable if the walker becomes concurrent.
            //
            // Per-`RootKey` concurrency caps for the SAF leg fan-out. Each granted
            // SAF root receives its own cap=4 (cap=2 low-RAM) semaphore — the same
            // per-path bound the singleton at LSM:~3154 applies to the MS leg,
            // applied per-drive on the SAF leg.
            //
            // Lifecycle: sync-scoped transient. Created lazily per first-seen
            // RootKey via computeIfAbsent. Released on syncFilesystem return via stack
            // unwinding.
            //
            // On the cohort (multi-drive USB hub), total system-wide concurrent
            // buildEntity slots scale with active root count, bounded per-drive at
            // cap=4. Memory footprint: (cap × root count) × ~50 MB transient demux.
            // On 8-12 GB audiophile cohort hardware, comfortable; on 3 GB low-RAM
            // device with N drives, memory pressure is the case to watch.
            val safIngestSemaphores: ConcurrentHashMap<com.voxmachinaaudio.player.data.saf.RootKey, Semaphore> =
                ConcurrentHashMap()

            // Per-root partition. No flat-list materialization, no membership check —
            // each root partitions its own items via the existing Quiet Annalist
            // predicate (predicate untouched; identical (item, canonicalKey,
            // cached) triples per item).
            // The songs whose file changed since the prior sync, collected here,
            // where the cached row and the item meet, and re-admitted to the loudness scan below, before any upsert.
            val changedSafSongIds = HashSet<Long>()
            val partitionByRoot: Map<com.voxmachinaaudio.player.data.saf.RootKey, Pair<List<com.voxmachinaaudio.player.data.scan.ScanItem>, List<com.voxmachinaaudio.player.data.scan.ScanItem>>> =
                scanResult.itemsByRoot.mapValues { (_, itemsForRoot) ->
                    itemsForRoot.partition { item ->
                        val canonicalKey = mediaAnnalist.canonicalKeyForScanItem(item)
                        val cached = canonicalKey?.let { safByCanonical[it] }
                        if (cached != null && isSafFileChangedSincePriorSync(item, cached)) changedSafSongIds += cached.id
                        applyQuietAnnalistGate(item, canonicalKey, cached)
                    }
                }
            readmitChangedSongs(changedSafSongIds)
            val skippedCount = partitionByRoot.values.sumOf { it.first.size }
            val lineageBoundByRoot: Map<com.voxmachinaaudio.player.data.saf.RootKey, List<com.voxmachinaaudio.player.data.scan.ScanItem>> =
                partitionByRoot.mapValues { (_, partition) -> partition.second }
            val lineageBoundTotal = lineageBoundByRoot.values.sumOf { it.size }
            val totalWalked = scanResult.itemsByRoot.values.sumOf { it.size }

            // Unconditional partition log — fires every sync regardless of upsert
            // outcome. Load-bearing: the existing LSM:~4893 upsert log sits inside
            // `if (toUpsert.isNotEmpty())` and never emits on steady-state zero-upsert
            // syncs. Without this line, field testers see no `skippedCount`
            // confirmation.
            //
            // On the failure-isolation path (root ejected mid-scan), the log
            // distinguishes granted (input) from succeeded (post-walker) root counts
            // so the isolation event can be read from a single line.
            val grantedRoots = roots.size                      // input — from SafAdmissionPolicy filter
            val succeededRoots = scanResult.itemsByRoot.size   // post-walker — failed roots absent
            Log.i(
                TAG,
                "SAF sync partition: $skippedCount mtime-skipped, $lineageBoundTotal lineage-bound, " +
                    "$totalWalked total walked from $succeededRoots/$grantedRoots root(s) succeeded",
            )

            // Flatten is materialized here only to keep the R6/R7 docid-rotation
            // fallback logic compact in a single associateWith; lookup at fan-out is
            // identity-keyed so a per-root materialization would be semantically
            // equivalent. The flat-then-keyed-by-identity shape is editorial choice.
            // Overlay keyed by ScanItem identity preserved across per-root
            // grouping (same ScanItem references).
            val lineageBoundFlat: List<com.voxmachinaaudio.player.data.scan.ScanItem> =
                lineageBoundByRoot.values.flatten()
            val scanItemDateAdded: Map<com.voxmachinaaudio.player.data.scan.ScanItem, Long> =
                lineageBoundFlat.associateWith { item ->
                    val newPk = FilesystemScanPolicy.syntheticId(item.documentUri.toString())
                    val direct = existingDateAdded[newPk] ?: 0L
                    if (direct > 0L) direct
                    else {
                        // Fallback: synthesize the canonical key the same way the
                        // refresh-in-place pass does, then look up the stale PK
                        // from the new SafCanonicalProjection-valued map.
                        val canonicalKey = mediaAnnalist.canonicalKeyForScanItem(item)
                        val stalePk = canonicalKey?.let { safByCanonical[it]?.id }
                        if (stalePk != null) existingDateAdded[stalePk] ?: 0L else 0L
                    }
                }.filterValues { it > 0L }

            // Per-root fan-out, each gated by its own per-`RootKey` semaphore.
            // supervisorScope (NOT coroutineScope) for per-item failure isolation,
            // matching the Quiet Annalist's existing pattern at the same altitude
            // (one item's buildEntity failure does not cancel sibling items).
            val newEntities: List<SongEntity> = supervisorScope {
                lineageBoundByRoot.flatMap { (rootKey, itemsForRoot) ->
                    val semaphore = safIngestSemaphores.computeIfAbsent(rootKey) {
                        Semaphore(ingestCap)
                    }
                    itemsForRoot.map { item ->
                        async {
                            try {
                                semaphore.withPermit {
                                    mediaAnnalist.buildEntity(
                                        item,
                                        existingDateAdded = scanItemDateAdded[item],
                                    )
                                }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                Log.w(TAG, "saf-buildEntity-failed: ${item.displayName}", e); null
                            }
                        }
                    }
                }.awaitAll().filterNotNull()
            }

            val seenInBatch = HashSet<Pair<String, String>>()
            val toUpsert = newEntities.filter { entity ->
                val key = entity.canonicalLocation to entity.fileName
                // Intra-batch dedup: two scan items reaching the same file via
                // overlapping grants would otherwise both land in upsert and the
                // second hits the unique constraint.
                if (!seenInBatch.add(key)) return@filter false
                // Sidecar-cultured dedup flip: for {dsf, dff, wv}, SAF wins — the gate
                // repossesses the MS-seed row (transferring a survived song_split_override)
                // and upserts the SAF entity INSIDE
                // that call, so this entity must always be excluded from `toUpsert` (the gate
                // returns `false` on the sidecar-collision branch). Other
                // extensions: MS rows remain authoritative (durationMs etc.); SAF supplement
                // only — the gate's non-sidecar `false` still means "drop, nothing upserted".
                if (!applySidecarCulturedDedupGate(
                        songDao, entity, key, mediaStoreKeys, mediaStoreCanonicalKeyToId,
                        deleteArt = { id -> deleteArtFiles(setOf(id)) },
                        // Re-arm seam: fires ONLY on the
                        // dedup-repossess branch that actually commits a
                        // MS-seed→SAF handoff inside repossessCanonicalKeyAndUpsert
                        // — NOT on the plain pass-through `true` branches (no
                        // collision, or defensive msRowId==null). This is the
                        // routine path for the DSD/WavPack hi-res cohort whose
                        // MediaStore tags are poor.
                        onRepossessed = { dedupRepossessCommitted = true },
                    )
                ) {
                    return@filter false
                }
                // Docid-rotation handling. When a SAF provider
                // re-issues a different docId for the same physical file after a
                // revoke+re-grant, the new entity's PK (FNV-1a of new docId.toString())
                // differs from the existing row's PK — but (canonicalLocation,
                // fileName) is identical, so the unique-index throws on upsert.
                // Refresh-in-place: repossess the stale-PK row (transfers a survived
                // song_split_override to the new PK atomically), let the new one upsert.
                //
                // The stale-PK row's manual split decision (if any) must survive the rotation, not silently CASCADE away —
                // routes through the shipped repossessCanonicalKeyAndUpsert instead of a
                // bare delete. MANDATORY runCatching wrap:
                // this call lives inside a `.filter{}` predicate over the WHOLE SAF batch —
                // an unwrapped throw here would abort newEntities.filter{} entirely and drop
                // the whole batch's upsert, not just this row.
                //
                // The shipped for-loop callers — migrate (LSM:~2751) and the changedIds
                // repossession (LSM:~2912) — are NOT wrapped in runCatching, and an
                // unwrapped throw there does NOT "only skip remaining iterations." Both
                // sit inside sync()'s outer `try { ... } finally { exitScan() }`
                // (LSM:2647/3039) with no intervening `catch`, so a throw propagates out
                // of sync() entirely, into the caller's `viewModelScope.launch` with no
                // CoroutineExceptionHandler — an unhandled-exception process crash. That
                // blast radius is LARGER than the filter-abort case here, not smaller.
                // Neither older caller is wrapped. On EITHER outcome (success
                // or failure) this entity is excluded from `toUpsert` via `return@filter
                // false`:
                //  - success: the entity is already upserted inside the atomic @Transaction.
                //  - failure: the @Transaction rolled back — the stale row survives holding
                //    the canonical key — so re-adding this entity to the batch would collide
                //    on the unique index (the Steadfast crash class). Skip this row THIS
                //    cycle only; it self-heals on the next sync. Do NOT `return true`.
                val existingPk = safByCanonical[key]?.id
                if (existingPk != null && existingPk != entity.id) {
                    runCatching {
                        songDao.repossessCanonicalKeyAndUpsert(existingPk, SongEntity.SOURCE_FILESYSTEM, entity)
                    }.onSuccess {
                        // Re-arm seam: the repossessed row carries
                        // freshly-parsed tags — a tag edit coinciding with a docid
                        // rotation makes it admission-relevant. Fired only on commit,
                        // never on .onFailure (rolled-back @Transaction).
                        docidRepossessCommitted = true
                        // art-delete wrapped: it runs outside the outer runCatching (onSuccess), so
                        // contain its own throw to preserve the filter's batch-safety invariant.
                        runCatching { deleteArtFiles(setOf(existingPk)) }
                    }.onFailure {
                        Log.w(TAG, "saf docid-rotation repossession failed for $key; skipping this cycle", it)
                    }
                    return@filter false
                }
                true
            }
            if (toUpsert.isNotEmpty()) {
                // The scan write a Force Rescan goes through (the rescan
                // wipes the rows, keeps their stable ids and their failure rows, and the folder walk stores the codec
                // here). The one rule: the row's stored codec is not truehd/mlp and this write stores one; the stored
                // codec is read for the few TrueHD/MLP entities.
                readmitChangedSongs(
                    toUpsert.filter {
                        it.codec in RELEASED_LOUDNESS_CODECS &&
                            firstStoresReleasedLoudnessCodec(songDao.findSongById(it.id)?.codec, it.codec)
                    }.map { it.id },
                )
                songDao.upsert(toUpsert)
                Log.i(TAG, "SAF sync: ${toUpsert.size} audio tracks upserted from ${roots.size} granted root(s)")
                // Re-arm seam (see nudgeEnrichmentAdmissionWatermarks'
                // own KDoc) — the SAF-scan new-song upsert. This is the entire
                // niche-format DSF/DFF/APE/WavPack/AIFF ingest phase, the
                // engine's core hi-res cohort, and it runs unconditionally
                // every sync(). Fired via the consolidated `finally` below
                // rather than inline here, alongside the two other write paths this
                // function can take (dedup-repossess, docid-rotation repossess).
                safUpsertCommitted = true
            }

            // Deletion pass
            // for SOURCE_FILESYSTEM rows whose (treeAuthority, parentDocId) was previously
            // cached AND is NOT in this cycle's enumerated dirs.
            //
            // Protective semantics (filesystemHealth): zero-discovery globally + non-empty
            // deletion candidates ⇒ transient SAF provider failure, not legitimate removal.
            //
            // Per-root walk-health classification — a single root's transient
            // walker failure does not drop the other roots' protection. The cursorConsumed=false
            // signal bubbles to a per-root health set; cachedDirKeys claimed
            // only by failed-walk roots are excluded from staleDirKeys.
            // Pre-compute a map of healthy roots for the filter below.
            val healthyRoots: Set<com.voxmachinaaudio.player.data.saf.RootKey> =
                scanResult.healthyRoots
            // For each granted root, record its (authority, rootDocId) so we can classify
            // which cachedDirKeys are "reachable by a healthy root."
            // Withhold mechanism (LR4):
            // allGrantedRootKeys MUST read from allAdmittedRoots (ALL grants), NOT from
            // the walk-filtered `roots`. An unreachable root that was skipped from the walk
            // must still appear in the grant table so claimedByHealthyRoot returns false for
            // its dirs (present-but-unhealthy) → dirs excluded from staleDirKeys → rows
            // withheld (not deleted). If an unreachable root is absent from allGrantedRootKeys,
            // the two-opaque-roots-one-authority case wrong-DELETEs (healthy sibling makes
            // rootsOnAuthority.all{healthy}=true).
            //
            // Precomputed grouping by authority makes each dirKey lookup in claimedByHealthyRoot O(1)
            // (a per-dirKey linear scan would be O(cachedDirKeys × roots)).
            val allGrantedRootKeys: List<com.voxmachinaaudio.player.data.saf.RootKey> =
                allAdmittedRoots.mapNotNull { rootEntity ->
                    val rootUri = Uri.parse(rootEntity.treeUri)
                    val auth = rootUri.authority ?: return@mapNotNull null
                    val rootDocId = try {
                        android.provider.DocumentsContract.getTreeDocumentId(rootUri)
                    } catch (e: IllegalArgumentException) {
                        // A silent swallow here would corrupt allGrantedRootKeys without
                        // observability — log to surface OEM URI mutation.
                        Log.w(TAG, "syncFilesystem: getTreeDocumentId failed for $rootUri", e)
                        return@mapNotNull null
                    }
                    com.voxmachinaaudio.player.data.saf.RootKey(auth, rootDocId)
                }
            val enumeratedDirKeys: Set<com.voxmachinaaudio.player.data.scan.DirKey> =
                scanResult.visitedDirs.keys
            val cachedDirKeys: Set<com.voxmachinaaudio.player.data.scan.DirKey> = songDao
                .allScanDirCacheKeys()
                .map { com.voxmachinaaudio.player.data.scan.DirKey(it.treeAuthority, it.parentDocId) }
                .toSet()
            // Stale: previously cached but not enumerated this cycle.
            // Exclude DirKeys that are claimed only by failed-walk roots — those dirs
            // were not visited due to a transient provider failure and must not be
            // treated as "confirmed absent."
            //
            // A cachedDirKey is considered "verified by a healthy root" if any healthy
            // root matches it. Matching rules follow the authority-type:
            //   Hierarchical: root claims the dirKey if treeAuthority matches AND
            //     (parentDocId == rootDocId OR parentDocId starts with "$rootDocId/").
            //   Non-hierarchical (opaque-ID provider): root claims by treeAuthority alone
            //     (descendant docIds are unrelated strings, not path-prefixed).
            // If a dirKey is not claimed by any healthy root — i.e. all roots covering
            // that authority failed — it is withheld from staleDirKeys this cycle.
            // Null-cursor withhold (LR7 non-regression).
            // Subtract nullCursorDirs from the stale-delete candidate set BEFORE claimedByHealthyRoot.
            //
            // Dirs in scanResult.nullCursorDirs received a non-throwing null cursor.
            // They ARE in enumeratedDirKeys (cursorConsumed=true) so they do NOT
            // appear in (cachedDirKeys - enumeratedDirKeys) for non-root dirs — the subtraction
            // there is redundant. HOWEVER, for ROOT-LEVEL dirs (parentSelfMtime = 0L), SafFilesystemScanner
            // does NOT write them to visitedDirs/enumeratedDirKeys (~SafFilesystemScanner.kt:554), so a
            // root-level null-cursor dir CAN appear in (cachedDirKeys - enumeratedDirKeys). For root-level
            // null-cursor dirs this subtraction is the SOLE PROTECTION against wrong-delete. It is NOT
            // merely defence-in-depth; it is load-bearing for the root-dir case. Legitimate-empty dirs
            // carry no rows so subtracting them costs nothing in any case (LR7).
            //
            // WARNING: do NOT use cursorConsumed=false for the null-cursor case (naive approach). That would
            // DROP the dir from enumeratedDirKeys → it enters staleDirKeys → rows DELETED.
            // The correct mechanism keeps cursorConsumed=true (stays in enumeratedDirKeys) AND
            // records the dir in nullCursorDirs (subtracted here before the health filter).
            val nullCursorDirs: Set<com.voxmachinaaudio.player.data.scan.DirKey> =
                scanResult.nullCursorDirs
            val staleDirKeys: Set<com.voxmachinaaudio.player.data.scan.DirKey> =
                ((cachedDirKeys - enumeratedDirKeys) - nullCursorDirs).filter { dirKey ->
                    claimedByHealthyRoot(dirKey, healthyRoots, allGrantedRootKeys)
                }.toSet()
            // FS-row deletion candidates: rows whose DirKey is in staleDirKeys.
            val dirGranularCandidateForDeletion: Set<Long> = if (staleDirKeys.isEmpty()) {
                emptySet()
            } else {
                songDao.allFilesystemDirKeys()
                    .asSequence()
                    .filter {
                        com.voxmachinaaudio.player.data.scan.DirKey(it.treeAuthority, it.parentDocId) in staleDirKeys
                    }
                    .map { it.id }
                    .toSet()
            }

            // Per-file reconciliation within dirs
            // that SURVIVE this cycle (still enumerated) but lost an individual file. The
            // dir-granular pass above only prunes rows whose whole DirKey vanished from
            // enumeration; a dir that is still present never enters staleDirKeys even if one
            // of its files was deleted. This stage closes that gap at file granularity.
            //
            // Eligible-dir gate — per-file-prune a dir ONLY IF it is in walkedDirs (
            // proof its children were actually enumerated this cycle — a cache-hit-skipped
            // dir's zero ScanItems prove nothing about its real contents) AND not in
            // nullCursorDirs AND claimedByHealthyRoot. walkedDirs membership ALONE
            // is NOT sufficient — both conditions are required together.
            val eligibleFileDirs: Set<com.voxmachinaaudio.player.data.scan.DirKey> =
                (scanResult.walkedDirs - nullCursorDirs).filter { dirKey ->
                    claimedByHealthyRoot(dirKey, healthyRoots, allGrantedRootKeys)
                }.toSet()
            val perFileCandidateForDeletion: Set<Long> = if (eligibleFileDirs.isEmpty()) {
                emptySet()
            } else {
                // Enumerated file identities this cycle, grouped by DirKey. Identity is the
                // synthetic PK derived byte-for-byte from documentUri.toString() — matching
                // the ingest path exactly (`:4762` above); no
                // Uri.normalizeScheme()/re-encoding.
                val enumeratedIdentitiesByDir: Map<com.voxmachinaaudio.player.data.scan.DirKey, Set<Long>> =
                    scanResult.items
                        .groupBy { com.voxmachinaaudio.player.data.scan.DirKey(it.treeAuthority, it.parentDocId) }
                        .mapValues { (_, items) ->
                            items.mapTo(HashSet()) {
                                FilesystemScanPolicy.syntheticId(it.documentUri.toString())
                            }
                        }
                // Cached FS rows grouped by the same DirKey. Read at the same
                // pipeline point the dir-granular pass reads allFilesystemDirKeys() (above) —
                // i.e. AFTER the repossession/upsert block has committed, so a just-migrated
                // row is seen under its new key, not pruned as stale.
                songDao.allFilesystemDirKeys()
                    .asSequence()
                    .map { row -> row to com.voxmachinaaudio.player.data.scan.DirKey(row.treeAuthority, row.parentDocId) }
                    .filter { (_, dirKey) -> dirKey in eligibleFileDirs }
                    .filter { (row, dirKey) -> row.id !in enumeratedIdentitiesByDir[dirKey].orEmpty() }
                    // Data-corruption race (constructor's own
                    // `writeBackLock` KDoc) — a row whose document is CURRENTLY held by
                    // TagWriteBackOrchestrator's crash-atomic swap is transiently absent
                    // from this cycle's enumeration for a reason that has nothing to do
                    // with genuine deletion (the swap's own delete-original step). Exclude
                    // it from the deletion-candidate set entirely; the write path's own
                    // re-read (post-swap) re-inserts/repossesses the row once the lock
                    // releases, so there is nothing here to correct once unlocked either —
                    // simply never a candidate while locked.
                    .filter { (row, _) -> writeBackLock?.isLocked(row.uri) != true }
                    .map { (row, _) -> row.id }
                    .toSet()
            }

            // Same candidate set both passes feed — subject to the SAME fsHealth.healthy
            // gate, chunked deleteFilesystemByIds, and deleteArtFiles (§3 step 4).
            val candidateForDeletion: Set<Long> = dirGranularCandidateForDeletion + perFileCandidateForDeletion

            val fsHealth = filesystemHealth(scanResult.items, candidateForDeletion)
            if (fsHealth.healthy && candidateForDeletion.isNotEmpty()) {
                candidateForDeletion.toList()
                    .chunked(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS)
                    .forEach { chunk -> songDao.deleteFilesystemByIds(chunk) }
                deleteArtFiles(candidateForDeletion)
                Log.i(TAG, "SAF sync: ${candidateForDeletion.size} stale FS rows deleted " +
                    "(${staleDirKeys.size} dir(s) no longer enumerated, " +
                    "${perFileCandidateForDeletion.size} per-file residue in " +
                    "${eligibleFileDirs.size} walked dir(s))")
            } else if (!fsHealth.healthy) {
                Log.w(TAG, "SAF sync: deletion pass skipped — ${fsHealth.reason} " +
                    "(candidates=${candidateForDeletion.size})")
            }

            // Dir-cache upsert: composite (treeAuthority, parentDocId, latestMtime).
            val dirUpserts = scanResult.visitedDirs.map { (key, mtime) ->
                ScanDirCacheEntity(
                    treeAuthority = key.treeAuthority,
                    parentDocId = key.parentDocId,
                    latestMtime = mtime,
                )
            }
            if (dirUpserts.isNotEmpty()) songDao.upsertDirCache(dirUpserts)
        } finally {
            // Re-arm seam — consolidated fire for all three admission-
            // creating write paths in this function, reduced through the pure
            // [shouldRearmAdmission] extraction so
            // the decision is unit-testable in isolation. Runs whether the
            // inner try completed normally or a later statement is about to
            // throw past this point into the outer catch below; the throw
            // itself is NOT swallowed here.
            if (shouldRearmAdmission(safUpsertCommitted, dedupRepossessCommitted, docidRepossessCommitted)) {
                nudgeEnrichmentAdmissionWatermarks()
            }
        }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "syncFilesystem: unexpected failure — ${e.message}")
        }
    }


    /**
     * Single-document ingest — the primitive [com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort.Real]
     * calls after a tag write's crash-atomic swap. Re-reads ONE SAF
     * document into a fresh [SongEntity] and upserts it, WITHOUT running
     * [recomputeAlbumIdentities], the dedup/album-identity-recompute machinery,
     * or any dir-cache / stale-delete pass [syncFilesystem] runs — see the
     * note below for why.
     *
     * The caller is [TagWriteBackOrchestrator]'s post-swap re-read step.
     *
     * **Why no grouping/dedup here.** A tag write changes ONE
     * file's own metadata; it does not add, remove, or move library
     * membership, and no OTHER row's album/dedup identity depends on this
     * file's tags having changed. [syncFilesystem]'s grouping/dedup machinery
     * ([recomputeAlbumIdentities], the sidecar-cultured dedup gate, the
     * dir-cache stale-delete sweep) exists to reconcile membership and
     * identity ACROSS the WHOLE library after a scan may have added, removed,
     * or relocated an unknown number of rows — running any of it here, for a
     * single explicitly-known write, would impose a library-wide side effect
     * on every tag write that neither the write itself nor its caller
     * ([TagWriteBackOrchestrator]) ever asked for. The caller needs
     * only the OBSERVED `songId` this ONE document now resolves to (observed,
     * never a guess, never a fingerprint-match prediction). If the album this
     * file belongs to genuinely needs re-grouping after an artist/album-field
     * tag write, that is a SEPARATE, explicitly-scoped follow-on this seam
     * deliberately does not attempt.
     *
     * **Reuse, not duplication.** Resolves [documentUri] to a [ScanItem] via
     * [SafFilesystemScanner.discoverSingleDocument] (or
     * [singleDocumentScannerOverride] in tests), then feeds it through
     * [mediaAnnalist]'s OWN `buildEntity` — the same per-file extractor
     * cascade [syncFilesystem]'s full walk uses, so a re-read produces an
     * identically-shaped [SongEntity] to what a full rescan would have built
     * for the same document. The resulting entity's PRIMARY KEY is
     * deterministic ([FilesystemScanPolicy.syntheticId] of the document URI
     * string) — this method reads `entity.id` directly as the observed
     * `songId`; there is no separate "find the row I just wrote" query.
     *
     * **Docid-rotation handling (reused, not reinvented).** The swap's
     * `finalDisplayName` restores the file's ORIGINAL name in the SAME parent
     * directory, so the new entity's `(canonicalLocation, fileName)` key is
     * IDENTICAL to the pre-write row's — but on an opaque-docId authority, the
     * provider MAY issue the promoted document a genuinely different docId
     * (and therefore a different synthetic PK) than the one deleted, exactly
     * the SAF-provider docid-rotation case [SongDao.repossessCanonicalKeyAndUpsert]
     * already exists for. This method
     * checks [SongDao.findAnyRowHoldingCanonicalKey] before upserting: if a
     * DIFFERENT-id row already holds this `(canonicalLocation, fileName)` key,
     * it is repossessed (its `song_split_override`, if any, transfers)
     * atomically with the new upsert, exactly as [syncFilesystem]'s own
     * docid-rotation branch does; otherwise this is a plain upsert (same
     * docId reused, or first-ever sighting of this key).
     *
     * Returns the newly-observed [SongEntity] (its `id` is
     * [com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort.ReReadResult.Found.newSongId]),
     * or null when: [context] is null (test path), [documentUri] no longer
     * resolves (SAF query miss, revoked grant, provider gone, non-audio
     * result), or [mediaAnnalist.buildEntity] itself fails (FD open failure
     * with no recoverable fallback).
     */
    internal open suspend fun reReadSingleDocument(documentUri: Uri): SongEntity? {
        val ctx = context ?: return null
        val safScanner = singleDocumentScannerOverride ?: SafFilesystemScanner(ctx)
        val scanItem = safScanner.discoverSingleDocument(documentUri) ?: return null
        val entity = mediaAnnalist.buildEntity(scanItem) ?: return null

        val staleHolder = songDao.findAnyRowHoldingCanonicalKey(
            entity.canonicalLocation,
            entity.fileName,
            entity.id,
        )
        // A write-back re-read of a 2.4 row (a TrueHD .mka) can be the
        // first store of its codec, ahead of the background pass; the same one rule as the pass and the SAF batch.
        if (entity.codec in RELEASED_LOUDNESS_CODECS &&
            firstStoresReleasedLoudnessCodec(songDao.findSongById(entity.id)?.codec, entity.codec)
        ) {
            readmitChangedSongs(listOf(entity.id))
        }
        if (staleHolder != null) {
            songDao.repossessCanonicalKeyAndUpsert(staleHolder.id, staleHolder.sourceType, entity)
        } else {
            songDao.upsert(listOf(entity))
        }
        // Re-arm seam (see nudgeEnrichmentAdmissionWatermarks' own
        // KDoc) — a write-back re-read always commits a fresh/updated row
        // (either branch above), and the just-written tags may have just
        // become usable admission-candidate keys.
        nudgeEnrichmentAdmissionWatermarks()
        return entity
    }


    /**
     * General identity-recompute sweep — widens the 0L-backfill (single-field zero-detect,
     * one-time-until-fixed) into a cohort-aware `albumId` re-key that runs on EVERY
     * [syncFilesystem] call. Recomputes `albumId` for BOTH [SongEntity.SOURCE_FILESYSTEM]
     * rows (via the 3-arg [FilesystemScanPolicy.syntheticAlbumId] overload) AND
     * [SongEntity.SOURCE_MEDIASTORE] rows (retiring their OS `ALBUM_ID` reliance onto the
     * SAME synthetic function).
     *
     * **Deferred-until-cohort-complete:** only visits (album, identity-artist) cohorts
     * where every row carries a non-null [SongEntity.lastEnrichedDateModified] — see
     * [SongDao.identityRecomputeCandidates] KDoc for the completeness-query shape. A
     * permanently-failing row holds its whole cohort at the collapsed (non-discriminated) identity
     * forever; this sweep never thrashes a partial cohort.
     *
     * **Discriminator cascade (pure five-tag), resolved PURELY PER-TRACK, no cohort-wide
     * borrowing:**
     *  1. Each track's resolved discriminator is the first NON-BLANK value it carries, in
     *     cascade rank order (albumMbid → albumBarcode → albumMedia → albumVersion →
     *     albumCatalogNumber).
     *  2. **No blank-fill.** A blank at any rank is
     *     never filled from a cohort-wide value; the track falls straight through to the
     *     next rank. A blank tag is the absence of a witness, not an invitation to fabricate
     *     one — partial/inconsistent tagging is allowed to fracture the album; this is a tag
     *     problem, not the Engine's problem.
     *  3. Tracks with no discriminator after step 1 fall through to the 2-field key
     *     (empty-discriminator path — byte-identical to the key without a discriminator).
     *
     * See [resolveTrackDiscriminator] for the per-row implementation.
     *
     * **No consistent-year rung:** the cascade does not fall through to `releaseYear`.
     * Such a rung would never produce an edition split in practice — a genuine multi-edition
     * cohort has disagreeing years (the whole point of being different editions), which
     * disqualifies the rung and collapses the cohort anyway; a single-year cohort has no
     * second edition to split FROM — while it would churn `albumId` for every
     * consistent-year album in the library on every sync (a library-wide Sanctum-desync
     * blast radius via denormalized `sanctum_events.albumId`) for zero splitting benefit.
     *
     * Tracks that resolve to the SAME (possibly-empty) discriminator value land on the SAME
     * `albumId` (same album); tracks resolving to a DIFFERENT value split onto a DIFFERENT
     * `albumId` (distinct album).
     *
     * **Cohort-level absence subsumption.** For a row with NO resolved discriminator
     * ([resolveTrackDiscriminator] returns `null`): within a cohort, a bare row is subsumed onto the
     * cohort's SINGLE distinct non-null discriminator value, if there is exactly one (null ⊑ d) — it is treated
     * as compatible with that edition rather than as its own distinct (empty-key) edition. If
     * the cohort carries TWO OR MORE distinct non-null discriminator values, subsumption does
     * NOT apply — that is a genuine conflict between editions, and bare rows fall back to the
     * plain (null) path, fail-closed: no bare row is ever guessed onto one edition over another.
     * No discriminator value is ever written to a row or column; the subsumption exists purely
     * in this sweep's keying rule, is recomputed from scratch every sync (derive-don't-latch,
     * same discipline as the rest of this function), and reverses cleanly the moment a cohort
     * gains a second distinct discriminator (a bare row that once subsumed onto a single edition
     * deterministically reverts to the null path — see the sweep's tests for the churn case).
     * [resolveTrackDiscriminator] itself stays a pure
     * per-track function; the subsumption lives here, in the per-cohort loop, only.
     *
     * **Idempotent:** [FilesystemScanPolicy.syntheticAlbumId] is a pure hash of stable
     * inputs; re-running this sweep against an unchanged cohort recomputes the identical
     * `albumId`s. The write lands via [SongDao.batchUpdateAlbumIds] (one
     * `@Transaction`, one [allSongs] Flow re-emission). **Two call sites, two generation-bump
     * stories:** the original call from inside
     * [syncFilesystem] runs BEFORE the unconditional `_scanGeneration.update` in [sync], so
     * that site's write is automatically covered by the existing post-`syncFilesystem`
     * generation bump — no additional plumbing required there. The SECOND call site, added
     * inside [fireEnrichmentIfCandidates] (mutex-guarded, post-`enrichTagsParallel`), sits
     * AFTER that generation bump has already fired for the session; its write is instead
     * covered by [allSongs]' own Flow re-emission from [SongDao.batchUpdateAlbumIds] directly
     * (Room's `@Transaction`/Flow observation does not depend on `_scanGeneration` to notify
     * collectors) — currently benign, but a reader must not assume the post-`syncFilesystem`
     * generation bump covers BOTH sites. Playback is never disturbed: the queue and
     * `PlaybackSourceResolver` key on URI/songId, never on `albumId`.
     */
    private suspend fun recomputeAlbumIdentities() {
        val candidates = songDao.identityRecomputeCandidates()
        if (candidates.isEmpty()) return

        // Cohort key MUST fold to the SAME equivalence classes that
        // FilesystemScanPolicy.syntheticAlbumId hashes on — both route through the shared
        // [foldForIdentity] (`trim()` + `lowercase(Locale.ROOT)` + NFD-strip of combining
        // diacritics). If the key folded NARROWER
        // than the hash, a variant cohort (`"Greatest Hits"`/`"GREATEST HITS"`, or
        // `"Tiësto"`/`"Tiesto"`) would fracture into two cohorts here even though the hash
        // collapses them to ONE — the spurious post-update SPLIT this sweep cures. (Convergence
        // survives even if this key were left narrower: each sub-cohort's representative is
        // re-folded by syntheticAlbumId internally, so both resolve to the same albumId anyway;
        // routing this key through the same fold keeps the invariant literally true and avoids
        // needlessly visiting two cohorts.) The identity-artist cascade
        // (`albumArtist?.trim()?.takeUnless{blank} ?: artist`) selects WHICH string is the
        // identity artist first; the fold then normalizes it. The folded key is used ONLY for
        // grouping — the ORIGINAL album/identityArtist strings are carried into the hash (which
        // re-folds internally anyway, so its input form is immaterial).
        val cohorts = candidates.groupBy { row ->
            val identityArtist = row.albumArtist?.trim()?.takeUnless { it.isBlank() } ?: row.artist
            row.album.foldForIdentity() to identityArtist.foldForIdentity()
        }

        val updates = mutableMapOf<Long, Long>()
        for ((_, rows) in cohorts) {
            // Hash the ORIGINAL (un-folded) strings from a representative row — the hash
            // trims+lowercases internally, so the representative's case is immaterial, and
            // all rows in this cohort share the same folded (album, identity-artist) class.
            val representative = rows.first()
            val album = representative.album
            val identityArtist =
                representative.albumArtist?.trim()?.takeUnless { it.isBlank() } ?: representative.artist
            // Cohort-level absence subsumption.
            // A bare (no-discriminator) track is compatible with its cohort's SINGLE distinct
            // non-null discriminator (null ⊑ d); two+ distinct values still conflict and bare
            // rows fall back to the null path fail-closed. See recomputeAlbumIdentities KDoc.
            val distinctDiscs = rows.mapNotNull { resolveTrackDiscriminator(it) }
                .map { it.trim().lowercase(Locale.ROOT) }
                .distinct()
            val subsumed = distinctDiscs.singleOrNull()
            for (row in rows) {
                val discriminator = resolveTrackDiscriminator(row) ?: subsumed
                val newAlbumId = FilesystemScanPolicy.syntheticAlbumId(album, identityArtist, discriminator)
                if (newAlbumId != row.albumId) {
                    updates[row.id] = newAlbumId
                }
            }
        }

        if (updates.isNotEmpty()) {
            songDao.batchUpdateAlbumIds(updates)
        }
    }

    /**
     * Resolve a single track's discriminator as a PURE FUNCTION of that row's own tag
     * fields — no cohort parameter, no cross-row borrowing. Returns the first non-blank value
     * across the cascade rank order (albumMbid → albumBarcode → albumMedia → albumVersion →
     * albumCatalogNumber), trimmed, or `null` if all ranks are blank/absent (the
     * empty-discriminator path).
     *
     * **Rank 2 — `albumBarcode`.** MBID and
     * barcode are the release-unique identifier tier; the remaining ranks are attribute
     * discriminators. Inserted directly below MBID: when both are present they typically
     * agree, and the highest-authority-wins rule (see within-track rank priority, below) makes MBID's win
     * benign; barcode's payoff is the MBID-absent file, where it becomes the top
     * release-unique witness. No blank-fill, no cohort borrow at this rank either.
     *
     * **No blank-fill.**
     * A blank at any rank is never filled from a sibling
     * row's value at that rank — a blank tag is the absence of a witness, and the Engine does
     * not fabricate one on its behalf. Partial/inconsistent tagging is therefore allowed to
     * FRACTURE an album into multiple editions; this is the outcome dictated by the track's
     * own tags, not a defect (a tag problem).
     *
     * **Within-track rank priority is intentional and sound.** A track carrying
     * BOTH a higher-rank tag (e.g. MBID) and a distinct lower-rank tag (e.g. MEDIA) resolves
     * to the higher rank — every value consulted is this track's OWN genuine witness, and
     * selecting the highest-authority one is a deterministic policy choice, not fabrication.
     *
     * **No case/whitespace folding here — the hash owns it.** The returned value is passed
     * VERBATIM (only trimmed) to [FilesystemScanPolicy.syntheticAlbumId], which trims and
     * lowercases internally. Two case-variant tracks (`"Vinyl"` / `"vinyl"`) therefore still
     * resolve to DIFFERENT discriminator strings here yet still hash to the SAME `albumId` —
     * the hash's own fold unifies them.
     *
     * Pure function over a single row — no I/O, no DB access — isolated for unit testability
     * (`LibrarySyncManagerIdentityRecomputeTest`).
     *
     * **This function stays pure per-track and
     * never fabricates a value.** But its caller, [recomputeAlbumIdentities],
     * applies a COHORT-LEVEL subsumption rule on top of this function's `null` return:
     * a bare row that resolves `null` HERE may still be
     * keyed onto a sibling row's discriminator one level up, if the cohort has exactly one
     * distinct non-null discriminator. See [recomputeAlbumIdentities] KDoc for the full rule.
     * Read this function's "partial/inconsistent tagging is allowed to FRACTURE an album" claim
     * with that rule in mind — it is not true unconditionally for every mixed-tagging
     * cohort, only for cohorts with two or more distinct non-null discriminator values.
     */
    internal fun resolveTrackDiscriminator(row: SongDao.IdentityRecomputeCandidate): String? {
        val cascadeRanks: List<(SongDao.IdentityRecomputeCandidate) -> String?> = listOf(
            { it.albumMbid },
            { it.albumBarcode },
            { it.albumMedia },
            { it.albumVersion },
            { it.albumCatalogNumber },
        )
        return cascadeRanks.firstNotNullOfOrNull { rankSelector ->
            rankSelector(row)?.trim()?.takeUnless { it.isBlank() }
        }
    }

    /**
     * Build the discovered-file map with collision detection.
     *
     * On the astronomically improbable event of an FNV-1a collision between two distinct
     * file paths, the second file is skipped with a warning log. The first file's entry
     * is preserved unmodified. Using a collision-detecting loop here rather than
     * [associateBy] (which silently keeps the last entry) ensures the first file wins and
     * the caller is informed.
     *
     * [idFn] is injectable for unit-testing the collision path without manufacturing a
     * real hash collision. Production callers use the default.
     */
    internal fun buildDiscoveredMap(
        files: List<File>,
        idFn: (File) -> Long = { FilesystemScanPolicy.syntheticId(it.absolutePath) },
    ): Map<Long, File> {
        val map = mutableMapOf<Long, File>()
        for (file in files) {
            val id = idFn(file)
            val existing = map[id]
            if (existing != null) {
                Log.w(TAG, "Filesystem sync: synthetic ID collision — skipping '${file.absolutePath}' " +
                    "(collides with '${existing.absolutePath}', id=$id)")
            } else {
                map[id] = file
            }
        }
        return map
    }

    /**
     * Build the volume root floor via three independent witnesses unioned with dedup:
     * (A) `getExternalFilesDirs` strip-at-`/Android/`; (B) `StorageManager.storageVolumes`
     * MOUNTED-state-filtered; (C) `MediaStore.getExternalVolumeNames` resolved via UUID.
     * Each witness wrapped in `runCatching` so OEM-specific failure of one does not collapse
     * the floor. If all three yield empty, falls back to `Environment.getExternalStorageDirectory()`.
     * Cancellation re-thrown from every witness.
     *
     * Union semantics: all three witnesses always run; results unioned via [LinkedHashSet] dedup.
     * The Environment fallback fires only when the union is empty after all three.
     * Insertion order in the result preserves witness order A → B → C → fallback.
     *
     * **Currently has no production callers (reserved).** The function (+ its
     * private helper [resolveVolumeNameToPath]) is kept in production code for a
     * future MediaStoreLeg or SafLeg that needs volume-root enumeration once sundered out of `LibrarySyncManager`;
     * the three-witnesses contract is the canonical implementation —
     * cheaper to preserve than to reconstruct from requirements. The dedicated test
     * suite at [LibrarySyncManagerThreeWitnessesTest] is @Ignore-pending-androidTest-
     * migration; resurrection unblocks the test surface.
     *
     * Before wiring a new leg to this, read the test
     * KDoc's "Resurrection path" section.
     */
    private fun extractVolumeRoots(): List<String> {
        val roots = LinkedHashSet<String>()  // union with dedup, preserve insertion order

        // Witness A — getExternalFilesDirs (current source). Throws SecurityException
        // on certain OEM-DAP ROMs; isolated.
        runCatching {
            context!!.getExternalFilesDirs(null).forEach { dir ->
                dir ?: return@forEach
                val androidIdx = dir.absolutePath.indexOf("/Android/")
                if (androidIdx > 0) roots += dir.absolutePath.substring(0, androidIdx)
            }
        }.onFailure {
            if (it is CancellationException) throw it  // re-throw structured-cancellation
            Log.w(TAG, "Witness A (getExternalFilesDirs) failed: ${it.message}")
        }

        // Witness B — StorageManager.storageVolumes. MOUNTED-only filter (race
        // defense). Per-volume access test deferred to walker (avoids racy pre-check).
        runCatching {
            val sm = context!!.getSystemService(Context.STORAGE_SERVICE)
                    as android.os.storage.StorageManager
            sm.storageVolumes.forEach { volume ->
                if (volume.state != android.os.Environment.MEDIA_MOUNTED) return@forEach
                val dir: File? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    volume.directory
                } else if (volume.isPrimary) {
                    android.os.Environment.getExternalStorageDirectory()
                } else null
                dir?.absolutePath?.let { roots += it }
            }
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "Witness B (StorageManager.storageVolumes) failed: ${it.message}")
        }

        // Witness C — MediaStore.getExternalVolumeNames (API 29+).
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                MediaStore.getExternalVolumeNames(context!!).forEach { volName ->
                    resolveVolumeNameToPath(volName)?.let { roots += it }
                }
            }.onFailure {
                if (it is CancellationException) throw it
                Log.w(TAG, "Witness C (MediaStore.getExternalVolumeNames) failed: ${it.message}")
            }
        }

        // Final fallback — Environment.getExternalStorageDirectory (always available).
        if (roots.isEmpty()) {
            runCatching {
                android.os.Environment.getExternalStorageDirectory()?.absolutePath?.let { roots += it }
            }.onFailure { if (it is CancellationException) throw it }
        }

        if (roots.isEmpty()) {
            Log.w(TAG, "extractVolumeRoots: ALL THREE WITNESSES YIELDED ZERO. " +
                "device=${Build.MANUFACTURER}/${Build.MODEL}/${Build.VERSION.SDK_INT} " +
                "fingerprint=${Build.FINGERPRINT}")
        }
        return roots.toList()
    }

    /**
     * Resolve a MediaStore volume name to its filesystem root path.
     *
     * For [MediaStore.VOLUME_EXTERNAL_PRIMARY], returns the primary external storage root.
     * For non-primary volumes (UUID-named), resolves via [StorageManager] UUID lookup.
     * Returns null if the volume cannot be resolved (e.g. pre-API-30 non-primary volumes).
     */
    private fun resolveVolumeNameToPath(volName: String): String? {
        if (volName == MediaStore.VOLUME_EXTERNAL_PRIMARY) {
            return android.os.Environment.getExternalStorageDirectory()?.absolutePath
        }
        // Non-primary: resolve via StorageManager UUID lookup; pre-API-30 cannot resolve.
        return runCatching {
            val sm = context!!.getSystemService(Context.STORAGE_SERVICE)
                    as android.os.storage.StorageManager
            sm.storageVolumes.firstOrNull { vol ->
                vol.uuid?.equals(volName.removePrefix("external_"), ignoreCase = true) == true
            }?.let { vol ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
                    vol.state == android.os.Environment.MEDIA_MOUNTED) {
                    vol.directory?.absolutePath
                } else null
            }
        }.onFailure { if (it is CancellationException) throw it }.getOrNull()
    }


    /**
     * Captures the result of a single per-sync MediaStore version acquisition attempt.
     *
     * [versionMap]: populated for volumes whose [MediaStore.getVersion] succeeded.
     * [acquisitionFailed]: true if ANY exception occurred during acquisition (full failure
     *   on [MediaStore.getExternalVolumeNames], or partial failure on a per-volume
     *   [MediaStore.getVersion]). Distinct from "genuine no-volumes-present" case.
     */
    internal data class VersionAcquisition(
        val versionMap: Map<String, String>,
        val acquisitionFailed: Boolean,
    )

    /**
     * Result of [mediaStoreHealth] predicate.
     *
     * [healthy]: whether the MS-diff block may proceed.
     * [reason]: diagnostic string (log + test assertion).
     * [currentVersionMap]: version map captured this sync; reused for persist after diff.
     * [lastSeenMap]: persisted baseline read during predicate evaluation; threaded to the
     *   persist block so the conditional-write comparison uses the same value without a
     *   second DataStore read (eliminates TOCTOU window).
     */
    private data class MediaStoreHealth(
        val healthy: Boolean,
        val reason: String,
        val currentVersionMap: Map<String, String>,
        val lastSeenMap: Map<String, String>,
    )

    /**
     * Result of [filesystemHealth] predicate.
     *
     * [healthy]: whether FS-phase deletion and dir-cache write may proceed.
     * [reason]: diagnostic string (log + test assertion).
     */
    private data class FilesystemHealth(val healthy: Boolean, val reason: String)

    /**
     * Acquire per-volume MediaStore version tokens in a single IPC pass.
     *
     * `suspend fun` — cancellation observable per-volume via `coroutineContext.ensureActive()`
     * at the top of each loop iteration. [CancellationException] thrown by [ensureActive] is
     * re-thrown from each [runCatching] block per LSM:621/661/1256 precedent. If sync() is
     * cancelled mid-acquisition (after volume A but before volume B), the next iteration's
     * [ensureActive] throws [CancellationException], which propagates correctly.
     *
     * Single call per sync (no double IPC; the captured result is reused for
     * both predicate evaluation and persist-after-diff, feeding the mutation-detection arm (b)
     * and the acquisition-failure arm (g) of [mediaStoreHealth]).
     *
     * Returns a [VersionAcquisition] whose [VersionAcquisition.acquisitionFailed] flag is
     * set if ANY exception occurs — full failure on [MediaStore.getExternalVolumeNames] or
     * partial failure on a per-volume [MediaStore.getVersion]. Distinct from the "no volumes
     * present" case (empty map, acquisitionFailed = false).
     *
     * Exposed as `internal open` to allow test harnesses to inject specific
     * [VersionAcquisition] results (full acquisition failure, partial failure, empty-but-ok)
     * without requiring real Android static calls. The production implementation uses
     * [MediaStore.getExternalVolumeNames] and per-volume [MediaStore.getVersion].
     */
    internal open suspend fun acquireMediaStoreVersionMap(): VersionAcquisition {
        var acquisitionFailed = false
        val map = mutableMapOf<String, String>()

        // Step 1: enumerate volumes. Failure here = full acquisition failure.
        val volumes: Set<String> = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                MediaStore.getExternalVolumeNames(context!!)
            } else {
                setOf(MediaStore.VOLUME_EXTERNAL)  // pre-API-29 single-volume
            }
        }.onFailure {
            if (it is CancellationException) throw it
            acquisitionFailed = true
            Log.w(TAG, "acquireMediaStoreVersionMap: getExternalVolumeNames failed: ${it.message}")
        }.getOrDefault(emptySet())

        // Step 2: per-volume version. Failure on any single volume = partial acquisition failure.
        // coroutineContext.ensureActive() at the top of each iteration makes cancellation
        // observable per-volume (debugger F7). The runCatching re-throw below defends
        // against runCatching swallowing the ensureActive CancellationException.
        for (vol in volumes) {
            coroutineContext.ensureActive()
            runCatching {
                MediaStore.getVersion(context!!, vol)
                    ?.let { ver -> map[vol] = ver }
                // null return is a no-op (no version known for this volume; does not by itself
                // mark the whole acquisition as failed).
            }.onFailure {
                if (it is CancellationException) throw it
                acquisitionFailed = true
                Log.w(TAG, "acquireMediaStoreVersionMap: getVersion('$vol') failed: ${it.message}")
            }
        }

        return VersionAcquisition(map.toMap(), acquisitionFailed)
    }

    /**
     * Evaluate whether the MediaStore source is healthy enough to allow the MS-diff block.
     *
     * Arms evaluated in cascade order — IPC-failure (c) → suspicious-zero (a) →
     * acquisition-failure (g) → volume-vanished (h) → no-baseline (e) →
     * version-mismatch (b)/(f) → healthy. Each arm covers a distinct failure mode;
     * together they exhaust the "cannot positively re-confirm absence" space.
     *
     * The acquisition-failure arm (g) sits BEFORE the volume-vanished arm (h): if
     * acquisitionFailed=true the volume set may be incomplete due to the failure (not
     * legitimate removal), so (g) wins. Arm (h) fires only when acquisition succeeded
     * but a previously-known volume is absent from the current map.
     *
     * The acquisition-failure arm (g) also sits BEFORE the mismatch arm (b)/(f) because
     * mismatch evaluation requires a non-empty acquisition map; without this ordering, an
     * empty [VersionAcquisition.versionMap] would fall through to the vacuously-false
     * `.any{}` predicate and produce a false-healthy result.
     *
     * [librarySyncRuntimeStore] reads wrapped in `runCatching` with empty-map default for
     * Direct Boot / DataStore corruption defense.
     *
     * [lastSeenMap] is threaded into the returned [MediaStoreHealth] so the persist block
     * can compare without a second DataStore read.
     */
    private suspend fun mediaStoreHealth(
        mediaStoreIds: Set<Long>,
        cachedIds: Set<Long>,
        msQueryIpcFailed: Boolean,
    ): MediaStoreHealth {
        val acquisition = acquireMediaStoreVersionMap()

        // Read persisted baseline; Direct Boot defense — runCatching with healthy default.
        val lastSeenMap: Map<String, String> = runCatching {
            librarySyncRuntimeStore?.lastSeenMediaStoreVersionMap() ?: emptyMap()
        }.onFailure {
            if (it is CancellationException) throw it
            Log.w(TAG, "lastSeenMediaStoreVersionMap read failed " +
                "(Direct Boot? DataStore corruption?): ${it.message}")
        }.getOrDefault(emptyMap())

        return when {
            // (c) MS query IPC failure — null cursor. Cannot positively confirm absence.
            msQueryIpcFailed ->
                MediaStoreHealth(false, "ms-ipc-failed-null-cursor", acquisition.versionMap, lastSeenMap)

            // (a) Empty in the presence of cached rows — suspicious zero.
            mediaStoreIds.isEmpty() && cachedIds.isNotEmpty() ->
                MediaStoreHealth(false, "ms-zero-with-non-empty-cache", acquisition.versionMap, lastSeenMap)

            // (g) Version-acquisition failure with non-empty cache means mutation detection
            // is unreliable — cannot positively re-confirm absence. Distinct from arm (e):
            // (e) is "we have no baseline"; (g) is "we cannot observe the current state."
            // Arm (g) sits before (h): if acquisition failed, the volume set is incomplete
            // due to the failure (not legitimate removal) — arm (g) wins.
            acquisition.acquisitionFailed && cachedIds.isNotEmpty() ->
                MediaStoreHealth(false, "ms-version-acquisition-failed", acquisition.versionMap, lastSeenMap)

            // (h) Volume-vanished: acquisition succeeded but a volume previously known in
            // lastSeenMap is absent from the current acquisition map, AND cache is non-empty.
            // Cached rows may include rows from the vanished volume; cannot positively re-confirm
            // absence (volume removed, OEM stripped from enumeration, etc.). Preserve cache.
            // Placed after (g): fires only when acquisition succeeded (acquisitionFailed=false).
            (lastSeenMap.keys - acquisition.versionMap.keys).isNotEmpty() && cachedIds.isNotEmpty() ->
                MediaStoreHealth(
                    false,
                    "ms-volume-vanished: lost=${(lastSeenMap.keys - acquisition.versionMap.keys).joinToString(",")}",
                    acquisition.versionMap,
                    lastSeenMap,
                )

            // (e) DataStore-corruption / first-sync-after-restore defense:
            // persisted map empty AND we have cached MS rows → treat as unhealthy one cycle.
            lastSeenMap.isEmpty() && cachedIds.isNotEmpty() ->
                MediaStoreHealth(false, "ms-no-baseline-with-non-empty-cache", acquisition.versionMap, lastSeenMap)

            // (b)/(f) Per-volume mutation: ANY volume whose persisted version differs from
            // current is unhealthy. Volumes present in current but absent from persisted
            // (newly-mounted SD card) do NOT trigger unhealthy — treated as additive.
            // Note: vacuously-false on empty acquisition.versionMap, which is why arm (g)
            // above is structurally required.
            acquisition.versionMap.any { (vol, current) ->
                val persisted = lastSeenMap[vol]
                persisted != null && persisted != current
            } ->
                MediaStoreHealth(false, "ms-version-mismatch: " +
                    acquisition.versionMap.entries.joinToString(",") { (v, c) ->
                        "$v=${lastSeenMap[v] ?: "—"}→$c"
                    },
                    acquisition.versionMap,
                    lastSeenMap,
                )

            else -> MediaStoreHealth(true, "ok", acquisition.versionMap, lastSeenMap)
        }
    }

    // claimedByHealthyRoot extracted to data/saf/RootHealthPredicate.kt
    // as a top-level internal fun for testability — silent mass-delete or over-spare bug would
    // otherwise be invisible to integration tests. Call site below delegates to that function;
    // the hierarchicalAuthorities default keeps the LSM call site unchanged.
    private fun claimedByHealthyRoot(
        dirKey: com.voxmachinaaudio.player.data.scan.DirKey,
        healthyRoots: Set<com.voxmachinaaudio.player.data.saf.RootKey>,
        allGrantedRootKeys: List<com.voxmachinaaudio.player.data.saf.RootKey>,
    ): Boolean = com.voxmachinaaudio.player.data.saf.claimedByHealthyRoot(
        dirKey, healthyRoots, allGrantedRootKeys,
    )

    /**
     * Evaluate whether the filesystem source is healthy enough to allow FS-phase deletion
     * and dir-cache write.
     *
     * Protects the GLOBAL zero-discovery case: walker visited folders but found nothing in
     * any of them. Per-folder zero-discovery (some folders empty, some not) returns healthy
     * because the enumerated-folder filter handles per-folder deletion correctly.
     *
     * Per-root walker-health filtering already excludes DirKeys from failed-walk roots
     * upstream of this call — [claimedByHealthyRoot] narrows staleDirKeys
     * before [filesystemHealth] is consulted. This call remains as defense-in-depth for
     * the global zero-discovery case.
     *
     * [candidateForDeletion] is named to match the call-site variable.
     *
     * **Caveat:** the "per-folder zero-discovery is fine"
     * claim above holds for the **dir-granular** stale-delete pass only. It does NOT extend
     * to the file-granular per-file reconciliation stage (candidateForDeletion also folds in
     * per-file residue there) — a walked dir with zero enumerated items could otherwise be a
     * cache-skip artifact rather than a genuinely-emptied folder. File-granular safety comes
     * from the per-file diff running only over `walkedDirs` — dirs actually
     * re-walked this cycle — not from this global gate. This function remains a correct
     * global defense-in-depth backstop for both passes; it is just not, by itself,
     * sufficient reasoning for file-granular per-folder safety.
     */
    private fun filesystemHealth(
        discoveredItems: List<com.voxmachinaaudio.player.data.scan.ScanItem>,
        candidateForDeletion: Set<Long>,
    ): FilesystemHealth = when {
        // SAF-era reshape. Preserves the health-sentinel
        // protective semantics — global zero-discovery with non-empty deletion candidates
        // is almost certainly a transient SAF provider failure (revoked grant, OEM crash),
        // not a legitimate deletion event. Skip the deletion pass for this cycle.
        //
        // Per-root coverage is upstream (claimedByHealthyRoot in
        // data/saf/RootHealthPredicate.kt); this arm guards the all-roots-failed corner
        // only (legitimate SAF-system-wide transient). Two-scope defense-in-depth.
        discoveredItems.isEmpty() && candidateForDeletion.isNotEmpty() ->
            FilesystemHealth(false, "fs-zero-discovery-with-cached-rows-in-enumerated-folders")

        else -> FilesystemHealth(true, "ok")
    }


    /**
     * Query MediaStore for all music track IDs with DATE_MODIFIED for staleness detection.
     *
     * Returns `null` when the query fails — either [ContentResolver.query] returns a null
     * cursor (IPC failure — MediaProvider transient crash, Knox SecurityException) OR
     * the query THROWS [IllegalArgumentException] ("Volume external_primary not found" — the
     * volume is transiently unavailable during a remount/eject/boot race;
     * field crash on v2.0.2). The null return is distinct from an empty map (genuine
     * zero rows). Callers MUST handle null distinctly and must NOT treat it as an empty result set.
     *
     * The catch is scoped to the [ContentResolver.query] call ONLY — [Cursor.getColumnIndexOrThrow]
     * below also throws [IllegalArgumentException] and MUST stay fatal (a genuine missing-column
     * regression must surface as a crash, not be masked as a skipped diff).
     *
     * Internal-open for unit-test subclass override (testability seam).
     * Tests that override this method adopt the nullable return type.
     */
    internal open fun queryMediaStoreIdModified(): Map<Long, Long>? {
        val map = mutableMapOf<Long, Long>()
        // The raw query is extracted to [rawQueryMediaStoreIdModifiedCursor]
        // so the try/catch wraps the ContentResolver.query call ONLY. getColumnIndexOrThrow below
        // throws the same IllegalArgumentException type and MUST stay fatal — a genuine
        // missing-column regression must surface as a crash, not be masked as a skipped diff.
        val cursor = try {
            rawQueryMediaStoreIdModifiedCursor()
        } catch (e: IllegalArgumentException) {
            // MediaProvider throws "Volume external_primary not found" when the volume is
            // transiently unavailable (remount/eject/boot race). Route into the same
            // null=query-failure → msQueryIpcFailed → skip-destructive-diff contract as a null
            // cursor. Fail-closed (better stale than wrongly-deleted), matching the null-cursor
            // path and health arms (g)/(h). Field crash on v2.0.2.
            Log.w(TAG, "queryMediaStoreIdModified: MediaStore volume unavailable — treating as query failure", e)
            return null
        } ?: return null  // null cursor = IPC failure; distinct from genuine empty

        cursor.use {
            val idCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val modCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
            while (it.moveToNext()) {
                map[it.getLong(idCol)] = it.getLong(modCol)
            }
        }
        return map
    }

    /**
     * Raw MediaStore id/date-modified cursor — the [ContentResolver.query] call extracted as a
     * seam so [queryMediaStoreIdModified]'s try/catch wraps ONLY the query (not the cursor read),
     * and so tests can drive the throw/null/missing-column cases in pure JVM (mirrors the
     * [rawQueryMediaStoreSongs] seam).
     */
    internal open fun rawQueryMediaStoreIdModifiedCursor(): android.database.Cursor? =
        context!!.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            arrayOf(MediaStore.Audio.Media._ID, MediaStore.Audio.Media.DATE_MODIFIED),
            SELECTION,
            null,
            null,
        )

    /**
     * Query MediaStore for full song data, filtered to specific IDs.
     * Internal-open for unit-test subclass override (testability seam).
     *
     * Two test-seam roles: (a) override THIS method for Arbiter-routing
     * tests where you want to bypass the cursor-opening helper entirely
     * (e.g., `LibrarySyncManagerGate1Test`); (b) override `rawQueryMediaStoreSongs` ONE LAYER
     * BELOW for tests that must exercise `openMediaStoreSongsCursor`'s probe/latch/degrade behavior
     * (e.g., `LibrarySyncManagerForgivingQueryTest`,
     * `LibrarySyncManagerBoundCensusTest`). Overriding this method for those cases produces an
     * illusory test that bypasses the very code under test.
     *
     * **Implementation:** chunks `ids` into
     * slices of at most [FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS] and issues one
     * `($SELECTION) AND _ID IN (?,?,...)`-shaped IPC call per chunk via
     * [openMediaStoreSongsCursor]. IPC cost is proportional to `ids.size`, not total library
     * size. Cancellation-cooperative between chunks via [kotlinx.coroutines.ensureActive].
     */
    internal open suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> {
        if (ids.isEmpty()) return emptyList()

        val songs = mutableListOf<SongEntity>()
        // Sourced once per call (not per row)
        // and reused for every [CanonicalLocationSynthesizer.docIdForFilesystemPath]
        // invocation below — mirrors the [grantSnapshot] per-scan-cache idiom rather
        // than re-querying StorageManager per song row.
        val volumeSnapshotsForCoords = storageVolumeProvider.getStorageVolumes()
        for (chunk in ids.toList().chunked(FilesystemScanPolicy.SQLITE_MAX_BIND_PARAMS)) {
            coroutineContext.ensureActive()
            val placeholders = chunk.joinToString(",") { "?" }
            val selectionWithIn = "($SELECTION) AND ${MediaStore.Audio.Media._ID} IN ($placeholders)"
            val selectionArgs = chunk.map(Long::toString).toTypedArray()
            val cursor = openMediaStoreSongsCursor(selectionWithIn, selectionArgs) ?: continue

            cursor.use {
                val idCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val albumIdCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM_ID)
                val durationCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val dataCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)
                val dateAddedCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_ADDED)
                val dateModifiedCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                val mimeTypeCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.MIME_TYPE)
                val trackCol = it.getColumnIndexOrThrow(MediaStore.Audio.Media.TRACK)
                // SIZE column may be unavailable on some OEM builds; defensive lookup.
                val sizeCol = it.getColumnIndex(MediaStore.Audio.Media.SIZE)
                // YEAR: unconditional in PROJECTION; getColumnIndex tolerates absence on unusual OEMs.
                val yearCol = it.getColumnIndex(MediaStore.Audio.Media.YEAR)
                // Fidelity columns: string-literal projection, API 31+ only. getColumnIndex returns -1
                // on ContentProviders that don't expose them (API 29-30, most API 31-35 OEMs).
                val bitsCol = it.getColumnIndex("bits_per_sample")
                val rateCol = it.getColumnIndex("samplerate")
                // Canonical-location-synthesis inputs. Use
                // getColumnIndex (not -OrThrow) so OEM MediaProviders that strip these
                // degrade to DATA-parent synthesis instead of crashing the sync.
                val relPathCol = it.getColumnIndex(MediaStore.Audio.Media.RELATIVE_PATH)
                val volNameCol = it.getColumnIndex(MediaStore.Audio.Media.VOLUME_NAME)

                while (it.moveToNext()) {
                    val id = it.getLong(idCol)
                    // The raw OS ALBUM_ID is read ONLY to derive [albumArtUri] below — Android's
                    // MediaProvider content:// art URI scheme is keyed on ITS OWN album id, not
                    // ours, so albumArtUri MUST keep using this raw value (frozen, decoupled,
                    // do NOT change). SongEntity.albumId (the grouping/identity column) is
                    // computed via the SAME synthetic function the SAF path uses — see below.
                    val osAlbumIdForArtUriOnly = it.getLong(albumIdCol)
                    val filePath = it.getString(dataCol) ?: ""

                    // MediaStore TRACK encodes disc*1000+track (e.g., 2003 = disc 2, track 3).
                    // If raw < 1000, disc is 1. Zero or negative = unavailable.
                    val rawTrack = it.getInt(trackCol)
                    val trackNumber = if (rawTrack > 0) (rawTrack % 1000).let { if (it == 0) null else it } else null
                    val discNumber = if (rawTrack >= 1000) rawTrack / 1000 else null

                    // ALBUM_ARTIST available in MediaStore from API 30 (R) onward.
                    // Returns null on API 29 — field is retained in the model for future enrichment.
                    val albumArtist: String? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.R) {
                        val col = it.getColumnIndex(MediaStore.Audio.AudioColumns.ALBUM_ARTIST)
                        if (col >= 0) it.getString(col)?.takeIf { v -> v.isNotBlank() } else null
                    } else null

                    val rawDurationMs = it.getLong(durationCol)
                    // Forge-witnessed MIME correction — see [witnessedMimeType] KDoc. Closes the
                    // capable-tier asymmetry where Tier 1/2 rows persisted the raw OEM MIME unwitnessed
                    // (the dominant case: `.opus` mislabelled `audio/ogg`). Both downstream consumers
                    // (derivedBitDepth + the SongEntity.mimeType assignment) inherit the witnessed value.
                    val mimeTypeStr = witnessedMimeType(File(filePath).name, it.getString(mimeTypeCol))
                    // MediaStore cannot parse DSD container headers and returns 0 or negative.
                    // Extract the real duration from the container file at ingest time via Annalist.
                    // Note: if filePath is empty (DATA column inaccessible under scoped storage),
                    // the extraction is inert and the incapable-row Arbiter path will handle
                    // enrichment. This is an Android scoped-storage boundary; not testable at
                    // JVM level (requires a real ContentResolver — covered by instrumented tests only).
                    // Legacy DSF/DFF duration salvage via
                    // File-backed extractMetadata is not done here — MediaAnnalist's internal
                    // niche extractors are still File-typed. Re-extraction
                    // happens through buildFromMediaStoreSeed for incapable rows.
                    val durationMs = rawDurationMs

                    val resolvedArtist = (it.getString(artistCol) ?: "<unknown>").trim()
                    val resolvedAlbum = (it.getString(albumCol) ?: "<unknown>").trim()
                    // MediaStore-seeded rows
                    // receive a synthetic albumId via the SAME function the SAF path uses
                    // (FilesystemScanPolicy.syntheticAlbumId), NOT the raw OS ALBUM_ID. 2-arg
                    // baseline at this per-file ingest site — see MediaAnnalist.buildEntity's
                    // sibling KDoc; the discriminator-aware cohort re-key runs later in
                    // syncFilesystem's recomputeAlbumIdentities sweep, uniformly for both
                    // SOURCE_FILESYSTEM and SOURCE_MEDIASTORE rows.
                    val syntheticAlbumIdValue = FilesystemScanPolicy.syntheticAlbumId(
                        resolvedAlbum,
                        albumArtist?.takeUnless { it.isBlank() } ?: resolvedArtist,
                    )

                    // canonicalLocation via funnel.
                    // RELATIVE_PATH + VOLUME_NAME are part of PROJECTION; CanonicalLocationSynthesizer
                    // picks DATA-parent when present and falls back to "volume:relPath" otherwise.
                    // Defensive: -1 column index degrades to nulls in the synthesizer, which
                    // chooses DATA-parent (or "" on total failure). Hoisted above the SongEntity
                    // constructor call so the SAME resolved
                    // value both populates [SongEntity.canonicalLocation] and seeds the
                    // [treeAuthority]/[parentDocId] derivation immediately below — never two
                    // independent derivations that could drift.
                    val resolvedCanonicalLocation = run {
                        val rel = if (relPathCol >= 0) it.getString(relPathCol) else null
                        val vol = if (volNameCol >= 0) it.getString(volNameCol) else null
                        com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
                            .fromMediaStore(filePath.takeIf { p -> p.isNotEmpty() }, rel, vol)
                            .ifEmpty {
                                // Last-resort legacy fallback: synthesize from DATA's canonical parent.
                                if (filePath.isNotEmpty())
                                    accessor.canonicalPath(File(filePath)).let { c -> File(c).parent ?: "" }
                                else ""
                            }
                    }

                    // Give this MediaStore-seeded row the
                    // SAME SAF document coordinates a SAF-seeded row already carries (see
                    // [SafFilesystemScanner.discoverSingleDocument]), so the write-back path
                    // ([SongDaoParentDocumentUriResolver], [EnrichmentReviewViewModel.performAccept])
                    // can address the file as a SAF document instead of a `content://media` URI
                    // it cannot [android.provider.DocumentsContract.deleteDocument]/renameDocument.
                    // [resolvedCanonicalLocation] is already the row's PARENT DIRECTORY (see
                    // [com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.fromMediaStore]'s
                    // own KDoc — it strips the filename before returning), so the docId synthesis
                    // ([CanonicalLocationSynthesizer.docIdForFilesystemPath]) is applied to it
                    // directly, never a second `substringBeforeLast('/')` (that would wrongly walk
                    // up one more level, to the grandparent). [isWithinGrantedScope] is NOT applied before
                    // this point. `queryMediaStoreSongs` (this function) synthesizes the docId for
                    // EVERY raw MediaStore row it seeds, in-scope or not; the scope filter is
                    // applied by the CALLER, AFTER this function returns (`sync()`'s Arbiter loop
                    // at the `capableTiers.tier1Direct + tier2Filled + arbitratedNew` site, and the
                    // `toUpsertChanged` assembly for the changed-ids leg) — out-of-scope rows are
                    // dropped there, before persistence, never here. The synthesis therefore does NOT rely on
                    // an already-verified covering grant; it only needs to synthesize the docId
                    // shape (or fail closed to null) — grant coverage is verified downstream by the
                    // caller, not by this function.
                    // Fail-closed: a null result (secondary volume not currently
                    // mounted/known — a transient revoke-before-resync — or a non-filesystem-shaped
                    // "volume:relPath" fallback location) leaves BOTH coordinates null;
                    // the row heals on the next Force Rescan once the docId can be resolved.
                    val g1DocId = com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer
                        .docIdForFilesystemPath(resolvedCanonicalLocation, volumeSnapshotsForCoords)
                    if (g1DocId == null) {
                        Log.d(TAG, "queryMediaStoreSongs: could not synthesize a docId for " +
                            "songId=$id canonicalLocation=$resolvedCanonicalLocation — leaving " +
                            "treeAuthority/parentDocId null (fail-closed, heals on Force Rescan)")
                    }

                    songs.add(SongEntity(
                        id = id,
                        title = (it.getString(titleCol) ?: "Unknown").trim(),
                        artist = resolvedArtist,
                        album = resolvedAlbum,
                        albumId = syntheticAlbumIdValue,
                        durationMs = durationMs,
                        uri = ContentUris.withAppendedId(
                            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id
                        ).toString(),
                        albumArtUri = ContentUris.withAppendedId(ALBUM_ART_URI, osAlbumIdForArtUriOnly).toString(),
                        embeddedArtPath = null,
                        artResolved = false,
                        canonicalLocation = resolvedCanonicalLocation,
                        treeAuthority = if (g1DocId != null)
                            com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY
                        else null,
                        parentDocId = g1DocId,
                        fileName = File(filePath).name,
                        dateAdded = it.getLong(dateAddedCol),
                        // DSD bps field is byte-order indicator (1=LSB, 8=MSB), not bit-depth.
                        bitDepth = derivedBitDepth(mimeTypeStr, readNullablePositiveInt(it, bitsCol)),
                        sampleRate = readNullablePositiveInt(it, rateCol),
                        // Range-guard the CALL SITE only, never
                        // readNullablePositiveInt itself (shared with bitDepth/sampleRate above —
                        // inlining 1000..9999 there would null every 16-bit depth and 44.1kHz rate).
                        releaseYear = readNullablePositiveInt(it, yearCol).asValidYear(),
                        dateModified = it.getLong(dateModifiedCol),
                        mimeType = mimeTypeStr,
                        trackNumber = trackNumber,
                        discNumber = discNumber,
                        albumArtist = albumArtist,
                        mbid = null,
                        fileSize = if (sizeCol >= 0) it.getLong(sizeCol).takeIf { v -> v > 0 } else null,
                        // Tier 1 backfill via forge-witnessed extension. Tier 2
                        // probe overwrites with FFmpeg `iformat->name` when run; Tier 3 Annalist
                        // already populates via [SourceFidelityProbe]. This seeds the dominant
                        // SDK 31+ cohort that bypasses probing.
                        containerFormat = com.voxmachinaaudio.player.audio.diagnostics
                            .LosslessContainerOracle.containerFormatFromExtension(
                                File(filePath).name
                            ),
                    ))

                } // while moveToNext
            } // cursor.use
        } // for chunk
        return songs
    }

    /**
     * Acquire a MediaStore cursor for the song-row projection, with one-shot probe-degrade
     * fallback for OEM ContentProviders that reject the extended fidelity columns at
     * IPC parcel time. See `BASE_PROJECTION` KDoc for the defect class this addresses.
     *
     * **NOT a test seam.** This method contains the probe/catch/latch/degrade behavior
     * it is designed to enforce. Tests must NOT override it — overriding here would
     * stub out the very logic under test. The genuine test seam is `rawQueryMediaStoreSongs`
     * one layer below (a seam at this layer would be illusory:
     * tests would replace the production catch/latch/retry control flow with
     * arbitrary test-decided behavior).
     *
     * [selection] and [selectionArgs] are forwarded verbatim to [rawQueryMediaStoreSongs];
     * the catch/latch/retry logic wraps both the probe and the degraded retry so each chunk
     * benefits from the process-stable latch.
     */
    private fun openMediaStoreSongsCursor(
        selection: String,
        selectionArgs: Array<String>?,
    ): android.database.Cursor? {
        if (extendedProjectionRejected.get()) {
            return rawQueryMediaStoreSongs(BASE_PROJECTION, selection, selectionArgs)
        }

        return try {
            rawQueryMediaStoreSongs(PROJECTION, selection, selectionArgs)
        } catch (e: IllegalArgumentException) {
            if (extendedProjectionRejected.compareAndSet(false, true)) {
                Log.w(TAG, "MediaStore extended projection rejected; degrading to base projection. " +
                    "device=${Build.MANUFACTURER}/${Build.MODEL}/${Build.VERSION.SDK_INT} " +
                    "fingerprint=${Build.FINGERPRINT} cause=${e.message}")
            }
            rawQueryMediaStoreSongs(BASE_PROJECTION, selection, selectionArgs)
        }
    }

    /**
     * Raw resolver-query hook for MediaStore song rows. The genuine test seam for `openMediaStoreSongsCursor`.
     *
     * `internal open` for unit-test subclass override (matches LSM testability-seam convention).
     * Production override is forbidden — only test harnesses override this.
     * Tests supply a projection-aware, selection-aware `Cursor?` (or throw IAE) here; the
     * production probe/catch/latch/degrade control flow in `openMediaStoreSongsCursor` then
     * runs against the test double exactly as it would against the real `ContentResolver`.
     *
     * Why a separate seam from `openMediaStoreSongsCursor`: overriding the helper itself
     * would stub out the very catch/latch/retry logic that needs verifying. A test that
     * overrides the helper and asserts "the latch flipped" proves nothing — the test could
     * have flipped the latch directly without exercising any production code. The raw-query
     * seam below the helper preserves the production control-flow path exactly.
     *
     * [selection] is the full SQL WHERE clause (e.g., `($SELECTION) AND _ID IN (?,?,?)`).
     * [selectionArgs] are the positional bind arguments for `?` placeholders in [selection].
     */
    @androidx.annotation.VisibleForTesting
    internal open fun rawQueryMediaStoreSongs(
        projection: Array<String>,
        selection: String,
        selectionArgs: Array<String>?,
    ): android.database.Cursor? =
        context!!.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
            projection,
            selection,
            selectionArgs,
            null,
        )

    /** Compute the largest power-of-2 inSampleSize that keeps both dimensions >= target. */
    private fun calculateInSampleSize(opts: BitmapFactory.Options, reqW: Int, reqH: Int): Int {
        val (w, h) = opts.outWidth to opts.outHeight
        var inSampleSize = 1
        if (w > reqW || h > reqH) {
            val halfW = w / 2
            val halfH = h / 2
            while (halfW / inSampleSize >= reqW && halfH / inSampleSize >= reqH) {
                inSampleSize *= 2
            }
        }
        return inSampleSize
    }

    /** Reaps {songId}.jpg files in cacheDir/art/ whose songId is not in Room.
     *  Closes the process-kill window between row-delete and art-delete in any
     *  delete branch. Runs once per sync(), unconditional of MES gate state
     *  (cacheDir is app-private; listFiles is permissionless). Cost: O(M) listFiles
     *  + O(N) Room read + O(M) compare; ~tens of ms on a 5000-file library.
     *
     *  Race guard: skips files whose lastModified() >= reaperStartMs. A concurrent
     *  extractEmbeddedArt path inside another sync() coroutine writes
     *  cacheDir/art/{songId}.jpg AFTER the reaper snapshots knownIds. Without this
     *  guard, the reaper would delete art for a row inserted between snapshot and
     *  delete; recovery is NOT automatic because the row has artResolved=1 and
     *  unresolvedArtPage() filters on artResolved=0 (SongDao.kt). The guard is
     *  conservative: any JPG written during the reaper's run is skipped this cycle
     *  and re-evaluated on the next sync. PlaybackViewModel launches sync() with no
     *  external mutex (PlaybackViewModel's `bindLibrarySync`); concurrent reaper-vs-extract
     *  is reachable and not narrow, especially under MediaStore observer storms.
     *
     *  Also reaps
     *  stale orphan `*.tmp` files — [writeArtAtomic]'s per-attempt-unique temp name
     *  (`{songId}.{uuid}.tmp`) survives untracked when a process death interrupts the
     *  compress-then-rename window, otherwise accumulating unbounded. Age-thresholded
     *  ([TMP_REAP_AGE_MS]) rather than knownIds-gated (a `.tmp` file's stem is not a bare
     *  songId) — a `.tmp` file younger than the threshold is presumed a write genuinely in
     *  flight and is never touched.
     *
     *  Shared scan: accepts an optional [precomputedListing] so its
     *  caller ([sync]) can share a single `cacheDir/art` [File.listFiles] result with
     *  [sweepDeadArt] rather than each re-globbing the directory in the same locked window.
     *  When omitted (the standalone-test call shape), this function performs its own scan.
     *
     *  Internal visibility: called directly by unit tests that supply a real cacheDir. */
    internal suspend fun reapOrphanArt(precomputedListing: Array<File>? = null) {
        val reaperStartMs = System.currentTimeMillis()
        val artDir = File(context!!.cacheDir, "art")
        if (!artDir.isDirectory) return
        val allFiles = precomputedListing ?: (artDir.listFiles() ?: return)
        if (allFiles.isEmpty()) return

        val artFiles = allFiles.filter { it.isFile && it.name.endsWith(".jpg") }
        if (artFiles.isNotEmpty()) {
            val knownIds: Set<Long> = songDao.allIds().toSet()
            var reaped = 0
            for (f in artFiles) {
                // A back-cover file's stem carries the `_back` suffix
                // (writeArtAtomic's slotSuffix) — strip it BEFORE the numeric parse so
                // `{id}_back.jpg` runs the SAME knownIds membership check as `{id}.jpg`.
                // A garbage name that merely ENDS in "_back" but has no numeric id
                // prefix (e.g. "notanumber_back.jpg") still fails toLongOrNull and is
                // skipped, like any other garbage name.
                val idStem = f.nameWithoutExtension.removeSuffix("_back")
                val id = idStem.toLongOrNull() ?: continue
                if (id in knownIds) continue
                if (f.lastModified() >= reaperStartMs) continue
                if (f.delete()) reaped++
            }
            if (reaped > 0) Log.i(TAG, "art-reaper: $reaped orphan jpg(s) reaped")
        }

        val tmpFiles = allFiles.filter { it.isFile && it.name.endsWith(".tmp") }
        if (tmpFiles.isNotEmpty()) {
            val tmpAgeThresholdMs = reaperStartMs - TMP_REAP_AGE_MS
            var reapedTmp = 0
            for (f in tmpFiles) {
                if (f.lastModified() >= tmpAgeThresholdMs) continue
                if (f.delete()) reapedTmp++
            }
            if (reapedTmp > 0) Log.i(TAG, "art-reaper: $reapedTmp stale tmp file(s) reaped")
        }
    }

    /**
     * Cap-bounded slurp for unknown-size streams (SAF sidecar PFD, etc.). Reads
     * at most [cap] bytes; returns null if the stream exceeds the cap. Caller
     * is responsible for closing [input]. Used by art-extraction paths to
     * defend against pathological cover assets that would OOM via readBytes().
     */
    private fun readBytesCapped(input: java.io.InputStream, cap: Int): ByteArray? {
        val buf = java.io.ByteArrayOutputStream(minOf(8 * 1024, cap))
        val chunk = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(chunk)
            if (n <= 0) break
            total += n
            if (total > cap) return null
            buf.write(chunk, 0, n)
        }
        return buf.toByteArray()
    }

    /**
     * Read APIC bytes via PFD on a content:// (or file://) URI, decode to bitmap.
     * Uses a unified PFD path for content URIs.
     */
    private fun readApicBytesViaPfdBitmap(uri: android.net.Uri, offset: Long, size: Int): android.graphics.Bitmap? {
        val ctx = context ?: return null
        if (size <= 0 || size > ART_BYTES_MAX) return null
        val bytes = readApicBytesViaPfd(ctx, uri, offset, size) ?: return null
        return decodeAndDownsample(bytes)
    }

    private fun readApicBytesViaPfd(
        ctx: Context,
        uri: android.net.Uri,
        offset: Long,
        size: Int,
    ): ByteArray? = try {
        ctx.contentResolver.openFileDescriptor(uri, "r")?.use { pfd ->
            val fis = java.io.FileInputStream(pfd.fileDescriptor)
            val ch = fis.channel
            try { ch.position(offset) } catch (_: IOException) { fis.skip(offset) }
            val buf = ByteArray(size)
            if (fis.read(buf) == size) buf else null
        }
    } catch (_: Throwable) { null }

    /**
     * Opaque-authority single-grant fallback for [findSidecarForRow].
     * Returns the sole grant URI when exactly one grant exists on [treeAuthority] and the
     * authority is non-hierarchical (opaque-token docIds). Returns null if the authority is
     * hierarchical (prefix predicate handles that arm) or if multiple opaque grants exist
     * (cannot disambiguate without a persisted treeUri per row).
     *
     * This fallback does NOT validate that the row's parentDocId is reachable
     * under the surviving grant's tree. Revoke-then-re-grant on the same authority with a
     * different rootDocId could yield a wrong-tree sidecar (OS query returns empty on most
     * providers but permissive OEMs may return out-of-tree results). Properly closed by persisting treeUri per row.
     */
    private fun opaqueSingleGrantFallback(parsedRoots: List<Uri>, treeAuthority: String): Uri? {
        if (treeAuthority in SafConstants.HIERARCHICAL_DOCID_AUTHORITIES) return null
        // Opaque-token providers use docIds with no string-prefix relationship
        // between root and descendants; the prefix predicate above always misses. Fall back to
        // authority-only match when exactly one grant exists on this authority — unambiguous.
        // Multiple grants on an opaque authority cannot be disambiguated without a persisted treeUri per row; those return null.
        val opaqueGrants = parsedRoots.filter { it.authority == treeAuthority }
        return if (opaqueGrants.size == 1) {
            opaqueGrants[0]
        } else {
            Log.d(TAG, "sidecar: opaque-authority $treeAuthority has " +
                "${opaqueGrants.size} grants; cannot disambiguate")
            null
        }
    }

    /**
     * SAF-native sidecar lookup for a row's directory.
     * For SAF-origin rows we resolve (treeAuthority, parentDocId) plus the matching grant's
     * treeUri and ask FolderArtFinder. For MS-origin rows (null treeAuthority/parentDocId)
     * the SAF sidecar path does not apply — returns null.
     */
    private suspend fun findSidecarForRow(row: UnresolvedArtWithApic, artDir: File): String? {
        val ctx = context ?: return null
        val treeAuthority = row.treeAuthority ?: return null
        val parentDocId = row.parentDocId ?: return null
        // Grant-match extracted to
        // [resolveTreeUriFor]; per-scan grant-snapshot cache trims O(rows) DAO trips.
        val treeUri = resolveTreeUriFor(treeAuthority, parentDocId) ?: return null
        val sidecarDocUri = folderArtFinder.findSidecar(treeAuthority, parentDocId, treeUri) ?: return null
        // copy via PFD: open document URI, decode, write {songId}.jpg.
        return try {
            ctx.contentResolver.openFileDescriptor(Uri.parse(sidecarDocUri), "r")?.use { pfd ->
                // PFD.statSize is -1 for non-seekable streams; treat unknown size as
                // pass-through but cap the actual slurp at ART_BYTES_MAX. OOM caught
                // explicitly — a pathological SAF sidecar cannot crash the art pass.
                val pfdSize = pfd.statSize
                if (pfdSize > ART_BYTES_MAX) {
                    Log.w(TAG, "sidecar-saf-skipped: songId=${row.songId} size=$pfdSize exceeds $ART_BYTES_MAX cap")
                    return@use null
                }
                val fis = java.io.FileInputStream(pfd.fileDescriptor)
                val bytes = readBytesCapped(fis, ART_BYTES_MAX) ?: run {
                    Log.w(TAG, "sidecar-saf-skipped: songId=${row.songId} stream exceeded $ART_BYTES_MAX cap on read")
                    return@use null
                }
                val bitmap = decodeAndDownsample(bytes) ?: return@use null
                val written = writeArtAtomic(bitmap, artDir, row.songId)
                bitmap.recycle()
                written
            }
        } catch (e: OutOfMemoryError) {
            Log.w(TAG, "sidecar-saf-copy OOM: songId=${row.songId}", e)
            null
        } catch (e: Exception) {
            Log.w(TAG, "sidecar-saf-copy-failed: songId=${row.songId}", e)
            null
        }
    }

    /**
     * Delete cached art files for removed tracks. Idempotent. Null context = no-op.
     *
     * Also deletes the back-cover slot
     * (`{id}_back.jpg`, [writeArtAtomic]'s `"_back"` slotSuffix) — a removed track's
     * back-cover cache file would otherwise be orphaned forever on this path (only
     * [reapOrphanArt]'s own knownIds sweep would ever catch it).
     */
    private fun deleteArtFiles(ids: Set<Long>) {
        val cacheDir = context?.cacheDir ?: return
        val artDir = File(cacheDir, "art")
        if (!artDir.exists()) return
        ids.forEach { id ->
            File(artDir, "$id.jpg").delete()
            File(artDir, "${id}_back.jpg").delete()
        }
    }
}
