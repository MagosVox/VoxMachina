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
 * **RETIRED as a dormancy guard, ON THE RECORD — Rite of the Offered
 * Signature, Gate 2 ("Submission surface + activation").** `memory/proposed/
 * campaign_rite_of_the_offered_signature.md` §6 G2, §7 OS-INV-7: "G1's submit
 * client + candidate query ship unreachable from any invocation path until G2
 * closes." **G2 is the close** — it wires the review/attestation/consent
 * surface that OS-INV-7 named as the activation trigger, so every assertion
 * this class originally made ("no production caller") is now, BY DESIGN,
 * false.
 *
 * Per the campaign's own instruction (§6 G2), this is NOT a silent deletion —
 * the three original assertions are INVERTED below, each with an explicit
 * pointer to its new production call site, so this class now stands witness
 * to ACTIVATION the same way it once stood witness to dormancy. A future
 * regression that accidentally re-severed one of these wires (e.g. a
 * refactor that stopped constructing [AcoustIdSubmissionClient] from
 * [com.voxmachinaaudio.player.MainActivity]) would fail one of these
 * tests, which is the point: the wiring itself is now the invariant.
 *
 * **[AcoustIdNoSubmitSourceGrepTest][com.voxmachinaaudio.player.data.enrichment.network.AcoustIdNoSubmitSourceGrepTest]
 * is UNTOUCHED and remains permanent (OS-INV-3).** That test's own guard —
 * the `data/enrichment/network` package stays submit-free FOREVER — is a
 * DIFFERENT invariant from this class's original dormancy claim, and G2 does
 * not lift it. This class's own three constructions/calls below all live in
 * `data/enrichment/submission/`, `ui/viewmodel/`, or `MainActivity.kt` —
 * never inside `data/enrichment/network/` — so both invariants hold
 * simultaneously post-G2.
 */
class AcoustIdSubmissionDormancyTest {

    @Test
    fun `AcoustIdSubmissionClient now has a production construction site (G2 activation)`() {
        val hits = grepMainSources("AcoustIdSubmissionClient(") { path, _ -> !path.endsWith("AcoustIdSubmissionClient.kt") }
        assertTrue(
            "G2 activation expects AcoustIdSubmissionClient to be constructed by production " +
                "code (MainActivity's acoustIdSubmissionVm factory) — found NONE. If this " +
                "legitimately regressed to dormant, OS-INV-7 must be re-asserted explicitly, " +
                "not left as a silently-failing leftover of this class's prior form.",
            hits.isNotEmpty(),
        )
    }

    @Test
    fun `submittableFingerprintCandidates now has a production caller (G2 activation)`() {
        val hits = grepMainSources("submittableFingerprintCandidates") { path, _ -> !path.endsWith("PendingEnrichmentDao.kt") }
        assertTrue(
            "G2 activation expects PendingEnrichmentDao.submittableFingerprintCandidates to " +
                "have a production caller (AcoustIdSubmissionRepository) — found NONE.",
            hits.isNotEmpty(),
        )
    }

    @Test
    fun `AcoustIdKeystore now has production callers beyond its own declaration (G2 activation)`() {
        val hits = grepMainSources("AcoustIdKeystore.") { path, _ -> !path.endsWith("AcoustIdKeystore.kt") }
        assertTrue(
            "G2 activation expects AcoustIdKeystore to be read/written by production code " +
                "(MainActivity's key-entry wiring) — found NONE.",
            hits.isNotEmpty(),
        )
    }

    /**
     * OS-INV-3's own permanent half — sanity-checked HERE too (belt-and-
     * braces alongside [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdNoSubmitSourceGrepTest]'s
     * own dedicated coverage): none of the activation call sites this class
     * now asserts EXIST may live inside `data/enrichment/network/` — G2
     * activating the submission path must never migrate it into the
     * permanently-submit-free lookup package.
     */
    @Test
    fun `no activation call site lives inside data-enrichment-network (OS-INV-3 stays permanent)`() {
        val root = findAppSrcMain()
        val networkPackageDir = File(root, "java/com/voxmachinaaudio/player/data/enrichment/network")
        val hits = mutableListOf<String>()
        networkPackageDir.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val code = stripKotlinComments(file.readText())
                if (code.contains("AcoustIdSubmissionClient(") ||
                    code.contains("submittableFingerprintCandidates") ||
                    code.contains("AcoustIdKeystore.")
                ) {
                    hits.add(file.path)
                }
            }
        assertFalse(
            "OS-INV-3 violation — a submission-path symbol reached data/enrichment/network/: $hits",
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
}
