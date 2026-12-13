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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedConfiguration as HereticalConfiguration
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedPreset as HereticalPreset
import com.voxmachinaaudio.player.heretical.dsp.CrossfeedVoicing as HereticalVoicing
import com.voxmachinaaudio.player.heretical.dsp.crossfeedLabel as hereticalCrossfeedLabel

/**
 * The custom crossfeed voicing type, the preset constants and the card/radio label,
 * in both lanes' copies. Every expectation is a number written here; no production constant computes one.
 *
 * Every test below carries its own TA1/TA2/TA3 block.
 */
class CrossfeedVoicingTest {

    /** One lane's voicing surface as plain numbers, so one body of assertions holds both copies. */
    private class Lane(
        val name: String,
        val of: (Int, Int) -> Pair<Int, Int>,
        val equalAndSameHash: (Pair<Int, Int>, Pair<Int, Int>) -> Pair<Boolean, Boolean>,
        val bounds: List<Int>,
        val presetNumbers: Map<String, Pair<Int, Int>?>,
        val presetLabels: Map<String, String>,
        val label: (String, Int, Int) -> String,
    )

    private val engine = Lane(
        name = "engine",
        of = { c, l -> CrossfeedVoicing.of(c, l).let { it.cutHz to it.levelTenthsDb } },
        equalAndSameHash = { a, b ->
            val x = CrossfeedVoicing.of(a.first, a.second)
            val y = CrossfeedVoicing.of(b.first, b.second)
            (x == y) to (x.hashCode() == y.hashCode())
        },
        bounds = listOf(
            CrossfeedVoicing.MIN_CUT_HZ, CrossfeedVoicing.MAX_CUT_HZ,
            CrossfeedVoicing.MIN_LEVEL_TENTHS_DB, CrossfeedVoicing.MAX_LEVEL_TENTHS_DB,
        ),
        presetNumbers = CrossfeedPreset.entries.associate { p -> p.name to p.voicing?.let { it.cutHz to it.levelTenthsDb } },
        presetLabels = CrossfeedPreset.entries.associate { it.name to it.label },
        label = { p, c, l -> crossfeedLabel(CrossfeedPreset.valueOf(p), CrossfeedVoicing.of(c, l)) },
    )

    private val heretical = Lane(
        name = "heretical",
        of = { c, l -> HereticalVoicing.of(c, l).let { it.cutHz to it.levelTenthsDb } },
        equalAndSameHash = { a, b ->
            val x = HereticalVoicing.of(a.first, a.second)
            val y = HereticalVoicing.of(b.first, b.second)
            (x == y) to (x.hashCode() == y.hashCode())
        },
        bounds = listOf(
            HereticalVoicing.MIN_CUT_HZ, HereticalVoicing.MAX_CUT_HZ,
            HereticalVoicing.MIN_LEVEL_TENTHS_DB, HereticalVoicing.MAX_LEVEL_TENTHS_DB,
        ),
        presetNumbers = HereticalPreset.entries.associate { p -> p.name to p.voicing?.let { it.cutHz to it.levelTenthsDb } },
        presetLabels = HereticalPreset.entries.associate { it.name to it.label },
        label = { p, c, l -> hereticalCrossfeedLabel(HereticalPreset.valueOf(p), HereticalVoicing.of(c, l)) },
    )

    private val lanes = listOf(engine, heretical)

    /**
     * TA1 (what tested): Reads the four range constants of each lane's voicing type and asserts 300, 2000, 10
     *   and 150; then asserts `of` returns in-range numbers unchanged and coerces each number at and beyond
     *   each end (299, 300, 2000, 2001 Hz; 9, 10, 150, 151 tenths; Int.MIN_VALUE and Int.MAX_VALUE for both).
     *
     * TA2 (user-observable): The cut can never be set below 300 Hz or above 2000 Hz, nor the separation below
     *   1.0 dB or above 15.0 dB, however the value arrives (slider, stored value); a stored value
     *   outside the range cannot reach the filter.
     *
     * TA3 (semantics): Preserves the voicing range 300..2000 Hz and 1.0..15.0 dB (in tenths) held by the type's
     *   one factory, so that no out-of-range voicing exists and no site checks, identically in both lanes.
     */
    @Test
    fun `the factory bounds both numbers at and beyond each end in both lanes`() {
        for (lane in lanes) {
            assertEquals("${lane.name} bounds", listOf(300, 2000, 10, 150), lane.bounds)
            val cases = listOf(
                (700 to 60) to (700 to 60),
                (299 to 60) to (300 to 60), (300 to 60) to (300 to 60),
                (2000 to 60) to (2000 to 60), (2001 to 60) to (2000 to 60),
                (700 to 9) to (700 to 10), (700 to 10) to (700 to 10),
                (700 to 150) to (700 to 150), (700 to 151) to (700 to 150),
                (Int.MIN_VALUE to Int.MIN_VALUE) to (300 to 10),
                (Int.MAX_VALUE to Int.MAX_VALUE) to (2000 to 150),
                (0 to 0) to (300 to 10), (-1 to -1) to (300 to 10),
            )
            for ((input, expected) in cases) {
                assertEquals("${lane.name} of$input", expected, lane.of(input.first, input.second))
            }
        }
    }

