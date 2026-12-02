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

package com.voxmachinaaudio.player.engine.gain

import com.voxmachinaaudio.player.data.loudness.GainSourceCascade
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * SongId-keyed, instance-token-guarded, capped pending cache for the drain-swap LOUDNESS
 * re-seed seam (see [PendingEntry]'s own KDoc for the Measured-only invariant).
 *
 * **A directly-instantiable, side-effect-free decision core, so the token-guard
 * logic has a REAL (non-reflection-forced) test.** [com.voxmachinaaudio.player.engine.PlaybackEngine]
 * cannot itself be constructed in a plain-JVM/Robolectric unit test — its constructor
 * transitively loads a native library (`voxmachina_secundus_transport`, via
 * `DspChainManager` → `NativeIrResampleDispatcher` → `NativeResamplerBridge`) and fails with
 * `UnsatisfiedLinkError` — so every
 * existing `PlaybackEngine`-adjacent test in this codebase uses `Unsafe.allocateInstance`
 * to bypass the constructor entirely. This class carries NONE of that weight: it has no
 * dependency on [com.voxmachinaaudio.player.engine.PlaybackEngine],
 * [com.voxmachinaaudio.player.engine.gain.GainController], or any Android/native type
 * at all — it is constructed normally, with `new`, in a plain JVM test, and its accept/
 * discard decision is exercised directly rather than through reflection on a private method.
 *
 * **Why a bare songId key is not enough.** A
 * songId-only map cannot distinguish "the commit this prepare was fired for" from "the same
 * songId re-entering later via an unrelated path" — duplicate queue entries and jump/repeat
 * navigation both legitimately re-visit the same songId. Concretely: a PREPARE fires for
 * songId=42 (token N), its async DAO read is still in flight; the listener jumps away and
 * back, and a COLD-START session build for songId=42 (a completely different path — the
 * engine's own `prefetchAndSeedLoudnessGain`, never this drain-swap path) resolves and seeds
 * correctly. If prepare-N's stale read then lands, a bare songId key would let it silently
 * overwrite the cold-start's correct value (or satisfy a later, unrelated commit for the
 * same songId).
 *
 * **The token closes THAT counterexample but not every stale-application case — the
 * backstop is a three-way decision (see [shouldApplyBackstop]), in this order:**
 * 1. Token check — [PendingEntry.token] must still be the live pending entry for that
 *    songId. Any consume (a commit, a cold-start re-seed, cap-eviction, or a second
 *    concurrent prepare for the same songId) invalidates/replaces the entry. Not live:
 *    discard.
 * 2. Live-current-track check — if the songId IS the CURRENTLY-COMMITTED live track,
 *    apply now (the late self-heal). A commit REMOVES the entry outright
 *    ([consumeOnCommit]), so a late read for an already-committed-and-moved-on songId whose
 *    cache slot NOTHING has touched since would otherwise find its own token still
 *    trivially "live" (because nothing overwrote it) even though the track itself has
 *    since moved on — the token check alone cannot see this.
 * 3. Swap-fence check — the songId is not current. If the
 *    swap that fired the prepare is still live (`swapStillPending`), the entry is KEPT
 *    (not applied, not removed, token still live) so [consumeOnCommit] at that swap's
 *    commit returns it: a natural gapless advance defers the queue pointer to the commit,
 *    so the target is never current when its resolve lands. Otherwise (the track moved on
 *    and the swap is no longer live) the phantom entry is removed and discarded.
 *
 * **Cap ([maxEntries]).** At most ONE
 * drain-swap prepare is ever legitimately outstanding at a time (the imminent-next track's
 * own prewarm/prepare) — the drain-swap design (§TR6) does not prepare
 * multiple tracks ahead simultaneously. A second/third entry accumulating is presumptively
 * an ABANDONED prepare (superseded by a later re-anchor before its own commit ever arrived)
 * — genuinely dead weight for the cache's lifetime otherwise, since nothing else ever
 * removes an abandoned prepare's entry (its songId may never commit at all).
 * [insertWithEviction] evicts one existing entry before adding a new one whenever the cap
 * would otherwise be exceeded, rather than clearing the whole map on every commit
 * (clearing on commit would also risk evicting a second LEGITIMATE prepare racing the
 * just-committed one — e.g. back-to-back skips outrunning the DAO — even though "at most one
 * outstanding" is the common case, not an invariant this class enforces by construction
 * elsewhere). A small cap headroom tolerates that rare legitimate overlap while still
 * bounding unbounded abandoned-prepare accumulation. The victim is `keys.firstOrNull()` —
 * an arbitrary present entry, NOT the oldest — and never the inserting song.
 *
 * **Declared residue.** An entry kept for a swap can linger instead of
 * being consumed by that swap's commit:
 *  (a) the swap is cancelled AFTER its landing already kept the entry (seek, skip, jump,
 *      stop or session adoption bumps the cancellation epoch);
 *  (b) the swap is abandoned without an epoch bump (a seek with no pending transition
 *      cancels only the pending swap; the target is removed from the queue so the commit's
 *      advance fails; a commit-time rejection, or the commit-callback bail that returns
 *      before [consumeOnCommit]; the normalization source flipped away from LOUDNESS before
 *      the commit, where the apply returns before consuming);
 *  (c) a T14 resolve lands after a later natural commit moved the pointer with no
 *      generation bump (impractical: it needs a DAO read lasting a whole track).
 * In every case the entry is bounded by the cap, replaced by any re-prepare whose resolve
 * is Measured, removed by a re-prepare whose resolve is non-Measured or failed
 * ([discardSupersededBy] — so the commit falls to the song's own tag/SafeDuck as before), or by a cold-start consume of the same song, and consumed only by a commit of the
 * same songId — so at worst a song receives its own earlier measurement, never another
 * track's. A crowded cap can also evict a live swap's entry; that swap then falls
 * back to the commit-time cache-miss behaviour.
 *
 * **The entry holds the selection ALONE, never a credit.** The
 * selection is resolved at PREPARE time and carries the track's uncapped want and its ceiling
 * ([GainSourceCascade.Selection.wantDb] / `ceilingDb`); the give-back credit is the PLACEMENT's, read when
 * the entry is applied: from the resolution the join (or the T14 cut) just returned at the commit, or from
 * the publisher's carried pair for the song at a backstop landing. So a cached selection can never apply a
 * credit staler than its placement's, a stacked A→B→C never gives one track's credit to another, and the
 * commit-time cache miss (the synchronous tag-bootstrap or SafeDuck, which are not Measured) carries none.
 *
 * Thread-safe via [ConcurrentHashMap] — written from an IO dispatcher (the prefetch), read/
 * removed from the pacing thread (the commit-time apply) and from the same IO dispatcher
 * (the backstop correction, and the cold-start invalidation).
 */
internal class DrainSwapLoudnessPendingCache(
    private val maxEntries: Int = DEFAULT_MAX_ENTRIES,
) {
    companion object {
        const val DEFAULT_MAX_ENTRIES = 4
    }

    /**
     * One outstanding drain-swap loudness PREPARE's pending state. Pairs the resolved
     * [GainSourceCascade.Selection] with the monotonic [token] that identifies WHICH
     * prepare call produced it — see class KDoc for the full counterexample this closes.
     *
     * **[selection] is a caller-enforced invariant: [GainSourceCascade.Selection.Measured]
     * ONLY.** The prepare call
     * ([com.voxmachinaaudio.player.engine.PlaybackEngine.prefetchLoudnessSelectionForDrainSwap])
     * resolves against the OUTGOING track's decoded tags (the incoming track's own tags are
     * not yet cached at PREPARE time) — a [GainSourceCascade.Selection.Measured] result is
     * tag-independent (the store's measurement wins regardless of whose tags were passed) and
     * therefore always safe to hold here; a [GainSourceCascade.Selection.TagBootstrap] or
     * [GainSourceCascade.Selection.SafeDuck] result would have been resolved against the WRONG
     * track's tags and is never written to this cache at all — this class itself does not
     * enforce the restriction (it has no opinion on which [Selection] subtype it stores); the
     * PREFETCH call site enforces it before ever calling [DrainSwapLoudnessPendingCache.insertWithEviction].
     */
    data class PendingEntry(
        val token: Long,
        val selection: GainSourceCascade.Selection,
    )

    private val entries = ConcurrentHashMap<Long, PendingEntry>()

    /** Monotonic instance-token generator — one token minted per prepare call, never
     *  reused. Never compared against any pre-existing generation counter elsewhere in
     *  this codebase — a dedicated, purpose-built identity axis for exactly this cache. */
    private val nextToken = AtomicLong(0L)

    /** Mint a fresh, unique token for a new prepare call. Call this SYNCHRONOUSLY, at
     *  prepare time, before launching any async work — the token identifies THIS prepare
     *  call specifically, distinct from any other (past or future) targeting the same
     *  songId. */
    fun mintToken(): Long = nextToken.incrementAndGet()

    /**
     * Insert [entry] for [songId], evicting one existing entry first if the cap
     * ([maxEntries]) would otherwise be exceeded (see class KDoc "Cap adjudication").
     * `ConcurrentHashMap` has no defined iteration/insertion order guarantee to rely on for
     * "oldest," so the eviction victim is picked as "any entry currently present that is
     * not [songId]" — acceptable because an entry surviving to eviction time is usually an
     * abandoned prepare, but it may be an entry KEPT for a live swap; that too is evictable
     * (see the class KDoc "Declared residue"), and that swap then falls back to the
     * commit-time cache-miss resolution.
     */
    fun insertWithEviction(songId: Long, entry: PendingEntry) {
        if (entries.size >= maxEntries && !entries.containsKey(songId)) {
            val evictKey = entries.keys.firstOrNull()
            if (evictKey != null) entries.remove(evictKey)
        }
        entries[songId] = entry
    }

    /** The live pending entry for [songId], or null if none exists (never prefetched,
     *  already consumed, or evicted). */
    fun peek(songId: Long): PendingEntry? = entries[songId]

    /**
     * Consume (remove) the pending entry for [songId] — called by the commit-time apply
     * path ([songId] has just committed; ANY outstanding prepare for it is now superseded,
     * per this class's own consume law) and by a cold-start re-seed for the same songId
     * (a different path entirely; its own seed is the new truth, so any outstanding
     * drain-swap prepare for the same songId must be invalidated so it can never later
     * overwrite the cold-start's correct value).
     *
     * @return the removed entry, or null if none was pending.
     */
    fun consumeOnCommit(songId: Long): PendingEntry? = entries.remove(songId)

    /**
     * The backstop decision; its only side effect is
     * removing the phantom entry on the discard branch. Decides
     * whether a late-landing prefetch read (identified by [myToken], for [songId]) should
     * still apply as a self-heal correction, be kept for its swap's commit, or be discarded.
     * See class KDoc for the full three-way rationale. Evaluated in this order:
     *  1. token not live -> `false` (entry untouched);
     *  2. [currentTrackSongId] == [songId] -> `true` (apply now);
     *  3. [swapStillPending] -> `false`, entry KEPT (token stays live so
     *     [consumeOnCommit] at the swap's commit returns it);
     *  4. otherwise -> entry removed, `false`.
     *
     * @param myToken The token minted for the prepare call whose async read just landed.
     * @param songId The songId this prepare call was for.
     * @param currentTrackSongId The queue's live current-track songId at decision time (or
     *   null if no track is current), read by the caller under its own queue lock.
     * @param swapStillPending True if the swap that fired this prepare is still the live,
     *   un-cancelled swap, read by the caller at the same decision as [currentTrackSongId].
     *   Defaults to `false` (no swap fence: a non-current track discards).
     * @return `true` if the backstop should apply [PendingEntry.selection] now; `false` if
     *   it must not apply now (discarded, or kept for the commit — see above).
     */
    fun shouldApplyBackstop(
        myToken: Long,
        songId: Long,
        currentTrackSongId: Long?,
        swapStillPending: Boolean = false,
    ): Boolean {
        val liveEntry = entries[songId]
        if (liveEntry?.token != myToken) {
            // Superseded — committed already, invalidated by a cold-start re-seed for this
            // same songId, raced by a second concurrent prepare, or evicted by the cap.
            return false
        }
        if (currentTrackSongId == songId) {
            return true
        }
        if (swapStillPending) {
            // The queue pointer has not reached songId yet, but the swap this prepare was
            // fired for is still live: keep the entry (token still live) for that swap's
            // commit to consume. Not applied now — songId is not the track playing.
            return false
        }
        // songId already committed and the queue has moved on (or this songId never
        // actually committed at all, and its swap is no longer live) — even though this
        // token is technically still "live" in the cache (nothing else touched this slot),
        // applying now would seed the gain controller for a track that is no longer
        // playing. Clear the phantom entry so it cannot be mistaken for live state by a
        // later reader.
        entries.remove(songId)
        return false
    }

    /**
     * Remove the entry for [songId] only if it was inserted by a prepare EARLIER than
     * [myToken] (its token < [myToken]). Called when prepare [myToken]'s resolve came back
     * null or non-Measured: stale truth must not win, so an older prepare's kept Measured
     * entry goes. A NEWER prepare's entry (token > [myToken]) is never removed — an older
     * prepare's late non-Measured result must not erase a newer prepare's Measured one.
     * Tokens are minted monotonically by [mintToken], so the comparison orders prepares.
     * Atomic via [ConcurrentHashMap.computeIfPresent].
     */
    fun discardSupersededBy(songId: Long, myToken: Long) {
        entries.computeIfPresent(songId) { _, entry -> if (entry.token < myToken) null else entry }
    }

    /** Current entry count — diagnostics/test-observability only. */
    fun size(): Int = entries.size

    /** True if any entry is pending for [songId] — diagnostics/test-observability only. */
    fun contains(songId: Long): Boolean = entries.containsKey(songId)
}
