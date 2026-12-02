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

package com.voxmachinaaudio.player.engine.dsp

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Rite of the Equal Depth, G2 hand-off (campaign 13.35 H1/H2, 13.37 P1-a..d): the WIRING of the stage edges in DspChainManager, EqProcessor and ConvolverProcessor.
 *
 * DECLARED SEAMS. EqProcessor.supportsEdges is `nativeAvailable`, so on the JVM the EQ applies every edit immediately (a test double with no windows), and ConvolverProcessor has
 * no JVM fallback at all (its constructor is a JNI call). The edge machinery therefore cannot be driven here without a production seam for fake bridges; this file pins its ORDER and
 * KEYS as source structure, the way the Serialized Handle tests pin the locking envelope. What the JVM CAN run is tested for real: the window law, the ramp and the crossfader
 * ([com.voxmachinaaudio.player.common.StageCrossfadeTest]) and the end-of-stream drain ([com.voxmachinaaudio.player.engine.session.EndOfStreamTailDrainTest]); the bit-level
 * behaviour of the kernel swap, the refusals and the warm fill is proven in the host gtests (equal_depth_tests: EqualDepthSwap.*). Attestation standard: Doctrine/test_attestation_charter.md.
 */
class StageEdgeWiringStructureTest {

    private fun text(path: String): String {
        val c = listOf(File(path), File("app/$path"), File("../app/$path")).firstOrNull { it.exists() } ?: error("not found: $path")
        return c.readText().replace("\r\n", "\n")
    }

    private val base = "src/main/java/com/voxmachinaaudio/player/engine/dsp/"
    private val manager by lazy { text(base + "DspChainManager.kt") }
    private val eq by lazy { text(base + "EqProcessor.kt") }
    private val conv by lazy { text(base + "ConvolverProcessor.kt") }

    /** The brace-matched body of `fun name(`. */
    private fun fn(src: String, name: String): String {
        val at = Regex("""fun $name\(""").find(src)?.range?.first ?: error("fun $name not found")
        var depth = 0
        var k = src.indexOf('(', at)
        // skip the parameter list, then find the body's opening brace
        var p = 0
        while (k < src.length) { if (src[k] == '(') p++ else if (src[k] == ')' && --p == 0) break; k++ }
        k = src.indexOf('{', k)
        val open = k
        while (k < src.length) {
            if (src[k] == '{') depth++ else if (src[k] == '}' && --depth == 0) break
            k++
        }
        return src.substring(open, k + 1)
    }

    private fun inOrder(body: String, vararg needles: String) {
        var from = 0
        for (n in needles) {
            val at = body.indexOf(n, from)
            assertTrue("`$n` not found after offset $from", at >= 0)
            from = at + n.length
        }
    }

    /**
     * TA1 (what tested): the EQ commit KEY. (a) `eqConfigGeneration` is a monotone AtomicLong bumped with incrementAndGet, and in every site that bumps it the payload's generation (`pendingEqGeneration = gen`) is
     *   stamped in the same block, so a payload and its generation never separate; (b) applyEqConfigurationLocked, inside `synchronized(eqHotSwapLock)`, reads the adoption gate (`_sessionAdopting.value`) first and then
     *   drops a request whose generation is no longer the latest (`gen != eqConfigGeneration.get()`), BEFORE it touches any processor; (c) the debounced path hands the stamped generation back
     *   (`firedGeneration = pendingEqGeneration` then `applyEqConfigurationLocked(toApply, firedGeneration)`), so a stale debounced payload is dropped by the same check; (d) launchEqEdit prepares on
     *   Dispatchers.Default BEFORE it takes eqHotSwapLock, and its commit key is `!_sessionAdopting.value && gen == eqConfigGeneration.get() && activeEqProcessor === existing` (adoption gate, generation, processor identity);
     *   a failed key discards the prepared edit and returns without committing.
     * TA2 (user-observable): moving an EQ slider fast, or editing while a session is being adopted or the processor was replaced, can never install an out-of-date curve: only the newest edit for the live processor lands.
     * TA3 (semantics): campaign 13.37 P1-c ("a monotone configuration generation, plus processor identity, plus the adoption gate, checked under eqHotSwapLock at commit, on BOTH the immediate and the debounced path")
     *   and I-ADOPTION-GATED (Rite of the Sealed Adoption).
     */
    @Test
    fun `the EQ commit is keyed by generation, processor identity and the adoption gate on both paths`() {
        assertTrue(Regex("""private val eqConfigGeneration = AtomicLong\(0L\)""").containsMatchIn(manager))
        for (m in Regex("""eqConfigGeneration\.incrementAndGet\(\)""").findAll(manager)) {
            val window = manager.substring(m.range.first, minOf(manager.length, m.range.first + 160))
            assertTrue("a generation bump must stamp its payload in the same block: $window", window.contains("pendingEqGeneration = gen"))
        }
        val apply = fn(manager, "applyEqConfigurationLocked")
        inOrder(apply, "synchronized(eqHotSwapLock)", "_sessionAdopting.value) return", "gen != eqConfigGeneration.get()) return", "activeEqProcessor")
        inOrder(manager, "firedGeneration = pendingEqGeneration", "applyEqConfigurationLocked(toApply, firedGeneration)")
        val launch = fn(manager, "launchEqEdit")
        inOrder(launch, "scope.launch(Dispatchers.Default)", "prepareEdit(config, live = currentSession() != null)", "synchronized(eqHotSwapLock)",
            "!_sessionAdopting.value &&", "gen == eqConfigGeneration.get() &&", "activeEqProcessor === existing", "discardEdit(it)", "return@launch", "commitEdit(prepared)")
    }

