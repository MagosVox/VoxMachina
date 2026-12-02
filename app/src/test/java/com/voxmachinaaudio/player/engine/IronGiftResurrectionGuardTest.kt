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

import com.voxmachinaaudio.player.engine.dsp.DspChainManagerShell
import com.voxmachinaaudio.player.engine.dsp.ConvolverIr
import com.voxmachinaaudio.player.engine.dsp.DspChainManager
import com.voxmachinaaudio.player.engine.dsp.IrResampleDispatcher
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * Iron Gift campaign — resurrection guard regression tests.
 *
 * ### What this file proves
 *
 * [PlaybackEngine.reresampleIrIfNeeded] contains a check-commit sequence
 * (the "resurrection guard") protected by [PlaybackEngine.convolverHotSwapLock].
 * The guard keys on the raw-sample identity of the wanted IR
 * (`loadedConvolverIr?.rawSamples !== ir.rawSamples`) against the [ir] parameter captured at call entry
 * (the re-fit of a file preserves its rawSamples, so a concurrent fit of the same file is not a replacement).
 * This file pins five contracts (A to E; Scenario E is the same-file case):
 *
 *   - **Scenario A**: if [PlaybackEngine.loadedConvolverIr] is nulled
 *     (simulating a concurrent [PlaybackEngine.clearConvolverIr]) before the
 *     guard runs, `reresampleIrIfNeeded` must return null — the stale resample
 *     result is discarded and the field is NOT resurrected.
 *
 *   - **Scenario B**: if [PlaybackEngine.loadedConvolverIr] is replaced with
 *     an IR with different rawSamples (simulating a concurrent
 *     [PlaybackEngine.loadConvolverIr] with a new IR) before the guard runs,
 *     `reresampleIrIfNeeded` must return null — the stale result is discarded
 *     and the new IR is not overwritten.
 *
 *   - **Scenario C (happy path)**: if [PlaybackEngine.loadedConvolverIr] is
 *     still the same object as [ir] when the guard runs, the commit proceeds,
 *     [PlaybackEngine.loadedConvolverIr] is updated to the resampled IR, and
 *     the resampled IR is returned.
 *
 *   - **Scenario D (null-sourceUri regression)**: two distinct synthetic IRs
 *     each with `sourceUri = null` must be distinguishable. The old
 *     `?.sourceUri != ir.sourceUri` guard evaluated `null != null = false` and
 *     would have resurrected the cleared IR. Raw-sample identity against the
 *     [ir] parameter closes this false-negative.
 *
 * ### Why raw-sample identity, not sourceUri equality
 *
 * String equality on [ConvolverIr.sourceUri] would false-negative for synthetic
 * IRs with `sourceUri = null` — two distinct IR objects both having `null`
 * sourceUri would pass the old equality check even if one had been cleared and
 * a new synthetic IR loaded. Raw-sample identity (`!==` on rawSamples) is unambiguous.
 *
 * ### Test architecture
 *
 * [PlaybackEngine.reresampleIrIfNeeded] is `private` and [IrResampleDispatcher]
 * is backed by a native JNI implementation. To test the guard without native
 * libraries or end-to-end infrastructure:
 *
 *  1. [Unsafe.allocateInstance] produces a bare engine with no constructor
 *     side-effects (same pattern as [EngineHotSwapFailSafeTest] and
 *     [Hc1LatchRegressionTest]).
 *  2. [convolverHotSwapLock] and [irResampleDispatcher] (both `val`, i.e.
 *     final JVM fields) are injected via [Unsafe.putObject] to bypass the
 *     final modifier.
 *  3. [loadedConvolverIr] (a `@Volatile var`, non-final) is injected via
 *     standard [Field.set].
 *  4. The fake [IrResampleDispatcher] returns a minimal fixed [FloatArray]
 *     without invoking any native code.
 *  5. The guard's pre-condition (field state at commit time) is arranged by
 *     setting [loadedConvolverIr] to the desired raced state BEFORE calling
 *     [reresampleIrIfNeeded] via reflection — since the test is single-threaded,
 *     the fake dispatcher's synchronous return means the guard block sees
 *     whatever the test has set the field to.
 *
 * ### Lock re-entrancy
 *
 * In scenarios where [reresampleIrIfNeeded] is called from a path that already
 * holds [convolverHotSwapLock] (the hot-swap path), the internal
 * `synchronized(convolverHotSwapLock)` is a re-entrant acquire. These tests
 * call the method without holding the lock (simulating the cold-build path),
 * which is the more critical concurrency path — the hot-swap path already held
 * the lock before entry. The guard logic is identical in both cases.
 *
 * Cross-reference:
 *   - campaign_iron_gift.md — Iron Gift campaign document
 *   - [PlaybackEngine.reresampleIrIfNeeded] — the guarded commit function
 *   - [PlaybackEngine.loadConvolverIr] — write site 1 (now locked)
 *   - [PlaybackEngine.clearConvolverIr] — write site 2 (now locked)
 */
