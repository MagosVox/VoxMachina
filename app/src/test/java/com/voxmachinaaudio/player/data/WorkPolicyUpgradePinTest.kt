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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pin of the periodic background works' enqueue policy and of the Discogs start-up ensure.
 *
 * WorkManager keeps a periodic work under its unique name together with the worker class name it was
 * enqueued with. Enqueued with [androidx.work.ExistingPeriodicWorkPolicy.UPDATE], an existing spec takes
 * the current worker class, so a spec stored under a class name that no longer exists is repaired on the
 * next enqueue; with `KEEP` it is left as it is and fails every period.
 *
 * LIMITS (declared): a text match over comment-stripped main sources. It shows that the six enqueue
 * sites say `UPDATE` and that Discogs is scheduled on the start-up path; it cannot show that WorkManager
 * repairs a stored spec (Robolectric does not open an upgraded work database).
 */
class WorkPolicyUpgradePinTest {

    /** Five of the six periodic works, by file relative to the main package root; the sixth is [backfillFile]. */
    private val enqueueFiles = listOf(
        "data/enrichment/discogs/DiscogsFetchWorker.kt",
        "data/enrichment/EnrichmentFetchWorker.kt",
        "data/enrichment/EnrichmentFingerprintWorker.kt",
        "data/enrichment/submission/ContributionWorker.kt",
        "data/rediscovery/schedule/workmanager/RediscoverySchedulerInitializer.kt",
    )
    private val backfillFile = "data/loudness/scan/BackfillWorkerInitializer.kt"

    private val enqueueCall = Regex("""\.enqueueUniquePeriodicWork\s*\(\s*([A-Za-z_][A-Za-z0-9_]*)\s*,\s*([^,]+?)\s*,""")
    private val updatePolicy = Regex("""^ExistingPeriodicWorkPolicy\s*\.\s*UPDATE$""")
    private val backfillDefault =
        Regex("""existingWorkPolicy\s*:\s*ExistingPeriodicWorkPolicy\s*=\s*ExistingPeriodicWorkPolicy\s*\.\s*UPDATE\b""")
    private val discogsSchedule = Regex("""DiscogsFetchWorker\s*\.\s*schedulePeriodic\s*\(""")

    /**
     * TA1 (what tested): reads the main sources with comments stripped. In each of the five worker files,
     *   every `.enqueueUniquePeriodicWork(name, policy, request)` call passes
     *   `ExistingPeriodicWorkPolicy.UPDATE`, and each file has at least one such call; in
     *   `BackfillWorkerInitializer.kt` the `existingWorkPolicy` parameter defaults to
     *   `ExistingPeriodicWorkPolicy.UPDATE` and is what its one enqueue passes.
     *
     * TA2 (user-observable): after the app is updated in place, the background lookups (AcoustID and
     *   Discogs enrichment, fingerprinting, AcoustID contribution), the daily rediscovery precompute and the
     *   loudness backfill go on running while the app is closed, instead of failing silently forever
     *   because their stored schedule names a worker class the new build no longer has.
     *
     * TA3 (semantics): each of the six periodic works re-registers its current worker class on each
     *   enqueue, so a stored spec is repaired on the next start.
     */
    @Test
    fun `the six periodic works enqueue with UPDATE`() {
        val root = findMainPackageRoot()
        for (rel in enqueueFiles) {
            val code = code(root, rel)
            val calls = enqueueCall.findAll(code).toList()
            assertTrue("$rel: no enqueueUniquePeriodicWork call found", calls.isNotEmpty())
            for (call in calls) {
                assertTrue(
                    "$rel: enqueueUniquePeriodicWork(${call.groupValues[1]}, ...) passes `${call.groupValues[2]}`, not ExistingPeriodicWorkPolicy.UPDATE",
                    updatePolicy.matches(call.groupValues[2]),
                )
            }
        }
        val backfill = code(root, backfillFile)
        assertTrue(
            "$backfillFile: the existingWorkPolicy parameter must default to ExistingPeriodicWorkPolicy.UPDATE",
            backfillDefault.containsMatchIn(backfill),
        )
        val backfillCalls = enqueueCall.findAll(backfill).map { it.groupValues[2] }.toList()
        assertEquals("$backfillFile: the enqueue passes the existingWorkPolicy parameter", listOf("existingWorkPolicy"), backfillCalls)
    }

