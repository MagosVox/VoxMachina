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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.device.DsdTransportOverride
import com.voxmachinaaudio.player.audio.diagnostics.ChannelBalanceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.ClassificationInputSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.ConvolverDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DspStage
import com.voxmachinaaudio.player.audio.diagnostics.DvcDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.DynamicTruthSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.EqDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.IronFurnaceDynamicState
import com.voxmachinaaudio.player.audio.diagnostics.StructuralTruth
import com.voxmachinaaudio.player.audio.source.PipelineDomain
import com.voxmachinaaudio.player.audio.transform.ResamplerFilterMode
import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Constitutional Amendment Phase II Gate II.2 SUPPLEMENTAL — per-primitive
 * contract verification for the [PlaybackEngine.structuralDvcEnabled] accessor
 * introduced by the Gate II.2 captured-DSP-field purge.
 *
 * The Gate II.2 commit deleted the `sessionDigitalVolumeEnabled` captured
 * field and rewired four DVC consumer sites to read through the new accessor:
 *   - [com.voxmachinaaudio.player.service.PlaybackService] line 3629
 *     (VolumeProvider gate)
 *   - [com.voxmachinaaudio.player.service.PlaybackService] line 2677
 *     (audio focus / ducking)
 *   - [PlaybackEngine] line 3240 (computeLinearGain — fourth consumer)
 *   - [PlaybackEngine] internal DSD cold-start fallback guard (reads
 *     `ctx.digitalVolumeEnabled` directly per Lexicanium ruling, not the
 *     accessor — see Test E)
 *
 * The accessor delegates to the sacred source:
 * ```
 * val structuralDvcEnabled: Boolean
 *     get() = activeClassificationInput?.structural?.dvcEnabled ?: false
 * ```
 *
 * Pinning strategy: PlaybackEngine cannot be constructed in JVM tests
 * (constructor requires Android `Context`). The test allocates an instance
 * via [Unsafe.allocateInstance] — skipping the constructor entirely — then
 * uses reflection to set the private `activeClassificationInput` field that
 * the accessor reads. This is sufficient because the accessor is a
 * pure projection over exactly one private field; no other engine state is
 * touched. The tests therefore exercise the actual production accessor on
 * the actual production class, not a fake or extracted helper.
 *
 * ### What these tests do NOT prove
 *
 * These are per-primitive contract tests for the accessor itself. The
 * following end-to-end consumer sites are NOT covered here and require a
 * full engine harness (Robolectric or similar) to test end-to-end:
 *
 *   1. [com.voxmachinaaudio.player.service.PlaybackService] line ~3629
 *      (VolumeProvider gate — accessor used to gate DVC into the volume provider)
 *   2. [com.voxmachinaaudio.player.service.PlaybackService] line ~2677
 *      (audio focus / ducking — accessor gates the ducking gain path)
 *   3. [PlaybackEngine.computeLinearGain] (native gain computation — accessor
 *      gates whether the DVC gain or unity gain is applied)
 *   4. The DSD cold-start fallback guard inside [PlaybackEngine] which reads
 *      `ctx.digitalVolumeEnabled` directly rather than through this accessor
 *      (Lexicanium ruling: cold-start guard intentionally reads the captured
 *      snapshot value, not the live accessor — see Test E)
 *
 * The four reachable session shapes pinned here are:
 *   - Test A: initial session built with DVC enabled
 *   - Test B: initial session built with DVC disabled
 *   - Test C: re-build after a DVC toggle (snapshot replacement)
 *   - Test D: null `activeClassificationInput` (no session, post-teardown)
 *   - Test E: cold-start window — accessor returns the PRIOR session's
 *     value (intentional per Lexicanium ruling; the cold-start guard at
 *     SessionCreationDispatcher.kt:3630 reads `ctx.digitalVolumeEnabled` directly,
 *     not this accessor, precisely because of this temporal seam)
 *
 * Cross-reference:
 *   - campaign_constitutional_amendment.md Phase II Gate II.2
 *   - PlaybackEngine.kt:2809 — accessor definition
 *   - StructuralTruth.kt:106 — `dvcEnabled` field
 */
class StructuralDvcEnabledAccessorTest {

