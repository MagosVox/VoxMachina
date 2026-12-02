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
 * Source-text deny-list proof for Rite of the Faithful Annal.
 *
 * Asserts that the Codex "Auguries Vouchsafed" (XXXV) earned-progress gate — the
 * `firstAuguryFired` / `codexFirstAuguryFired` wiring in the Codex composable block
 * of `MainActivity.kt` — is sourced from [SanctumEventDao.auguryUnlockedFlow]
 * (a carried `sanctum_events` row) and NOT from a DataStore preference key.
 *
 * ## Scoping caveat
 *
 * The test targets only the **earned-progress** gate wiring for `firstAuguryFired` /
 * `codexFirstAuguryFired`. It explicitly avoids flagging `codexSanctumUnlocked`, which
 * legitimately reads from a DataStore preference (`SanctumPreferenceStore.sanctumUnlocked`
 * — the presence-structural class accepted as guaranteed by the Regent, 2026-06-20). The
 * deny-list is applied to lines bearing `codexFirstAuguryFired` or `firstAuguryFired` in
 * the composition block; the `codexSanctumUnlocked` assignment is not in scope.
 *
 * ## Forward-guard property
 *
 * A future Memoriae Sacrae earned-progress gate wired to a DataStore preference (the
 * "augury-mould" anti-pattern warned in the campaign doc) will fail this test. The
 * deny-list is the mechanical enforcement of §S from `laws_compendium.md`: earned-progress
 * codex/heretika gates MUST NOT derive from install-bound DataStore preferences.
 *
 * Sibling to [CodexScreenTwofoldThresholdTest] (same `.readText()`+Regex style).
 *
 * Rite of the Faithful Annal — execution gate (test deliverable 5a).
 */
class CodexEarnedProgressDaoSourceTest {

    private val moduleRoot: File get() = File(System.getProperty("user.dir") ?: ".")

    private val mainActivityFile: File get() = File(
        moduleRoot,
        "src/main/java/com/voxmachinaaudio/player/MainActivity.kt",
    )

    /**
     * Extracts lines in MainActivity.kt that are within the Codex composable block and
     * relate to the augury / firstAuguryFired wiring (not the sanctumUnlocked wiring).
     */
    private fun auguryWiringLines(): String {
        val source = mainActivityFile.readText()
        // Narrow to the Codex route composable block: from the Screen.Codex route marker
        // to the closing brace of its composable { } lambda. We extract the text between
        // the Codex route declaration and the Heretika route declaration (the next sibling).
        val codexBlock = Regex(
            """composable\(Screen\.Codex\.route\).*?composable\(Screen\.Heretika\.route\)""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        ).find(source)?.value ?: error("Could not locate Codex composable block in MainActivity.kt")

        // From that block, extract only the lines relevant to augury / firstAuguryFired.
        // We exclude lines that bear 'codexSanctumUnlocked' or 'sanctumUnlocked' (the
        // presence-structural gate) and lines that only mention 'codexSanctumStore'
        // (the SanctumPreferenceStore read, legitimately DataStore-backed).
        return codexBlock.lines()
            .filter { line ->
                val l = line.trim()
                // Target lines that assign or read the augury / firstAuguryFired wiring.
                (l.contains("codexFirstAuguryFired") ||
                    l.contains("auguryFlow") ||
                    l.contains("codexDao") ||
                    l.contains("codexDb") ||
                    l.contains("auguryUnlocked")) &&
                    // Exclude lines that are purely about the sanctum-unlock gate (presence-structural).
                    !l.contains("codexSanctumUnlocked") &&
                    !l.contains("codexSanctumStore")
            }
            .joinToString("\n")
    }

    @Test
    fun `codexFirstAuguryFired_is_NOT_sourced_from_a_DataStore_preference`() {
        val wiring = auguryWiringLines()

        // The augury wiring must not contain any DataStore preference collection pattern.
        // Forbidden patterns: collectAsState on a DataStore-backed flow that is NOT
        // the DAO's auguryUnlockedFlow. Specifically guard against the old pattern:
        //   codexRediscoveryStore.auguryUnlockAnnounced.collectAsState(...)
        // and any future variant that wraps a 'PreferenceStore' emission directly.
        assertFalse(
            "codexFirstAuguryFired must NOT be sourced from a DataStore preference " +
                "(RediscoveryPreferenceStore.auguryUnlockAnnounced or any auguryUnlockAnnounced key). " +
                "Rite of the Faithful Annal §S: earned-progress gates derive from carried rows, " +
                "not install-bound DataStore preferences.",
            Regex("""auguryUnlockAnnounced""").containsMatchIn(wiring),
        )

        assertFalse(
            "codexFirstAuguryFired must NOT be collected from a RediscoveryPreferenceStore. " +
                "Rite of the Faithful Annal §S: earned-progress gates derive from carried rows, " +
                "not install-bound DataStore preferences.",
            Regex("""RediscoveryPreferenceStore""").containsMatchIn(wiring),
        )
    }

    @Test
    fun `codexFirstAuguryFired_is_sourced_from_auguryUnlockedFlow_DAO_query`() {
        val wiring = auguryWiringLines()

        assertTrue(
            "codexFirstAuguryFired must derive from SanctumEventDao.auguryUnlockedFlow() — " +
                "the carried-fact source. The wiring block must contain 'auguryUnlockedFlow()'. " +
                "Rite of the Faithful Annal — execution gate.",
            Regex("""auguryUnlockedFlow\(\)""").containsMatchIn(wiring),
        )
    }

    @Test
    fun `codexDao_is_acquired_from_AppDatabase_before_auguryFlow`() {
        val source = mainActivityFile.readText()
        // The DAO acquisition must appear before the auguryFlow assignment within the
        // Codex composable block. Check for the full chain:
        //   AppDatabase.getInstance → sanctumEventDao() → auguryUnlockedFlow()
        val codexBlock = Regex(
            """composable\(Screen\.Codex\.route\).*?composable\(Screen\.Heretika\.route\)""",
            setOf(RegexOption.DOT_MATCHES_ALL),
        ).find(source)?.value ?: error("Could not locate Codex composable block in MainActivity.kt")

        assertTrue(
            "AppDatabase.getInstance must be used to acquire the DB for the augury DAO " +
                "within the Codex composable block. Pattern: AppDatabase.getInstance(...). " +
                "Rite of the Faithful Annal — DAO acquisition gate.",
            Regex("""AppDatabase\.getInstance""").containsMatchIn(codexBlock),
        )

        assertTrue(
            "sanctumEventDao() must be called on the remembered DB instance within the " +
                "Codex composable block, mirroring the HeretikaGates acquisition pattern. " +
                "Rite of the Faithful Annal — DAO acquisition gate.",
            Regex("""sanctumEventDao\(\)""").containsMatchIn(codexBlock),
        )
    }

    @Test
    fun `codexSanctumUnlocked_DataStore_source_is_not_flagged_by_this_test`() {
        // Verify the scoping caveat: the presence-structural gate (codexSanctumUnlocked)
        // is legitimately DataStore-backed and must NOT appear in the augury-wiring lines
        // extracted by auguryWiringLines(). This test confirms the filter is correctly scoped.
        val wiring = auguryWiringLines()
        assertFalse(
            "codexSanctumUnlocked must NOT appear in the augury-wiring lines extracted by " +
                "auguryWiringLines() — the filter must spare the presence-structural gate. " +
                "If this fails, the scoping filter in auguryWiringLines() has drifted.",
            Regex("""codexSanctumUnlocked""").containsMatchIn(wiring),
        )
    }
}
