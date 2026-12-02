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

import com.voxmachinaaudio.player.ui.util.isLandscapeShaped
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.roundToInt

/**
 * Rite of the Luminous Immersion, R70-R73 -- the Emblem's floor, the stable rest top, the ears' gutter, the seekbar's
 * fade and the landscape drop, RUN.
 *
 * TA1 (what tested): `EmblemGeometry.layout(..., floorPx)`: an infinite, zero or non-binding floor leaves the plain
 *   width/height caps untouched (`ro`, `cy`); a binding floor shrinks `ro`, puts `cy` at the middle of the band (clamped between
 *   the ring's old top and the waterline's least room), keeps the waterline plus its gap above the floor and the ring below the
 *   pre-R70 top; the ears' outer edge (1.095 outer radii) stays inside the margin on every stage of a grid. The holder's
 *   `onFloor` re-fits only when the floor moves (false on an equal figure, false with no size yet), and bumps the metal's stamp
 *   only when `ro` moves. R70d/R73 (the stable rest top), R71 (the seekbar's alpha) and R72 (the landscape drop) are RUN as the
 *   screen's own formulas, restated (they live inline in the composable; the structural pins in `LuminousBottomReachStructureTest`
 *   and `LuminousWiringStructureTest` hold the source to the same text).
 * TA2 (user-observable): the ring never sinks under the controls, a phone's stage is laid out as it always was, the ears never
 *   touch the gutter, the seekbar is plain outside LUMINOUS, and the landscape drop is seamless and never leaves the host.
 * TA3 (semantics): R70, R70c, R70d, R71, R72, R73; I1-I5. NOT covered: the drawn pixels and the real transport's measured top
 *   (the restated formulas are the screen's, not its nodes).
 */
class LuminousEmblemFloorTest {

    private val gutter = 16f
    private val clearance = 4f
    private val margin = gutter + clearance

    private fun plain(w: Float, h: Float) = EmblemGeometry().also { it.layout(w, h, 1f, margin) }
    private fun floored(w: Float, h: Float, floor: Float) = EmblemGeometry().also { it.layout(w, h, 1f, margin, floor) }

    @Test
    fun anInfiniteFloor_orOneWithRoom_isTheWidthAndHeightCapsUnchanged() {
        // Portrait phone, 412 x 891 dp: the ring and its water end near 0.67 of the height, far above any real floor.
        val base = plain(412f, 891f)
        val inf = floored(412f, 891f, Float.POSITIVE_INFINITY)
        assertEquals(base.ro, inf.ro, 0f)
        assertEquals(base.cy, inf.cy, 0f)
        assertEquals("width-limited: (w/2 - m) / EARS_OUTER", (206f - margin) / EmblemGeometry.EARS_OUTER, base.ro, 1e-3f)
        val roomy = floored(412f, 891f, 891f * 0.75f)   // the controls start at 75 percent of the stage
        assertEquals(base.ro, roomy.ro, 0f)
        assertEquals(base.cy, roomy.cy, 0f)
        assertEquals("zero is no floor (not yet measured)", base.ro, floored(412f, 891f, 0f).ro, 0f)
    }

    @Test
    fun aBindingFloor_shrinksTheRing_centresItInTheBand_andKeepsWaterAndGapAboveTheFloor() {
        // Tablet landscape, 1280 x 720: the height's 38 percent caps ro at 273.6; the water would reach 711 > 600.
        val base = plain(1280f, 720f)
        assertEquals(720f * 0.38f, base.ro, 1e-3f)
        val g = floored(1280f, 720f, 600f)
        val top0 = base.cy - EmblemGeometry.RING_OUTER * base.ro
        assertTrue("ro shrinks", g.ro < base.ro)
        assertEquals(
            "ring top to floor holds the ring and the water's least room: (1.03 + 1.39) ro",
            (600f - top0) / (EmblemGeometry.RING_OUTER + EmblemGeometry.ROOM_BELOW), g.ro, 1e-3f,
        )
        assertEquals("cy is the middle of the band, floor / 2 (clamped: 283.7 <= 300 <= 331.2)", 300f, g.cy, 1e-3f)
        assertTrue("waterline plus its gap above the floor", g.cy + EmblemGeometry.CLEAR_BELOW * g.ro <= 600f + 1e-3f)
        assertTrue("the ring's top is not above the pre-R70 top (the status bar stays clear)", g.cy - EmblemGeometry.RING_OUTER * g.ro >= top0 - 1e-3f)
    }

