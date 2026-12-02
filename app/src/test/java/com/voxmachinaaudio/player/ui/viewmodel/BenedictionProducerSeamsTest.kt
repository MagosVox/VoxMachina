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

package com.voxmachinaaudio.player.ui.viewmodel

import com.voxmachinaaudio.player.data.loudness.LoudnessCoverageWitness
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessAcquisitionStatus
import com.voxmachinaaudio.player.data.loudness.scan.ScanGovernor
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Basshead's Benediction G5, build list items 3 and 4: the two pure decision seams the view model's collectors call:
 * [chooseSharedLoudnessStatus] (the ONE status both screens read) and [shouldRetryTemperedApply] (the retry from the
 * dirty flag). Attestation standard: `Doctrine/test_attestation_charter.md`.
 */
class BenedictionProducerSeamsTest {

    private fun snap(total: Long, measured: Int, stale: Int = 0) = LoudnessCoverageWitness.Snapshot(
        totalTracks = total, measuredTracks = measured, unreadableTracks = 0, staleLowBandTracks = stale,
    )

    private val admitted = ScanGovernor.Verdict.Admitted(workerCeiling = 1)
    private val charger = ScanGovernor.Verdict.Halt(ScanGovernor.HaltReason.NOT_CHARGING)
    private val queue = LoudnessAcquisitionStatus.PAUSED_FOR_HEAT

    private fun choose(s: LoudnessCoverageWitness.Snapshot, enabled: Boolean = true, v: ScanGovernor.Verdict = admitted, running: Boolean = false) =
        chooseSharedLoudnessStatus(s, enabled, queue, v, running)

    /**
     * TA1 (what tested): acquisition disabled gives null whatever remains (partial library, stale-only library); a
     *   library with nothing remaining (fully measured, no stale; and an empty library) gives null even with
     *   backfillRunning true.
     * TA2 (user-observable): A disabled measurement shows no phantom status and a finished library shows no spinning one.
     * TA3 (semantics): INV-MS-1 (the transient status is owed only while measurable work is pending), preserved.
     */
    @Test
    fun `disabled or nothing remaining gives no status`() {
        assertNull(choose(snap(100, 40), enabled = false))
        assertNull(choose(snap(100, 100, stale = 5), enabled = false))
        assertNull(choose(snap(100, 100), running = true))
        assertNull(choose(snap(0, 0), running = true))
    }

    /**
     * TA1 (what tested): only stale work remaining (fully measured, stale 5): admitted and running gives MEASURING;
     *   admitted and idle gives WAITING_TO_RESUME; a halted verdict (NOT_CHARGING) gives WAITING_FOR_CHARGER running or idle.
     *   The queue status (PAUSED_FOR_HEAT here) is never returned in this case.
     * TA2 (user-observable): The one status says what the re-measure waits for, or that it runs, and never borrows the
     *   queue scan's reading.
     * TA3 (semantics): "the BACKFILL governor's verdict plus RUNNING" (`forBackfill`).
     */
    @Test
    fun `only stale work takes the backfill verdict and run state`() {
        val s = snap(100, 100, stale = 5)
        assertEquals(LoudnessAcquisitionStatus.MEASURING, choose(s, v = admitted, running = true))
        assertEquals(LoudnessAcquisitionStatus.WAITING_TO_RESUME, choose(s, v = admitted, running = false))
        assertEquals(LoudnessAcquisitionStatus.WAITING_FOR_CHARGER, choose(s, v = charger, running = true))
        assertEquals(LoudnessAcquisitionStatus.WAITING_FOR_CHARGER, choose(s, v = charger, running = false))
    }

    /**
     * TA1 (what tested): unmeasured tracks remain (partial library, with and without stale rows): the queue status
     *   (PAUSED_FOR_HEAT) is returned whatever the backfill verdict and run state.
     * TA2 (user-observable): The first measuring pass reads as it always did.
     * TA3 (semantics): the widening adds the stale branch; it does not replace the queue branch.
     */
    @Test
    fun `unmeasured work remaining keeps the queue status`() {
        for (s in listOf(snap(100, 40), snap(100, 40, stale = 9))) {
            assertEquals(queue, choose(s, v = charger, running = true))
            assertEquals(queue, choose(s, v = admitted, running = false))
        }
    }

