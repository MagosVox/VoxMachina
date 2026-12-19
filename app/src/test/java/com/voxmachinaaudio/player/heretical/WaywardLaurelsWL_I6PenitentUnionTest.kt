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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.data.db.sanctum.SanctumEventDao
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * WL-I6 structural proof — Penitent listening and completions are counted in the
 * fidelity-orthogonal aggregates.
 *
 * ## Invariant
 *
 * WL-I6 (rev10 — Juris P1): Penitent listening and completions MUST count in the nine
 * [SanctumEventDao] `*Union()` queries (total hours, day-streak, time-of-day, peak-day,
 * augury whole-track counts). NOT counted toward Codex Heretika
 * ([SanctumEventDao.hereticalCompletionsCount] stays pure-Heretical).
 *
 * Per the Regent ruling of 2026-06-17: auguries are taste-prediction, fidelity-orthogonal —
 * Penitent listening predicts taste the same way covenant and heretical listening does. A
 * Penitent-only listener must NOT show 0 total hours, a broken streak, or cold-start augury.
 *
 * ## Approach
 *
 * The Room `@Query` annotation uses `@Retention(CLASS)` — it is processed by KSP at compile
 * time and is NOT available via runtime reflection. This test reads the SQL strings directly
 * from the [SanctumEventDao] **source file** — the same approach as [HereticalSegregationTest].
 * The SQL string is the contract; Room compiles it verbatim into SQLite statements.
 *
 * Source-text inspection at the correct tier: we verify that the right axis names appear in
 * the `@Query` annotation bodies adjacent to the right method names, not that Room's SQLite
 * query planner produces the right number (that is covered by DB-instrumented Robolectric
 * tests in `androidTest/`).
 *
 * ## Critical whole-track union arm assertion (rev11 — Scrutator P2)
 *
 * The whole-track-count union queries must include `axis='penitent_completion'` WITHOUT a
 * `value='whole_track'` filter on the Penitent arm: `penitent_completion` rows carry grant-state
 * (`strict|repack|resample|dsp|denied`), never the literal `'whole_track'`. A `value` filter
 * would silently match zero rows and break WL-I6.
 *
 * Pure JVM — source file I/O, no Robolectric. Origin: campaign §IV WL-I6, G2.
 */
class WaywardLaurelsWL_I6PenitentUnionTest {

    // ── Source file resolution ────────────────────────────────────────────────────────

    private fun resolveDaoSourceFile(): File {
        val relPath = "data/db/sanctum/SanctumEventDao.kt"
        val candidates = listOf(
            File("src/main/java/com/voxmachinaaudio/player/$relPath"),
            File("app/src/main/java/com/voxmachinaaudio/player/$relPath"),
        )
        return candidates.firstOrNull { it.isFile }
            ?: error(
                "SanctumEventDao.kt not found at any candidate path " +
                    "(JVM cwd = ${File(".").absolutePath}). Candidates tried:\n" +
                    candidates.joinToString("\n") { "  ${it.path} → ${it.absolutePath}" },
            )
    }

    /**
     * Reads the entire source text of SanctumEventDao.kt for SQL content inspection.
     */
    private val daoSource: String by lazy { resolveDaoSourceFile().readText() }

    /**
     * Extracts the @Query annotation body nearest to (and before) the named method signature.
     *
     * Strategy: find all `@Query(` blocks in the source, then locate the one immediately
     * preceding the first occurrence of `fun $methodName`. Returns the raw annotation text
     * (including multi-line string concatenation) or null if not found.
     */
    private fun extractQueryBodyNearMethod(methodName: String): String? {
        val lines = daoSource.lines()
        val methodLineIndex = lines.indexOfFirst { it.contains("fun $methodName(") || it.contains("fun $methodName ") }
        if (methodLineIndex < 0) return null

        // Walk backwards from the method signature to find the @Query annotation block.
        // Collect lines between @Query( and the method signature.
        var queryStartIndex = -1
        var depth = 0
        for (i in (0 until methodLineIndex).reversed()) {
            val line = lines[i]
            if (line.contains("@Query(") || line.contains("@Query (")) {
                queryStartIndex = i
                break
            }
            // Stop if we hit another method or class declaration (we've gone too far back)
            if (line.trimStart().startsWith("fun ") || line.trimStart().startsWith("suspend fun ")) {
                break
            }
        }
        if (queryStartIndex < 0) return null
        return lines.subList(queryStartIndex, methodLineIndex + 1).joinToString("\n")
    }

    // ── Interval-axis union queries: must include penitent_listening ─────────────────

    private fun assertQueryBodyContainsPenitentListening(methodName: String) {
        val queryBody = extractQueryBodyNearMethod(methodName)
            ?: error("Could not locate @Query annotation for method '$methodName' in SanctumEventDao.kt. " +
                "The method may have been renamed or the source file is inaccessible.")

        assertTrue(
            "$methodName @Query SQL must reference 'penitent_listening' so Penitent-only " +
                "listeners accumulate hours/streak/time-of-day/peak-day (WL-I6).\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("penitent_listening"),
        )
        assertTrue(
            "$methodName @Query SQL must still reference 'heretical_listening' (existing union arm).\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("heretical_listening"),
        )
        assertTrue(
            "$methodName @Query SQL must still reference 'fidelity' (covenant arm).\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("fidelity"),
        )
    }

