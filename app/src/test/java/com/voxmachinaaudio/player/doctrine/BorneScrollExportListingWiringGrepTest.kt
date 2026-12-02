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

package com.voxmachinaaudio.player.doctrine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level pin on the Rite of the Borne Scroll's D-LEG-4 wiring: `PlaybackViewModel.exportPlaylists` hands
 * `PlaylistTransfer.export` its folder lister. Every pure transfer suite injects its own lister, so a production
 * regression to `{ emptyList() }`, `{ null }` or a different resolver passes them all; only the facade test's
 * `FOLDER_LOST` assertion sees the first, and nothing but this structural grep (the house substitute for a seam
 * no JVM test can reach, as [BorneScrollG2WiringGrepTest]) sees the second and third at the source.
 * [stripComments] and [callBlock] mirror the string- and comment-aware scanners of
 * [BorneScrollGhostWarningWiringGrepTest] (private there, so copied here; each keeps its own self-test below).
 * Attestation charter: `Doctrine/test_attestation_charter.md`.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §10 D-LEG-4.
 */
class BorneScrollExportListingWiringGrepTest {

    private val projectRoot: File by lazy { File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".") }
    private val pkg = "app/src/main/java/com/voxmachinaaudio/player"

    private fun source(relative: String): String =
        File(projectRoot, "$pkg/$relative").readText().replace("\r\n", "\n")

    /**
     * [source] with every `//` and block comment removed (a line comment keeps its newline). Strings (including
     * `"""`) and char literals are copied through whole, so a `//` inside a string is not taken for a comment.
     * Mirrors [BorneScrollGhostWarningWiringGrepTest]'s `stripComments`, including its quote limitation.
     */
    private fun stripComments(source: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    out.append(source, i, end)
                    i = end
                }
                c == '"' || c == '\'' -> {
                    val begin = i
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i = minOf(i + 1, source.length)
                    out.append(source, begin, i)
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /**
     * The text of the first CALL (not a `fun` declaration) of [needle], through its balanced closing parenthesis.
     * Parentheses inside string literals (including `"""`), char literals and comments are skipped. Mirrors
     * [BorneScrollGhostWarningWiringGrepTest]'s `callBlock`, including its quote limitation.
     */
    private fun callBlock(source: String, needle: String): String {
        var start = source.indexOf(needle)
        while (start >= 0 && source.substring(0, start).endsWith("fun ")) start = source.indexOf(needle, start + 1)
        assertTrue("$needle must be called", start >= 0)
        var i = source.indexOf('(', start)
        var depth = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> i = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                c == '"' || c == '\'' -> {
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i++
                }
                c == '(' -> { depth++; i++ }
                c == ')' -> { depth--; if (depth == 0) return source.substring(start, i + 1); i++ }
                else -> i++
            }
        }
        error("$needle has no closing parenthesis")
    }

    /**
     * What is wrong with the `export(...)` call inside [functionSource] (the text of `exportPlaylists`), as one line
     * per violation; empty when sound. Comments are stripped first, so text in a comment is neither evidence for
     * nor against the wiring. Sound means: exactly one `.export(` call in the function (a second call would be
     * unchecked beside the first); exactly one `documents = SafDocumentWritePort(<id>)`; exactly one
     * `listChildren = { [<p> ->] SafChildLister.list(<id>, <p or it>) }` whose whole body is that call (so no
     * `emptyList()`, `null`, elvis fallback or wrapper can stand beside it); and the two `<id>`s are the same.
     */
    private fun exportWiringViolations(functionSource: String): List<String> {
        val stripped = stripComments(functionSource)
        val call = callBlock(stripped, ".export(")
        val out = mutableListOf<String>()
        val exportCalls = Regex(Regex.escape(".export(")).findAll(stripped).count()
        if (exportCalls != 1) out += "expected exactly one `.export(` call in exportPlaylists, found $exportCalls"
        val writers = Regex("""\bdocuments\s*=\s*SafDocumentWritePort\(\s*(\w+)\s*\)""").findAll(call).toList()
        if (writers.size != 1) out += "expected exactly one `documents = SafDocumentWritePort(<id>)`, found ${writers.size}"
        val listers = Regex("""\blistChildren\s*=\s*\{([^{}]*)\}""").findAll(call).toList()
        if (listers.size != 1) {
            out += "expected exactly one `listChildren = { ... }` lambda, found ${listers.size}"
            return out
        }
        val body = listers.single().groupValues[1]
        val shape = Regex("""^\s*(?:(\w+)\s*->)?\s*SafChildLister\.list\(\s*(\w+)\s*,\s*(\w+)\s*\)\s*$""").find(body)
        if (shape == null) {
            out += "the listChildren lambda body must be exactly `SafChildLister.list(<id>, <folder>)`, found `${body.trim()}`"
            return out
        }
        val (param, resolverId, folderId) = shape.destructured
        if (folderId != param.ifEmpty { "it" }) out += "the lister must be handed the folder the transfer passes, not `$folderId`"
        val writerId = writers.singleOrNull()?.groupValues?.get(1)
        if (writerId != null && writerId != resolverId) {
            out += "the lister's resolver `$resolverId` is not the write port's `$writerId`"
        }
        return out
    }

    /**
     * TA1: Runs [stripComments] over a synthetic snippet whose string literal holds `//` and whose line then carries
     *   a real call, plus a block comment and a trailing line comment, and compares the result.
     * TA2: A pin that strips from the first `//` it meets hides whatever follows on that line, so a wrong lister
     *   installed beside a string would pass unseen, and the listener meets an export that fails on every retry.
     * TA3: Preserves `attestation.TA1` for the wiring pin below: its TA1 says it reads the call's code, which holds
     *   only if comments, and only comments, are removed.
     */
    @Test
    fun `stripComments removes comments but keeps a slash pair inside a string`() {
        val src = "a = \"//\".f() /* gone */ b // tail\nc"
        assertEquals("a = \"//\".f()  b \nc", stripComments(src))
    }

    /**
     * TA1: Runs [callBlock] over a synthetic call whose body hides parentheses in a string, a `//` comment, a block
     *   comment, a `"""` string, a char literal and an escaped quote, and compares the extracted text.
     * TA2: A pin that miscounts parentheses reads the wrong stretch of the export call and passes on a broken
     *   wiring (or fails on a sound one), so the listener meets the export defect the pin exists to prevent.
     * TA3: Preserves `attestation.TA1` for the wiring pin below: its TA1 describes an assertion over the real
     *   `export(...)` call, which holds only if this scanner extracts that call correctly.
     */
    @Test
    fun `callBlock ignores parentheses in strings, comments and char literals`() {
        val call = listOf(
            "Target(",
            " a = \"(!)\", // (",
            " /* ) */ b = \"\"\"( \"\"\", c = '(', d = f(1)",
            " e = \"a\\\"(b\", f = '\\''",
            ")",
        ).joinToString("\n")
        val src = "fun x() { $call ; other() }"
        assertEquals(call, callBlock(src, "Target("))
    }

    private fun exportFunction(lister: String, afterLister: String = ""): String = """
        fun exportPlaylists(treeUri: Uri, ids: List<String>) {
            launchTransfer(TransferKind.EXPORT, 1) {
                val resolver = ctx.contentResolver
                val outcome = PlaylistTransfer { dao.rows() }.export(
                    documents = SafDocumentWritePort(resolver),
                    $lister,$afterLister
                    parentDocumentUri = parent,
                )
            }
        }
    """.trimIndent()

    private val soundLister = "listChildren = { folder -> SafChildLister.list(resolver, folder) }"

    /**
     * TA1: Feeds the pin's checker synthetic `exportPlaylists` sources: the sound wiring (expects no violation), and
     *   the mutants `{ emptyList() }`, `{ null }`, an elvis fallback `?: emptyList()`, a different resolver
     *   (`appContext!!.contentResolver`, and a differently named local), the folder argument swapped for another
     *   name, a wrong lambda with the correct call text placed in a line comment and in a block comment beside it, and
     *   a second `.export(` call (miswired) added after the sound one; also a commented-out second call beside the
     *   sound one, which must NOT count.
     * TA2: The checker turns red on every way a future edit could quietly give the export a lister that reports an
     *   unread folder as empty, or lists a different folder grant than the one the files are written through, or hides
     *   a second, unchecked export beside the checked one, so the listener never meets an export that fails "not
     *   written" on every retry; and it stays quiet on the sound wiring.
     * TA3: Preserves D-LEG-4 / I8 (an unread folder is `FOLDER_LOST`, never a confirmed-empty one; one resolver for
     *   listing and writing) and `attestation.TA1` (the pin below is only as good as this checker).
     */
    @Test
    fun `the checker passes the sound wiring and fails every miswiring including one hidden behind a comment`() {
        assertEquals(emptyList<String>(), exportWiringViolations(exportFunction(soundLister)))
        assertEquals(
            "an implicit `it` is the same wiring",
            emptyList<String>(),
            exportWiringViolations(exportFunction("listChildren = { SafChildLister.list(resolver, it) }")),
        )
        val secondCall = "\n    val again = PlaylistTransfer { dao.rows() }.export(documents = port, listChildren = { null })\n"
        assertEquals(
            "a commented-out second call is not a call",
            emptyList<String>(),
            exportWiringViolations(exportFunction(soundLister).replace("\n}", "\n    // ${secondCall.trim()}\n}")),
        )
        assertTrue(
            "a second `.export(` call is flagged even though the first is sound",
            exportWiringViolations(exportFunction(soundLister).replace("\n}", "$secondCall}")).any { "exactly one `.export(`" in it },
        )
        val mutants = mapOf(
            "emptyList" to "listChildren = { emptyList() }",
            "null" to "listChildren = { null }",
            "elvis" to "listChildren = { folder -> SafChildLister.list(resolver, folder) ?: emptyList() }",
            "resolver swap" to "listChildren = { folder -> SafChildLister.list(appContext!!.contentResolver, folder) }",
            "other local" to "listChildren = { folder -> SafChildLister.list(otherResolver, folder) }",
            "wrong folder" to "listChildren = { folder -> SafChildLister.list(resolver, parent) }",
            "line comment" to "listChildren = { emptyList() }, // $soundLister",
            "block comment" to "listChildren = { null } /* $soundLister */",
            "comment before" to "/* $soundLister */ listChildren = { null }",
        )
        mutants.forEach { (name, lister) ->
            assertTrue("mutant `$name` must be caught", exportWiringViolations(exportFunction(lister)).isNotEmpty())
        }
        assertTrue(
            "the lister may not be omitted behind a comment",
            exportWiringViolations(exportFunction("// $soundLister")).isNotEmpty(),
        )
    }

    /**
     * TA1: Reads `PlaybackViewModel.kt`, takes the text of `exportPlaylists`, and runs the checker over its
     *   `PlaylistTransfer.export(...)` call: `listChildren` is exactly `SafChildLister.list(<resolver>, <folder>)`
     *   with no `emptyList()`, `null` or wrapper, and `<resolver>` is the identifier passed to `SafDocumentWritePort(`.
     * TA2: Choosing a folder and exporting lists that folder through the Engine's own lister, over the same grant the
     *   files are written through, so an existing file of the same name (in any capitals) is seen and the new file
     *   takes the next number; a regression to an empty or absent listing would put the listener back on an export
     *   that fails "not written" on every retry, with only another folder as an escape.
     * TA3: Preserves D-LEG-4 / I8 ("no existing file is overwritten; the free name is chosen by the Engine") at the
     *   one production wiring no JVM transfer suite reaches, and the Magos Reductor anti-sprawl axis
     *   (`Doctrine/enginseer_compact_iii.md`, the standing Veritas seat under Law XVII): the same lister the
     *   enrichment write-back and the sidecar leg use, not a copy.
     */
    @Test
    fun `exportPlaylists lists the folder through SafChildLister over the write port's own resolver`() {
        val vm = source("ui/viewmodel/PlaybackViewModel.kt")
        val signature = "    fun exportPlaylists("
        val start = vm.indexOf(signature)
        assertTrue("exportPlaylists must exist", start >= 0)
        assertEquals("exactly one declaration", start, vm.lastIndexOf(signature))
        val end = vm.indexOf("\n    }\n", start)
        assertTrue("exportPlaylists must end", end > start)
        val violations = exportWiringViolations(vm.substring(start, end))
        assertEquals("the export's folder lister is miswired:\n" + violations.joinToString("\n"), emptyList<String>(), violations)
    }
}