class IronGiftResurrectionGuardTest {

    // ---- Reflection / Unsafe plumbing ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    // Gate 3 (Great Fragmentation): fields and method moved to DspChainManager.
    // Tests now target DspChainManager directly via allocateInstance.

    private val loadedConvolverIrField: Field by lazy {
        val f = DspChainManager::class.java.getDeclaredField("loadedConvolverIr")
        f.isAccessible = true
        f
    }

    private val convolverHotSwapLockField: Field by lazy {
        val f = DspChainManager::class.java.getDeclaredField("convolverHotSwapLock")
        f.isAccessible = true
        f
    }

    private val irResampleDispatcherField: Field by lazy {
        val f = DspChainManager::class.java.getDeclaredField("irResampleDispatcher")
        f.isAccessible = true
        f
    }

    private val reresampleIrIfNeededMethod: Method by lazy {
        val m = DspChainManager::class.java.getDeclaredMethod(
            "reresampleIrIfNeeded",
            ConvolverIr::class.java,
            Int::class.javaPrimitiveType,
        )
        m.isAccessible = true
        m
    }

    /** Allocates a bare [DspChainManager] with no constructor side-effects. */
    private fun allocateBareEngine(): DspChainManager =
        DspChainManagerShell.allocate()

    /**
     * Injects a live [Any] instance as the [convolverHotSwapLock] and a fake
     * [IrResampleDispatcher] that returns [fakeResampledOutput] synchronously.
     * Returns the injected lock object so the caller can pre-acquire it if needed.
     */
    private fun injectInfrastructure(
        manager: DspChainManager,
        fakeResampledOutput: FloatArray,
    ): Any {
        val lock = Any()
        val lockOffset = unsafe.objectFieldOffset(convolverHotSwapLockField)
        unsafe.putObject(manager, lockOffset, lock)

        val dispatcherOffset = unsafe.objectFieldOffset(irResampleDispatcherField)
        val fakeDispatcher = object : IrResampleDispatcher {
            override fun resample(
                samples: FloatArray,
                channels: Int,
                sourceRate: Int,
                targetRate: Int,
            ): FloatArray = fakeResampledOutput
        }
        unsafe.putObject(manager, dispatcherOffset, fakeDispatcher)

        // Rite of the Stated Room G1: the re-fit measures its peak gain through an injected measurer (no native library on the JVM).
        val measurerField = DspChainManager::class.java.getDeclaredField("irPeakGainMeasurer").also { it.isAccessible = true }
        unsafe.putObject(manager, unsafe.objectFieldOffset(measurerField), com.voxmachinaaudio.player.engine.dsp.FakeIrPeakGainMeasurer())

        return lock
    }

    /** Reads [DspChainManager.loadedConvolverIr] via reflection. */
    private fun getLoadedIr(manager: DspChainManager): ConvolverIr? =
        loadedConvolverIrField.get(manager) as? ConvolverIr

