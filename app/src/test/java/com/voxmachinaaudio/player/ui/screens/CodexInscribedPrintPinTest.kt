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

import com.voxmachinaaudio.player.ui.viewmodel.BENEDICTION_PURPOSE
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Inscribed Print, G1: the Codex gains "XVIII. On BassPrint", the On Losslessness table gains its BassPrint
 * row, and the BassPrint tab's purpose line becomes the Regent's own. These pins read the text of CodexScreen.kt (the
 * style of [CodexBenedictionGaplessJoinPinTest]) and the shipped constant. Sections are found by title, never by numeral,
 * so a later renumbering does not break them.
 */
class CodexInscribedPrintPinTest {

    /** CodexScreen.kt with CRLF folded and adjacent string-literal concatenations joined, so a sentence split across literals reads whole. */
    private val source: String by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var text: String? = null
        while (dir != null && text == null) {
            for (f in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt"),
            )) {
                if (f.exists()) { text = f.readText(); break }
            }
            dir = dir.parentFile
        }
        checkNotNull(text) { "CodexScreen.kt not found" }
            .replace("\r\n", "\n")
            .replace(Regex("\"\\s*\\+\\s*\n\\s*\""), "")
    }

    /** The titles of `CodexEntryTitles` (the Table of Contents source), in order, and the offset just after the list. */
    private fun titleList(): Pair<List<String>, Int> {
        val head = "private val CodexEntryTitles: List<String> = listOf("
        val start = source.indexOf(head)
        assertTrue("CodexEntryTitles not found", start >= 0)
        val end = source.indexOf("\n)", start)
        val block = source.substring(start + head.length, end)
        val titles = Regex("""^\s*"([^"]+)",\s*$""", RegexOption.MULTILINE).findAll(block).map { it.groupValues[1] }.toList()
        return titles to end
    }

    /**
     * TA1 (what tested): the On Losslessness entry, found by its title (the opener `title = "<numeral>. On Losslessness"`,
     *   the numeral not matched) and cut at the next entry opener, holds, after its "Float-domain DSP stages" section
     *   heading, a `CodexTableRow` whose stage text contains "BassPrint" and whose tier is exactly "DSP".
     * TA2 (user-observable): A reader of the classification table in On Losslessness finds BassPrint listed among the
     *   float-domain stages as a DSP stage, as the Engine classifies it, and not left out.
     * TA3 (semantics): Inscribed Print L3 and invariant I-IP-2 (On Losslessness lists every DspStage at its
     *   StageClassification tier; TEMPERED is DSP, `StageClassification.kt:150`).
     */
    @Test
    fun `On Losslessness table lists a BassPrint row with tier DSP`() {
        val opener = Regex("""title\s*=\s*"[IVXL]+\. On Losslessness"""").find(source)
        assertTrue("On Losslessness opener not found", opener != null)
        val after = source.substring(opener!!.range.last)
        val cut = Regex("""CodexEntry(?:Collapsible)?\s*\(""").find(after)?.range?.first ?: after.length
        val body = after.substring(0, cut)
        val section = body.substringAfter("Float-domain DSP stages", missingDelimiterValue = "")
        assertTrue("the Float-domain DSP stages section is not found inside On Losslessness", section.isNotEmpty())
        val rows = Regex("""CodexTableRow\(\s*"([^"]*)",\s*"([^"]*)"""").findAll(section).map { it.groupValues[1] to it.groupValues[2] }.toList()
        val row = rows.firstOrNull { it.first.contains("BassPrint") }
        assertTrue("On Losslessness holds no table row whose stage text contains BassPrint (rows: ${rows.map { it.first }})", row != null)
        assertEquals("the BassPrint row carries tier DSP", "DSP", row!!.second)
    }

    /**
     * TA1 (what tested): every "Entry <Roman numeral>" appearing in the copy of CodexScreen.kt (comment and KDoc lines
     *   excluded) names a numeral that is the prefix of a title in `CodexEntryTitles`; at least ten such references exist
     *   (the scan cannot pass on an empty set).
     * TA2 (user-observable): Every "Entry XV" style pointer a reader meets in the Codex leads to an entry that exists; none
     *   dangles past the end of the list after a renumbering.
     * TA3 (semantics): Inscribed Print section 5 (the cross-reference resolution pin) and I-IP-1; it catches a dangling
     *   numeral, not a wrong-but-valid one (the renumbering map and Logis's audit catch that).
     */
    @Test
    fun `every Entry numeral in the Codex copy resolves to a listed title`() {
        val numerals = titleList().first.map { it.substringBefore(". ") }.toSet()
        val copyLines = source.lines().filterNot { l ->
            val t = l.trimStart()
            t.startsWith("*") || t.startsWith("//") || t.startsWith("/*")
        }
        val refs = copyLines.flatMap { l -> Regex("""\bEntry ([IVXL]+)\b""").findAll(l).map { it.groupValues[1] }.toList() }
        assertTrue("fewer than ten Entry references found (${refs.size}); the scan is vacuous", refs.size >= 10)
        val dangling = refs.filter { it !in numerals }.toSet()
        assertTrue("Entry numerals with no matching title: $dangling", dangling.isEmpty())
    }

    /**
     * TA1 (what tested): the body of Entry XVIII (from its opener after the title list, cut at the XIX opener) contains the
     *   approved opening sentence "An equalizer holds a curve." (Title order is pinned by `CodexScreenTitlesTest`.)
     * TA2 (user-observable): The entry on BassPrint opens by contrasting BassPrint with an equalizer's fixed curve.
     * TA3 (semantics): Inscribed Print L2 and F-IP-1 (a) ("At XVIII"); the entry's words, approved in
     *   `draft_inscribed_print_copy_2026-11-17.md` revision 4.
     */
    @Test
    fun `Entry XVIII On BassPrint opens with the approved sentence`() {
        val (_, listEnd) = titleList() // title order is pinned by CodexScreenTitlesTest; here only the list's end, to find the entries after it

        fun at(title: String): Int {
            val i = source.indexOf("\"$title\"", listEnd)
            assertTrue("the entry \"$title\" is not set after the title list", i >= 0)
            return i
        }
        val bp = at("XVIII. On BassPrint")
        val di = at("XIX. On Dithering")
        assertTrue("Entry XVIII is set before the XIX opener", bp < di)
        val body = source.substring(bp, di)
        assertTrue("Entry XVIII opens with the approved sentence", body.contains("An equalizer holds a curve."))
    }

    /**
     * TA1 (what tested): `BENEDICTION_PURPOSE` equals, character for character, the Regent's two-paragraph line (the two
     *   paragraphs divided by one blank line, "mysteries" spelled so).
     * TA2 (user-observable): The line above the BassPrint slider reads exactly the words the Regent wrote.
     * TA3 (semantics): Inscribed Print L1 (RULED "Exactly as written", 2026-11-17): the text is his; no seat re-grades it,
     *   and the Veritas seats audit only that the shipped constant equals it.
     */
    @Test
    fun `the purpose line is the Regent's own text exactly`() {
        val expected =
            "BassPrint, through the mysteries of the Quadrature, alters each measured track according to its own sonic signature, " +
                "in two ways: first, it seamlessly raises, synthesizes, and shapes the sacred bass and sub-bass frequencies, " +
                "and second, proportionally lifts the highs to preserve clarity and detail. " +
                "It likewise labors in tandem with Loudness Normalization in order to preserve the same volume across tracks." +
                "\n\n" +
                "BassPrint only ever elevates to a preset target level, which can be set below."
        assertEquals(expected, BENEDICTION_PURPOSE)
    }
}
