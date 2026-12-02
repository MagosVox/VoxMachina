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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Undivided Claim — Gate 2 (§19/§20). Source-pin regression net for
 * [Uac2StreamConfigurator]'s Sub-1′ (bounded-margin timeout) and Sub-3 (diagnostic truth)
 * fixes.
 *
 * Behavioral proof of Sub-1′'s bounded-contention-absorption property lives in
 * `AcControlThreadTest` (engine.usb) — it exercises the real [AcFunnel]/[AcControlThread]
 * seam against the exact per-site timeout formulas this file pins production to. This file
 * additionally proves, by source-inspection (same discipline as
 * `SynchronousCrossingT14GateTest`, which documents the same FR-1 friction: the transfer
 * bodies here take a live `UsbDevice`/`UsbDeviceConnection` directly — not the injectable-IO
 * idiom — so [Uac2StreamConfigurator.configurePreOpen]'s selector/SET_CUR bodies cannot be
 * driven end-to-end on pure JVM without Mockito/Robolectric):
 *
 *  1. All four pre-open funnel sites carry the shared contention-margin constant (Sub-1′,
 *     no site left at G1's zero-slack sizing — §20's Logis [P1]).
 *  2. The selector and SET_CUR throw sites branch on a funnel-unavailable flag set ONLY
 *     inside `onUnavailable`, never inside the completed-block branch (Sub-3).
 *  3. The selector site's cross-thread `issuedOut`/`failedOut` reads happen ONLY in the
 *     completed (non-funnel-unavailable) branch — never in the funnel-unavailable branch,
 *     which is the torn-read fix (§20) that lets the campaign avoid `@Volatile` locals
 *     (illegal on Kotlin locals) or a shared-signature `AcFunnel.run` change.
 *  4. Both throw sites emit textually distinct messages for "AC-funnel unavailable" vs
 *     "rejected by device" — never-blame-hardware (the defect this gate cures: mislabeling
 *     internal contention as a device fault).
 *
 * Rite of the Reported Rate (G1) touched test: the INV-RR ids in its TA3 line are the
 * invariants of `memory/completed/campaign_rite_of_the_reported_rate.md` §6.
 */
class Uac2StreamConfiguratorG2Test {

    private val source: String by lazy { readConfiguratorSource() }

    private fun readConfiguratorSource(): String {
        val paths = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/engine/session/Uac2StreamConfigurator.kt",
            "src/main/java/com/voxmachinaaudio/player/engine/session/Uac2StreamConfigurator.kt",
        )
        return paths.asSequence()
            .map { File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("Uac2StreamConfigurator.kt not found on any known path.")
    }

    /** Collapses all runs of whitespace (including newlines) to a single space, so
     *  source-pin assertions survive incidental reformatting/line-wrap drift. */
    private fun String.normalized(): String = replace(Regex("\\s+"), " ").trim()

    // ─── Sub-1′ — all four pre-open funnel sites carry the contention margin ──────

    @Test
    fun `AC_FUNNEL_CONTENTION_MARGIN_MS constant is declared internal as 900L`() {
        // `internal` (not `private`): shared with the fifth funnel site in
        // SessionCreationDispatcher (G2 fixup — Scrutator/Interrogus [P0]).
        assertTrue(
            "shared contention-margin constant must exist and be internal (Sub-1′ / fixup)",
            source.contains("internal const val AC_FUNNEL_CONTENTION_MARGIN_MS = 900L"),
        )
    }

    // ─── G2 fixup — the FIFTH pre-open funnel site (provisional SET_CUR probe) ──────

