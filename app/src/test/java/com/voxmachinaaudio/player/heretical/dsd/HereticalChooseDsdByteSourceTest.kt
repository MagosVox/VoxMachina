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

package com.voxmachinaaudio.player.heretical.dsd

import android.content.Context
import com.voxmachinaaudio.player.heretical.wavpack.MultichannelWvdsdUnsupportedException
import com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeException
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.InputStream

/**
 * Gate D — Wayward Fold: dispatch tests for heretical [DsdStreamUtils.chooseDsdByteSource].
 *
 * Mirrors [com.voxmachinaaudio.player.audio.wavpack.ChooseDsdByteSourceTest],
 * extended for the DST arm and the WVDSD multichannel pre-check.
 *
 * Covers Gate-D deliverable (d): all dispatch arms as far as host-testable.
 * Covers Gate-D deliverable (e): WVDSD multichannel refusal typed.
 *
 * ## Host-reachability limits
 *
 * The "WVDSD" and "DST" arms require a [Context] with a live [android.content.ContentResolver]
 * to reach the PFD-open step. On the host JVM, [android.content.ContextWrapper](null) is
 * available but ContentResolver methods throw [NullPointerException] before any PFD open.
 * Tests that hit these arms are bounded as follows:
 *   - WVDSD multichannel pre-check (channelCount > 2): fires BEFORE any PFD/native call —
 *     fully host-testable.
 *   - WVDSD stereo / DST with null context: [requireNotNull] fires as [IllegalArgumentException] —
 *     proves dispatch reached the arm (else would fire [IllegalStateException]).
 *   - WVDSD stereo / DST with stub context: ContentResolver NPE — still not [IllegalStateException].
 *   - DST multichannel (channelCount == 6): must NOT throw [MultichannelWvdsdUnsupportedException] —
 *     fully host-testable (the multichannel check is DST-absent by spec).
 */
class HereticalChooseDsdByteSourceTest {

    // ── Helpers ──────────────────────────────────────────────────────────────

    private fun rawDsdStreamInfo(channels: Int = 2): DsdStreamInfo = DsdStreamInfo(
        sampleRateHz = 2_822_400L,
        channelCount = channels,
        sampleCountPerChannel = 2_822_400L * 60L,
        dsdRate = DsdRate.DSD64,
        durationMs = 60_000L,
        blockSizePerChannel = 4096,
        dataOffset = 0L,
        dataSize = 0L,
        interleaveMode = DsdInterleaveMode.BLOCK_PER_CHANNEL,
        compressionType = "DSD ",
    )

    private fun emptyStreamFactory(): () -> InputStream? = {
        ByteArrayInputStream(ByteArray(0))
    }

    /**
     * Build a stub Context. On host JVM, ContextWrapper(null) instantiates fine;
     * ContentResolver access will NPE — which is NOT an [IllegalStateException].
     */
    private fun stubContextOrNull(): Context? = runCatching {
        android.content.ContextWrapper(null) as Context
    }.getOrNull()

    // ═══════════════════════════════════════════════════════════════════════════
    // (d) "DSD" arm — raw byte source
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `DSD arm dispatches to openDsdByteSource and returns non-null`() {
        val info = rawDsdStreamInfo().copy(compressionType = "DSD ")
        val result = DsdStreamUtils.chooseDsdByteSource(
            streamInfo = info,
            streamFactory = emptyStreamFactory(),
            context = null,
            uri = null,
        )
        assertNotNull("DSD path must return a non-null DsdByteSource", result)
        assertTrue("result must be a DsdByteSource", result is DsdByteSource)
        result?.close()
    }

    @Test
    fun `DSD arm honors trimEnd — no trailing space`() {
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

    @Test
    fun `DSD arm honors trimEnd — double trailing space`() {
        val info = rawDsdStreamInfo().copy(compressionType = "DSD  ")
        val result = DsdStreamUtils.chooseDsdByteSource(
            streamInfo = info,
            streamFactory = emptyStreamFactory(),
            context = null,
            uri = null,
        )
        // Must NOT throw ISE (that would mean else arm fired).
        result?.close()
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (d) "DST" arm — reaches the arm body
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * DST with null context → [requireNotNull] fires [IllegalArgumentException].
     * Confirms dispatch reached the DST arm (else arm would fire [IllegalStateException]).
     */
    @Test
    fun `DST arm with null context fires requireNotNull — not else-arm ISE`() {
        val info = rawDsdStreamInfo().copy(compressionType = "DST ")
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null,
                uri = null,
            )
            fail("DST dispatch with null context must throw")
        } catch (e: IllegalArgumentException) {
            assertTrue(
                "IAE message must name DST arm (got '${e.message}')",
                e.message?.contains("DST") == true,
            )
        } catch (e: IllegalStateException) {
            fail("DST compressionType fell through to else arm — dispatch routing broken: '${e.message}'")
        }
    }

