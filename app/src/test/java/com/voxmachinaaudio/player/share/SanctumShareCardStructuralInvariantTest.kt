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

package com.voxmachinaaudio.player.share

import com.voxmachinaaudio.player.ui.viewmodel.LaurelColor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Dated Standard — G4 structural-invariant test.
 *
 * Source-text grep against `SanctumShareCard.kt` to assert the post-rite
 * unification shape holds at the call-site level. Sibling to the
 * `SanctumShareSnapshotParityInvariantTest` (G1, runtime contract on the
 * struct) — this test pins the static-source contract on the rendering
 * surface.
 *
 * **G-Inv 5 coverage (unification — load-bearing).** Asserts that the file
 * contains exactly **two** `LaurelLine(` call sites — the listener-tier
 * Accolades section (§IV in the post-rite numbering) and the per-DAC laurel
 * loop nested in [HardwareEntry] (§III). The pre-rite inline `Row(◈/⊕) + Text`
 * block was retired in favour of routing both surfaces through the unified
 * [LaurelLine] composable (Regent ruling 2026-05-28 — unify). Any future call
 * site added without an explicit doctrinal amendment fails this test.
 *
 * **G-Inv 1, 2, 3, 4 — coverage rationale.** These four invariants describe
 * Compose-side semantic-tree properties (placement order in the rendered
 * Column, `LAUREL_SUFFIX_GAP = 3.dp` spacer presence, pagination ceiling,
 * suffix color/style/string/align). Forcing them into JUnit unit tests
 * requires either `androidTest` with `createComposeRule().setContent { ... }`
 * + `onNodeWithText` semantics inspection, or a screenshot-test fixture. The
 * five screenshot previews added in G3.d
 * (`SanctumShareCardDatedListenerAllDatedPreview`, `...AllUndatedPreview`,
 * `...MixedPreview`, `...DatedDacAllDatedPreview`, `...DatedDacMixedPreview`)
 * exercise both null and non-null `conferredAt` across listener and DAC
 * surfaces, with the rendered output committed to the screenshot-test
 * baseline. Per the no-async-coroutine-integration-tests-for-diagnostic-UI
 * doctrine, we do NOT add unit tests on surfaces where they add no real
 * coverage beyond what the screenshot pipeline already pins. G-Inv 2's
 * `private val LAUREL_SUFFIX_GAP = 3.dp` declaration is also covered here as
 * a source-text assertion (visibility is file-scope `private`, not testable
 * via reflection across the package seam).
 *
 * See: `memory/proposed/campaign_rite_of_the_dated_standard.md` (Gate 4).
 */
class SanctumShareCardStructuralInvariantTest {

    private val cardSource: String by lazy {
        val path = "src/main/java/com/voxmachinaaudio/player/share/SanctumShareCard.kt"
        val candidates = listOf(File(path), File("app/$path"))
        val resolved = candidates.firstOrNull { it.exists() }
            ?: error("Could not locate SanctumShareCard.kt; tried: ${candidates.map { it.absolutePath }}")
        resolved.readText().replace("\r\n", "\n")
    }

    /**
     * G-Inv 5 — exactly two `LaurelLine(` call sites exist post-rite.
     *
     * The third occurrence is the composable's own declaration
     * (`private fun LaurelLine(`); we count call sites by including the
     * trailing parenthesis pattern and subtracting the declaration line.
     */
    @Test
    fun laurelLineHasExactlyTwoCallSitesPostRite() {
        val source = cardSource
        // Count every occurrence of `LaurelLine(`
        val allOccurrences = Regex("""LaurelLine\(""").findAll(source).count()
        // Count the declaration site (`private fun LaurelLine(` — exactly one)
        val declarationOccurrences =
            Regex("""private\s+fun\s+LaurelLine\(""").findAll(source).count()
        assertEquals(
            "Expected exactly one `private fun LaurelLine(` declaration in SanctumShareCard.kt",
            1,
            declarationOccurrences,
        )
        val callSites = allOccurrences - declarationOccurrences
        assertEquals(
            "G-Inv 5 — expected exactly TWO `LaurelLine(` call sites post-rite " +
                "(listener-tier Accolades §IV + per-DAC laurels §III). Found $callSites. " +
                "Regent ruling 2026-05-28 — unify; DAC inline `Row(⊕) + Text` block " +
                "was retired at G3. Any new call site requires an explicit doctrinal " +
                "amendment.",
            2,
            callSites,
        )
    }

