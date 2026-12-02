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

import com.voxmachinaaudio.player.audio.diagnostics.EngineDiagnosticsPublisher
import com.voxmachinaaudio.player.common.FidelityPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import java.lang.reflect.Modifier

/**
 * Rite of the Stated Room G4 (section 18.3 fold 5): the shell fabric guard. A bare [DspChainManager] shell must not meet a Kotlin setter that
 * republishes through an uninjected field. This test reads the REAL manager (constructed with fakes, as TemperedG2bRoutesTest does) and
 * compares: every non-static, non-primitive, non-constructor field that a real manager initialises non-null must be either injected by
 * [DspChainManagerShell] or declared in [LEFT_TO_EACH_TEST] (fields no shared setter reads, which a test sets when its path needs them). A new
 * such field fails here until someone decides which.
 */
class DspChainManagerShellGuardTest {

    private val constructorFields = setOf(
        "scope", "onDspStateChanged", "onStructuralConfigStale", "currentSession", "currentFidelityPolicy",
        "currentChannelCount", "diagnosticsPublisher", "irResampleDispatcher", "irPeakGainMeasurer",
    )

    /** Initialised reference fields that no setter of the shared inputs reads; each test injects them as its own path needs. */
    private val LEFT_TO_EACH_TEST = setOf(
        "convolverHotSwapLock", "crossfeedHotSwapLock", "eqHotSwapLock", "eqDebounceLock", "auditoryCompHotSwapLock", "adoptionLock",
        "eqConfigGeneration", "convGeneration", "_sessionAdopting", "sessionAdopting",
    )

    private fun realManager(scope: CoroutineScope): DspChainManager {
        val fake = object : IrResampleDispatcher {
            override fun resample(samples: FloatArray, channels: Int, sourceRate: Int, targetRate: Int): FloatArray = samples
        }
        return DspChainManager(scope, {}, {}, { null }, { FidelityPolicy.WIDE }, { 2 }, EngineDiagnosticsPublisher(), fake, FakeIrPeakGainMeasurer())
    }

    // TA1: Builds a real DspChainManager and lists every declared field that is non-static, non-primitive, not a constructor parameter, and non-null in the real instance (the initialised backing fields). Asserts that set equals
    //   DspChainManagerShell.INJECTED + LEFT_TO_EACH_TEST exactly, so (a) a new initialised field fails until it is injected or declared, and (b) a stale name (a renamed or deleted field) in either list fails too.
    // TA2: (developer-facing) a new backing field cannot reach a shell as a silent null.
    // TA3: fold 5 (the guard), Logis P1-2.
    @Test
    fun `every initialised reference field is injected by the shell helper or declared left to each test`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        try {
            val real = realManager(scope)
            val initialised = DspChainManager::class.java.declaredFields
                .filter { !Modifier.isStatic(it.modifiers) && !it.isSynthetic && !it.type.isPrimitive && it.name !in constructorFields }
                .filter { it.also { f -> f.isAccessible = true }.get(real) != null }
                .map { it.name }
                .toSet()
            val declared = DspChainManagerShell.INJECTED + LEFT_TO_EACH_TEST
            assertEquals(
                "DspChainManager's initialised reference fields changed. New: ${initialised - declared}; stale: ${declared - initialised}. " +
                    "Inject a new field in DspChainManagerShell (if a shared setter or republish reads it) or add it to LEFT_TO_EACH_TEST.",
                declared, initialised,
            )
        } finally {
            scope.cancel()
        }
    }

    // TA1: A shell from DspChainManagerShell.allocate() carries a non-null flow, read-only view and lock, with the view the backing flow's own (a write through the setter reads back through roomIrFlow), and a write of each input
    //   through its Kotlin setter does not throw. Asserts: an IR set on loadedConvolverIr reads from roomIrFlow; nulling both inputs reads null.
    // TA2: (developer-facing) the helper's injection is whole, not merely listed.
    // TA3: fold 5.
    @Test
    fun `a helper shell survives both setters and its view follows its backing flow`() {
        val m = DspChainManagerShell.allocate()
        // The test seam writes under convolverHotSwapLock, which the helper leaves to each test (LEFT_TO_EACH_TEST).
        DspChainManager::class.java.getDeclaredField("convolverHotSwapLock").also { it.isAccessible = true }.let { f ->
            val unsafe = sun.misc.Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as sun.misc.Unsafe
            unsafe.putObject(m, unsafe.objectFieldOffset(f), Any())
        }
        for (name in DspChainManagerShell.INJECTED) {
            val f = DspChainManager::class.java.getDeclaredField(name).also { it.isAccessible = true }
            assertNotNull("$name injected", f.get(m))
        }
        val ir = ConvolverIr(FloatArray(64) { 0.1f }, 64, 1, 48_000, 48_000, 0f, "x", null, FloatArray(64) { 0.1f })
        m.setRoomIntentForTest(null, ir)
        assertSame(ir, m.roomIrFlow.value)
        m.setRoomIntentForTest(null, null)
        m.activeConvolverProcessor = null
        assertNull(m.roomIrFlow.value)
    }
}
