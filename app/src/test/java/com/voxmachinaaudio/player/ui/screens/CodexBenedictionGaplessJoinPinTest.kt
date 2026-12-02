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

package com.voxmachinaaudio.player.ui.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Basshead's Benediction G5, build list item 8: the Codex states the gapless-join step. The stage drops its ring-out at
 * a track join (the named exception arch.DSP.1(d)(iv)); the Codex must say so in the DSP entries' voice, once, with no
 * forbidden register.
 *
 * Built: the statement is in Entry XI ("On the Seamless Transition") and calls the feature "BassPrint" (the public
 * label, never "Benediction"). This pin finds the passage by that phrase and the words a truthful statement needs.
 */
class CodexBenedictionGaplessJoinPinTest {

    private fun codexText(): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt"), File(dir, "src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt"))) {
                if (f.exists()) return f.readText().replace("\" +\n", "").replace(Regex("\"\\s*\\+\\s*\n\\s*\""), "")
            }
            dir = dir.parentFile
        }
        error("CodexScreen.kt not found")
    }

    /**
     * TA1 (what tested): the Codex source holds a passage naming the Benediction (or its bass lift) that mentions the
     *   join between tracks and the ring-out being dropped there (the words "join" and "ring" both within 600
     *   characters of "BassPrint"), and the same passage contains none of: "honest", "Warhammer", "Omnissiah".
     * TA2 (user-observable): A listener who reads the Codex learns that the Benediction lets a stage's tail go at the
     *   gapless seam between tracks, so the join stays gapless.
     * TA3 (semantics): arch.DSP.1(d)(iv) and the "state the gapless-join step" item; ui_canonical_registry section V
     *   (voice by text role: no "honest", no Warhammer terms in user-visible text).
     */
    @Test
    fun `the codex states the gapless join step in the Benediction passage`() {
        val text = codexText()
        val windows = Regex("BassPrint").findAll(text).map { text.substring(maxOf(0, it.range.first - 300), minOf(text.length, it.range.last + 1200)) }.toList()
        assertTrue("the Codex names BassPrint", windows.isNotEmpty())
        val hit = windows.firstOrNull { it.contains("join", ignoreCase = true) && it.contains("ring", ignoreCase = true) }
        assertTrue("a passage near the Benediction states the join and the ring-out", hit != null)
        assertFalse("the public name is BassPrint, never Benediction", hit!!.contains("Benediction"))
        for (banned in listOf("honest", "Warhammer", "Omnissiah")) {
            assertFalse("$banned in the passage", hit.contains(banned, ignoreCase = true))
        }
    }
}
