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

package com.voxmachinaaudio.player.network.stream

import java.util.concurrent.TimeUnit
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Pins the [NetworkOpenGuard] supersession contract (Scrutator race-hunt cure,
 * Regent-ordered 2026-08-26):
 *
 * 1. cancel() cancels a call registered BEFORE it (the primary skip-spam arc:
 *    lane blocked in execute(), supersede fires).
 * 2. cancel() latches — a call registered AFTER a cancel is cancelled on
 *    registration (the racing-supersede arc: cancel lands between newCall and
 *    execute).
 * 3. disarm() ends the guard's authority — a later cancel() must NOT reach a
 *    disarmed call (an adopted stream's lifecycle belongs to
 *    NetworkInputStream.close, never to a stale lane guard).
 * 4. cancel() is idempotent.
 *
 * The closeable-registry cases (Rite of the Unbrokered Byte, Gate B P0#2 cure)
 * pin the SAME four contracts for the post-open [registerCloseable]/
 * [unregisterCloseable] phase, plus one integration case proving both registries
 * share the guard's single lock+latch so a supersede reaches BOTH blocking phases
 * of a caller (execute() AND the post-open forward read) that opts into both.
 */
class NetworkOpenGuardTest {

    private val client = OkHttpClient.Builder()
        .connectTimeout(250, TimeUnit.MILLISECONDS)
        .build()

    private fun newCall(): okhttp3.Call =
        client.newCall(Request.Builder().url("http://192.168.222.222:9/never").get().build())

    /** Records how many times close() ran — proves close-on-cancel AND no double-close. */
    private class RecordingCloseable : AutoCloseable {
        var closeCount = 0
            private set
        val closed: Boolean get() = closeCount > 0
        override fun close() { closeCount++ }
    }

    @Test
    fun `cancel reaches a call registered before it`() {
        val guard = NetworkOpenGuard()
        val call = newCall()
        guard.onCallCreated(call)
        assertFalse("call must not start cancelled", call.isCanceled())

        guard.cancel()

        assertTrue("supersede cancel must cancel the registered in-flight call", call.isCanceled())
        assertTrue(guard.isCancelled)
    }

    @Test
    fun `cancel latches -- registration after cancel is cancelled on arrival`() {
        val guard = NetworkOpenGuard()
        guard.cancel()

        val late = newCall()
        guard.onCallCreated(late)

        assertTrue(
            "a call registered after a supersede cancel must be cancelled immediately " +
                "(assign-then-recheck closes the racing-supersede window)",
            late.isCanceled(),
        )
    }

    @Test
    fun `disarm ends guard authority -- later cancel must not reach the call`() {
        val guard = NetworkOpenGuard()
        val call = newCall()
        guard.onCallCreated(call)
        guard.disarm(call)

        guard.cancel()

        assertFalse(
            "a disarmed call belongs to the adopted stream's own close() — a stale " +
                "lane-guard cancel must never reach it",
            call.isCanceled(),
        )
    }

    @Test
    fun `multi-call registry -- disarming one call never erases another's registration`() {
        // Logis P0 hardening pin: the single-slot holder let one body's disarm
        // strand a concurrently registered call uncancellable. The registry must
        // keep each registration independent.
        val guard = NetworkOpenGuard()
        val first = newCall()
        val second = newCall()
        guard.onCallCreated(first)
        guard.onCallCreated(second)

        guard.disarm(second)
        guard.cancel()

        assertTrue(
            "cancel must still reach a call whose sibling was disarmed — " +
                "identity-checked disarm must never erase another registration",
            first.isCanceled(),
        )
        assertFalse("the disarmed call must stay untouched", second.isCanceled())
    }

    @Test
    fun `disarm of an unregistered call is a harmless no-op`() {
        val guard = NetworkOpenGuard()
        val registered = newCall()
        val stranger = newCall()
        guard.onCallCreated(registered)

        guard.disarm(stranger)
        guard.cancel()

        assertTrue("registration must survive a stranger's disarm", registered.isCanceled())
    }

    @Test
    fun `cancel is idempotent`() {
        val guard = NetworkOpenGuard()
        val call = newCall()
        guard.onCallCreated(call)
        guard.cancel()
        guard.cancel()
        assertTrue(call.isCanceled())
    }

    // --- Post-open closeable registry (Rite of the Unbrokered Byte, Gate B P0#2 cure) ---

    @Test
    fun `cancel closes a closeable registered before it`() {
        // The primary post-open arc: HttpDsdByteSource.openAndPosition's forward
        // self-witness read is blocked on a stalled server; a supersede fires.
        val guard = NetworkOpenGuard()
        val closeable = RecordingCloseable()
        guard.registerCloseable(closeable)
        assertFalse("must not start closed", closeable.closed)

        guard.cancel()

        assertTrue("supersede cancel must close the registered post-open closeable", closeable.closed)
    }

    @Test
    fun `cancel latches -- closeable registered after cancel is closed on arrival`() {
        // The racing-supersede arc for the post-open phase: cancel lands after
        // open() returns but before the caller registers the stream for its read.
        val guard = NetworkOpenGuard()
        guard.cancel()

        val late = RecordingCloseable()
        guard.registerCloseable(late)

        assertTrue(
            "a closeable registered after a supersede cancel must be closed immediately " +
                "(assign-then-recheck closes the racing-supersede window)",
            late.closed,
        )
    }

    @Test
    fun `unregisterCloseable ends guard authority -- later cancel must not close it`() {
        // The finally{unregisterCloseable} discipline: once the post-open blocking
        // phase completes, the resource's lifecycle returns to its normal caller-side
        // close path; a stale supersede must not reach in and double-close it.
        val guard = NetworkOpenGuard()
        val closeable = RecordingCloseable()
        guard.registerCloseable(closeable)
        guard.unregisterCloseable(closeable)

        guard.cancel()

        assertFalse(
            "an unregistered closeable belongs to the caller's own close path — a stale " +
                "lane-guard cancel must never close it",
            closeable.closed,
        )
    }

    @Test
    fun `multi -- unregistering one closeable never erases another's registration`() {
        val guard = NetworkOpenGuard()
        val first = RecordingCloseable()
        val second = RecordingCloseable()
        guard.registerCloseable(first)
        guard.registerCloseable(second)

        guard.unregisterCloseable(second)
        guard.cancel()

        assertTrue(
            "cancel must still close a closeable whose sibling was unregistered — " +
                "identity-checked unregister must never erase another registration",
            first.closed,
        )
        assertFalse("the unregistered closeable must stay untouched", second.closed)
    }

    @Test
    fun `Call and closeable registries share the guard -- one cancel reaches both phases`() {
        // The integration contract: a caller that opts into BOTH phases (a Call in
        // flight during execute(), then a Closeable during the post-open forward
        // read) is fully covered by a single supersede — same lock, same latch.
        val guard = NetworkOpenGuard()
        val call = newCall()
        val closeable = RecordingCloseable()
        guard.onCallCreated(call)
        guard.registerCloseable(closeable)

        guard.cancel()

        assertTrue("execute()-phase call must be cancelled", call.isCanceled())
        assertTrue("post-open-phase closeable must be closed", closeable.closed)
    }

    @Test
    fun `cancel closes each registered closeable exactly once`() {
        // No double-close from the registry itself: cancel() drains-then-clears, so a
        // second cancel finds an empty registry. (Caller-side finally{} close is a
        // separate path, made safe by the closeable's own idempotence.)
        val guard = NetworkOpenGuard()
        val closeable = RecordingCloseable()
        guard.registerCloseable(closeable)

        guard.cancel()
        guard.cancel()

        assertTrue("closeable must be closed", closeable.closed)
        assertTrue("registry must close it exactly once across repeated cancels", closeable.closeCount == 1)
    }
}
