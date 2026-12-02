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

import com.voxmachinaaudio.player.common.MODULATED_DSD_DISPLAY_NAME
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import kotlin.math.log10

/**
 * Rite of the Shaped Bit, Codex Entry VIII ("On the Creed of Modulation") - the FIGURE PIN.
 *
 * Every figure the entry quotes is read out of its SOURCE CONSTANT in the native files at test time
 * (`dsd_modulator_tables.h`, `dsd_modulator.h`), never restated here as a literal, and compared with the
 * words of `CodexBodyCreed` in `CodexScreen.kt`. The JVM cannot load the native library, so the constants
 * are parsed from the source text (precedent: [com.voxmachinaaudio.player.audio.dsd.DsdModulatorSupportCensusTest],
 * which reads the same headers; and [com.voxmachinaaudio.player.ui.components.ModulatedDsdCopyTest], which reads
 * Kotlin source text). The Codex text is read from the SOURCE of `CodexBodyCreed`, not from a composition: only
 * the `append("...")` literals of that one function are taken, with Kotlin escapes decoded, the policy-name
 * interpolation resolved from the one constant, and U+2212 normalised to "-" and U+00B1 to "+-" before any
 * comparison.
 *
 * | Figure                | Source constant                              | Codex words                                   |
 * |-----------------------|----------------------------------------------|-----------------------------------------------|
 * | loop orders           | `kLoops[].order`                             | eighth at DSD64, seventh at DSD128, sixth ... |
 * | coefficient count     | `LoopDesign::b[8]` / `a[8]` sizes            | eight numerator and eight denominator         |
 * | digit count           | max significant digits over every b/a literal| seventeen significant digits                  |
 * | DSD64 b[0]            | the DSD64 row's first b literal              | that exact literal                            |
 * | headroom              | `kHeadroomLinear`                            | one half; -6.02 dB = 20 log10(h)              |
 * | clamp                 | `kInputClamp`                                | +-0.62; 1.9 dB = 20 log10(clamp / h)          |
 * | overload              | `kOverloadThreshold`                         | pass four in magnitude                        |
 * | stage-0 taps          | `kStage0TapsM44` (N = 2M + 1)                | 681 taps                                      |
 * | rational ratio        | `kRationalP` / `kRationalQ`                  | 147 over 80                                   |
 * | rate count            | number of `kLoops` rows                      | five rates                                    |
 *
 * Attestation standard for every test below: `Doctrine/test_attestation_charter.md`. Governing rulings of the
 * Regent (2026-10-25): F-CX-1/2/3 ("F-CX-1 yes (the creed's own confessing entry; Entry II untouched), F-CX-2 (a)
 * after VII in the DSD axis with the renumber, F-CX-3 within this rite before the seal. Draft it."); F-CX-7/8/9
 * ("Good. Go for it."); and on figures: "Can name some technical stuff. Delta Sigma. Few coefficients here and
 * there."
 */
class CodexCreedFigurePinTest {

    private val tables = ShapedBitSources.native("dsd_modulator_tables.h")
    private val header = ShapedBitSources.native("dsd_modulator.h")
    private val codexSource = ShapedBitSources.source("ui/screens/CodexScreen.kt")

    private val bodyFunctionSignature = "private fun CodexBodyCreed()"
    private val nameToken = "\$MODULATED_DSD_DISPLAY_NAME"

    private class LoopRow(val bitRateHz: Long, val order: Int, val b: List<String>, val a: List<String>)

