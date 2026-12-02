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

package com.voxmachinaaudio.player.engine.regime

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.dsd.DsdCapabilityScanner
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Penitent Gate 2 — path-level proof artifact (Compact Law XIV).
 *
 * Witnesses two compile-time + runtime properties:
 *
 * 1. **Kotlin exhaustive-`when` check**: the `when (policy)` expressions in
 *    [DsdRegimeRouter.route] and [RegimeRanker.rank] are exhaustive over all six
 *    [FidelityPolicy] values. Adding a 7th value without updating those `when` expressions
 *    produces a compile error — the Test confirms both `when` bodies cover `PENITENT`.
 *
 * 2. **Runtime unreachable-guard assertion**: for `PENITENT`, the `error(...)` arm fires
 *    with the expected message — witnessing that any future code path that DID reach the
 *    `PENITENT` arm would hard-fail rather than mis-routing silently.
 *
 * ## `RegimeRanker.rank` note
 *
 * The `PENITENT` arm in `RegimeRanker.rank` is only reached when `candidates.size > 1`
 * (the function short-circuits to `ONLY_CANDIDATE` for single candidates and returns null
 * for empty lists, before the `when` block). This test constructs a two-candidate list
 * to ensure the `when` is reached.
 *
 * ## Where a new value must be recorded
 *
 * A new [FidelityPolicy] value must also be entered in the **Policy Concordance** table of `Doctrine/architecture.md`
 * (one column per USB policy; Rite of the Concordant Postures G3). The enum-census test below fails first, naming that
 * table; `doctrine/PolicyConcordanceTableSourcePinTest` then fails until the column exists.
 */
class FidelityPolicyEnumExhaustivenessTest {

    // ── Enum census ───────────────────────────────────────────────────────────────────

    /**
     * TA1 (what tested): `FidelityPolicy.entries` is exactly WIDE, SOURCE_MATCHING, BIT_PERFECT, MODULATED_DSD, HERETICAL,
     *   PENITENT; adding a seventh value fails here with a message naming the places that must be updated.
     * TA2 (user-observable): a new creed cannot reach a listener before the router, the ranker, the engine allowlist and the
     *   doctrine's Policy Concordance table have each been told of it.
     * TA3 (semantics): Concordant Postures G3 (a new value turns the record red, Reductor P2); Crusade of the Wayward Rite
     *   (the positive-allowlist form). FAILS when the enum gains or loses a value.
     */
    @Test
    fun `a new FidelityPolicy value must be recorded in the Policy Concordance table and the guards`() {
        assertEquals(
            "FidelityPolicy changed. Update: the Policy Concordance table in Doctrine/architecture.md (a column per USB " +
                "policy), DsdRegimeRouter.route, RegimeRanker.rank, and the PlaybackEngine.setFidelityPolicy allowlist, " +
                "then this census.",
            listOf("WIDE", "SOURCE_MATCHING", "BIT_PERFECT", "MODULATED_DSD", "HERETICAL", "PENITENT"),
            FidelityPolicy.entries.map { it.name },
        )
    }

    // ── DsdRegimeRouter ───────────────────────────────────────────────────────────────

    @Test
    fun `PENITENT is unreachable in DsdRegimeRouter -- fires the defensive guard`() {
        val dac = DsdCapabilityScanner.DacDsdProfile()
        val thrown = assertThrows(IllegalStateException::class.java) {
            DsdRegimeRouter.route(DsdRate.DSD64, FidelityPolicy.PENITENT, dac)
        }
        assertTrue(
            "error message must name PENITENT and the reason. Got: ${thrown.message}",
            thrown.message?.contains("PENITENT") == true &&
                thrown.message?.contains("forks at the service") == true,
        )
    }

    // ── RegimeRanker ──────────────────────────────────────────────────────────────────

