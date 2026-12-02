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

package com.voxmachinaaudio.player.engine

import kotlinx.coroutines.flow.MutableStateFlow
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * I-V5-DIAGNOSTIC-COMPLETENESS path-level proof for the HVC SET_CUR ring buffer
 * in [PlaybackEngine] (Rite of the Ceded Gain §G3).
 *
 * Covers:
 * - [PlaybackEngine.appendHvcSetCurLog] appends a line to the ring buffer.
 * - Ring buffer is bounded at 128 (oldest-drop semantics): appending 130 entries
 *   leaves the buffer at exactly 128.
 * - [PlaybackEngine.hvcSetCurLogFlow] is observable: value reflects each append.
 * - Ring buffer retains the most-recent entries when at capacity (oldest are dropped).
 *
 * Pinning strategy: [PlaybackEngine] cannot be constructed in JVM tests (requires
 * Android `Context`). The test allocates a bare instance via [Unsafe.allocateInstance]
 * (skipping the constructor) and injects a live [MutableStateFlow] into the private
 * `_hvcSetCurLog` field via reflection. This is sufficient because [appendHvcSetCurLog]
 * and [hvcSetCurLogFlow] are pure operations over that single field — no other engine
 * state is touched.
 *
 * Law XIV — path-level proof (no Android framework required).
 */
class PlaybackEngineHvcRingBufferTest {

    // ---- Reflection plumbing ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private val hvcSetCurLogField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("_hvcSetCurLog")
        f.isAccessible = true
        f
    }

    /**
     * Allocate a bare [PlaybackEngine] instance (constructor skipped) and inject
     * a live [MutableStateFlow] so [appendHvcSetCurLog] and [hvcSetCurLogFlow] work.
     */
    private fun allocateBareEngine(): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        // Inject a live MutableStateFlow — the field initializer is skipped by allocateInstance.
        hvcSetCurLogField.set(engine, MutableStateFlow<List<String>>(emptyList()))
        return engine
    }

    // =========================================================================
    // appendHvcSetCurLog: basic append
    // =========================================================================

    @Test
    fun `appendHvcSetCurLog appends a single line to an empty ring buffer`() {
        val engine = allocateBareEngine()

        engine.appendHvcSetCurLog("line-one")

        val snapshot = engine.hvcSetCurLogFlow.value
        assertEquals("Ring buffer should contain exactly 1 entry", 1, snapshot.size)
        assertEquals("Ring buffer should contain the appended line", "line-one", snapshot[0])
    }

    @Test
    fun `appendHvcSetCurLog appends multiple lines in order`() {
        val engine = allocateBareEngine()

        engine.appendHvcSetCurLog("alpha")
        engine.appendHvcSetCurLog("beta")
        engine.appendHvcSetCurLog("gamma")

        val snapshot = engine.hvcSetCurLogFlow.value
        assertEquals("Ring buffer should have 3 entries", 3, snapshot.size)
        assertEquals("First entry", "alpha", snapshot[0])
        assertEquals("Second entry", "beta", snapshot[1])
        assertEquals("Third entry", "gamma", snapshot[2])
    }

    // =========================================================================
    // Ring buffer bounded at 128 (oldest-drop)
    // =========================================================================

    @Test
    fun `ring buffer is bounded at 128 — appending 130 entries leaves exactly 128`() {
        val engine = allocateBareEngine()

        repeat(130) { i -> engine.appendHvcSetCurLog("entry-$i") }

        val snapshot = engine.hvcSetCurLogFlow.value
        assertEquals(
            "Ring buffer must not exceed 128 entries after 130 appends",
            128,
            snapshot.size,
        )
    }

    @Test
    fun `ring buffer drops oldest entry when capacity is exceeded`() {
        val engine = allocateBareEngine()

        // Fill to exactly 128
        repeat(128) { i -> engine.appendHvcSetCurLog("entry-$i") }
        // Append one more — entry-0 must be evicted
        engine.appendHvcSetCurLog("entry-128")

        val snapshot = engine.hvcSetCurLogFlow.value
        assertEquals("Buffer size should remain 128", 128, snapshot.size)
        assertEquals("Oldest entry (entry-0) should be gone; first entry is now entry-1",
            "entry-1", snapshot[0])
        assertEquals("Newest entry is the just-appended line",
            "entry-128", snapshot[127])
    }

    @Test
    fun `ring buffer at capacity retains most-recent entries`() {
        val engine = allocateBareEngine()

        repeat(130) { i -> engine.appendHvcSetCurLog("line-$i") }

        val snapshot = engine.hvcSetCurLogFlow.value
        // After dropping entries 0 and 1 (two overflow cycles), lines 2..129 remain.
        assertEquals("First retained entry should be line-2", "line-2", snapshot[0])
        assertEquals("Last retained entry should be line-129", "line-129", snapshot[127])
    }

    // =========================================================================
    // hvcSetCurLogFlow observable
    // =========================================================================

    @Test
    fun `hvcSetCurLogFlow value reflects each append immediately`() {
        val engine = allocateBareEngine()

        assertTrue("Initial value should be empty", engine.hvcSetCurLogFlow.value.isEmpty())

        engine.appendHvcSetCurLog("first")
        assertEquals("After first append", 1, engine.hvcSetCurLogFlow.value.size)

        engine.appendHvcSetCurLog("second")
        assertEquals("After second append", 2, engine.hvcSetCurLogFlow.value.size)
    }
}
