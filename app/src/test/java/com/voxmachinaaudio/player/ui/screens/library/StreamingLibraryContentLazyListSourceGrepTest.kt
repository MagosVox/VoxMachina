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

package com.voxmachinaaudio.player.ui.screens.library

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — P1-GEO-2 cure (a declared overflow strategy applying
 * Geometric Canon registry.L1's discipline to VERTICAL list cardinality;
 * registry.L1 itself is horizontal-scoped, `ui_canonical_registry.md:558`,
 * with the vertical entry at registry.L7, `ui_canonical_registry.md:611`). No JVM/Robolectric
 * Compose interaction harness exists
 * (project doctrine, `memory/reference_compose_ui_test_true_state.md`), so the
 * populated server-list branch of `StreamingLibraryContent.kt` cannot be driven
 * by a real composition in `src/test`. Per house precedent
 * ([com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseSortGateSourceGrepTest],
 * [com.voxmachinaaudio.player.ui.nav.TapToNowPlayingParitySourceGrepTest]),
 * the discharge is a source-grep pin: it reads `StreamingLibraryContent.kt`'s
 * literal text (line-comments stripped) and asserts the LazyColumn shape
 * directly.
 *
 * This is a REGRESSION pin, not a fresh-invariant discovery: it exists so a
 * future edit cannot silently revert the populated server-list branch back to
 * a static, non-scrolling `Column` + `forEach` — the pre-cure shape that
 * assumed LAN SSDP discovery cardinality bounded the list, an assumption
 * Native Tongues G1 Gate C broke once enrolled Subsonic/Jellyfin/Plex rows
 * joined SSDP-discovered DLNA rows in the same list.
 */
class StreamingLibraryContentLazyListSourceGrepTest {

