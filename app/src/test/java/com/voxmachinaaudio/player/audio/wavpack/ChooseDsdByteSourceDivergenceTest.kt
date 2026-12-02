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

import com.voxmachinaaudio.player.audio.dsd.DsdBitOrder
import com.voxmachinaaudio.player.audio.dsd.DsdInterleaveMode
import com.voxmachinaaudio.player.audio.dsd.DsdRate
import com.voxmachinaaudio.player.audio.dsd.DsdStreamInfo
import com.voxmachinaaudio.player.audio.dsd.DsdStreamUtils
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

/**
 * Rite of the Named Ceiling G6 — audit fixup (Fix 2, [P1]).
 *
 * Proves the enforcement point of the campaign's central ruling — "the engine is the
 * sole authority on channel count" — actually fires. Pre-fixup, only the downstream
 * [WavpackDecodingDsdByteSource]'s buffer math had coverage; the comparison-and-refusal
 * wiring itself (probe-vs-native channel count divergence →
 * [MultichannelWvdsdUnsupportedException], handle closed) had zero test coverage at
 * its own site.
 *
 * The Fabricator disclosed this as untestable on host JVM (needs a live native handle
 * to open, and a real [android.content.Context]/[android.net.Uri] to reach the bridge
 * call at all — the WVDSD arm's `ContentResolver.openFileDescriptor` →
 * `ParcelFileDescriptor.detachFd()` sequence runs BEFORE the bridge is ever touched).
 * Scrutator's proposed fix — thread [WavpackDsdBridgeApi] into
 * `DsdStreamUtils.chooseDsdByteSource` — is implemented (see the `bridge` parameter,
 * defaulting to the concrete [WavpackDsdNativeBridge] singleton for production, and
 * [DsdStreamUtils.openWvdsdByteSource], the extracted post-open wiring this class
 * exercises directly).
 *
 * **Why this class does NOT drive [DsdStreamUtils.chooseDsdByteSource] end-to-end
 * under Robolectric (tried first, rejected):** `ParcelFileDescriptor.detachFd()`
 * throws `NoSuchMethodError: 'long java.io.FileDescriptor.getOwnerId$()'` under this
 * project's Robolectric 4.13 / JDK 21 combination, reproducing at every SDK level
 * tried (28, 30, 33, 34) — a Robolectric/JDK environment defect unrelated to this
 * fixup's own wiring, matching zero precedent of a passing `detachFd()` call anywhere
 * else in this test suite. Rather than force a red or environment-flaky test, the
 * post-open wiring was extracted to [DsdStreamUtils.openWvdsdByteSource] (`internal`,
 * `@VisibleForTesting`) — the identical pattern this codebase already uses for
 * Context-bearing entry points (see `MediaAnnalistBuildEntityBlankGuardTest`'s KDoc:
 * "the full `buildEntity` requires Android `Context`... the closure pass extracted
 * the `?:` cascade into pure-Kotlin `applyBuildEntityBlankGuard`"). This class calls
 * that extracted function directly with a fabricated `detachedFd` — the divergence
 * guard never dereferences the fd as a real file descriptor, so this is exactly as
 * faithful a proof of the enforcement wiring as a real PFD would be, without an
 * environment-dependent failure mode.
 */
class ChooseDsdByteSourceDivergenceTest {

    // ── Fixtures ─────────────────────────────────────────────────────────────

