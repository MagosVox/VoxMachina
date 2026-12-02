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

package com.voxmachinaaudio.player.heretical.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Truthful Tier — Gate A ABI guard for the AAudio `aaudio_sharing_mode_t` constants.
 *
 * ## Why this exists
 *
 * The NDK `aaudio.h` enum (declaration order, no initializers) is
 * `AAUDIO_SHARING_MODE_EXCLUSIVE = 0`, `AAUDIO_SHARING_MODE_SHARED = 1`. The codebase previously had
 * these INVERTED in the Kotlin layer and the C++ host-test stubs (`EXCLUSIVE = 1, SHARED = 0`), while
 * device C++ linked the real (correct) NDK header. Because the JNI returns the raw NDK value
 * unremapped, the Kotlin reinterpretation flipped every tier label AND the Native/Granted posture.
 * The host-test stubs were inverted to MATCH the Kotlin convention, so no host test could catch it
 * (the fake encoded the bug). This guard pins BOTH layers to the spec value so the convention can
 * never silently re-invert.
 *
 * Direct sibling of [RealizedConcordAbiTest], which guards the analogous FORMAT-constant transposition.
 *
 * ## Assertions
 * §1  Kotlin constant values (pure, compile-time inlined — no native clinit).
 * §2  C++ host-test sharing-mode stub matches the NDK spec AND carries no inverted assertion.
 * §3  The diagnostics no-AAudio-session sentinel default is -1, distinct from every real tier.
 * §4  The AudioTrack-path sentinels are spec-SHARED (1), never spec-EXCLUSIVE (0).
 * §5  The factory posture-mapping (EXCLUSIVE→Granted, SHARED→Native) — source-structural, INV-A1.
 * §6  The AdvDiag "Sharing Mode" row derives its label from live posture, not the frozen int (INV-B2).
 * §7  The C++ host-test stream-state stubs (PAUSED=6, STOPPED=10) match the NDK spec.
 *
 * ## Attestation (attestation.TA1/TA2/TA3)
 *
 * **TA1 — what is tested:** the AAudio sharing-mode and stream-state constants, the no-session and
 * AudioTrack sentinels, the factory posture-mapping, and the AdvDiag row derivation are all pinned to
 * the NDK `AAudio.h` spec across BOTH the Kotlin layer and the C++ host-test stubs — and no inverted /
 * off-spec value or stale convention can re-enter silently (each carries a negative assertion).
 *
 * **TA2 — user-observable behavior protected (load-bearing):** a penitent listener's transport-tier
 * witness never lies. A real EXCLUSIVE stream reads "Exclusive" / `PENITENT · GRANTED`; a real SHARED
 * stream reads "Shared" / `PENITENT · NATIVE`; the AdvancedDiagnostics "Sharing Mode" row never
 * contradicts the badge, even across a tier-changing reconnect. The original inverted constant
 * mislabeled EVERY tier and posture — these assertions fail the moment that class of bug re-enters.
 *
 * **TA3 — semantics preserved:** NDK spec grounding (EXCLUSIVE=0/SHARED=1, PAUSED=6/STOPPED=10); the
 * host-stub-must-match-device discipline (a stub that lies is the trap that hid the inversion); and
 * Truthful Tier invariants INV-A1 (tier→posture), INV-A2 (constants = spec, no inverted artifact),
 * INV-A3 (no-session sentinel distinct from real tiers), INV-B2 (badge and row share the live source).
 */
class TruthfulTierSharingModeAbiTest {

    // ── §1: Kotlin constant values (NDK truth) ────────────────────────────────────────────────

    @Test
    fun `NDK-truth EXCLUSIVE constant equals 0`() {
        assertEquals(
            "AAUDIO_SHARING_MODE_EXCLUSIVE must equal 0 per NDK AAudio.h (declared first)",
            0,
            HereticalAAudioSink.AAUDIO_SHARING_MODE_EXCLUSIVE,
        )
    }

    @Test
    fun `NDK-truth SHARED constant equals 1`() {
        assertEquals(
            "AAUDIO_SHARING_MODE_SHARED must equal 1 per NDK AAudio.h (declared second)",
            1,
            HereticalAAudioSink.AAUDIO_SHARING_MODE_SHARED,
        )
    }

    @Test
    fun `sharing-mode constants are distinct`() {
        assertTrue(
            "EXCLUSIVE and SHARED constants must be distinct values",
            HereticalAAudioSink.AAUDIO_SHARING_MODE_EXCLUSIVE !=
                HereticalAAudioSink.AAUDIO_SHARING_MODE_SHARED,
        )
    }

