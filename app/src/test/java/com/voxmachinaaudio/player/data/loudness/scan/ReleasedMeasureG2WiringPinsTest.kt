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

package com.voxmachinaaudio.player.data.loudness.scan

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Released Measure G2: source pins for the production wire-ups no JVM test can execute (they need an
 * Application, WorkManager or a ViewModel graph), and for the I17 writer stamp (no writer has a clock seam, so the
 * stamp is pinned structurally). Source text, comment lines blanked, structure not line numbers.
 *
 * TA1: each pin reads one production file and asserts the call and its arguments by balanced-paren extraction.
 * TA2: the guard, the markers, the recovery and the readmit are really connected in the shipped app, not only in the
 *      tests' own construction of them.
 * TA3: I12 (both readmit sites), I13/I15 (the real provider and markers reach both arms; recovery launched below the
 *      main-process guard), I14 (failure DAO reaches the reconciler), I17 (every writer stamps through
 *      `measurementRowFor`).
 */
class ReleasedMeasureG2WiringPinsTest {

    private val root: File = listOf(File("src/main/java"), File("app/src/main/java")).first { it.isDirectory }

    private fun source(path: String): String =
        File(root, "com/voxmachinaaudio/player/$path").readLines()
            .filterNot { it.trimStart().let { t -> t.startsWith("//") || t.startsWith("*") || t.startsWith("/*") } }
            .joinToString("\n")

    /** The argument text of every call `name(`...`)` in [src] (balanced parentheses), excluding declarations. */
    private fun callArgs(src: String, name: String): List<String> {
        val out = mutableListOf<String>()
        var from = 0
        while (true) {
            val at = src.indexOf("$name(", from)
            if (at < 0) return out
            from = at + name.length + 1
            val lineStart = src.lastIndexOf('\n', at) + 1
            if (src.substring(lineStart, at).contains("fun ")) continue
            var depth = 1
            var i = from
            while (i < src.length && depth > 0) {
                when (src[i]) { '(' -> depth++; ')' -> depth-- }
                i++
            }
            out += src.substring(from, i - 1)
        }
    }

    @Test
    fun `the pin helper extracts balanced arguments and skips declarations`() {
        val src = "fun f(a: Int)\nval x = f(g(1), h(2))\nval y = f(3)"
        assertEquals(listOf("g(1), h(2)", "3"), callArgs(src, "f"))
    }

    @Test
    fun `VoxMachinaApplication launches the recovery below the main-process guard`() {
        val src = source("VoxMachinaApplication.kt")
        val guard = src.indexOf("if (currentProcessName != packageName) {")
        val ret = src.indexOf("return", guard)
        val launch = src.indexOf("LoudnessAttemptRecovery.launch(this)")
        assertTrue("guard found", guard >= 0)
        assertTrue("the guard block returns", ret > guard)
        assertTrue("recovery launched", launch >= 0)
        assertTrue("the launch follows the guard's return", launch > ret)
        assertEquals("launched exactly once", 1, Regex("LoudnessAttemptRecovery\\.launch\\(").findAll(src).count())
    }

    @Test
    fun `the queue scanner is wired with the real volume provider and SharedPrefs markers`() {
        val calls = callArgs(source("data/loudness/scan/LoudnessAcquisitionController.kt"), "QueueDomainScanner")
        assertEquals(1, calls.size)
        assertTrue(calls[0].contains(Regex("volumeProvider\\s*=\\s*[\\w.]*AndroidStorageVolumeProvider\\(")))
        assertTrue(calls[0].contains(Regex("attemptMarkers\\s*=\\s*SharedPrefsScanAttemptMarkers\\.of\\(")))
    }

    @Test
    fun `BackfillWorker doWork wires the real provider and markers into BackfillPass run`() {
        val src = source("data/loudness/scan/BackfillWorker.kt")
        val doWork = src.indexOf("override suspend fun doWork()")
        assertTrue(doWork >= 0)
        val passRuns = callArgs(src, "BackfillPass.run").filter { src.indexOf(it) > doWork }
        assertTrue("doWork calls BackfillPass.run", passRuns.isNotEmpty())
        val args = passRuns.first()
        assertTrue(args.contains(Regex("volumeProvider\\s*=\\s*[\\w.]*AndroidStorageVolumeProvider\\(")))
        assertTrue(args.contains(Regex("attemptMarkers\\s*=\\s*SharedPrefsScanAttemptMarkers\\.of\\(")))
    }

    @Test
    fun `PlaybackViewModel passes the failure DAO to the anchor reconciler`() {
        val calls = callArgs(source("ui/viewmodel/PlaybackViewModel.kt"), "com.voxmachinaaudio.player.data.loudness.LoudnessAnchorReconciler")
            .ifEmpty { callArgs(source("ui/viewmodel/PlaybackViewModel.kt"), "LoudnessAnchorReconciler") }
        assertEquals(1, calls.size)
        assertTrue(calls[0].contains(Regex("failureDao\\s*=\\s*db\\.loudnessScanFailureDao\\(\\)")))
    }

    @Test
    fun `LibrarySyncManager calls readmitChangedSongs at both the MediaStore and the SAF site`() {
        val src = source("data/LibrarySyncManager.kt")
        val calls = callArgs(src, "readmitChangedSongs")
        // The two changed-file sites, plus Rite of the Witnessed Family G3's one first-store rule ("Clear the mark
        // once") at the three writes that can first store truehd/mlp on a row: the background pass, the SAF batch (the
        // Force Rescan write) and the write-back re-read.
        assertEquals("exactly five call sites", 5, calls.size)
        assertTrue(calls.any { it.trim() == "listOf(entity.id)" })
        assertTrue(calls.any { it.contains("mediaStoreChangedIdsToReadmit(changedIds, cachedIdMap)") })
        assertTrue(calls.any { it.trim() == "changedSafSongIds" })
        assertEquals("two batch first-store sites", 2, calls.count { it.contains("firstStoresReleasedLoudnessCodec(") })
        assertTrue("the SAF ids are collected before the call", src.indexOf("changedSafSongIds +=") in 0 until src.indexOf("readmitChangedSongs(changedSafSongIds)"))
    }

    @Test
    fun `every measurement writer stamps through measurementRowFor and never builds a row or a stamp itself`() {
        val writers = listOf(
            "data/loudness/scan/BackfillWorker.kt",
            "data/loudness/scan/QueueDomainScanner.kt",
            "data/loudness/scan/AssayHarvest.kt",
            "data/enrichment/EnrichmentFingerprintWorker.kt",
        )
        for (path in writers) {
            val src = source(path)
            val calls = callArgs(src, "measurementRowFor")
            assertTrue("$path calls measurementRowFor", calls.isNotEmpty())
            assertFalse("$path passes no stamp of its own", calls.any { it.contains("measuredAtMs") })
            assertFalse("$path builds no LoudnessMeasurementEntity directly", src.contains("LoudnessMeasurementEntity("))
            assertFalse("$path sets no measuredAtMs", src.contains("measuredAtMs ="))
        }
    }
}
