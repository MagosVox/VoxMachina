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

package com.voxmachinaaudio.player.ui.components

import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.junit4.ComposeTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.text.TextLayoutResult

/**
 * Test utility for the Shared Witness G1 clipping tests: reads every Text node's layout through the semantics action
 * `GetTextLayoutResult` and names the rows that are TRUNCATED. A row is truncated when its last line is ellipsized, the
 * layout reports visual overflow, or it is a single line whose natural width exceeds its box (the marquee case: a marquee
 * row is measured unbounded and shows no ellipsis, so the width comparison is what detects it). `hasVisualOverflow` is NOT used: measured under Robolectric it is true for ordinary one-line rows whose box is a sub-pixel narrower than the text's fractional width.
 */
internal object TextTruncationProbe {

    fun textNodes(rule: ComposeTestRule): List<SemanticsNode> =
        rule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.Text), useUnmergedTree = true).fetchSemanticsNodes()

    fun textOf(node: SemanticsNode): String = node.config[SemanticsProperties.Text].joinToString("") { it.text }

    /**
     * The text of every truncated row currently composed. When [hostTag] names a node, a row whose box extends past the host's
     * right edge is also truncated: a marquee row is measured unbounded, so it reports no ellipsis and a box as wide as its text,
     * and only its overshoot of the container shows that it is cut.
     */
    fun truncatedRows(rule: ComposeTestRule, hostTag: String? = null): List<String> {
        val hostRight = hostTag?.let { rule.onNodeWithTag(it, useUnmergedTree = true).fetchSemanticsNode().boundsInRoot.right }
        return truncatedRowsIn(rule, hostRight)
    }

    private fun truncatedRowsIn(rule: ComposeTestRule, hostRight: Float?): List<String> = textNodes(rule).mapNotNull { node ->
        val layouts = mutableListOf<TextLayoutResult>()
        node.config.getOrNull(SemanticsActions.GetTextLayoutResult)?.action?.invoke(layouts)
        val layout = layouts.firstOrNull() ?: return@mapNotNull null
        if (layout.lineCount == 0) return@mapNotNull null
        val ellipsized = layout.isLineEllipsized(layout.lineCount - 1)
        val clippedSingleLine = layout.lineCount == 1 && layout.multiParagraph.maxIntrinsicWidth > node.size.width + 1f
        val pastHost = hostRight != null && node.boundsInRoot.right > hostRight + 1f
        // A marquee row: the node's own width is the text's, but its bounds in the root are clipped by the marquee's container.
        val clippedByAncestor = node.size.width > node.boundsInRoot.width + 1f
        if (ellipsized || clippedSingleLine || pastHost || clippedByAncestor) textOf(node) else null
    }
}