    /** The `kLoops[]` rows of the generated tables, parsed from the source text: rate, order, b literals, a literals. */
    private val loops: List<LoopRow> by lazy {
        val start = Regex("""kLoops\[\]\s*=\s*\{""").find(tables)
            ?: throw AssertionError("kLoops[] not found in dsd_modulator_tables.h (the pin cannot pin a constant it cannot read)")
        val block = tables.substring(start.range.last + 1).substringBefore("\n};")
        val row = Regex("""\{\s*(\d+)LL,\s*(\d+),\s*[0-9.]+,[^\n]*\n\s*\{([^}]*)\},\s*\n\s*\{([^}]*)\}\}""")
        val rows = row.findAll(block).map { m ->
            LoopRow(
                bitRateHz = m.groupValues[1].toLong(),
                order = m.groupValues[2].toInt(),
                b = m.groupValues[3].split(",").map { it.trim() },
                a = m.groupValues[4].split(",").map { it.trim() },
            )
        }.toList()
        assertTrue("the kLoops parse found no rows", rows.isNotEmpty())
        rows
    }

    private fun nativeDouble(source: String, name: String): Double {
        val m = Regex("""\b$name\s*=\s*(-?[0-9]+(?:\.[0-9]+)?)""").find(source)
            ?: throw AssertionError("native constant $name not found (the pin cannot pin a constant it cannot read)")
        return m.groupValues[1].toDouble()
    }

    private fun nativeInt(source: String, name: String): Int = nativeDouble(source, name).toInt()

    private fun structArraySize(member: String): Int {
        val m = Regex("""double\s+$member\[(\d+)\]""").find(tables)
            ?: throw AssertionError("LoopDesign::$member[N] not found in dsd_modulator_tables.h")
        return m.groupValues[1].toInt()
    }

    private val cardinals = mapOf(
        1 to "one", 2 to "two", 3 to "three", 4 to "four", 5 to "five", 6 to "six", 7 to "seven", 8 to "eight",
        9 to "nine", 10 to "ten", 11 to "eleven", 12 to "twelve", 13 to "thirteen", 14 to "fourteen",
        15 to "fifteen", 16 to "sixteen", 17 to "seventeen", 18 to "eighteen", 19 to "nineteen", 20 to "twenty",
    )

    private val ordinals = mapOf(
        1 to "first", 2 to "second", 3 to "third", 4 to "fourth", 5 to "fifth", 6 to "sixth", 7 to "seventh",
        8 to "eighth", 9 to "ninth", 10 to "tenth",
    )

    private fun cardinal(n: Int): String = cardinals[n] ?: throw AssertionError("no cardinal word for $n in the pin's word map")

    private fun ordinal(n: Int): String = ordinals[n] ?: throw AssertionError("no ordinal word for $n in the pin's word map")

    private fun fixed(value: Double, places: Int): String = String.format(Locale.ROOT, "%.${places}f", value)

    private fun db(ratio: Double): Double = 20.0 * log10(ratio)

    /** The body function's raw source text, from its signature to the closing brace in column 0. */
    private val bodyFunctionSource: String by lazy {
        val start = codexSource.indexOf(bodyFunctionSignature)
        assertTrue("$bodyFunctionSignature not found in CodexScreen.kt", start >= 0)
        assertEquals("exactly one $bodyFunctionSignature", start, codexSource.lastIndexOf(bodyFunctionSignature))
        val end = codexSource.indexOf("\n}", start)
        assertTrue("the end of CodexBodyCreed not found", end > start)
        codexSource.substring(start, end)
    }

    /** The entry's words: every `append("...")` literal of `CodexBodyCreed` (comment-only lines blanked), decoded and normalised. */
    private val entryText: String by lazy {
        val code = ShapedBitSources.code(bodyFunctionSource)
        val literal = Regex("""append\("((?:[^"\\]|\\.)*)"\)""")
        val joined = literal.findAll(code).joinToString("") { m ->
            CodexEntrySevenText.decode(m.groupValues[1].replace(nameToken, MODULATED_DSD_DISPLAY_NAME))
        }
        assertTrue("the body extraction found almost no text (${joined.length} chars)", joined.length > 3000)
        joined.replace("\u2212", "-").replace("\u00b1", "+-")
    }

