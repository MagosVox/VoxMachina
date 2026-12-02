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

package com.voxmachinaaudio.player.ui.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Concordant Postures, G2 (C1): source-scan pins (the repo's `*SourceGrepTest` pattern) for the seams the pure
 * tests cannot reach: composables and ViewModel/Activity wiring. A re-introduced inline copy of the lock-base idiom, or an
 * Annex that hands the reel the configured policy, compiles and passes every pure row. Attestation standard:
 * `Doctrine/test_attestation_charter.md`.
 */
class SessionPolicyWitnessSourcePinTest {

    private val base = "app/src/main/java/com/voxmachinaaudio/player/"

    private fun root(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            File(dir, base).takeIf { it.isDirectory }?.let { return it }
            File(dir, base.removePrefix("app/")).takeIf { it.isDirectory }?.let { return it }
            dir = dir.parentFile
        }
        error("$base not found from CWD")
    }

    /** Code only: block and line comments removed, so a KDoc that NAMES the old idiom is not a copy of it. */
    private fun code(rel: String): String =
        File(root(), rel).readText()
            .replace(Regex("""(?m)^\s*/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .lines().joinToString("\n") { it.replace(Regex("""//.*$"""), "") }

    private fun allMainCode(): Map<String, String> =
        root().walkTopDown().filter { it.isFile && it.extension == "kt" }
            .associate { it.relativeTo(root()).path.replace('\\', '/') to code(it.relativeTo(root()).path) }

    /**
     * TA1 (what tested): the production source of `PlaybackViewModel.kt` and `MainActivity.kt` (comments stripped) holds no
     *   `regimeSelection` read at all, and no file under `app/src/main` reads `regimeSelection?.policy` straight into
     *   `refusesProcessorChain()` or `isModulatedDsd()`; `sessionPolicyOf` is declared in `ui/diagnostics/SessionPolicyWitness.kt`
     *   only; `StaticDiagnostics.sessionPolicy` delegates to it; `MainActivity` reads `sessionPolicy?.refusesProcessorChain()`
     *   at its five lockout sites; `sessionLockedByCreed` derives from `sessionPolicy`.
     * TA2 (user-observable): the lockout hosts (EQ, Convolver, Crossfeed, Resampler, Tuning Studio) and the creed's words cannot
     *   drift apart or silently return to the probe's published stamp (which names WIDE under a Bit Perfect first build).
     * TA3 (semantics): Concordant Postures C1 ("`sessionPolicyOf(diag)` replaces the six inline lock-base copies ... not a
     *   seventh beside them"); the session lock base (`architecture.md` ~:801); the G2 named seam.
     */
    @Test
    fun `the six inline lock-base copies are gone and only sessionPolicyOf remains`() {
        for (rel in listOf("ui/viewmodel/PlaybackViewModel.kt", "MainActivity.kt")) {
            assertFalse("$rel must not read regimeSelection directly; use sessionPolicyOf", code(rel).contains("regimeSelection"))
        }
        val inlineIdiom = Regex("""regimeSelection\??\.policy\??\.(refusesProcessorChain|isModulatedDsd)\(""")
        val offenders = allMainCode().filter { inlineIdiom.containsMatchIn(it.value) }.keys
        assertTrue("inline lock-base copies reintroduced in $offenders", offenders.isEmpty())

        val declaring = allMainCode().filter { Regex("""fun\s+sessionPolicyOf\s*\(""").containsMatchIn(it.value) }.keys
        assertEquals("sessionPolicyOf is declared in exactly one file", setOf("ui/diagnostics/SessionPolicyWitness.kt"), declaring)

        val vm = code("ui/viewmodel/PlaybackViewModel.kt")
        assertTrue(Regex("""get\(\)\s*=\s*sessionPolicyOf\(render,\s*device,\s*structural\)""").containsMatchIn(vm))
        assertTrue(Regex("""sessionLockedByCreed:\s*Boolean\s*get\(\)\s*=\s*sessionPolicy\?\.isModulatedDsd\(\)\s*==\s*true""").containsMatchIn(vm))

        val activity = code("MainActivity.kt")
        assertTrue(
            "the five lockout sites read the one witness",
            Regex("""\.sessionPolicy\?\.refusesProcessorChain\(\)\s*==\s*true""").findAll(activity).count() >= 5,
        )
    }

    /**
     * TA1 (what tested): `ArtificersAnnexScreen.kt` (comments stripped) derives `sessionPolicy` from `sessionPolicyOf(diag,
     *   sessionStructural)`, hands `deriveConsignmentReel` that witness and not the configured/intent policy, decides the
     *   Whetstone offer through `annexActive(...)` with the configured `intentPolicy`, and `MainActivity` supplies the
     *   classification snapshot's structural truth to the screen.
     * TA2 (user-observable): with the Annex open, a policy flip mid-track leaves the reel on the sounding session and the Whetstone
     *   on the NEXT session's intent; a Bit Perfect first build is witnessed from the build, not from the probe stamp.
     * TA3 (semantics): Concordant Postures I4 (reel keyed on the witness), I5 (offer by `annexActive`), C1 (Annex keeps `intentPolicy`
     *   for the Whetstone offer, `underWide` and the mismatch banner), the Regent's "Witness-only in G2".
     */
    @Test
    fun `the annex hands the reel the witness and the offer the intent`() {
        val annex = code("ui/screens/ArtificersAnnexScreen.kt")
        assertTrue(Regex("""val\s+sessionPolicy\s*=\s*sessionPolicyOf\(diag,\s*sessionStructural\)""").containsMatchIn(annex))
        assertTrue(Regex("""deriveConsignmentReel\(diag,\s*sessionPolicy\)""").containsMatchIn(annex))
        assertFalse(
            "the reel must never be keyed on the configured / intent policy",
            Regex("""deriveConsignmentReel\(\s*diag\s*,\s*(intentPolicy|activePolicy|diag\.configuredFidelityPolicy)""").containsMatchIn(annex),
        )
        assertTrue(Regex("""val\s+intentPolicy\s*=\s*diag\.configuredFidelityPolicy""").containsMatchIn(annex))
        assertTrue(Regex("""annexActive\(\s*diag\s*=\s*diag,\s*intentPolicy\s*=\s*intentPolicy""").containsMatchIn(annex))
        assertTrue(Regex("""sessionStructural\s*=\s*annexStructural""").containsMatchIn(code("MainActivity.kt")))
        assertTrue(
            "the offer is told the witness as well as the intent",
            Regex("""annexActive\([^)]*sessionPolicy\s*=\s*sessionPolicy""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(annex),
        )
    }

    /**
     * TA1 (what tested): `ArtificersAnnexScreen.kt` (comments stripped) computes `strikeEnabled` as exactly
     *   `whetstoneOffered && staged != committed`, once, and `whetstoneOffered` is the result of `annexActive(...)`.
     * TA2 (user-observable): Strike (the sole committer of the Whetstone) is live only while the Whetstone is offered AND the
     *   staged choice differs from the committed one; it is never live for a chip the Annex has greyed.
     * TA3 (semantics): I5 and I-BP-at-UI (the offer gates the commit, as the retired `annexActive && staged != committed` did);
     *   Concordant Postures C4. A source pin: the expression lives inside the composable and is not reachable at plain JVM.
     */
    @Test
    fun `strike is gated by the offer and a staged difference`() {
        val annex = code("ui/screens/ArtificersAnnexScreen.kt")
        assertEquals(
            1, Regex("""val\s+strikeEnabled\s*=\s*whetstoneOffered\s*&&\s*staged\s*!=\s*committed""").findAll(annex).count(),
        )
        assertTrue(Regex("""val\s+whetstoneOffered\s*=\s*annexActive\(""").containsMatchIn(annex))
    }

    /**
     * TA1 (what tested): the production call site of `launchStaticDiagnosticsCollector` in `PlaybackViewModel.kt` (comments
     *   stripped) passes `diagnostics = eng.playbackDiagnostics` and `structural = eng.classificationInputFlow.map { it?.structural }`,
     *   and the collector's `structural` parameter has NO default.
     * TA2 (user-observable): the playing session's build policy reaches the lockouts, the Annex's reel and Settings; a call site
     *   that drops or defaults the structural flow would silently return every witness to the probe's published stamp.
     * TA3 (semantics): Concordant Postures G2 (Logis P0-1, Scrutator P1-1); the Regent's "Witness-only in G2". The behaviour
     *   behind the argument is `PlaybackViewModelStructuralWiringTest`; this binds the production call site to the engine's flow.
     */
    @Test
    fun `the production call site feeds the collector the engine's classification flow`() {
        val vm = code("ui/viewmodel/PlaybackViewModel.kt")
        assertTrue(
            Regex(
                """launchStaticDiagnosticsCollector\(\s*diagnostics\s*=\s*eng\.playbackDiagnostics,\s*structural\s*=\s*eng\.classificationInputFlow\s*\.map\s*\{\s*it\?\.structural\s*\}""",
            ).containsMatchIn(vm),
        )
        val signature = vm.substringAfter("fun launchStaticDiagnosticsCollector(").substringBefore(") {")
        assertTrue(Regex("""structural:\s*(kotlinx\.coroutines\.flow\.)?Flow<[^>]*StructuralTruth\?>\s*,?\s*$""").containsMatchIn(signature.trim()))
        assertFalse("structural must be required", signature.contains("flowOf(null)"))
    }

    /**
     * TA1 (what tested): no file under `ui/` or `MainActivity.kt` (comments stripped) reads `regimeSelection?.policy` as a
     *   session-policy base, except the named allowlist: `ui/diagnostics/SessionPolicyWitness.kt` (the witness's own fallback)
     *   and `ui/screens/ArtificersAnnexScreen.kt`, where the single read is the INTENT fallback
     *   (`diag.configuredFidelityPolicy ?: diag.device?.regimeSelection?.policy`), not a witness.
     * TA2 (user-observable): no screen can name the probe's scan-time stamp as the playing session's posture; the Settings
     *   lock base and the Advanced Diagnostics line follow the build.
     * TA3 (semantics): Concordant Postures C1 (one function for the lock base; Settings and Advanced Diagnostics move onto the
     *   witness); the G2 named seam. Any new survivor must be added to this allowlist by name.
     */
    @Test
    fun `no UI file reads the published stamp as a session policy outside the named allowlist`() {
        val read = Regex("""regimeSelection\??\.policy""")
        val uiFiles = allMainCode().filter { it.key.startsWith("ui/") || it.key == "MainActivity.kt" }
        val readers = uiFiles.filter { read.containsMatchIn(it.value) }.keys
        assertEquals(
            setOf("ui/diagnostics/SessionPolicyWitness.kt", "ui/screens/ArtificersAnnexScreen.kt"),
            readers,
        )
        val annex = uiFiles.getValue("ui/screens/ArtificersAnnexScreen.kt")
        assertEquals("the Annex reads the stamp once", 1, read.findAll(annex).count())
        assertTrue(
            "...as the intent fallback",
            Regex("""val\s+intentPolicy\s*=\s*diag\.configuredFidelityPolicy\s*\?:\s*diag\.device\?\.regimeSelection\?\.policy""").containsMatchIn(annex),
        )
        assertTrue(
            Regex("""sessionPolicyOf\(diag,\s*sessionStructural\)""").containsMatchIn(uiFiles.getValue("ui/screens/AdvancedDiagnosticsScreen.kt")),
        )
    }
}
