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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Drift-detection test for CodexScreen's title list vs. CodexEntry calls.
 *
 * **TA1** — The ordered list of `CodexEntry(title = "...")` calls in CodexScreen.kt
 * matches `CodexEntryTitles` in document order.
 *
 * **TA2** — Protects the user-observable Table of Contents: if a CodexEntry is added,
 * removed, or renamed without updating `CodexEntryTitles`, the TOC silently scrolls to
 * the wrong entry. This test ensures both sites stay in sync.
 *
 * **TA3** — Preserves the invariant that `CodexEntryTitles[idx]` corresponds to the
 * idx-th `CodexEntry` in LazyColumn document order, which the Table of Contents
 * relies on via `CODEX_FIRST_ENTRY_INDEX + idx`.
 *
 * Rite of Open Import, Gate 1 (G1.C — Codex drift-detection test).
 *
 * Rite of the Shaped Bit (Codex Entry VIII build): "VIII. On the Creed of Modulation" is set INLINE in an
 * `item {}` as a `Text("...")` title (the bespoke-Text form below) and the former VIII..XXXIV are renumbered
 * IX..XXXV; [expectedTitles] is the same list, thirty-seven titles, in document order.
 *
 * Rite of the Rightful Places (R3): "On the Crossfade" moved from last to XII, directly after "XI. On the Seamless
 * Transition", and the former XII..XXXV became XIII..XXXVI under the contiguous-numbering rule; [expectedTitles] follows.
 *
 * Rite of the Inscribed Print (G1): "XVIII. On BassPrint" is inserted after "XVII. On Spatial Hearing", and the former
 * XVIII..XXXVI became XIX..XXXVII; [expectedTitles] is now thirty-eight titles.
 */
class CodexScreenTitlesTest {

    // The JVM test runner sets user.dir to the module root (app/).
    private val moduleRoot: File get() = File(System.getProperty("user.dir") ?: ".")

    private val codexScreenFile: File get() = File(
        moduleRoot,
        "src/main/java/com/voxmachinaaudio/player/ui/screens/CodexScreen.kt",
    )

    /**
     * The authoritative ordered title list, copied verbatim from [CodexScreen.kt].
     * This is intentionally a second copy — the test catches drift between the two sites.
     */
    private val expectedTitles = listOf(
        "0. On the Commission",
        "I. On the Forge",
        "II. On the Fidelity Policies and the Fidelity Badge",
        "III. On Bit Perfect",
        "IV. On Volume",
        "V. On the Two Measures",
        "VI. On DSD",
        "VII. On DSD Transport",
        "VIII. On the Creed of Modulation",
        "IX. On the Signal Domains",
        "X. On the Sealed Witness",
        "XI. On the Seamless Transition",
        "XII. On the Crossfade",
        "XIII. On Headroom",
        "XIV. On Resampling",
        "XV. On the Equalizer",
        "XVI. On Convolution",
        "XVII. On Spatial Hearing",
        "XVIII. On BassPrint",
        "XIX. On Dithering",
        "XX. On Double Dithering",
        "XXI. On Losslessness",
        "XXII. On the Artificer’s Annex",
        "XXIII. On the Bound Malediction",
        "XXIV. On the Gilded Census",
        "XXV. Of the Gilded Lineage",
        "XXVI. On the Cog",
        "XXVII. On the Ambient Field",
        "XXVIII. On the Absent Image",
        "XXIX. On the Pressing Sheet",
        "XXX. On the Attested Name",
        "XXXI. On the Distant Reliquary",
        "XXXII. Of the First Watch",
        "XXXIII. On the Heretical Path",
        "XXXIV. On the Sanctum Anamnesium",
        "XXXV. On the Auguries Vouchsafed",
        "XXXVI. On the Hand That Reaches Still",
        "XXXVII. On Losses, and Their Keeping",
    )

