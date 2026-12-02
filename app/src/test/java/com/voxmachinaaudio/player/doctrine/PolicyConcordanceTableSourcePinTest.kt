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

import com.voxmachinaaudio.player.common.FidelityPolicy
import com.voxmachinaaudio.player.common.isHeretical
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Concordant Postures, G3 (the record): the **Policy Concordance** table in `Doctrine/architecture.md` is a
 * claim about production code, so it is checked against production code. A cited function that is renamed or deleted, a
 * `FidelityPolicy` value with no column, or a PENDING row left in the table turns this class red. Attestation standard:
 * `Doctrine/test_attestation_charter.md`. Pattern: the doctrine-reading tests in this package (project root resolved from
 * the working directory) joined to the `*SourceGrepTest` comment-stripped scan.
 */
class PolicyConcordanceTableSourcePinTest {

    private val usbPolicyColumns = listOf("WIDE", "SOURCE_MATCHING", "BIT_PERFECT", "MODULATED_DSD")

    private fun projectRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            if (File(dir, "Doctrine/architecture.md").isFile) return dir
            dir = dir.parentFile
        }
        error("Doctrine/architecture.md not found from CWD")
    }

    /** One parsed table: header cells (markup stripped) and body rows as cell lists. */
    private data class Table(val header: List<String>, val rows: List<List<String>>)

    private fun cells(line: String): List<String> =
        line.trim().removePrefix("|").removeSuffix("|").split("|").map { it.trim() }

    private fun plain(cell: String): String = cell.replace("*", "").replace("`", "").trim()

    /**
     * The first pipe table after the heading that names "Policy Concordance". Null when the heading or the table is absent.
     * The table ends at the first non-pipe line after it begins. Only table rows are ever scanned: the prose around the
     * table backticks non-functions on purpose.
     */
    private fun parseConcordance(markdown: String): Table? {
        val lines = markdown.lines()
        val headingAt = lines.indexOfFirst { it.trimStart().startsWith("#") && it.contains("Policy Concordance") }
        if (headingAt < 0) return null
        val tableLines = lines.drop(headingAt + 1)
            .dropWhile { !it.trimStart().startsWith("|") }
            .takeWhile { it.trimStart().startsWith("|") }
        if (tableLines.size < 3) return null
        return Table(cells(tableLines[0]).map(::plain), tableLines.drop(2).map(::cells)) // line 1 is the |---| rule
    }

    private fun concordance(): Table =
        parseConcordance(File(projectRoot(), "Doctrine/architecture.md").readText())
            ?: error("no 'Policy Concordance' heading followed by a table in architecture.md")

    /**
     * Cites in the "Deciding function(s)" column of the table rows: `name` / `name()` (bare) or `Owner.name` (dotted).
     * Returned as raw strings.
     */
    private fun citedFunctions(table: Table): Set<String> {
        val col = table.header.indexOfFirst { it.startsWith("Deciding function", ignoreCase = true) }
        assertTrue("no 'Deciding function' column in ${table.header}", col >= 0)
        val cite = Regex("""`([A-Za-z_][A-Za-z0-9_]*(?:\.[A-Za-z_][A-Za-z0-9_]*)?)(?:\(\))?`""")
        return table.rows.flatMap { row ->
            assertEquals("row width must match the header: $row", table.header.size, row.size)
            cite.findAll(row[col]).map { it.groupValues[1] }.toList()
        }.toSet()
    }

    private fun mainRoot(): File {
        val base = "app/src/main/java/com/voxmachinaaudio/player"
        return File(projectRoot(), base).takeIf { it.isDirectory } ?: error("$base not found")
    }

    /** Blanks line comments and block comments (KDoc included) in ONE left-to-right pass that consumes strings (raw triple-quoted included)
     *  and char literals whole, so a comment opener inside one opens nothing, and a line comment is never read for a block opener. */
    private fun stripComments(text: String): String =
        Regex("""\x22{3}[\s\S]*?\x22{3}|\x22[^\x22\\\n]*+(?:\\.[^\x22\\\n]*+)*+\x22|'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/""")
            .replace(text) { if (it.value.startsWith("/")) "" else it.value }

    private fun mainCode(): List<String> =
        mainRoot().walkTopDown().filter { it.isFile && it.extension == "kt" }.map { stripComments(it.readText()) }.toList()

    private val modifiers =
        """(?:(?:public|private|internal|protected|inline|suspend|operator|infix|tailrec|override|open|abstract|final|external)\s+)*"""

    private fun funDecl(name: String) =
        Regex("""\b${modifiers}fun\s+(?:<[^>]*>\s*)?(?:[\w.<>?, ]+\.)?${Regex.escape(name)}\s*\(""")

    /** The braced body of `object|class|interface Owner`, or null when Owner is declared in none of the given code. */
    private fun ownerBody(owner: String, code: List<String>): String? {
        val head = Regex("""\b(?:object|class|interface)\s+${Regex.escape(owner)}\b""")
        for (text in code) {
            val m = head.find(text) ?: continue
            val open = text.indexOf('{', m.range.last)
            if (open < 0) continue
            var depth = 0
            for (i in open until text.length) {
                if (text[i] == '{') depth++
                if (text[i] == '}' && --depth == 0) return text.substring(open, i + 1)
            }
        }
        return null
    }

    /** Bare `name`: a `fun name` anywhere. Dotted `Owner.name`: a `fun name` inside Owner's declaration body. */
    private fun declares(cite: String, code: List<String>): Boolean {
        if ('.' !in cite) return code.any { funDecl(cite).containsMatchIn(it) }
        val body = ownerBody(cite.substringBefore('.'), code) ?: return false
        return funDecl(cite.substringAfter('.')).containsMatchIn(body)
    }

    private fun policyColumns(table: Table): Set<String> {
        val names = FidelityPolicy.entries.map { it.name }.toSet()
        return table.header.filter { it in names }.toSet()
    }

    /**
     * TA1 (what tested): every backticked cite in the "Deciding function(s)" column of the Policy Concordance table is declared
     *   in `app/src/main` (comments stripped): a bare `name` as `fun name` (modifiers and receivers admitted), a dotted
     *   `Owner.name` as `fun name` inside Owner's declaration body; and the table cites at least one function.
     * TA2 (user-observable): the record the Council reads to learn which function decides a posture's behaviour names real
     *   functions; a rename or deletion cannot leave the doctrine pointing at nothing, so no listener-facing decision is
     *   reasoned about from a stale cite.
     * TA3 (semantics): Concordant Postures G3 ("checked by a source-scan pin that every cited function name exists");
     *   `architecture.md` Policy Concordance. FAILS when a cited function is renamed or deleted, or when the table is absent.
     */
    @Test
    fun `every function cited in the policy concordance table is declared in production code`() {
        val cited = citedFunctions(concordance())
        assertTrue("the concordance table must cite deciding functions", cited.size >= 40)
        val code = mainCode()
        val missing = cited.filter { !declares(it, code) }
        assertTrue("cited but not declared as `fun` under app/src/main: $missing", missing.isEmpty())
    }

    /**
     * TA1 (what tested): the table's header carries a Base column and exactly one column for each USB policy (WIDE,
     *   SOURCE_MATCHING, BIT_PERFECT, MODULATED_DSD), once each, and no wayward-policy column.
     * TA2 (user-observable): the record shows, for each posture the listener can choose, what decides it, and which base
     *   (live / session / classified-under) the decision reads; a missing column would hide a posture's behaviour.
     * TA3 (semantics): Concordant Postures G3 (Base column, one column per policy); charter XI rider naming the four USB
     *   policies. FAILS when a policy column or the Base column is missing or duplicated.
     */
    @Test
    fun `the concordance table has a Base column and one column per USB policy`() {
        val header = concordance().header
        assertTrue("Base column missing from $header", header.any { it.equals("Base", ignoreCase = true) })
        for (policy in usbPolicyColumns) {
            assertEquals("column $policy must appear exactly once in $header", 1, header.count { it == policy })
        }
        assertEquals(usbPolicyColumns.toSet(), policyColumns(concordance()))
    }

    /**
     * TA1 (what tested): no row of the table mentions PENDING.
     * TA2 (user-observable): the record states only decided behaviour; the Council is never sent to an open question as if it
     *   were a rule.
     * TA3 (semantics): Concordant Postures G3 ("keeping only rows that carry a decision (no PENDING rows)").
     *   FAILS when any row cell contains PENDING (case-insensitive) or the table has no rows.
     */
    @Test
    fun `the concordance table holds no PENDING row`() {
        val table = concordance()
        assertTrue("the table must have body rows", table.rows.isNotEmpty())
        val pending = table.rows.filter { row -> row.any { it.contains("PENDING", ignoreCase = true) } }
        assertTrue("PENDING rows are forbidden: $pending", pending.isEmpty())
    }

    /**
     * TA1 (what tested): the table's policy columns equal `FidelityPolicy.entries` minus the wayward pair (`isHeretical()`:
     *   HERETICAL, PENITENT), read reflectively; a new non-wayward enum value with no column fails here.
     * TA2 (user-observable): every posture the listener can choose appears in the record; a new creed cannot ship with its
     *   decisions undocumented.
     * TA3 (semantics): Concordant Postures G3 (cross-linked from `FidelityPolicyEnumExhaustivenessTest`, Reductor P2); charter
     *   XI rider (the wayward pair is governed by its own doctrine). FAILS when the column set and the enum's USB values differ.
     */
    @Test
    fun `the concordance policy columns equal the FidelityPolicy USB values`() {
        val usbValues = FidelityPolicy.entries.filter { !it.isHeretical() }.map { it.name }.toSet()
        assertEquals("the pinned column list itself must track the enum", usbValues, usbPolicyColumns.toSet())
        assertEquals(
            "a FidelityPolicy value with no concordance column (or a column with no value)",
            usbValues,
            policyColumns(concordance()),
        )
        assertEquals(setOf("HERETICAL", "PENITENT"), FidelityPolicy.entries.filter { it.isHeretical() }.map { it.name }.toSet())
    }

    /** The newest policy-axis rider block in the charter: from the LAST line opening with "**Policy-axis rider" to the next bold or # heading. */
    private fun newestPolicyAxisRider(charter: String): String? {
        val lines = charter.lines()
        val start = lines.indexOfLast { it.trimStart().startsWith("**Policy-axis rider") }
        if (start < 0) return null
        val rest = lines.drop(start + 1)
        val end = rest.indexOfFirst { it.startsWith("**") || it.startsWith("#") }
        return (listOf(lines[start]) + (if (end < 0) rest else rest.take(end))).joinToString("\n")
    }

    /**
     * TA1 (what tested): the newest Charter XI policy-axis rider in `Doctrine/charter.md` (located by the stable heading substring
     *   "Policy-axis rider", last occurrence) names every non-wayward `FidelityPolicy`
     *   value (`entries` filtered by `!isHeretical()`) as a whole word.
     * TA2 (user-observable): the charter's network-refusal law is read as covering every creed the listener can choose; a
     *   new USB creed cannot be left outside the rule by silence.
     * TA3 (semantics): Concordant Postures G3 charter rider ("It names WIDE, SOURCE_MATCHING, BIT_PERFECT and MODULATED_DSD");
     *   Errant (D); the Regent's "Name the four USB values" (D11). FAILS when the rider is absent or a USB value is unnamed.
     */
    @Test
    fun `the newest charter policy-axis rider names every USB FidelityPolicy value`() {
        val rider = newestPolicyAxisRider(File(projectRoot(), "Doctrine/charter.md").readText())
            ?: error("no 'Policy-axis rider' heading in Doctrine/charter.md")
        val unnamed = FidelityPolicy.entries.filter { !it.isHeretical() }
            .filter { !Regex("""\b${it.name}\b""").containsMatchIn(rider) }.map { it.name }
        assertTrue("the charter rider does not name USB value(s): $unnamed", unnamed.isEmpty())
        // control: a rider block missing one value is read as such
        val control = newestPolicyAxisRider("**Policy-axis rider (x)**\n> WIDE SOURCE_MATCHING BIT_PERFECT\n\n**Next**\n MODULATED_DSD")!!
        assertFalse(Regex("""\bMODULATED_DSD\b""").containsMatchIn(control))
    }

    /**
     * TA1 (what tested): the parser and the declaration check discriminate: a synthetic table with a missing MODULATED_DSD
     *   column, a PENDING row, a phantom bare cite and a phantom dotted member is read as such; real declarations
     *   (`isHeretical`, `PassageEligibility.evaluate`) are found, a phantom owner is not, modifiers and receivers are admitted,
     *   and a comment-only mention is not a declaration.
     * TA2 (user-observable): the pins above cannot be green by parsing nothing; their red conditions are proven live.
     * TA3 (semantics): positive-control idiom of `DsdLaneTestMirrorParityTest`; Law XIV (a pin that cannot fail attests
     *   nothing). FAILS when the parser stops seeing columns, rows or cites, or the declaration check accepts a phantom.
     */
    @Test
    fun `the parser and the declaration check discriminate on a synthetic table`() {
        val synthetic = """
            ## Policy Concordance

            | Concern | Base | WIDE | SOURCE_MATCHING | BIT_PERFECT | Deciding function(s) |
            |---|---|---|---|---|---|
            | Render | live | `ignored` | x | y | `isHeretical`, `noSuchDecidingFunctionXyz`, `PassageEligibility.evaluate`, `PassageEligibility.noSuchMemberXyz` |
            | Later | session | PENDING | x | y | `foo` |
        """.trimIndent()
        val table = parseConcordance(synthetic)!!
        assertEquals(listOf("Concern", "Base", "WIDE", "SOURCE_MATCHING", "BIT_PERFECT", "Deciding function(s)"), table.header)
        assertFalse("MODULATED_DSD column absent", "MODULATED_DSD" in table.header)
        assertTrue("a missing column shows in the column set", policyColumns(table) != usbPolicyColumns.toSet())
        assertEquals(2, table.rows.size)
        assertTrue(table.rows.any { row -> row.any { it.contains("PENDING") } })
        val cited = citedFunctions(table)
        assertEquals(
            setOf("isHeretical", "noSuchDecidingFunctionXyz", "PassageEligibility.evaluate", "PassageEligibility.noSuchMemberXyz", "foo"),
            cited,
        )

        val code = mainCode()
        assertEquals(
            "the phantom cites are exactly the undeclared ones",
            setOf("noSuchDecidingFunctionXyz", "PassageEligibility.noSuchMemberXyz", "foo"),
            cited.filter { !declares(it, code) }.toSet(),
        )
        assertTrue(declares("isHeretical", code))
        assertTrue("dotted cite pinned inside its owner", declares("PassageEligibility.evaluate", code))
        assertFalse("dotted cite with a phantom owner", declares("NoSuchOwnerXyz.evaluate", code))
        assertTrue("modifiers admitted", declares("foo", listOf("private fun foo(a: Int) {}")))
        assertTrue("modifiers admitted", declares("bar", listOf("internal inline fun <T> bar(x: T) = x")))
        assertTrue("extension receivers admitted", declares("foo", listOf("fun Bar.foo() = 1")))
        assertFalse("a comment is not a declaration", declares("foo", listOf(stripComments("val x = 1 // fun foo(\n/* fun foo( */"))))
        assertFalse("a name outside the owner is not the owner's", declares("Owner.foo", listOf("object Owner { fun bar() {} }\nfun foo() {}")))
        assertNull(parseConcordance("# Other heading\n\n| a | b |\n|---|---|\n| 1 | 2 |"))
    }
}
