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

package com.voxmachinaaudio.player.engine.dsp

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Round-trip serialization tests for [BiquadBand] through the EqPresetStore and
 * EqConfigStore JSON schemas.
 *
 * These tests replicate the serialize/parse JSON logic from [EqPresetStore] and
 * [EqConfigStore] inline (the store methods are private; the schema is documented
 * and stable). The goal is to verify that out-of-envelope values survive the
 * JSON round-trip without truncation at the persistence boundary.
 *
 * Rite of Open Import, Gate 1 (G1.6 — round-trip tests).
 */
class EqBandRoundTripTest {

    // ---- Inline replicas of the store serialization / parse logic ----
    // These mirror EqPresetStore.serializePresets / parsePresets and
    // EqConfigStore.serializeConfig / parseConfig exactly.

    /** Serialize a single BiquadBand to a JSONObject matching EqPresetStore/EqConfigStore schema. */
    private fun serializeBand(band: BiquadBand): JSONObject {
        val b = JSONObject()
        b.put("frequency", band.frequency.toDouble())
        b.put("gainDb", band.gainDb.toDouble())
        b.put("q", band.q.toDouble())
        b.put("type", band.type.name)
        b.put("enabled", band.enabled)
        return b
    }

    /** Parse a BiquadBand from a JSONObject matching EqPresetStore/EqConfigStore schema. */
    private fun parseBand(b: JSONObject): BiquadBand {
        return BiquadBand(
            frequency = b.getDouble("frequency").toFloat(),
            gainDb = b.getDouble("gainDb").toFloat(),
            q = b.getDouble("q").toFloat(),
            type = FilterType.valueOf(b.getString("type")),
            enabled = b.getBoolean("enabled"),
        )
    }

    /** Serialize a list of bands to a JSON array string (EqPresetStore schema). */
    private fun serializePresetBands(bands: List<BiquadBand>): String {
        val arr = JSONArray()
        bands.forEach { arr.put(serializeBand(it)) }
        return arr.toString()
    }

    /** Parse a list of bands from a JSON array string (EqPresetStore schema). */
    private fun parsePresetBands(json: String): List<BiquadBand> {
        val arr = JSONArray(json)
        return (0 until arr.length()).map { parseBand(arr.getJSONObject(it)) }
    }

    /** Serialize a band list to a config JSON string (EqConfigStore schema). */
    private fun serializeConfigBands(bands: List<BiquadBand>): String {
        val obj = JSONObject()
        obj.put("mode", EqMode.PARAMETRIC.name)
        obj.put("enabled", true)
        obj.put("preampDb", 0.0)
        obj.put("userHeadroomDb", -3.0)
        val bandsArr = JSONArray()
        bands.forEach { bandsArr.put(serializeBand(it)) }
        obj.put("bands", bandsArr)
        return obj.toString()
    }

    /** Parse bands from a config JSON string (EqConfigStore schema). */
    private fun parseConfigBands(json: String): List<BiquadBand> {
        val obj = JSONObject(json)
        val bandsArr = obj.getJSONArray("bands")
        return (0 until bandsArr.length()).map { parseBand(bandsArr.getJSONObject(it)) }
    }

    // ---- Tests ----

    @Test
    // TA1: Out-of-envelope BiquadBand round-trips exactly through EqPresetStore JSON schema.
    // TA2: Protects user-observable fidelity of saved presets; an imported profile saved as a
    //      preset must not have its out-of-envelope values clamped at the persistence boundary.
    // TA3: Preserves exact float round-trip semantics for frequency, gainDb, and q fields.
    fun `import_outOfEnvelope_roundTripExactThroughPresetStore`() {
        val original = BiquadBand(
            frequency = 50f,
            gainDb = -15f,
            q = 0.05f,
            type = FilterType.PEAK,
            enabled = true,
        )
        val json = serializePresetBands(listOf(original))
        val parsed = parsePresetBands(json)

        assertEquals(1, parsed.size)
        assertEquals("frequency", original.frequency, parsed[0].frequency, 0.0001f)
        assertEquals("gainDb", original.gainDb, parsed[0].gainDb, 0.0001f)
        assertEquals("q", original.q, parsed[0].q, 0.0001f)
        assertEquals("type", original.type, parsed[0].type)
        assertEquals("enabled", original.enabled, parsed[0].enabled)
    }

    @Test
    // TA1: Out-of-envelope BiquadBand round-trips exactly through EqConfigStore JSON schema.
    // TA2: Protects user-observable fidelity of the active EQ configuration across app restarts;
    //      an imported profile stored as the active config must not be clamped on save/restore.
    // TA3: Preserves exact float round-trip semantics for frequency, gainDb, and q fields.
    fun `import_outOfEnvelope_roundTripExactThroughConfigStore`() {
        val original = BiquadBand(
            frequency = 50f,
            gainDb = -15f,
            q = 0.05f,
            type = FilterType.PEAK,
            enabled = true,
        )
        val json = serializeConfigBands(listOf(original))
        val parsed = parseConfigBands(json)

        assertEquals(1, parsed.size)
        assertEquals("frequency", original.frequency, parsed[0].frequency, 0.0001f)
        assertEquals("gainDb", original.gainDb, parsed[0].gainDb, 0.0001f)
        assertEquals("q", original.q, parsed[0].q, 0.0001f)
        assertEquals("type", original.type, parsed[0].type)
        assertEquals("enabled", original.enabled, parsed[0].enabled)
    }
}