    /**
     * TA1 (what tested): Asserts through reflection that the voicing type of each lane has no public
     *   constructor and no `copy` method, and that the configuration type has no zero-argument
     *   constructor (its custom parameter has no default); asserts equal numbers give equal, equally-hashed
     *   voicings and that a difference in either number gives an unequal one (coerced numbers compare by
     *   what they became).
     *
     * TA2 (user-observable): A listener's Custom values can only ever be ones the filter accepts; two
     *   settings with the same numbers are the same setting, so no spurious "changed" state arises
     *   from re-selecting the same numbers.
     *
     * TA3 (semantics): Preserves the one-factory rule (no public constructor, no `copy`; every instance is in
     *   range) and the no-default `custom` that forces every construction site to pass it.
     */
    @Test
    fun `the type is made only by its factory and compares by its two numbers`() {
        for (clazz in listOf<Class<*>>(CrossfeedVoicing::class.java, HereticalVoicing::class.java)) {
            assertTrue("${clazz.name} has no public constructor", clazz.constructors.none { !it.isSynthetic })
            assertFalse("${clazz.name} has no copy", clazz.declaredMethods.any { it.name.startsWith("copy") })
        }
        for (clazz in listOf<Class<*>>(CrossfeedConfiguration::class.java, HereticalConfiguration::class.java)) {
            assertTrue(
                "${clazz.name}: custom has no default, so there is no zero-argument constructor",
                clazz.constructors.none { it.parameterCount == 0 },
            )
        }
        for (lane in lanes) {
            assertEquals("${lane.name} same numbers", true to true, lane.equalAndSameHash(700 to 60, 700 to 60))
            assertEquals("${lane.name} coerced equals in-range", true to true, lane.equalAndSameHash(0 to 0, 300 to 10))
            assertFalse("${lane.name} cut differs", lane.equalAndSameHash(700 to 60, 750 to 60).first)
            assertFalse("${lane.name} level differs", lane.equalAndSameHash(700 to 60, 700 to 65).first)
        }
    }

    /**
     * TA1 (what tested): Asserts each lane's preset constants: LOW 650 Hz / 95, MEDIUM 700 / 60, HIGH 700 / 45
     *   (tenths of a dB), CUSTOM carries no voicing (null); the labels "Subtle", "Natural", "Strong",
     *   "Custom"; the declaration order LOW, MEDIUM, HIGH, CUSTOM; and that the stored names still parse.
     *
     * TA2 (user-observable): The DSP screen offers Subtle, Natural, Strong and Custom, in that order, and the
     *   three named choices keep their meaning (Subtle mildest, Strong strongest) and their stored names,
     *   so a saved choice returns as the same choice after the update.
     *
     * TA3 (semantics): Preserves the preset table (the reference library's three settings) and the rule that
     *   CUSTOM has no placeholder numbers for any site to read.
     */
    @Test
    fun `the preset table holds the three settings and Custom carries none`() {
        for (lane in lanes) {
            assertEquals(
                "${lane.name} preset numbers",
                mapOf("LOW" to (650 to 95), "MEDIUM" to (700 to 60), "HIGH" to (700 to 45), "CUSTOM" to null),
                lane.presetNumbers,
            )
            assertEquals(
                "${lane.name} labels",
                mapOf("LOW" to "Subtle", "MEDIUM" to "Natural", "HIGH" to "Strong", "CUSTOM" to "Custom"),
                lane.presetLabels,
            )
            assertEquals("${lane.name} order", listOf("LOW", "MEDIUM", "HIGH", "CUSTOM"), lane.presetLabels.keys.toList())
        }
        assertNull(CrossfeedPreset.CUSTOM.voicing)
        assertNull(HereticalPreset.CUSTOM.voicing)
    }

    /**
     * TA1 (what tested): Calls crossfeedLabel for each preset with an unrelated custom voicing (asserts the
     *   preset's label alone), and for CUSTOM at 300 Hz / 1.0 dB, 650 Hz / 9.5 dB and 700 Hz / 6.0 dB (a
     *   named preset's own numbers), 1250 Hz / 7.5 dB and 2000 Hz / 15.0 dB; asserts "Custom, <cut> Hz,
     *   <level with one decimal> dB" each time, never a preset's name, also under a comma-decimal default locale.
     *
     * TA2 (user-observable): The pipeline card and the DSP screen agree in every state: a named preset reads
     *   as its name; Custom always reads as Custom with the two numbers the listener set, even when
     *   they match a preset's.
     *
     * TA3 (semantics): Preserves the label rule (the label never goes by equality of numbers) in both lanes'
     *   copies of the label function.
     */
    @Test
    fun `the label names a preset by name and Custom by its two numbers in every state`() {
        val saved = Locale.getDefault()
        try {
            for (locale in listOf(Locale.US, Locale.GERMANY)) {
                Locale.setDefault(locale)
                for (lane in lanes) {
                    assertEquals("${lane.name} Subtle", "Subtle", lane.label("LOW", 1250, 75))
                    assertEquals("${lane.name} Natural", "Natural", lane.label("MEDIUM", 300, 10))
                    assertEquals("${lane.name} Strong", "Strong", lane.label("HIGH", 2000, 150))
                    assertEquals("Custom, 300 Hz, 1.0 dB", lane.label("CUSTOM", 300, 10))
                    assertEquals("Custom, 650 Hz, 9.5 dB", lane.label("CUSTOM", 650, 95))
                    assertEquals("Custom, 700 Hz, 6.0 dB", lane.label("CUSTOM", 700, 60))
                    assertEquals("Custom, 700 Hz, 4.5 dB", lane.label("CUSTOM", 700, 45))
                    assertEquals("Custom, 1250 Hz, 7.5 dB", lane.label("CUSTOM", 1250, 75))
                    assertEquals("Custom, 2000 Hz, 15.0 dB", lane.label("CUSTOM", 2000, 150))
                    assertNotEquals("${lane.name} Custom at a preset's numbers is not the preset", "Natural", lane.label("CUSTOM", 700, 60))
                }
            }
        } finally {
            Locale.setDefault(saved)
        }
    }
}