    /**
     * TA1 (what tested): the retry truth table: (dirty, pacing) -> true; (dirty, no pacing) -> false; (clean, pacing) ->
     *   false; (clean, no pacing) -> false.
     * TA2 (user-observable): A release the session could not take is applied once, when the session can; a clean flag never
     *   re-applies (no phantom rewind).
     * TA3 (semantics): "Retry on its own", built from the orchestrator's dirty flag with no new held state.
     */
    @Test
    fun `retry needs a dirty flag and a pacing session`() {
        assertTrue(shouldRetryTemperedApply(dirty = true, hasPacing = true))
        assertFalse(shouldRetryTemperedApply(dirty = true, hasPacing = false))
        assertFalse(shouldRetryTemperedApply(dirty = false, hasPacing = true))
        assertFalse(shouldRetryTemperedApply(dirty = false, hasPacing = false))
    }

    private val vm get() = readCode("src/main/java/com/voxmachinaaudio/player/ui/viewmodel/PlaybackViewModel.kt")

    /**
     * TA1 (what tested): source pin on PlaybackViewModel.kt (comments stripped), the diagnostics collector that owns the
     *   reservoir flag: within the `if (!wasReservoir && _isReservoirStrategy.value)` block the order is markAllClean(),
     *   then the stamp, the decided notch (`eng.sessionTemperedRegimeNotch`), the live notch, and the two-notch compare
     *   `(decided != null && decided != live) || (stamped != null && stamped != live)` (the Resumed Print's L3 cure and its
     *   Veritas round, Logis P0), then (inside that compare's braces
     *   only) markDirty(TEMPERED); AFTER the block, `shouldRetryTemperedApply(` with the orchestrator's isDirty and
     *   `diag.pacing != null`, then `applyTemperedNow()`. TEMPERED is marked dirty at exactly one place before the
     *   retry, and only under the mismatch: a stamp equal to the live notch (or no stamp) leaves it clean. The separate
     *   retry collector is gone. The shared status producer assigns through `chooseSharedLoudnessStatus(`.
     * TA2 (user-observable): A new session inherits the slider it was built at (no redundant rebuild), a release made in
     *   the build window is re-applied once, and a release the session could not take retries until it lands.
     * TA3 (semantics): "markAllClean comes first; the stamp-mismatch re-mark second; the retry after"; "a stamp equal to the
     *   live notch leaves TEMPERED clean". SEAM NOTE: the order lives inside one collector lambda with no pure seam
     *   reachable without a production edit, so the order is pinned by source; the pure decision
     *   ([shouldRetryTemperedApply]) is pinned by behaviour above.
     */
    @Test
    fun `the retry ordering and the stamp mismatch re-mark are pinned in the collector`() {
        val src = vm
        assertFalse("the separate retry collector is deleted", src.contains(".collect { retry -> if (retry) applyTemperedNow() }"))
        val blockStart = src.indexOf("if (!wasReservoir && _isReservoirStrategy.value) {")
        assertTrue("the reservoir-edge block exists", blockStart > 0)
        val clean = src.indexOf("dspApplyOrchestrator.markAllClean()", blockStart)
        // Rite of the Resumed Print, three cures (L3, Veritas round): either the notch a DSD payload's regime was decided at
        // (captured at assembly) or the notch stamped on the shown resolution differing from the live notch re-marks.
        val stamp = src.indexOf("val stamped = diag.pacing?.temperedDisplay?.notch", blockStart)
        val decided = src.indexOf("val decided = eng.sessionTemperedRegimeNotch\n", blockStart)
        val live = src.indexOf("val live = eng.temperedSlider\n", blockStart)
        val compare = src.indexOf("if ((decided != null && decided != live) || (stamped != null && stamped != live)) {", blockStart)
        val remark = src.indexOf("dspApplyOrchestrator.markDirty(DspApplyStage.TEMPERED)", compare)
        val retry = src.indexOf("shouldRetryTemperedApply(", compare)
        val apply = src.indexOf("applyTemperedNow()", retry)
        assertTrue(
            "order: $clean $stamp $decided $live $compare $remark $retry $apply",
            blockStart < clean && clean < stamp && stamp < decided && decided < live && live < compare && compare < remark &&
                remark < retry && retry < apply,
        )
        val between = src.substring(compare, remark)
        assertFalse("no other statement sits between the compare and the re-mark", between.lines().drop(1).any { it.isNotBlank() })
        val tempered = Regex("markDirty\\(DspApplyStage\\.TEMPERED\\)").findAll(src.substring(blockStart, retry)).count()
        assertEquals("exactly one TEMPERED re-mark before the retry", 1, tempered)
        assertTrue(src.substring(retry, apply).contains("dspApplyOrchestrator.isDirty(DspApplyStage.TEMPERED)"))
        assertTrue(src.substring(retry, apply).contains("diag.pacing != null"))
        // The retry follows the edge block's closing brace (it is not nested inside the reservoir-edge `if`).
        val afterRemark = src.substring(remark, retry)
        assertTrue("the edge block closes before the retry", Regex("\\}\\s*\\}\\s*$").containsMatchIn(afterRemark.trimEnd()) || afterRemark.count { it == '}' } >= 2)
        assertTrue(src.contains("chooseSharedLoudnessStatus("))
    }

