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

import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.math.BigDecimal

/**
 * Rite of the Unfolded Descent, Gate 3 ("truth"), invariant I7 (first half) - the FIGURE PIN of the decimator
 * passage of Codex Entry VII ("On DSD Transport").
 *
 * Every figure the passage quotes is read out of its SOURCE CONSTANT in `dsd_decimator_plans.generated.h`
 * (`kPlans[]`, `kRates[]`, and the scalar `constexpr int` limits) at test time, never restated here as a literal,
 * and compared with the words of Entry VII in `CodexScreen.kt`. The JVM cannot load the native library, so the
 * constants are parsed from the header text; the mechanism is that of [CodexCreedFigurePinTest] (reads
 * `ShapedBitSources.native(...)` and `.source(...)`, takes the entry's literals with Kotlin escapes decoded, and
 * compares). The Entry VII reader is [CodexEntrySevenText] (one `CodexEntry("VII. On DSD Transport", ...)` call).
 *
 * The `DecimatorPlan` field names are read from the header's own `struct DecimatorPlan` and zipped with each
 * `kPlans` row, so a reordered or inserted field cannot silently shift a figure.
 *
 * THE FIGURE TABLE is [figures]: each row is a label, the source constant it derives from, and the rendering
 * that must stand in the passage. A figure added to the Codex is added there, as a derivation from the parsed
 * constants, and nowhere else. The "no unpinned figure" guard then requires every numeral of the passage to
 * belong to some row (or to a `DSD<n>` rate name that `kRates` carries).
 *
 * | Figure                         | Source constant                         |
 * |--------------------------------|-----------------------------------------|
 * | DSD64 ceiling, 352.8 kHz       | `kRates[DSD64].outHz` / 1000            |
 * | DSD128 ceiling, 705.6 kHz      | `kRates[DSD128].outHz` / 1000           |
 * | stage-count range, "two to four"| min/max of `kPlans[].stageCount`       |
 * | "it holds one fixed arrangement"| `kPlanCount` == distinct `kPlans[].ratio`, every `kRates.ratio` planned |
 * | "taking in twice the output rate"| `kPlans[].stageRatio[stageCount-1]` == 2 for every plan |
 * | "within a fraction of one sample"| max abs `kPlans[].alignResidualFrames` < 1               |
 * | architecture.md "(8, 16, ...; 2, 2, 3, 3 and 4 stages)" | `kPlans[].ratio` and `stageCount`, rendered |
 *
 * NAMED STRUCTURAL EXEMPTIONS (number-bearing words that define or name, not figures): "one-bit" (DSD's
 * definition), "make one output sample" (it defines the decimation ratio), "the first reads" (stage position), "first targets" (the order of attempts in the Source Matching paragraph),
 * "the one format" (the Wide paragraph of the entry). Everything else number-bearing must be pinned: numerals,
 * cardinals zero..twenty, ordinals first..tenth, "twice", "half", "thrice", as whole words.
 *
 * Unpinned prose (structure, not numeric): byte-at-a-time table lookup, linear phase, fixed coefficients, the
 * head trim after each seek, the tail release. *
 * UNPINNED PROSE (structure, not numeric): byte tables, linear phase, frozen coefficients, whole-number-of-bits
 * delay, head trim and tail flush; and the structural "one-bit" (DSD's definition), exempted by name in the guard.
 * The one-plan-per-ratio claim is covered by the header-parse coherence test and re-asserted by `onePlanPerRatio`.
 *
 * Attestation standard for every test below: `Doctrine/test_attestation_charter.md`. Governing: campaign
 * `campaign_rite_of_the_unfolded_descent.md` section 5 G3 and invariant I7; D9; F-UD-H (the name "Sovereign
 * Decimator" kept); L7 (first principles, no peer named or described as ours).
 */
class CodexDecimatorFigurePinTest {

    private val plansHeader = ShapedBitSources.native("dsd_decimator_plans.generated.h").replace("\r\n", "\n")
    private val passage: String get() = CodexEntrySevenText.decimatorPassage

    // ---- the header parse -------------------------------------------------------------------------------------

    private class Plan(val fields: Map<String, String>) {
        fun int(name: String): Int = fields.getValue(name).toInt()
        fun double(name: String): Double = fields.getValue(name).toDouble()
    }

    private class Rate(val name: String, val dsdHz: Int, val outHz: Int, val ratio: Int, val delaySeconds: Double)

