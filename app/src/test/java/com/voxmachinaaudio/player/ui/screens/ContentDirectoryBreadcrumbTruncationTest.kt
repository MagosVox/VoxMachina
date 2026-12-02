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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [breadcrumbPopCount] and the truncation invariant it feeds —
 * Rite of the Mirrored Hand, Gate 4 cure wave (P0, Logis).
 *
 * [ContentDirectoryBreadcrumbSourceGrepTest] pins that every crumb tap routes
 * through [breadcrumbPopCount] and pairs each pop 1:1 with `onPopContainer()`
 * (a source-grep discharge — the surrounding `onRootTap`/`onSegmentTap`
 * lambdas are Compose call sites with no JVM harness). This file discharges
 * the ACTUAL index math those lambdas depend on: given a container stack of
 * `(containerId, displayName)` pairs (the exact shape `ContentDirectoryBrowseScreen`
 * builds and mutates via `mutableStateListOf`), simulate truncation via
 * [breadcrumbPopCount] the same way the composable does — `repeat(popCount) {
 * removeAt(lastIndex); onPopContainer() }` — and assert both:
 *   - INV-G4-2 (index fidelity): the tapped ancestor becomes the new leaf,
 *     i.e. the surviving stack equals `original[0..index+1]`.
 *   - INV-G4-3 (count parity): the number of `removeAt` calls equals the
 *     number of `onPopContainer()` calls equals [breadcrumbPopCount]'s return.
 */
class ContentDirectoryBreadcrumbTruncationTest {

    /** Builds a synthetic container stack of the given [size], root at index 0. */
    private fun syntheticStack(size: Int): MutableList<Pair<String, String>> =
        (0 until size).map { i -> Pair("container-$i", "Folder $i") }.toMutableList()

    /**
     * Simulates the composable's own truncation idiom for either crumb-tap
     * handler: `repeat(breadcrumbPopCount(stack.size, targetSize)) { pop +
     * onPopContainer() }`. Returns the number of `onPopContainer()` calls
     * observed, so the test can assert it against [breadcrumbPopCount]'s
     * return value independently of the stack mutation itself.
     */
    private fun simulateTruncation(stack: MutableList<Pair<String, String>>, targetSize: Int): Int {
        var onPopContainerCalls = 0
        repeat(breadcrumbPopCount(stack.size, targetSize)) {
            stack.removeAt(stack.lastIndex)
            onPopContainerCalls++
        }
        return onPopContainerCalls
    }

    /**
     * TA1 (what tested): Calls `breadcrumbPopCount(currentSize, targetSize)`
     *   across a table of (current, target) pairs including current == target,
     *   current < target, and current > target; asserts the returned count
     *   equals `max(0, currentSize - targetSize)`.
     * TA2 (user-observable): tapping a breadcrumb crumb never crashes or
     *   under/over-pops the trail regardless of stack depth — a negative or
     *   wrong pop count would either throw (`removeAt` on an empty/undersized
     *   list) or leave stale ancestor segments in the trail after the tap.
     * TA3 (semantics): Preserves INV-G4-3 (count parity) — the count this
     *   function returns is exactly the number of `removeAt`/`onPopContainer`
     *   pairs the crumb-tap handlers will fire; a wrong count desyncs the
     *   VM-hoisted `currentNetworkContainerStack` from the local composition
     *   stack by exactly the error margin.
     */
    @Test
    fun `breadcrumbPopCount returns max of zero and the size delta`() {
        assertEquals(0, breadcrumbPopCount(currentSize = 1, targetSize = 1))
        assertEquals(0, breadcrumbPopCount(currentSize = 1, targetSize = 5))
        assertEquals(4, breadcrumbPopCount(currentSize = 5, targetSize = 1))
        assertEquals(3, breadcrumbPopCount(currentSize = 5, targetSize = 2))
        assertEquals(0, breadcrumbPopCount(currentSize = 5, targetSize = 5))
        assertEquals(0, breadcrumbPopCount(currentSize = 0, targetSize = 0))
    }

