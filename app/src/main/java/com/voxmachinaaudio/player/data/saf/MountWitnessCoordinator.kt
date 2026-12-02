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

package com.voxmachinaaudio.player.data.saf

import android.content.ContentResolver
import android.net.Uri
import android.util.Log
import com.voxmachinaaudio.player.audio.decode.FfmpegNativeBridge
import com.voxmachinaaudio.player.data.db.LibraryRootEntity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Runtime-only singleton that witnesses per-root reachability via an ffmpeg-decode probe
 * and publishes the result as [unreachableRoots].
 *
 * ## Design
 * A root is declared **unreachable** only when ALL probe attempts against its sampled files
 * fail (all-fail → unreachable; fail-open). A root with fewer than [PROBE_FILE_COUNT]
 * cached rows, a timeout, or any inconclusive probe result is treated as **reachable**.
 *
 * [unreachableRoots] is the sole witness consumed by:
 *  - LibrarySyncManager walk-set filter (excludes dead roots from the walk)
 *  - SongDao.availableSongs hide filter / PlaybackViewModel libraryFeed rewire
 *
 * **NEVER persisted** — the set is ephemeral. Persisting it would be a latch and violates
 * derive-don't-latch. On cold-start the set is empty (fail-open); the
 * BroadcastReceiver on PlaybackService fires the probe on every relevant media event.
 *
 * ## Candidate source
 * Candidates are ALREADY-SCANNED `SongEntity.uri` rows under the root, NOT a fresh
 * `buildChildDocumentsUriUsingTree` listing of the root's direct children.
 * A direct-children listing is inert for deep-nested libraries (Artist/Album/track layout,
 * nothing at root depth-1 → zero candidates → fail-open → root never declared unreachable).
 * Sampling cached row URIs defeats phantom listings identically (a removed drive cannot
 * serve real bytes of cached files) AND works at any nesting depth.
 *
 * The [candidateProvider] seam accepts a `suspend (RootKey) -> List<Uri>` lambda so tests
 * can inject pre-built candidate lists without touching Android framework or the DAO.
 * Production wires this from the `SongDao.probeUrisForHierarchicalRoot` /
 * `probeUrisForOpaqueRoot` queries (injected at PlaybackService construction).
 *
 * Root with 0 cached rows → reachable (nothing to hide; fail-open).
 *
 * ## Probe timeout
 * [withTimeoutOrNull] at [PROBE_TIMEOUT_MS] is the **outermost** wrapper around the full
 * chain — ContentResolver.openFileDescriptor AND FfmpegNativeBridge.openFromFdSingleLink AND the
 * first-frame decode. Wrapping only the native decode would allow the binder
 * openFileDescriptor call to stall for 10–30s on a yanked volume.
 *
 * ## Thread-pool exhaustion protection
 * [withTimeoutOrNull] cancels the coroutine but NOT the blocked binder thread — a parked
 * binder thread can stall for 5–30 s on a yanked drive regardless of coroutine cancellation.
 * To prevent these parked threads from exhausting the shared [Dispatchers.IO] pool (cap 64),
 * the blocking [probeSingleFileProduction] call executes on [probeDispatcher] — a dedicated
 * [PROBE_CONCURRENCY]-thread daemon pool isolated from [Dispatchers.IO]. At most
 * [PROBE_CONCURRENCY] threads can ever park; they can never crowd out unrelated app IO.
 * [probeSemaphore] bounds concurrent coroutine admission to [probeDispatcher]; both limits
 * are set to [PROBE_CONCURRENCY] so they are belt-and-suspenders rather than independent.
 *
 * ## Housing
 * Constructed once in PlaybackService (the BroadcastReceiver host). Injected into
 * LibrarySyncManager and exposed as a read-only StateFlow to PlaybackViewModel. NOT
 * constructed inside LSM (sync-scoped; lifetime mismatch).
 *
 * @param contentResolver ContentResolver for openFileDescriptor calls. Null only in tests
 *   that supply a complete [openFd] implementation and [candidateProvider].
 * @param candidateProvider Returns up to [PROBE_FILE_COUNT] candidate URIs for a given root
 *   key. Production: wired from SongDao probe queries (hierarchical/opaque dispatch).
 *   Tests: supply a fake list via this seam without touching the DAO or SAF.
 *   Root with 0 candidates → reachable (fail-open).
 * @param openFd Testability seam — invoked once per candidate URI. Returns true if at least
 *   one frame was decoded (file reachable), false on any failure. The outermost
 *   [withTimeoutOrNull] wraps this call inside [probeOneRoot]. Production default executes
 *   the full chain: openFileDescriptor + openFromFdSingleLink + readFrames + FD-close on failure.
 */