    @Test
    fun theClampsOfTheBand_andTheEarsMargin_holdAcrossAGridOfStagesAndFloors() {
        for ((w, h) in listOf(412f to 891f, 360f to 740f, 1280f to 720f, 1280f to 800f, 2000f to 1200f, 700f to 840f, 900f to 640f)) {
            val base = plain(w, h)
            val top0 = base.cy - EmblemGeometry.RING_OUTER * base.ro
            var floor = h * 0.35f
            while (floor <= h) {
                val g = floored(w, h, floor)
                val ctx = "$w x $h floor $floor"
                assertTrue("ro never grows: $ctx", g.ro <= base.ro + 1e-3f)
                assertTrue("the ring top never rises above the pre-R70 top: $ctx", g.cy - EmblemGeometry.RING_OUTER * g.ro >= top0 - 1e-2f)
                if (g.ro > 1.001f) {
                    assertTrue("waterline plus gap never cross the floor: $ctx", g.cy + EmblemGeometry.CLEAR_BELOW * g.ro <= floor + 1e-2f)
                    assertTrue("cy never below today's: $ctx", g.cy <= base.cy + 1e-3f)
                }
                // I5 (C1: the fit divides by EARS_OUTER, so the edge is exact): the ears' outer edge stays inside the margin (the
                // content gutter plus the clearance).
                val edge = g.cx + EmblemGeometry.EARS_OUTER * g.ro
                assertTrue("the ears stay inside the margin: $ctx", w - edge >= margin - 1e-2f)
                floor += h * 0.05f
            }
        }
    }

    @Test
    fun theEarsLeaveTheClearanceInsideTheContentGutter_onAWidthLimitedPhone() {
        val phone = plain(412f, 891f)
        val insideGutter = 412f - gutter - (phone.cx + EmblemGeometry.EARS_OUTER * phone.ro)
        assertEquals("the clearance is exactly what is left", clearance, insideGutter, 1e-2f)
        val tablet = plain(1280f, 800f)   // height-limited: far more
        assertTrue(1280f - gutter - (tablet.cx + EmblemGeometry.EARS_OUTER * tablet.ro) >= clearance)
    }

    @Test
    fun theHolderRefitsOnlyWhenTheFloorMoves_andBumpsTheMetalStampOnlyWhenRoMoves() {
        val holder = LuminousMetalHolder(LuminousVariant.EMBLEM, startedNow = false)
        holder.density = 1f
        holder.marginPx = margin
        assertFalse("no size yet: the floor is kept, nothing to fit", holder.onFloor(600f))
        holder.onRootSize(1280f, 720f)   // the stored floor (600) applies at the first fit
        val stamp0 = holder.layoutStamp
        assertEquals(300f, holder.emblem.geometry.cy, 1e-3f)
        assertFalse("the same floor again: nothing", holder.onFloor(600f))
        assertEquals(stamp0, holder.layoutStamp)
        assertTrue("a moved floor is a new geometry", holder.onFloor(560f))
        assertEquals("it moved ro, so the metal's stamp bumps", stamp0 + 1, holder.layoutStamp)
        val stamp1 = holder.layoutStamp
        assertTrue(holder.onFloor(Float.POSITIVE_INFINITY))
        assertEquals("an unbound floor is the plain layout", 720f * 0.38f, holder.emblem.geometry.ro, 1e-3f)
        assertEquals(stamp1 + 1, holder.layoutStamp)
        // A non-binding finite floor on a roomy stage: the geometry is identical, so the stamp holds (no re-prerender).
        val phone = LuminousMetalHolder(LuminousVariant.EMBLEM, startedNow = false).also { it.density = 1f; it.marginPx = margin }
        phone.onRootSize(412f, 891f)
        val stamp = phone.layoutStamp
        val cy = phone.emblem.geometry.cy
        assertFalse("C4: a floor that does not bind moves nothing, so no new trail generation", phone.onFloor(800f))
        assertEquals("ro unchanged: no re-prerender", stamp, phone.layoutStamp)
        assertEquals("and cy unchanged", cy, phone.emblem.geometry.cy, 0f)
        assertFalse("and again, a different non-binding figure", phone.onFloor(780f))
        assertTrue("a floor that binds moves the geometry: true", phone.onFloor(400f))
        assertFalse("the cog displayed: the Emblem's floor is not its concern (C4)", LuminousMetalHolder(LuminousVariant.FILAMENT_COG, startedNow = false)
            .also { it.density = 1f; it.marginPx = margin; it.onRootSize(412f, 891f) }.onFloor(400f))
    }

