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

package com.voxmachinaaudio.player.doctrine

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * **TA1** — `library.L1` "Playlist Entries Are User-Authored Facts" is
 * codified in the new `Doctrine/library_charter.md` sub-charter, AND
 * indexed in `Doctrine/laws_compendium.md` under a §5 (or higher) section
 * naming `library_charter.md`.
 *
 * **TA2** — The Listener never finds their playlist silently rewritten
 * by the Engine without explicit consent or explicit user-driven action
 * (Magos Juris P2 v6 reframing — TA2 user-observable, not governance-
 * level). The codification ensures every future campaign that touches
 * playlist persistence has a doctrinal anchor to cite, and every Forge
 * World audit has a fixed reference for the "did you violate L1" check.
 *
 * **TA3** — Doctrinal-coherence invariant. Without codification the
 * three-register design (view dedup / resolver fallthrough / playlist
 * sacred) drifts back into the "everyone interprets it slightly
 * differently" failure mode that the v1 Rite of Collation hit.
 *
 * Rite of Collation — Gate 3.
 */
class LibraryL1CodificationTest {

    private val projectRoot: File by lazy {
        // System.getProperty("user.dir") on JVM tests is the module root (`app/`).
        File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".")
    }

    @Test
    fun `library_charter md exists and contains the L1 clause`() {
        val charter = File(projectRoot, "Doctrine/library_charter.md")
        assertTrue("library_charter.md must exist at Doctrine/", charter.exists())
        val text = charter.readText()
        assertTrue(
            "library.L1 clause must be present",
            text.contains("library.L1") && text.contains("Playlist Entries Are User-Authored Facts"),
        )
        // Required sub-charter structure per Magos Juris P2 v5 preamble template
        // (matched to the I./II./III./IV. heading scheme used in library_charter.md;
        // diagnostic_surface_charter.md uses Roman numerals as well).
        assertTrue("PREAMBLE present", text.contains("PREAMBLE"))
        assertTrue("I. PURPOSE section present", Regex("^### I\\. PURPOSE", RegexOption.MULTILINE).containsMatchIn(text))
        assertTrue("II. DOCTRINAL FOUNDATION present", Regex("^### II\\. DOCTRINAL FOUNDATION", RegexOption.MULTILINE).containsMatchIn(text))
        assertTrue("III. LAWS present", Regex("^### III\\. LAWS", RegexOption.MULTILINE).containsMatchIn(text))
        assertTrue("IV. ACCEPTANCE CRITERIA present", Regex("^### IV\\. ACCEPTANCE CRITERIA", RegexOption.MULTILINE).containsMatchIn(text))
    }

    @Test
    fun `laws_compendium md indexes the library sub-charter`() {
        val compendium = File(projectRoot, "Doctrine/laws_compendium.md")
        assertTrue("laws_compendium.md must exist", compendium.exists())
        val text = compendium.readText()
        assertTrue(
            "namespace map must include library row",
            text.contains("library") && text.contains("Library Layer Sub-Charter"),
        )
        assertTrue(
            "library_charter.md section header must be present",
            text.contains("library_charter.md"),
        )
        assertTrue(
            "library.L1 must be cited in the compendium index",
            text.contains("library.L1"),
        )
    }
}
