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

package com.voxmachinaaudio.player.data.enrichment.network

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * INV-5 "lookup-only" source-grep witness — Rite of the Attested Identity,
 * Gate 3 ("Network drip"). `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6 G3, §7 INV-5: "`/v2/submit`
 * MUST NOT be constructed by this client under any code path... A named test
 * asserts the client never constructs a submit request."
 *
 * **Source-grep, not a runtime/behavioral test — deliberately.** A runtime
 * test could only prove "the paths I called didn't submit," never "no path
 * ANYWHERE could." Since the whole point of INV-5 is a permanent structural
 * guarantee (a `/v2/submit` request is a materially different privacy/legal
 * act — a permanent public write — than the `/v2/lookup` reads this rite
 * performs), the strongest available proof is textual: the string
 * `"/v2/submit"` and the identifier `submit` do not appear ANYWHERE in the
 * enrichment network package's source. Mirrors the codebase's existing
 * source-grep idiom (e.g.
 * [com.voxmachinaaudio.player.data.CoalescedEnrichmentTier1ExclusionSourceGrepTest]).
 *
 * **NARROWED, not repealed — Rite of the Offered Signature §0 (Regent-ratified
 * G0, 2026-08-07).** `memory/proposed/campaign_rite_of_the_offered_signature.md`
 * §0, §7 OS-INV-3. The original absolute "no submit ANYWHERE in this codebase"
 * reading is now FALSE BY DESIGN:
 * [com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionClient]
 * DOES construct `/v2/submit` requests, under the user's own key, behind a
 * dedicated default-DENY consent (G2 scope). What survives, rewritten on the
 * record rather than silently deleted: the entire `data/enrichment/network`
 * package — this package, including [com.voxmachinaaudio.player.data.enrichment.network.AcoustIdApiClient]
 * itself — stays submit-free, unconditionally, forever. The submit path is
 * confined to the distinct, explicitly-named `data/enrichment/submission/`
 * package (OS-INV-3's own pinned location) — never inside this one. The two
 * tests below are UNCHANGED in substance (still grep this exact package,
 * still assert `/v2/submit`/`fun submit*` absence here); [submissionClient_liveOutsideTheGuardedNetworkPackage]
 * is new — it asserts the narrowing's other half: the submit client exists,
 * and it exists OUTSIDE this package, so this file's continued green run
 * means something (a package-isolation guard, not merely an absence-of-effort
 * guard).
 */
class AcoustIdNoSubmitSourceGrepTest {

    @Test
    fun no_v2_submit_literal_in_CODE_anywhere_in_the_enrichment_network_package() {
        // Grep the CODE, not the KDoc prose — this very file's own class KDoc
        // (and AcoustIdApiClient's own KDoc) legitimately DISCUSS "/v2/submit"
        // by name to explain why it is absent. Stripping comments before the
        // substring check is what makes this a genuine "no code path
        // constructs it" proof rather than a false positive on documentation.
        val sources = readEnrichmentNetworkPackageSources()
        for ((path, text) in sources) {
            assertFalse(
                "INV-5: '/v2/submit' must never be constructed in CODE — found in $path",
                stripKotlinComments(text).contains("/v2/submit"),
            )
        }
    }

    @Test
    fun no_function_named_submit_anywhere_in_the_enrichment_network_package() {
        val sources = readEnrichmentNetworkPackageSources()
        val submitFunctionPattern = Regex("""fun\s+submit\w*\s*\(""")
        for ((path, text) in sources) {
            assertFalse(
                "INV-5: no function named `submit*` may exist in the AcoustID/MB/CAA " +
                    "client package — found in $path",
                submitFunctionPattern.containsMatchIn(stripKotlinComments(text)),
            )
        }
    }

    @Test
    fun acoustIdApiClient_source_contains_lookup_but_not_submit_in_code() {
        val source = readEnrichmentNetworkPackageSources()
            .single { it.first.endsWith("AcoustIdApiClient.kt") }.second
        val code = stripKotlinComments(source)
        assertTrue(
            "AcoustIdApiClient must expose its /v2/lookup call site",
            code.contains("/v2/lookup"),
        )
        assertFalse(
            "AcoustIdApiClient must never construct a /v2/submit request",
            code.contains("/v2/submit"),
        )
    }

    /**
     * **OS-INV-3 package-isolation guard.** Confirms the narrowing's other
     * half: `AcoustIdSubmissionClient.kt` exists as a SIBLING of this
     * package (`data/enrichment/submission/`, not
     * `data/enrichment/network/submission/` or any path nested under
     * `network`), and its own source DOES contain `/v2/submit` — i.e. this
     * is genuinely where the submit capability lives, not merely absent from
     * both places. Without this test, an accidental future placement of the
     * submit client back inside `network/` (or a deletion of it altogether)
     * would leave every other test in this file green while OS-INV-3's own
     * "confined to a distinct, explicitly-named package" guarantee silently
     * failed.
     */
    @Test
    fun submissionClient_liveOutsideTheGuardedNetworkPackage() {
        val networkDir = findPackageDir("data/enrichment/network")
        val submissionDir = findPackageDir("data/enrichment/submission")

        val clientFile = File(submissionDir, "AcoustIdSubmissionClient.kt")
        assertTrue(
            "AcoustIdSubmissionClient.kt must exist in data/enrichment/submission/",
            clientFile.exists(),
        )
        assertTrue(
            "the submission package must be a SIBLING of, not nested under, " +
                "the guarded network package",
            submissionDir.canonicalPath != networkDir.canonicalPath &&
                !submissionDir.canonicalPath.startsWith(networkDir.canonicalPath + File.separator),
        )
        assertTrue(
            "AcoustIdSubmissionClient must construct /v2/submit — it is the " +
                "narrowing's designated home for the capability this file's " +
                "other tests forbid inside data/enrichment/network",
            stripKotlinComments(clientFile.readText()).contains("/v2/submit"),
        )
    }

    private fun findPackageDir(relativePackagePath: String): File {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relativePackagePath"), File(dir, "src/main/java/com/voxmachinaaudio/player/$relativePackagePath"))
            for (f in candidates) {
                if (f.exists() && f.isDirectory) return f
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("$relativePackagePath package not found from CWD=$cwd")
    }

    /** Strips `//` line comments and `/* */` block comments (KDoc included) —
     *  a deliberately simple regex pass, not a real Kotlin lexer. Sufficient
     *  here because this rite's own source never puts `/v2/submit` inside a
     *  string literal that spans a comment boundary; a more sophisticated
     *  tokenizer is not worth the complexity for a single-package audit. */
    private fun stripKotlinComments(source: String): String =
        source
            .replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""//[^\n]*"""), "")

    private fun readEnrichmentNetworkPackageSources(): List<Pair<String, String>> {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        val rel = "src/main/java/com/voxmachinaaudio/player/data/enrichment/network"
        var dir: File? = cwd
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$rel"), File(dir, rel))
            for (f in candidates) {
                if (f.exists() && f.isDirectory) {
                    return f.listFiles { file -> file.extension == "kt" }
                        ?.map { it.path to it.readText() }
                        ?: emptyList()
                }
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("data/enrichment/network package not found from CWD=$cwd")
    }
}
