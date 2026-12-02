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

package com.voxmachinaaudio.player.audio.dsd

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Pinned Doors §2.A items 2 + 5
 * (`memory/proposed/campaign_rite_of_the_pinned_doors.md`). Mirrors
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamRangeWitnessSourceGrepTest]'s
 * idiom: reading source is the only way to witness "does this construction
 * site carry its guard," where a behavioral test would need a live compressed-DSD
 * fixture at every site to exercise the same claim.
 *
 * **Ledger verified against live source 2026-09-02 — items 2 and 5 COINCIDE.**
 * The merge is not the Fabricator's own call: the cardinality amendment to
 * §2.B's "one per mechanism" rule was RATIFIED by the Senioris at gate close
 * (`memory/proposed/campaign_rite_of_the_pinned_doors.md` §2.A "Ledger
 * amendments" block — "Cardinality amendment to §B's 'one per mechanism'
 * RATIFIED here by the Senioris at gate close"), read per-mechanism-locus:
 * where two ledger items are one mechanism-locus, one class lawfully carries
 * both. Both the compressed-DSD
 * (DST) guard (`compressionType != "DSD"` -&gt; [com.voxmachinaaudio.player.engine.workflow.ProbeFailureReason.UnsupportedContainerVariant])
 * AND the DSD read-from-zero self-witness (the [DsdSelfWitnessRefusedException]
 * catch around [HttpDsdByteSource.openAndPosition]) live at the SAME three
 * production construction sites — there is no site that carries one without the
 * other. One pin class covers both claims rather than fabricating an artificial
 * split:
 * - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]'s
 *   DSD→PCM cold-start fallback arm (inside `createFloatSessionFromContext`).
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.buildDsdPrewarmPayload]'s
 *   PCM-fallback arm.
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.buildDsdStreamPayload].
 *
 * The guard textually PRECEDES the construction call at every site (refuse
 * typed, zero HTTP I/O, before any open) — this pin asserts ordering, not mere
 * co-presence.
 */
class CompressedDsdGuardAndSelfWitnessSourceGrepTest {

    private val guardRegex = Regex("""compressionType\.trimEnd\(\)\s*!=\s*"DSD"""")
    private val unsupportedVariantRegex = Regex("""ProbeFailureReason\.UnsupportedContainerVariant\(""")
    private val constructionRegex = Regex(
        """HttpDsdByteSource\.openAndPosition\(""",
    )
    private val selfWitnessCatchRegex = Regex("""catch\s*\(\s*e:\s*[\w.]*DsdSelfWitnessRefusedException""")

    /**
     * TA1 (what tested): Extracts [SessionCreationDispatcher.createFloatSessionFromContext]'s
     *   brace-balanced function body and asserts the compressed-DSD guard
     *   textually precedes an `HttpDsdByteSource.openAndPosition(` construction,
     *   and that a `DsdSelfWitnessRefusedException` catch surrounds it.
     *
     * TA2 (user-observable): A compressed-DSD (DST/WVDSD) file over HTTP on
     *   the DSD cold-start fallback path is refused with a typed message
     *   ("the native decoder requires a local file") rather than being fed to
     *   the raw-DSD decimator as if it were uncompressed — which would
     *   produce audible corruption, not silence or a clean error.
     *
     * TA3 (semantics): Preserves Rite of the Pinned Doors §2.A item 2's
     *   compressed-DSD guard and item 5's DSD read-from-zero self-witness,
     *   COINCIDENT at this site per this pin's own KDoc.
     */
    @Test
    fun `SessionCreationDispatcher's DSD cold-start fallback arm carries guard-before-construction and self-witness catch`() {
        val src = readSource("engine/session/SessionCreationDispatcher.kt")
        val body = functionBody(src, "private fun buildFloat(")
        assertCoincidentGuardAndSelfWitness(body, "SessionCreationDispatcher.buildFloat (DSD cold-start arm)")
    }

    /**
     * TA1 (what tested): Extracts [QueueEventBridge.buildDsdPrewarmPayload]'s
     *   brace-balanced function body and asserts the compressed-DSD guard
     *   textually precedes an `HttpDsdByteSource.openAndPosition(`
     *   construction, and that a `DsdSelfWitnessRefusedException` catch
     *   surrounds it.
     *
     * TA2 (user-observable): A compressed-DSD file over HTTP on the prewarm
     *   PCM-fallback path is refused with a typed message before the next
     *   track begins playing, rather than silently corrupting audio.
     *
     * TA3 (semantics): Preserves Rite of the Pinned Doors §2.A items 2 + 5,
     *   coincident at this site per this pin's own KDoc.
     */
    @Test
    fun `QueueEventBridge's buildDsdPrewarmPayload carries guard-before-construction and self-witness catch`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val body = functionBody(src, "private fun buildDsdPrewarmPayload(")
        assertCoincidentGuardAndSelfWitness(body, "QueueEventBridge.buildDsdPrewarmPayload")
    }

