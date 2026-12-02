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

package com.voxmachinaaudio.player.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G2 Gate A, R-G2-1 preventive header
 * wall.
 *
 * **Why source-structural (house idiom, precedent:
 * [com.voxmachinaaudio.player.network.enrollment.SubsonicEgressWallSourceGrepTest],
 * [VoxNetworkModuleRedactingLoggerSourceGrepTest]).** [RedactingHttpLogger]
 * prints no header material of any kind as of this pin's authorship — there
 * is nothing for a behavioral test to observe today. The obligation this
 * pin encodes is FUTURE-FACING: the day this file (or any file logging an
 * OkHttp [okhttp3.Headers] collection) gains header printing, that printing
 * MUST route every value through
 * [RedactingHttpLogger.Companion.redactHeaderValue] rather than reading
 * `request.headers[...]` / `response.headers[...]` / iterating a `Headers`
 * instance straight into a log call. A behavioral round-trip test cannot
 * catch a regression here — a naive `Log.d(tag, request.headers.toString())`
 * added later would pass every existing MockWebServer-backed test
 * identically to a properly-redacted version. Only reading the source (or
 * grepping it, as here) catches the omission at the moment it is written.
 */
class RedactingHttpLoggerSourceGrepTest {

    private fun readSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/network/RedactingHttpLogger.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }

    /**
     * Strips `/** ... */` KDoc/block comments and `// ...` line comments
     * before pattern-matching, so this pin scans EXECUTABLE code only —
     * the class's own KDoc necessarily discusses `request.headers`,
     * `response.headers`, and `Token="..."` in prose (as the things NOT to
     * do), which would otherwise false-positive this grep against its own
     * documentation.
     */
    private fun stripComments(src: String): String =
        src.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""//[^\n]*"""), "")

    @Test
    fun `RedactingHttpLogger does not read request or response headers directly in code`() {
        val code = stripComments(readSource())
        assertFalse(
            "RedactingHttpLogger.kt must never read request.headers directly in code -- any " +
                "header logging must route through redactHeaderValue (R-G2-1).",
            Regex("""request\s*\.\s*headers""").containsMatchIn(code),
        )
        assertFalse(
            "RedactingHttpLogger.kt must never read response.headers directly in code -- any " +
                "header logging must route through redactHeaderValue (R-G2-1).",
            Regex("""response\s*\.\s*headers""").containsMatchIn(code),
        )
    }

    @Test
    fun `redactHeaderValue helper exists and is the sole documented header-logging gateway`() {
        val code = stripComments(readSource())
        assertTrue(
            "RedactingHttpLogger must declare the redactHeaderValue gateway function.",
            code.contains("fun redactHeaderValue("),
        )
        assertTrue(
            "redactHeaderValue must key off the Authorization header name.",
            code.contains("AUTHORIZATION_HEADER_NAME"),
        )
    }

    @Test
    fun `redactHeaderValue's own implementation contains no Token sub-field regex extraction`() {
        val code = stripComments(readSource())
        assertFalse(
            "R-G2-1 forbids a sub-field Token=\"...\" regex extraction inside " +
                "RedactingHttpLogger.kt's CODE -- it is brittle against comma/quote content " +
                "in adjacent Client/Device header fields; redaction must be whole-value.",
            code.contains("Regex(") && code.contains("Token"),
        )
    }
}
