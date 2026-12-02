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

import com.voxmachinaaudio.player.data.sanctum.HeretikaEntryId
import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Drift-detection test for HeretikaScreen's entry title strings.
 *
 * **TA1** — The 7 TOC title strings produced by `heretikaEntryTocTitle(id)` in
 * `HeretikaScreen.kt` match [expectedTocTitles] in document order
 * (Frontispiece, I, II, III, IV, V, VI).
 *
 * **TA2** — The 7 body-header title strings passed to `HeretikaEntryTitle("…")` in
 * `HeretikaScreen.kt` match [expectedBodyTitles] in document order.
 * Both forms are pinned because Frontispiece diverges:
 * TOC uses a period (`"FRONTISPIECE. A Fourth Passage"`) while the body-header uses
 * an em-dash (`"FRONTISPIECE — A Fourth Passage"`). Pinning both forms catches a
 * rename or delimiter swap in either site independently.
 *
 * **TA3** — Exactly 7 titles are extracted from each form — no Entry VII row, no
 * missing entry. A screen-level count guard complementing the sealed-type structural
 * guard in [HeretikaScreenTest] and the exhaustive-`when` compile-time guard in
 * [HeretikaGates.isUnlocked].
 *
 * **TA4** — The roman numerals extracted from the body-header titles are monotonic
 * and complete: I, II, III, IV, V, VI — none missing, none doubled, none out of order.
 *
 * ## Why this test exists alongside [HeretikaScreenTest]
 *
 * [HeretikaScreenTest] pins the `visibleHeretikaEntries()` predicate and the
 * sealed-type list structure. It does NOT touch rendered title strings. A future edit
 * that renames `"I. The Edge of the Eye"` to `"I. The Boundary of the Eye"` passes
 * [HeretikaScreenTest] silently. This test catches that drift between the rendered
 * strings at the two title sites and the hardcoded authoritative lists below.
 *
 * ## Source construct scanned
 *
 * Two regex passes over `HeretikaScreen.kt` (read as a File, same `moduleRoot` /
 * `user.dir` approach as [CodexScreenTitlesTest]):
 *
 * - **TOC form** (`heretikaEntryTocTitle` `when`-body): matches
 *   `-> "…"` lines inside the function. Each case arm ends with a string literal
 *   on the right-hand side of `->`. Pattern:
 *   `-> "(FRONTISPIECE|I+V?|VI?|IV)\.…"` — anchored on the opening quote after `-> `.
 *
 * - **Body-header form** (`HeretikaEntryTitle("…")` call sites): matches the string
 *   literal argument. Pattern: `HeretikaEntryTitle\s*\(\s*"([^"]+)"`.
 *
 * Rite of the Other Account — Gate C.
 */
class HeretikaScreenTitlesTest {

    // The JVM test runner sets user.dir to the module root (app/).
    private val moduleRoot: File get() = File(System.getProperty("user.dir") ?: ".")

    private val heretikaScreenFile: File get() = File(
        moduleRoot,
        "src/main/java/com/voxmachinaaudio/player/ui/screens/HeretikaScreen.kt",
    )

    /**
     * Authoritative TOC titles — verbatim from `heretikaEntryTocTitle(id)` in
     * [HeretikaScreen.kt], in `HeretikaEntryId.ordered` document order.
     * This is intentionally a second copy — the test catches drift between the
     * `when`-arms in the source and this list.
     *
     * Note: Frontispiece uses a **period** in the TOC form:
     * `"FRONTISPIECE. A Fourth Passage"` — distinct from the body-header em-dash form.
     */
    private val expectedTocTitles = listOf(
        "FRONTISPIECE. A Fourth Passage",
        "I. The Edge of the Eye",
        "II. The Depths of the Dark",
        "III. The Seal We Do Not Forge",
        "IV. The Suffered Heresy",
        "V. The Limb That Can Be Cut",
        "VI. The Sealed Vessels",
    )

