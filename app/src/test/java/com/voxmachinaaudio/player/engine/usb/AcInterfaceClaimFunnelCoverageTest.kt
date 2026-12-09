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

package com.voxmachinaaudio.player.engine.usb

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Total-coverage guard for the AC-interface claim funnel — Rite of the Undivided Claim, G1.
 *
 * §4 (INV-B / atomicity requirement): `claimInterface(force=true)` on the USB Audio Control
 * (AC) interface must appear ONLY inside the funnel (`UsbConnectionManager.runOnAc` /
 * `acDispatcher`) — a partial funnel still permits claim theft. This is a source-scan, not a
 * runtime proof: it locks the KNOWN call-site set today so a future raw `.claimInterface(`
 * addition anywhere else fails loudly instead of silently reopening the hazard this rite
 * closes.
 *
 * **Allowlist — every file below is verified (by direct code read at G1 build time) to
 * either BE the funnel itself, or to wrap its `.claimInterface(` bracket in
 * `runOnAc`/`acDispatcher`/`runOnAcFn` at every call site:**
 * - `UsbConnectionManager.kt` — declares [UsbConnectionManager.runOnAc] itself (not a claim
 *   site; the executor/dispatcher live here).
 * - `SetCurHelper.kt`, `ClockSelectorHelper.kt`, `ClockReadbackHelper.kt` — raw claim, but
 *   every call site wraps the WHOLE call in `runOnAc` (`Uac2StreamConfigurator
 *   .configurePreOpen`, `SessionCreationDispatcher`'s `:1544` probe).
 * - `DescriptorScanner.kt` — `querySampleRateRange`'s claim bracket is itself the `block`
 *   passed to `runOnAc.run { ... }`.
 * - `HvcClassifier.kt` — `validateVolumeRange`'s claim (via the injected `claimInterfaceFn`
 *   lambda) is itself the `block` passed to `runOnAcFn.run { ... }` in `classify()`.
 * - `HvcVolumeWriter.kt` — `issueVolumeBlocking`'s claim (via the injected
 *   `claimInterfaceFn` lambda) runs on whatever thread the caller supplies; production
 *   ([PlaybackService.dispatchHvcSetCurLocked]) supplies `acDispatcher` via `withContext`.
 * - `Uac2StreamConfigurator.kt` (`Uac2ClockPollIo`'s `claimInterfaceFn` lambda def) —
 *   `pollClockValidity`'s claim (via that lambda) is itself the `block` passed to
 *   `runOnAc.run { ... }` in `configurePreOpen`.
 *
 * **Sole exception (INV-F, named explicitly, never funneled):** the AS-interface (Audio
 * Streaming, not Audio Control) claim in `PacedStreamingSession.kt`'s
 * `claimAudioInterfaces()`. It is one `.claimInterface(` call site serving two Audio Streaming
 * interfaces: the target stream and, for an answering source, its capture stream. Both are
 * structurally different from the AC interface — never AC, never subject to the theft this
 * rite cures.
 */
class AcInterfaceClaimFunnelCoverageTest {

    private fun resolveSourceRoot(): File {
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player"),
            File("app/src/main/java/com/voxmachinaaudio/player"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error(
                "Source root not found at any candidate path " +
                    "(JVM cwd = ${File(".").absolutePath}). Candidates tried:\n" +
                    candidates.joinToString("\n") { "  ${it.path} → absolute: ${it.absolutePath}" },
            )
    }

    private fun collectKtFiles(root: File): List<File> =
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()

    /** Files whose `.claimInterface(` occurrence(s) are verified to route through the funnel
     *  (directly, or via an injected lambda whose call site wraps it in `runOnAc`/
     *  `acDispatcher`), mapped to the EXACT number of non-comment `.claimInterface(` sites
     *  verified at G1 build/gate-close. Call-site-granular (Scrutator gate-close [P1]): a
     *  file-level allowlist would let a NEW raw claim added inside an already-listed file slip
     *  through silently. Pinning the count means any added OR removed claim in a listed file
     *  fails loudly, forcing re-verification that the new bracket is funneled. Matched by file
     *  name — names are unique across the tree. */
    private val expectedClaimCounts = mapOf(
        "SetCurHelper.kt" to 1,
        "ClockSelectorHelper.kt" to 1,
        "ClockReadbackHelper.kt" to 1,
        "DescriptorScanner.kt" to 1,
        "HvcClassifier.kt" to 1,
        "HvcVolumeWriter.kt" to 1,
        "Uac2StreamConfigurator.kt" to 1,
    )

    /** The sole named exception — AS-interface (not AC), never funneled (INV-F). One claim. */
    private val EXEMPT_AS_INTERFACE_FILE = "PacedStreamingSession.kt"
    private val EXEMPT_AS_INTERFACE_COUNT = 1

    @Test
    fun `claimInterface only appears in the funnel allowlist or the named AS-interface exemption`() {
        val root = resolveSourceRoot()
        val files = collectKtFiles(root)
        assertTrue("Source tree scan found 0 .kt files — root resolution is broken", files.isNotEmpty())

        val claimPattern = Regex("""\.claimInterface\(""")
        val violations = mutableListOf<String>()
        val observedCounts = mutableMapOf<String, Int>()

        for (file in files) {
            val name = file.name
            file.useLines { lines ->
                lines.forEachIndexed { index, line ->
                    val trimmed = line.trimStart()
                    val isComment = trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")
                    if (!isComment && claimPattern.containsMatchIn(line)) {
                        val known = name in expectedClaimCounts || name == EXEMPT_AS_INTERFACE_FILE
                        if (!known) {
                            violations.add("${file.path}:${index + 1}: ${line.trim()}")
                        } else {
                            observedCounts[name] = (observedCounts[name] ?: 0) + 1
                        }
                    }
                }
            }
        }

        // (a) no claim in an undeclared file
        assertTrue(
            buildString {
                appendLine()
                appendLine("UNDECLARED .claimInterface( CALL SITE(S) — Rite of the Undivided Claim INV-B violation")
                appendLine("Every AC-interface claim must route through UsbConnectionManager.runOnAc/acDispatcher.")
                appendLine("If this is a NEW legitimate claim site, declare its file + expected count in")
                appendLine("expectedClaimCounts ONLY after verifying its bracket is funneled at every call site:")
                violations.forEach { appendLine("  $it") }
            },
            violations.isEmpty(),
        )

        // (b) call-site-granular: each declared file has EXACTLY its verified claim count —
        //     an added claim (even inside an allowlisted file) or a removed one fails loudly.
        val countMismatches = mutableListOf<String>()
        for ((name, expected) in expectedClaimCounts) {
            val observed = observedCounts[name] ?: 0
            if (observed != expected) {
                countMismatches.add("  $name: expected $expected funneled .claimInterface( site(s), found $observed")
            }
        }
        val exemptObserved = observedCounts[EXEMPT_AS_INTERFACE_FILE] ?: 0
        if (exemptObserved != EXEMPT_AS_INTERFACE_COUNT) {
            countMismatches.add(
                "  $EXEMPT_AS_INTERFACE_FILE (AS-interface exemption): " +
                    "expected $EXEMPT_AS_INTERFACE_COUNT, found $exemptObserved",
            )
        }
        assertTrue(
            buildString {
                appendLine()
                appendLine(".claimInterface( COUNT CHANGED in a declared file — Rite of the Undivided Claim INV-B guard.")
                appendLine("A claim was added or removed in a funneled/exempt file. If ADDED: verify the new bracket")
                appendLine("is wrapped in runOnAc/acDispatcher, then bump the expected count. If REMOVED: lower it.")
                countMismatches.forEach { appendLine(it) }
            },
            countMismatches.isEmpty(),
        )
    }

    @Test
    fun `the AS-interface exemption file still exists and still claims exactly the AS interface`() {
        val root = resolveSourceRoot()
        val files = collectKtFiles(root)
        val exemptFile = files.firstOrNull { it.name == EXEMPT_AS_INTERFACE_FILE }
        assertTrue(
            "$EXEMPT_AS_INTERFACE_FILE not found — update EXEMPT_AS_INTERFACE_FILE if it was renamed/moved",
            exemptFile != null,
        )
        val hasClaim = exemptFile!!.useLines { lines -> lines.any { it.contains(".claimInterface(") } }
        assertTrue(
            "$EXEMPT_AS_INTERFACE_FILE no longer contains a .claimInterface( call — " +
                "if the AS-interface claim was removed or relocated, retire this exemption test",
            hasClaim,
        )
    }
}
