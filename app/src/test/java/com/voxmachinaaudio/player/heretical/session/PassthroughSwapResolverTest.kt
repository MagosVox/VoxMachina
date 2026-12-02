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
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [resolvePassthroughSource] — the COMMIT open-then-swap seam extracted from
 * [HereticalSessionFactory.createForPenitent].
 *
 * All tests run on the JVM. No Android framework, no JNI, no instrumentation required.
 *
 * ## What is tested
 *
 * The three behavioral branches of [resolvePassthroughSource]:
 *
 * A. [passthroughConfirmed=false]: immediate return with no swap and no close.
 * B. [passthroughConfirmed=true, openInteger succeeds]: integer source returned, float closed
 *    exactly once, integer NOT closed.
 * C. [passthroughConfirmed=true, openInteger throws]: null byteSource, float NOT closed,
 *    useFloatArm=true.
 *
 * Additional invariant:
 * D. Double-close guard: closeFloat is called AT MOST once even on the success path.
 */
class PassthroughSwapResolverTest {

    // ── Fake HereticalAudioSource ─────────────────────────────────────────────────────────

    /**
     * Minimal fake [HereticalAudioSource] that records how many times [close] was called.
     */
    private class FakeAudioSource : HereticalAudioSource {
        var closeCallCount: Int = 0
        override val isExhausted: Boolean get() = false
        override fun read(buf: ByteArray, offsetInBytes: Int, maxBytes: Int): Int = 0
        override fun close() { closeCallCount++ }
    }

    // ── Test A: passthroughConfirmed=false — immediate disconfirm ─────────────────────────

    /**
     * When [passthroughConfirmed] is false, [resolvePassthroughSource] returns immediately
     * with no swap. [closeFloat] is NOT called, [byteSource] is null, [useFloatArm] is false,
     * and [floatWasClosed] is false.
     */
    @Test
    fun disconfirmed_immediately_noCloseNoSwap() {
        val fakeFloat = FakeAudioSource()
        var openIntegerCallCount = 0

        val result = resolvePassthroughSource(
            passthroughConfirmed = false,
            floatSource          = fakeFloat,
            openInteger          = { openIntegerCallCount++; FakeAudioSource() },
            closeFloat           = { fakeFloat.close() },
        )

        assertNull(
            "byteSource must be null on passthroughConfirmed=false (no swap attempted)",
            result.byteSource,
        )
        assertFalse(
            "useFloatArm must be false when passthroughConfirmed=false (not a COMMIT disconfirm)",
            result.useFloatArm,
        )
        assertFalse(
            "floatWasClosed must be false when passthroughConfirmed=false (no swap attempted)",
            result.floatWasClosed,
        )
        assertEquals(
            "openInteger must NOT be called when passthroughConfirmed=false",
            0, openIntegerCallCount,
        )
        assertEquals(
            "float source close() must NOT be called when passthroughConfirmed=false",
            0, fakeFloat.closeCallCount,
        )
    }

    // ── Rite of the Severed Resampler: shouldRetargetResamplerAtCommit ────────────────────

    /**
     * THE DSD GARBLE REGRESSION GUARD. For DSD the decoded source rate (352.8 kHz decimated)
     * differs from the requested/output rate (48 kHz), but the realized HAL rate EQUALS the
     * requested rate — so NO retarget must fire. The old code compared realized to the decoded
     * source rate, fired spuriously, and destroyed the resampler → static.
     */
    @Test
    fun dsd_realizedEqualsRequested_doesNotRetarget() {
        // DSD: requested/output 48000, realized 48000 (decoded source 352800 is irrelevant here).
        assertFalse(
            "DSD realized==requested must NOT retarget (destroying the 352.8k→48k resampler = static)",
            shouldRetargetResamplerAtCommit(
                realizedRateHz = 48_000,
                requestedRateHz = 48_000,
                effectivePassthrough = false,
            ),
        )
    }