    /**
     * Authoritative body-header titles — verbatim from `HeretikaEntryTitle("…")`
     * call sites in [HeretikaScreen.kt], in document order.
     * This is intentionally a second copy — the test catches drift between the
     * call-site arguments in the source and this list.
     *
     * Note: Frontispiece uses an **em-dash** in the body-header form:
     * `"FRONTISPIECE — A Fourth Passage"` — distinct from the TOC period form.
     */
    private val expectedBodyTitles = listOf(
        "FRONTISPIECE — A Fourth Passage",
        "I. The Edge of the Eye",
        "II. The Depths of the Dark",
        "III. The Seal We Do Not Forge",
        "IV. The Suffered Heresy",
        "V. The Limb That Can Be Cut",
        "VI. The Sealed Vessels",
    )

    /**
     * The ordered roman numerals that must appear in the body-header titles
     * (Frontispiece excluded from numeral ordering — it is not a roman numeral entry).
     * Monotonicity and completeness are verified against this authoritative sequence.
     */
    private val expectedNumerals = listOf("I", "II", "III", "IV", "V", "VI")

    // ── TA1 — TOC title strings ────────────────────────────────────────────────

    /**
     * Regex-extracts all `-> "…"` right-hand-side string literals from the
     * `heretikaEntryTocTitle` function body and asserts they equal [expectedTocTitles]
     * in document order.
     *
     * Failure mechanism: if any TOC title is renamed, reordered, added, or dropped
     * in `heretikaEntryTocTitle`, the extracted list diverges from [expectedTocTitles]
     * and the assertion fails with a diff showing both sides.
     */
    @Test
    fun `heretikaEntryTocTitle_strings_match_expectedTocTitles_in_document_order`() {
        val source = heretikaScreenFile.readText()

        // Isolate the heretikaEntryTocTitle function body to prevent false matches
        // from identical-looking strings elsewhere in the file (e.g., hint copy,
        // body prose, or HeretikaEntryTitle call sites).
        //
        // Strategy: extract the substring between the function's opening `{` and its
        // closing `}`, then scan only that region.
        //
        // The function signature is:
        //   private fun heretikaEntryTocTitle(id: HeretikaEntryId): String = when (id) {
        // followed by exactly 7 `-> "…"` case arms and a closing `}`.
        val tocFunctionRegion = extractFunctionBody(source, "heretikaEntryTocTitle")
            ?: error(
                "heretikaEntryTocTitle function body not found in HeretikaScreen.kt. " +
                    "If the function was renamed or inlined, update this test accordingly.",
            )

        // Match `-> "captured title"` — the right-hand side of each `when` arm.
        // The arrow `->` is always followed by optional whitespace then the string literal.
        val tocArmRegex = Regex("""->\s+"([^"]+)"""")
        val extracted = tocArmRegex.findAll(tocFunctionRegion)
            .map { it.groupValues[1] }
            .toList()

        assertEquals(
            "heretikaEntryTocTitle when-arms in HeretikaScreen.kt must match expectedTocTitles " +
                "exactly in document order.\n" +
                "expectedTocTitles has ${expectedTocTitles.size} entries; extracted ${extracted.size}.\n" +
                "Update expectedTocTitles whenever a TOC title is added, removed, or renamed.",
            expectedTocTitles,
            extracted,
        )
    }

    // ── TA2 — Body-header title strings ───────────────────────────────────────

    /**
     * Regex-extracts all `HeretikaEntryTitle("…")` call-site arguments from
     * `HeretikaScreen.kt` in document order and asserts they equal [expectedBodyTitles].
     *
     * Failure mechanism: if any `HeretikaEntryTitle(…)` argument is renamed, reordered,
     * added, or dropped, the extracted list diverges from [expectedBodyTitles] and the
     * assertion fails with a diff showing both sides.
     */
    @Test
    fun `heretikaEntryTitle_callSite_strings_match_expectedBodyTitles_in_document_order`() {
        val source = heretikaScreenFile.readText()

        // Match HeretikaEntryTitle("captured title") — the single string literal argument.
        // The composable signature is:
        //   private fun HeretikaEntryTitle(title: String)
        // and call sites always pass a string literal directly:
        //   HeretikaEntryTitle("FRONTISPIECE — A Fourth Passage")
        //   HeretikaEntryTitle("I. The Edge of the Eye")
        //   …
        val bodyTitleRegex = Regex("""HeretikaEntryTitle\s*\(\s*"([^"]+)"""")
        val extracted = bodyTitleRegex.findAll(source)
            .map { it.groupValues[1] }
            .toList()

        assertEquals(
            "HeretikaEntryTitle(\"…\") call sites in HeretikaScreen.kt must match expectedBodyTitles " +
                "exactly in document order.\n" +
                "expectedBodyTitles has ${expectedBodyTitles.size} entries; extracted ${extracted.size}.\n" +
                "Update expectedBodyTitles whenever a HeretikaEntryTitle argument is added, removed, or renamed.",
            expectedBodyTitles,
            extracted,
        )
    }

    // ── TA3 — Exact count: 7 titles, no VII ────────────────────────────────────

    /**
     * Asserts that exactly 7 TOC titles are emitted by `heretikaEntryTocTitle` —
     * no more (no Entry VII row), no fewer (no missing entry).
     *
     * This is a screen-level count guard. The sealed-type structural guard in
     * [HeretikaScreenTest] and the exhaustive-`when` compile-time guard in
     * `HeretikaGates.isUnlocked` cover the data layer; this guard covers the
     * rendered-title surface independently.
     */
    @Test
    fun `heretikaEntryTocTitle_emits_exactly_7_titles_no_VII`() {
        val source = heretikaScreenFile.readText()

        val tocFunctionRegion = extractFunctionBody(source, "heretikaEntryTocTitle")
            ?: error("heretikaEntryTocTitle function body not found in HeretikaScreen.kt.")

        val tocArmRegex = Regex("""->\s+"([^"]+)"""")
        val count = tocArmRegex.findAll(tocFunctionRegion).count()

        assertEquals(
            "heretikaEntryTocTitle must emit exactly 7 titles (Frontispiece + I–VI). " +
                "Found $count. A count != 7 indicates an entry was added or dropped. " +
                "Entry VII is a doctrinal violation (campaign doc §No Entry VII).",
            7,
            count,
        )
    }

    /**
     * Asserts that exactly 7 `HeretikaEntryTitle("…")` call sites exist in
     * `HeretikaScreen.kt` — no more, no fewer.
     */
    @Test
    fun `heretikaEntryTitle_callSites_number_exactly_7_no_VII`() {
        val source = heretikaScreenFile.readText()

        val bodyTitleRegex = Regex("""HeretikaEntryTitle\s*\(\s*"([^"]+)"""")
        val count = bodyTitleRegex.findAll(source).count()

        assertEquals(
            "HeretikaEntryTitle(\"…\") must be called exactly 7 times in HeretikaScreen.kt " +
                "(Frontispiece + I–VI). Found $count. " +
                "Entry VII is a doctrinal violation (campaign doc §No Entry VII).",
            7,
            count,
        )
    }

    // ── TA4 — Numeral monotonicity and completeness ────────────────────────────

    /**
     * Extracts the roman numeral prefix from each body-header title (excluding
     * Frontispiece, which carries no roman numeral) and asserts:
     * - exactly 6 numeral entries (I through VI)
     * - they appear in the expected monotonic order: I, II, III, IV, V, VI
     * - none is missing, doubled, or out of sequence
     *
     * Failure mechanism: reordering entry composables in `HeretikaScreen.kt` (e.g.
     * swapping Entry III and Entry IV body composables) changes the document-order
     * extraction sequence and fails this assertion before it reaches any user.
     */
    @Test
    fun `bodyHeader_numerals_are_monotonic_and_complete_I_through_VI`() {
        val source = heretikaScreenFile.readText()

        val bodyTitleRegex = Regex("""HeretikaEntryTitle\s*\(\s*"([^"]+)"""")
        val allTitles = bodyTitleRegex.findAll(source)
            .map { it.groupValues[1] }
            .toList()

        // Strip Frontispiece (first entry — starts with "FRONTISPIECE") to isolate
        // the roman-numeral entries.
        val numeralTitles = allTitles.filter { !it.startsWith("FRONTISPIECE") }

        // Extract the leading numeral token ("I", "II", …) from each title.
        // Titles are in the form "I. …", "II. …", etc.
        val numeralPrefix = Regex("""^([IVX]+)\.""")
        val extractedNumerals = numeralTitles.map { title ->
            val match = numeralPrefix.find(title)
            requireNotNull(match) {
                "Body-header title \"$title\" does not start with a roman numeral prefix " +
                    "followed by a period. All I–VI entries must follow the \"<numeral>. <name>\" form."
            }
            match.groupValues[1]
        }

        assertEquals(
            "Roman numeral prefixes extracted from HeretikaEntryTitle call sites must be " +
                "exactly $expectedNumerals in document order. " +
                "A mismatch indicates a reorder, addition, or deletion of an entry composable.",
            expectedNumerals,
            extractedNumerals,
        )
    }

    // ── TA5 — Sealed-type reflection pin (campaign doc §Gate C MUST) ─────────────

    /**
     * The mandated Gate C reflection guard (campaign doc §Gate C; Forge World debugger P2).
     * Catches a drift neither the explicit-set guard in [HeretikaGatesTest] nor the
     * exhaustive-`when` in [HeretikaGates.isUnlocked] can: a new [HeretikaEntryId] subtype
     * added to the sealed interface (and given an `isUnlocked` `when` branch) but FORGOTTEN
     * from `ordered` — it would compile and silently never render.
     *
     * (a) `sealedSubclasses.size == ordered.size` — every declared subtype is in `ordered`.
     * (b) `ordered.toSet() == sealedSubclasses.mapNotNull { it.objectInstance }.toSet()` —
     *     every entry is an `object` (a parametered-class implementation has a null
     *     `objectInstance` and would drop from the right-hand set, failing the equality).
     *     All [HeretikaEntryId] implementations MUST be `object` per its KDoc constraint;
     *     this pin enforces that convention at test time.
     */
    @Test
    fun `sealedType_ordered_matches_reflection_of_all_sealed_objects`() {
        val declaredSubtypes = HeretikaEntryId::class.sealedSubclasses
        assertEquals(
            "Every HeretikaEntryId sealed subtype must appear in `ordered` — a new subtype " +
                "added to the interface but omitted from `ordered` renders nothing. " +
                "Add it to BOTH (campaign doc §No Entry VII / §Progressive Reveal).",
            declaredSubtypes.size,
            HeretikaEntryId.ordered.size,
        )
        val objectInstances = declaredSubtypes.mapNotNull { it.objectInstance }.toSet()
        assertEquals(
            "`ordered` must equal the set of all sealed-object instances. A mismatch means " +
                "either a non-`object` implementation (null objectInstance — forbidden per " +
                "HeretikaEntryId KDoc) or an entry missing from `ordered`.",
            HeretikaEntryId.ordered.toSet(),
            objectInstances,
        )
    }

    // ── Helper ─────────────────────────────────────────────────────────────────

    /**
     * Extracts the body of a `private fun <functionName>(…)` or
     * `private fun <functionName>(…): <type> = when (…)` function from [source]
     * by scanning for the first `{` after the function name and finding its matching `}`.
     *
     * Returns the content BETWEEN the outer braces (exclusive), or `null` if the
     * function name is not found in the source.
     *
     * This is used to isolate the `heretikaEntryTocTitle` function body so that
     * regex patterns scanning for `-> "…"` do not accidentally match similar-looking
     * constructs elsewhere in the file (e.g., `heretikaEntryTocPrefix` or hint copy).
     */
    private fun extractFunctionBody(source: String, functionName: String): String? {
        val nameIndex = source.indexOf("fun $functionName(")
        if (nameIndex == -1) return null

        val braceOpen = source.indexOf('{', nameIndex)
        if (braceOpen == -1) return null

        var depth = 1
        var i = braceOpen + 1
        while (i < source.length && depth > 0) {
            when (source[i]) {
                '{' -> depth++
                '}' -> depth--
            }
            i++
        }
        return if (depth == 0) source.substring(braceOpen + 1, i - 1) else null
    }
}
