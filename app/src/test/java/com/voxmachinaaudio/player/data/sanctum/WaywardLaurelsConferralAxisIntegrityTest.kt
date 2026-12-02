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

package com.voxmachinaaudio.player.data.sanctum

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Wayward Laurels — WL-I7 (dated-laurel parity) catalog-integrity guards.
 *
 * These tests make the five wayward registry lists in [LaurelCatalog]
 * (`allWaywardListenerAxes`, `allWaywardRouteAxes`, `allWaywardListenerOneShots`,
 * `allWaywardRouteOneShots`, `allCrossRoadOneShots`) load-bearing: they are the
 * resolution registry the listener enricher walks, and the source of truth the
 * conferral-axis routing in `SanctumViewModel` depends on.
 *
 * They guard the contract that lets wayward laurels date + cascade at covenant
 * parity WITHOUT contaminating the covenant analytics axes:
 *
 *  1. Wayward ladders satisfy the same structural invariants covenant ladders do
 *     (ascending thresholds, 12 ranks) — `LaurelCatalogTest` only iterates
 *     covenant `allAxes`, so without this the wayward ladders are unguarded.
 *  2. Every wayward listener key carries a `heretical_`/`penitent_` axisId prefix,
 *     so the prefix partition in `stampAndEnrichListenerLaurels` routes it to a
 *     wayward conferral axis — never onto covenant `laurel_conferred`.
 *  3. Bidirectional: NO covenant key carries that prefix, so covenant laurels
 *     never mis-route into a wayward axis.
 *  4. Wayward listener axisNames are unique and disjoint from covenant axisNames,
 *     so the enricher's `axisName == axisSortKey` resolution is unambiguous.
 *
 * Pure catalog assertions — no Room, no coroutines.
 */
class WaywardLaurelsConferralAxisIntegrityTest {

    private val waywardLadders =
        LaurelCatalog.allWaywardListenerAxes + LaurelCatalog.allWaywardRouteAxes

    // ── 1. Structural parity with covenant ladders ──

    @Test
    fun `wayward ladders have strictly ascending thresholds`() {
        waywardLadders.forEach { axis ->
            val thresholds = axis.ranks.map { it.threshold }
            assertEquals(
                "Wayward axis '${axis.axisId}' must have ascending thresholds",
                thresholds.sorted(),
                thresholds,
            )
        }
    }

    @Test
    fun `wayward ladders have exactly 12 ranks`() {
        waywardLadders.forEach { axis ->
            assertEquals(
                "Wayward axis '${axis.axisId}' must have exactly 12 ranks",
                12,
                axis.ranks.size,
            )
        }
    }

    // ── 2. Listener conferral-axis routing (the partition the writer relies on) ──

    @Test
    fun `every wayward listener ladder key routes to a wayward axis`() {
        LaurelCatalog.allWaywardListenerAxes.forEach { axis ->
            axis.ranks.forEach { rank ->
                val key = "${axis.axisId}/${rank.rankLabel}"
                assertTrue(
                    "Listener ladder key '$key' must carry a heretical_/penitent_ prefix",
                    key.startsWith("heretical_") || key.startsWith("penitent_"),
                )
            }
        }
    }

    @Test
    fun `every wayward listener one-shot key routes to a wayward axis`() {
        LaurelCatalog.allWaywardListenerOneShots.forEach { os ->
            val key = "${os.axisId}/oneshot"
            assertTrue(
                "One-shot key '$key' must carry a heretical_/penitent_ prefix",
                key.startsWith("heretical_") || key.startsWith("penitent_"),
            )
        }
    }

    // ── 3. Bidirectional guard — covenant never mis-routes into a wayward axis ──

    @Test
    fun `no covenant ladder or one-shot carries a wayward routing prefix`() {
        val covenantAxisIds =
            LaurelCatalog.allAxes.map { it.axisId } + LaurelCatalog.allOneShots.map { it.axisId }
        covenantAxisIds.forEach { axisId ->
            assertFalse(
                "Covenant axisId '$axisId' must NOT start with heretical_/penitent_ " +
                    "(it would mis-route onto a wayward conferral axis)",
                axisId.startsWith("heretical_") || axisId.startsWith("penitent_"),
            )
        }
    }

    // ── 4. Enricher resolution is unambiguous ──

    @Test
    fun `wayward listener axisNames are unique and disjoint from covenant`() {
        val waywardNames = LaurelCatalog.allWaywardListenerAxes.map { it.axisName }
        assertEquals(
            "Wayward listener axisNames must be unique (enricher resolves by axisName)",
            waywardNames.distinct().size,
            waywardNames.size,
        )
        val covenantNames = LaurelCatalog.allAxes.map { it.axisName }.toSet()
        waywardNames.forEach { name ->
            assertFalse(
                "Wayward axisName '$name' collides with a covenant axisName",
                name in covenantNames,
            )
        }
    }

    // ── 5. Route + cross-road one-shots are well-formed (lists load-bearing) ──

    @Test
    fun `route and cross-road one-shots have non-blank axisId and rankPath`() {
        (LaurelCatalog.allWaywardRouteOneShots + LaurelCatalog.allCrossRoadOneShots).forEach { os ->
            assertTrue("One-shot axisId must be non-blank", os.axisId.isNotBlank())
            assertTrue("One-shot rankPath must be non-blank", os.rankPath.isNotBlank())
        }
    }

    // ── 6. Route-ladder titles are distinct — no duplicate DacLaurel title across same-family ladders ──

    /**
     * Proves WL-I3 / §III.A title uniqueness: when two same-family route ladders (e.g.
     * [LaurelCatalog.penitentRouteHours] and [LaurelCatalog.penitentRouteStrictHours])
     * have a device reach the same rank tier (same rank index), the constructed DacLaurel
     * titles must be DISTINCT.
     *
     * The production formula is `"${rank.rankLabel} of ${axis.axisName}"`.
     * Title uniqueness guarantees the conferral key `{deviceKey}/{title}` is distinct
     * per-ladder, preventing key collision and shared conferral dates between
     * differently-earned honors.
     *
     * This test evaluates the formula for every rank across all 6 route ladders and
     * asserts globally that all resulting titles are unique.
     */
    @Test
    fun `same-family route ladders produce distinct titles at every rank tier`() {
        val routeLadders = LaurelCatalog.allWaywardRouteAxes

        // Build the full set of titles produced by the addLadder formula.
        val allTitles = routeLadders.flatMap { axis ->
            axis.ranks.map { rank -> "${rank.rankLabel} of ${axis.axisName}" }
        }

        val duplicates = allTitles.groupBy { it }.filter { it.value.size > 1 }.keys
        assertTrue(
            "Route-ladder titles must be globally unique (WL-I3 / §III.A conferral key contract). " +
                "Duplicates found: $duplicates",
            duplicates.isEmpty(),
        )
    }
}
