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
 * Source-level pins on the Rite of the Arrayed Shelf's Gate 1 (the Folders list's scroll position): the placement
 * fork G1-F1 ruled ("Hoist (A)"), which no JVM test can run, because there is no JVM Compose harness (the house
 * substitute is a structural grep, as [RootedScrollG2SurfacesGrepTest]). The decision itself is attested by
 * `FolderScrollResetTest`, and the effect with its saveable round trip by the instrumented
 * `FolderScrollResetComposeTest`, whose host holds the pair where these pins require LibraryScreen to hold it. What
 * neither sees is whether the REAL LibraryScreen holds it there: that is pinned here.
 * Attestation charter: `Doctrine/test_attestation_charter.md`. Rite document:
 * `memory/completed/campaign_rite_of_the_arrayed_shelf.md` §5.5 (amended by §11.3, fork G1-F1), §5.7 I-AS-8.
 */
class ArrayedShelfG1FolderScrollGrepTest {

    private val projectRoot: File by lazy { File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".") }
    private val pkg = "app/src/main/java/com/voxmachinaaudio/player"

    private val library: String by lazy {
        stripComments(File(projectRoot, "$pkg/ui/screens/LibraryScreen.kt").readText().replace("\r\n", "\n"))
    }

    private fun count(haystack: String, needle: String): Int = Regex(Regex.escape(needle)).findAll(haystack).count()

    /** [source] with every `//` and block comment removed; strings and char literals are copied whole. */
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

    /** The text of the top-level function that starts at [signature], up to the next line that is a lone `}`. */
    private fun functionBody(signature: String): String {
        val start = library.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val end = library.indexOf("\n}\n", start)
        assertTrue("$signature must end", end > start)
        return library.substring(start, end)
    }

    private val folderListStateDecl = "val folderListState = rememberLazyListState()"
    private val slotDecl = "val lastSeenFolderPath = rememberSaveable { mutableStateOf<String?>(null) }"

    /**
     * TA1: In LibraryScreen.kt with comments removed, finds the Folders list-state declaration and the saveable
     *   last-seen-path declaration each exactly once in the file, both inside `fun LibraryScreen(`, and both before
     *   the body's first early `return` (the Streaming sub-tab's) and its first `when (viewMode)`.
     * TA2: Choosing Albums, then Folders again, or Streaming, then Local, leaves the folder list where the listener had
     *   scrolled it, and turning the phone keeps it there too.
     * TA3: Preserves Arrayed Shelf lock §5.5 as amended by fork G1-F1 ("Hoist (A)") / I-AS-8 ("Leaving and returning
     *   by any path restores the prior position"). Catches the mutation that moves the pair back inside
     *   FolderBrowserContent (lost on the view toggle and the sub-tab), that declares it inside a branch or after an
     *   early return, and that makes the slot a plain `remember` (lost on rotation and process death).
     */
    @Test
    fun `LibraryScreen holds the Folders pair above the sub-tab and view branches`() {
        assertEquals(1, count(library, folderListStateDecl))
        assertEquals(1, count(library, slotDecl))
        val screen = functionBody("fun LibraryScreen(")
        val firstReturn = Regex("""(?<![\w@])return(?![\w@])""").find(screen)?.range?.first ?: -1
        val firstViewBranch = screen.indexOf("when (viewMode)")
        assertTrue("LibraryScreen must return early for Streaming", firstReturn > 0)
        assertTrue("LibraryScreen must branch on viewMode", firstViewBranch > 0)
        for (decl in listOf(folderListStateDecl, slotDecl)) {
            val at = screen.indexOf(decl)
            assertTrue("$decl must be in LibraryScreen", at > 0)
            assertTrue("$decl must precede the first early return", at < firstReturn)
            assertTrue("$decl must precede the view branches", at < firstViewBranch)
        }
    }

    /**
     * TA1: In FolderBrowserContent's body with comments removed, finds no list state or saveable slot of its own, no
     *   value use of the Tracks `listState`, and the production effect called exactly once with the hoisted pair and
     *   the shown folder's path.
     * TA2: The folder list keeps the listener's position and returns to the top only on a different folder; it never
     *   moves with the Tracks list.
     * TA3: Preserves Arrayed Shelf lock §5.5 / I-AS-8 (the reset keyed on the folder's path). Catches the mutation that
     *   re-creates the state inside the child, keys the reset on anything other than the path (a name, the node), or
     *   wires the Tracks list state into a Folders use.
     */
    @Test
    fun `FolderBrowserContent reads the hoisted pair and keys the reset on the folder path`() {
        val content = functionBody("private fun FolderBrowserContent(")
        assertEquals(0, count(content, "rememberLazyListState("))
        assertEquals(0, count(content, "rememberSaveable { mutableStateOf<String?>"))
        assertFalse("FolderBrowserContent must not use the Tracks listState", Regex("""=\s*listState\b""").containsMatchIn(content))
        assertEquals(1, count(content, "FolderScrollResetEffect("))
        assertEquals(1, count(content, "FolderScrollResetEffect(folderListState, lastSeenFolderPath, currentFolderNode?.path)"))
    }

    /**
     * TA1: In FolderScrollResetEffect's body with comments removed, finds the effect keyed on the current path alone,
     *   the predicate as its guard, and the slot write before the `scrollToItem(0)` call.
     * TA2: A reset the listener interrupts with a scroll of their own is not retried when they come back: the list
     *   stays where they put it.
     * TA3: Preserves Arrayed Shelf lock §5.5 (the slot is written before the reset's scroll, ruled at the lock) /
     *   I-AS-8. Catches the mutation that writes the slot after the scroll (a pre-empted reset would fire again on
     *   re-entry and undo the listener's scroll), and the one that keys the effect on Unit or drops the guard.
     */
    @Test
    fun `the reset records the folder before it scrolls`() {
        val effect = functionBody("internal fun FolderScrollResetEffect(")
        assertTrue(effect.contains("LaunchedEffect(currentFolderPath)"))
        assertTrue(effect.contains("if (shouldResetFolderScroll(lastSeenFolderPath.value, currentFolderPath))"))
        val write = effect.indexOf("lastSeenFolderPath.value = currentFolderPath")
        val scroll = effect.indexOf("folderListState.scrollToItem(0)")
        assertTrue("the slot write must exist", write > 0)
        assertTrue("the scroll must exist", scroll > 0)
        assertTrue("the slot must be written before the scroll", write < scroll)
    }
}
