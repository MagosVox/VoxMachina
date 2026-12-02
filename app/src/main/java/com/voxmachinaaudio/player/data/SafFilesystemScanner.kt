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

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import com.voxmachinaaudio.player.data.saf.SafConstants
import com.voxmachinaaudio.player.data.saf.RootKey
import com.voxmachinaaudio.player.data.scan.DirKey
import com.voxmachinaaudio.player.data.scan.SafScanResult
import com.voxmachinaaudio.player.data.scan.ScanItem
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.supervisorScope

/**
 * Raw SAF / DocumentsContract tree walker.
 *
 * Walks every directory reachable from the granted
 * tree URI(s), recurses on `vnd.android.document/directory` rows, and
 * returns the audio documents it finds together with the per-directory
 * lastModified timestamps consumed by the dir-mtime skip cache.
 *
 * **Discipline:**
 *  - Cycle guard on docId — a maliciously-cycling tree cannot loop us.
 *  - Exclude top-level directory names matching [excludedDirNames]
 *    (case-insensitive) at the root of each granted tree.
 *  - [SecurityException] / [IllegalArgumentException] from the resolver
 *    are caught per-subtree and logged at WARN — the walk continues on
 *    the remaining branches rather than failing the whole scan.
 *
 * The two `discoverXxx` methods share their walker; they differ only in
 * the per-item filter applied at emission time.
 */
open class SafFilesystemScanner(private val context: Context) {

    /**
     * Discover every non-directory audio document under the granted [treeUris].
     *
     * Emits every non-directory document whose mime starts with `audio/` OR
     * whose extension lives in STANDARD_AUDIO_EXTENSIONS ∪ NICHE_EXTENSIONS,
     * **EXCEPT** playlist-class extensions ([FilesystemScanPolicy.PLAYLIST_EXTENSIONS])
     * or playlist-class MIMEs ([FilesystemScanPolicy.PLAYLIST_MIME_TYPES]) which
     * are refused first. Playlists are content references, not content.
     * Zero-gaps doctrine: every audio file in any granted tree is admitted
     * regardless of MediaStore indexing.
     *
     * Dir-mtime skip cache: when [dirMtimeCache] is non-empty, the walker
     * consults it before recursing into each child directory. If the dir's
     * cursor-reported [DocumentsContract.Document.COLUMN_LAST_MODIFIED] matches
     * the cached value AND is non-zero, the walker skips recursion and seeds
     * [SafScanResult.visitedDirs] with the cached subtree's keys so the
     * downstream stale-delete pass does not flag the skipped dirs as missing.
     *
     * Cache semantics: the cached value for a dir is
     * **the dir's own mtime as observed by its parent's cursor**, NOT the
     * legacy max-of-children-mtimes. Legacy rows in the cache will mostly
     * cache-miss (safe — fall through to a full walk) until refreshed by the
     * next sync; the transition is monotone-safe.
     *
     * Caveat: on SAF providers where `COLUMN_LAST_MODIFIED` for a directory
     * does NOT track in-subtree mutations (rare; most filesystem-backed
     * providers do), deletions inside a skipped subtree go undetected until
     * the next force-walk. fullRescan() bypasses this entirely.
     *
     * The signature is `suspend`. Roots are
     * walked in parallel via [supervisorScope] + per-root `async`. **Per-root failure
     * isolation:** a non-[CancellationException] throw from one
     * root's walker (RemoteException from provider crash, OOM mid-walk, etc.) is
     * logged at WARN and translated to a null per-root result — the failed root is
     * absent from [SafScanResult.itemsByRoot] AND [SafScanResult.healthyRoots], and
     * the sibling roots' results are preserved in full. Cancellation of the calling
     * coroutine still propagates to all per-root children via structured concurrency.
     */
    internal open suspend fun discoverAllAudioPaths(
        treeUris: List<Uri>,
        excludedDirNames: Set<String> = FilesystemScanPolicy.EXCLUDED_SCAN_DIR_NAMES,
        dirMtimeCache: Map<DirKey, Long> = emptyMap(),
    ): SafScanResult = walk(treeUris, excludedDirNames, dirMtimeCache) { displayName, mimeType ->
        acceptAudioDocument(displayName, mimeType)
    }