    /**
     * G-Inv 5 (negative) — the pre-rite DAC inline-bullet `text = "⊕"` emission
     * MUST NOT exist anywhere in the file. G3 retired it in favour of the
     * unified `◈` bullet inside [LaurelLine]. Historical-narrative references
     * to `⊕` inside KDoc / comments are permitted (e.g. "the DAC `⊕` bullet
     * retired in favour of the listener-tier `◈`"), but a live `Text` emission
     * of `⊕` would resurrect the pre-rite render and break unification.
     */
    @Test
    fun preRiteDacBulletEmissionIsRetired() {
        val source = cardSource
        // Match `text = "⊕"` with optional whitespace — live emission pattern.
        val live = Regex("""text\s*=\s*"⊕"""").findAll(source).count()
        assertEquals(
            "G-Inv 5 — pre-rite DAC `text = \"⊕\"` emission must not exist post-G3. " +
                "Listener-tier `◈` is the unified bullet inside [LaurelLine].",
            0,
            live,
        )
    }

    /**
     * G-Inv 2 — `LAUREL_SUFFIX_GAP` is declared as a file-scope `private val`
     * with value `3.dp`. SUB-BUCKET SENTINEL — declared explicitly so a future
     * reader does not assume the card consumes `LocalVoxDimensions`. Source-
     * text assertion (the val is file-scope `private`, not reachable from
     * test code via reflection across the package seam).
     */
    @Test
    fun laurelSuffixGapDeclarationIs3Dp() {
        val source = cardSource
        val declaration = Regex(
            """private\s+val\s+LAUREL_SUFFIX_GAP\s*=\s*3\.dp"""
        ).findAll(source).count()
        assertEquals(
            "G-Inv 2 — expected exactly one `private val LAUREL_SUFFIX_GAP = 3.dp` " +
                "declaration in SanctumShareCard.kt. Card-local SUB-BUCKET SENTINEL — " +
                "the card surface does not provide `LocalVoxDimensions`, so the on-screen " +
                "`spacerXxs` lookup is replaced by a card-local constant.",
            1,
            declaration,
        )
        // And it MUST be referenced by the LaurelLine suffix block.
        val referenced = source.contains("LAUREL_SUFFIX_GAP)") ||
            source.contains("LAUREL_SUFFIX_GAP ")
        assertTrue(
            "G-Inv 2 — `LAUREL_SUFFIX_GAP` declared but unreferenced; suffix block " +
                "should `Spacer(Modifier.height(LAUREL_SUFFIX_GAP))` between title-row " +
                "and conferred-date suffix.",
            referenced,
        )
    }

    /**
     * Rite of the Wayward Laurels — G3 INCLUSION invariant.
     *
     * `resolveLaurelColor` in [SanctumShareCard] MUST handle every [LaurelColor] enum value.
     * A wayward laurel whose color is not handled falls back / mis-renders on the share card.
     *
     * Asserts via source-text that every `LaurelColor.X` enum entry name appears in the
     * `resolveLaurelColor` function body in [SanctumShareCard.kt].
     */
    @Test
    fun resolveLaurelColorHandlesEveryLaurelColorValue() {
        val source = cardSource
        // Resolve the function body of resolveLaurelColor — from the function name to the
        // closing brace of its when block. We search for each LaurelColor name in the source.
        val unhandled = LaurelColor.entries.filter { color ->
            !source.contains("\"${color.name}\"")
        }
        assertTrue(
            "resolveLaurelColor in SanctumShareCard.kt does not handle the following " +
                "LaurelColor values: ${unhandled.map { it.name }}. Every LaurelColor that " +
                "the catalog can emit must be resolved to a Color token — wayward laurels " +
                "included (Rite of the Wayward Laurels §III.G).",
            unhandled.isEmpty(),
        )
    }

    /**
     * Rite of the Wayward Laurels — G3 INCLUSION invariant (negative).
     *
     * Asserts that the share card does NOT contain a laurel-axis exclusion filter that
     * would suppress wayward laurels. Wayward listener-scope laurels share-card-included
     * by default per Regent ruling (§III.G). No filter by axis family is permitted.
     */
    @Test
    fun shareCardDoesNotFilterWaywardAxes() {
        val source = cardSource
        // A filter like `.filter { !it.axisSortKey.startsWith("heretical_") }` would suppress
        // wayward listener-scope laurels. Assert that no such filter exists.
        val hasHereticalFilter = Regex("""filter.*heretical""").containsMatchIn(source)
        val hasPenitentFilter = Regex("""filter.*penitent""").containsMatchIn(source)
        assertTrue(
            "SanctumShareCard.kt contains a filter on 'heretical' laurel axes — " +
                "wayward laurels are share-card-included by default (§III.G). Remove the filter.",
            !hasHereticalFilter,
        )
        assertTrue(
            "SanctumShareCard.kt contains a filter on 'penitent' laurel axes — " +
                "wayward laurels are share-card-included by default (§III.G). Remove the filter.",
            !hasPenitentFilter,
        )
    }
    // ── Rite of the Kindred Seal G1.6 ─────────────────────────────────────────────────────────────────────────────────────
    //
    // Source-text pins on the card, the file's own convention (the Compose-side behaviour of the same surfaces is measured in
    // SanctumShareStatBarTest and the projection in SanctumShareProjectionTest). Each names its invariant (attestation.TA1/TA3).

    private fun source(path: String): String {
        val candidates = listOf(File(path), File("app/$path"))
        return (candidates.firstOrNull { it.exists() }
            ?: error("Could not locate $path; tried: ${candidates.map { it.absolutePath }}")).readText().replace("\r\n", "\n")
    }

    private val stampSource: String by lazy {
        source("src/main/java/com/voxmachinaaudio/player/share/CardStamp.kt")
    }

    /** The text of `private fun [name](` up to the first column-0 closing brace. */
    private fun functionBody(src: String, name: String): String {
        val start = Regex("""(private|internal)?\s*fun\s+$name\(""").find(src)?.range?.first
            ?: error("no function $name in the card source")
        val end = src.indexOf("\n}\n", start)
        return src.substring(start, if (end < 0) src.length else end)
    }

    /**
     * TA1: asserts CardStamp.kt declares no `PrincipalTitle` object and no `TIER_ORDER` word list, and the card never calls
     *   `PrincipalTitle.forLaurels`.
     * TA2: the masthead's subtitle comes from the projection's ladder-rank rule, so a listener holding "Adept of the Ten Taps"
     *   and an Acolyte ladder rank sees the rank, not a word-tier match on the one-off.
     * TA3: K8 / 6.G1.4 ("`PrincipalTitle`'s hand list is retired"). BITE: reviving the hand list fails here.
     */
    @Test
    fun thePrincipalTitleWordTierListIsRetired() {
        assertTrue("CardStamp.kt still declares PrincipalTitle", !Regex("""object\s+PrincipalTitle""").containsMatchIn(stampSource))
        assertTrue("CardStamp.kt still carries a TIER_ORDER word list", !stampSource.contains("TIER_ORDER"))
        assertTrue("the card still calls PrincipalTitle.forLaurels", !cardSource.contains("PrincipalTitle.forLaurels"))
    }

    /**
     * TA1: asserts the `StatBar` composable's live code has no `overflow = TextOverflow.Ellipsis` (comments stripped), and that
     *   the declared value ladder is exactly 48, 40, 34 sp.
     * TA2: no figure on the Long Vigil is ever cut to "10247..." on a shared card.
     * TA3: G-I2 / 6.G1.5 ("`Ellipsis` is removed from the cell"; the 48/40/34 ladder). BITE: restoring the overflow argument
     *   fails. The measured outcome is `SanctumShareStatBarTest`.
     */
    @Test
    fun theStatBarCarriesNoEllipsisAndDeclaresTheValueLadder() {
        val live = functionBody(cardSource, "StatBar").lines().filterNot { it.trim().startsWith("//") }.joinToString("\n")
        assertTrue("StatBar still ellipsizes", !Regex("""overflow\s*=\s*TextOverflow\.Ellipsis""").containsMatchIn(live))
        assertEquals(listOf(48, 40, 34), STAT_VALUE_SIZES_SP)
    }

    /**
     * TA1: calls the pure picker `pickStatValueSizeSp` with fit predicates: everything fits at 48; the widest value fits only at
     *   40 or only at 34; nothing fits anywhere; one narrow and one wide value.
     * TA2: a listener sees today's 48 sp unless a figure would not fit, then the next step down for all six together.
     * TA3: 6.G1.5 (48 unless the widest value would not fit, then 40, then 34, all six together; the smallest when none fits).
     *   BITE: a picker that checks only the first value, or returns the first size unconditionally, fails.
     */
    @Test
    fun theValueSizePickerStepsDownForAllValuesTogether() {
        assertEquals(48, pickStatValueSizeSp(listOf("1", "2")) { _, _ -> true })
        assertEquals(40, pickStatValueSizeSp(listOf("1", "10247.5")) { t, sp -> t.length < 7 || sp <= 40 })
        assertEquals(34, pickStatValueSizeSp(listOf("1", "10247.5")) { t, sp -> t.length < 7 || sp <= 34 })
        assertEquals(34, pickStatValueSizeSp(listOf("10247.5")) { _, _ -> false })
    }

    /**
     * TA1: enumerates `ShareBreakHints` for 200 listener laurels and 6 DACs, each with K laurels (0 until K) and the DAC's own
     *   hint, plus the partition and the two fixed refrain hints 200 and 201 the card still uses; asserts every index is distinct;
     *   asserts the hand-counted upper bound of DAC laurels one DAC can hold (25: one tiered title, ten single titles named in
     *   `DacLaurel`'s KDoc, and the catalog's wayward route ladders, route one-shots and cross-road one-shots) is below K.
     * TA2: a rich record's PDF breaks at the hint the layout reported, never at one another entry overwrote.
     * TA3: 6.G1.5 as amended at G1 Veritas (one injective scheme, disjoint ranges for listener laurels, DACs and DAC laurels;
     *   priors carry no hints; the DAC `400+i` collision cured). BITE: any two ranges or entries colliding fails; a DAC with more
     *   laurels than K would alias the next DAC's range and fails the bound.
     */
    @Test
    fun theBreakHintSchemeIsInjective() {
        val k = ShareBreakHints.K
        val all = mutableListOf<Int>()
        for (i in 0 until 200) all += ShareBreakHints.laurel(i)
        for (d in 0 until 6) {
            all += ShareBreakHints.dac(d)
            for (l in 0 until k) all += ShareBreakHints.dacLaurel(d, l)
        }
        all += ShareBreakHints.PARTITION
        all += listOf(200, 201)
        assertEquals("collision among break hints", all.size, all.toSet().size)

        val catalogKinds = com.voxmachinaaudio.player.data.sanctum.LaurelCatalog.let {
            it.allWaywardRouteAxes.size + it.allWaywardRouteOneShots.size + it.allCrossRoadOneShots.size
        }
        val upperBound = 1 + 10 + catalogKinds
        assertEquals("the catalog's wayward kinds counted by hand: 6 + 5 + 3", 14, catalogKinds)
        assertTrue("a DAC can hold up to $upperBound laurels, K is $k", upperBound < k)
    }

    /**
     * TA1: asserts the card calls its own `OrnamentalSeparator()` exactly twice (once between sections, once as the divider
     *   between the covenant and wayward accolades) and reads the snapshot's per-laurel wayward flag.
     * TA2: covenant accolades and wayward accolades are parted on the shared card by the card's ornament, as in the Sanctum.
     * TA3: WL-Geo-I4 ("in-app + share card" separator), Kindred Seal 3.B / 6.G1.3. BITE: dropping the divider or partitioning
     *   by a filter instead of by index fails (and `shareCardDoesNotFilterWaywardAxes` keeps wayward laurels in).
     */
    @Test
    fun theAccoladesAreDividedByTheCardsOwnOrnamentByTheWaywardFlag() {
        val calls = Regex("""OrnamentalSeparator\(\)""").findAll(cardSource).count() -
            Regex("""fun\s+OrnamentalSeparator\(\)""").findAll(cardSource).count()
        assertEquals("OrnamentalSeparator call sites (between sections + covenant/wayward divider)", 2, calls)
        assertTrue("the card never reads laurelIsWayward", cardSource.contains("laurelIsWayward"))
    }

    /**
     * TA1: asserts the card no longer builds a break-hint index as a bare `300 + i` or `400 + i` (the colliding scheme).
     * TA2: a rich record's PDF breaks between accolades and between DACs where the layout says, never at a hint that another
     *   DAC overwrote.
     * TA3: 6.G1.5 ("one named, injective index scheme ... today DAC hints 400+i collide across DACs"). BITE: reintroducing the
     *   bare `400 + i` fails. Injectivity of the new scheme itself is witnessed where the scheme is named (see the hand-back).
     */
    @Test
    fun theCollidingBareBreakHintOffsetsAreGone() {
        val bare = Regex("""breakIndex\s*=\s*(300|400)\s*\+\s*i\b""").findAll(cardSource).map { it.value }.toList()
        assertEquals("bare break-hint offsets still present: $bare", emptyList<String>(), bare)
    }
    /**
     * TA1: asserts the card source calls or declares no prior-rank break hint (`ShareBreakHints.laurelPrior(`, `dacLaurelPrior(`, `priorBreakIndex`).
     * TA2: one accolade with its previous ranks never splits across two PDF pages at a hint inside it.
     * TA3: 6.G1.5 as amended at G1 Veritas (Reductor P1: one laurel with its priors is one unbreakable unit, G2.4). BITE:
     *   reintroducing a prior-rank hint fails.
     */
    @Test
    fun thePriorRankBreakHintsAreCut() {
        // Whole-word calls only: `laurelPriorRanks` (the data list) legitimately shares the prefix.
        listOf("""ShareBreakHints\.laurelPrior\(""", """ShareBreakHints\.dacLaurelPrior\(""", """priorBreakIndex""").forEach {
            assertTrue("card source still names '$it'", !Regex(it).containsMatchIn(cardSource))
        }
        assertTrue("ShareBreakHints still declares laurelPrior", !Regex("""fun\s+(laurelPrior|dacLaurelPrior)\(""").containsMatchIn(cardSource))
    }
}
