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

import android.content.Context
import android.net.Uri
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicReference

/**
 * Startup recovery of durable in-flight-swap markers.
 *
 * [SwapMarkerRecovery]'s parent-directory set comes ENTIRELY from durable
 * [PendingSwapMarker]s [TagWriteBackOrchestrator] recorded at write time
 * (never a JOIN to a mutable table — a delisted song's temp would be lost
 * forever — and never a bare tree URI, which throws in `getDocumentId`; see
 * [PendingSwapStore]'s own class KDoc), and every recovery for a given
 * marker runs under [WriteBackLock.withLock] for that SAME
 * `documentUriKey` — the identical lock [TagWriteBackOrchestrator.writeBack]
 * itself acquires, so a genuinely-concurrent write for the same file can
 * never race this recovery pass.
 *
 * **Scope boundary.** A directory deleted or unmounted
 * by the OS or another app between the crash and this recovery running is
 * genuinely unrecoverable — [documentNamed][DocumentWritePort.documentNamed]
 * (transitively, [recoverOrphanedTemps][DocumentWritePort.recoverOrphanedTemps])
 * simply finds nothing there, the marker is treated as resolved (nothing
 * left to lose at that name), and this class silently no-ops for it. This is
 * the correct, honest behavior for that case, not a defect: no amount of
 * bookkeeping can recover bytes the OS itself already discarded.
 *
 * **Best-effort, never throws.** Every per-marker recovery is individually
 * wrapped — one bad marker (unparsable URI, provider gone) must never sink
 * every other marker's own recovery, and a startup recovery pass must never
 * crash app launch. [CancellationException] is the sole exception rethrown
 * (structured-concurrency cooperative cancellation, never swallowed).
 */
