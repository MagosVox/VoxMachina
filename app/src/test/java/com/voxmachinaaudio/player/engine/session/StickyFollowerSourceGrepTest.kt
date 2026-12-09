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
import org.junit.Test
import java.io.File

/**
 * Rite of the Prompt Follower — STICKY-BAND, Gate 1 (campaign doc
 * `campaign_rite_of_the_prompt_follower.md` §2c/§2d/§2e; frozen spec
 * `scratchpad/sticky_trust_spec.md` §1 S1-S8). Trust (`g_feedback_trusted`)
 * became a ONE-WAY LATCH: once true it is never set false again for the
 * life of a transport open. The loss/fallback/distress machinery that used
 * to produce the trust-loss TRANSITION is struck outright (shed, don't
 * warehouse) — the band (±2%), the EMA, and the 64-sample convergence gate
 * all survive unchanged.
 *
 * ## Testing strategy (source inspection)
 *
 * Consistent with the project's established `*SourceGrepTest` idiom (see
 * [MeasuredIdleSourceGrepTest], [SingleLifecycleSourceGrepTest]), production
 * source is parsed as text and structural invariants are asserted by
 * literal signature, never by line number (WL-PIN-1). `usb_iso_transport.cpp`
 * and `usb_iso_integrity_tests.cpp` are native and unreachable from a JVM
 * unit test any other way.
 *
 * ## Pin inventory
 *
 * (a) **Struck-symbol census** — zero non-comment occurrences, across the
 *     WHOLE of `app/src/main` (every `.kt`/`.cpp`/`.h`/`.hpp`/`.cc` file,
 *     walked recursively — not a curated file list, per the standing
 *     "sweep all of main before Veritas" discipline), of every one of the
 *     fourteen struck tokens the brief names: `LoseFeedbackTrustLocked`,
 *     `g_producer_starving`, `nativeSetProducerStarving`,
 *     `kMaxDiscoveryRearms`, `kStableTrustSamples`,
 *     `kFeedbackDiscoveryExhausted`, `FeedbackDiscoveryState.EXHAUSTED`,
 *     `g_feedback_rearm_count`, `g_feedback_stable_count`,
 *     `g_feedback_distress_count`, `g_reservoir_trend_window`,
 *     `kTrendWindowSize`, `"Feedback trust lost"`,
 *     `"Feedback discovery exhausted"`. A qualified-token census: the bare
 *     word `EXHAUSTED` is NOT swept (`ErrorCode.SKIP_ALL_EXHAUSTED` in
 *     `PlaybackCoordinator.kt` is an unrelated enrichment-governor symbol
 *     and must survive untouched).
 * (b) **`onStreamStallChanged` survival census** — the Risen Wire Gate 6
 *     stall-visibility callback (statement-adjacent to every struck
 *     `setProducerStarving` call site, but structurally independent of it)
 *     survives in `PacedStreamingSession.kt`: the field declaration plus at
 *     least four surviving `?.invoke(` call sites (the four the brief names
 *     by old line number, though this pin locates by signature, never by
 *     line).
 * (c) **Diagnostics-array length unchanged (zero renumber)** — native
 *     `kDiagArrayLength` and Kotlin `DIAG_ARRAY_LENGTH` both now read 38 (37 plus the
 *     packet-clamp witness APPENDED at index 35 by the Shaped Bit native fixup gate, A6, and the DVC clamp count at index 36 by Even Interval G-CLIP; no index renumbered);
 *     `DIAG_FEEDBACK_TRUSTED` and `DIAG_FEEDBACK_CONVERGENCE` still read the
 *     same 24/25 indices they held before this rite — no struck symbol was
 *     ever diag-array-wired, so no index may have shifted.
 */
class StickyFollowerSourceGrepTest {

    // ─── Source readers ───────────────────────────────────────────────────

