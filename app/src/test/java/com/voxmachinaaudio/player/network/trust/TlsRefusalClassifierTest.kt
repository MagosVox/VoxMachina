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

import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/**
 * [TlsRefusalClassifier] — Native Tongues G2 Gate C wave 2c, deliverable 3.
 *
 * **`pinRequired()` excised (Rite of the Walked Seam, Gate 5, Cure 3, P1-7).**
 * It carried zero production callers. Rung 3 is reachable but always
 * fail-closed — a public-CA-enrolled host whose chain later fails system
 * trust hits it (see [TlsTrustLadder.PinRequiredException]'s own KDoc) — so
 * the classifier was dead code regardless of reachability. The two direct-exception/
 * cause-chain cases that method's own tests once covered are gone with it;
 * [pinMismatch]'s equivalent coverage stays. [TlsPinRequiredClassifierExcisedSourceGrepTest]
 * pins the excision itself.
 */
class TlsRefusalClassifierTest {

    @Test
    fun `finds PinMismatchException nested three levels deep (JSSE plus JellyfinApiException wrap shape)`() {
        val mismatch = TlsTrustLadder.PinMismatchException("host", 443, "srv-1")
        val handshake = javax.net.ssl.SSLHandshakeException("handshake failed").apply { initCause(mismatch) }
        val opsFailure = com.voxmachinaaudio.player.network.jellyfin.JellyfinApiException.OpsFailure(0, "handshake failed", cause = handshake)

        assertSame(mismatch, TlsRefusalClassifier.pinMismatch(opsFailure))
    }

    @Test
    fun `an ordinary IOException with no ladder refusal in its chain -- pinMismatch null`() {
        val ordinary = IOException("connection reset")

        assertNull(TlsRefusalClassifier.pinMismatch(ordinary))
    }

    @Test
    fun `null input -- pinMismatch null, no crash`() {
        assertNull(TlsRefusalClassifier.pinMismatch(null))
    }

    @Test
    fun `self-referential cause chain does not infinite-loop`() {
        val a = IOException("a")
        val b = IOException("b", a)
        a.initCause(b) // pathological cycle -- must never happen in real JSSE, guarded anyway.

        // Must terminate (the bounded walk's own job) and find nothing, since
        // neither a nor b is a ladder refusal.
        assertNull(TlsRefusalClassifier.pinMismatch(a))
    }
}

/**
 * Census pin — Rite of the Walked Seam, Gate 5, Cure 3 (P1-7). Guards
 * against a regression re-introducing `TlsRefusalClassifier.pinRequired(` —
 * it was excised as dead code (zero production callers). Rung 3 is reachable
 * but always fail-closed (see [TlsTrustLadder.PinRequiredException]'s KDoc),
 * so the classifier was dead regardless of reachability. A future caller
 * re-wiring rung 3 must restore the classifier ALONGSIDE that new caller,
 * not silently.
 */
class TlsPinRequiredClassifierExcisedSourceGrepTest {

    @Test
    fun `pinRequired( does not appear anywhere in TlsRefusalClassifier's own source`() {
        val src = readSource("network/trust/TlsRefusalClassifier.kt")
        assertFalse(
            "TlsRefusalClassifier.pinRequired() was excised at Rite of the Walked Seam, Gate 5, " +
                "Cure 3 (P1-7) -- zero production callers; rung 3 is reachable but always fail-closed, " +
                "so the classifier was dead code regardless. Re-introducing it needs a " +
                "live caller alongside it, not a silent restoration.",
            src.contains("fun pinRequired("),
        )
    }

    @Test
    fun `no production source under app-src-main references TlsRefusalClassifier-pinRequired`() {
        val mainRoot = findMainRoot()
        val offenders = mainRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .filter { it.readText().contains("TlsRefusalClassifier.pinRequired(") }
            .toList()
        assertTrue(
            "Found production callers of the excised TlsRefusalClassifier.pinRequired(): " +
                offenders.map { it.path },
            offenders.isEmpty(),
        )
    }

    private fun readSource(relativePath: String): String =
        File(findMainRoot(), relativePath).readText()

    private fun findMainRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("main source root not found")
    }
}