    // R70d/R73: the screen writes `controlsRestTop = round(liveTop - descentNow - dropNow + descend + drop)`, where the wrapper is
    // placed by exactly those two offsets (`liveTop = restTop + descentNow + dropNow`) and each is `round(full * luminousProgress)`.
    @Test
    fun theRestTop_isConstantThroughTheGlide_soTheHolderRefitsOnceAtMost() {
        val descend = 147
        val drop = 16
        val restRaw = 612   // the wrapper's top with no descent
        val holder = LuminousMetalHolder(LuminousVariant.EMBLEM, startedNow = false).also { it.density = 1f; it.marginPx = margin }
        holder.onRootSize(1280f, 800f)
        var refits = 0
        for (step in 0..60) {
            val p = step / 60f
            val descentNow = (descend * p).roundToInt()
            val dropNow = (drop * p).roundToInt()
            val liveTop = (restRaw + descentNow + dropNow).toFloat()
            val restTop = (liveTop - descentNow - dropNow + descend + drop).roundToInt().toFloat()
            assertEquals("the rest top at $p", (restRaw + descend + drop).toFloat(), restTop, 0f)
            if (holder.onFloor(restTop)) refits++
        }
        assertEquals("one fit for the one figure, none per glide step", 1, refits)
        // Summon, hide and fade move no layout: the same figure again re-fits nothing and leaves ro alone.
        val before = holder.emblem.geometry.ro
        repeat(10) { assertFalse(holder.onFloor((restRaw + descend + drop).toFloat())) }
        assertEquals(before, holder.emblem.geometry.ro, 0f)
    }

    // R71 (Juris P2-1): `.graphicsLayer { alpha = minOf(1f, controlsAlpha + 1f - luminousProgress) }` on the seekbar.
    private fun seekAlpha(controlsAlpha: Float, progress: Float) = minOf(1f, controlsAlpha + 1f - progress)

    @Test
    fun theSeekbarsAlpha_isOneOutsideLuminous_theControlsOwnInside_andNeverDips() {
        for (controlsAlpha in listOf(0f, 0.3f, 0.5f, 1f)) {
            assertEquals("NORMAL / COLLAPSED / embedded (progress 0): plain whatever the controls' alpha", 1f, seekAlpha(controlsAlpha, 0f), 0f)
            assertEquals("LUMINOUS (progress 1): the controls' own", controlsAlpha, seekAlpha(controlsAlpha, 1f), 1e-6f)
        }
        // Never below the lower of the controls' alpha and 1, and never above 1, on a grid.
        for (a in 0..20) for (p in 0..20) {
            val ca = a / 20f
            val pr = p / 20f
            val v = seekAlpha(ca, pr)
            assertTrue("in [controlsAlpha, 1]: ca $ca p $pr -> $v", v >= minOf(ca, 1f) - 1e-6f && v <= 1f)
        }
        // A summoned entry: both tweens rise together (controlsAlpha and the progress follow the same curve): the seekbar is flat at 1
        // (a plain lerp(1, a, p) dipped to 0.75 at the middle).
        for (step in 0..20) {
            val s = step / 20f
            assertEquals("no dip at $s", 1f, seekAlpha(s, s), 1e-6f)
        }
        assertEquals("the plain lerp this replaced did dip", 0.75f, androidx.compose.ui.util.lerp(1f, 0.5f, 0.5f), 1e-6f)
        // Entering with the controls hidden (controlsAlpha 0): it fades with the progress, monotone; summon later brings it back to 1.
        var last = 1f
        for (step in 0..10) {
            val a = seekAlpha(0f, step / 10f)
            assertTrue(a <= last + 1e-6f)
            last = a
        }
        assertEquals(0f, last, 1e-6f)
    }

