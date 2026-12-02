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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shared Witness, G1 (lock `memory/completed/campaign_rite_of_the_shared_witness.md` section 5 F3,
 * "The broker counts each decode, not each song"; Proof: "the broker overlap: same song and different songs, each finish
 * order, the halt held until the last decode ends").
 *
 * Every test builds a FRESH [LoudnessDecodeBroker] (never `.shared`, so no test can leak a held slot into another) and
 * drives the public API only: `assayStarted(songId)`, `assayFinished(token)`, `assayInFlight`, `tryClaimForScan`.
 * Overlap is two attempts started before either finishes. "The halt" is [LoudnessDecodeBroker.assayInFlight], the
 * single fact the governor's ASSAY_IN_FLIGHT input reads; the scan-claim refusal is the second witness, since a held
 * song must not be claimable by the scanner.
 *
 * Expected values are literals written from the lock, never read back from the broker's own bookkeeping.
 *
 * BITE, stated against base (`git show HEAD:.../LoudnessDecodeBroker.kt`: ONE slot `assayEntrySongId`,
 * `assayStarted` overwrites it, `assayFinished` clears it when `assayEntrySongId == token.songId`, `AssayToken` is the
 * song id alone):
 *  - same song, either finish order: base's two tokens are EQUAL, the first finish clears the slot while the second
 *    decode lives, so `assayInFlight` goes false and the song becomes claimable. Fails on base.
 *  - different songs, P started first then Q: base's slot holds only Q, so P is claimable while P decodes (fails on
 *    base before any finish); finishing Q first clears the slot while P lives (fails on base). Finishing P first
 *    passes on base on `assayInFlight` alone, which is why the pre-finish refusal of P is asserted in every case.
 *  - mutant "assayFinished clears the whole set": fails the still-live assertions after the first finish.
 *  - mutant "token carries no attempt id": fails [sameSongTokensAreDistinct].
 */
class LoudnessDecodeBrokerOverlapTest {

    /**
     * TA1 (what tested): two `assayStarted(7)` calls on a fresh broker return tokens that are not equal.
     * TA2 (user-observable): a listener who taps Share on a song while its Charta is also measuring that song
     *   keeps the library scanner paused for as long as either measurement runs; the scanner does not resume
     *   beneath a decode still in progress.
     * TA3 (semantics): lock section 5 F3 ("a per-decode attempt id on AssayToken"); INV-15 (the halt holds while any
     *   decode lives).
     */
    @Test
    fun sameSongTokensAreDistinct() {
        val broker = LoudnessDecodeBroker()
        val a = broker.assayStarted(7L)
        val b = broker.assayStarted(7L)
        assertNotEquals("two attempts on one song must carry distinct tokens", a, b)
    }

    /**
     * TA1: starts attempts a, b on song 7, finishes a first; asserts the halt and the scan-claim refusal still hold
     *   for song 7 while b lives, then finishing b releases both.
     * TA2: Share and the Charta both measuring one song: when the first finishes the library scanner must still stay
     *   paused (otherwise it decodes the same file the second measurement is reading, and the scan battery halt the
     *   listener relies on lifts early).
     * TA3: lock F3 (live set of (song, attempt)); INV-12 (no second decode of a file held by an assay), INV-15.
     */
    @Test
    fun sameSong_firstStartedFinishesFirst_haltHeldUntilTheLast() {
        val broker = LoudnessDecodeBroker()
        val a = broker.assayStarted(7L)
        val b = broker.assayStarted(7L)
        assertTrue(broker.assayInFlight)
        assertFalse("song 7 is held by two attempts", broker.tryClaimForScan(7L))

        broker.assayFinished(a)

        assertTrue("b still decodes: the halt must hold", broker.assayInFlight)
        assertFalse("b still holds song 7: the scanner must be refused", broker.tryClaimForScan(7L))

        broker.assayFinished(b)

        assertFalse("the last decode ended: the halt lifts", broker.assayInFlight)
        assertTrue("and song 7 is claimable again", broker.tryClaimForScan(7L))
    }

    /**
     * TA1: starts attempts a, b on song 7, finishes b (the second started) first; asserts the halt and the scan-claim
     *   refusal hold for song 7 while a lives, and release when a ends.
     * TA2: when the later of two measurements of one song ends first, the library scanner still stays out until the earlier
     *   one is done.
     * TA3: lock F3 (live set, `assayFinished` removes only its own attempt); INV-12, INV-15. BITE: base's song-only token
     *   lets b's finish clear the slot, so `assayInFlight` goes false while a lives (fails on base).
     */
    @Test
    fun sameSong_secondStartedFinishesFirst_haltHeldUntilTheLast() {
        val broker = LoudnessDecodeBroker()
        val a = broker.assayStarted(7L)
        val b = broker.assayStarted(7L)

        broker.assayFinished(b)

        assertTrue("a still decodes: the halt must hold", broker.assayInFlight)
        assertFalse("a still holds song 7", broker.tryClaimForScan(7L))

        broker.assayFinished(a)

        assertFalse(broker.assayInFlight)
        assertTrue(broker.tryClaimForScan(7L))
    }

