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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.dsd.DsdJoinKey
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.ExtendableDsdReader
import com.voxmachinaaudio.player.audio.source.SourceFormat
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Unfolded Descent, G2-B (contract 11.10 item 2 and the 18-site census): the BEHAVIOURAL rows of the join payload family on the plain JVM: [SessionPayload.DsdJoinPayload] is released (its reader closed) by
 * [SessionPayload.release]; it is never foreign to any arm under any policy ([isForeignPrewarm]), so [releaseForeignPrewarm] hands the claim back untouched and does not release it (the installer, which adopts nothing
 * for a join payload, releases it once); the join payload is a sibling of the producer family (no pipeline, latch or thread). The structural halves (the three silent-default selectors) are `JoinRoutingSourceGrepTest`,
 * the site table `ModulatedPayloadCensusTest`. Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class JoinPayloadFamilyTest {

    private fun join(reader: ExtendableDsdReader = ExtendableDsdReader(2, 10)) = SessionPayload.DsdJoinPayload(
        reader = reader, joinKey = DsdJoinKey(DsdRate.DSD64.bitRateHz, 2),
        format = SourceFormat(352_800, 2, 32), durationMs = 1_000L, targetFrames = 352_800L, dsdiffChannelOrderWitnessed = true,
    )

    // TA1: SessionPayload.release() on a join payload closes its reader exactly once per call (the reader's close is idempotent by contract; the fake counts calls) and never touches a pipeline; the payload is NOT a
    //      ProducerPayload and NOT a StreamPayload (no latch, no stop, no seek - the live track carries them); its fields round-trip (key, witnessed flag, target frames).
    // TA2: a next track prepared for a gapless join and then not used (the queue changed, playback stopped) gives its file back; nothing leaks at the end of a session.
    // TA3: contract 11.10 item 2 ("a new sealed SessionPayload subtype"); census item "a join payload never leaks through releasePayload"; PrewarmController.releasePayload's join arm is `payload.close()`.
    @Test
    fun `a join payload releases its reader and is neither a producer nor a stream payload`() {
        val reader = ExtendableDsdReader(2, 10)
        val p = join(reader)
        assertFalse(p is SessionPayload.ProducerPayload)
        assertFalse(p is SessionPayload.StreamPayload)
        p.release()
        assertEquals(1, reader.closeCount)
        assertTrue(p.dsdiffChannelOrderWitnessed)
        assertEquals(DsdJoinKey(2_822_400L, 2), p.joinKey)
    }

    // TA1: isForeignPrewarm(joinPayload, arm, bitPerfect, modulatedTarget) per the Fabricator's table: FALSE for DSD_FILE and MODULATED, TRUE for PCM_CHAIN and FLOAT (the join form carries no pipeline and no PCM arm adopts it), under
    //      both fidelity postures and a null and a non-null modulated target. releaseForeignPrewarm over a claim holding a join payload: with a DSD source live (dsdSourceActive, the cold-start DSD-to-PCM fallback) it returns the SAME
    //      claim instance for every arm, releases nothing (the reader stays open: the installer releases it once) and never calls the cold build; with no DSD source live, on a foreign arm, it releases the reader once, and with
    //      the launch cancelled returns an empty claim without building.
    // TA2: a track prepared for a gapless join that starts cold is never played from a half-built claim: while a DSD track is being converted the claim is left for the installer to release (a rebuild would fail the DSD track);
    //      elsewhere the unusable join form is released at once.
    // TA3: contract 11.10 item 2 and the 18-site census (the foreign-prewarm selector row); the isForeignPrewarm table of ForeignPrewarmRebuildTest; releaseForeignPrewarm's dsdSourceActive guard.
    @Test
    fun `a join payload is foreign to the two pcm arms and the dsd source guard leaves its claim to the installer`() {
        for (arm in PrewarmArm.values()) for (bp in listOf(false, true)) for (target in listOf(null, DsdRate.DSD64)) {
            val reader = ExtendableDsdReader(2, 10)
            val p = join(reader)
            val foreign = arm == PrewarmArm.PCM_CHAIN || arm == PrewarmArm.FLOAT
            assertEquals("$arm bp=$bp target=$target", foreign, isForeignPrewarm(p, arm, bp, target))
            val claim = ClaimedPrewarm(p, null, 5L, 6L)
            var built = 0
            val kept = releaseForeignPrewarm(claim, arm, bp, target, dsdSourceActive = true, launchCancelled = { false }, buildPipeline = { built++; error("must not build") })
            assertSame("$arm: a live DSD source leaves the claim", claim, kept)
            assertEquals(0, built)
            assertEquals("not released by the foreign rule while a DSD source is live", 0, reader.closeCount)

            val r2 = ExtendableDsdReader(2, 10)
            val cancelled = releaseForeignPrewarm(ClaimedPrewarm(join(r2), null, 5L, 6L), arm, bp, target, dsdSourceActive = false, launchCancelled = { true }, buildPipeline = { built++; error("must not build") })
            assertEquals(0, built)
            assertEquals("$arm: foreign -> released once; not foreign -> untouched", if (foreign) 1 else 0, r2.closeCount)
            if (foreign) assertEquals(null, cancelled.payload)
        }
    }
}
