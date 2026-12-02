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

package com.voxmachinaaudio.player.data.enrichment.writeback

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Per-file write-lock primitive. Acquired before a file's write motion; it
 * guards DISPATCH and must also block library-sync from touching the file
 * while held.
 *
 * Main-process-owned, in-memory only: no cross-process or cross-restart
 * durability is claimed or needed. Crash-safety is carried entirely by the
 * Room backup row ([com.voxmachinaaudio.player.data.enrichment.EnrichmentEntity])
 * and the SAF temp-marker recovery contract
 * ([SafDocumentWritePort.recoverOrphanedTemps]), never by this lock
 * surviving a process death. A process crash mid-motion simply drops this
 * lock along with the process; the NEXT motion for the same file re-acquires
 * a fresh lock and the recovery contract (not this class) resolves whatever
 * on-disk state the crash left behind.
 *
 * **Keyed by the ORIGINAL SAF document URI string, not `songId`.** The
 * write motion itself re-keys `songId` at its re-read + rebind step, so
 * `songId` is not a stable identity across the motion's own lifetime; the
 * document URI is the one identity that names "this file" from before the
 * motion starts to after it completes (even though the swap may,
 * provider-dependently, also change the document's own `docId`/URI; see
 * [SafDocumentWritePort] class KDoc; the ORIGINAL URI the caller supplied is
 * still the correct lock key for the ENTIRE motion, since nothing else could
 * observe a different key for the same in-flight write).
 *
 * [TagWriteBackOrchestrator.writeBack] acquires the lock as its first act
 * (after the cheap fenced-format guard) and releases it only after the
 * WHOLE motion, including the re-read + rebind step, completes, via
 * [withLock]'s own `finally`. Released ONLY in a finally, and only AFTER the
 * re-read + rebind completes, never merely after the swap.
 *
 * **WIRED.**
 * [com.voxmachinaaudio.player.data.LibrarySyncManager.syncFilesystem]'s
 * per-file prune consults [isLocked] before flagging a
 * document a deletion candidate. **The bug this closes:** during the
 * crash-atomic swap (delete-original, rename-temp), the document is
 * TRANSIENTLY ABSENT from its folder; a concurrent sync (user "Refresh
 * Library"/"Rescan Library", OR the MediaStore `ContentObserver` auto-firing
 * on the swap's own delete/rename) would otherwise have no way to
 * distinguish "mid-swap" from "genuinely deleted," and could prune the row
 * (or race [LibraryReReadPort.Real]'s post-swap re-insert), a real, if
 * narrow, data-corruption window. [shared] is the ONE process-wide instance
 * BOTH subsystems reference: `MainActivity`'s `EnrichmentReviewViewModel`
 * factory threads it into [TagWriteBackOrchestrator], and
 * `PlaybackViewModel`'s `LibrarySyncManager` construction (the instance that
 * actually prunes; ALL of `sync()`/`fullRescan()`/the ContentObserver path
 * converge on the SAME `syncFilesystem()`) threads it into
 * [com.voxmachinaaudio.player.data.LibrarySyncManager]'s own
 * `writeBackLock` constructor parameter.
 *
 * A library-sync caller ([com.voxmachinaaudio.player.data.LibrarySyncManager])
 * MUST consult [isLocked] (or acquire the same lock via [withLock]) before
 * touching a document this orchestrator currently holds.
 */
class WriteBackLock {
    private val locks = ConcurrentHashMap<String, Mutex>()

    companion object {
        /**
         * The process-wide singleton — see class KDoc's "WIRED" section.
         * `by lazy` mirrors [com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared]'s
         * own established process-singleton idiom in this codebase. Every
         * production caller MUST reference this SAME instance — a
         * caller-constructed `WriteBackLock()` is invisible to every other
         * subsystem and defeats the coordination this class exists for.
         */
        val shared: WriteBackLock by lazy { WriteBackLock() }
    }

    /**
     * Runs [block] while holding the lock for [documentUriKey]. Concurrent
     * callers for DIFFERENT keys never block each other; concurrent callers
     * for the SAME key serialize. Not reentrant for the same coroutine
     * re-acquiring the same key in the same call stack — matches
     * [Mutex]'s own contract; the orchestrator never nests a second acquire
     * for the same key.
     *
     * The backing [Mutex] for a key is never removed once created (a small,
     * bounded leak — one [Mutex] object per unique document ever written
     * across the process lifetime; negligible relative to a library's song
     * count, and simpler/safer than a refcounted eviction scheme that could
     * race a concurrent acquirer against an in-flight removal).
     */
    suspend fun <T> withLock(documentUriKey: String, block: suspend () -> T): T {
        val mutex = locks.computeIfAbsent(documentUriKey) { Mutex() }
        return mutex.withLock { block() }
    }

    /** True iff [documentUriKey] is CURRENTLY held — the check a future
     *  library-sync caller consults before touching the same document. */
    fun isLocked(documentUriKey: String): Boolean = locks[documentUriKey]?.isLocked == true
}
