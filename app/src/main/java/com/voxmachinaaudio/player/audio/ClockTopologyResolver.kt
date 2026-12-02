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

import android.util.Log

/**
 * Path-recording stack-based DFS resolver for UAC2 clock topologies.
 *
 * Replaces the two-case [DescriptorScanner.resolveClockSource] with a
 * general traversal that handles:
 *  - Arbitrary selector depth (multi-level selectors)
 *  - Clock multiplier pass-through nodes (CS_AC_CLOCK_MULTIPLIER)
 *  - Cycles (skipped, not fatal; CYCLE returned only if stack exhausted)
 *  - Depth guard (MAX_HOPS = 8) on path length, NOT on visited set size — branch-local,
 *    analogous to cycle handling
 *
 * First-child preference: when a selector has multiple inputs, the first
 * child (index 0) is preferred. Dead-end siblings do not contaminate the
 * path depth counter — they inflate `visited` but do not count toward
 * MAX_HOPS.
 *
 * Extracted to a standalone declaration so tests can construct [ClockTopology]
 * directly without any Android framework types.
 */
internal object ClockTopologyResolver {

    private const val TAG = "ClockTopologyResolver"

    /**
     * Maximum resolved path depth (selectorHops + multiplierHops).
     * Dead-end siblings are NOT counted. Any topology reachable via a
     * path of depth ≤ 8 resolves correctly. Depth > 8 on real hardware
     * indicates malformed descriptors; DEPTH_FAIL is returned.
     */
    internal const val MAX_HOPS = 8

    private data class StackEntry(
        val entityId: Int,
        val selectorPath: List<SelectorControl>,
        val multiplierHops: Int,
    )

    /**
     * Resolve the clock source reachable from [terminalLink] via the given [topology].
     *
     * Returns a [ResolveResult] — never throws.
     */
    fun resolve(terminalLink: Int, topology: ClockTopology): ResolveResult {
        val start = topology.terminalClockLinks[terminalLink]
            ?: return ResolveResult(null, ClockResolutionPath.NOT_UAC2, emptyList())

        val stack             = ArrayDeque<StackEntry>()
        val visited           = mutableSetOf<Int>()
        var cycleDetected     = false
        var depthFailDetected = false

        stack.addLast(StackEntry(start, emptyList(), 0))

        while (stack.isNotEmpty()) {
            val (entityId, selectorPath, multiplierHops) = stack.removeLast()

            // Depth check on path length, not visited count.
            // Dead-end siblings accumulate in `visited` but must not contaminate the path
            // depth of a reachable source via a shorter sibling branch.
            // Analogous to cycle handling: skip this branch entry and continue searching.
            if (selectorPath.size + multiplierHops >= MAX_HOPS) {
                Log.w(TAG, "resolveClockSource: MAX_HOPS=$MAX_HOPS exceeded at entity $entityId " +
                    "(selectorDepth=${selectorPath.size} multiplierHops=$multiplierHops) — " +
                    "skipping branch, continuing search")
                depthFailDetected = true
                continue
            }

            if (!visited.add(entityId)) {
                // Cycle in this branch — skip and continue; sibling branches may still resolve.
                Log.w(TAG, "resolveClockSource: cycle at entity $entityId — skipping, continuing search")
                cycleDetected = true
                continue
            }

            when {
                entityId in topology.clockSourceIds -> {
                    val resPath = classifyPath(selectorPath, multiplierHops)
                    Log.i(TAG, "resolveClockSource: source $entityId via $resPath " +
                        "selectors=$selectorPath")
                    return ResolveResult(entityId, resPath, selectorPath)
                }

                entityId in topology.clockMultiplierSources -> {
                    val next = topology.clockMultiplierSources[entityId]!!
                    Log.i(TAG, "resolveClockSource: hop MULTIPLIER $entityId → $next")
                    stack.addLast(StackEntry(next, selectorPath, multiplierHops + 1))
                }

                entityId in topology.clockSelectorSources -> {
                    val children = topology.clockSelectorSources[entityId]!!
                    Log.i(TAG, "resolveClockSource: hop SELECTOR $entityId → children=$children")
                    // Push in reverse so first child is popped first (first-child preference).
                    children.asReversed().forEachIndexed { reversedIdx, childId ->
                        val originalIdx = children.size - 1 - reversedIdx
                        val control = SelectorControl(
                            selectorEntityId  = entityId,
                            chosenSourceIndex = originalIdx + 1,  // 1-based per UAC2 §5.2.5.1
                        )
                        stack.addLast(StackEntry(childId, selectorPath + control, multiplierHops))
                    }
                }

                else -> {
                    Log.w(TAG, "resolveClockSource: entity $entityId unknown — skipping")
                    // Non-fatal: sibling branches already on the stack may still resolve.
                }
            }
        }

        // Stack exhausted with no source found.
        val finalPath = when {
            depthFailDetected -> ClockResolutionPath.DEPTH_FAIL
            cycleDetected     -> ClockResolutionPath.CYCLE
            else              -> ClockResolutionPath.UNKNOWN_ENTITY
        }
        Log.w(TAG, "resolveClockSource: FAILED ($finalPath) — no source reachable " +
            "from terminalLink=$terminalLink")
        return ResolveResult(null, finalPath, emptyList())
    }

    /**
     * Classify the path taken to reach a clock source.
     *
     * Rules (intentionally do NOT use visited.size — dead-end siblings inflate it):
     *  - DIRECT:          selectorControls empty AND multiplierHops == 0
     *  - VIA_MULTIPLIER:  at least one multiplier traversed (dominates over selectors)
     *  - VIA_SELECTOR:    exactly one selector, no multipliers
     *  - MULTI_HOP:       two or more selectors, no multipliers
     */
    internal fun classifyPath(
        selectorControls: List<SelectorControl>,
        multiplierHops: Int,
    ): ClockResolutionPath = when {
        selectorControls.isEmpty() && multiplierHops == 0 -> ClockResolutionPath.DIRECT
        multiplierHops > 0                                -> ClockResolutionPath.VIA_MULTIPLIER
        selectorControls.size == 1                        -> ClockResolutionPath.VIA_SELECTOR
        else                                              -> ClockResolutionPath.MULTI_HOP
    }
}
