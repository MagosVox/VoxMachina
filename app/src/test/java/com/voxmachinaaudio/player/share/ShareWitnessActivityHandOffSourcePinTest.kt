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

package com.voxmachinaaudio.player.share

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Shared Witness, G2: source pin of `MainActivity.renderPendingShareCards`, the capture half of the craft (lock
 * G2.1; the G2 Veritas, Scrutator P2-1). The Activity captures the card and hands the bitmap to the view model's forward
 * (`completeShareRender`, which since Amendment B hands it to the process-lived `ShareWitnessCraft`); it never finishes or encodes
 * the card on the main thread, and never shields the capture from a pause with `NonCancellable` (Amendment B.4: a stopped capture
 * is handed back as its cancellation and re-pended by the owner).
 *
 * LIMITS (declared): a text match over the comment-stripped function body, whitespace removed; a finish reached through a
 * renamed alias or a helper called from the body is not caught. It catches the straightforward forms of each name.
 */
class ShareWitnessActivityHandOffSourcePinTest {

    /**
     * TA1: reads `MainActivity.kt`, strips comment lines, isolates the body of `renderPendingShareCards` by brace matching and
     *   removes all whitespace; asserts the body calls `ShareWitnessRenderer.captureCard(this,request)` as the initializer of
     *   `val card`, hands `completeShareRender(Result.success(card),request.snapshot.cover)` after that call and
     *   `completeShareRender(Result.failure(t),null)` on the capture's throw; and that none of `finishPng`, `renderPng` or
     *   `NonCancellable` appears in the body.
     * TA2: a card captured while the player is open is never lost to a pause and never stalls the screen while it is finished.
     * TA3: G2.1 (the production path split at the capture: the Activity captures; since Amendment B the process-lived owner,
     *   `ShareWitnessCraft`, reached through the view model's forward, finishes off the main thread);
     *   the Regent's ruling "Keep both" on the hand-off (2026-11-27). BITE: the Activity calling `finishPng`/`renderPng` itself,
     *   wrapping the capture in `withContext(NonCancellable)`, handing anything other than the captured card, or dropping the
     *   failure hand-off.
     */
    @Test
    fun theActivityCapturesAndHandsTheCardToTheViewModelWithoutFinishingIt() {
        val root = findMainJavaRoot()
        assertNotNull("app/src/main/java/com/voxmachinaaudio/player is reachable from the working directory", root)
        val source = stripCommentLines(File(root, "MainActivity.kt").readText())
        val body = functionBody(source, "fun renderPendingShareCards(")
        assertNotNull("MainActivity declares renderPendingShareCards", body)
        val flat = body!!.replace(Regex("""\s+"""), "")
        assertTrue("the body is not empty ($flat)", flat.length > 40)

        val capture = "valcard=try{com.voxmachinaaudio.player.share.ShareWitnessRenderer.captureCard(this,request)"
        val captureShort = Regex("""valcard=try\{(?:[\w.]+\.)?ShareWitnessRenderer\.captureCard\(this,request\)""")
        val captureAt = captureShort.find(flat)?.range?.first ?: -1
        assertTrue("`val card` is the result of ShareWitnessRenderer.captureCard(this, request) (expected like $capture)\n$flat", captureAt >= 0)

        val success = "vm.completeShareRender(Result.success(card),request.snapshot.cover)"
        val successAt = flat.indexOf(success)
        assertTrue("the captured card and the snapshot's cover are handed to the view model: $success\n$flat", successAt >= 0)
        assertTrue("the hand-off follows the capture", successAt > captureAt)

        val failure = "vm.completeShareRender(Result.failure(t),null)"
        assertTrue("a throw from the capture is handed to the view model: $failure\n$flat", flat.contains(failure))

        for (forbidden in listOf("finishPng", "renderPng", "NonCancellable")) {
            assertFalse("renderPendingShareCards never names $forbidden\n$flat", flat.contains(forbidden))
        }
    }

    /** The text between the braces of the first function whose declaration contains [signature], or null. */
    private fun functionBody(source: String, signature: String): String? {
        val at = source.indexOf(signature)
        if (at < 0) return null
        val open = source.indexOf('{', at)
        if (open < 0) return null
        var depth = 0
        for (i in open until source.length) {
            when (source[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return source.substring(open + 1, i) }
            }
        }
        return null
    }

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/**")) "" else line
        }

    private fun findMainJavaRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