    /**
     * TA1 (what tested): Simulates `onRootTap` (target size 1) against
     *   synthetic stacks of depth 1, 2, 3, and 5; asserts the surviving stack
     *   is always exactly `[root]` (index 0 only), and that the observed
     *   `onPopContainer()` call count equals `breadcrumbPopCount`'s own
     *   return for that depth.
     * TA2 (user-observable): tapping the root crumb ("…" or the root label
     *   itself) from any drill-in depth returns the user directly to the
     *   server root in one gesture — the trail never leaves a stale ancestor
     *   segment behind, and the VM-hoisted stack (kept in sync via
     *   `onPopContainer`) is popped the exact number of times needed, no
     *   more, no less.
     * TA3 (semantics): Preserves the Gate 4 `onRootTap` contract — truncate
     *   `containerStack` to `[root]` via repeated `onPopContainer()` calls,
     *   the same idiom the single-pop back button already uses (INV-G4-2 +
     *   INV-G4-3 jointly, at the root-tap boundary).
     */
    @Test
    fun `onRootTap truncation leaves only the root at every starting depth`() {
        for (depth in listOf(1, 2, 3, 5)) {
            val stack = syntheticStack(depth)
            val original = stack.toList()
            val popCalls = simulateTruncation(stack, targetSize = 1)

            assertEquals("depth=$depth: surviving stack must be exactly [root]", listOf(original[0]), stack)
            assertEquals(
                "depth=$depth: onPopContainer call count must equal breadcrumbPopCount",
                breadcrumbPopCount(depth, 1),
                popCalls,
            )
        }
    }

    /**
     * TA1 (what tested): Simulates `onSegmentTap(index)` (target size
     *   `index + 2`) against a fixed 5-entry synthetic stack for `index` = 0
     *   (shallowest ancestor), `index` = 2 (mid), and `index` = 3 (deepest
     *   tappable ancestor, one short of the leaf); asserts the surviving
     *   stack equals `original[0..index+1]` in every case, and that the
     *   observed `onPopContainer()` call count equals `breadcrumbPopCount`'s
     *   return for that target.
     * TA2 (user-observable): tapping any ancestor segment in the trail jumps
     *   directly to that folder as the new current view — never one level too
     *   shallow or too deep, and never desyncing the persisted breadcrumb
     *   stack that survives a tab switch.
     * TA3 (semantics): Preserves INV-G4-2 (index fidelity: `pathSegments[index]`
     *   maps to `containerStack[index + 1]`, so truncating to size ==
     *   `index + 2` keeps `containerStack[0..index + 1]` with the tapped
     *   ancestor as the new `last()`) and INV-G4-3 (count parity) jointly,
     *   across boundary indices (shallowest, mid, deepest).
     */
    @Test
    fun `onSegmentTap truncation leaves the tapped ancestor as the new leaf across boundary indices`() {
        for (index in listOf(0, 2, 3)) {
            val stack = syntheticStack(5)
            val original = stack.toList()
            val targetSize = index + 2
            val popCalls = simulateTruncation(stack, targetSize)

            assertEquals(
                "index=$index: surviving stack must be original[0..index+1]",
                original.subList(0, targetSize),
                stack,
            )
            assertEquals(
                "index=$index: tapped ancestor must be the new leaf",
                original[index + 1],
                stack.last(),
            )
            assertEquals(
                "index=$index: onPopContainer call count must equal breadcrumbPopCount",
                breadcrumbPopCount(5, targetSize),
                popCalls,
            )
        }
    }

    /**
     * TA1 (what tested): Simulates `onSegmentTap(index)` where `index + 2`
     *   already equals the current stack size (tapping the deepest visible
     *   ancestor when it is already the leaf-adjacent segment, i.e. a tap
     *   that requires zero truncation); asserts zero `removeAt`/`onPopContainer`
     *   calls occur and the stack is unchanged.
     * TA2 (user-observable): tapping a crumb that is already effectively the
     *   current position is a harmless no-op — no flicker, no spurious
     *   `onPopContainer` call reaching the ViewModel, no stack mutation.
     * TA3 (semantics): Preserves the `coerceAtLeast(0)` floor in
     *   [breadcrumbPopCount] — a target at or above the current size must
     *   never attempt a negative-count `repeat` or an errant pop.
     */
    @Test
    fun `onSegmentTap at the already-current depth pops nothing`() {
        val stack = syntheticStack(5)
        val original = stack.toList()
        val popCalls = simulateTruncation(stack, targetSize = 5)

        assertEquals(0, popCalls)
        assertEquals(original, stack)
    }
}
