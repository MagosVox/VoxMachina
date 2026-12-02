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

package com.voxmachinaaudio.player.heretical

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Crusade of the Wayward Rite V.6-D12 — DSD/DSP rebuild reachability (D5/D6/structural).
 *
 * ## Purpose
 *
 * The strongest CI-enforceable structural assertions for the DSD branch and
 * `rebuildForConfigChange` reachability. These do NOT require Android runtime (no
 * MediaExtractor, no live session).
 *
 * ## What a true "reachability" test would require
 *
 * A fully behavioral test of the DSD branch in [HereticalSessionFactory.buildAudioSource]
 * would require:
 * - A live [android.media.MediaExtractor] to open a DSD file.
 * - A live [DsdToPcmSource] running on the JVM (it wraps a native DSD decoder).
 * - A live [HereticalAudioTrackSink] backed by a real [android.media.AudioTrack].
 *
 * None of these are instantiable on a pure JVM host. These cases are explicitly deferred
 * to the V.4 hardware ceremony (field protocol), documented below in each test.
 *
 * ## CI-enforceable structural assertions (this file)
 *
 * 1. **DSD branch exists in HereticalSessionFactory**: the source scan confirms that
 *    `request.dsdWitness` (the `readRequestIdentity` identity) is consulted and a DSD-specific branch is present.
 * 2. **rebuildForConfigChange exists in HereticalPipeline and is public**: confirms the
 *    trigger point for the DSP config rebuild path is reachable from the service layer.
 * 3. **rebuildForConfigChange delegates to HereticalLifecycleManager**: confirms the
 *    call chain is wired (not a stub).
 * 4. **gainStage is a constructor parameter of HereticalStreamingSession**: confirms the
 *    float-domain gain stage injection point exists (D6 wiring invariant).
 * 5. **HereticalGainStage is imported in HereticalSessionFactory**: confirms the factory
 *    references the gain stage type (a missing import = the gain stage was declared but
 *    never instantiated — Lesson #11 analog for D6).
 *
 * ## Deferred to V.4 hardware ceremony
 *
 * - DSD64/128/256/512 end-to-end decode through [DsdToPcmSource] to AudioTrack output.
 * - DSP config change mid-session: confirm audio continues at the rebuilt pipeline's DSP state.
 * - rebuildForConfigChange behavioral test: stop → rebuild → resume at correct position.
 *
 * Origin: Campaign V.6-D12. Companion: [DspParityTest] (DSD rate selector parity is already
 * enforced there for all DSD rate values — this test guards the wiring, not the math).
 */
class DsdDspRebuildReachabilityTest {

    // ── Source root resolution ────────────────────────────────────────────────────────

    private fun resolveFile(relativePath: String): File {
        val candidates = listOf(
            "src/main/java/com/voxmachinaaudio/player/$relativePath",
            "app/src/main/java/com/voxmachinaaudio/player/$relativePath",
        )
        return candidates.map { File(it) }.firstOrNull { it.isFile }
            ?: error(
                "File not found at any candidate path (JVM cwd = ${File(".").absolutePath}).\n" +
                    "Looked for: $relativePath\n" +
                    candidates.joinToString("\n") { "  $it → ${File(it).absolutePath}" },
            )
    }

    private fun resolveDirectory(relativeDir: String): File {
        val candidates = listOf(
            "src/main/java/com/voxmachinaaudio/player/$relativeDir",
            "app/src/main/java/com/voxmachinaaudio/player/$relativeDir",
        )
        return candidates.map { File(it) }.firstOrNull { it.isDirectory }
            ?: error(
                "Directory not found at any candidate path (JVM cwd = ${File(".").absolutePath}).\n" +
                    "Looked for: $relativeDir\n" +
                    candidates.joinToString("\n") { "  $it → ${File(it).absolutePath}" },
            )
    }

    // ── 1. DSD branch exists in HereticalSessionFactory ──────────────────────────────

    /**
     * The DSD decode path is taken when `request.dsdWitness` is a Present witness
     * (§H7 DSD→PCM transcode path). If this branch is missing, all DSD files are
     * silently treated as PCM tracks and will either fail to decode or produce garbage.
     *
     * TA1 (what tested): Source-scan of the `buildAudioSource` body in
     *   `HereticalSessionFactory.kt`; asserts the text `request.dsdWitness` appears in it.
     *
     * TA2 (user-observable): A DSD album played through the speaker, wired or shared-USB
     *   route with the processing chain on still plays as music, not as noise, silence, or
     *   a "cannot decode" refusal for a perfectly good file.
     *
     * TA3 (semantics): Preserves the heretical lane's DSD-to-PCM branch (§H7) and the Rite of
     *   the Doubted Tongue G3-C tri-state witness - the decision point must consult the host
     *   witness, not a nullable stand-in.
     */
    @Test
    fun hereticalSessionFactory_hasDsdBranch_consultingRequestDsdWitness() {
        val file = resolveFile("heretical/session/HereticalSessionFactory.kt")
        val lines = file.readLines()

        // Extract buildAudioSource method body.
        val buildAudioSourceBody = extractMethodBody(lines, "private fun buildAudioSource")
            ?: error("buildAudioSource not found in HereticalSessionFactory.kt — was it renamed?")
        val bodyText = buildAudioSourceBody.joinToString("\n")

        assertTrue(
            "WIRING BUG: buildAudioSource does not consult request.dsdWitness. " +
                "The DSD branch is absent — all DSD files will silently fail or decode as PCM garbage.\n" +
                "This is the Lesson #11 analog for DSD: the feature is declared (readRequestIdentity " +
                "is a constructor lambda) but not consulted at the decision point.\n" +
                "buildAudioSource body (first 400 chars):\n${bodyText.take(400)}",
            bodyText.contains("request.dsdWitness"),
        )
        // G4 cure (B1): the witness is taken ONCE per create, inside the request identity the host's `readRequestIdentity` lambda supplies, and buildAudioSource consults that identity.
        val fileText = lines.joinToString("\n")
        assertTrue(
            "WIRING BUG: create does not take the request identity from the injected readRequestIdentity lambda; the DSD decision point would consult a witness nobody took.",
            fileText.contains("val request = readRequestIdentity()"),
        )
        assertTrue(
            "WIRING BUG: the factory's constructor no longer carries the readRequestIdentity lambda that supplies the DSD witness.",
            fileText.contains("private val readRequestIdentity: () -> RequestIdentity"),
        )
    }

    /**
     * The DSD branch must derive [dsdInfo] from the Present arm of [request.dsdWitness] and
     * use it as the branch discriminator. The pattern:
     * `val dsdInfo: DsdStreamInfo? = (dsdWitness as? HereticalDsdWitness.Present)?.info`
     * (the witness read once as `val dsdWitness = request.dsdWitness`) followed by
     * `if (dsdInfo != null)` must be present in `buildAudioSource`.
     *
     * TA1 (what tested): Source-scan of the `buildAudioSource` body in
     *   `HereticalSessionFactory.kt`; asserts it reads the witness once, narrows it to the
     *   Present arm into `dsdInfo`, and branches on `dsdInfo != null`.
     *
     * TA2 (user-observable): A recognised DSD file is converted to PCM by the Engine's own
     *   converter and played, and a file that is not DSD is played as ordinary PCM; neither is
     *   mistaken for the other, so the listener hears the right track.
     *
     * TA3 (semantics): Preserves the Rite of the Doubted Tongue G3-C tri-state witness - only
     *   a Present witness selects the DSD branch; Absent selects the PCM ladder; a refused
     *   container never reaches either (it is refused ahead of both).
     */
    @Test
    fun hereticalSessionFactory_dsdBranch_hasNonNullDiscriminator() {
        val file = resolveFile("heretical/session/HereticalSessionFactory.kt")
        val lines = file.readLines()
        val bodyText = (
            extractMethodBody(lines, "private fun buildAudioSource")
                ?: error("buildAudioSource not found in HereticalSessionFactory.kt — was it renamed?")
            ).joinToString("\n")

        assertTrue(
            "The witness must be the request's, read once per create (G4 cure B1): `val dsdWitness = request.dsdWitness` in buildAudioSource.",
            bodyText.contains("val dsdWitness = request.dsdWitness"),
        )
        assertTrue(
            "DSD branch discriminator not derived: `(dsdWitness as? HereticalDsdWitness.Present)?.info` " +
                "must feed `dsdInfo` in buildAudioSource.",
            bodyText.contains("val dsdInfo: DsdStreamInfo? = (dsdWitness as? HereticalDsdWitness.Present)?.info"),
        )
        assertTrue(
            "DSD branch discriminator not found: `dsdInfo != null` must appear in buildAudioSource.",
            bodyText.contains("dsdInfo != null"),
        )
    }

    /**
     * [DsdToPcmSource] must be imported (or referenced inline) in HereticalSessionFactory.
     * A missing import means the DSD→PCM transcode source was declared but is not reachable
     * at the factory construction site — the DSD branch would throw NoClassDefFoundError or
     * silently fail at runtime.
     */
    @Test
    fun hereticalSessionFactory_importsDsdToPcmSource() {
        val file = resolveFile("heretical/session/HereticalSessionFactory.kt")
        val source = file.readText()

        assertTrue(
            "HereticalSessionFactory must import or reference DsdToPcmSource. " +
                "A missing reference means the DSD decode source is declared as a type in the factory " +
                "lambda signature but never instantiated — another Lesson #11 wiring miss.\n" +
                "Checked: `import com.voxmachinaaudio.player.heretical.dsd.DsdToPcmSource` or inline FQN.",
            source.contains("DsdToPcmSource"),
        )
    }

    // ── 2. rebuildForConfigChange exists and is public in HereticalPipeline ──────────

    /**
     * [HereticalPipeline.rebuildForConfigChange] must exist and be `public` (or unqualified,
     * which is public in Kotlin). This is the trigger point the service calls when the user
     * changes EQ/crossfeed/convolver settings mid-track. A non-existent or private method
     * means the DSP config change path is broken.
     */
    @Test
    fun hereticalPipeline_hasPublicRebuildForConfigChange() {
        val file = resolveFile("heretical/HereticalPipeline.kt")
        val lines = file.readLines()

        val methodLine = lines.firstOrNull { line ->
            line.contains("fun rebuildForConfigChange") &&
                !line.trimStart().startsWith("//") &&
                !line.trimStart().startsWith("*")
        } ?: error(
            "rebuildForConfigChange not found in HereticalPipeline.kt — was it renamed or removed? " +
                "This method is the DSP-rebuild trigger called by the service (V.6-D5).",
        )

        // Must not be private or internal.
        assertFalse(
            "rebuildForConfigChange must be public (not private or internal) in HereticalPipeline. " +
                "The service layer calls this method directly — a visibility restriction would " +
                "cause a compile error at the call site.\nLine: $methodLine",
            methodLine.contains("private ") || methodLine.contains("internal "),
        )
    }

    /**
     * [HereticalPipeline.rebuildForConfigChange] must delegate to
     * [HereticalLifecycleManager.rebuildForConfigChange].
     *
     * If it is a stub (e.g. body is just a Log call or empty braces), the DSP rebuild
     * is silently dead — user changes EQ, nothing happens.
     */
    @Test
    fun hereticalPipeline_rebuildForConfigChange_delegatesToLifecycleManager() {
        val file = resolveFile("heretical/HereticalPipeline.kt")
        val lines = file.readLines()

        val methodBody = extractMethodBody(lines, "fun rebuildForConfigChange")
            ?: error("rebuildForConfigChange not found in HereticalPipeline.kt.")
        val bodyText = methodBody.joinToString("\n")

        assertTrue(
            "WIRING BUG: HereticalPipeline.rebuildForConfigChange does not delegate to " +
                "lifecycleManager.rebuildForConfigChange(). The method exists but is a stub — " +
                "EQ/crossfeed/convolver config changes will be silently ignored mid-track.\n" +
                "Body:\n$bodyText",
            bodyText.contains("lifecycleManager.rebuildForConfigChange()"),
        )
    }

    // ── 3. HereticalLifecycleManager.rebuildForConfigChange exists ───────────────────

    /**
     * [HereticalLifecycleManager.rebuildForConfigChange] must exist. If the delegation
     * in [HereticalPipeline] passes but this method is absent (or renamed), the call chain
     * is broken at compile time — the test catches the stub-and-delegate pattern where one
     * side exists but not the other.
     */
    @Test
    fun hereticalLifecycleManager_hasRebuildForConfigChange() {
        val file = resolveFile("heretical/HereticalLifecycleManager.kt")
        val source = file.readText()

        assertTrue(
            "HereticalLifecycleManager.rebuildForConfigChange() not found. " +
                "HereticalPipeline delegates to it — if it's missing the chain is broken.",
            source.contains("fun rebuildForConfigChange"),
        )
    }

    /**
     * [HereticalLifecycleManager.rebuildForConfigChange] must acquire `sessionMutex` to
     * serialize the atomized stop → restart. Without the mutex, a concurrent stop or
     * play could corrupt the session reference.
     */
    @Test
    fun hereticalLifecycleManager_rebuildForConfigChange_acquiresSessionMutex() {
        val file = resolveFile("heretical/HereticalLifecycleManager.kt")
        val lines = file.readLines()

        val methodBody = extractMethodBody(lines, "fun rebuildForConfigChange")
            ?: error("rebuildForConfigChange not found in HereticalLifecycleManager.kt.")
        val bodyText = methodBody.joinToString("\n")

        assertTrue(
            "HereticalLifecycleManager.rebuildForConfigChange must acquire sessionMutex — " +
                "the atomized stop → restart must be serialized against concurrent play/stop calls.\n" +
                "Body:\n$bodyText",
            bodyText.contains("sessionMutex"),
        )
    }

    // ── 4. HereticalGainStage is wired in HereticalSessionFactory (D6 wiring) ─────────

    /**
     * [HereticalGainStage] must appear in [HereticalSessionFactory].
     *
     * The gain stage was added at D6 to fix the pre-D6 defect (asymmetric L/R gain
     * collapsed to max(left, right)). If HereticalSessionFactory doesn't reference
     * HereticalGainStage, the gain stage is declared but never instantiated — the old
     * max(left, right) defect is still active.
     *
     * This is an exact structural analog of Lesson #11: "the feature was copied but
     * never instantiated."
     */
    @Test
    fun hereticalSessionFactory_referencesHereticalGainStage() {
        val file = resolveFile("heretical/session/HereticalSessionFactory.kt")
        val source = file.readText()

        assertTrue(
            "WIRING BUG (Lesson #11 D6 analog): HereticalSessionFactory does not reference " +
                "HereticalGainStage. The gain stage was added at D6 to apply per-channel RG/DVC/balance " +
                "in the float domain — if the factory never instantiates it, the old max(left,right) " +
                "collapse defect is still active.\n" +
                "Expected: import or reference to `HereticalGainStage` in HereticalSessionFactory.kt.",
            source.contains("HereticalGainStage"),
        )
    }

    /**
     * [HereticalTransformationFactory] must appear in [HereticalSessionFactory].
     *
     * HereticalTransformationFactory.conformChannels is the channel-conform wiring point
     * (D4b). If the factory doesn't call it, mono/multichannel sources bypass the conform
     * step — Lesson #11 direct analog (copied but not instantiated).
     */
    @Test
    fun hereticalSessionFactory_referencesHereticalTransformationFactory() {
        val file = resolveFile("heretical/session/HereticalSessionFactory.kt")
        val source = file.readText()

        assertTrue(
            "WIRING BUG (Lesson #11 D4b analog): HereticalSessionFactory does not reference " +
                "HereticalTransformationFactory. The channel-conform step (conformChannels) is " +
                "absent from the factory build chain — mono sources will play at 2× speed and " +
                "multichannel sources will be mis-framed.\n" +
                "Expected: import or reference to `HereticalTransformationFactory` in HereticalSessionFactory.kt.",
            source.contains("HereticalTransformationFactory"),
        )
    }

    // ── 5. Sanity: source files are non-trivial ───────────────────────────────────────

    @Test
    fun hereticalPipeline_sourceIsSubstantial() {
        val lines = resolveFile("heretical/HereticalPipeline.kt").readLines()
        assertTrue(
            "HereticalPipeline.kt appears too short (${lines.size} lines) — " +
                "the source root may not have resolved to the real file.",
            lines.size > 100,
        )
    }

    @Test
    fun hereticalSessionFactory_sourceIsSubstantial() {
        val lines = resolveFile("heretical/session/HereticalSessionFactory.kt").readLines()
        assertTrue(
            "HereticalSessionFactory.kt appears too short (${lines.size} lines).",
            lines.size > 100,
        )
    }

    // ── Method body extractor (mirrors ForkCompletenessTest) ─────────────────────────

    private fun extractMethodBody(sourceLines: List<String>, methodFragment: String): List<String>? {
        val startIndex = sourceLines.indexOfFirst { line ->
            line.contains(methodFragment) &&
                !line.trimStart().startsWith("//") &&
                !line.trimStart().startsWith("*")
        }
        if (startIndex < 0) return null

        val body = mutableListOf<String>()
        var depth = 0
        var opened = false

        for (i in startIndex until sourceLines.size) {
            val line = sourceLines[i]
            body.add(line)
            for (ch in line) {
                when (ch) {
                    '{' -> { depth++; opened = true }
                    '}' -> depth--
                }
            }
            if (opened && depth == 0) break
        }

        return if (opened) body else null
    }
}
