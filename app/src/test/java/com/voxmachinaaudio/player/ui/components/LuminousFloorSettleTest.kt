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

import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.snapshots.Snapshot
import com.voxmachinaaudio.player.data.lyrics.MainSource
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Luminous Immersion, C4 -- the stage's floor effect, RUN in virtual time over the real holder and the real light.
 *
 * TA1: the effect body (restated from `LuminousStage.kt`, pinned to the source text below) applied to a floor that moves every
 *   frame (the Vigil row's fade moves the controls' top each frame) and then settles: the first measurement is applied at
 *   once; the moving figures apply nothing (`collectLatest` drops the superseded wait); the settled figure applies once, after
 *   [FLOOR_SETTLE_MS]; one new layout generation per real geometry move. A structural pin holds the effect to that text.
 * TA2 (user-observable): the Emblem is not re-rendered and the trails do not flash on every frame of an animating row.
 * TA3 (semantics): C4. NOT covered: Compose's own scheduling of the `LaunchedEffect`.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LuminousFloorSettleTest {

    private val settleMs = 250L

    private fun holder(): LuminousMetalHolder = LuminousMetalHolder(LuminousVariant.EMBLEM, startedNow = false).also {
        it.density = 1f
        it.marginPx = 20f
        it.onRootSize(1280f, 800f)
    }

    @Test
    fun aFloorMovingEveryFrame_thenSettling_yieldsOneGenerationBumpAfterTheFirstMeasurement() = runTest {
        val metal = holder()
        val light = LuminousLight()
        var generations = 0
        val job = launch {
            // The same body as the stage's effect.
            snapshotFlow { light.controlsRestTop - light.stageRootY }.collectLatest { floor ->
                if (!metal.floorPx.isInfinite()) delay(settleMs)
                if (metal.onFloor(floor)) generations++
            }
        }
        runCurrent()
        assertEquals("nothing is measured yet: the infinite floor is the plain layout", 0, generations)

        fun setFloor(v: Float) {
            light.controlsRestTop = v
            Snapshot.sendApplyNotifications()
            runCurrent()
        }
        setFloor(760f)
        assertEquals("the first measurement is applied at once", 1, generations)
        val stamp = metal.layoutStamp
        for (step in 0 until 12) {   // the row's fade: a new top every 16 ms
            setFloor(755f - step * 4f)
            advanceTimeBy(16)
            runCurrent()
        }
        assertEquals("no bump while the figure is moving", 1, generations)
        assertEquals("and no re-prerender", stamp, metal.layoutStamp)
        advanceTimeBy(settleMs + 1)
        runCurrent()
        assertEquals("the settled figure bumps once", 2, generations)
        advanceTimeBy(5 * settleMs)
        runCurrent()
        assertEquals("and nothing more", 2, generations)
        assertTrue("the Emblem now sits above the settled floor", metal.emblem.geometry.cy + EmblemGeometry.CLEAR_BELOW * metal.emblem.geometry.ro <= 711f)
        job.cancel()
    }

    // F3: the stage root's Y is observed in the same figure, so a root move (an inset, a rotation) takes the settled path with a floor move.
    @Test
    fun aStageRootMove_goesThroughTheSettledPath_aloneOrWithAFloorMove() = runTest {
        val metal = holder()
        val light = LuminousLight()
        var generations = 0
        val job = launch {
            snapshotFlow { light.controlsRestTop - light.stageRootY }.collectLatest { floor ->
                if (!metal.floorPx.isInfinite()) delay(settleMs)
                if (metal.onFloor(floor)) generations++
            }
        }
        runCurrent()
        fun apply() { Snapshot.sendApplyNotifications(); runCurrent() }
        // A lone first measurement (the root already at 20): applied at once.
        light.stageRootY = 20f
        light.controlsRestTop = 780f
        apply()
        assertEquals("the first measurement is immediate", 1, generations)
        assertEquals("the floor is the controls top in the stage pixels", 760f, metal.floorPx, 0f)
        // A root move and a floor move together, within the settle: nothing yet, then one bump.
        light.stageRootY = 40f
        apply()
        advanceTimeBy(100)
        light.controlsRestTop = 700f
        apply()
        advanceTimeBy(100)
        runCurrent()
        assertEquals("not applied while settling", 1, generations)
        advanceTimeBy(settleMs)
        runCurrent()
        assertEquals("one bump after the settle", 2, generations)
        assertEquals(660f, metal.floorPx, 0f)
        // A root move that nets to the same floor moves nothing.
        light.stageRootY = 50f
        light.controlsRestTop = 710f
        apply()
        advanceTimeBy(settleMs + 1)
        runCurrent()
        assertEquals("the same figure: no bump", 2, generations)
        job.cancel()
    }

    @Test
    fun theEffectInTheStage_isTheSettledSnapshotFlow_asTheTestRestatesIt() {
        val stage = MainSource.read("ui/components/LuminousStage.kt").replace("\r\n", "\n")
            .lines().filter { !it.trim().startsWith("//") && !it.trim().startsWith("*") && !it.trim().startsWith("/*") }.joinToString("\n")
        val effect = stage.substringAfter("LaunchedEffect(metal, light) {").substringBefore("val emblemArrival")
        val squashed = effect.replace(Regex("""\s+"""), " ").trim()
        assertEquals(
            "snapshotFlow { light.controlsRestTop - light.stageRootY }.collectLatest { floor -> if (!metal.floorPx.isInfinite()) delay(FLOOR_SETTLE_MS) if (metal.onFloor(floor)) light.layoutGeneration++ } }",
            squashed,
        )
        assertTrue("the settle is 250 ms", stage.contains("private const val FLOOR_SETTLE_MS = 250L"))
        assertEquals("the effect is the one reader of the rest top in the stage", 1, Regex("""light\.controlsRestTop""").findAll(stage).count())
        assertFalse("F3: the immediate rootYMoved re-fit is gone", stage.contains("rootYMoved") || stage.contains("onFloor(light.controlsRestTop"))
        assertTrue("the stage root is written as a snapshot value, which the flow observes", stage.contains("light.stageRootY = p.y"))
        val light = MainSource.read("ui/components/LuminousLight.kt").replace("\r\n", "\n")
        assertTrue("stageRootY is state-backed", light.contains("private val stageRootYState = mutableFloatStateOf(0f)") && light.contains("get() = stageRootYState.floatValue"))
    }
}
