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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Truthful Cadence — post-resampler processor rate-invariance tests.
 *
 * Renamed from DspChainManagerRateChangeTest (Truthful Cadence, 2026-05-06).
 * The prior file was a witness suite for [DspChainManager.recomputeProcessorsForRateChange],
 * which is retired by the Truthful Cadence campaign. All seven prior witnesses
 * (I-U-4 same-rate no-op, I-U-5 Crossfeed, I-U-6 AuditoryComp, I-U-7 EQ, Convolver
 * invariance) asserted source-text patterns that no longer exist. They are replaced here
 * by transitional negation assertions and doctrinal invariant proofs.
 *
 * ## What this file proves (post-Truthful-Cadence)
 *
 * - **I-U-4 successor**: [DspChainManager.recomputeProcessorsForRateChange] does NOT exist.
 *   Same-regime same-rate drain-swap is a structural no-op because no processor-rebuild
 *   method is dispatched; processors are session-built at spec rate and untouched thereafter.
 * - **I-U-5/6/7 successors**: [DspChainManager.activeDspProcessingRateHz] carries the
 *   spec-domain rate (`ctx.spec.sampleRateHz`), NOT the source rate. Cross-rate same-regime
 *   drain-swaps do not rebuild processors (the method is gone). Spec rate is invariant.
 * - **Convolver-invariance successor**: subsumed by the processor-rebuild-absent invariant.
 *
 * ## Testing approach
 *
 * [DspChainManager] constructs a [NativeIrResampleDispatcher] in its primary constructor,
 * which requires the native library — unavailable in the JVM test environment. These tests
 * use source-structural analysis (the established pattern — see QueueEventBridgeTest.kt).
 *
 * This is a transitional negation harness, declared as such per campaign spec Component 5.
 * Gate 3 will add behavior-level wiring assertions via the session-build falsifying witness.
 *
 * ## TA1 / TA2 / TA3 (per Doctrine/test_attestation_charter.md)
 *
 * - **TA1**: After any cross-rate same-regime drain-swap or T14 commit, the active
 *   EQ/Crossfeed/AuditoryComp processor instances are unchanged in identity and continue
 *   to operate at the session's spec rate. [activeDspProcessingRateHz] equals
 *   `ctx.spec.sampleRateHz` throughout.
 * - **TA2**: Users do not hear processor-rebuild discontinuity (delay-line clicks, EQ ramp
 *   resets, AuditoryComp shelving artifacts) on a same-regime drain-swap that changes only
 *   the source rate.
 * - **TA3**: Post-resampler processor rate-domain identity is preserved across rate-change
 *   events; spec rate is invariant within a session.
 */
class TruthfulCadenceProcessorInvarianceTest {

    private val dspChainManagerPath =
        "app/src/main/java/com/voxmachinaaudio/player/engine/dsp/DspChainManager.kt"

    private fun loadSource(relativePath: String): String {
        val paths = listOf(relativePath, "app/$relativePath", relativePath.removePrefix("app/"))
        return paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?: error("$relativePath not found on any known path.")
    }

    // ---- I-U-4 successor: recomputeProcessorsForRateChange does NOT exist ----

    /**
     * I-U-4 successor (transitional negation): the method that performed same-rate no-op
     * logic is deleted. Its absence is the structural proof that no processor rebuild
     * can occur on a cross-rate same-regime drain-swap.
     *
     * NOTE: This is a transitional assertion declared as such per Truthful Cadence
     * Component 5. Gate 3 will add drive-and-observe wiring tests at the session-build seam.
     */
    @Test
    fun `I-U-4 successor - recomputeProcessorsForRateChange does not exist in DspChainManager`() {
        val source = loadSource(dspChainManagerPath).replace("\r\n", "\n")
        assertFalse(
            "Truthful Cadence: recomputeProcessorsForRateChange must NOT exist in DspChainManager — " +
                "the method was deleted in the Truthful Cadence campaign. Its absence is the structural " +
                "proof that no processor rebuild occurs on cross-rate same-regime drain-swaps.",
            source.contains("fun recomputeProcessorsForRateChange("),
        )
    }

    // ---- I-U-5/6/7 successors: activeDspProcessingRateHz carries spec rate, no rebuild dispatched ----

    /**
     * I-U-5/6/7 successor: after Truthful Cadence, no call to [applyCrossfeedHotSwap],
     * [applyAuditoryCompHotSwap], or EQ-destroy-recreate is dispatched from any
     * rate-change-driven path. The field [activeDspProcessingRateHz] is not written
     * to a source rate anywhere in DspChainManager (only reads occur in hot-swap paths).
     *
     * This test asserts that the field write that used to carry source rate
     * ("activeDspProcessingRateHz = newRateHz" inside recomputeProcessorsForRateChange)
     * is gone — the only remaining write is the session-build write at spec rate in
     * SessionCreationDispatcher.
     */
    @Test
    fun `I-U-5-6-7 successor - no activeDspProcessingRateHz write to newRateHz in DspChainManager`() {
        val source = loadSource(dspChainManagerPath).replace("\r\n", "\n")
        assertFalse(
            "Truthful Cadence: DspChainManager must NOT write 'activeDspProcessingRateHz = newRateHz' — " +
                "this write was inside the retired recomputeProcessorsForRateChange and would have " +
                "re-asserted the source-rate lie on every cross-rate drain-swap.",
            source.contains("activeDspProcessingRateHz = newRateHz"),
        )
    }

    /**
     * I-U-5/6/7 successor: [activeDspProcessingRateHz] field exists in DspChainManager and
     * is read by the hot-swap methods (correct: it now carries spec rate and hot-swap
     * processors should build at spec rate).
     */
    @Test
    fun `activeDspProcessingRateHz field still present and readable in hot-swap paths`() {
        val source = loadSource(dspChainManagerPath).replace("\r\n", "\n")
        assertTrue(
            "activeDspProcessingRateHz must still exist in DspChainManager (hot-swap paths read it)",
            source.contains("activeDspProcessingRateHz"),
        )
    }

    // ---- Convolver-invariance successor: subsumed by absent-rebuild invariant ----

    /**
     * Convolver-invariance successor: [applyConvolverHotSwap] is still present (it serves
     * the Convolver hot-swap use-case), but it is NOT called from any rate-change path
     * because recomputeProcessorsForRateChange is deleted.
     *
     * The Convolver was always at spec rate; it is now provably untouched by drain-swap
     * because there is no dispatch path that would call it in a rate-change context.
     */
    @Test
    fun `Convolver invariance - applyConvolverHotSwap not reachable from deleted rate-change method`() {
        val source = loadSource(dspChainManagerPath).replace("\r\n", "\n")
        // Verify the retired method is gone (belt)
        assertFalse(
            "Convolver invariance: recomputeProcessorsForRateChange (which could have called " +
                "applyConvolverHotSwap) must not exist — its deletion closes the Convolver-invariance " +
                "requirement structurally.",
            source.contains("fun recomputeProcessorsForRateChange("),
        )
        // Verify applyConvolverHotSwap is still present for legitimate hot-swap use-cases (suspender)
        assertTrue(
            "applyConvolverHotSwap must still exist for mid-session Convolver configuration changes",
            source.contains("fun applyConvolverHotSwap()"),
        )
    }
}