    /** The `struct DecimatorPlan` member names in declaration order (`type name;` or `type name[N];`, trailing comments dropped). */
    private val planFieldNames: List<String> by lazy {
        val body = plansHeader.substringAfter("struct DecimatorPlan {").substringBefore("\n};")
        val names = body.lines().map { it.substringBefore("//").trim() }.filter { it.endsWith(";") }.map {
            Regex("""([A-Za-z_][A-Za-z0-9_]*)(?:\[[^\]]*\])?;$""").find(it)?.groupValues?.get(1)
                ?: throw AssertionError("a DecimatorPlan member the pin cannot name: $it")
        }
        assertTrue("the DecimatorPlan struct parse found too few members (${names.size})", names.size >= 15)
        names
    }

    /** Splits [text] at commas of nesting depth 0 (braces count as nesting), each piece trimmed. */
    private fun splitTopLevel(text: String): List<String> {
        val out = ArrayList<String>()
        var depth = 0
        val cur = StringBuilder()
        for (c in text) {
            when {
                c == '{' -> { depth++; cur.append(c) }
                c == '}' -> { depth--; cur.append(c) }
                c == ',' && depth == 0 -> { out.add(cur.toString().trim()); cur.setLength(0) }
                else -> cur.append(c)
            }
        }
        if (cur.isNotBlank()) out.add(cur.toString().trim())
        return out
    }

    /** The top-level `{ ... }` rows of an array initialiser whose text starts at [from] (just after its opening brace). */
    private fun rowsOf(from: Int): List<String> {
        val rows = ArrayList<String>()
        var depth = 0
        var start = -1
        var i = from
        while (i < plansHeader.length) {
            val c = plansHeader[i]
            if (c == '{') { if (depth == 0) start = i + 1; depth++ }
            if (c == '}') {
                if (depth == 0) break
                depth--
                if (depth == 0) rows.add(plansHeader.substring(start, i))
            }
            i++
        }
        return rows
    }

    private val plans: List<Plan> by lazy {
        val open = Regex("""kPlans\[kPlanCount\]\s*=\s*\{""").find(plansHeader)
            ?: throw AssertionError("kPlans[] not found in dsd_decimator_plans.generated.h (the pin cannot pin a constant it cannot read)")
        val result = rowsOf(open.range.last + 1).map { row ->
            val cells = splitTopLevel(row.lines().joinToString(" ") { it.substringBefore("//") })
            assertEquals("a kPlans row has one cell per DecimatorPlan member", planFieldNames.size, cells.size)
            Plan(planFieldNames.zip(cells).toMap())
        }
        assertEquals("kPlans carries kPlanCount rows", scalar("kPlanCount"), result.size)
        result
    }

    private val rates: List<Rate> by lazy {
        val open = Regex("""kRates\[kRateCount\]\s*=\s*\{""").find(plansHeader)
            ?: throw AssertionError("kRates[] not found in dsd_decimator_plans.generated.h")
        val result = rowsOf(open.range.last + 1).map { row ->
            val c = splitTopLevel(row)
            assertEquals("a kRates row is {name, dsdHz, outHz, ratio, delaySeconds}", 5, c.size)
            Rate(c[0].trim('"'), c[1].toInt(), c[2].toInt(), c[3].toInt(), c[4].toDouble())
        }
        assertEquals("kRates carries kRateCount rows", scalar("kRateCount"), result.size)
        result
    }

    /** A scalar `constexpr int NAME = N;` of the header. */
    private fun scalar(name: String): Int {
        val m = Regex("""constexpr\s+int\s+$name\s*=\s*(-?\d+)""").find(plansHeader)
            ?: throw AssertionError("native constant $name not found (the pin cannot pin a constant it cannot read)")
        return m.groupValues[1].toInt()
    }

    private fun plansByRatio(): Map<Int, Plan> = plans.associateBy { it.int("ratio") }

    private fun rate(name: String): Rate = rates.firstOrNull { it.name == name }
        ?: throw AssertionError("kRates has no row named $name")

    // ---- renderings -------------------------------------------------------------------------------------------

    /** A decimal without trailing zeros and without exponent: 352800 / 1000 -> "352.8", 705600 / 1000 -> "705.6". */
    private fun plain(value: Double): String = BigDecimal(value.toString()).stripTrailingZeros().toPlainString()

    private fun kHz(hz: Int): String = plain(hz / 1000.0)

    private class Figure(val label: String, val source: String, val rendering: String)

