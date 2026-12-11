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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source pin (no behavioural harness: lifecycle-runtime-testing is not a test dependency, both
 * effects sit inline inside very large screens, and the Robolectric native runtime is unreliable
 * on this forge): the browse-session discovery lease is acquired in the body of a
 * `LifecycleStartEffect` and released inside its `onStopOrDispose`.
 */
class DiscoveryLeaseLifecycleSourcePinTest {

    private fun read(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (c in listOf(File(dir, "app/$rel"), File(dir, rel))) if (c.isFile) return c.readText()
            dir = dir.parentFile
        }
        error("Could not locate $rel")
    }

    private fun assertLeaseShape(src: String, label: String) {
        assertTrue(
            "$label: acquire in the LifecycleStartEffect body, release inside onStopOrDispose",
            Regex(
                """LifecycleStartEffect\([^)]*\)\s*\{[\s\S]{0,600}\.acquire\([\s\S]{0,300}onStopOrDispose\s*\{[\s\S]{0,200}\.release\(""",
            ).containsMatchIn(src),
        )
        assertFalse(
            "$label: the DisposableEffect acquire form is gone",
            Regex("""DisposableEffect\([^)]*\)\s*\{\s*\w+\??\.acquire\(""").containsMatchIn(src),
        )
        assertFalse("$label: no hand-rolled lifecycle observer for the lease", src.contains("acquireIfNotHeld"))
    }

    @Test
    fun `library screen discovery lease follows start and stop`() {
        assertLeaseShape(read("src/main/java/com/voxmachinaaudio/player/ui/screens/LibraryScreen.kt"), "LibraryScreen")
    }

    @Test
    fun `main activity browse route discovery lease follows start and stop`() {
        assertLeaseShape(read("src/main/java/com/voxmachinaaudio/player/MainActivity.kt"), "MainActivity")
    }
}
