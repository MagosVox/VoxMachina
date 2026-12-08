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

package com.voxmachinaaudio.player.ui.screens.enrichment

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.font.FontWeight
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.VoxMachinaSecundusTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * The Discogs settings screen carries one line of advice, between the note about formats that are never written to and
 * the "Look up releases on Discogs" switch row: the exact ruled words, bold (the family's ExtraBold face), opaque
 * SoftWhite, wrapped whole with no cut-off, and shown the same whether the switch is on or off.
 *
 * The whole screen is composed (no narrower host was needed). Robolectric's text metrics are degenerate, so this proves
 * structure (text, weight, colour, order, no ellipsis), not the pixel width of real glyphs.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DiscogsSettingsAdvisoryLineTest {

    @get:Rule
    val rule = createComposeRule()

    private val advice =
        "Discogs matches only as well as your tags. For the best results, identify your songs with AcoustID first, " +
            "then fill in release details from Discogs."

    private fun host(consent: Boolean) {
        rule.setContent {
            VoxMachinaSecundusTheme {
                DiscogsSettingsScreen(
                    discogsEgressConsentEnabled = consent,
                    onDiscogsEgressConsentChanged = {},
                    folderScopeInFolders = 0,
                    folderScopeTotalFolders = 0,
                    onFolderScopeTap = {},
                    onReviewQueueTap = {},
                    onRestartIdentification = {},
                    onRequestRestartScopeCount = { 0 },
                    progressStatus = null,
                    onBack = {},
                )
            }
        }
    }

    private fun node(text: String): SemanticsNode =
        rule.onNode(hasText(text), useUnmergedTree = true).fetchSemanticsNode()

    private fun layoutOf(node: SemanticsNode): TextLayoutResult {
        val results = mutableListOf<TextLayoutResult>()
        node.config[SemanticsActions.GetTextLayoutResult].action!!.invoke(results)
        return results.single()
    }

    @Test
    fun `the copy constant is the ruled words`() {
        assertEquals(advice, DiscogsReviewCopy.ACOUSTID_FIRST_ADVICE)
    }

    private fun checkAdviceLine() {
        // Exactly one node carries the advice, and it reads the ruled words character for character.
        assertEquals(1, rule.onAllNodes(hasText(advice), useUnmergedTree = true).fetchSemanticsNodes().size)
        val adviceNode = node(advice)
        val layout = layoutOf(adviceNode)
        assertEquals(advice, layout.layoutInput.text.text)

        // Bold (ExtraBold, the family's bold face) and fully opaque SoftWhite.
        assertEquals(FontWeight.ExtraBold, layout.layoutInput.style.fontWeight)
        assertEquals(SoftWhite, layout.layoutInput.style.color)
        assertEquals(1f, layout.layoutInput.style.color.alpha, 0f)

        // Wrapped, never cut off: the last line is not ellipsized and nothing overflows.
        assertFalse("last line ellipsized", layout.isLineEllipsized(layout.lineCount - 1))
        assertFalse("text overflowed its box", layout.didOverflowHeight)

        // Order on the screen: below the formats note, above the switch row's title.
        val disclosure = node(EnrichmentReviewCopy.FENCED_FORMAT_DISCLOSURE).boundsInRoot
        val toggleTitle = node(DiscogsReviewCopy.EGRESS_CONSENT_TOGGLE_TITLE).boundsInRoot
        val box = adviceNode.boundsInRoot
        assertTrue("advice $box starts at or below the formats note $disclosure", box.top >= disclosure.bottom)
        assertTrue("advice $box ends at or above the switch title $toggleTitle", box.bottom <= toggleTitle.top)
    }

    @Test
    fun `the advice line reads, weighs, colours and sits as ruled with consent on`() {
        host(consent = true)
        checkAdviceLine()
    }

    @Test
    fun `the advice line is identical with consent off`() {
        host(consent = false)
        checkAdviceLine()
    }
}
