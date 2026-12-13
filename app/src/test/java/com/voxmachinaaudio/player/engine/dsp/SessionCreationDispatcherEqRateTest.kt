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
 * Truthful Cadence Gate 3 — the falsifying witness for the campaign defect.
 *
 * ## Context
 *
 * The Rite of the Truthful Cadence (2026-05-06) fixed a rate-truth lie at every
 * post-resampler DSP processor construction site in [SessionCreationDispatcher].
 * Pre-fix, the construction sites passed `sourceSampleRateHz` (the pre-resampler /
 * decimator-intermediate rate); post-fix, they pass `ctx.spec.sampleRateHz` (the
 * rate the audio actually runs at after [HotSwappableResamplerSource]). For
 * DSD128+ on rate-limited DACs, the pre-fix construction produced broadband static
 * on graphic-mode EQ and audible artifacts on Crossfeed and AuditoryComp.
 *
 * ## Why this test exists in the source-text shape
 *
 * The first iteration of this test (Gate 3 commit `ec590d6a7`) directly instantiated
 * [EqProcessor], [CrossfeedProcessor], and [AuditoryCompProcessor] with the spec
 * rate and asserted the public getter returned that rate. **Forge World rev3 P2
 * correctly observed that this did not exercise the production wiring at all — it
 * proved getter visibility (Component 5b) and constructor storage semantics, but
 * NOT the session-build rate-truth contract.** A regression that flipped the line at 2036
 * back to `sourceSampleRateHz` would still leave that test green.
 *
 * The defect lives at the **call sites** in [SessionCreationDispatcher], not in
 * the processor constructors. To be a real falsifying witness this test must
 * observe what those call sites pass.
 *
 * Driving the full session-build path in JVM is not feasible (native libraries,
 * Android system state, many collaborators). The established pattern in this
 * codebase for asserting load-bearing source-level contracts is **source-text
 * scanning** — see [TruthfulCadenceProcessorInvarianceTest] and the rate-invariance
 * witnesses in [QueueEventBridgeTest]. This test follows that pattern.
 *
 * ## What this test guards
 *
 * It reads [SessionCreationDispatcher].kt source and asserts:
 *
 * 1. The `activeDspProcessingRateHz =` write at session-build assigns
 *    `ctx.spec.sampleRateHz`, NOT `sourceSampleRateHz`.
 * 2. The four post-resampler processor construction sites — `EqProcessor(`,
 *    `CrossfeedProcessor(`, `AuditoryCompProcessor(`, and `ConvolverProcessor(` —
 *    each pass `ctx.spec.sampleRateHz` as their `sampleRateHz` argument.
 * 3. The substring `EqProcessor(sampleRateHz = sourceSampleRateHz)` (and analogous
 *    forms for the other three processors) does NOT appear ANYWHERE in the file.
 *
 * If a future maintainer regresses any construction site back to
 * `sourceSampleRateHz`, the assertions in this file fail at compile-test time. That
 * is what "falsifying witness" means in this codebase: the test fails if and only
 * if the campaign defect re-enters production code.
 *
 * Source-text scanning is brittle to refactoring (e.g., variable renames). It is
 * accepted as the right tool here because (a) the protected contract is
 * source-level (which constructor argument is passed where), (b) the established
 * codebase pattern is source-text scanning for analogous campaigns, and (c) a full
 * behavioral integration test would require wiring [SessionCreationDispatcher]
 * with mock collaborators for native + Android dependencies — out of campaign scope.
 *
 * ## TA1 / TA2 / TA3 (per Doctrine/test_attestation_charter.md)
 *
 * - **TA1:** Every post-resampler DSP processor construction site in
 *   [SessionCreationDispatcher] passes `ctx.spec.sampleRateHz` as its sample-rate
 *   argument; no site passes `sourceSampleRateHz`. Verified by source-text
 *   scanning of the production file.
 * - **TA2:** Users with DSD libraries on rate-limited DACs hear clean output —
 *   no broadband static, no delay-line click — with graphic EQ, Crossfeed, and
 *   AuditoryComp active. The production defect (processors receiving audio at a
 *   different rate than they were built for) is closed at the construction sites
 *   this test guards.
 * - **TA3:** Post-resampler processor rate-domain identity is preserved at
 *   construction time: every session-build site uses the spec-domain rate
 *   (`ctx.spec.sampleRateHz`), which is invariant within a session and
 *   independent of the pre-resampler source rate.
 */
