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
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Single Lifecycle — Leg B pins (campaign doc B4 (a)–(g)) and the nuclear
 * fold's pins (n)–(s): start ownership, the resampler closeable, guard pairing.
 *
 * ## What this closes
 *
 * The Quiet Supersede coda fenced every shared write behind twelve guard consults
 * spread across four arms. This rite retires the fence: four PURE builders return a
 * `SessionBuild` and perform no shared write; ONE installer (`installBuild`) publishes
 * a build under `installLock` in three locked sections; every coordinator terminal a
 * launch produces passes ONE gate (`publishTerminal`); the prewarm slot is an atomic
 * one-owner claim. These pins hold that shape against drift.
 *
 * ## Testing strategy (source inspection)
 *
 * [SessionCreationDispatcher] cannot be constructed conventionally in JVM unit tests
 * (Android USB/Context collaborators). Consistent with the project's established
 * pattern the production source is parsed as text and structural invariants are
 * asserted. Tokens, not line numbers, are the contract: every anchor below is located
 * by literal substring, never by line offset (WL-PIN-1).
 *
 * ## Identity-first location (Reliquary idiom, inherited from the retired
 * `FencedAdoptionSourceGrepTest`'s fixup F-6)
 *
 * Every consult site is identified by its own unique `Log.i` signature (count == 1 in
 * the comment-stripped source), the nearest consult BEFORE that signature is taken as
 * the site's identity consult, and that identity consult must be the SAME consult the
 * site's declared placement anchor resolves to. A bodiless or foreign-bodied decoy
 * consult planted elsewhere in the file can never be adopted as a deleted site's
 * replacement: the deleted site's signature is gone (count 0, not 1), so the locator
 * fails BY NAME before any set comparison runs.
 *
 * ## The consult census: EIGHT named sites, plus the foreign-prewarm rule's one read
 *
 * The campaign doc's B4 (a) names "exactly SEVEN" consults; its own A4 item (4) and
 * B2 sketch (`cancelledOrNothing`) add the dispatch-site consult that reports
 * CANCELLED when a builder returned nothing under a cancelled guard. Built as the doc's
 * A4/B2 specify, the named census is EIGHT: P1/P2/P3 (float builder), P4 (integer HTTP
 * helper, nested nullable shape), the dispatch site, and installer sections 1/3/5.
 * The discrepancy is inscribed here and in the seal record.
 *
 * Beside the eight, the dispatcher's one foreign-prewarm rule reads the launch's guard
 * once (the `launchCancelled` lambda that `withoutForeignPrewarm` hands the rule). The
 * Magos Juris ruled that read lawful and OUTSIDE the builder-fence census, because it
 * guards a pre-dispatch cold build and is no builder fence (Seal fixup-3 I3). The
 * census test therefore pins the eight named sites and, apart from them and by offset,
 * that one read: nine occurrences in the file, eight of them named sites.
 *
 * ## Pin inventory
 *
 * (a) Eight named consults, identity-located, three locked; the foreign-prewarm
 *     rule's one read pinned apart from them.
 * (b) Token scope: shared writes live in the installer only.
 * (c) Whole-tree consult census.
 * (d) `publishTerminal` is the only `SessionTerminated` publisher.
 * (e) The integer dispatch is a `when`, never an elvis.
 * (f) Cancel and the latch under the lock.
 * (g) The prewarm slot.
 * (h) The three pre-launch rejection sites release what they claim.
 * (i) The `Superseded` branch of the integer dispatch never falls through to
 *     `buildFloat` (fixup pass 2, closes Scrutator M6).
 * (j) [PlaybackEngine] wires the terminal gate to the dispatcher; no null stub
 *     survives in the tree (fixup pass 2, closes Scrutator M11).
 * (k) [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]'s
 *     `claimPrewarmPayload` is the sole destructive one-owner claim (fixup pass 2,
 *     closes Scrutator M13).
 * (l) Installer section 2's orchestrator-stop guard sits unlocked inside
 *     `installBuild` (fixup pass 2, closes Scrutator M12, digest D12).
 * (m) The launch-decision tripwire consults the prior launch's terminal flag
 *     under the lock (fixup pass 2, closes Scrutator M14).
 *
 * Nuclear fold (N1–N3; several of these pins read [SessionLifecycleManager]'s
 * source):
 * (n) `executeStopSession`'s no-owner branch is keyed by the start-ownership claim —
 *     never by `trialJob` or `cleanupOwnerClaimed` (W1/W2).
 * (n2) `executeInvalidateSession`'s no-owner branch is keyed by the start-ownership
 *     claim ALONE — never by `trialJob` or `cleanupOwnerClaimed` (nuclear fold
 *     N1-fixup F1, retiring the CAS fallback that raced a live start, W5).
 * (o) `executeStartSession` claims START_PATH before any reset and before the gate
 *     capture; the refusal arm returns without writing a field (nuclear fold
 *     N1-fixup F3); and the ONE try enclosing the whole claimed-start body cleans
 *     the adoption it claimed — under the CAS, emitting an ERROR terminal first —
 *     and KEEPS the claim on the throw path (nuclear fold N1-fixup F2/PF2).
 * (p) Installer section 5 reads the owner ONCE under the lock; the drop arm is
 *     decided by the owner alone and publishes CANCELLED through the gate (W3); the
 *     started-then-stopped arm leaves the session to the pacing loop (no abort, no
 *     close, no release, no terminal).
 * (q) `buildFloat` registers its resampler as the build's private closeable (N2).
 * (r) `cancelSessionCreationJob` cancels the running job's guard too (N3.1).
 * (s) The BASELINE_LOCKED re-entry consults the launch guard, clears the per-track
 *     override spec, and reports CANCELLED outside the lock (N3.2, nuclear fold
 *     N1-fixup F4).
 * (t) Whole-SLM census: `cleanupOwnerClaimed.compareAndSet(false, true)` occurs
 *     exactly TWICE (the pacing loop's finally, the start path's own catch) and
 *     `cleanupOwnerClaimed` never appears inside `executeInvalidateSession` or
 *     `executeStopSession` (nuclear fold N1-fixup F1/F2).
 * (u) [PlaybackEngine] binds both `setActiveSession` writers to
 *     `publishOrClearActiveSession`, and that helper's sole non-null branch is the
 *     one route to [SessionLifecycleManager]'s start-ownership reset (fixup pass 3,
 *     closes Scrutator M16).
 *
 * Census: 27 tests (17 + the seven above; (p) is two tests; nuclear fold N1-fixup
 * adds (n2) and (t); fixup pass 3 adds (u)).
 */
class SingleLifecycleSourceGrepTest {

    // ─── Source reader ────────────────────────────────────────────────────

