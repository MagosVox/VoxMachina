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
 * Rite of the Basshead's Benediction G4 cure B4 (Interrogus P2-1): the assembly policy governs a session until that session ends, and is cleared at its teardown,
 * but ONLY if no later cold start has moved the epoch (a late inactive edge of an older session never clears the policy of one assembled since).
 *
 * TA1:
 * - after a session assembled under a refusing policy ends ([TemperedPublisher.endAssembly] at the epoch its cold start recorded), an idle resolve reads the live policy;
 * - `endAssembly` with a STALE epoch (a cold start has moved it on) is a no-op: the later session keeps its policy;
 * - every cold start advances the epoch, and the engine's collector records the epoch on the active edge and ends that epoch on the inactive edge (source pin: the engine
 *   cannot be assembled on the plain JVM, its installer being run on an Unsafe-allocated engine by the wiring test).
 *
 * TA2: a listener who switches the fidelity policy while no session plays gets the new policy's behaviour at the next join, not the previous session's.
 * TA3: execution doc 5.5a 11a, the cure's B4.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class TemperedAssemblyTeardownTest {

    private val scheduler = TestScope()
    private var current: Long? = B
    private var livePolicy = FidelityPolicy.SOURCE_MATCHING

    private fun publisher() = TemperedPublisher(
        scope = scheduler,
        currentTrackId = { current },
        slider = { 10 },
        policy = { livePolicy },
        io = Dispatchers.Unconfined,
        coldReadTimeoutMs = 50L,
    ).also { p -> p.rowResolver = { _ -> TemperedRowRead(TemperedPublisherTest.SCANNED) } }

    private fun reasonOf(r: TemperedResolution) = (r as TemperedResolution.Identity).reason

    @Test
    fun `a session's end clears its assembly policy, so an idle resolve reads the live policy`() {
        val p = publisher()
        val epoch0 = p.assemblyEpoch()
        val cold = p.coldStart(B, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.BIT_PERFECT)
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(cold))
        val e1 = p.assemblyEpoch()
        assertTrue("the cold start advanced the epoch", e1 > epoch0)
        assertEquals("while the session lives its assembly policy governs, whatever the live policy", IdentityReason.POLICY_REFUSES, reasonOf(p.atReset()))
        p.endAssembly(e1)
        assertTrue("after the session ended the live policy (SOURCE_MATCHING, permitting) is read: ${p.atReset()}", p.atReset() is TemperedResolution.Tempered)
        livePolicy = FidelityPolicy.BIT_PERFECT
        assertEquals("and it follows the live policy as it moves", IdentityReason.POLICY_REFUSES, reasonOf(p.atReset()))
    }

    @Test
    fun `a late end of an older session never clears the policy of one assembled since`() {
        val p = publisher()
        p.coldStart(B, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.SOURCE_MATCHING)
        val older = p.assemblyEpoch()
        current = C
        val cold = p.coldStart(C, sessionRateHz = 48_000, assemblyPolicy = FidelityPolicy.BIT_PERFECT)
        assertEquals(IdentityReason.POLICY_REFUSES, reasonOf(cold))
        val newer = p.assemblyEpoch()
        assertTrue("each cold start advances the epoch", newer > older)
        p.endAssembly(older) // the late inactive edge of the first session
        assertEquals("the later session keeps its policy (a no-op, though the live policy permits)", IdentityReason.POLICY_REFUSES, reasonOf(p.atReset()))
        p.endAssembly(newer)
        assertTrue("its own end clears it", p.atReset() is TemperedResolution.Tempered)
        p.endAssembly(newer) // idempotent
        assertTrue(p.atReset() is TemperedResolution.Tempered)
    }

    @Test
    fun `source pin - the engine records the epoch on the active edge and ends it on the inactive edge`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt")
        assertTrue("the collector reads sessionActive", src.contains("sessionActive.collect { active ->"))
        assertTrue(src.contains("if (active) epoch = temperedPublisher.assemblyEpoch() else if (epoch >= 0L) temperedPublisher.endAssembly(epoch)"))
        val pub = readCode("src/main/java/com/voxmachinaaudio/player/engine/tempered/TemperedPublisher.kt")
        assertTrue("endAssembly clears only the epoch it was recorded for", pub.contains("if (assemblyEpoch == epoch) assemblyPolicy = null"))
        assertTrue("every cold start advances the epoch", pub.contains("assemblyEpoch++"))
    }

    private fun readCode(rel: String): String {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(java.io.File(dir, "app/$rel"), java.io.File(dir, rel))) {
                if (f.exists()) {
                    return f.readText().replace("\r\n", "\n").lineSequence()
                        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")
                }
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private companion object {
        const val B = 2L
        const val C = 3L
    }
}
