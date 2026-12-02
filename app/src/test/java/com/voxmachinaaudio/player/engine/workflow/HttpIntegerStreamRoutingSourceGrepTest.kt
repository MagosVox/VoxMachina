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

package com.voxmachinaaudio.player.engine.workflow

import org.junit.Assert.assertEquals
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Sightless Decoder, Gate 2 §11.1 integer-lane
 * completion cure wave (Juris P0 re-ruling: WL-PIN-1 now applies fresh — the
 * reopen/routing shape now lives at 3 sites total across the campaign
 * (resolver float-lane + 2 integer-bypass HTTP branches), and the two integer branches
 * were anti-triplicated into [NetworkIntegerStreamRouting]'s single funnel, creating
 * the N-of-M door pattern this pin polices).
 *
 * **Scope (no false claim — see [NetworkIntegerStreamRouting]'s own corrected KDoc and
 * [AndroidPlaybackSourceResolver]'s scope note at its `HttpFlacStreamSource`/
 * `HttpPcmStreamSource` construction sites).** This pin covers ONLY the integer-lane
 * funnel: it asserts `HttpIntegerStreamSource(` and `HttpFlacIntegerStreamSource(` — the
 * two concrete integer-bypass network decoder source classes — are CONSTRUCTED
 * exclusively inside [NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback],
 * the single helper both `SessionCreationDispatcher.tryBuildIntegerSession`'s and
 * `QueueEventBridge.tryBuildIntegerPipelineForPrewarm`'s `isHttpUri` branches now call
 * through (Reductor anti-triplication mandate). It does NOT police the resolver's
 * float-lane `HttpFlacStreamSource`/`HttpPcmStreamSource` construction sites — Juris
 * ruled WL-PIN-1 inapplicable to that single-call-site-each shape at Gate 2's original
 * float-lane audit (§11).
 *
 * A future edit that constructs either integer class directly (bypassing the funnel)
 * would silently skip the libFLAC-first/ffmpeg-fallback shape (BD-I4) and the §11.1 P0
 * mislabel cure this cure wave built on top of the funnel's result — this pin trips the
 * build before that 4th door can ship un-inventoried.
 */
class HttpIntegerStreamRoutingSourceGrepTest {

    // Excludes each class's own `class Foo(` constructor-declaration line, which is
    // the only other place `HttpIntegerStreamSource(` / `HttpFlacIntegerStreamSource(`
    // can legitimately appear as a contiguous match in production source.
    private val integerCtorRegex = Regex("""(?<!class )HttpIntegerStreamSource\(""")
    private val flacIntegerCtorRegex = Regex("""(?<!class )HttpFlacIntegerStreamSource\(""")

    /**
     * TA1 (what tested): [NetworkIntegerStreamRouting.kt] contains exactly one
     *   construction call of each concrete integer source class (the ffmpeg fallback
     *   arm and the libFLAC-first arm, side by side in the same funnel).
     *
     * TA2 (user-observable): N/A directly — this is a structural pin, not a behavior
     *   change. Indirectly: the funnel's two-branch shape is what routes a listener's
     *   network-FLAC integer-bypass playback through libFLAC-first with an ffmpeg
     *   fallback (BD-I4); this test pins that shape stays intact and stays singular.
     *
     * TA3 (semantics): Preserves the §11.1 "ONE shared helper, not duplicated at both
     *   call sites" anti-triplication mandate (Reductor) — the funnel is the sole place
     *   both concrete classes are constructed.
     */
    @Test
    fun `NetworkIntegerStreamRouting constructs both integer sources exactly once each`() {
        val src = readSource("engine/workflow/NetworkIntegerStreamRouting.kt")
        assertEquals(
            "NetworkIntegerStreamRouting must construct HttpIntegerStreamSource exactly once " +
                "(the ffmpeg fallback arm) -- if this count changed, verify the funnel shape " +
                "was not duplicated or lost",
            1, integerCtorRegex.findAll(src).count(),
        )
        assertEquals(
            "NetworkIntegerStreamRouting must construct HttpFlacIntegerStreamSource exactly once " +
                "(the libFLAC-first arm) -- if this count changed, verify the funnel shape was " +
                "not duplicated or lost",
            1, flacIntegerCtorRegex.findAll(src).count(),
        )
    }

