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

package com.voxmachinaaudio.player.network.stream

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Pinned Doors cure wave, finding W-1
 * (Scrutator P1). Mirrors [NetworkInputStreamAdvertisedMimeThreadingSourceGrepTest]'s
 * idiom exactly: `serverDeclaredTranscode` — the sixth cross-cutting mechanism,
 * FidelityWitness Leg 1's declared-transcode flag (Rite of the Unbrokered Byte,
 * Gate A) — threaded into [NetworkInputStream.open] at its production call
 * sites, per-call-site paren-balanced window, never whole-file substring
 * counting (a naive whole-file count would be fooled the same way the MIME
 * pin's own KDoc warns against: [OneFilePlaybackOrchestrator]'s own
 * `FidelityWitness.declaredTranscodeRefusal(serverDeclaredTranscode = ...)`
 * call, and [com.voxmachinaaudio.player.network.library.NetworkExtensions]'s
 * `OneFilePlaybackRequest(serverDeclaredTranscode = ...)` construction sites,
 * both ALSO contain the literal `serverDeclaredTranscode =` text but are not
 * `NetworkInputStream.open(...)` calls).
 *
 * **Ledger verified against live source 2026-09-05 — FIVE of the TEN
 * production `NetworkInputStream.open` call sites thread `serverDeclaredTranscode`,
 * FIVE are declared-absent (asserted not to thread it).** (Rite of the Sightless Decoder,
 * Gate 2 §11.1, lawfully added THREE new libFLAC→ffmpeg reopen call sites —
 * the resolver's own float-lane reopen plus a matching pair for the two
 * integer-bypass lanes — since this pin's prior 2026-09-02 ledger; the total
 * grew from seven to ten, the threaded count is unchanged at five.)
 *
 * **Threaded (5):**
 * - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher]'s
 *   `createFloatSessionFromContext` DSD cold-start arm (line ~3706, via
 *   `activeTrackServerDeclaredTranscode()`) — threaded.
 * - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession]
 *   (line ~4401) — threaded.
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.buildDsdPrewarmPayload]'s
 *   PCM-fallback HTTP arm (line ~5900) — threaded.
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.buildDsdStreamPayload]
 *   (line ~6329) — threaded.
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.tryBuildIntegerPipelineForPrewarm]'s
 *   PRIMARY open (line ~6610) — threaded.
 *
 * **Declared-absent (5, each asserted not to thread; the reasons below are explanation, not pinned):**
 * - [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]'s
 *   PRIMARY open (line ~380) — declared-absent. This is the "upstream
 *   single-consultation short-circuit": [OneFilePlaybackOrchestrator.probe]
 *   already calls `FidelityWitness.declaredTranscodeRefusal(...)` BEFORE
 *   `openNetworkPipeline` is ever invoked (see that call site's own comment —
 *   [com.voxmachinaaudio.player.network.util.FidelityWitness]'s own KDoc
 *   documents this as Leg 1, lifted from this sole prior call site). Threading
 *   it again at the funnel would re-consult an oracle already consulted
 *   upstream for the identical request — redundant, not a coverage gap.
 * - [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver.openNetworkPipeline]'s
 *   libFLAC→ffmpeg fallback REOPEN (line ~549, Rite of the Sightless Decoder
 *   Gate 2) — declared-absent, the SAME upstream single consultation as the
 *   primary open above: this reopen is reached only downstream of the same
 *   `openNetworkPipeline` invocation `OneFilePlaybackOrchestrator.probe`
 *   already cleared before either open on this path was issued.
 * - [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher.tryBuildIntegerSession]'s
 *   libFLAC→ffmpeg fallback REOPEN (line ~4482, Rite of the Sightless Decoder
 *   Gate 2 §11.1) — declared-absent, "provably-unreachable-divergent": the
 *   in-function PRIMARY open (line ~4401, above) already threads
 *   `serverDeclaredTranscode = req.serverDeclaredTranscode` and refuses any
 *   declared transcode before this reopen is ever reachable.
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.tryBuildIntegerPipelineForPrewarm]'s
 *   libFLAC→ffmpeg fallback REOPEN (line ~6692, Rite of the Sightless Decoder
 *   Gate 2 §11.1) — declared-absent, "provably-unreachable-divergent": the
 *   in-function PRIMARY open (line ~6610, above) already threads
 *   `serverDeclaredTranscode = request.serverDeclaredTranscode` and refuses
 *   any declared transcode before this reopen is ever reachable.
 * - [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.openHttpDsdHeaderStream]
 *   — declared-absent, the SAME discard-only 512-byte DSD header probe
 *   citation the MIME pin's own declared-absence carries (never feeds a
 *   decoder, no witness obligation, `StreamOpenOutcome.TranscodingRefused`
 *   structurally unreachable there by construction).
 *
 * **Eager-probe exclusion (Rite of the Unfaltering First §8.2 point 2 —
 * `memory/proposed/campaign_rite_of_the_unfaltering_first.md`), mirroring
 * [NetworkInputStreamAdvertisedMimeThreadingSourceGrepTest]'s own identical
 * exclusion.** That rite's `probeDownloadCapability` helper
 * ([com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource])
 * adds an 11th whole-tree `NetworkInputStream.open(` call site that is not one
 * of the ten playback doors this pin polices — the whole-tree census below
 * excludes that file's `open(` call; it is censused separately by
 * [com.voxmachinaaudio.player.network.subsonic.SubsonicDownloadWitnessSourceGrepTest]'s
 * dedicated eager-probe pin.
 */