    /** Reads a production source file by two-path fallback (module root vs.
     *  `app/` root, whichever the working directory is), CRLF-normalised.
     *  Mirrors [MeasuredIdleSourceGrepTest]'s reader. */
    private fun readSource(relPath: String, notFoundName: String): String {
        val paths = listOf(
            "app/src/main/$relPath",
            "src/main/$relPath",
        )
        return paths.asSequence()
            .map { File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("$notFoundName not found — check working directory is project/module root.")
    }

    /** Resolves the `app/src/main` root by the same two-path fallback as
     *  [readSource], for the recursive sweep in pin (a). */
    private fun mainRoot(): File {
        val candidates = listOf(File("app/src/main"), File("src/main"))
        return candidates.firstOrNull { it.isDirectory }
            ?: error("app/src/main not found — check working directory is project/module root.")
    }

    private val cppSource: String by lazy { readSource("cpp/usb_iso_transport.cpp", "usb_iso_transport.cpp") }
    private val harnessSource: String by lazy { readSource("cpp/test/usb_iso_integrity_tests.cpp", "usb_iso_integrity_tests.cpp") }
    private val pacedSource: String by lazy { readSource("java/com/voxmachinaaudio/player/engine/session/PacedStreamingSession.kt", "PacedStreamingSession.kt") }
    private val bridgeSource: String by lazy { readSource("java/com/voxmachinaaudio/player/audio/UsbIsoJniBridge.kt", "UsbIsoJniBridge.kt") }

    /** Every source file under `app/src/main`, recursively — the whole-of-main
     *  sweep the standing discipline demands (not a curated subset). Filtered
     *  to text source extensions only (skips binary/drawable/asset trees). */
    private val allMainSourceFiles: List<File> by lazy {
        mainRoot().walkTopDown()
            .filter { it.isFile }
            .filter { it.extension in setOf("kt", "cpp", "h", "hpp", "cc") }
            .toList()
    }

    // ─── (a) struck-symbol census across the whole of app/src/main ────────

    /**
     * TA1 (what tested): none of the fourteen struck tokens survives, as a
     *   non-comment occurrence, anywhere under `app/src/main` (recursive,
     *   every `.kt`/`.cpp`/`.h`/`.hpp`/`.cc` file — not a curated list).
     *
     * TA2 (user-observable): a survivor is a dead symbol left wired into a
     *   live code path (or, for the string literals, a log/diagnostic line
     *   still narrating a trust-loss event that can no longer occur under
     *   the one-way latch) — exactly the defect the standing "sweep all of
     *   main before Veritas" discipline exists to catch before self-cert.
     *
     * TA3 (semantics): campaign doc §2c/§2d/§2e; frozen spec S1/S3/S4/S7;
     *   brief §"New StickyFollowerSourceGrepTest.kt".
     */
    @Test
    fun `no struck symbol survives outside a comment anywhere under app src main`() {
        val struckTokens = listOf(
            "LoseFeedbackTrustLocked",
            "g_producer_starving",
            "nativeSetProducerStarving",
            "kMaxDiscoveryRearms",
            "kStableTrustSamples",
            "kFeedbackDiscoveryExhausted",
            "FeedbackDiscoveryState.EXHAUSTED",
            "g_feedback_rearm_count",
            "g_feedback_stable_count",
            "g_feedback_distress_count",
            "g_reservoir_trend_window",
            "kTrendWindowSize",
            "\"Feedback trust lost\"",
            "\"Feedback discovery exhausted\"",
        )

        val files = allMainSourceFiles
        assertTrue("expected to find source files under app/src/main; found none", files.isNotEmpty())

        val offenders = mutableListOf<String>()
        for (file in files) {
            val text = file.readText().replace("\r\n", "\n")
            val stripped = stripCommentLines(text)
            for (token in struckTokens) {
                val count = stripped.split(token).size - 1
                if (count > 0) {
                    offenders += "${file.path}: '$token' survives $count time(s) outside a comment"
                }
            }
        }

        assertTrue(
            "struck-symbol sweep found ${offenders.size} survivor(s) under app/src/main:\n" +
                offenders.joinToString("\n"),
            offenders.isEmpty(),
        )
    }

    /**
     * TA1 (what tested): the bare word `EXHAUSTED` (unqualified) is
     *   deliberately NOT part of the census above — `ErrorCode
     *   .SKIP_ALL_EXHAUSTED` (`PlaybackCoordinator.kt`, the enrichment
     *   governor) is an unrelated symbol this rite must not touch. This pin
     *   confirms that symbol specifically still exists, i.e. this rite did
     *   not (over-eagerly) strike it.
     *
     * TA2 (user-observable): an over-broad strike of the bare `EXHAUSTED`
     *   token would silently remove an unrelated enrichment-governor error
     *   code, a cross-feature regression this rite must never cause.
     *
     * TA3 (semantics): brief §"New StickyFollowerSourceGrepTest.kt" —
     *   "the bare word, NOT the qualified EXHAUSTED tokens... unrelated and
     *   STAYS".
     */
    @Test
    fun `the unrelated SKIP_ALL_EXHAUSTED enrichment governor symbol survives untouched`() {
        val coordinatorFile = allMainSourceFiles.firstOrNull { it.name == "PlaybackCoordinator.kt" }
        assertTrue("PlaybackCoordinator.kt not found under app/src/main", coordinatorFile != null)
        val stripped = stripCommentLines(coordinatorFile!!.readText().replace("\r\n", "\n"))
        assertTrue(
            "PlaybackCoordinator.kt must still contain 'SKIP_ALL_EXHAUSTED' — unrelated to " +
                "this rite's struck FeedbackDiscoveryState.EXHAUSTED and must not be touched",
            stripped.contains("SKIP_ALL_EXHAUSTED"),
        )
    }

    // ─── (b) onStreamStallChanged survival census ──────────────────────────

    /**
     * TA1 (what tested): `PacedStreamingSession.kt` still declares the
     *   `onStreamStallChanged` callback field and still invokes it at no
     *   fewer than TWELVE sites — the current production count. ANY drop
     *   is a regression (Scrutator Wave-2 P1: the prior `>= 4` bar left
     *   eight sites of headroom, so removing one of the four sites
     *   co-located with a struck `setProducerStarving` call — the
     *   highest-risk removal — was invisible). Located by signature,
     *   never by line number.
     *
     * TA2 (user-observable): `onStreamStallChanged` is the Risen Wire Gate 6
     *   stall-visibility signal into the NowPlaying UI, live for every
     *   session regardless of feedback trust. A strike that collaterally
     *   removed it (mistaking it for part of the co-located
     *   `setProducerStarving` call) would silently blind that UI surface —
     *   the exact seam risk the brief calls out by name.
     *
     * TA3 (semantics): brief §S4 SEAM note; campaign doc §2d; Risen Wire
     *   Gate 6.
     */
    @Test
    fun `onStreamStallChanged survives with its field declaration and all twelve invoke sites`() {
        val stripped = stripCommentLines(pacedSource)

        assertTrue(
            "PacedStreamingSession.kt must still declare the onStreamStallChanged field",
            stripped.contains("onStreamStallChanged: ((stalled: Boolean) -> Unit)?"),
        )

        val invokeToken = "onStreamStallChanged?.invoke("
        val invokeCount = stripped.split(invokeToken).size - 1
        assertTrue(
            "PacedStreamingSession.kt must invoke onStreamStallChanged at least 12 times " +
                "(the current production count; ANY drop is a regression that could blind the " +
                "Risen Wire Gate 6 stall UI — the four sites co-located with the struck " +
                "setProducerStarving calls are the highest-risk removal) — found $invokeCount",
            invokeCount >= 12,
        )
    }

    /**
     * TA1 (what tested): no `setProducerStarving` call (native JNI bridge or
     *   Kotlin wrapper) survives anywhere in `PacedStreamingSession.kt`.
     *
     * TA2 (user-observable): a surviving call site would invoke a JNI
     *   external function this rite struck end-to-end (`UsbIsoJniBridge.kt`
     *   / `NativeUsbByteSink.kt`), which would fail to link.
     *
     * TA3 (semantics): brief §S4.
     */
    @Test
    fun `no setProducerStarving call survives in PacedStreamingSession`() {
        val stripped = stripCommentLines(pacedSource)
        assertEquals(
            "PacedStreamingSession.kt must contain no 'setProducerStarving(' call",
            0, stripped.split("setProducerStarving(").size - 1,
        )
    }

    /**
     * TA1 (what tested): the two textual enforcers of the
     *   `g_bytes_per_frame >= 1` invariant BOTH survive in
     *   `usb_iso_transport.cpp` at `nativeOpenIsoOutput` — the reachable
     *   fail-close (`if (bytes_per_frame <= 0)` refuses the open) and the
     *   S8 belt-and-braces clamp on the JNI-param assignment
     *   (`g_bytes_per_frame = std::max(1, (int)bytes_per_frame)`), matched
     *   by their production-unique signatures (NOT the harness setter's
     *   `std::max(1, raw)`, which lives in the same file).
     *
     * TA2 (user-observable): the window-cap division
     *   `g_max_packet_size / g_bytes_per_frame` in
     *   `ComputeNextIsoPacketLengthLocked` has NO guard of its own — it
     *   trusts the open-time invariant; if both enforcers were removed a
     *   zero frame size would divide-by-zero and crash the transport.
     *
     * TA3 (semantics): Scrutator Wave-2 P1 replaced the prior RUNTIME pin,
     *   a phantom — it drove `TestHarness_SetBytesPerFrame`, which carries
     *   its own `std::max` clamp, so it could never inject a raw 0 and
     *   passed even with the production clamp removed. The guard is
     *   provably unreachable in production (the fail-close fires first),
     *   so a source-grep presence check is the correct pin. Campaign doc
     *   §2f.1 S8, D-PF-5.
     */
    @Test
    fun `the bytes_per_frame divide-by-zero invariant keeps both its open-time enforcers`() {
        val stripped = stripCommentLines(cppSource)
        assertTrue(
            "usb_iso_transport.cpp must fail-close the open on a non-positive " +
                "bytes_per_frame (the reachable divide-by-zero protection)",
            stripped.contains("if (bytes_per_frame <= 0)"),
        )
        assertTrue(
            "usb_iso_transport.cpp must keep the S8 std::max(1, (int)bytes_per_frame) " +
                "clamp on the g_bytes_per_frame open-time assignment (belt-and-braces " +
                "behind the fail-close; distinct from the harness setter's std::max(1, raw))",
            stripped.contains("g_bytes_per_frame = std::max(1, (int)bytes_per_frame)"),
        )
    }

    // ─── (c) diagnostics-array length unchanged (zero renumber) ───────────

    /**
     * TA1 (what tested): native `kDiagArrayLength` and Kotlin
     *   `DIAG_ARRAY_LENGTH` both now declare `37` (appended witnesses: index 35 packet clamp, Shaped Bit A6; index 36 DVC clamp, Even Interval G-CLIP); the two surviving
     *   feedback-trust diagnostic indices, `DIAG_FEEDBACK_TRUSTED` and
     *   `DIAG_FEEDBACK_CONVERGENCE`, still read `24` and `25` respectively
     *   — the exact values they held before this rite.
     *
     * TA2 (user-observable): a shifted or renumbered diagnostics array
     *   silently desyncs the Kotlin-side diagnostics reader from the
     *   native-side writer (a struck symbol was never diag-array-wired, so
     *   no legitimate change should ever touch these values) — the field
     *   crash-log / on-screen diagnostics panel would then read the wrong
     *   counter under the wrong label.
     *
     * TA3 (semantics): brief §S7 "ZERO renumber"; Logis/Juris re-flight
     *   confirmation that no struck symbol was ever diag-array-wired.
     */
    @Test
    fun `diagnostics array length and surviving feedback indices are unchanged`() {
        val strippedCpp = stripCommentLines(cppSource)
        assertEquals(
            "usb_iso_transport.cpp must declare 'kDiagArrayLength' as 38 exactly once",
            1, strippedCpp.split("kDiagArrayLength              = 38").size - 1,
        )

        val strippedBridge = stripCommentLines(bridgeSource)
        assertEquals(
            "UsbIsoJniBridge.kt must declare 'DIAG_ARRAY_LENGTH' as 38 exactly once",
            1, strippedBridge.split("DIAG_ARRAY_LENGTH             = 38").size - 1,
        )
        assertTrue(
            "UsbIsoJniBridge.kt must declare DIAG_FEEDBACK_TRUSTED = 24 (unchanged index)",
            strippedBridge.contains("DIAG_FEEDBACK_TRUSTED          = 24"),
        )
        assertTrue(
            "UsbIsoJniBridge.kt must declare DIAG_FEEDBACK_CONVERGENCE = 25 (unchanged index)",
            strippedBridge.contains("DIAG_FEEDBACK_CONVERGENCE      = 25"),
        )
    }

    // ─── (d) harness accessors: struck ones gone, survivors kept ──────────

    /**
     * TA1 (what tested): `TestHarness_GetFeedbackRearmCount` and
     *   `TestHarness_GetFeedbackStableCount` are struck from the native
     *   gtest harness declaration surface; `TestHarness_GetFeedbackTrusted`,
     *   `TestHarness_GetFeedbackConvergenceCount`,
     *   `TestHarness_GetFeedbackSmoothedHz`, and
     *   `TestHarness_GetFeedbackAnomalyStreak` all survive.
     *
     * TA2 (user-observable): a struck accessor left declared (with its
     *   backing field also struck) fails the native build outright; a
     *   collaterally-struck survivor accessor would silently blind a pin
     *   this rite's own gtest additions (and the pre-existing decode/
     *   discovery/convergence cases) depend on.
     *
     * TA3 (semantics): brief §"HARNESS + PINS" first bullet.
     */
    @Test
    fun `struck harness accessors are gone and surviving accessors remain declared`() {
        val stripped = stripCommentLines(harnessSource)
        for (struck in listOf("TestHarness_GetFeedbackRearmCount", "TestHarness_GetFeedbackStableCount")) {
            assertEquals(
                "usb_iso_integrity_tests.cpp must contain no '$struck'",
                0, stripped.split(struck).size - 1,
            )
        }
        for (survivor in listOf(
            "TestHarness_GetFeedbackTrusted",
            "TestHarness_GetFeedbackConvergenceCount",
            "TestHarness_GetFeedbackSmoothedHz",
            "TestHarness_GetFeedbackAnomalyStreak",
        )) {
            assertTrue(
                "usb_iso_integrity_tests.cpp must still declare '$survivor'",
                stripped.contains(survivor),
            )
        }
    }

    // ─── Helpers (mirrors MeasuredIdleSourceGrepTest / SingleLifecycleSourceGrepTest) ──

    /** Blanks lines whose trimmed text begins with `*` or `//` (KDoc body
     *  lines and line comments; also covers C++ `//` line comments). Mirrors
     *  [MeasuredIdleSourceGrepTest]. */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }
}
