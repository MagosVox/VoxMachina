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

package com.voxmachinaaudio.player.data.enrichment.submission

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * [ContributionWorker.schedulePeriodic]/[ContributionWorker.cancelAll]
 * production reachability — Rite of the Retired Offering, Gate 1 gate-close
 * remediation, Scrutator P1 ("wire the periodic backstop — it's a G1
 * deliverable"). `memory/proposed/campaign_rite_of_the_retired_offering.md`
 * §2 G1.
 *
 * The ORIGINAL build shipped [ContributionWorker.schedulePeriodic]/
 * [ContributionWorker.cancelPeriodic]/[ContributionWorker.cancelAll] as
 * unreachable dead code — no production caller anywhere — while the
 * class's own KDoc cited a "G1 = the data + network + durable-worker engine
 * ONLY" scope line that does not exist in the campaign document. This test
 * would FAIL against that prior shape (zero hits outside this class's own
 * declaration file). Mirrors
 * [AcoustIdSubmissionDormancyTest][com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionDormancyTest]'s
 * own grep-the-real-sources idiom — the wiring itself is the invariant.
 */
class ContributionWorkerPeriodicBackstopWiringTest {

    @Test
    fun `schedulePeriodic has a production caller outside ContributionWorker's own declaration`() {
        val hits = grepMainSources("ContributionWorker.schedulePeriodic(") { path, _ -> !path.endsWith("ContributionWorker.kt") }
        assertTrue(
            "ContributionWorker.schedulePeriodic must be reachable from a real production trigger " +
                "(MainActivity's onSubmissionConsentChanged, mirroring onEgressConsentChanged's own " +
                "EnrichmentFetchWorker.schedulePeriodic wiring) — found NONE.",
            hits.isNotEmpty(),
        )
    }

    @Test
    fun `cancelAll has a production caller outside ContributionWorker's own declaration`() {
        val hits = grepMainSources("ContributionWorker.cancelAll(") { path, _ -> !path.endsWith("ContributionWorker.kt") }
        assertTrue(
            "ContributionWorker.cancelAll must be reachable from a real production trigger " +
                "(MainActivity's onSubmissionConsentChanged consent-OFF branch) — found NONE.",
            hits.isNotEmpty(),
        )
    }

    private fun grepMainSources(needle: String, pathFilter: (String, String) -> Boolean): List<String> {
        val root = findAppSrcMain()
        val hits = mutableListOf<String>()
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val code = stripKotlinComments(file.readText())
                if (code.contains(needle) && pathFilter(file.path, code)) {
                    hits.add(file.path)
                }
            }
        return hits
    }

    /** Blanks line comments and block comments (KDoc included) in ONE left-to-right pass that consumes strings (raw triple-quoted included)
     *  and char literals whole, so a comment opener inside one opens nothing, and a line comment is never read for a block opener. */
    private fun stripKotlinComments(source: String): String =
        Regex("""\x22{3}[\s\S]*?\x22{3}|\x22[^\x22\\\n]*+(?:\\.[^\x22\\\n]*+)*+\x22|'(?:\\u[0-9a-fA-F]{4}|\\.|[^'\\\n])'|//[^\n]*|/\*[\s\S]*?\*/""")
            .replace(source) { if (it.value.startsWith("/")) "" else it.value }

    private fun findAppSrcMain(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/src/main"), File(dir, "src/main"))
            for (f in candidates) {
                if (f.exists() && f.isDirectory) return f
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("app/src/main not found from CWD=$cwd")
    }

    /** Sanity: this test file's own grep helper must not accidentally count
     *  itself (it lives in `data/enrichment/submission`, a `.kt` file, but
     *  its own strings above would trivially self-match `walkTopDown` if
     *  main sources ever included test sources — they never do, since
     *  [findAppSrcMain] resolves `app/src/main` specifically, not
     *  `app/src/test`). No production code lives outside `app/src/main`. */
    @Test
    fun `grep root resolves to app-src-main, never app-src-test`() {
        val root = findAppSrcMain()
        assertFalse(root.path.replace('\\', '/').contains("src/test"))
    }
}
