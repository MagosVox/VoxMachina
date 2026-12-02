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

package com.voxmachinaaudio.player.engine.queue

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-grep census pin — Rite of the Walked Seam, Gate 3, cure-wave-2
 * (P2, Scrutator). Pins by SIGNATURE (exact call-site text), not position,
 * per this project's own census discipline: a future edit that severs the
 * DSD-lane's typed [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason]
 * → [com.voxmachinaaudio.player.engine.workflow.userVisibleCopy] wiring —
 * e.g. reverting to the untyped `displayMessage()`/raw-string channel this
 * rite's own KDoc (`QueueEventBridge.kt`'s DSD parse/build-failure comments)
 * says was replaced — goes RED here rather than surviving silently.
 *
 * The two DSD cold-start doors this pin covers are the ONLY two
 * [QueueEventBridge] sites that carry a non-null, always-present typed
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason]
 * (`dsdParseFailure` / `buildFailure` — both guarded non-null by their own
 * enclosing `if`), so both are capable of carrying
 * [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.NetworkAuthRejected]
 * end-to-end from a DSD cold-start's HTTP header/byte-source open through to
 * the `EngineError.detail` the listener actually reads.
 */
class DsdLaneAuthRejectedCopyWiringSourceGrepTest {

    private val expectedWiringSites = listOf(
        "dsdParseFailure.userVisibleCopy()",
        "buildFailure.userVisibleCopy()",
    )

    @Test
    fun `QueueEventBridge wires both DSD cold-start typed-failure doors to detail = reason userVisibleCopy exactly once each`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val stripped = stripCommentLines(src)

        for (site in expectedWiringSites) {
            val count = Regex(Regex.escape(site)).findAll(stripped).count()
            assertEquals(
                "expected exactly one '$site' call site in QueueEventBridge.kt (the DSD " +
                    "cold-start door's AuthRejected -> userVisibleCopy wiring) -- found $count. " +
                    "If this dropped to zero, the door reverted to the untyped displayMessage()/" +
                    "raw-string channel this rite's cure closed; if it rose above one, a second " +
                    "call site now exists and this pin's uniqueness assumption needs updating.",
                1,
                count,
            )
        }
    }

    // -------------------------------------------------------------------------
    // Rite of the Walked Seam, Gate 3, cure-wave-3 (P1, Scrutator) — a
    // COMPANION pin, distinct from the two above. The pins above guard cw1's
    // `userVisibleCopy()` binding (the copy the LISTENER reads); this pin
    // guards the SEPARATE upstream wiring that feeds the LADDER itself — the
    // exact call signature `rejectionLadder.recordRejection(dsdParseFailure)`
    // / `recordRejection(buildFailure)`. A reversion of EITHER typed argument
    // to `recordRejection(null)` would silently widen the ladder's window to
    // accept a null slot for a DSD cold-start door that DOES have a typed
    // reason in hand, which forces [RejectionLadder.TripVerdict.allAuth]
    // false even for a genuine run of DSD-lane auth rejections — the cw2
    // halt-widening this rite exists to guard, at a DIFFERENT seam than the
    // copy-binding pins above.
    // -------------------------------------------------------------------------

    private val expectedLadderWiringSites = listOf(
        "rejectionLadder.recordRejection(dsdParseFailure)",
        "rejectionLadder.recordRejection(buildFailure)",
    )

    @Test
    fun `QueueEventBridge feeds both DSD cold-start typed-failure doors into the rejection ladder by their TYPED reason, never null`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val stripped = stripCommentLines(src)

        for (site in expectedLadderWiringSites) {
            val count = Regex(Regex.escape(site)).findAll(stripped).count()
            assertEquals(
                "expected exactly one '$site' call site in QueueEventBridge.kt (the DSD " +
                    "cold-start door's typed-reason -> RejectionLadder wiring) -- found $count. " +
                    "If this dropped to zero (e.g. reverted to 'recordRejection(null)'), a " +
                    "genuine run of DSD-lane auth rejections could no longer trip an all-auth " +
                    "verdict, since RejectionLadder.TripVerdict.allAuth requires every window " +
                    "slot to be non-null.",
                1,
                count,
            )
        }
    }

    @Test
    fun `each DSD cold-start typed-failure door binds detail directly to its reason's userVisibleCopy, not displayMessage`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val stripped = stripCommentLines(src)

        for (site in expectedWiringSites) {
            val bindingPattern = Regex("""detail\s*=\s*${Regex.escape(site)}""")
            assertTrue(
                "expected 'detail = $site' (EngineError.detail bound directly to the typed " +
                    "reason's userVisibleCopy, per WS-I4) in QueueEventBridge.kt",
                bindingPattern.containsMatchIn(stripped),
            )
        }
    }

    // -----------------------------------------------------------------------
    // Shared extraction helpers (mirrors the project's SourceGrepTest idiom)
    // -----------------------------------------------------------------------

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    private fun readSource(relativePathFromMainJava: String): String {
        val file = findSourceFile(relativePathFromMainJava)
            ?: throw IllegalStateException("source not found: $relativePathFromMainJava")
        return file.readText()
    }

    private fun findSourceFile(relativePathFromMainJava: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
