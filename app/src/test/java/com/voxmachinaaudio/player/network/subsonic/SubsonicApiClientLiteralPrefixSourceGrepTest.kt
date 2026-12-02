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

package com.voxmachinaaudio.player.network.subsonic

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G1 Gate B, the crusade "G1 BINDING
 * OBLIGATION" (G0 Scrutator re-verify P1,
 * `memory/proposed/crusade_of_the_native_tongues.md` ~line 366): every
 * native lane client MUST build request URLs by LITERAL-STRING-PREFIXING
 * the stored canonical `hostAuthority` — NEVER reconstructing scheme+host+
 * port from decomposed fields.
 *
 * **Why source-structural (house idiom, precedent:
 * [com.voxmachinaaudio.player.network.credential.CredentialProviderDecorateUrlGrepTest]):**
 * a behavioral test cannot witness this obligation — a decomposed-
 * reconstruction that happens to render byte-identically for the common
 * case would still pass any behavioral assertion, then silently diverge
 * only on the bare-host-vs-explicit-port edge case the obligation names
 * (`https://nas.local` stored, an SDK rendering `https://nas.local:443/...`
 * requested). Reading the source is the only test that goes RED against
 * that regression.
 *
 * This also pins two adjacent claims from the task deliverable: URL
 * builders stay credential-free (no auth-carrying param name appears inside
 * their bodies), and [SubsonicApiClient] never imports a persistence (`data
 * /db`) type — the "no dossier write on plain requests" claim is
 * structurally true because this class has no dossier dependency at all
 * ([SubsonicAuthNegotiator] is the sole dossier writer, via a narrow
 * callback port, per its own KDoc).
 */
class SubsonicApiClientLiteralPrefixSourceGrepTest {

    @Test
    fun `SubsonicApiClient never calls HttpUrl scheme-host-port reconstruction methods`() {
        val src = readSource("SubsonicApiClient.kt")
        assertFalse("must not decompose/reconstruct scheme", Regex("""\.scheme\(""").containsMatchIn(src))
        assertFalse("must not decompose/reconstruct host", Regex("""\.host\(""").containsMatchIn(src))
        assertFalse("must not decompose/reconstruct port", Regex("""\.port\(""").containsMatchIn(src))
    }

    @Test
    fun `every rest endpoint URL is literal-string-prefixed by hostAuthority`() {
        val src = readSource("SubsonicApiClient.kt")
        val restOccurrences = Regex("""/rest/""").findAll(src).count()
        val prefixedOccurrences = Regex("""\$\{?hostAuthority\}?/rest/""").findAll(src).count()
        assertTrue(
            "every \"/rest/\" URL segment must be literal-string-prefixed by hostAuthority " +
                "(found $restOccurrences occurrences of \"/rest/\", only $prefixedOccurrences literal-prefixed)",
            restOccurrences > 0 && restOccurrences == prefixedOccurrences,
        )
    }

    @Test
    fun `SubsonicApiClient never imports a persistence (data db) type`() {
        val src = readSource("SubsonicApiClient.kt")
        assertFalse(
            "SubsonicApiClient must stay persistence-free -- only SubsonicAuthNegotiator's " +
                "narrow onNegotiated callback port may cross into dossier-write territory",
            Regex("""import com\.voxmachinaaudio\.player\.data\.db""").containsMatchIn(src),
        )
    }

    @Test
    fun `SubsonicAuthNegotiator never imports a persistence (data db) type either`() {
        val src = readSource("SubsonicAuthNegotiator.kt")
        assertFalse(
            "SubsonicAuthNegotiator persists via the onNegotiated callback port, not a direct DAO import",
            Regex("""import com\.voxmachinaaudio\.player\.data\.db""").containsMatchIn(src),
        )
    }

    @Test
    fun `buildStreamUrl body is credential-free`() {
        assertBuilderCredentialFree("buildStreamUrl")
    }

    @Test
    fun `buildDownloadUrl body is credential-free`() {
        assertBuilderCredentialFree("buildDownloadUrl")
    }

    @Test
    fun `buildCoverArtUrl body is credential-free`() {
        assertBuilderCredentialFree("buildCoverArtUrl")
    }

    private fun assertBuilderCredentialFree(functionName: String) {
        val src = readSource("SubsonicApiClient.kt")
        val body = extractFunctionBody(src, functionName)
        listOf("\"u\"", "\"t\"", "\"s\"", "\"p\"", "\"apiKey\"", "SubsonicCredentialProvider", "decorateUrl", "authQueryParams").forEach { token ->
            assertFalse(
                "$functionName must stay credential-free -- found forbidden token: $token\n$body",
                body.contains(token),
            )
        }
    }

    /**
     * Extraction of one function's body, starting at `fun <functionName>(`.
     * Handles both shapes this file's builders use: a block body (brace-
     * balanced, like [SubsonicApiClient.buildCoverArtUrl]) and a single-line
     * expression body (`fun f(...): T = expr`, like
     * [SubsonicApiClient.buildStreamUrl]/[SubsonicApiClient.buildDownloadUrl]
     * — captured through end-of-line, since this codebase's expression-body
     * builders are single-line by construction).
     */
    private fun extractFunctionBody(src: String, functionName: String): String {
        val startIdx = src.indexOf("fun $functionName(")
        check(startIdx >= 0) { "function $functionName not found in source" }

        val parenStart = src.indexOf('(', startIdx)
        var parenDepth = 0
        var i = parenStart
        while (i < src.length) {
            when (src[i]) {
                '(' -> parenDepth++
                ')' -> {
                    parenDepth--
                    if (parenDepth == 0) {
                        i++
                        break
                    }
                }
            }
            i++
        }

        var j = i
        while (j < src.length && src[j] != '=' && src[j] != '{') j++
        check(j < src.length) { "could not find '=' or '{' after $functionName's signature" }

        return if (src[j] == '{') {
            var braceDepth = 0
            var k = j
            while (k < src.length) {
                when (src[k]) {
                    '{' -> braceDepth++
                    '}' -> {
                        braceDepth--
                        if (braceDepth == 0) return src.substring(startIdx, k + 1)
                    }
                }
                k++
            }
            throw IllegalStateException("unbalanced braces while extracting $functionName")
        } else {
            val lineEnd = src.indexOf('\n', j).let { if (it == -1) src.length else it }
            src.substring(startIdx, lineEnd)
        }
    }

    private fun readSource(fileName: String): String =
        File(findMainRoot(), "network/subsonic/$fileName").readText()

    private fun findMainRoot(): File {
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
        throw IllegalStateException("main source root not found")
    }
}
