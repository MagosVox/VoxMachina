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

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Quiet Supersede — Coda: The Fenced Adoption (Gate 1) — T3 REAL
 * unit test for F6, the launch-counted [DspChainManager.sessionAdopting] gate.
 *
 * ## Constructibility (Antecessor Leg 4, campaign doc §3 — TRUED against this
 * environment's actual behavior)
 *
 * The campaign doc's §3 Leg 4 claim that `DspChainManager` "IS constructible"
 * via its real constructor does not hold in this JVM test harness: the
 * constructor eagerly builds [IrResampleDispatcher] via `NativeIrResampleDispatcher()`
 * (`DspChainManager.kt` field initializer, line ~123), which loads the native
 * transport library (`UsbIsoJniBridge.ensureLoaded` → `System.loadLibrary`) —
 * unavailable on the host JVM (`UnsatisfiedLinkError: no voxmachina_secundus_transport
 * in java.library.path`), confirmed by running this file against the real
 * constructor before this fix. `EngineDiagnosticsPublisher` and
 * `unitTests.isReturnDefaultValues = true` are as the doc describes — the
 * blocker is solely the native-loading field initializer, unrelated to either.
 *
 * The fix mirrors [PlaybackEngineMaybeOverrideDsdSpecTest]'s established
 * pattern for this exact class: [Unsafe.allocateInstance] produces a bare
 * `DspChainManager` with NO field initializers run (so the native-loading
 * `irResampleDispatcher` field is simply never touched), then the three
 * fields [beginSessionAdoption]/[endSessionAdoption] actually read
 * (`adoptionLock`, `adoptionCount`, `_sessionAdopting`) are injected via
 * [Field.set]. This still calls the REAL compiled `beginSessionAdoption()` /
 * `endSessionAdoption()` bytecode — including the real `synchronized` block
 * and the real [MutableStateFlow] publish — under genuine multi-thread
 * contention in the interleaving test below. It is not a logic simulation
 * (that is [FencedAdoptionLogicSimulationTest]); it exercises the production
 * method bodies directly.
 *
 * ## Coverage
 *
 * | Test | What is verified |
 * |------|-------------------|
 * | begin/begin/end -> true | counted, not Boolean — two opens outlive one close |
 * | end (no begin) -> false, clamped, no negative count | defensive floor |
 * | end/end -> stays false after clamp | double-clear cannot go negative |
 * | begin/end/begin/end (successive) -> false at rest | idempotent across cycles |
 * | two-thread begin/end interleaving under a latch -> published value always == count > 0 | atomicity of count+publish |
 */
class DspChainManagerLaunchCountedAdoptionGateTest {

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private val privateSessionAdoptingField: Field by lazy {
        DspChainManager::class.java.getDeclaredField("_sessionAdopting").apply { isAccessible = true }
    }
    private val publicSessionAdoptingField: Field by lazy {
        DspChainManager::class.java.getDeclaredField("sessionAdopting").apply { isAccessible = true }
    }
    private val adoptionLockField: Field by lazy {
        DspChainManager::class.java.getDeclaredField("adoptionLock").apply { isAccessible = true }
    }

    /**
     * Allocate a bare [DspChainManager] (no constructor side effects — see the
     * class KDoc above for why the real constructor cannot be used) and inject
     * the three fields [DspChainManager.beginSessionAdoption] /
     * [DspChainManager.endSessionAdoption] read. `adoptionCount` (a private
     * `Int` var) needs no injection — [Unsafe.allocateInstance] zeroes it,
     * which is exactly the correct initial state.
     */
    private fun buildManager(): DspChainManager {
        val instance = DspChainManagerShell.allocate()
        val flow = MutableStateFlow(false)
        privateSessionAdoptingField.set(instance, flow)
        publicSessionAdoptingField.set(instance, flow.asStateFlow())
        adoptionLockField.set(instance, Any())
        DspChainManager::class.java.getDeclaredField("convolverHotSwapLock").apply { isAccessible = true }.let { f ->
            val u = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            u.putObject(instance, u.objectFieldOffset(f), Any())
        }
        // endSessionAdoption reads currentSession() (Rite of the Held Room: it reconciles only with a live session); none here.
        val noSession: () -> com.voxmachinaaudio.player.engine.session.PacedStreamingSession? = { null }
        DspChainManager::class.java.getDeclaredField("currentSession").apply { isAccessible = true }.let { f ->
            val u = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            u.putObject(instance, u.objectFieldOffset(f), noSession)
        }
        // ...and, after it, the state-changed callback (a no-op here: nothing observes it)
        val noop: () -> Unit = { }
        DspChainManager::class.java.getDeclaredField("onDspStateChanged").apply { isAccessible = true }.let { f ->
            val u = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").apply { isAccessible = true }.get(null) as sun.misc.Unsafe
            u.putObject(instance, u.objectFieldOffset(f), noop)
        }
        return instance
    }

