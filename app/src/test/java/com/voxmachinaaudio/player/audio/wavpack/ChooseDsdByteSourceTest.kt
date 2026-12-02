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

import android.content.Context
import android.net.Uri
import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdByteSource
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Unit tests for [DsdStreamUtils.chooseDsdByteSource] dispatch logic.
 *
 * Verifies the three dispatch arms of `chooseDsdByteSource`:
 *  - `"DSD "` → delegates to `openDsdByteSource` (raw DSD path) — Context/Uri unused.
 *  - `"WVDSD"` → dispatches to WavPack arm; ContentResolver returns null PFD → throws
 *    [WavpackDsdNativeException] (NOT [IllegalStateException]) confirming dispatch
 *    reached the correct arm.
 *  - `"???"` (unknown) → `error()` crash-loud throws [IllegalStateException] — Context/Uri
 *    unreachable (else arm fires before any parameter access).
 *
 * The [Context] and [Uri] parameters accept null — only the WVDSD arm reads them.
 * Passing null for the raw-DSD and else arms is safe and avoids stub construction NPEs.
 *
 * Crusade of the Folded Cadence — Gate 4, G4-T1 / G4-T2 invariants.
 */
class ChooseDsdByteSourceTest {

    // ---- Helpers ----------------------------------------------------------------

