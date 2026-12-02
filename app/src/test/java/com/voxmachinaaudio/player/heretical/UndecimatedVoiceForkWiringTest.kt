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

// Rite of the Undecimated Voice — Gate B.
// Source-structural proof: SuccessDsd fork wiring, I-HERMETIC, I-USBISO-ISOLATED,
// I-DECIMATION-FALLBACK-INTACT.
// No Android dependencies; pure JVM source-grep.
package com.voxmachinaaudio.player.heretical

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural proofs for the native DSD audio path (Undecimated Voice Gate B).
 *
 * ## What is under test
 *
 * 1. **SuccessDsd fork in QueueWorker**: `HereticalQueueWorker` has a `when` arm for
 *    `CreateResult.SuccessDsd` that calls `lifecycleManager.launchDsdSession(...)`.
 * 2. **SuccessDsd in CreateResult**: `HereticalSessionFactory` declares `SuccessDsd` as
 *    a nested class under `CreateResult`.
 * 3. **Pre-emptive fork in factory**: `create()` contains the DSD fork (probe + eligibility)
 *    BEFORE the PENITENT FSM block (`createForPenitent()`).
 * 4. **I-HERMETIC**: New DSD files (`HereticalNativeDsdSource.kt`, `HereticalDsdAudioTrackSink.kt`,
 *    `HereticalDsdStreamingSession.kt`) contain zero `engine.*` or `audio.*` imports.
 * 5. **I-USBISO-ISOLATED**: New DSD files contain none of the banned USB-iso symbols
 *    (`DsdNativePayloadAssembler`, `DopPacker`, `NativeUsbByteSink`, `PacedStreamingSession`).
 * 6. **I-DECIMATION-FALLBACK-INTACT**: The existing decimation path (`buildAudioSource`) in
 *    `HereticalSessionFactory` has not been modified (structural presence of the DSD-decimated fork).
 * 7. **launchDsdSession in LifecycleManager**: `HereticalLifecycleManager` declares `launchDsdSession`.
 * 8. **activeDsdSession in LifecycleManager**: the `activeDsdSession` field is present at all fan-out
 *    sites: `pause()`, `resume()`, `setNativeGain()`, `stopActiveSession()`, and `currentPlaybackHeadFrames()`.
 * 9. **DSD no-op gain**: `HereticalDsdStreamingSession` has `setNativeGain` and `updateGain` as no-ops
 *    (per §IV.9 — gain cannot touch a 1-bit bitstream).
 * 10. **sessionSource?.close() ABSENT from DSD session**: double-close hazard must not exist on the
 *     DSD path (§IV.4).
 *
 * TA1 (what tested): source-structural grep of call sites and declarations.
 * TA2 (user-observable): if the QueueWorker lacked the SuccessDsd arm, a `when` exhaustiveness
 *   error would be a compile failure (sealed class); the structural test guards the wiring prose.
 * TA3 (semantics preserved): I-HERMETIC (charter law), I-USBISO-ISOLATED (charter law),
 *   I-DECIMATION-FALLBACK-INTACT (campaign §VI).
 *
 * Source-structural by necessity (Law XIV): runtime DSD path is device-gated in CI.
 */
class UndecimatedVoiceForkWiringTest {

    // ── (1) SuccessDsd arm in QueueWorker ────────────────────────────────────────────