    /**
     * TA1 (what tested): the EQ edit WAITS and SETTLES. applyEqConfigurationLocked and launchEqEdit set `eqDeferredWhileBusy = true` and return when the live processor `isBusy` (a window is running);
     *   settleEq, under eqHotSwapLock, clears the flag and re-applies the CURRENT `eqConfiguration` (not the stale request) with the CURRENT generation (`applyEqConfigurationLocked(it, eqConfigGeneration.get())`);
     *   watchEq calls settleEq when the processor is no longer busy and retireEq when it is retire-due. A refused or unpreparable edit takes the declared fallback (fade out, retire, rebuild with a cold fade-in: `beginFadeOut()` then `watchEq`), never an in-place cold configure and never silently dropped.
     * TA2 (user-observable): edits made while a crossfade is running are not lost and do not stack: when the fade ends the EQ settles to the LATEST setting the listener left.
     * TA3 (semantics): campaign 13.37 P2 ("an H1 edit arriving during an H2 window waits") and the Reductor's cut (one settle path); 13.35 H1 (a refused commit falls back, never silent) and 13.39 P1-B (the refusal fallback mirrors the convolver's).
     */
    @Test
    fun `edits during a window wait and settle to the latest configuration`() {
        val apply = fn(manager, "applyEqConfigurationLocked")
        inOrder(apply, "if (existing.isBusy)", "eqDeferredWhileBusy = true", "return")
        val launch = fn(manager, "launchEqEdit")
        inOrder(launch, "if (!committed && !resettle)", "if (existing.isBusy)", "eqDeferredWhileBusy = true", "return@launch", "existing.beginFadeOut()", "watchEq(existing)")
        assertTrue("the refusal fallback is no longer an in-place cold configure (13.39 P1-B)", !launch.contains("existing.configure("))
        val settle = fn(manager, "settleEq")
        inOrder(settle, "synchronized(eqHotSwapLock)", "if (eqDeferredWhileBusy)", "eqDeferredWhileBusy = false", "reapply = eqConfiguration")
        inOrder(settle, "applyEqConfigurationLocked(it, eqConfigGeneration.get())")
        val watch = fn(manager, "watchEq")
        inOrder(watch, "proc.isRetireDue", "retireEq(proc)", "!proc.isBusy", "settleEq()")
    }

