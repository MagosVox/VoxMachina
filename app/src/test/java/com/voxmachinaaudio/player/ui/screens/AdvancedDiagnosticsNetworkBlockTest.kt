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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.audio.source.network.NetworkStreamDescriptor
import com.voxmachinaaudio.player.audio.source.network.TranscodingVerdict
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackSnapshot
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for the Advanced Diagnostics "NETWORK SOURCE" block logic.
 *
 * SNC Campaign II Gate 3 — Amendment AS. Invariants I31, I34.
 *
 * The block in [AdvancedDiagnosticsScreen] is a conditional composable gated on
 * `diag.workflow?.networkDescriptor != null`. Within the block, three rows are rendered:
 * - Content-Type observed (static from descriptor)
 * - Range seeking (live from snapshot.networkRangeUnsupportedLive)
 * - Transcoding verdict (static from descriptor)
 *
 * These tests exercise the data-preparation logic — the conditions and string derivations
 * that map snapshot data to row text — rather than the composable rendering itself
 * (which requires an instrumented Compose runtime).
 *
 * This is the same strategy used by [com.voxmachinaaudio.player.ui.components.RenderPipelineCardFormatResamplerFilterTest]:
 * pin the logic contract without a Compose runtime.
 */
class AdvancedDiagnosticsNetworkBlockTest {

    // ========================================================================
    // Helpers — mirrors the composable's data-preparation logic
    // ========================================================================

    /**
     * Returns whether the "NETWORK SOURCE" block is visible for a given snapshot.
     * Mirrors: `if (networkDescriptor != null)` in [AdvancedDiagnosticsScreen].
     */
    private fun isBlockVisible(snapshot: OneFilePlaybackSnapshot?): Boolean =
        snapshot?.networkDescriptor != null

    /**
     * Returns the "Content-Type observed" row value for a given descriptor.
     * Mirrors: `networkDescriptor.observedContentType ?: "(not provided by server)"`
     */
    private fun contentTypeRow(descriptor: NetworkStreamDescriptor): String =
        descriptor.observedContentType ?: "(not provided by server)"

    /**
     * Returns the "Range seeking" row value for a given snapshot.
     * Mirrors the composable's when-branch on networkRangeUnsupportedLive (Option B, I34).
     */
    private fun rangeSeeking(snapshot: OneFilePlaybackSnapshot): String {
        val rangeUnsupportedLive = snapshot.networkRangeUnsupportedLive
        return when {
            rangeUnsupportedLive == true ->
                "unsupported (server returned 200 on Range request)"
            else -> "supported"
        }
    }

    /**
     * Returns the "Transcoding verdict" row value for a given descriptor.
     * Mirrors the composable's when-branch on transcodingVerdict.
     */
    private fun transcodingVerdict(descriptor: NetworkStreamDescriptor): String =
        when (val v = descriptor.transcodingVerdict) {
            TranscodingVerdict.Clean ->
                "Clean (observed matches advertised MIME)"
            is TranscodingVerdict.Transcoded ->
                "Transcoded: advertised ${v.advertised}, observed ${v.observed}"
            TranscodingVerdict.Unverifiable ->
                "Unverifiable (server omitted Content-Type)"
        }

    // ========================================================================
    // A. Block hidden when networkDescriptor == null (local session)
    // ========================================================================

    @Test
    fun `block is hidden when networkDescriptor is null — local session`() {
        val snapshot = OneFilePlaybackSnapshot(
            state = OneFilePlaybackState.PLAYING,
            request = null,
            probedFormat = null,
            admissionResult = null,
            transformSummary = null,
            fileDurationMs = null,
            targetFrames = null,
            terminalResult = null,
            lastError = null,
            networkDescriptor = null,
            networkRangeUnsupportedLive = null,
        )
        assertFalse("Block must be hidden when networkDescriptor is null", isBlockVisible(snapshot))
    }