    @Test
    fun `provisional SET_CUR probe in SessionCreationDispatcher carries the contention margin`() {
        // Scrutator + Adnector Interrogus gate-close [P0]: the UAC2_PROVISIONAL pre-session
        // SET_CUR at SessionCreationDispatcher.kt:~1561 is the fifth pre-open AC-funnel site on
        // the same executor/contention as the four in this file. It was left zero-slack (1000L)
        // in the initial G2 build — a spurious timeout there silently reclassifies to baseline
        // rate (wrong-rate playback = fidelity violation). Pin it to the shared margin.
        val paths = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt",
            "src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt",
        )
        val scd = paths.asSequence().map { File(it) }.firstOrNull { it.exists() }
            ?.readText()?.replace("\r\n", "\n")
            ?: error("SessionCreationDispatcher.kt not found on any known path.")
        val n = scd.normalized()
        // Gate 3 (§24): own SET_CUR + worst prior selector (1000 × device-MAX selectorControls,
        // Scrutator-Primus [P2] N_out hardening) + worst prior SET_CUR (OPTIONAL-cascade,
        // conservative) + one HVC bracket margin. Behavioral proof of the budget's sufficiency is
        // in AcControlThreadTest (`G3 provisional-probe budget absorbs prior selector+SET_CUR...`).
        assertTrue(
            "probe must budget on the device-MAX selector depth (currentProfiles.maxOfOrNull) — Gate 3 §24 / SP [P2]",
            n.contains("currentProfiles.maxOfOrNull { it.selectorControls.size }"),
        )
        assertTrue(
            "probe must still carry the HVC-bracket margin",
            n.contains("Uac2StreamConfigurator.AC_FUNNEL_CONTENTION_MARGIN_MS"),
        )
    }

    @Test
    fun `selector funnel timeout carries the contention margin`() {
        assertTrue(
            "selector site must be sized own-worst-case (1000ms x selectorCount) + margin (§19/§20 Sub-1′)",
            source.normalized().contains(
                "val selectorTimeoutMs = 1000L * profile.selectorControls.size.coerceAtLeast(1) + " +
                    "AC_FUNNEL_CONTENTION_MARGIN_MS",
            ),
        )
    }

    @Test
    fun `SET_CUR funnel timeout carries the contention margin`() {
        assertTrue(
            "SET_CUR site must be sized 1000ms + margin (§19/§20 Sub-1′)",
            source.contains("timeoutMs = 1000L + AC_FUNNEL_CONTENTION_MARGIN_MS"),
        )
    }

    @Test
    fun `clock readback funnel timeout carries the contention margin — no longer zero-slack`() {
        assertTrue(
            "readback site must be sized 250ms + margin — G1 left this at zero-slack " +
                "250ms, the quiet-garble path §20 flags",
            source.contains("timeoutMs = 250L + AC_FUNNEL_CONTENTION_MARGIN_MS"),
        )
    }

    @Test
    fun `clock-valid poll funnel timeout carries the contention margin — poll is NOT exempt`() {
        assertTrue(
            "poll site must be sized budget + transfer-margin + contention-margin — §20 " +
                "explicitly refutes the 'poll already spent its budget' exemption premise",
            source.contains(
                "timeoutMs = CLOCK_VALID_POLL_BUDGET_MS + 250L + AC_FUNNEL_CONTENTION_MARGIN_MS",
            ),
        )
    }

    @Test
    fun `no pre-open funnel site is left at a bare unmargined literal timeout`() {
        // Regression guard: every runOnAc.run at a pre-open site must reference the
        // contention-margin constant, not a raw literal (which would silently regress a
        // future edit back to G1's zero-slack sizing).
        val siteTimeoutLines = Regex("timeoutMs\\s*=[^,\\n]*").findAll(source)
            .map { it.value }
            .filter { it.contains("AC_FUNNEL_CONTENTION_MARGIN_MS") || it.contains("selectorTimeoutMs") }
            .toList()
        assertEquals(
            "expected exactly 4 pre-open funnel timeout expressions carrying the margin " +
                "(selector via selectorTimeoutMs, SET_CUR, readback, poll) — found: $siteTimeoutLines",
            4, siteTimeoutLines.size,
        )
    }

    // ─── Sub-3 — funnel-unavailable vs genuine-device-reject diagnostic truth ─────

    @Test
    fun `selector onUnavailable sets selectorFunnelUnavailable — flag written nowhere else`() {
        val assignments = Regex("selectorFunnelUnavailable\\s*=\\s*true").findAll(source).count()
        assertEquals(
            "selectorFunnelUnavailable must be set to true in exactly one place " +
                "(the onUnavailable lambda) — a second write site would defeat the " +
                "single-writer race-free contract",
            1, assignments,
        )
        assertTrue(
            "the sole write must be inside the runOnAc onUnavailable lambda",
            source.normalized().contains(
                "onUnavailable = { selectorFunnelUnavailable = true; false },",
            ),
        )
    }

    @Test
    fun `selector throw sites branch on selectorFunnelUnavailable before reading issuedOut failedOut`() {
        val ifIdx = source.indexOf("if (selectorFunnelUnavailable) {")
        assertTrue("selector must branch on selectorFunnelUnavailable", ifIdx >= 0)
        val ifOpenBrace = source.indexOf('{', ifIdx)
        val ifCloseBrace = findMatchingBrace(source, ifOpenBrace)
        val funnelUnavailableBranch = source.substring(ifIdx, ifCloseBrace)

        // The outer if's matching close brace must be immediately followed by ` else {` —
        // the genuine-completion arm — not fall straight through (else this branch has no
        // sibling and the structural claim below is meaningless).
        val elseIdx = ifCloseBrace + 1
        assertTrue(
            "the outer if (selectorFunnelUnavailable) must be followed by an else arm",
            source.substring(elseIdx, elseIdx + 20).trimStart().startsWith("else {"),
        )
        val outerElseOpenBrace = source.indexOf('{', elseIdx)

        // CROSS-THREAD READ FIX (§20): issuedOut[0]/failedOut[0] must NEVER be read inside
        // the funnel-unavailable branch — the task may still be running past the timeout.
        assertFalse(
            "funnel-unavailable branch must never read issuedOut[0] (torn-read hazard)",
            funnelUnavailableBranch.contains("issuedOut[0]"),
        )
        assertFalse(
            "funnel-unavailable branch must never read failedOut[0] (torn-read hazard)",
            funnelUnavailableBranch.contains("failedOut[0]"),
        )

        // The completed branch (the outer else, through its own closing brace) DOES read
        // them — happens-before via a completed future.get().
        val outerBraceEnd = findMatchingBrace(source, outerElseOpenBrace)
        val completedBranch = source.substring(outerElseOpenBrace, outerBraceEnd)
        assertTrue(
            "the completed branch must read issuedOut[0] after future.get() completes (happens-before)",
            completedBranch.contains("issuedOut[0]"),
        )
        assertTrue(
            "the completed branch must read failedOut[0] after future.get() completes (happens-before)",
            completedBranch.contains("failedOut[0]"),
        )
    }

    /** Walks forward from [openBraceIdx] (which must index a `{`) to its matching `}`. */
    private fun findMatchingBrace(text: String, openBraceIdx: Int): Int {
        require(text[openBraceIdx] == '{')
        var depth = 0
        var i = openBraceIdx
        while (i < text.length) {
            when (text[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        error("unbalanced braces from index $openBraceIdx")
    }

    /**
     * TA1: Reads the `Uac2StreamConfigurator` source; asserts the clock-selector REQUIRED-abort
     *   funnel-unavailable message attributes to AC-control-thread contention ("NOT a device
     *   rejection"), that the selector's genuine-reject message keeps its
     *   `SET_CUR(CS_CLOCK_SELECTOR_CONTROL) failed — REQUIRED behavior, rejected by device` text,
     *   and that the two message families sit at distinct source locations.
     * TA2: When playback is aborted before the stream opens because a UAC2 DAC could not be
     *   switched to the clock the track needs, a delay inside the Engine is never reported to the
     *   listener or tester as a refusal by the DAC.
     * TA3: Rite of the Undivided Claim G2 (`memory/completed/campaign_rite_of_the_undivided_claim.md`,
     *   G2 invariant INV-M, diagnostic truth: a funnel-timeout is never reported as "rejected by
     *   device"; commit `b7cf5ba96`), the funnel-unavailable distinction (item 4 of this class's
     *   KDoc: never blame hardware for internal contention).
     */
    @Test
    fun `selector throw messages distinguish AC-funnel unavailability from a genuine device reject`() {
        assertTrue(
            "funnel-unavailable REQUIRED-abort message must attribute to AC-control-thread " +
                "contention/timeout, never to the device",
            source.normalized().contains(
                "\"SET_CUR(CS_CLOCK_SELECTOR_CONTROL) unavailable — \" + " +
                    "\"AC-control-thread contention/timeout, NOT a device \" + " +
                    "\"rejection; REQUIRED behavior aborts pre-open\"",
            ),
        )
        assertTrue(
            "the selector's genuine-reject REQUIRED-abort message keeps the " +
                "'SET_CUR(CS_CLOCK_SELECTOR_CONTROL) failed — REQUIRED behavior, rejected by device' text " +
                "(the rate site's 'the USB device' wording is pinned in the next throw-site test)",
            source.normalized().contains(
                "\"SET_CUR(CS_CLOCK_SELECTOR_CONTROL) failed — \" + " +
                    "\"REQUIRED behavior, rejected by device \" +",
            ),
        )
        val unavailableMsgIdx = source.indexOf("AC-control-thread contention/timeout, NOT a device")
        val rejectedMsgIdx = source.indexOf("REQUIRED behavior, rejected by device")
        assertTrue("both message families must be present", unavailableMsgIdx >= 0 && rejectedMsgIdx >= 0)
        assertTrue(
            "the two message families must be textually distinct locations — never both possible " +
                "for the same event (never-blame-hardware)",
            unavailableMsgIdx != rejectedMsgIdx,
        )
    }

    @Test
    fun `SET_CUR onUnavailable sets setCurFunnelUnavailable — flag written nowhere else`() {
        val assignments = Regex("setCurFunnelUnavailable\\s*=\\s*true").findAll(source).count()
        assertEquals(
            "setCurFunnelUnavailable must be set to true in exactly one place " +
                "(the SET_CUR onUnavailable lambda)",
            1, assignments,
        )
        assertTrue(
            "the sole write must be inside the SET_CUR runOnAc onUnavailable lambda",
            source.normalized().contains(
                "onUnavailable = { setCurFunnelUnavailable = true; -1 },",
            ),
        )
    }

    /**
     * TA1: Reads the `Uac2StreamConfigurator` source; asserts the REQUIRED-throw gate is followed
     *   by a `setCurFunnelUnavailable` branch, that the funnel-unavailable message attributes to
     *   AC-control-thread contention, and that the genuine-reject message carries the
     *   TRANSFER_REFUSED kind marker and the 'rejected by the USB device' wording.
     * TA2: A UAC2 DAC that really rejects the rate gets the 'refused the sample rate request' E06
     *   banner; a timeout caused by another control request on the same device at the same
     *   moment is never told to the listener as a DAC refusal.
     * TA3: INV-RR-1.4 (copy truth on the UAC2 throw sites; no new user-visible string) and the
     *   funnel-unavailable distinction of the Rite of the Undivided Claim G2 (commit
     *   `b7cf5ba96`).
     */
    @Test
    fun `REQUIRED SET_CUR throw site branches on setCurFunnelUnavailable with distinct messages`() {
        val gateIdx = source.indexOf("if (shouldThrowRequired(quirkProfile.setCurBehavior, setCurSucceeded)) {")
        assertTrue("REQUIRED-throw gate must exist", gateIdx >= 0)
        val branchIdx = source.indexOf("if (setCurFunnelUnavailable) {", gateIdx)
        assertTrue(
            "REQUIRED-throw site must branch on setCurFunnelUnavailable shortly after the gate",
            branchIdx in gateIdx..(gateIdx + 800),
        )

        assertTrue(
            "funnel-unavailable branch message must attribute to AC-control-thread contention/timeout",
            source.contains("\"SET_CUR unavailable — AC-control-thread contention/timeout, NOT a \" +"),
        )
        // Rite of the Reported Rate (G1): the genuine-reject message now carries the
        // TRANSFER_REFUSED kind marker between "SET_CUR failed" and the pre-G2 wording, which
        // now says "the USB device" (one E06 vocabulary across both UAC paths).
        assertTrue(
            "genuine-reject branch message must carry the pre-G2 reject wording (\"the USB device\", G1 copy pass) behind the kind marker",
            source.contains("\"SET_CUR failed \${SetCurRefusalKind.TRANSFER_REFUSED.marker} — REQUIRED behavior, \" +") &&
                source.contains("\"rejected by the USB device (rc=\$setCurResultCode) at \${spec.sampleRateHz} Hz\""),
        )
    }

    @Test
    fun `setCurResultCode is read for the throw message regardless of branch — no torn-read hazard there`() {
        // setCurResultCode is the direct return VALUE of runOnAc.run (happens-before via
        // future.get(), or the onUnavailable literal -1) — not a shared out-param write —
        // so, unlike issuedOut/failedOut, it carries no torn-read hazard in either branch.
        val gateIdx = source.indexOf("if (shouldThrowRequired(quirkProfile.setCurBehavior, setCurSucceeded)) {")
        val gateEnd = findMatchingBrace(source, source.indexOf('{', gateIdx))
        val gateBody = source.substring(gateIdx, gateEnd)
        val occurrences = Regex("rc=" + Regex.escape("\$setCurResultCode")).findAll(gateBody).count()
        assertEquals(
            "setCurResultCode must be reported in both the funnel-unavailable and " +
                "genuine-reject throw messages",
            2, occurrences,
        )
    }
}
