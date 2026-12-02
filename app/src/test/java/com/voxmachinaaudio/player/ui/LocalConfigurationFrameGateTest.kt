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

package com.voxmachinaaudio.player.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Twin Naves Gate 2 — INV-2d consumer-side enforcement (F4b).
 *
 * Pane-scoping ([com.voxmachinaaudio.player.ui.layout.TwoPaneHost]) does
 * nothing for a composable that reads `LocalConfiguration.current` as if it
 * were render-surface geometry — that composable still sees the DEVICE's
 * width/height, not its pane's. Gate 1's sweep found the 12 real production
 * sites under `app/src/main` and dispositioned each SAFE (direct reads or
 * correctly-keyed `remember`; see campaign §15a "Stale-Configuration"
 * artifact). This test is the standing gate: it fails the moment a NEW,
 * un-dispositioned `LocalConfiguration.current` read appears anywhere under
 * `app/src/main`, so the next Fabricator to add one is forced to disposition
 * it (convert to pane-safe measurement, or attest device-frame is correct —
 * e.g. a full-window `Dialog`/`Popup` per F4c) rather than silently letting
 * the count drift.
 *
 * **Disposition protocol for a legitimately new site:** add it to
 * [DISPOSITIONED_SITES] below with a comment recording WHY the device frame
 * is correct there (or why it was converted to a pane-safe read instead —
 * in which case it shouldn't appear in this list at all). A bare count bump
 * with no comment is itself a doctrine violation (Comment Audit law).
 *
 * Pure JVM file-scan, no Android framework. Two axes are tested:
 *  1. [violations against a synthetic allowlist] — proves the comparison
 *     mechanism itself catches a brand-new site and a count increase on an
 *     already-dispositioned file (the two ways F4b could be violated).
 *  2. [violations against the real tree] — the actual CI gate.
 */
class LocalConfigurationFrameGateTest {

    // ── Disposition ledger — Twin Naves Gate 1 sweep (campaign §15a) ─────────

    /**
     * file-path (relative to `app/src/main/java/com/voxmachinaaudio/player`)
     * → expected count of LIVE (non-comment) `LocalConfiguration.current` reads.
     *
     * 11 of the 12 entries below are the Gate 1 sweep's "ALL SAFE" disposition
     * (direct reads or correctly-keyed `remember`; zero un-keyed caches).
     * `EqDialogs.kt` carries F4c dialog-frame-mismatch residue already scoped
     * to Gate 5 (campaign §4 F4c) — SAFE here means "not a stale-cache bug",
     * not "pane-frame-correct"; its conversion is tracked at that gate, not
     * this test.
     *
     * `ui/components/QueueRail.kt` is REMOVED from this ledger at Twin Naves
     * Gate 4 (F4b disposition, campaign §7 Gate 4 deliverable): its single
     * site was converted from `LocalConfiguration.current.screenWidthDp` to
     * `BoxWithConstraints.maxWidth` (own-container measurement) — it no
     * longer reads `LocalConfiguration.current` at all, so it is safe drift
     * (a file dropping below its former count), not a violation.
     */
    private val DISPOSITIONED_SITES: Map<String, Int> = mapOf(
        "MainActivity.kt" to 1,
        "ui/components/AmbientStyleBlur.kt" to 3,
        "ui/components/AmbientStyleGlassVigil.kt" to 1,
        "ui/components/AmbientStyleSingularity.kt" to 1,
        "ui/components/SectionedSieveDialog.kt" to 1,
        "ui/screens/HeretikaScreen.kt" to 1,
        "ui/screens/NowPlayingScreen.kt" to 1,
        "ui/screens/eq/EqDialogs.kt" to 2,
    )

    // ── Pure scan / compare ───────────────────────────────────────────────────

    /**
     * True iff [line] is a LIVE (non-comment) `LocalConfiguration.current` read.
     *
     * Heuristic limitation (documented, not closed): this is a per-LINE prefix
     * check (`//` or `*` as the first non-whitespace token), not a real
     * lexer/parser. It does NOT track block-comment state across lines, so:
     *  - the INTERIOR of a bare `/* ... */` block comment (a continuation line
     *    that does not itself start with `*`, e.g. an unconventionally
     *    formatted block comment) would false-positive as live; and
     *  - a string literal whose contents happen to contain the literal text
     *    `LocalConfiguration.current` (e.g. an error message quoting the API
     *    name) would also false-positive as live.
     * Neither shape exists anywhere in the tree today (verified by this test's
     * own passing count against [DISPOSITIONED_SITES]), so the heuristic is
     * sound in practice; it would need a real parse if either shape is ever
     * introduced.
     */
    private fun isLiveConfigurationRead(line: String): Boolean {
        val trimmed = line.trimStart()
        if (trimmed.startsWith("//") || trimmed.startsWith("*")) return false
        return line.contains("LocalConfiguration.current")
    }

    /**
     * Scans every `.kt` file under [root], returning a map of file-path
     * (relative to [root]) → count of LIVE `LocalConfiguration.current` reads.
     * Files with zero live reads are omitted.
     */
    private fun scanForLiveConfigurationSites(root: File): Map<String, Int> {
        val result = mutableMapOf<String, Int>()
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val count = file.readLines().count(::isLiveConfigurationRead)
                if (count > 0) {
                    val relPath = file.relativeTo(root).path.replace('\\', '/')
                    result[relPath] = count
                }
            }
        return result
    }

    /**
     * Compares [actual] (a scan result) against [allowlist], returning a
     * human-readable violation message per offending file. A file is a
     * violation if it has MORE live sites than allowlisted, OR if it has any
     * live sites at all and is entirely absent from the allowlist. A file
     * with FEWER sites than allowlisted (someone converted a site away) is
     * NOT a violation — it is safe drift, not a new un-dispositioned site.
     */
    private fun findViolations(actual: Map<String, Int>, allowlist: Map<String, Int>): List<String> =
        actual.mapNotNull { (file, count) ->
            val allowed = allowlist[file] ?: 0
            if (count > allowed) {
                "$file: found $count live LocalConfiguration.current read(s), " +
                    "only $allowed dispositioned per Twin Naves F4b. Disposition the new " +
                    "site (convert to pane-safe measurement via LocalVoxDimensions, or " +
                    "attest the device frame is correct — e.g. a full-window Dialog/Popup " +
                    "per F4c) and record it in LocalConfigurationFrameGateTest.DISPOSITIONED_SITES."
            } else {
                null
            }
        }

    // ── Axis 1 — mechanism proof (synthetic, no file IO) ─────────────────────

    @Test
    fun `identical actual and allowlist produce no violations`() {
        val allowlist = mapOf("Foo.kt" to 2, "Bar.kt" to 1)
        val actual = mapOf("Foo.kt" to 2, "Bar.kt" to 1)
        assertTrue(findViolations(actual, allowlist).isEmpty())
    }

    @Test
    fun `fewer sites than allowlisted is not a violation`() {
        val allowlist = mapOf("Foo.kt" to 2)
        val actual = mapOf("Foo.kt" to 1)
        assertTrue(findViolations(actual, allowlist).isEmpty())
    }

    @Test
    fun `a brand-new undispositioned file is a violation`() {
        val allowlist = mapOf("Foo.kt" to 2)
        val actual = mapOf("Foo.kt" to 2, "NewScreen.kt" to 1)
        val violations = findViolations(actual, allowlist)
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("NewScreen.kt"))
    }

    @Test
    fun `a count increase on an already-dispositioned file is a violation`() {
        val allowlist = mapOf("Foo.kt" to 2)
        val actual = mapOf("Foo.kt" to 3)
        val violations = findViolations(actual, allowlist)
        assertEquals(1, violations.size)
        assertTrue(violations.single().contains("Foo.kt"))
    }

    @Test
    fun `isLiveConfigurationRead ignores KDoc and line-comment occurrences`() {
        assertTrue(!isLiveConfigurationRead("         * @param widthDp (from LocalConfiguration.current.screenWidthDp)"))
        assertTrue(!isLiveConfigurationRead(" *   val config = LocalConfiguration.current"))
        assertTrue(!isLiveConfigurationRead("    // val x = LocalConfiguration.current.screenWidthDp"))
        assertTrue(isLiveConfigurationRead("    val config = LocalConfiguration.current"))
        assertTrue(isLiveConfigurationRead("    val screenWidthDp = LocalConfiguration.current.screenWidthDp"))
    }

    // ── Axis 2 — the real CI gate ──────────────────────────────────────────

    private fun resolveSourceRoot(): File {
        val candidates = listOf(
            // Typical: JVM cwd is app/ (Gradle `:app` subproject)
            File("src/main/java/com/voxmachinaaudio/player"),
            // Fallback: JVM cwd is repo root
            File("app/src/main/java/com/voxmachinaaudio/player"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error(
                "Source root not found at any candidate path " +
                    "(JVM cwd = ${File(".").absolutePath}). Candidates tried:\n" +
                    candidates.joinToString("\n") { "  ${it.path} → absolute: ${it.absolutePath}" },
            )
    }

    @Test
    fun `no new undispositioned LocalConfiguration current sites under app-src-main`() {
        val root = resolveSourceRoot()
        val actual = scanForLiveConfigurationSites(root)
        val violations = findViolations(actual, DISPOSITIONED_SITES)
        assertTrue(
            "Twin Naves F4b / INV-2d violated — un-dispositioned LocalConfiguration.current " +
                "site(s) found:\n" + violations.joinToString("\n") { "  - $it" },
            violations.isEmpty(),
        )
    }
}