class SwapMarkerRecovery(
    private val pendingSwapStore: PendingSwapStorePort,
    private val documentWritePort: DocumentWritePort,
    private val writeBackLock: WriteBackLock,
) {

    /**
     * Resolves every currently-pending marker. The overwhelming common case
     * — zero markers, since a write orphaning its temp is itself rare — is a
     * single empty-DataStore read followed by an immediate return; this adds
     * negligible startup latency on that path.
     */
    suspend fun recoverAll() {
        val markers = try {
            pendingSwapStore.all()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Throwable) {
            Log.e(TAG, "recoverAll: failed reading the pending-swap ledger — best-effort, leaving recovery for next startup", e)
            return
        }
        if (markers.isEmpty()) return

        for (marker in markers) {
            try {
                writeBackLock.withLock(marker.documentUriKey) {
                    recoverOne(marker)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Log.e(TAG, "recoverAll: best-effort recovery failed for ${marker.documentUriKey} — leaving marker pending for next startup", e)
            }
        }
    }

    /**
     * Resolves ONE marker: runs [DocumentWritePort.recoverOrphanedTemps] over
     * the marker's own captured parent directory, then queries
     * [DocumentWritePort.documentNamed] for the marker's `tempName` to decide
     * whether the temp is STILL the sole survivor (marker stays pending),
     * genuinely resolved by any means — promoted, reaped, or simply no
     * longer present (marker is cleared) — or the resolution itself could
     * not be DETERMINED at all (marker stays pending). See
     * [DocumentWritePort.documentNamed]'s own KDoc for why this is the
     * correct per-marker resolved signal: [DocumentWritePort.RecoveryReport]
     * batches a whole directory's temps in one pass and does not expose a
     * per-temp result, and clearing a marker whose temp is genuinely STILL
     * present (an unresolved promote failure) would re-create exactly the
     * permanent-loss bug this whole design exists to close.
     *
     * **[DocumentWritePort.DocumentLookupResult.Undetermined] is fail-closed
     * too.** A transient listing failure
     * DURING this exact query (permission not yet re-granted at cold boot, a
     * provider hiccup, an SD card not yet remounted) is NOT evidence the
     * temp is gone — [documentWritePort.recoverOrphanedTemps] above already
     * swallows a per-parent listing failure silently (`continue`, never a
     * throw — see [SafDocumentWritePort.recoverOrphanedTemps]), so this
     * SAME transient condition can reach THIS query too, entirely
     * independent of whether the promote actually succeeded moments
     * earlier. Treating [DocumentWritePort.DocumentLookupResult.Undetermined]
     * as "clear it" would risk the exact permanent-loss bug this whole
     * design exists to close; only a confirmed
     * [DocumentWritePort.DocumentLookupResult.Absent] clears the marker.
     */
    private suspend fun recoverOne(marker: PendingSwapMarker) {
        val parentUri = runCatching { Uri.parse(marker.parentDocumentUri) }.getOrNull()
        if (parentUri == null) {
            Log.e(TAG, "recoverOne: unparsable parentDocumentUri for marker ${marker.documentUriKey} — leaving marker pending")
            return
        }

        documentWritePort.recoverOrphanedTemps(listOf(parentUri))

        when (documentWritePort.documentNamed(parentUri, marker.tempName)) {
            is DocumentWritePort.DocumentLookupResult.Present -> {
                Log.w(
                    TAG,
                    "recoverOne: temp \"${marker.tempName}\" for ${marker.documentUriKey} is still present after " +
                        "recoverOrphanedTemps (promote-rename must have failed again) — keeping marker pending",
                )
            }
            DocumentWritePort.DocumentLookupResult.Absent -> {
                pendingSwapStore.clear(marker.documentUriKey)
            }
            DocumentWritePort.DocumentLookupResult.Undetermined -> {
                Log.w(
                    TAG,
                    "recoverOne: could not determine whether temp \"${marker.tempName}\" for " +
                        "${marker.documentUriKey} still exists (transient listing failure) — keeping marker " +
                        "pending rather than risk clearing it on ambiguous evidence",
                )
            }
        }
    }

    companion object {
        private const val TAG = "SwapMarkerRecovery"
    }
}

/**
 * Process-wide memoized gate ensuring [SwapMarkerRecovery.recoverAll] runs
 * EXACTLY ONCE per process, and completes BEFORE the first prune-capable
 * library sync is allowed to run — i.e. before the first
 * [com.voxmachinaaudio.player.data.LibrarySyncManager.syncFilesystem]
 * prune, since that prune is the earliest point a crash-orphaned temp from
 * a PRIOR run could otherwise be mistaken for a genuinely-deleted file (the
 * same transient-absence race [WriteBackLock]'s own KDoc documents for a
 * SAME-session swap).
 *
 * **Seam choice.** Every prune-capable
 * library sync launch in [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]
 * — the private `bindLibrarySync`'s (called by [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel.bindService])
 * own two `syncAndResolveArt()` launches (cold start + every subsequent
 * `ContentObserver`-triggered re-sync) AND EVERY OTHER
 * prune-capable launch site in that class (`rescanLibrary`, `refreshLibrary`,
 * the 3-arg `onLibraryRootGranted` novel-grant escalation,
 * `triggerRescanWithPermissionGate`, `onPermissionGateResolved`'s own two
 * launch sites) — routes through this ONE `ensureRecovered` gate via that
 * class's own private `launchRecoveredSync` helper (see that method's own
 * KDoc for the full call-site enumeration). The memoization below makes
 * every call after the first an effectively free no-op.
 * [com.voxmachinaaudio.player.data.LibrarySyncManager] itself
 * is deliberately left untouched — this gate lives entirely at
 * the CALLER boundary, not inside the sync engine.
 *
 * **Self-contained construction, not MainActivity-injected.**
 * [PlaybackViewModel] constructs its own `LibrarySyncManager`/DAO/store
 * dependencies directly inside `bindService` from the `Context` it is handed
 * there (see e.g. its own `WriteBackLock.shared` reference) — it receives no
 * constructor-injected dependencies from `MainActivity`'s Compose tree the
 * way `EnrichmentReviewViewModel` does via a custom `ViewModelProvider.Factory`.
 * Threading a `SwapMarkerRecovery` instance through `bindService`'s existing
 * `(service, context)` signature would mean either widening that signature
 * (touching every call site) or standing up a new DI seam neither this gate
 * nor its sibling `MainActivity`-constructed `TagWriteBackOrchestrator` (the
 * OTHER production caller of this same `PendingSwapStore`) actually need.
 * This object instead mirrors [WriteBackLock.shared] /
 * [com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker.shared]'s
 * own established "self-contained process singleton, constructed lazily from
 * an application `Context` at first use" idiom — production construction
 * still uses the SAME [WriteBackLock.shared] singleton, a real
 * [SafDocumentWritePort], and a [PendingSwapStore] whose underlying DataStore
 * file is the SAME one `MainActivity`'s own `TagWriteBackOrchestrator`
 * wiring reads and writes (DataStore's `preferencesDataStore` delegate is
 * itself a process-wide-single-instance-per-file-name cache keyed off
 * `applicationContext`, so two independently-constructed `PendingSwapStore`s
 * pointed at the same Context safely converge on one underlying file — no
 * duplicate-instance hazard).
 */
object SwapMarkerRecoveryGate {
    /**
     * **Thread-safety.** [ensureRecovered] is genuinely called from
     * multiple threads in production: every one of
     * [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]'s 9
     * gated launch sites (see [launchRecoveredSync]'s own KDoc for the full
     * enumeration) dispatches on `Dispatchers.IO` — a real, multi-threaded
     * pool, not `Main.immediate` — and
     * [com.voxmachinaaudio.player.MainActivity] itself binds the
     * playback service from two separate sites plus reconnect callbacks, so
     * two genuinely concurrent cold calls to [ensureRecovered] from
     * different threads is a real production shape, not a hypothetical one.
     * [AtomicReference] plus the CAS-with-retry loop in [ensureRecovered]
     * below makes the check-then-create on [gate] atomic: EXACTLY one
     * winning thread ever constructs a [CompletableDeferred] and runs
     * [SwapMarkerRecovery.recoverAll]; every other concurrent caller
     * (including ones that lose a CAS race mid-flight) converges on
     * `await()`-ing that SAME instance, never runs recovery a second time in
     * parallel with it, and never proceeds past [ensureRecovered] before
     * that ONE recovery pass has actually completed.
     */
    private val gate = AtomicReference<CompletableDeferred<Unit>?>(null)

    /**
     * Test-only substitute for the real [SwapMarkerRecovery.recoverAll] pass
     * — mirrors [com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel]'s
     * own `@VisibleForTesting`-overridable `storageVolumeProvider` field
     * idiom. `null` in every production build (never set outside a test).
     * Exists because Robolectric cannot simulate a third-party
     * [android.provider.DocumentsProvider]'s children listing ([SafDocumentWritePort]
     * class KDoc), so the REAL recovery pass cannot be driven end-to-end in
     * a JVM test — this override lets [SwapMarkerRecoveryGateTest] instead
     * prove [ensureRecovered]'s own ordering-barrier CONTRACT (a caller
     * awaiting this function genuinely cannot proceed until whatever
     * recovery work is configured has completed) without needing a real SAF
     * provider at all.
     */
    @androidx.annotation.VisibleForTesting
    var recoveryOverride: (suspend () -> Unit)? = null

    /** Test-only teardown — resets both the memoized completion state and
     *  any [recoveryOverride], so each test starts from a fresh,
     *  never-recovered gate. This object is a process-wide singleton
     *  (exactly the point, in production) that would otherwise leak
     *  completed state across tests sharing the same JVM/Robolectric
     *  process — mirrors [EnrichmentPreferenceStore.clearAllForTest]'s own
     *  rationale. */
    @androidx.annotation.VisibleForTesting
    fun resetForTest() {
        gate.set(null)
        recoveryOverride = null
    }

    /**
     * Suspends until [SwapMarkerRecovery.recoverAll] has completed at least
     * once for this process. The FIRST caller across the whole process to
     * WIN the [AtomicReference.compareAndSet] below actually runs recovery;
     * every other caller (including the same caller again, and every caller
     * that raced and lost) suspends on the same [CompletableDeferred] and
     * returns as soon as it completes — already-complete, this is an
     * immediate return, not a new suspension.
     *
     * **CAS-with-retry, not `Mutex`.**
     * [gate]'s check-then-create is made atomic via
     * [AtomicReference.compareAndSet] in a loop rather than a suspending
     * `Mutex.withLock`: a `Mutex` would serialize the WHOLE recovery pass
     * behind lock acquisition for every caller, including ones that only
     * need to `await()` an already-in-flight or already-complete result; the
     * CAS loop instead lets every LOSING caller fall straight through to
     * `await()` on the winner's [CompletableDeferred] with no lock
     * contention at all, and only the WINNING caller ever does the
     * (comparatively expensive) construct-and-run work. The loop's own retry
     * closes a genuine (if narrow) race a single non-looping re-read would
     * leave open: if a loser's CAS fails because a winner already published
     * its [CompletableDeferred], but that SAME winner then hits the
     * [CancellationException] branch below and resets [gate] back to `null`
     * before the loser's very next read, a single re-read could observe
     * `null` again and (correctly) re-attempt its OWN CAS rather than
     * silently proceeding as if recovery had completed — the loop is what
     * lets that re-attempt happen instead of the loser reading a stale
     * non-null reference or an already-exceptional deferred it never itself
     * raced to create.
     */
    suspend fun ensureRecovered(context: Context) {
        while (true) {
            val existing = gate.get()
            if (existing != null) {
                existing.await()
                return
            }
            val candidate = CompletableDeferred<Unit>()
            if (!gate.compareAndSet(null, candidate)) {
                // Lost the race -- another thread published its own
                // CompletableDeferred (or reset back to null after a
                // cancellation) between this loop's read and this CAS
                // attempt. Loop back and re-read rather than assume either
                // outcome.
                continue
            }
            // Won the race -- this thread, and only this thread, runs the
            // real (or overridden) recovery pass and owns `candidate`.
            try {
                val override = recoveryOverride
                if (override != null) {
                    override()
                } else {
                    val appContext = context.applicationContext
                    val recovery = SwapMarkerRecovery(
                        pendingSwapStore = PendingSwapStore(appContext),
                        documentWritePort = SafDocumentWritePort(appContext.contentResolver),
                        writeBackLock = WriteBackLock.shared,
                    )
                    recovery.recoverAll()
                }
                candidate.complete(Unit)
            } catch (e: CancellationException) {
                // recoverAll() itself is best-effort and swallows every failure
                // EXCEPT cancellation (its own class KDoc) — reaching this branch
                // means the CALLING coroutine's own scope is being torn down, not
                // a recovery defect. Reset [gate] back to null (CAS'd off THIS
                // candidate specifically, never a blind overwrite -- a fresh
                // winner could already have published its OWN candidate here by
                // the time this branch runs) so a FUTURE, fresh call (a new
                // process, or a new scope) re-attempts recovery from scratch
                // rather than wrongly treating a cancelled, possibly partial pass
                // as "done" — completing THIS deferred exceptionally (rather than
                // with success) correctly propagates the cancellation to any
                // other concurrent awaiter of the SAME gate instance, instead of
                // silently letting them proceed as if recovery had actually
                // finished.
                gate.compareAndSet(candidate, null)
                candidate.completeExceptionally(e)
                throw e
            }
            return
        }
    }
}
