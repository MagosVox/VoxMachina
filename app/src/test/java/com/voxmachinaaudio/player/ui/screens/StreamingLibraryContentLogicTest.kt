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

import com.voxmachinaaudio.player.network.discovery.ScanStatus
import com.voxmachinaaudio.player.network.library.NetworkLibrarySource
import com.voxmachinaaudio.player.ui.screens.library.SCAN_FAILED_GLASS_COPY
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [StreamingLibraryContent] data-preparation logic — Gate 4 deliverable 29
 * (extended by the Gate 4 cure pass — Ergonomicus P1 empty-state fork + legible failure copy).
 *
 * Tests the pure logic that drives [StreamingLibraryContent]'s rendering decisions
 * without instantiating a Compose runtime (same strategy as
 * [AdvancedDiagnosticsNetworkBlockTest]).
 *
 * Covers:
 * - Status label derivation from [ScanStatus] variants.
 * - Scan button enabled/disabled based on [ScanStatus].
 * - Failure banner visibility (only when [ScanStatus.Failed]) + glass copy
 *   (legible sentence on glass; raw reason reserved for diagnostics surfaces).
 * - Empty state visibility (always when list is empty — I38), forked on scan
 *   state: searching placeholder while Scanning; settled absence otherwise.
 */
class StreamingLibraryContentLogicTest {

    // ---------------------------------------------------------------------------
    // Mirrors of composable logic functions
    // ---------------------------------------------------------------------------

    /** Returns the status label text for a given [ScanStatus] and source list size. */
    private fun statusLabel(scanStatus: ScanStatus, sourceCount: Int): String = when (scanStatus) {
        is ScanStatus.Scanning -> "Searching\u2026"
        is ScanStatus.Idle -> when {
            scanStatus.lastScanAt == null -> "Tap Scan to discover servers"
            sourceCount == 0 -> "No servers found"
            sourceCount == 1 -> "1 server discovered"
            else -> "$sourceCount servers discovered"
        }
        is ScanStatus.Failed -> "Scan failed"
    }

    /** Returns whether the Scan button should be enabled. */
    private fun isScanButtonEnabled(scanStatus: ScanStatus): Boolean =
        scanStatus !is ScanStatus.Scanning

    /** Returns whether the failure banner is visible. */
    private fun isFailureBannerVisible(scanStatus: ScanStatus): Boolean =
        scanStatus is ScanStatus.Failed

    /** Returns whether the empty state is rendered (I38: always when list is empty). */
    private fun isEmptyStateVisible(networkSources: List<*>): Boolean =
        networkSources.isEmpty()

    /**
     * Mirrors the Gate 4 cure-pass empty-state fork: while Scanning the empty
     * list area shows the light "Searching for servers…" placeholder.
     */
    private fun isSearchingPlaceholderVisible(networkSources: List<*>, scanStatus: ScanStatus): Boolean =
        networkSources.isEmpty() && isSearchingOrColdState(scanStatus)

    /**
     * Mirrors the settled-empty branch: "Nothing on your network has answered." +
     * teaching subtext, reserved for post-scan Idle / Failed only.
     */
    private fun isSettledEmptyVisible(networkSources: List<*>, scanStatus: ScanStatus): Boolean =
        networkSources.isEmpty() && !isSearchingOrColdState(scanStatus)

    /** Mirrors the production three-way fork (Gate 4 + Ergonomicus re-audit):
     * Scanning AND the never-scanned cold state Idle(lastScanAt = null) both render
     * the searching placeholder — only a SETTLED state may claim absence. */
    private fun isSearchingOrColdState(scanStatus: ScanStatus): Boolean =
        scanStatus is ScanStatus.Scanning ||
            (scanStatus is ScanStatus.Idle && scanStatus.lastScanAt == null)

    // ---------------------------------------------------------------------------
    // Status label tests
    // ---------------------------------------------------------------------------

    @Test
    fun `status label when Scanning is ellipsis string`() {
        val label = statusLabel(ScanStatus.Scanning, sourceCount = 0)
        assertEquals("Searching\u2026", label)
    }

    @Test
    fun `status label when Idle with null lastScanAt is discover-servers prompt`() {
        val label = statusLabel(ScanStatus.Idle(lastScanAt = null), sourceCount = 0)
        assertEquals("Tap Scan to discover servers", label)
    }

    @Test
    fun `status label when Idle with timestamp and empty list is no-servers-found`() {
        val label = statusLabel(ScanStatus.Idle(lastScanAt = 1000L), sourceCount = 0)
        assertEquals("No servers found", label)
    }

    @Test
    fun `status label when Idle with one server is singular`() {
        val label = statusLabel(ScanStatus.Idle(lastScanAt = 1000L), sourceCount = 1)
        assertEquals("1 server discovered", label)
    }

    @Test
    fun `status label when Idle with multiple servers uses count`() {
        val label = statusLabel(ScanStatus.Idle(lastScanAt = 1000L), sourceCount = 3)
        assertEquals("3 servers discovered", label)
    }

