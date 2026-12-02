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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Direct, non-reflection-forced unit tests for [DrainSwapLoudnessPendingCache]
 * — Rite of the Unbidden Level, Remediation Wave 1 [P0] cure, Veritas Wave 1
 * fixup round 2 ([P1] instance-token keying, [P0-by-mandate] "the token-guard
 * logic itself MUST have a real (non-reflection-forced) test of both accept
 * and discard paths"). `memory/proposed/campaign_rite_of_the_unbidden_level.md`
 * §7/§13 G4 carried, Remediation Wave 1 + fixup round 2.
 *
 * Plain JVM, no Android/native/Robolectric dependency at all — constructed
 * with `new`, exactly as [DrainSwapLoudnessPendingCache]'s own class KDoc
 * documents as the entire point of the extraction. This suite is the
 * companion to
 * [com.voxmachinaaudio.player.engine.PlaybackEnginePrefetchLoudnessGainDrainSwapTest],
 * which proves the composition (the real callback fields driving this cache
 * through [com.voxmachinaaudio.player.engine.PlaybackEngine]); this suite
 * proves the cache's own accept/discard decision in isolation, directly.
 */
class DrainSwapLoudnessPendingCacheTest {

    private fun selection(gainDb: Float = 2.0f): GainSourceCascade.Selection =
        GainSourceCascade.Selection.Measured(gainDb = gainDb)

    // =========================================================================
    // mintToken — monotonic, unique per call.
    // =========================================================================

    @Test
    fun `mintToken produces strictly increasing values across repeated calls`() {
        val cache = DrainSwapLoudnessPendingCache()
        val first = cache.mintToken()
        val second = cache.mintToken()
        val third = cache.mintToken()
        assertTrue(second > first)
        assertTrue(third > second)
    }

    // =========================================================================
    // shouldApplyBackstop — accept path.
    // =========================================================================

    @Test
    fun `accept path — token still live and songId is the current track applies the backstop`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = cache.mintToken()
        cache.insertWithEviction(42L, DrainSwapLoudnessPendingCache.PendingEntry(token, selection()))

        assertTrue(cache.shouldApplyBackstop(myToken = token, songId = 42L, currentTrackSongId = 42L))
    }

    // =========================================================================
    // shouldApplyBackstop — discard path 1: stale/superseded token.
    // =========================================================================

    @Test
    fun `discard path — a stale token that has been superseded by a later prepare for the same songId is rejected`() {
        val cache = DrainSwapLoudnessPendingCache()
        val staleToken = cache.mintToken()
        cache.insertWithEviction(42L, DrainSwapLoudnessPendingCache.PendingEntry(staleToken, selection(2.0f)))

        // A second, later prepare for the SAME songId supersedes the first —
        // e.g. a rapid re-anchor before the first prepare's own read landed.
        val freshToken = cache.mintToken()
        cache.insertWithEviction(42L, DrainSwapLoudnessPendingCache.PendingEntry(freshToken, selection(5.0f)))

        assertFalse(
            "the stale (superseded) token must never apply — only the live entry's own token may",
            cache.shouldApplyBackstop(myToken = staleToken, songId = 42L, currentTrackSongId = 42L),
        )
        // The fresh token, naturally, still applies.
        assertTrue(cache.shouldApplyBackstop(myToken = freshToken, songId = 42L, currentTrackSongId = 42L))
    }

    @Test
    fun `discard path — a token whose entry was already consumed by commit is rejected`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = cache.mintToken()
        cache.insertWithEviction(42L, DrainSwapLoudnessPendingCache.PendingEntry(token, selection()))

        // The commit-time apply path consumes (removes) the entry outright.
        val consumed = cache.consumeOnCommit(42L)
        assertEquals(token, consumed?.token)

        assertFalse(
            "once consumed by commit, the same token must never re-apply via a late backstop read",
            cache.shouldApplyBackstop(myToken = token, songId = 42L, currentTrackSongId = 42L),
        )
    }

    @Test
    fun `discard path — the exact abandoned-prepare-vs-cold-start-reseed counterexample this fixup closes`() {
        // The counterexample from the class KDoc: PREPARE fires for songId=42
        // (token N), its async read is still in flight; a COLD-START re-seed
        // for the SAME songId (a completely different path) lands first and
        // invalidates this cache slot via consumeOnCommit (the cold-start
        // path's own invalidation call, per PlaybackEngine.prefetchAndSeedLoudnessGain's
        // KDoc). When prepare-N's own stale read finally lands, its token must
        // no longer be found live — it must NOT silently overwrite the
        // cold-start's correct value.
        val cache = DrainSwapLoudnessPendingCache()
        val prepareToken = cache.mintToken()
        cache.insertWithEviction(42L, DrainSwapLoudnessPendingCache.PendingEntry(prepareToken, selection(2.0f)))

        // Cold-start re-seed invalidates this songId's slot before the
        // original prepare's own async read completes.
        cache.consumeOnCommit(42L)

        // The abandoned prepare's stale read now lands and asks whether it
        // should still apply.
        assertFalse(
            "an abandoned prepare's stale token must never overwrite a cold-start re-seed " +
                "that invalidated its cache slot in the meantime",
            cache.shouldApplyBackstop(myToken = prepareToken, songId = 42L, currentTrackSongId = 42L),
        )
    }

    // =========================================================================
    // shouldApplyBackstop — discard path 2: current-track mismatch (token
    // technically still "live" but the queue has moved on).
    // =========================================================================

    @Test
    fun `discard path — token still technically live but the current track has moved to a different songId is rejected and the phantom entry is cleared`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = cache.mintToken()
        cache.insertWithEviction(42L, DrainSwapLoudnessPendingCache.PendingEntry(token, selection()))

        // Nothing consumed this slot (no commit ever removed it — e.g. the
        // prepare's own eventual commit callback never fired for this songId,
        // or this read is landing well after a later, unrelated commit moved
        // the queue on) — the token is trivially still "live" by itself, but
        // the queue's current track is no longer this songId.
        assertFalse(
            "a live token for a songId that is no longer the current track must be rejected " +
                "— the token check alone cannot see this, only the current-track check can",
            cache.shouldApplyBackstop(myToken = token, songId = 42L, currentTrackSongId = 99L),
        )

        // The rejection must also clear the phantom entry so a later reader
        // cannot mistake it for live state.
        assertNull(
            "a current-track-mismatch discard must clear the phantom entry, per the class's own documented cleanup",
            cache.peek(42L),
        )
    }

    @Test
    fun `discard path — current track is null (nothing playing) while a token is still live is rejected`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = cache.mintToken()
        cache.insertWithEviction(42L, DrainSwapLoudnessPendingCache.PendingEntry(token, selection()))

        assertFalse(cache.shouldApplyBackstop(myToken = token, songId = 42L, currentTrackSongId = null))
    }

    // =========================================================================
    // shouldApplyBackstop - the keep branch (Rite of the Abiding Level G1, F1 (a)).
    // The existing 3-arg calls above omit swapStillPending and so mean "the swap is
    // NOT pending" (the default); the tests below drive the new argument explicitly.
    // =========================================================================

    private fun entryFor(cache: DrainSwapLoudnessPendingCache, songId: Long, gainDb: Float = 2.0f): Long {
        val token = cache.mintToken()
        cache.insertWithEviction(songId, DrainSwapLoudnessPendingCache.PendingEntry(token, selection(gainDb)))
        return token
    }

    /**
     * TA1: Entry for B (songId 2) with a live token; `shouldApplyBackstop(token, B, current=A,
     *   swapStillPending=true)`. Asserts false (do not apply to the not-yet-current B), then that the
     *   token is STILL live (a later landing with current=B returns true) and that
     *   `consumeOnCommit(B)` returns the very entry (same token, same selection).
     * TA2: On a natural gapless advance the incoming song's measured level is still on hand at the
     *   boundary, so it plays at its designed level instead of a flat duck.
     * TA3: Rite of the Abiding Level I-AL-4 (an entry kept for a live swap is retained, token live,
     *   until its commit consumes it) and I-AL-2 (never applied to a non-current track); Unbidden
     *   Level token/consume law (DrainSwapLoudnessPendingCache).
     */
    @Test
    fun `keep branch - a live swap for a not-yet-current song returns false but retains the entry with its token live for the commit`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = entryFor(cache, songId = 2L, gainDb = 2.0f)

        assertFalse(
            "B is not current: the backstop must not apply it now",
            cache.shouldApplyBackstop(myToken = token, songId = 2L, currentTrackSongId = 1L, swapStillPending = true),
        )
        assertTrue("the entry is kept", cache.contains(2L))
        assertTrue(
            "the token is still live: a landing after the commit applies at once",
            cache.shouldApplyBackstop(myToken = token, songId = 2L, currentTrackSongId = 2L, swapStillPending = true),
        )
        val consumed = cache.consumeOnCommit(2L)
        assertEquals(token, consumed?.token)
        assertEquals(2.0f, (consumed?.selection as GainSourceCascade.Selection.Measured).gainDb, 0.0f)
    }

    /**
     * TA1: A token superseded by a later prepare for the same song is passed with
     *   swapStillPending=true and current=A. Asserts false and that the FRESH entry survives untouched
     *   (the stale caller must neither apply nor delete the live entry).
     * TA2: A re-planned gapless advance plays at the freshest measurement; the abandoned plan's late
     *   read cannot disturb it.
     * TA3: Rite of the Abiding Level I-AL-4 (token semantics otherwise unchanged); Unbidden Level
     *   instance-token law - the token check precedes the keep branch.
     */
    @Test
    fun `keep branch - a superseded token is still rejected first and never removes the fresh entry`() {
        val cache = DrainSwapLoudnessPendingCache()
        val stale = entryFor(cache, songId = 2L, gainDb = 2.0f)
        val fresh = entryFor(cache, songId = 2L, gainDb = 5.0f)

        assertFalse(cache.shouldApplyBackstop(stale, songId = 2L, currentTrackSongId = 1L, swapStillPending = true))

        assertEquals("the fresh entry is untouched", fresh, cache.peek(2L)?.token)
    }

    /**
     * TA1: Entry for B, current = C (the queue moved on), swapStillPending=false (cancelled /
     *   superseded swap). Asserts false and that the entry is removed.
     * TA2: Skipping or seeking away from a pending gapless advance leaves no stale level behind for a
     *   later arrival to inherit.
     * TA3: Rite of the Abiding Level I-AL-3 (a resolved selection whose swap is no longer live, for a
     *   non-current track, is discarded as today); Unbidden Level phantom-entry cleanup.
     */
    @Test
    fun `moved on or cancelled - a dead swap for a non-current song discards and removes the entry`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = entryFor(cache, songId = 2L)

        assertFalse(cache.shouldApplyBackstop(token, songId = 2L, currentTrackSongId = 3L, swapStillPending = false))

        assertNull(cache.peek(2L))
        assertNull("nothing left for a later commit to consume", cache.consumeOnCommit(2L))
    }

    /**
     * TA1: Entry for B, current = B (the commit already moved the pointer), swapStillPending both
     *   true and false. Asserts true both ways (apply at once).
     * TA2: A loudness read that finishes just after the track change still corrects the track now
     *   playing instead of leaving it at the fallback level.
     * TA3: Rite of the Abiding Level I-AL-2 (apply-now fires only on current == songId) and I-AL-6
     *   (the T14 / late-landing order unchanged).
     */
    @Test
    fun `landing after the commit - current equals the song applies at once whatever the swap flag says`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = entryFor(cache, songId = 2L)

        assertTrue(cache.shouldApplyBackstop(token, songId = 2L, currentTrackSongId = 2L, swapStillPending = false))
        assertTrue(cache.shouldApplyBackstop(token, songId = 2L, currentTrackSongId = 2L, swapStillPending = true))
    }

    /**
     * TA1: Under RepeatMode.ONE the real QueueManager's peekTrack(1) is the CURRENT track (A->A), so
     *   the cache sees songId == current. Asserts the identity from the real queue, then that
     *   shouldApplyBackstop returns true with swapStillPending true or false (the current check
     *   precedes the keep branch: it re-applies A's own value to A, an idempotent same-song write),
     *   that the entry is NOT removed by the call, and that the commit's consumeOnCommit(A) returns it.
     * TA2: Cache-level only: under repeat-one the song whose level is resolved is the one already playing,
     *   so applying it is a same-song write and the entry is still there for the next lap's commit. The
     *   audible lap-to-lap level is not exercised at this tier.
     * TA3: Rite of the Abiding Level I-AL-2 (apply only on current == songId) and I-AL-4 (retained until
     *   the commit consumes); queue.TR6(a) commit order; QueueManager.peekTrack RepeatMode.ONE contract.
     */
    @Test
    fun `RepeatMode ONE - the target is the current song, so the backstop applies the song's own value and the commit still consumes the entry`() {
        val a = com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest(
            id = 1L, uriString = "content://stub/1", displayName = "Track 1",
        )
        val queue = com.voxmachinaaudio.player.engine.queue.QueueManager(
            tracks = listOf(a),
            repeatMode = com.voxmachinaaudio.player.engine.queue.RepeatMode.ONE,
        )
        val targetId = queue.peekTrack(1)!!.id
        assertEquals("RepeatMode.ONE: the swap target is the current track", queue.currentTrack()!!.id, targetId)

        val cache = DrainSwapLoudnessPendingCache()
        val token = entryFor(cache, songId = targetId)

        assertTrue(cache.shouldApplyBackstop(token, targetId, queue.currentTrack()!!.id, swapStillPending = true))
        assertTrue(cache.shouldApplyBackstop(token, targetId, queue.currentTrack()!!.id, swapStillPending = false))
        assertTrue("the apply-now branch does not remove the entry", cache.contains(targetId))
        assertEquals("the commit consumes it", token, cache.consumeOnCommit(targetId)?.token)
    }

    /**
     * TA1: Queue [A, B, A] as the cache sees it (A=1, B=2, keyed by songId). Prepare for B at current=A
     *   keeps (false, retained); the commit consumes B's entry; a LATE landing of B's consumed token at
     *   current=B is rejected; the next prepare, for the second A at current=B, keeps (false, retained)
     *   and its commit consumes it. Each prepare's entry is consumed by its own commit.
     * TA2: A song that appears twice in a queue gets its measured level on both plays.
     * TA3: Rite of the Abiding Level I-AL-1 / I-AL-4; Unbidden Level token law (duplicate songIds
     *   legitimately re-visit the same key - class KDoc).
     */
    @Test
    fun `duplicate songIds A B A - each prepare keeps its entry for its own commit and a consumed token never re-applies`() {
        val cache = DrainSwapLoudnessPendingCache()

        val tB = entryFor(cache, songId = 2L, gainDb = 2.0f)
        assertFalse(cache.shouldApplyBackstop(tB, songId = 2L, currentTrackSongId = 1L, swapStillPending = true))
        assertEquals(tB, cache.consumeOnCommit(2L)?.token)
        assertFalse(
            "a consumed token never re-applies even though B is now current",
            cache.shouldApplyBackstop(tB, songId = 2L, currentTrackSongId = 2L, swapStillPending = true),
        )

        val tA2 = entryFor(cache, songId = 1L, gainDb = 7.0f)
        assertFalse(cache.shouldApplyBackstop(tA2, songId = 1L, currentTrackSongId = 2L, swapStillPending = true))
        assertTrue(cache.contains(1L))
        assertEquals(tA2, cache.consumeOnCommit(1L)?.token)
    }

    /**
     * TA1: Queue [A, A, B] as the cache sees it. Prepare for the second A at current=A (first):
     *   songId == current, so it returns true (apply-now of A's own value to A) and the entry is retained;
     *   the commit to the second A consumes it. Then the prepare for B at current=A keeps (false,
     *   retained) and its commit consumes it.
     * TA2: Back-to-back copies of one song, then a different song, each play at their measured level.
     * TA3: Rite of the Abiding Level I-AL-2 (current == songId applies, same song so idempotent) and
     *   I-AL-4; Unbidden Level token/consume law.
     */
    @Test
    fun `duplicate songIds A A B - the same-song target applies idempotently, then the next prepare keeps for B`() {
        val cache = DrainSwapLoudnessPendingCache()

        val tA = entryFor(cache, songId = 1L, gainDb = 7.0f)
        assertTrue(cache.shouldApplyBackstop(tA, songId = 1L, currentTrackSongId = 1L, swapStillPending = true))
        assertTrue("apply-now leaves the entry for the commit", cache.contains(1L))
        assertEquals(tA, cache.consumeOnCommit(1L)?.token)

        val tB = entryFor(cache, songId = 2L, gainDb = 2.0f)
        assertFalse(cache.shouldApplyBackstop(tB, songId = 2L, currentTrackSongId = 1L, swapStillPending = true))
        assertEquals(tB, cache.consumeOnCommit(2L)?.token)
    }

    // =========================================================================
    // Cap of 4 with a kept entry present (declared residue: the victim is arbitrary).
    // =========================================================================

    /**
     * TA1: Four entries (10, 20, 30, 40) at cap 4, the entry for 20 having been KEPT by the keep
     *   branch; a fifth insert (50). Asserts size stays 4, the inserting song 50 is present (never
     *   the victim), and exactly one of the four earlier songs is gone (the victim is
     *   `keys.firstOrNull()`, arbitrary - the kept entry MAY be it, so only the count is pinned);
     *   the kept entry, if it survived, is still consumable with its own token, and if it was the
     *   victim its commit finds nothing (today's fallback).
     * TA2: Bounded memory without dropping the song being readied: with many songs pending, the loudness
     *   level held for the song being readied is never the one discarded. A kept song MAY lose its entry
     *   (declared residue, arbitrary victim); that this leaves the commit with no entry (the cache-miss
     *   path, covered by the engine-level tests) is inferred from consumeOnCommit == null, not exercised here.
     * TA3: Rite of the Abiding Level section 8 (the cap's victim is arbitrary; the inserting song is
     *   never the victim); I-AL-4 (cap may evict a kept entry).
     */
    @Test
    fun `cap of 4 with a kept entry - a fifth insert evicts exactly one other entry and never the inserting song`() {
        val cache = DrainSwapLoudnessPendingCache(maxEntries = 4)
        val ids = listOf(10L, 20L, 30L, 40L)
        val tokens = ids.associateWith { entryFor(cache, it) }
        assertFalse(cache.shouldApplyBackstop(tokens.getValue(20L), songId = 20L, currentTrackSongId = 10L, swapStillPending = true))
        assertTrue("20 is kept", cache.contains(20L))

        val fifth = entryFor(cache, songId = 50L)

        assertEquals("the cap is never exceeded", 4, cache.size())
        assertEquals("the inserting song is present", fifth, cache.peek(50L)?.token)
        val missing = ids.filterNot { cache.contains(it) }
        assertEquals("exactly one earlier entry was evicted", 1, missing.size)
        if (20L !in missing) {
            assertEquals("a surviving kept entry still serves its commit", tokens.getValue(20L), cache.consumeOnCommit(20L)?.token)
        } else {
            assertNull("an evicted kept entry leaves the commit its fallback", cache.consumeOnCommit(20L))
        }
    }

    /**
     * TA1: At cap 4 with a kept entry for 20, re-inserting 20 (a re-prepare) evicts nothing and
     *   replaces the token.
     * TA2: Re-readying the same next song never costs another queued song its level.
     * TA3: Rite of the Abiding Level I-AL-4 (a re-prepare replaces a lingering entry with a fresh
     *   token); existing replace-not-growth cap law.
     */
    @Test
    fun `cap of 4 with a kept entry - re-inserting the kept song replaces it without evicting anything`() {
        val cache = DrainSwapLoudnessPendingCache(maxEntries = 4)
        listOf(10L, 20L, 30L, 40L).forEach { entryFor(cache, it) }
        val kept = cache.peek(20L)!!.token
        cache.shouldApplyBackstop(kept, songId = 20L, currentTrackSongId = 10L, swapStillPending = true)

        val replacement = entryFor(cache, songId = 20L, gainDb = 9.0f)

        assertEquals(4, cache.size())
        assertTrue(replacement != kept)
        assertEquals(replacement, cache.peek(20L)?.token)
        listOf(10L, 30L, 40L).forEach { assertTrue(cache.contains(it)) }
    }

    // =========================================================================
    // discardSupersededBy(songId, myToken) - removes the entry only if its token < myToken.
    // =========================================================================

    /**
     * TA1: Entry for 2 with token t1; a NEWER token t2 (minted after t1, t1 < t2) calls
     *   `discardSupersededBy(2, t2)`. Asserts the entry is gone.
     * TA2: When the freshest loudness lookup for a song finds nothing usable, the older lookup's
     *   leftover level is not kept to be played later.
     * TA3: Rite of the Abiding Level I-AL-4 (a newer prepare supersedes a lingering entry);
     *   Unbidden Level instance-token law (tokens are monotonic, mintToken).
     */
    @Test
    fun `discardSupersededBy removes an entry with an older token`() {
        val cache = DrainSwapLoudnessPendingCache()
        val t1 = entryFor(cache, songId = 2L)
        val t2 = cache.mintToken()
        assertTrue(t1 < t2)

        cache.discardSupersededBy(songId = 2L, myToken = t2)

        assertFalse(cache.contains(2L))
        assertNull(cache.consumeOnCommit(2L))
    }

    /**
     * TA1: Entry for 2 with the NEWER token t2 (minted after t1); `discardSupersededBy(2, t1)` (the older
     *   prepare acting late). Asserts the entry remains with t2.
     * TA2: A slow, stale lookup finishing late cannot take away the level a fresher lookup secured.
     * TA3: Rite of the Abiding Level I-AL-4; Unbidden Level instance-token law (an older token never acts
     *   on a newer entry).
     */
    @Test
    fun `discardSupersededBy leaves an entry with a newer token`() {
        val cache = DrainSwapLoudnessPendingCache()
        val t1 = cache.mintToken()
        val t2 = entryFor(cache, songId = 2L)
        assertTrue(t1 < t2)

        cache.discardSupersededBy(songId = 2L, myToken = t1)

        assertEquals(t2, cache.peek(2L)?.token)
    }

    /**
     * TA1: Entry for 2 with token t; `discardSupersededBy(2, t)` (same token). Asserts the entry remains:
     *   the rule is strictly "entry.token < myToken", and an equal token is the entry's own prepare, not a
     *   superseding one.
     * TA2: A prepare never discards the level it just secured for its own song.
     * TA3: Rite of the Abiding Level I-AL-4 (token semantics); DrainSwapLoudnessPendingCache token law.
     */
    @Test
    fun `discardSupersededBy leaves an entry with the same token - equal is not superseded`() {
        val cache = DrainSwapLoudnessPendingCache()
        val t = entryFor(cache, songId = 2L)

        cache.discardSupersededBy(songId = 2L, myToken = t)

        assertEquals(t, cache.peek(2L)?.token)
    }

    /**
     * TA1: Cache with an entry for song 3 only; `discardSupersededBy(2, anyToken)` for an absent song.
     *   Asserts nothing throws, the size is unchanged, and the other song's entry is untouched.
     * TA2: A lookup for a song with nothing pending cannot disturb another queued song's level.
     * TA3: Rite of the Abiding Level I-AL-4; DrainSwapLoudnessPendingCache token/consume law (keys are songIds).
     */
    @Test
    fun `discardSupersededBy is a no-op for an absent song`() {
        val cache = DrainSwapLoudnessPendingCache()
        val other = entryFor(cache, songId = 3L)

        cache.discardSupersededBy(songId = 2L, myToken = cache.mintToken())

        assertEquals(1, cache.size())
        assertEquals(other, cache.peek(3L)?.token)
    }

    // =========================================================================
    // consumeOnCommit — removal semantics.
    // =========================================================================

    @Test
    fun `consumeOnCommit returns null when nothing is pending for the songId`() {
        val cache = DrainSwapLoudnessPendingCache()
        assertNull(cache.consumeOnCommit(7L))
    }

    @Test
    fun `consumeOnCommit removes the entry so a subsequent peek finds nothing`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = cache.mintToken()
        cache.insertWithEviction(7L, DrainSwapLoudnessPendingCache.PendingEntry(token, selection()))
        assertTrue(cache.contains(7L))

        cache.consumeOnCommit(7L)

        assertFalse(cache.contains(7L))
        assertNull(cache.peek(7L))
    }

    // =========================================================================
    // insertWithEviction — cap adjudication (Veritas Wave 1 fixup round 2 [P2]).
    // =========================================================================

    @Test
    fun `insertWithEviction below the cap never evicts anything`() {
        val cache = DrainSwapLoudnessPendingCache(maxEntries = 4)
        repeat(4) { i ->
            cache.insertWithEviction(i.toLong(), DrainSwapLoudnessPendingCache.PendingEntry(cache.mintToken(), selection()))
        }
        assertEquals(4, cache.size())
        repeat(4) { i -> assertTrue(cache.contains(i.toLong())) }
    }

    @Test
    fun `insertWithEviction beyond the cap evicts exactly one entry and admits the new one`() {
        val cache = DrainSwapLoudnessPendingCache(maxEntries = 4)
        repeat(4) { i ->
            cache.insertWithEviction(i.toLong(), DrainSwapLoudnessPendingCache.PendingEntry(cache.mintToken(), selection()))
        }
        assertEquals(4, cache.size())

        cache.insertWithEviction(999L, DrainSwapLoudnessPendingCache.PendingEntry(cache.mintToken(), selection()))

        assertEquals(
            "the cap must never be exceeded — exactly one victim is evicted per over-cap insert",
            4,
            cache.size(),
        )
        assertTrue(
            "the newly-inserted entry must always be present, never itself the eviction victim",
            cache.contains(999L),
        )
    }

    @Test
    fun `insertWithEviction re-inserting an already-present songId never triggers eviction (it is a replace, not a growth)`() {
        val cache = DrainSwapLoudnessPendingCache(maxEntries = 4)
        repeat(4) { i ->
            cache.insertWithEviction(i.toLong(), DrainSwapLoudnessPendingCache.PendingEntry(cache.mintToken(), selection()))
        }
        assertEquals(4, cache.size())

        val replaceToken = cache.mintToken()
        cache.insertWithEviction(0L, DrainSwapLoudnessPendingCache.PendingEntry(replaceToken, selection(9.0f)))

        assertEquals("a same-key replace must not change the map's size", 4, cache.size())
        assertEquals(replaceToken, cache.peek(0L)?.token)
        // All other original entries must remain untouched.
        (1..3).forEach { i -> assertTrue(cache.contains(i.toLong())) }
    }

    // =========================================================================
    // peek / contains — observability, no side effects.
    // =========================================================================

    @Test
    fun `peek does not consume — repeated peeks return the same entry`() {
        val cache = DrainSwapLoudnessPendingCache()
        val token = cache.mintToken()
        cache.insertWithEviction(5L, DrainSwapLoudnessPendingCache.PendingEntry(token, selection()))

        val firstPeek = cache.peek(5L)
        val secondPeek = cache.peek(5L)

        assertEquals(token, firstPeek?.token)
        assertEquals(token, secondPeek?.token)
        assertTrue(cache.contains(5L))
    }

    @Test
    fun `contains is false for a songId that was never inserted`() {
        val cache = DrainSwapLoudnessPendingCache()
        assertFalse(cache.contains(123L))
        assertNull(cache.peek(123L))
    }
}