class ServerDeclaredTranscodeThreadingSourceGrepTest {

    private val openCallRegex = Regex("""NetworkInputStream\.open\(""")

    /**
     * TA1 (what tested): Extracts the paren-balanced argument-list windows of
     *   [AndroidPlaybackSourceResolver.openNetworkPipeline]'s TWO `NetworkInputStream.open`
     *   call sites (the primary open, and the Rite of the Sightless Decoder
     *   Gate 2 libFLAC→ffmpeg fallback reopen) and asserts NEITHER contains
     *   `serverDeclaredTranscode =`, then asserts [OneFilePlaybackOrchestrator.kt]
     *   contains the upstream `FidelityWitness.declaredTranscodeRefusal(`
     *   consultation both declared-absences rely on.
     *
     * TA2 (user-observable): No behavior change for a listener — a server-declared
     *   transcode is still refused before any HTTP request is issued (the
     *   listener sees the SAME typed refusal message either way), including on
     *   the libFLAC-open-failure fallback path; this pin guards against a
     *   future edit accidentally threading the argument a second time
     *   (harmless but confusing double-consultation) or, worse, silently
     *   dropping the upstream consultation while never adding either site's
     *   own (which WOULD let a declared-transcode track play unrefused).
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate A's
     *   "single source of truth, never a double-refuse" ruling (campaign doc
     *   §3 "Consolidation") — [FidelityWitness.declaredTranscodeRefusal] is
     *   consulted exactly once per playback attempt, at the orchestrator's
     *   pre-open short-circuit, not re-consulted at either of the resolver's
     *   funnel calls (primary open or its libFLAC-fallback reopen).
     */
    @Test
    fun `AndroidPlaybackSourceResolver's two open call sites (primary + libFLAC-fallback reopen) do NOT thread serverDeclaredTranscode (declared-absent, upstream single consultation)`() {
        val resolverSrc = readSource("engine/workflow/AndroidPlaybackSourceResolver.kt")
        val windows = callArgWindows(resolverSrc)
        assertTrue("expected exactly 2 call sites", windows.size == 2)
        windows.forEachIndexed { i, window ->
            assertFalse(
                "AndroidPlaybackSourceResolver's NetworkInputStream.open call site #${i + 1} must NOT " +
                    "thread serverDeclaredTranscode (declared-absent carry: FidelityWitness.declaredTranscodeRefusal " +
                    "is already consulted upstream at OneFilePlaybackOrchestrator.probe, before either call " +
                    "is ever reached) -- if this pin fails because the site now threads it, verify the " +
                    "upstream consultation was NOT also removed (that would be a real coverage gap, not " +
                    "a welcome regression)",
                window.contains("serverDeclaredTranscode ="),
            )
        }

        val orchestratorSrc = readSource("engine/workflow/OneFilePlaybackOrchestrator.kt")
        assertTrue(
            "OneFilePlaybackOrchestrator must carry the upstream FidelityWitness.declaredTranscodeRefusal " +
                "consultation this declared-absence at the resolver's own call site relies on -- if this " +
                "assertion fails, the upstream consultation was removed and the resolver's own site MUST " +
                "gain serverDeclaredTranscode threading to avoid a real coverage gap",
            orchestratorSrc.contains("FidelityWitness.declaredTranscodeRefusal("),
        )
    }