    /**
     * TA1 (what tested): EQ off RETIRES. applyEqConfigurationLocked's off branch calls `beginFadeOut()` then `watchEq(existing)` (the processor stays linked while it fades to dry) and only destroys at once when the
     *   processor cannot fade (the JVM fallback); retireEq, under eqHotSwapLock, nulls `activeEqProcessor` and the session's (only if they are still this processor), then launches the native destroy on
     *   Dispatchers.IO after `delay(500L)` (deferred, off the pacing thread), then calls `onDspStateChanged()` and settleEq. The on edge (hot-create) calls `declareColdFadeIn()` BEFORE publishing the new processor to
     *   `activeEqProcessor` and to the session.
     * TA2 (user-observable): turning the EQ off fades it out instead of cutting it; the chain then drops the stage (the headroom stage takes over) and the old native engine is freed only after nothing can be inside it.
     * TA3 (semantics): campaign 13.37 P1-a (retirement owner: fields nulled under the hot-swap lock, onDspStateChanged, deferred destroy) and P1-b (a DECLARED cold fade-in for absent to present), arch.DSP.1(a)(iii).
     */
    @Test
    fun `EQ off fades then retires through the manager and EQ on enters by a declared fade in`() {
        val apply = fn(manager, "applyEqConfigurationLocked")
        inOrder(apply, "existing.beginFadeOut()", "watchEq(existing)", "existing.destroy()")
        inOrder(apply, "val fading = newProcessor.declareColdFadeIn()", "activeEqProcessor = newProcessor", "session.activeEqProcessor = newProcessor", "if (fading) watchEq(newProcessor)")
        val retire = fn(manager, "retireEq")
        inOrder(retire, "synchronized(eqHotSwapLock)", "activeEqProcessor === proc", "activeEqProcessor = null", "session.activeEqProcessor = null",
            "scope.launch(Dispatchers.IO)", "delay(500L)", "proc.destroy()", "onDspStateChanged()", "settleEq()")
    }

    /**
     * TA1 (what tested): the ROOM convolver's order. applyConvolverHotSwap, under convolverHotSwapLock, drops at the adoption gate first, THEN bumps `convGeneration.incrementAndGet()`; room off or no session calls
     *   fadeOutOrRetireConvolver; a busy processor sets `convDeferredWhileBusy = true` and returns; otherwise launchConvolverBuild runs on `Dispatchers.Default` (the IR resample and the kernel preparation are off Main and
     *   off the pacing thread). installNewConvolver CONSTRUCTS the processor before it takes the lock, then, inside `synchronized(convolverHotSwapLock)`, checks `convolverKeyHolds(gen, null, session)` before
     *   `declareColdFadeIn()` before it publishes (`activeConvolverProcessor = processor`, the session's); a stale install is destroyed, never published (`if (!installed) processor.destroy()`).
     *   flipConvolverKernel prepares the incoming state (`existing.prepareFlip(`) BEFORE the lock, and under it checks the key before `commitFlip(` and then watches the window; a stale key discards the prepared state. convolverKeyHolds is exactly adoption gate AND generation
     *   AND processor identity (===) AND session identity (===).
     * TA2 (user-observable): replacing the room-correction file while playing keeps the old correction sounding while the new one is built, installs only the newest request, and never installs into a session that was replaced.
     * TA3 (semantics): campaign 13.35 H1 (room IR swap: prepare, key, commit, replacing destroy/construct), 13.37 P1-c (key: generation, identity, adoption gate) and the G2 audit's build-first order.
     */
    @Test
    fun `room convolver builds off lock then keys then publishes`() {
        val hot = fn(manager, "applyConvolverHotSwap")
        inOrder(hot, "synchronized(convolverHotSwapLock)", "_sessionAdopting.value) return", "convGeneration.incrementAndGet()", "fadeOutOrRetireConvolver(existing, session)",
            "existing.isBusy", "convDeferredWhileBusy = true", "launchConvolverBuild(")
        val build = fn(manager, "launchConvolverBuild")
        inOrder(build, "scope.launch(Dispatchers.Default)", "reresampleIrIfNeeded(ir, sampleRate)", "flipConvolverKernel(", "installNewConvolver(")
        val install = fn(manager, "installNewConvolver")
        inOrder(install, "ConvolverProcessor(", "synchronized(convolverHotSwapLock)", "convolverKeyHolds(gen, null, session)", "processor.declareColdFadeIn()",
            "activeConvolverProcessor = processor", "session.activeConvolverProcessor = processor", "if (!installed) processor.destroy()")
        val swap = fn(manager, "flipConvolverKernel")
        inOrder(swap, "existing.prepareFlip(", "synchronized(convolverHotSwapLock)", "convolverKeyHolds(gen, existing, session)", "discardFlip(it)", "existing.commitFlip(kernel)", "watchConvolver(existing)")
        assertTrue(
            "convolverKeyHolds must be adoption gate, generation, processor identity and session identity",
            Regex("""convolverKeyHolds\(gen: Long, existing: ConvolverProcessor\?, session: PacedStreamingSession\): Boolean =\s*!_sessionAdopting\.value &&\s*gen == convGeneration\.get\(\) &&\s*activeConvolverProcessor === existing &&\s*currentSession\(\) === session""")
                .containsMatchIn(manager),
        )
    }