    /**
     * THE FIGURE TABLE. Each row: what the figure is, the constant it comes from, and the exact rendering that must
     * stand in the decimator passage. Derived from the parsed constants; no literal restates a header value.
     */
    private val figures: List<Figure> by lazy {
        listOf(
            Figure("DSD64 output ceiling", "kRates[DSD64].outHz", "${kHz(rate("DSD64").outHz)} kHz"),
            Figure("DSD128 output ceiling", "kRates[DSD128].outHz", "${kHz(rate("DSD128").outHz)} kHz"),
            Figure(
                "stage-count range", "min/max of kPlans[].stageCount",
                "of ${word(plans.minOf { it.int("stageCount") })} to ${word(plans.maxOf { it.int("stageCount") })} stages",
            ),
            Figure("one plan per ratio", "kPlanCount == distinct kPlans[].ratio", "it holds ${word(onePlanPerRatio())} fixed arrangement"),
            Figure("last stage ratio", "kPlans[].stageRatio[stageCount-1]", "taking in ${lastStageWord()} the output rate"),
            Figure("alignment residual", "max |kPlans[].alignResidualFrames| < 1", "to within a fraction of ${word(residualBelowOne())} sample"),
        )
    }

    /** STRUCTURAL EXEMPTIONS: number-bearing phrases that define or name, and are not figures. Each is listed in the class KDoc. */
    private val exemptions = listOf("make one output sample", "the first reads", "first targets", "the one format", "one-bit")

    private val numberWords = listOf(
        "zero", "one", "two", "three", "four", "five", "six", "seven", "eight", "nine", "ten", "eleven", "twelve",
        "thirteen", "fourteen", "fifteen", "sixteen", "seventeen", "eighteen", "nineteen", "twenty",
    )

    private val ordinalWords = listOf("first", "second", "third", "fourth", "fifth", "sixth", "seventh", "eighth", "ninth", "tenth")

    private fun word(n: Int): String = numberWords.getOrNull(n) ?: throw AssertionError("no number word for $n in the pin's map")

    /** Plans per ratio: asserts kPlanCount == distinct ratios == plans.size and every kRates ratio has a plan; returns 1. */
    private fun onePlanPerRatio(): Int {
        val distinct = plans.map { it.int("ratio") }.toSet()
        assertEquals("kPlanCount equals the distinct ratios", scalar("kPlanCount"), distinct.size)
        assertEquals("no ratio has two plans", plans.size, distinct.size)
        assertTrue("every kRates ratio has a plan", rates.all { it.ratio in distinct })
        return plans.size / distinct.size
    }

    /** "twice" when every plan's last stage ratio is 2 (the sharp stage taking in twice the output rate). */
    private fun lastStageWord(): String {
        val last = plans.map { p ->
            val cells = splitTopLevel(p.fields.getValue("stageRatio").trim('{', '}')).map { it.toInt() }
            cells[p.int("stageCount") - 1]
        }.toSet()
        assertEquals("every plan's last stage ratio is the same", 1, last.size)
        assertEquals("the Codex says 'twice'; the last stage ratio must be 2", 2, last.single())
        return "twice"
    }

    /** 1 when the largest |alignResidualFrames| over kPlans is below one sample ("a fraction of one sample"). */
    private fun residualBelowOne(): Int {
        val max = plans.maxOf { kotlin.math.abs(it.double("alignResidualFrames")) }
        assertTrue("max |alignResidualFrames| = $max must be below one frame", max < 1.0)
        return 1
    }

    /** Number-bearing tokens of [text]: numerals, English cardinals, ordinals, "twice", "half", "thrice" (whole words); `DSD<n>` names carried by kRates removed first. */
    private fun numeralsOf(text: String): List<String> {
        var rest = text
        rates.forEach { rest = rest.replace(it.name, " ") }
        val words = (numberWords + ordinalWords + listOf("twice", "half", "thrice")).joinToString("|")
        // Raw string: the boundary is the regex word boundary (backslash-b), never a literal backspace byte.
        val pattern = Regex("""\d+(?:\.\d+)?|\b(?:""" + words + """)\b""", RegexOption.IGNORE_CASE)
        return pattern.findAll(rest).map { it.value.lowercase() }.toList()
    }

    /** The guard: the number-bearing tokens left in [text] once every figure rendering and structural exemption is removed. */
    private fun unpinnedIn(text: String): List<String> {
        var rest = text
        figures.forEach { rest = rest.replace(it.rendering, " ") }
        exemptions.forEach { rest = rest.replace(it, " ") }
        return numeralsOf(rest)
    }

    // ---- the tests --------------------------------------------------------------------------------------------