    /**
     * TA1 (what tested): Extracts all three of [SessionCreationDispatcher]'s
     *   `NetworkInputStream.open` call-site windows (`createFloatSessionFromContext`'s
     *   DSD cold-start arm, `tryBuildIntegerSession`'s primary open, and
     *   `tryBuildIntegerSession`'s Rite of the Sightless Decoder Gate 2
     *   libFLAC→ffmpeg fallback reopen) and asserts exactly the first two
     *   contain `serverDeclaredTranscode =` while the reopen does not.
     *
     * TA2 (user-observable): A Subsonic/Jellyfin/Plex track whose catalog entry
     *   declares a player-profile transcode is refused with a typed message
     *   BEFORE playback starts on the DSD cold-start and integer-bypass session
     *   paths, the same as on the resolver's ordinary float path — a listener
     *   never hears a silently-transcoded file play as if it were bit-perfect
     *   on these two session-construction lanes either. The integer-bypass
     *   libFLAC-fallback reopen carries no redundant re-refusal risk: the
     *   in-function primary open already refused any declared transcode
     *   before the reopen is ever reachable.
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate A's
     *   INV-TRANSCODE-ALWAYS-REFUSED invariant (campaign doc §4) across ALL
     *   render lanes, not only the resolver's ordinary float path, while
     *   preserving the "single source of truth, never a double-refuse" ruling
     *   (campaign doc §3 "Consolidation") on the reopen.
     */
    @Test
    fun `SessionCreationDispatcher's two primary open call sites thread serverDeclaredTranscode, and the libFLAC-fallback reopen is a declared-absent citation`() {
        val src = readSource("engine/session/SessionCreationDispatcher.kt")
        val windows = callArgWindows(src)
        assertTrue("expected exactly 3 call sites", windows.size == 3)
        val threadedCount = windows.count { it.contains("serverDeclaredTranscode =") }
        assertTrue(
            "expected exactly 2 of SessionCreationDispatcher's 3 NetworkInputStream.open call sites to " +
                "thread serverDeclaredTranscode -- found $threadedCount",
            threadedCount == 2,
        )
        assertFalse(
            "SessionCreationDispatcher's third (libFLAC-fallback reopen) call site must NOT thread " +
                "serverDeclaredTranscode (declared-absent carry, provably-unreachable-divergent: the " +
                "in-function primary open already threads and refuses before this reopen is reachable) " +
                "-- if this pin fails because the site now threads it, that is a WELCOME regression to " +
                "fix in this pin (the declared-absence was lifted), not a silent drift",
            windows[2].contains("serverDeclaredTranscode ="),
        )
    }

