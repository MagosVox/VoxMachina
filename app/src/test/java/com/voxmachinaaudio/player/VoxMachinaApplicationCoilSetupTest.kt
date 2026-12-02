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

import coil3.SingletonImageLoader
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Structural verification that [VoxMachinaApplication] wires the Coil 3 singleton [ImageLoader]
 * factory for LAN-gated network art loading.
 *
 * **Why not an instrumented Coil integration test:**
 * [coil3.ImageLoader] requires an Android [android.content.Context] and OkHttp's network
 * stack to actually resolve HTTP URIs. Full end-to-end art loading (HTTP URI → OkHttp
 * call → SSRF gate → bitmap delivery) must be validated on hardware:
 *
 * **Hardware verification checklist:**
 * 1. Build a debug APK and install on TC44Grip or UGREEN CM720 test device.
 * 2. Tap a UPnP/DLNA network track whose DIDL `albumArtUri` is an HTTP URI.
 * 3. Verify the in-app NowPlayingScreen shows album art (not the vinyl-groove placeholder).
 * 4. Verify local `content://` tracks continue to show album art (FileFetcher path unchanged).
 * 5. Verify the ambient-background palette fires for network tracks. [AmbientBackground] now
 *    uses [SingletonImageLoader.get] (SNC closure fix: P1-A), so this path is SSRF-gated.
 *
 * **What this test covers:**
 * - [VoxMachinaApplication] implements [SingletonImageLoader.Factory] (structural contract).
 *
 * **Coil SSRF interceptor runtime-refusal behaviour — deferred to hardware tier:**
 * The OkHttp network interceptor's actual refusal of non-LAN redirect targets (returning a
 * synthetic 403 on the redirect hop) requires an active Coil [coil3.ImageLoader] running
 * against a real OkHttp network fetcher, which is not exercisable at JVM unit-test tier
 * without significant mocking infrastructure. The [isLanRoutable] guard function itself is
 * unit-tested at [com.voxmachinaaudio.player.network.stream.NetworkInputStreamSsrfGuardTest]
 * tier. Hardware verification: run the app against a controlled DLNA server that returns an
 * art URL with a 302 redirect to a non-LAN host (e.g., 1.2.3.4); verify the art request is
 * refused at the Coil layer (vinyl-groove placeholder shown, no socket connection to non-LAN
 * host). This exercises the `addNetworkInterceptor` per-hop firing semantics (WL-10 discipline).
 */
class VoxMachinaApplicationCoilSetupTest {

    @Test
    fun `VoxMachinaApplication implements SingletonImageLoader Factory`() {
        // Verify the contract is implemented at the class level — the factory interface
        // is what Coil checks via applicationContext cast in SingletonImageLoader.newImageLoader.
        val instance = VoxMachinaApplication()
        assertTrue(
            "VoxMachinaApplication must implement SingletonImageLoader.Factory so Coil picks it up " +
                "via the applicationContext cast in SingletonImageLoader.newImageLoader",
            instance is SingletonImageLoader.Factory,
        )
    }
}
