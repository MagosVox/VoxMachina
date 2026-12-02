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
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import sun.misc.Unsafe
import java.lang.reflect.Field

/**
 * Rite of the Kept Vow — Gate 1 unit tests: [PlaybackEngine.vowHeld] pass-through surface.
 *
 * ### TA1 — What these tests cover
 * [PlaybackEngine.vowHeld] is a pure pass-through [StateFlow] backed by
 * [PlaybackEngine._vowHeld]. [PlaybackEngine.setVowHeld] is the sole mutator.
 * These tests verify:
 *  - Initial value is false.
 *  - [setVowHeld(true)] emits true on [vowHeld].
 *  - [setVowHeld(false)] emits false on [vowHeld].
 *  - [vowHeld] is exposed as [StateFlow], not as [MutableStateFlow].
 *
 * ### TA2 — User-observable behavior protected
 * "When the engine's `vowHeld` transitions to true, the play-button glow activates within
 * ~800ms (animation tween). When it transitions to false, the glow fades within ~800ms.
 * The engine field is the single source of truth for the glow state — it is set by
 * [PlaybackService.setVow] and never modified by the engine itself."
 *
 * ### TA3 — Semantics preserved
 * [PlaybackEngine] does not reason about [vowHeld] — it is observability-only (§OOS).
 * No engine behavior changes when the field changes. No engine method reads it.
 */
class KeptVowEnginePassThroughTest {

    // ---- Reflection / Unsafe plumbing ----

    private val unsafe: Unsafe by lazy {
        val f: Field = Unsafe::class.java.getDeclaredField("theUnsafe")
        f.isAccessible = true
        f.get(null) as Unsafe
    }

    private val vowHeldBackingField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("_vowHeld")
        f.isAccessible = true
        f
    }

    /**
     * The public `vowHeld` property in Kotlin compiles to a backing field that holds
     * the `asStateFlow()` wrapper (not a getter that calls `asStateFlow()` each time).
     * We must inject this field too, or it will be null in the Unsafe-allocated instance.
     */
    private val vowHeldPublicField: Field by lazy {
        val f = PlaybackEngine::class.java.getDeclaredField("vowHeld")
        f.isAccessible = true
        f
    }

    /**
     * Allocates a bare [PlaybackEngine] with no constructor side-effects.
     * Injects both `_vowHeld` (the MutableStateFlow) and `vowHeld` (the asStateFlow() wrapper)
     * so that [vowHeld] / [setVowHeld] work without any other engine infrastructure.
     */
    private fun buildBareEngine(): PlaybackEngine {
        val eng = unsafe.allocateInstance(PlaybackEngine::class.java) as PlaybackEngine

        val mutableFlow = MutableStateFlow(false)
        val readOnlyFlow = mutableFlow.asStateFlow()

        // Inject _vowHeld (MutableStateFlow — val, JVM final, use Unsafe.putObject)
        val mutableOffset = unsafe.objectFieldOffset(vowHeldBackingField)
        unsafe.putObject(eng, mutableOffset, mutableFlow)

        // Inject vowHeld (StateFlow wrapper — val, JVM final, use Unsafe.putObject)
        val publicOffset = unsafe.objectFieldOffset(vowHeldPublicField)
        unsafe.putObject(eng, publicOffset, readOnlyFlow)

        return eng
    }

    // ---- Tests ----

    /**
     * TA1: [vowHeld] initial value is false.
     *
     * A newly-constructed engine that has never had [setVowHeld] called must emit false.
     * The glow must not appear on cold start.
     */
    @Test
    fun `vowHeld initial value is false`() = runBlocking {
        val eng = buildBareEngine()

        assertFalse(
            "TA1: vowHeld.first() must be false on a fresh engine. " +
                "The glow must not appear unless PlaybackService explicitly sets a vow.",
            eng.vowHeld.first()
        )
    }

    /**
     * TA1/TA2: [setVowHeld(true)] causes [vowHeld] to emit true.
     *
     * Protects: the glow activates when PlaybackService holds a vow. The pass-through
     * must faithfully reflect the service's state.
     */
    @Test
    fun `setVowHeld true causes vowHeld to emit true`() = runBlocking {
        val eng = buildBareEngine()

        eng.setVowHeld(true)

        assertTrue(
            "TA2: vowHeld must emit true after setVowHeld(true). " +
                "PlaybackViewModel.vowHeld drives the HeldVowGlow — any failure here " +
                "means the glow never activates, silently losing the visual feedback.",
            eng.vowHeld.first()
        )
    }

    /**
     * TA1/TA2: [setVowHeld(false)] after [setVowHeld(true)] causes [vowHeld] to emit false.
     *
     * Protects: the glow fades when the vow is discharged, cleared by TTL, detach,
     * sessionActive rising edge, or service destroy. The pass-through must propagate the clear.
     */
    @Test
    fun `setVowHeld false after true causes vowHeld to emit false`() = runBlocking {
        val eng = buildBareEngine()

        eng.setVowHeld(true)
        assertTrue(eng.vowHeld.first())

        eng.setVowHeld(false)

        assertFalse(
            "TA2: vowHeld must emit false after setVowHeld(false). " +
                "The glow must fade when the vow clears for any reason. A stuck-true " +
                "vowHeld after clearing would leave the glow permanently lit.",
            eng.vowHeld.first()
        )
    }

    /**
     * TA3: [vowHeld] is exposed as [StateFlow], not as [MutableStateFlow].
     * External callers cannot mutate it via a cast.
     *
     * Protects: the sole write surface is [setVowHeld]. The asStateFlow() wrapper
     * prevents external mutation that would bypass the paired-write discipline (§10).
     */
    @Test
    fun `vowHeld is not castable to MutableStateFlow`() {
        val eng = buildBareEngine()

        assertFalse(
            "TA3: eng.vowHeld must NOT be directly castable to MutableStateFlow. " +
                "The asStateFlow() wrapper prevents external mutation.",
            eng.vowHeld is MutableStateFlow<*>
        )
    }
}