    /**
     * TA1 (what tested): Extracts all five of [QueueEventBridge]'s
     *   `NetworkInputStream.open` call-site windows (DSD prewarm PCM-fallback,
     *   DSD stream-payload, integer-prewarm primary, integer-prewarm's Rite
     *   of the Sightless Decoder Gate 2 libFLAC→ffmpeg fallback reopen, and
     *   `openHttpDsdHeaderStream`'s discard-only probe); asserts exactly 3
     *   contain `serverDeclaredTranscode =`, that the integer-prewarm reopen
     *   does not, and that `openHttpDsdHeaderStream`'s own window (extracted
     *   from its brace-balanced function body) does not thread the argument.
     *
     * TA2 (user-observable): A server-declared-transcode track is refused
     *   typed before playback on the DSD prewarm PCM-fallback arm, the DSD
     *   stream-payload construction path, and the integer-bypass prewarm
     *   path alike; the integer-prewarm libFLAC-fallback reopen carries no
     *   redundant re-refusal risk (the in-function primary open already
     *   refused first); the 512-byte DSD header discard-only probe (never
     *   played to the listener) is unaffected either way, since its bytes
     *   are thrown away regardless of transcode status.
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate A's
     *   INV-TRANSCODE-ALWAYS-REFUSED invariant on every render lane that
     *   actually feeds a decoder, while correctly excluding the discard-only
     *   probe lane the invariant was never meant to cover and the reopen
     *   lane already covered by its in-function primary open (campaign doc
     *   §3 "Consolidation").
     */
    @Test
    fun `three of QueueEventBridge's five open call sites thread serverDeclaredTranscode, and the integer-prewarm reopen plus openHttpDsdHeaderStream are declared-absent citations`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val windows = callArgWindows(src)
        assertTrue("expected exactly 5 call sites", windows.size == 5)
        val threadedCount = windows.count { it.contains("serverDeclaredTranscode =") }
        assertTrue(
            "expected exactly 3 of QueueEventBridge's 5 NetworkInputStream.open call sites to " +
                "thread serverDeclaredTranscode -- found $threadedCount",
            threadedCount == 3,
        )
        assertFalse(
            "QueueEventBridge's integer-prewarm libFLAC-fallback reopen call site must NOT thread " +
                "serverDeclaredTranscode (declared-absent carry, provably-unreachable-divergent: the " +
                "in-function integer-prewarm primary open already threads and refuses before this " +
                "reopen is reachable) -- if this pin fails because the site now threads it, that is " +
                "a WELCOME regression to fix in this pin (the declared-absence was lifted), not a " +
                "silent drift",
            windows[3].contains("serverDeclaredTranscode ="),
        )