    /**
     * Single-document counterpart to [discoverAllAudioPaths] — resolves ONE
     * document URI (not an enumerated directory walk) into a [ScanItem].
     *
     * The post-write-back re-read seam ([com.voxmachinaaudio.player.data.enrichment.writeback.LibraryReReadPort])
     * needs to turn the SWAPPED document's URI back into a [ScanItem] so
     * [com.voxmachinaaudio.player.data.MediaAnnalist.buildEntity] can build
     * a fresh [SongEntity][com.voxmachinaaudio.player.data.db.SongEntity]
     * from it — without walking (or even touching) the rest of the granted
     * tree.
     *
     * Queries [documentUri]'s OWN row directly (`resolver.query(documentUri, ...)`,
     * not a children listing of its parent) — the same single-document query
     * shape [SafDocumentWritePort.queryDisplayName][com.voxmachinaaudio.player.data.enrichment.writeback.SafDocumentWritePort]
     * already uses for its own post-create verification.
     *
     * `treeAuthority` is [documentUri]'s own authority. `parentDocId` is
     * derived from [documentUri]'s own docId via
     * [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.extractDocumentId] +
     * [com.voxmachinaaudio.player.data.saf.SafTreeUriParsing.parentDocumentIdOf] —
     * pure-string, no extra IPC, and structurally guaranteed to be THIS
     * document's actual parent directory (derived fresh from the very URI
     * being resolved, not a separately-stored value that could have drifted).
     *
     * Returns null when: [documentUri] has no authority or no `/document/`
     * path segment (malformed shape — see [SafTreeUriParsing]), the resolver
     * query throws or returns no row, the row's display name column is
     * missing, or the document fails [acceptAudioDocument] (defensive — a
     * re-read is only ever invoked against a document this engine itself just
     * wrote as audio; a non-audio result here signals something is already
     * wrong upstream and this method refuses to fabricate a row for it).
     */
    internal open suspend fun discoverSingleDocument(documentUri: Uri): ScanItem? {
        val authority = documentUri.authority ?: return null
        val docId = com.voxmachinaaudio.player.data.saf.SafTreeUriParsing
            .extractDocumentId(documentUri.toString()) ?: return null
        val parentDocId = com.voxmachinaaudio.player.data.saf.SafTreeUriParsing
            .parentDocumentIdOf(docId) ?: return null

        val cursor = try {
            context.contentResolver.query(documentUri, PROJECTION, null, null, null)
        } catch (e: SecurityException) {
            Log.w(TAG, "discoverSingleDocument query SecurityException: $documentUri", e)
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "discoverSingleDocument query IllegalArgumentException: $documentUri", e)
            null
        } ?: return null