    /**
     * TA1 (what tested): Parses `kLoops[]` of `dsd_modulator_tables.h`; asserts the first two rows are the DSD64
     *   and DSD128 rates and the other rows are the "three rates above", that rows 3-5 share one order, and that
     *   the Codex text carries "<ordinal(order0)> order at DSD64", "<ordinal(order1)> at DSD128" and
     *   "<ordinal(order2)> at the three rates above" with the orders and the count of rates taken from the table.
     * TA2 (user-observable): A listener reading the Codex is told the modulator order of each DSD rate that the
     *   Engine truly runs at that rate; a retuned loop cannot leave the Codex naming an order the unit no longer has.
     * TA3 (semantics): The Regent's F-CX-7 ("Good. Go for it.") and the figures word ("Few coefficients here and
     *   there"); the creed's fidelity-truth law (`charter.I`, no "probably fine" across a seam); a figure is
     *   pinned to its constant, never restated.
     */
    @Test
    fun `the loop orders the Codex names are the orders in the table`() {
        val rows = loops
        assertEquals("the first row is DSD64", 2_822_400L, rows[0].bitRateHz)
        assertEquals("the second row is DSD128", 5_644_800L, rows[1].bitRateHz)
        val upper = rows.drop(2)
        assertEquals("rows 3-5 share one order (the Codex says 'the three rates above')", 1, upper.map { it.order }.distinct().size)
        assertTrue(
            "the Codex's 'the <n> rates above' is the count of rows beyond DSD128",
            entryText.contains("${ordinal(upper.first().order)} at the ${cardinal(upper.size)} rates above"),
        )
        assertTrue(entryText.contains("${ordinal(rows[0].order)} order at DSD64"))
        assertTrue(entryText.contains("${ordinal(rows[1].order)} at DSD128"))
    }

    /**
     * TA1 (what tested): Reads the array sizes of `LoopDesign::b[N]` and `a[N]` and asserts the Codex text carries
     *   "as many as <cardinal(N)> numerator and <cardinal(N)> denominator coefficients"; asserts the largest
     *   significant-digit count over every b/a literal of every `kLoops` row is the count the Codex names
     *   ("<cardinal> significant digits").
     * TA2 (user-observable): The Codex's account of how many coefficients carry a loop filter, and to what
     *   precision, is the account the unit's table gives.
     * TA3 (semantics): The Regent's figures word ("Few coefficients here and there"); the tables header's own
     *   `%.17g` emission rule; `charter.I`.
     */
    @Test
    fun `the coefficient count and the digit count are the table's`() {
        val nb = structArraySize("b")
        val na = structArraySize("a")
        assertTrue(entryText.contains("as many as ${cardinal(nb)} numerator and ${cardinal(na)} denominator coefficients"))

        fun significantDigits(literal: String): Int {
            val mantissa = literal.trimStart('-', '+').substringBefore('e').substringBefore('E').replace(".", "").trimStart('0')
            return if (mantissa.isEmpty()) 1 else mantissa.length
        }
        val digits = loops.flatMap { it.b + it.a }.maxOf { significantDigits(it) }
        assertTrue(entryText.contains("each written to ${cardinal(digits)} significant digits"))
    }

    /**
     * TA1 (what tested): Takes the DSD64 row's first numerator literal from `kLoops[0].b[0]` and asserts that the
     *   exact literal (sign included, after normalising the Codex's U+2212 to "-") appears in the Codex text,
     *   bounded on both sides (not preceded by a digit, a point or a minus sign; not followed by a digit), so a
     *   table literal shortened by its last digit does not match the longer printed one, and a table literal
     *   with its sign flipped (positive in the table, "-" in the Codex) does not match the signed print.
     * TA2 (user-observable): The one coefficient the Codex prints is the true first numerator coefficient of the
     *   DSD64 loop; a listener checking it against the shipped table finds it exact.
     * TA3 (semantics): The Regent's figures word ("Few coefficients here and there"); `charter.I`.
     */
    @Test
    fun `the printed DSD64 numerator coefficient is the table's b0`() {
        val b0 = loops[0].b[0]
        assertEquals("the DSD64 row is first", 2_822_400L, loops[0].bitRateHz)
        // Bounded: a table literal shortened by its last digit(s) is a prefix of the printed one and must not pass;
        // nor may an unsigned literal match inside the printed "-0.64..." (the text is already normalised to "-").
        val bounded = Regex("(?<![-0-9.])" + Regex.escape(b0) + "(?![0-9])")
        assertTrue("the Codex must print exactly $b0", bounded.containsMatchIn(entryText))
    }

