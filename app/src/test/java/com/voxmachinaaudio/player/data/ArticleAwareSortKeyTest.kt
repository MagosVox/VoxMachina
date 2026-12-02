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

package com.voxmachinaaudio.player.data

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Table-driven unit tests for [articleAwareSortKey], covering the KDoc examples declared
 * in [SortWitness.kt].
 *
 * Invariants verified:
 *   - I3 — Article-Boundary Discipline: "Theatre of Tragedy" with `enabled=true` returns
 *     unchanged. Only a leading "The" followed by a literal space is matched, never a
 *     substring. Other leading words ("A", "An", any other) are NOT stripped (Gate 2e
 *     narrowing — see SortWitness.kt KDoc for rationale).
 *   - I4 — Default-Off / Cold-Start: `enabled=false` returns [name] unchanged for all inputs.
 *
 * Rite of the Stripped Preface — 2026-05-28 (Gate 2e: narrowed from three articles to "The" only).
 */
class ArticleAwareSortKeyTest {

    // ---- enabled=true table (KDoc cases — Gate 2e: "The" only) ----

    @Test fun `The Beatles enabled strips The`() =
        assertEquals("Beatles", articleAwareSortKey("The Beatles", true))

    @Test fun `The Beatles disabled returns unchanged`() =
        assertEquals("The Beatles", articleAwareSortKey("The Beatles", false))

    @Test fun `A Tribe Called Quest enabled returns unchanged — A is preserved per Gate 2e`() =
        assertEquals("A Tribe Called Quest", articleAwareSortKey("A Tribe Called Quest", true))

    @Test fun `An Pierle enabled returns unchanged — An is preserved per Gate 2e`() =
        assertEquals("An Pierlé", articleAwareSortKey("An Pierlé", true))

    @Test fun `Theatre of Tragedy enabled is NOT stripped — substring guard`() =
        assertEquals("Theatre of Tragedy", articleAwareSortKey("Theatre of Tragedy", true))

    @Test fun `the beatles lowercase enabled strips the case-insensitively`() =
        assertEquals("beatles", articleAwareSortKey("the beatles", true))

    @Test fun `leading whitespace before The enabled is NOT stripped`() =
        assertEquals("  The Beatles", articleAwareSortKey("  The Beatles", true))

    @Test fun `non-Latin first character passes through unchanged`() =
        assertEquals("Ä Band", articleAwareSortKey("Ä Band", true))

    @Test fun `empty string enabled returns empty`() =
        assertEquals("", articleAwareSortKey("", true))

    @Test fun `unknown sentinel enabled returns unchanged — no leading The`() =
        assertEquals("<unknown>", articleAwareSortKey("<unknown>", true))
}
