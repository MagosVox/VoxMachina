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

package com.voxmachinaaudio.player.network.util

import com.voxmachinaaudio.player.common.FidelityPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Unbrokered Byte, Gate C — structural pins for three §9 mandates
 * (`memory/proposed/campaign_rite_of_the_unbrokered_byte.md` §9 items 1, 3, 8).
 *
 * **Item 1 — admission reads no policy.** Gate A's functional refusal tests
 * ([com.voxmachinaaudio.player.engine.queue.QueueEventBridgeGateAFidelityWitnessTest]
 * and siblings) prove the refusal FIRES; this file proves it fires under every
 * [FidelityPolicy] by construction — [FidelityWitness] structurally cannot read
 * one (no method parameter, no field, no import), so `BIT_PERFECT` /
 * `SOURCE_MATCHING` / `WIDE` are indistinguishable to it
 * (INV-TRANSCODE-ALWAYS-REFUSED). The per-policy loop makes the triple explicit.
 *
 * **Item 3 — the discard-only header probe carries no witness.** The 512-byte
 * DSD header probe (`QueueEventBridge.openHttpDsdHeaderStream`) never feeds a
 * decoder, so it deliberately does NOT thread `advertisedMimeType` /
 * `serverDeclaredTranscode` into `NetworkInputStream.open` — its
 * `TranscodingRefused` branch is exhaustiveness-only, structurally unreachable.
 * Pinned by source shape (the same idiom as
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStreamRangeWitnessSourceGrepTest]).
 *
 * **Item 8 — INV-BADGE-UNTOUCHED.** `RenderFidelityComputer` / `StructuralTruth`
 * remain pure chain-shape witnesses of playback: no reference to the admission
 * machinery ([FidelityWitness], `TranscodingDetector`, `StreamOpenOutcome`)
 * may appear in either file. (The rite-wide no-diff was additionally verified
 * against the pre-Gate-A baseline at Gate C close: `git diff f8435e07b~1..HEAD`
 * touches neither file.)
 */
class UnbrokeredByteGateCPinsTest {

    // ========================================================================
    // §9 item 1 — policy-blindness of the admission witness
    // ========================================================================

    @Test
    fun `FidelityWitness has no method parameter or field of type FidelityPolicy`() {
        val witnessClass = FidelityWitness::class.java
        val offendingMethods = witnessClass.declaredMethods.filter { m ->
            m.parameterTypes.any { it == FidelityPolicy::class.java }
        }
        assertTrue(
            "no FidelityWitness method may take a FidelityPolicy — admission reads no policy " +
                "(INV-TRANSCODE-ALWAYS-REFUSED); offenders: $offendingMethods",
            offendingMethods.isEmpty(),
        )
        val offendingFields = witnessClass.declaredFields.filter { it.type == FidelityPolicy::class.java }
        assertTrue(
            "no FidelityWitness field may hold a FidelityPolicy; offenders: $offendingFields",
            offendingFields.isEmpty(),
        )
    }

    @Test
    fun `FidelityWitness source imports no FidelityPolicy`() {
        val src = findSourceFile("network/util/FidelityWitness.kt").readText()
        assertFalse(
            "FidelityWitness.kt must never import FidelityPolicy — the admission oracle is policy-blind",
            Regex("""^import .*FidelityPolicy""", RegexOption.MULTILINE).containsMatchIn(src),
        )
    }

    @Test
    fun `both witness legs refuse identically under BIT_PERFECT and SOURCE_MATCHING and WIDE`() {
        // The witness takes no policy input, so the loop is the explicit statement of
        // the §9 item-1 triple: whatever policy is active in the process, the refusal
        // verdict is the same object-for-object answer.
        for (policy in FidelityPolicy.values()) {
            val leg1 = FidelityWitness.declaredTranscodeRefusal(
                serverDeclaredTranscode = true,
                advertisedMimeType = "audio/dsf",
            )
            assertNotNull("Leg 1 must refuse a declared transcode under $policy", leg1)
            assertEquals("audio/dsf", leg1!!.advertised)

            val leg2 = FidelityWitness.headerMimeRefusal(
                advertisedMimeType = "audio/flac",
                observedContentType = "audio/mpeg",
            )
            assertNotNull("Leg 2 must refuse a header-MIME contradiction under $policy", leg2)
            assertEquals("audio/mpeg", leg2!!.observed)

            // Negative control per policy: clean evidence admits under every policy too.
            assertNull(
                FidelityWitness.declaredTranscodeRefusal(false, "audio/flac"),
            )
            assertNull(
                FidelityWitness.headerMimeRefusal("audio/flac", "audio/flac"),
            )
        }
    }

    // ========================================================================
    // §9 item 3 — the discard-only probe open is NOT witness-instrumented
    // ========================================================================

    @Test
    fun `openHttpDsdHeaderStream passes neither advertisedMimeType nor serverDeclaredTranscode to open`() {
        val src = findSourceFile("engine/queue/QueueEventBridge.kt").readText()
        val start = src.indexOf("private suspend fun openHttpDsdHeaderStream")
        assertTrue("openHttpDsdHeaderStream not found — update this pin", start >= 0)
        val end = src.indexOf("private sealed class HttpDsdHeaderResult", start)
        assertTrue("HttpDsdHeaderResult marker not found — update this pin", end > start)
        val probeRegion = src.substring(start, end)

        assertFalse(
            "the 512-byte discard probe must NOT thread advertisedMimeType into NetworkInputStream.open — " +
                "it never feeds a decoder and carries no witness obligation (§9 item 3)",
            Regex("""advertisedMimeType\s*=""").containsMatchIn(probeRegion),
        )
        assertFalse(
            "the 512-byte discard probe must NOT thread serverDeclaredTranscode into NetworkInputStream.open",
            Regex("""serverDeclaredTranscode\s*=""").containsMatchIn(probeRegion),
        )
        // The exhaustiveness-only TranscodingRefused branch must still be present and
        // documented as structurally unreachable — not silently deleted.
        assertTrue(
            "the probe's TranscodingRefused branch exists only for sealed-class exhaustiveness",
            probeRegion.contains("StreamOpenOutcome.TranscodingRefused"),
        )
    }

    // ========================================================================
    // §9 item 8 — INV-BADGE-UNTOUCHED (structural pin)
    // ========================================================================

    @Test
    fun `RenderFidelityComputer and StructuralTruth reference none of the admission machinery`() {
        val forbidden = listOf("FidelityWitness", "TranscodingDetector", "StreamOpenOutcome", "NetworkInputStream")
        for (relative in listOf(
            "audio/diagnostics/RenderFidelityComputer.kt",
            "audio/diagnostics/StructuralTruth.kt",
        )) {
            val src = findSourceFile(relative).readText()
            for (symbol in forbidden) {
                assertFalse(
                    "$relative must stay a pure chain-shape witness of playback — it may never " +
                        "reference $symbol (INV-BADGE-UNTOUCHED; the rite changes what is ADMITTED, " +
                        "never what is CLAIMED)",
                    src.contains(symbol),
                )
            }
        }
    }

    // ---- source lookup (idiom of NetworkInputStreamRangeWitnessSourceGrepTest) ----

    private fun findSourceFile(relativePathFromMainJava: String): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source file not found: $relativePathFromMainJava")
    }
}