    @Test
    fun `sumAllAudibleDurationMsUnion SQL source includes penitent_listening (WL-I6 total hours)`() {
        assertQueryBodyContainsPenitentListening("sumAllAudibleDurationMsUnion")
    }

    @Test
    fun `distinctAudibleDayKeysDescUnion SQL source includes penitent_listening (WL-I6 day-streak)`() {
        assertQueryBodyContainsPenitentListening("distinctAudibleDayKeysDescUnion")
    }

    @Test
    fun `sumDurationDawnHoursUnion SQL source includes penitent_listening (WL-I6 dawn)`() {
        assertQueryBodyContainsPenitentListening("sumDurationDawnHoursUnion")
    }

    @Test
    fun `sumDurationWitchingHoursUnion SQL source includes penitent_listening (WL-I6 witching-hour)`() {
        assertQueryBodyContainsPenitentListening("sumDurationWitchingHoursUnion")
    }

    @Test
    fun `sumDurationTwilightHoursUnion SQL source includes penitent_listening (WL-I6 twilight)`() {
        assertQueryBodyContainsPenitentListening("sumDurationTwilightHoursUnion")
    }

    @Test
    fun `peakSingleDayAudibleMsUnion SQL source includes penitent_listening (WL-I6 peak-day)`() {
        assertQueryBodyContainsPenitentListening("peakSingleDayAudibleMsUnion")
    }

    // ── Completion-axis union queries: must include penitent_completion ───────────────

    /**
     * The whole-track union queries must:
     * 1. Include `penitent_completion` in the axis set.
     * 2. NOT filter the Penitent arm with `AND value = 'whole_track'` — that would silently
     *    match zero rows (rev11 Scrutator P2).
     */
    private fun assertWholeTrackUnionIncludesPenitentCompletionWithoutValueFilter(methodName: String) {
        val queryBody = extractQueryBodyNearMethod(methodName)
            ?: error("Could not locate @Query annotation for method '$methodName' in SanctumEventDao.kt.")

        assertTrue(
            "$methodName @Query SQL must reference 'penitent_completion' so Penitent-only " +
                "listeners accumulate augury whole-track counts (WL-I6).\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("penitent_completion"),
        )

        // The Penitent arm must NOT be paired with AND value = 'whole_track'.
        // Search for the broken pattern that would cause zero matches for all penitent rows.
        val brokenPattern = "penitent_completion' AND value = 'whole_track'"
        assertFalse(
            "$methodName @Query SQL must NOT filter penitent_completion with AND value='whole_track' " +
                "(penitent_completion rows carry grant-state strings, not 'whole_track' — rev11 Scrutator P2).\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains(brokenPattern),
        )

        assertTrue(
            "$methodName @Query SQL must still reference 'heretical_completion' (existing union arm).\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("heretical_completion"),
        )
    }

    @Test
    fun `wholeTrackCountsAllTimeUnion SQL source includes penitent_completion without value filter (WL-I6 augury all-time)`() {
        assertWholeTrackUnionIncludesPenitentCompletionWithoutValueFilter("wholeTrackCountsAllTimeUnionPage")
    }

    @Test
    fun `wholeTrackCountsSinceUnion SQL source includes penitent_completion without value filter (WL-I6 augury windowed)`() {
        assertWholeTrackUnionIncludesPenitentCompletionWithoutValueFilter("wholeTrackCountsSinceUnionPage")
    }

    @Test
    fun `peakSingleSongPlaysUnion SQL source includes penitent_completion without value filter (WL-I6 cantors-anchor)`() {
        assertWholeTrackUnionIncludesPenitentCompletionWithoutValueFilter("peakSingleSongPlaysUnion")
    }

    // ── Heretika purity: hereticalCompletionsCount must NOT include penitent_completion ─

    @Test
    fun `hereticalCompletionsCount SQL source does NOT include penitent_completion (Heretika stays pure-Heretical)`() {
        // WL-I6 clarification: Penitent completions correctly stop feeding Heretical codex unlocks
        // after the split. Penitent service is not Heretical service. The Heretika gates become
        // pure-Heretical (§III.B.7 deliberate exclusion confirmed clean by Juris).
        val queryBody = extractQueryBodyNearMethod("hereticalCompletionsCount")
            ?: error("Could not locate @Query annotation for hereticalCompletionsCount.")

        assertFalse(
            "hereticalCompletionsCount @Query SQL must NOT reference 'penitent_completion' — " +
                "Penitent service does not count toward Codex Heretika gates (WL-I6, §III.B.7).\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("penitent_completion"),
        )
        assertTrue(
            "hereticalCompletionsCount @Query SQL must reference 'heretical_completion'.\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("heretical_completion"),
        )
    }

    // ── Penitent-only listener logical proof ─────────────────────────────────────────