        return cursor.use { c ->
            if (!c.moveToFirst()) return@use null
            val nameIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val mtimeIdx = c.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (nameIdx < 0) return@use null
            val displayName = c.getString(nameIdx) ?: return@use null
            val mimeType = if (mimeIdx >= 0) c.getString(mimeIdx) else null
            if (!acceptAudioDocument(displayName, mimeType)) return@use null
            val size = if (sizeIdx >= 0 && !c.isNull(sizeIdx)) c.getLong(sizeIdx) else 0L
            val mtime = if (mtimeIdx >= 0 && !c.isNull(mtimeIdx)) c.getLong(mtimeIdx) else 0L
            ScanItem(
                documentUri = documentUri,
                displayName = displayName,
                size = size,
                mimeType = mimeType,
                lastModified = mtime,
                parentDocId = parentDocId,
                treeAuthority = authority,
            )
        }
    }

    private suspend fun walk(
        treeUris: List<Uri>,
        excludedDirNames: Set<String>,
        dirMtimeCache: Map<DirKey, Long>,
        accept: (displayName: String, mimeType: String?) -> Boolean,
    ): SafScanResult = supervisorScope {
        val resolver = context.contentResolver
        val excludedLower = excludedDirNames.mapTo(HashSet()) { it.lowercase() }
        // Precompute per-authority sorted dir-cache view so
        // the descendant carry-forward can range-query in O(log N + matches)
        // instead of O(N) per cache hit. Without this, a 5k-dir library at 95%
        // cache-hit rate did ~25M string comparisons per scan.
        val cacheByAuthority: Map<String, java.util.TreeMap<String, Long>> = dirMtimeCache
            .entries
            .groupBy({ it.key.treeAuthority }, { it.key.parentDocId to it.value })
            .mapValues { (_, pairs) ->
                java.util.TreeMap<String, Long>().apply { putAll(pairs) }
            }

        // Parallel per-root walk
        // via supervisorScope. Each root's `walkOneRoot` runs on Dispatchers.IO; per-root
        // try/catch translates non-CancellationException throws to null so sibling roots'
        // results are preserved. CancellationException re-thrown first to honor structured
        // cancellation. supervisorScope (NOT coroutineScope) prevents one root's failure
        // from cancelling sibling roots before they complete.
        val perRootResults: List<PerRootResult?> = treeUris.map { treeUri ->
            async(Dispatchers.IO) {
                try {
                    walkOneRoot(
                        treeUri = treeUri,
                        resolver = resolver,
                        excludedLower = excludedLower,
                        dirMtimeCache = dirMtimeCache,
                        cacheByAuthority = cacheByAuthority,
                        accept = accept,
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Log.w(TAG, "saf-walker-root-failed: $treeUri", e)
                    null
                }
            }
        }.awaitAll()

        // Aggregate per-root results. itemsByRoot is the primary single-source-of-truth
        // field; failed/null per-root results are absent. visitedDirs unions
        // per-root locals (overlapping DirKeys monotone-safe under last-write-wins).
        // healthyRoots collects per-root healthy flags from non-null results.
        val itemsByRoot: Map<RootKey, List<ScanItem>> = perRootResults
            .mapNotNull { it?.let { r -> r.rootKey to r.items } }
            .toMap()
        val visitedDirs = HashMap<DirKey, Long>().apply {
            perRootResults.forEach { putAll(it?.visitedDirs.orEmpty()) }
        }
        val healthyRoots: Set<RootKey> = perRootResults
            .mapNotNull { if (it?.healthy == true) it.rootKey else null }
            .toSet()
        // Union nullCursorDirs from all per-root results.
        val nullCursorDirs: Set<DirKey> = perRootResults
            .flatMap { it?.nullCursorDirs.orEmpty() }
            .toSet()
        // Union walkedDirs from all per-root results.
        val walkedDirs: Set<DirKey> = perRootResults
            .flatMap { it?.walkedDirs.orEmpty() }
            .toSet()

        SafScanResult(
            itemsByRoot = itemsByRoot,
            visitedDirs = visitedDirs,
            healthyRoots = healthyRoots,
            nullCursorDirs = nullCursorDirs,
            walkedDirs = walkedDirs,
        )
    }

    /**
     * Per-root walker result returned by [walkOneRoot] and aggregated in [walk].
     * Null at the outer `async` boundary indicates a per-root failure (authority
     * resolution failure, non-CancellationException throw) and is filtered out of
     * [SafScanResult.itemsByRoot] and [SafScanResult.healthyRoots].
     *
     * [nullCursorDirs] — directories whose query
     * returned a non-throwing null cursor (provider returned empty without throwing).
     * These were recorded as visited (cursorConsumed=true, so they stay in visitedDirs
     * and enumeratedDirKeys) but their contents could not be confirmed. Propagated to
     * [SafScanResult.nullCursorDirs] and subtracted from staleDirKeys in
     * LibrarySyncManager before the stale-delete pass, so previously-populous dirs
     * whose provider returns null transiently are not treated as confirmed-empty.
     *
     * [walkedDirs] — directories actually re-walked
     * (queryChildren invoked, cursorConsumed=true) this cycle, INCLUDING the tree root.
     * A cache-hit dir (skipped) never reaches this accumulation and is therefore
     * correctly absent. Propagated to [SafScanResult.walkedDirs] and used by
     * LibrarySyncManager as the eligible-dir gate for per-file (not just per-dir)
     * stale-delete — a dir absent from walkedDirs was cache-skipped, so its zero
     * enumerated items this cycle prove nothing about its actual contents.
     */
    private data class PerRootResult(
        val rootKey: RootKey,
        val items: List<ScanItem>,
        val visitedDirs: Map<DirKey, Long>,
        val healthy: Boolean,
        val nullCursorDirs: Set<DirKey> = emptySet(),
        val walkedDirs: Set<DirKey> = emptySet(),
    )

    /**
     * Walk one granted root to completion, returning a [PerRootResult] or `null` if
     * the root's authority cannot be resolved. All per-root state (visited cycle guard,
     * items, visitedDirs, rootHealthy) is local — no cross-root mutable shared state.
     */
    private fun walkOneRoot(
        treeUri: Uri,
        resolver: ContentResolver,
        excludedLower: Set<String>,
        dirMtimeCache: Map<DirKey, Long>,
        cacheByAuthority: Map<String, java.util.TreeMap<String, Long>>,
        accept: (displayName: String, mimeType: String?) -> Boolean,
    ): PerRootResult? {
        val authority = treeUri.authority ?: return null
        val rootDocId = try {
            DocumentsContract.getTreeDocumentId(treeUri)
        } catch (_: IllegalArgumentException) {
            return null
        }

        val items = mutableListOf<ScanItem>()
        val visitedDirs = HashMap<DirKey, Long>()
        // Per-walkOneRoot visited HashSet preserves per-root cycle-guard
        // semantics. Two roots sharing a docId both visit it — intentional.
        val visited = HashSet<String>()
        // Stack triple: (docId, isRoot, ownMtimeAsObservedByParent).
        // Root has no parent observation — pass 0L; root always recurses
        // because we cache-miss when the parent-observed mtime is 0.
        val stack = ArrayDeque<Triple<String, Boolean, Long>>()
        stack.addLast(Triple(rootDocId, true, 0L))

        var rootHealthy = true
        // Track dirs whose query returned a
        // non-throwing null cursor. These are recorded as visited (cursorConsumed=true)
        // but their content is unconfirmed. Subtracted from stale-delete candidates in LSM.
        val nullCursorDirs = mutableSetOf<DirKey>()
        // Track dirs actually walked this cycle
        // (cursorConsumed=true), including root. Exact nullCursorDirs mirror — same
        // accumulation site, same guard-free population. Cache-hit dirs `continue`
        // before this point and never enter this set.
        val walkedDirs = mutableSetOf<DirKey>()
        while (stack.isNotEmpty()) {
            val (docId, isRoot, selfMtime) = stack.removeLast()
            if (!visited.add(docId)) continue

            val childUri = try {
                DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, docId)
            } catch (e: IllegalArgumentException) {
                Log.w(TAG, "buildChild failed: $docId", e)
                rootHealthy = false
                continue
            }
            val queryResult = queryChildren(
                resolver = resolver,
                treeUri = treeUri,
                childUri = childUri,
                authority = authority,
                parentDocId = docId,
                parentSelfMtime = selfMtime,
                isRootLevel = isRoot,
                excludedLower = excludedLower,
                dirMtimeCache = dirMtimeCache,
                cacheByAuthority = cacheByAuthority,
                accept = accept,
                items = items,
                visitedDirs = visitedDirs,
                stack = stack,
            )
            if (!queryResult.cursorConsumed) rootHealthy = false
            // Record dirs that returned a non-throwing null cursor.
            if (queryResult.nullCursor) nullCursorDirs += DirKey(authority, docId)
            // Record dirs actually walked this cycle (keyed on
            // cursorConsumed ALONE — no parentSelfMtime/isRoot guard, so root is included).
            if (queryResult.cursorConsumed) walkedDirs += DirKey(authority, docId)
        }
        if (!rootHealthy) {
            Log.w(TAG, "walk: root $rootDocId ($authority) had at least one queryChildren " +
                "failure — excluded from healthyRoots")
        }
        return PerRootResult(
            rootKey = RootKey(authority, rootDocId),
            items = items,
            visitedDirs = visitedDirs,
            healthy = rootHealthy,
            nullCursorDirs = nullCursorDirs,
            walkedDirs = walkedDirs,
        )
    }

    /**
     * Result of a single [queryChildren] invocation.
     *
     * [cursorConsumed] — true if the cursor was walked to completion (no exception).
     *   False signals a queryChildren failure that marks the root unhealthy.
     * [nullCursor] — true if the resolver returned a non-throwing null cursor.
     *   False on all other paths (exception, normal cursor, cache-hit skip).
     *
     * The two fields let [walkOneRoot] distinguish "exception failure" (nullCursor=false,
     * cursorConsumed=false) from "null cursor" (nullCursor=true, cursorConsumed=true).
     */
    private data class QueryResult(val cursorConsumed: Boolean, val nullCursor: Boolean)

    /**
     * Walk the children of [parentDocId] in [treeUri], emitting audio [ScanItem]s and
     * pushing sub-directories onto [stack].
     *
     * Returns a [QueryResult] whose [QueryResult.cursorConsumed] is true if the cursor
     * was consumed to completion (no failure), false if any exception prevented cursor
     * consumption — the caller uses this to accumulate per-root walk health.
     * [QueryResult.nullCursor] is true when the resolver returned a non-throwing null
     * cursor — the caller records the dir in nullCursorDirs.
     */
    private fun queryChildren(
        resolver: ContentResolver,
        treeUri: Uri,
        childUri: Uri,
        authority: String,
        parentDocId: String,
        parentSelfMtime: Long,
        isRootLevel: Boolean,
        excludedLower: Set<String>,
        dirMtimeCache: Map<DirKey, Long>,
        cacheByAuthority: Map<String, java.util.TreeMap<String, Long>>,
        accept: (String, String?) -> Boolean,
        items: MutableList<ScanItem>,
        visitedDirs: MutableMap<DirKey, Long>,
        stack: ArrayDeque<Triple<String, Boolean, Long>>,
    ): QueryResult {
        // Track whether the cursor was successfully consumed. If the query
        // path threw (SecurityException / RemoteException / OEM NPE / IAE) we
        // must NOT record this dir as visited — doing so would cache a stale
        // mtime, and the next sync's stale-delete pass would treat the dir as
        // "enumerated" while in reality nothing inside it was read.
        var cursorConsumed = false
        // A null cursor from resolver.query (provider returned
        // empty) is semantically empty-result; record cursorConsumed=true so
        // visitedDirs covers this dir. Split try/catch from `?.use` and gate on
        // `queryFailed` so the catch arms (real failures) still leave the flag
        // false while a non-throwing null cursor (legitimate empty enumeration)
        // is treated as a clean walk.
        var queryFailed = false
        val cursor: android.database.Cursor? = try {
            resolver.query(childUri, PROJECTION, null, null, null)
        } catch (e: SecurityException) {
            Log.w(TAG, "query SecurityException at $parentDocId", e)
            queryFailed = true
            null
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "query IllegalArgumentException at $parentDocId", e)
            queryFailed = true
            null
        } catch (e: android.os.RemoteException) {
            // DocumentsProvider process died mid-scan — isolate to this subtree.
            Log.w(TAG, "query RemoteException at $parentDocId", e)
            queryFailed = true
            null
        } catch (e: NullPointerException) {
            // OEM Samsung cursor projection mismatch — narrow scope, accept skip.
            Log.w(TAG, "query NPE at $parentDocId", e)
            queryFailed = true
            null
        }
        // Track the null-cursor path separately.
        // cursorConsumed=true (the dir stays in enumeratedDirKeys, no stale-delete).
        // nullCursorPath=true signals the caller to record this dir in nullCursorDirs so
        // LibrarySyncManager can subtract it from stale-delete candidates.
        var nullCursorPath = false
        if (cursor == null && !queryFailed) {
            // Provider returned null without throwing — semantically empty.
            cursorConsumed = true
            nullCursorPath = true
        }
        cursor?.use { cursor ->
            // Set cursorConsumed only after a successful
            // walk-to-completion. Setting it on cursor entry would leave it
            // true if the column-index reads or moveToNext threw mid-iteration —
            // a partial walk would masquerade as fully enumerated. It is set at the
            // tail of the inner while-loop; OEM cursor exceptions mid-iterate
            // leave it false → stale-delete pass correctly skips this dir.
            val docIdIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
            val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
            val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
            val mtimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
            if (docIdIdx < 0 || nameIdx < 0 || mimeIdx < 0) return@use

            while (cursor.moveToNext()) {
                val childDocId = cursor.getString(docIdIdx) ?: continue
                val displayName = cursor.getString(nameIdx) ?: ""
                val mimeType = if (mimeIdx >= 0) cursor.getString(mimeIdx) else null
                val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                val mtime = if (mtimeIdx >= 0 && !cursor.isNull(mtimeIdx)) cursor.getLong(mtimeIdx) else 0L

                if (mimeType == DocumentsContract.Document.MIME_TYPE_DIR) {
                    if (isRootLevel && displayName.lowercase() in excludedLower) continue
                    val childKey = DirKey(authority, childDocId)
                    val cachedMtime = dirMtimeCache[childKey]
                    // Cache-skip ONLY for the external-storage SAF authority,
                    // whose document IDs are hierarchical path-strings (`primary:Music/Albums`).
                    // Third-party / opaque-ID providers may issue non-path docIds
                    // (UUIDs, integers) where the descendant `startsWith("$childDocId/")`
                    // carry-forward would miss every descendant → stale-delete would
                    // flag every row under the skipped subtree as missing → mass
                    // false-positive deletion. Always recurse on non-hierarchical
                    // authorities; the dir-mtime skip is a perf optimization, not a
                    // correctness invariant.
                    if (SafConstants.HIERARCHICAL_DOCID_AUTHORITIES.contains(authority) &&
                        cachedMtime != null && cachedMtime > 0L && cachedMtime == mtime
                    ) {
                        // Cache hit: skip recursion. Seed visitedDirs for this
                        // dir AND every cached descendant so stale-delete does not
                        // flag the skipped subtree as missing.
                        visitedDirs[childKey] = mtime
                        // Per-authority TreeMap range-query
                        // instead of full-map linear scan. `subMap(low, high)` is
                        // O(log N + matches). '/' (0x2F) → '0' (0x30) bounds the
                        // descendant range — same convention as SongDao predicates.
                        val authorityTreeMap = cacheByAuthority[authority]
                        if (authorityTreeMap != null) {
                            val rangeLow = "$childDocId/"
                            val rangeHigh = childDocId + "0"
                            for ((descendantDocId, descendantMtime) in
                                authorityTreeMap.subMap(rangeLow, rangeHigh)) {
                                visitedDirs[DirKey(authority, descendantDocId)] = descendantMtime
                            }
                        }
                        continue
                    }
                    // Push with this child's own mtime so its queryChildren can
                    // record it under DirKey(authority, childDocId) — that becomes
                    // the next sync's cached comparison value.
                    stack.addLast(Triple(childDocId, false, mtime))
                    continue
                }

                if (!accept(displayName, mimeType)) continue
                val documentUri = try {
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, childDocId)
                } catch (e: IllegalArgumentException) {
                    Log.w(TAG, "buildDocUri failed: $childDocId", e)
                    continue
                }
                items.add(
                    ScanItem(
                        documentUri = documentUri,
                        displayName = displayName,
                        size = size,
                        mimeType = mimeType,
                        lastModified = mtime,
                        parentDocId = parentDocId,
                        treeAuthority = authority,
                    )
                )
            }
            // Cursor walked to completion without
            // OEM-quirk throw — safe to record this dir as enumerated.
            cursorConsumed = true
        }
        // Record this dir under its own DirKey with the OWN mtime observed by
        // our parent (parentSelfMtime). On root, this is 0L → root always
        // re-recurses (cache miss). On non-root dirs, this is the value that
        // will be compared against on next sync to drive skip-or-walk.
        //
        // Skip this write when cursor consumption failed (provider threw).
        // Otherwise we'd cache a stale mtime for a dir we never actually
        // enumerated, and a subsequent sync's stale-delete pass would not
        // detect rows that may have been deleted on disk during the failure.
        //
        // The root dir's 0L parentSelfMtime never drives a skip
        // (the cache-skip guard requires cachedMtime > 0L); omitting the cache
        // write avoids a stale-delete-pass overhead row with no benefit.
        if (cursorConsumed && parentSelfMtime > 0L) {
            visitedDirs[DirKey(authority, parentDocId)] = parentSelfMtime
        }
        return QueryResult(cursorConsumed = cursorConsumed, nullCursor = nullCursorPath)
    }

    companion object {
        private const val TAG = "SafFilesystemScanner"

        private val PROJECTION = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
        )

        // Standard-format audio extensions. Mirrors MediaStore-indexed formats.
        // `oga` is the Xiph Ogg-audio extension — an *ambiguous* container (Vorbis /
        // FLAC / Opus / Speex), sibling of `ogg`. It belongs here, NOT in NICHE_EXTENSIONS:
        // a NICHE entry would mint a single canonical MIME for a multi-codec carrier — the
        // very lie the unambiguous-only NICHE set forbids.
        // Canonical MIME is therefore deliberately withheld; a no-provider-MIME `oga` floors
        // to `audio/*` at SAF ingest (MediaAnnalist.buildEntity), exactly as `ogg` does — the
        // codec is witnessed at probe/playback, not at admission.
        //
        // `wma` stays here and must NOT migrate to NICHE_EXTENSIONS. The modal MIME for the
        // ASF/WMA container is `audio/x-ms-wma`, which is shared by BOTH the lossless flavor
        // (wmalossless) and the lossy flavors (wmav1/wmav2/wmapro). A NICHE entry would mint a
        // single canonical-MIME claim for this multi-codec family — the same lie `oga` avoids.
        // The codec class is witnessed at probe/playback (LosslessContainerOracle codec-priority
        // override), not at admission.
        internal val STANDARD_AUDIO_EXTENSIONS = setOf(
            "flac", "mp3", "aac", "m4a", "ogg", "oga", "wav", "wma",
        )

        /**
         * Pure admission predicate for the SAF walker.
         *
         * Refusal precedence: playlist extension AND playlist MIME
         * are both checked BEFORE the `audio/` admission arm, so a
         * playlist with both a `.m3u` extension AND `audio/x-mpegurl`
         * MIME is refused on either axis independently.
         */
        internal fun acceptAudioDocument(displayName: String, mimeType: String?): Boolean {
            val ext = displayName.substringAfterLast('.', missingDelimiterValue = "")
                .lowercase()
            // Refuse playlists first — defense in depth on both axes.
            // Playlists register under audio/* by legacy convention (audio/x-mpegurl etc.)
            // and would otherwise pass the audio/* admission arm below.
            if (ext in FilesystemScanPolicy.PLAYLIST_EXTENSIONS) return false
            if (mimeType != null && mimeType.lowercase() in FilesystemScanPolicy.PLAYLIST_MIME_TYPES) {
                return false
            }
            if (mimeType != null && mimeType.startsWith("audio/", ignoreCase = true)) return true
            return ext in STANDARD_AUDIO_EXTENSIONS ||
                FilesystemScanPolicy.NICHE_EXTENSIONS.containsKey(ext)
        }

        // HIERARCHICAL_DOCID_AUTHORITIES lives in
        // [com.voxmachinaaudio.player.data.saf.SafConstants] so the walker
        // (this class) and revoke cascade (LibrarySyncManager) cannot drift.
    }
}
