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

package com.voxmachinaaudio.player.network.util

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Walked Seam G1 cure wave 3, ITEM 2 (Reductor P1 +
 * Scrutator), WL-PIN-1 idiom (`Doctrine/laws_compendium.md` §pins; precedent:
 * [com.voxmachinaaudio.player.ui.components.AmbientPaletteGuardedLoaderSourceGrepTest]).
 *
 * The scheme→default-port rule has exactly ONE owner —
 * [EgressPolicy.defaultPortFor] — after the third hand-rolled copy
 * (`TlsTrustLadderRegistry.defaultPortFor`, a divergent `if (scheme == "http")
 * 80 else 443`) was folded into it. Its two prior consumers
 * ([EgressPolicy.schemeDefaultPortElided] and
 * `ServerEnrollmentFacade.canonicalAuthorityOrNull`) and the newly-folded
 * [com.voxmachinaaudio.player.network.trust.TlsTrustLadderRegistry.hostAndPort]
 * all route through it. Nothing new should re-introduce a hand-rolled
 * default-port spelling.
 *
 * **Why source-structural (WL-PIN-1).** A NEW hand-rolled `if (…) 443 else 80`
 * (or `== 443` / `== 80`) default-port copy would compile and behave plausibly
 * at the unit tier while silently re-forking the rule that only just got a
 * single owner — only reading the source goes RED against that regression. The
 * sanctioned owner deliberately expresses the rule as a `when` (`"https" -> 443`
 * arms), NOT the ternary/equality spellings this test forbids, so it does not
 * trip its own census; only a NEW copy elsewhere does.
 *
 * **Scope.** Pins the enumerated hand-rolled spellings (`443 else 80`,
 * `80 else 443`, `== 443`, `== 80`) — the shapes a quick default-port copy
 * takes. A future `when`-shaped duplicate is not caught by these regexes (it
 * would mirror the owner's own form); that residual is named here, not hidden.
 * Comment lines are stripped before the grep so a KDoc prose mention (e.g. this
 * package's own `if (port == 443)` doc prose) cannot satisfy or falsely trip a
 * pin.
 */
class DefaultPortRuleSingleOwnerSourceGrepTest {

    /** Blanks out lines whose trimmed text begins with `*` or `//` — mirrors
     *  [com.voxmachinaaudio.player.ui.components.AmbientPaletteGuardedLoaderSourceGrepTest.stripCommentLines]. */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    /** Locates the `app/src/main/java` (or `src/main/java`) root by walking up
     *  from the working directory — the same WL-PIN-1 whole-tree idiom. */
    private fun findMainJavaRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java"),
                File(dir, "src/main/java"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("app/src/main/java root not found")
    }

    @Test
    fun `scheme-default-port rule has a single owner -- no hand-rolled default-port spelling outside EgressPolicy`() {
        val mainRoot = findMainJavaRoot()
        val kotlinFiles = mainRoot.walkTopDown().filter { it.isFile && it.extension == "kt" }.toList()
        assertTrue(
            "source tree walk found no .kt files under app/src/main/java -- test harness is broken",
            kotlinFiles.isNotEmpty(),
        )

        // The hand-rolled default-port spellings a quick copy takes: the two
        // ternary orderings, and equality against a scheme default. The single
        // owner (EgressPolicy.defaultPortFor) uses a `when` with `443`/`80` arms,
        // which none of these match, so it does not trip its own census.
        val forbidden = Regex("""443\s+else\s+80|80\s+else\s+443|==\s*443\b|==\s*80\b""")
        val perFileCounts = mutableMapOf<String, Int>()
        for (file in kotlinFiles) {
            val occurrences = forbidden.findAll(stripCommentLines(file.readText())).count()
            if (occurrences > 0) perFileCounts[file.relativeTo(mainRoot).path] = occurrences
        }

        // EgressPolicy.kt is the sanctioned home of the rule -- allowed even if a
        // future refactor expressed it in one of these spellings; every OTHER
        // match is a re-forked copy and fails the build.
        val offenders = perFileCounts.keys.filterNot { it.endsWith("EgressPolicy.kt") }
        assertTrue(
            "a hand-rolled scheme->default-port spelling (443 else 80 / 80 else 443 / == 443 / == 80) " +
                "must live only at EgressPolicy.defaultPortFor -- every other site must call it. " +
                "Offending files: $offenders (all matches: $perFileCounts)",
            offenders.isEmpty(),
        )
    }
}