    /**
     * TA1 (what tested): Asserts the stripped source contains `LazyColumn(`
     *   with a `Modifier.weight(1f)` argument, contains the literal
     *   `items(networkSources` call, and does NOT contain
     *   `networkSources.forEach` anywhere in the file.
     * TA2 (user-observable): a listener with more enrolled/discovered servers
     *   than fit on one screen can scroll to reach every row, rather than the
     *   list silently overflowing (or clipping) a non-scrolling Column — and
     *   only the rows actually laid out are composed, not the full list every
     *   recomposition.
     * TA3 (semantics): Preserves the P1-GEO-2 cure's overflow-strategy
     *   contract (registry.L1's discipline applied to VERTICAL list
     *   cardinality; L1 itself is horizontal-scoped, vertical entry is registry.L7 (:611),
     *   per the registry) — a future edit that reverted
     *   `LazyColumn`/`items(networkSources` back to a static
     *   `networkSources.forEach { ... }` inside the plain `Column` would
     *   silently reintroduce the unbounded-cardinality assumption this pin
     *   exists to keep out.
     */
    @Test
    fun `the populated server list is a weighted LazyColumn built from items(networkSources), never a static forEach`() {
        val src = stripLineComments(readSource())
        assertTrue(
            "expected `LazyColumn(` with a `Modifier.weight(1f)` argument in " +
                "StreamingLibraryContent.kt -- if this fails, the populated server-list branch no " +
                "longer renders in a weighted LazyColumn (a declared overflow strategy applying " +
                "Geometric Canon registry.L1's discipline to VERTICAL list cardinality; registry.L1 " +
                "itself is horizontal-scoped, ui_canonical_registry.md:502-503, no vertical entry yet " +
                "named, canon amendment docketed)",
            Regex("LazyColumn\\(\\s*modifier\\s*=\\s*Modifier\\.weight\\(1f\\)\\s*\\)").containsMatchIn(src),
        )
        assertTrue(
            "expected the literal `items(networkSources` call in StreamingLibraryContent.kt -- if this " +
                "fails, the populated branch no longer derives its rows from networkSources via the " +
                "LazyColumn items() DSL",
            src.contains("items(networkSources"),
        )
        assertFalse(
            "StreamingLibraryContent.kt must never contain `networkSources.forEach` -- that is the " +
                "pre-cure static, non-scrolling shape this pin exists to keep out (it assumed LAN SSDP " +
                "discovery cardinality bounded the list, an assumption Native Tongues G1 Gate C broke " +
                "once enrolled Subsonic/Jellyfin/Plex rows joined the same list)",
            src.contains("networkSources.forEach"),
        )
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced `LazyColumn(` block (call
     *   args through its trailing lambda body, via [braceBalancedWindow]) and
     *   asserts (a) a trailing `item { Spacer(` carrying `voxDims.spacerXs`
     *   appears AFTER the `items(networkSources` call within that same block,
     *   and (b) neither `HorizontalDivider(` nor `Divider(` appears anywhere
     *   inside the block.
     * TA2 (user-observable): (a) the same bottom breathing-room the list
     *   carried before the LazyColumn cure (a trailing spacer row) survives
     *   byte-identically as the LazyColumn's own final `item`, so the last
     *   server row does not sit flush against the screen edge; (b) no divider
     *   line is drawn between server rows, matching every other row family on
     *   this screen.
     * TA3 (semantics): (a) reversion trips if a future edit drops the
     *   trailing spacer `item` entirely, or reverts it to a bare `Spacer(...)`
     *   OUTSIDE the `LazyColumn` builder block (the pre-cure shape, which
     *   would sit outside the scrollable region and stop scrolling with the
     *   last row); (b) reversion trips if a future edit adds a per-row
     *   `HorizontalDivider(`/`Divider(` inside the `LazyColumn` builder block,
     *   regressing the Risen Wire Gate 6 row-family-parity contract (local
     *   library lists draw no per-row divider, so network rows must not
     *   either).
     */
    @Test
    fun `the LazyColumn block carries a trailing spacer item after items(networkSources) and no per-row divider`() {
        val src = stripLineComments(readSource())
        val window = braceBalancedWindow(src, "LazyColumn(")

        val itemsIdx = window.indexOf("items(networkSources")
        assertTrue(
            "expected `items(networkSources` inside the `LazyColumn( ... )` block in " +
                "StreamingLibraryContent.kt -- if this fails, the block no longer derives its rows " +
                "from networkSources via the LazyColumn items() DSL",
            itemsIdx >= 0,
        )
        val trailingSpacerRegex = Regex("item\\s*\\{\\s*Spacer\\([^}]*voxDims\\.spacerXs[^}]*\\)\\s*\\}")
        val trailingSpacerMatch = trailingSpacerRegex.find(window)
        assertTrue(
            "expected a trailing `item { Spacer( ... voxDims.spacerXs ... ) }` inside the `LazyColumn( " +
                "... )` block in StreamingLibraryContent.kt -- if this fails, the bottom breathing-room " +
                "spacer was dropped, or reverted to a bare Spacer(...) OUTSIDE the LazyColumn builder " +
                "block (the pre-cure shape, which would sit outside the scrollable region)",
            trailingSpacerMatch != null,
        )
        assertTrue(
            "expected the trailing spacer `item { ... }` to appear AFTER `items(networkSources` inside " +
                "the LazyColumn block -- if this fails, the spacer item no longer follows the row items, " +
                "so it would render above the server rows instead of below them",
            trailingSpacerMatch!!.range.first > itemsIdx,
        )
        assertFalse(
            "the `LazyColumn( ... )` block must never contain `HorizontalDivider(` -- a future edit " +
                "that added one would regress Risen Wire Gate 6 row-family parity (local library lists " +
                "draw no per-row divider, so network rows must not either)",
            window.contains("HorizontalDivider("),
        )
        assertFalse(
            "the `LazyColumn( ... )` block must never contain `Divider(` -- same failure mode as " +
                "HorizontalDivider( above (a per-row divider regressing Risen Wire Gate 6 row-family " +
                "parity)",
            window.contains("Divider("),
        )
    }

    /**
     * Extracts the brace-balanced window starting at the `(` that is the
     * last character of [callPrefix] (e.g. `"LazyColumn("`), scanning forward
     * for the matching top-level `)`, then folding in a trailing lambda body
     * (if one immediately follows, whitespace-tolerant) -- mirrors
     * [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseSortGateSourceGrepTest]'s
     * own `braceBalancedWindow` (same paren-balance + optional-trailing-lambda
     * contract; duplicated here per this test tree's per-file self-containment
     * precedent rather than shared across files).
     */
    private fun braceBalancedWindow(src: String, callPrefix: String): String {
        val idx = src.indexOf(callPrefix)
        check(idx >= 0) {
            "expected to find '$callPrefix' in StreamingLibraryContent.kt -- if this call site moved " +
                "or was renamed, this pin's own anchor needs updating, not silently deleting"
        }
        val parenOpen = idx + callPrefix.length - 1
        var depth = 0
        var i = parenOpen
        var parenClose = -1
        while (i < src.length) {
            when (src[i]) {
                '(' -> depth++
                ')' -> {
                    depth--
                    if (depth == 0) {
                        parenClose = i
                    }
                }
            }
            if (parenClose >= 0) break
            i++
        }
        check(parenClose >= 0) { "unbalanced parens scanning call window for '$callPrefix'" }
        var j = parenClose + 1
        while (j < src.length && src[j].isWhitespace()) j++
        if (j >= src.length || src[j] != '{') return src.substring(parenOpen, parenClose + 1)
        var braceDepth = 0
        var k = j
        while (k < src.length) {
            when (src[k]) {
                '{' -> braceDepth++
                '}' -> {
                    braceDepth--
                    if (braceDepth == 0) return src.substring(parenOpen, k + 1)
                }
            }
            k++
        }
        throw IllegalStateException("unbalanced braces scanning trailing-lambda window for '$callPrefix'")
    }

    /**
     * Drops everything from the first `//` to end-of-line, per line, then
     * rejoins -- so a call left in the source only as a `//`-commented-out
     * line no longer satisfies a `contains(...)` presence check. Deliberately
     * does not understand block comments (`/* ... */`); the windows under
     * test here carry no such comments. Mirrors
     * [com.voxmachinaaudio.player.ui.screens.ContentDirectoryBrowseSortGateSourceGrepTest]'s
     * own `stripLineComments`.
     */
    private fun stripLineComments(window: String): String =
        window.lineSequence()
            .joinToString("\n") { line -> line.substringBefore("//") }

    private fun readSource(): String {
        val file = findSourceFile("StreamingLibraryContent.kt")
            ?: throw IllegalStateException(
                "StreamingLibraryContent.kt not found under app/src/main/java",
            )
        return file.readText()
    }

    private fun findSourceFile(fileName: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/library/$fileName"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/ui/screens/library/$fileName"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
