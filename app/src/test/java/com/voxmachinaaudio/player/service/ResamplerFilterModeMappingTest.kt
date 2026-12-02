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

package com.voxmachinaaudio.player.service

import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode as EngineMode
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode as HereticalMode
import com.voxmachinaaudio.player.persistence.PersistedModeFallback
import com.voxmachinaaudio.player.persistence.interpretPersistedResamplerMode
import com.voxmachinaaudio.player.ui.viewmodel.parseResamplerFilterMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * Pure-JVM tests for the engine↔heretical [ResamplerFilterMode] bridge.
 *
 * Covers two surfaces:
 *
 *   I-M-1: [mapEngineResamplerFilterMode] — every [EngineMode] value maps to the
 *           corresponding [HereticalMode] value by name (not by ordinal). A wrong
 *           mapping would silently apply the wrong filter to the heretical pipeline.
 *
 *   I-M-2: [parseResamplerFilterMode] — persisted name-string → [EngineMode] with
 *           [EngineMode.MATHEMATICAL] fallback for any unknown/malformed string.
 *           Ensures the hot-swap path in [PlaybackViewModel.setResampleFilterMode]
 *           never silently resolves to a wrong mode on a corrupt preferences value.
 *           (Even Interval G2, F-RS-F: the fallback is CONFESSED, not silent. [parseResamplerFilterMode] still
 *           returns the fallback mode; the typed confession lives in [interpretPersistedResamplerMode], pinned below.)
 *
 * Extraction note: [mapEngineResamplerFilterMode] was promoted from `private` to
 * `internal` in `PlaybackService.kt` so it is visible here without a public seam
 * that would widen the API surface. [parseResamplerFilterMode] was extracted from
 * the inline body of [PlaybackViewModel.setResampleFilterMode] into a file-level
 * `internal fun` in `PlaybackViewModel.kt` for the same reason. Both extractions
 * are clean: zero behavior change, no new types, the callers are updated to use the
 * named functions.
 *
 * Wayward Rite — heretical filter-mode hot-swap (FIX A).
 */
class ResamplerFilterModeMappingTest {

    // ---- I-M-1: mapEngineResamplerFilterMode exhaustive coverage ----

    @Test
    fun `MATHEMATICAL maps to heretical MATHEMATICAL`() {
        assertEquals(
            "engine MATHEMATICAL → heretical MATHEMATICAL [I-M-1]",
            HereticalMode.MATHEMATICAL,
            mapEngineResamplerFilterMode(EngineMode.MATHEMATICAL),
        )
    }

    @Test
    fun `MINIMUM_PHASE maps to heretical MINIMUM_PHASE`() {
        assertEquals(
            "engine MINIMUM_PHASE → heretical MINIMUM_PHASE [I-M-1]",
            HereticalMode.MINIMUM_PHASE,
            mapEngineResamplerFilterMode(EngineMode.MINIMUM_PHASE),
        )
    }

    @Test
    fun `APODIZING maps to heretical APODIZING`() {
        assertEquals(
            "engine APODIZING → heretical APODIZING [I-M-1]",
            HereticalMode.APODIZING,
            mapEngineResamplerFilterMode(EngineMode.APODIZING),
        )
    }

    @Test
    fun `BRICKWALL maps to heretical BRICKWALL`() {
        assertEquals(
            "engine BRICKWALL → heretical BRICKWALL [I-M-1]",
            HereticalMode.BRICKWALL,
            mapEngineResamplerFilterMode(EngineMode.BRICKWALL),
        )
    }

    @Test
    fun `all EngineMode entries are covered (exhaustiveness guard)`() {
        // If a new EngineMode enum constant is added without updating the mapping
        // when-expression, the when-expression in mapEngineResamplerFilterMode will
        // fail to compile (it is a when-on-a-sealed-like-enum without else). This
        // test enforces that the KNOWN set matches what we tested above.
        val knownNames = setOf("MATHEMATICAL", "MINIMUM_PHASE", "APODIZING", "BRICKWALL")
        val actualNames = EngineMode.entries.map { it.name }.toSet()
        assertEquals(
            "EngineMode has exactly the 4 expected entries — update mapping + tests if this fails",
            knownNames,
            actualNames,
        )
    }

    @Test
    fun `nativeValue ordinals are identical between engine and heretical mirrors`() {
        // Both enums are MIRROR copies (Wayward Rite §III.D). If they drift in ordinal
        // assignment, the when-expression in mapEngineResamplerFilterMode already catches
        // name-divergence. This test catches nativeValue divergence (used for the C++ call).
        for (engineMode in EngineMode.entries) {
            val hereticalMode = mapEngineResamplerFilterMode(engineMode)
            assertEquals(
                "nativeValue must match between engine and heretical for ${engineMode.name}",
                engineMode.nativeValue,
                hereticalMode.nativeValue,
            )
        }
    }

    // ---- I-M-2: parseResamplerFilterMode fallback ----

    @Test
    fun `parseResamplerFilterMode returns MATHEMATICAL for exact name`() {
        assertEquals(
            "Known name MATHEMATICAL parses correctly [I-M-2]",
            EngineMode.MATHEMATICAL,
            parseResamplerFilterMode("MATHEMATICAL"),
        )
    }

    @Test
    fun `parseResamplerFilterMode returns MINIMUM_PHASE for exact name`() {
        assertEquals(
            "Known name MINIMUM_PHASE parses correctly [I-M-2]",
            EngineMode.MINIMUM_PHASE,
            parseResamplerFilterMode("MINIMUM_PHASE"),
        )
    }

    @Test
    fun `parseResamplerFilterMode returns APODIZING for exact name`() {
        assertEquals(
            "Known name APODIZING parses correctly [I-M-2]",
            EngineMode.APODIZING,
            parseResamplerFilterMode("APODIZING"),
        )
    }

