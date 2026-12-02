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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Luminous Immersion, R62 and R68 F4 -- the Emblem echo rings' stepping (`EmblemPainter.stepEchoes`, private,
 * reached by reflection; the painter's Paints need Robolectric). Each echo turns by `ECHO_SPIN[i]` times its source ring's
 * per-frame delta, unwrapped across the source's own 360 wrap; the stepping runs once a frame, in `drawMetal` alone (the
 * reflection draws the echoes again without stepping them); a new light, or a swap's other turning, is a new source and
 * the first frame after it steps zero.
 *
 * TA1: a source passing 350 to 10 steps by +20 (not -340), 10 to 350 by -20; the echo's angle is wrapped to [0, 360);
 *   the first step after a new light, or after a variant swap changes the turning, moves nothing, and the next follows the delta;
 *   `stepEchoes` has one call, inside `drawMetal`, none in the reflection.
 * TA3: R62, R68 F4. NOT covered: the echoes' pixels.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousEmblemEchoTest {
    private val painter = EmblemPainter()

    private fun step(light: LuminousLight) {
        EmblemPainter::class.java.getDeclaredMethod("stepEchoes", LuminousLight::class.java).also { it.isAccessible = true }.invoke(painter, light)
    }

    private fun echoAngles(): FloatArray = EmblemPainter::class.java.getDeclaredField("echoAngle").also { it.isAccessible = true }.get(painter) as FloatArray

    /** The companion's private `ECHO_SPIN` is a static field of the painter's class. */
    private fun spin(): FloatArray = EmblemPainter::class.java.getDeclaredField("ECHO_SPIN").also { it.isAccessible = true }.get(null) as FloatArray

    private fun wrap(d: Float) = ((d % 360f) + 360f) % 360f

    @Test
    fun anEchoUnwrapsItsSourceAcrossTheWrap_andPrimesOnANewLightOrAnotherTurning() {
        val spin = spin()
        val light = LuminousLight()
        fun set(a0: Float) {
            light.kin.angleState.floatValue = a0
            light.kin.extraAngles.fill(0f)
        }
        set(350f)
        step(light)
        assertTrue("the first step of a source moves nothing", echoAngles().all { it == 0f })

        set(10f)   // 350 -> 10 across the wrap: +20, not -340
        step(light)
        assertEquals(wrap(20f * spin[0]), echoAngles()[0], 1e-3f)
        step(light)   // the source has not moved since: a second step adds nothing
        assertEquals(wrap(20f * spin[0]), echoAngles()[0], 1e-3f)

        set(350f)   // 10 -> 350 backwards across the wrap: -20
        step(light)
        assertEquals("back to where it began, wrapped into [0, 360)", wrap(0f), echoAngles()[0], 1e-3f)
        assertTrue(echoAngles().all { it >= 0f && it < 360f })

        // A new light is a new source: its first frame steps nothing, whatever angle it starts at.
        val other = LuminousLight()
        other.kin.angleState.floatValue = 200f
        val before = echoAngles().copyOf()
        step(other)
        assertEquals("a new light primes", before.toList(), echoAngles().toList())
        other.kin.angleState.floatValue = 205f
        step(other)
        assertEquals(wrap(before[0] + 5f * spin[0]), echoAngles()[0], 1e-3f)

        // A swap's other turning (the light's kin is another object) primes again, both ways.
        other.selectVariant(LuminousVariant.FILAMENT_COG)
        val kept = echoAngles().copyOf()
        step(other)
        assertEquals("another turning primes", kept.toList(), echoAngles().toList())
        other.selectVariant(LuminousVariant.EMBLEM)
        step(other)
        assertEquals("and back again", kept.toList(), echoAngles().toList())
    }

    @Test
    fun theSteppingIsCalledOncePerFrame_fromDrawMetalAlone() {
        val src = MainSource.read("ui/components/LuminousEmblem.kt").replace("\r\n", "\n")
        assertEquals("one definition, one call", 2, Regex("""\bstepEchoes\(""").findAll(src).count())
        val drawMetal = src.substringAfter("    fun drawMetal(canvas: Canvas, g: EmblemGeometry").substringBefore("    private fun ")
        assertTrue("the call is in drawMetal, before the echoes are drawn", drawMetal.indexOf("stepEchoes(light)") in 0 until drawMetal.indexOf("drawEchoes("))
        val reflection = src.substringAfter("    private fun drawReflection(").substringBefore("\n    }\n")
        assertTrue("the reflection draws the echoes again without stepping them", reflection.contains("drawEchoes(") && !reflection.contains("stepEchoes("))
    }
}
