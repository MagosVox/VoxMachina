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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Mirrored Hand, Gate 5 ("SEARCH"). No
 * JVM/Robolectric Compose interaction harness exists (project doctrine,
 * `memory/reference_compose_ui_test_true_state.md`), so the search field's
 * gating/wiring shapes in `ContentDirectoryBrowseScreen.kt`,
 * `ui/components/SearchBar.kt`, and `ui/screens/LibraryScreen.kt` cannot be
 * driven by a real composition in `src/test`. Per house precedent
 * ([ContentDirectoryBreadcrumbSourceGrepTest], Gate 4's own sibling pin in
 * this same package), the discharge is a source-grep pin over each file's
 * literal text (line-comments stripped).
 *
 * Scope, precisely — this class pins FOUR things only:
 *   1. `ContentDirectoryBrowseScreen.kt` renders `SearchBar(` gated behind
 *      `source.supportsSearch()` (honest-HIDE, ratified tension (a)).
 *   2. That same call's `onSubmit` lambda truncates via
 *      `breadcrumbPopCount(containerStack.size, targetSize = 1)` before
 *      pushing, and builds the pushed containerId via
 *      `source.searchContainerId(...)` (never a hardcoded `"search:"`
 *      literal in the screen).
 *   3. The `imeAction = ImeAction.Search` argument is present on that call
 *      (ratified tension (b): explicit-submit, no debounce).
 *   4. `ui/components/SearchBar.kt` itself wires
 *      `KeyboardActions(onSearch = ...)` to `onSubmit`, AND the three
 *      `LibraryScreen.kt` call sites pass neither `imeAction` nor `onSubmit`
 *      (byte-identical per-keystroke, no-submit behavior preserved).
 *
 * It does NOT prove the pure query -> (id, label) mapping — that is proven by
 * the executable [ContentDirectorySearchCrumbTest] against the extracted
 * `searchCrumb` function.
 */
class ContentDirectorySearchGateSourceGrepTest {

    // -------------------------------------------------------------------------
    // ContentDirectoryBrowseScreen.kt
    // -------------------------------------------------------------------------

