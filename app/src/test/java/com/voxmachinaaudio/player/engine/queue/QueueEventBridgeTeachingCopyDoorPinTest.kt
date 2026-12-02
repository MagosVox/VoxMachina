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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Rite of the Unbrokered Byte, Gate C cure wave W-C7-bis (Linguistica
 * re-verify P0 ×2 + P2) — SOURCE-STRUCTURE PINS on the typed-reason error
 * doors' collapsed-bubble split.
 *
 * **The wound.** W-C7 cured the Gate 5 split (`summary` = standalone leading
 * sentence, `detail` = full teaching copy) at ONE door — the
 * [QueueEventBridge] DSD parse-failure door — while three structurally
 * identical siblings kept `summary = full multi-sentence copy` (mid-sentence
 * truncation at one line) and `detail = displayMessage()` (a diagnostic
 * voice, not the teaching copy): the byte-source build-failure door, the
 * orchestrator probe-failure door (the most traveled), and
 * `SessionCreationDispatcher.humanizeSessionError`'s fast-path door.
 *
 * **Why source pins here — stated honestly.** The two [QueueEventBridge]
 * doors sit inside `StartTrack` launch bodies behind live engine state
 * (guards, orchestrator wiring, `lastDsdParseFailure` mutation) with no
 * JVM-drivable injection seam — the same declared shape as the Gate A
 * `:3607` precedent and the sibling W-C1/W-C2 pins. The split SEMANTICS are
 * behaviorally proven where seams exist:
 * `ProbeFailureReasonUserVisibleCopyTest` (the four W-C7
 * `collapsedSummaryLine` cases) and `TypedReasonFlowTest` (the
 * `humanizeSessionError` door, driven directly). These pins hold the WIRING
 * truth at the undrivable doors: every typed-reason
 * `addCoordinatorEngineError` construction in [QueueEventBridge] uses
 * `collapsedSummaryLine()` for `summary` and `userVisibleCopy()` for
 * `detail`, and no door regresses to `displayMessage()` in `detail`.
 */
class QueueEventBridgeTeachingCopyDoorPinTest {

    private fun sourceOf(relative: String): String {
        val candidates = listOf(File(relative), File("app/$relative"))
        val file = candidates.firstOrNull { it.exists() }
            ?: run {
                fail("$relative not found from working dir ${File(".").absolutePath}")
                throw AssertionError("unreachable")
            }
        return file.readText()
    }

    private fun bridgeSource(): String =
        sourceOf("src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt")

    /**
     * TA1 (what tested): Reads the bridge source and finds every typed-reason error door
     *   (a summary built from a reason's collapsed line plus an error-code suffix, followed
     *   by a detail built from the reason's full copy); asserts there are exactly three and
     *   that each pairs the collapsed summary with the full copy. Modified at Rite of the
     *   Doubted Tongue G2 (and its correction wave): the code suffix is now the
     *   `refusalCode` all three doors compute once from the bridge's keyed-on-reason selector
     *   (S-R11); the pattern still also accepts the fixed network code, which no door uses
     *   today; the pairing assertions are unchanged.
     * TA2 (user-observable): Every error band entry for a refused or unplayable track shows
     *   a one-line summary that stands alone and an expanded explanation that continues the
     *   same sentence, never a line cut off mid-sentence.
     * TA3 (semantics): The Gate 5 collapsed-bubble law and the W-C7/W-C7-bis cure of the
     *   Rite of the Unbrokered Byte; R3 of `campaign_rite_of_the_doubted_tongue.md` (the
     *   code suffix is selected by the reason, never the source, as amended at G2).
     */
    @Test
    fun `W-C7-bis -- every typed-reason error door in the bridge uses the collapsed-summary split`() {
        val src = bridgeSource()
        // Every EngineError built with a typedReason must pair a
        // collapsedSummaryLine() summary with a userVisibleCopy() detail.
        val doorRegex = Regex(
            """summary = "\$\{(\w+(?:\.\w+)*)\.(\w+)\(\)\} \[(?:\$\{ErrorCode\.NETWORK_PROBE_FAILED\}|\${'$'}refusalCode)\]",\s*\n\s*detail = (\w+(?:\.\w+)*)\.(\w+)\(\),""",
        )
        val doors = doorRegex.findAll(src).toList()
        assertEquals(
            "the bridge has exactly three typed-reason doors (parse-failure, " +
                "build-failure, probe-failure) — a new door means this pin and the " +
                "Gate 5 split must be extended to it",
            3,
            doors.size,
        )
        for (door in doors) {
            val (summaryReceiver, summaryFn, detailReceiver, detailFn) = door.destructured
            assertEquals(
                "door summary must be the collapsed leading sentence (receiver $summaryReceiver)",
                "collapsedSummaryLine",
                summaryFn,
            )
            assertEquals(
                "door detail must be the FULL teaching copy (receiver $detailReceiver)",
                "userVisibleCopy",
                detailFn,
            )
        }
    }

    @Test
    fun `W-C7-bis -- no bridge error door regresses detail to displayMessage`() {
        val src = bridgeSource()
        assertFalse(
            "no EngineError detail may carry displayMessage() — that is the " +
                "diagnostic voice, not the teaching copy (pre-cure wound)",
            Regex("""detail = \w+(?:\.\w+)*\.displayMessage\(\)""").containsMatchIn(src),
        )
    }

    @Test
    fun `W-C7-bis P2 -- the sentence split has ONE implementation, shared by the raw-string arm`() {
        val coordinatorSrc = sourceOf(
            "src/main/java/com/voxmachinaaudio/player/engine/coordinator/PlaybackCoordinator.kt",
        )
        assertTrue(
            "humanizeRawError's refusal arm must call the shared collapsedLeadingSentence",
            coordinatorSrc.contains("collapsedLeadingSentence(raw) to ErrorCode.NETWORK_PROBE_FAILED"),
        )
        assertFalse(
            "the inline duplicate split (substringBefore + removeSuffix hand-rolled in " +
                "the coordinator) must be gone — two copies of the boundary rule drift",
            coordinatorSrc.contains("""substringBefore(". ")"""),
        )
    }
}