    /**
     * TA1 (what tested): Reads `kHeadroomLinear`, `kInputClamp` and `kOverloadThreshold` from `dsd_modulator.h`;
     *   asserts the Codex carries "one half" for h = 0.5, "(<20 log10 h to 2 dp> dB)", "+-<clamp to 2 dp>",
     *   "<20 log10(clamp / h) to 1 dp> dB beyond PCM full scale" and "pass <cardinal(threshold)> in magnitude".
     * TA2 (user-observable): The headroom, the input limit and the overload point the Codex states are the ones
     *   the loop enforces; a listener who trusts "1.9 dB beyond PCM full scale" is trusting the real clamp.
     * TA3 (semantics): The Regent's F-CX-7 ("Good. Go for it."); the Stability, Headroom and Overload clauses of
     *   `dsd_modulator.h`; `charter.I`.
     */
    @Test
    fun `headroom, clamp and overload threshold are the header's`() {
        val h = nativeDouble(header, "kHeadroomLinear")
        val clamp = nativeDouble(header, "kInputClamp")
        val overload = nativeInt(header, "kOverloadThreshold")
        assertEquals("the Codex words 'one half' assume h = 0.5", 0.5, h, 0.0)
        assertTrue(entryText.contains("one half of the one-bit stream's full scale".replace("'", "\u2019")))
        assertTrue(entryText.contains("(${fixed(db(h), 2)} dB)"))
        assertTrue(entryText.contains("+-${fixed(clamp, 2)}"))
        assertTrue(entryText.contains("${fixed(db(clamp / h), 1)} dB beyond PCM full scale"))
        assertTrue(entryText.contains("pass ${cardinal(overload)} in magnitude"))
    }

    /**
     * TA1 (what tested): Reads `kStage0TapsM44` (M) and `kRationalP` / `kRationalQ` from the tables; asserts the
     *   Codex carries "<2M + 1> taps" and "<P> over <Q>", and that the count of `kLoops` rows appears as
     *   "<cardinal(rows)> rates" (the Codex says "each of its five rates").
     * TA2 (user-observable): The front-end filter length, the rational conversion ratio and the number of
     *   rates the Codex names are the ones the Engine runs.
     * TA3 (semantics): The Regent's figures word ("Can name some technical stuff"); the generated tables' own
     *   N = 2M + 1 convention; `charter.I`.
     */
    @Test
    fun `the front end and the rate count are the tables'`() {
        val m = nativeInt(tables, "kStage0TapsM44")
        val taps = 2 * m + 1
        assertTrue(entryText.contains("$taps taps"))
        val p = nativeInt(tables, "kRationalP")
        val q = nativeInt(tables, "kRationalQ")
        assertTrue(entryText.contains("$p over $q"))
        assertTrue(entryText.contains("${cardinal(loops.size)} rates"))
        assertTrue(entryText.contains("at each of its ${cardinal(loops.size)} rates"))
    }