    @Test
    fun `codexEntry_titles_match_CodexEntryTitles_in_document_order`() {
        val source = codexScreenFile.readText()

        // Extract all CodexEntry / CodexEntryCollapsible title arguments in document order.
        // Four call forms are in use (Regex 1 covers the first two):
        //   CodexEntry("XVI. On ...", ...)                — positional first arg (most entries)
        //   CodexEntry(title = "...", ...)                — named param (used in some entries)
        //   CodexEntryCollapsible(title = "...", ...)     — named param (entry XXI)
        //   Text("XXXIII. On the Heretical Path", ...)     — raw Text inside bespoke composables.
        //     Entries XXXIII (Heretical Path / CodexEntryXXIX), XXXIV (Sanctum / CodexEntryXXVIIUnlocked),
        //     and XXXV (Auguries / CodexEntryXXVIIIUnlocked) all use bespoke Column composables
        //     rather than CodexEntry machinery; we recognise the post-unlock / single-state
        //     Text(...) call as the canonical title-emitter. The locked-state RedactedTitleFlip(...)
        //     for Sanctum and Auguries is intentionally NOT matched — its visible title is
        //     scrambled chrome ("XXXIV. + + redacted + +" / "XXXV. + + redacted + +"), not the
        //     canonical title. Function names are decoupled from display numerals — see KDoc
        //     in CodexScreen.kt above each bespoke composable (Rite of the Unauthored Witness).
        // Regex 1: CodexEntry( then optional whitespace then an optional `title = ` prefix then "
        //   captures both positional and named-param CodexEntry titles (e.g. entry XXXI).
        // Regex 2: CodexEntryCollapsible( then (newline+whitespace)* then title = " captures named titles.
        // Regex 3: Text( then a roman-numeral-prefixed string literal (e.g. "XXVII. ...")
        //   captures bespoke-composable titles. Anchored on the "<numeral>. " prefix so
        //   ordinary Text(...) usages don't collide.
        // We run all three and merge by character position to preserve document order.
        val codexEntryRegex = Regex("""CodexEntry\s*\(\s*(?:title\s*=\s*)?"([^"]+)"""")
        val collapsibleRegex = Regex("""CodexEntryCollapsible\s*\([^)]*?title\s*=\s*"([^"]+)"""", RegexOption.DOT_MATCHES_ALL)
        val bespokeTextRegex = Regex("""\bText\s*\(\s*"((?:0|[IVX]+)\.\s[^"]+)"""")
        data class TitleMatch(val pos: Int, val title: String)
        val all = mutableListOf<TitleMatch>()
        codexEntryRegex.findAll(source).forEach { all.add(TitleMatch(it.range.first, it.groupValues[1])) }
        collapsibleRegex.findAll(source).forEach { all.add(TitleMatch(it.range.first, it.groupValues[1])) }
        bespokeTextRegex.findAll(source).forEach { all.add(TitleMatch(it.range.first, it.groupValues[1])) }
        val extractedTitles = all.sortedBy { it.pos }.map { it.title }

        assertEquals(
            "CodexEntry calls in CodexScreen.kt must match CodexEntryTitles exactly in document order.\n" +
                "CodexEntryTitles has ${expectedTitles.size} entries; CodexEntry calls extracted: ${extractedTitles.size}.\n" +
                "Add the title to CodexEntryTitles whenever a new CodexEntry is added, and vice versa.",
            expectedTitles,
            extractedTitles,
        )
    }

    /**
     * TA1 (what tested): Parses the string literals of the `CodexEntryTitles` list in CodexScreen.kt (the Table of
     *   Contents source) and asserts they equal [expectedTitles], in order. (The test above reads only the
     *   titles set in the entries themselves; before this test a title dropped or misnumbered in the list alone
     *   passed unnoticed - found by mutation m4 of the Codex Entry VIII build.)
     * TA2 (user-observable): The Table of Contents names every entry, under the numeral the entry itself carries,
     *   in the order they are read; a tap on a row scrolls to the entry it names.
     * TA3 (semantics): The contiguous-numbering rule stated beside `CodexEntryTitles` (a mid-sequence insertion
     *   renumbers every entry below it); the Regent's F-CX-2 (a) ruling (Entry VIII after VII, "with the renumber").
     */
    @Test
    fun `CodexEntryTitles_list_equals_expectedTitles`() {
        val source = codexScreenFile.readText()
        val block = source.substringAfter("private val CodexEntryTitles: List<String> = listOf(").substringBefore("\n)")
        val listed = Regex("""^\s*"([^"]+)",\s*$""", RegexOption.MULTILINE).findAll(block).map { it.groupValues[1] }.toList()
        assertEquals("CodexEntryTitles (the TOC) must equal the expected list in order", expectedTitles, listed)
    }

    /**
     * TA1 (what tested): the body of Entry 0 (the Commission), from its `CodexEntry(` opener to Entry I's, still
     *   carries the strike of gapless crossfade, now records the later permission "the listener elect it, on Wide", and
     *   names the pointer "(Entry XII)", the Crossfade entry since the Rite of the Rightful Places (and no longer "(Entry XXXVI)").
     * TA2 (user-observable): The Codex never tells a reader that crossfade was struck without also telling them the
     *   Engine now offers it, by the listener's election alone, on Wide, and the pointer lands on the entry that says so.
     * TA3 (semantics): the crusade's G3 fold 1 (Juris P1-2: Entry 0 gains one clause); the Rightful Places R3 (the
     *   Crossfade entry is XII; every visible cross-reference names the entry it meant, invariant I4).
     */
    @Test
    fun `Entry 0 records that the crossfade was later permitted by the listener's election and names Entry XII`() {
        val source = codexScreenFile.readText().replace("\r\n", "\n")
        val opener = Regex("""CodexEntry\(\s*"0\. On the Commission",""").find(source)
        assertTrue("Entry 0 opener not found", opener != null)
        val entry0 = source.substring(opener!!.range.last).substringBefore("\"I. On the Forge\"")
        assertTrue("Entry 0 keeps the strike of gapless crossfade", entry0.contains("Gapless crossfade between tracks was proposed, considered, and struck"))
        assertTrue("Entry 0 records the later permission on the listener's election", entry0.contains("the listener elect it, on Wide"))
        assertTrue("Entry 0 names Entry XII", entry0.contains("(Entry XII)"))
        assertFalse("Entry 0 no longer names the old Crossfade numeral", entry0.contains("(Entry XXXVI)"))
    }

    /**
     * TA1 (what tested): the body of Entry XI ("On the Seamless Transition"), taken from its `CodexEntry(` opener to the
     *   opener of the NEXT entry, now `"XII. On the Crossfade"` (the cut is proven to have happened: the cut literal is
     *   found after Entry XI's opener and the body is a strict, shorter prefix of the remaining file), names "Entry XII"
     *   in the sentence "Entry XII, which follows, describes what it does", no longer names "Entry XXXVI", and still carries its own
     *   words "This Engine does not blend." and the creed pointer "Entry VIII".
     * TA2 (user-observable): A reader of the Seamless Transition entry, which says the Engine does not blend, is sent on
     *   to the entry that explains the crossfade the Engine now offers on Wide, and that entry is the very next one.
     * TA3 (semantics): the G3 build lock (Codex trap: Entry XI says "This Engine does not blend"); the Rightful Places
     *   A3 (re-anchor on the new XII title so the cut cannot pass vacuously on the whole file) and the Regent's F2
     *   ruling ("Entry XII").
     */
    @Test
    fun `Entry XI points to Entry XII and is cut at the Crossfade entry`() {
        val source = codexScreenFile.readText().replace("\r\n", "\n")
        // The title also appears in the CodexEntryTitles list; anchor on the entry's own opener.
        val opener = Regex("""CodexEntry\(\s*"XI\. On the Seamless Transition",""").find(source)
        assertTrue("Entry XI opener not found", opener != null)
        val afterOpener = source.substring(opener!!.range.last)
        val cutLiteral = "\"XII. On the Crossfade\""
        val cutAt = afterOpener.indexOf(cutLiteral)
        assertTrue("the Crossfade title must follow Entry XI's opener (the cut anchor is absent)", cutAt > 0)
        val entryXi = afterOpener.substring(0, cutAt)
        assertTrue("the cut must be a strict prefix, not the whole file", entryXi.length < afterOpener.length)
        assertTrue("Entry XI body not found", entryXi.isNotBlank())
        assertTrue("Entry XI must say Entry XII, which follows, describes what it does", entryXi.contains("Entry XII, which follows, describes what it does"))
        assertFalse("Entry XI no longer names the old Crossfade numeral", entryXi.contains("Entry XXXVI"))
        assertTrue("Entry XI keeps its own statement", entryXi.contains("This Engine does not blend."))
        assertTrue("Entry XI keeps the creed pointer", entryXi.contains("Entry VIII"))
    }

    /**
     * TA1 (what tested): the last title in [expectedTitles] is exactly "XXXVII. On Losses, and Their Keeping" (the Memento
     *   Mori entry closes the Codex), "XXXVII. On the Crossfade" is absent from the list, the Crossfade is listed at XII,
     *   and the list holds thirty-eight titles.
     * TA2 (user-observable): The last row of the Table of Contents, and the last entry a reader reaches, is "On Losses,
     *   and Their Keeping" under the numeral XXXVII; the Crossfade no longer trails the Codex after the Sanctum arc.
     * TA3 (semantics): the contiguous-numbering rule beside `CodexEntryTitles` (`CodexScreen.kt`, no gaps, no reserved
     *   numerals); Rightful Places invariant I3. ([expectedTitles] is tied to the real list and the real entries by the
     *   two drift tests above.)
     */
    @Test
    fun `the last Codex entry is XXXVII On Losses and Their Keeping`() {
        assertEquals("XXXVII. On Losses, and Their Keeping", expectedTitles.last())
        assertFalse("the Crossfade no longer closes the Codex", expectedTitles.contains("XXXVII. On the Crossfade"))
        assertEquals(38, expectedTitles.size)
        assertTrue("the Crossfade sits at XII", expectedTitles.contains("XII. On the Crossfade"))
    }

    /**
     * TA1 (what tested): in CodexScreen.kt the opener `CodexEntry("XII. On the Crossfade",` occurs exactly once, after
     *   the opener of "XI. On the Seamless Transition" and before the opener of "XIII. On Headroom", each of which also
     *   occurs exactly once (file position, not list position: the entry is set inline between XI and XIII).
     * TA2 (user-observable): The Crossfade entry is read directly after the Seamless Transition and directly before
     *   Headroom, in the Codex body as well as in the Table of Contents.
     * TA3 (semantics): the Regent's 2026-11-09 ask ("moved to after the Seamless Transition"); Rightful Places A1 (the
     *   body is inlined as an `item {}`, since this suite orders titles by file position) and invariant I3.
     */
    @Test
    fun `the Crossfade entry is set in the file between Entry XI and Entry XIII`() {
        val source = codexScreenFile.readText().replace("\r\n", "\n")
        fun openers(title: String) =
            Regex("""CodexEntry\(\s*"${Regex.escape(title)}",""").findAll(source).map { it.range.first }.toList()
        val xi = openers("XI. On the Seamless Transition")
        val xii = openers("XII. On the Crossfade")
        val xiii = openers("XIII. On Headroom")
        assertEquals("one opener for XI", 1, xi.size)
        assertEquals("one opener for the Crossfade at XII", 1, xii.size)
        assertEquals("one opener for XIII", 1, xiii.size)
        assertTrue("XII (Crossfade) must follow XI in the file", xi.single() < xii.single())
        assertTrue("XII (Crossfade) must precede XIII in the file", xii.single() < xiii.single())
    }

    /**
     * TA1 (what tested): the redaction prefixes `prefix = "<numeral>. + + "` in CodexScreen.kt, taken in document order,
     *   are exactly XXXIV, XXXV, XXXVI, XXXVII (the four Table of Contents rows) followed by XXXIV, XXXV, XXXVI, XXXVII
     *   (the four redacted bodies): eight in all, none else. A prefix left at an old numeral (XXXIII, or any of the four
     *   missed) changes the list and fails; so does an extra or a missing one.
     * TA2 (user-observable): A reader without the Sanctum sees the veiled rows and bodies under the same numerals the
     *   unveiled entries carry (XXXIV to XXXVII); the contents never show two entries under one numeral.
     * TA3 (semantics): Rightful Places A2 and Inscribed Print L5 (the veil prefixes renumber with their entries, +1) and the
     *   contiguous-numbering rule; each veiled numeral is the numeral of a real title in [expectedTitles].
     */
    @Test
    fun `the eight veil prefixes read XXXIV to XXXVII twice and none is stale`() {
        val source = codexScreenFile.readText().replace("\r\n", "\n")
        val found = Regex("""prefix\s*=\s*"([IVXL]+)\. \+ \+ """").findAll(source).map { it.groupValues[1] }.toList()
        val set = listOf("XXXIV", "XXXV", "XXXVI", "XXXVII")
        assertEquals("TOC rows first, then the redacted bodies, in the same order", set + set, found)
        assertFalse("no stale XXXIII veil prefix", source.contains("""prefix = "XXXIII. + + """"))
        set.forEach { n -> assertTrue("$n has a title", expectedTitles.any { it.startsWith("$n. ") }) }
    }
}
