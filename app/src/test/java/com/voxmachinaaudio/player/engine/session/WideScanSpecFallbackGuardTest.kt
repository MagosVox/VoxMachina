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

import com.voxmachinaaudio.player.audio.PcmFloatSource
import com.voxmachinaaudio.player.audio.transform.TransformationFactory
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Chosen Measure Campaign I, G1 fold 5 (T25, Logis P2-3): the scan-spec fallback ("source metadata unavailable": no per-track
 * classify, so the spec carries no classified-under policy, so `assemblyPolicy` is the live policy captured at assembly start) under Wide on a DAC whose scan spec has more than 2 channels must never
 * reach `TransformationFactory.conformToWidePair` with a wire it refuses (a generic IllegalArgumentException). The chosen cure
 * (fold 5 item 4): in `SessionCreationDispatcher` the Wide conform applies only when the spec's wire is 1 or 2; otherwise the
 * source is left unconformed to SessionFactory's own admission (its pre-G1 behaviour) with a log line - not a typed refusal at
 * this point, because the dispatcher has no rejection ladder at hand. The dispatcher's build runs over a USB device and cannot
 * be driven on a plain JVM (declared), so the guard is pinned from source with mutation self-proof, and its PRECONDITION is
 * pinned behaviourally on the real factory. Re-pointed by the Rite of the Concordant Postures G1 (C2): `conformPolicy` is deleted into `ctx.assemblyPolicy`.
 * TA1 (what tested): the source text keys both Wide conform sites to `ctx.assemblyPolicy`; TA2 (user-observable): a Wide listener on a multichannel DAC with unreadable metadata is never met with a generic error card; TA3 (semantics): Chosen Measure G1 fold 5 item 4, G-1; Concordant Postures I1 (one policy base). Attestation: `Doctrine/test_attestation_charter.md`.
 */
class WideScanSpecFallbackGuardTest {

    private val base = "src/main/java/com/voxmachinaaudio/player"

    private fun sourceOf(relative: String): String {
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: run { fail("$relative not found from ${File(".").absolutePath}"); throw AssertionError("unreachable") }
        return file.readText().replace("\r\n", "\n")
    }

    private fun source(channels: Int) = object : PcmFloatSource {
        override val sampleRateHz = 48_000
        override val channelCount = channels
        override val sourceBitDepth = 24
        override val isExhausted = false
        override fun readInterleaved(target: FloatArray, requestedFrames: Int) = 0
        override fun close() = Unit
    }

    private val guard = "val wideConformApplies = wideStereoConformApplies(ctx.assemblyPolicy) && ctx.spec.channelCount in 1..2"

    /** Violations: the guard line must exist and both conform sites must be keyed to it (never to the bare policy). */
    private fun violations(dispatcher: String): List<String> = buildList {
        if (!dispatcher.contains(guard)) add("the wire guard `ctx.spec.channelCount in 1..2` is missing from wideConformApplies")
        if (!dispatcher.contains("val conformedSource = if (wideConformApplies) {")) add("conformedSource is not keyed to wideConformApplies")
        if (!dispatcher.contains("val preConformedTransforms = if (wideConformApplies) {")) add("preConformedTransforms is not keyed to wideConformApplies")
        if (Regex("""conformSwapSource\(source, ctx\.assemblyPolicy, ctx\.spec\.channelCount\)""").findAll(dispatcher).count() != 1) add("expected exactly one cold conformSwapSource call")
    }

    /**
     * TA1 (what tested): (a) the real `conformToWidePair` accepts wires 1 and 2 for a 6-channel source and REFUSES wires 6
     *   and 8 with IllegalArgumentException (the generic throw the guard exists to keep unreachable), while
     *   `conformSwapSource` under SOURCE_MATCHING returns the very same object for any wire; (b) SessionCreationDispatcher.kt
     *   as text holds the guard and both conform sites keyed to it; mutations on copies of the REAL text (the guard clause
     *   REMOVED; the `conformedSource` gate ALTERED to the bare policy) are each reported.
     * TA2 (user-observable): a Wide listener on a multichannel-capable DAC whose track metadata could not be read is never
     *   met with a crash or a generic error card at session start; the track is admitted or refused by the engine's own
     *   admission as it was before Wide conforming existed.
     * TA3 (semantics): Chosen Measure G1 fold 5 item 4; G-1 (one Wide conform per source, wire 1 or 2); `ResamplerCeilingDoorsTest`
     *   / `T14ShapeFloorWiringTest` (undrivable sites pinned from source, honestly). NOT provable on the JVM: that
     *   SessionFactory then admits or refuses the unconformed multichannel source for the 6-channel scan spec (the pre-G1
     *   path, unchanged); that the log line is emitted (a device log).
     */
    @Test
    fun `T25 the scan-spec fallback never reaches conformToWidePair with a wire it refuses`() {
        val six = source(6)
        assertNotNull(TransformationFactory.conformToWidePair(six, 2))
        assertEquals(1, TransformationFactory.conformToWidePair(six, 1).channelCount)
        for (wire in listOf(3, 6, 8)) {
            val thrown = runCatching { TransformationFactory.conformToWidePair(six, wire) }.exceptionOrNull()
            assertTrue("wire $wire: expected the generic refusal, got $thrown", thrown is IllegalArgumentException)
        }
        assertSame(six, TransformationFactory.conformSwapSource(six, com.voxmachinaaudio.player.common.FidelityPolicy.SOURCE_MATCHING, 6))

        val dispatcher = sourceOf("$base/engine/session/SessionCreationDispatcher.kt")
        assertEquals(emptyList<String>(), violations(dispatcher))
        assertTrue("guard removed is detected", violations(dispatcher.replace(" && ctx.spec.channelCount in 1..2", "")).isNotEmpty())
        assertTrue(
            "gate altered to the bare policy is detected",
            violations(dispatcher.replace("val conformedSource = if (wideConformApplies) {", "val conformedSource = if (wideStereoConformApplies(ctx.assemblyPolicy)) {")).isNotEmpty(),
        )
    }
}
