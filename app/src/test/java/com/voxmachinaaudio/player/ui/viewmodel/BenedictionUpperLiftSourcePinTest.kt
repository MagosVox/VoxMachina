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

package com.voxmachinaaudio.player.ui.viewmodel

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Basshead's Coda G3, source pins on the surfaces ("The listener is told"), in the repo's source-pin pattern (walk up from user.dir to `app/src/main`).
 *
 * TA1 (what tested): (a) every production construction of `HereticalTemperedLevel(` under app/src/main passes `upperLiftDb` in its argument list (the figure on the level equals
 *   the resolution's, at every build site; the PlaybackService site passes `temperedUpperLiftDb(it.upperGain)`, the resolver's own); (b) the Codex paragraph that names BassPrint at the track boundary
 *   (Entry XI) now speaks of the highs, as a measured level, and carries none of the forbidden words; (c) the string literals of BenedictionReadout.kt and the heretical export
 *   file carry none of the forbidden words (the campaign's section 16), scoped to those BassPrint files; (d) BenedictionSubSection.kt holds exactly the controls it held before the gate:
 *   one Switch, one PassageSliderRow (the slider), one AlertDialog, one TextButton (its OK), three VoxChips, no other Slider, Checkbox, clickable or toggleable.
 * TA2 (user-observable): the figure the listener reads on the heretical card equals what the chain applied at every place a session's level is built; the Codex does not promise a
 *   quality of sound the Engine has not measured; the BassPrint tab gains no control the listener must now understand ("no second row, no new control").
 * TA3 (semantics): campaign L7 and section 16 ("Must not travel into user-facing copy"), F7's "Existing row and line", G4-I5 (displayed equals applied),
 *   `ui_canonical_registry.md` section V; the Codex states measured level, never an audible claim.
 */
class BenedictionUpperLiftSourcePinTest {

    private val forbidden = listOf("clarity", "masking", "mask", "V shape", "V-shape", "intended voice", "restores", "of 13", "2 %", "2%")

    private fun mainFile(rel: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/src/main/java/com/voxmachinaaudio/player/$rel"), File(dir, "src/main/java/com/voxmachinaaudio/player/$rel"))) {
                if (f.exists()) return f
            }
            dir = dir.parentFile
        }
        error("source not found: $rel")
    }

    private fun mainRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/src/main/java"), File(dir, "src/main/java"))) if (f.isDirectory) return f
            dir = dir.parentFile
        }
        error("main root not found")
    }

    private fun code(text: String): String = text.replace("\r\n", "\n").lineSequence()
        .filterNot { val s = it.trimStart(); s.startsWith("*") || s.startsWith("//") || s.startsWith("/*") }.joinToString("\n")

    private fun literals(text: String): List<String> =
        Regex("\"((?:[^\"\\\\]|\\\\.)*)\"").findAll(code(text)).map { it.groupValues[1] }.toList()

    // ---- (a) every build site passes the figure ----

    @Test
    fun `every production construction of HereticalTemperedLevel passes upperLiftDb`() {
        val sites = mutableListOf<Pair<String, String>>()
        mainRoot().walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { f ->
            val text = code(f.readText())
            var from = 0
            while (true) {
                val at = text.indexOf("HereticalTemperedLevel(", from)
                if (at < 0) break
                from = at + 1
                val before = text.substring(maxOf(0, at - 12), at)
                if (before.contains("class ")) continue // the declaration
                var depth = 0
                var end = at + "HereticalTemperedLevel".length
                while (end < text.length) {
                    when (text[end]) { '(' -> depth++; ')' -> { depth--; if (depth == 0) break } }
                    end++
                }
                sites += f.name to text.substring(at, minOf(end + 1, text.length))
            }
        }
        assertTrue("the control: the PlaybackService build site is found", sites.any { it.first == "PlaybackService.kt" })
        for ((file, args) in sites) {
            assertTrue("$file builds a HereticalTemperedLevel without upperLiftDb:\n$args", Regex("""\bupperLiftDb\s*=""").containsMatchIn(args))
        }
        val service = sites.single { it.first == "PlaybackService.kt" }.second
        assertTrue("the service passes the resolver's own figure", Regex("""upperLiftDb\s*=\s*[\w.]*temperedUpperLiftDb\(it\.upperGain\)""").containsMatchIn(service))
        // BOTH snapshot build sites in HereticalSessionFactory (the ordinary create and the Penitent early build) write the figure, each gated as its siblings
        // are: deleting either assignment fails here (the B7 pin pattern of HereticalG4CureFactoryTest).
        val factory = code(mainFile("heretical/session/HereticalSessionFactory.kt").readText())
        assertEquals("two assignments of the snapshot figure", 2, Regex("""temperedUpperLiftDb\s*=""").findAll(factory).count())
        assertEquals("the ordinary site, ungated as liftDb is", 1, Regex(Regex.escape("temperedUpperLiftDb = sourceResult.temperedLevel?.upperLiftDb")).findAll(factory).count())
        assertEquals("the Penitent site, gated on the live stage", 1, Regex(Regex.escape("temperedUpperLiftDb = sourceResult.temperedLevel?.takeIf { dsp.temperedActive }?.upperLiftDb")).findAll(factory).count())
    }

    // ---- (b) the Codex ----

    private fun codexBassPrintParagraph(): String {
        val text = mainFile("ui/screens/CodexScreen.kt").readText().replace("\r\n", "\n").replace(Regex("\"\\s*\\+\\s*\n\\s*\""), "")
        val start = text.indexOf("A third is BassPrint")
        assertTrue("the Codex paragraph on BassPrint at the join is found", start >= 0)
        val end = text.indexOf("\",\n", start)
        return text.substring(start, if (end < 0) text.length else end)
    }

    private fun codexEntryXviiiBody(): String {
        val text = mainFile("ui/screens/CodexScreen.kt").readText().replace("\r\n", "\n").replace(Regex("\"\\s*\\+\\s*\n\\s*\""), "")
        val start = text.indexOf("BassPrint has four parts")
        assertTrue("the body of Entry XVIII is found", start >= 0)
        val end = text.indexOf("\",\n", start)
        return text.substring(start, if (end < 0) text.length else end)
    }

    @Test
    fun `the Codex BassPrint passages speak of the highs as measured level and carry no forbidden word`() {
        // The highs-shelf detail moved from Entry XI to Entry XVIII (Inscribed Print): the gate's distinctive phrases are pinned there.
        val e = codexEntryXviiiBody()
        assertTrue("it says what the highs are", e.contains("highs", ignoreCase = true))
        for (phrase in listOf("a shelf centred near 3 kHz", "never above", "the midrange sits lower")) assertTrue("Entry XVIII lacks '$phrase'", e.contains(phrase))
        for (w in forbidden) assertFalse("'$w' in Entry XVIII", e.contains(w, ignoreCase = true))
        // Entry XI keeps the join cost, named.
        val p = codexBassPrintParagraph()
        assertTrue("the gapless-join sentence stands", p.contains("begins afresh") && p.contains("ring-out") && p.contains("gapless"))
        for (w in forbidden) assertFalse("'$w' in the Codex BassPrint passage", p.contains(w, ignoreCase = true))
    }

    // ---- (c) the strings of the BassPrint surfaces ----

    @Test
    fun `the BassPrint readout and export literals carry no forbidden word`() {
        // BENEDICTION_PURPOSE alone is exempt: it says "clarity" by the Regent's own ruling (Inscribed Print L1, "Exactly as written", 2026-11-17).
        // Its literals are cut from the source read; every other literal keeps the ban.
        val readout = mainFile("ui/viewmodel/BenedictionReadout.kt").readText().replace(Regex("internal const val BENEDICTION_PURPOSE =[\\s\\S]*?\\r?\\n\\r?\\n"), "")
        val lits = literals(readout) + literals(mainFile("ui/viewmodel/HereticalStageExport.kt").readText())
        assertTrue("the control: the sweep reads the readout's literals", lits.any { it.contains("Low bass raised") })
        assertTrue("the control: the new clause is among them", lits.any { it.contains("highs") })
        for (l in lits) for (w in forbidden) assertFalse("'$w' in literal: $l", l.contains(w, ignoreCase = true))
    }

    // ---- (d) no new control ----

    @Test
    fun `the BassPrint tab gained no control in this gate`() {
        val src = code(mainFile("ui/screens/dsp/BenedictionSubSection.kt").readText())
        fun count(token: String) = Regex(Regex.escape(token)).findAll(src).count()
        assertEquals("Switch", 1, count("Switch("))
        assertEquals("the slider (PassageSliderRow)", 1, count("PassageSliderRow("))
        // Rite of the Gated Print deleted the give-back dialog (was 2 AlertDialogs, 5 TextButtons): one AlertDialog remains (Alteration Forbidden, with its OK),
        // and one TextButton, that OK. The gated line's "Open normalization settings" link, the kept note's link and the soft gate's link are three unselected VoxChips
        // (the action form of registry.P1); the bare FilterChip stays at zero.
        assertEquals("AlertDialog", 1, count("AlertDialog("))
        assertEquals("TextButton", 1, count("TextButton("))
        assertEquals("VoxChip", 3, count("VoxChip("))
        for (token in listOf("Slider(", "Checkbox(", "RadioButton(", "FilterChip(", "IconButton(", "OutlinedButton(", "Button(", ".clickable", ".toggleable", ".selectable")) {
            val n = count(token) - if (token == "Button(") count("TextButton(") + count("IconButton(") + count("OutlinedButton(") else 0
            assertEquals("'$token' in the BassPrint tab", 0, n)
        }
    }
}
