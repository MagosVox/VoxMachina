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

package com.voxmachinaaudio.player.persistence

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * **TA1** — [LogicalViewPreferenceStore.resolveEffective] truth table for
 * every combination of (userSet, userChoice, hasMemberships).
 *
 * **TA2** — A Listener whose library has duplicates sees the logical view
 * by default; if they explicitly turn it off, that choice persists across
 * library scans. A Listener whose library has no duplicates sees physical
 * view by default; if they explicitly turn it on, that choice persists. The
 * default never silently overrides an explicit choice.
 *
 * **TA3** — Forge World P2 2026-04-30: "default ON when at least one
 * `song_logical_membership` row exists" is implemented as a live predicate
 * over the user-set marker AND the membership row count. Explicit choice
 * wins; otherwise the membership-count predicate governs.
 *
 * **ToggleSwitchesGloballyTest** is satisfied at this layer by the resolver
 * being a pure function: any consumer reading the same (userSet, userChoice,
 * hasMemberships) snapshot computes the same effective value. The ViewModel's
 * `logicalViewEnabled` StateFlow combines these three Flows so a single
 * preference change propagates to every downstream consumer in one
 * recomposition pass — there is no per-screen cache to drift.
 *
 * Rite of Collation — Gate 2 (commit E).
 */
class LogicalViewPreferenceResolveTest {

    @Test
    fun `unset + memberships present → ON`() {
        assertTrue(LogicalViewPreferenceStore.resolveEffective(false, false, true))
        // userChoice is irrelevant when userSet=false.
        assertTrue(LogicalViewPreferenceStore.resolveEffective(false, true, true))
    }

    @Test
    fun `unset + no memberships → OFF`() {
        assertFalse(LogicalViewPreferenceStore.resolveEffective(false, false, false))
        assertFalse(LogicalViewPreferenceStore.resolveEffective(false, true, false))
    }

    @Test
    fun `explicit ON wins over membership-count default OFF`() {
        assertTrue(LogicalViewPreferenceStore.resolveEffective(true, true, false))
    }

    @Test
    fun `explicit OFF wins over membership-count default ON`() {
        assertFalse(LogicalViewPreferenceStore.resolveEffective(true, false, true))
    }

    @Test
    fun `explicit choices stable regardless of membership presence`() {
        assertTrue(LogicalViewPreferenceStore.resolveEffective(true, true, true))
        assertFalse(LogicalViewPreferenceStore.resolveEffective(true, false, false))
    }
}
