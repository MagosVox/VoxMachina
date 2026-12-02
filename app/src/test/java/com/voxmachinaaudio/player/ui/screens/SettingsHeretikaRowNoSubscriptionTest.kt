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
 * Path-level proof artifact for Rite of the Other Account §Amendment 1
 * (The Rumble Beat) — A1.1-I5 enforcement.
 *
 * **Invariant A1.1-I5 (§A1.5.4):** Settings ABOUT *Codex Heretika* row
 * visual rendering is UNCHANGED by `xxviiRead`. The row must NOT subscribe
 * to or branch on the XXVII read-sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV) flow — the rumble beat is the
 * summons; the Settings entry remains its always-visible self.
 *
 * **Architect re-preflight P2:** the original spec proposed an instrumented
 * Compose test injecting a deliberately-erroring `xxviiRead: Flow<Boolean>`
 * to prove no subscription occurs. The simpler structural truth: if
 * `SettingsScreen` has no `xxviiRead` parameter and the file references no
 * read-sentinel state, no subscription is *possible*. Source-text
 * inspection is a stricter test than runtime-render-doesn't-throw — it
 * catches the regression at the seam where it would first be introduced
 * (a future maintainer adding the parameter "for symmetry").
 *
 * Mirrors `HeretikaScreenTitlesTest`'s source-text inspection idiom
 * (see `app/build.gradle.kts` — kotlin-reflect testImplementation is
 * shared with this test family).
 */
class SettingsHeretikaRowNoSubscriptionTest {

    private val settingsScreenFile: File by lazy {
        File("src/main/java/com/voxmachinaaudio/player/ui/screens/SettingsScreen.kt").also {
            assertTrue(
                "SettingsScreen.kt not found at expected relative path " +
                    "(test working directory is module root)",
                it.exists(),
            )
        }
    }

    @Test
    fun `SettingsScreen source references no XXVII read-sentinel surface`() {
        val source = settingsScreenFile.readText()
        // The XXVII dwell-sentinel surfaces by these names across the writer,
        // DAO, and announcer layers. If ANY appears in SettingsScreen.kt, the
        // Heretika row has been wired to subscribe to (or branch on) the
        // sentinel — directly violating A1.1-I5. The row must remain
        // always-visible and oblivious to the read state.
        val forbiddenSurfaces = listOf(
            "xxvii",                 // catches xxviiRead, codexXxviiReadFlow, recordCodexXxviiRead, etc.
            "codex_xxvii_read",      // the sanctum_events row value
            "heretikaSummonsAnnounced",
            "heretikaSummonsAnnounce",
            "FrontispieceUnlock",    // catches the announcer / its flow
        )
        val hits = forbiddenSurfaces.filter { source.contains(it, ignoreCase = true) }
        assertTrue(
            "SettingsScreen.kt must NOT reference the XXVII read-sentinel or the " +
                "Heretika summons-announce surface — A1.1-I5 (Rite of the Other " +
                "Account §Amendment 1 v3). The always-visible Codex Heretika row " +
                "must not subscribe to sentinel state. Found forbidden surfaces in " +
                "source: $hits",
            hits.isEmpty(),
        )
    }
}
