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

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Sure Retreat — source pin, mirroring the established
 * `*SourceGrepTest` discipline of [ContentDirectoryBrowseSortGateSourceGrepTest]
 * (its `readSource`/`findSourceFile`/comment-strip helpers). This is NOT a
 * WL-PIN-1 render-door pin: WL-PIN-1 binds to the network render-door family and
 * mandates a whole-`app/src/main` census, which this guard deliberately declines
 * because the hazard here is receiver-type-scoped, not site-scoped (see SCOPE
 * below), exactly as the sibling sort-gate source pin is likewise exempt.
 *
 * ## What this closes
 *
 * A field-reported crash: pressing Back while browsing a network server two or
 * more folders deep in the Streaming tab crashed the app (no crash at the
 * top-level server listing). Root cause: the two folder-pop back paths in
 * `ContentDirectoryBrowseScreen.kt` called `containerStack.removeLast()`.
 * `containerStack` is a Compose `SnapshotStateList`, i.e. a `java.util.List`,
 * and `List.removeLast()` / `removeFirst()` are `java.util.SequencedCollection`
 * default methods added to the platform `List` interface in **API 35
 * (Android 15)**. Compiled against `compileSdk 36` the call binds to that
 * platform member (a member always wins over the same-signature kotlin-stdlib
 * extension); on any `minSdk 29`–34 device the on-device `List` interface has
 * no such member, so the call throws `NoSuchMethodError`. The cure swaps both
 * sites to `removeAt(containerStack.lastIndex)` — byte-identical semantics,
 * resolving to the ancient `List.remove(int)`, safe on every API level, and the
 * SAME idiom the breadcrumb-tap handlers in this file already use.
 *
 * ## Testing strategy (source inspection)
 *
 * `ContentDirectoryBrowseScreen.kt` is a Compose screen with no test-friendly
 * constructor for this narrow structural concern, and the defect cannot be
 * witnessed on the project's own API-36 emulator (the crash is API-<35-only —
 * on API 35+ the member exists and `removeLast()` runs fine). So the guard is a
 * source pin, consistent with the project's established `*SourceGrepTest` idiom.
 *
 * ## SCOPE — deliberately file-scoped, NOT a whole-`app/src/main` census
 *
 * The `SequencedCollection` family (`removeLast`/`removeFirst`/`addFirst`/
 * `addLast`/`getFirst`/`getLast`/`reversed`) is a runtime hazard ONLY on a
 * `java.util.List` receiver. Elsewhere in the app the same method NAMES appear
 * on `kotlin.collections.ArrayDeque` and `java.util.concurrent.ConcurrentLinkedDeque`
 * receivers, which declare their own members and are safe at every API level —
 * so a whole-tree ban would encode a false premise. This file's list receivers
 * are all `SnapshotStateList`/`List` (no `ArrayDeque` anywhere in it), so the
 * whole family is correctly bannable HERE and only here.
 *
 * ## Test attestation (charter)
 *
 * TA1 (mechanical): the comment-stripped source of `ContentDirectoryBrowseScreen.kt`
 *   contains zero `SequencedCollection`-family member calls, and the two
 *   folder-pop back paths read `removeAt(containerStack.lastIndex)`.
 * TA2 (user-observable): a listener browsing a network server (Subsonic/
 *   Jellyfin/Plex/DLNA) two or more folders deep can press Back — the device
 *   back gesture or the on-screen header back — without the app crashing, on
 *   every supported device down to minSdk 29 (Android 10).
 * TA3 (semantics): a future edit that reverts either back path to
 *   `removeLast()`, or reaches for any other API-35 `SequencedCollection`
 *   member (`getLast()`, `addFirst()`, `.reversed()`, …) on this file's
 *   `SnapshotStateList` receiver, trips this pin — the whole family is banned
 *   file-scoped and the safe `removeAt(lastIndex)` idiom is positively pinned.
 */
class ContentDirectoryBrowseBackNavRemoveSafeSourceGrepTest {

    @Test
    fun `no API-35 SequencedCollection member calls survive in the browse screen`() {
        val src = stripComments(readSource())
        val family = Regex("""\.(removeLast|removeFirst|addFirst|addLast|getFirst|getLast|reversed)\s*\(""")
        val hits = family.findAll(src).map { it.value }.toList()
        assertEquals(
            "ContentDirectoryBrowseScreen.kt must call NO java.util.List SequencedCollection " +
                "member (API 35, crashes on minSdk 29–34) on its SnapshotStateList receivers — " +
                "use removeAt(lastIndex)/add(...)/first()/last()/asReversed() instead. Found: $hits",
            0,
            hits.size,
        )
    }

    @Test
    fun `both folder-pop back paths use the safe removeAt(lastIndex) idiom`() {
        val src = stripComments(readSource())
        // Anchor on the shape UNIQUE to the two folder-pop back paths: the
        // `size > 1` depth guard wrapping `removeAt(lastIndex)` + `onPopContainer()`.
        // The device BackHandler and the header `onBack` both read exactly this.
        // The breadcrumb-tap handlers pop inside a `repeat(...)` loop with NO such
        // guard, so they do NOT match here — which is the whole point: a plain
        // file-wide count of `removeAt(lastIndex)` would be trivially satisfied by
        // the three breadcrumb sites alone, leaving this test green even if BOTH
        // back paths reverted to `removeLast()`. Anchored on the guarded shape, a
        // revert of either back path drops the count below 2 and reddens THIS test,
        // not merely Test 1's file-wide family ban.
        // `;?` between the two statements tolerates a lawful semicolon-joined
        // single-line reformatting (Kotlin permits `stmt; stmt`) — the widening is
        // strictly additive: it never lets a `removeLast()` revert pass (that drops
        // the `removeAt(...)` token the pattern requires), it only avoids a
        // false-redden on a semantically-identical reflow.
        val backPathPop = Regex(
            """if\s*\(\s*containerStack\.size\s*>\s*1\s*\)\s*\{\s*""" +
                """containerStack\.removeAt\(\s*containerStack\.lastIndex\s*\)\s*;?\s*""" +
                """onPopContainer\(\s*\)""",
        )
        val backPaths = backPathPop.findAll(src).count()
        assertEquals(
            "expected EXACTLY the two folder-pop back paths (device BackHandler + header " +
                "onBack) to pop via the guarded " +
                "`if (containerStack.size > 1) { containerStack.removeAt(containerStack.lastIndex); " +
                "onPopContainer() }` idiom — found $backPaths. Below 2 means a back path reverted " +
                "to removeLast() or drifted off the safe idiom; above 2 means an unreviewed new " +
                "guarded-pop site.",
            2,
            backPaths,
        )
    }

    // ---- helpers (mirror ContentDirectoryBrowseSortGateSourceGrepTest) -------

    /** Strip both `//` line comments and `/* … */` block comments so a comment
     *  that merely NAMES `removeLast()` (as this cure's own rationale comments
     *  do) never false-trips the family ban. */
    private fun stripComments(src: String): String =
        src.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .lineSequence()
            .joinToString("\n") { line -> line.substringBefore("//") }

    private fun readSource(): String {
        val file = findSourceFile("ContentDirectoryBrowseScreen.kt")
            ?: throw IllegalStateException("ContentDirectoryBrowseScreen.kt not found under app/src/main/java")
        return file.readText()
    }

    private fun findSourceFile(fileName: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/ui/screens/$fileName"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/ui/screens/$fileName"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