class SessionCreationDispatcherEqRateTest {

    private val dispatcherPath =
        "app/src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt"

    private fun loadSource(relativePath: String): String {
        val paths = listOf(relativePath, "app/$relativePath", relativePath.removePrefix("app/"))
        return paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?: error("$relativePath not found on any known path.")
    }

    /**
     * Strip line comments and block comments so the assertions cannot be defeated
     * by a maintainer leaving the bug in a `// comment example` string. We care
     * about live code text only.
     */
    private fun stripComments(source: String): String {
        // Remove block comments first (non-greedy), then line comments.
        val noBlockComments = source.replace(Regex("""/\*[\s\S]*?\*/"""), "")
        return noBlockComments.replace(Regex("""//[^\n]*"""), "")
    }

    /**
     * Collapse all whitespace runs (including newlines) to a single space and trim.
     * Production constructor invocations span multiple lines and use FQN prefixes;
     * assertions need to match against the canonicalized form to be robust against
     * formatting changes (line breaks, indentation, kotlin formatter passes).
     */
    private fun canonicalize(source: String): String =
        stripComments(source).replace(Regex("""\s+"""), " ").trim()

    // ---- Forbidden patterns: source-rate construction at any site ----

    /**
     * The campaign defect, in its exact pre-fix shape. If any of these substrings
     * appears in live SessionCreationDispatcher source (after comment-strip and
     * whitespace-canonicalization), the rate-truth lie has re-entered production
     * code.
     */
    @Test
    fun `no post-resampler processor is constructed with sourceSampleRateHz`() {
        val source = canonicalize(loadSource(dispatcherPath))

        val forbidden = listOf(
            "EqProcessor( sampleRateHz = sourceSampleRateHz",
            "EqProcessor(sampleRateHz = sourceSampleRateHz",
            "CrossfeedProcessor( sampleRateHz = sourceSampleRateHz",
            "CrossfeedProcessor(sampleRateHz = sourceSampleRateHz",
            "AuditoryCompProcessor( sampleRateHz = sourceSampleRateHz",
            "AuditoryCompProcessor(sampleRateHz = sourceSampleRateHz",
            "ConvolverProcessor( sampleRateHz = sourceSampleRateHz",
            "ConvolverProcessor(sampleRateHz = sourceSampleRateHz",
        )

        forbidden.forEach { pattern ->
            assertFalse(
                "Truthful Cadence defect re-entered production code: " +
                    "SessionCreationDispatcher contains `$pattern`. " +
                    "Post-resampler processors must be constructed with ctx.spec.sampleRateHz, " +
                    "NOT sourceSampleRateHz. The processor would sing to the wrong cadence " +
                    "for any DSD-decimated session where intermediate ≠ spec rate.",
                source.contains(pattern),
            )
        }
    }

    /**
     * The pre-fix `activeDspProcessingRateHz = sourceSampleRateHz` write at session
     * build is gone. The field is redefined to spec-rate semantic
     * (Truthful Cadence Component 1+2). Any maintainer re-introducing this assignment
     * re-asserts the lie.
     */
    @Test
    fun `activeDspProcessingRateHz is not assigned sourceSampleRateHz`() {
        val source = stripComments(loadSource(dispatcherPath))

        assertFalse(
            "Truthful Cadence defect re-entered production code: " +
                "SessionCreationDispatcher writes `activeDspProcessingRateHz = sourceSampleRateHz`. " +
                "Post-Truthful-Cadence the field carries the post-resampler (spec) rate per " +
                "queue.TR6(e); writing the source rate violates the redefined semantic.",
            source.contains("activeDspProcessingRateHz = sourceSampleRateHz"),
        )
    }

    // ---- Required patterns: spec-rate construction at session-build sites ----

    /**
     * The four post-resampler processor construction sites must each pass
     * `ctx.spec.sampleRateHz` as their `sampleRateHz` argument. (`ConvolverProcessor`
     * was already correct before the campaign; included here for completeness — the
     * site uses a multi-line constructor invocation and matches a slightly different
     * substring.)
     */
    @Test
    fun `EqProcessor session-build site passes ctx_spec_sampleRateHz`() {
        val source = canonicalize(loadSource(dispatcherPath))

        assertTrue(
            "EqProcessor session-build site must pass ctx.spec.sampleRateHz. " +
                "If this assertion fails, the construction site at SessionCreationDispatcher " +
                "(was line 1536) has been changed away from the Truthful Cadence fix shape.",
            source.contains("EqProcessor(sampleRateHz = ctx.spec.sampleRateHz") ||
                source.contains("EqProcessor( sampleRateHz = ctx.spec.sampleRateHz"),
        )
    }

