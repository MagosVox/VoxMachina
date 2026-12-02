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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Rite of the Even Interval, Veritas fixup (Scrutator P1-2): `HotSwappableResamplerSource.onFilterModeRefused` has a PRODUCTION
 * SETTER in both lanes. The callback's behaviour (it receives the refused mode and the typed reason at the drain, keeps the running
 * mode and resampler) is driven in `HotSwappableResamplerSourceRefusalTest` / `HereticalHotSwappableResamplerSourceRefusalTest`;
 * the session builders that must set it cannot be constructed on the JVM, so their WIRING is pinned from source (the declared shape of
 * `QueueEventBridgeTeachingCopyDoorPinTest`), each pin TA1-proven by mutating a copy of the text.
 *
 * WHAT LANDED (bound, not assumed): the engine's setter (`SessionCreationDispatcher`) delivers the refusal to `Log.w` with the refused
 * mode, the typed reason name and both rates - a forge-side warning. It does NOT reach the coordinator's non-fatal error channel; this
 * test pins what exists and asserts that absence explicitly so that routing it to the listener-facing surface later flips it loud.
 *
 * Every test carries TA1 (the mechanical assertion), TA2 (what a listener loses), TA3 (the invariant it binds), per
 * Doctrine/test_attestation_charter.md.
 */
class FilterModeRefusalWiringTest {

    private fun sourceOf(relative: String): String {
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: run { fail("$relative not found from ${File(".").absolutePath}"); throw AssertionError("unreachable") }
        return file.readText().replace("\r\n", "\n")
    }

    private val base = "src/main/java/com/voxmachinaaudio/player"

    /** The body of the first `onFilterModeRefused = { ... }` assignment in [text] (brace-balanced), or null. */
    private fun refusedSetterBody(text: String): String? {
        val at = text.indexOf("onFilterModeRefused = {")
        if (at < 0) return null
        var depth = 0
        var i = text.indexOf('{', at)
        val start = i
        while (i < text.length) {
            when (text[i]) { '{' -> depth++; '}' -> { depth--; if (depth == 0) return text.substring(start, i + 1) } }
            i++
        }
        return null
    }

    // TA1: SessionCreationDispatcher assigns hotResampler.onFilterModeRefused, and the lambda's body takes (refusedMode, reason), logs at
    //      warning level, and names the refused mode, the reason and both rates (inputRateHz and the spec rate). It does NOT call any
    //      coordinator error entry (addError / addCoordinatorError / addCoordinatorEngineError) - pinned as the as-landed state.
    //      MUTATION on a copy: removing the assignment yields no body (the pin fails); a body without the reason fails.
    // TA2: a listener who applies a sharper filter that cannot be built at the drain keeps hearing the running filter (the stream is never
    //      torn down); the refusal is at least a typed warning in the forge, never silent. (Its listener-facing surface is a later campaign;
    //      this pin makes routing it a loud, deliberate change.)
    // TA3: Scrutator P1-2 (onFilterModeRefused wired in production); P1-A (typed, never swallowed); charter I.2.
    @Test
    fun `the engine session builder wires onFilterModeRefused to a typed warning that names mode reason and both rates`() {
        val text = sourceOf("$base/engine/session/SessionCreationDispatcher.kt")
        val body = refusedSetterBody(text)
        assertTrue("SessionCreationDispatcher must assign onFilterModeRefused", body != null)
        body!!
        assertTrue(body, body.contains("refusedMode, reason"))
        assertTrue(body, body.contains("Log.w("))
        assertTrue(body, body.contains("refusedMode") && body.contains("reason.name"))
        assertTrue(body, body.contains("hotResampler.inputRateHz") && body.contains("ctx.spec.sampleRateHz"))
        for (channel in listOf("addError(", "addCoordinatorError(", "addCoordinatorEngineError(")) {
            assertTrue("as landed the refusal is a forge warning only; '$channel' appearing means it now reaches a listener channel - update this pin", !body.contains(channel))
        }
        // Mutations.
        assertEquals(null, refusedSetterBody(text.replace("onFilterModeRefused = {", "onFilterModeRefusedX = {")))
    }

    // TA1: the heretical lane's factory takes an onFilterModeRefused constructor parameter and assigns it to the furnace's callback in BOTH
    //      session-build sites (the count of assignments `ironFurnace.onFilterModeRefused = onFilterModeRefused` is 2), and HereticalPipeline
    //      supplies it. MUTATION on a copy: one assignment removed -> count 1 -> the pin sees it.
    // TA2: as above, for a Wayward-lane listener.
    // TA3: Scrutator P1-2 (both lanes); the lane is a complete mirror with zero imports from the engine lane.
    @Test
    fun `the heretical lane wires onFilterModeRefused at both build sites and the pipeline supplies it`() {
        val factory = sourceOf("$base/heretical/session/HereticalSessionFactory.kt")
        val pipeline = sourceOf("$base/heretical/HereticalPipeline.kt")
        fun assignments(t: String) = Regex("""ironFurnace\.onFilterModeRefused = \{ mode, reason ->\s*onFilterModeRefused\.invoke\(mode, reason, ironFurnace\.inputRateHz""").findAll(t).count()
        assertTrue(factory.contains("onFilterModeRefused: ("))
        assertEquals(2, assignments(factory))
        assertTrue("HereticalPipeline must supply onFilterModeRefused", pipeline.contains("onFilterModeRefused = {"))
        assertEquals(1, assignments(factory.replaceFirst("onFilterModeRefused.invoke(mode, reason, ironFurnace.inputRateHz", "onFilterModeRefused.invoke(mode, reason, 0")))
    }
}