    /**
     * TA1 (what tested): the ROOM refusal fallback and retirement. A refused kernel commit (geometry mismatch) discards the kernel, then: a busy processor defers (`convDeferredWhileBusy = true`); else
     *   `beginFadeOut()` + `convDeferredWhileBusy = true` + `watchConvolver(existing)` (fade out, retire, then the settle re-applies and builds a fresh processor that enters by the declared cold fade-in); else unlink
     *   and `applyConvolverHotSwap()` at once. unlinkConvolver nulls the manager's and the session's fields (identity-checked) and destroys deferred (`Dispatchers.IO`, `delay(500L)`, `destroy()`); retireConvolver takes
     *   the lock, unlinks, calls `onDspStateChanged()` then settleConvolver; settleConvolver re-applies under the same generation scheme when work waited. A failed build (resample failure or exception) fades the old
     *   processor out and calls onStructuralConfigStale (the HC1 fail-safe) only under the key.
     * TA2 (user-observable): if a new room file cannot be swapped in warm, the old correction fades out and the new one fades in, instead of a gap or a click; a broken file never leaves a half-built stage running.
     * TA3 (semantics): campaign 13.35 H2 (room policy retire and room on/off cross-fade) and 13.37 P1-a/P1-c; HC1 fail-safe (Constitutional Amendment Phase II Gate II.3).
     */
    @Test
    fun `a refused room swap fades out retires and rebuilds cold and a failed build retires under the key`() {
        val swap = fn(manager, "flipConvolverKernel")
        inOrder(swap, "existing.commitFlip(kernel)", "discardFlip(it)", "existing.isBusy", "convDeferredWhileBusy = true", "existing.beginFadeOut()", "watchConvolver(existing)", "unlinkConvolver(existing, session)", "rebuildNow = true", "applyConvolverHotSwap()")
        val unlink = fn(manager, "unlinkConvolver")
        inOrder(unlink, "activeConvolverProcessor === existing", "activeConvolverProcessor = null", "session.activeConvolverProcessor === existing", "session.activeConvolverProcessor = null", "scope.launch(Dispatchers.IO)", "delay(500L)", "existing.destroy()")
        val retire = fn(manager, "retireConvolver")
        inOrder(retire, "synchronized(convolverHotSwapLock)", "unlinkConvolver(proc, currentSession())", "onDspStateChanged()", "settleConvolver()")
        val settle = fn(manager, "settleConvolver")
        inOrder(settle, "convDeferredWhileBusy", "applyConvolverHotSwap()")
        val fail = fn(manager, "failConvolverBuild")
        inOrder(fail, "convolverKeyHolds(gen, existing, session)", "fadeOutOrRetireConvolver(existing, session)", "onStructuralConfigStale()")
        val watch = fn(manager, "watchConvolver")
        inOrder(watch, "proc.isRetireDue", "retireConvolver(proc)", "!proc.isBusy", "settleConvolver()")
    }