    @Test
    fun queueWorker_hasSuccessDsdWhenArm() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalQueueWorker.kt"))
        assertTrue(
            "HereticalQueueWorker must have a `when` arm for `is CreateResult.SuccessDsd` — " +
                "the sealed class is exhaustive; missing arm = compile failure at runtime.",
            src.contains("is CreateResult.SuccessDsd"),
        )
    }

    @Test
    fun queueWorker_successDsdArm_callsLaunchDsdSession() {
        val raw = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalQueueWorker.kt")
        val src = strip(raw)
        // Find the SuccessDsd arm and verify launchDsdSession follows
        val armIdx = src.indexOf("is CreateResult.SuccessDsd")
        assertTrue("SuccessDsd arm not found", armIdx >= 0)
        val armTail = src.substring(armIdx, minOf(armIdx + 600, src.length))
        assertTrue(
            "The SuccessDsd arm must call lifecycleManager.launchDsdSession(result.session, ...).",
            armTail.contains("launchDsdSession") && armTail.contains("result.session"),
        )
    }

    // ── (2) CreateResult.SuccessDsd declaration in factory ───────────────────────────

    @Test
    fun factory_declaresSuccessDsd() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))
        assertTrue(
            "HereticalSessionFactory must declare `CreateResult.SuccessDsd` (sealed variant for DSD sessions).",
            src.contains("class SuccessDsd") || src.contains("data class SuccessDsd"),
        )
    }

    // ── (3) Pre-emptive fork before PENITENT block ────────────────────────────────────

    @Test
    fun factory_dsdForkBeforePenitentBlock() {
        // The DSD fork (HereticalNativeDsdProbe.probe + NativeDsdEligibility) must appear
        // BEFORE the createForPenitent() call in create(). This ensures DSD tracks are
        // routed via the DSD arm regardless of whether the policy is HERETICAL or PENITENT.
        val raw = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt")
        val probIdx = raw.indexOf("HereticalNativeDsdProbe")
        val penitentIdx = raw.indexOf("createForPenitent(")
        assertTrue("HereticalNativeDsdProbe must appear in factory", probIdx >= 0)
        assertTrue("createForPenitent must appear in factory", penitentIdx >= 0)
        assertTrue(
            "DSD fork (HereticalNativeDsdProbe at $probIdx) must appear BEFORE " +
                "createForPenitent() at $penitentIdx in create().",
            probIdx < penitentIdx,
        )
    }

    @Test
    fun factory_dsdForkContainsEligibilityCheck() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))
        assertTrue(
            "Factory DSD fork must check NativeDsdEligibility.shouldAttemptNativeDsd(...).",
            src.contains("NativeDsdEligibility.shouldAttemptNativeDsd") ||
                src.contains("shouldAttemptNativeDsd"),
        )
        assertTrue(
            "Factory DSD fork must return SuccessDsd on successful probe+eligibility.",
            src.contains("CreateResult.SuccessDsd("),
        )
    }

    // ── (3b) Native DSD factory route guard ───────────────────────────────────────────

    @Test
    fun factory_successDsdRequiresResolvedWiredDevice() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))
        val resolveIdx = src.indexOf("val dsdPreferredDevice = resolveWiredHeadset()")
        val nullDeclineIdx = src.indexOf("if (dsdPreferredDevice == null)")
        val successIdx = src.indexOf("CreateResult.SuccessDsd(")
        assertTrue("Factory DSD fork must resolve the wired output before constructing the DSD sink.", resolveIdx >= 0)
        assertTrue("Factory DSD fork must decline native DSD when the wired output is absent.", nullDeclineIdx > resolveIdx)
        assertTrue("Factory DSD fork must only return SuccessDsd after the wired-device guard.", successIdx > nullDeclineIdx)

        val guardedTail = src.substring(nullDeclineIdx, minOf(successIdx + 160, src.length))
        assertTrue(
            "SuccessDsd must pass the resolved wired device into HereticalDsdAudioTrackSink; " +
                "null preferredDevice would follow system output.",
            guardedTail.contains("preferredDevice = dsdPreferredDevice"),
        )
    }

    @Test
    fun dsdSink_failsOpenWhenPreferredDevicePinFails() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdAudioTrackSink.kt"))
        val pinIdx = src.indexOf("val routed = track.setPreferredDevice(preferredDevice)")
        val failureIdx = src.indexOf("if (!routed)")
        val releaseIdx = src.indexOf("track.release()", failureIdx)
        val resultFailureIdx = src.indexOf("return Result.failure", failureIdx)
        assertTrue("DSD sink must attempt to pin the resolved wired device.", pinIdx >= 0)
        assertTrue("DSD sink must branch on setPreferredDevice failure.", failureIdx > pinIdx)
        assertTrue("DSD sink must release the AudioTrack when device pinning fails.", releaseIdx > failureIdx)
        assertTrue("DSD sink open() must fail when device pinning fails.", resultFailureIdx > failureIdx)
    }

    @Test
    fun dsdStart_initialRouteViolationAbortsBeforeWriteLoop() {
        val sinkSrc = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdAudioTrackSink.kt"))
        val initialRouteIdx = sinkSrc.indexOf("val initialRoute = HereticalAudioTrackSink.mapDeviceInfoToRoute")
        val stopPredicateIdx = sinkSrc.indexOf("NativeDsdEligibility.shouldStopDsdOnRouteChange", initialRouteIdx)
        val startFailureIdx = sinkSrc.indexOf("return Result.failure", stopPredicateIdx)
        assertTrue("DSD sink start() must map the initial routed device.", initialRouteIdx >= 0)
        assertTrue("DSD sink start() must apply the DSD route-violation predicate to the initial route.", stopPredicateIdx > initialRouteIdx)
        assertTrue("DSD sink start() must fail when the initial route is non-wired.", startFailureIdx > stopPredicateIdx)

        val sessionSrc = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdStreamingSession.kt"))
        val startResultIdx = sessionSrc.indexOf("val startResult = sink.start()")
        val guardIdx = sessionSrc.indexOf("if (startResult.isFailure)", startResultIdx)
        val writeLoopIdx = sessionSrc.indexOf("while (!stopRequested", guardIdx)
        assertTrue("DSD session must capture sink.start()'s Result.", startResultIdx >= 0)
        assertTrue("DSD session must branch on sink.start() failure.", guardIdx > startResultIdx)
        assertTrue("DSD session must check start failure before entering the write loop.", writeLoopIdx > guardIdx)
    }

    // ── (4) I-HERMETIC: new DSD files have zero engine.* / audio.* imports ───────────

    @Test
    fun hermetic_nativeDsdSource_noEngineOrAudioImports() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/dsd/HereticalNativeDsdSource.kt")
        assertNoEngineOrAudioImports("HereticalNativeDsdSource.kt", src)
    }

    @Test
    fun hermetic_dsdAudioTrackSink_noEngineOrAudioImports() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdAudioTrackSink.kt")
        assertNoEngineOrAudioImports("HereticalDsdAudioTrackSink.kt", src)
    }

    @Test
    fun hermetic_dsdStreamingSession_noEngineOrAudioImports() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdStreamingSession.kt")
        assertNoEngineOrAudioImports("HereticalDsdStreamingSession.kt", src)
    }

    // ── (5) I-USBISO-ISOLATED: no banned USB-iso symbols in new DSD files ────────────

    @Test
    fun usbIsoIsolated_nativeDsdSource_noBannedSymbols() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/dsd/HereticalNativeDsdSource.kt")
        assertNoUsbIsoSymbols("HereticalNativeDsdSource.kt", src)
    }

    @Test
    fun usbIsoIsolated_dsdAudioTrackSink_noBannedSymbols() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdAudioTrackSink.kt")
        assertNoUsbIsoSymbols("HereticalDsdAudioTrackSink.kt", src)
    }

    @Test
    fun usbIsoIsolated_dsdStreamingSession_noBannedSymbols() {
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdStreamingSession.kt")
        assertNoUsbIsoSymbols("HereticalDsdStreamingSession.kt", src)
    }

    // ── (6) I-DECIMATION-FALLBACK-INTACT: existing DSD→PCM path not disturbed ────────

    @Test
    fun decimationFallback_buildAudioSourceRetainsDsdToPcmPath() {
        // The pre-existing DSD→PCM path is the `buildAudioSource` call in the factory's
        // PCM session construction. It must still contain the DSD-decimated fork
        // (`DsdStreamUtils.chooseDsdByteSource` or `DsdToPcmSource` reference) so the
        // fallback path (when DSD native is declined) still works.
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalSessionFactory.kt"))
        assertTrue(
            "HereticalSessionFactory must still contain the DSD-decimated source path " +
                "(DsdToPcmSource or chooseDsdByteSource) — I-DECIMATION-FALLBACK-INTACT.",
            src.contains("DsdToPcmSource") || src.contains("chooseDsdByteSource"),
        )
    }

    // ── (7) launchDsdSession in LifecycleManager ─────────────────────────────────────

    @Test
    fun lifecycleManager_declaresLaunchDsdSession() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt"))
        assertTrue(
            "HereticalLifecycleManager must declare `fun launchDsdSession(...)` to launch DSD sessions.",
            src.contains("fun launchDsdSession("),
        )
    }

    // ── (8) activeDsdSession at all fan-out sites ─────────────────────────────────────

    @Test
    fun lifecycleManager_activeDsdSession_atPauseResume() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt"))
        // pause() and resume() must both reference activeDsdSession
        val pauseIdx = src.indexOf("fun pause()")
        val resumeIdx = src.indexOf("fun resume()")
        assertTrue("pause() must be present", pauseIdx >= 0)
        assertTrue("resume() must be present", resumeIdx >= 0)
        val pauseBody = src.substring(pauseIdx, minOf(pauseIdx + 400, src.length))
        val resumeBody = src.substring(resumeIdx, minOf(resumeIdx + 400, src.length))
        assertTrue("pause() must reference activeDsdSession", pauseBody.contains("activeDsdSession"))
        assertTrue("resume() must reference activeDsdSession", resumeBody.contains("activeDsdSession"))
    }

    @Test
    fun lifecycleManager_activeDsdSession_atStopActiveSession() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt"))
        val stopIdx = src.indexOf("fun stopActiveSession()")
        assertTrue("stopActiveSession() must be present", stopIdx >= 0)
        val stopBody = src.substring(stopIdx, minOf(stopIdx + 2000, src.length))
        assertTrue(
            "stopActiveSession() must stop the DSD session (dsdSession?.stop())",
            stopBody.contains("dsdSession") || stopBody.contains("activeDsdSession"),
        )
    }

    @Test
    fun lifecycleManager_activeDsdSession_atPlaybackHeadFrames() {
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/HereticalLifecycleManager.kt"))
        val headIdx = src.indexOf("fun currentPlaybackHeadFrames()")
        assertTrue("currentPlaybackHeadFrames() must be present", headIdx >= 0)
        val headBody = src.substring(headIdx, minOf(headIdx + 400, src.length))
        assertTrue(
            "currentPlaybackHeadFrames() must include the DSD arm (activeDsdSession).",
            headBody.contains("activeDsdSession"),
        )
    }

    // ── (9) DSD no-op gain ────────────────────────────────────────────────────────────

    @Test
    fun dsdSession_setNativeGain_isNoOp() {
        // The body of setNativeGain must contain no effectful calls — gain cannot touch a bitstream.
        // Strategy: the function body must NOT call sink.* or audioTrack.* or track.setVolume, etc.
        val src = readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdStreamingSession.kt")
        val fnIdx = src.indexOf("fun setNativeGain(")
        assertTrue("setNativeGain must be present in DSD session", fnIdx >= 0)
        // Find body between first { and matching }
        val braceStart = src.indexOf('{', fnIdx)
        assertTrue("setNativeGain must have a body", braceStart >= 0)
        val body = src.substring(braceStart + 1, minOf(braceStart + 300, src.length))
            .substringBefore('}')
        // The body may contain comments but must not contain sink. or track. calls
        val stripped = strip(body)
        assertFalse(
            "setNativeGain body must not call sink.* (gain cannot touch a DSD bitstream).",
            stripped.contains("sink."),
        )
        assertFalse(
            "setNativeGain body must not call audioTrack (gain bypassed on DSD arm).",
            stripped.contains("audioTrack"),
        )
    }

    // ── (10) sessionSource?.close() ABSENT from DSD session ──────────────────────────

    @Test
    fun dsdSession_sessionSourceClose_absent() {
        // §IV.4: no resampler-unowned inner sub-chain on the DSD path.
        // Calling sessionSource?.close() would be a double-close hazard.
        val src = strip(readSource(
            "src/main/java/com/voxmachinaaudio/player/heretical/session/HereticalDsdStreamingSession.kt"))
        assertFalse(
            "HereticalDsdStreamingSession must NOT call sessionSource?.close() — " +
                "double-close hazard; the DSD source chain has no resampler-unowned inner sub-chain (§IV.4).",
            src.contains("sessionSource?.close()") || src.contains("sessionSource!!.close()"),
        )
    }

    // ── Helpers ───────────────────────────────────────────────────────────────────────

    private fun assertNoEngineOrAudioImports(fileName: String, src: String) {
        // Only import lines matter (line starts with "import ")
        val importLines = src.lines().filter { it.trimStart().startsWith("import ") }
        val engineImports = importLines.filter { it.contains("player.engine.") }
        val audioImports = importLines.filter { it.contains("player.audio.") }
        assertEquals(
            "$fileName: I-HERMETIC violated — engine.* imports found: $engineImports",
            0, engineImports.size,
        )
        assertEquals(
            "$fileName: I-HERMETIC violated — audio.* imports found: $audioImports",
            0, audioImports.size,
        )
    }

    private fun assertNoUsbIsoSymbols(fileName: String, src: String) {
        // Strip comments before checking — the hermetic-wall comment intentionally names the
        // banned symbols as documentation. Only executable code must be free of them.
        val stripped = strip(src)
        val banned = listOf(
            "DsdNativePayloadAssembler",
            "DopPacker",
            "NativeUsbByteSink",
            "PacedStreamingSession",
        )
        for (sym in banned) {
            assertFalse(
                "$fileName: I-USBISO-ISOLATED violated — banned symbol '$sym' found in executable code.",
                stripped.contains(sym),
            )
        }
    }

    private fun strip(src: String): String {
        val noBlock = src.replace(Regex("""/\*[\s\S]*?\*/"""), " ")
        return noBlock.lineSequence().joinToString("\n") { line ->
            val i = line.indexOf("//")
            if (i >= 0) line.substring(0, i) else line
        }
    }

    private fun repoFile(rel: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f
            dir = dir.parentFile
        }
        return null
    }

    private fun readSource(rel: String): String =
        repoFile(rel)?.readText() ?: throw IllegalStateException("source not found: $rel")
}