    @Test
    fun `begin begin end publishes true — one outstanding launch keeps the gate raised`() {
        val mgr = buildManager()
        assertFalse("Gate must start false", mgr.sessionAdopting.value)

        mgr.beginSessionAdoption()
        mgr.beginSessionAdoption()
        assertTrue("Gate must be true with two launches outstanding", mgr.sessionAdopting.value)

        mgr.endSessionAdoption()
        assertTrue(
            "Gate must STAY true after only ONE of two launches clears — " +
                "this is the exact race the coda's launch-counting closes (a bare Boolean " +
                "would have cleared here, beneath the still-adopting second launch)",
            mgr.sessionAdopting.value,
        )

        mgr.endSessionAdoption()
        assertFalse("Gate must clear once BOTH launches have cleared", mgr.sessionAdopting.value)
    }

    @Test
    fun `end without a matching begin clamps at zero and publishes false`() {
        val mgr = buildManager()
        assertFalse(mgr.sessionAdopting.value)

        mgr.endSessionAdoption()
        assertFalse("A stray end() with no begin() must not raise the gate", mgr.sessionAdopting.value)

        // A subsequent legitimate begin/end cycle must still behave correctly —
        // the clamp must not have corrupted the count into a negative value that
        // a real begin() would need two ends to clear.
        mgr.beginSessionAdoption()
        assertTrue(mgr.sessionAdopting.value)
        mgr.endSessionAdoption()
        assertFalse("One begin must be cleared by exactly one end after the stray end() clamp", mgr.sessionAdopting.value)
    }

    @Test
    fun `end end after a single begin clamps and stays false — count never goes negative`() {
        val mgr = buildManager()
        mgr.beginSessionAdoption()
        mgr.endSessionAdoption()
        assertFalse(mgr.sessionAdopting.value)

        // Second end() with no matching begin — must clamp, not go negative.
        mgr.endSessionAdoption()
        assertFalse("A second end() must clamp at zero, not go negative", mgr.sessionAdopting.value)

        mgr.beginSessionAdoption()
        assertTrue("A fresh begin() after the clamp must still raise the gate", mgr.sessionAdopting.value)
    }

    @Test
    fun `successive begin end cycles leave the gate false at rest`() {
        val mgr = buildManager()
        repeat(5) {
            mgr.beginSessionAdoption()
            assertTrue(mgr.sessionAdopting.value)
            mgr.endSessionAdoption()
            assertFalse(mgr.sessionAdopting.value)
        }
    }

    @Test
    fun `two threads interleaving begin and end under a latch — published value always equals count greater than zero`() {
        val mgr = buildManager()
        val threadCount = 8
        val cyclesPerThread = 200
        val startLatch = CountDownLatch(1)
        val observedInconsistency = AtomicInteger(0)

        val threads = (1..threadCount).map {
            Thread {
                startLatch.await()
                repeat(cyclesPerThread) {
                    mgr.beginSessionAdoption()
                    // Immediately after a begin, the gate must be true (at least
                    // this thread's launch is outstanding) — count+publish atomicity
                    // means no reader can observe stale false while this thread's
                    // own increment is visible.
                    if (!mgr.sessionAdopting.value) observedInconsistency.incrementAndGet()
                    mgr.endSessionAdoption()
                }
            }
        }
        threads.forEach { it.start() }
        startLatch.countDown()
        threads.forEach { it.join(30_000) }

        assertEquals(
            "No thread must ever observe the gate false immediately after its OWN begin() " +
                "(count+publish are one critical section — an AtomicInteger-then-unlocked-publish " +
                "split would allow another thread's concurrent end() to publish false in the gap)",
            0,
            observedInconsistency.get(),
        )
        assertFalse("Gate must settle false once every thread has completed all its begin/end pairs", mgr.sessionAdopting.value)
    }

    @Test
    fun `sessionAdopting is a StateFlow whose value always equals adoptionCount greater than zero — no direct field peek needed`() {
        // Structural confidence check: the public surface type is unchanged by F6
        // (StateFlow<Boolean>), only the internal raise/clear mechanics moved from
        // a bare Boolean to a counted+locked pair.
        val mgr = buildManager()
        val flow = mgr.sessionAdopting
        assertFalse(flow.value)
        mgr.beginSessionAdoption()
        assertTrue(flow.value)
        mgr.endSessionAdoption()
        assertFalse(flow.value)
    }
}