    /**
     * TA1 (what tested): Parses `kPlans[]` of `dsd_decimator_plans.generated.h` field by field (names read from
     *   `struct DecimatorPlan`) and `kRates[]`; asserts the row counts equal `kPlanCount` / `kRateCount`, that
     *   every `kRates` ratio has a `kPlans` row, that each plan's `stageCount` equals the number of non-zero
     *   `stageTaps` / `stageRatio` cells and the product of its `stageRatio` cells equals its `ratio`, and that
     *   `dsdHz / outHz` equals the row's `ratio` for every rate.
     * TA2 (user-observable): The pin cannot pass on a mis-parse: a Codex figure checked against a shifted or
     *   missing cell would be a figure checked against nothing; a listener reading the Codex is protected by a
     *   parse that has itself been proven coherent with the engine's own rate table.
     * TA3 (semantics): I7 ("every displayed decimator figure is tied by test to the generated constants"); the
     *   `charter.I` fidelity-truth law (no "probably fine" across a seam).
     */
    @Test
    fun `the header parse is coherent before any figure is pinned to it`() {
        val byRatio = plansByRatio()
        assertEquals("one plan per ratio", plans.size, byRatio.size)
        rates.forEach { r ->
            val p = byRatio[r.ratio] ?: throw AssertionError("${r.name}: no kPlans row for ratio ${r.ratio}")
            assertEquals("${r.name}: dsdHz / outHz is the ratio", r.ratio, r.dsdHz / r.outHz)
            assertEquals("${r.name}: dsdHz divides evenly", 0, r.dsdHz % r.outHz)
            val ratioCells = splitTopLevel(p.fields.getValue("stageRatio").trim('{', '}')).map { it.toInt() }
            val tapCells = splitTopLevel(p.fields.getValue("stageTaps").trim('{', '}')).map { it.toInt() }
            assertEquals("${r.name}: stageCount = non-zero stageRatio cells", p.int("stageCount"), ratioCells.count { it != 0 })
            assertEquals("${r.name}: stageCount = non-zero stageTaps cells", p.int("stageCount"), tapCells.count { it != 0 })
            assertEquals("${r.name}: the stage ratios multiply to the plan ratio", r.ratio, ratioCells.filter { it != 0 }.fold(1) { a, b -> a * b })
        }
    }

    /**
     * TA1 (what tested): Extracts the `CodexEntry("VII. On DSD Transport", ...)` call's concatenated literals
     *   (Kotlin escapes decoded) and asserts the decimator passage is non-trivial and that every row of the figure
     *   table ([figures]) -- each rendering derived from a parsed `dsd_decimator_plans.generated.h` constant --
     *   stands verbatim in the passage.
     * TA2 (user-observable): A listener reading "On DSD Transport" is told the output ceilings and figures that the
     *   Engine's decimator tables truly carry; a retuned plan or rate row cannot leave the Codex quoting a figure
     *   the unit no longer has.
     * TA3 (semantics): I7; D9; F-UD-H (the name kept; the figures are the truth beneath it); `charter.I`.
     */
    @Test
    fun `every figure the decimator passage quotes is the generated constant's`() {
        assertTrue("the decimator passage is non-trivial", passage.length > 400)
        figures.forEach { f ->
            assertTrue(
                "the passage must carry '${f.rendering}' (${f.label}, from ${f.source})",
                passage.contains(f.rendering),
            )
        }
    }

    /**
     * TA1 (what tested): Takes every numeral of the decimator passage (the `DSD<n>` rate names that `kRates`
     *   carries removed first) and asserts each is a numeral of some rendering in the figure table; also asserts the
     *   `DSD<n>` names the passage uses are all rows of `kRates`.
     * TA2 (user-observable): No figure can enter the Codex's decimator account unpinned: a numeral added to the
     *   prose without a derivation from the generated constants fails here, and a DSD rate the Engine does not
     *   carry cannot be named.
     * TA3 (semantics): I7 ("every displayed decimator figure is tied by test"); the creed pin's own discipline
     *   (a figure is pinned to its constant, never restated); `charter.I`.
     */
    @Test
    fun `no numeral of the decimator passage is unpinned`() {
        val unpinned = unpinnedIn(passage)
        assertTrue("number-bearing tokens in the decimator passage with no figure-table row: $unpinned", unpinned.isEmpty())
        val named = Regex("""DSD\d+""").findAll(passage).map { it.value }.toSet()
        val carried = rates.map { it.name }.toSet()
        assertTrue("DSD rates named in the passage but absent from kRates: ${named - carried}", carried.containsAll(named))
    }

