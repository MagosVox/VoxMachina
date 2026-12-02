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

package com.voxmachinaaudio.player

import com.voxmachinaaudio.player.network.content.BrowseOutcome
import com.voxmachinaaudio.player.network.content.ContentDirectoryBrowser
import com.voxmachinaaudio.player.network.library.BrowsePageResult
import com.voxmachinaaudio.player.network.library.BrowseSort
import com.voxmachinaaudio.player.network.library.LibrarySource
import com.voxmachinaaudio.player.network.library.NetworkLibrarySource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emptyFlow
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Unit tests for [needsDiscoveryForBrowseSource] — the pure `needsDiscovery`
 * derivation extracted from the `Screen.ContentDirectoryBrowse.route`
 * `DisposableEffect` (Walked Seam G2 Cure 3, Logis P1). Runs on the plain JVM
 * unit-test classpath with no Compose runtime.
 */
class NeedsDiscoveryForBrowseSourceTest {

    /** Never invoked by this pure predicate — throws if it ever is. */
    private val neverCalledBrowser = object : ContentDirectoryBrowser {
        override suspend fun browse(
            controlUrl: String,
            containerId: String,
            startingIndex: Int,
            requestedCount: Int,
        ): BrowseOutcome = throw AssertionError("browse() must not be called by this pure predicate")
    }

    /** Minimal non-network [LibrarySource] fake (stands in for a native-tongue lane). */
    private class FakeNativeLibrarySource(override val serverId: String) : LibrarySource {
        override val friendlyName: String = "Fake $serverId"
        override fun browseTracks(
            containerId: String,
            requestedPageSize: Int,
            sort: BrowseSort,
        ): Flow<BrowsePageResult> = emptyFlow()
        override fun sortCapabilities(containerId: String): Set<BrowseSort> = emptySet()
        override fun supportsSearch(): Boolean = false
    }

    @Test
    fun `null resolvedSource fails safe to true`() {
        assertTrue(
            "An unresolved source must fail-safe to holding discovery",
            needsDiscoveryForBrowseSource(null),
        )
    }

    @Test
    fun `a NetworkLibrarySource (DLNA) needs discovery`() {
        val dlnaSource = NetworkLibrarySource(
            serverId = "dlna-1",
            friendlyName = "DLNA Server",
            controlUrl = "http://192.168.1.10:8200/ctl",
            contentDirectoryClient = neverCalledBrowser,
            scope = CoroutineScope(SupervisorJob()),
        )
        assertTrue(
            "A DLNA NetworkLibrarySource must hold discovery",
            needsDiscoveryForBrowseSource(dlnaSource),
        )
    }

    @Test
    fun `a non-network LibrarySource (native lane) does not need discovery`() {
        val nativeSource = FakeNativeLibrarySource("subsonic-1")
        assertFalse(
            "A resolved non-network (native-tongue) source must not hold discovery",
            needsDiscoveryForBrowseSource(nativeSource),
        )
    }
}