    private val scdSource: String by lazy {
        val paths = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt",
            "src/main/java/com/voxmachinaaudio/player/engine/session/SessionCreationDispatcher.kt",
        )
        paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("SessionCreationDispatcher.kt not found — check working directory is project/module root.")
    }

    private val slmSource: String by lazy {
        val paths = listOf(
            "app/src/main/java/com/voxmachinaaudio/player/engine/session/SessionLifecycleManager.kt",
            "src/main/java/com/voxmachinaaudio/player/engine/session/SessionLifecycleManager.kt",
        )
        paths.asSequence()
            .map { java.io.File(it) }
            .firstOrNull { it.exists() }
            ?.readText()
            ?.replace("\r\n", "\n")
            ?: error("SessionLifecycleManager.kt not found — check working directory is project/module root.")
    }

    // ─── Markers ──────────────────────────────────────────────────────────

    private val ctxConsult = "ctx.openGuard.isCancelled"
    private val nestedConsult = "openGuard?.isCancelled == true"
    private val launchConsult = "launch.guard.isCancelled"
    private val syncMarker = "synchronized(installLock)"

    private val installMarker = "private fun installBuild("
    private val runLaunchMarker = "private fun runLaunch("
    private val executeMarker = "fun executeCreateSession("
    /** The body of the public entry (Rite of the Held Start): the entry is a try/catch wrapper around it. */
    private val sessionBodyMarker = "private fun createSessionBody("
    private val cancelJobMarker = "fun cancelSessionCreationJob()"
    private val publishMarker = "private fun publishTerminal("
    private val dropMarker = "private fun dropSupersededBuild("
    private val adoptMarker = "private fun adoptSession("
    private val builderMarkers = listOf(
        "private fun buildDop(",
        "private fun buildNative(",
        "private fun buildInteger(",
        "private fun buildFloat(",
        "private fun tryBuildIntegerSession(",
        "private fun tryBuildIntegerSessionFromPrewarm(",
    )

    /** One named consult site: its unique signature, the consult shape it uses, the
     *  function it lives in, its placement anchor (null = the signature is its own
     *  anchor), and whether it is one of the installer's LOCKED consults. */
    private data class Site(
        val label: String,
        val signature: String,
        val consultMarker: String,
        val functionMarker: String,
        val anchor: String?,
        val locked: Boolean,
    )

    private val sites = listOf(
        Site("P1 float no-prepared-source",
            "Session build: no prepared source after supersede — quiet abort",
            "ctx.openGuard.isCancelled", "private fun buildFloat(",
            "publishTerminal(ctx.launch, SessionOutcome.ERROR, \"No prepared source\")", locked = false),
        Site("P2 float DSD cold-start post-open",
            "DSD cold-start: open superseded by a newer session request — quiet abort",
            "ctx.openGuard.isCancelled", "private fun buildFloat(",
            "val networkStream = when (networkOpenOutcome)", locked = false),
        Site("P3 float DSD cold-start positioning",
            "DSD cold-start: positioning aborted by supersede — quiet abort",
            "ctx.openGuard.isCancelled", "private fun buildFloat(",
            "DSD HTTP stream positioning failed", locked = false),
        Site("P4 integer HTTP post-open (nested nullable shape)",
            "Session build superseded — dropping quietly (P4 integer HTTP)",
            "openGuard?.isCancelled == true", "private fun tryBuildIntegerSession(",
            "val integerMeta = if (builtDecoderPath", locked = false),
        Site("dispatch site (A4 item 4)",
            "Session build superseded — no build to install, reporting CANCELLED",
            "ctx.openGuard.isCancelled", "private fun cancelledOrNothing(",
            null, locked = false),
        Site("installer section 1",
            "Session build superseded — dropping quietly (installer section 1)",
            "ctx.openGuard.isCancelled", "private fun installBuild(",
            "if (ctx.prewarmPayload !== build.adoptedPayload)", locked = true),
        Site("installer section 3",
            "Session build superseded — dropping quietly (installer section 3)",
            "ctx.openGuard.isCancelled", "private fun installBuild(",
            "activeEqProcessor?.destroy()", locked = true),
        Site("installer section 5",
            "Session build published but never started — SessionCreated dropped by the FSM, or stopped before its start; reporting CANCELLED (installer section 5)",
            "ctx.openGuard.isCancelled", "private fun installBuild(",
            "build.manualResamplerConfig?.let", locked = true),
    )

    // ─── (a) Eight consults, identity-located, three locked ──────────────

    /**
     * TA1 (what tested): Each of the eight named sites resolves, by its unique `Log.i`
     *   signature, to an identity consult that (i) lies inside its declared function,
     *   (ii) is the nearest consult before the site's placement anchor, (iii) for an
     *   unlocked site sits at the head of the brace-balanced `if` block that contains
     *   the signature, and (iv) for a locked site sits inside a brace-balanced
     *   `synchronized(installLock)` block while the signature — the drop that follows
     *   — sits OUTSIDE every such block (decide under the lock, leave, drop, publish).
     *
     * TA2 (user-observable): A consult moved outside its lock, or a drop moved inside
     *   one (a 500 ms `stopAndJoin` under `installLock` would stall a successor's
     *   launch decision), fails the build by site name.
     *
     * TA3 (semantics): Campaign doc B3/B4 (a); INV-2 (nothing long-running under the
     *   lock), INV-9 (cancel excludes publish).
     */
    @Test
    fun `each named consult is identity-located by signature and anchored in place`() {
        val stripped = stripCommentLines(scdSource)
        val syncBlocks = syncBlockRanges(scdSource)
        for (site in sites) {
            val sigCount = stripped.split(site.signature).size - 1
            assertEquals("${site.label}: signature must appear exactly once", 1, sigCount)
            val sigIdx = scdSource.indexOf(site.signature)
            val fnStart = scdSource.indexOf(site.functionMarker)
            assertTrue("${site.label}: function marker not found", fnStart >= 0)
            val fnEnd = closingBraceOf(scdSource, fnStart)
            assertTrue("${site.label}: signature must lie inside ${site.functionMarker}", sigIdx in fnStart..fnEnd)

            val identityIdx = nearestConsultBefore(scdSource, sigIdx, site.consultMarker)
            assertTrue("${site.label}: identity consult must precede the signature inside its function",
                identityIdx in fnStart until sigIdx)

            if (site.anchor != null) {
                val anchorIdx = scdSource.indexOf(site.anchor, fnStart)
                assertTrue("${site.label}: anchor not found after function start", anchorIdx in fnStart..fnEnd)
                val placementIdx = nearestConsultBefore(scdSource, anchorIdx, site.consultMarker)
                assertEquals(
                    "${site.label}: the signature-located consult must be the SAME consult its " +
                        "placement anchor resolves to — a mismatch means signature and placement drifted apart",
                    identityIdx, placementIdx,
                )
            }

            if (!site.locked) {
                val ifIdx = scdSource.lastIndexOf("if (", identityIdx)
                assertTrue("${site.label}: the consult must be the condition of an if", ifIdx in (identityIdx - 6)..identityIdx)
                val block = ifBlock(scdSource, ifIdx)
                assertTrue("${site.label}: signature must sit inside its own consult's brace-balanced if block",
                    block.contains(site.signature))
                assertFalse("${site.label}: an unlocked consult never sits under installLock",
                    syncBlocks.any { identityIdx in it })
            } else {
                assertTrue("${site.label}: a locked consult must sit inside a synchronized(installLock) block",
                    syncBlocks.any { identityIdx in it })
                assertFalse("${site.label}: the drop (signature) must sit OUTSIDE every synchronized(installLock) block",
                    syncBlocks.any { sigIdx in it })
            }
        }
    }

    /**
     * TA1 (what tested): Every non-comment occurrence of the two consult shapes in the
     *   file is one of the eight named sites or the ONE foreign-prewarm rule's guard
     *   read — the set of identity offsets plus that read's offset equals the set of
     *   all occurrences (7 × `ctx.openGuard.isCancelled` at the named sites + 1 × the
     *   rule's `launchCancelled` lambda in `withoutForeignPrewarm` + 1 × the nested
     *   nullable shape), all distinct; the rule's read occurs exactly once and inside
     *   `withoutForeignPrewarm`.
     *
     * TA2 (user-observable): An unnamed further consult (a fence creeping back into a
     *   builder) or a lost eighth fails by offset with a 60-char excerpt; a track
     *   superseded while the foreign-prewarm rule runs is not rebuilt through the
     *   successor's orchestrator by that rule, and this census keeps the one read that
     *   decision rests on from being lost or duplicated unseen.
     *
     * TA3 (semantics): Campaign doc B4 (a) — the named census is EIGHT, see the class
     *   KDoc; the foreign-prewarm rule's read is a further occurrence beside the eight,
     *   ruled lawful and outside the builder-fence census by the Magos Juris (Seal
     *   fixup-3 I3). It preserves F-SL-2 and the Single Lifecycle one-owner claim
     *   (`Doctrine/architecture.md`, the prewarm slot's ONE owner; INV-10): a superseded
     *   launch releases its claimed payload and the rule runs no cold build of its own
     *   on an orchestrator the successor may already own.
     */
    @Test
    fun `every consult occurrence in the file is one of the eight named sites`() {
        val ctxAll = allNonCommentOccurrences(scdSource, ctxConsult)
        val nestedAll = allNonCommentOccurrences(scdSource, nestedConsult)
        assertEquals(
            "expected exactly 8 ctx-shaped consults (P1/P2/P3, dispatch site, installer 1/3/5, and the foreign-prewarm rule's read)",
            8,
            ctxAll.size,
        )
        assertEquals("expected exactly 1 nested nullable consult (P4)", 1, nestedAll.size)

        val named = sites.map { site ->
            nearestConsultBefore(scdSource, scdSource.indexOf(site.signature), site.consultMarker)
        }.toSet()
        assertEquals("the eight named locators must resolve to eight DISTINCT offsets", 8, named.size)
        val ruleBody = functionBody("private fun withoutForeignPrewarm(")
        val ruleReads = allNonCommentOccurrences(ruleBody, ctxConsult)
        assertEquals("the foreign-prewarm rule reads the launch's guard exactly once", 1, ruleReads.size)
        val ruleStart = scdSource.indexOf(ruleBody)
        assertTrue("withoutForeignPrewarm's body must be located in the file", ruleStart >= 0)
        val ruleRead = ruleStart + ruleReads.single()
        assertTrue("the rule's read is the lambda handed to the rule", scdSource.startsWith("launchCancelled = { $ctxConsult }", ruleRead - "launchCancelled = { ".length))
        val all = (ctxAll + nestedAll).toSet()
        val unnamed = all - named - ruleRead
        assertTrue(
            "unnamed consult occurrence(s) at " + unnamed.joinToString { off ->
                "$off: '" + scdSource.substring(off, minOf(off + 60, scdSource.length)).replace("\n", "\\n") + "'"
            }, unnamed.isEmpty(),
        )
        assertEquals(named + ruleRead, all)
    }

    /**
     * TA1 (what tested): The launch-guard shape `launch.guard.isCancelled` appears
     *   exactly four times: in `failLaunch` (the fault classifier), inside the launch
     *   decision's `synchronized(installLock)` block, at the BASELINE_LOCKED
     *   re-entry consult (nuclear fold N3.2, pinned in detail by (s)) inside
     *   `createSessionBody`'s pre-launch section, and in the entry catch of
     *   `executeCreateSession`, the try/catch wrapper around `createSessionBody` (Rite of the
     *   Held Start §3.1, which lifted the Three Cures' L2 catch out of `deferForTemperedRead`:
     *   witnessed behaviourally by `HeldStartEntryCatchTest` and `TemperedDeferredReentryFaultTest`).
     *   `deferForTemperedRead` holds none.
     *
     * TA2 (user-observable): A fifth launch-guard consult is a fence returning by a
     *   different name; a lost one means a fault or a cancelled launch goes unclassified.
     *
     * TA3 (semantics): Campaign doc A2 (launch decision) and A4 item 3 (`failLaunch`);
     *   nuclear fold N3.2; `campaign_rite_of_the_held_start.md` §3.1-3.2.
     */
    @Test
    fun `the launch-guard shape appears only in failLaunch, the launch decision, the re-entry consult and the entry catch`() {
        val all = allNonCommentOccurrences(scdSource, launchConsult)
        assertEquals("expected exactly 4 launch-guard consults", 4, all.size)
        val failBody = functionBody("private fun failLaunch(")
        assertTrue("failLaunch must classify by the launch guard", failBody.contains(launchConsult))
        val latch = latchBlock()
        assertTrue("the launch decision must consult the launch guard under installLock", latch.contains(launchConsult))
        // The third consult's role (the BASELINE_LOCKED re-entry consult) is witnessed behaviourally by
        // WideRefusedRateProductionPathTest."a launch cancelled before the baseline re-entry ...": a text locator of the
        // re-entry call was a pin on its argument list and is retired. The census above holds the count.
        val bodyStart = scdSource.indexOf(sessionBodyMarker)
        val bodyEnd = closingBraceOf(scdSource, bodyStart)
        val latchStart = bodyStart + functionBody(sessionBodyMarker).indexOf("val launched = synchronized(installLock) {")
        val latchEnd = closingBraceOf(scdSource, latchStart)
        assertEquals("the third consult lies in createSessionBody, outside its launch decision", 1,
            all.count { it in bodyStart..bodyEnd && it !in latchStart..latchEnd })
        val executeStart = scdSource.indexOf(executeMarker)
        val executeEnd = closingBraceOf(scdSource, executeStart)
        val catchStart = scdSource.indexOf("} catch (e: Exception) {", executeStart)
        assertTrue("the entry's catch lies in executeCreateSession", catchStart in executeStart..executeEnd)
        assertEquals("the fourth consult lies in the entry catch", 1, all.count { it in catchStart..executeEnd })
        assertEquals("the entry wrapper holds no other consult", 1, all.count { it in executeStart..executeEnd })
        val deferStart = scdSource.indexOf("private fun deferForTemperedRead(")
        val deferEnd = closingBraceOf(scdSource, deferStart)
        assertEquals("deferForTemperedRead holds no consult (its L2 catch was lifted to the entry)", 0, all.count { it in deferStart..deferEnd })
    }

    /**
     * TA1 (what tested): `synchronized(installLock)` occurs exactly six times in the
     *   file — `cancelSessionCreationJob`, the entry of `createSessionBody` (the body of
     *   `executeCreateSession`, whose wrapper holds none), its launch decision, and the
     *   installer's three sections — and `installLock` is
     *   declared as a private `Any()`.
     *
     * TA3 (semantics): Campaign doc A1 — one lock; cancel excludes publish.
     */
    @Test
    fun `installLock has exactly six locked sections, three of them in the installer`() {
        assertTrue(scdSource.contains("private val installLock = Any()"))
        val all = allNonCommentOccurrences(scdSource, syncMarker)
        assertEquals("expected exactly six synchronized(installLock) sections", 6, all.size)
        val installBody = functionBody(installMarker)
        assertEquals("the installer holds exactly three locked sections", 3, installBody.split(syncMarker).size - 1)
        assertTrue(functionBody(cancelJobMarker).contains(syncMarker))
        // Rite of the Held Start: executeCreateSession is the entry catch around createSessionBody, which holds both.
        assertEquals("the entry wrapper itself holds no locked section", 0,
            functionBody(executeMarker).split(syncMarker).size - 1)
        val sessionBody = functionBody(sessionBodyMarker)
        assertEquals("createSessionBody holds the entry section and the launch decision", 2,
            sessionBody.split(syncMarker).size - 1)
    }

    // ─── (b) Token scope: shared writes live in the installer only ────────

    private val sharedWriteTokens = listOf(
        "setActiveSwappableSource(",
        "setActiveSwappableByteSource(",
        "setActiveSwappableDsdByteSource(",
        "setActiveDsdPipeline(",
        "setActiveByteSessionPipeline(",
        "setActiveSessionPipeline(",
        "sessionResampler =",
        "setQueueIntegerBypassActive(",
        "setPendingDsdPcmPipeline(",
        "activeEqProcessor?.destroy()",
        "activeConvolverProcessor?.destroy()",
        "activeCrossfeedProcessor?.destroy()",
        "activeAuditoryCompProcessor?.destroy()",
        "adoptSession(",
        "onSessionMetaReady(",
        "onSessionSongIdReady(",
        "dispatchCoordinatorEvent(CoordinatorEvent.SessionCreated",
    )

    /**
     * TA1 (what tested): Every non-comment occurrence of every shared-write token in
     *   the file lies inside `installBuild`'s brace-balanced body (a token immediately
     *   preceded by `fun ` is a declaration, not a write). `activeDspProcessingRateHz =`
     *   is pinned separately: its writes are the installer's publish, the property's
     *   own accessor, and the outer catch's teardown quintet (campaign doc A4 item 6
     *   preserves that quintet), and nothing else.
     *
     * TA2 (user-observable): A shared write creeping back into a builder — the coda's
     *   Scrutator escape class (its §13 F-4 (f)) — fails by token and offset.
     *
     * TA3 (semantics): Campaign doc B2 (pure builders), INV-1 (the installer is the
     *   only publisher).
     */
    @Test
    fun `every shared-write token occurs only inside installBuild`() {
        val installStart = scdSource.indexOf(installMarker)
        val installEnd = closingBraceOf(scdSource, installStart)
        for (token in sharedWriteTokens) {
            val outside = allNonCommentOccurrences(scdSource, token)
                .filter { it !in installStart..installEnd }
                .filterNot { scdSource.substring(maxOf(0, it - 4), it) == "fun " }
            assertTrue(
                "token '$token' occurs outside installBuild at " + outside.joinToString { off ->
                    "$off: '" + scdSource.substring(maxOf(0, off - 30), minOf(off + 40, scdSource.length)).replace("\n", "\\n") + "'"
                }, outside.isEmpty(),
            )
            assertTrue("token '$token' must occur inside installBuild",
                allNonCommentOccurrences(scdSource, token).any { it in installStart..installEnd })
        }

        // activeDspProcessingRateHz: installer publish + property accessor + teardown quintet.
        val rateToken = "activeDspProcessingRateHz ="
        val accessor = scdSource.indexOf("set(value) { dspChainManager.activeDspProcessingRateHz = value }")
        assertTrue("the property accessor must exist", accessor >= 0)
        val catchStart = outerCatchStart()
        val catchEnd = closingBraceOf(scdSource, catchStart)
        val rateOutside = allNonCommentOccurrences(scdSource, rateToken).filterNot {
            it in installStart..installEnd || it in accessor..(accessor + 80) || it in catchStart..catchEnd
        }
        assertTrue("activeDspProcessingRateHz written outside installer/accessor/teardown at $rateOutside", rateOutside.isEmpty())
        assertTrue("the installer must publish the build's DSP rate",
            scdSource.substring(installStart, installEnd).contains("build.domain.dspProcessingRateHz?.let { activeDspProcessingRateHz = it }"))
    }

    /**
     * TA1 (what tested): The bodies `installBuild` reaches for a shared write —
     *   `dropSupersededBuild`, `adoptSession`, and each of the six builder functions
     *   (each `abort` closure is defined inside its builder's body) — contain none of
     *   the shared-write tokens; `adoptSession` no longer dispatches `SessionCreated`.
     *
     * TA3 (semantics): Campaign doc B4 (b) callee scope; B3 section 4 (the cascade is
     *   the installer's own, outside the lock).
     */
    @Test
    fun `installBuild callees and the six builders perform no shared write`() {
        val bodies = (builderMarkers + dropMarker + adoptMarker).associateWith { functionBody(it) }
        for ((marker, body) in bodies) {
            // Scan the body proper (after the declaration's own `(`-bearing signature).
            val stripped = stripCommentLines(body.substring(body.indexOf('{')))
            for (token in sharedWriteTokens + "activeDspProcessingRateHz =" + "claimPrewarmPayload(" + "activePrewarmedPayload") {
                assertFalse("$marker must not contain shared-write token '$token'", stripped.contains(token))
            }
        }
        assertFalse("dropSupersededBuild operates on locals only", stripCommentLines(bodies[dropMarker]!!).contains("dspChainManager"))
        assertFalse("adoptSession no longer dispatches SessionCreated",
            stripCommentLines(bodies[adoptMarker]!!).contains("SessionCreated"))
        assertTrue("the installer dispatches SessionCreated exactly once",
            stripCommentLines(functionBody(installMarker)).split("dispatchCoordinatorEvent(CoordinatorEvent.SessionCreated").size - 1 == 1)
    }

    // ─── (c) Whole-tree consult census ────────────────────────────────────

    /**
     * TA1 (what tested): Across every `.kt` file under `app/src/main/java`, the
     *   ctx-shaped consult appears exactly 8 times (all in SessionCreationDispatcher: the
     *   seven named sites and the foreign-prewarm rule's read)
     *   and the nested nullable shape exactly 2 times: SessionCreationDispatcher's P4
     *   and the DECLARED NON-MEMBER in
     *   [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]'s
     *   `recordDsdParseFailure` (Rite of the Quiet Supersede G7; WL-PIN-1 clause (b)
     *   citation carried over from the retired Fenced Adoption census).
     *
     * TA2 (user-observable): A third file gaining an un-inventoried consult fails the
     *   build by file name, closing the fixed-file-list blind spot.
     *
     * TA3 (semantics): Campaign doc B4 (c); WL-PIN-1 (c).
     */
    @Test
    fun `whole-tree census - consult shapes appear only at the inventoried sites`() {
        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val ctxByFile = mutableMapOf<String, Int>()
        val nestedByFile = mutableMapOf<String, Int>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = stripCommentLines(file.readText().replace("\r\n", "\n"))
            val c = text.split(ctxConsult).size - 1
            val n = text.split(nestedConsult).size - 1
            if (c > 0) ctxByFile[file.name] = c
            if (n > 0) nestedByFile[file.name] = n
        }
        assertEquals("ctx-shaped consults live only in SessionCreationDispatcher.kt: $ctxByFile",
            mapOf("SessionCreationDispatcher.kt" to 8), ctxByFile)
        assertEquals("nested nullable consults: P4 + QueueEventBridge.recordDsdParseFailure (declared non-member): $nestedByFile",
            mapOf("SessionCreationDispatcher.kt" to 1, "QueueEventBridge.kt" to 1), nestedByFile)

        val qebFile = findSourceFile("engine/queue/QueueEventBridge.kt")
            ?: throw IllegalStateException("QueueEventBridge.kt not found")
        val qebSource = qebFile.readText().replace("\r\n", "\n")
        val body = functionBodyIn(qebSource, "private fun recordDsdParseFailure(")
        assertTrue("QueueEventBridge's sole nested consult must live inside recordDsdParseFailure (WL-PIN-1 (b) citation)",
            body.contains(nestedConsult))
    }

    // ─── (d) publishTerminal is the only SessionTerminated publisher ──────

    /**
     * TA1 (what tested): `dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated`
     *   occurs exactly once in the file, inside `publishTerminal`'s body; no
     *   `publishTerminal(` call sits lexically inside any `synchronized(installLock)`
     *   block; the CE catch of `runLaunch` terminates through the gate; `publishTerminal`
     *   is CAS-gated and clears the launch's start mark.
     *
     * TA2 (user-observable): A bare terminal dispatch bypassing the gate could publish a
     *   second terminal for one launch (the FSM would leave STOPPING twice); a publish
     *   under the lock could run the held successor's whole pre-launch under it.
     *
     * TA3 (semantics): Campaign doc A4 (one gate per launch, INV-11); A1 (never publish
     *   under the lock).
     */
    @Test
    fun `publishTerminal is the only SessionTerminated publisher and never runs under installLock`() {
        val bare = allNonCommentOccurrences(scdSource, "dispatchCoordinatorEvent(CoordinatorEvent.SessionTerminated")
        assertEquals("exactly one raw SessionTerminated dispatch (inside publishTerminal)", 1, bare.size)
        val publishStart = scdSource.indexOf(publishMarker)
        val publishEnd = closingBraceOf(scdSource, publishStart)
        assertTrue("the raw dispatch must live inside publishTerminal", bare.single() in publishStart..publishEnd)
        val publishBody = scdSource.substring(publishStart, publishEnd + 1)
        assertTrue(publishBody.contains("launch.terminal.compareAndSet(false, true)"))
        assertTrue(publishBody.contains("diagnosticsPublisher.clearSessionStarting(launch.startMark)"))

        val syncBlocks = syncBlockRanges(scdSource)
        val calls = allNonCommentOccurrences(scdSource, "publishTerminal(")
            .filterNot { scdSource.substring(maxOf(0, it - 4), it) == "fun " }
        assertTrue("publishTerminal must be called somewhere", calls.isNotEmpty())
        val underLock = calls.filter { off -> syncBlocks.any { off in it } }
        assertTrue("publishTerminal called under installLock at $underLock", underLock.isEmpty())

        val runBody = functionBody(runLaunchMarker)
        val ceIdx = runBody.indexOf("if (e is CancellationException) {")
        assertTrue("the CE catch must exist", ceIdx >= 0)
        assertTrue("the CE catch terminates through the gate",
            ifBlock(runBody, ceIdx).contains("publishTerminal(launch, SessionOutcome.CANCELLED)"))
        val catchStart = outerCatchStart()
        val catchBody = scdSource.substring(catchStart, closingBraceOf(scdSource, catchStart) + 1)
        assertTrue("the outer catch classifies through failLaunch", catchBody.contains("failLaunch(launch, e)"))
    }

    // ─── (e) The integer dispatch is a when, never an elvis ───────────────

    /**
     * TA1 (what tested): `runLaunch` dispatches `buildInteger` through a `when` with
     *   all three `IntegerOutcome` branches and no `?:` between `buildInteger(` and
     *   `buildFloat(`.
     *
     * TA2 (user-observable): An elvis would let a SUPERSEDED integer build fall through
     *   to a float build — a second session for a launch the listener abandoned.
     *
     * TA3 (semantics): Campaign doc B2 (Logis [P0-3]), INV-6.
     */
    @Test
    fun `the integer outcome is dispatched by a when with all three branches`() {
        val body = stripCommentLines(functionBody(runLaunchMarker))
        assertTrue(body.contains("when (val outcome = buildInteger(ctx))"))
        assertTrue(body.contains("is IntegerOutcome.Built ->"))
        assertTrue(body.contains("IntegerOutcome.Superseded ->"))
        assertTrue(body.contains("IntegerOutcome.NotPossible ->"))
        val a = body.indexOf("buildInteger(")
        val b = body.indexOf("buildFloat(", a)
        assertTrue(a >= 0 && b > a)
        assertFalse("no elvis between buildInteger( and buildFloat(", body.substring(a, b).contains("?:"))
        assertTrue("the sealed outcome carries exactly the three variants",
            scdSource.contains("private sealed interface IntegerOutcome {") &&
                scdSource.contains("class Built(val build: SessionBuild) : IntegerOutcome") &&
                scdSource.contains("data object Superseded : IntegerOutcome") &&
                scdSource.contains("data object NotPossible : IntegerOutcome"))
    }

    // ─── (f) Cancel and the latch under the lock ──────────────────────────

    /**
     * TA1 (what tested): `cancelSessionCreationJob` cancels the job AND the current
     *   launch's guard inside `synchronized(installLock)`; the launch decision cancels
     *   the prior job and its guard, consults this launch's guard, and launches the
     *   coroutine — all inside one `synchronized(installLock)` block.
     *
     * TA3 (semantics): Campaign doc A1 (cancel excludes publish), A2 (launch decision).
     */
    @Test
    fun `cancelSessionCreationJob and the launch decision run under installLock`() {
        val cancelBody = functionBody(cancelJobMarker)
        val syncIdx = cancelBody.indexOf(syncMarker)
        assertTrue(syncIdx >= 0)
        val cancelBlock = ifBlock(cancelBody, syncIdx)
        assertTrue(cancelBlock.contains("sessionCreationJob?.cancel()"))
        assertTrue(cancelBlock.contains("currentLaunch?.guard?.cancel()"))
        assertTrue(cancelBlock.contains("sessionCreationJob = null"))

        val latch = latchBlock()
        assertTrue(latch.contains("priorCreationJob?.cancel()"))
        assertTrue(latch.contains("priorLaunch?.guard?.cancel()"))
        assertTrue(latch.contains("scope.launch("))
        assertTrue(latch.contains("sessionCreationJobLaunch = launch"))
    }

    // ─── (g) The prewarm slot ─────────────────────────────────────────────

    /**
     * TA1 (what tested): Across `app/src/main/java`, no bare assignment to
     *   `activePrewarmedPayload` remains (the slot is an `AtomicReference`, written only
     *   through `getAndSet`), `setActivePrewarmedPayload(` and
     *   `releaseNonAdoptedPayloads` are absent from the tree, and the dispatcher calls
     *   `claimPrewarmPayload(` exactly FIVE times total: the adopting claim inside
     *   `runLaunch`, one releasing claim at each of the three pre-launch rejection
     *   sites (Veritas fixup F1 — a rejected launch cannot count on a following
     *   StartTrack to swap the slot out), and one releasing claim in the skip branch of
     *   the entry catch of `executeCreateSession` (Rite of the Resumed Print, three cures,
     *   Juris P2-c, lifted out of `deferForTemperedRead` by the Rite of the Held Start §3),
     *   followed only by the pending DV snapshot's clear and the skip; behaviour in
     *   `TemperedDeferredReentryFaultTest` and `HeldStartEntryCatchTest`.
     *
     * TA2 (user-observable): A plain write to the slot could hand one payload to two
     *   owners — a double release of a native buffer. A missing releasing claim at a
     *   rejection site leaves a payload parked for a StartTrack that a halt or a
     *   non-repeating queue's last track never issues — a stuck native buffer.
     *
     * TA3 (semantics): Campaign doc B5, INV-10; Veritas fixup F1 (Juris P1 + P0x2);
     *   `campaign_rite_of_the_resumed_print_three_cures.md` "Veritas cure round".
     */
    @Test
    fun `the prewarm slot has one owner - no bare assignment, no retired release helper`() {
        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val bareAssign = Regex("""activePrewarmedPayload\s*=[^=]""")
        val offenders = mutableListOf<String>()
        var releaseHelper = 0
        var setter = 0
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val raw = file.readText().replace("\r\n", "\n")
            val text = stripCommentLines(raw)
            if (bareAssign.containsMatchIn(text)) offenders += file.name
            releaseHelper += raw.split("releaseNonAdoptedPayloads").size - 1
            setter += text.split("setActivePrewarmedPayload(").size - 1
        }
        assertTrue("bare activePrewarmedPayload assignment in $offenders", offenders.isEmpty())
        assertEquals("releaseNonAdoptedPayloads must be absent from the production tree", 0, releaseHelper)
        assertEquals("setActivePrewarmedPayload( must be absent from the production tree", 0, setter)

        val claims = allNonCommentOccurrences(scdSource, "claimPrewarmPayload()")
        assertEquals("the dispatcher claims the slot exactly five times " +
            "(the adopting claim + three releasing claims at the pre-launch rejection sites + the entry catch's skip)",
            5, claims.size)
        val releasingClaims = allNonCommentOccurrences(scdSource, "claimPrewarmPayload()?.release()")
        assertEquals("exactly four releasing claims — one per pre-launch rejection site, one in the entry catch's skip",
            4, releasingClaims.size)
        assertTrue("every releasing claim is one of the five claimPrewarmPayload() occurrences",
            releasingClaims.all { it in claims })
        // The fourth releasing claim is not a rejection site (no Log.w signature): it is pinned on its own site, the skip
        // branch of the entry catch of executeCreateSession (Rite of the Held Start), where only the pending DV snapshot's
        // clear stands between it and the skipTrackAfterColdBuildFailure.
        val deferStart = scdSource.indexOf("private fun deferForTemperedRead(")
        val deferEnd = closingBraceOf(scdSource, deferStart)
        assertTrue("deferForTemperedRead holds no releasing claim (its catch was lifted to the entry)",
            releasingClaims.none { it in deferStart..deferEnd })
        val entryStart = scdSource.indexOf(executeMarker)
        val entryEnd = closingBraceOf(scdSource, entryStart)
        val entryReleases = releasingClaims.filter { it in entryStart..entryEnd }
        assertEquals("one releasing claim lives in the entry wrapper", 1, entryReleases.size)
        val skipAt = scdSource.indexOf("skipTrackAfterColdBuildFailure(launch)", entryReleases.single())
        assertTrue("it precedes the entry catch's skip, inside the wrapper", skipAt in entryReleases.single()..entryEnd)
        assertEquals("between the release and the skip stands only the pending DV snapshot's clear",
            listOf("consumePendingDvSnapshot()"),
            scdSource.substring(entryReleases.single(), skipAt).lines().drop(1).map { it.trim() }.filter { it.isNotEmpty() })
        val adoptingClaims = claims - releasingClaims.toSet()
        assertEquals("exactly one occurrence of claimPrewarmPayload() is not a releasing claim " +
            "— the adopting claim", 1, adoptingClaims.size)
        val adoptingIdx = adoptingClaims.single()
        assertTrue("the adopting claim is assigned to claimedPayload",
            scdSource.substring(maxOf(0, adoptingIdx - 21), adoptingIdx) == "val claimedPayload = ")
        val runStart = scdSource.indexOf(runLaunchMarker)
        val runEnd = closingBraceOf(scdSource, runStart)
        assertTrue("the adopting claim lives inside runLaunch", adoptingIdx in runStart..runEnd)
        assertTrue("the claim is handed to the launch record",
            scdSource.contains("launch.claimedPayload.set(claimedPayload)"))
    }

    // ─── (h) The three pre-launch rejection sites release what they claim ─

    /** One pre-launch rejection site: its unique `Log.w` signature (identity-first,
     *  same idiom as [Site]), and whether the release call sits before or after it —
     *  the campaign shape puts the release wherever reads best against the site's
     *  surrounding code, never inside a lock, always before the site's own
     *  `publishTerminal(` call(s). */
    private data class RejectionSite(val label: String, val signature: String)

    private val rejectionSites = listOf(
        RejectionSite("Guardrail 1 early DSP override reject",
            "DSD DSP override: the PCM fallback is refused ("),
        RejectionSite("baseline re-classify Rejected",
            "Baseline re-classify rejected: "),
        RejectionSite("Guardrail 2 abort",
            "executeCreateSession: Guardrail 2 abort — rolling back activeSessionSpec/"),
    )

    /**
     * TA1 (what tested): Each of the three pre-launch rejection sites — identity-
     *   located by its unique `Log.w` signature, all three preceding the launch's
     *   adopting claim (`val claimedPayload = claimPrewarmPayload()`) in file order —
     *   contains exactly one `claimPrewarmPayload()?.release()` call between its
     *   signature and the nearest `publishTerminal(` that follows it, and that release
     *   call sits outside every `synchronized(installLock)` block.
     *
     * TA2 (user-observable): A rejection site that forgets to release its would-be
     *   claim parks the prewarm payload forever once the halt path or the last track
     *   of a non-repeating queue fires — no further StartTrack arrives to swap it out
     *   (a stuck native buffer, silent until the process is torn down).
     *
     * TA3 (semantics): Veritas fixup F1 (Juris P1 + P0x2, D5 reversed); campaign doc B5.
     *
     * TA4 (why source inspection, not a runtime test): [SessionCreationDispatcher]'s
     *   constructor takes 87 parameters (6 defaulted) and no test in the tree
     *   instantiates it. The three rejection branches above are therefore attested by
     *   identity-located `Log.w` signature plus release-before-`publishTerminal`
     *   position — the same strategy every other pin in this class applies, per the
     *   class KDoc's "Testing strategy (source inspection)" section. A runtime test of
     *   this invariant becomes lawful only once a dispatcher test fixture exists;
     *   that fixture is docketed, not owed by the Rite of the Single Lifecycle.
     */
    @Test
    fun `every pre-launch rejection site releases the payload it would have claimed`() {
        val stripped = stripCommentLines(scdSource)
        val syncBlocks = syncBlockRanges(scdSource)
        val claimIdx = scdSource.indexOf("val claimedPayload = claimPrewarmPayload()")
        assertTrue("the adopting claim must exist", claimIdx >= 0)
        val releaseToken = "claimPrewarmPayload()?.release()"
        for (site in rejectionSites) {
            val sigCount = stripped.split(site.signature).size - 1
            assertEquals("${site.label}: signature must appear exactly once", 1, sigCount)
            val sigIdx = scdSource.indexOf(site.signature)
            assertTrue("${site.label}: signature must precede the launch's adopting claim",
                sigIdx < claimIdx)

            val publishIdx = scdSource.indexOf("publishTerminal(", sigIdx)
            assertTrue("${site.label}: a publishTerminal( call must follow the signature", publishIdx > sigIdx)

            val releaseCount = allNonCommentOccurrences(scdSource, releaseToken)
                .count { it in sigIdx..publishIdx }
            assertEquals("${site.label}: exactly one releasing claim between signature and its publishTerminal(",
                1, releaseCount)
            val releaseIdx = allNonCommentOccurrences(scdSource, releaseToken).first { it in sigIdx..publishIdx }
            assertFalse("${site.label}: the releasing claim must sit outside every synchronized(installLock) block",
                syncBlocks.any { releaseIdx in it })
        }
    }

    // ─── (i) The Superseded branch never falls through to buildFloat ──────

    /**
     * Pin (i) — closes Scrutator mutation M6 (fall-through-alt, INV-6 behavioral).
     *
     * TA1 (what tested): The sealed dispatch's `IntegerOutcome.Superseded ->`
     *   branch — identity-located, count == 1 in the file — is exactly
     *   `IntegerOutcome.Superseded -> cancelledOrNothing(ctx)` on its own line, and
     *   the branch never mentions `buildFloat(`.
     *
     * TA2 (user-observable): A fall-through-alt mutation letting a SUPERSEDED
     *   integer build reach `buildFloat(` would open a second session build for a
     *   launch the listener already abandoned — the exact fault INV-6 forbids.
     *
     * TA3 (semantics): Campaign doc B2 (Logis [P0-3]), INV-6; Scrutator M6.
     */
    @Test
    fun `the Superseded branch of the integer outcome dispatch calls cancelledOrNothing and never falls through to buildFloat`() {
        val marker = "IntegerOutcome.Superseded ->"
        val stripped = stripCommentLines(scdSource)
        assertEquals("IntegerOutcome.Superseded -> must appear exactly once", 1, stripped.split(marker).size - 1)
        val idx = scdSource.indexOf(marker)
        assertTrue("IntegerOutcome.Superseded -> not found", idx >= 0)
        val lineEnd = scdSource.indexOf("\n", idx).let { if (it >= 0) it else scdSource.length }
        val branchLine = scdSource.substring(idx, lineEnd).trim()
        assertEquals("the Superseded branch body must be exactly cancelledOrNothing(ctx)",
            "IntegerOutcome.Superseded -> cancelledOrNothing(ctx)", branchLine)
        assertFalse("the Superseded branch must never fall through to buildFloat(",
            branchLine.contains("buildFloat("))
    }

    // ─── (j) PlaybackEngine wires the terminal gate; no stub survives ─────

    /**
     * Pin (j) — closes Scrutator mutation M11 (A4 item 7's terminal-gate wiring).
     *
     * TA1 (what tested): [PlaybackEngine] wires `currentLaunchTerminalGate` to
     *   `sessionCreationDispatcher.currentLaunchTerminalGate()` exactly once, and
     *   no `.kt` file under `app/src/main/java` carries the null stub
     *   `currentLaunchTerminalGate = { null }`.
     *
     * TA2 (user-observable): A reverted wire (the null stub) would let the pacing
     *   loop's terminal skip the one-terminal gate — the fault A4 item 7 exists to
     *   close.
     *
     * TA3 (semantics): Campaign doc A4 item 7; Scrutator M11. [PlaybackEngine] is
     *   not constructible in a JVM unit test (Android/USB collaborators), so its
     *   sole production wiring of the gate is pinned by source, following this
     *   class's established strategy.
     */
    @Test
    fun `PlaybackEngine wires the terminal gate to the dispatcher and no stub survives in the tree`() {
        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val peFile = findSourceFile("engine/PlaybackEngine.kt")
            ?: throw IllegalStateException("PlaybackEngine.kt not found")
        val peStripped = stripCommentLines(peFile.readText().replace("\r\n", "\n"))
        val wireToken = "currentLaunchTerminalGate = { sessionCreationDispatcher.currentLaunchTerminalGate() }"
        assertEquals("PlaybackEngine.kt must wire the terminal gate exactly once",
            1, peStripped.split(wireToken).size - 1)

        val stubToken = "currentLaunchTerminalGate = { null }"
        var stubCount = 0
        val stubOffenders = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val text = stripCommentLines(file.readText().replace("\r\n", "\n"))
            val c = text.split(stubToken).size - 1
            if (c > 0) { stubCount += c; stubOffenders += file.name }
        }
        assertEquals("no null-stub currentLaunchTerminalGate = { null } may survive under " +
            "app/src/main/java: $stubOffenders", 0, stubCount)
    }

    // ─── (k) claimPrewarmPayload is the sole destructive one-owner claim ──

    /**
     * Pin (k) — closes Scrutator mutation M13 (B5/INV-10, the prewarm slot's
     *   one-owner claim).
     *
     * TA1 (what tested): [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]'s
     *   `claimPrewarmPayload()` is declared exactly once, and its body transfers
     *   ownership via `activePrewarmedPayload.getAndSet(null)` — never a mere
     *   `.get()` read.
     *
     * TA2 (user-observable): A claim degraded to `.get()` would hand the same
     *   payload to two owners — a double release of a native buffer (B5, INV-10).
     *
     * TA3 (semantics): Campaign doc B5; INV-10; Scrutator M13.
     *   [com.voxmachinaaudio.player.engine.queue.QueueEventBridge] carries no
     *   test constructor; the destructive one-owner claim is pinned by source,
     *   following this class's established strategy.
     */
    @Test
    fun `claimPrewarmPayload is the sole destructive one-owner claim on the prewarm slot`() {
        val qebFile = findSourceFile("engine/queue/QueueEventBridge.kt")
            ?: throw IllegalStateException("QueueEventBridge.kt not found")
        val qebStripped = stripCommentLines(qebFile.readText().replace("\r\n", "\n"))
        val pattern = Regex(
            """fun\s+claimPrewarmPayload\(\)\s*:\s*SessionPayload\?\s*=\s*activePrewarmedPayload\.(\w+)\(([^)]*)\)""",
        )
        val matches = pattern.findAll(qebStripped).toList()
        assertEquals("claimPrewarmPayload must be declared exactly once", 1, matches.size)
        val match = matches.single()
        assertEquals("the claim must transfer ownership via getAndSet, never merely read via get()",
            "getAndSet", match.groupValues[1])
        assertEquals("the claim must clear the slot to null", "null", match.groupValues[2].trim())
    }

    // ─── (l) Installer section 2's orchestrator-stop guard is unlocked ────

    /**
     * Pin (l) — closes Scrutator mutation M12 (digest D12, installer section 2's
     *   lock scope).
     *
     * TA1 (what tested): The orchestrator prepared-pipeline stop guard —
     *   `if (ctx.prewarmPayload == null && !build.usesOrchestratorPipeline) {` —
     *   appears exactly once, lives inside `installBuild`'s brace-balanced body,
     *   and sits OUTSIDE every `synchronized(installLock)` block.
     *
     * TA2 (user-observable): `stopAndJoin` waits for the producer's full exit;
     *   running this guard under `installLock` would stall every successor
     *   launch decision for as long as that exit takes (INV-2).
     *
     * TA3 (semantics): Campaign doc INV-2 (nothing long-running under the lock);
     *   digest D12; Scrutator M12.
     */
    @Test
    fun `installer section 2's orchestrator stop guard is unlocked and lives inside installBuild`() {
        val guard = "if (ctx.prewarmPayload == null && !build.usesOrchestratorPipeline) {"
        val stripped = stripCommentLines(scdSource)
        assertEquals("the orchestrator stop guard must appear exactly once", 1, stripped.split(guard).size - 1)
        val guardIdx = scdSource.indexOf(guard)
        assertTrue("the orchestrator stop guard was not found", guardIdx >= 0)
        val installStart = scdSource.indexOf(installMarker)
        val installEnd = closingBraceOf(scdSource, installStart)
        assertTrue("the guard must live inside installBuild's brace-balanced body",
            guardIdx in installStart..installEnd)
        val syncBlocks = syncBlockRanges(scdSource)
        assertFalse(
            "the orchestrator stop guard must sit OUTSIDE every synchronized(installLock) block " +
                "— stopAndJoin can block for the producer's full exit and must never run under the lock",
            syncBlocks.any { guardIdx in it },
        )
    }

    // ─── (m) The launch-decision tripwire runs under installLock ──────────

    /**
     * Pin (m) — closes Scrutator mutation M14 (A1 tripwire polarity).
     *
     * TA1 (what tested): The launch decision's tripwire condition —
     *   `priorLaunch != null && !priorLaunch.terminal.get()` — appears exactly
     *   once and sits inside a `synchronized(installLock)` block.
     *
     * TA2 (user-observable): An inverted polarity (dropping the `!`, or the null
     *   check) would either warn on every lawful successor or never warn on a
     *   genuine violation of A4/A5 — the tripwire A1 exists to raise.
     *
     * TA3 (semantics): Campaign doc A1 (cancel excludes publish); A4/A5;
     *   Scrutator M14.
     */
    @Test
    fun `the launch-decision tripwire consults the prior launch's terminal flag under installLock`() {
        val tripwire = "priorLaunch != null && !priorLaunch.terminal.get()"
        val stripped = stripCommentLines(scdSource)
        assertEquals("the tripwire condition must appear exactly once", 1, stripped.split(tripwire).size - 1)
        val idx = scdSource.indexOf(tripwire)
        assertTrue("the tripwire condition was not found", idx >= 0)
        val syncBlocks = syncBlockRanges(scdSource)
        assertTrue(
            "the tripwire must sit inside a synchronized(installLock) block — a live " +
                "predecessor without a terminal is judged only while holding the lock that " +
                "serializes launches",
            syncBlocks.any { idx in it },
        )
    }

    // ─── (n) The stop's no-owner branch is keyed by the start owner ───────

    /**
     * Pin (n) — nuclear fold N1.4 (W1/W2).
     *
     * TA1 (what tested): In [SessionLifecycleManager], the comment-stripped text of
     *   `executeStopSession` from `activeSession?.stop()` to the function's closing
     *   brace contains `startOwner.compareAndSet(null, StartOwner.NO_OWNER_CLEANUP)`
     *   and mentions neither `trialJob` nor `cleanupOwnerClaimed`.
     *
     * TA2 (user-observable): Keyed by `trialJob`, a stop inside the start window read
     *   the PREVIOUS session's completed job as "no owner" and cleaned concurrently with
     *   the start (W1); keyed by the stale-true CAS, a stop before the start cleaned
     *   nothing and left a never-played track's pipelines and Pipeline Card published
     *   (W2).
     *
     * TA3 (semantics): Campaign doc A3 as amended by the nuclear fold N1.4; INV-3.
     */
    @Test
    fun `executeStopSession claims cleanup by the start owner and reads neither trialJob nor the cleanup CAS`() {
        val body = stripCommentLines(functionBodyIn(slmSource, "fun executeStopSession()"))
        val stopIdx = body.indexOf("activeSession?.stop()")
        assertTrue("activeSession?.stop() must be present in executeStopSession", stopIdx >= 0)
        val tail = body.substring(stopIdx)
        assertTrue("the no-owner branch must claim by the start owner",
            tail.contains("startOwner.compareAndSet(null, StartOwner.NO_OWNER_CLEANUP)"))
        assertFalse("the no-owner branch must not read trialJob", tail.contains("trialJob"))
        assertFalse("the no-owner branch must not touch cleanupOwnerClaimed", tail.contains("cleanupOwnerClaimed"))
        assertTrue("the claim admits cleanupSessionState(userInitiated = true)",
            tail.contains("cleanupSessionState(userInitiated = true)"))
    }

    // ─── (n2) The invalidate's no-owner branch is keyed by the start owner ─

    /**
     * Pin (n2) — nuclear fold N1-fixup F1 (sibling of (n) for
     * `executeInvalidateSession`; retires the CAS fallback that raced a live start, W5).
     *
     * TA1 (what tested): In [SessionLifecycleManager], the comment-stripped text of
     *   `executeInvalidateSession` from the LAST `publishWorkflowSnapshot()`
     *   occurrence in the function body to the closing brace contains
     *   `startOwner.compareAndSet(null, StartOwner.NO_OWNER_CLEANUP)` and
     *   `cleanupSessionState(userInitiated = false)`, and mentions neither `trialJob`
     *   nor `cleanupOwnerClaimed`. Note: `trialJob?.cancel()` sits ABOVE that anchor
     *   by design — it is part of the unconditional teardown every invalidate runs,
     *   not part of the no-owner admission decided after it; the anchor is chosen so
     *   the window under test starts AFTER that unconditional cancel.
     *
     * TA2 (user-observable): Keyed by the retired `trialJob`-null-or-completed CAS
     *   fallback, a detach landing inside `executeStartSession`'s window (owner
     *   already START_PATH; `trialJob` still the PRIOR session's stale-completed job;
     *   `cleanupOwnerClaimed` freshly reset to false by the live start) let the
     *   fallback CAS succeed on the invalidate thread CONCURRENTLY with the live
     *   start's own field writes (W5) — premature CANCELLED emission, teardown racing
     *   the start, and the loop's own finally later losing its CAS.
     *
     * TA3 (semantics): Nuclear fold N1-fixup F1 (mirrors executeStopSession's own
     *   no-owner branch, pin (n)); campaign doc INV-3 as amended.
     */
    @Test
    fun `executeInvalidateSession claims cleanup by the start owner alone and reads neither trialJob nor the cleanup CAS`() {
        val body = stripCommentLines(functionBodyIn(slmSource, "fun executeInvalidateSession()"))
        val anchorIdx = body.lastIndexOf("publishWorkflowSnapshot()")
        assertTrue("publishWorkflowSnapshot() must be present in executeInvalidateSession", anchorIdx >= 0)
        val tail = body.substring(anchorIdx)
        assertTrue("the no-owner branch must claim by the start owner",
            tail.contains("startOwner.compareAndSet(null, StartOwner.NO_OWNER_CLEANUP)"))
        assertFalse("the no-owner branch must not read trialJob (trialJob?.cancel() sits above this anchor, part of the unconditional teardown, not the admission decision)",
            tail.contains("trialJob"))
        assertFalse("the no-owner branch must not touch cleanupOwnerClaimed", tail.contains("cleanupOwnerClaimed"))
        assertTrue("the claim admits cleanupSessionState(userInitiated = false)",
            tail.contains("cleanupSessionState(userInitiated = false)"))
    }

    // ─── (o) The start claims first, and releases on the throw path ──────

    /**
     * Pin (o) — nuclear fold N1.3 (Logis preflight P1), retrued by nuclear fold
     *   N1-fixup F2/F3/PF2.
     *
     * TA1 (what tested): In `executeStartSession`, the owner claim
     *   `startOwner.compareAndSet(null, StartOwner.START_PATH)` precedes both
     *   `cleanupOwnerClaimed.set(false)` and
     *   `launchTerminalGate = currentLaunchTerminalGate()`; the refusal arm
     *   `StartOwner.NO_OWNER_CLEANUP ->` exists; the `StartOwner.START_PATH -> {`
     *   arm's brace-balanced block contains `return` (F3 — a second start on one
     *   adoption is refused, never re-armed); a `try {` precedes the cleanup CAS
     *   reset and precedes the catch it closes, and `trialJob = scope.launch(...)`
     *   lies inside that try, before the catch; and the `catch`, identity-located by
     *   its NEW signature "session start aborted — the start path cleans its own
     *   adoption", contains `dispatchTerminalEventOnce(SessionOutcome.ERROR)` BEFORE
     *   `cleanupOwnerClaimed.compareAndSet(false, true)` (PF2 — outside the gate,
     *   mirroring the finally's own ordering), contains
     *   `cleanupSessionState(userInitiated = false)` before `throw e`, and does NOT
     *   contain `startOwner.compareAndSet(StartOwner.START_PATH, null)` (F2 — the
     *   claim is KEPT, not released, on the throw path).
     *
     * TA2 (user-observable): A claim placed after the resets would let a lost claim
     *   leave the CAS reset and the gate captured for a session a stop is cleaning; a
     *   throw path that released the claim would let a concurrent stop/invalidate
     *   admit a domain this catch already cleaned — a double cleanup; a throw path
     *   that skipped the ERROR emission would leave the SanctumWriter with no row for
     *   an aborted start forever (post-F1 no later invalidate can admit a
     *   START_PATH-owned adoption to emit on its behalf); a fall-through on a second
     *   start would relaunch `trialJob` over a live pacing loop.
     *
     * TA3 (semantics): Nuclear fold N1.3 (claim → resets → gate capture); nuclear fold
     *   N1-fixup F2 (the start path cleans its own aborted start under the claim it
     *   keeps), F3 (the refusal arm), PF2 (the ERROR terminal, emitted outside the
     *   cleanupOwnerClaimed gate); campaign doc INV-3, INV-11.
     */
    @Test
    fun `executeStartSession claims the start before every reset, refuses a second start, and cleans its own aborted start under the claim it keeps`() {
        val body = stripCommentLines(functionBodyIn(slmSource, "fun executeStartSession(sessionDescription: String?)"))
        val claimIdx = body.indexOf("startOwner.compareAndSet(null, StartOwner.START_PATH)")
        val casIdx = body.indexOf("cleanupOwnerClaimed.set(false)")
        val gateIdx = body.indexOf("launchTerminalGate = currentLaunchTerminalGate()")
        assertTrue("the owner claim must exist", claimIdx >= 0)
        assertTrue("the cleanup CAS reset must exist", casIdx >= 0)
        assertTrue("the gate capture must exist", gateIdx >= 0)
        assertTrue("the claim must precede the cleanup CAS reset", claimIdx < casIdx)
        assertTrue("the claim must precede the gate capture", claimIdx < gateIdx)
        assertTrue("the refusal arm must exist", body.contains("StartOwner.NO_OWNER_CLEANUP ->"))

        // F3: the START_PATH arm refuses a second start on one adoption.
        val startPathArmIdx = body.indexOf("StartOwner.START_PATH -> {")
        assertTrue("the START_PATH arm must exist", startPathArmIdx >= 0)
        val startPathBlock = ifBlock(body, startPathArmIdx)
        assertTrue("the START_PATH arm must return, refusing a second start",
            startPathBlock.contains("return"))

        val catchSig = "session start aborted — the start path cleans its own adoption"
        val sigIdx = body.indexOf(catchSig)
        assertTrue("the start path's own catch must exist (F2)", sigIdx >= 0)
        val catchStart = body.lastIndexOf("catch (e: Exception) {", sigIdx)
        assertTrue("the signature must sit inside a catch", catchStart >= 0)

        // F2: the ONE try enclosing the claimed-start body opens before the cleanup
        // CAS reset and closes at the catch; the trialJob launch lies inside it. Found
        // by searching backward from the CAS reset (not from the catch): the launch
        // lambda's own inner `try { priorJob.join() }` sits BETWEEN the CAS reset and
        // the catch, closer to the catch than the outer try's own opening brace.
        val tryIdx = body.lastIndexOf("try {", casIdx)
        assertTrue("a try must precede the cleanup CAS reset", tryIdx in 0 until casIdx)
        assertTrue("that try closes at the catch (no other catch lies between)", tryIdx < catchStart)
        val launchIdx = body.indexOf("trialJob = scope.launch(Dispatchers.IO) {")
        assertTrue("the trialJob launch must exist", launchIdx >= 0)
        assertTrue("the trialJob launch lies inside that try, before the catch",
            launchIdx in tryIdx until catchStart)

        val catchBlock = ifBlock(body, catchStart)
        assertFalse("the throw path must NOT release the claim (F2 — the start path keeps it)",
            catchBlock.contains("startOwner.compareAndSet(StartOwner.START_PATH, null)"))
        assertTrue("the catch emits an ERROR Honest Vigil terminal (PF2)",
            catchBlock.contains("dispatchTerminalEventOnce(SessionOutcome.ERROR)"))
        assertTrue("the catch cleans the adoption under the CAS",
            catchBlock.contains("cleanupOwnerClaimed.compareAndSet(false, true)"))
        assertTrue("the catch cleans state before rethrowing",
            catchBlock.contains("cleanupSessionState(userInitiated = false)"))
        assertTrue("the ERROR emission precedes the CAS gate (PF2 — outside cleanupOwnerClaimed)",
            catchBlock.indexOf("dispatchTerminalEventOnce(SessionOutcome.ERROR)") <
                catchBlock.indexOf("cleanupOwnerClaimed.compareAndSet(false, true)"))
        assertTrue("cleanup precedes the rethrow",
            catchBlock.indexOf("cleanupSessionState(userInitiated = false)") < catchBlock.indexOf("throw e"))
    }

    // ─── (p) Installer section 5 decides by the owner ─────────────────────

    private val ownerRead = "val owner = sessionStartOwner()"
    private val dropDecision = "owner == null || owner == SessionLifecycleManager.StartOwner.NO_OWNER_CLEANUP -> SectionFiveDisposition.DROPPED"
    private val loopDecision = "ctx.openGuard.isCancelled -> SectionFiveDisposition.STARTED_THEN_STOPPED"
    private val dropSignature = "Session build published but never started — SessionCreated dropped by the FSM, or stopped before its start; reporting CANCELLED (installer section 5)"
    private val loopSignature = "Session build stopped after start — the pacing loop owns its terminal (installer section 5)"

    /**
     * Pin (p), first half — nuclear fold N1.8 arm (c) (W3).
     *
     * TA1 (what tested): `val owner = sessionStartOwner()` appears exactly once, inside
     *   `installBuild` and inside a brace-balanced `synchronized(installLock)` block;
     *   the drop decision (owner null or NO_OWNER_CLEANUP → DROPPED) appears exactly
     *   once, after the owner read, under the same lock, and no `isCancelled` occurs
     *   between the owner read and that decision nor on the decision's own line; the
     *   section-5 guard consult is read only AFTER the drop decision; the drop arm's
     *   body — identity-located by its unique `Log.i` signature, outside every lock —
     *   contains `publishTerminal(launch, SessionOutcome.CANCELLED)`, `build.abort()`
     *   and the private-closeable close, and no `isCancelled`.
     *
     * TA2 (user-observable): A guard-keyed drop publishes no terminal when the stop
     *   took `installLock` only after section 5 did: the FSM then holds STOPPING for
     *   good and every later tap is held — a silent lockup with no in-app recovery.
     *
     * TA3 (semantics): Nuclear fold N1.8 (c); campaign doc A6, INV-11.
     */
    @Test
    fun `installer section 5 reads the owner under the lock and drops by the owner alone, publishing through the gate`() {
        val stripped = stripCommentLines(scdSource)
        val syncBlocks = syncBlockRanges(scdSource)
        val installStart = scdSource.indexOf(installMarker)
        val installEnd = closingBraceOf(scdSource, installStart)

        assertEquals("the owner read must appear exactly once", 1, stripped.split(ownerRead).size - 1)
        val ownerIdx = scdSource.indexOf(ownerRead)
        assertTrue("the owner read must live inside installBuild", ownerIdx in installStart..installEnd)
        assertTrue("the owner read must sit inside a synchronized(installLock) block", syncBlocks.any { ownerIdx in it })

        assertEquals("the drop decision must appear exactly once", 1, stripped.split(dropDecision).size - 1)
        val decisionIdx = scdSource.indexOf(dropDecision)
        assertTrue("the drop decision follows the owner read", decisionIdx > ownerIdx)
        assertTrue("the drop decision sits under the same lock", syncBlocks.any { decisionIdx in it && ownerIdx in it })
        assertFalse("no guard consult between the owner read and the drop decision",
            scdSource.substring(ownerIdx, decisionIdx).contains("isCancelled"))
        val decisionLineEnd = scdSource.indexOf("\n", decisionIdx)
        assertFalse("the drop decision's line carries no guard consult",
            scdSource.substring(decisionIdx, decisionLineEnd).contains("isCancelled"))

        val seedsAnchor = scdSource.indexOf("build.manualResamplerConfig?.let")
        val sectionFiveConsult = nearestConsultBefore(scdSource, seedsAnchor, ctxConsult)
        assertTrue("the section-5 guard consult is read only after the drop decision", sectionFiveConsult > decisionIdx)

        assertEquals("the drop signature must appear exactly once", 1, stripped.split(dropSignature).size - 1)
        val sigIdx = scdSource.indexOf(dropSignature)
        assertTrue("the drop arm lives inside installBuild", sigIdx in installStart..installEnd)
        assertFalse("the drop arm acts outside every lock", syncBlocks.any { sigIdx in it })
        val dropBody = stripCommentLines(whenBranchBlock(scdSource, sigIdx))
        assertTrue("the drop arm publishes CANCELLED through the gate", dropBody.contains("publishTerminal(launch, SessionOutcome.CANCELLED)"))
        assertTrue("the drop arm aborts the build", dropBody.contains("build.abort()"))
        assertTrue("the drop arm closes the private closeables", dropBody.contains("build.privateCloseables"))
        assertTrue("the drop arm releases the adopted payload", dropBody.contains("build.adoptedPayload?.release()"))
        assertFalse("the drop arm is never guard-gated", dropBody.contains("isCancelled"))
    }

    /**
     * Pin (p), second half — nuclear fold N1.8 arm (b) (W1/W4).
     *
     * TA1 (what tested): The started-then-stopped decision
     *   (`ctx.openGuard.isCancelled -> STARTED_THEN_STOPPED`) appears exactly once; the
     *   arm's body — identity-located by its unique `Log.i` signature, outside every
     *   lock — stops the decimator and contains no `publishTerminal(`, no
     *   `build.abort()`, no `privateCloseables`, and no `adoptedPayload`.
     *
     * TA2 (user-observable): A drop run against a session the pacing loop owns is a
     *   double stop and a foreign-thread decoder close under a live loop (W1), and a
     *   second terminal for one launch contending at the gate (W4).
     *
     * TA3 (semantics): Nuclear fold N1.8 (b); campaign doc INV-11 (the finally is the
     *   post-start publisher).
     */
    @Test
    fun `installer section 5 leaves a started-then-stopped session to the pacing loop`() {
        val stripped = stripCommentLines(scdSource)
        val syncBlocks = syncBlockRanges(scdSource)
        assertEquals("the started-then-stopped decision must appear exactly once", 1, stripped.split(loopDecision).size - 1)
        assertTrue("the decision sits under the lock", syncBlocks.any { scdSource.indexOf(loopDecision) in it })

        assertEquals("the loop signature must appear exactly once", 1, stripped.split(loopSignature).size - 1)
        val sigIdx = scdSource.indexOf(loopSignature)
        assertFalse("the arm acts outside every lock", syncBlocks.any { sigIdx in it })
        val body = stripCommentLines(whenBranchBlock(scdSource, sigIdx))
        assertTrue("the arm stops the never-staged decimator", body.contains("build.decimatorPipeline?.stopAndJoin()"))
        assertFalse("the arm publishes no terminal", body.contains("publishTerminal("))
        assertFalse("the arm does not abort the build", body.contains("build.abort()"))
        assertFalse("the arm closes no private closeable", body.contains("privateCloseables"))
        assertFalse("the arm releases no payload", body.contains("adoptedPayload"))
    }

    // ─── (q) buildFloat registers its resampler as a private closeable ───

    /**
     * Pin (q) — nuclear fold N2 (cpp-pro P1).
     *
     * TA1 (what tested): `buildFloat`'s comment-stripped body contains
     *   `privateCloseables = listOf(AutoCloseable { hotResampler.close() })` exactly
     *   once and `privateCloseables = emptyList()` not at all.
     *
     * TA2 (user-observable): Every dropped float build (sections 1/3/5(c)) would
     *   otherwise leak the native resampler it eagerly created — a native-heap leak per
     *   abandoned tap.
     *
     * TA3 (semantics): Campaign doc B1 (`privateCloseables` = what the build privately
     *   opened), INV-5; nuclear fold N2.
     */
    @Test
    fun `buildFloat registers the hot resampler as the build's private closeable`() {
        val body = stripCommentLines(functionBody("private fun buildFloat("))
        assertEquals("the resampler must be registered exactly once", 1,
            body.split("privateCloseables = listOf(AutoCloseable { hotResampler.close() })").size - 1)
        assertEquals("no empty private-closeable list may remain in buildFloat", 0,
            body.split("privateCloseables = emptyList()").size - 1)
    }

    // ─── (r) cancelSessionCreationJob cancels the running job's guard too ─

    /**
     * Pin (r) — nuclear fold N3.1 (architect P1-1; hardening, not regression).
     *
     * TA1 (what tested): `cancelSessionCreationJob`'s locked block contains both
     *   `currentLaunch?.guard?.cancel()` and `sessionCreationJobLaunch?.guard?.cancel()`.
     *
     * TA2 (user-observable): Between a successor's entry and its launch decision the
     *   two fields name different launches; cancelling only the current one leaves the
     *   running job's network open to wait out its full timeout on a stop.
     *
     * TA3 (semantics): Campaign doc A1 (cancel excludes publish); nuclear fold N3.1.
     */
    @Test
    fun `cancelSessionCreationJob cancels both the current launch's guard and the running job's guard`() {
        val cancelBody = functionBody(cancelJobMarker)
        val block = stripCommentLines(ifBlock(cancelBody, cancelBody.indexOf(syncMarker)))
        assertTrue(block.contains("currentLaunch?.guard?.cancel()"))
        assertTrue(block.contains("sessionCreationJobLaunch?.guard?.cancel()"))
    }

    // ─── (s) The BASELINE_LOCKED re-entry consults the guard first ────────

    // Pin (s) (the BASELINE_LOCKED re-entry consults the launch guard, clears the override spec, and reports CANCELLED
    // outside the lock) is retired as a source-text pin and replaced by the behavioural witness
    // WideRefusedRateProductionPathTest."a launch cancelled before the baseline re-entry is not resurrected and reports
    // cancelled outside the lock" (Second Coda I6: no source-text pins; nuclear folds N3.2 and N1-fixup F4 preserved).

    // ─── (t) Whole-SLM census: cleanupOwnerClaimed has exactly two admitters ──

    /**
     * Pin (t) — nuclear fold N1-fixup F1/F2 whole-file census.
     *
     * TA1 (what tested): In [SessionLifecycleManager], the comment-stripped source
     *   contains `cleanupOwnerClaimed.compareAndSet(false, true)` exactly TWICE (the
     *   pacing loop's finally, the start path's own catch — F2) and
     *   `cleanupOwnerClaimed` never appears anywhere inside `executeInvalidateSession`
     *   or `executeStopSession` (F1 retired the CAS fallback in the former; the latter
     *   never held one).
     *
     * TA2 (user-observable): A THIRD admitter (or a stray read/write inside either
     *   no-owner branch) would reopen the exact race this fixup closes — a fallback
     *   CAS contending with a live start's own field writes (W5).
     *
     * TA3 (semantics): Nuclear fold N1-fixup F1 (retires the invalidate's CAS
     *   fallback), F2 (the start path's own catch shares the loop's CAS); campaign doc
     *   INV-3 as amended.
     */
    @Test
    fun `cleanupOwnerClaimed admits exactly two callers and never appears in either no-owner branch`() {
        val stripped = stripCommentLines(slmSource)
        val casToken = "cleanupOwnerClaimed.compareAndSet(false, true)"
        assertEquals("cleanupOwnerClaimed.compareAndSet(false, true) must occur exactly twice",
            2, stripped.split(casToken).size - 1)

        val invalidateBody = stripCommentLines(functionBodyIn(slmSource, "fun executeInvalidateSession()"))
        assertFalse("executeInvalidateSession must never touch cleanupOwnerClaimed",
            invalidateBody.contains("cleanupOwnerClaimed"))
        val stopBody = stripCommentLines(functionBodyIn(slmSource, "fun executeStopSession()"))
        assertFalse("executeStopSession must never touch cleanupOwnerClaimed",
            stopBody.contains("cleanupOwnerClaimed"))
    }

    // ─── (u) PlaybackEngine binds both setActiveSession writers ───────────

    /**
     * Pin (u) — closes Scrutator mutation M16 (P1; the adoption reset's sole route).
     *
     * TA1 (what tested): In [PlaybackEngine]'s comment-stripped source, the token
     *   `setActiveSession = ` occurs exactly twice — the [SessionCreationDispatcher]
     *   constructor site and the
     *   [com.voxmachinaaudio.player.engine.queue.QueueEventBridge] constructor
     *   site — and both occurrences are exactly
     *   `setActiveSession = ::publishOrClearActiveSession,`; no occurrence of
     *   `setActiveSession = {` survives anywhere in the file. The helper
     *   `private fun publishOrClearActiveSession(` is declared exactly once, and its
     *   brace-balanced body contains
     *   `sessionLifecycleManager.publishAdoptedSession(`. In
     *   [SessionLifecycleManager]'s comment-stripped source, `startOwner.set(null)`
     *   occurs exactly once, and that occurrence sits inside
     *   `fun publishAdoptedSession(`.
     *
     * TA2 (user-observable): Either writer reverted to a bare `{ activeSession = it }`
     *   field write bypasses the reset the start-ownership claim depends on: the
     *   PRIOR session's claim survives its own adoption, so a stop arriving after that
     *   silent adoption finds an owner already believed clear and cleans nothing (W2),
     *   or a build whose terminal nobody publishes because the gate keeps waiting on a
     *   claim the bypassed write never touched.
     *
     * TA3 (semantics): [PlaybackEngine]'s own KDoc at `publishOrClearActiveSession`'s
     *   declaration site (Rite of the Single Lifecycle N1.2); campaign doc A3; the
     *   claim this reset serves is the subject of pins (n)/(n2)/(o); Scrutator M16.
     */
    @Test
    fun `PlaybackEngine binds both setActiveSession lambdas to publishOrClearActiveSession and nothing bypasses the adoption reset`() {
        val peFile = findSourceFile("engine/PlaybackEngine.kt")
            ?: throw IllegalStateException("PlaybackEngine.kt not found")
        val peSource = peFile.readText().replace("\r\n", "\n")
        val peStripped = stripCommentLines(peSource)

        val writerToken = "setActiveSession = "
        assertEquals("setActiveSession = must occur exactly twice (dispatcher + queue bridge constructor sites)",
            2, peStripped.split(writerToken).size - 1)

        val boundToken = "setActiveSession = ::publishOrClearActiveSession,"
        val boundOffsets = allNonCommentOccurrences(peSource, boundToken)
        assertEquals("both setActiveSession writers must be exactly setActiveSession = ::publishOrClearActiveSession,",
            2, boundOffsets.size)

        assertEquals("no setActiveSession writer may bypass the helper with a bare lambda",
            0, peStripped.split("setActiveSession = {").size - 1)

        val dispatcherCtor = peSource.indexOf("SessionCreationDispatcher(")
        val queueBridgeCtor = peSource.indexOf("QueueEventBridge(")
        assertTrue("SessionCreationDispatcher( constructor call not found", dispatcherCtor >= 0)
        assertTrue("QueueEventBridge( constructor call not found", queueBridgeCtor > dispatcherCtor)
        assertTrue("one bound writer must lie inside the SessionCreationDispatcher constructor call",
            boundOffsets.any { it in dispatcherCtor..queueBridgeCtor })
        assertTrue("one bound writer must lie inside the QueueEventBridge constructor call",
            boundOffsets.any { it > queueBridgeCtor })

        val helperMarker = "private fun publishOrClearActiveSession("
        assertEquals("publishOrClearActiveSession must be declared exactly once",
            1, peStripped.split(helperMarker).size - 1)
        val helperBody = stripCommentLines(functionBodyIn(peSource, helperMarker))
        assertTrue("publishOrClearActiveSession's non-null branch must call SessionLifecycleManager.publishAdoptedSession",
            helperBody.contains("sessionLifecycleManager.publishAdoptedSession("))

        val slmStripped = stripCommentLines(slmSource)
        assertEquals("startOwner.set(null) must occur exactly once in SessionLifecycleManager",
            1, slmStripped.split("startOwner.set(null)").size - 1)
        val resetBody = stripCommentLines(functionBodyIn(slmSource, "fun publishAdoptedSession("))
        assertTrue("startOwner.set(null) must sit inside publishAdoptedSession",
            resetBody.contains("startOwner.set(null)"))
    }

    // ─── Helpers ──────────────────────────────────────────────────────────

    /** The brace-balanced `when` branch body (`-> {` … `}`) that contains [sigIdx]. */
    private fun whenBranchBlock(src: String, sigIdx: Int): String {
        val armIdx = src.lastIndexOf("-> {", sigIdx)
        assertTrue("no `-> {` branch opens before offset $sigIdx", armIdx >= 0)
        return ifBlock(src, armIdx)
    }

    /** Walk from [startIdx] and return the index of the closing `}` balancing the
     *  first `{` at or after [startIdx]. */
    private fun closingBraceOf(src: String, startIdx: Int): Int {
        val braceOpen = src.indexOf('{', startIdx)
        var depth = 0
        var i = braceOpen
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> { depth--; if (depth == 0) return i }
            }
            i++
        }
        return -1
    }

    private fun functionBody(marker: String): String = functionBodyIn(scdSource, marker)

    private fun functionBodyIn(src: String, marker: String): String {
        val start = src.indexOf(marker)
        assertTrue("Marker not found: $marker", start >= 0)
        val close = closingBraceOf(src, start)
        assertTrue("No balancing close brace for: $marker", close >= 0)
        return src.substring(start, close + 1)
    }

    /** The brace-balanced block whose first `{` follows [ifIdx]. */
    private fun ifBlock(src: String, ifIdx: Int): String {
        val close = closingBraceOf(src, ifIdx)
        assertTrue("No balancing close brace for block at $ifIdx", close >= 0)
        return src.substring(ifIdx, close + 1)
    }

    private fun nearestConsultBefore(src: String, anchorIdx: Int, consultMarker: String): Int =
        src.lastIndexOf(consultMarker, anchorIdx)

    /** Every non-comment `synchronized(installLock)` block as an inclusive offset range. */
    private fun syncBlockRanges(src: String): List<IntRange> =
        allNonCommentOccurrences(src, syncMarker).map { it..closingBraceOf(src, it) }

    /** The launch decision's locked block inside createSessionBody (the body of executeCreateSession). */
    private fun latchBlock(): String {
        val body = functionBody(sessionBodyMarker)
        val idx = body.indexOf("val launched = synchronized(installLock) {")
        assertTrue("launch decision not found", idx >= 0)
        return ifBlock(body, idx)
    }

    /** Absolute offset of runLaunch's outer `catch (e: Exception)`. */
    private fun outerCatchStart(): Int {
        val runStart = scdSource.indexOf(runLaunchMarker)
        val runEnd = closingBraceOf(scdSource, runStart)
        val idx = scdSource.indexOf("catch (e: Exception) {", runStart)
        assertTrue("runLaunch's outer catch not found", idx in runStart..runEnd)
        return idx
    }

    /** Every non-comment occurrence of [marker] in [src], as offsets into the
     *  UNSTRIPPED source ([stripCommentLines] preserves line count and leaves every
     *  non-comment line byte-identical). */
    private fun allNonCommentOccurrences(src: String, marker: String): List<Int> {
        val strippedLines = stripCommentLines(src).split("\n")
        val originalLines = src.split("\n")
        assertEquals("stripCommentLines must preserve line count", originalLines.size, strippedLines.size)
        val indices = mutableListOf<Int>()
        var lineStartOffset = 0
        for (i in originalLines.indices) {
            var col = strippedLines[i].indexOf(marker)
            while (col >= 0) {
                indices += lineStartOffset + col
                col = strippedLines[i].indexOf(marker, col + 1)
            }
            lineStartOffset += originalLines[i].length + 1
        }
        return indices
    }

    /** Blanks lines whose trimmed text begins with `*` or `//` (KDoc body lines and
     *  line comments). Mirrors
     *  [com.voxmachinaaudio.player.audio.source.network.DecodeTruthComparatorSourceGrepTest]. */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    /** Walks up from `user.dir` looking for `app/src/main/java/com/voxmachinaaudio/player`. */
    private fun findMainJavaRoot(): java.io.File? {
        var dir: java.io.File? = java.io.File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                java.io.File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                java.io.File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }

    private fun findSourceFile(relativePathFromMainJava: String): java.io.File? {
        val root = findMainJavaRoot() ?: return null
        return java.io.File(root, relativePathFromMainJava).takeIf { it.exists() }
    }
}