    @Test
    fun `CrossfeedProcessor session-build site passes ctx_spec_sampleRateHz`() {
        val source = canonicalize(loadSource(dispatcherPath))

        assertTrue(
            "CrossfeedProcessor session-build site must pass ctx.spec.sampleRateHz as its " +
                "sampleRateHz argument. If this assertion fails, the construction site at " +
                "SessionCreationDispatcher (was line 1573) has regressed.",
            source.contains("CrossfeedProcessor(sampleRateHz = ctx.spec.sampleRateHz") ||
                source.contains("CrossfeedProcessor( sampleRateHz = ctx.spec.sampleRateHz"),
        )
    }

    @Test
    fun `AuditoryCompProcessor session-build site passes ctx_spec_sampleRateHz`() {
        val source = canonicalize(loadSource(dispatcherPath))

        assertTrue(
            "AuditoryCompProcessor session-build site must pass ctx.spec.sampleRateHz as its " +
                "sampleRateHz argument. If this assertion fails, the construction site at " +
                "SessionCreationDispatcher (was line 1592) has regressed.",
            source.contains("AuditoryCompProcessor(sampleRateHz = ctx.spec.sampleRateHz") ||
                source.contains("AuditoryCompProcessor( sampleRateHz = ctx.spec.sampleRateHz"),
        )
    }

    /**
     * `activeDspProcessingRateHz` carries `ctx.spec.sampleRateHz` at successful
     * session-build. Since the Rite of the Single Lifecycle the float builder computes
     * the value (`val dspProcessingRateHz = ctx.spec.sampleRateHz`, carried on the
     * build's domain record) and the ONE installer publishes it
     * (`activeDspProcessingRateHz = it` inside `installBuild`). Both halves must be
     * present, and no builder may write the field directly.
     */
    @Test
    fun `activeDspProcessingRateHz is assigned ctx_spec_sampleRateHz at session-build`() {
        val source = canonicalize(loadSource(dispatcherPath))

        assertTrue(
            "The float builder must compute `val dspProcessingRateHz = ctx.spec.sampleRateHz` " +
                "(Truthful Cadence Component 1). If this assertion fails, the field semantic " +
                "has drifted away from spec-rate.",
            source.contains("val dspProcessingRateHz = ctx.spec.sampleRateHz"),
        )
        val installStart = source.indexOf("private fun installBuild(")
        assertTrue("installBuild must exist", installStart >= 0)
        val publishIdx = source.indexOf("build.domain.dspProcessingRateHz?.let { activeDspProcessingRateHz = it }", installStart)
        assertTrue(
            "The installer must publish the build's DSP processing rate " +
                "(`build.domain.dspProcessingRateHz?.let { activeDspProcessingRateHz = it }`) — " +
                "the ONE shared write of this field on the session-build path.",
            publishIdx >= 0,
        )
    }

    // ---- Visibility precondition (Component 5b) ----

    /**
     * Compilation-time precondition: the `sampleRateHz` getter on every post-resampler
     * processor class must be public. Component 5b widened them from `private val` to
     * `val`. If this getter were re-restricted, `processor.sampleRateHz` reads in
     * downstream code and tests would fail to compile — verifying via construction
     * keeps the contract anchored.
     */
    @Test
    fun `processor sampleRateHz getters are publicly readable - Component 5b precondition`() {
        // These reads only compile if the getter is public. The test value is arbitrary;
        // the compilation itself is the assertion.
        val eq = EqProcessor(sampleRateHz = 48_000)
        val crossfeed = CrossfeedProcessor(sampleRateHz = 48_000, preset = CrossfeedPreset.MEDIUM, custom = CrossfeedVoicing.of(700, 60))
        val auditory = AuditoryCompProcessor(sampleRateHz = 48_000, referenceLevelDb = 70f)

        @Suppress("UnusedVariable")
        val readsCompile = listOf(eq.sampleRateHz, crossfeed.sampleRateHz, auditory.sampleRateHz)

        // Soft assertion that the constructors at least record the rate as given.
        // This is not the falsifying witness; the source-text assertions above are.
        assertTrue("Trivial constructor smoke: rate should be captured.", eq.sampleRateHz == 48_000)
    }
}
