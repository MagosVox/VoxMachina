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

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin -- Rite of the Reaching Ledger, Proof item 3; re-anchored by the Rite of the True Reservoir.
 *
 * I2: the integrity ledger is sized from the capacity native actually holds, read AFTER the sink is open
 * (the ring is sized once, at open, and never resized, so the open is the last event that can change it)
 * and BEFORE the first ledger is constructed. A read hoisted above the open would read 0 from a sink
 * that holds no ring; one sunk below the first `IntegrityLedger(` would never size it at all.
 *
 * Mirrors [SessionSetCurUnconditionalSourceGrepTest]'s idiom (source read from the tree,
 * comment lines stripped so prose cannot satisfy or confuse the pin).
 */
class ReachingLedgerSizingOrderSourceGrepTest {

    // TA1 (what tested): in PacedStreamingSession.kt (comment lines stripped) the textual order is:
    //   the `sink.open(` call, then the `reservoirCapacityBytes()` read, then the first
    //   `IntegrityLedger(` construction; the read occurs exactly once, its value feeds
    //   `integrityLedgerCapacity(`, and no `reconfigureReservoir(` call survives anywhere in the file.
    // TA2: a synchronous DAC's (or a deepened reservoir's) integrity readout stays on screen for the
    //   whole session, because the ledger is sized from the ring native holds after the open, not a stale figure.
    // TA3: Rite of the Reaching Ledger I2 (read after the ring is final, before the first append site's
    //   ledger), re-anchored by Rite of the True Reservoir I1 (the ring is sized once, at open, so the open
    //   replaces the struck reconfigure as the anchor); charter.md fidelity truth.
    // Fails if: the read moves above sink.open(, below the first IntegrityLedger(, is duplicated, stops
    //   feeding integrityLedgerCapacity(, or a reconfigureReservoir( call returns.
    @Test
    fun `reservoirCapacityBytes read stands after sink open and before the first IntegrityLedger`() {
        val src = stripCommentLines(readSource("engine/session/PacedStreamingSession.kt"))

        val readMarker = "reservoirCapacityBytes()"
        val readIdx = src.indexOf(readMarker)
        require(readIdx >= 0) { "reservoirCapacityBytes() read not found in PacedStreamingSession.kt" }
        assertTrue(
            "reservoirCapacityBytes() must be read exactly once",
            src.indexOf(readMarker, readIdx + readMarker.length) < 0,
        )

        val openIdx = src.indexOf("sink.open(")
        require(openIdx >= 0) { "sink.open( call not found in PacedStreamingSession.kt" }
        assertTrue(
            "the reservoirCapacityBytes() read ($readIdx) must stand after sink.open( ($openIdx)",
            readIdx > openIdx,
        )
        assertTrue(
            "the ring is sized once, at open: no reconfigureReservoir( call may remain",
            !src.contains("reconfigureReservoir("),
        )

        val ledgerIdx = src.indexOf("IntegrityLedger(")
        require(ledgerIdx >= 0) { "no IntegrityLedger( construction found" }
        assertTrue(
            "the reservoirCapacityBytes() read ($readIdx) must stand before the first IntegrityLedger( ($ledgerIdx)",
            readIdx < ledgerIdx,
        )

        assertTrue(
            "the read must feed integrityLedgerCapacity( before the first IntegrityLedger(",
            src.substring(readIdx, ledgerIdx).contains("integrityLedgerCapacity("),
        )
    }

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/**")) "" else line
        }

    private fun readSource(relativePathFromMainJava: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
            )) {
                if (candidate.exists()) return candidate.readText()
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $relativePathFromMainJava")
    }
}
