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

package com.voxmachinaaudio.player.data.reliquarium

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural wiring witness for the Reaching Hand persist chain.
 *
 * The runtime chain under proof:
 *   ChapterThresholdPage (tap) → scope.launch { onDotFound(bitIndex) }
 *     → MainActivity lambda: reliquariumStore.setDotFound(bitIndex)
 *       → ReliquariumPreferenceStore.setDotFound → store.edit { prefs →
 *           prefs[KEY_DOTS_FOUND_BITMAP] = current or (1 shl bitIndex) }
 *
 * A full DataStore integration test requires Robolectric which is not yet
 * established in this repo (precedent: [StilledVigilG1WiringSourceGrepTest]).
 * Source-structural tests pin each seam in the chain at the call-site level —
 * structural changes that break a seam will fail these assertions.
 *
 * Three axes:
 *   1. ChapterThresholdPage dispatches onDotFound via scope.launch.
 *   2. MainActivity wires onDotFound → reliquariumStore.setDotFound.
 *   3. ReliquariumPreferenceStore.setDotFound ORs the bit monotonically via
 *      store.edit and the OR expression is present exactly once.
 *
 * Rite of the Reaching Hand — Gate 2.
 */
class ReliquariumPersistChainWiringTest {

    // ── Seam 1: ChapterThresholdPage dispatches onDotFound via scope.launch ─────

    @Test
    fun `ChapterThresholdPage — onDotFound is dispatched via scope launch`() {
        val src = readSource("ChapterThresholdPage.kt")
        assertTrue(
            "ChapterThresholdPage must call scope.launch { onDotFound(bitIndex) } " +
                "to dispatch the suspend persist callback.",
            src.contains("scope.launch { onDotFound(bitIndex) }"),
        )
    }

    @Test
    fun `ChapterThresholdPage — onDotFound is only called for fresh bits`() {
        val src = readSource("ChapterThresholdPage.kt")
        // The freshness guard must precede the launch call in source order.
        val freshGuardIndex = src.indexOf("isDotFresh(dotsFoundBitmap, bitIndex)")
        val launchIndex = src.indexOf("scope.launch { onDotFound(bitIndex) }")
        assertTrue(
            "isDotFresh guard must appear before scope.launch { onDotFound } in source " +
                "(guard at $freshGuardIndex, launch at $launchIndex).",
            freshGuardIndex in 0 until launchIndex,
        )
    }

    // ── Seam 2: MainActivity wires onDotFound → reliquariumStore.setDotFound ────

    @Test
    fun `MainActivity — onDotFound lambda calls reliquariumStore setDotFound`() {
        val src = readSource("MainActivity.kt")
        assertTrue(
            "MainActivity must wire onDotFound to reliquariumStore.setDotFound(bitIndex).",
            src.contains("reliquariumStore.setDotFound(bitIndex)"),
        )
    }

    // ── Seam 3: ReliquariumPreferenceStore ORs the bit monotonically ─────────────

    @Test
    fun `ReliquariumPreferenceStore — setDotFound calls store edit`() {
        val src = readSource("ReliquariumPreferenceStore.kt")
        assertTrue(
            "ReliquariumPreferenceStore.setDotFound must call store.edit to persist.",
            src.contains("store.edit"),
        )
    }

    @Test
    fun `ReliquariumPreferenceStore — setDotFound ORs the new bit into stored bitmap`() {
        val src = readSource("ReliquariumPreferenceStore.kt")
        // The monotonic OR expression that accumulates bits without clearing.
        assertTrue(
            "setDotFound must persist via bitwise OR: current or (1 shl bitIndex).",
            src.contains("current or (1 shl bitIndex)"),
        )
    }

    @Test
    fun `ReliquariumPreferenceStore — OR accumulation call site is singular`() {
        val src = readSource("ReliquariumPreferenceStore.kt")
        val count = Regex("""current or \(1 shl bitIndex\)""").findAll(src).count()
        assertEquals(
            "The monotonic-OR expression must appear exactly once in ReliquariumPreferenceStore " +
                "(found $count occurrences).",
            1,
            count,
        )
    }

    // ── Source resolution ────────────────────────────────────────────────────────

    /**
     * Walks from [System.getProperty]`("user.dir")` up to the repo root, searching
     * in the standard source paths for [fileName]. Matches the idiom established by
     * [StilledVigilG1WiringSourceGrepTest].
     */
    private fun readSource(fileName: String): String {
        val candidates = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/data/reliquarium/$fileName",
            "app/src/main/java/com/voxmachinaaudio/player/ui/screens/sanctum/$fileName",
            "app/src/main/java/com/voxmachinaaudio/player/$fileName",
        )
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (rel in candidates) {
                val f = File(dir, rel)
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        throw IllegalStateException(
            "$fileName not found under any expected source path from ${System.getProperty("user.dir")}",
        )
    }
}
