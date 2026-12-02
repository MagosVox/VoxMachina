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

import org.junit.After
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLog

/**
 * Rite of the Sealed Breach — G3 (F50-sink, root-cause extension added at G2 gate-close):
 * guard the `request*` common sink shared by `onStartCommand` AND the MediaSession transport
 * callbacks (hardware media keys / Bluetooth AVRCP / Android Auto).
 *
 * **TA1 — What this tests:**
 * Each of [PlaybackService.requestPlay], [PlaybackService.requestPause],
 * [PlaybackService.requestStopPlayback], [PlaybackService.requestSkipNext],
 * [PlaybackService.requestSkipPrevious], and [PlaybackService.requestSeekTo], invoked directly
 * on the service in the uninitialized state (`engine`/`_activePipeline`/`audioFocusAdapter`
 * never assigned, `fullyInitialized == false`), returns without throwing AND emits the guard's
 * `Log.w(TAG, "<method>: service not fully initialized, ignoring")` warning. This is the exact
 * window `onStartCommand`'s G2 guard (`PlaybackService.kt` ~:3399) does NOT cover: the
 * MediaSession callbacks wired in `onCreate` (`PlaybackService.kt` ~:1897-1900) call these six
 * methods directly, bypassing `onStartCommand` entirely.
 *
 * **Why assert the log line, not just "no throw" (Logis P0 fix):** `requestStopPlayback`,
 * `requestSkipNext`, and `requestSkipPrevious` dereference their `lateinit` field
 * (`activePipeline.value.{stop,next,previous}()`) *inside* `serviceScope.launch { ... }`
 * (`serviceScope` = `CoroutineScope(SupervisorJob() + Dispatchers.Main + exceptionHandler)`,
 * `PlaybackService.kt:297-303`, where `exceptionHandler` LOGS-AND-SWALLOWS any thrown
 * exception). Under Robolectric's default `LooperMode.PAUSED`, a launched coroutine never runs
 * synchronously inside the test method, and even if it were idled the swallowing handler would
 * eat the `UninitializedPropertyAccessException` — so a bare "did the test method throw?"
 * assertion on those three passes identically whether the guard is present or deleted. It is
 * non-falsifying. The guard's own `Log.w` fires synchronously BEFORE the `launch` (or, if the
 * guard were removed, does NOT fire at all — the method proceeds straight into the launch), so
 * asserting on `ShadowLog` genuinely fails if the guard is deleted: no guard means no warning
 * line, and this test would then observe zero matching entries and fail. `requestPlay`,
 * `requestPause`, and `requestSeekTo` dereference their `lateinit` fields *synchronously*
 * (outside any `launch`), so for those three the existing "does not throw" assertion is already
 * falsifying on its own — the log assertion is added anyway for uniformity across all six
 * cases and because it is the crash-prevention guarantee's PROOF for the async three, while for
 * the synchronous three the guard's benefit is straightforwardly not-crashing.
 *
 * **TA2 — User-observable behavior protected:**
 * "An uninitialized-service transport command arriving via the MediaSession/AVRCP surface
 * (hardware media keys, Bluetooth AVRCP, Android Auto) does not crash the process." Before this
 * gate, `requestPlay`/`requestStopPlayback`/`requestSkipNext`/`requestSkipPrevious` dereferenced
 * `activePipeline.value` (backed by `lateinit _activePipeline`, `PlaybackService.kt` ~:841)
 * and `requestPlay` additionally dereferenced `audioFocusAdapter`
 * (`lateinit`, `PlaybackService.kt` ~:570/1918) with no init guard — a direct synchronous call
 * on an uninitialized service (requestPlay/requestPause/requestSeekTo) throws
 * `UninitializedPropertyAccessException`; the async three (requestStopPlayback/SkipNext/
 * SkipPrevious) would instead have logged-and-swallowed the same exception inside
 * `serviceScope.launch` — no process crash there even pre-guard, but a pointless coroutine
 * launch plus a logged exception on every such tap. The guard is thus (a) the crash-prevention
 * guarantee for the three synchronous methods, and (b) cleanliness — avoiding the wasted
 * launch/logged-exception — for the three async methods.
 *
 * **TA3 — Preserved semantics:**
 * `memory/proposed/campaign_rite_of_the_sealed_breach.md` §4 G3 — "uninitialized-service
 * transport command (MediaSession/AVRCP surface) does not crash" is the pre-committed
 * test-attestation law for this gate. The guard added to each method is the same
 * `if (!fullyInitialized) { Log.w(...); return }` idiom as the G2 `onStartCommand` guard and
 * the existing `onDestroy` `!fullyInitialized` special-case (`PlaybackService.kt` ~:3818). A
 * bare no-op return is safe for all six: a stop/pause/skip/seek/play on a service with no live
 * session has nothing to act on, and grep across `app/src/main` confirms every call site is
 * either the MediaSession callback wiring itself, an `onStartCommand` branch (already behind
 * the G2 top-level guard), or `PlaybackViewModel`'s user-transport routing — no path
 * legitimately calls any of the six pre-init.
 *
 * **Approach:** [Robolectric.buildService] constructs the service instance and attaches a
 * Context WITHOUT invoking `onCreate()` — `controller.create()` is deliberately never called, so
 * `engine`, `_activePipeline`, and `audioFocusAdapter` remain unassigned and `fullyInitialized`
 * remains its default `false`, replicating the exact pre-onCreate-completion / FGS-denial state
 * the MediaSession callbacks could theoretically race against. `request*` methods are invoked
 * directly on the constructed-but-uncreated service (they are ordinary public methods, not
 * requiring an `Intent` dispatch, so no Robolectric service-shadow lifecycle is needed beyond
 * construction). `ShadowLog.getLogs()` captures every `android.util.Log` call on the JVM test
 * classpath (the guard uses `android.util.Log.w` directly, per `PlaybackService.kt:39`'s
 * `import android.util.Log` — confirmed no VoxLog/wrapper indirection), cleared in [tearDown]
 * so each test method observes only its own invocation. Precedent:
 * `PlaybackServiceUninitializedStartCommandGuardTest` establishes the
 * `Robolectric.buildService(PlaybackService::class.java)` pattern for this service and the
 * `UnsatisfiedLinkError` → `Assume.assumeNoException` honest-skip convention for native-link
 * gaps on a pure-JVM test classpath. This test never reaches `onCreate`'s native construction
 * path, so no native link is exercised — the `UnsatisfiedLinkError` guard is retained
 * defensively only around `Robolectric.buildService` itself, matching the established idiom.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlaybackServiceUninitializedRequestSinkGuardTest {

    @After
    fun tearDown() {
        ShadowLog.reset()
    }

    private fun uninitializedService(): PlaybackService? =
        try {
            // Deliberately do NOT call controller.create() — engine, _activePipeline, and
            // audioFocusAdapter stay unassigned, fullyInitialized stays false.
            Robolectric.buildService(PlaybackService::class.java).get()
        } catch (e: UnsatisfiedLinkError) {
            Assume.assumeNoException(
                "Sealed Breach G3: native library not on test classpath — " +
                    "uninitialized-service request* sink guard gate skipped (honest skip, not silent pass).",
                e,
            )
            null
        }

    /**
     * Asserts a `Log.w` entry whose tag/message pair matches the guard's own warning line was
     * captured by [ShadowLog]. Falsifying: if the `if (!fullyInitialized) { ... }` guard were
     * deleted from [methodName]'s body, this warning is never emitted (the method instead
     * proceeds into its dereference — synchronously throwing for the three sync methods, or
     * launching a doomed coroutine for the three async methods) and this assertion fails.
     */
    private fun assertGuardWarningLogged(methodName: String) {
        val matched = ShadowLog.getLogs().any { item ->
            item.type == android.util.Log.WARN &&
                item.msg == "$methodName: service not fully initialized, ignoring"
        }
        assertTrue(
            "Expected guard warning \"$methodName: service not fully initialized, ignoring\" " +
                "to be logged — its absence means the !fullyInitialized guard did not fire " +
                "(deleted, bypassed, or the method proceeded into its lateinit dereference).",
            matched,
        )
    }

    @Test
    fun `TA1 TA2 TA3 - uninitialized-service requestPlay does not crash and logs the guard warning`() {
        val service = uninitializedService() ?: return
        service.requestPlay()
        assertGuardWarningLogged("requestPlay")
    }

    @Test
    fun `TA1 TA2 TA3 - uninitialized-service requestPause does not crash and logs the guard warning`() {
        val service = uninitializedService() ?: return
        service.requestPause()
        assertGuardWarningLogged("requestPause")
    }

    @Test
    fun `TA1 TA2 TA3 - uninitialized-service requestStopPlayback does not crash and logs the guard warning`() {
        val service = uninitializedService() ?: return
        service.requestStopPlayback()
        assertGuardWarningLogged("requestStopPlayback")
    }

    @Test
    fun `TA1 TA2 TA3 - uninitialized-service requestSkipNext does not crash and logs the guard warning`() {
        val service = uninitializedService() ?: return
        service.requestSkipNext()
        assertGuardWarningLogged("requestSkipNext")
    }

    @Test
    fun `TA1 TA2 TA3 - uninitialized-service requestSkipPrevious does not crash and logs the guard warning`() {
        val service = uninitializedService() ?: return
        service.requestSkipPrevious()
        assertGuardWarningLogged("requestSkipPrevious")
    }

    @Test
    fun `TA1 TA2 TA3 - uninitialized-service requestSeekTo does not crash and logs the guard warning`() {
        val service = uninitializedService() ?: return
        service.requestSeekTo(1000L)
        assertGuardWarningLogged("requestSeekTo")
    }
}
