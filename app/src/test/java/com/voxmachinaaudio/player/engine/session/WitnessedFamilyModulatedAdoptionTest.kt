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

package com.voxmachinaaudio.player.engine.session

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.dsd.ScriptedPcmSource
import com.voxmachinaaudio.player.engine.queue.ModulatedBuilderHarness
import com.voxmachinaaudio.player.engine.regime.TestProfiles
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.InvocationTargetException

/**
 * Rite of the Witnessed Family G3, cure order A2: a PREWARMED PCM-to-DSD payload whose track has no length (a raw
 * TrueHD/MLP whose count failed: prewarm target 0) is adopted and its session starts, exactly as the cold arm accepts
 * 0; it never fails the launch. The session then ends only when its source is exhausted (PacedStreamingSession's exit
 * check, proven with a 0 and a short target by [WitnessedFamilyStoredLengthTest]).
 *
 * DECLARED fakes (TA3): the Unsafe-allocated dispatcher (no Android Context) and hand-assembled `SessionCreationContext`
 * (the [IntegerBypassAdoptionTest] idiom); the payload is built by the REAL prewarm builder over [ModulatedBuilderHarness]'s
 * scripted decoder and unit. The arm's adoption is the first half of `buildModulated`; what follows needs an Android
 * Context (the wake lock), so an adoption is observed as the run reaching `acquireSessionWakeLock` (which fails on the
 * shell's null context), positively identified by the stack, never inferred.
 * Attestation standard: Doctrine/test_attestation_charter.md.
 */
class WitnessedFamilyModulatedAdoptionTest {

    private val unsafe: Unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe

    private fun prewarmedPayload(): SessionPayload.ModulatedPayload {
        val decoder = ScriptedPcmSource(totalFrames = 100_000L)
        val meta = ModulatedBuilderHarness.meta()
        val orch = ModulatedBuilderHarness.orchestratorHolding(ModulatedBuilderHarness.pipelineOver(decoder), meta, 0L)
        return ModulatedBuilderHarness.runBuilder(ModulatedBuilderHarness.bridge(), orch, meta).payload as SessionPayload.ModulatedPayload
    }

    private fun context(payload: SessionPayload.ModulatedPayload, targetFrames: Long): Any {
        val cls = Class.forName("com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher\$SessionCreationContext")
        val ctx = unsafe.allocateInstance(cls)
        fun set(name: String, value: Any?) = cls.getDeclaredField(name).also { it.isAccessible = true }.set(ctx, value)
        val profile = TestProfiles.alt4DsdNative()
        set("profile", profile)
        // DSD64 on a 4-byte subslot: 2,822,400 / 8 / 4 = 88,200 packed frames per second.
        set("spec", TestProfiles.buildStreamSpec(profile, PayloadFormat.DSD_RAW, sampleRateHz = 88_200))
        set("prewarmPayload", payload)
        set("prewarmSourceMetadata", ModulatedBuilderHarness.meta())
        set("prewarmTargetFrames", targetFrames)
        set("digitalVolumeEnabled", false)
        return ctx
    }

    /** The methods the adoption run reached when it stopped. */
    private fun adoptionReach(targetFrames: Long): Pair<Throwable, List<String>> {
        val d = unsafe.allocateInstance(SessionCreationDispatcher::class.java) as SessionCreationDispatcher
        val m = SessionCreationDispatcher::class.java.declaredMethods.single { it.name == "buildModulated" }.also { it.isAccessible = true }
        try {
            m.invoke(d, context(prewarmedPayload(), targetFrames))
            throw AssertionError("the shell has no Context: the run must stop at the wake lock")
        } catch (e: InvocationTargetException) {
            val trace = generateSequence<Throwable>(e) { it.cause }.flatMap { it.stackTrace.asSequence() }.map { it.methodName }.toList()
            return e.targetException to trace
        }
    }

    /**
     * TA1 (what tested): `buildModulated` with an adoptable prewarmed DSD64 payload and prewarm target 0 runs on into
     *   `acquireSessionWakeLock` (the adoption was taken; no "carries no target frames" failure); the same with a stored
     *   target (8,820) reaches the same point (control).
     * TA2 (user-observable): on the PCM-to-DSD creed a raw TrueHD/MLP track whose length could not be counted, reached
     *   from a prewarm (the next track, or a tap), starts and plays instead of failing to start.
     * TA3 (semantics): cure order A2 (`SessionCreationDispatcher.buildModulated`: the prewarmed arm takes the cold arm's
     *   rule, 0 = the sacred unknown).
     */
    @Test
    fun `a prewarmed PCM-to-DSD payload with no length is adopted and its session starts`() {
        for (target in listOf(0L, 8_820L)) {
            val (cause, trace) = adoptionReach(target)
            assertTrue(
                "target $target: the adoption reaches the wake lock, not a launch failure: $cause",
                trace.any { it.contains("acquireSessionWakeLock") },
            )
        }
    }
}