    /** A fixture of the G3 passage's shape: every figure phrase the real passage carries, for the guard-bite tests. */
    private fun fixturePassage(): String =
        "The Sovereign Decimator is the Engine's own filter cascade. For each decimation ratio, the count of DSD bits that " +
            "make one output sample, it holds one fixed arrangement of two to four stages: the first reads the one-bit " +
            "stream a byte at a time, and the last sets the sharp edge of the passband, taking in twice the output rate. " +
            "The delay is trimmed to within a fraction of one sample. The Wide paragraph brings every track to the one format. " +
            "DSD64 reaches 352.8 kHz and DSD128 705.6 kHz."

    /**
     * TA1 (what tested): Runs the guard function [unpinnedIn] over a fixture of the passage's shape and over
     *   mutants of it: the clean fixture yields no unpinned token; "of two to five stages" yields "five" (and the
     *   stage-count rendering no longer stands in the text); "a fifth stage" yields "fifth"; "thrice the output rate"
     *   yields "thrice"; a numeral "3" yields "3"; and the word "listener" yields nothing (the word boundary: "ten"
     *   inside "listener" is not a number).
     * TA2 (user-observable): The guard of the Codex's decimator figures cannot be vacuous. A figure changed or added
     *   in the prose (a fifth stage, a thrice rate) fails the pin, so the listener is never told a number the
     *   generated tables do not carry; and ordinary words are not mistaken for numbers.
     * TA3 (semantics): I7; the TA2 requirement that a guard be proven to bite; the Veritas P0 (a literal backspace
     *   byte had silently emptied the word half of the guard).
     */
    @Test
    fun `the figure guard bites on mutated passages and respects the word boundary`() {
        val clean = fixturePassage()
        assertEquals("the clean fixture leaves nothing unpinned", emptyList<String>(), unpinnedIn(clean))

        val stages = figures.first { it.label == "stage-count range" }.rendering
        assertTrue("the fixture carries the stage-count rendering", clean.contains(stages))
        val five = clean.replace(stages, "of two to five stages")
        assertTrue("two-to-five trips the guard", "five" in unpinnedIn(five))
        assertFalse("two-to-five no longer carries the pinned rendering", five.contains(stages))

        assertTrue("a fifth stage trips the guard", "fifth" in unpinnedIn("$clean It adds a fifth stage."))
        val thrice = clean.replace("twice the output rate", "thrice the output rate")
        assertTrue("thrice trips the guard", "thrice" in unpinnedIn(thrice))
        assertTrue("a numeral trips the guard", "3" in unpinnedIn("$clean A 3 stage plan."))
        assertEquals("the word boundary: 'listener' is not 'ten'", emptyList<String>(), unpinnedIn("The listener hears what the file carries."))
    }

    // ---- architecture.md -------------------------------------------------------------------------------------

    private fun architectureSection(): String {
        val root = ShapedBitSources.mainRoot.absoluteFile.parentFile!!.parentFile!!.parentFile!!.parentFile!!
        val arch = java.io.File(root, "Doctrine/architecture.md").readText().replace("\r\n", "\n")
        val from = arch.indexOf("- DSD\u2192PCM variant:")
        val to = arch.indexOf("### Integer Passthrough")
        assertTrue("architecture.md DSD->PCM variant section not found", from >= 0 && to > from)
        return arch.substring(from, to)
    }

    /**
     * TA1 (what tested): Renders the ratio list and the stage-count list from `kPlans` (in table order: "8, 16, 32,
     *   64, 128" and "2, 2, 3, 3 and 4") and asserts the DSD->PCM section of `Doctrine/architecture.md` carries
     *   "(<ratios>; <stages> stages)" verbatim; the lists are never restated in the test.
     * TA2 (user-observable): The architecture canon's account of the decimator's plans (the ratio and the number of
     *   stages of each) is the account the generated tables give; a retuned plan cannot leave the canon stale.
     * TA3 (semantics): I7 and the Veritas Juris P2 (architecture.md figures pinned); `charter.I`.
     */
    @Test
    fun `the architecture canon's plan list is the table's`() {
        val ratios = plans.map { it.int("ratio") }.joinToString(", ")
        val counts = plans.map { it.int("stageCount") }
        val stages = counts.dropLast(1).joinToString(", ") + " and " + counts.last()
        val expected = "($ratios; $stages stages)"
        assertTrue("architecture.md must carry '$expected'", architectureSection().contains(expected))
    }
}
