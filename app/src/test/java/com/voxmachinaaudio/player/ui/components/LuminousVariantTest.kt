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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.data.lyrics.MainSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G4b (V2, V3, R12) -- the variant slot's type ([LuminousVariant]), the light's swap
 * (`selectVariant`) and the picker's variant section (structural; the menu cannot be composed in this source set).
 * The store's key is `PlaybackStateStoreLuminousVariantTest`'s, the view model's setter `PlaybackViewModelLuminousVariantTest`'s,
 * the swap through the real ticker `LuminousStageLookTest`'s.
 *
 * TA2: a listener who has never chosen sees the Emblem, an unknown stored value does the same, a pick in LUMINOUS
 * changes the renderer and nothing else, and the section exists in LUMINOUS only. TA3: L11, R12, V2, V3.
 */
class LuminousVariantTest {

    private fun String.code() = replace("\r\n", "\n").lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")

    /**
     * TA1 (V3, R12): `parse` of null (never stored), the empty string, garbage, a wrong case, a label and a stale name all
     *   give the Emblem; each entry's own `name` round-trips; the default is the Emblem and the first entry; the persisted
     *   form is `name` (so a rename of an entry is a migration, which this pin makes loud).
     */
    @Test
    fun anUnknownOrUnstoredValueReadsAsTheEmblem() {
        assertSame(LuminousVariant.EMBLEM, LuminousVariant.DEFAULT)
        assertSame(LuminousVariant.EMBLEM, LuminousVariant.parse(null))
        for (junk in listOf("", " ", "garbage", "emblem", "filament_cog", "Filament and Cog", "The Filament and Cog", "FILAMENT_COG ", "COG", "null", "0")) {
            assertSame("'$junk'", LuminousVariant.EMBLEM, LuminousVariant.parse(junk))
        }
        for (v in LuminousVariant.entries) assertSame(v, LuminousVariant.parse(v.name))
        assertEquals(listOf("EMBLEM", "FILAMENT_COG"), LuminousVariant.entries.map { it.name })
        assertEquals(LuminousVariant.EMBLEM, LuminousVariant.entries.first())
    }

    /**
     * TA1 (V2, V3): the picker's labels (R65) and the exposure ceilings: "The Gilded Standard" (the Emblem) over the bore at 0.2 (the effect stack's own
     *   `LuminousExposure.CEILING`), "The Great Wheel" (the Filament and Cog) over the whole stage at 0.12.
     */
    @Test
    fun theLabelsAndTheCeilingsAreTheBriefs() {
        assertEquals("The Gilded Standard", LuminousVariant.EMBLEM.label)
        assertEquals("The Great Wheel", LuminousVariant.FILAMENT_COG.label)
        assertEquals(0.2f, LuminousVariant.EMBLEM.exposureCeiling, 0f)
        assertEquals(LuminousExposure.CEILING, LuminousVariant.EMBLEM.exposureCeiling, 0f)
        assertEquals(0.12f, LuminousVariant.FILAMENT_COG.exposureCeiling, 0f)
    }

    /**
     * TA1 (V2, V5): `selectVariant` on the light itself: a fresh light is the Emblem's (ceiling 0.2, three rings turning
     *   3, -2.2 and 3.8 degrees a second); selecting the cog gives it ceiling 0.12 and ONE ring turning 1 degree a second
     *   (its own holder: not the same object, and the Emblem's angles are not moved by turning it); selecting the same
     *   variant changes nothing (a surge in flight stays); a swap rests both holders and drops the surge; the ballistics,
     *   hush, trails and exposure value carry on.
     */
    @Test
    fun selectVariantSwitchesTheCeilingAndTheTurningOnly() {
        val l = LuminousLight()
        assertEquals(LuminousVariant.EMBLEM, l.variant)
        assertEquals(0.2f, l.exposure.ceiling, 0f)
        val emblemKin = l.kin
        assertEquals(2, emblemKin.extraAngles.size)
        repeat(60) { emblemKin.stepPlaying(1f / 60f) }   // wound up
        val a0 = emblemKin.angle; val b0 = emblemKin.extraAngles[0]; val c0 = emblemKin.extraAngles[1]
        repeat(60) { emblemKin.stepPlaying(1f / 60f) }
        assertEquals("3 degrees a second", 3f, emblemKin.angle - a0, 0.001f)
        assertEquals("-2.2", -2.2f, emblemKin.extraAngles[0] - b0, 0.001f)
        assertEquals("3.8", 3.8f, emblemKin.extraAngles[1] - c0, 0.001f)
        val emblemAngle = emblemKin.angle

        l.surge.kick(1, true)
        l.surge.step(0.3f, true, false)
        val surge = l.surge.value
        assertTrue(surge > 0.3f)
        l.selectVariant(LuminousVariant.EMBLEM)
        assertEquals("the same variant touches nothing", surge, l.surge.value, 0f)
        assertEquals(1f, emblemKin.velocity, 0f)

        l.exposure.step(0.01f, 0.4f)
        val exposure = l.exposure.value
        l.ballistics.step(0.05f, 0.5f, 0.3f)
        val level = l.ballistics.level
        l.selectVariant(LuminousVariant.FILAMENT_COG)
        val cogKin = l.kin
        assertEquals(LuminousVariant.FILAMENT_COG, l.variant)
        assertEquals(0.12f, l.exposure.ceiling, 0f)
        assertTrue("a holder of its own", cogKin !== emblemKin)
        assertEquals("the far cogs' angles (R69)", FarCogs.COUNT, cogKin.extraAngles.size)
        assertEquals("the swap drops the surge", 0f, l.surge.value, 0f)
        assertEquals("and rests both holders", 0f, emblemKin.velocity, 0f)
        assertEquals(0f, cogKin.velocity, 0f)
        assertEquals("the exposure and the ballistics carry on", exposure, l.exposure.value, 0f)
        assertEquals(level, l.ballistics.level, 0f)
        repeat(60) { cogKin.stepPlaying(1f / 60f) }   // wound up
        val d0 = cogKin.angle
        repeat(60) { cogKin.stepPlaying(1f / 60f) }
        assertEquals("1 degree a second at cruise", 1f, cogKin.angle - d0, 0.001f)
        assertEquals("the Emblem's angle is not the cog's to move", emblemAngle, emblemKin.angle, 0f)

        l.selectVariant(LuminousVariant.EMBLEM)
        assertEquals(0.2f, l.exposure.ceiling, 0f)
        assertSame(emblemKin, l.kin)
    }

