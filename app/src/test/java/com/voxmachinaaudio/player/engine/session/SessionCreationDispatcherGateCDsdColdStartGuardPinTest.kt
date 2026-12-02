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
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Rite of the Unbrokered Byte, Gate C cure waves W-C1 (Scrutator P0) and W-C2
 * (Linguistica P0) — SOURCE-STRUCTURE PINS on [SessionCreationDispatcher]'s DSD
 * cold-start PCM-fallback HTTP arm.
 *
 * **Why a source pin and not a behavioral test — stated honestly.** This arm's
 * instance method is genuinely not JVM-testable: it lives deep inside the
 * float-session cold-start body, behind live engine state (`activeDsdStreamInfo`,
 * `activeTrackUriString`, `fidelityPolicyLive`, a real `ctx.openGuard`, and the
 * coordinator dispatch wiring), with no injection seam a bare-`Unsafe` allocation
 * can satisfy — the SAME declared carry shape as the Gate A `:3607` DSD-cold-arm
 * precedent (campaign doc §9 line item 11, tracked for the exit bench). The
 * sibling guards ARE executably proven where the seam exists:
 * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]'s
 * `buildDsdStreamPayload` guard (QueueEventBridgeGateCCompressedDsdHttpGuardTest)
 * and `buildDsdPrewarmPayload` guard
 * (QueueEventBridgeGateCCompressedDsdPrewarmGuardTest), both zero-I/O against a
 * MockWebServer. This pin holds the third door's WIRING truth: the guard clause
 * exists in the arm, textually AHEAD of the `NetworkInputStream.open` call, and
 * the arm's refusal doors dispatch the teaching copy (`userVisibleCopy`), not
 * `displayMessage` (W-C2).
 */
class SessionCreationDispatcherGateCDsdColdStartGuardPinTest {

    private fun dispatcherSource(): String {
        val relative = "src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt"
        val candidates = listOf(File(relative), File("app/$relative"))
        val file = candidates.firstOrNull { it.exists() }
            ?: run {
                fail("SessionCreationDispatcher.kt not found from working dir ${File(".").absolutePath}")
                throw AssertionError("unreachable")
            }
        return file.readText()
    }

    @Test
    fun `W-C1 -- compressed-DSD guard sits in the HTTP arm ahead of the network open`() {
        val src = dispatcherSource()
        val armStart = src.indexOf("val isHttpDsdUri")
        assertTrue("DSD cold-start HTTP arm dispatch site must exist", armStart >= 0)
        val openIdx = src.indexOf("NetworkInputStream.open", armStart)
        assertTrue("the arm's NetworkInputStream.open call must exist", openIdx > armStart)
        val guardIdx = src.indexOf("dsdInfo.compressionType.trimEnd() != \"DSD\"", armStart)
        assertTrue(
            "the compressed-DSD guard clause must exist inside the DSD cold-start arm",
            guardIdx > armStart,
        )
        assertTrue(
            "the guard must fire BEFORE any NetworkInputStream.open (zero-I/O refusal)",
            guardIdx < openIdx,
        )
        // The guard's refusal is typed and reaches the coordinator error channel.
        val guardWindow = src.substring(guardIdx, minOf(guardIdx + 1600, src.length))
        assertTrue(
            "the guard refuses typed (UnsupportedContainerVariant)",
            guardWindow.contains("UnsupportedContainerVariant"),
        )
        assertTrue(
            "the guard dispatches the teaching copy (W-C2 door parity)",
            guardWindow.contains("publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())"),
        )
    }

    @Test
    fun `W-C2 -- both transcoding refusal doors dispatch userVisibleCopy, not displayMessage`() {
        val src = dispatcherSource()
        for (anchor in listOf(
            "DSD cold-start: transcoding refused",
            "DSD cold-start: self-witness refused",
        )) {
            val idx = src.indexOf(anchor)
            assertTrue("door anchor '$anchor' must exist", idx >= 0)
            val window = src.substring(idx, minOf(idx + 900, src.length))
            assertTrue(
                "door '$anchor' must dispatch the ratified teaching copy",
                window.contains("publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.userVisibleCopy())"),
            )
            assertTrue(
                "door '$anchor' must NOT dispatch displayMessage (the pre-cure wound: " +
                    "humanizeRawError collapsed it to a generic 'Playback error' bubble)",
                !window.contains("publishTerminal(ctx.launch, SessionOutcome.ERROR, reason.displayMessage())"),
            )
        }
    }
}