    private fun rawDsdStreamInfo(): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = 2,
        sampleCountPerChannel = 2_822_400L * 60L,
        dsdRate = DsdRate.DSD64,
        durationMs = 60_000L,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.MSB_FIRST,
        compressionType = "DSD ",
    )

    private fun emptyStreamFactory(): () -> InputStream? = {
        ByteArrayInputStream(ByteArray(0))
    }

    /**
     * Build a stub Context that returns null from getContentResolver().
     * `ContextWrapper(null)` compiles and NPEs only when actual Android framework
     * methods are invoked (which don't happen on raw-DSD / else arms).
     * Wrapped in `runCatching` so stub-construction NPE doesn't escape.
     */
    private fun stubContextOrNull(): Context? = runCatching {
        android.content.ContextWrapper(null) as Context
    }.getOrNull()

    // ---- Tests ------------------------------------------------------------------

    /**
     * G4-T1 (I3): `compressionType = "DSD "` dispatches to the raw-DSD path.
     *
     * The raw-DSD arm never reads [Context] or [Uri] — passing null is safe.
     */
    @Test
    fun chooseDsd_rawDsd_dispatchesToOpenDsdByteSource() {
        val info = rawDsdStreamInfo()
        val result = DsdStreamUtils.chooseDsdByteSource(
            streamInfo = info,
            streamFactory = emptyStreamFactory(),
            context = null,
            uri = null,
        )
        assertNotNull("DSD path must return a non-null DsdByteSource", result)
        assertTrue("DSD path must return a DsdByteSource instance", result is DsdByteSource)
        result?.close()
    }

    /**
     * G4-T1 variant: `compressionType = "DSD"` (no trailing space) — `trimEnd()` honored.
     */
    @Test
    fun chooseDsd_rawDsdNoTrailingSpace_trimEndHonored() {
        val info = rawDsdStreamInfo().copy(compressionType = "DSD")
        val result = DsdStreamUtils.chooseDsdByteSource(
            streamInfo = info,
            streamFactory = emptyStreamFactory(),
            context = null,
            uri = null,
        )
        assertNotNull(result)
        result?.close()
    }

    /**
     * G4-T1 variant: `"DSD  "` (double trailing space) routes to raw-DSD arm.
     */
    @Test
    fun chooseDsd_dsdDoubleTrailingSpace_trimEndApplied() {
        val info = rawDsdStreamInfo().copy(compressionType = "DSD  ")
        val result = DsdStreamUtils.chooseDsdByteSource(
            streamInfo = info,
            streamFactory = emptyStreamFactory(),
            context = null,
            uri = null,
        )
        // Must NOT throw IllegalStateException (that would indicate else arm fired).
        result?.close()
    }

    /**
     * G4-T2 (I3): `compressionType = "WVDSD"` dispatches to the WavPack-DSD arm.
     *
     * null Context → `requireNotNull(context)` fires [IllegalArgumentException],
     * or stub ContentResolver returns null → [WavpackDsdNativeException]. Either
     * outcome is NOT [IllegalStateException] from the `else` arm.
     *
     * **If [IllegalStateException] is caught, dispatch reached the else arm — fail.**
     */
    @Test
    fun chooseDsd_wvdsd_dispatchesToWavpackArm_notElseArm() {
        val info = rawDsdStreamInfo().copy(compressionType = "WVDSD")
        try {
            val result = DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                // Pass a stub context to reach the WVDSD arm body (past requireNotNull).
                // If stubContextOrNull() returns null, requireNotNull fires — still not ISE.
                context = stubContextOrNull(),
                uri = null,  // requireNotNull(uri) fires before ContentResolver call
            )
            // Native library loaded and bridge succeeded (unlikely in JVM context).
            assertTrue("WVDSD path must produce WavpackDecodingDsdByteSource",
                result is WavpackDecodingDsdByteSource)
            result?.close()
        } catch (e: IllegalStateException) {
            fail(
                "WVDSD must NOT reach the else arm (IllegalStateException). " +
                    "Dispatch routing is broken. Message: ${e.message}"
            )
        } catch (_: WavpackDsdNativeException) {
            // Expected: null PFD or bridge failure. WVDSD arm confirmed.
            assertTrue(true)
        } catch (_: IllegalArgumentException) {
            // requireNotNull(context) or requireNotNull(uri) fired — still confirms
            // dispatch reached WVDSD arm (else arm fires ISE, not IAE).
            assertTrue(true)
        } catch (_: NullPointerException) {
            // Stub propagation NPE — confirms WVDSD arm was reached.
            assertTrue(true)
        }
    }

    /**
     * G4-T2 (I3) exhaustive else arm: unknown codec `"???"` fires `error()` →
     * [IllegalStateException] with the codec named. The else arm fires before
     * any Context/Uri access. (Folded Cadence G4 I3.)
     */
    @Test
    fun chooseDsd_unknownCompressionType_throwsIllegalStateException() {
        val info = rawDsdStreamInfo().copy(compressionType = "???")
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null,
                uri = null,
            )
            fail("Unknown compressionType must throw IllegalStateException")
        } catch (e: IllegalStateException) {
            assertTrue(
                "Error message must name the unrecognized codec '???'",
                e.message?.contains("???") == true,
            )
        }
    }

    /**
     * Rite of the Named Ceiling G6 (defect 10) — the sovereign WVDSD arm gained a
     * multichannel ceiling check where none existed before (P8: "sovereign
     * DsdStreamUtils has no channel guard" was a zero-hit grep pre-G6). A file
     * declaring MORE than [com.voxmachinaaudio.player.audio.wavpack.WavpackDsdNativeBridge.MAX_CHANNELS]
     * (6) is refused BEFORE `requireNotNull(context)` / any PFD open — fully
     * host-testable with a null Context.
     */
    @Test
    fun chooseDsd_wvdsdOverCeiling_throwsMultichannelWvdsdUnsupportedException() {
        val info = rawDsdStreamInfo().copy(compressionType = "WVDSD", channelCount = 7)
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null, // ceiling check fires before requireNotNull(context)
                uri = null,
            )
            fail("WVDSD channelCount=7 (over the 6-channel ceiling) must throw MultichannelWvdsdUnsupportedException")
        } catch (e: MultichannelWvdsdUnsupportedException) {
            assertTrue(
                "error names the channel count and the ceiling",
                e.message?.contains("7") == true && e.message?.contains("6-channel ceiling") == true,
            )
        }
    }

    /**
     * A WVDSD file at exactly the ceiling (6ch) must NOT throw the ceiling exception —
     * dispatch proceeds past the pre-check into `requireNotNull(context)`.
     */
    @Test
    fun chooseDsd_wvdsdAtCeiling_doesNotThrowMultichannelException() {
        val info = rawDsdStreamInfo().copy(compressionType = "WVDSD", channelCount = 6)
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null,
                uri = null,
            )
            fail("null context must throw past the ceiling check")
        } catch (e: MultichannelWvdsdUnsupportedException) {
            fail("channelCount=6 (at ceiling, not over it) must NOT throw MultichannelWvdsdUnsupportedException")
        } catch (_: IllegalArgumentException) {
            // requireNotNull(context) fired — ceiling check passed, arm confirmed.
        }
    }

    /**
     * `compressionType = "DST "` is now registered (Crusade of the DST-Compressed Source
     * G4 atomicity row 5). The DST arm requires a non-null Context — handed null, the
     * arm must surface `requireNotNull(context)` as an IllegalArgumentException naming
     * the DST dispatch, NOT fall through to the else clause.
     */
    @Test
    fun chooseDsd_dstCodec_requiresContext() {
        val info = rawDsdStreamInfo().copy(compressionType = "DST ")
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null,
                uri = null,
            )
            fail("DST dispatch with null context must throw IllegalArgumentException via requireNotNull")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "Error message must name the DST arm (got: '${e.message}')",
                e.message?.contains("DST") == true,
            )
        } catch (e: IllegalStateException) {
            fail("DST compressionType fell through to else arm — DST dispatch missing: '${e.message}'")
        }
    }
}
