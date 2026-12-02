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

package com.voxmachinaaudio.player.audio

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Unit tests for [ClockTopologyResolver].
 *
 * Each test constructs a [ClockTopology] directly and verifies the resolved
 * [ResolveResult] — no Android types required.
 *
 * Test matrix matches the Gate 3 table in the campaign document.
 */
class ClockTopologyResolverTest {

    // ---------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------

    private fun topology(
        terminalClockLinks: Map<Int, Int> = emptyMap(),
        clockSourceIds: Set<Int> = emptySet(),
        clockSelectorSources: Map<Int, List<Int>> = emptyMap(),
        clockMultiplierSources: Map<Int, Int> = emptyMap(),
    ) = ClockTopology(terminalClockLinks, clockSourceIds, clockSelectorSources, clockMultiplierSources)

    // ---------------------------------------------------------------------------
    // Test cases
    // ---------------------------------------------------------------------------

    /** term 1 → src 5 */
    @Test
    fun direct_terminalToSource() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 5),
                clockSourceIds = setOf(5),
            ),
        )
        assertEquals(5, result.clockSourceId)
        assertEquals(ClockResolutionPath.DIRECT, result.path)
        assertEquals(emptyList<SelectorControl>(), result.selectorControls)
    }

    /** term 1 → sel 10 → [src 5, src 6]; first child preferred */
    @Test
    fun oneLevel_selector_firstValid() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 10),
                clockSourceIds = setOf(5, 6),
                clockSelectorSources = mapOf(10 to listOf(5, 6)),
            ),
        )
        assertEquals(5, result.clockSourceId)
        assertEquals(ClockResolutionPath.VIA_SELECTOR, result.path)
        assertEquals(listOf(SelectorControl(10, 1)), result.selectorControls)
    }

    /** term 1 → sel 10 → [entity 99 (unknown), src 6]; dead-end first child → second wins */
    @Test
    fun deadEnd_firstChild_secondChildWins() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 10),
                clockSourceIds = setOf(6),
                clockSelectorSources = mapOf(10 to listOf(99, 6)),
            ),
        )
        assertEquals(6, result.clockSourceId)
        assertEquals(ClockResolutionPath.VIA_SELECTOR, result.path)
        assertEquals(listOf(SelectorControl(10, 2)), result.selectorControls)
    }

    /** term 1 → sel 10 → sel 11 → [src 5]; two-level selector */
    @Test
    fun twoLevel_selector() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 10),
                clockSourceIds = setOf(5),
                clockSelectorSources = mapOf(
                    10 to listOf(11),
                    11 to listOf(5),
                ),
            ),
        )
        assertEquals(5, result.clockSourceId)
        assertEquals(ClockResolutionPath.MULTI_HOP, result.path)
        assertEquals(listOf(SelectorControl(10, 1), SelectorControl(11, 1)), result.selectorControls)
    }

    /** term 1 → mul 10 → src 5 */
    @Test
    fun multiplier_passThrough() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 10),
                clockSourceIds = setOf(5),
                clockMultiplierSources = mapOf(10 to 5),
            ),
        )
        assertEquals(5, result.clockSourceId)
        assertEquals(ClockResolutionPath.VIA_MULTIPLIER, result.path)
        assertEquals(emptyList<SelectorControl>(), result.selectorControls)
    }

    /** term 1 → sel 10 → [mul 11] → src 5; selector then multiplier → VIA_MULTIPLIER dominates */
    @Test
    fun selector_then_multiplier() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 10),
                clockSourceIds = setOf(5),
                clockSelectorSources = mapOf(10 to listOf(11)),
                clockMultiplierSources = mapOf(11 to 5),
            ),
        )
        assertEquals(5, result.clockSourceId)
        assertEquals(ClockResolutionPath.VIA_MULTIPLIER, result.path)
        // Selector was traversed; it appears in selectorControls even though VIA_MULTIPLIER dominates
        assertEquals(listOf(SelectorControl(10, 1)), result.selectorControls)
    }

    /** term 1 → mul 10 → mul 11 → src 5; multiplier chain */
    @Test
    fun multiplier_chain() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 10),
                clockSourceIds = setOf(5),
                clockMultiplierSources = mapOf(10 to 11, 11 to 5),
            ),
        )
        assertEquals(5, result.clockSourceId)
        assertEquals(ClockResolutionPath.VIA_MULTIPLIER, result.path)
        assertEquals(emptyList<SelectorControl>(), result.selectorControls)
    }

    /** term 1 → sel 10 → [sel 10] (self-cycle) */
    @Test
    fun cycle_detected() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 10),
                clockSelectorSources = mapOf(10 to listOf(10)),
            ),
        )
        assertNull(result.clockSourceId)
        assertEquals(ClockResolutionPath.CYCLE, result.path)
        assertEquals(emptyList<SelectorControl>(), result.selectorControls)
    }

    /**
     * Depth overflow: single-child selector chain of depth 9 (> MAX_HOPS = 8).
     * Topology: term 1 → sel 2 → sel 3 → ... → sel 9 → sel 10 → src 11
     * The path depth at the time entity 10 is popped is 8, triggering DEPTH_FAIL.
     */
    @Test
    fun depth_overflow() {
        // Build a chain: term 1 → sel 2 → sel 3 → ... → sel 9 → sel 10 → src 11
        // The path depth (selectorPath.size) grows by 1 for each selector hop.
        // At entity 10 (the 9th selector), selectorPath.size = 8 >= MAX_HOPS = 8 → DEPTH_FAIL.
        val selectorSources = (2..10).associate { id -> id to listOf(id + 1) }
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 2),
                clockSourceIds = setOf(11),
                clockSelectorSources = selectorSources,
            ),
        )
        assertNull(result.clockSourceId)
        assertEquals(ClockResolutionPath.DEPTH_FAIL, result.path)
    }

    /**
     * Deep dead-end sibling does not prevent resolution via a shallow sibling.
     *
     * Topology: term 1 → sel 10 → [child 20 (deep dead-end), child 30 (direct source)]
     *
     * Child 20 leads to a chain 9 selectors deep (20 → sel21 → sel22 → ... → sel28 → src99),
     * which exceeds MAX_HOPS = 8. Under the old `return` behaviour this would have terminated
     * the entire traversal. Under the corrected `continue` behaviour the depth-exceeded branch
     * is skipped and child 30 is resolved successfully.
     *
     * Expected: clockSourceId=30, path=VIA_SELECTOR, selectorControls=[SelectorControl(10, 2)]
     * (child 30 is at index 1 in the list → 1-based chosenSourceIndex = 2).
     */
    @Test
    fun depth_fail_does_not_abandon_shallow_sibling() {
        // Deep chain: 20 → sel21 → sel22 → ... → sel28 → src99 (9 selector hops, depth=9 > MAX_HOPS=8)
        val deepChainSelectors = (21..28).associate { id -> id to listOf(id + 1) }
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks  = mapOf(1 to 10),
                clockSourceIds      = setOf(30, 99),
                clockSelectorSources = mapOf(10 to listOf(20, 30)) +
                    mapOf(20 to listOf(21)) +
                    deepChainSelectors,
            ),
        )
        assertEquals(30, result.clockSourceId)
        assertEquals(ClockResolutionPath.VIA_SELECTOR, result.path)
        assertEquals(listOf(SelectorControl(10, 2)), result.selectorControls)
    }

    /** term 1 → entity 99 (not a source, not a selector, not a multiplier) */
    @Test
    fun unknown_entity() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 99),
            ),
        )
        assertNull(result.clockSourceId)
        assertEquals(ClockResolutionPath.UNKNOWN_ENTITY, result.path)
        assertEquals(emptyList<SelectorControl>(), result.selectorControls)
    }

    /** terminalLink absent from terminalClockLinks */
    @Test
    fun no_terminal_link() {
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(),  // empty topology
        )
        assertNull(result.clockSourceId)
        assertEquals(ClockResolutionPath.NOT_UAC2, result.path)
        assertEquals(emptyList<SelectorControl>(), result.selectorControls)
    }

    /** term 1 → sel 10 → [sel 11 (dead — no sources), src 6]; second child wins */
    @Test
    fun second_selector_child_wins() {
        // sel 11 leads nowhere (not in clockSelectorSources, not a source, not a multiplier)
        val result = ClockTopologyResolver.resolve(
            terminalLink = 1,
            topology = topology(
                terminalClockLinks = mapOf(1 to 10),
                clockSourceIds = setOf(6),
                clockSelectorSources = mapOf(10 to listOf(11, 6)),
            ),
        )
        assertEquals(6, result.clockSourceId)
        assertEquals(ClockResolutionPath.VIA_SELECTOR, result.path)
        assertEquals(listOf(SelectorControl(10, 2)), result.selectorControls)
    }

    // ---------------------------------------------------------------------------
    // classifyPath unit tests
    // ---------------------------------------------------------------------------

    @Test
    fun classifyPath_direct() {
        assertEquals(
            ClockResolutionPath.DIRECT,
            ClockTopologyResolver.classifyPath(emptyList(), 0),
        )
    }

    @Test
    fun classifyPath_viaSelector() {
        assertEquals(
            ClockResolutionPath.VIA_SELECTOR,
            ClockTopologyResolver.classifyPath(listOf(SelectorControl(1, 1)), 0),
        )
    }

    @Test
    fun classifyPath_multiHop() {
        assertEquals(
            ClockResolutionPath.MULTI_HOP,
            ClockTopologyResolver.classifyPath(
                listOf(SelectorControl(1, 1), SelectorControl(2, 1)), 0,
            ),
        )
    }

    @Test
    fun classifyPath_viaMultiplier_noSelectors() {
        assertEquals(
            ClockResolutionPath.VIA_MULTIPLIER,
            ClockTopologyResolver.classifyPath(emptyList(), 1),
        )
    }

    @Test
    fun classifyPath_viaMultiplier_withSelectors() {
        // Multiplier dominates over selectors
        assertEquals(
            ClockResolutionPath.VIA_MULTIPLIER,
            ClockTopologyResolver.classifyPath(listOf(SelectorControl(1, 1)), 1),
        )
    }
}