    private fun wvdsdStreamInfo(channelCount: Int): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = channelCount,
        sampleCountPerChannel = 2_822_400L * 60L,
        dsdRate = DsdRate.DSD64,
        durationMs = 60_000L,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        bitOrder = DsdBitOrder.MSB_FIRST,
        compressionType = "WVDSD",
    )

    /**
     * Fake bridge whose [open] always "succeeds" with [openHandle], reports
     * [reportedChannels] from [channels], and records the handle passed to [close]
     * so tests can assert the divergence path releases it (no leak).
     */
    private class FakeBridge(
        private val openHandle: Long,
        private val reportedChannels: Int,
    ) : WavpackDsdBridgeApi {
        var openCalled: Boolean = false
        var closedHandles: MutableList<Long> = mutableListOf()

        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int = 0
        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = 0L
        override fun close(handle: Long) { closedHandles.add(handle) }
        override fun lastError(handle: Long): String = ""
        override fun channels(handle: Long): Int = reportedChannels
        override fun open(detachedFd: Int, dataOffset: Long): Long {
            openCalled = true
            return openHandle
        }
        override fun lastError(): String = "fake_open_failed"
    }

    // ── Tests ────────────────────────────────────────────────────────────────

    /**
     * Native truth (6ch) diverges from probe truth (2ch) → refused with
     * [MultichannelWvdsdUnsupportedException], message names BOTH counts, and the
     * opened handle is closed before the throw (no leak).
     */
    @Test
    fun divergentChannelCount_refusesAndClosesHandle() {
        val bridge = FakeBridge(openHandle = 42L, reportedChannels = 6)
        val streamInfo = wvdsdStreamInfo(channelCount = 2)

        try {
            DsdStreamUtils.openWvdsdByteSource(
                detachedFd = -1, // never dereferenced as a real fd by the fake bridge
                streamInfo = streamInfo,
                uri = null,
                bridge = bridge,
            )
            fail("probe(2ch) vs native(6ch) divergence must throw MultichannelWvdsdUnsupportedException")
        } catch (e: MultichannelWvdsdUnsupportedException) {
            assertTrue("open() must have been called to reach the divergence compare", bridge.openCalled)
            assertTrue(
                "message must name the probe-declared count (2) (got '${e.message}')",
                e.message?.contains("2") == true,
            )
            assertTrue(
                "message must name the native-reported count (6) (got '${e.message}')",
                e.message?.contains("6") == true,
            )
            assertEquals(
                "exception must be flagged as the post-open count-divergence cause",
                MultichannelWvdsdCause.COUNT_DIVERGENCE,
                e.refusalCause,
            )
            assertEquals(
                "the opened handle must be closed on the divergence refusal path (no leak)",
                listOf(42L),
                bridge.closedHandles,
            )
        }
    }

    /**
     * Native truth matches probe truth (both 2ch) → the divergence guard does NOT
     * refuse. Construction proceeds to [WavpackDecodingDsdByteSource]'s production
     * constructor (the concrete singleton bridge), which legitimately fails on host
     * JVM (no native library loaded) — that is a DIFFERENT, expected failure axis,
     * not the divergence refusal under test here. That production-constructor
     * failure path releases the handle via [FakeBridge.close] too (the same `bridge`
     * flows into the catch), so [FakeBridge.closedHandles] is non-empty on this path
     * as well — this test asserts only what Fix 2 requires: no
     * [MultichannelWvdsdUnsupportedException].
     */
    @Test
    fun matchingChannelCount_doesNotRefuseOnDivergenceGuard() {
        val bridge = FakeBridge(openHandle = 7L, reportedChannels = 2)
        val streamInfo = wvdsdStreamInfo(channelCount = 2)

        try {
            DsdStreamUtils.openWvdsdByteSource(
                detachedFd = -1,
                streamInfo = streamInfo,
                uri = null,
                bridge = bridge,
            )
        } catch (e: MultichannelWvdsdUnsupportedException) {
            fail("matching probe/native channel count must NOT trip the divergence guard")
        } catch (e: WavpackDsdNativeException) {
            // Expected: construction handed off to the production singleton bridge,
            // which cannot establish a channel count without a loaded native library.
            // This proves the guard did NOT fire (a different, later failure did).
            assertFalse(
                "the guard-tripped subtype must not be thrown on this path",
                e is MultichannelWvdsdUnsupportedException,
            )
        }
        assertTrue("open() must have been called to reach the compare at all", bridge.openCalled)
    }

    // ── Named Ceiling G7 fixup, Fix A ───────────────────────────────────────────

    /**
     * Fake bridge whose [open] always "fails" (returns 0L), reporting a configurable
     * [errorCode] from [lastErrorCode] and [errorMessage] from [lastError] — the
     * shape the G5 native change now uses for channel-layout refusals fired inside
     * `OpenFd` (open() returns 0L rather than a distinguishable path).
     */
    private class FakeOpenFailureBridge(
        private val errorCode: Int,
        private val errorMessage: String,
    ) : WavpackDsdBridgeApi {
        override fun readEmissionCycle(handle: Long, outBuf: ByteArray): Int = -1
        override fun seekTo(handle: Long, dsdByteOffsetPerChannel: Long): Long = -1L
        override fun close(handle: Long) {}
        override fun lastError(handle: Long): String = errorMessage
        override fun channels(handle: Long): Int = 0
        override fun open(detachedFd: Int, dataOffset: Long): Long = 0L
        override fun lastError(): String = errorMessage
        override fun lastErrorCode(handle: Long): Int = errorCode
    }

    /**
     * An `open()` failure carrying [WavpackEngineErrorCodes.UNSUPPORTED_CHANNELS] must
     * classify as the TYPED [MultichannelWvdsdUnsupportedException], not the generic
     * [WavpackDsdNativeException] — the fix that lets `humanizeSessionError` map it to
     * a named summary instead of the "Playback error" catch-all.
     */
    @Test
    fun openFailure_unsupportedChannels_throwsTypedException() {
        val bridge = FakeOpenFailureBridge(
            errorCode = WavpackEngineErrorCodes.UNSUPPORTED_CHANNELS,
            errorMessage = "This WavPack-DSD file does not declare a speaker layout, " +
                "so the Engine cannot name its channels.",
        )
        val streamInfo = wvdsdStreamInfo(channelCount = 2)

        try {
            DsdStreamUtils.openWvdsdByteSource(
                detachedFd = -1,
                streamInfo = streamInfo,
                uri = null,
                bridge = bridge,
            )
            fail("kUnsupportedChannels open() failure must throw MultichannelWvdsdUnsupportedException")
        } catch (e: MultichannelWvdsdUnsupportedException) {
            assertEquals(
                "the exception message must be the native reason verbatim, not a re-paraphrase",
                "This WavPack-DSD file does not declare a speaker layout, so the Engine cannot name its channels.",
                e.message,
            )
        }
    }

    /**
     * An `open()` failure carrying [WavpackEngineErrorCodes.GROUP_INCONSISTENT] must
     * ALSO classify as the typed exception — the second of the two codes the native
     * OpenFd refusal can now carry.
     */
    @Test
    fun openFailure_groupInconsistent_throwsTypedException() {
        val bridge = FakeOpenFailureBridge(
            errorCode = WavpackEngineErrorCodes.GROUP_INCONSISTENT,
            errorMessage = "This WavPack-DSD file's channel group is inconsistent mid-file.",
        )
        val streamInfo = wvdsdStreamInfo(channelCount = 2)

        try {
            DsdStreamUtils.openWvdsdByteSource(
                detachedFd = -1,
                streamInfo = streamInfo,
                uri = null,
                bridge = bridge,
            )
            fail("kGroupInconsistent open() failure must throw MultichannelWvdsdUnsupportedException")
        } catch (e: MultichannelWvdsdUnsupportedException) {
            assertTrue(e.message?.contains("channel group is inconsistent") == true)
        }
    }

    /**
     * An `open()` failure carrying an UNRELATED error code (e.g. a plain read/seek
     * failure) must NOT be reclassified as the multichannel exception — only the two
     * named codes trigger the typed throw; every other cause stays generic.
     */
    @Test
    fun openFailure_unrelatedErrorCode_throwsGenericException() {
        val bridge = FakeOpenFailureBridge(
            errorCode = 2, // kReadFailed — unrelated to channel layout
            errorMessage = "read failed",
        )
        val streamInfo = wvdsdStreamInfo(channelCount = 2)

        try {
            DsdStreamUtils.openWvdsdByteSource(
                detachedFd = -1,
                streamInfo = streamInfo,
                uri = null,
                bridge = bridge,
            )
            fail("open() failure must throw")
        } catch (e: MultichannelWvdsdUnsupportedException) {
            fail("an unrelated error code must NOT classify as MultichannelWvdsdUnsupportedException")
        } catch (e: WavpackDsdNativeException) {
            assertTrue(e.message?.contains("read failed") == true)
        }
    }

    /**
     * G7 late-audit Kotlin fixup, Fix 3 [P2]. Sovereign twin of the heretical test of
     * the same name. A `kUnsupportedChannels` / `kGroupInconsistent` open() failure
     * whose native error string IS blank must fall back to a clean, listener-ready
     * sentence — NOT the pre-fixup fallback, which interpolated the (blank) `$err`
     * into its own text and produced a summary ending in a bare, uninformative dash.
     */
    @Test
    fun openFailure_blankNativeError_fallsBackToListenerReadyText() {
        val bridge = FakeOpenFailureBridge(
            errorCode = WavpackEngineErrorCodes.UNSUPPORTED_CHANNELS,
            errorMessage = "",
        )
        val streamInfo = wvdsdStreamInfo(channelCount = 2)

        try {
            DsdStreamUtils.openWvdsdByteSource(
                detachedFd = -1,
                streamInfo = streamInfo,
                uri = null,
                bridge = bridge,
            )
            fail("blank-native-error open() failure must still throw MultichannelWvdsdUnsupportedException")
        } catch (e: MultichannelWvdsdUnsupportedException) {
            assertFalse(
                "fallback must not end in a dangling '— ' with nothing after it (the pre-fixup defect)",
                e.message.orEmpty().trimEnd().endsWith("—"),
            )
            assertFalse(
                "fallback must not name the internal function or interpolate a blank value",
                e.message.orEmpty().contains("chooseDsdByteSource"),
            )
            assertEquals(MultichannelWvdsdCause.LAYOUT_UNNAMEABLE, e.refusalCause)
        }
    }
}
