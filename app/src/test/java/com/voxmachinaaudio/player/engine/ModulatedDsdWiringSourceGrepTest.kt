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

package com.voxmachinaaudio.player.engine

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Shaped Bit G0 fixup - source-scan pins for the wiring lambdas that carry the creed's
 * posture across the Engine / controller / service seams (the repo's `*SourceGrepTest` pattern).
 *
 * These seams cannot be exercised on a pure JVM (the Engine needs the native libraries), and a
 * rewire to the STORED flag or to a session-captured policy would compile and pass every pure test
 * while the creed silently stopped holding the software volume off.
 */
class ModulatedDsdWiringSourceGrepTest {

    private fun source(rel: String): String {
        val cwd = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var dir: File? = cwd
        while (dir != null) {
            for (f in listOf(File(dir, rel), File(dir, rel.removePrefix("app/")))) {
                if (f.exists()) return f.readText()
            }
            dir = dir.parentFile
        }
        error("$rel not found from CWD=$cwd")
    }

    private val base = "app/src/main/java/com/voxmachinaaudio/player/"
    private val engine: String by lazy { source(base + "engine/PlaybackEngine.kt") }

    /**
     * TA1 (what tested): `PlaybackEngine.kt` evaluates the effective-volume derivation for the
     *   CURRENT SESSION's policy (`digitalVolumeEffective` =
     *   `gainController.digitalVolumeEffective(sessionFidelityPolicy)`), keys the session policy on the
     *   Iron Seal's captured structural policy, and evaluates it for the policy being assembled
     *   (`digitalVolumeEffectiveForAssembly` = `gainController.digitalVolumeEffective(activeFidelityPolicy)`).
     *
     * TA2 (user-observable): choosing the creed while a track plays leaves that track's volume and
     *   rockers alone and changes them at the next track; a derivation keyed on the live selection
     *   would re-route the rockers mid-track.
     *
     * TA3 (semantics): ruling F-M (a policy change takes effect at the next track; the derivation
     *   keys on the session's policy), F-H (one effective accessor) and `charter.I.2`.
     */
    @Test
    fun `engine evaluates the derivation for the session policy and for the policy being assembled`() {
        assertTrue(
            "digitalVolumeEffective must be gainController.digitalVolumeEffective(sessionFidelityPolicy)",
            Regex("""val digitalVolumeEffective: Boolean get\(\) = gainController\.digitalVolumeEffective\(sessionFidelityPolicy\)""")
                .containsMatchIn(engine),
        )
        assertTrue(
            "sessionFidelityPolicy must lead with the Iron Seal's captured structural policy",
            Regex("""get\(\) = activeClassificationInput\?\.structural\?\.fidelityPolicy""").containsMatchIn(engine),
        )
        assertTrue(
            "digitalVolumeEffectiveForAssembly must be evaluated for activeFidelityPolicy",
            Regex("""gainController\.digitalVolumeEffective\(activeFidelityPolicy\)""").containsMatchIn(engine),
        )
    }

    /**
     * TA1 (what tested): the dispatcher's `digitalVolumeEnabledLive` lambda and the queue bridge's
     *   `getDigitalVolumeEnabledLive` lambda both return the derivation for the regime being
     *   assembled (`{ digitalVolumeEffectiveForAssembly }`), never the stored flag.
     *
     * TA2 (user-observable): a session built under the creed is built with the software volume off
     *   (and a cold-start track likewise), so no gain is applied to the DSD stream even though the
     *   listener's switch is stored ON; the first track built after leaving the creed is built with
     *   the volume as stored.
     *
     * TA3 (semantics): ruling F-H / F-M (every capture consumes the one derivation, for the policy
     *   being assembled) and Iron Seal (`charter.I.2`: the session captures the effective value).
     */
    @Test
    fun `dispatcher and queue bridge capture the volume for the policy being assembled`() {
        assertTrue(
            "SessionCreationDispatcher must be wired digitalVolumeEnabledLive = { digitalVolumeEffectiveForAssembly }",
            Regex("""digitalVolumeEnabledLive\s*=\s*\{\s*digitalVolumeEffectiveForAssembly\s*\}""").containsMatchIn(engine),
        )
        assertTrue(
            "QueueEventBridge must be wired getDigitalVolumeEnabledLive = { digitalVolumeEffectiveForAssembly }",
            Regex("""getDigitalVolumeEnabledLive\s*=\s*\{\s*digitalVolumeEffectiveForAssembly\s*\}""").containsMatchIn(engine),
        )
    }

    /**
     * TA1 (what tested): the DvcSection derives `dvcEffective = stored && !lockPolicy
     *   .refusesSoftwareVolume()` (the accessor's formula) with `lockPolicy` the session's regime
     *   policy while a session is active (the live policy otherwise); the switch's own `enabled`
     *   gate (`dvcSwitchEnabled`) carries the same `!lockPolicy.refusesSoftwareVolume()` term; and
     *   the controls beneath the switch read `dvcEffective` (at least five reads), never the stored
     *   flag.
     *
     * TA2 (user-observable): for a track playing under the creed the Settings volume switch shows the
     *   listener's own stored choice but cannot be moved and the controls beneath it grey; choosing
     *   the creed mid-track greys them at the next track, in step with what the Engine does.
     *
     * TA3 (semantics): rulings F-H and F-M' (the UI is a session-keyed presentation projection of the
     *   accessor's formula; the stored value is never rewritten by presentation); fresh-seat Logis
     *   P1-3 (the immobility term and the children's reads were unpinned).
     */
    @Test
    fun `Settings volume switch projects the accessor's formula`() {
        val settings = source(base + "ui/screens/settings/SettingsOutputSection.kt")
        assertTrue(
            "the DvcSection must derive dvcEffective = digitalVolumeEnabled && !lockPolicy.refusesSoftwareVolume()",
            Regex("""val dvcEffective\s*=\s*digitalVolumeEnabled\s*&&\s*!lockPolicy\.refusesSoftwareVolume\(\)""").containsMatchIn(settings),
        )
        assertTrue(
            "the DvcSection lock base must be the session's policy while a session is active",
            Regex("""isSessionActiveState\.value\)\s*sessionPolicy\s*\?:\s*currentPolicy""").containsMatchIn(settings),
        )
        assertTrue(
            "the switch's enabled gate must carry !lockPolicy.refusesSoftwareVolume()",
            Regex("""val dvcSwitchEnabled\s*=[\s\S]{0,300}?!lockPolicy\.refusesSoftwareVolume\(\)""").containsMatchIn(settings),
        )
        // Code lines only (comment lines mention the name too) and minus the definition itself.
        val childReads = settings.lines()
            .filter { line -> !line.trimStart().startsWith("//") && !line.trimStart().startsWith("*") }
            .filter { line -> !Regex("""val dvcEffective\s*=""").containsMatchIn(line) }
            .sumOf { line -> Regex("""\bdvcEffective\b""").findAll(line).count() }
        assertTrue("the controls beneath the switch must read dvcEffective (found $childReads code reads, need >= 5)", childReads >= 5)
    }

    /**
     * TA1 (what tested): the service refreshes the volume routing from ONE collector on the
     *   session-start publication, keyed on the adopted policy's software-volume POSTURE
     *   (`refusesSoftwareVolume()`, distinct-until-changed) rather than on the policy value, and
     *   the locked body of `applyFidelityPolicy` (`applyFidelityPolicyLocked`, which the public door wraps in
     *   `flipMutex.withLock` and reduces to the typed refusal) keeps (not drops) the relay's typed refusal as
     *   `ApplyOutcome.Refused`.
     *
     * TA2 (user-observable): whichever door a policy change enters by, the rockers and the system
     *   volume panel follow the sink of the session now playing (never re-routed mid-track); a
     *   sacred-three switch (WIDE ↔ SOURCE_MATCHING ↔ BIT_PERFECT) re-installs nothing, so the
     *   system volume panel does not blink and the HVC step is not re-read (I9); a refused policy is
     *   never shown as current.
     *
     * TA3 (semantics): the G0 Veritas findings Reductor P1-B and Logis P1-2 (every policy entrance
     *   refreshes; no dropped refusal), Scrutator P2-2 (the key is the posture, not the policy),
     *   ruling F-M and `charter.VI.1` (no silent fallback).
     */
    @Test
    fun `service refreshes volume routing on the posture flow and keeps the relay refusal`() {
        val service = source(base + "service/PlaybackService.kt")
        assertTrue(
            "the service must refresh the volume routing from the session-start publication, keyed on refusesSoftwareVolume()",
            Regex("""regimeSelection\?\.policy\?\.refusesSoftwareVolume\(\)\s*==\s*true\s*\}\s*\.distinctUntilChanged\(\)\s*\.collect\s*\{\s*refreshVolumeRoutingForLiveSink\(\)""").containsMatchIn(service),
        )
        assertTrue(
            "the locked body must carry the engine relay's refusal as the Refused outcome (not drop it)",
            Regex("""engine\.setFidelityPolicy\(policy\)\?\.let\s*\{\s*relayRefusal\s*->[\s\S]{0,200}?outcome\s*=\s*ApplyOutcome\.Refused\(relayRefusal\)""").containsMatchIn(service),
        )
        assertTrue(
            "the locked body must return the outcome (not drop it)",
            Regex("""return outcome\b""").containsMatchIn(service),
        )
        assertTrue(
            "the locked body must pre-check the engine's typed refusal and return it",
            Regex("""engine\.fidelityPolicyRefusal\(policy\)\?\.let\s*\{\s*refusal\s*->[\s\S]{0,600}?return ApplyOutcome\.Refused\(refusal\)""").containsMatchIn(service),
        )
        assertTrue(
            "the public door must take the lock and surface the typed refusal",
            Regex("""flipMutex\.withLock\s*\{\s*\(applyFidelityPolicyLocked\(policy,\s*persist\)\s*as\?\s*ApplyOutcome\.Refused\)\?\.refusal""").containsMatchIn(service),
        )
    }

    /**
     * TA1 (what tested): every entrance that relays a policy to the engine re-aligns the selected
     *   policy on a typed refusal — the service relay (`engine.setFidelityPolicy(policy)?.let { relayRefusal ->
     *   realign… }` in the locked body),
     *   `acquireUsb` (`engine.setFidelityPolicy(policy)?.let { refusal -> realign… }`) and the
     *   ViewModel's playlist-override restore (`playbackService?.realign…(saved, refusal)`).
     *
     * TA2 (user-observable): when the engine refuses the creed (the DAC's native alternate is not
     *   witnessed), the picker never shows the creed as current while the Engine plays WIDE — at
     *   none of the three doors.
     *
     * TA3 (semantics): the G0 Veritas cures Logis P1-2 / P1-3 (CE3: "UI believes a refused creed
     *   is current"), Scrutator M6 / M6b / M6c (each call site was deletable with every test green),
     *   `charter.VI.1` (no silent fallback).
     */
    @Test
    fun `every relay door re-aligns the selected policy on a typed refusal`() {
        val service = source(base + "service/PlaybackService.kt")
        val viewModel = source(base + "ui/viewmodel/PlaybackViewModel.kt")
        assertTrue(
            "the service relay must re-align on the typed refusal",
            Regex("""engine\.setFidelityPolicy\(policy\)\?\.let\s*\{\s*relayRefusal\s*->\s*realignSelectedPolicyToEngine\(policy,\s*relayRefusal\)""").containsMatchIn(service),
        )
        assertTrue(
            "acquireUsb must re-align on the typed refusal",
            Regex("""engine\.setFidelityPolicy\(policy\)\?\.let\s*\{\s*refusal\s*->\s*realignSelectedPolicyToEngine\(policy,\s*refusal\)""").containsMatchIn(service),
        )
        assertTrue(
            "the ViewModel's playlist-override restore must re-align on the typed refusal",
            Regex("""engine\?\.setFidelityPolicy\(saved\)\?\.let\s*\{\s*refusal\s*->[\s\S]{0,400}?playbackService\?\.realignSelectedPolicyToEngine\(saved,\s*refusal\)""").containsMatchIn(viewModel),
        )
    }

    /**
     * TA1 (what tested): the dispatcher captures the modulated target rate ONCE at assembly start
     *   (`val modulatedRateAtAssemblyStart = modulatedTargetDsdRateLive()`) and passes THAT capture
     *   — not a fresh live read — to `structuralLatchClearable` beside the live read, at both the
     *   launch pass-through and the in-lock call.
     *
     * TA2 (user-observable): a target-rate change that lands while a modulated session is being
     *   assembled keeps the structural latch set (the next track cycles the transport at the new
     *   rate) instead of clearing it against a value that already equals the live one.
     *
     * TA3 (semantics): Scrutator S6 / M3b (the race is cured at the predicate; the call-site
     *   capture was deletable with every test green); `ModulatedDsdLatchClearTest` pins the predicate.
     */
    @Test
    fun `dispatcher captures the modulated rate at assembly start and passes the capture to the latch clear`() {
        val dispatcher = source(base + "engine/session/SessionCreationDispatcher.kt")
        assertTrue(
            "the capture must be taken from the EFFECTIVE read (stored under the Engine-held cap, for the launching source) at assembly start",
            Regex("""val modulatedRateAtAssemblyStart\s*=\s*modulatedTargetDsdRateEffective\(launchSourceRateHz\(\)\)""").containsMatchIn(dispatcher),
        )
        val passThroughs = Regex("""modulatedRateAtAssemblyStart\s*=\s*modulatedRateAtAssemblyStart""").findAll(dispatcher).count()
        assertTrue("both call paths must pass the capture through (found $passThroughs, need 2)", passThroughs >= 2)
        assertTrue(
            "the in-lock latch-clear call must pass the effective read beside the capture",
            Regex("""modulatedRateLive\s*=\s*modulatedTargetDsdRateEffective\(launchSourceRateHz\(\)\),\s*modulatedRateAtAssemblyStart\s*=\s*modulatedRateAtAssemblyStart""").containsMatchIn(dispatcher),
        )
    }

    /**
     * TA1 (what tested): every hot-swap gate in `DspChainManager` binds to `refusesProcessorChain()`
     *   (five gates) and none compares the policy to `BIT_PERFECT` by name.
     *
     * TA2 (user-observable): Apply Now on the EQ, convolver, crossfeed or auditory-compensation
     *   cannot provision a processor live under the creed, exactly as it cannot under BIT_PERFECT
     *   (I3 / §2.1); a creed-blind gate would allocate a processor the modulated session never runs.
     *
     * TA3 (semantics): Scrutator M2c (all five gates reverted to BIT_PERFECT-only tripped nothing),
     *   ruling F-C (DSP refused under the creed), `charter.I.3`.
     */
    @Test
    fun `DspChainManager hot-swap gates bind to the processor-chain predicate`() {
        val manager = source(base + "engine/dsp/DspChainManager.kt")
        val gates = Regex("""val dspRefused\s*=\s*\w+(\(\))?\.refusesProcessorChain\(\)""").findAll(manager).count()
        assertTrue("DspChainManager must gate five hot-swap paths on refusesProcessorChain() (found $gates)", gates == 5)
        assertTrue(
            "DspChainManager must not compare the policy to BIT_PERFECT by name",
            !Regex("""[!=]=\s*FidelityPolicy\.BIT_PERFECT""").containsMatchIn(manager),
        )
    }

    /**
     * TA1 (what tested): `sessionFidelityPolicy` falls back, for a session without a classification
     *   snapshot (a DSD session), to the PUBLISHED regime's policy before the live policy; and the
     *   DVC-toggle divergence check returns without a rebuild when the SESSION's policy refuses the
     *   software volume (snapshot or not), else compares the EFFECTIVE value against the session's
     *   captured one.
     *
     * TA2 (user-observable): a native-DSD track playing under the creed keeps its rockers on the
     *   hardware sink when the listener leaves the creed mid-track (the change lands at the next
     *   track); a stored-volume write while a creed session plays - PCM or native DSD - restarts
     *   nothing, since that session applies no software gain whatever the flag says.
     *
     * TA3 (semantics): Scrutator M7 / M9 (both arms were deletable with every test green); fresh-seat
     *   Logis P1-1 (a snapshot-less creed session fell through the guard and rebuilt); ruling F-M
     *   (the session's policy, not the selection, governs until the boundary).
     */
    @Test
    fun `engine session policy reads the published regime for a snapshot-less session and the toggle compares the effective value`() {
        assertTrue(
            "sessionFidelityPolicy must fall back to the published regime's policy while a session exists",
            Regex("""if \(activeSession != null\)\s*\{\s*\(usbConnectionManager\.currentRegimeSelection as\? [\w.]*RegimeSelection\.Selected\)\?\.policy""").containsMatchIn(engine),
        )
        assertTrue(
            "the DVC divergence check must return without a rebuild when the session's policy refuses the software volume",
            Regex("""val sessionRefusesSoftwareVolume\s*=\s*sessionFidelityPolicy\.refusesSoftwareVolume\(\)""").containsMatchIn(engine),
        )
        assertTrue(
            "the DVC divergence check must compare digitalVolumeEffective against the session's captured value",
            Regex("""if \(sessionRefusesSoftwareVolume \|\| \(sessionDvc != null && digitalVolumeEffective == sessionDvc\)\)""").containsMatchIn(engine),
        )
    }
}
