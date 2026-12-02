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

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.foundation.layout.wrapContentHeight
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.unit.Density
import com.voxmachinaaudio.player.data.sanctum.LaurelCatalog
import com.voxmachinaaudio.player.ui.viewmodel.LongVigilState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.util.Locale

/**
 * Rite of the Kindred Seal, G1 Veritas round: whole-card (composed) proofs that the pure projection tests cannot give, because
 * they are about where things land on the card. Composes the production [SanctumShareCard] at its own density 3 and font scale
 * 2.0 (the harness of [SanctumShareStatBarTest]) and reads real node positions and text layouts under Robolectric NATIVE.
 *
 * Three proofs: (1) the covenant/wayward partition, with each stat line and prior rank under its own laurel (Logis P1-1);
 * (2) the card's Vigil rows equal the Sanctum's own `toDisplayLines` rows 2, 3, 4, 6, 7 (Reductor P2-2); (3) the longest real
 * rank path of the catalog, upper-cased, stands as the principal title whole in at most two lines (Geometricus P1-1).
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [33], qualifiers = "w1080dp-h8000dp-xxhdpi")
class SanctumShareComposedCardTest {

    @get:Rule
    val rule = createAndroidComposeRule<ComponentActivity>()

    private fun prior(label: String) = SanctumShareSnapshot.PriorRank(label, null)

    private fun statsWith(
        laurels: List<String> = emptyList(),
        isWayward: List<Boolean> = emptyList(),
        statLines: List<String> = emptyList(),
        citations: List<String> = emptyList(),
        priors: List<List<SanctumShareSnapshot.PriorRank>> = emptyList(),
        conferredAt: List<Long?> = emptyList(),
        principalTitle: String = "LISTENER",
        tracksStarted: Int = 0,
        wayward: Int = 0,
        calendarNow: Int = 0,
        longest: Long = 0L,
        bpCompletions: Int = 0,
        whole: Int = 1,
    ) = SanctumShareSnapshot.Stats(
        audibleHours = 312.5, daysKindled = 247, tracksHeardWhole = whole,
        calendarStreakBest = 42, bpStreakCurrent = 6, bpStreakBest = 24,
        formatRows = emptyList(), fidelityRows = emptyList(), hardware = emptyList(),
        topAlbums = emptyList(), topArtists = emptyList(), topTracks = emptyList(),
        laurels = laurels,
        laurelCitations = citations,
        laurelConferredAt = conferredAt,
        laurelIsWayward = isWayward,
        laurelStatLines = statLines,
        laurelPriorRanks = priors,
        tracksStarted = tracksStarted,
        waywardWholeTracks = wayward,
        calendarStreakCurrent = calendarNow,
        longestSessionMs = longest,
        bpCompletions = bpCompletions,
        principalTitle = principalTitle,
    )

    private fun compose(stats: SanctumShareSnapshot.Stats) {
        val snapshot = SanctumShareSnapshot(name = "Marti", issued = 1716307200L, stats = stats)
        rule.setContent {
            CompositionLocalProvider(LocalDensity provides Density(CARD_DENSITY, CARD_FONT_SCALE)) {
                Box(Modifier.requiredWidth(CARD_WIDTH_DP).wrapContentHeight(Alignment.Top, unbounded = true)) {
                    SanctumShareCard(snapshot = snapshot)
                }
            }
        }
        rule.waitForIdle()
    }

    private fun nodes(text: String) =
        rule.onAllNodes(hasText(text), useUnmergedTree = true).fetchSemanticsNodes()

    private fun top(text: String): Float {
        val found = nodes(text)
        assertEquals("exactly one node reads '$text'", 1, found.size)
        return found[0].boundsInRoot.top
    }

    private fun bottom(text: String): Float = nodes(text).single().boundsInRoot.bottom

    private fun layoutOf(text: String): TextLayoutResult {
        val layouts = mutableListOf<TextLayoutResult>()
        nodes(text).single().config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
        return layouts.single()
    }

    /**
     * TA1: composes the whole card for three laurels flagged [covenant, wayward, covenant], each with its own distinct title,
     *   stat line, citation and prior ranks (two, one, one); asserts the on-card vertical order is laurel 0, laurel 2, ONE
     *   ornament, laurel 1; that each laurel's stat line, citation and prior-rank lines lie below its own title and above the
     *   next block (laurel 0's above laurel 2's title, laurel 2's above the ornament, laurel 1's below its own title); and that
     *   no line of one laurel appears in another's span.
     * TA2: the shared card parts covenant accolades from wayward ones with the ornament, as the Sanctum does, and no accolade
     *   wears another's stat line or previous ranks.
     * TA3: WL-Geo-I4 ("in-app + share card" separator); Kindred Seal 6.G1.3 (partition by index, every parallel list aligned),
     *   I2; Logis P1-1 (a composed proof of the partition and alignment). BITE: a filter instead of an index partition, a list
     *   read at the wrong index, or a missing divider fails.
     */
    @Test
    fun theCardPartsCovenantFromWaywardAndEachLineSitsUnderItsOwnLaurel() {
        compose(
            statsWith(
                laurels = listOf("Laurel Zero", "Laurel One", "Laurel Two"),
                isWayward = listOf(false, true, false),
                statLines = listOf("Stat line zero", "Stat line one", "Stat line two"),
                citations = listOf("Citation zero", "Citation one", "Citation two"),
                priors = listOf(
                    listOf(prior("Prior zero A"), prior("Prior zero B")),
                    listOf(prior("Prior one A")),
                    listOf(prior("Prior two A")),
                ),
            ),
        )

        val t0 = top("LAUREL ZERO")
        val t1 = top("LAUREL ONE")
        val t2 = top("LAUREL TWO")
        assertTrue("covenant 0 ($t0) above covenant 2 ($t2)", t0 < t2)
        assertTrue("covenant 2 ($t2) above wayward 1 ($t1)", t2 < t1)

        val span0 = listOf("Stat line zero", "Citation zero", "Prior zero A", "Prior zero B")
        val span2 = listOf("Stat line two", "Citation two", "Prior two A")
        val span1 = listOf("Stat line one", "Citation one", "Prior one A")
        span0.forEach { assertTrue("'$it' under laurel 0 and above laurel 2", top(it) > t0 && bottom(it) <= t2) }
        val lastOf2 = span2.maxOf { bottom(it) }
        span2.forEach { assertTrue("'$it' under laurel 2", top(it) > t2 && bottom(it) <= t1) }
        span1.forEach { assertTrue("'$it' under wayward laurel 1", top(it) > t1) }

        // The ornament: one "◈" whose centre lies below laurel 2's last line and above wayward laurel 1's title (the laurels'
        // own bullets sit on their title rows, so their centres are not in that gap).
        val ornaments = nodes("◈").filter {
            it.boundsInRoot.top >= lastOf2 && (it.boundsInRoot.top + it.boundsInRoot.bottom) / 2f < t1
        }
        assertEquals("exactly one ornament between the covenant block and the wayward block", 1, ornaments.size)
        // And none between laurel 0's block and laurel 2.
        val between02 = nodes("◈").filter {
            it.boundsInRoot.top >= span0.maxOf { s -> bottom(s) } && (it.boundsInRoot.top + it.boundsInRoot.bottom) / 2f < t2
        }
        assertEquals("no ornament between two covenant laurels", 0, between02.size)
    }

    /**
     * TA1: composes the card for one laurel with a stat line, one prior rank and a conferral date; asserts the stat line's and the
     *   prior line's horizontal centres equal the card's centre (1620 px) within 2 px, and that the prior line's font size equals
     *   the "Conferred ..." line's.
     * TA2: the accolade's small text reads centred under its title and the previous ranks wear the same small type as the
     *   conferral date, as on the Sanctum.
     * TA3: Geometricus P2 (priors and stat line centred; priors in the Conferred-suffix style, 12 sp Medium), K4/K6. BITE: a
     *   left-aligned stat line or prior, or a prior at another size, fails.
     */
    @Test
    fun statLineAndPriorsAreCentredUnderTheTitleAndPriorsWearTheConferredSize() {
        compose(
            statsWith(
                laurels = listOf("Laurel Zero"),
                isWayward = listOf(false),
                statLines = listOf("Stat line zero"),
                citations = listOf("Citation zero"),
                priors = listOf(listOf(prior("Prior zero A"))),
                conferredAt = listOf(1_720_000_000_000L),
            ),
        )
        fun centreX(text: String): Float = nodes(text).single().boundsInRoot.let { (it.left + it.right) / 2f }
        // The title sits in a row after its bullet, so it is not the card's centre; the stat line and priors are full-width
        // centred, so their centre is the card's own (1080 dp x 3 / 2 = 1620 px).
        val cardCentre = CARD_WIDTH_DP.value * CARD_DENSITY / 2f
        assertEquals("stat line centred on the card", cardCentre, centreX("Stat line zero"), 2f)
        assertEquals("prior line centred on the card", cardCentre, centreX("Prior zero A"), 2f)

        fun sizeSp(found: androidx.compose.ui.semantics.SemanticsNode): Float {
            val layouts = mutableListOf<TextLayoutResult>()
            found.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(layouts)
            return layouts.single().layoutInput.style.fontSize.value
        }
        val conferred = rule.onAllNodes(hasText("Conferred ", substring = true), useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals("exactly one Conferred line", 1, conferred.size)
        assertEquals("prior line size equals the Conferred line's", sizeSp(conferred.single()), sizeSp(nodes("Prior zero A").single()), 0f)
    }

    /**
     * TA1: composes the whole card for a Vigil of 982 whole of 1,203 started, 17 wayward whole tracks, a current streak of 9, a
     *   longest session of 12,307,000 ms and 311 Bit Perfect completions; takes `LongVigilState.Ready.toDisplayLines(set)` for
     *   each description set of the Sanctum's copy; asserts that for at least one set the card shows, for each of the rows 2, 3,
     *   4, 6 and 7, that row's number AND that row's description exactly as the Sanctum's own list words them; and that the
     *   hand-written numbers "982 of 1,203", "17", "9" and "311" are what rows 2, 3, 4 and 7 yield.
     * TA2: the Long Vigil on the shared card says what the Sanctum says, in the Sanctum's words and formats.
     * TA3: I2 (every Sanctum datum carried as the Sanctum shows it); K6 and K10; Reductor P2-2 (the card's rows pinned to the
     *   Sanctum's list). BITE: a reorder of `toDisplayLines` rows, or a card row index drifting from it, shows a number or
     *   description under the wrong row and fails for every set.
     */
    @Test
    fun theCardsVigilRowsAreTheSanctumsOwnRows() {
        val state = LongVigilState.Ready(
            daysKindled = 247L, audibleHours = 312.5, tracksHeardWhole = 982L, tracksStarted = 1203L,
            waywardWholeTracks = 17L, calendarStreakCurrent = 9L, calendarStreakBest = 42L,
            longestSessionMs = 12_307_000L, bpCompletions = 311L, bpStreakCurrent = 6L, bpStreakBest = 24L,
        )
        compose(
            statsWith(
                whole = 982, tracksStarted = 1203, wayward = 17, calendarNow = 9, longest = 12_307_000L, bpCompletions = 311,
            ),
        )
        val rows = listOf(2, 3, 4, 6, 7)
        val sets = SanctumShareCopy.vigilDescriptions
        val fitting = sets.filter { set ->
            val lines = state.toDisplayLines(set)
            rows.all { r -> nodes(lines[r].number).isNotEmpty() && nodes(lines[r].description).isNotEmpty() }
        }
        assertTrue("no description set of the Sanctum's copy matches the card's Vigil rows (${sets.size} sets tried)", fitting.isNotEmpty())

        val lines = state.toDisplayLines(sets.first())
        assertEquals("982 of 1,203", lines[2].number)
        assertEquals("17", lines[3].number)
        assertEquals("9", lines[4].number)
        assertEquals("311", lines[7].number)
    }

    /**
     * TA1: derives from `LaurelCatalog` every rank path a principal title can take (each ladder rank as "rank of axis" over the
     *   covenant and wayward-listener ladders, plus every covenant and wayward listener one-off), upper-cases it, takes the
     *   longest, sets it as the card's principal title, composes the whole card; asserts it lays out in at most two lines, no
     *   line ellipsized, the last line ends at the text's end, and no line is wider than the card's content width (952 dp = 2856 px).
     * TA2: a listener holding the longest earned title sees all of it on the masthead, never a clipped or ellipsized one.
     * TA3: G-I2 (no value cut off); Geometricus P1-1 (the title clipped past one line); K8. BITE: a title bound to one line, or
     *   a `maxLines` below two with an ellipsis, fails.
     */
    @Test
    fun theLongestRealRankPathStandsWholeAsThePrincipalTitle() {
        val ladders = (LaurelCatalog.allAxes + LaurelCatalog.allWaywardListenerAxes).flatMap { axis ->
            axis.ranks.map { "${it.rankLabel} of ${axis.axisName}" }
        }
        val oneOffs = (LaurelCatalog.allOneShots + LaurelCatalog.allWaywardListenerOneShots).map { it.rankPath }
        val longest = (ladders + oneOffs).map { it.uppercase(Locale.ROOT) }.maxByOrNull { it.length }!!
        assertTrue("the catalog yields a real long title: '$longest'", longest.length >= 35)

        compose(statsWith(principalTitle = longest))
        val layout = layoutOf(longest)
        assertTrue("at most two lines (was ${layout.lineCount})", layout.lineCount <= 2)
        for (i in 0 until layout.lineCount) {
            assertFalse("line $i ellipsized", layout.isLineEllipsized(i))
            assertTrue("line $i right ${layout.getLineRight(i)} px wider than the content width (952 dp = 2856 px)", layout.getLineRight(i) <= 952f * CARD_DENSITY + 1f)
        }
        assertEquals("the last line ends at the text's end", longest.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = false))
        assertEquals("the visible end is the text's end", longest.length, layout.getLineEnd(layout.lineCount - 1, visibleEnd = true))
    }
}