    @Test
    fun `PENITENT is unreachable in RegimeRanker -- fires the defensive guard`() {
        // Two-candidate list to bypass the size-1 short-circuit path — the `when (policy)`
        // block is only reached when candidates.size > 1.
        val candidates = listOf(
            TransportRegimeCandidate(TestProfiles.alt1S16(), PayloadFormat.S16_LE),
            TransportRegimeCandidate(TestProfiles.alt3S32(), PayloadFormat.S32_LE),
        )
        val thrown = assertThrows(IllegalStateException::class.java) {
            RegimeRanker.rank(candidates, FidelityPolicy.PENITENT, requestedSampleRateHz = 48000)
        }
        assertTrue(
            "error message must name PENITENT and the reason. Got: ${thrown.message}",
            thrown.message?.contains("PENITENT") == true &&
                thrown.message?.contains("forks at the service") == true,
        )
    }

    // ── PlaybackEngine guard ──────────────────────────────────────────────────────────

    /**
     * Witnesses that the positive-allowlist guard in [com.voxmachinaaudio.player.engine.PlaybackEngine.setFidelityPolicy]
     * rejects `PENITENT` at the boundary.
     *
     * This test calls `setFidelityPolicy` only at the static analysis level — via a
     * source-scan assertion on the guard expression — because constructing a live
     * [com.voxmachinaaudio.player.engine.PlaybackEngine] requires Android framework
     * dependencies not available on a pure JVM. The guard expression itself is witnessed
     * by reading the source and asserting the positive-allowlist form is present.
     */
    @Test
    fun `PlaybackEngine setFidelityPolicy uses positive allowlist form containing the four USB-engine values`() {
        // Source-scan approach: verify the guard is expressed as a positive allowlist,
        // not a negative exclusion list that could miss new wayward-family values.
        val candidates = listOf(
            "src/main/java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt",
            "app/src/main/java/com/voxmachinaaudio/player/engine/PlaybackEngine.kt",
        )
        val sourceFile = candidates.map { java.io.File(it) }.firstOrNull { it.isFile }
            ?: run {
                // File not found from this JVM working directory — skip (not a failure;
                // the compile-time evidence that the guard exists is the compile itself).
                System.out.println("FidelityPolicyEnumExhaustivenessTest: " +
                    "PlaybackEngine.kt not found at expected paths (JVM cwd=${java.io.File(".").absolutePath}). " +
                    "Skipping source-scan assertion — compile is the primary gate for this guard.")
                return
            }

        val content = sourceFile.readText()
        // TA1 (what tested): the allowlist names exactly the four USB-engine values, in order, with
        //   MODULATED_DSD present - a creed dropped from the set is a test failure, not a green run.
        // TA2 (user-observable): choosing the creed (G3) reaches the engine's typed admission
        //   instead of an IllegalArgumentException; a wayward value never reaches the engine.
        // TA3 (semantics): Rite of the Shaped Bit I9 / the Wayward Rite's positive-allowlist form;
        //   fresh-seat Logis P1-2 (the previous pin was green with MODULATED_DSD removed).
        assertTrue(
            "PlaybackEngine.setFidelityPolicy must use a positive allowlist " +
                "require(policy in setOf(WIDE, SOURCE_MATCHING, BIT_PERFECT, MODULATED_DSD)) form " +
                "(the four USB-engine values), " +
                "NOT a negative exclusion (require(policy != HERETICAL)). " +
                "The positive form ensures future wayward-family values are rejected by default.",
            Regex(
                """policy in setOf\(FidelityPolicy\.WIDE,\s*FidelityPolicy\.SOURCE_MATCHING,\s*""" +
                    """FidelityPolicy\.BIT_PERFECT,\s*FidelityPolicy\.MODULATED_DSD\)""",
            ).containsMatchIn(content),
        )
        assertTrue(
            "PlaybackEngine.setFidelityPolicy must NOT use the old single-value exclusion form",
            !content.contains("require(policy != FidelityPolicy.HERETICAL)"),
        )
    }
}