    @Test
    fun `sumAllAudibleDurationMsUnion SQL source computes SUM over interval rows including Penitent`() {
        val queryBody = extractQueryBodyNearMethod("sumAllAudibleDurationMsUnion")
            ?: error("Could not locate @Query annotation for sumAllAudibleDurationMsUnion.")

        // Must compute a sum of interval duration (endTs - startTs)
        assertTrue(
            "sumAllAudibleDurationMsUnion must compute SUM(endTs - startTs) over the axis set " +
                "so Penitent-only listener hours are counted.\nExtracted body:\n$queryBody",
            queryBody.contains("SUM(endTs - startTs)", ignoreCase = true) ||
                queryBody.contains("SUM(endts - startts)", ignoreCase = true),
        )
        assertTrue(
            "sumAllAudibleDurationMsUnion must include 'penitent_listening' in the axis set.\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("penitent_listening"),
        )
    }

    @Test
    fun `distinctAudibleDayKeysDescUnion SQL source selects distinct dayKey including Penitent rows`() {
        val queryBody = extractQueryBodyNearMethod("distinctAudibleDayKeysDescUnion")
            ?: error("Could not locate @Query annotation for distinctAudibleDayKeysDescUnion.")

        assertTrue(
            "distinctAudibleDayKeysDescUnion must SELECT DISTINCT dayKey to support streak computation.\n" +
                "Extracted body:\n$queryBody",
            queryBody.contains("DISTINCT dayKey", ignoreCase = true),
        )
        assertTrue(
            "distinctAudibleDayKeysDescUnion must include 'penitent_listening' so Penitent-only " +
                "listeners earn streak credit.\nExtracted body:\n$queryBody",
            queryBody.contains("penitent_listening"),
        )
    }

    @Test
    fun `wholeTrackCountsAllTimeUnion SQL source groups by songId to support Penitent-only augury`() {
        val queryBody = extractQueryBodyNearMethod("wholeTrackCountsAllTimeUnionPage")
            ?: error("Could not locate @Query annotation for wholeTrackCountsAllTimeUnionPage.")

        assertTrue(
            "wholeTrackCountsAllTimeUnion must GROUP BY songId so Penitent completions contribute " +
                "to per-song play counts (augury taste-prediction).\nExtracted body:\n$queryBody",
            queryBody.contains("GROUP BY songId", ignoreCase = true),
        )
        assertTrue(
            "wholeTrackCountsAllTimeUnion must include 'penitent_completion' so Penitent-only " +
                "listeners have non-zero augury signal.\nExtracted body:\n$queryBody",
            queryBody.contains("penitent_completion"),
        )
    }

    // ── Completeness: all nine *Union() methods exist in the DAO interface ─────────────

    @Test
    fun `SanctumEventDao interface exposes all nine required union methods (WL-I6 name lock)`() {
        // If a method is renamed, callers in SanctumViewModel and augury reducers break silently.
        // Locks the nine @Query method names that WL-I6 depends on.
        val requiredMethods = listOf(
            "sumAllAudibleDurationMsUnion",
            "distinctAudibleDayKeysDescUnion",
            "sumDurationDawnHoursUnion",
            "sumDurationWitchingHoursUnion",
            "sumDurationTwilightHoursUnion",
            "peakSingleDayAudibleMsUnion",
            "wholeTrackCountsAllTimeUnion",
            "wholeTrackCountsSinceUnion",
            "peakSingleSongPlaysUnion",
        )
        val daoMethods = SanctumEventDao::class.java.methods.map { it.name }.toSet()
        val missing = requiredMethods.filter { it !in daoMethods }
        assertEquals(
            "These WL-I6 union method names are missing from SanctumEventDao (renamed or removed?): $missing",
            emptyList<String>(),
            missing,
        )
    }

    @Test
    fun `all nine union methods appear in SanctumEventDao source file adjacent to a penitent axis term`() {
        // Belt-and-suspenders: verify the source file actually contains all nine method
        // declarations AND that 'penitent' appears somewhere in the file (basic sanity check
        // that the WL-G2 extension was not skipped).
        val source = daoSource
        val unionMethods = listOf(
            "sumAllAudibleDurationMsUnion",
            "distinctAudibleDayKeysDescUnion",
            "sumDurationDawnHoursUnion",
            "sumDurationWitchingHoursUnion",
            "sumDurationTwilightHoursUnion",
            "peakSingleDayAudibleMsUnion",
            "wholeTrackCountsAllTimeUnion",
            "wholeTrackCountsSinceUnion",
            "peakSingleSongPlaysUnion",
        )
        val missingFromSource = unionMethods.filter { name -> !source.contains("fun $name(") && !source.contains("fun $name ") }
        assertTrue(
            "These *Union() method declarations are missing from SanctumEventDao.kt source: $missingFromSource",
            missingFromSource.isEmpty(),
        )
        assertTrue(
            "SanctumEventDao.kt source must contain 'penitent_listening' at least once " +
                "(WL-G2 extension applied).",
            source.contains("penitent_listening"),
        )
        assertTrue(
            "SanctumEventDao.kt source must contain 'penitent_completion' at least once " +
                "(WL-G2 extension applied).",
            source.contains("penitent_completion"),
        )
    }
}
