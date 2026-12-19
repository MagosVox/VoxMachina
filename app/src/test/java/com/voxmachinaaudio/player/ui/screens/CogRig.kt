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

package com.voxmachinaaudio.player.ui.screens

import android.view.View
import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.InternalComposeApi
import androidx.compose.runtime.MutableFloatState
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.LocalViewConfiguration
import androidx.compose.ui.platform.ViewConfiguration
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import org.robolectric.RuntimeEnvironment
import com.voxmachinaaudio.player.audio.diagnostics.TransitionActivityState
import com.voxmachinaaudio.player.ui.util.LocalNowPlayingBudget
import com.voxmachinaaudio.player.ui.util.NowPlayingTextHeights
import com.voxmachinaaudio.player.ui.util.LocalVoxDimensions
import com.voxmachinaaudio.player.ui.util.VoxDimensions
import com.voxmachinaaudio.player.ui.util.resolveNowPlayingBudget
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent

/**
 * Rite of the Luminous Immersion, G4a -- the characterization rig for the Now Playing player cog.
 *
 * THE ADAPTER. The cog's turning state lives in the kinematics holder `TurningKinematics` (ui/components), hosted by the
 * composable `rememberCogKinematics`, which `TransportControls` calls with its seven inputs. The rig runs that host
 * composable inside a real Recomposer/Composition (over a no-op applier, a frame clock the rig ticks, the coroutine test
 * scheduler for every `delay`) and reads the holder's own surface: [CogRig.start] composes `rememberCogKinematics` with
 * the [CogInputs] and [CogRig.locateState] reads angle, velocity, heat and the live sparks from the holder. There is no
 * reflection and no slot-table walk. That the call site passes the same seven inputs in order is pinned structurally by
 * `CogCallSitePinTest`. [CogInputs], [CogSample], and every scenario and golden in CogTrajectoryPinTest stay as they are.
 */
data class CogInputs(
    val playing: Boolean = true,
    val transition: TransitionActivityState = TransitionActivityState.INACTIVE,
    val scrubbing: Boolean = false,
    val scrubDirection: Float = 0f,
    val tapSeekDirection: Float = 0f,
    val tapSeekTrigger: Int = 0,
    val collapsed: Boolean = false,
)

/** One frame's reading. [tMs] is virtual time since the rig started; [sparks] is the live spark count. */
data class CogSample(val tMs: Long, val angle: Float, val velocity: Float, val sparks: Int, val heat: Float)

@OptIn(ExperimentalCoroutinesApi::class, InternalComposeApi::class)
class CogRig(private val scope: TestScope, initial: CogInputs) {

    private object NoApplier : AbstractApplier<Any?>(null) {
        override fun insertTopDown(index: Int, instance: Any?) {}
        override fun insertBottomUp(index: Int, instance: Any?) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun onClear() {}
    }

    var inputs by mutableStateOf(initial)
    private val clock = BroadcastFrameClock()
    private val recomposer = Recomposer(scope.coroutineContext)
    private val composition = Composition(NoApplier, recomposer)
    private var elapsedMs = 0L
    private lateinit var cog: com.voxmachinaaudio.player.ui.components.TurningKinematics
    private lateinit var angleState: MutableFloatState
    private lateinit var velocityState: MutableFloatState
    private lateinit var heatState: MutableFloatState
    private lateinit var sparkList: MutableList<*>

    fun start() {
        scope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }
        val view = View(RuntimeEnvironment.getApplication())
        val dims = VoxDimensions.Default
        val budget = resolveNowPlayingBudget(900f, 360f, dims, NowPlayingTextHeights(32f, 24f, 16f, 16f, 16f))
        val density = Density(2f)
        val viewConfig = object : ViewConfiguration {
            override val longPressTimeoutMillis = 500L
            override val doubleTapTimeoutMillis = 300L
            override val doubleTapMinTimeMillis = 40L
            override val touchSlop = 8f
            override val minimumTouchTargetSize = DpSize.Zero
        }
        composition.setContent {
            CompositionLocalProvider(
                LocalView provides view,
                LocalDensity provides density,
                LocalLayoutDirection provides LayoutDirection.Ltr,
                LocalViewConfiguration provides viewConfig,
                LocalVoxDimensions provides dims,
                LocalNowPlayingBudget provides budget,
            ) {
                val i = inputs
                cog = com.voxmachinaaudio.player.ui.components.rememberCogKinematics(
                    i.playing, i.transition, i.scrubbing, i.scrubDirection, i.tapSeekDirection, i.tapSeekTrigger, i.collapsed,
                )
            }
        }
        // Start-up: composition, then one frame so the first effects launch. Not counted as a sample tick.
        Snapshot.sendApplyNotifications()
        scope.testScheduler.runCurrent()
        clock.sendFrame(BASE_NANOS)
        scope.testScheduler.runCurrent()
        locateState()
    }

    /** ADAPTER: reads the cog's state from the kinematics holder's surface. */
    private fun locateState() {
        angleState = cog.angleState; velocityState = cog.velocityState; heatState = cog.heatState
        sparkList = cog.sparks.live
    }

    /** One 16 ms virtual frame: timers due fire, then the frame is delivered (recomposition, then frame callbacks). */
    fun tick(): CogSample {
        Snapshot.sendApplyNotifications()
        scope.testScheduler.runCurrent()
        scope.testScheduler.advanceTimeBy(16)
        scope.testScheduler.runCurrent()
        elapsedMs += 16
        clock.sendFrame(BASE_NANOS + elapsedMs * 1_000_000L)
        scope.testScheduler.runCurrent()
        Snapshot.sendApplyNotifications()
        scope.testScheduler.runCurrent()
        return sample()
    }

    fun sample() = CogSample(elapsedMs, angleState.floatValue, velocityState.floatValue, sparkList.size, heatState.floatValue)

    fun ticks(n: Int): List<CogSample> = List(n) { tick() }

    fun stop() {
        composition.dispose()
        recomposer.cancel()
    }

    private companion object {
        const val BASE_NANOS = 1_000_000_000L
    }
}
