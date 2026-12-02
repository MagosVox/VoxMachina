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

package com.voxmachinaaudio.player.data.db

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * P2-5 witness — case-insensitive MIME matching in [SongDao.countDsd] and
 * [SongDao.countLossless].
 *
 * ## Problem
 * The SQL `IN(...)` predicates in `countDsd` / `countLossless` used a bare
 * `mimeType IN ('audio/dsf', ...)` — case-sensitive in SQLite string comparisons.
 * A SAF-imported `.dsf` row persisted with an OEM MIME of `Audio/DSF` or `AUDIO/DSF`
 * would not match the IN set, causing Sanctum DSD / lossless ratio undercounts.
 *
 * The Kotlin `isDsd` derivation uses `mimeType?.lowercase() in DSD_MIME_TYPES`, so
 * mixed-case rows are counted correctly at the domain layer but not by the SQL counter.
 *
 * ## Fix
 * `LOWER(mimeType) IN (...)` on both the `countDsd` and `countLossless` DSD-MIME arms.
 * `LIKE` predicates in `countLossless` are already case-insensitive for ASCII in SQLite.
 *
 * ## Testing approach
 * Room's `@Query` annotations are not executable in pure-JVM tests.
 * This test mirrors the predicate logic as pure-Kotlin functions (matching the precedent
 * from [SongDaoTagEnrichmentPredicateTest]) and validates the decision table.
 * A source-grep witness verifies `LOWER(mimeType)` is present in the SongDao source.
 *
 * ## TA1
 * Mixed-case DSD MIMEs (`Audio/DSF`, `AUDIO/DFF`, `Audio/X-DSD`) are counted by the
 * mirrored `countDsd` predicate with the LOWER fix applied.
 *
 * ## TA2
 * Lowercase canonical MIMEs continue to be counted (no regression).
 *
 * ## TA3
 * compressionType arms (`WVDSD`, `DST`, `DSD`) are unaffected by the MIME fix.
 *
 * ## TA4
 * Non-DSD rows are not counted.
 *
 * ## TA5
 * Source-grep: `LOWER(mimeType)` appears in the `countDsd` and `countLossless` SQL in
 * `SongDao.kt`.
 */
class SongDaoCountDsdPredicateTest {

    // ── Mirror of the fixed countDsd SQL predicate ────────────────────────────

    private val dsdMimesLower = setOf(
        "audio/dsf", "application/dsf", "audio/x-dsf",
        "audio/dff", "application/dff", "audio/x-dff",
        "audio/dsd", "audio/x-dsd",
    )
    private val dsdCompressionTypes = setOf("WVDSD", "DST", "DSD")

    /** SQLite TRIM() for the compressionType arms — trims ASCII whitespace. */
    private fun sqliteTrim(s: String?): String? = s?.trim()

    /**
     * Mirrors the fixed `countDsd` WHERE clause:
     * `LOWER(mimeType) IN (...) OR compressionType = 'WVDSD' OR TRIM(compressionType) IN ('DST','DSD')`
     */
    private fun isDsdRow(mimeType: String?, compressionType: String?): Boolean =
        mimeType?.lowercase() in dsdMimesLower ||
        compressionType == "WVDSD" ||
        sqliteTrim(compressionType) == "DST" ||
        sqliteTrim(compressionType) == "DSD"

    // ── TA1: mixed-case OEM MIMEs are now counted ─────────────────────────────

    @Test
    fun `TA1a Audio slash DSF capitalised is counted as DSD`() {
        assertTrue(
            "P2-5: 'Audio/DSF' (OEM capitalised) must match LOWER(mimeType) IN (...)",
            isDsdRow("Audio/DSF", null),
        )
    }

    @Test
    fun `TA1b AUDIO slash DFF all-caps is counted as DSD`() {
        assertTrue(
            "P2-5: 'AUDIO/DFF' must match after LOWER()",
            isDsdRow("AUDIO/DFF", null),
        )
    }

    @Test
    fun `TA1c Audio slash X-DSD is counted as DSD`() {
        assertTrue(
            "P2-5: 'Audio/X-DSD' must match after LOWER()",
            isDsdRow("Audio/X-DSD", null),
        )
    }

    @Test
    fun `TA1d Application slash DSF capitalised is counted as DSD`() {
        assertTrue(
            "P2-5: 'Application/DSF' must match after LOWER()",
            isDsdRow("Application/DSF", null),
        )
    }

    // ── TA2: lowercase canonical DSD MIMEs still counted ──────────────────────

    @Test
    fun `TA2a audio slash dsf lowercase is counted`() {
        assertTrue(
            "P2-5: 'audio/dsf' canonical must still match — no regression",
            isDsdRow("audio/dsf", null),
        )
    }

