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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level pins on the Rite of the Borne Scroll's D-LEG-1 / D-LEG-2 cure (the unavailable-tracks warning:
 * out of the playlist-detail header into its count line, and the list card's `"(!)"` text replaced by the warning
 * glyph) - the screen-level wiring no JVM test can run, because there is no JVM Compose harness (the house
 * substitute is a structural grep, as [BorneScrollG2WiringGrepTest]). The count line's own behaviour is attested
 * by the instrumented `PlaylistDetailCountLineComposeTest`; the header/count-line placement by the
 * `PlaylistDetailWithGhostAndMenu` goldens. What neither sees is whether the REAL screen hands the line the right
 * lambdas, keeps the header's slot clear, and gates the card glyph's tap - each a wire that, if cut, leaves every
 * other suite green and the screen wrong on the device.
 * Attestation charter: `Doctrine/test_attestation_charter.md`.
 * `memory/completed/campaign_rite_of_the_borne_scroll.md` §10 D-LEG-1, D-LEG-2.
 */
class BorneScrollGhostWarningWiringGrepTest {

    private val projectRoot: File by lazy { File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".") }
    private val pkg = "app/src/main/java/com/voxmachinaaudio/player"

    private fun source(relative: String): String =
        File(projectRoot, "$pkg/$relative").readText().replace("\r\n", "\n")

    private fun count(haystack: String, needle: String): Int = Regex(Regex.escape(needle)).findAll(haystack).count()

    /** The text of the top-level function that starts at [signature], up to the next line that is a lone `}`. */
    private fun functionBody(source: String, signature: String): String {
        val start = source.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val end = source.indexOf("\n}\n", start)
        assertTrue("$signature must end", end > start)
        return source.substring(start, end)
    }

    /**
     * [source] with every `//` and block comment removed (a line comment keeps its newline). Strings (including
     * `"""`) and char literals are copied through whole, so a `//` inside a string is not taken for a comment. The
     * same quote limitation as [callBlock] applies.
     */
    private fun stripComments(source: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    out.append(source, i, end)
                    i = end
                }
                c == '"' || c == '\'' -> {
                    val begin = i
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i = minOf(i + 1, source.length)
                    out.append(source, begin, i)
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /**
     * TA1: Runs [stripComments] over a synthetic snippet whose string literal holds `//` and whose line then carries
     *   a real `.clickable {}`, plus a block comment and a trailing line comment, and compares the result.
     * TA2: A pin that strips from the first `//` it meets hides whatever follows on that line, so a tap handler
     *   installed beside a string would pass unseen, and the listener meets a dead strip on a playlist card.
     * TA3: Preserves `attestation.TA1` for the allowlist pin below: its TA1 says it tokenises the branch's code, which
     *   holds only if comments, and only comments, are removed.
     */
    @Test
    fun `stripComments removes comments but keeps a slash pair inside a string`() {
        val src = "a = \"//\".clickable {} /* gone */ b // tail\nc"
        assertEquals("a = \"//\".clickable {}  b \nc", stripComments(src))
    }

    /**
     * The text of the first CALL (not a `fun` declaration) of [needle], through its balanced closing parenthesis.
     * Parentheses inside string literals (including `"""`), char literals and `//` or block comments are skipped.
     * Limitation: a string literal is ended by the next unescaped quote, so a nested template quote
     * (`"${if (x) "a" else "b"}"`) re-pairs quotes; it still balances for an even quote count, which is the
     * only shape these screens use.
     */
    private fun callBlock(source: String, needle: String): String {
        var start = source.indexOf(needle)
        while (start >= 0 && source.substring(0, start).endsWith("fun ")) start = source.indexOf(needle, start + 1)
        assertTrue("$needle must be called", start >= 0)
        var i = source.indexOf('(', start)
        var depth = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> i = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                c == '"' || c == '\'' -> {
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i++
                }
                c == '(' -> { depth++; i++ }
                c == ')' -> { depth--; if (depth == 0) return source.substring(start, i + 1); i++ }
                else -> i++
            }
        }
        error("$needle has no closing parenthesis")
    }

    /**
     * TA1: Runs [callBlock] over a synthetic call whose body hides parentheses in a `"(!)"` string, a `// (`
     *   comment, a block comment holding `)`, a `"""` string, a `'('` char, a string with an escaped quote
     *   (`"a\"(b"`) and the escaped char literal `'\''`, and compares the extracted text.
     * TA2: A pin that miscounts parentheses reads the wrong stretch of a screen and passes on a broken one (or
     *   fails on a sound one), so the listener meets the defect - an unavailable-tracks warning on the title, a
     *   dead strip on a playlist card - that the pin was written to prevent.
     * TA3: Preserves `attestation.TA1` for the pins below: their TA1 statements describe an assertion over the
     *   screen's real call or function body, which holds only if this scanner extracts that body correctly.
     *   Fails if the scanner counts raw parentheses or lacks the escape skip.
     */
    @Test
    fun `callBlock ignores parentheses in strings, comments and char literals`() {
        val call = listOf(
            "Target(",
            " a = \"(!)\", // (",
            " /* ) */ b = \"\"\"( \"\"\", c = '(', d = f(1)",
            " e = \"a\\\"(b\", f = '\\''",
            ")",
        ).joinToString("\n")
        val src = "fun x() { $call ; other() }"
        assertEquals(call, callBlock(src, "Target("))
    }

    /**
     * TA1: Reads `PlaylistDetailScreen.kt` and takes the one real `PlaylistDetailCountLine(...)` call; asserts it
     *   passes `trackCount = songs.size`, `ghostCount = ghostEntries.size + unavailableMembers.size`,
     *   `onViewUnavailable = { showViewUnavailable = true }` and `onRemoveAllUnavailable` as
     *   `if (onRemoveAllGhosts != null) { { showRemoveAllGhosts = true } } else null`
     *   (each lambda on its own named argument, so a swap fails), and that the call is a single site, outside the
     *   `VoxScreenHeader(...)` call. Amended in the Rite of the Rooted Scroll G2 (§5.6): the count adds the folder
     *   playlist's unavailable members (empty for a manual one) and Remove all is absent where the screen cannot remove.
     * TA2: Tapping "View unavailable" in the count line opens the Unavailable Tracks list, and tapping "Remove all
     *   unavailable" opens the removal confirmation - never the reverse. A swap would put the destructive confirmation
     *   behind the word "View", or show a read-only list when the listener asked to remove every unavailable song.
     * TA3: Preserves D-LEG-1 ("opens the same ghost actions the header indicator opened") and G2's
     *   confirm-before-removal discipline. Fails on the mutation that swaps the two lambdas.
     */
    @Test
    fun `the count line is handed the view and remove-all lambdas unswapped, at one call site outside the header`() {
        val detail = source("ui/screens/PlaylistDetailScreen.kt")
        assertEquals("one real call site (plus the declaration)", 2, count(detail, "PlaylistDetailCountLine("))
        val call = callBlock(detail, "PlaylistDetailCountLine(\n")
        assertTrue("the track count is the playlist's songs", call.contains("trackCount = songs.size,"))
        assertTrue(
            "the ghost count is the playlist's ghost entries plus its unavailable folder members (empty for a manual playlist)",
            call.contains("ghostCount = ghostEntries.size + unavailableMembers.size,"),
        )
        assertTrue(call.contains("onViewUnavailable = { showViewUnavailable = true },"))
        assertTrue(
            "Remove all is offered only when the screen can remove (a folder playlist's members are not removable)",
            Regex("""onRemoveAllUnavailable\s*=\s*if\s*\(onRemoveAllGhosts\s*!=\s*null\)\s*\{\s*\{\s*showRemoveAllGhosts\s*=\s*true\s*\}\s*\}\s*else\s+null,""")
                .containsMatchIn(call),
        )
        val header = callBlock(detail, "VoxScreenHeader(\n")
        assertFalse("the count line is not composed inside the header", header.contains("PlaylistDetailCountLine"))
    }

    /**
     * TA1: Reads the `VoxScreenHeader(...)` call in `PlaylistDetailScreen.kt` and asserts its `trailingContent`
     *   is `if (!isBitPerfect && detailOverflowHasItems(...))` (Fixup A: no menu button that would open an empty menu), that `OverflowMenuDropdown(` appears in it exactly once, and that the call names
     *   none of `WarningAmber`, `PlaylistDetailCountLine`, `ghostEntries`, `GhostIndicatorDropdown` or
     *   `hasGhosts`; the retired composable `GhostIndicatorDropdown` is named nowhere in the file.
     * TA2: The header's trailing slot carries one control, the overflow menu, so it fits the header's 48dp end
     *   reservation and the warning triangle can no longer land on the playlist title.
     * TA3: Preserves D-LEG-1 (the "Into the count line" ruling), `registry.H8` / `registry.H13` (one 48dp control
     *   per side of the header) and "any content cut-off is a no-go". Fails on the mutation that puts the warning
     *   back in the header.
     */
    @Test
    fun `the header's trailing slot holds the overflow menu alone and never the warning`() {
        val detail = source("ui/screens/PlaylistDetailScreen.kt")
        val header = callBlock(detail, "VoxScreenHeader(\n")
        assertTrue(
            "the slot is conditional on the playlist being editable AND the menu holding an item (Fixup A, E2)",
            header.contains("trailingContent = if (!isBitPerfect && detailOverflowHasItems("),
        )
        assertEquals("the overflow menu is the slot's only control", 1, count(header, "OverflowMenuDropdown("))
        listOf("WarningAmber", "PlaylistDetailCountLine", "ghostEntries", "GhostIndicatorDropdown", "hasGhosts").forEach {
            assertFalse("the header call must not mention $it", header.contains(it))
        }
        assertFalse("the retired header-form indicator is gone", detail.contains("GhostIndicatorDropdown"))
    }

    /**
     * TA1: Reads the dialog block of `PlaylistDetailScreen.kt` and asserts `ViewUnavailableDialog(` sits directly
     *   inside `if (showViewUnavailable) {` and `RemoveAllGhostsDialog(` directly inside
     *   `if (showRemoveAllGhosts && onRemoveAllGhosts != null) {` - each dialog gated on the very flag the count line sets.
     * TA2: The flag a tap sets is the flag that opens its dialog, and "Remove all unavailable" on a screen with no
     *   removal handler (a bit-perfect playlist) opens nothing rather than a confirmation that cannot act.
     * TA3: Preserves D-LEG-1 ("opens the same ghost actions the header indicator opened") and G2's removal gating. Fails on the mutation that drops the
     *   handler guard from the remove-all dialog.
     */
    @Test
    fun `each unavailable-tracks dialog stays gated on the flag the count line sets`() {
        val detail = source("ui/screens/PlaylistDetailScreen.kt")
        assertTrue(
            Regex("""if \(showViewUnavailable\) \{\s+ViewUnavailableDialog\(""").containsMatchIn(detail),
        )
        assertTrue(
            Regex("""if \(showRemoveAllGhosts && onRemoveAllGhosts != null\) \{\s+RemoveAllGhostsDialog\(""").containsMatchIn(detail),
        )
    }

    /**
     * TA1: Reads `PlaylistListScreen.kt`, takes the card's `Icon(` call carrying `Icons.Outlined.WarningAmber`, and
     *   asserts the tap is attached through `if (ghostTappable)` where `ghostTappable` is
     *   `role(PlaylistCardControl.GHOST_WARNING) != ControlRole.SUSPENDED`, with exactly one `clickable(` in that
     *   call, after the `if`; and that no `enabled = role(PlaylistCardControl.GHOST_WARNING)` clickable remains.
     * TA2: In the export selection mode a tap on the card's warning triangle toggles the card's selection like a
     *   tap anywhere else on the card. A clickable that is merely disabled still consumes the tap, so the triangle
     *   would be a dead spot that neither opens the popup nor selects the playlist.
     * TA3: Preserves `PlaylistTransferMode` GHOST_WARNING suspension (§5.4.2: "a tap on its area falls through to
     *   the card's toggle") and the card's own comment on the roles. Fails on the mutation that attaches the
     *   clickable unconditionally.
     */
    @Test
    fun `the card's warning glyph attaches its tap only when the control is not suspended`() {
        val list = source("ui/screens/PlaylistListScreen.kt")
        assertTrue(list.contains("val ghostTappable = role(PlaylistCardControl.GHOST_WARNING) != ControlRole.SUSPENDED"))
        val icon = callBlock(list, "Icon(\n                                imageVector = Icons.Outlined.WarningAmber")
        val guard = icon.indexOf("if (ghostTappable) {")
        val click = icon.indexOf("clickable(")
        assertTrue("the tap is behind the guard", guard in 0 until click)
        assertEquals("one clickable on the glyph", 1, count(icon, "clickable("))
        assertFalse(
            "a disabled clickable would swallow the tap in the selection mode",
            list.contains("enabled = role(PlaylistCardControl.GHOST_WARNING)"),
        )
    }

    /**
     * TA1: Reads `PlaylistListScreen.kt`. In `ManualPlaylistCard` asserts there is no direct `IconButton(`, that
     *   Play and Shuffle are each a `CardActionButton(` passed `suspended = role(PlaylistCardControl.PLAY|SHUFFLE) ==
     *   ControlRole.SUSPENDED`, Play with `enabled = playEnabled` and `onClick = onPlay`, Shuffle with
     *   `enabled = shuffleEnabled` and `onClick = onShuffle`; in `CardActionButton` tokenises the identifiers of the
     *   `if (suspended) {` branch (comments stripped) and asserts they are a subset of an ALLOWLIST (layout, the
     *   disabled-button semantics, and the Icon; so any handler-installing helper - `Surface(onClick`,
     *   `semantics { onClick }`, a tap modifier - is outside it) and that the branch contains `Icon(`; and that the
     *   `else` branch is the real `IconButton(onClick = onClick, enabled = enabled)`.
     * TA2: In the export selection mode a tap on a manual card's Play or Shuffle strip toggles that card's
     *   selection like a tap on its title. A disabled IconButton still consumes the tap, leaving a dead strip at
     *   the card's right end that neither plays nor selects (found on the S25, 2026-10-28).
     * TA3: Preserves `PlaylistTransferMode` SUSPENDED (§5.4.2: a suspended control "falls through to the card's
     *   toggle") and I10. Fails on each mutation: the real IconButton rendered in the suspended state, a
     *   clickable, a `Surface(onClick = {})` or a `semantics { onClick }` put on the inert branch, and Play and
     *   Shuffle's `onClick` swapped at the call sites.
     */
    @Test
    fun `Play and Shuffle are real buttons only when not suspended and carry no tap handler when suspended`() {
        val list = source("ui/screens/PlaylistListScreen.kt")
        val card = functionBody(list, "private fun ManualPlaylistCard(")
        assertFalse("the card composes no IconButton of its own", card.contains("IconButton("))
        assertEquals(2, count(card, "CardActionButton("))

        val helper = functionBody(list, "private fun CardActionButton(")
        val inertStart = helper.indexOf("if (suspended) {")
        val realStart = helper.indexOf("} else {")
        assertTrue("an inert branch, then the real one", inertStart in 0 until realStart)
        // Comments are stripped string-aware (a `//` inside a string literal is code, not a comment).
        val inert = stripComments(helper.substring(inertStart, realStart))
        assertTrue("the inert branch draws the icon", inert.contains("Icon("))
        // An ALLOWLIST: the branch may use only layout, the disabled-Button semantics and the Icon. Any helper that
        // installs a tap handler (Surface(onClick), semantics { onClick }, a tap modifier) names an identifier
        // outside it. `if`, `suspended`, `modifier` and `true` are the branch's own syntax.
        val allowed = setOf(
            "if", "suspended", "modifier", "true", "Box", "Modifier", "size", "semantics", "mergeDescendants", "role",
            "Role", "Button", "disabled", "contentAlignment", "Alignment", "Center", "Icon", "icon",
            "contentDescription", "tint", "iconSize", "dp",
        )
        val used = Regex("[A-Za-z_][A-Za-z0-9_]*").findAll(inert).map { it.value }.toSet()
        assertEquals("identifiers outside the inert branch's allowlist", emptySet<String>(), used - allowed)
        assertTrue(helper.substring(realStart).contains("IconButton(onClick = onClick, enabled = enabled)"))

        // The call sites hand each button its own suspension role, enabled flag and action - each checked inside its
        // own call block, so Play cannot borrow Shuffle's role.
        val play = callBlock(card, "CardActionButton(\n                icon = Icons.Filled.PlayArrow")
        assertTrue(play.contains("suspended = role(PlaylistCardControl.PLAY) == ControlRole.SUSPENDED,"))
        assertTrue(play.contains("enabled = playEnabled,") && play.contains("onClick = onPlay,"))
        val shuffle = callBlock(card, "CardActionButton(\n                icon = Icons.Filled.Shuffle")
        assertTrue(shuffle.contains("suspended = role(PlaylistCardControl.SHUFFLE) == ControlRole.SUSPENDED,"))
        assertTrue(shuffle.contains("enabled = shuffleEnabled,") && shuffle.contains("onClick = onShuffle,"))
    }
}
