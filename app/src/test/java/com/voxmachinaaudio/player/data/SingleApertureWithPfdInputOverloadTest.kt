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

package com.voxmachinaaudio.player.data

import com.voxmachinaaudio.player.data.extractors.ExtractorContext
import com.voxmachinaaudio.player.data.extractors.withPfdInput
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Single Aperture — G1 §5 item 3.
 *
 * Witnesses the new `withPfdInput(uri, pfd, block)` overload's BEHAVIORAL contracts at
 * the call seams reachable in pure-JVM unit tests:
 *
 *  - Null-Context short-circuit: when [ExtractorContext.context] is null, the overload
 *    returns null without invoking the block. This is the contract any caller in test
 *    paths (no Android Context wired) relies on for graceful degradation.
 *
 *  - Structural close-ownership: the borrow branch must NOT contain `.use {` over the
 *    borrowed PFD and must NOT call `pfd.close()`. This is the I-SA-3 contract — the
 *    structural sibling `SingleAperturePfdCloseLockTest` (item 5) carries the lexical
 *    proof; this test re-asserts the same contract from a behavioral-contract framing.
 *
 *  - Catch-list shape: borrow branch catches FileNotFoundException and SecurityException
 *    only (mirroring the legacy overload's catch list) — CancellationException MUST
 *    propagate (I-SA-6).
 *
 * Construction-of-mock-PFD is fragile for Android framework types (PFD requires a
 * real file descriptor via Os.pipe / dup2), so the open-and-own / borrow-branch
 * runtime selection paths are covered structurally rather than via mock injection.
 * Per campaign doc §5 item 3 + Juris P2 — "no reflection-on-a-mock-PFD."
 */
class SingleApertureWithPfdInputOverloadTest {

    @Test
    fun null_context_returns_null_without_invoking_block() {
        val ctx = ExtractorContext(
            context = null,
            sourceFidelityProbe = null,
            probeMmr = null,
            probeMmrUri = null,
            readAndDecodeId3v2 = null,
            readAndDecodeId3v2Uri = null,
            probeUriFor = null,
        )
        var blockInvoked = false
        val result = ctx.withPfdInput(
            uri = android.net.FakeUriForQuietAnnalistTests("content://test/0"),
            pfd = null,
        ) { _, _, _ ->
            blockInvoked = true
            "should-not-reach"
        }
        assertNull("null-context branch must return null", result)
        assertEquals("block must not run when context is null", false, blockInvoked)
    }

    @Test
    fun borrow_branch_does_not_close_borrowed_pfd_structurally() {
        // I-SA-3 structural witness — borrow branch must not contain `.use {` and must
        // not call `pfd.close()` on the parameter. Covered also by item 5
        // (SingleAperturePfdCloseLockTest); duplicated here so this item is self-contained
        // against the close-ownership contract.
        val source = readExtractorContextSource()
        val newOverloadStart = source.indexOf("inline fun <R> ExtractorContext.withPfdInput(\n    uri: Uri,\n    pfd: ParcelFileDescriptor?,")
        assertTrue("new overload must exist", newOverloadStart > 0)
        val newOverloadBody = source.substring(
            newOverloadStart,
            minOf(source.length, newOverloadStart + 3000),
        )
        // Locate the borrow branch (the `if (pfd != null)` arm).
        val borrowStart = newOverloadBody.indexOf("if (pfd != null) {")
        val elseStart = newOverloadBody.indexOf("} else {", borrowStart)
        assertTrue("borrow branch must exist", borrowStart > 0)
        assertTrue("else (open-and-own) branch must exist", elseStart > borrowStart)
        val borrowBranch = newOverloadBody.substring(borrowStart, elseStart)
        assertTrue(
            "borrow branch must not wrap the borrowed pfd in `.use {`",
            !borrowBranch.contains(".use {"),
        )
        assertTrue(
            "borrow branch must not call pfd.close() (caller owns close)",
            !borrowBranch.contains("pfd.close()"),
        )
    }

    @Test
    fun borrow_branch_catches_only_file_not_found_and_security() {
        val source = readExtractorContextSource()
        val newOverloadStart = source.indexOf("inline fun <R> ExtractorContext.withPfdInput(\n    uri: Uri,\n    pfd: ParcelFileDescriptor?,")
        val newOverloadBody = source.substring(
            newOverloadStart,
            minOf(source.length, newOverloadStart + 3000),
        )
        val borrowStart = newOverloadBody.indexOf("if (pfd != null) {")
        val elseStart = newOverloadBody.indexOf("} else {", borrowStart)
        val borrowBranch = newOverloadBody.substring(borrowStart, elseStart)
        // Both catches MUST be present; CancellationException MUST NOT be caught.
        assertTrue(
            "borrow branch must catch FileNotFoundException",
            borrowBranch.contains("catch (_: java.io.FileNotFoundException)"),
        )
        assertTrue(
            "borrow branch must catch SecurityException",
            borrowBranch.contains("catch (_: SecurityException)"),
        )
        assertTrue(
            "borrow branch must NOT catch CancellationException (must propagate per I-SA-6)",
            !borrowBranch.contains("CancellationException"),
        )
    }

    private fun readExtractorContextSource(): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/data/extractors/ExtractorContext.kt"
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            // Normalize CRLF → LF so that all anchor and needle strings in this
            // test file can use '\n' literals regardless of the on-disk line-ending
            // convention (the production file is checked in with CRLF on Windows).
            for (f in candidates) if (f.exists()) return f.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        throw IllegalStateException("ExtractorContext.kt not found from CWD=$cwd")
    }
}