    /** Writes [DspChainManager.loadedConvolverIr] via reflection. */
    private fun setLoadedIr(manager: DspChainManager, ir: ConvolverIr?) {
        loadedConvolverIrField.set(manager, ir)
    }

    /**
     * Invokes [DspChainManager.reresampleIrIfNeeded] via reflection.
     * Returns null if the method returns null or throws an
     * [java.lang.reflect.InvocationTargetException] wrapping a Throwable.
     */
    private fun invokeReresample(
        manager: DspChainManager,
        ir: ConvolverIr,
        targetRateHz: Int,
    ): ConvolverIr? =
        reresampleIrIfNeededMethod.invoke(manager, ir, targetRateHz) as? ConvolverIr

    // ---- Fixture helpers ----

    /**
     * Minimal [ConvolverIr] with [finalRateHz] != [targetRateHz] so that
     * [PlaybackEngine.reresampleIrIfNeeded] does not short-circuit on the
     * early-return rate-equality check.
     */
    private fun makeIr(
        displayName: String,
        originalRateHz: Int = 44100,
        finalRateHz: Int = 44100,
        sourceUri: String? = "content://fake/$displayName",
    ): ConvolverIr {
        val samples = floatArrayOf(1f, 0f, 0f, 0f)
        return ConvolverIr(
            samples = samples,
            taps = 4,
            channels = 1,
            originalRateHz = originalRateHz,
            finalRateHz = finalRateHz,
            peakGainDb = 0f,
            displayName = displayName,
            sourceUri = sourceUri,
            rawSamples = samples.copyOf(),
            spectrumDb = null,
        )
    }

    /**
     * A fake resample output that satisfies [ConvolverIr]'s constructor
     * invariants: non-zero length, multiple of channels. Used for all three
     * scenarios — the exact values are irrelevant to the guard test.
     * 48 kHz target, mono (1 ch), 4-frame output: length = 4.
     */
    private val fakeResampledMono4Frames = floatArrayOf(0.5f, 0.4f, 0.3f, 0.1f)

    // ---- Tests ----

    /**
     * Scenario A — Resurrection guard: field cleared before guard runs.
     *
     * Arrange: IR-A is loaded. The test arranges the engine so that by the time
     * [PlaybackEngine.reresampleIrIfNeeded] reaches its guard block (after the
     * fake resample returns), [loadedConvolverIr] is null. This simulates a
     * concurrent [PlaybackEngine.clearConvolverIr] completing between resample
     * start and commit.
     *
     * Because the test is single-threaded, the "concurrency" is simulated by
     * pre-setting [loadedConvolverIr] = null before the call — the single-thread
     * fake resample returns synchronously, and the guard sees null, which is not
     * raw-sample-identical to ir-A. The null → return null branch fires.
     *
     * Assert: return value is null; [loadedConvolverIr] remains null (NOT
     * resurrected to the stale resampled IR).
     */
    @Test
    fun `resurrection guard returns null and does not resurrect IR when field was cleared`() {
        val manager = allocateBareEngine()
        injectInfrastructure(manager, fakeResampledMono4Frames)

        val irA = makeIr("ir-a", finalRateHz = 44100)

        // Simulate: field was set to irA initially, then cleared by a concurrent
        // clearConvolverIr() while the resample was "running". Since we are
        // single-threaded, pre-set the field to null so the guard sees null.
        setLoadedIr(manager, null)

        // Act: call reresampleIrIfNeeded with irA as the captured parameter,
        // targeting 48000 (differs from irA.finalRateHz=44100, so no early return).
        val result = invokeReresample(manager, irA, targetRateHz = 48000)

        // Assert: guard detects field rawSamples !== ir rawSamples; discards stale result.
        assertNull(
            "Scenario A: guard must return null when loadedConvolverIr was cleared " +
                "(no held IR, so no matching rawSamples). The stale resampled IR must not be written back " +
                "into loadedConvolverIr — that would resurrect a cleared IR.",
            result,
        )
        assertNull(
            "Scenario A: loadedConvolverIr must remain null after discard. " +
                "Writing newIr back would resurrect the cleared IR, violating the " +
                "invariant that clearConvolverIr() is the authoritative clear.",
            getLoadedIr(manager),
        )
    }

