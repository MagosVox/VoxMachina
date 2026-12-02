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
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Single-flight + assay-arbitration tests for [LoudnessDecodeBroker] — Rite
 * of the Unbidden Level, Gate 2. `memory/proposed/
 * campaign_rite_of_the_unbidden_level.md` §6.4, INV-12, INV-15, §16
 * ("single-flight broker under assay/scanner/backfill races").
 */
class LoudnessDecodeBrokerTest {

    @Test
    fun `a scan claim succeeds when the file is unclaimed`() {
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(songId = 1L))
    }

    @Test
    fun `a second scan claim on the same songId fails while the first is held (INV-12)`() {
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(songId = 1L))
        assertFalse(broker.tryClaimForScan(songId = 1L))
    }

    @Test
    fun `releasing a claim allows a subsequent claim to succeed`() {
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(songId = 1L))
        broker.releaseScanClaim(1L)
        assertTrue(broker.tryClaimForScan(songId = 1L))
    }

    @Test
    fun `releasing an unheld claim is a safe no-op`() {
        val broker = LoudnessDecodeBroker()
        broker.releaseScanClaim(999L) // never claimed
        assertTrue(broker.tryClaimForScan(999L)) // still claimable afterward
    }

    @Test
    fun `distinct songIds do not contend with each other`() {
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(1L))
        assertTrue(broker.tryClaimForScan(2L))
    }

    // =========================================================================
    // Assay supersedes speculation (§6.4)
    // =========================================================================

    @Test
    fun `assayInFlight is false before any assay starts`() {
        val broker = LoudnessDecodeBroker()
        assertFalse(broker.assayInFlight)
    }

    @Test
    fun `assayInFlight is true while an assay holds the entry`() {
        val broker = LoudnessDecodeBroker()
        broker.assayStarted(songId = 5L)
        assertTrue(broker.assayInFlight)
    }

    @Test
    fun `assayFinished clears assayInFlight`() {
        val broker = LoudnessDecodeBroker()
        val token = broker.assayStarted(songId = 5L)
        broker.assayFinished(token)
        assertFalse(broker.assayInFlight)
    }

    @Test
    fun `a scan claim on the songId currently under assay fails — assay supersedes speculation`() {
        val broker = LoudnessDecodeBroker()
        broker.assayStarted(songId = 5L)
        assertFalse(broker.tryClaimForScan(5L))
    }

    @Test
    fun `a scan claim on a DIFFERENT songId succeeds while an unrelated assay is in flight`() {
        val broker = LoudnessDecodeBroker()
        broker.assayStarted(songId = 5L)
        assertTrue(broker.tryClaimForScan(6L))
    }

    @Test
    fun `after assayFinished, the previously-assayed songId is claimable by the scanner again`() {
        val broker = LoudnessDecodeBroker()
        val token = broker.assayStarted(songId = 5L)
        broker.assayFinished(token)
        assertTrue(broker.tryClaimForScan(5L))
    }

    @Test
    fun `a stale assay token cannot clear a NEWER assay's live entry`() {
        val broker = LoudnessDecodeBroker()
        val staleToken = broker.assayStarted(songId = 5L)
        // A second assay attempt (e.g. the Charta after a track skip, or a Share decode) starts for a different songId while the
        // first is still live. The broker keeps a LIVE SET of (song, attempt) entries (Rite of the Shared Witness G1): the two
        // attempts coexist, so the first is not "stale" in the old single-slot sense. What this pins is that finishing the first
        // attempt removes ONLY its own entry and clears nothing of the newer one (overlap in each finish order, and two attempts
        // on one song, are pinned in LoudnessDecodeBrokerOverlapTest).
        broker.assayStarted(songId = 6L)

        broker.assayFinished(staleToken) // removes only attempt 5's own entry

        assertTrue("newer assay entry must still be live", broker.assayInFlight)
        assertFalse("newer assay's songId must still be un-claimable", broker.tryClaimForScan(6L))
    }

    @Test
    fun `race — scanner claims first, then assay starts on the same songId — the claim's own abandon callback fires`() {
        // Structural supersession (Logis [P1] fixup): the broker itself now
        // invokes the claim's registered onSuperseded callback from
        // assayStarted — no separate cooperative-cancellation wiring is
        // needed elsewhere for this call chain to work.
        val broker = LoudnessDecodeBroker()
        var cancelled = false
        assertTrue(broker.tryClaimForScan(7L, onSuperseded = { cancelled = true }))
        broker.assayStarted(songId = 7L)

        assertTrue("the claim's abandon callback must fire when an assay supersedes it", cancelled)
        assertTrue(broker.assayInFlight)
        // A second scan attempt (e.g. a sibling worker) on the same file
        // still correctly fails — both for INV-12 (already-claimed) and for
        // the assay-supersession reason; either is a correct refusal.
        assertFalse(broker.tryClaimForScan(7L))
    }

    // =========================================================================
    // Assay-supersession abandon mechanism (Logis [P1] fixup, INV-12/INV-15
    // structural) — the actual signal path, not just documented intent.
    // =========================================================================

    @Test
    fun `assayStarted invokes the registered onSuperseded callback for the SAME songId`() {
        val broker = LoudnessDecodeBroker()
        var invocations = 0
        broker.tryClaimForScan(10L, onSuperseded = { invocations++ })

        broker.assayStarted(songId = 10L)

        assertEquals(1, invocations)
    }

    @Test
    fun `assayStarted for a DIFFERENT songId does not invoke an unrelated claim's callback`() {
        val broker = LoudnessDecodeBroker()
        var invoked = false
        broker.tryClaimForScan(10L, onSuperseded = { invoked = true })

        broker.assayStarted(songId = 11L)

        assertFalse("an assay on a different file must never touch an unrelated claim's callback", invoked)
    }

    @Test
    fun `the callback fires at most once — a second assayStarted for the same songId after release does not re-fire the old callback`() {
        val broker = LoudnessDecodeBroker()
        var invocations = 0
        broker.tryClaimForScan(10L, onSuperseded = { invocations++ })
        broker.assayStarted(songId = 10L) // fires once, removes the registration
        broker.releaseScanClaim(10L) // claim holder's own cleanup after abandonment

        // A brand-new, unrelated assay of the same songId later (e.g. the
        // listener replays the track and summons the assay again) must not
        // find a stale callback to fire — there is none registered anymore.
        broker.assayStarted(songId = 10L)

        assertEquals("callback must fire exactly once, never on a later unrelated assay", 1, invocations)
    }

    @Test
    fun `releaseScanClaim deregisters the callback — a later assayStarted on the same songId does not fire it`() {
        val broker = LoudnessDecodeBroker()
        var invoked = false
        broker.tryClaimForScan(10L, onSuperseded = { invoked = true })
        broker.releaseScanClaim(10L) // claim ended normally (e.g. measurement completed) BEFORE any assay

        broker.assayStarted(songId = 10L)

        assertFalse("a claim released before any assay must leave no callback to fire", invoked)
    }

    @Test
    fun `a claim with no registered callback (default no-op) is superseded without throwing`() {
        val broker = LoudnessDecodeBroker()
        assertTrue(broker.tryClaimForScan(10L)) // no onSuperseded supplied

        broker.assayStarted(songId = 10L) // must not throw
    }

    @Test
    fun `two distinct claims each get their own callback invoked independently`() {
        val broker = LoudnessDecodeBroker()
        var firstInvoked = false
        var secondInvoked = false
        broker.tryClaimForScan(10L, onSuperseded = { firstInvoked = true })
        broker.tryClaimForScan(11L, onSuperseded = { secondInvoked = true })

        broker.assayStarted(songId = 10L)

        assertTrue(firstInvoked)
        assertFalse("only the assayed songId's callback fires, not a sibling claim's", secondInvoked)
    }
}
