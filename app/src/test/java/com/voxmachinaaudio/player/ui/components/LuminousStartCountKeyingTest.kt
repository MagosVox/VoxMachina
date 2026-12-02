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

import androidx.compose.runtime.AbstractApplier
import androidx.compose.runtime.BroadcastFrameClock
import androidx.compose.runtime.Composition
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Recomposer
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Rite of the Luminous Immersion, G5 round-2 cure -- the ON_START re-render's KEY, RUN on the Compose runtime.
 *
 * What can and cannot be run. `LuminousStage` needs a Compose UI host (layout, a lifecycle owner, a frame loop, a canvas),
 * which this JVM source set does not have, and a rig that stands one up would be slow and would test the host. So the
 * stage itself is NOT driven here. What is run is the MECHANISM the cure rests on, in the same bare-runtime harness as
 * `LuminousControlsStateTest` (a real `Recomposer` and `Composition`, virtual time, no layout): an ON_STOP followed at once
 * by an ON_START, with NO recomposition between them, leaves a Boolean `started` unchanged to Compose, so an effect keyed on
 * it does NOT relaunch; an effect keyed on an Int counter bumped at every start DOES. The effects are written exactly as
 * the stage's are (`LaunchedEffect(layoutStamp, startCount) { if (started) ... }`), over the same observer shape. That the
 * stage uses the counter, in both render effects, and bumps it in ON_START, is pinned in
 * `LuminousRenderLifecycleProofTest.theStageUsesTheContract_asRuled`.
 *
 * TA1: after a first launch (1), one stop and one start with no frame between: the counter-keyed effect has launched a
 *   second time (2) and saw `started == true`; the Boolean-keyed control has not (1). A stop that is seen (a frame between
 *   stop and start) relaunches both, and while stopped the guarded body does not run.
 * TA2: a return from the background always re-renders the metal, however fast the stop and start.
 * TA3: the ON_START cure (Logis, Scrutator). NOT covered: the stage's real effects and the lifecycle owner's dispatch.
 */
@OptIn(ExperimentalCoroutinesApi::class)
class LuminousStartCountKeyingTest {

    private object NoApplier : AbstractApplier<Unit>(Unit) {
        override fun insertTopDown(index: Int, instance: Unit) {}
        override fun insertBottomUp(index: Int, instance: Unit) {}
        override fun remove(index: Int, count: Int) {}
        override fun move(from: Int, to: Int, count: Int) {}
        override fun onClear() {}
    }

    private class Stage(private val scope: TestScope) {
        var started by mutableStateOf(true)
        var startCount by mutableIntStateOf(0)
        var layoutStamp by mutableIntStateOf(1)

        var counterKeyedRuns = 0
        var counterKeyedRendered = 0
        var booleanKeyedRuns = 0

        // The stage's observer, as written there.
        fun onStop() { started = false }
        fun onStart() { val wasStarted = started; started = true; if (!wasStarted) startCount++ }   // F5, as the stage writes it

        private val clock = BroadcastFrameClock()
        private val recomposer = Recomposer(scope.coroutineContext)
        private val composition = Composition(NoApplier, recomposer)
        private var frame = 0L

        fun start() {
            scope.launch(clock) { recomposer.runRecomposeAndApplyChanges() }
            composition.setContent {
                // The stage's displayed-renderer effect.
                LaunchedEffect(layoutStamp, startCount) {
                    counterKeyedRuns++
                    if (started) counterKeyedRendered++
                }
                // The Boolean-keyed control: what the stage did before the cure.
                LaunchedEffect(layoutStamp, started) { booleanKeyedRuns++ }
            }
            pump()
        }

        fun pump() {
            repeat(2) {
                Snapshot.sendApplyNotifications()
                scope.testScheduler.runCurrent()
                clock.sendFrame(++frame)
                scope.testScheduler.runCurrent()
            }
        }

        fun stop() {
            composition.dispose()
            recomposer.cancel()
        }
    }

    private fun stage(body: Stage.() -> Unit) = runTest {
        val s = Stage(this)
        try {
            s.start()
            s.body()
        } finally {
            s.stop()
        }
    }

    @Test
    fun aStopAndStartInOnePass_relaunchesTheCounterKeyedEffect_notTheBooleanOne() = stage {
        assertEquals(1, counterKeyedRuns)
        assertEquals(1, booleanKeyedRuns)

        // ON_STOP then ON_START, no recomposition between them: `started` is true before and after.
        onStop()
        onStart()
        pump()

        assertEquals("the counter-keyed effect relaunched", 2, counterKeyedRuns)
        assertEquals("and saw the stage started, so it rendered", 2, counterKeyedRendered)
        assertEquals("the Boolean-keyed effect did NOT (the miss the cure closes)", 1, booleanKeyedRuns)
    }

    // F5: `addObserver` replays ON_START to an observer added while the lifecycle is already started; the holder is then already
    // started, and counting the replay would key the render effects a second time.
    @Test
    fun aReplayedOnStart_doesNotIncrementTheCounter_aStartAfterAStopDoes() = stage {
        onStart()   // the replay: already started
        pump()
        assertEquals("no new key", 0, startCount)
        assertEquals("the effect did not relaunch", 1, counterKeyedRuns)
        onStart()
        pump()
        assertEquals(0, startCount)
        onStop()
        onStart()   // a real start after a stop
        pump()
        assertEquals(1, startCount)
        assertEquals("only the real start relaunched it", 2, counterKeyedRuns)
    }

    @Test
    fun aSeenStop_relaunchesBoth_andTheGuardedBodyDoesNotRunWhileStopped() = stage {
        onStop()
        pump()
        assertEquals("a stop alone does not relaunch the counter-keyed effect (its key is unchanged)", 1, counterKeyedRuns)
        assertEquals("the Boolean-keyed one relaunches on the stop", 2, booleanKeyedRuns)

        onStart()
        pump()
        assertEquals("the start relaunches the counter-keyed effect", 2, counterKeyedRuns)
        assertEquals("and it rendered", 2, counterKeyedRendered)

        // A resize while stopped relaunches the effect, but the guard keeps the body from rendering.
        onStop()
        pump()
        layoutStamp++
        pump()
        assertEquals("relaunched by the size", 3, counterKeyedRuns)
        assertEquals("but nothing rendered while stopped", 2, counterKeyedRendered)
    }
}