    /**
     * Scenario B — Resurrection guard: field replaced with a different IR before
     * guard runs.
     *
     * Arrange: IR-A is loaded and passed to [PlaybackEngine.reresampleIrIfNeeded].
     * Before the guard block executes, [loadedConvolverIr] is replaced with IR-B
     * (simulating a concurrent [PlaybackEngine.loadConvolverIr] with a new file).
     * The guard checks raw-sample identity — IR-B has distinct rawSamples from IR-A, so the guard fires.
     *
     * Assert: return value is null; [loadedConvolverIr] is still IR-B (the new
     * IR loaded by the concurrent caller) — not overwritten with a resampled IR-A.
     */
    @Test
    fun `resurrection guard returns null and does not overwrite newer IR when field was replaced`() {
        val manager = allocateBareEngine()
        injectInfrastructure(manager, fakeResampledMono4Frames)

        val irA = makeIr("ir-a", finalRateHz = 44100)
        val irB = makeIr("ir-b", finalRateHz = 44100)

        // Simulate: field was replaced by a concurrent loadConvolverIr(irB) while
        // the resample of irA was "running". Pre-set to irB so the guard sees irB.
        setLoadedIr(manager, irB)

        // Act: reresampleIrIfNeeded is called with irA (the original captured ref).
        val result = invokeReresample(manager, irA, targetRateHz = 48000)

        // Assert: guard detects irB.rawSamples !== irA.rawSamples; stale resampled-irA is discarded.
        assertNull(
            "Scenario B: guard must return null when loadedConvolverIr was replaced " +
                "with distinct rawSamples (irB.rawSamples !== irA.rawSamples). Overwriting irB with a " +
                "resampled-irA would clobber the user's concurrent IR load.",
            result,
        )
        assertSame(
            "Scenario B: loadedConvolverIr must still be irB after discard. " +
                "The guard must not touch the field on mismatch — the concurrent " +
                "loadConvolverIr(irB) is the authoritative write.",
            irB,
            getLoadedIr(manager),
        )
    }

    /**
     * Scenario C — Happy path: no concurrent modification, guard passes.
     *
     * Arrange: IR-A is loaded and [loadedConvolverIr] is still holding the same raw samples
     * at guard time. The guard check (`loadedConvolverIr?.rawSamples !== ir.rawSamples`) evaluates false
     * (they share the same raw samples), so the commit proceeds.
     *
     * Assert: return value is non-null (the resampled IR); [loadedConvolverIr]
     * is updated to the new resampled IR (not the original irA); the returned
     * IR has [ConvolverIr.finalRateHz] == targetRateHz.
     */
    @Test
    fun `resurrection guard allows commit and updates field on happy path`() {
        val manager = allocateBareEngine()
        injectInfrastructure(manager, fakeResampledMono4Frames)

        val irA = makeIr("ir-a", finalRateHz = 44100)

        // Arrange: field is set to irA — no concurrent replacement.
        setLoadedIr(manager, irA)

        // Act: reresampleIrIfNeeded with irA as both the field value and the
        // captured parameter. Guard condition: loadedConvolverIr.rawSamples === irA.rawSamples → pass.
        val result = invokeReresample(manager, irA, targetRateHz = 48000)

        // Assert: commit proceeds, resampled IR returned.
        assertNotNull(
            "Scenario C: guard must allow commit when loadedConvolverIr holds irA.rawSamples. " +
                "The happy path must return the resampled IR.",
            result,
        )
        assertEquals(
            "Scenario C: returned IR must have finalRateHz == targetRateHz (48000). " +
                "The reresample result must reflect the requested output rate.",
            48000,
            result!!.finalRateHz,
        )
        assertSame(
            "Scenario C: loadedConvolverIr must be updated to the resampled IR " +
                "after the commit. Subsequent sessions must see the refreshed IR " +
                "without re-parsing the WAV file (Iron Gift invariant).",
            result,
            getLoadedIr(manager),
        )
    }