    /**
     * TA1 (V3, structural): the picker's variant section. In `AmbientStyleMenu` the section sits INSIDE the `if (luminous)`
     *   block (before its `return@DropdownMenu`), after the background section and its divider, labelled "Visualizer"
     *   by a disabled heading as the background section above it is labelled; it lists every entry through
     *   `LuminousVariantMenuItem`; NOTHING after the return (NORMAL's menu: the Minimal item, the accordions) names a
     *   variant or the heading; the section's word appears once in the screen. The two pickers on the screen (the
     *   upper-right in the pager and the one over the stage) both pass the pick and the current variant, the pick handler
     *   is the view model's variant setter alone, and `LuminousStage` is given the variant from the same flow.
     */
    @Test
    fun theVariantSectionIsComposedOnlyInLuminous_andWritesOnlyTheVariantSlot() {
        val screen = MainSource.read("ui/screens/NowPlayingScreen.kt").code()
        val menu = screen.substringAfter("internal fun AmbientStyleMenu(").substringBefore("\nprivate fun AmbientCategoryRow(")
        val luminousBlock = menu.substringAfter("if (luminous) {").substringBefore("return@DropdownMenu")
        val rest = menu.substringAfter("return@DropdownMenu")
        assertTrue(luminousBlock.contains("text = \"Immersive Background\""))
        assertTrue(luminousBlock.contains("text = \"Visualizer\""))
        assertTrue(
            "the form section follows the background section",
            luminousBlock.indexOf("Immersive Background") < luminousBlock.indexOf("HorizontalDivider(", luminousBlock.indexOf("Immersive Background")) &&
                luminousBlock.indexOf("HorizontalDivider(", luminousBlock.indexOf("Immersive Background")) < luminousBlock.indexOf("Visualizer"),
        )
        assertEquals(1, Regex("""LuminousVariant\.entries\.forEach \{ variant ->""").findAll(luminousBlock).count())
        assertTrue(luminousBlock.contains("LuminousVariantMenuItem(variant, luminousVariant, onVariantSelected, onDismiss = { expanded = false })"))
        val heading = luminousBlock.substringAfter("text = \"Visualizer\"").substringBefore("LuminousVariant.entries")
        assertTrue("a disabled heading, as the background's", heading.contains("onClick = {},") && heading.contains("enabled = false,"))
        assertFalse("NORMAL's menu names no variant", rest.contains("LuminousVariant") || rest.contains("Visualizer") || rest.contains("onVariantSelected"))
        assertEquals("the heading's word, once in the screen", 1, Regex("""text = "Visualizer"""").findAll(screen).count())
        assertEquals("one call site of the item, inside the block", 1, Regex("""LuminousVariantMenuItem\(variant""").findAll(screen).count())

        // The item writes through its callback only.
        val item = screen.substringAfter("private fun LuminousVariantMenuItem(").substringBefore("@Composable")
        assertTrue(item.contains("onSelected(variant)") && item.contains("onDismiss()"))
        assertFalse(item.contains("setAmbientStyle") || item.contains("viewModel") || item.contains("setLuminous"))

        // Both pickers pass the variant and the one handler; the stage gets the variant from the same collected flow.
        assertEquals(2, Regex("""luminousVariant = luminousVariant,""").findAll(screen).count())
        assertEquals(2, Regex("""onVariantSelected = \{ viewModel\.setLuminousVariant\(it\) \},""").findAll(screen).count())
        assertEquals("the pick reaches the slot's setter alone", 2, Regex("""viewModel\.setLuminousVariant\(""").findAll(screen).count())
        assertTrue(screen.contains("val luminousVariant by viewModel.luminousVariant.collectAsStateWithLifecycle()"))
        assertEquals("one stage, given the variant", 1, Regex("""\bLuminousStage\(""").findAll(screen).count())
        // R68 C1: the stage owns its metal holder, so the variant goes to the stage again (the holder's pre-warm-then-swap follows it).
        assertFalse("the screen builds no holder", screen.contains("rememberLuminousMetalHolder"))
        val stageCall = screen.substringAfter("LuminousStage(").substringBefore("\n                    )")
        assertTrue("the stage is given the variant", stageCall.contains("variant = luminousVariant,"))
        assertFalse("and no holder", stageCall.contains("metal ="))
        // The variant is read in exactly the places that show or write it.
        val uses = screen.lines().map { it.trim() }.filter { it.contains("luminousVariant") }
        assertEquals(uses.toString(), 6, uses.size)
    }
}
