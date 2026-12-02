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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Single Aperture — G1 §5 item 5.
 *
 * Witnesses I-SA-3 (borrow-not-own PFD lifecycle) lexically. The borrow branch of
 * the new `withPfdInput(uri, pfd, block)` overload at [ExtractorContext.kt] must NOT
 * contain `.use {` over the borrowed PFD and must NOT call `pfd.close()` on the
 * parameter. The caller owns close (Part A's try/finally in [MediaAnnalist.buildEntity]).
 */
class SingleAperturePfdCloseLockTest {

    @Test
    fun borrow_branch_does_not_use_or_close_borrowed_pfd() {
        val source = readExtractorContextSource()
        val newOverloadStart = source.indexOf(
            "inline fun <R> ExtractorContext.withPfdInput(\n    uri: Uri,\n    pfd: ParcelFileDescriptor?,"
        )
        assertTrue("new overload must exist", newOverloadStart > 0)
        val body = source.substring(
            newOverloadStart,
            minOf(source.length, newOverloadStart + 3000),
        )
        val borrowStart = body.indexOf("if (pfd != null) {")
        val elseStart = body.indexOf("} else {", borrowStart)
        assertTrue("borrow branch must exist", borrowStart > 0)
        assertTrue("open-and-own branch must exist", elseStart > borrowStart)
        val borrowBranch = body.substring(borrowStart, elseStart)
        assertFalse(
            "borrow branch must not wrap the borrowed pfd in `.use {` (I-SA-3)",
            borrowBranch.contains(".use {"),
        )
        assertFalse(
            "borrow branch must not call pfd.close() (caller owns close — I-SA-3)",
            borrowBranch.contains("pfd.close()"),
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