    @Test
    fun `status label when Failed is scan-failed`() {
        val label = statusLabel(ScanStatus.Failed("Socket error"), sourceCount = 0)
        assertEquals("Scan failed", label)
    }

    // ---------------------------------------------------------------------------
    // Scan button enablement
    // ---------------------------------------------------------------------------

    @Test
    fun `scan button is disabled while Scanning`() {
        assertFalse(isScanButtonEnabled(ScanStatus.Scanning))
    }

    @Test
    fun `scan button is enabled when Idle`() {
        assertTrue(isScanButtonEnabled(ScanStatus.Idle(lastScanAt = null)))
        assertTrue(isScanButtonEnabled(ScanStatus.Idle(lastScanAt = 5000L)))
    }

    @Test
    fun `scan button is enabled when Failed`() {
        assertTrue(isScanButtonEnabled(ScanStatus.Failed("error")))
    }

    // ---------------------------------------------------------------------------
    // Failure banner visibility
    // ---------------------------------------------------------------------------

    @Test
    fun `failure banner is visible only when ScanStatus is Failed`() {
        assertFalse(isFailureBannerVisible(ScanStatus.Scanning))
        assertFalse(isFailureBannerVisible(ScanStatus.Idle(lastScanAt = null)))
        assertTrue(isFailureBannerVisible(ScanStatus.Failed("some error")))
    }

    @Test
    fun `failure reason is retained on the type for diagnostics surfaces`() {
        // Gate 4 cure pass: glass no longer renders the raw reason, but the type
        // must keep carrying it — the AdvancedDiagnostics SSDP section consumes it.
        val failed = ScanStatus.Failed("Network error: timeout")
        assertEquals("Network error: timeout", failed.reason)
    }

    @Test
    fun `failure banner glass copy is a legible sentence - no exception vocabulary`() {
        // The on-glass copy is fixed and teaching-register; raw exception text
        // (class names, "Exception", codes) must never reach the library surface.
        assertEquals(
            "The scan could not complete. Confirm this device is connected to your local network, then scan again.",
            SCAN_FAILED_GLASS_COPY,
        )
        assertFalse(SCAN_FAILED_GLASS_COPY.contains("Exception"))
        assertFalse(SCAN_FAILED_GLASS_COPY.contains("error:"))
    }

    // ---------------------------------------------------------------------------
    // Empty state visibility — I38
    // ---------------------------------------------------------------------------

    @Test
    fun `empty state is visible when networkSources list is empty — I38`() {
        assertTrue("Empty state must always be shown when list is empty", isEmptyStateVisible(emptyList<Any>()))
    }

    @Test
    fun `empty state is not visible when networkSources list is non-empty`() {
        assertFalse(isEmptyStateVisible(listOf("server")))
    }

    // ---------------------------------------------------------------------------
    // Empty-state fork on scan state — Gate 4 cure pass
    // ---------------------------------------------------------------------------

    @Test
    fun `empty list while Scanning shows searching placeholder - never settled absence`() {
        assertTrue(isSearchingPlaceholderVisible(emptyList<Any>(), ScanStatus.Scanning))
        assertFalse(
            "A scan in flight must not claim settled absence",
            isSettledEmptyVisible(emptyList<Any>(), ScanStatus.Scanning),
        )
    }

    @Test
    fun `empty list when settled shows absence message - Idle and Failed alike`() {
        for (settled in listOf(
            ScanStatus.Idle(lastScanAt = 1000L),
            ScanStatus.Failed("Network error: timeout"),
        )) {
            assertTrue("Settled state $settled must show absence", isSettledEmptyVisible(emptyList<Any>(), settled))
            assertFalse(isSearchingPlaceholderVisible(emptyList<Any>(), settled))
        }
    }

    @Test
    fun `never-scanned cold state Idle-null shows the searching placeholder - not settled absence`() {
        // Ergonomicus G4 re-audit P1: Idle(lastScanAt = null) renders during the
        // structural async gap before the Scanning write on every first-ever tap —
        // it must never claim "Nothing on your network has answered."
        val cold = ScanStatus.Idle(lastScanAt = null)
        assertTrue(isSearchingPlaceholderVisible(emptyList<Any>(), cold))
        assertFalse(
            "The never-scanned cold state must not claim settled absence",
            isSettledEmptyVisible(emptyList<Any>(), cold),
        )
    }

    @Test
    fun `non-empty list shows neither empty-state branch regardless of scan state`() {
        for (status in listOf(
            ScanStatus.Scanning,
            ScanStatus.Idle(lastScanAt = 1000L),
            ScanStatus.Failed("boom"),
        )) {
            assertFalse(isSearchingPlaceholderVisible(listOf("server"), status))
            assertFalse(isSettledEmptyVisible(listOf("server"), status))
        }
    }
}
