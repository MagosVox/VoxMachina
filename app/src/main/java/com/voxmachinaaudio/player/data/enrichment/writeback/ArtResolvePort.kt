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

import com.voxmachinaaudio.player.data.LibrarySyncManager

/**
 * Post-write art re-bake seam.
 *
 * [LibraryReReadPort.Real.reReadAfterSwap]'s own re-read (`reReadSingleDocument` →
 * `MediaAnnalist.buildEntity`) already RE-ARMS a swapped row's art (`artResolved=0`,
 * `embeddedArtPath=null`, fresh `apicOffset`/`apicSize`) — but nothing calls
 * [LibrarySyncManager.resolveArt] AFTER that re-read, so without this port the
 * row sits re-armed-but-UNBAKED until the next sync/Force Rescan.
 *
 * **Caller-side hook, never inside the sealed write path.** Re-arming and baking
 * inline at the write-landed step would touch [TagWriteBackOrchestrator]'s own
 * sealed `performMotion()`, borrow the PRIVATE `resolveArtForRow` primitive with its
 * undisclosed catch-ladder/`ingestSemaphore` contract, and re-arm the WRONG id under
 * docid rotation — this port instead exposes the PUBLIC, already semaphore-wrapped,
 * catch-laddered [LibrarySyncManager.resolveArt] entry point for [writeBack] to call
 * from its own tail. **The SOLE call site is
 * [TagWriteBackOrchestrator.writeBack]'s own tail, not [EnrichmentReviewViewModel]
 * or any other VM.** Having each accept-path VM call this port itself,
 * immediately after its own `writeBack()` call, would leave the two revert callers
 * silently uncovered (see [TagWriteBackOrchestrator]'s own `artResolvePort` param
 * KDoc for the full account). Firing from `writeBack()`'s tail instead — outside the
 * held `WriteBackLock` but still inside the orchestrator's own `writeBack()` method,
 * after step 7's re-arm, on exactly the Success/WriteLandedRebindIncomplete/
 * SwapOrphaned outcomes — means every structural caller of `writeBack()` inherits the
 * re-bake for free, with no VM-side wiring left to forget.
 *
 * **Mirrors [LibraryReReadPort]'s own shape** — a narrow single-method port over the
 * SAME dedicated `librarySyncManagerForReRead` instance `MainActivity`'s ViewModel
 * factory already constructs for the write-back re-read seam (never the playback VM's
 * — that field is nullable pre-service-bind, and `cacheDir/art/` is a SHARED directory
 * this dedicated instance's own `resolveArt`/`reapOrphanArt`/`sweepDeadArt` already
 * coordinate against, per that instance's own construction-site KDoc). **Scoped
 * per-factory, not process-global** — `MainActivity` constructs one
 * `librarySyncManagerForReRead` per ViewModel factory (AcoustID's own and Discogs'
 * own are two separate Kotlin instances), each single-instance-shared across ITS
 * OWN `reReadPort`/`artResolvePort`/`parentDocumentUriFor` legs. "The SAME instance"
 * below means within one factory's own construction, never a process-wide singleton.
 * Concurrent `resolveArt` passes on separate instances can run at once (no lock
 * orders them). Each pass reads its work list in bounded pages, so a concurrent pass
 * cannot break another's read; two passes may resolve the same row twice (same cache
 * file, same `artResolved` flip). A tag write that re-arms a row and moves its APIC
 * locator between a page read and that page's commit can still let a stale locator be
 * written; no lock orders the passes, so that window is now one page, not eliminated.
 *
 * [resolveArtAfterWrite] takes no parameter — [LibrarySyncManager.resolveArt] itself
 * scans EVERY `artResolved=0` row (not a single targeted `songId`), which post-write is
 * normally just the one re-armed row from this dispatch; a caller-supplied `songId`
 * would be misleading (the call does not filter to it).
 */
interface ArtResolvePort {

    suspend fun resolveArtAfterWrite()

    /** Production implementation — delegates to [librarySyncManager]'s own
     *  [LibrarySyncManager.resolveArt] (already `Dispatchers.IO` + `ingestSemaphore` +
     *  typed catch-ladder — reused AS-IS, no new concurrency/error-handling surface). */
    class Real(private val librarySyncManager: LibrarySyncManager) : ArtResolvePort {
        override suspend fun resolveArtAfterWrite() {
            librarySyncManager.resolveArt()
        }
    }
}
