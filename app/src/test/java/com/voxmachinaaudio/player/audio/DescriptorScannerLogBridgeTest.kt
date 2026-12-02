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

package com.voxmachinaaudio.player.audio

import com.voxmachinaaudio.player.engine.usb.AcFunnel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.Callable
import java.util.concurrent.Executors

/**
 * Rite of the Undivided Claim — G4 regression pin for the diagnostic-truth (P1) fix.
 *
 * The rite's G1 change moved the descriptor scan's claim→transfer→release brackets onto the
 * single-thread `vox-ac-control` actor thread (via [AcFunnel]). The scan's per-scan log sink
 * is a [ThreadLocal] bound only on the SCAN thread, so any `log()` call made inside a funneled
 * bracket ran on the actor thread — where the ThreadLocal is null — and its line silently
 * dropped from `ScannerResult.logLines` and hence from the exported device dossier. That is a
 * witness-truth regression: the GET_RANGE bytes are exactly the descriptor-witness evidence the
 * export exists to carry.
 *
 * G4's fix threads every funneled bracket through
 * [DescriptorScanner.runFunneledWithLogBridge], which re-binds the scan sink on whichever
 * thread the funnel runs the block and restores that thread's prior binding on exit. These
 * tests drive the REAL helper and the REAL `log()` path through
 * [DescriptorScanner.logBridgeSequenceForTest]:
 * - a genuinely cross-thread [AcFunnel] proves the inside-bracket line survives the hop
 *   (the P1 fix — would FAIL against the pre-G4 code, where the actor-thread ThreadLocal is
 *   null and the line vanishes);
 * - [AcFunnel.PASSTHROUGH] proves the after-bracket line still lands (the restore branch never
 *   wipes the scan sink mid-scan).
 *
 * Pure-JVM. No Android types, no mock framework — the whole point of the injected [AcFunnel]
 * seam.
 */
class DescriptorScannerLogBridgeTest {

    /** An [AcFunnel] that runs the block on a DIFFERENT thread, blocking for the result —
     *  the faithful shape of the production single-thread actor executor. */
    private val crossThreadFunnel = object : AcFunnel {
        override fun <T> run(timeoutMs: Long, onUnavailable: () -> T, block: () -> T): T {
            val executor = Executors.newSingleThreadExecutor { r -> Thread(r, "test-ac-thread") }
            try {
                return executor.submit(Callable { block() }).get()
            } finally {
                executor.shutdown()
            }
        }
    }

    @Test
    fun `log line emitted inside a cross-thread funnel bracket reaches the scan sink`() {
        val lines = DescriptorScanner.logBridgeSequenceForTest(crossThreadFunnel)

        // The inside-bridge line ran on "test-ac-thread" (not the calling thread) — without the
        // G4 bridge it would drop, because the currentLogLines ThreadLocal is null there.
        assertTrue(
            "inside-bridge line (emitted on the funnel thread) must reach the scan sink; " +
                "got: $lines",
            lines.any { it.contains("inside-bridge") },
        )
        // The calling-thread lines must be present too — the bridge must not disturb them.
        assertTrue("before-bridge line must be present; got: $lines",
            lines.any { it.contains("before-bridge") })
        assertTrue("after-bridge line must be present; got: $lines",
            lines.any { it.contains("after-bridge") })
        assertEquals("exactly the three emitted lines, no drops, no duplicates", 3, lines.size)
    }

    @Test
    fun `PASSTHROUGH restore never wipes the scan sink mid-scan`() {
        // Under PASSTHROUGH the block runs inline on the calling thread, where the sink IS
        // already bound. The bridge's restore branch must set the prior sink back (not remove
        // it) — otherwise the after-bridge line would be dropped.
        val lines = DescriptorScanner.logBridgeSequenceForTest(AcFunnel.PASSTHROUGH)

        assertEquals(
            "all three lines land in order under PASSTHROUGH — the restore must not wipe the sink",
            listOf(
                "logBridgeSequenceForTest: before-bridge",
                "logBridgeSequenceForTest: inside-bridge",
                "logBridgeSequenceForTest: after-bridge",
            ),
            lines,
        )
    }
}