open class MountWitnessCoordinator(
    private val contentResolver: ContentResolver?,
    /**
     * Returns up to [PROBE_FILE_COUNT] candidate URIs for the given root key.
     *
     * Production: wired from SongDao, respecting the hierarchical/opaque dispatch
     * (hierarchical authority → parentDocId-prefix query; opaque → treeAuthority-only query).
     * Tests: return a pre-built list without touching the DAO or SAF framework.
     *
     * 0 results → root treated as reachable (fail-open — no cached rows means
     * nothing to hide; a blank grant is not evidence of removal).
     *
     * No default — callers must supply the provider explicitly.
     * A default of `{ _ -> emptyList() }` would silently make the probe inert if a future
     * construction site omitted the argument. Production (PlaybackService) always passes
     * `buildCandidateProvider(songDao)`; tests use the secondary test-only constructor
     * which supplies a fake lambda. Having no default forces the compiler to enforce
     * that every primary-constructor call-site remains explicit.
     */
    private val candidateProvider: suspend (RootKey) -> List<Uri>,
    /**
     * Testability seam: invoked once per candidate URI.
     * Returns true if at least one frame was decoded (file reachable), false on any failure.
     * The outermost [withTimeoutOrNull] in [probeOneRoot] wraps this call.
     *
     * Production: executes the full chain — openFileDescriptor + openFromFdSingleLink + readFrames.
     * Test: may block beyond [PROBE_TIMEOUT_MS] to assert timeout-cancels-within-bound.
     */
    private val openFd: suspend (Uri) -> Boolean = { uri ->
        val resolver = contentResolver
        if (resolver == null) false else probeSingleFileProduction(resolver, uri)
    },
    /**
     * Concurrency semaphore bounding simultaneous in-flight probe coroutines.
     *
     * Default is the shared production [probeSemaphore]. Tests may inject a custom
     * semaphore to assert that the production concurrency-bounding path is exercised
     * (a future edit removing `withPermit` from
     * `probeOneRoot` MUST fail any test that injects a blocking semaphore and asserts
     * concurrency is bounded). Injecting here keeps the production default correct
     * without reflection-based introspection.
     */
    internal val semaphore: Semaphore = probeSemaphore,
) {
    /**
     * Test-only constructor — takes [candidateProvider], [openFd], and optionally a custom
     * [semaphore] for concurrency-bounding tests. No ContentResolver is used; all SAF
     * queries are bypassed via the two seams.
     */
    @Suppress("UNUSED")
    internal constructor(
        candidateProvider: suspend (RootKey) -> List<Uri>,
        openFd: suspend (Uri) -> Boolean,
        semaphore: Semaphore = probeSemaphore,
    ) : this(
        contentResolver = null,
        candidateProvider = candidateProvider,
        openFd = openFd,
        semaphore = semaphore,
    )


    /**
     * Serializes concurrent [probeRoots] callers so a late-completing stale probe cannot
     * overwrite a more-recently-completed fresh one.
     *
     * Two callers may invoke [probeRoots] concurrently:
     *  - Sync-entry path (Dispatchers.IO, LibrarySyncManager:3052)
     *  - Broadcast receiver path (serviceScope, PlaybackService)
     *
     * Both publish `_unreachableRoots.value = …` wholesale; without serialization, a
     * stale slow probe completing after a fast fresh one overwrites the fresh result
     * (lost-update race). The mutex ensures callers execute [probeRoots] sequentially;
     * the last-to-COMPLETE probe wins — which is the most-recent observation (correct).
     *
     * **Deadlock safety:** the sync-entry path DOES hold the LSM
     * `rescanMutex` when it reaches [probeRoots] (rescanMutex is acquired in
     * LibrarySyncManager before `syncFilesystem`, which calls [probeRoots] at LSM:3052).
     * This is nonetheless deadlock-free because the lock graph has NO CYCLE: [probeRoots]
     * acquires ONLY [probeMutex] and never reaches back for `rescanMutex` (or any LSM/DB
     * lock) — `probeOneRoot` → `openFd` → ffmpeg JNI, no path returns to LSM. So the strict
     * order is always rescanMutex (outer, sync-entry only) → probeMutex (inner). The
     * broadcast path holds no LSM lock at all (debounced serviceScope.launch,
     * PlaybackService.kt:1398-1420), so it only ever takes probeMutex.
     * **Invariant to preserve:** [probeRoots]'s body must NEVER acquire an LSM/DB lock — if
     * it ever does, that creates the reverse order (probeMutex → rescanMutex) and a genuine
     * deadlock. Keep probeMutex strictly innermost.
     * Probe-then-filter ordering is preserved: the sync-entry caller awaits [probeRoots]
     * (which now also awaits this mutex), then reads [unreachableRoots].value.
     *
     * `internal` visibility — exposed only for the mutex-serialization test, which
     * acquires the lock externally to verify that a concurrent [probeRoots] call suspends
     * until the lock is released (proving the mutex is the actual gate). Production callers
     * never touch this field.
     */
    internal val probeMutex = Mutex()


    private val _unreachableRoots = MutableStateFlow<Set<RootKey>>(emptySet())

    /**
     * Runtime-only set of roots whose probe found ALL sampled files unreadable.
     *
     * Empty on cold-start (fail-open). Never persisted.
     * Updated by [probeRoots] via the PlaybackService BroadcastReceiver.
     */
    val unreachableRoots: StateFlow<Set<RootKey>> = _unreachableRoots.asStateFlow()


    /**
     * Probe all [roots] for reachability and update [unreachableRoots].
     *
     * Probe semantics (fail-open):
     *  - Query [PROBE_FILE_COUNT] cached URIs per root via [candidateProvider].
     *  - 0 cached rows → root **reachable** (no evidence of removal).
     *  - Fewer than [PROBE_FILE_COUNT] rows found → root **reachable** (insufficient
     *    evidence; fail-open).
     *  - ALL [PROBE_FILE_COUNT] attempts fail → root declared **unreachable**.
     *  - Any probe passes → root **reachable**.
     *  - [roots] empty → set cleared to empty (fail-open).
     *
     * This suspends and BLOCKS until all roots are probed. Callers MUST call this before
     * reading [unreachableRoots] (sync-entry probe-ordering requirement).
     *
     * @param roots             LibraryRootEntity list from the DAO — same list the sync walk will use.
     * @param currentlyPlayingUri URI of the actively-playing file to skip.
     */
    open suspend fun probeRoots(
        roots: List<LibraryRootEntity>,
        currentlyPlayingUri: String? = null,
    ) {
        // probeMutex serializes concurrent callers (sync-entry + broadcast receiver) so a
        // stale slow probe cannot overwrite a more-recently-completed fresh one (lost-update
        // race). The last-to-COMPLETE probe wins — i.e. the most-recent observation. See
        // [probeMutex] KDoc for the lock-ordering invariant.
        probeMutex.withLock {
            if (roots.isEmpty()) {
                _unreachableRoots.value = emptySet()
                return@withLock
            }
            val newUnreachable = mutableSetOf<RootKey>()
            for (root in roots) {
                val treeUri = Uri.parse(root.treeUri) ?: continue
                val auth = treeUri.authority ?: continue
                val rootDocId = try {
                    android.provider.DocumentsContract.getTreeDocumentId(treeUri)
                } catch (_: IllegalArgumentException) {
                    // Malformed URI — treat as reachable.
                    continue
                } ?: continue
                val rootKey = RootKey(auth, rootDocId)

                val reachable = probeOneRoot(rootKey, currentlyPlayingUri)
                if (!reachable) {
                    newUnreachable += rootKey
                    Log.i(TAG, "probeRoots: root UNREACHABLE — $auth:$rootDocId")
                } else {
                    Log.d(TAG, "probeRoots: root reachable — $auth:$rootDocId")
                }
            }
            _unreachableRoots.value = newUnreachable
        }
    }

    /**
     * Probe a single root. Returns true if reachable, false if all probes failed.
     *
     * Queries [PROBE_FILE_COUNT] cached URIs via [candidateProvider], then probes each.
     *
     * Fail-open conditions (all return true):
     *  - 0 cached rows (nothing to hide — empty grant is not evidence of removal)
     *  - Fewer than [PROBE_FILE_COUNT] rows (insufficient evidence)
     *  - Any probe passes
     *
     * The instance [semaphore] bounds concurrent coroutine admission to [probeDispatcher]; the
     * dedicated [probeDispatcher] pool (sized [PROBE_CONCURRENCY], isolated from [Dispatchers.IO])
     * is what actually bounds parked binder threads — the semaphore is belt-and-suspenders.
     *
     * `internal` — exposed for tests that drive the concurrency path directly without
     * going through `probeRoots` (which requires Android URI parsing).
     */
    internal suspend fun probeOneRoot(
        rootKey: RootKey,
        currentlyPlayingUri: String?,
    ): Boolean = withContext(Dispatchers.IO) {
        val candidates = candidateProvider(rootKey)
            .filter { uri ->
                // Never probe the currently-playing file's handle.
                currentlyPlayingUri == null || uri.toString() != currentlyPlayingUri
            }
        if (candidates.isEmpty()) {
            // 0 cached rows → reachable (nothing to hide; fail-open).
            return@withContext true
        }
        if (candidates.size < PROBE_FILE_COUNT) {
            // Fewer than N files — insufficient evidence for an all-fail judgement; fail-open.
            return@withContext true
        }

        for (candidateUri in candidates) {
            // semaphore bounds concurrent coroutine admission to probeDispatcher.
            // probeDispatcher (PROBE_CONCURRENCY daemon threads, isolated from Dispatchers.IO)
            // is what bounds parked binder threads — the semaphore is belt-and-suspenders so
            // admitted coroutines never queue behind a parked thread inside the pool.
            // Uses the instance semaphore (injectable for tests; defaults to probeSemaphore).
            val passed = semaphore.withPermit {
                // OUTERMOST timeout — wraps the full chain including openFileDescriptor.
                withTimeoutOrNull(PROBE_TIMEOUT_MS) {
                    openFd(candidateUri)
                } ?: false
            }
            if (passed) return@withContext true // One pass → root reachable.
        }
        false // All probes failed → unreachable.
    }

    /**
     * Test-only backdoor for injecting a pre-computed unreachable set directly
     * (used by [MountWitnessCoordinatorTestHarness] to bypass the real SAF listing
     * without reflection). Not called in production; named with ForTest suffix per
     * convention. `internal` — scoped to the same module as the test source set.
     */
    internal fun setUnreachableRootsForTest(roots: Set<RootKey>) {
        _unreachableRoots.value = roots
    }

    companion object {
        private const val TAG = "MountWitnessCoordinator"

        /**
         * Number of cached-row URIs to sample per root. ALL must fail for a root to be declared
         * unreachable. If fewer than this many cached rows exist under the root, the root
         * is declared reachable (insufficient evidence — fail-open).
         *
         * 0 cached rows → always reachable (nothing to hide).
         */
        internal const val PROBE_FILE_COUNT = 10

        /**
         * Outermost timeout per file probe. Covers ContentResolver.openFileDescriptor
         * AND FfmpegNativeBridge.openFromFdSingleLink AND first-frame read.
         */
        internal const val PROBE_TIMEOUT_MS = 150L

        /**
         * Maximum concurrent probe coroutines and dedicated probe threads in-flight
         * simultaneously.
         *
         * Both [probeSemaphore] (coroutine admission) and [probeDispatcher] (blocking-thread
         * pool size) are sized to this constant, making them belt-and-suspenders: a coroutine
         * must acquire the semaphore before being dispatched, and the dispatcher has exactly
         * this many threads to park on. Neither limit can be exceeded independently.
         */
        internal const val PROBE_CONCURRENCY = 2

        /**
         * Bounds concurrent coroutine admission into [probeDispatcher].
         *
         * [withTimeoutOrNull] cancels the coroutine but NOT the parked binder thread;
         * [probeDispatcher] (sized to [PROBE_CONCURRENCY] daemon threads) is the actual
         * isolation boundary that prevents parked threads from exhausting [Dispatchers.IO].
         * This semaphore is belt-and-suspenders: it limits admitted coroutines to match the
         * pool size so no coroutine queues behind a parked thread in the same pool.
         *
         * Tests may inject a custom semaphore to assert the production withPermit path is
         * exercised.
         */
        internal val probeSemaphore = Semaphore(PROBE_CONCURRENCY)

        /**
         * Dedicated bounded daemon dispatcher for the blocking probe IO.
         *
         * [withTimeoutOrNull] cancels the coroutine but NOT the parked OS binder thread —
         * a yanked-drive openFileDescriptor call can park for 5–30 s. Running these calls on
         * [Dispatchers.IO] (cap 64) would allow up to 64 threads to park and crowd out
         * unrelated app IO under a multi-root yank / mount-storm.
         *
         * This pool is sized to [PROBE_CONCURRENCY] daemon threads and is isolated from
         * [Dispatchers.IO]. At most [PROBE_CONCURRENCY] threads can ever park on probe IO.
         * Daemon threads so the pool never blocks JVM exit. Process-scoped singleton
         * (parallel to [probeSemaphore]).
         */
        private val probeDispatcher = java.util.concurrent.Executors.newFixedThreadPool(PROBE_CONCURRENCY) { r ->
            Thread(r, "vox-mount-probe").apply { isDaemon = true }
        }.asCoroutineDispatcher()

        /**
         * Debounce delay for the BroadcastReceiver handler (hub-bounce suppression).
         * Named constant; consumed by PlaybackService's media-event handler.
         */
        internal const val MOUNT_EVENT_DEBOUNCE_MS = 300L

        /**
         * Production probe implementation.
         *
         * Executes the full chain: ContentResolver.openFileDescriptor → detachFd() →
         * FfmpegNativeBridge.openFromFdSingleLink → readFrames(maxFrames=1). FfmpegNativeBridge
         * FD ownership (jni_fd_ownership_charter.md): once the detached fd is passed to
         * [FfmpegNativeBridge.openFromFdSingleLink], native takes SOLE ownership and closes it on
         * EVERY path — success (decoder destructor via [FfmpegNativeBridge.close]) and
         * failure (every OpenFromFd branch closes the fd before returning 0; the pre-entry
         * throwable, e.g. UnsatisfiedLinkError, is reclaimed by the bridge's own onError).
         * Kotlin MUST NOT touch the fd after detachFd() on any other path. We therefore
         * never close it here: closing it (e.g. `adoptFd(rawFd).close()` on the 0L path)
         * would double-close an fd native had already closed, risking a use-after-recycle of a
         * concurrently-opened fd. The bridge already guarantees no leak.
         *
         * Returns true if at least one frame was decoded (or endOfStream for very-short files).
         *
         * NOT wrapped in withTimeoutOrNull here — the outermost timeout lives in [probeOneRoot]
         * so the suspend frame is the one that gets cancelled.
         */
        internal suspend fun probeSingleFileProduction(
            resolver: ContentResolver,
            uri: Uri,
        ): Boolean = withContext(probeDispatcher) {
            var handle = 0L
            try {
                val pfd = resolver.openFileDescriptor(uri, "r") ?: return@withContext false
                // The single-link open: the witness asks only whether a
                // frame decodes, so it does not pay for mapping chained Ogg files at open.
                // detachFd() is the immediate argument to openFromFdSingleLink(): the bridge consumes
                // the fd on ALL paths from the moment it is passed (charter). No statement
                // may sit between detach and hand-off, and the fd is never touched again.
                handle = FfmpegNativeBridge.openFromFdSingleLink(pfd.detachFd())
                if (handle == 0L) return@withContext false // fd already closed by native.
                val result = FfmpegNativeBridge.readFrames(handle, 1)
                result != null && (result.frameCount > 0 || result.endOfStream)
            } catch (_: Throwable) {
                false
            } finally {
                // Close the native decoder handle on success. The raw fd is owned by native
                // (charter) and is NEVER closed here — doing so would double-close.
                if (handle != 0L) FfmpegNativeBridge.close(handle)
            }
        }

        /**
         * Build the production [candidateProvider] lambda from a [SongDao].
         *
         * Performs the hierarchical/opaque dispatch:
         *  - Hierarchical authorities ([SafConstants.HIERARCHICAL_DOCID_AUTHORITIES]):
         *    query by parentDocId == rootDocId OR parentDocId LIKE "$rootDocId/%".
         *  - Opaque authorities (Samsung MyFiles etc.): query by treeAuthority only.
         *
         * Returns up to [PROBE_FILE_COUNT] URIs. The resulting [Uri] objects are parsed
         * from the stored uri strings; any unparsable string is silently dropped.
         *
         * @param songDao Production DAO instance.
         */
        fun buildCandidateProvider(
            songDao: com.voxmachinaaudio.player.data.db.SongDao,
        ): suspend (RootKey) -> List<Uri> = { rootKey ->
            val auth = rootKey.treeAuthority
            val rootDocId = rootKey.rootDocId
            val uriStrings: List<String> = if (auth in SafConstants.HIERARCHICAL_DOCID_AUTHORITIES) {
                // Hierarchical: parentDocId prefix range — covers all nesting depths.
                // Escape LIKE metacharacters in rootDocId
                // so only the trailing '%' is a wildcard. The delete-cascade path uses BETWEEN to
                // avoid this entirely; here we escape instead. Order: backslash first, then %, then _.
                // The DAO query uses ESCAPE '\' (SQLite) matching the escape char below.
                songDao.probeUrisForHierarchicalRoot(
                    treeAuthority = auth,
                    rootDocId = rootDocId,
                    rootDocIdPrefix = "${escapeLike(rootDocId)}/%",
                    limit = PROBE_FILE_COUNT,
                )
            } else {
                // Opaque: authority-only — docIds have no hierarchical structure.
                songDao.probeUrisForOpaqueRoot(
                    treeAuthority = auth,
                    limit = PROBE_FILE_COUNT,
                )
            }
            uriStrings.mapNotNull { s -> runCatching { Uri.parse(s) }.getOrNull() }
        }

        /**
         * Escape LIKE metacharacters in [s] for use with `ESCAPE '\'` (SQLite).
         *
         * rootDocId values that contain `%` or `_`
         * would otherwise act as wildcards in the LIKE pattern, matching unrelated parentDocId
         * values. Backslash is escaped first so that a literal `\` in the input does not
         * accidentally escape a subsequently-added `%` or `_` escape sequence.
         *
         * The companion delete-cascade uses BETWEEN to sidestep LIKE entirely; this helper
         * is the correct fix for the probe-prefix path, which uses LIKE by design.
         */
        private fun escapeLike(s: String): String = s
            .replace("\\", "\\\\") // backslash first
            .replace("%", "\\%")
            .replace("_", "\\_")
    }
}