    /**
     * TA1 (what tested): Asserts the stripped `ContentDirectoryBrowseScreen.kt`
     *   source contains an `if (source.supportsSearch() && searchView != LibraryViewMode.FOLDERS) {` guard (the lane's capability plus no bar in Folders) whose
     *   brace-balanced body contains a `SearchBar(` call.
     * TA2 (user-observable): the network browse search field is never shown
     *   for a lane whose [com.voxmachinaaudio.player.network.library.LibrarySource.supportsSearch]
     *   answers `false` (DLNA) — honest-HIDE, not a greyed/disabled
     *   affordance for an action that does not exist.
     * TA3 (semantics): Preserves the Gate 5 ratified tension (a) — the
     *   capability honesty gate this class's own `supportsSearch()` exists to
     *   enforce.
     *
     * Mutation trip: rendering `SearchBar(` unconditionally, or gating it on
     * any other expression, removes the `SearchBar(` literal from the
     * `supportsSearch()` guard's brace-balanced window.
     */
    @Test
    fun `SearchBar renders only when source supportsSearch is true`() {
        val src = stripLineComments(readScreenSource())
        val guardWindow = braceBalancedWindow(src, "if (source.supportsSearch() && searchView != LibraryViewMode.FOLDERS) {")
        assertTrue(
            "expected a `SearchBar(` call inside the `if (source.supportsSearch())` guard of " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, the search field is no longer gated " +
                "on the per-lane capability honesty gate",
            guardWindow.contains("SearchBar("),
        )
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced `SearchBar(` call window
     *   and asserts it contains `imeAction = ImeAction.Search`.
     * TA2 (user-observable): the network browse search field submits on the
     *   keyboard's explicit search action — never on every keystroke (no
     *   debounced re-query as the user types).
     * TA3 (semantics): Preserves Gate 5 ratified tension (b) — explicit-submit,
     *   no debounce.
     *
     * Mutation trip: deleting the `imeAction = ImeAction.Search` argument
     * (falling back to [androidx.compose.ui.text.input.ImeAction.None] or
     * omitting it) removes the literal, tripping this pin.
     */
    @Test
    fun `SearchBar call site wires ImeAction Search`() {
        val src = readScreenSource()
        val window = stripLineComments(braceBalancedWindow(src, "SearchBar("))
        assertTrue(
            "expected `imeAction = ImeAction.Search` in the SearchBar( ... ) call window of " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, the search field no longer submits " +
                "via the explicit keyboard search action",
            window.contains("imeAction = ImeAction.Search"),
        )
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced `SearchBar(` call
     *   window, then the nested `onSubmit = {` lambda window within it;
     *   asserts the lambda contains
     *   `breadcrumbPopCount(containerStack.size, targetSize = 1)` (truncate
     *   to root, the SAME idiom `onRootTap` already uses) and
     *   `source.searchContainerId(` (the containerId is built via the
     *   lane's own encapsulated method, never a hardcoded `"search:"`
     *   literal in this screen — Gate 5 §7 containment ruling).
     * TA2 (user-observable): submitting a search always starts from the
     *   server root (a global search, not scoped under whatever folder it was
     *   launched from) and never depends on this screen guessing any lane's
     *   own prefix scheme.
     * TA3 (semantics): Preserves the Gate 5 containment ruling (no hoisted
     *   `LibrarySource.SEARCH_PREFIX` const, no screen-side prefix literal)
     *   and reuses the proven `breadcrumbPopCount` truncation idiom rather
     *   than inventing a new stack-mutation primitive.
     *
     * Mutation trip: hardcoding `"search:" + trimmed` in place of
     * `source.searchContainerId(trimmed)`, or dropping the root-truncation
     * `breadcrumbPopCount` call, removes the corresponding literal.
     */
    @Test
    fun `SearchBar onSubmit truncates to root via breadcrumbPopCount and builds the containerId via source searchContainerId`() {
        val src = readScreenSource()
        val callWindow = stripLineComments(braceBalancedWindow(src, "SearchBar("))
        val submitWindow = braceBalancedWindow(callWindow, "onSubmit = {")
        assertTrue(
            "expected `breadcrumbPopCount(containerStack.size, targetSize = 1)` inside the SearchBar " +
                "onSubmit lambda -- if this fails, a search submit no longer truncates the container " +
                "stack to the root before pushing the search container",
            submitWindow.contains("breadcrumbPopCount(containerStack.size, targetSize = 1)"),
        )
        assertTrue(
            "expected `source.searchContainerId(` inside the SearchBar onSubmit lambda -- if this " +
                "fails, the search containerId is no longer built via the lane's own encapsulated " +
                "method (Gate 5 SS7 containment ruling)",
            submitWindow.contains("source.searchContainerId("),
        )
        assertFalse(
            "the SearchBar onSubmit lambda must never hardcode the \"search:\" prefix literal -- that " +
                "would entrench a lane's own prefix scheme at the screen, the exact anti-pattern the " +
                "Gate 5 containment ruling forbids",
            submitWindow.contains("\"search:\""),
        )
    }

    // -------------------------------------------------------------------------
    // ui/components/SearchBar.kt
    // -------------------------------------------------------------------------

    /**
     * TA1 (what tested): Asserts the stripped `SearchBar.kt` source wires
     *   `KeyboardActions(onSearch = { onSubmit?.invoke() })` (or an
     *   equivalent single-statement forwarding form) on the `TextField`.
     * TA2 (user-observable): pressing the keyboard's search action while
     *   focused in any [com.voxmachinaaudio.player.ui.components.SearchBar]
     *   instance fires that call site's own `onSubmit` callback, if one was
     *   supplied.
     * TA3 (semantics): Preserves the hoisted component's own NEW submit
     *   contract — `onSubmit` fires from `KeyboardActions.onSearch` alone,
     *   never from `onQueryChanged`.
     *
     * Mutation trip: renaming the callback field, wiring `onSearch` to
     * something other than `onSubmit`, or dropping `KeyboardActions` entirely
     * removes the literal.
     */
    @Test
    fun `hoisted SearchBar wires KeyboardActions onSearch to onSubmit`() {
        val src = stripLineComments(readSearchBarComponentSource())
        assertTrue(
            "expected `KeyboardActions(onSearch = { onSubmit?.invoke() })` in ui/components/SearchBar.kt " +
                "-- if this fails, the hoisted SearchBar no longer forwards the keyboard search action " +
                "to its own onSubmit callback",
            src.contains("KeyboardActions(onSearch = { onSubmit?.invoke() })"),
        )
    }

    // -------------------------------------------------------------------------
    // ui/screens/LibraryScreen.kt
    // -------------------------------------------------------------------------

    /**
     * TA1 (what tested): Finds every `SearchBar(` call in the stripped
     *   `LibraryScreen.kt` source (expects exactly three — the local library
     *   header's Compact-row, Regular/Large-row, and album-detail call
     *   sites); asserts NONE of their brace-balanced call windows contains
     *   `imeAction` or `onSubmit`.
     * TA2 (user-observable): the LOCAL library search field's behavior is
     *   completely unchanged by this hoist — still per-keystroke, still no
     *   submit affordance, still no IME action override — because every call
     *   site resolves the hoisted composable's own declared defaults
     *   ([androidx.compose.ui.text.input.ImeAction.None], `null`).
     * TA3 (semantics): Preserves the Gate 5 non-regression contract on the
     *   local canon — this is a PURE hoist of the private `SearchBar`
     *   composable body, never a behavior change to its existing callers.
     *
     * Mutation trip: adding an `imeAction`/`onSubmit` argument to ANY of the
     * three LibraryScreen call sites removes this pin's all-three-clean
     * guarantee.
     */
    @Test
    fun `all three LibraryScreen SearchBar call sites omit imeAction and onSubmit`() {
        val src = readLibraryScreenSource()
        val callSites = findAllCallWindows(src, "SearchBar(")
        assertTrue(
            "expected exactly 3 SearchBar( call sites in LibraryScreen.kt -- if this fails, a call site " +
                "was added or removed and this pin's own coverage needs updating, not silently trusting " +
                "a different count",
            callSites.size == 3,
        )
        callSites.forEachIndexed { index, window ->
            val stripped = stripLineComments(window)
            assertFalse(
                "LibraryScreen.kt SearchBar( call site #$index must not pass `imeAction` -- it must " +
                    "resolve the declared default (ImeAction.None), byte-identical to pre-hoist behavior",
                stripped.contains("imeAction"),
            )
            assertFalse(
                "LibraryScreen.kt SearchBar( call site #$index must not pass `onSubmit` -- it must " +
                    "resolve the declared default (null), byte-identical to pre-hoist behavior",
                stripped.contains("onSubmit"),
            )
        }
    }

    // -------------------------------------------------------------------------
    // Helpers -- mirror ContentDirectoryBreadcrumbSourceGrepTest's own idiom
    // -------------------------------------------------------------------------

    /**
     * Finds every non-overlapping brace-balanced window starting at each
     * occurrence of [callPrefix] in [src] — [braceBalancedWindow] itself only
     * ever locates the FIRST occurrence, so a source with multiple call
     * sites (LibraryScreen.kt's three `SearchBar(` calls) needs this
     * repeated-scan wrapper.
     */
    private fun findAllCallWindows(src: String, callPrefix: String): List<String> {
        val windows = mutableListOf<String>()
        var searchFrom = 0
        while (true) {
            val idx = src.indexOf(callPrefix, searchFrom)
            if (idx < 0) break
            val window = braceBalancedWindow(src.substring(idx), callPrefix)
            windows.add(window)
            searchFrom = idx + window.length
        }
        return windows
    }

    /**
     * Extracts the brace-balanced window starting at the LAST opening `(` or
     * `{` found WITHIN [callPrefix] (not the first — unlike
     * [ContentDirectoryBreadcrumbSourceGrepTest]'s own sibling helper, this
     * class's own `callPrefix` values include ones like
     * `"if (source.supportsSearch()) {"` that legitimately contain an
     * EARLIER, already-closed `(...)` pair before the trailing anchor brace;
     * anchoring on the first bracket would balance the wrong pair), scanning
     * forward for the matching top-level closer.
     */
    private fun braceBalancedWindow(src: String, callPrefix: String): String {
        val idx = src.indexOf(callPrefix)
        check(idx >= 0) {
            "expected to find '$callPrefix' -- if this call site moved or was renamed, this pin's own " +
                "anchor needs updating, not silently deleting"
        }
        val openCharOffset = callPrefix.indexOfLast { it == '{' || it == '(' }
        check(openCharOffset >= 0) {
            "callPrefix '$callPrefix' contains neither '{' nor '(' -- this pin's anchor is malformed"
        }
        val openChar = callPrefix[openCharOffset]
        val closeChar = if (openChar == '(') ')' else '}'
        val open = idx + openCharOffset
        var depth = 0
        var i = open
        while (i < src.length) {
            when (src[i]) {
                openChar -> depth++
                closeChar -> {
                    depth--
                    if (depth == 0) return src.substring(open, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException("unbalanced '$openChar'/'$closeChar' scanning window for '$callPrefix'")
    }

    /**
     * Drops everything from the first `//` to end-of-line, per line, then
     * rejoins. Mirrors [ContentDirectoryBreadcrumbSourceGrepTest]'s own
     * `stripLineComments`.
     */
    private fun stripLineComments(window: String): String =
        window.lineSequence()
            .joinToString("\n") { line -> line.substringBefore("//") }

    private fun readScreenSource(): String = readSourceUnder(
        "ui/screens/ContentDirectoryBrowseScreen.kt",
    )

    private fun readSearchBarComponentSource(): String = readSourceUnder(
        "ui/components/SearchBar.kt",
    )

    private fun readLibraryScreenSource(): String = readSourceUnder(
        "ui/screens/LibraryScreen.kt",
    )

    private fun readSourceUnder(relativePath: String): String {
        val file = findFile(relativePath)
            ?: throw IllegalStateException("$relativePath not found under app/src/main/java/com/voxmachinaaudio/player")
        return file.readText()
    }

    private fun findFile(relativePath: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relativePath"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/$relativePath"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