    @Test
    fun `TA2b audio slash dff lowercase is counted`() {
        assertTrue(
            "P2-5: 'audio/dff' canonical must match",
            isDsdRow("audio/dff", null),
        )
    }

    @Test
    fun `TA2c audio slash x-dsf lowercase is counted`() {
        assertTrue(
            "P2-5: 'audio/x-dsf' canonical must match",
            isDsdRow("audio/x-dsf", null),
        )
    }

    @Test
    fun `TA2d audio slash dsd lowercase is counted`() {
        assertTrue(
            "P2-5: 'audio/dsd' canonical must match",
            isDsdRow("audio/dsd", null),
        )
    }

    // ── TA3: compressionType arms unaffected by MIME fix ──────────────────────

    @Test
    fun `TA3a WVDSD compressionType with non-DSD MIME is counted`() {
        assertTrue(
            "P2-5: WavPack-DSD row (compressionType=WVDSD, mimeType=audio/x-wavpack) must be counted",
            isDsdRow("audio/x-wavpack", "WVDSD"),
        )
    }

    @Test
    fun `TA3b DST compressionType with padded whitespace is counted`() {
        assertTrue(
            "P2-5: 'DST ' (with trailing space) must match via TRIM(compressionType)='DST'",
            isDsdRow("audio/dff", "DST "),
        )
    }

    @Test
    fun `TA3c DSD compressionType with padded whitespace is counted`() {
        assertTrue(
            "P2-5: 'DSD ' (with trailing space) must match via TRIM(compressionType)='DSD'",
            isDsdRow("audio/dff", "DSD "),
        )
    }

    // ── TA4: non-DSD rows are not counted ────────────────────────────────────

    @Test
    fun `TA4a audio slash flac is not counted as DSD`() {
        assertFalse(
            "P2-5: 'audio/flac' must NOT match the DSD predicate",
            isDsdRow("audio/flac", null),
        )
    }

    @Test
    fun `TA4b audio slash x-wavpack without WVDSD compressionType is not counted`() {
        assertFalse(
            "P2-5: WavPack PCM row (no compressionType) must NOT be counted as DSD",
            isDsdRow("audio/x-wavpack", null),
        )
    }

    @Test
    fun `TA4c null mimeType and null compressionType is not counted`() {
        assertFalse(
            "P2-5: row with null MIME and null compressionType must NOT be counted as DSD",
            isDsdRow(null, null),
        )
    }

    // ── TA5: source-grep — LOWER(mimeType) present in SongDao ────────────────

    @Test
    fun `TA5 countDsd SQL uses LOWER mimeType`() {
        val source = loadSongDaoSource()
        assertTrue(
            "P2-5: SongDao.kt must contain 'LOWER(mimeType) IN' inside countDsd SQL.",
            source.contains("LOWER(mimeType) IN"),
        )
    }

    @Test
    fun `TA5b countLossless folds the grouped census through codecClassOf, no SQL MIME list`() {
        val source = loadSongDaoSource()
        // Rite of the Kept Witness — G1: countLossless is no longer a SQL MIME list (P2-5's
        // LOWER() cure lived there); it reads one grouped query and classifies each group
        // through the same derivation the toSong mappers use, so its DSD arm is the one in
        // codecClassOf and casing is normalized there. countDsd keeps its SQL (and P2-5's
        // LOWER), asserted by TA5 above.
        val countLosslessBlock = source.substringAfter("suspend fun countLossless(): Long =")
            .substringBefore("@Query(")
        assertTrue(
            "countLossless must fold losslessCensusRows() through codecClassOf",
            countLosslessBlock.contains("losslessCensusRows()") &&
                countLosslessBlock.contains("codecClassOf(it.mimeType, it.codec, it.compressionType)"),
        )
        assertFalse(
            "countLossless must carry no SQL MIME list of its own",
            countLosslessBlock.contains("mimeType IN") || countLosslessBlock.contains("mimeType LIKE"),
        )
        // P2-5's negative stands file-wide: no bare-cased DSD IN set anywhere in SongDao.
        assertFalse(
            "P2-5: bare 'mimeType IN' on a DSD MIME set must no longer appear in SongDao — " +
                "the IN predicates must be wrapped with LOWER().",
            source.contains("mimeType IN ('audio/dsf'"),
        )
    }

    private fun loadSongDaoSource(): String {
        val rel = "app/src/main/java/com/voxmachinaaudio/player/data/db/SongDao.kt"
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, rel), File(dir, rel.removePrefix("app/")))
            for (f in candidates) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        error("SongDao.kt not found from CWD=$cwd")
    }
}