    /**
     * TA1 (what tested): reads `MainActivity.kt` with comments stripped and finds the `LaunchedEffect(Unit)`
     *   blocks that call `DiscogsFetchWorker.schedulePeriodic(` (whitespace around the dot allowed); asserts
     *   at least one such call exists and that its innermost enclosing `if` condition reads
     *   `readDiscogsEgressConsentEnabledOnce`.
     *
     * TA2 (user-observable): a listener who has Discogs lookups on has them carried on while the app is
     *   closed after an in-place update, as the other background works are; a listener who has them off
     *   gets nothing scheduled.
     *
     * TA3 (semantics): the Discogs periodic work is ensured at every start, consent-gated, the same as the
     *   other five periodic works, so its stored spec is repaired by the UPDATE enqueue pinned above.
     */
    @Test
    fun `DiscogsFetchWorker schedulePeriodic is ensured at start-up, gated on Discogs consent`() {
        val main = code(findMainPackageRoot(), "MainActivity.kt")
        val effects = allBlocksAfter(main, "LaunchedEffect(Unit)")
        assertTrue("no LaunchedEffect(Unit) block found in MainActivity.kt", effects.isNotEmpty())
        val startupCalls = discogsSchedule.findAll(main).map { it.range.first }
            .filter { at -> effects.any { at in it } }
            .toList()
        assertTrue(
            "no DiscogsFetchWorker.schedulePeriodic call inside a MainActivity LaunchedEffect(Unit) block",
            startupCalls.isNotEmpty(),
        )
        assertTrue(
            "the start-up DiscogsFetchWorker.schedulePeriodic call must sit inside an `if` on readDiscogsEgressConsentEnabledOnce",
            startupCalls.any { at -> enclosingIfCondition(main, at)?.contains("readDiscogsEgressConsentEnabledOnce") == true },
        )
    }

    // -----------------------------------------------------------------------

    private fun code(root: File, rel: String): String {
        val file = File(root, rel)
        assertTrue("$rel not found under ${root.path}", file.isFile)
        return stripKotlinComments(file.readText())
    }

    /** Blanks line comments and block comments (KDoc included) in ONE left-to-right pass that consumes strings (raw triple-quoted included)
     *  and char literals whole, so a comment opener inside one opens nothing, and a line comment is never read for a block opener. */
    private fun stripKotlinComments(source: String): String =
        Regex("""\x22{3}[\s\S]*?\x22{3}|\x22[^\x22\\\n]*+(?:\\.[^\x22\\\n]*+)*+\x22|'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/""")
            .replace(source) { if (it.value.startsWith("/")) "" else it.value }

    /** Every brace-matched block opened by the first `{` after an occurrence of [anchor]; offsets into [code]. */
    private fun allBlocksAfter(code: String, anchor: String): List<IntRange> {
        val out = mutableListOf<IntRange>()
        var at = code.indexOf(anchor)
        while (at >= 0) {
            blockFrom(code, code.indexOf('{', at))?.let { out += it }
            at = code.indexOf(anchor, at + anchor.length)
        }
        return out
    }

    private fun blockFrom(code: String, open: Int): IntRange? {
        if (open < 0) return null
        var depth = 0
        for (i in open until code.length) {
            when (code[i]) {
                '{' -> depth++
                '}' -> if (--depth == 0) return open..i
            }
        }
        return null
    }

    /** The condition of the innermost `if (...) {` block that encloses [at], or null if that block is not an `if`. */
    private fun enclosingIfCondition(code: String, at: Int): String? {
        var depth = 0
        var i = at - 1
        while (i >= 0) {
            when (code[i]) {
                '}' -> depth++
                '{' -> if (depth == 0) break else depth--
            }
            i--
        }
        if (i < 0) return null
        var j = i - 1
        while (j >= 0 && code[j].isWhitespace()) j--
        if (j < 0 || code[j] != ')') return null
        var parens = 0
        var k = j
        while (k >= 0) {
            when (code[k]) {
                ')' -> parens++
                '(' -> if (--parens == 0) break
            }
            k--
        }
        if (k < 0) return null
        val head = code.substring(0, k).trimEnd()
        return if (head.endsWith("if")) code.substring(k + 1, j) else null
    }

    private fun findMainPackageRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.isDirectory) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("app/src/main/java/com/voxmachinaaudio/player not found")
    }
}