    @Test
    fun genuineDivergence_realizedDiffersFromRequested_retargets() {
        // HAL realized a rate different from what we requested → genuine Example-F divergence.
        assertTrue(
            shouldRetargetResamplerAtCommit(
                realizedRateHz = 48_000,
                requestedRateHz = 44_100,
                effectivePassthrough = false,
            ),
        )
    }

    @Test
    fun confirmedPassthrough_neverRetargets() {
        // On confirmed passthrough, rate-equality is a precondition; the retarget is unreachable.
        assertFalse(
            shouldRetargetResamplerAtCommit(
                realizedRateHz = 48_000,
                requestedRateHz = 44_100,
                effectivePassthrough = true,
            ),
        )
    }

    // ── Test B: openInteger succeeds — integer returned, float closed exactly once ─────────

    /**
     * When [passthroughConfirmed] is true and [openInteger] returns a source successfully:
     * - [byteSource] is the source returned by [openInteger].
     * - [floatWasClosed] is true.
     * - [closeFloat] was called exactly once.
     * - The integer source's [close] was NOT called by [resolvePassthroughSource] itself.
     * - [useFloatArm] is false (integer arm wins).
     */
    @Test
    fun success_integerReturned_floatClosedExactlyOnce_integerNotClosed() {
        val fakeFloat   = FakeAudioSource()
        val fakeInteger = FakeAudioSource()
        var closeFloatCallCount = 0

        val result = resolvePassthroughSource(
            passthroughConfirmed = true,
            floatSource          = fakeFloat,
            openInteger          = { fakeInteger },
            closeFloat           = { closeFloatCallCount++ },
        )

        assertSame(
            "byteSource must be the instance returned by openInteger",
            fakeInteger, result.byteSource,
        )
        assertFalse(
            "useFloatArm must be false on integer-open success",
            result.useFloatArm,
        )
        assertTrue(
            "floatWasClosed must be true after successful integer open",
            result.floatWasClosed,
        )
        assertEquals(
            "closeFloat must be called exactly once on success",
            1, closeFloatCallCount,
        )
        assertEquals(
            "integer source close() must NOT be called by resolvePassthroughSource (caller owns it)",
            0, fakeInteger.closeCallCount,
        )
    }

    /**
     * Double-close guard: [closeFloat] is called AT MOST once even if [resolvePassthroughSource]
     * is re-invoked. Each invocation is independent — the function has no mutable state.
     * This test confirms the function does not call [closeFloat] on the disconfirmed path,
     * and exactly once on the success path.
     */
    @Test
    fun doubleCloseGuard_closeFloatCalledAtMostOncePerSuccessfulCall() {
        val fakeFloat   = FakeAudioSource()
        val fakeInteger = FakeAudioSource()
        var closeFloatCallCount = 0

        // First call — success path.
        val r1 = resolvePassthroughSource(
            passthroughConfirmed = true,
            floatSource          = fakeFloat,
            openInteger          = { fakeInteger },
            closeFloat           = { closeFloatCallCount++ },
        )
        assertEquals("first call (success) must invoke closeFloat exactly once", 1, closeFloatCallCount)
        assertTrue("first call must report floatWasClosed=true", r1.floatWasClosed)

        // Second call — passthroughConfirmed=false (simulates a disconfirm on a subsequent call
        // to the same lambda). closeFloat must NOT be called again.
        resolvePassthroughSource(
            passthroughConfirmed = false,
            floatSource          = fakeFloat,
            openInteger          = { FakeAudioSource() },
            closeFloat           = { closeFloatCallCount++ },
        )
        assertEquals(
            "disconfirmed second call must NOT increment closeFloat call count (guard: at most once per success)",
            1, closeFloatCallCount,
        )
    }

    // ── Test C: openInteger throws — float kept alive, useFloatArm=true ──────────────────

