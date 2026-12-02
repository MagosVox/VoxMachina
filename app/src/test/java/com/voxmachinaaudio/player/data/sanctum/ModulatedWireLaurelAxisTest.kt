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

import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Shaped Bit, Gate 3 (ITEM 7) - the modulated-playback laurel axis, the Modulated Wire: its
 * ladder (mirroring the Native Wire's thresholds rung for rung), its registration in the catalog, and the
 * four-surface sync contract of `SanctumViewModel` (the evaluation block, `currentlyEarnedKeys`, the
 * feeder read, and the display lookup that resolves through `LaurelCatalog.allAxes`). Attestation
 * standard: `Doctrine/test_attestation_charter.md`.
 *
 * The view model's evaluation block cannot be executed on the JVM without a database, so the sync
 * contract is a source census, the same kind the Sanctum DAO tests use.
 */
class ModulatedWireLaurelAxisTest {

    private val vmSource = ShapedBitSources.code(ShapedBitSources.source("ui/viewmodel/SanctumViewModel.kt"))

    /**
     * TA1 (what tested): [LaurelCatalog.modulatedWire] has 12 ranks whose thresholds, in order, equal the
     *   hand-figured hour table 0.5 / 1.5 / 4 / 10 / 25 / 55 / 120 / 220 / 380 / 600 / 850 / 1200 (in
     *   milliseconds: 1_800_000 ... 4_320_000_000), equal [LaurelCatalog.nativeWire]'s thresholds and
     *   rank labels one for one, and the axis id is "modulated_wire".
     * TA2 (user-observable): A listener's hours through the modulator climb the same ladder of ranks as
     *   native DSD hours do, at the same hour marks; the first laurel arrives at half an hour.
     * TA3 (semantics): ITEM 7 of the Gate 3 brief (ladder thresholds MIRROR the nativeWire axis rung for
     *   rung) and ruling F-C (the modulated wire is its own axis).
     */
    @Test
    fun `the modulated wire ladder mirrors the native wire rung for rung`() {
        val hours = listOf(0.5, 1.5, 4.0, 10.0, 25.0, 55.0, 120.0, 220.0, 380.0, 600.0, 850.0, 1200.0)
        val expectedMs = listOf(
            1_800_000L, 5_400_000L, 14_400_000L, 36_000_000L, 90_000_000L, 198_000_000L,
            432_000_000L, 792_000_000L, 1_368_000_000L, 2_160_000_000L, 3_060_000_000L, 4_320_000_000L,
        )
        assertEquals("modulated_wire", LaurelCatalog.modulatedWire.axisId)
        assertEquals(12, LaurelCatalog.modulatedWire.ranks.size)
        assertEquals(expectedMs, LaurelCatalog.modulatedWire.ranks.map { it.threshold })
        assertEquals(hours.map { LaurelCatalog.hoursToMs(it) }, LaurelCatalog.modulatedWire.ranks.map { it.threshold })
        assertEquals(LaurelCatalog.nativeWire.ranks.map { it.threshold }, LaurelCatalog.modulatedWire.ranks.map { it.threshold })
        assertEquals(LaurelCatalog.nativeWire.ranks.map { it.rankLabel }, LaurelCatalog.modulatedWire.ranks.map { it.rankLabel })
        assertNull(LaurelCatalog.modulatedWire.evaluate(1_799_999L))
        assertEquals("Acolyte-Aspirant", LaurelCatalog.modulatedWire.evaluate(1_800_000L)!!.rankLabel)
        assertEquals("Magister-Sovereign", LaurelCatalog.modulatedWire.evaluate(4_320_000_000L)!!.rankLabel)
    }

    /**
     * TA1 (what tested): [LaurelCatalog.allAxes] contains [LaurelCatalog.modulatedWire] exactly once, the
     *   ladder's name and axis id are distinct from every other axis, and no citation, name or stat line of
     *   the axis claims "native", "original", "untranslated" or "bit-perfect".
     * TA2 (user-observable): The laurel appears on the Sanctum, in its own name, and its words never pass a
     *   modulated hour off as a native or untouched one.
     * TA3 (semantics): `charter.I` (a record states what happened) and ruling F-C (the modulated tier never
     *   counts as bit-perfect or native).
     */
    @Test
    fun `the modulated wire is registered once and never claims a native or untouched wire`() {
        assertEquals(1, LaurelCatalog.allAxes.count { it === LaurelCatalog.modulatedWire })
        assertEquals(LaurelCatalog.allAxes.size, LaurelCatalog.allAxes.map { it.axisId }.toSet().size)
        assertEquals(LaurelCatalog.allAxes.size, LaurelCatalog.allAxes.map { it.axisName }.toSet().size)
        val words = buildList {
            add(LaurelCatalog.modulatedWire.axisName)
            add(LaurelCatalog.modulatedWire.statLineTemplate)
            LaurelCatalog.modulatedWire.ranks.forEach { add(it.citation) }
        }
        for (forbidden in listOf("native", "original", "untranslated", "bit-perfect", "bit perfect")) {
            for (w in words) assertFalse("'$w' must not say '$forbidden'", w.lowercase().contains(forbidden))
        }
    }

    /**
     * TA1 (what tested): the Modulated Wire's citations in their final words: the Adept rungs read "The modulator
     *   keeps to its one office, and the wire carries its work declared as the Engine's own." (no repeated
     *   "work ... work"), every Custos rung reads "More than a hundred hours through the modulator. The Engine
     *   names the change, and you have trusted the naming." (the first Custos rung is 120 hours, so
     *   "hundreds" would be untrue), no citation says "hundreds", the Acolyte rungs read "Your first hours of PCM
     *   modulated into DSD, the transformation declared.", the Magister rungs read "The modulated wire is a settled
     *   habit of yours. Every hour was declared as the transformation it was.", and no citation says "shaped".
     * TA2 (user-observable): The laurel's words are accurate at the rung that speaks them and never pass a
     *   modulated hour off as anything but a declared transformation.
     * TA3 (semantics): G3 Veritas R5 (Linguistica P2-9: the draft's "work ... work" and the false "hundreds"
     *   at 120 hours); `charter.I` (a record states what happened).
     */
    @Test
    fun `the modulated wire's citations carry their final words`() {
        val ranks = LaurelCatalog.modulatedWire.ranks
        val adept = ranks.filter { it.rankLabel.startsWith("Adept") }.map { it.citation }
        val custos = ranks.filter { it.rankLabel.startsWith("Custos") }.map { it.citation }
        assertEquals(3, adept.size)
        assertEquals(3, custos.size)
        for (c in adept) {
            assertEquals("The modulator keeps to its one office, and the wire carries its work declared as the Engine's own.", c)
        }
        for (c in custos) {
            assertEquals("More than a hundred hours through the modulator. The Engine names the change, and you have trusted the naming.", c)
        }
        for (r in ranks) assertFalse(r.citation, r.citation.lowercase().contains("hundreds"))
        // Rite of the Modulated Vessel (RULED copy): the rename lifts "shaped" out of the Acolyte and Magister rungs.
        val acolyte = ranks.filter { it.rankLabel.startsWith("Acolyte") }.map { it.citation }
        val magister = ranks.filter { it.rankLabel.startsWith("Magister") }.map { it.citation }
        assertEquals(3, acolyte.size)
        assertEquals(3, magister.size)
        for (c in acolyte) assertEquals("Your first hours of PCM modulated into DSD, the transformation declared.", c)
        for (c in magister) {
            assertEquals("The modulated wire is a settled habit of yours. Every hour was declared as the transformation it was.", c)
        }
        for (r in ranks) assertFalse(r.citation, r.citation.lowercase().contains("shaped"))
    }

    /**
     * TA1 (what tested): Every ladder axis in [LaurelCatalog.allAxes] that SanctumViewModel evaluates is
     *   also stamped in `currentlyEarnedKeys` - for each of the 23 axes the view model's code names it in an
     *   `evaluateLadder*(earned, LaurelCatalog.<field>, ...)` call and in an `addLadderIfEarned(
     *   LaurelCatalog.<field>, ...)` call, in equal number; the Modulated Wire's pair both read the
     *   `sumDurationModulatedDsd` feeder's value, never the Native Wire's.
     * TA2 (user-observable): A rank earned through the modulator is both shown AND dated (stamped as
     *   conferred); an axis missing from the key set would silently never be dated.
     * TA3 (semantics): The SYNC DEPENDENCY contract in `SanctumViewModel` ("adding a new axis requires
     *   entries in BOTH the helper-call sequence AND the keyset table") and the 4-surface sync checklist.
     */
    @Test
    fun `every evaluated ladder axis is stamped and the modulated wire reads its own feeder`() {
        val fieldOf = LaurelCatalog.allAxes.associateWith { axis ->
            LaurelCatalog::class.java.declaredFields
                .filter { it.name != "INSTANCE" }
                .firstOrNull { f ->
                    f.isAccessible = true
                    f.get(LaurelCatalog) === axis
                }?.name
        }
        for ((axis, field) in fieldOf) {
            assertNotNull("no field resolves ${axis.axisId}", field)
            val evaluated = Regex("""evaluateLadder\w+\(\s*earned,\s*LaurelCatalog\.$field\b""").findAll(vmSource).count()
            val stamped = Regex("""addLadderIfEarned\(\s*LaurelCatalog\.$field\b""").findAll(vmSource).count()
            assertTrue("${axis.axisId} ($field) is not evaluated", evaluated >= 1)
            assertEquals("${axis.axisId} ($field): evaluation and stamp keyset must agree", evaluated, stamped)
        }
        assertTrue(
            "the feeder read for the Modulated Wire",
            vmSource.contains("val modulatedWireMs = sanctumEventDao.sumDurationModulatedDsd()"),
        )
        assertTrue(vmSource.contains("evaluateLadderHours(earned, LaurelCatalog.modulatedWire, modulatedWireMs)"))
        assertTrue(vmSource.contains("addLadderIfEarned(LaurelCatalog.modulatedWire, modulatedWireMs)"))
        assertFalse(
            "the Native Wire's feeder must not feed the Modulated Wire",
            vmSource.contains("LaurelCatalog.modulatedWire, nativeWireMs"),
        )
    }

    /**
     * TA1 (what tested): In the view model's code lines, `modulatedDsdMs` is read from
     *   `sumModulatedDsdDurationForDeviceKey(deviceKey)` and `nativeDsdMs` from
     *   `sumNativeDsdDurationForDeviceKey(deviceKey)`; the `PerDacAggregates(...)` call passes
     *   `modulatedDsdAudibleMs = modulatedDsdMs` and `nativeDsdAudibleMs = nativeDsdMs`, and neither
     *   argument is crossed with the other's value.
     * TA2 (user-observable): A DAC's Vessel of the Modulated Wire counts the hours it carried PCM
     *   modulated into DSD, and its Vessel of the Native Wire counts native hours; a swapped feed
     *   would credit native hours as modulated (or the reverse) on the Hardware Annal card.
     * TA3 (semantics): Rite of the Modulated Vessel L2 (the accolade counts `DSD_MODULATED` alone) and
     *   the 4-surface sync contract of `SanctumViewModel`; closes the chain gap between the unit-tested
     *   evaluator and the DAO query (`feedback_never_write_off_integration_coverage_as_stdlib_assembly`).
     */
    @Test
    fun `the per-DAC aggregates feed each vessel from its own query`() {
        assertTrue(
            vmSource.contains("val modulatedDsdMs = sanctumEventDao.sumModulatedDsdDurationForDeviceKey(deviceKey)"),
        )
        assertTrue(
            vmSource.contains("val nativeDsdMs = sanctumEventDao.sumNativeDsdDurationForDeviceKey(deviceKey)"),
        )
        assertTrue(Regex("""modulatedDsdAudibleMs\s*=\s*modulatedDsdMs""").containsMatchIn(vmSource))
        assertTrue(Regex("""nativeDsdAudibleMs\s*=\s*nativeDsdMs""").containsMatchIn(vmSource))
        assertFalse(Regex("""modulatedDsdAudibleMs\s*=\s*nativeDsdMs""").containsMatchIn(vmSource))
        assertFalse(Regex("""nativeDsdAudibleMs\s*=\s*modulatedDsdMs""").containsMatchIn(vmSource))
    }
}