    /**
     * TA1 (what tested): Recursively scans every `.kt` file under
     *   `app/src/main/java` (blanking comment-only lines first, so a KDoc
     *   cross-reference to either class name followed by a paren in prose cannot
     *   inflate the count — mirrors the house census idiom), and asserts BOTH
     *   `HttpIntegerStreamSource(` and `HttpFlacIntegerStreamSource(` construction
     *   calls occur exactly once repo-wide, and that single occurrence is inside
     *   `NetworkIntegerStreamRouting.kt`.
     *
     * TA2 (user-observable): If a future edit adds a direct construction site
     *   elsewhere (e.g. a new session-build branch reaching for the concrete class
     *   instead of calling through the funnel), that branch would silently skip the
     *   libFLAC-first/ffmpeg-fallback shape (BD-I4) and the §11.1 P0 mislabel cure —
     *   a listener could see a network-FLAC integer-bypass session either lose the
     *   libFLAC decode entirely or mislabel its decoder on the Pipeline Card again.
     *   This test fails the build before that construction site can ship
     *   un-inventoried, catching the coverage gap at compile time.
     *
     * TA3 (semantics): WL-PIN-1 (laws_compendium §pins) — an N-of-M door pattern
     *   gets a whole-tree census grep-pin, not a fixed-file-list check (the
     *   "fixed-file-list blind spot" cure, Rite of the Pinned Doors finding W-3).
     *   This is that pin for the Gate-2 integer-lane funnel.
     */
    @Test
    fun `whole-tree census - both integer sources are constructed only inside NetworkIntegerStreamRouting`() {
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        var integerTotal = 0
        var flacIntegerTotal = 0
        var integerOutsideFunnel = 0
        var flacIntegerOutsideFunnel = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val stripped = stripCommentLines(file.readText())
            val integerCount = integerCtorRegex.findAll(stripped).count()
            val flacIntegerCount = flacIntegerCtorRegex.findAll(stripped).count()
            integerTotal += integerCount
            flacIntegerTotal += flacIntegerCount
            if (file.name != "NetworkIntegerStreamRouting.kt") {
                integerOutsideFunnel += integerCount
                flacIntegerOutsideFunnel += flacIntegerCount
            }
        }
        assertEquals(
            "expected exactly 1 repo-wide construction call of HttpIntegerStreamSource -- found " +
                "$integerTotal. A new construction site appeared (or the funnel's own call was " +
                "removed); route integer-bypass HTTP source construction through " +
                "NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback instead of " +
                "constructing the concrete class directly. Update this pin's own KDoc rather " +
                "than silently patching this assertion to match.",
            1, integerTotal,
        )
        assertEquals(
            "expected exactly 1 repo-wide construction call of HttpFlacIntegerStreamSource -- " +
                "found $flacIntegerTotal. A new construction site appeared (or the funnel's own " +
                "call was removed); route integer-bypass HTTP source construction through " +
                "NetworkIntegerStreamRouting.openHttpIntegerStreamWithFlacFallback instead of " +
                "constructing the concrete class directly. Update this pin's own KDoc rather " +
                "than silently patching this assertion to match.",
            1, flacIntegerTotal,
        )
        assertEquals(
            "HttpIntegerStreamSource must be constructed ONLY inside " +
                "NetworkIntegerStreamRouting.kt -- found $integerOutsideFunnel construction " +
                "call(s) elsewhere in the tree, bypassing the funnel",
            0, integerOutsideFunnel,
        )
        assertEquals(
            "HttpFlacIntegerStreamSource must be constructed ONLY inside " +
                "NetworkIntegerStreamRouting.kt -- found $flacIntegerOutsideFunnel construction " +
                "call(s) elsewhere in the tree, bypassing the funnel",
            0, flacIntegerOutsideFunnel,
        )
    }

    /**
     * Blanks out lines whose trimmed text begins with `*` or `//` (KDoc body lines
     * and line comments), so a prose cross-reference like `[HttpIntegerStreamSource]`
     * followed by an unrelated paren elsewhere in a KDoc block cannot be mistaken for
     * a production construction call by the whole-tree census.
     */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    private fun readSource(relativePathFromMainJava: String): String {
        val file = findSourceFile(relativePathFromMainJava)
            ?: throw IllegalStateException("source not found: $relativePathFromMainJava")
        return file.readText()
    }

    private fun findSourceFile(relativePathFromMainJava: String): File? {
        val root = findMainJavaRoot() ?: return null
        val candidate = File(root, relativePathFromMainJava)
        return if (candidate.exists()) candidate else null
    }

    private fun findMainJavaRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