    @Test
    fun `block is hidden when workflow snapshot is null`() {
        assertFalse("Block must be hidden when workflow snapshot is null", isBlockVisible(null))
    }

    // ========================================================================
    // B. Block visible, Range seeking rows
    // ========================================================================

    @Test
    fun `range seeking shows supported when networkRangeUnsupportedLive is false`() {
        val snapshot = networkSnapshot(rangeUnsupportedLive = false)
        assertEquals("supported", rangeSeeking(snapshot))
    }

    @Test
    fun `range seeking shows unsupported message when networkRangeUnsupportedLive is true`() {
        val snapshot = networkSnapshot(rangeUnsupportedLive = true)
        assertEquals(
            "unsupported (server returned 200 on Range request)",
            rangeSeeking(snapshot),
        )
    }

    @Test
    fun `range seeking shows supported when networkRangeUnsupportedLive is null`() {
        // null means "no post-open seek has yet determined support" — defaults to "supported"
        val snapshot = networkSnapshot(rangeUnsupportedLive = null)
        assertEquals("supported", rangeSeeking(snapshot))
    }

    // ========================================================================
    // C. Content-Type row
    // ========================================================================

    @Test
    fun `content-type row shows observed value when server provided it`() {
        val descriptor = descriptor(observedContentType = "audio/flac")
        assertEquals("audio/flac", contentTypeRow(descriptor))
    }

    @Test
    fun `content-type row shows not-provided sentinel when server omitted header`() {
        val descriptor = descriptor(observedContentType = null)
        assertEquals("(not provided by server)", contentTypeRow(descriptor))
    }

    // ========================================================================
    // D. Transcoding verdict row
    // ========================================================================

    @Test
    fun `transcoding verdict Clean produces clean message`() {
        val descriptor = descriptor(verdict = TranscodingVerdict.Clean)
        assertEquals(
            "Clean (observed matches advertised MIME)",
            transcodingVerdict(descriptor),
        )
    }

    @Test
    fun `transcoding verdict Transcoded produces mismatch message with both MIMEs`() {
        val descriptor = descriptor(
            verdict = TranscodingVerdict.Transcoded(
                advertised = "audio/flac",
                observed = "audio/mpeg",
            )
        )
        assertEquals(
            "Transcoded: advertised audio/flac, observed audio/mpeg",
            transcodingVerdict(descriptor),
        )
    }

    @Test
    fun `transcoding verdict Unverifiable produces unverifiable message`() {
        val descriptor = descriptor(verdict = TranscodingVerdict.Unverifiable)
        assertEquals(
            "Unverifiable (server omitted Content-Type)",
            transcodingVerdict(descriptor),
        )
    }

    // ========================================================================
    // E. Block visible when networkDescriptor is set
    // ========================================================================

    @Test
    fun `block is visible when networkDescriptor is non-null`() {
        val snapshot = networkSnapshot(rangeUnsupportedLive = false)
        assertTrue("Block must be visible when networkDescriptor is non-null", isBlockVisible(snapshot))
    }

    // ========================================================================
    // Helpers — test data builders
    // ========================================================================

    private fun descriptor(
        observedContentType: String? = "audio/flac",
        verdict: TranscodingVerdict = TranscodingVerdict.Clean,
    ) = NetworkStreamDescriptor(
        observedContentType = observedContentType,
        rangeUnsupported = false,
        transcodingVerdict = verdict,
    )

    private fun networkSnapshot(
        rangeUnsupportedLive: Boolean?,
        descriptor: NetworkStreamDescriptor = descriptor(),
    ) = OneFilePlaybackSnapshot(
        state = OneFilePlaybackState.PLAYING,
        request = null,
        probedFormat = null,
        admissionResult = null,
        transformSummary = null,
        fileDurationMs = null,
        targetFrames = null,
        terminalResult = null,
        lastError = null,
        networkDescriptor = descriptor,
        networkRangeUnsupportedLive = rangeUnsupportedLive,
    )
}