    /**
     * When [passthroughConfirmed] is true but [openInteger] throws:
     * - [byteSource] is null.
     * - [useFloatArm] is true (session must route to the float fallback arm).
     * - [floatWasClosed] is false (the float source is still alive).
     * - [closeFloat] was NOT called.
     */
    @Test
    fun failure_openIntegerThrows_floatKeptAlive_useFloatArmTrue() {
        val fakeFloat = FakeAudioSource()
        var closeFloatCallCount = 0

        val result = resolvePassthroughSource(
            passthroughConfirmed = true,
            floatSource          = fakeFloat,
            openInteger          = { throw RuntimeException("simulated integer open failure") },
            closeFloat           = { closeFloatCallCount++ },
        )

        assertNull(
            "byteSource must be null when openInteger throws (no integer source available)",
            result.byteSource,
        )
        assertTrue(
            "useFloatArm must be true when openInteger throws (session must fall back to float arm)",
            result.useFloatArm,
        )
        assertFalse(
            "floatWasClosed must be false when openInteger throws (float source kept alive)",
            result.floatWasClosed,
        )
        assertEquals(
            "closeFloat must NOT be called when openInteger throws (float source must remain alive)",
            0, closeFloatCallCount,
        )
    }

    /**
     * [openInteger] throwing any subtype of [Exception] is caught.
     * Verify this is not limited to [RuntimeException] — e.g. [java.io.IOException].
     */
    @Test
    fun failure_openIntegerThrowsIOException_floatKeptAlive() {
        val fakeFloat = FakeAudioSource()
        var closeFloatCallCount = 0

        val result = resolvePassthroughSource(
            passthroughConfirmed = true,
            floatSource          = fakeFloat,
            openInteger          = { throw java.io.IOException("FD open failed") },
            closeFloat           = { closeFloatCallCount++ },
        )

        assertNull("byteSource must be null on IOException from openInteger", result.byteSource)
        assertTrue("useFloatArm must be true on IOException", result.useFloatArm)
        assertFalse("floatWasClosed must be false on IOException", result.floatWasClosed)
        assertEquals("closeFloat must NOT be called on IOException", 0, closeFloatCallCount)
    }

    // ── Default closeFloat behaviour — calls floatSource.close() exactly once ─────────────

    /**
     * The default [closeFloat] implementation (when not supplied) calls [floatSource.close()]
     * exactly once on integer-open success. This verifies the default lambda is wired correctly
     * for production call sites that rely on the default.
     */
    @Test
    fun success_defaultCloseFloat_closesFloatSourceExactlyOnce() {
        val fakeFloat   = FakeAudioSource()
        val fakeInteger = FakeAudioSource()

        // Use the default closeFloat (not supplying it explicitly).
        val result = resolvePassthroughSource(
            passthroughConfirmed = true,
            floatSource          = fakeFloat,
            openInteger          = { fakeInteger },
        )

        assertNotNull("byteSource must be non-null on success with default closeFloat", result.byteSource)
        assertTrue("floatWasClosed must be true with default closeFloat", result.floatWasClosed)
        assertEquals(
            "default closeFloat must call floatSource.close() exactly once",
            1, fakeFloat.closeCallCount,
        )
        assertEquals(
            "integer source close() must NOT be called by the function (caller owns it)",
            0, fakeInteger.closeCallCount,
        )
    }

    /**
     * The default [closeFloat] implementation does NOT call [floatSource.close()] when
     * [passthroughConfirmed] is false — the float source remains alive.
     */
    @Test
    fun disconfirmed_defaultCloseFloat_doesNotCloseFloat() {
        val fakeFloat = FakeAudioSource()

        resolvePassthroughSource(
            passthroughConfirmed = false,
            floatSource          = fakeFloat,
            openInteger          = { FakeAudioSource() },
        )

        assertEquals(
            "default closeFloat must NOT call floatSource.close() when passthroughConfirmed=false",
            0, fakeFloat.closeCallCount,
        )
    }
}