    /**
     * TA1 (what tested): NO WINDOW IS STRANDED (13.43 P1-1), as text. (a) EQ off, applyEqConfigurationLocked's off branch: a null `session` destroys the processor at once and clears `eqDeferredWhileBusy` BEFORE any
     *   `beginFadeOut()` (a fade to dry with no session can never advance); the on branch with no session retires a busy processor at once and never prepares a window for it. (b) launchEqEdit refuses to commit an
     *   Incoming form once the session is gone (`prepared is EqPrepared.Incoming && !sessionLive`, then the settle) and guards its refusal fade-out with `sessionLive`. (c) watchEq and watchConvolver capture the session the
     *   window began under (`val owner = currentSession()`) and, when `owner == null || currentSession() !== owner`, end the window cold (`abandonEqWindow` / `abandonConvolverWindow`, which call `abandonWindow()` and retire
     *   a retire-due processor), and every other exit settles (`settleEq()` / `settleConvolver()`), so the deferred flag ends true. (d) fadeOutOrRetireConvolver unlinks at once, clearing `convDeferredWhileBusy`, when the
     *   session is null, BEFORE its `isFadingOut` early return (the pre-cure order stranded a fade already begun).
     * TA2 (user-observable): stopping or unplugging in the middle of an EQ or room change never leaves the stage stuck busy: no endless poll, no stale ACTIVE card, and the next edit applies.
     * TA3 (semantics): campaign 13.43 P1-1 (stop, detach or teardown inside any window, either stage; the signal is the engine's own `activeSession`, which `cleanupSessionState` nulls).
     */
    @Test
    fun `a window whose session is gone is ended and settled not polled forever`() {
        val apply = fn(manager, "applyEqConfigurationLocked")
        inOrder(apply, "existing != null && session == null", "existing.destroy()", "eqDeferredWhileBusy = false", "existing.beginFadeOut()")
        inOrder(apply, "if (session == null)", "if (existing.isBusy)", "existing.destroy()", "preparedEditTarget = existing")
        val launch = fn(manager, "launchEqEdit")
        inOrder(launch, "prepared is EqPrepared.Incoming && !sessionLive", "existing.discardEdit(prepared)", "resettle = true", "sessionLive && existing.beginFadeOut()")
        for ((name, abandon, settle) in listOf(Triple("watchEq", "abandonEqWindow(proc)", "settleEq()"), Triple("watchConvolver", "abandonConvolverWindow(proc)", "settleConvolver()"))) {
            val watch = fn(manager, name)
            inOrder(watch, "val owner = currentSession()", "proc.isDestroyed", settle, "owner == null || currentSession() !== owner", abandon)
        }
        assertTrue(fn(manager, "abandonEqWindow").contains("proc.abandonWindow()") && fn(manager, "abandonEqWindow").contains("retireEq(proc)"))
        assertTrue(fn(manager, "abandonConvolverWindow").contains("proc.abandonWindow()") && fn(manager, "abandonConvolverWindow").contains("retireConvolver(proc)"))
        val fade = fn(manager, "fadeOutOrRetireConvolver")
        inOrder(fade, "if (session == null)", "convDeferredWhileBusy = false", "unlinkConvolver(existing, null)", "if (existing.isFadingOut) return")
    }

    /**
     * TA1 (what tested): the ORDER of the abandon handlers, the JVM-reachable proof of 13.43 P1-1 at the manager (DspChainManager takes many live collaborators and a coroutine scope: too heavy to run here; the
     *   processors' own `abandoning a window ends it cold in every kind` and the seek tests in StageEdgeFsmTest run the state machine for real). abandonEqWindow: `proc.abandonWindow()`, THEN the retire branch
     *   (`isRetireDue` to `retireEq(proc)`, which publishes diagnostics, republishes the chain and settles), else reap, `publishEqDiagnostics`, `onDspStateChanged()`, `settleEq()`. abandonConvolverWindow: the same with
     *   retireConvolver, onDspStateChanged, settleConvolver. Both watchers capture `currentSession()` BEFORE `scope.launch` and leave by exactly four `return@launch` exits (replaced, abandoned, retired, settled), so none
     *   polls forever; both settle functions clear their deferred flag; EQ off with no session destroys at once and clears the deferred flag.
     * TA2 (user-observable): stop or unplug in the middle of a room or EQ change leaves no stuck stage, no stale ACTIVE card, no lost edit.
     * TA3 (semantics): campaign 13.43 P1-1 and arch.DSP.1(c) as amended (a window whose session is gone ends at once by the seek's rule).
     */
    @Test
    fun `abandon handlers end the window then truthfully publish and settle`() {
        inOrder(fn(manager, "abandonEqWindow"), "proc.abandonWindow()", "proc.isRetireDue", "retireEq(proc)", "return", "proc.reapRetiredForms()", "publishEqDiagnostics(it)", "onDspStateChanged()", "settleEq()")
        inOrder(fn(manager, "retireEq"), "publishEqDiagnostics(it)", "onDspStateChanged()", "settleEq()")
        inOrder(fn(manager, "abandonConvolverWindow"), "proc.abandonWindow()", "proc.isRetireDue", "retireConvolver(proc)", "return", "proc.reapRetiredForms()", "onDspStateChanged()", "settleConvolver()")
        inOrder(fn(manager, "retireConvolver"), "unlinkConvolver(proc, currentSession())", "onDspStateChanged()", "settleConvolver()")
        for (name in listOf("watchEq", "watchConvolver")) {
            val w = fn(manager, name)
            inOrder(w, "val owner = currentSession()", "scope.launch(Dispatchers.Default)", "while (true)", "delay(SETTLE_POLL_MS)")
            assertEquals("$name exits through four returns", 4, Regex("return@launch").findAll(w).count())
        }
        for (name in listOf("settleEq", "settleConvolver")) assertTrue("$name clears its deferred flag", fn(manager, name).contains("DeferredWhileBusy = false"))
        inOrder(fn(manager, "applyEqConfigurationLocked"), "val existing = activeEqProcessor", "existing != null && session == null", "existing.destroy()", "activeEqProcessor = null", "eqDeferredWhileBusy = false")
    }