        val body = functionBody(src, "private suspend fun openHttpDsdHeaderStream(")
        assertFalse(
            "openHttpDsdHeaderStream's NetworkInputStream.open call must NOT thread " +
                "serverDeclaredTranscode (declared-absent carry, Rite of the Unbrokered Byte Gate A: " +
                "the discard-only 512-byte DSD header probe never feeds a decoder and carries no " +
                "witness obligation) -- if this pin fails because the site now threads it, that is " +
                "a WELCOME regression to fix in this pin (the declared-absence was lifted), not a " +
                "silent drift",
            callArgWindows(body).any { it.contains("serverDeclaredTranscode =") },
        )
    }

    /**
     * TA1 (what tested): Recursively scans every `.kt` file under
     *   `app/src/main/java`, extracts every `NetworkInputStream.open(...)`
     *   call's paren-balanced argument window (with comment-only lines
     *   blanked first, so a KDoc cross-reference like `NetworkOpenGuard.kt`'s
     *   own "`NetworkInputStream.open()` blocks in..." prose cannot inflate
     *   the count), and asserts the repo-wide total window count equals 10
     *   and the repo-wide threaded-window count equals 5 -- the same totals
     *   this pin's own named-file tests verify by name.
     *
     * TA2 (user-observable): If a NEW production call site of
     *   `NetworkInputStream.open` appears anywhere in the app (a new server
     *   lane, a new render path) without a maintainer updating this pin, this
     *   test fails the build BEFORE that site can ship un-inventoried --
     *   catching a fidelity-witness coverage gap at compile time rather than
     *   letting a listener discover a silently-transcoded file play on a
     *   lane nobody remembered to wire.
     *
     * TA3 (semantics): Enforces the "fixed-file-list blind spot" cure
     *   (Rite of the Pinned Doors cure wave, finding W-3, Juris P1) -- a
     *   pin that only checks three named files is blind to a fourth file
     *   gaining a call site; this whole-tree census closes that blind spot
     *   for `serverDeclaredTranscode` threading specifically.
     */
    @Test
    fun `whole-tree census - repo-wide NetworkInputStream open call sites and serverDeclaredTranscode threading match the named-file totals`() {
        val root = findMainJavaRoot()
            ?: throw IllegalStateException("app/src/main/java root not found")
        var totalWindows = 0
        var threadedWindows = 0
        root.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            // Unfaltering First §8.2 point 2 (class KDoc "Eager-probe exclusion") --
            // the eager probe's own open( call is not a playback door.
            .filterNot { it.name == "SubsonicLibrarySource.kt" }
            .forEach { file ->
                val stripped = stripCommentLines(file.readText())
                val windows = callArgWindows(stripped)
                totalWindows += windows.size
                threadedWindows += windows.count { it.contains("serverDeclaredTranscode =") }
            }
        assertTrue(
            "expected exactly 10 production NetworkInputStream.open(...) call sites repo-wide -- " +
                "found $totalWindows. A new file gained (or an existing file lost) a call site; " +
                "update this pin's own KDoc and the named-file tests, do not silently patch this " +
                "assertion to match.",
            totalWindows == 10,
        )
        assertTrue(
            "expected exactly 5 of the 10 repo-wide NetworkInputStream.open(...) call sites to " +
                "thread serverDeclaredTranscode -- found $threadedWindows. If a new lawful site " +
                "was added, add it to this pin's own per-file test and this KDoc's ledger rather " +
                "than leaving this census stale.",
            threadedWindows == 5,
        )
    }

    /**
     * For every `NetworkInputStream.open(` occurrence in [src], extracts the
     * paren-balanced argument-list text (the window between the call's own
     * `(` and its matching `)`), so per-argument checks cannot be fooled by
     * an unrelated same-named parameter to a DIFFERENT function elsewhere in
     * the file.
     */
    private fun callArgWindows(src: String): List<String> =
        openCallRegex.findAll(src).map { match ->
            val openParenIdx = match.range.last // index of the '(' itself
            var depth = 0
            var i = openParenIdx
            while (i < src.length) {
                when (src[i]) {
                    '(' -> depth++
                    ')' -> {
                        depth--
                        if (depth == 0) return@map src.substring(openParenIdx, i + 1)
                    }
                }
                i++
            }
            throw IllegalStateException("unbalanced parens scanning NetworkInputStream.open call at index $openParenIdx")
        }.toList()

    /**
     * Blanks out lines whose trimmed text begins with `*` or `//` (KDoc body
     * lines and line comments), so a prose cross-reference like
     * `` `NetworkInputStream.open()` blocks in... `` inside a KDoc block
     * cannot be mistaken for a production call site by the whole-tree census.
     * Code lines (including a call's own inline comments on separate lines
     * within its argument list) are otherwise left untouched.
     */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
        }

    /** Extracts the brace-balanced body of the first function matching [signaturePrefix]. */
    private fun functionBody(src: String, signaturePrefix: String): String {
        val start = src.indexOf(signaturePrefix)
        require(start >= 0) { "function signature not found: $signaturePrefix" }
        val braceOpen = src.indexOf('{', start)
        require(braceOpen >= 0) { "no opening brace found after signature: $signaturePrefix" }
        var depth = 0
        var i = braceOpen
        while (i < src.length) {
            when (src[i]) {
                '{' -> depth++
                '}' -> {
                    depth--
                    if (depth == 0) return src.substring(braceOpen, i + 1)
                }
            }
            i++
        }
        throw IllegalStateException("unbalanced braces scanning function body: $signaturePrefix")
    }

    private fun readSource(relativePathFromMainJava: String): String {
        val file = findSourceFile(relativePathFromMainJava)
            ?: throw IllegalStateException("source not found: $relativePathFromMainJava")
        return file.readText()
    }

    private fun findSourceFile(relativePathFromMainJava: String): File? {
        val root = findMainJavaRoot() ?: return null
        val candidate = File(root, relativePathFromMainJava)
        return if (candidate.exists()) candidate else null
    }

    private fun findMainJavaRoot(): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
