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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.doctrine.ShapedBitSources
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-position pin for the two drain-swap arms that stage and publish a resampler rate (DSD PCM and float).
 *
 * Why this pin stands after the Coda of the Even Interval rig took over the rest. `CodaSeekProductionPathRigTest`
 * carries behaviour, but it cannot deterministically see two orderings inside the real arm:
 *  (i) `stageForRate` BEFORE `swappable.prepareSwap` — `prepareSwap` only arms the swap; in the rig the commit
 *      runs only inside `drive()`, so a mutant that stages after preparing still passes every behavioural check;
 *  (ii) `onDrainSwapResamplerCommitted` launched AFTER `commitCallback` — the observer is dispatched to
 *       `Dispatchers.IO`, so an event-order assertion on it in the rig is racy.
 * Per the campaign's I-C4 keep-one clause (`memory/completed/campaign_coda_of_the_even_interval.md`) this ordering
 * test is kept; the outgoing-tail boundary delay it once also held is carried by the rig and was dropped.
 *
 * Attestation standard: `Doctrine/test_attestation_charter.md`. Declared fake (TA3): none; the production
 * `QueueEventBridge.kt` text is read with comments blanked (`ShapedBitSources.code`), so prose cannot satisfy it.
 */
class DsdPcmDrainSwapResamplerWiringTest {

    /**
     * TA1: Extracts the real DSD PCM drain-swap arm (G2-B: the local function `stageLegacyDsdPcm`, shared by the DsdPcmFloatPayload arm and the join form's legacy fallback), with comments blanked; asserts
     * staging precedes prepareSwap and reconfiguration precedes queue commit, then publication.
     * TA2: Protects the incoming DSD track's correct playback speed after gapless advance.
     * TA3: G1-D I-D1/I-D3 and queue.TR6; Coda I-C4 keep-one clause. This structural pin complements the native
     * witness and the rig (which cannot see the stage/prepare or commit/publish order).
     */
    @Test
    fun `DSD PCM drain swap stages reconfigures and publishes its incoming rate in order`() {
        assertStagedReconfiguredPublishedInOrder(
            label = "DSD PCM",
            armHeader = "fun stageLegacyDsdPcm(payload: SessionPayload.DsdPcmFloatPayload) {",
            stageCall = "stageForRate(pendingDsdPcm.source.sampleRateHz)",
        )
    }

    /**
     * TA1: Extracts the real float drain-swap arm (the member function `stageFloatSwap`, which the FloatPayload arm
     * of the routing `when` calls), with comments blanked; asserts stage < prepareSwap <
     * reconfigure < commitCallback < published, the same chain as the DSD PCM arm.
     * TA2: Protects the incoming float track's correct playback speed and fidelity readout after gapless advance.
     * TA3: queue.TR6(d) and Coda I-C4; the float arm shares the stage-before-prepare and publish-after-commit
     * contract the rig cannot see.
     */
    @Test
    fun `float drain swap stages reconfigures and publishes its incoming rate in order`() {
        assertStagedReconfiguredPublishedInOrder(
            label = "float",
            armHeader = "private fun stageFloatSwap(",
            stageCall = "stageForRate(pendingPipeline.format.sampleRateHz)",
            routedBy = "is SessionPayload.FloatPayload -> stageFloatSwap(",
        )
    }

    private fun assertStagedReconfiguredPublishedInOrder(label: String, armHeader: String, stageCall: String, routedBy: String? = null) {
        val method = drainSwapSource()
        val routing = method.indexOf("when (pendingPayload)", method.indexOf("val commitCallback"))
        assertTrue("payload routing follows the causal commit callback", routing >= 0)
        // G2-B: the DSD PCM arm is the local function stageLegacyDsdPcm, shared with the join form's stage-time fallback.
        // The float arm's body is the member function its routing line ([routedBy]) calls; it is read from the whole file.
        if (routedBy != null) assertTrue("$label arm of the routing must call its member function", method.indexOf(routedBy, routing) >= 0)
        val source = if (routedBy != null) ShapedBitSources.code(queueBridgeSource()) else method
        val start = source.indexOf(armHeader)
        assertTrue("$label drain-swap branch must exist", start >= 0)
        val branch = block(source, source.indexOf('{', start))

        val stage = branch.indexOf(stageCall)
        val prepare = branch.indexOf("swappable.prepareSwap(")
        val reconfigure = branch.indexOf("reconfigure(newSourceRateHz)")
        val commit = branch.indexOf("commitCallback(durationFrames)")
        val published = branch.indexOf("onDrainSwapResamplerCommitted?.invoke(newSourceRateHz)")

        for ((name, offset) in mapOf("stage" to stage, "prepare" to prepare,
            "reconfigure" to reconfigure, "commit" to commit, "published" to published)) {
            assertTrue("$label $name call must exist", offset >= 0)
        }
        assertTrue("$label: incoming ratio is staged before swap preparation", stage < prepare)
        assertTrue("$label: reconfiguration belongs to the prepared swap's commit callback", prepare < reconfigure)
        assertTrue("$label: resampler reconfiguration precedes the causal queue commit", reconfigure < commit)
        assertTrue("$label: post-commit listeners receive the incoming rate", published > commit)
    }

    private fun queueBridgeSource(): String {
        val relative = "app/src/main/java/com/voxmachinaaudio/player/engine/queue/QueueEventBridge.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidate = File(dir, relative)
            if (candidate.isFile) return candidate.readText().replace("\r\n", "\n")
            dir = dir.parentFile
        }
        error("QueueEventBridge.kt not found from ${File(".").absolutePath}")
    }

    private fun drainSwapSource(): String {
        val source = ShapedBitSources.code(queueBridgeSource())
        val start = source.indexOf("private fun executeQueueSwapSource")
        assertTrue("executeQueueSwapSource must exist", start >= 0)
        return block(source, source.indexOf('{', start))
    }

    /** Balanced block extraction; quoted strings and inline comments cannot add braces. */
    private fun block(source: String, opening: Int): String {
        assertTrue("opening brace must exist", opening >= 0 && source[opening] == '{')
        var depth = 0
        var quote: Char? = null
        var i = opening
        while (i < source.length) {
            val c = source[i]
            if (quote != null) {
                if (c == '\\') { i += 2; continue }
                if (c == quote) quote = null
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '/' && source.getOrNull(i + 1) == '/') {
                i = source.indexOf('\n', i).takeIf { it >= 0 } ?: source.length
                continue
            } else if (c == '{') depth++
            else if (c == '}' && --depth == 0) return source.substring(opening, i + 1)
            i++
        }
        error("unclosed production source block")
    }
}
