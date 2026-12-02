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

package com.voxmachinaaudio.player.service

import android.app.Service
import android.content.Intent
import org.junit.Assert.assertEquals
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * Rite of the Sealed Breach — G2 (F50): top-level `onStartCommand` init guard.
 *
 * **TA1 — What this tests:**
 * [PlaybackService.onStartCommand], invoked with the service in the uninitialized state
 * (`engine` never assigned, `fullyInitialized == false`), returns [Service.START_NOT_STICKY]
 * and does NOT throw for every engine-backed action
 * (`ACTION_PLAY`/`ACTION_PAUSE`/`ACTION_SKIP_NEXT`/`ACTION_SKIP_PREV`). This is the exact
 * uninitialized window left by the `onCreate` early-return on
 * `ForegroundServiceStartNotAllowedException` (`PlaybackService.kt` ~:1625), which fires
 * `stopSelf(); return` BEFORE `engine = PlaybackEngine(...)` (~:1640) and BEFORE
 * `fullyInitialized = true` (~:3361).
 *
 * **TA2 — User-observable behavior protected:**
 * "A widget/notification PLAY (or PAUSE/SKIP) tap that reaches an FGS-denied,
 * never-fully-initialized service does not crash the process." Before this gate, ACTION_PLAY
 * unconditionally dereferenced `engine.sessionActive.value` in a log line before
 * `requestPlay()`, throwing `UninitializedPropertyAccessException` on a bare lateinit
 * property read — a full process crash reachable by any queued widget/notification tap that
 * lands after a denied foreground start.
 *
 * **TA3 — Preserved semantics:**
 * `memory/proposed/campaign_rite_of_the_sealed_breach.md` §4 G2 — "uninitialized-service
 * no-throw" is the pre-committed test-attestation law for this gate. The guard added is a
 * single top-level `if (!fullyInitialized) { ...; return START_NOT_STICKY }` at the head of
 * `onStartCommand`, chosen over a per-branch `!::engine.isInitialized` guard because
 * `fullyInitialized` (a plain `Boolean`, `PlaybackService.kt:669`) also closes the narrower
 * window where `engine` has been assigned but the rest of `onCreate` has not finished —
 * `::engine.isInitialized` would be `true` in that window and let a half-built engine through
 * (the file's own prior commentary on the TOGGLE branches, now folded into this guard).
 * Every action this service's `onStartCommand` `when` handles (PLAY/PAUSE/SKIP_NEXT/
 * SKIP_PREV/TOGGLE_SHUFFLE/TOGGLE_REPEAT_MODE) is engine-backed, and a null/unrecognized
 * action already falls through to the same `START_NOT_STICKY` return with no side effect —
 * so a single top-level guard strands no action that must legitimately run engine-free.
 *
 * **Approach:** [Robolectric.buildService] constructs the service instance and attaches a
 * Context WITHOUT invoking `onCreate()` — `controller.create()` is deliberately never called,
 * so `engine` remains unassigned and `fullyInitialized` remains its default `false`,
 * replicating the exact post-onCreate-denial state. `onStartCommand` is invoked directly on
 * the constructed-but-uncreated service. Precedent: `PlaybackServiceV1CanaryTest` establishes
 * the `Robolectric.buildService(PlaybackService::class.java)` pattern for this service and the
 * `UnsatisfiedLinkError` → `Assume.assumeNoException` honest-skip convention for native-link
 * gaps on a pure-JVM test classpath. This test never reaches `onCreate`'s native construction
 * path (`engine = PlaybackEngine(...)`), so no native link is exercised — the
 * `UnsatisfiedLinkError` guard is retained defensively only around `Robolectric.buildService`
 * itself, matching the established idiom.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackServiceUninitializedStartCommandGuardTest {

    private fun uninitializedService(): PlaybackService? =
        try {
            // Deliberately do NOT call controller.create() — engine stays unassigned,
            // fullyInitialized stays false.
            Robolectric.buildService(PlaybackService::class.java).get()
        } catch (e: UnsatisfiedLinkError) {
            Assume.assumeNoException(
                "Sealed Breach G2: native library not on test classpath — " +
                    "uninitialized-service guard gate skipped (honest skip, not silent pass).",
                e,
            )
            null
        }

    @Test
    fun `TA1 TA2 TA3 - uninitialized-service PLAY tap does not crash and returns START_NOT_STICKY`() {
        val service = uninitializedService() ?: return
        val result = service.onStartCommand(Intent(PlaybackService.ACTION_PLAY), 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    @Test
    fun `uninitialized-service PAUSE tap does not crash and returns START_NOT_STICKY`() {
        val service = uninitializedService() ?: return
        val result = service.onStartCommand(Intent(PlaybackService.ACTION_PAUSE), 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    @Test
    fun `uninitialized-service SKIP_NEXT tap does not crash and returns START_NOT_STICKY`() {
        val service = uninitializedService() ?: return
        val result = service.onStartCommand(Intent(PlaybackService.ACTION_SKIP_NEXT), 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    @Test
    fun `uninitialized-service SKIP_PREV tap does not crash and returns START_NOT_STICKY`() {
        val service = uninitializedService() ?: return
        val result = service.onStartCommand(Intent(PlaybackService.ACTION_SKIP_PREV), 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    @Test
    fun `uninitialized-service TOGGLE_SHUFFLE tap does not crash and returns START_NOT_STICKY`() {
        val service = uninitializedService() ?: return
        val result = service.onStartCommand(Intent(PlaybackService.ACTION_TOGGLE_SHUFFLE), 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    @Test
    fun `uninitialized-service TOGGLE_REPEAT_MODE tap does not crash and returns START_NOT_STICKY`() {
        val service = uninitializedService() ?: return
        val result = service.onStartCommand(Intent(PlaybackService.ACTION_TOGGLE_REPEAT_MODE), 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
    }

    @Test
    fun `uninitialized-service null-action start does not crash and returns START_NOT_STICKY`() {
        val service = uninitializedService() ?: return
        val result = service.onStartCommand(null, 0, 1)
        assertEquals(Service.START_NOT_STICKY, result)
    }
}
