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

package com.voxmachinaaudio.player.doctrine

import com.voxmachinaaudio.player.ui.screens.CodexEntrySevenText
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Unfolded Descent, Gate 3 ("truth"), invariant I7 (second half) - the PHRASE-SCAN of every
 * user-facing surface that speaks of the decimator: no audibility claim, no taste claim.
 *
 * THE G3 FILE LIST, enumerated by grep at G3 (`decimat`, `Sovereign`, `minimal signal loss`, `transparent`,
 * `audib`, case-insensitive) over the user-facing surfaces, with the decimator text scanned in each (the scan is
 * scoped to that text; other entries and sections may lawfully use "transparent" or "audible" in another sense):
 *
 *  1. `app/src/main/java/.../ui/screens/CodexScreen.kt` - Entry VII "On DSD Transport", the decimator passage
 *     (from "PCM decimation" to the end of the entry). The grep also hits Entries IV, XIV, XIX, XXIII and the
 *     tables (`decimat`: DVC forcing decimation, loudness "decimation-derived", the convolver note, the
 *     DSD -> PCM table row); those are other entries' lawful uses of the word and are out of this scan's scope by
 *     design (the unfolded descent's claims live in Entry VII).
 *  2. `app/src/main/java/.../ui/components/RenderPipelineCard.kt` - the two `PipelineStage("DECIMATION") { ... }`
 *     blocks (the "Filter" rows, "Sovereign Decimator", at the source-stage block and the engine-mirrored block).
 *     The grep's other hits there are comments, the `Color.Transparent` gradient stops, and the Undecimated Voice
 *     native-path text; none is decimator copy.
 *  3. `Doctrine/architecture.md` - the DSD -> PCM variant section (from "- DSD->PCM variant:" to the next `###`
 *     heading, "Integer Passthrough").
 *  4. `app/src/main/java/.../ui/screens/ArtificersAnnexScreen.kt` - the Force PCM radio's `helper = "..."` string
 *     (the line that once read "Decimate + resample ... Smallest CPU footprint."), scoped from `label = "Force PCM"`
 *     to its `helper`. Efficiency claims ("smallest cpu", "lowest cpu", "most efficient") are forbidden there and
 *     in every scoped text.
 *
 *  5. `docs/patch_notes/patch_notes_*.md` (the I7 close extension) - in each patch-note file, every paragraph (blank-line separated) that
 *     names decimation or the decimator. A paragraph that never says "decimat" is out of scope by design (a patch note's other
 *     sections may lawfully speak of audibility in another sense); the three notes carrying "decimat" that existed before this rite
 *     (2.0, 2.0.2, 2.0.6) were run through the scope at the close and carry no forbidden phrase, so nothing is exempted or loosened.
 *     The files are discovered by glob, so the release's `patch_notes_2.4.md` is scanned the moment it lands.
 *  6. `memory/proposed/patch_note_fragment_unfolded_descent.md` - the rite's patch-note entry, scoped from its
 *     `**The Sovereign Decimator**` heading to the end (the fragment's own preamble quote NAMES the barred words in order to bar them,
 *     and is not user-facing). Tolerated while absent; scanned when present. Since 2026-11-09 it is absent: it was folded into
 *     `patch_notes_2.4.md` (scanned by item 5's glob) and retired to `memory/superseded/`.
 *
 * BOUNDS OF THIS SCAN (stated, not hidden): the Codex passage starts at the phrase "PCM decimation" and runs to the
 * end of Entry VII; the surface list above is hard-coded (a new decimator surface is added by hand, after a grep);
 * other Codex entries are excluded by design; comments and KDoc are never user-facing and are not scanned.
 *
 * Not on the list, by grep: `strings.xml` (its only hit is the "Sovereign Network Crusade" comment), comments and
 * KDoc in code (never user-facing), `QueueEventBridge.kt` ("Sovereign Decimator" in KDoc only).
 *
 * FORBIDDEN, case-insensitively, in the scoped text: `minimal signal loss`, `transparent`, `audib` (audible,
 * audibly, audibility, and inaudible, which "audib" subsumes), `pristine`, `lossless`, `mathematically convert`,
 * and the efficiency claims `smallest cpu`, `lowest cpu`, `most efficient`. Whitespace is
 * collapsed before the scan so a phrase split by a line break is still caught. The scan bites: [OLD_SENTENCE] (the
 * pre-G3 Entry VII sentence) and one fixture per forbidden phrase must each be rejected by [violations].
 *
 * Attestation standard for every test below: `Doctrine/test_attestation_charter.md`. Governing: campaign
 * `campaign_rite_of_the_unfolded_descent.md` section 6 I7, section 5 G3, D9, F-UD-H ("Keep the name"); L7 (first
 * principles, no peer named or described as ours).
 */
class DecimatorTruthPhraseScanTest {

    companion object {
        /** The pre-G3 Entry VII sentence the scan exists to forbid. */
        const val OLD_SENTENCE =
            "The Sovereign Decimator is a sacred mechanism forged by the Magi to mathematically convert DSD bits to PCM " +
                "with minimal signal loss."

        /** Forbidden phrases, lower-case; matched case-insensitively on whitespace-collapsed text. */
        val FORBIDDEN = listOf(
            "minimal signal loss",
            "transparent",
            "audib", // subsumes "inaudib"
            "pristine",
            "lossless",
            "mathematically convert",
            "smallest cpu",
            "lowest cpu",
            "most efficient",
        )

        /** The heading under which the fragment's decimator entry begins; the text before it is the fragment's editorial preamble. */
        const val FRAGMENT_HEADING = "**The Sovereign Decimator**"

        /** The decimator's own paragraphs of a patch-note file: the blank-line separated paragraphs that name decimation, joined; empty when none does. */
        fun decimatorParagraphs(noteText: String): String =
            noteText.replace("\r\n", "\n").split(Regex("\n\\s*\n"))
                .filter { it.contains("decimat", ignoreCase = true) }
                .joinToString("\n\n")

        /** The fragment's decimator entry: from [FRAGMENT_HEADING] to the end; throws when the heading is absent. */
        fun fragmentEntry(fragmentText: String): String {
            val flat = fragmentText.replace("\r\n", "\n")
            val at = flat.indexOf(FRAGMENT_HEADING)
            check(at >= 0) { "the fragment's heading '$FRAGMENT_HEADING' was not found" }
            return flat.substring(at)
        }

        fun violations(text: String): List<String> {
            val flat = text.replace(Regex("\\s+"), " ").lowercase()
            return FORBIDDEN.filter { flat.contains(it) }
        }
    }

    private val projectRoot: File by lazy {
        // app/src/main/java -> main -> src -> app -> project root
        ShapedBitSources.mainRoot.absoluteFile.parentFile!!.parentFile!!.parentFile!!.parentFile!!
    }

    private fun text(relative: String): String = File(projectRoot, relative).readText().replace("\r\n", "\n")

    private fun braceBlock(source: String, openIndex: Int): String {
        val first = source.indexOf('{', openIndex)
        var depth = 0
        var i = first
        while (i < source.length) {
            if (source[i] == '{') depth++
            if (source[i] == '}') { depth--; if (depth == 0) return source.substring(first, i + 1) }
            i++
        }
        throw AssertionError("an unbalanced brace block at $openIndex")
    }

    /** The scoped decimator text of each G3 surface, keyed by file. */
    private val scoped: Map<String, String> by lazy {
        val card = ShapedBitSources.code(ShapedBitSources.source("ui/components/RenderPipelineCard.kt").replace("\r\n", "\n"))
        val stages = Regex("""PipelineStage\("DECIMATION"\)""").findAll(card).toList()
        assertEquals("RenderPipelineCard carries two DECIMATION stage blocks (the Filter rows at the source and engine blocks)", 2, stages.size)
        val cardText = stages.joinToString("\n") { braceBlock(card, it.range.last) }

        val arch = text("Doctrine/architecture.md")
        val archFrom = arch.indexOf("- DSD→PCM variant:")
        val archTo = arch.indexOf("### Integer Passthrough")
        assertTrue("architecture.md DSD->PCM variant section not found", archFrom >= 0 && archTo > archFrom)

        val annex = ShapedBitSources.code(ShapedBitSources.source("ui/screens/ArtificersAnnexScreen.kt").replace("\r\n", "\n"))
        val helperPattern = Regex("""label = "Force PCM",.*?helper = "((?:[^"\\]|\\.)*)"""", RegexOption.DOT_MATCHES_ALL)
        val helper = helperPattern.find(annex)
            ?: throw AssertionError("the Force PCM helper string was not found in ArtificersAnnexScreen.kt")

        mapOf(
            "ArtificersAnnexScreen.kt Force PCM helper" to CodexEntrySevenText.decode(helper.groupValues[1]),
            "CodexScreen.kt Entry VII decimator passage" to CodexEntrySevenText.decimatorPassage,
            "RenderPipelineCard.kt DECIMATION stage blocks" to cardText,
            "Doctrine/architecture.md DSD->PCM variant section" to arch.substring(archFrom, archTo),
        ) + patchNoteSurfaces
    }

    /** The patch notes' decimator paragraphs (one entry per file that has any) and, when present, the fragment's decimator entry. */
    private val patchNoteSurfaces: Map<String, String> by lazy {
        val notes = File(projectRoot, "docs/patch_notes").listFiles { f -> f.name.startsWith("patch_notes_") && f.name.endsWith(".md") }
            ?.sortedBy { it.name }.orEmpty()
        assertTrue("docs/patch_notes/patch_notes_*.md found no files (the glob is vacuous)", notes.isNotEmpty())
        val out = linkedMapOf<String, String>()
        notes.forEach { f ->
            val paragraphs = decimatorParagraphs(f.readText())
            if (paragraphs.isNotEmpty()) out["docs/patch_notes/${f.name} decimation paragraphs"] = paragraphs
        }
        val fragment = File(projectRoot, "memory/proposed/patch_note_fragment_unfolded_descent.md")
        if (fragment.exists()) out["memory/proposed/${fragment.name} decimator entry"] = fragmentEntry(fragment.readText())
        out
    }

    /**
     * TA1 (what tested): Builds the scoped decimator text of each of the three G3 surfaces (Entry VII's decimator
     *   passage; the two `PipelineStage("DECIMATION")` blocks of the pipeline card; architecture.md's DSD->PCM
     *   variant section), asserts each is non-trivial and names the
     *   decimator, and asserts none contains a forbidden phrase (case-insensitive, whitespace-collapsed).
     * TA2 (user-observable): A listener reading the Codex, the pipeline card or the architecture
     *   canon is never told that decimation is transparent, lossless, pristine, inaudible or audible, nor that it is
     *   performed with "minimal signal loss"; the surfaces state what the unit does, not how it sounds.
     * TA3 (semantics): I7 ("a phrase-scan over the G3 file list forbids audibility and taste claims"); D9; L7;
     *   the Codex's own sentence that decimation "is a lossy filter" (the truth the old sentence contradicted);
     *   `charter.I`.
     */
    @Test
    fun `no G3 surface makes an audibility or taste claim about the decimator`() {
        scoped.forEach { (file, scopedText) ->
            assertTrue("$file: the scoped text is non-trivial (${scopedText.length} chars)", scopedText.length > 30)
            assertTrue("$file: the scoped text names the decimator", scopedText.contains("decimat", ignoreCase = true))
            val hits = violations(scopedText)
            assertTrue("$file carries forbidden phrase(s): $hits", hits.isEmpty())
        }
    }

    /**
     * TA1 (what tested): Feeds [violations] the pre-G3 Entry VII sentence (the "mutant": the old text) and asserts
     *   it reports both "mathematically convert" and "minimal signal loss"; feeds one fixture per forbidden phrase
     *   (upper-case, and one split across a line break) and asserts each is reported; feeds a clean sentence of
     *   the true register and asserts it is not.
     * TA2 (user-observable): The scan above cannot pass vacuously: had the old claim stayed in Entry VII, the scan
     *   would have failed on it, so a listener is protected from its return.
     * TA3 (semantics): I7; the TA2 charter requirement that a guard be proven to bite.
     */
    @Test
    fun `the scan bites on the old sentence and on every forbidden phrase`() {
        val old = violations(OLD_SENTENCE)
        assertTrue("the old sentence must trip 'mathematically convert'", "mathematically convert" in old)
        assertTrue("the old sentence must trip 'minimal signal loss'", "minimal signal loss" in old)

        FORBIDDEN.forEach { phrase ->
            assertTrue("fixture for '$phrase' must be reported", phrase in violations("The decimator is $phrase, they say.".uppercase()))
        }
        assertTrue(
            "a phrase split by a line break is still caught",
            "minimal signal loss" in violations("with minimal\n   signal loss."),
        )
        assertFalse(
            "a clean statement of the unit's work is not reported",
            violations("The decimator is a lossy filter that discards information above the new Nyquist.").isNotEmpty(),
        )
    }

    /**
     * TA1 (what tested): Feeds [decimatorParagraphs] a patch-note fixture whose decimator bullet list carries
     *   "audible" and whose unrelated paragraph carries "pristine", and asserts the decimator paragraph is extracted and
     *   reported while the unrelated paragraph is not extracted; feeds [fragmentEntry] a fragment fixture whose
     *   preamble quote names "audibility" and whose entry carries "transparent", and asserts the preamble is outside the
     *   scope, the entry is inside it and reported, and a fragment without the heading throws. Asserts the real patch-note
     *   glob is non-empty and (when present) the real fragment is in the scan.
     * TA2 (user-observable): A listener reading the release's patch notes is not told the decimator is audible,
     *   transparent or the like: had the dispatch been written with such a claim, the scan would have failed on it,
     *   and the fragment's own warning text cannot cause a false alarm that would invite loosening the scan.
     * TA3 (semantics): I7 (second half, the close extension to the patch notes and the fragment); the TA2 charter
     *   requirement that a guard be proven to bite; G3's rule that the scan is scoped to the decimator's own passages.
     */
    @Test
    fun `the patch-note scope extracts the decimator paragraphs and the fragment entry and bites`() {
        val note = "Opening vocative.\n\nThe pristine streaming of tracks is unchanged.\n\n" +
            "**The Sovereign Decimator**\n- The decimator is audible on the quietest passages.\n- The delay is removed.\n"
        val extracted = decimatorParagraphs(note)
        assertTrue("the decimator paragraph is extracted", extracted.contains("The decimator is audible"))
        assertFalse("the unrelated paragraph is outside the scope", extracted.contains("pristine"))
        assertTrue("the extracted decimator paragraph is reported", "audib" in violations(extracted))

        val fragment = "# Fragment\n\n> Barred by L4: audibility, taste.\n\n**The Sovereign Decimator**\n- The stage is transparent.\n"
        val entry = fragmentEntry(fragment)
        assertFalse("the preamble quote is outside the scope", entry.contains("audibility"))
        assertTrue("the fragment entry is reported", "transparent" in violations(entry))
        assertTrue("the preamble quote alone would have tripped a whole-file scan", "audib" in violations(fragment))
        assertTrue("a fragment without its heading is refused", runCatching { fragmentEntry("# Fragment without its heading") }.isFailure)

        assertTrue("the real patch-note glob finds notes", patchNoteSurfaces.keys.any { it.startsWith("docs/patch_notes/patch_notes_") })
        if (File(projectRoot, "memory/proposed/patch_note_fragment_unfolded_descent.md").exists()) {
            assertTrue("the real fragment is in the scan", patchNoteSurfaces.keys.any { it.contains("patch_note_fragment_unfolded_descent") })
        }
    }

    /**
     * TA1 (what tested): Builds a source-text fixture shaped like `CodexScreen.kt`'s Entry VII call, carrying the OLD
     *   sentence inside concatenated literals with Kotlin escapes (a `\u2019` apostrophe and a line break between
     *   literals), runs it through the REAL extractor ([CodexEntrySevenText.extractEntry] and `passageOf`), and
     *   asserts the extracted passage contains the old sentence and that [violations] then reports it; asserts a
     *   comment-only line carrying the phrase in the fixture is NOT extracted.
     * TA2 (user-observable): The scan reads what the Codex renders: had the old sentence sat in Entry VII in the
     *   source's own literal form, the extractor would have delivered it to the scan, so the scan could not be blind
     *   to it through an extraction gap.
     * TA3 (semantics): I7; the Veritas Logis P2-4 (extractor bite); the TA2 requirement that a guard be proven to bite.
     */
    @Test
    fun `the real extractor delivers the old sentence from an Entry VII source fixture`() {
        val fixture = "        item {\n" +
            "        CodexEntry(\n" +
            "            \"VII. On DSD Transport\",\n" +
            "            \"Three paths are known.\\n\\n\" +\n" +
            "                // \"a comment line: pristine\" +\n" +
            "                \"PCM decimation: the DSD stream is decimated to float PCM. \" +\n" +
            "                \"The Sovereign Decimator is a sacred mechanism forged by the Magi to mathematically convert DSD bits to PCM \" +\n" +
            "                \"with minimal signal loss.\\n\\n\" +\n" +
            "                \"The decimator\\u2019s rate is fixed.\",\n" +
            "        )\n" +
            "        }\n"
        val passage = CodexEntrySevenText.passageOf(CodexEntrySevenText.extractEntry(fixture))
        assertTrue("the extractor delivered the old sentence", passage.contains(OLD_SENTENCE))
        assertTrue("the decimator\u2019s apostrophe escape was decoded", passage.contains("decimator\u2019s rate"))
        assertFalse("a comment-only line is not extracted", passage.contains("pristine"))
        assertTrue("the scan reports the extracted old sentence", violations(passage).containsAll(listOf("mathematically convert", "minimal signal loss")))
    }
}