    // ---- Reflection plumbing ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private val classificationTruthManagerField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("classificationTruthManager")
        f.isAccessible = true
        f
    }
    private val activeClassificationInputField: Field by lazy {
        val f = ClassificationTruthManager::class.java.getDeclaredField("activeClassificationInput")
        f.isAccessible = true
        f
    }

    private fun allocateBareEngine(): PlaybackEngine {
        val engine = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine
        // Install a bare ClassificationTruthManager so structuralDvcEnabled delegates through it.
        val ctm = unsafe.allocateInstance(ClassificationTruthManager::class.java) as ClassificationTruthManager
        classificationTruthManagerField.set(engine, ctm)
        return engine
    }

    private fun setSnapshot(engine: PlaybackEngine, snapshot: ClassificationInputSnapshot?) {
        val ctm = classificationTruthManagerField.get(engine)
        activeClassificationInputField.set(ctm, snapshot)
    }

    /**
     * Build a representative [ClassificationInputSnapshot] mirroring the
     * shape SessionFactory produces at session-build time. Mirrors the
     * fixture used by [com.voxmachinaaudio.player.audio.diagnostics.RenderFidelityComputerSnapshotTest].
     */
    private fun snapshotWithDvc(
        dvcEnabled: Boolean,
        version: Long = 1L,
    ): ClassificationInputSnapshot {
        return ClassificationInputSnapshot(
            structural = StructuralTruth(
                outputSampleRateHz = 48_000,
                outputBitDepth = 24,
                outputChannelCount = 2,
                payloadFormat = PayloadFormat.S24_3LE,
                pipelineDomain = PipelineDomain.FLOAT32,
                sourceSampleRateHz = 48_000,
                channelTransforms = emptyList(),
                resamplerMode = null,
                resampleRatio = null,
                fidelityPolicy = FidelityPolicy.WIDE,
                dsdTransportOverride = DsdTransportOverride.DEFAULT,
                dvcEnabled = dvcEnabled,
                dspChain = listOf(DspStage.SOURCE_DECODE),
            ),
            dynamic = DynamicTruthSnapshot(
                eq = EqDynamicState(masterEnabled = false),
                convolver = ConvolverDynamicState(masterEnabled = false),
                dvc = DvcDynamicState(gainDb = 0f),
                channelBalance = ChannelBalanceDynamicState(leftDb = 0f, rightDb = 0f),
                ironFurnace = IronFurnaceDynamicState(filterMode = ResamplerFilterMode.MATHEMATICAL),
            ),
            version = version,
        )
    }

    // ---- Test A: initial build, DVC enabled ----

    @Test
    fun `Test A — initial session build with DVC enabled exposes structuralDvcEnabled true`() {
        val engine = allocateBareEngine()
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = true))

        assertTrue(
            "Accessor must reflect captured DVC=true after session build",
            engine.structuralDvcEnabled,
        )
    }

    // ---- Test B: initial build, DVC disabled ----

    @Test
    fun `Test B — initial session build with DVC disabled exposes structuralDvcEnabled false`() {
        val engine = allocateBareEngine()
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = false))

        assertFalse(
            "Accessor must reflect captured DVC=false after session build",
            engine.structuralDvcEnabled,
        )
    }

    // ---- Test C: re-build after DVC toggle ----

    @Test
    fun `Test C — session re-build after DVC toggle reflects new value`() {
        val engine = allocateBareEngine()

        // 1. Initial session built with DVC=false.
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = false, version = 1L))
        assertFalse(
            "Pre-toggle snapshot must report DVC=false",
            engine.structuralDvcEnabled,
        )

        // 2. User toggles DVC on; the engine marks structuralConfigStale and
        //    the next track build issues a fresh session. SessionFactory
        //    publishes a new ClassificationInputSnapshot with the updated
        //    structural sub-tier — this is exactly what we simulate here by
        //    replacing the snapshot wholesale (the only lawful mutation path
        //    for the structural sub-tier per amended diag.T1).
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = true, version = 2L))

        assertTrue(
            "Post-rebuild snapshot must report DVC=true; the four DVC " +
                "consumer sites (PlaybackService:218, PlaybackService:734, " +
                "PlaybackEngine:972, and the cold-start guard) all read " +
                "through this accessor and must observe the new value",
            engine.structuralDvcEnabled,
        )
    }

    // ---- Test D: null activeClassificationInput edge case ----

    @Test
    fun `Test D — null activeClassificationInput resolves to false via Elvis fallback`() {
        val engine = allocateBareEngine()

        // Default JVM value of the `activeClassificationInput` field is null;
        // assert explicitly to make the test self-documenting and immune to
        // future test infra changes.
        setSnapshot(engine, null)

        assertFalse(
            "Accessor must return false when no session is active (Elvis ?: false). " +
                "This is the safe default that lets PlaybackService consult the " +
                "accessor before any session has been built without spuriously " +
                "installing the VolumeProvider or activating ducking gates.",
            engine.structuralDvcEnabled,
        )
    }

    // ---- Test E (optional): cold-start path entry semantics ----

    @Test
    fun `Test E — cold-start window accessor reads PRIOR session DVC value`() {
        // Per the Lexicanium ruling that governed Gate II.2:
        //
        //   At cold-start entry into createFloatSessionFromContext (line 3565),
        //   `activeClassificationInput` still holds the PRIOR session's
        //   snapshot. The fallback guard at that site therefore reads
        //   `ctx.digitalVolumeEnabled` (the live request value) directly
        //   instead of `engine.structuralDvcEnabled`, because the accessor
        //   would return the wrong (prior) value during this temporal window.
        //
        // This test pins that intentional behavior: with a prior snapshot
        // carrying DVC=true and the cold-start about to install a session
        // with DVC=false, the accessor still returns true. Any future code
        // that consults the accessor inside the cold-start window MUST be
        // aware of this and read `ctx.digitalVolumeEnabled` directly, just
        // as the cold-start guard does today.
        val engine = allocateBareEngine()

        // Prior session was built with DVC enabled.
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = true, version = 1L))
        assertTrue(engine.structuralDvcEnabled)

        // Cold-start entry: a new ctx with DVC=false is about to drive
        // session assembly, but the snapshot has not yet been replaced.
        // The accessor still reflects the PRIOR session — this is the
        // documented temporal seam.
        assertEquals(
            "During the cold-start window, accessor returns the prior " +
                "session's DVC value. The cold-start guard at PlaybackEngine.kt:3715 " +
                "must read ctx.digitalVolumeEnabled directly to avoid this seam.",
            true, engine.structuralDvcEnabled,
        )

        // Once SessionFactory publishes the new snapshot, the accessor
        // updates to reflect the new session.
        setSnapshot(engine, snapshotWithDvc(dvcEnabled = false, version = 2L))
        assertFalse(
            "Post-publish, accessor reflects the new session's DVC value",
            engine.structuralDvcEnabled,
        )
    }
}