    /**
     * Scenario E — the guard keys on the raw-sample identity of the wanted IR (Held Room cure).
     *
     * A concurrent fit of the SAME file (a second build launched by an off/on) legitimately replaces the held
     * [ConvolverIr] object with its fit, which SHARES the file's [ConvolverIr.rawSamples]. That is not a
     * replacement of the wanted room: the commit proceeds. Scenario B's irB (equal content, a distinct raw-sample
     * array: a RELOAD of the file) and Scenarios A and D remain discards, so a cleared or replaced IR is never
     * resurrected; content equality would also have passed B wrongly, so identity is pinned from both sides.
     *
     * Assert: result non-null at 48,000 Hz, sharing irA's raw samples; the field holds it.
     */
    @Test
    fun `resurrection guard allows commit when the held IR is another fit of the same file`() {
        val manager = allocateBareEngine()
        injectInfrastructure(manager, fakeResampledMono4Frames)

        val irA = makeIr("ir-a", finalRateHz = 44100)
        val otherFit = ConvolverIr(
            samples = floatArrayOf(0.9f, 0.8f, 0.7f, 0.6f), taps = 4, channels = 1,
            originalRateHz = 44100, finalRateHz = 48000, peakGainDb = 0f,
            displayName = "ir-a", sourceUri = irA.sourceUri, rawSamples = irA.rawSamples, spectrumDb = null,
        )
        setLoadedIr(manager, otherFit)

        val result = invokeReresample(manager, irA, targetRateHz = 48000)

        assertNotNull("Scenario E: the same file's raw identity is not a replacement; the commit proceeds", result)
        assertSame("Scenario E: the result shares the file's raw samples", irA.rawSamples, result!!.rawSamples)
        assertSame("Scenario E: the held IR is the committed fit", result, getLoadedIr(manager))
    }

    /**
     * Scenario D — Null-sourceUri synthetic IR: raw-sample identity guard does not
     * false-negative on null sourceUri.
     *
     * The prior string-equality guard (`loadedConvolverIr?.sourceUri != ir.sourceUri`)
     * would pass for two distinct IR objects that both have `sourceUri = null` — a
     * false-negative that could resurrect a cleared synthetic IR or overwrite a new
     * one. The raw-sample-identity guard (`!==` on rawSamples) closes this hole.
     *
     * Arrange: irSynth1 and irSynth2 both have `sourceUri = null`. The field is
     * set to irSynth2 (simulating a concurrent replace with another synthetic IR).
     * The method is called with irSynth1.
     *
     * Assert: guard detects irSynth2.rawSamples !== irSynth1.rawSamples and returns null — the stale
     * resampled-irSynth1 is not written back, even though both have null sourceUri.
     */
    @Test
    fun `resurrection guard uses raw-sample identity not sourceUri for null-sourceUri synthetic IRs`() {
        val manager = allocateBareEngine()
        injectInfrastructure(manager, fakeResampledMono4Frames)

        val irSynth1 = makeIr("synth-1", finalRateHz = 44100, sourceUri = null)
        val irSynth2 = makeIr("synth-2", finalRateHz = 44100, sourceUri = null)

        // Simulate: irSynth1 was captured at call entry, but field was replaced
        // with irSynth2 by a concurrent loadConvolverIr(irSynth2).
        setLoadedIr(manager, irSynth2)

        val result = invokeReresample(manager, irSynth1, targetRateHz = 48000)

        assertNull(
            "Scenario D: guard must return null when loadedConvolverIr is irSynth2 " +
                "and ir is irSynth1, even though both have sourceUri=null. " +
                "Raw-sample identity is the correct discriminant — string " +
                "equality on null would have returned null==null → true (false-negative).",
            result,
        )
        assertSame(
            "Scenario D: loadedConvolverIr must remain irSynth2 — not overwritten " +
                "with a resampled-irSynth1.",
            irSynth2,
            getLoadedIr(manager),
        )
    }
}
