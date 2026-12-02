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

import com.voxmachinaaudio.player.audio.diagnostics.RenderFidelity
import com.voxmachinaaudio.player.audio.diagnostics.RenderTruth
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.diagnostics.DsdTransportMode
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.doctrine.ModulatedRenderFixtures
import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 2-A - how the Sanctum counts a modulated session (ruling F-C): its own
 * `render_route` value, never feeding the bit-perfect-derived counters, always feeding pulse-density,
 * its own duration query, and the sacred counters (`native_wire`, Tailored) untouched.
 *
 * The writer's pure helpers are called directly; the DAO's SQL is read from its source text (Room
 * `@Query` strings cannot be executed on the JVM without a database, and the existing Sanctum DAO
 * tests are of the same source-grep kind). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class SanctumModulatedCountingTest {

    private val daoSource = ShapedBitSources.source("data/db/sanctum/SanctumEventDao.kt")

    /** The `@Query(...)` text immediately preceding `suspend fun [name](`. */
    private fun queryOf(name: String): String {
        val at = daoSource.indexOf("suspend fun $name(")
        assertTrue("$name not found in SanctumEventDao", at >= 0)
        val start = daoSource.lastIndexOf("@Query(", at)
        assertTrue("$name has no @Query", start >= 0)
        return daoSource.substring(start, at)
    }

    /**
     * TA1 (what tested): [SanctumWriter.renderRouteFor] maps a [RenderTruth.ModulatedDsdRender] to
     *   "DSD_MODULATED" (the [SanctumWriter.ROUTE_DSD_MODULATED] constant), a native [RenderTruth.DsdRender]
     *   to "DSD_NATIVE", a DoP one to "DSD_DOP", a null render to null, and a modulated render's route
     *   differs from every other route string the writer can emit (incl. PCM_FLOAT, PCM_INTEGER).
     * TA2 (user-observable): Hours listened through the modulator are recorded as modulated hours, and
     *   never as native-DSD hours nor as PCM hours.
     * TA3 (semantics): Ruling F-C (Regent 2026-10-22: the modulated wire is its own route) and
     *   `charter.I` (a record states what happened).
     */
    @Test
    fun `a modulated session routes to its own value`() {
        val modulated = ModulatedRenderFixtures.modulated()
        assertEquals("DSD_MODULATED", SanctumWriter.renderRouteFor(modulated))
        assertEquals(SanctumWriter.ROUTE_DSD_MODULATED, SanctumWriter.renderRouteFor(modulated))
        assertEquals("DSD_NATIVE", SanctumWriter.renderRouteFor(ModulatedRenderFixtures.nativeDsd()))
        assertEquals(
            "DSD_DOP",
            SanctumWriter.renderRouteFor(ModulatedRenderFixtures.nativeDsd().copy(transportMode = DsdTransportMode.DOP)),
        )
        assertNull(SanctumWriter.renderRouteFor(null))
        val others = setOf("DSD_NATIVE", "DSD_DOP", "PCM_INTEGER", "PCM_FLOAT")
        assertFalse(SanctumWriter.renderRouteFor(modulated) in others)
    }

    /**
     * TA1 (what tested): [SanctumWriter.breaksBpPure] is false for BIT_PERFECT and DIGITALLY_ATTENUATED
     *   and true for every other [RenderFidelity] value, enumerated, including DSD_MODULATED; a
     *   modulated render's own `fidelity` is DSD_MODULATED.
     * TA2 (user-observable): A session that touched the modulator is never recorded as a "bit-perfect
     *   pure" session.
     * TA3 (semantics): Ruling F-C / invariant I2 (the modulated tier never counts as bit-perfect) and
     *   `charter.I`.
     */
    @Test
    fun `a modulated session never counts as bit-perfect pure`() {
        for (f in RenderFidelity.entries) {
            val expected = !(f == RenderFidelity.BIT_PERFECT || f == RenderFidelity.DIGITALLY_ATTENUATED)
            assertEquals("$f", expected, SanctumWriter.breaksBpPure(f))
        }
        assertTrue(SanctumWriter.breaksBpPure(RenderFidelity.DSD_MODULATED))
        assertEquals(RenderFidelity.DSD_MODULATED, ModulatedRenderFixtures.modulated().fidelity)
    }

    /**
     * TA1 (what tested): Reads the DAO's SQL text and asserts: `sumDurationPulseDensity` and
     *   `sumDsdDurationForDeviceKey` list 'DSD_NATIVE', 'DSD_DOP' and 'DSD_MODULATED'; `sumDurationModulatedDsd`
     *   selects `value = 'DSD_MODULATED'` on the `render_route` axis only; `sumModulatedDsdDurationForDeviceKey`
     *   (the Vessel of the Modulated Wire feeder) selects `value = 'DSD_MODULATED'` scoped by `deviceKey` on
     *   the `render_route` axis and names neither DSD_NATIVE, DSD_DOP nor an IN-list; `sumDurationNativeDsd` and
     *   `sumNativeDsdDurationForDeviceKey` select 'DSD_NATIVE' alone and never name DSD_MODULATED;
     *   `sumDurationTailored` and `sumDurationWhereFidelityEq` never name DSD_MODULATED; and every
     *   `IN ('DSD_NATIVE', 'DSD_DOP'` literal in the DAO is either followed by DSD_MODULATED or is the
     *   declared first-DSD-file lookup (`firstDsdRouteTs`).
     * TA2 (user-observable): The modulated hours appear in the pulse-density totals and nowhere that
     *   claims a bit-perfect or native wire; Tailored hours are not inflated by them.
     * TA3 (semantics): Ruling F-C (pulse-density yes; bp_path / native_wire / Tailored no) and the
     *   schema rule (a query over the existing `render_route` axis; no new axis, no schema change).
     */
    @Test
    fun `the DAO counts the modulated route in pulse-density and nowhere sacred`() {
        for (name in listOf("sumDurationPulseDensity", "sumDsdDurationForDeviceKey")) {
            val q = queryOf(name)
            assertTrue("$name: IN-list", q.contains("IN ('DSD_NATIVE', 'DSD_DOP', 'DSD_MODULATED')"))
        }
        val own = queryOf("sumDurationModulatedDsd")
        assertTrue(own.contains("axis = 'render_route'") && own.contains("value = 'DSD_MODULATED'"))
        assertFalse(own.contains("DSD_NATIVE") || own.contains("DSD_DOP") || own.contains("'fidelity'"))

        // Rite of the Modulated Vessel: the per-DAC feeder of the Vessel of the Modulated Wire counts the
        // modulated route alone, scoped to the device; never the native or DoP hours.
        val perDevice = queryOf("sumModulatedDsdDurationForDeviceKey")
        assertTrue(perDevice.contains("axis = 'render_route'") && perDevice.contains("value = 'DSD_MODULATED'"))
        assertTrue(perDevice.contains("deviceKey = :deviceKey"))
        assertFalse(perDevice.contains("DSD_NATIVE") || perDevice.contains("DSD_DOP") || perDevice.contains(" IN ("))

        for (name in listOf("sumDurationNativeDsd", "sumNativeDsdDurationForDeviceKey")) {
            val q = queryOf(name)
            assertTrue("$name: native alone", q.contains("value = 'DSD_NATIVE'"))
            assertFalse("$name must not name the modulated route", q.contains("DSD_MODULATED"))
        }
        for (name in listOf("sumDurationTailored", "sumDurationWhereFidelityEq", "sumDurationTemperedHand")) {
            assertFalse("$name must not name the modulated route", queryOf(name).contains("DSD_MODULATED"))
        }

        // Census of the IN-list literal: every occurrence in the DAO's code lines either carries the modulated route
        // or is the declared exception.
        val lines = daoSource.lines()
        val offenders = lines.withIndex().filter { (_, line) ->
            line.contains("IN ('DSD_NATIVE', 'DSD_DOP'") && !line.contains("'DSD_MODULATED'")
        }.map { it.index + 1 }
        assertEquals("one declared exception: firstDsdRouteTs (the first DSD FILE heard)", 1, offenders.size)
        val exception = queryOf("firstDsdRouteTs")
        assertTrue(exception.contains("IN ('DSD_NATIVE', 'DSD_DOP')"))
    }

    /**
     * TA1 (what tested): A [RenderTruth.PcmRender] with each [PipelineDomain] routes as the writer's
     *   exhaustive branch declares (INTEGER_PASSTHROUGH -> PCM_INTEGER, FLOAT32 -> PCM_FLOAT, the three
     *   DSD-family domains -> PCM_FLOAT defensively), and a DsdRender wearing the DSD_MODULATED
     *   *domain* with native transport still routes DSD_NATIVE by its transport mode (the route is
     *   decided by the render's TYPE, so only a ModulatedDsdRender can produce the modulated route).
     * TA2 (user-observable): A mislabelled render cannot move native-wire hours into the modulated
     *   column or the reverse; only a render that says it is modulated is counted as modulated.
     * TA3 (semantics): The writer's KDoc ("never DSD_NATIVE ... never a PCM route") and `charter.I`.
     */
    @Test
    fun `the route is decided by the render's type`() {
        val pcm = RenderTruth.PcmRender(
            outputSampleRateHz = 44_100, outputBitDepth = 16, outputChannelCount = 2,
            payloadFormat = com.voxmachinaaudio.player.audio.PayloadFormat.S16_LE,
            resamplerMode = null, resampleRatio = null, channelTransforms = emptyList(), headroomDb = null,
            fidelity = RenderFidelity.BIT_PERFECT,
        )
        assertEquals("PCM_INTEGER", SanctumWriter.renderRouteFor(pcm.copy(pipelineDomain = PipelineDomain.INTEGER_PASSTHROUGH)))
        assertEquals("PCM_FLOAT", SanctumWriter.renderRouteFor(pcm.copy(pipelineDomain = PipelineDomain.FLOAT32)))
        for (d in listOf(PipelineDomain.DOP, PipelineDomain.DSD_NATIVE, PipelineDomain.DSD_MODULATED)) {
            assertEquals("$d", "PCM_FLOAT", SanctumWriter.renderRouteFor(pcm.copy(pipelineDomain = d)))
        }
        val mislabelled = ModulatedRenderFixtures.wire(DsdRate.DSD64)
        assertEquals("DSD_NATIVE", SanctumWriter.renderRouteFor(mislabelled))
    }
}