    /**
     * TA1 (what tested): Locates the single `Text("VIII. On the Creed of Modulation", ...)` title in
     *   CodexScreen.kt, takes the source from it to the start of the next `item {` block, and asserts that
     *   `CodexBodyCreed()` is invoked inside that span (the title and its body live in the same `item {}`).
     * TA2 (user-observable): Opening the Codex shows the body of Entry VIII beneath its title; the entry can
     *   never render as a bare title with no creed under it (the body composable defined but never called).
     * TA3 (semantics): The Regent's F-CX-1/2/3 rulings (the entry is inserted after VII and written "before the
     *   seal"); Law XXVII (whole rite, no silent narrowing); the Scrutator seam: title in the `item {}`, body
     *   in a separate composable, the two joined only by this call.
     */
    @Test
    fun `the Entry VIII item invokes CodexBodyCreed beneath its title`() {
        val titles = Regex("""Text\(\s*"VIII\. On the Creed of Modulation"""").findAll(codexSource).toList()
        assertEquals("exactly one inline VIII title Text", 1, titles.size)
        val from = titles.single().range.first
        val nextItem = codexSource.indexOf("\n        item {", from)
        assertTrue("a following item {} exists", nextItem > from)
        val span = codexSource.substring(from, nextItem)
        assertEquals("CodexBodyCreed() is called exactly once inside the VIII item", 1, Regex("""\bCodexBodyCreed\(\)""").findAll(span).count())
    }

    /**
     * TA1 (what tested): Asserts the body function's source carries no literal "DSD Modulated" (the policy's name is
     *   interpolated from the one constant, exactly twice, and the two sentences that carry it read "Under $MODULATED_DSD_DISPLAY_NAME the Engine"
     *   and "$MODULATED_DSD_DISPLAY_NAME makes, and declares"); asserts the five movements, in order, are THE DEPARTURE, THE LOOP,
     *   THE ARGUMENT, THE TERMS, THE CONFESSIONS; asserts the Argument's four load-bearing sentences stand in the entry (the theory
     *   hedge "does not say that the difference is heard ... promises no change at all", the ladder non-generalisation, the cost
     *   beside the gain, and "records the warning, and asserts nothing upon it"); asserts the entry contains none of "better",
     *   "purer", "more natural", "honest" (case-insensitive) and no draft bracket marker (U+27E6).
     * TA2 (user-observable): The creed is named identically to every other surface. Its theory of the DAC's bypassed stages is
     *   never sharpened into a promise of audible benefit: the hedge, the ladder caveat and the cost cannot be silently cut, and
     *   the four promise words are barred from the entry.
     * TA3 (semantics): The Regent's F-CX-3 ("within this rite before the seal") and F-CX-9 (movements, "Good. Go for it.");
     *   G3 Veritas R4 (the name is spelled once: `ModulatedDsdCopyTest`); the Rite of the Argued Creed, F-AC-1 ("Full text is
     *   good.") and F-AC-2 ("keep the clause."), the Regent, 2026-10-26, with L2 of its campaign (theory, never a claim of audible benefit).
     */
    @Test
    fun `the name is interpolated and the movements are five`() {
        val inBody = bodyFunctionSource

        assertFalse("the entry body spells the policy's name literally", inBody.contains("DSD Modulated"))
        assertEquals("the name is interpolated twice", 2, Regex(Regex.escape(nameToken)).findAll(inBody).count())
        assertTrue(entryText.contains("Under $MODULATED_DSD_DISPLAY_NAME the Engine"))
        assertTrue(entryText.contains("$MODULATED_DSD_DISPLAY_NAME makes, and declares"))

        val movements = Regex("""MovementHeader\("([A-Z ]+)"\)""").findAll(inBody).map { it.groupValues[1] }.toList()
        assertEquals(listOf("THE DEPARTURE", "THE LOOP", "THE ARGUMENT", "THE TERMS", "THE CONFESSIONS"), movements)

        // The Argument's ruled hedge, caveat and cost: cut one and the entry stops being theory beside its price.
        listOf(
            "The Engine does not say that the difference is heard, nor that it is to be preferred, and it promises no change at all.",
            "Of ladder designs no such statement holds as a class.",
            "The road has a cost, and it stands beside the gain.",
            "The Engine records the warning, and asserts nothing upon it.",
        ).forEach { sentence -> assertTrue("the Argument must keep: $sentence", entryText.contains(sentence)) }
        // None of the four promise words may enter the creed's theory.
        listOf("better", "purer", "more natural", "honest").forEach { word ->
            assertFalse("the entry must not contain '$word'", entryText.contains(word, ignoreCase = true))
        }
        assertFalse(entryText.contains("\u27e6"))
    }
}
