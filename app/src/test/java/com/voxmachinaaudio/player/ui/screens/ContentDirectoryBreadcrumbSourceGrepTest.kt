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
 * Source-structural pin — Rite of the Mirrored Hand, Gate 4 ("BREADCRUMB").
 * No JVM/Robolectric Compose interaction harness exists (project doctrine,
 * `memory/reference_compose_ui_test_true_state.md`), so the breadcrumb
 * adapter's load-bearing shapes in `ContentDirectoryBrowseScreen.kt` cannot
 * be driven by a real composition in `src/test`. Per house precedent
 * ([ContentDirectoryBrowseSortGateSourceGrepTest], Gate 3's own sibling pin
 * in this same package), the discharge is a source-grep pin: it reads
 * `ContentDirectoryBrowseScreen.kt`'s literal text (line-comments stripped,
 * per [stripLineComments]) and asserts the adapter's shape directly.
 *
 * Scope, precisely (Gate 4 cure-wave, Scrutator P2 — this class's prior KDoc
 * overclaimed "guards tab-switch-restore sync" while only ever asserting
 * token presence, never actual final-stack contents): this class pins THREE
 * things only —
 *   1. reuse of the canonical [com.voxmachinaaudio.player.ui.components.FolderBreadcrumb]
 *      (never a locally-forked network-only breadcrumb — Antecessor ADAPTABLE
 *      verdict),
 *   2. `rootLabel` is sourced from the live `containerStack`, never the bare
 *      `"Storage"` literal a network root has no business carrying, and
 *   3. both `onRootTap` and `onSegmentTap` route every pop through
 *      [onPopContainer] via the shared `breadcrumbPopCount` helper, with the
 *      correct `targetSize` expression at each call site.
 *
 * It does NOT prove tab-switch-restore correctness or final-stack contents —
 * those are proven by executable JVM unit tests, not string presence:
 * [ContentDirectoryBreadcrumbTruncationTest] discharges the tap-truncation
 * index math (INV-G4-2 index fidelity, INV-G4-3 count parity) via
 * `breadcrumbPopCount`, and [ContentDirectoryBreadcrumbSeedTest] discharges
 * the restore-branch root-prepend seeding via `buildBreadcrumbSeed`. This
 * class's assertions are regression pins over the WIRING between this screen
 * and those two pure helpers, not over the math itself.
 */
class ContentDirectoryBreadcrumbSourceGrepTest {

