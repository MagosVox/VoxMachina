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

package com.voxmachinaaudio.player.engine.session

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.File

/**
 * Chosen Measure Campaign I, G2 fold 2 (W1): the cold build's `PcmRender.channelConformFixedGain`. `SessionFactory`'s
 * build needs a USB device and cannot run on a plain JVM (declared), so the producer chain is pinned from source with
 * mutation self-proof, in the manner of `WideScanSpecFallbackGuardTest`. Attestation: `Doctrine/test_attestation_charter.md`.
 */
class ChannelConformFixedGainProducerPinTest {

    private val base = "src/main/java/com/voxmachinaaudio/player"

    private fun sourceOf(relative: String): String {
        val file = listOf(File(relative), File("app/$relative")).firstOrNull { it.exists() }
            ?: run { fail("$relative not found"); throw AssertionError("unreachable") }
        return file.readText().replace("\r\n", "\n")
    }

    private val factoryLine = "channelConformFixedGain = preConformedTransforms.isNotEmpty(),"
    private val dispatcherLine = "val preConformedTransforms = if (wideConformApplies) {\n            TransformationFactory.wideConformStages("

    private fun violations(factory: String, dispatcher: String): List<String> = buildList {
        if (!factory.contains(factoryLine)) add("the cold PcmRender is not stamped from preConformedTransforms")
        if (!dispatcher.contains(dispatcherLine)) add("preConformedTransforms is not the Wide conform's stages")
        if (Regex("""preConformedTransforms\s*=\s*preConformedTransforms""").findAll(dispatcher).count() != 1) add("the dispatcher must hand the stages to SessionFactory exactly once")
    }

    /**
     * TA1 (what tested): Reads SessionFactory.kt and SessionCreationDispatcher.kt as text and requires (a) the cold
     *   PcmRender is stamped `channelConformFixedGain = preConformedTransforms.isNotEmpty()`, (b) `preConformedTransforms`
     *   in the dispatcher is only `TransformationFactory.wideConformStages(...)` under `wideConformApplies` (else empty),
     *   (c) no other main-source file passes a `preConformedTransforms =` argument; then mutates copies of the real text
     *   (the stamp changed to a constant true; the stages sourced from admission) and requires each to be reported.
     * TA2 (user-observable): The Pipeline Card names the fixed gain for a Wide track from the first note, and never names
     *   one for a Source Matching downmix.
     * TA3 (semantics): Chosen Measure I-6, fidelity truth; the cold-build W1 behaviour is NOT provable on the JVM
     *   (SessionFactory needs a USB device), declared; the swap boundary is proved behaviourally in
     *   `WideSwapConformProductionPathTest`.
     */
    @Test
    fun `the cold build stamps the fixed gain only from the wide conform stages`() {
        val factory = sourceOf("$base/engine/session/SessionFactory.kt")
        val dispatcher = sourceOf("$base/engine/session/SessionCreationDispatcher.kt")
        assertEquals(emptyList<String>(), violations(factory, dispatcher))
        val others = File(listOf(File("$base"), File("app/$base")).first { it.exists() }.path).walkTopDown()
            .filter { it.isFile && it.extension == "kt" && it.name != "SessionCreationDispatcher.kt" && it.name != "SessionFactory.kt" }
            .filter { Regex("""preConformedTransforms\s*=""").containsMatchIn(it.readText()) }.map { it.name }.toList()
        assertEquals("no other producer of preConformedTransforms", emptyList<String>(), others)
        assertTrue(violations(factory.replace(factoryLine, "channelConformFixedGain = true,"), dispatcher).isNotEmpty())
        assertTrue(violations(factory, dispatcher.replace("TransformationFactory.wideConformStages(", "admission.requirements(")).isNotEmpty())
    }
}
