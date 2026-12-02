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

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Luminous Immersion R44 / R46, RUN in a Compose host (Robolectric): the REAL [rememberLuminousMetalHolder]
 * with the REAL renderers (Robolectric supplies the Bitmaps), no stage, no screen. What is driven: the holder alone, as
 * Now Playing holds it while LUMINOUS is off.
 *
 * TA1: entering a size warms the displayed renderer's metal with no stage composed (R44); ON_STOP clears it and nothing
 *   rebuilds it while stopped, ON_START rebuilds it (R27); a height-only root-size change re-keys nothing, a width change
 *   does (the defect cure); leaving composition releases both renderers; a variant pick pre-warms the incoming renderer,
 *   lands it through `landing` in the step that flips the display, and only then releases the outgoing metal (R13).
 * TA1 (R46, driven deterministically): the process-wide `RenderGate` is held by the test, so the displayed render is
 *   IN FLIGHT (the effect has begun and read its epoch, the render is queued behind the gate) while the test ends the
 *   renderer's life (a release, or ON_STOP). The released render is dropped, and NO second render follows: the metal
 *   stays absent. The control runs the same sequence without the release and the metal lands.
 * NOT covered, and why: the POSITIVE retry (a failed render with an unmoved epoch is re-issued once). The only failures
 *   the real renderer produces with its epoch unmoved are an `OutOfMemoryError` in the render, which a JVM test cannot
 *   cause on demand, and the renderer's own geometry-not-laid-out refusal, which the holder cannot reach (`onRootSize`
 *   lays out before it stamps). The decision is one inline condition; it is pinned in source (`LuminousRenderLifecycleProofTest`
 *   `theStageUsesTheContract_asRuled`: guard, epoch read, exactly two `prerender()` calls, no loop) and the structural
 *   half is below.
 * TA2 (user-observable): LUMINOUS finds its rings ready, and an app that goes to the background holds no 18 MB of metal.
 * TA3 (semantics): R44, R46, R27, R13.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LuminousMetalHolderComposeTest {

    @get:Rule
    val rule = createComposeRule()

    private class Owner : LifecycleOwner {
        val registry = LifecycleRegistry(this)
        override val lifecycle: Lifecycle get() = registry
    }

    private val owner = Owner().also { it.registry.currentState = Lifecycle.State.RESUMED }
    private val show = mutableStateOf(true)
    private val variant = mutableStateOf(LuminousVariant.EMBLEM)
    private lateinit var holder: LuminousMetalHolder

    /** The process-wide render gate (a private top-level `Mutex` of LuminousStage.kt), the same object the renders queue on. */
    private val gate: Mutex = Class.forName("com.voxmachinaaudio.player.ui.components.LuminousStageKt")
        .getDeclaredField("RenderGate").also { it.isAccessible = true }.get(null) as Mutex

    private fun launch() {
        rule.setContent {
            CompositionLocalProvider(LocalLifecycleOwner provides owner) {
                if (show.value) holder = rememberLuminousMetalHolder(variant.value)
            }
        }
        rule.waitForIdle()
    }

    private fun size(w: Float = W, h: Float = H) {
        rule.runOnUiThread { holder.onRootSize(w, h) }
        rule.waitForIdle()
    }

    private fun awaitMetal(r: StageRenderer) = rule.waitUntil(timeoutMillis = 20_000) { r.hasMetal }

    /** Let anything still queued (a render, a retry) finish; the renders are milliseconds, so this is generous. */
    private fun settle() = repeat(10) { Thread.sleep(50); rule.waitForIdle() }

    @Test
    fun theMetalIsWarmedOnSizing_withNoStageComposed_andOnlyForTheDisplayedRenderer() {
        launch()
        assertFalse("nothing before a size", holder.emblem.hasMetal)
        size()
        awaitMetal(holder.emblem)
        assertFalse("the cog is not displayed, so not rendered", holder.cog.hasMetal)
        assertEquals(LuminousVariant.EMBLEM, holder.displayed)
        assertEquals("nothing has been released", 0, holder.emblem.epoch)
    }

    @Test
    fun onStopClearsTheMetal_nothingRebuildsItWhileStopped_onStartRebuildsIt() {
        launch()
        size()
        awaitMetal(holder.emblem)
        val epoch = holder.emblem.epoch

        owner.registry.currentState = Lifecycle.State.CREATED   // ON_PAUSE, ON_STOP
        rule.waitForIdle()
        assertFalse("started cleared", holder.started)
        assertFalse("hasMetal cleared by the release", holder.emblem.hasMetal)
        assertEquals("the release superseded any render in flight", epoch + 1, holder.emblem.epoch)
        size(W, H + 100f)   // a resize while stopped: re-keys the effects, but nothing is built
        settle()
        assertFalse("nothing is built while backgrounded", holder.emblem.hasMetal)

        owner.registry.currentState = Lifecycle.State.RESUMED   // ON_START, ON_RESUME
        rule.waitForIdle()
        assertTrue(holder.started)
        awaitMetal(holder.emblem)
    }

    @Test
    fun aHeightOnlyRootSizeChangeRekeysNothing_aWidthChangeDoes() {
        launch()
        size(300f, 600f)
        awaitMetal(holder.emblem)
        val stamp = holder.layoutStamp
        size(300f, 700f)   // the Emblem's radius is the width's fit here: the metal's inputs are unchanged
        assertEquals("a height-only change does not re-key the render effects", stamp, holder.layoutStamp)
        size(420f, 700f)
        assertEquals("a width change moves the radius: it does", stamp + 1, holder.layoutStamp)
        assertEquals(floatArrayOf(420f, 700f).toList(), holder.size.toList())
    }

    @Test
    fun leavingCompositionReleasesBothRenderers() {
        launch()
        size()
        awaitMetal(holder.emblem)
        val h = holder
        val epoch = h.emblem.epoch
        show.value = false
        rule.waitForIdle()
        assertFalse("released when the screen leaves composition", h.emblem.hasMetal)
        assertFalse(h.cog.hasMetal)
        assertEquals(epoch + 1, h.emblem.epoch)
    }

    @Test
    fun aPick_prewarmsTheIncomingRenderer_landsItInTheFlipStep_thenReleasesTheOutgoing() {
        launch()
        val landed = ArrayList<LuminousVariant>()
        holder.landing = { _, v -> landed += v; assertTrue("the incoming metal has landed before the display flips", holder.rendererOf(v).hasMetal) }
        size()
        awaitMetal(holder.emblem)
        variant.value = LuminousVariant.FILAMENT_COG
        rule.waitForIdle()
        rule.waitUntil(timeoutMillis = 20_000) { holder.displayed == LuminousVariant.FILAMENT_COG }
        assertEquals(listOf(LuminousVariant.FILAMENT_COG), landed)
        assertTrue(holder.cog.hasMetal)
        assertFalse("the outgoing metal is released after the flip", holder.emblem.hasMetal)
    }

    @Test
    fun r46_control_aRenderQueuedBehindTheGateLands_whenTheGateOpens() {
        launch()
        runBlocking { gate.lock() }
        try {
            size()
            settle()
            assertFalse("queued behind the gate", holder.emblem.hasMetal)
        } finally {
            gate.unlock()
        }
        awaitMetal(holder.emblem)
    }

    @Test
    fun r46_aRenderReleasedInFlight_isDropped_andNoRetryFollows() {
        launch()
        runBlocking { gate.lock() }
        try {
            size()                         // the effect has begun: its epoch is read, the render waits on the gate
            settle()
            assertFalse(holder.emblem.hasMetal)
            rule.runOnUiThread { holder.emblem.release() }   // the renderer's life ends: epoch moves
        } finally {
            gate.unlock()
        }
        settle()                           // the dropped render ends; a (wrong) retry would render again, in milliseconds
        assertFalse("a released renderer is never retried: its metal stays absent", holder.emblem.hasMetal)
    }

    @Test
    fun r46_aRenderStoppedInFlight_isDropped_andNoRetryFollowsWhileBackgrounded() {
        launch()
        runBlocking { gate.lock() }
        try {
            size()
            settle()
            owner.registry.currentState = Lifecycle.State.CREATED   // ON_STOP: started false, both renderers released
            rule.waitForIdle()
        } finally {
            gate.unlock()
        }
        settle()
        assertFalse("not started: no retry, no render", holder.emblem.hasMetal)
        assertFalse(holder.started)
    }

    // F6 (negative half): a pick whose incoming render is dropped because its renderer was released in flight (its epoch moved)
    // is not re-issued, is not displayed, and the Emblem stays on show. The positive retry (an out-of-memory) cannot be forced on the
    // JVM; it is pinned in the structural test below.
    @Test
    fun f6_aSwapRenderReleasedInFlight_isNotRetried_andTheDisplayedRendererStays() {
        launch()
        size()
        awaitMetal(holder.emblem)
        runBlocking { gate.lock() }
        try {
            variant.value = LuminousVariant.FILAMENT_COG
            rule.waitForIdle()
            settle()   // the incoming cog's render has begun and waits on the gate
            assertFalse(holder.cog.hasMetal)
            rule.runOnUiThread { holder.cog.release() }   // its epoch moves
        } finally {
            gate.unlock()
        }
        settle()
        assertFalse("not retried: no metal", holder.cog.hasMetal)
        assertEquals("never displayed", LuminousVariant.EMBLEM, holder.displayed)
        assertTrue("and the displayed Emblem still holds its metal", holder.emblem.hasMetal)
    }

    // P2-5: with the cog displayed, a floor change re-keys the pending swap (the 4th key), so the incoming Emblem is laid out at the NEW floor.
    @Test
    fun p25_aFloorChangeWhileTheCogIsDisplayed_refitsThePendingIncomingEmblem() {
        variant.value = LuminousVariant.FILAMENT_COG
        launch()
        size()
        awaitMetal(holder.cog)
        assertEquals(LuminousVariant.FILAMENT_COG, holder.displayed)
        val stamp = holder.floorStamp
        runBlocking { gate.lock() }
        try {
            variant.value = LuminousVariant.EMBLEM
            rule.waitForIdle()
            settle()   // the Emblem is laid out under the unbound floor, its render waits on the gate
            rule.runOnUiThread { holder.onFloor(400f) }
            rule.waitForIdle()
            settle()
            assertEquals("the floor stamp moved", stamp + 1, holder.floorStamp)
        } finally {
            gate.unlock()
        }
        awaitMetal(holder.emblem)
        rule.waitUntil(timeoutMillis = 20_000) { holder.displayed == LuminousVariant.EMBLEM }
        val g = holder.emblem.geometry
        assertTrue("the incoming Emblem was fitted to the new floor: waterline + gap above 400 (cy ${g.cy}, ro ${g.ro})",
            g.cy + EmblemGeometry.CLEAR_BELOW * g.ro <= 400f + 1e-2f)
    }

    /**
     * The structural half of what a JVM test cannot run (the positive R46 retry, and the screen's composition): the swap's
     * incoming renderer is rendered once and never re-issued; the STAGE owns the holder (R68 C1: it is remembered inside
     * `LuminousStage`, which takes `variant`, and released with it when the stage leaves composition); and the screen neither
     * creates nor passes one.
     */
    @Test
    fun structural_theSwapIsNeverRetried_theStageOwnsTheHolder_theScreenNeverTouchesIt() {
        fun String.lf() = replace("\r\n", "\n")
        val stage = com.voxmachinaaudio.player.data.lyrics.MainSource.read("ui/components/LuminousStage.kt").lf()
        val swap = stage.substringAfter("LaunchedEffect(variant, holder.layoutStamp, holder.startCount, holder.floorStamp) {").substringBefore("LaunchedEffect(holder.layoutStamp, holder.startCount) {")
        assertEquals("the swap's incoming render is issued twice at most: once, and F6's single retry", 2, Regex("""incoming\.prerender\(\)""").findAll(swap).count())
        assertTrue("the retry is guarded by started and an unmoved epoch", swap.replace(Regex("""\s+"""), " ").contains("if (incoming.prerender() || (holder.started && incoming.epoch == began && incoming.prerender())) {"))
        val luminousStage = stage.substringAfter("internal fun LuminousStage(")
        assertEquals("the stage remembers its own holder, once, from its variant", 1, Regex("""val metal = rememberLuminousMetalHolder\(variant\)""").findAll(luminousStage).count())
        assertEquals("the one definition and the one call", 2, Regex("""rememberLuminousMetalHolder\(""").findAll(stage).count())
        assertTrue("the holder is released when the stage leaves composition", stage.replace(Regex("""\s+"""), " ").contains("DisposableEffect(holder) { onDispose { holder.release() } }"))
        val screen = com.voxmachinaaudio.player.data.lyrics.MainSource.read("ui/screens/NowPlayingScreen.kt").lf()
        assertFalse("the screen creates no holder", screen.contains("rememberLuminousMetalHolder"))
        assertFalse("the screen passes no holder", screen.contains("metal = luminousMetal") || screen.contains("luminousMetal"))
        assertEquals("the screen passes the variant to the one stage call", 1, Regex("""variant = luminousVariant,""").findAll(screen).count())
    }

    private companion object {
        const val W = 300f
        const val H = 600f
    }
}
