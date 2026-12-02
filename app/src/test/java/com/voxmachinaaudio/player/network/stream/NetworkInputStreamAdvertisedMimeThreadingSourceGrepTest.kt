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
 * Source-structural pin — Rite of the Pinned Doors §2.A item 4
 * (`memory/proposed/campaign_rite_of_the_pinned_doors.md`): advertised-MIME
 * threading into [NetworkInputStream.open] at its production call sites — the
 * Antecessor-ratified "wire once" funnel chokepoint (Rite of the Unbrokered
 * Byte, Gate A) that the pre-open FidelityWitness subclass centralizes at.
 * Mirrors [NetworkInputStreamRangeWitnessSourceGrepTest]'s idiom and PD-I3.
 * Pinned: the threaded call sites are counted, and the one discard-only probe
 * site is asserted not to thread `advertisedMimeType`.
 *
 * **Per-call-site argument extraction, not whole-file substring counting.**
 * A naive whole-file count of `advertisedMimeType =` overcounts: two of
 * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge]'s OWN
 * internal delegating calls (`executeQueueStartTrack` -&gt;
 * `buildDsdStreamPayload(...)` and `buildDsdPrewarmPayload` -&gt; its own
 * `buildDsdStreamPayload(...)` delegation for the DoP/Native arm) ALSO pass
 * an `advertisedMimeType =` argument, but neither of those calls IS a
 * `NetworkInputStream.open(...)` call — they are call sites of a different
 * function that itself contains one. This pin extracts each
 * `NetworkInputStream.open(` call's own paren-balanced argument list and
 * checks only within that window, so it cannot be fooled by an unrelated
 * same-named parameter elsewhere in the file.
 *
 * **Ledger verified against live source 2026-09-02 — the campaign brief's
 * "verify the true count, not the remembered one" instruction caught a real
 * divergence: SEVEN production call sites exist (matching the ledger's own
 * "seven"), but only SIX thread `advertisedMimeType`.** The seventh —
 * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge.openHttpDsdHeaderStream] —
 * deliberately omits it. That omission is a DECLARED, cited carry, not a
 * miss: `openHttpDsdHeaderStream`'s own KDoc/inline comment states this call
 * site is the discard-only 512-byte DSD header probe, which never feeds a
 * decoder and carries no witness obligation — `advertisedMimeType`/
 * `serverDeclaredTranscode` stay at their false/null defaults so
 * FidelityWitness never returns a refusal there, and the
 * `StreamOpenOutcome.TranscodingRefused` branch exists only for the sealed
 * class's exhaustiveness (structurally unreachable by construction). This
 * pin encodes that declared-absence rather than merely counting six.
 *
 * **Re-trued 2026-09-05 — Rite of the Sightless Decoder Gate 2 added THREE
 * lawful reopen call sites (a same-request-params retry after a failed
 * libFLAC init, mirrored across the float and integer lanes): one in
 * [com.voxmachinaaudio.player.engine.workflow.AndroidPlaybackSourceResolver]
 * (float lane, libFLAC-fallback-to-ffmpeg reopen), two in
 * [com.voxmachinaaudio.player.engine.session.SessionCreationDispatcher] and
 * [com.voxmachinaaudio.player.engine.queue.QueueEventBridge] (integer lane,
 * integer-bypass-fallback reopen). All three reopens thread
 * `advertisedMimeType` (the resolver's reopen re-passes its own in-scope
 * `advertisedMimeType` local; both integer reopens pass their request's
 * `mimeType` field) — verified against live source. The doors are now TEN,
 * of which NINE thread `advertisedMimeType`; only `openHttpDsdHeaderStream`'s
 * probe remains the sole declared-absent site.
 *
 * **Sibling cross-cutting concern (cure-wave finding W-4, Scrutator P2).**
 * `serverDeclaredTranscode` — FidelityWitness Leg 1's declared-transcode
 * flag — is threaded into the SAME `NetworkInputStream.open` call sites this
 * pin polices, by its own dedicated pin,
 * [ServerDeclaredTranscodeThreadingSourceGrepTest]. Do not extend this pin
 * to cover it; the two arguments have different threaded/absent site sets
 * (this pin's `advertisedMimeType` is threaded at 9 of 10 sites, the sibling
 * pin's `serverDeclaredTranscode` at fewer — none of the three reopens thread
 * it, per that pin's own re-trued ledger), so a single combined pin would
 * blur two distinct claims.
 *
 * **Eager-probe exclusion (Rite of the Unfaltering First §8.2 point 2,
 * Noos P2 — `memory/proposed/campaign_rite_of_the_unfaltering_first.md`).**
 * That rite's `probeDownloadCapability` helper
 * ([com.voxmachinaaudio.player.network.subsonic.SubsonicLibrarySource])
 * adds an 11th whole-tree `NetworkInputStream.open(` call site that is NOT one
 * of the ten playback doors this pin's own KDoc scopes to ("Gate A's
 * funnel-level coverage extension" — a per-render/resolver-door concern). The
 * probe deliberately does NOT thread `advertisedMimeType` (it has none at
 * probe time — the doc's own P2 rationale: threading it would make the
 * structurally-dead `TranscodingRefused` adjudicator arm reachable against an
 * un-bench-verified comparison). The whole-tree census below EXCLUDES that
 * file's `open(` call for the same reason [SubsonicDownloadWitnessSourceGrepTest]'s
 * WL-PIN-1 redesign does — it is censused separately by that eager-probe's
 * own dedicated pin, not folded into this ten-door count.
 */
class NetworkInputStreamAdvertisedMimeThreadingSourceGrepTest {

    private val openCallRegex = Regex("""NetworkInputStream\.open\(""")

    /**
     * TA1 (what tested): Extracts every `NetworkInputStream.open(` call's
     *   paren-balanced argument window from each of the three named files
     *   and asserts the per-file and total window counts equal
     *   2/3/5 (=10).
     *
     * TA2 (user-observable): If a new production call site is added or an
     *   existing one dropped on any of these three files without updating
     *   this pin, this test fails the build, catching a potential
     *   fidelity-witness coverage gap before a listener could be exposed to
     *   an unwitnessed lane.
     *
     * TA3 (semantics): Preserves the fixed count of `NetworkInputStream.open`
     *   production call sites named by Rite of the Unbrokered Byte Gate A
     *   (campaign doc §2 "seven call sites"), widened to ten by Rite of the
     *   Sightless Decoder Gate 2's three lawful reopen call sites.
     */
    @Test
    fun `there are exactly ten production NetworkInputStream open call sites across the three known files`() {
        val files = listOf(
            "engine/workflow/AndroidPlaybackSourceResolver.kt" to 2,
            "engine/session/SessionCreationDispatcher.kt" to 3,
            "engine/queue/QueueEventBridge.kt" to 5,
        )
        var total = 0
        val perFile = mutableMapOf<String, Int>()
        for ((rel, expected) in files) {
            val count = callArgWindows(readSource(rel)).size
            perFile[rel] = count
            total += count
            assertTrue(
                "$rel: expected $expected NetworkInputStream.open(...) call site(s), found $count",
                count == expected,
            )
        }
        assertTrue(
            "expected exactly 10 production NetworkInputStream.open(...) call sites across " +
                "AndroidPlaybackSourceResolver/SessionCreationDispatcher/QueueEventBridge -- found " +
                "$total ($perFile). If the true count diverged from this pin's expectation, that IS " +
                "the finding this rite exists to catch -- update this pin's own KDoc and the " +
                "campaign ledger, do not silently patch the assertion to match.",
            total == 10,
        )
    }

    /**
     * TA1 (what tested): Extracts [AndroidPlaybackSourceResolver.openNetworkPipeline]'s
     *   two `NetworkInputStream.open(` call's paren-balanced argument windows
     *   (primary open + libFLAC-fallback reopen, Rite of the Sightless Decoder
     *   Gate 2) and asserts both contain `advertisedMimeType =`.
     *
     * TA2 (user-observable): The resolver's ordinary float-render lane gains
     *   funnel-level header-MIME witnessing for free — a server-side
     *   transcode is refused before playback whether the funnel or the
     *   resolver's own pre-existing Step 3/5 checks catch it first — and the
     *   same coverage carries into the libFLAC-fallback reopen.
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate A's
     *   funnel-level coverage extension (campaign doc §3).
     */
    @Test
    fun `AndroidPlaybackSourceResolver's two open call sites both thread advertisedMimeType`() {
        val windows = callArgWindows(readSource("engine/workflow/AndroidPlaybackSourceResolver.kt"))
        assertTrue("expected exactly 2 call sites", windows.size == 2)
        windows.forEachIndexed { i, window ->
            assertTrue(
                "AndroidPlaybackSourceResolver call site #${i + 1} must thread advertisedMimeType",
                window.contains("advertisedMimeType ="),
            )
        }
    }

    /**
     * TA1 (what tested): Extracts all three of [SessionCreationDispatcher]'s
     *   `NetworkInputStream.open(` call-site windows and asserts all three
     *   contain `advertisedMimeType =`.
     *
     * TA2 (user-observable): The DSD cold-start and integer-bypass session
     *   paths gain funnel-level header-MIME witnessing, same as the
     *   resolver's ordinary path — including the integer-bypass
     *   libFLAC-fallback reopen (Rite of the Sightless Decoder Gate 2).
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate A's
     *   funnel-level coverage extension to all ten call sites.
     */
    @Test
    fun `SessionCreationDispatcher's three open call sites all thread advertisedMimeType`() {
        val windows = callArgWindows(readSource("engine/session/SessionCreationDispatcher.kt"))
        assertTrue("expected exactly 3 call sites", windows.size == 3)
        windows.forEachIndexed { i, window ->
            assertTrue(
                "SessionCreationDispatcher call site #${i + 1} must thread advertisedMimeType",
                window.contains("advertisedMimeType ="),
            )
        }
    }

    /**
     * TA1 (what tested): Extracts all five of [QueueEventBridge]'s
     *   `NetworkInputStream.open(` call-site windows; asserts exactly 4
     *   contain `advertisedMimeType =` (including the integer-prewarm
     *   libFLAC-fallback reopen, Rite of the Sightless Decoder Gate 2) and
     *   that `openHttpDsdHeaderStream`'s own window does not.
     *
     * TA2 (user-observable): The DSD prewarm/stream/integer render lanes
     *   gain funnel-level header-MIME witnessing; the 512-byte discard-only
     *   DSD header probe (bytes never played to the listener) is unaffected.
     *
     * TA3 (semantics): Preserves Rite of the Unbrokered Byte Gate A's
     *   funnel-level coverage extension while correctly excluding the one
     *   discard-only probe lane.
     */
    @Test
    fun `four of QueueEventBridge's five open call sites thread advertisedMimeType, and openHttpDsdHeaderStream's is a declared-absent citation`() {
        val src = readSource("engine/queue/QueueEventBridge.kt")
        val windows = callArgWindows(src)
        assertTrue("expected exactly 5 call sites", windows.size == 5)
        val threadedCount = windows.count { it.contains("advertisedMimeType =") }
        assertTrue(
            "expected exactly 4 of QueueEventBridge's 5 NetworkInputStream.open call sites to " +
                "thread advertisedMimeType -- found $threadedCount",
            threadedCount == 4,
        )

        val body = functionBody(src, "private suspend fun openHttpDsdHeaderStream(")
        assertFalse(
            "openHttpDsdHeaderStream's NetworkInputStream.open call must NOT thread " +
                "advertisedMimeType (declared-absent carry, Rite of the Unbrokered Byte Gate A: " +
                "the discard-only 512-byte DSD header probe never feeds a decoder and carries no " +
                "witness obligation) -- if this pin fails because the site now threads it, that is " +
                "a WELCOME regression to fix in this pin (the declared-absence was lifted), not a " +
                "silent drift",
            callArgWindows(body).any { it.contains("advertisedMimeType =") },
        )
    }

    /**
     * TA1 (what tested): Recursively scans every `.kt` file under
     *   `app/src/main/java`, blanks comment-only lines first (so a KDoc
     *   cross-reference cannot inflate the count), extracts every
     *   `NetworkInputStream.open(...)` call's paren-balanced argument
     *   window, and asserts the repo-wide total window count equals 10 and
     *   the repo-wide threaded-window count equals 9.
     *
     * TA2 (user-observable): If a NEW production call site of
     *   `NetworkInputStream.open` appears anywhere in the app without a
     *   maintainer updating this pin, this test fails the build before that
     *   site can ship un-inventoried, catching a fidelity-witness coverage
     *   gap at compile time.
     *
     * TA3 (semantics): Enforces the "fixed-file-list blind spot" cure (Rite
     *   of the Pinned Doors cure wave, finding W-3, Juris P1) for
     *   `advertisedMimeType` threading specifically.
     */
    @Test
    fun `whole-tree census - repo-wide NetworkInputStream open call sites and advertisedMimeType threading match the named-file totals`() {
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
                threadedWindows += windows.count { it.contains("advertisedMimeType =") }
            }
        assertTrue(
            "expected exactly 10 production NetworkInputStream.open(...) call sites repo-wide -- " +
                "found $totalWindows. A new file gained (or an existing file lost) a call site; " +
                "update this pin's own KDoc and the named-file tests, do not silently patch this " +
                "assertion to match.",
            totalWindows == 10,
        )
        assertTrue(
            "expected exactly 9 of the 10 repo-wide NetworkInputStream.open(...) call sites to " +
                "thread advertisedMimeType -- found $threadedWindows. If a new lawful site was " +
                "added, add it to this pin's own per-file test and this KDoc's ledger rather than " +
                "leaving this census stale.",
            threadedWindows == 9,
        )
    }

    /**
     * Blanks out lines whose trimmed text begins with `*` or `//` (KDoc body
     * lines and line comments), so a prose cross-reference like
     * `` `NetworkInputStream.open()` blocks in... `` inside a KDoc block
     * cannot be mistaken for a production call site by the whole-tree
     * census.
     */
    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//")) "" else line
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
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
                File(dir, "src/main/java/com/voxmachinaaudio/player/$relativePathFromMainJava"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        return null
    }
}
