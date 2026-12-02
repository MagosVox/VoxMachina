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

package com.voxmachinaaudio.player.engine.tempered

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.data.loudness.IdentityReason
import com.voxmachinaaudio.player.data.loudness.TemperedResolution
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Basshead's Benediction G4, item 11a (the Returned Level's P2-1 cure): the policy a session was ASSEMBLED under is stamped into the
 * publisher at every cold start and governs every later resolve (the join, a reset site) and the cold start's own wait gate.
 *
 * TA1:
 * - the P2-1 sequence: a session assembled under BIT_PERFECT, the live policy then SOURCE_MATCHING, then a seek (a reset site): identity
 *   `POLICY_REFUSES` and credit 0 (the pre-cure live read would have tempered it);
 * - the reverse, assembled under SOURCE_MATCHING and switched live to BIT_PERFECT, keeps its stage and its credit across a seek, and the NEXT track's
 *   cold start (assembled under the refusing policy) is identity;
 * - the stamp is reset at EVERY cold start (a later session assembled under a permitting policy is tempered while the live policy refuses; a cold start
 *   with no stamp falls back to the live policy);
 * - the wait gate reads the stamp: a session assembled under a refusing policy never waits for a read.
 *
 * TA2: a listener whose session was built under Bit Perfect never has BassPrint (and its level cost) appear after a live policy change and a seek, and a session built
 * under a permitting policy keeps what it started with until the next track.
 * TA3: execution doc §5.5a 11a; `PlaybackEngine.kt:284` (the session's policy governs).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemperedAssemblyPolicyStampTest {

    private val scheduler = TestScope()
    private var current: Long? = B
    private var slider = 10
    private var livePolicy = FidelityPolicy.SOURCE_MATCHING
    private val reads = mutableListOf<Long>()

    private fun publisher(timeoutMs: Long = 50L) = TemperedPublisher(
        scope = scheduler,
        currentTrackId = { current },
        slider = { slider },
        policy = { livePolicy },
        io = Dispatchers.Unconfined,
        coldReadTimeoutMs = timeoutMs,
    ).also { p -> p.rowResolver = { songId -> reads += songId; TemperedRowRead(TemperedPublisherTest.SCANNED) } }

    private fun reasonOf(r: TemperedResolution) = (r as TemperedResolution.Identity).reason

    private fun expectedAt(policy: FidelityPolicy, rate: Int = 48_000) =
        TemperedResolution.resolve(TemperedPublisherTest.SCANNED, slider, policy, TemperedPublisher.TIERS, rate)

    @Test
    fun `the P2-1 sequence - assembled under BIT_PERFECT, then SOURCE_MATCHING live, then a seek, is identity with credit 0`() {
        livePolicy = FidelityPolicy.BIT_PERFECT
        val p = publisher(timeoutMs = 60_000L) // a wait would hang the test: a refusing session never waits
        val cold = p.coldStart(B, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.BIT_PERFECT)
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(cold))
        livePolicy = FidelityPolicy.SOURCE_MATCHING // switched live
        // The pre-cure live read would temper this session at its seek:
        val wouldBe = expectedAt(FidelityPolicy.SOURCE_MATCHING)
        assertTrue("the row would temper under the live policy: $wouldBe", wouldBe is TemperedResolution.Tempered)
        val atSeek = p.atReset()
        assertEquals("the session's own policy governs", IdentityReason.POLICY_REFUSES, reasonOf(atSeek))
        assertEquals(0f, temperedCreditDb(atSeek), 0f)
        assertEquals(0f, temperedCeilingMarginDb(atSeek), 0f)
        // and again at a join of the same song and after another seek
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(p.publishAtJoin(B)))
        assertEquals(0f, temperedCreditDb(p.atReset()), 0f)
    }

    @Test
    fun `the reverse - assembled under SOURCE_MATCHING, then BIT_PERFECT live, keeps the stage and its credit until the next track`() {
        val p = publisher()
        val cold = p.coldStart(B, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.SOURCE_MATCHING)
        assertTrue("tempered at assembly: $cold", cold is TemperedResolution.Tempered)
        livePolicy = FidelityPolicy.BIT_PERFECT // switched live
        val atSeek = p.atReset()
        assertEquals("the stage is kept at the seek", cold, atSeek)
        assertEquals("with the same credit", temperedCreditDb(cold), temperedCreditDb(atSeek), 0f)
        // the next track assembles under the refusing policy
        current = C
        val next = p.coldStart(C, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.BIT_PERFECT)
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(next))
        assertEquals(0f, temperedCreditDb(p.atReset()), 0f)
    }

    @Test
    fun `the stamp is reset at every cold start and a cold start with none falls back to the live policy`() {
        livePolicy = FidelityPolicy.BIT_PERFECT
        val p = publisher()
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(p.coldStart(B, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.BIT_PERFECT)))
        // a later session assembled under a permitting policy is tempered while the live policy refuses
        current = C
        val c = p.coldStart(C, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.SOURCE_MATCHING)
        assertTrue("the previous stamp did not carry over: $c", c is TemperedResolution.Tempered)
        assertEquals(c, p.atReset())
        // no stamp: the live policy governs
        current = A
        val noStamp = p.coldStart(A, sessionRateHz = 48_000)
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(noStamp))
        livePolicy = FidelityPolicy.SOURCE_MATCHING
        assertTrue("with no stamp the live policy is read at every reset", p.atReset() is TemperedResolution.Tempered)
    }

    @Test
    fun `the cold start's wait gate reads the stamp, not the live policy`() {
        // Live permits, assembled refusing: no wait, so the read lands late and the cold start is identity (with a 60 s timeout a wait would hang).
        livePolicy = FidelityPolicy.SOURCE_MATCHING
        val refusing = publisher(timeoutMs = 60_000L)
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(refusing.coldStart(B, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.BIT_PERFECT)))
        // Live refuses, assembled permitting: the wait happens and the read is taken (the resolution is tempered at once).
        livePolicy = FidelityPolicy.BIT_PERFECT
        reads.clear()
        val permitting = publisher()
        val cold = permitting.coldStart(B, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.SOURCE_MATCHING)
        assertTrue("waited for the read and tempered: $cold", cold is TemperedResolution.Tempered)
        assertEquals(listOf(B), reads)
    }

    private companion object {
        const val A = 1L
        const val B = 2L
        const val C = 3L
    }
}
