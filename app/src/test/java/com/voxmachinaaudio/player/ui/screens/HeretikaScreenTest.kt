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

import com.voxmachinaaudio.player.data.sanctum.HeretikaEntryId
import com.voxmachinaaudio.player.data.sanctum.HeretikaGates
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

/**
 * Unit tests for [visibleHeretikaEntries] — the pure progressive-reveal predicate
 * and the no-VII structural guarantee.
 *
 * ## Gate B smoke states (§Progressive Reveal table, campaign doc)
 *
 * These four cases cover the corners mandated for Gate B. The full 8-state matrix
 * is Gate C's responsibility ([HeretikaScreenTitlesTest] per campaign §Gate C).
 *
 * ## No-VII guard
 *
 * The structural test verifies that [HeretikaEntryId.ordered] contains exactly 7
 * entries and that none is a "VII" entry — rendered impossible by the sealed type
 * whose exhaustive `when` would require a compile-time branch if `object VII` were
 * ever added to [HeretikaEntryId].
 *
 * Rite of the Other Account — Gate B.
 */
class HeretikaScreenTest {

    // ── Smoke states ────────────────────────────────────────────────────────────

    /**
     * Pre-Sanctum: Sanctum locked, XXVII unread (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV), zero completions.
     * Only the Frontispiece row is rendered (redacted — Frontispiece is locked).
     * §Progressive Reveal row 1.
     */
    @Test
    fun `sanctumLocked_xxviiUnread_zeroCompletions_rendersOnlyFrontispiece`() {
        val gates = HeretikaGates(
            sanctumUnlocked = false,
            xxviiRead = false,
            hereticalCompletions = 0L,
        )
        val visible = visibleHeretikaEntries(gates)

        assertEquals(
            "Pre-Sanctum state must render exactly 1 row (Frontispiece redacted)",
            listOf(HeretikaEntryId.Frontispiece),
            visible,
        )
        // Frontispiece is locked
        assertFalse(
            "Frontispiece must be locked when Sanctum is not unlocked",
            gates.isUnlocked(HeretikaEntryId.Frontispiece),
        )
    }

    /**
     * Sanctum unlocked + XXVII read, but 0 heretical completions.
     * Frontispiece unlocked + Entry I (locked) visible. §Progressive Reveal row 2.
     */
    @Test
    fun `sanctumUnlocked_xxviiRead_zeroCompletions_rendersFrontispieceUnlockedPlusEntryILocked`() {
        val gates = HeretikaGates(
            sanctumUnlocked = true,
            xxviiRead = true,
            hereticalCompletions = 0L,
        )
        val visible = visibleHeretikaEntries(gates)

        assertEquals(
            "State after XXVII-read must render Frontispiece (unlocked) + Entry I (locked)",
            listOf(HeretikaEntryId.Frontispiece, HeretikaEntryId.I),
            visible,
        )
        assertFalse("Entry I must be locked at 0 completions", gates.isUnlocked(HeretikaEntryId.I))
    }

    /**
     * 25 heretical completions — Entry I threshold crossed.
     * Renders: Frontispiece (unlocked), I (unlocked), II (locked).
     * §Progressive Reveal row 3.
     */
    @Test
    fun `twentyFiveCompletions_rendersFrontispieceAndIUnlockedPlusIILocked`() {
        val gates = HeretikaGates(
            sanctumUnlocked = true,
            xxviiRead = true,
            hereticalCompletions = 25L,
        )
        val visible = visibleHeretikaEntries(gates)

        assertEquals(
            "At 25 completions, must render Frontispiece + I (both unlocked) + II (locked hint)",
            listOf(HeretikaEntryId.Frontispiece, HeretikaEntryId.I, HeretikaEntryId.II),
            visible,
        )
        assertFalse("Entry II must be locked at 25 completions", gates.isUnlocked(HeretikaEntryId.II))
    }

    /**
     * 800 heretical completions — all six entries plus Frontispiece fully unlocked.
     * All 7 rows visible (§Progressive Reveal row 8 — terminal state).
     *
     * Doctrinal Rail: exactly 7 rows; NO VII row through any path.
     */
    @Test
    fun `eightHundredCompletions_allSevenEntriesUnlocked`() {
        val gates = HeretikaGates(
            sanctumUnlocked = true,
            xxviiRead = true,
            hereticalCompletions = 800L,
        )
        val visible = visibleHeretikaEntries(gates)

        assertEquals(
            "At 800 completions all 7 rows must be rendered (Frontispiece + I–VI)",
            HeretikaEntryId.ordered,
            visible,
        )
        assertEquals(
            "Terminal state must have exactly 7 visible rows",
            7,
            visible.size,
        )
        // All entries are unlocked — none redacted
        HeretikaEntryId.ordered.forEach { id ->
            assert(gates.isUnlocked(id)) { "$id must be unlocked at 800 completions" }
        }
    }

    // ── No-VII structural guard ─────────────────────────────────────────────────

    /**
     * Structural guard: [HeretikaEntryId.ordered] has exactly 7 entries (Frontispiece + I–VI).
     * Adding `object VII` to [HeretikaEntryId] would cause a compile error at
     * [HeretikaGates.isUnlocked]'s exhaustive `when` — not a runtime defect — but
     * this pin adds a test-layer witness that the ordered list size stays at 7.
     *
     * Also verifies that the visible list returned for Long.MAX_VALUE completions
     * contains exactly 7 rows and that none represent a VII entry (campaign B-I1).
     */
    @Test
    fun `noVII_orderedListIsSevenEntries_andMaxCompletionsYieldsExactlySevenRows`() {
        // ordered list size
        assertEquals(
            "HeretikaEntryId.ordered must contain exactly 7 entries (Frontispiece + I–VI); " +
                "adding a VII entry is a doctrinal violation",
            7,
            HeretikaEntryId.ordered.size,
        )

        // with Long.MAX_VALUE completions, rendered size is still 7
        val extremeGates = HeretikaGates(
            sanctumUnlocked = true,
            xxviiRead = true,
            hereticalCompletions = Long.MAX_VALUE,
        )
        val visible = visibleHeretikaEntries(extremeGates)
        assertEquals(
            "Long.MAX_VALUE completions must yield exactly 7 visible rows — no VII can exist",
            7,
            visible.size,
        )
        assertEquals(
            "Visible rows at max completions must equal HeretikaEntryId.ordered exactly",
            HeretikaEntryId.ordered,
            visible,
        )
    }

    // ── Progressive reveal: first-locked-only hint invariant (B-I2) ────────────

    /**
     * At 24 completions (one below Entry I threshold): Frontispiece unlocked, I is the first
     * locked entry. Only I is rendered as a hint row; II is NOT yet visible at all.
     * (B-I2: only the next-to-unlock entry is rendered with a hint.)
     */
    @Test
    fun `twentyFourCompletions_frontispieceUnlocked_entryIHintVisible_entryIINotRendered`() {
        val gates = HeretikaGates(
            sanctumUnlocked = true,
            xxviiRead = true,
            hereticalCompletions = 24L,
        )
        val visible = visibleHeretikaEntries(gates)

        assertEquals(
            "At 24 completions, exactly 2 rows: Frontispiece (unlocked) + I (locked, first hint)",
            listOf(HeretikaEntryId.Frontispiece, HeretikaEntryId.I),
            visible,
        )
        assertFalse(
            "Entry II must NOT be in the visible list at 24 completions (deeper locked entries hidden)",
            HeretikaEntryId.II in visible,
        )
    }
}