    @Test
    fun `parseResamplerFilterMode returns BRICKWALL for exact name`() {
        assertEquals(
            "Known name BRICKWALL parses correctly [I-M-2]",
            EngineMode.BRICKWALL,
            parseResamplerFilterMode("BRICKWALL"),
        )
    }

    @Test
    fun `parseResamplerFilterMode returns MATHEMATICAL for unknown string`() {
        assertEquals(
            "Unknown string falls back to MATHEMATICAL [I-M-2]",
            EngineMode.MATHEMATICAL,
            parseResamplerFilterMode("TOTALLY_UNKNOWN"),
        )
    }

    @Test
    fun `parseResamplerFilterMode returns MATHEMATICAL for empty string`() {
        assertEquals(
            "Empty string falls back to MATHEMATICAL [I-M-2]",
            EngineMode.MATHEMATICAL,
            parseResamplerFilterMode(""),
        )
    }

    @Test
    fun `parseResamplerFilterMode returns MATHEMATICAL for lowercase name`() {
        // Enum.valueOf is case-sensitive; lowercase is a real corruption scenario.
        assertEquals(
            "Lowercase 'brickwall' is unrecognized, fallback to MATHEMATICAL [I-M-2]",
            EngineMode.MATHEMATICAL,
            parseResamplerFilterMode("brickwall"),
        )
    }

    @Test
    fun `parseResamplerFilterMode returns MATHEMATICAL for null-like sentinel string`() {
        assertEquals(
            "Literal 'null' string falls back to MATHEMATICAL [I-M-2]",
            EngineMode.MATHEMATICAL,
            parseResamplerFilterMode("null"),
        )
    }
    // ---- F-RS-F (I15): the fallback is confessed ----

    // TA1: every unknown stored value ("TOTALLY_UNKNOWN", "", "brickwall" lowercase, "null", " MATHEMATICAL" with a space, "MATHEMATICAL\n") yields mode MATHEMATICAL AND the typed confession
    //   PersistedModeFallback(raw = the stored string exactly, fallback = MATHEMATICAL): the raw is carried verbatim (never trimmed or normalised). The four known names and an ABSENT key (null) yield
    //   fallback = null: the absent key is the default, not a fallback. parseResamplerFilterMode (the ViewModel's seam) is the same interpretation's `.mode` for every input in both sets.
    // TA2: a listener whose stored filter was corrupt is told what the Engine ran in its place; one whose store is merely fresh is not accused.
    // TA3: interpretPersistedResamplerMode (the ONE interpretation serving the service's read, the collector and the ViewModel), F-RS-F / I15.
    @Test
    fun `an unknown stored mode yields the fallback AND the typed confession, a known or absent one yields none`() {
        for (raw in listOf("TOTALLY_UNKNOWN", "", "brickwall", "null", " MATHEMATICAL", "MATHEMATICAL\n")) {
            val r = interpretPersistedResamplerMode(raw)
            assertEquals("'$raw' falls back", EngineMode.MATHEMATICAL, r.mode)
            assertEquals("'$raw' is confessed verbatim", PersistedModeFallback(raw, EngineMode.MATHEMATICAL), r.fallback)
            assertEquals(r.mode, parseResamplerFilterMode(raw))
        }
        for (m in EngineMode.entries) {
            val r = interpretPersistedResamplerMode(m.name)
            assertEquals(m, r.mode)
            assertNull("${m.name} is known: no confession", r.fallback)
            assertEquals(m, parseResamplerFilterMode(m.name))
        }
        val absent = interpretPersistedResamplerMode(null)
        assertEquals(EngineMode.MATHEMATICAL, absent.mode)
        assertNull("an absent key is the default, not a fallback", absent.fallback)
    }

    // TA1: the confession is published ONCE per distinct stored value: the ViewModel collects `resampleFilterModeResolved` into the StateFlow `persistedModeFallback` (a StateFlow conflates equal values),
    //   so two emissions of the same unknown raw yield one (raw, MATHEMATICAL) pair that compares equal; a different unknown raw replaces it; a known value clears it. Modelled on the real
    //   StateFlow the ViewModel uses and the real interpretation: the collector's mapping `r.fallback?.let { it.raw to it.fallback }` is applied to a sequence of stored values.
    // TA2: the confession does not flicker or repeat on every preference echo.
    // TA3: PlaybackViewModel.persistedModeFallback (collector mapping; source-pinned below).
    @Test
    fun `the confession published for a stored value is a stable pair, replaced by the next and cleared by a known mode`() {
        val flow = kotlinx.coroutines.flow.MutableStateFlow<Pair<String, EngineMode>?>(null)
        val seen = ArrayList<Pair<String, EngineMode>?>()
        fun emit(raw: String?) {
            val r = interpretPersistedResamplerMode(raw)
            flow.value = r.fallback?.let { it.raw to it.fallback }
            if (seen.lastOrNull() != flow.value || seen.isEmpty()) seen.add(flow.value)
        }
        emit("GARBAGE"); emit("GARBAGE"); emit("OTHER"); emit("BRICKWALL"); emit(null)
        assertEquals(listOf("GARBAGE" to EngineMode.MATHEMATICAL, "OTHER" to EngineMode.MATHEMATICAL, null), seen)

        val vm = java.io.File(listOf("app/src/main", "src/main").map { java.io.File(it) }.first { it.isDirectory },
            "java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt").readText()
        assertEquals(true, vm.contains("store.resampleFilterModeResolved.collect { r -> _persistedModeFallback.value = r.fallback?.let { it.raw to it.fallback } }"))
    }
}
