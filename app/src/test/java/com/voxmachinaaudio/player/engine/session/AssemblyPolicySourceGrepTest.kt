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
import java.io.File

/**
 * Rite of the Concordant Postures, G1: the STRUCTURAL pins of C2 (one policy base per session build) and C3 (one integer-bypass
 * predicate), for the doors a plain JVM cannot run (the build arms sit behind `SessionCreationDispatcher`'s Android constructor and
 * the bridge's prewarm arm needs a Context). The behavioural halves live beside it: [AssemblyPolicyFlipTest] (a flip after the capture,
 * through the real dispatcher body), `IntegerBypassCoreTest` (the core and the prewarm table) and `IntegerBypassAdoptionTest` (the build
 * arm adopting a prewarmed mono pipeline onto a stereo spec).
 *
 * Idiom: [JoinRoutingSourceGrepTest] (the source under app/src/main/java, comments blanked, line endings normalised, skipped LOUDLY
 * off-tree). Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md. Every extraction is guarded by a POSITIVE
 * CONTROL on a planted copy.
 */
class AssemblyPolicySourceGrepTest {

    private val mainRoot: File? by lazy { listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory } }
    private val pkg = "com/voxmachinaaudio/player"

    /** Line endings normalised first: a Windows checkout holds these sources as CRLF, and every marker below is written with LF. */
    private fun stripComments(text: String): String =
        text.replace("\r\n", "\n").replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")

    private fun source(relative: String): String? = mainRoot?.let { File(it, "$pkg/$relative").takeIf(File::isFile)?.readText()?.let(::stripComments) }

    private fun allMain(): List<Pair<String, String>> = mainRoot?.walkTopDown()?.filter { it.isFile && it.extension == "kt" }
        ?.map { it.relativeTo(mainRoot!!).path.replace('\\', '/').removePrefix("$pkg/") to stripComments(it.readText()) }?.toList() ?: emptyList()

    private fun skip(what: String) = println("SKIPPED LOUDLY: $what not on disk from ${System.getProperty("user.dir")}")

    /** The text from the first `{` after the first [marker], through its matching `}`; null when the marker is absent. */
    private fun block(code: String, marker: String): String? {
        val at = code.indexOf(marker)
        if (at < 0) return null
        val open = code.indexOf('{', at)
        if (open < 0) return null
        var depth = 0
        for (i in open until code.length) {
            if (code[i] == '{') depth++
            if (code[i] == '}' && --depth == 0) return code.substring(open, i + 1)
        }
        return null
    }

    private val live = "fidelityPolicyLive"

    /**
     * The CLOSED exempt set of the dispatcher's live-policy reads (Concordant Postures C2), each a line shape with the count it must have.
     * Anything else that names `fidelityPolicyLive` in the dispatcher is a build-arm read of the live policy, which I1 forbids.
     */
    private val exempt: List<Pair<Regex, Int>> = listOf(
        // Basshead's Benediction G2b: the DSD launch's pre-capture peek (whether to read the tempered row first); listed
        // FIRST so the general capture shape below cannot absorb it, and its re-entry captures its own policy base
        Regex("""val policyAtTemperedPeek = classified \?: fidelityPolicyLive\(\)""") to 1,
        // the constructor seam itself
        Regex("""private val fidelityPolicyLive:\s*\(\)\s*->\s*FidelityPolicy,""") to 1,
        // the ONE capture of the session's policy base (a scan-probe spec carries no classified-under policy and takes the live one here)
        Regex("""\?:\s*fidelityPolicyLive\(\)""") to 1,
        // the scan-probe re-classify: a FRESH classification, not part of any build arm
        Regex("""^policy = fidelityPolicyLive\(\),$""") to 1,
        // the latch compare: the captured policy against the live one (three reads)
        Regex("""fidelityPolicyLive\(\) == FidelityPolicy\.WIDE && wideOutputTargetLive\(\) != wideTargetAtAssemblyStart""") to 1,
        Regex("""val policyAtCompare = fidelityPolicyLive\(\)""") to 1,
        Regex("""fidelityPolicyLive\(\) != policyAtCompare""") to 1,
        // (the two snapshot parameters carry NO live default: the Regent's ruling of 2026-11-09, "Delete them"; a
        //  reappearing `FidelityPolicy = fidelityPolicyLive()` default matches no shape here and turns this census red)
        // the publication of the configured policy
        Regex("""updateConfiguredPolicy\(fidelityPolicyLive\(\)\)""") to 1,
    )

    private fun census(code: String): List<String> =
        code.lines().map(String::trim).filter { it.contains(live) }

    /** Lines of [lines] that match no exempt shape, or that exceed an exempt shape's count. */
    private fun unexempt(lines: List<String>): List<String> {
        val left = exempt.associate { it.first to it.second }.toMutableMap()
        val stray = mutableListOf<String>()
        for (line in lines) {
            val hit = left.entries.firstOrNull { (re, n) -> n > 0 && re.containsMatchIn(line) }
            if (hit == null) stray += line else left[hit.key] = hit.value - 1
        }
        return stray
    }

    /** The build arms of the dispatcher, by their declarations. */
    private val buildArms = listOf(
        "private fun buildDop(", "private fun buildNative(", "private fun buildModulated(", "private fun buildInteger(",
        "private fun buildFloat(", "private fun tryBuildIntegerSession(", "private fun tryBuildIntegerSessionFromPrewarm(",
    )

    // TA1: SessionCreationDispatcher (comments stripped): (1) EVERY occurrence of `fidelityPolicyLive` in the file is one of the CLOSED exempt shapes, each at its exact count (the constructor seam, the one capture
    //      `?: fidelityPolicyLive()`, the scan-probe re-classify, the three latch-compare reads, and the `updateConfiguredPolicy` publication); (2) none of the build arms
    //      (`buildDop`, `buildNative`, `buildModulated`, `buildInteger`, `buildFloat`, `tryBuildIntegerSession`, `tryBuildIntegerSessionFromPrewarm`) names it at all; (3) `conformPolicy` and `ctx.policyClassifiedUnder`
    //      are gone (deleted into `ctx.assemblyPolicy`). POSITIVE CONTROLS: the census flags a planted extra read in a build arm, a planted second capture, and a planted exempt-shape line over its count.
    // TA2: a listener who changes policy while a track is being prepared hears that track built whole under ONE policy (its headroom, dither and fidelity badge all agree), never a build torn between the old policy and the
    //      new; the new policy lands at the next track boundary.
    // TA3: Concordant Postures G1 invariant I1 ("every BUILD-ARM policy read in one session build, and the latch-clear's classified-under input, resolve to `assemblyPolicy`. The exempt set above is closed and
    //      commented"); campaign doc §3 C2 (`conformPolicy` DELETED into `assemblyPolicy`). STRUCTURAL: the build arms cannot run on a plain JVM; the behavioural half is `AssemblyPolicyFlipTest`.
    @Test
    fun `no build arm reads the live policy outside the closed exempt set`() {
        val dispatcher = source("engine/session/SessionCreationDispatcher.kt") ?: run { skip("SessionCreationDispatcher.kt"); return }
        val lines = census(dispatcher)
        assertTrue("the census sees the live seam", lines.isNotEmpty())
        assertEquals("every live read is an exempt shape at its count", emptyList<String>(), unexempt(lines))
        assertEquals("every exempt shape is present at its exact count", exempt.sumOf { it.second }, lines.size)

        // positive controls: the checker refuses a planted stray read, a second capture, and an exempt shape over its count
        assertEquals(listOf("val p = fidelityPolicyLive()"), unexempt(lines + "val p = fidelityPolicyLive()"))
        assertEquals(listOf("?: fidelityPolicyLive()"), unexempt(lines + "?: fidelityPolicyLive()"))
        assertTrue("planted: a build arm reading the live policy is seen", block("private fun buildFloat(x: Int) { if (fidelityPolicyLive().refusesProcessorChain()) {} }", "private fun buildFloat(")!!.contains(live))

        for (arm in buildArms) {
            val body = block(dispatcher, arm) ?: error("$arm not found")
            assertFalse("$arm reads the live policy", body.contains(live))
        }
        assertFalse("conformPolicy is deleted into assemblyPolicy", dispatcher.contains("conformPolicy"))
    }

    // TA1: SessionCreationDispatcher (comments stripped): the latch-clear's classified-under input and the capture. (1) `structuralLatchClearable(` is called exactly once and its `policyClassifiedUnder` argument is
    //      `assemblyPolicy` (never `null`, never a nullable local); (2) the capture is a single `val assemblyPolicy: FidelityPolicy = ... ?: fidelityPolicyLive()` in the preamble `createSessionBody` (the body of `executeCreateSession`), BEFORE its
    //      `consumePendingDvSnapshot()`; (3) `assemblyPolicy` is handed to both `maybeOverrideDsdSpecForDsp(` calls and to `buildDsdPcmFallbackRegime(` and `effectiveDvLeg(`; (4) the context is constructed with
    //      `assemblyPolicy = assemblyPolicy`, and `paced.policyClassifiedUnder` takes it. POSITIVE CONTROL: the argument check refuses a planted `policyClassifiedUnder = null` and a planted live-policy argument.
    // TA2: a listener whose first track after attach (a scan-probe spec) is prepared across a policy change is rebuilt under the new policy at the next boundary, as a listener whose track was classified is; the first track is
    //      not left standing on the old policy's transport.
    // TA3: Concordant Postures G1 (Logis P0: `structuralLatchClearable` receives `assemblyPolicy`, never null, as its classified-under policy), C2; Chosen Measure H7 / CI-1. STRUCTURAL half; the behavioural half is
    //      `AssemblyPolicyFlipTest` (the scan-probe case) and `ChosenMeasureLatchClearTest`.
    @Test
    fun `the latch clear and every consumer receive the captured assembly policy`() {
        val dispatcher = source("engine/session/SessionCreationDispatcher.kt") ?: run { skip("SessionCreationDispatcher.kt"); return }
        fun clearArg(text: String): String? =
            Regex("""structuralLatchClearable\(\s*policyClassifiedUnder\s*=\s*([^,]+),""").find(text)?.groupValues?.get(1)?.trim()
        assertEquals("the latch-clear's classified-under input is the captured policy", "assemblyPolicy", clearArg(dispatcher))
        assertEquals("null", clearArg("structuralLatchClearable(\n policyClassifiedUnder = null,\n policy = p,"))
        assertEquals("policyClassifiedUnder", clearArg("structuralLatchClearable(\n policyClassifiedUnder = policyClassifiedUnder,\n policy = p,"))
        assertEquals("exactly one call site of the predicate", 1, Regex("""(?<![\w.])structuralLatchClearable\(""").findAll(dispatcher).count() - declarationCount(dispatcher))

        val captures = Regex("""val assemblyPolicy\s*:\s*FidelityPolicy\s*=""").findAll(dispatcher).toList()
        assertEquals("one capture", 1, captures.size)
        // Rite of the Held Start: the preamble is createSessionBody (the entry wrapper's catch holds a second, discarding consume).
        val preamble = dispatcher.indexOf("private fun createSessionBody(")
        assertTrue("the preamble exists", preamble >= 0)
        val firstDv = dispatcher.indexOf("consumePendingDvSnapshot()", preamble)
        assertTrue("the capture precedes the DV snapshot read in the preamble", captures.single().range.first in preamble until firstDv)
        assertTrue("effectiveDvLeg takes the captured policy", Regex("""effectiveDvLeg\(.*?policy\s*=\s*assemblyPolicy""", RegexOption.DOT_MATCHES_ALL).containsMatchIn(dispatcher))
        assertEquals("both early and in-lock DSP overrides pass the captured policy", 2, Regex("""maybeOverrideDsdSpecForDsp\(\s*spec, dvEnabled, wideTargetAtAssemblyStart, refusedRatesAtAssemblyStart, assemblyPolicy,""").findAll(dispatcher).count())
        assertTrue("the fallback-regime rewrite passes it", Regex("""buildDsdPcmFallbackRegime\(\s*spec, dvEnabled, wideTargetAtAssemblyStart, refusedRatesAtAssemblyStart, assemblyPolicy,?\s*\)""").containsMatchIn(dispatcher))
        assertTrue("the context carries it", dispatcher.contains("assemblyPolicy = assemblyPolicy"))
        // Woven Passage CII-0 (restored by the cure round): the paced session's classified-under policy is the context's NULLABLE one, which is
        // non-null only for a classified spec; the assembly policy (never null, live for a probe spec) is never stamped on the session.
        assertTrue("the preamble derives the nullable classified-under policy from the per-track classification",
            Regex("""val policyClassifiedUnder:\s*FidelityPolicy\?\s*=\s*if \(trackClassifiedSpec != null\)""").containsMatchIn(dispatcher))
        assertTrue("the base falls back to the live policy only through the nullable one",
            Regex("""val assemblyPolicy:\s*FidelityPolicy\s*=\s*policyClassifiedUnder\s*\?:\s*fidelityPolicyLive\(\)""").containsMatchIn(dispatcher))
        assertTrue("the paced session takes the NULLABLE classified-under policy", Regex("""paced\.policyClassifiedUnder\s*=\s*ctx\.policyClassifiedUnder\b""").containsMatchIn(dispatcher))
        assertFalse("the assembly policy is never stamped on the session", Regex("""paced\.policyClassifiedUnder\s*=\s*(ctx\.)?assemblyPolicy""").containsMatchIn(dispatcher))
        assertTrue("planted: stamping the base is seen", Regex("""paced\.policyClassifiedUnder\s*=\s*(ctx\.)?assemblyPolicy""").containsMatchIn("paced.policyClassifiedUnder = ctx.assemblyPolicy"))
    }

    /** The balanced-parenthesis call text starting at the first [marker] at or after [from] (the marker ends in `(`); null when absent. */
    private fun callText(code: String, marker: String, from: Int = 0): String? {
        val at = code.indexOf(marker, from)
        if (at < 0) return null
        var depth = 0
        for (i in at + marker.length - 1 until code.length) {
            if (code[i] == '(') depth++
            if (code[i] == ')' && --depth == 0) return code.substring(at, i + 1)
        }
        return null
    }

    /** The `roomIntent = ...` argument of one call's text (up to the comma or the line end). */
    private fun roomIntentArg(call: String?): String? =
        call?.let { Regex("""roomIntent\s*=\s*([^,\n]+?)\s*(?:,|$)""", RegexOption.MULTILINE).find(it)?.groupValues?.get(1)?.trim() }

    private fun earlyArg(code: String) = roomIntentArg(callText(code, "val earlyOverrideResult = maybeOverrideDsdSpecForDsp("))
    private fun lockArg(code: String): String? {
        val lock = code.indexOf("synchronized(classificationInputLock) {")
        return if (lock < 0) null else roomIntentArg(callText(code, "maybeOverrideDsdSpecForDsp(", lock))
    }
    private val beginCall = "dspChainManager.beginSessionAdoption()"
    /** The local named by the statement RIGHT AFTER the adoption begins, when that statement is a `roomIntentSnapshot()` read. */
    private fun postAdoptionSnapshotLocal(code: String): String? {
        val begin = code.indexOf(beginCall)
        return if (begin < 0) null else Regex("""^\s*val (\w+)\s*=\s*dspChainManager\.roomIntentSnapshot\(\)""").find(code.substring(begin + beginCall.length))?.groupValues?.get(1)
    }
    private fun contextArg(code: String): String? {
        val begin = code.indexOf(beginCall)
        return if (begin < 0) null else roomIntentArg(callText(code, "SessionCreationContext(", begin))
    }

    private val earlyLocal = "roomIntentAtAssemblyStart"
    private val liveRead = "dspChainManager.liveRoomIntent()"
    private fun earlyPin(code: String) = earlyArg(code) == earlyLocal &&
        Regex("""val $earlyLocal\s*=\s*dspChainManager\.roomIntentSnapshot\(\)""").findAll(code).count() == 1 &&
        code.indexOf("val $earlyLocal") in 0 until code.indexOf("val earlyOverrideResult = maybeOverrideDsdSpecForDsp(")
    private fun lockPin(code: String) = lockArg(code) == liveRead
    private fun contextPin(code: String): Boolean {
        val second = postAdoptionSnapshotLocal(code)
        return second != null && second != earlyLocal && contextArg(code) == second
    }

    // TA1: SessionCreationDispatcher (comments stripped), the three room-intent reads of one session build, each its own exact pin (Rite of the Held Room, C1). (1) The EARLY `maybeOverrideDsdSpecForDsp(` call (the
    //      caller-thread one, `val earlyOverrideResult =`) takes `roomIntent = roomIntentAtAssemblyStart`, and `val roomIntentAtAssemblyStart = dspChainManager.roomIntentSnapshot()` is declared exactly once, before it.
    //      (2) The IN-LOCK call, the first `maybeOverrideDsdSpecForDsp(` after `synchronized(classificationInputLock) {`, takes `roomIntent = dspChainManager.liveRoomIntent()`. (3) The statement right after
    //      `dspChainManager.beginSessionAdoption()` is `val <x> = dspChainManager.roomIntentSnapshot()`, <x> is not the early local, and the `SessionCreationContext(` built after it takes `roomIntent = <x>` (the
    //      session build's own, second snapshot). POSITIVE CONTROLS (planted mutants run through the same pins): the SWAPPED-READS mutant (early call on the live read, in-lock call on the early local) fails (1) AND (2);
    //      a context left on the early local fails (3); a build with no snapshot after the begin fails (3); a second snapshot taken later than right after the begin fails (3); an intact plant passes all three.
    // TA2: a room act that lands between the start of a track's assembly and the moment its session is built is heard in THAT session (the room it is built from is the room wanted when its build began), and the early
    //      override decision, taken on the caller's thread, is never mistaken for the build's own.
    // TA3: Rite of the Held Room C1 (the session build's roomIntent comes from a second roomIntentSnapshot() taken right after beginSessionAdoption(); the early snapshot feeds only the early override), HR-I1 /
    //      Guardrail 2. STRUCTURAL: the dispatcher cannot run on a plain JVM; the behavioural half is HeldRoomReconcileTest and DspChainManagerLaunchCountedAdoptionGateTest.
    @Test
    fun `each room intent read of a session build is the one its seat requires`() {
        val dispatcher = source("engine/session/SessionCreationDispatcher.kt") ?: run { skip("SessionCreationDispatcher.kt"); return }
        assertTrue("(1) the early call carries the early snapshot, declared once before it", earlyPin(dispatcher))
        assertTrue("(2) the in-lock call carries the live intent", lockPin(dispatcher))
        assertTrue("(3) the context's roomIntent is the snapshot taken right after beginSessionAdoption()", contextPin(dispatcher))

        // the planted build, in the shape of the seats: the early snapshot, the early call, then the launch (the begin, what follows it, the in-lock call, the context)
        fun plant(early: String, inLock: String, afterBegin: String, ctx: String) = """
            val $earlyLocal = dspChainManager.roomIntentSnapshot()
            val earlyOverrideResult = maybeOverrideDsdSpecForDsp(
                spec, dvEnabled, w, r, assemblyPolicy,
                temperedResolvable = t,
                roomIntent = $early,
            )
            fun runLaunch() {
                dspChainManager.beginSessionAdoption()
                $afterBegin
                val x = synchronized(classificationInputLock) {
                    val revalidated = maybeOverrideDsdSpecForDsp(
                        spec, dvEnabled, w, r, assemblyPolicy,
                        temperedResolvable = t,
                        roomIntent = $inLock,
                    ).let { it }
                }
                val claimedContext = SessionCreationContext(
                    roomIntent = $ctx,
                )
            }
        """.trimIndent()
        val second = "val roomIntentForBuild = dspChainManager.roomIntentSnapshot()"
        val intact = plant(earlyLocal, liveRead, second, "roomIntentForBuild")
        assertTrue("the intact plant passes all three", earlyPin(intact) && lockPin(intact) && contextPin(intact))
        val swapped = plant(liveRead, earlyLocal, second, "roomIntentForBuild")
        assertFalse("planted swapped reads: the early pin fails", earlyPin(swapped))
        assertFalse("planted swapped reads: the in-lock pin fails", lockPin(swapped))
        assertFalse("planted: a context on the early snapshot fails", contextPin(plant(earlyLocal, liveRead, second, earlyLocal)))
        assertFalse("planted: no snapshot after the begin fails", contextPin(plant(earlyLocal, liveRead, "", earlyLocal)))
        assertFalse("planted: the second snapshot taken later than right after the begin fails",
            contextPin(plant(earlyLocal, liveRead, "doSomethingFirst()\n                $second", "roomIntentForBuild")))
    }

    private fun declarationCount(code: String): Int = Regex("""internal fun structuralLatchClearable\(""").findAll(code).count()

    // TA1: C3 call-site pins (comments stripped). (1) `integerBypassEligible(` is DECLARED exactly once in the main tree (engine/regime/IntegerBypass.kt) and `prewarmAdmits(` exactly once; (2) the bridge's
    //      `canPrewarmIntegerBypass` body calls BOTH `integerBypassEligible(` and `prewarmAdmits(` and keeps no channel-count comparison of its own; (3) the dispatcher's `buildInteger` body calls
    //      `integerBypassEligible(` (the source-metadata path) and the shape core `integerBypassShapeMatches(` (the prewarmed-pipeline path), takes the policy `assemblyPolicy`, and keeps no `monoDupePermissive` local and no
    //      `sourceMeta.channelCount ==` comparison; (4) the classifier spells the channel rule only through `integerBypassChannelsAdmit(` / `monoDupeFanOut(` and has no `isMonoDupePermissive`. POSITIVE CONTROL: the
    //      body checks refuse a planted `canPrewarmIntegerBypass` that compares `sourceMeta.channelCount == spec.channelCount` by hand.
    // TA2: a mono file followed by a mono file on a stereo-only DAC is joined gaplessly whichever door asks (the classifier's promise, the build's admission, the prewarm's staging): no door refuses what another admits, so no
    //      listener loses a gapless join to a disagreement between two copies of the rule.
    // TA3: Concordant Postures G1 invariant I2 ("the classifier, both build admission paths and the prewarm side admit integer bypass by one core predicate"); Reductor P1 (the core ABSORBS the three copies; a helper beside
    //      them would be a fourth); campaign doc §3 C3. STRUCTURAL: the bridge needs an Android context; the verdicts are `IntegerBypassCoreTest`, the build adoption `IntegerBypassAdoptionTest`.
    @Test
    fun `the classifier, the build and the prewarm side all ask the one integer bypass core`() {
        if (mainRoot == null) { skip("app/src/main/java"); return }
        val all = allMain()
        fun declarations(re: Regex) = all.flatMap { (path, code) -> re.findAll(code).map { path } }
        assertEquals(listOf("engine/regime/IntegerBypass.kt"), declarations(Regex("""fun integerBypassEligible\(""")))
        assertEquals(listOf("engine/regime/IntegerBypass.kt"), declarations(Regex("""fun prewarmAdmits\(""")))

        val qeb = source("engine/queue/QueueEventBridge.kt")!!
        val prewarm = qeb.substringAfter("private fun canPrewarmIntegerBypass(").substringAfter("): Boolean =").substringBefore("\n    )\n").ifEmpty { error("canPrewarmIntegerBypass not found") }
        fun callsCore(body: String) = body.contains("integerBypassEligible(") && body.contains("prewarmAdmits(") &&
            !Regex("""channelCount\s*==\s*spec\.channelCount""").containsMatchIn(body)
        assertTrue("canPrewarmIntegerBypass asks the core and the wrapper", callsCore(prewarm))
        assertFalse("planted: a hand-written channel compare is refused", callsCore("{ integerBypassEligible(a, b, c); prewarmAdmits(d, e, f, g); return sourceMeta.channelCount == spec.channelCount }"))
        assertFalse("planted: no wrapper is refused", callsCore("{ return integerBypassEligible(a, b, c) }"))

        val dispatcher = source("engine/session/SessionCreationDispatcher.kt")!!
        val build = block(dispatcher, "private fun buildInteger(") ?: error("buildInteger not found")
        assertTrue("buildInteger asks the core for the source-metadata path", Regex("""integerBypassEligible\(\s*ctx\.assemblyPolicy,""").containsMatchIn(build))
        assertTrue("buildInteger asks the shape core for the prewarmed pipeline path", build.contains("integerBypassShapeMatches("))
        assertFalse("no local copy of the mono-dupe rule", build.contains("monoDupePermissive"))
        assertFalse("no hand-written source channel compare", Regex("""sourceMeta\.channelCount\s*==""").containsMatchIn(build))

        val classifier = source("engine/regime/RegimeClassifier.kt")!!
        assertFalse("the classifier's own copy is retired", classifier.contains("isMonoDupePermissive"))
        assertTrue(classifier.contains("integerBypassChannelsAdmit(") && classifier.contains("monoDupeFanOut("))
    }

    // TA1: D6 / D12 call-site pins (comments stripped, the main tree). (1) `selectPcmFallbackRateHz(` is CALLED in exactly one place, inside `dsdPcmFallbackRate` (the classifier's PcmFallback arms and
    //      `buildDsdPcmFallbackRegimeCore` ask `dsdPcmFallbackRate(`, three arms in the classifier and one in the core); (2) the dispatcher's core spells no `userPolicy == FidelityPolicy.WIDE` of its own and
    //      returns no bare `?: return null` for a missing rate (the only `return null` is the missing `dsdRate`); (3) the classifier spells Wide only through `isWide(`: no `userPolicy == FidelityPolicy.WIDE` or
    //      `policy == FidelityPolicy.WIDE` outside `isWide`'s own body; (4) `requestedRateFor(` is declared once and CALLED by the bridge's two sites; `restampWideOutputTarget(` is declared once and CALLED at
    //      both Wide re-stamp sites; the old "must match" comment is gone. POSITIVE CONTROLS: the census refuses a planted second `selectPcmFallbackRateHz(` call and a planted `policy == FidelityPolicy.WIDE`.
    // TA2: a DSD file that needs PCM is decimated to the same rate, and refused with the same words, whether the Engine learns of it at the start of the queue, at a prewarm or when the listener switches a
    //      software processor on; a Wide listener's gapless join survives the cold-start-versus-prewarm comparison because both ask the same rate rule.
    // TA3: Concordant Postures G1 D6 (one `dsdPcmFallbackRate`, retiring the classifier's and the dispatcher's twins) and D12 (one `isWide` spelling; one `requestedRateFor`; one Wide re-stamp helper); Reductor
    //      (a cure for duplication must retire the twins it replaces). STRUCTURAL: the bridge needs an Android context; the rate rule's verdicts are `RequestedRateForTest` and `DsdPcmFallbackRateTest`.
    @Test
    fun `the fallback rate, the wide spelling, the requested rate and the wide restamp each have one rule`() {
        if (mainRoot == null) { skip("app/src/main/java"); return }
        val all = allMain()
        fun calls(name: String, code: String) = Regex("""(?<![\w.])$name\(""").findAll(code).count()
        fun callsInMain(name: String) = all.sumOf { (_, code) -> calls(name, code) }

        val classifier = source("engine/regime/RegimeClassifier.kt")!!
        val dispatcher = source("engine/session/SessionCreationDispatcher.kt")!!
        val qeb = source("engine/queue/QueueEventBridge.kt")!!

        val fallback = block(classifier, "internal fun dsdPcmFallbackRate(") ?: error("dsdPcmFallbackRate not found")
        assertEquals("selectPcmFallbackRateHz is asked in dsdPcmFallbackRate alone (plus its declaration)", 2, callsInMain("selectPcmFallbackRateHz"))
        assertEquals(1, calls("selectPcmFallbackRateHz", fallback))
        assertEquals("planted: a second asker is seen", 2, calls("selectPcmFallbackRateHz", fallback + "val r = selectPcmFallbackRateHz(d, p)"))
        assertEquals("the classifier's three PcmFallback arms ask the rule", 3, calls("dsdPcmFallbackRate", classifier) - 1)
        val core = block(dispatcher, "internal fun buildDsdPcmFallbackRegimeCore(") ?: error("buildDsdPcmFallbackRegimeCore not found")
        assertTrue("the dispatcher core asks the rule", core.contains("dsdPcmFallbackRate("))
        assertFalse("the dispatcher core keeps no Wide spelling of its own", core.contains("FidelityPolicy.WIDE"))
        assertEquals("the only bare null is the missing DSD rate", 1, Regex("""return null""").findAll(core).count())

        val isWideBody = Regex("""private fun isWide\([^)]*\): Boolean = [^\n]*""").find(classifier)?.value ?: error("isWide not found")
        val outsideIsWide = classifier.replace(isWideBody, "").replace(Regex("""private fun isWide\([^\n]*\n"""), "")
        assertFalse("no hand-written Wide compare in the classifier", Regex("""(userPolicy|policy)\s*==\s*FidelityPolicy\.WIDE""").containsMatchIn(outsideIsWide))
        assertTrue("planted: a hand-written compare is seen", Regex("""(userPolicy|policy)\s*==\s*FidelityPolicy\.WIDE""").containsMatchIn("if (policy == FidelityPolicy.WIDE) {"))

        assertEquals("requestedRateFor: one declaration, two bridge callers", 3, callsInMain("requestedRateFor"))
        assertEquals(2, calls("requestedRateFor", qeb) - 1)
        assertEquals("restampWideOutputTarget: one declaration, two callers", 3, calls("restampWideOutputTarget", qeb))
        val raw = File(mainRoot!!, "$pkg/engine/queue/QueueEventBridge.kt").readText()
        assertFalse("the 'must match' comment is retired with the twin", Regex("""must match""", RegexOption.IGNORE_CASE).containsMatchIn(raw.substringBefore("val requested = requestedRateFor(").takeLast(900)))
    }

    private fun callText(code: String, from: Int): String {
        val open = code.indexOf('(', from)
        var depth = 0
        for (i in open until code.length) {
            if (code[i] == '(') depth++
            if (code[i] == ')' && --depth == 0) return code.substring(open, i + 1)
        }
        error("unbalanced call")
    }

    // TA1: Scrutator P1-3, STRUCTURAL half (comments stripped). Every `SessionFactory.create*Session(` call in the dispatcher's float and integer arms (`createSession`, and the three `createIntegerSession` calls) takes its
    //      `fidelityPolicy` (and, for the float arm, its `bitPerfect`) from the build's `assemblyPolicy` (`ctx.assemblyPolicy` / the `assemblyPolicy` parameter) and none of them names `fidelityPolicyLive`; and the prewarm
    //      integer assembly wraps a mono pipeline on a stereo spec: `tryBuildIntegerSessionFromPrewarm` derives `monoDupePermissive = monoDupeFanOut(prewarmedPipeline.format.channelCount, spec.channelCount)`, wraps
    //      `MonoToStereoByteSource(swappableByte)` exactly when it holds, and passes `DUPLICATE_MONO_TO_STEREO` as the channel transform exactly when it holds. POSITIVE CONTROL: the call extractor sees a planted
    //      `fidelityPolicy = fidelityPolicyLive()`. NOT BEHAVIOURAL, and why: `SessionFactory` is a Kotlin `object` with no seam and the test module has no mocking library, and the factory is reached only after
    //      the arguments are built, so the argument values are unobservable on a plain JVM (blocking lines: `SessionFactory.createSession(` in `buildFloat`, `SessionFactory.createIntegerSession(` in the prewarm and cold arms).
    // TA2: a listener who changes policy while a track is prepared never gets that one track assembled half under the old policy and half under the new (headroom and dither of one, the fidelity badge of the other); and a mono file
    //      prewarmed for a stereo-only DAC is duplicated to both channels, not played in one ear.
    // TA3: Concordant Postures G1 invariant I1 (every build-arm policy read resolves to `assemblyPolicy`), I2; Rite of the True Mirror §Scope #3 (prewarm mirror: mono-dupe-permissive outer wrap); Scrutator P1-3.
    @Test
    fun `every session factory call takes the assembly policy and the prewarm assembly wraps mono`() {
        val dispatcher = source("engine/session/SessionCreationDispatcher.kt") ?: run { skip("SessionCreationDispatcher.kt"); return }
        val calls = Regex("""SessionFactory\.create(Session|IntegerSession)\(""").findAll(dispatcher).map { callText(dispatcher, it.range.first) to it.groupValues[1] }.toList()
        assertEquals("one float call and three integer calls", listOf("Session", "IntegerSession", "IntegerSession", "IntegerSession"), calls.map { it.second })
        fun fine(call: String) = !call.contains(live) && Regex("""fidelityPolicy\s*=\s*(ctx\.)?assemblyPolicy""").containsMatchIn(call)
        for ((call, kind) in calls) assertTrue("$kind call takes the assembly policy", fine(call))
        assertFalse("planted: a live read is refused", fine("(fidelityPolicy = fidelityPolicyLive(), x = 1)"))
        val float = calls.first { it.second == "Session" }.first
        assertTrue("the float arm's bitPerfect is the assembly policy's", Regex("""bitPerfect\s*=\s*(ctx\.)?assemblyPolicy\s*==\s*FidelityPolicy\.BIT_PERFECT""").containsMatchIn(dispatcher))
        assertTrue(float.isNotEmpty())

        val prewarm = block(dispatcher, "private fun tryBuildIntegerSessionFromPrewarm(") ?: error("tryBuildIntegerSessionFromPrewarm not found")
        assertTrue(prewarm.contains("monoDupeFanOut(prewarmedPipeline.format.channelCount, spec.channelCount)"))
        val squashed = prewarm.replace(Regex("""\s+"""), " ")
        assertTrue("wrapped exactly when permissive", squashed.contains("if (monoDupePermissive) com.voxmachinaaudio.player.audio.transform.MonoToStereoByteSource(swappableByte) else swappableByte"))
        assertTrue("transform declared exactly when permissive", squashed.contains("channelTransforms = if (monoDupePermissive) listOf(com.voxmachinaaudio.player.engine.policy.TransformationRequirement.DUPLICATE_MONO_TO_STEREO) else emptyList()"))
    }

    // TA1: the swap/cut channel re-check, STRUCTURAL half (QueueEventBridge, comments stripped). In the queue SwapSource arm for `IntegerPayload` (its body, the member function `stageIntegerSwap`) and in the immediate-cut arm for `IntegerPayload`, the call
    //      `integerSwapChannelsLawful(<swappable>.channelCount, <payload>.pipeline.source.channelCount)` PRECEDES the first `prepareSwap(` / `enqueueImmediateCut(` of that arm, and its refusal releases the payload or returns null
    //      (cold start); the shape the prewarm admission reads is `activeIntegerShape()`, which never consults `isMonoDupeSessionFn`. POSITIVE CONTROL: the order check refuses a planted arm that stages before the check.
    // TA2: a mono track following a stereo integer track at a boundary is started cold, never swapped in raw (no single-channel audio); the behavioural half of the verdict is `IntegerBypassCoreTest`.
    // TA3: Concordant Postures G1 Veritas cure C1; I-SOURCE-SHAPE-REVALIDATED. The arms need an Android context, so the order is pinned at source (declared); the predicate itself is behavioural.
    @Test
    fun `the integer swap and the immediate cut re-check channels before they stage`() {
        val qeb = source("engine/queue/QueueEventBridge.kt") ?: run { skip("QueueEventBridge.kt"); return }
        fun checksFirst(arm: String, stage: String): Boolean {
            val c = arm.indexOf("integerSwapChannelsLawful(")
            val s = arm.indexOf(stage)
            return c in 0 until s
        }
        assertTrue("positive control: a good arm passes", checksFirst("if (!integerSwapChannelsLawful(a.channelCount, b)) {} swappable.prepareSwap(", "prepareSwap("))
        assertFalse("planted: staging before the check is refused", checksFirst("swappable.prepareSwap( integerSwapChannelsLawful(a, b)", "prepareSwap("))
        val swapStart = qeb.indexOf("    ) {\n        val swappable = getActiveSwappableByteSource()", qeb.indexOf("private fun stageIntegerSwap(").also { assertTrue("stageIntegerSwap was not found", it > 0) })
        assertTrue("the queue swap arm was not found", swapStart > 0)
        val swapArm = qeb.substring(swapStart, swapStart + 2500)
        assertTrue("the queue swap arm checks before it stages", checksFirst(swapArm, "prepareSwap("))
        val cutStart = qeb.indexOf("val sw = getActiveSwappableByteSource()")
        assertTrue("the cut arm was not found", cutStart > 0)
        val cutArm = qeb.substring(cutStart, cutStart + 1800)
        assertTrue("the cut arm checks before it enqueues", checksFirst(cutArm, "enqueueImmediateCut("))
        val shape = qeb.substringAfter("private fun activeIntegerShape()").substringBefore("\n    }\n")
        assertFalse("the shape no longer reads the late-published fn", shape.contains("isMonoDupeSessionFn"))
        assertTrue(shape.contains("getActiveSwappableByteSource()"))
    }
}