    /**
     * TA1 (what tested): the HERETICAL lane is session-build only (no hot swap): neither heretical processor declares an edge (no `beginFadeOut`, `declareColdFadeIn`, `prepareEdit`, `commitKernel`, `StageCrossfader`),
     *   both declare `val tailFrames` (read from the native state / the block) for the end-of-stream drain, and both heretical bridges declare the 18 hand-off symbols' EQ and convolver halves that the contract names
     *   (nativePrepareGraphicPlan, nativePlanPeakGainDb, nativeFreePlan, nativeCommitGraphicPlan, nativeWarmFromHistory, nativeTailFrames, nativeFirTaps; the room kernel externals are retired and the room warm export is engine-only).
     * TA2 (user-observable): the Bluetooth / heretical path gets the same folded-gain graphic EQ and the same end-of-track drain as the USB path, and does not grow a second crossfade mechanism.
     * TA3 (semantics): campaign 13.35 H4 (Heretical Mirror Register: the heretical lane is session-build only, so its EQ and room get the same processor classes) and the contract's JNI declarations in BOTH packages.
     */
    @Test
    fun `the heretical lane has the native declarations and no hot swap`() {
        val h = "src/main/java/com/voxmachinaaudio/player/heretical/"
        for (f in listOf("dsp/EqProcessor.kt", "dsp/ConvolverProcessor.kt")) {
            val s = text(h + f)
            for (banned in listOf("beginFadeOut", "declareColdFadeIn", "prepareEdit", "commitKernel", "prepareFlip", "commitFlip", "abandonWindow", "StageCrossfader")) assertTrue("$f must not declare $banned (session-build only)", !s.contains(banned))
            assertTrue("$f declares tailFrames", s.contains("val tailFrames: Int"))
        }
        val eqB = text(h + "native/NativeEqBridge.kt")
        for (sym in listOf("nativePrepareGraphicPlan", "nativePlanPeakGainDb", "nativeFreePlan", "nativeCommitGraphicPlan", "nativeWarmFromHistory", "nativeTailFrames", "nativeFirTaps")) assertTrue("heretical NativeEqBridge.$sym", eqB.contains("external fun $sym("))
        val cB = text(h + "native/NativeConvolverBridge.kt")
        for (sym in listOf("nativePrepareKernel", "nativeFreeKernel", "nativeCommitKernel")) assertTrue("the kernel externals are retired: heretical NativeConvolverBridge.$sym", !cB.contains("external fun $sym("))
        assertTrue("the heretical room has no warm: it has no flip", !cB.contains("nativeWarmFromHistory"))
        val a = "src/main/java/com/voxmachinaaudio/player/audio/"
        for (sym in listOf("nativePrepareGraphicPlan", "nativePlanPeakGainDb", "nativeFreePlan", "nativeCommitGraphicPlan", "nativeWarmFromHistory", "nativeTailFrames", "nativeFirTaps")) assertTrue("NativeEqBridge.$sym", text(a + "NativeEqBridge.kt").contains("external fun $sym("))
        for (sym in listOf("nativePrepareKernel", "nativeFreeKernel", "nativeCommitKernel")) assertTrue("the kernel externals are retired: NativeConvolverBridge.$sym", !text(a + "NativeConvolverBridge.kt").contains("external fun $sym("))
        assertTrue("the engine room flip warms through nativeWarmFromHistory", text(a + "NativeConvolverBridge.kt").contains("external fun nativeWarmFromHistory("))
    }
}