    /**
     * TA1 (what tested): source pin on PlaybackService.kt: in `onCreate`, in order: the engine is constructed
     *   (`engine = PlaybackEngine(`), the persisted normalization source is read (the Gated Print's gate input; its own pin is `GatedPrintSourcePinTest`), the toggle and the notch are read (`readEnabledOnce`, `readNotchOnce`), the engine is
     *   handed `effectiveNotch(...)` through `engine.setTemperedSlider(`, and ALL of it precedes the `engine.profilesPresent`
     *   collector (the first thing that can trigger session creation); a failed read is caught and defaults (off,
     *   notch 7), never failing onCreate.
     * TA2 (user-observable): A headless first play (a widget) at a saved notch plays at that notch, not at 0.
     * TA3 (semantics): Logis P1-2 ("Service seed, waive launch"): the launch witness is waived by the Regent's word, so this
     *   pin stands in for the construction-order proof the censure of G2b asks for. JVM tests never run the constructor.
     */
    @Test
    fun `PlaybackService onCreate seeds the tempered slider before any session can build`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
        val onCreate = src.indexOf("override fun onCreate() {")
        val onStart = src.indexOf("override fun onStartCommand(", onCreate)
        assertTrue(onCreate > 0 && onStart > onCreate)
        val body = src.substring(onCreate, onStart)
        val ctor = body.indexOf("engine = PlaybackEngine(")
        val readSource = body.indexOf("val persistedNormalizationSource")
        val readEnabled = body.indexOf("TemperedPreferenceStore.readEnabledOnce(applicationContext)")
        val readNotch = body.indexOf("TemperedPreferenceStore.readNotchOnce(applicationContext)")
        val seed = body.indexOf("engine.setTemperedSlider(")
        val effective = body.indexOf("TemperedPreferenceStore.effectiveNotch(", seed)
        val profiles = body.indexOf("engine.profilesPresent")
        assertTrue(
            "ordered: ctor $ctor, source $readSource, reads $readEnabled/$readNotch, seed $seed, effective $effective, profiles $profiles",
            ctor in 0 until readSource && readSource < readEnabled && readEnabled < readNotch && readNotch < seed && seed < effective && effective < profiles,
        )
        assertTrue("the seed's effective notch carries the gate (Rite of the Gated Print)", body.substring(effective, profiles).contains("gateOpen(persistedNormalizationSource"))
        val seedBlock = body.substring(readEnabled, effective)
        assertTrue("a failed read is caught and defaults", seedBlock.contains("catch (t: Throwable)") && seedBlock.contains("VirtualMachineError"))
        assertTrue(seedBlock.contains("DEFAULT_NOTCH"))
    }

    /**
     * TA1 (what tested): the return path's WIRING in MainActivity.kt, by source pin; the BEHAVIOUR (cold start, warm and
     *   deep, drops, same-tab tap, disarms, Library) is `TabRouteHandoffTest`, which hosts the production composable.
     *   Pinned: `goToTabRoute` only sets state (`shellOverlay = ShellOverlay.None`, `currentTab = tab`, `pendingTab = tab`,
     *   `pendingRoute = route`) and calls no `navigate`/`popBackStack`; `TabRouteHandoff(` is called with the real state
     *   and `onReturnToDsp = { shellOverlay = ShellOverlay.Dsp }`; the link arms in order `dspTab = DSP_TAB_BENEDICTION`,
     *   `dspReturn = 1`, `goToTabRoute(NavTab.Settings, Screen.LoudnessManagement.route)`; `onTabTap` case B clears
     *   `dspReturn = 0` BEFORE `popBackStack`; the overlay hosts `selectedTab = dspTab` / `onTabSelected = { dspTab = it }`;
     *   the marker is never set above 2.
     * TA2 (user-observable): The link cannot crash a cold start, and Back returns to the BassPrint pill.
     * TA3 (semantics): P0 cure 1 (the pending-route handoff); Ergonomicus P2-5.
     */
    @Test
    fun `the return path wiring in the activity is the handoff and the arm site`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/MainActivity.kt")
        val goTo = src.indexOf("fun goToTabRoute(tab: NavTab, route: String) {")
        assertTrue(goTo > 0)
        val goToBody = src.substring(goTo, src.indexOf("}\n", goTo))
        for (required in listOf("shellOverlay = ShellOverlay.None", "currentTab = tab", "pendingTab = tab", "pendingRoute = route")) {
            assertTrue("goToTabRoute sets $required", goToBody.contains(required))
        }
        for (banned in listOf("navigate(", "popBackStack", "navControllerFor")) assertFalse("goToTabRoute must not $banned", goToBody.contains(banned))
        assertTrue(src.contains("TabRouteHandoff("))
        assertTrue(src.contains("dspReturn = dspReturnState,"))
        assertTrue(src.contains("onReturnToDsp = { shellOverlay = ShellOverlay.Dsp },"))
        val tab = src.indexOf("dspTab = DSP_TAB_BENEDICTION")
        val arm = src.indexOf("dspReturn = 1", tab)
        val go = src.indexOf("goToTabRoute(NavTab.Settings, Screen.LoudnessManagement.route)", arm)
        assertTrue("arm order: $tab $arm $go", tab > 0 && tab < arm && arm < go)
        val tap = src.indexOf("fun onTabTap(tab: NavTab) {")
        val clear = src.indexOf("dspReturn = 0", tap)
        val pop = src.indexOf("navControllerFor(tab).popBackStack(rootRouteFor(tab), inclusive = false)", tap)
        assertTrue("onTabTap clears the marker before the pop: $clear $pop", tap > 0 && clear in tap until pop)
        assertTrue(src.contains("selectedTab = dspTab,") && src.contains("onTabSelected = { dspTab = it }"))
        assertEquals("the marker is only ever set to 0, 1 or 2", 0, Regex("dspReturn = ([3-9])").findAll(src).count())
    }

    private fun readCode(rel: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) {
                if (f.exists()) return f.readText().lineSequence().filterNot { it.trimStart().startsWith("*") || it.trimStart().startsWith("//") || it.trimStart().startsWith("/*") }.joinToString("\n")
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }

    /**
     * TA1 (what tested): C2, the return leg of the note's and the gated line's "Open normalization settings" link, by source pin on MainActivity.kt (the
     *   `MainActivity` Compose root is not drivable on the JVM): a `BackHandler` enabled only while `dspReturn == 1`, on the Settings
     *   tab with no overlay, clears the marker and reopens the DSP overlay; and the one opening (`onOpenNormalizationSettings`) arms
     *   `dspTab = DSP_TAB_BENEDICTION`, `dspReturn = 1` before navigating to the Settings root. The retired dialog's wiring
     *   (`onTurnOnNormalization`, `benedictionTurnOnSink`) is asserted absent below.
     * TA2 (user-observable): Back from the Settings root reopens DSP on the BassPrint pill; no dialog's confirm exists to leave the listener elsewhere.
     * TA3 (semantics): Rite of the Returned Level C2 / L6, kept for the note's link; Rite of the Gated Print section 5 (the dialog and its wiring deleted).
     *   Split from the old test, which also pinned the deleted turn-on leg.
     */
    @Test
    fun `the return leg - BackHandler reopens DSP on the BassPrint pill, and the link arms it`() {
        val src = readCode("src/main/java/com/voxmachinaaudio/player/MainActivity.kt")
        val back = src.indexOf("BackHandler(enabled = dspReturn == 1 && currentTab == NavTab.Settings && shellOverlay == ShellOverlay.None) {")
        assertTrue("the BackHandler is present", back > 0)
        val backBody = src.substring(back, src.indexOf("}", src.indexOf("shellOverlay = ShellOverlay.Dsp", back)))
        assertTrue(backBody.indexOf("dspReturn = 0") in 0 until backBody.indexOf("shellOverlay = ShellOverlay.Dsp"))
        val notes = src.indexOf("onOpenNormalizationSettings = {")
        assertTrue(notes > 0)
        val noteBody = src.substring(notes, src.indexOf("selectedTab = dspTab", notes))
        assertTrue(noteBody.indexOf("dspTab = DSP_TAB_BENEDICTION") in 0 until noteBody.indexOf("dspReturn = 1"))
        assertTrue(noteBody.indexOf("dspReturn = 1") in 0 until noteBody.indexOf("goToTabRoute(NavTab.Settings, Screen.Settings.route)"))
        for (gone in listOf("onTurnOnNormalization", "benedictionTurnOnSink")) assertFalse("$gone is deleted", src.contains(gone))
    }
}
