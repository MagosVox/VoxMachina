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

package com.voxmachinaaudio.player.network.trust

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-grep enforcement — [TlsFirstContactInspector] is SOLE-callable from
 * [com.voxmachinaaudio.player.network.enrollment.ServerEnrollmentFacade]
 * (that class's own KDoc "SOLE LAWFUL CALLER"). Native Tongues G2 Gate C wave
 * 2c, deliverable 1 (`memory/proposed/campaign_rite_of_the_second_tongue.md`
 * §2.5, §4 Gate C). Mirrors the house idiom
 * (`JellyfinEgressWallSourceGrepTest` et al.) — a static grep pin, not a
 * runtime assertion, since the constraint is about WHO calls a method, not
 * what it returns.
 */
class TlsFirstContactInspectorSourceGrepTest {

    private val mainSourceRoot = File("src/main/java/com/voxmachinaaudio/player")

    @Test
    fun `no production caller of TlsFirstContactInspector outside ServerEnrollmentFacade and network trust itself`() {
        val callers = mainSourceRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("TlsFirstContactInspector.inspect(") }
            .map { it.relativeTo(mainSourceRoot).path.replace('\\', '/') }
            .toList()

        val lawful = callers.filter {
            it == "network/enrollment/ServerEnrollmentFacade.kt" || it.startsWith("network/trust/")
        }
        val unlawful = callers - lawful.toSet()

        assertTrue(
            "TlsFirstContactInspector.inspect() called from outside the enrollment facade: $unlawful",
            unlawful.isEmpty(),
        )
        assertTrue(
            "expected ServerEnrollmentFacade to actually call the inspector (a stale/broken pin otherwise)",
            callers.contains("network/enrollment/ServerEnrollmentFacade.kt"),
        )
    }
}