    /**
     * DST with stub context, null Uri → [requireNotNull(uri)] fires [IllegalArgumentException].
     * Dispatch reached the arm and passed the context check.
     */
    @Test
    fun `DST arm with stub context and null uri fires requireNotNull-uri`() {
        val info = rawDsdStreamInfo().copy(compressionType = "DST ")
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = stubContextOrNull(),
                uri = null,
            )
            fail("DST dispatch with null uri must throw IAE")
        } catch (e: IllegalArgumentException) {
            // requireNotNull(context) or requireNotNull(uri) — both confirm DST arm reached.
            assertTrue(true)
        } catch (e: NullPointerException) {
            // Stub propagation NPE — confirms DST arm reached.
            assertTrue(true)
        } catch (e: IllegalStateException) {
            fail("DST fell through to else arm — routing broken: '${e.message}'")
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (d) "WVDSD" arm — reaches the arm body
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * WVDSD stereo with null context → IAE from requireNotNull(context).
     * Confirms dispatch reached the WVDSD arm, not the else arm.
     */
    @Test
    fun `WVDSD arm with null context is not else arm`() {
        val info = rawDsdStreamInfo().copy(compressionType = "WVDSD")
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null,
                uri = null,
            )
            fail("WVDSD dispatch with null context must throw")
        } catch (e: IllegalStateException) {
            fail("WVDSD reached else arm — dispatch broken: '${e.message}'")
        } catch (e: WavpackDsdNativeException) {
            assertTrue(true) // WVDSD arm — native exception
        } catch (e: IllegalArgumentException) {
            assertTrue(true) // requireNotNull fired — WVDSD arm confirmed
        } catch (e: NullPointerException) {
            assertTrue(true) // stub NPE — WVDSD arm confirmed
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (e) WVDSD multichannel pre-check — typed exception
    // ═══════════════════════════════════════════════════════════════════════════

    /**
     * (e) WVDSD channelCount over the ceiling → [MultichannelWvdsdUnsupportedException].
     * This fires BEFORE any PFD/native call so it is fully host-testable.
     * Assert it is EXACTLY [MultichannelWvdsdUnsupportedException] (not a parent type),
     * no string-match required — the factory discriminates by catching the typed subclass.
     *
     * Rite of the Named Ceiling G6 (defect 10): the ceiling was lifted from 2 to
     * [com.voxmachinaaudio.player.heretical.wavpack.WavpackDsdNativeBridge.MAX_CHANNELS]
     * (6) — channels=7 (over ceiling) is the fixture that now exercises this refusal;
     * channels=6 (at ceiling) must NOT throw (see the next test).
     */
    @Test
    fun `WVDSD over-ceiling pre-check throws MultichannelWvdsdUnsupportedException`() {
        val info = rawDsdStreamInfo(channels = 7).copy(compressionType = "WVDSD")
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null, // pre-check fires before requireNotNull
                uri = null,
            )
            fail("WVDSD channelCount=7 (over ceiling) must throw MultichannelWvdsdUnsupportedException")
        } catch (e: MultichannelWvdsdUnsupportedException) {
            // Exact type required — proves typed discrimination (no string inspection).
            assertNotNull(e)
        } catch (e: WavpackDsdNativeException) {
            fail("Must be MultichannelWvdsdUnsupportedException specifically, not the parent type")
        }
    }

    @Test
    fun `WVDSD channelCount 2 does not throw multichannel exception`() {
        val info = rawDsdStreamInfo(channels = 2).copy(compressionType = "WVDSD")
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null,
                uri = null,
            )
            // Should reach requireNotNull or native failure, not multichannel exception.
        } catch (e: MultichannelWvdsdUnsupportedException) {
            fail("Stereo WVDSD must NOT throw MultichannelWvdsdUnsupportedException")
        } catch (_: IllegalArgumentException) {
            // requireNotNull — past multichannel check, arm confirmed.
        } catch (_: WavpackDsdNativeException) {
            // native failure — arm confirmed.
        } catch (_: NullPointerException) {
            // stub NPE — arm confirmed.
        }
    }

    /**
     * WVDSD at exactly the new ceiling (6ch, the previous refusal fixture pre-G6) must
     * NOT throw the ceiling exception — dispatch proceeds past the pre-check into
     * `requireNotNull(context)`. This is the census-membership-delta proof for the
     * heretical arm's dispatch layer, mirroring the sovereign
     * `WavpackHeaderProbeTest.parseFromStream_id_channel_info_after_id_dsd_block_admits_multichannel_at_ceiling`
     * admission-layer proof.
     */
    @Test
    fun `WVDSD channelCount 6 (at ceiling) does not throw multichannel exception`() {
        val info = rawDsdStreamInfo(channels = 6).copy(compressionType = "WVDSD")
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
     * (e) DST with channelCount == 6 must NOT throw [MultichannelWvdsdUnsupportedException].
     * DST multichannel (up to 5.1) is supported; the multichannel pre-check is WVDSD-only.
     */
    @Test
    fun `DST multichannel does NOT throw MultichannelWvdsdUnsupportedException`() {
        val info = rawDsdStreamInfo(channels = 6).copy(compressionType = "DST ")
        try {
            DsdStreamUtils.chooseDsdByteSource(
                streamInfo = info,
                streamFactory = emptyStreamFactory(),
                context = null,
                uri = null,
            )
        } catch (e: MultichannelWvdsdUnsupportedException) {
            fail("DST multichannel must NOT throw MultichannelWvdsdUnsupportedException — DST supports multichannel")
        } catch (_: IllegalArgumentException) {
            // requireNotNull — past multichannel check, correct.
        } catch (_: DstDecodeFailure) {
            // DST arm reached native path — correct.
        } catch (_: NullPointerException) {
            // stub NPE — DST arm reached, correct.
        }
    }

    // ═══════════════════════════════════════════════════════════════════════════
    // (d) else arm — unknown codec crash-loud
    // ═══════════════════════════════════════════════════════════════════════════

    @Test
    fun `unknown compressionType throws IllegalStateException naming the codec`() {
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
                "Error message must name the unrecognised codec '???' (got '${e.message}')",
                e.message?.contains("???") == true,
            )
        }
    }
}