    /**
     * TA1: starts P (song 5) then Q (song 6); before any finish both are refused to the scanner; finishes P first and
     *   asserts Q alone is still held (halt on, Q refused, P claimable); finishing Q lifts the halt.
     * TA2: Share on the song that was playing while the player has moved on and the Charta measures the new song:
     *   the scanner stays away from BOTH files, and resumes only when the last measurement ends.
     * TA3: lock F3; INV-12 per song; INV-15.
     */
    @Test
    fun differentSongs_firstStartedFinishesFirst_haltHeldUntilTheLast() {
        val broker = LoudnessDecodeBroker()
        val p = broker.assayStarted(5L)
        val q = broker.assayStarted(6L)
        assertFalse("song 5 is under assay", broker.tryClaimForScan(5L))
        assertFalse("song 6 is under assay", broker.tryClaimForScan(6L))

        broker.assayFinished(p)

        assertTrue("Q still decodes: the halt must hold", broker.assayInFlight)
        assertFalse("song 6 still held", broker.tryClaimForScan(6L))
        assertTrue("song 5 finished: claimable", broker.tryClaimForScan(5L))
        broker.releaseScanClaim(5L)

        broker.assayFinished(q)

        assertFalse(broker.assayInFlight)
        assertTrue(broker.tryClaimForScan(6L))
    }

    /**
     * TA1: starts P (song 5) then Q (song 6); before any finish both are refused; Q finishes first; asserts P alone is
     *   still held (halt on, P refused, Q claimable); finishing P lifts the halt.
     * TA2: the player moved on and the new song's measurement ended first: the scanner still stays away from the earlier
     *   song's file until that measurement ends.
     * TA3: lock F3; INV-12 per song; INV-15. BITE: base holds a single slot (Q); finishing Q clears it while P lives, and P
     *   is claimable from the start (both fail on base).
     */
    @Test
    fun differentSongs_secondStartedFinishesFirst_haltHeldUntilTheLast() {
        val broker = LoudnessDecodeBroker()
        val p = broker.assayStarted(5L)
        val q = broker.assayStarted(6L)
        assertFalse(broker.tryClaimForScan(5L))
        assertFalse(broker.tryClaimForScan(6L))

        broker.assayFinished(q)

        assertTrue("P still decodes: the halt must hold", broker.assayInFlight)
        assertFalse("song 5 still held", broker.tryClaimForScan(5L))
        assertTrue("song 6 finished: claimable", broker.tryClaimForScan(6L))
        broker.releaseScanClaim(6L)

        broker.assayFinished(p)

        assertFalse(broker.assayInFlight)
        assertTrue(broker.tryClaimForScan(5L))
    }

    /**
     * TA1: finishes the same token twice while a sibling attempt on the same song lives; the repeat is a no-op.
     * TA2: a late duplicate completion of one measurement never lifts the scanner's pause under another still running.
     * TA3: lock F3 ("assayFinished removes only its own attempt"); the existing stale-token contract
     *   (`LoudnessDecodeBrokerTest` "a stale assay token cannot clear a NEWER assay's live entry") preserved.
     */
    @Test
    fun aRepeatedFinishOfOneTokenNeverClearsASibling() {
        val broker = LoudnessDecodeBroker()
        val a = broker.assayStarted(7L)
        val b = broker.assayStarted(7L)

        broker.assayFinished(a)
        broker.assayFinished(a)

        assertTrue("b is untouched by a's second finish", broker.assayInFlight)
        assertFalse(broker.tryClaimForScan(7L))
        broker.assayFinished(b)
        assertFalse(broker.assayInFlight)
    }

    /**
     * TA1: a scanner claim is held on song 7 (with an abandon callback); two attempts then start on song 7.
     *   The callback fires exactly once.
     * TA2: starting a second measurement of a song the scanner is already decoding does not abort the scanner twice
     *   or re-trigger a cancel on a claim already released.
     * TA3: lock F3 ("`assayStarted`'s abandon callbacks are unchanged"); `tryClaimForScan` onSuperseded contract.
     */
    @Test
    fun abandonCallbackFiresOnceAcrossTwoAttemptsOnOneSong() {
        val broker = LoudnessDecodeBroker()
        var fired = 0
        assertTrue(broker.tryClaimForScan(7L) { fired++ })

        broker.assayStarted(7L)
        broker.assayStarted(7L)

        assertEquals("one-shot callback, fired by the first attempt only", 1, fired)
    }
}
