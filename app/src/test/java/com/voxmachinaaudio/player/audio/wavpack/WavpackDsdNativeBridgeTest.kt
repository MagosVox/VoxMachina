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

package com.voxmachinaaudio.player.audio.wavpack

import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Compile-only smoke tests for [WavpackDsdNativeBridge].
 *
 * Real native execution requires a device with the shared library loaded.
 * Tests that would invoke native code are marked [@Ignore] — they are
 * included for completeness and can be promoted to instrumented tests.
 *
 * What these tests verify at compile time:
 *  - [WavpackDsdNativeBridge] is an object with the declared API surface.
 *  - [WavpackDsdNativeException] is a valid [Exception] subclass with the
 *    expected constructor.
 *
 * Crusade of the Folded Cadence — Gate 4.
 */
class WavpackDsdNativeBridgeTest {

    /**
     * Verify that [WavpackDsdNativeBridge] exposes the expected API surface —
     * compile-time check that all declared methods exist with the right signatures.
     *
     * This test does NOT call native code; it verifies the Kotlin surface only
     * so it passes in unit-test JVM context without the shared library.
     */
    @Test
    fun bridgeApiSurfaceCompiles() {
        // Verify object is accessible and key methods are callable without a handle.
        // None of these calls will actually invoke native code because handle=0 or
        // library-not-loaded guards fire first.
        @Suppress("UNUSED_VARIABLE")
        val bridge: WavpackDsdNativeBridge = WavpackDsdNativeBridge

        // G4-T1 compile check: open() accepts (Int, Long) and returns Long.
        val openSig: (Int, Long) -> Long = WavpackDsdNativeBridge::open
        assertNotNull(openSig)

        // readEmissionCycle() accepts (Long, ByteArray) and returns Int.
        val readSig: (Long, ByteArray) -> Int = WavpackDsdNativeBridge::readEmissionCycle
        assertNotNull(readSig)

        // seekTo() accepts (Long, Long) and returns Long.
        val seekSig: (Long, Long) -> Long = WavpackDsdNativeBridge::seekTo
        assertNotNull(seekSig)

        // close() accepts Long.
        val closeSig: (Long) -> Unit = WavpackDsdNativeBridge::close
        assertNotNull(closeSig)

        // channels() accepts Long, returns Int.
        val channelsSig: (Long) -> Int = WavpackDsdNativeBridge::channels
        assertNotNull(channelsSig)

        // dsdBitRateHz() accepts Long, returns Long.
        val rateSig: (Long) -> Long = WavpackDsdNativeBridge::dsdBitRateHz
        assertNotNull(rateSig)
    }

    /**
     * Verify that open() with a negative FD short-circuits to 0 without crashing
     * (library-not-loaded guard fires before any native call).
     */
    @Test
    fun open_withNegativeFd_returnsZero() {
        // Library will not be loaded in JVM unit test context.
        // The guard `if (detachedFd < 0) return 0L` fires before ensureLoaded().
        val result = WavpackDsdNativeBridge.open(-1, 0L)
        assertTrue("open(-1, 0) must return 0", result == 0L)
    }

    /**
     * Verify that lastError() returns a non-null String when the library is not loaded.
     */
    @Test
    fun lastError_withLibraryNotLoaded_returnsNonNull() {
        val err = WavpackDsdNativeBridge.lastError()
        assertNotNull(err)
    }

    /**
     * Verify that [WavpackDsdNativeException] constructs with message, nativeError,
     * and cause fields.
     */
    @Test
    fun wavpackDsdNativeException_constructsCorrectly() {
        val cause = RuntimeException("underlying")
        val ex = WavpackDsdNativeException(
            message = "test failure",
            nativeError = "native_err_string",
            cause = cause,
        )
        assertTrue("message propagated", ex.message == "test failure")
        assertTrue("nativeError propagated", ex.nativeError == "native_err_string")
        assertTrue("cause propagated", ex.cause === cause)
        @Suppress("USELESS_IS_CHECK")
        assertTrue("is Exception subtype", ex is Exception)
    }

    /**
     * Verify that [WavpackDsdNativeBridge.lastError] returns a non-empty string when the
     * library is not loaded (JVM unit-test context). This acts as the post-P1-7 replacement
     * for the removed `isAvailable_onDevice_returnsTrue` test — the `isAvailable()` public
     * method was deleted in lockstep with the cpp-pro removal of `nativeIsAvailable`.
     * Availability is now inferred from `ensureLoaded()`: if the library loads, the decoder
     * is present. In JVM unit context the library cannot load, so `lastError()` returns the
     * load-error message — confirming the error-state path rather than the availability path.
     * (Post-audit P1-7 closure — Adnector.)
     */
    @Test
    fun lastError_whenLibraryNotLoaded_returnsLoadErrorDescription() {
        // After open(-1, 0) triggers the short-circuit path, the library has been attempted.
        WavpackDsdNativeBridge.open(-1, 0L)
        val err = WavpackDsdNativeBridge.lastError()
        assertNotNull("lastError must not return null when library failed to load", err)
        // In JVM unit context the load always fails — error string must be non-empty.
        assertTrue(
            "lastError must be non-empty when library is unavailable (got: '$err')",
            err.isNotEmpty()
        )
    }
}