    @Test
    fun aFloorChangeWhileTheCogIsDisplayed_bumpsTheFloorStamp_notTheMetalStamp_andReportsNoEmblemMove() {
        val holder = LuminousMetalHolder(LuminousVariant.FILAMENT_COG, startedNow = false).also { it.density = 1f; it.marginPx = margin }
        assertEquals(0, holder.floorStamp)
        holder.onRootSize(1280f, 720f)
        val layout = holder.layoutStamp
        assertFalse("the Emblem is not displayed: no Emblem geometry moved", holder.onFloor(600f))
        assertEquals("the swap effect's 4th key moved", 1, holder.floorStamp)
        assertEquals("the cog is not re-rendered for a floor", layout, holder.layoutStamp)
        assertFalse(holder.onFloor(600f))
        assertEquals("an equal floor moves nothing", 1, holder.floorStamp)
        assertFalse(holder.onFloor(580f))
        assertEquals(2, holder.floorStamp)
        // With the Emblem displayed the floor stamp does not move.
        val emblem = LuminousMetalHolder(LuminousVariant.EMBLEM, startedNow = false).also { it.density = 1f; it.marginPx = margin }
        emblem.onRootSize(1280f, 720f)
        emblem.onFloor(600f)
        assertEquals(0, emblem.floorStamp)
    }

    // R72: `transportDropPx = if (landscapeShaped && !embedded) min(16 dp in px, navInsetPx) else 0`; `dropNow = round(drop * progress)`.
    private fun drop(canvasH: Float, contentW: Float, embedded: Boolean, navInset: Int, density: Float, progress: Float): Int {
        val px = if (isLandscapeShaped(canvasH, contentW) && !embedded) minOf((16f * density).roundToInt(), navInset) else 0
        return (px * progress).roundToInt()
    }

    @Test
    fun theLandscapeDrop_isZeroOffTheLandscapeCanvas_zeroAtRest_andCappedByTheNavInset() {
        assertFalse(isLandscapeShaped(700f, 412f))
        assertEquals("a portrait phone", 0, drop(700f, 412f, embedded = false, navInset = 63, density = 2.625f, progress = 1f))
        assertEquals("the embedded pane on a wide canvas", 0, drop(500f, 1100f, embedded = true, navInset = 63, density = 2.625f, progress = 1f))
        assertTrue(isLandscapeShaped(700f, 1280f))
        assertEquals("tablet landscape at progress 0 (seamless entry)", 0, drop(700f, 1280f, embedded = false, navInset = 63, density = 2f, progress = 0f))
        assertEquals("16 dp at density 2 under a 63 px inset", 32, drop(700f, 1280f, embedded = false, navInset = 63, density = 2f, progress = 1f))
        assertEquals("half way", 16, drop(700f, 1280f, embedded = false, navInset = 63, density = 2f, progress = 0.5f))
        assertEquals("a 20 px inset caps it", 20, drop(700f, 1280f, embedded = false, navInset = 20, density = 2f, progress = 1f))
        assertEquals("no inset, no room, no drop", 0, drop(700f, 1280f, embedded = false, navInset = 0, density = 2f, progress = 1f))
        for (step in 0..20) assertTrue(drop(700f, 1280f, embedded = false, navInset = 20, density = 2f, progress = step / 20f) <= 20)
    }
}