    // ── §2: C++ host-test stub matches the NDK spec (source-structural) ───────────────────────
    //
    // Device builds include the real <aaudio/AAudio.h>; host-GTest builds use the stubs in
    // aaudio_sink.h under `#else` of `#ifndef VOX_AAUDIO_HOST_TEST`. The stub MUST equal the NDK
    // values so host tests model device reality (the prior inverted stub is exactly why no test
    // could catch the device inversion).

    @Test
    fun `cpp host-test stub declares EXCLUSIVE=0 and SHARED=1`() {
        val h = strip(readSource("src/main/cpp/aaudio_sink.h"))
        assertTrue(
            "aaudio_sink.h host-test stub must declare AAUDIO_SHARING_MODE_EXCLUSIVE = 0",
            Regex("""AAUDIO_SHARING_MODE_EXCLUSIVE\s*=\s*0\s*;""").containsMatchIn(h),
        )
        assertTrue(
            "aaudio_sink.h host-test stub must declare AAUDIO_SHARING_MODE_SHARED = 1",
            Regex("""AAUDIO_SHARING_MODE_SHARED\s*=\s*1\s*;""").containsMatchIn(h),
        )
    }

    @Test
    fun `cpp host-test stub carries no inverted assertion`() {
        val h = strip(readSource("src/main/cpp/aaudio_sink.h"))
        assertFalse(
            "aaudio_sink.h must NOT declare the inverted AAUDIO_SHARING_MODE_EXCLUSIVE = 1",
            Regex("""AAUDIO_SHARING_MODE_EXCLUSIVE\s*=\s*1\s*;""").containsMatchIn(h),
        )
        assertFalse(
            "aaudio_sink.h must NOT declare the inverted AAUDIO_SHARING_MODE_SHARED = 0",
            Regex("""AAUDIO_SHARING_MODE_SHARED\s*=\s*0\s*;""").containsMatchIn(h),
        )
    }

    // ── §3: No-AAudio-session sentinel default is -1 (distinct from every real tier) ──────────

    @Test
    fun `diagnostics aaudioSharingMode default is -1 sentinel`() {
        val src = strip(readSource("src/main/java/com/voxmachinaaudio/player/heretical/diagnostics/HereticalDiagnostics.kt"))
        assertTrue(
            "HereticalDiagnosticsSnapshot.aaudioSharingMode default must be -1 (no-AAudio-session " +
                "sentinel) so an uninitialized snapshot never renders as a real tier (0=EXCL,1=SHARED)",
            Regex("""val\s+aaudioSharingMode\s*:\s*Int\s*=\s*-1""").containsMatchIn(src),
        )
    }

    // ── §4: AudioTrack-path sentinels are spec-SHARED (1), never spec-EXCLUSIVE (0) ───────────

    @Test
    fun `audioTrack sharing-mode sentinels are spec SHARED (1)`() {
        for (rel in listOf(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalAudioTrackSink.kt",
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdAudioTrackSink.kt",
        )) {
            val src = strip(readSource(rel))
            assertTrue(
                "$rel: SHARING_MODE_SHARED_SENTINEL must equal 1 (spec SHARED) — not 0 (spec EXCLUSIVE)",
                Regex("""SHARING_MODE_SHARED_SENTINEL\s*=\s*1\b""").containsMatchIn(src),
            )
            assertFalse(
                "$rel: SHARING_MODE_SHARED_SENTINEL must NOT equal 0 (post-flip 0 = spec EXCLUSIVE)",
                Regex("""SHARING_MODE_SHARED_SENTINEL\s*=\s*0\b""").containsMatchIn(src),
            )
        }
    }

    // ── §5: posture-mapping (source-structural — INV-A1, no JNI) ──────────────────────────────
    //
    // The isExclusiveTier → posture branch requires a live native open (JNI), unreachable on the
    // JVM. Pin the mapping structurally (NativePetitionStructuralTest idiom): the predicate keys on
    // the EXCLUSIVE constant (which §1 pins to 0), EXCLUSIVE-tier → PenitentGranted, and the else arm
    // → PenitentNative. Together with §1 this proves INV-A1 (documented intent) without JNI.