    /**
     * TA1 (what tested): Asserts the stripped source contains a
     *   `FolderBreadcrumb(` call, and that the source imports
     *   `com.voxmachinaaudio.player.ui.components.FolderBreadcrumb`
     *   (the canonical component), never a locally-declared composable named
     *   `NetworkBreadcrumb`/`ContentDirectoryBreadcrumb`/similar.
     * TA2 (user-observable): the network browse trail renders with the SAME
     *   elision, styling, and touch-target behavior as the local folder
     *   browser's breadcrumb — because it IS the same component, not a
     *   look-alike fork that could silently drift from it.
     * TA3 (semantics): Preserves the Gate 4 Antecessor ADAPTABLE verdict —
     *   reuse the canonical `FolderBreadcrumb`, do not fork a parallel
     *   network breadcrumb.
     *
     * Mutation trip: renaming the call site to a locally-defined composable
     * (even one with an identical signature) removes the `FolderBreadcrumb(`
     * literal and/or the import line, tripping this pin.
     */
    @Test
    fun `screen renders the canonical FolderBreadcrumb, not a forked composable`() {
        val src = stripLineComments(readSource())
        assertTrue(
            "expected `import com.voxmachinaaudio.player.ui.components.FolderBreadcrumb` in " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, the screen no longer imports the " +
                "canonical breadcrumb component",
            src.contains("import com.voxmachinaaudio.player.ui.components.FolderBreadcrumb"),
        )
        assertTrue(
            "expected a `FolderBreadcrumb(` call in ContentDirectoryBrowseScreen.kt -- if this fails, " +
                "the breadcrumb trail was removed or renamed away from the canonical component",
            src.contains("FolderBreadcrumb("),
        )
        assertFalse(
            "ContentDirectoryBrowseScreen.kt must never declare a locally-forked " +
                "`NetworkBreadcrumb`/`ContentDirectoryBreadcrumb` composable -- the Gate 4 Antecessor " +
                "verdict is ADAPTABLE (reuse FolderBreadcrumb), not NOVEL (fork a parallel component)",
            Regex("fun\\s+(NetworkBreadcrumb|ContentDirectoryBreadcrumb)\\s*\\(").containsMatchIn(src),
        )
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced `FolderBreadcrumb(` call
     *   window and asserts it contains `rootLabel = containerStack` (the
     *   root label is sourced from the live container stack), and that the
     *   window does NOT contain the bare literal `rootLabel = "Storage"`.
     * TA2 (user-observable): the trail's root crumb reads as the actual
     *   server/share name the user browsed into, not the local-storage
     *   "Storage" default that would be nonsensical on a network root.
     * TA3 (semantics): Preserves the Gate 4 contract that a network root is
     *   not local storage -- [FolderBreadcrumb]'s own `rootLabel` default
     *   exists so LOCAL callers can omit it, not so a network caller can
     *   silently inherit it.
     *
     * Mutation trip: deleting the `rootLabel = containerStack...` argument
     * (falling back to the "Storage" default) removes the required
     * substring, tripping this pin.
     */
    @Test
    fun `the FolderBreadcrumb call passes rootLabel from the container stack, never the Storage literal`() {
        val src = readSource()
        val window = stripLineComments(braceBalancedWindow(src, "FolderBreadcrumb("))
        assertTrue(
            "expected `rootLabel = containerStack` in the FolderBreadcrumb( ... ) window of " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, rootLabel is no longer sourced from " +
                "the live container stack",
            window.contains("rootLabel = containerStack"),
        )
        assertFalse(
            "the FolderBreadcrumb( ... ) window must never pass the literal `rootLabel = \"Storage\"` -- " +
                "a network root is not local storage; this would regress to the LOCAL-only default a " +
                "network caller must never inherit",
            window.contains("rootLabel = \"Storage\""),
        )
        assertTrue(
            "expected `pathSegments = containerStack.drop(1)` in the FolderBreadcrumb( ... ) window -- " +
                "if this fails, the trail's segment list no longer derives from the container stack with " +
                "the root excluded",
            window.contains("pathSegments = containerStack.drop(1)"),
        )
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced `FolderBreadcrumb(`
     *   call window and asserts BOTH its `onRootTap` and `onSegmentTap`
     *   trailing-lambda bodies contain the literal `onPopContainer()` call,
     *   and that each calls the shared `breadcrumbPopCount` helper with the
     *   correct `targetSize` expression for its own arm (`targetSize = 1` for
     *   `onRootTap`, `targetSize = index + 2` for `onSegmentTap`).
     * TA2 (user-observable): tapping the root crumb or an ancestor segment
     *   keeps the ViewModel-hoisted `currentNetworkContainerStack` in sync
     *   (the same persisted stack the tab-switch-restore path reads), not
     *   just the local composition's `containerStack` -- a stale VM stack
     *   would show the wrong drill-in depth after switching tabs and back --
     *   AND lands on the correct depth (the `targetSize` wiring), not merely
     *   SOME depth.
     * TA3 (semantics): Preserves the Gate 4 requirement that crumb taps use
     *   the SAME truncate-via-`onPopContainer` idiom the single-pop back
     *   button (`BackHandler`/`VoxScreenHeader.onBack`) already uses, rather
     *   than mutating `containerStack` alone. The actual pop-count MATH is
     *   proven by [ContentDirectoryBreadcrumbTruncationTest] against the
     *   extracted `breadcrumbPopCount` function -- this pin only guards that
     *   each call site WIRES the correct `targetSize` argument into it.
     *
     * Mutation trip: an `onRootTap`/`onSegmentTap` body that mutates
     * `containerStack` without calling `onPopContainer()`, or that wires the
     * wrong `targetSize` expression into `breadcrumbPopCount`, removes the
     * literal from that arm's window slice, tripping this pin.
     */
    @Test
    fun `onRootTap and onSegmentTap both route every pop through onPopContainer`() {
        val src = readSource()
        val window = stripLineComments(braceBalancedWindow(src, "FolderBreadcrumb("))
        val rootTapWindow = braceBalancedWindow(window, "onRootTap = {")
        val segmentTapWindow = braceBalancedWindow(window, "onSegmentTap = { index ->")
        assertTrue(
            "expected `onPopContainer()` inside the FolderBreadcrumb onRootTap lambda of " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, tapping the root crumb no longer " +
                "keeps the VM-hoisted currentNetworkContainerStack in sync",
            rootTapWindow.contains("onPopContainer()"),
        )
        assertTrue(
            "expected `breadcrumbPopCount(containerStack.size, targetSize = 1)` inside the FolderBreadcrumb " +
                "onRootTap lambda -- this is the pop-count wiring that truncates to the lone root crumb; " +
                "the math itself is proven by ContentDirectoryBreadcrumbTruncationTest",
            rootTapWindow.contains("breadcrumbPopCount(containerStack.size, targetSize = 1)"),
        )
        assertTrue(
            "expected `onPopContainer()` inside the FolderBreadcrumb onSegmentTap lambda of " +
                "ContentDirectoryBrowseScreen.kt -- if this fails, tapping an ancestor segment no longer " +
                "keeps the VM-hoisted currentNetworkContainerStack in sync",
            segmentTapWindow.contains("onPopContainer()"),
        )
        assertTrue(
            "expected `breadcrumbPopCount(containerStack.size, targetSize = index + 2)` inside the " +
                "FolderBreadcrumb onSegmentTap lambda -- this is the pop-count wiring that leaves the " +
                "TAPPED ancestor as the new leaf (pathSegments[index] maps to containerStack[index + 1] " +
                "since pathSegments excludes the root at index 0; truncating to size == index + 2 keeps " +
                "containerStack[0..index + 1] with the ancestor last()); the math itself is proven by " +
                "ContentDirectoryBreadcrumbTruncationTest",
            segmentTapWindow.contains("breadcrumbPopCount(containerStack.size, targetSize = index + 2)"),
        )
    }

    /**
     * Extracts the brace-balanced window starting at the actual opening `(`
     * or `{` found WITHIN [callPrefix] (e.g. `"FolderBreadcrumb("` anchors on
     * `(`; `"onSegmentTap = { index ->"` anchors on the `{`, NOT the trailing
     * `->` arrow), scanning forward for the matching top-level closer.
     * Mirrors [ContentDirectoryBrowseSortGateSourceGrepTest]'s own
     * brace-balanced window extraction, generalized to accept either an
     * opening paren or an opening brace as the anchor character so this same
     * helper serves both the outer call-argument window and the inner
     * trailing-lambda windows nested within it.
     *
     * Gate 4 cure-wave (P2, Logis) fix: this previously anchored on
     * `callPrefix.last()` -- correct for `"FolderBreadcrumb("` and
     * `"onRootTap = {"` (where the opening bracket IS the last character) but
     * WRONG for `"onSegmentTap = { index ->"`, whose last character is the
     * arrow's `>`. That accidentally balanced `>`/`}` instead of `{`/`}`,
     * which only "worked" because there happened to be no stray `>` inside
     * the actual `onSegmentTap` lambda body being windowed. Anchoring on the
     * first `{`/`(` actually present in [callPrefix] (regardless of what
     * follows it) makes this robust to a lambda-parameter prefix like
     * `index ->` intervening between the opening brace and the end of the
     * caller's chosen [callPrefix] string.
     */
    private fun braceBalancedWindow(src: String, callPrefix: String): String {
        val idx = src.indexOf(callPrefix)
        check(idx >= 0) {
            "expected to find '$callPrefix' -- if this call site moved or was renamed, this pin's own " +
                "anchor needs updating, not silently deleting"
        }
        val openCharOffset = callPrefix.indexOfFirst { it == '{' || it == '(' }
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
     * rejoins -- so a call left in the source only as a `//`-commented-out
     * line no longer satisfies a `contains(...)` presence check. Deliberately
     * does not understand block comments (`/* ... */`); the windows under
     * test here carry no such comments. Mirrors
     * [ContentDirectoryBrowseSortGateSourceGrepTest]'s own `stripLineComments`.
     */
    private fun stripLineComments(window: String): String =
        window.lineSequence()
            .joinToString("\n") { line -> line.substringBefore("//") }

    private fun readSource(): String {
        val file = findScreenFile()
            ?: throw IllegalStateException("ContentDirectoryBrowseScreen.kt not found under app/src/main/java")
        return file.readText()
    }

    private fun findScreenFile(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/ContentDirectoryBrowseScreen.kt"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/ui/screens/ContentDirectoryBrowseScreen.kt"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