    /**
     * TA1 (what tested): Extracts [QueueEventBridge.buildDsdStreamPayload]'s
     *   brace-balanced function body and asserts the compressed-DSD guard
     *   textually precedes an `HttpDsdByteSource.openAndPosition(`
     *   construction, and that a `DsdSelfWitnessRefusedException` catch
     *   surrounds it.
     *
     * TA2 (user-observable): A compressed-DSD file over HTTP on the DSD
     *   stream-payload construction path (the most-traveled network-DSD
     *   lane) is refused with a typed message rather than silently
     *   corrupting audio.
     *
     * TA3 (semantics): Preserves Rite of the Pinned Doors §2.A items 2 + 5,
     *   coincident at this site per this pin's own KDoc.
     */
    @Test
    fun `QueueEventBridge's buildDsdStreamPayload carries guard-before-construction and self-witness catch`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val body = functionBody(src, "private fun buildDsdStreamPayload(")
        assertCoincidentGuardAndSelfWitness(body, "QueueEventBridge.buildDsdStreamPayload")
    }

    /**
     * TA1 (what tested): Sums `HttpDsdByteSource.openAndPosition(` regex
     *   matches across SessionCreationDispatcher.kt and QueueEventBridge.kt
     *   and asserts the total equals 3.
     *
     * TA2 (user-observable): If a new production construction site of the
     *   decimator byte source appears without a guard/self-witness pair,
     *   this pin's per-site tests above would not even be looking at it —
     *   this count keeps the per-site tests honest about how many sites
     *   exist to police.
     *
     * TA3 (semantics): Preserves the fixed count of DSD-decimator
     *   construction sites named by Rite of the Pinned Doors §2.A items 2 + 5.
     */
    @Test
    fun `there are exactly three production construction sites of HttpDsdByteSource openAndPosition`() {
        val files = listOf(
            "engine/session/SessionCreationDispatcher.kt",
            "engine/queue/QueueEventBridge.kt",
        )
        var total = 0
        for (rel in files) total += constructionRegex.findAll(readSource(rel)).count()
        assertTrue(
            "expected exactly 3 production construction sites of HttpDsdByteSource.openAndPosition " +
                "(the DSD cold-start arm, buildDsdPrewarmPayload's PCM-fallback arm, and " +
                "buildDsdStreamPayload) -- found $total. Update this pin's own KDoc and the " +
                "campaign ledger rather than leaving it stale.",
            total == 3,
        )
    }

    /**
     * TA1 (what tested): Recursively scans every `.kt` file under
     *   `app/src/main/java`, blanks comment-only lines, and asserts the
     *   repo-wide total of `HttpDsdByteSource.openAndPosition(` occurrences
     *   equals 3 — the same total the two-named-file test above verifies.
     *
     * TA2 (user-observable): If a THIRD file (outside SessionCreationDispatcher
     *   and QueueEventBridge) gains a decimator construction site without a
     *   guard/self-witness pair, this test fails the build before that site
     *   can ship un-inventoried, closing the gap the per-site tests above
     *   cannot see on their own.
     *
     * TA3 (semantics): Enforces the "fixed-file-list blind spot" cure (Rite
     *   of the Pinned Doors cure wave, finding W-3, Juris P1) for the
     *   compressed-DSD guard / self-witness pairing specifically.
     */
    @Test
    fun `whole-tree census - repo-wide HttpDsdByteSource openAndPosition construction sites match the named-file total`() {
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        var total = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            total += constructionRegex.findAll(stripCommentLines(file.readText())).count()
        }
        assertTrue(
            "expected exactly 3 production construction sites of HttpDsdByteSource.openAndPosition " +
                "repo-wide -- found $total. A new file gained (or an existing file lost) a " +
                "construction site; update this pin's own KDoc and named-file test rather than " +
                "leaving this census stale.",
            total == 3,
        )
    }

    /**
     * Blanks out lines whose trimmed text begins with `*` or `//` (KDoc body
     * lines and line comments), so a prose cross-reference to the pinned
     * signature inside a KDoc block cannot be mistaken for a production
     * construction site by the whole-tree census.
     */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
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

    private fun assertCoincidentGuardAndSelfWitness(body: String, siteLabel: String) {
        val guardMatch = guardRegex.find(body)
        assertTrue(
            "$siteLabel must carry the compressed-DSD (compressionType != \"DSD\") guard -- " +
                "Rite of the Pinned Doors item 2",
            guardMatch != null,
        )
        assertTrue(
            "$siteLabel's guard must refuse via ProbeFailureReason.UnsupportedContainerVariant",
            unsupportedVariantRegex.containsMatchIn(body),
        )
        val constructionMatch = constructionRegex.find(body)
        assertTrue(
            "$siteLabel must construct via HttpDsdByteSource.openAndPosition",
            constructionMatch != null,
        )
        assertTrue(
            "$siteLabel's guard must textually precede its HttpDsdByteSource.openAndPosition " +
                "construction (refuse typed, zero HTTP I/O, before any open)",
            guardMatch!!.range.first < constructionMatch!!.range.first,
        )
        assertTrue(
            "$siteLabel must catch DsdSelfWitnessRefusedException around its " +
                "HttpDsdByteSource.openAndPosition construction (Rite of the Pinned Doors item 5, " +
                "DSD read-from-zero self-witness)",
            selfWitnessCatchRegex.containsMatchIn(body),
        )
    }

    /** Extracts the brace-balanced body of the first function matching [signaturePrefix]. */
    private fun functionBody(src: String, signaturePrefix: String): String {
        val start = src.indexOf(signaturePrefix)
        require(start >= 0) { "function signature not found: $signaturePrefix" }
        val braceOpen = src.indexOf('{', start)
        require(braceOpen >= 0) { "no opening brace found after signature: $signaturePrefix" }
        var depth = 0
        var i = braceOpen
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(braceOpen, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException("unbalanced braces scanning function body: $signaturePrefix")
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