    @Test
    fun `factory maps EXCLUSIVE tier to PenitentGranted and SHARED to PenitentNative`() {
        val src = strip(readSource("src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))
        assertTrue(
            "isExclusiveTier must key on AAUDIO_SHARING_MODE_EXCLUSIVE (the constant §1 pins to 0)",
            Regex("""isExclusiveTier\s*=[\s\S]{0,120}?==\s*[\w.]*AAUDIO_SHARING_MODE_EXCLUSIVE""").containsMatchIn(src),
        )
        assertTrue(
            "EXCLUSIVE tier (isExclusiveTier true) must emit PenitentGranted",
            Regex("""if\s*\(\s*isExclusiveTier\s*\)\s*HereticalPosture\.PenitentGranted""").containsMatchIn(src),
        )
        assertTrue(
            "non-EXCLUSIVE tier (else) must emit PenitentNative",
            Regex("""else\s*HereticalPosture\.PenitentNative""").containsMatchIn(src),
        )
    }

    // ── §6: AdvDiag "Sharing Mode" row derives from posture (INV-B2, source-structural) ──────
    //
    // The row label must derive from the LIVE posture (the same source the badge uses), NOT the
    // frozen aaudioSharingMode int — else a tier-changing reconnect makes the row contradict the
    // badge (Truthful Tier [P1-6], Inquisitor-confirmed live lie). A Compose render-path test is not
    // JVM-reachable; pin the derivation structurally (NativePetitionStructuralTest idiom).

    @Test
    fun `advDiag sharing-mode row derives label from posture, not the frozen int`() {
        val src = strip(readSource("src/main/java/com/voxmachinaaudio/player/ui/screens/AdvancedDiagnosticsScreen.kt"))
        assertTrue(
            "sharingModeLabel must derive from snap.posture (live), not the frozen aaudioSharingMode int",
            Regex("""sharingModeLabel\s*=\s*when\s*\(\s*snap\.posture\s*\)""").containsMatchIn(src),
        )
        assertTrue(
            "PenitentGranted (EXCLUSIVE tier) must render \"Exclusive\"",
            Regex("""is\s+HereticalPosture\.PenitentGranted\s*->\s*"Exclusive"""").containsMatchIn(src),
        )
        assertTrue(
            "PenitentNative (SHARED tier) must render \"Shared\"",
            Regex("""is\s+HereticalPosture\.PenitentNative\s*->\s*"Shared"""").containsMatchIn(src),
        )
        assertFalse(
            "the row must NOT key its label on the frozen `snap.aaudioSharingMode` int (reconnect-stale)",
            Regex("""sharingModeLabel\s*=\s*when\s*\(\s*snap\.aaudioSharingMode\s*\)""").containsMatchIn(src),
        )
    }

    // ── §7: C++ host-test stream-state stubs match the NDK spec (source-structural) ──────────
    //
    // The host-test stubs MUST equal the real NDK aaudio_stream_state_t values, or a future host FSM
    // test would assert against a fake that encodes the wrong assumption — the exact trap that hid the
    // sharing-mode inversion. NDK: PAUSED=6, STOPPED=10 (PAUSING=5 and PAUSED=6 are distinct; STOPPING=9
    // and STOPPED=10 are distinct). The prior stub had PAUSED=5/STOPPED=6 (off-spec, inert-but-primed).

    @Test
    fun `cpp host-test stream-state stubs match the NDK spec`() {
        val h = strip(readSource("src/main/cpp/aaudio_sink.h"))
        assertTrue(
            "AAUDIO_STREAM_STATE_PAUSED must be 6 per NDK (5 = PAUSING)",
            Regex("""AAUDIO_STREAM_STATE_PAUSED\s*=\s*6\s*;""").containsMatchIn(h),
        )
        assertTrue(
            "AAUDIO_STREAM_STATE_STOPPED must be 10 per NDK (6 = PAUSED)",
            Regex("""AAUDIO_STREAM_STATE_STOPPED\s*=\s*10\s*;""").containsMatchIn(h),
        )
        assertFalse(
            "AAUDIO_STREAM_STATE_PAUSED must NOT carry the off-spec value 5",
            Regex("""AAUDIO_STREAM_STATE_PAUSED\s*=\s*5\s*;""").containsMatchIn(h),
        )
        assertFalse(
            "AAUDIO_STREAM_STATE_STOPPED must NOT carry the off-spec value 6",
            Regex("""AAUDIO_STREAM_STATE_STOPPED\s*=\s*6\s*;""").containsMatchIn(h),
        )
    }

    // ── helpers (idiom shared with NativePetitionStructuralTest) ─────────────────────────────

    private fun strip(src: String): String {
        val noBlock = src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    private fun repoFile(rel: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f
            dir = dir.parentFile
        }
        return null
    }

    private fun readSource(rel: String): String =
        repoFile(rel)?.readText() ?: throw IllegalStateException("source not found: $rel")
}
