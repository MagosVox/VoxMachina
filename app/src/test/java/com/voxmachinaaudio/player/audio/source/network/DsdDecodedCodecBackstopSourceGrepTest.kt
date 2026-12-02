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

package com.voxmachinaaudio.player.audio.source.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin - Rite of the Doubted Tongue, G2B (the Doubted Decode),
 * `memory/completed/campaign_rite_of_the_doubted_tongue.md` section 4 Cure D; extended at G3-M
 * (the local decoded-DSD mirror, ruling F-G3-1) to the three local sites.
 *
 * The decoded-DSD backstop (`DsdCodecNames.isDsdCodec`) is, like the decode-truth comparator
 * pinned by [DecodeTruthComparatorSourceGrepTest], per-render-site by structural necessity:
 * the network funnel sees no decoder, so each site that holds a decoded codec name must carry
 * its own refusal. A grep pin is the forged cure for that N-of-M shape (WL-PIN-1: three legs).
 *
 * The three legs:
 * - NAMED SITES: the resolver's decode-truth ladder, and the two integer-bypass assemblers,
 *   each carry the predicate call in their brace-balanced bodies; at G3-M the local sites join
 *   them - the resolver's local probe and the one-file orchestrator's build arm carry the
 *   predicate call, and the heretical ladder (which may not import the predicate) carries the
 *   membership test against its literal twin set. The heretical lane's refusal is that lane's
 *   ONLY decoded-DSD refusal, so its joints (the real codec-reader default, production passing
 *   no override, and the session factory's typed catch ahead of the null-result path) are
 *   pinned in a test of their own. At G3-C the host's DSD witness that feeds that lane opts
 *   into the structural refusal (a refused container is refused typed before any decoder opens);
 *   that opt-in, which the JVM cannot run, is source-pinned in a further test.
 * - WHOLE-TREE CENSUS: exactly six production call sites repo-wide (comment lines blanked) -
 *   the three network sites, the two local ones, and the library scanner's FFmpeg probe
 *   (`data/BitPerfectScanner.kt`, the G3 coda, whose own joints are pinned in
 *   `BitPerfectScannerDoubtedTongueTest`) - and the DSD codec NAME literals live only
 *   in their one home plus the heretical twin.
 * - ARM PLACEMENT: the resolver's arm is OUTSIDE the `advertisedMimeType != null` conjunct,
 *   so a stream with no advertisement is still refused.
 *
 * Not touched here: [DecodeTruthComparatorSourceGrepTest]'s count of three, which counts the
 * contradiction comparator, not this predicate.
 */
class DsdDecodedCodecBackstopSourceGrepTest {

    private val predicateCall = "DsdCodecNames.isDsdCodec("

    /** The four raw FFmpeg DSD codec-name literals, each of which has exactly one production home. */
    private val rawNameLiterals = listOf(
        "\"dsd_lsbf\"", "\"dsd_msbf\"", "\"dsd_lsbf_planar\"", "\"dsd_msbf_planar\"",
    )

    /** The production files that held the `"dst"` codec literal before it moved to its one home. */
    private val dstFormerHomes = setOf("TranscodingDetector.kt", "LosslessContainerOracle.kt")

    /**
     * TA1 (what tested): Extracts the brace-balanced body of the resolver's
     *   `assembleNetworkDecodeTruth`, of `SessionCreationDispatcher.tryBuildIntegerSession`, and
     *   of `QueueEventBridge.tryBuildIntegerPipelineForPrewarm`, and asserts each contains a call
     *   to `DsdCodecNames.isDsdCodec(`.
     *
     * TA2 (user-observable): On every route that can play a network stream - the ordinary path,
     *   the bit-perfect integer path, and its prepared-ahead start - a stream that turns out to
     *   be DSD is refused rather than played converted to PCM. If one route lost its refusal, a
     *   listener could hear a DSD file silently turned into PCM on that route alone.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (a DSD decode is a conversion in fact)
     *   and Rite of the Doubted Tongue INV-DT-7 (a decoded `dsd_*`/`dst` codec is refused loud), via
     *   parametric reuse of the one predicate.
     */
    @Test
    fun `the three decode-truth sites each carry the decoded DSD backstop`() {
        val sites = listOf(
            Triple(
                "engine/workflow/AndroidPlaybackSourceResolver.kt",
                "private fun assembleNetworkDecodeTruth(",
                "AndroidPlaybackSourceResolver.assembleNetworkDecodeTruth",
            ),
            Triple(
                "engine/session/SessionCreationDispatcher.kt",
                "private fun tryBuildIntegerSession(",
                "SessionCreationDispatcher.tryBuildIntegerSession",
            ),
            Triple(
                "engine/queue/QueueEventBridge.kt",
                "private fun tryBuildIntegerPipelineForPrewarm(",
                "QueueEventBridge.tryBuildIntegerPipelineForPrewarm",
            ),
        )
        for ((file, signature, label) in sites) {
            val body = functionBody(readSource(file), signature)
            assertTrue(
                "$label must call $predicateCall (Rite of the Doubted Tongue, G2B decoded-DSD " +
                    "backstop) -- if this pin fails, the backstop carriage regressed at this site",
                body.contains(predicateCall),
            )
        }
    }

    /**
     * TA1 (what tested): Walks every `.kt` file under `app/src/main/java`, blanks comment-only
     *   lines, and counts occurrences of `.isDsdCodec(`; asserts exactly six (the three network
     *   sites, the local probe and the local build arm, and the library scanner's FFmpeg probe
     *   in `data/BitPerfectScanner.kt`). Then asserts none
     *   of the four raw DSD codec-name string literals appears outside `DsdCodecNames.kt` and
     *   the heretical oracle's twin, that the `"dst"` codec literal does not reappear in the two
     *   files that previously held it (`TranscodingDetector.kt`, `LosslessContainerOracle.kt`;
     *   `"dst"` is not checked tree-wide because it may legitimately appear elsewhere), and that
     *   `TranscodingDetector`'s expectation table references `DsdCodecNames`.
     *
     * TA2 (user-observable): If a seventh route gains a decoded-DSD refusal, or a second copy of
     *   the DSD codec names reappears, the build fails before a listener could be exposed to two
     *   parts of the Engine disagreeing about what counts as DSD (one refusing a track that
     *   another plays converted).
     *
     * TA3 (semantics): Preserves the de-duplication of the quadruplicated DSD codec-name set
     *   into one home (Rite of the Doubted Tongue G2B; INV-DT-7) and the whole-tree census
     *   discipline (Rite of the Pinned Doors W-3: a fixed file list is blind to a new site).
     *   The sixth site is the library scanner's exclusion (G3 coda, Regent ruling 2026-10-17),
     *   which keeps the scanner and the player telling one truth about a decoded DSD codec.
     */
    @Test
    fun `whole-tree census - six predicate call sites and one home for the codec names`() {
        val root = findMainJavaRoot() ?: throw IllegalStateException("app/src/main/java root not found")
        val callRegex = Regex("""\.isDsdCodec\(""")
        var total = 0
        val strayLiterals = mutableListOf<String>()
        root.walkTopDown().filter { it.isFile && it.extension == "kt" }.forEach { file ->
            val code = stripCommentLines(file.readText())
            total += callRegex.findAll(code).count()
            val isHome = file.name == "DsdCodecNames.kt" || file.name == "HereticalCodecOracle.kt"
            if (!isHome && rawNameLiterals.any { code.contains(it) }) {
                strayLiterals += file.name
            }
            // "dst" is checked only where it previously lived; elsewhere it may be a legitimate
            // literal of another kind (e.g. the "DST " compression-type tag).
            if (!isHome && file.name in dstFormerHomes && code.contains("\"dst\"")) {
                strayLiterals += "${file.name} (\"dst\")"
            }
        }
        assertEquals(
            "expected exactly 6 production call sites of .isDsdCodec( repo-wide (resolver ladder + " +
                "the two integer-bypass assemblers + the local probe + the local build arm + " +
                "the scanner's FFmpeg probe in data/BitPerfectScanner.kt) -- " +
                "found $total; a site appeared or was dropped. " +
                "Update this pin's KDoc and the campaign ledger rather than leaving it stale.",
            6,
            total,
        )
        assertTrue(
            "the DSD codec NAME literals must live only in DsdCodecNames.kt and the heretical " +
                "twin -- found stray literals in $strayLiterals",
            strayLiterals.isEmpty(),
        )
        val detector = readSource("audio/source/network/TranscodingDetector.kt")
        val table = detector.substring(detector.indexOf("EXPECTED_CODECS_BY_MIME: Map<String"))
        assertTrue(
            "EXPECTED_CODECS_BY_MIME's DSD rows must read DsdCodecNames, not restate the names",
            table.contains("\"audio/dsf\" to DsdCodecNames.FFMPEG_DSD_CODECS") &&
                table.contains("\"audio/dff\" to (DsdCodecNames.FFMPEG_DSD_CODECS + DsdCodecNames.FFMPEG_DST_CODEC)"),
        )
    }

    /**
     * TA1 (what tested): Finds the resolver's `if (` line that carries `DsdCodecNames.isDsdCodec(`
     *   and asserts that line does not mention `advertisedMimeType` and sits at the function
     *   body's top indentation (a sibling `if`, not nested inside the advertised-MIME arm); also
     *   asserts the Step 6-bis condition itself does not carry the predicate.
     *
     * TA2 (user-observable): A DSD stream that arrives with no declared format is refused as
     *   firmly as one that declares itself DSD. If the refusal applied only where a format was
     *   declared, exactly the unlabelled streams - the ones the Engine could not recognise -
     *   would slip through to be played converted.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue INV-DT-7 and Charter section XI.1:
     *   the decoded-codec arm is independent of the advertisement (Conductus P2 - placed outside
     *   the `advertisedMimeType != null` conjunct).
     */
    @Test
    fun `the resolver's decoded DSD arm sits outside the advertised-MIME conjunct`() {
        val body = functionBody(
            readSource("engine/workflow/AndroidPlaybackSourceResolver.kt"),
            "private fun assembleNetworkDecodeTruth(",
        )
        val lines = body.lines()
        val armLines = lines.filter { it.trimStart().startsWith("if (") && it.contains(predicateCall) }
        assertEquals("exactly one resolver arm must carry the predicate in an if-line", 1, armLines.size)
        val arm = armLines.single()
        assertFalse(
            "the decoded-DSD arm's if-line must not mention advertisedMimeType: $arm",
            arm.contains("advertisedMimeType"),
        )
        assertEquals(
            "the decoded-DSD arm must be a sibling if at the function body's top indentation",
            8,
            arm.length - arm.trimStart().length,
        )
        val bisStart = body.indexOf("val advertisedIsDsdFamily")
        val bisEnd = body.indexOf(predicateCall)
        assertTrue("Step 6-bis must precede the decoded-DSD arm", bisStart in 0 until bisEnd)
        assertFalse(
            "Step 6-bis's own condition must not carry the predicate (the arm is a sibling, " +
                "not a widening of the contradiction check)",
            body.substring(bisStart, body.indexOf("throw NetworkPipelineOpenException", bisStart))
                .contains(predicateCall),
        )
    }

    /**
     * TA1 (what tested): Extracts the brace-balanced body of the resolver's local `probeFormat`
     *   and of the one-file orchestrator's `buildPipeline`, and asserts each contains a call to
     *   `DsdCodecNames.isDsdCodec(` and constructs the decoded-DSD refusal marker; asserts the
     *   build arm's check sits after the FFmpeg arm's opening. Then extracts the heretical
     *   ladder's `openWith` body and asserts it tests the codec against the heretical DSD twin
     *   set and throws the heretical decoded-DSD marker before the fallback rung is called. The
     *   local probe and the build arm are further pinned on the LITERAL predicate argument,
     *   `DsdCodecNames.isDsdCodec(ffmpegSource.codecName)`, so that a change of the argument
     *   (for example to the file's display name) fails the pin even though the call remains.
     *
     * TA2 (user-observable): Every way a local file can be opened FOR PLAYBACK - the ordinary
     *   start of a track, its preparation for playback, and the processing-active mode - refuses
     *   a track the decoder reveals to be DSD instead of playing it converted to PCM. If one of
     *   those three lost its refusal, a listener could hear a DSD file silently turned into PCM
     *   on that route alone.
     *
     * TA3 (semantics): Preserves Charter section XI.1 (a DSD decode is a conversion in fact),
     *   Rite of the Doubted Tongue INV-DT-7 (a decoded `dsd_*`/`dst` codec is refused loud) and
     *   ruling F-G3-1 (the local lane mirrors the network lane), per WL-PIN-1 (a per-site N-of-M
     *   shape is pinned by a grep). The argument pin holds Charter section XI.1 ("bytes
     *   witnessed before any fidelity claim"): the predicate must read the codec the DECODER
     *   reported, not the file's name or label, which are claims rather than witnesses.
     */
    @Test
    fun `the three local sites each carry the decoded DSD refusal`() {
        val marker = "throw DecodedDsdRefusedException("
        val decoderArgument = "DsdCodecNames.isDsdCodec(ffmpegSource.codecName)"

        val probe = functionBody(
            readSource("engine/workflow/AndroidPlaybackSourceResolver.kt"),
            "override fun probeFormat(",
        )
        assertTrue("the local probe must call $predicateCall", probe.contains(predicateCall))
        assertTrue(
            "the local probe must test the DECODER's reported codec ($decoderArgument), " +
                "never the display name",
            probe.contains(decoderArgument),
        )
        assertTrue("the local probe must throw the typed marker", probe.contains(marker))
        assertTrue(
            "the local probe's refusal must precede the SourceFormat it would return",
            probe.indexOf(marker) in 0 until probe.indexOf("SourceFormat("),
        )

        val build = functionBody(
            readSource("engine/workflow/OneFilePlaybackOrchestrator.kt"),
            "fun buildPipeline(): PipelineOutcome {",
        )
        val ffmpegArm = build.indexOf("SOFTWARE_FFMPEG ->")
        assertTrue("the build's FFmpeg arm must exist", ffmpegArm >= 0)
        assertTrue(
            "the build's FFmpeg arm must call $predicateCall",
            build.indexOf(predicateCall) > ffmpegArm,
        )
        assertTrue(
            "the build's FFmpeg arm must test the DECODER's reported codec ($decoderArgument), " +
                "never the display name",
            build.indexOf(decoderArgument) > ffmpegArm,
        )
        assertTrue("the build arm must throw the typed marker", build.contains(marker))

        val heretical = functionBody(
            readSource("heretical/decode/HereticalDecodeResolver.kt"),
            "internal fun openWith(",
            bodyOpener = "): HereticalDecodeResult? {",
        )
        val membership = "in HereticalCodecOracle.HERETICAL_DSD_CODECS"
        assertTrue("the heretical ladder must test $membership", heretical.contains(membership))
        val refusal = heretical.indexOf("throw HereticalDecodedDsdRefusedException(")
        assertTrue("the heretical ladder must throw its marker", refusal >= 0)
        assertTrue(
            "the heretical refusal must precede the MediaCodec fallback call",
            refusal < heretical.indexOf("fallback(context, uriString)"),
        )
    }

    /**
     * TA1 (what tested): Pins three joints of the heretical lane's refusal against the real
     *   sources. (1) `HereticalDecodeResolver.kt` carries the literal production default
     *   `codecNameOf: (SeekablePcmSource) -> String? = { (it as? FfmpegPcmSource)?.codecName },`.
     *   (2) The expression body of `internal fun open(` in the same file never mentions
     *   `codecNameOf`, so production passes no override and the real default is what runs.
     *   (3) In `HereticalSessionFactory.kt`, by index: the call
     *   `HereticalDecodeResolver.open(appContext, trackUri, request.mime)` precedes
     *   `catch (e: HereticalDecodedDsdRefusedException)`, which precedes
     *   `return BuildResult.Failed(RejectionReason.DECODED_DSD_REFUSED)`, which precedes
     *   `if (decodeResult == null)`.
     *
     * TA2 (user-observable): A DSD file started in the processing-active mode is refused with
     *   its own explanation instead of being handed to the phone's own decoder as PCM, or
     *   crashing playback.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue INV-DT-7 (heretical lane) and ruling
     *   F-G3-1. This arm is the heretical lane's ONLY decoded-DSD refusal - that lane never runs
     *   the engine's start-of-track probe - so both joints are load-bearing: were the real codec
     *   reader swapped out, the refusal would never see a DSD codec; were the typed catch moved
     *   or merged into the null-result path, the refusal would be flattened into the ordinary
     *   cannot-decode failure or escape as a crash.
     */
    @Test
    fun `the heretical lane's refusal joints hold against the real sources`() {
        val resolverSrc = readSource("heretical/decode/HereticalDecodeResolver.kt")
        val defaultReader =
            "codecNameOf: (SeekablePcmSource) -> String? = { (it as? FfmpegPcmSource)?.codecName },"
        assertTrue(
            "openWith must keep the production codec-reader default literal: $defaultReader",
            resolverSrc.contains(defaultReader),
        )

        val openStart = resolverSrc.indexOf("internal fun open(")
        require(openStart >= 0) { "function signature not found: internal fun open(" }
        // open() is an expression body; its text ends where the next function begins.
        val openEnd = resolverSrc.indexOf("internal fun openWith(", openStart)
        require(openEnd > openStart) { "open()'s end (next function) not found" }
        val openText = stripCommentLines(resolverSrc.substring(openStart, openEnd))
        assertFalse(
            "open() must pass no codecNameOf override: production runs the real default",
            openText.contains("codecNameOf"),
        )

        val factorySrc = readSource("heretical/session/HereticalSessionFactory.kt")
        val joints = listOf(
            "HereticalDecodeResolver.open(appContext, trackUri, request.mime)",
            "catch (e: HereticalDecodedDsdRefusedException)",
            "return BuildResult.Failed(RejectionReason.DECODED_DSD_REFUSED)",
            "if (decodeResult == null)",
        )
        var previous = -1
        for (joint in joints) {
            val at = factorySrc.indexOf(joint)
            assertTrue("the session factory must contain: $joint", at >= 0)
            assertTrue(
                "the session factory's joints must appear in order; '$joint' (at $at) must " +
                    "follow the previous joint (at $previous)",
                at > previous,
            )
            previous = at
        }
    }

    /**
     * TA1 (what tested): Pins the heretical host witness's structural opt-in against the real
     *   sources, because the JVM cannot run the service. (1) The brace-balanced body of
     *   `PlaybackService.probeActiveDsdWitness` contains `rethrowStructuralReject = true`, a
     *   `catch (e: ` + `DsdStructuralRejectException)` arm, and a
     *   `HereticalDsdWitness.ContainerRefused(` construction, with the typed catch placed before
     *   the generic `catch (e: Exception)` backstop. (2) In `HereticalSessionFactory.kt`, the body
     *   of `buildAudioSource` carries `RejectionReason.DSD_CONTAINER_REFUSED` at an index BEFORE
     *   `HereticalDecodeResolver.open(` (index order on the function body).
     *
     * TA2 (user-observable): A DSD file with a damaged container, played in the
     *   processing-active mode, is refused with the explanation that the Engine could not accept
     *   the file's container, before the phone's decoders touch it. If this protection were
     *   lost, the listener would be told the file proved to be DSD only once a decoder opened
     *   it - an account that is false, because the Engine knew from the file's own header.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue G3-C (ruling F-G3-4) and Charter
     *   section XI.1: the heretical host witness mirrors the USB lane's typed door
     *   (`rethrowStructuralReject`, Cure B) and the refusal precedes every decoder open. The
     *   service cannot run on the JVM, so a source pin (WL-PIN-1) is the available leg; the
     *   behavioural leg lives in `HereticalSessionFactoryContainerRefusedTest`.
     */
    @Test
    fun `the heretical host witness opts into the structural refusal`() {
        val service = readSource("service/PlaybackService.kt")
        val probe = functionBody(service, "private fun probeActiveDsdWitness(")
        assertTrue(
            "the host witness must opt into the structural refusal",
            probe.contains("rethrowStructuralReject = true"),
        )
        val typedCatch = "catch (e: " + "com.voxmachinaaudio.player.audio.dsd.DsdStructuralRejectException)"
        assertTrue(
            "the host witness must catch the parser's typed structural-reject exception",
            probe.contains(typedCatch),
        )
        assertTrue(
            "the host witness must construct the ContainerRefused outcome",
            probe.contains("HereticalDsdWitness.ContainerRefused("),
        )
        val genericCatch = probe.indexOf("catch (e: Exception)")
        assertTrue("the host witness must keep its generic backstop", genericCatch >= 0)
        assertTrue(
            "the typed catch must precede the generic backstop: arms are evaluated in order",
            probe.indexOf(typedCatch) in 0 until genericCatch,
        )

        val factory = functionBody(
            readSource("heretical/session/HereticalSessionFactory.kt"),
            "private fun buildAudioSource(",
            bodyOpener = "): BuildResult {",
        )
        val refusal = factory.indexOf("RejectionReason.DSD_CONTAINER_REFUSED")
        val decoderOpen = factory.indexOf("HereticalDecodeResolver.open(")
        assertTrue("buildAudioSource must return the container refusal", refusal >= 0)
        assertTrue("buildAudioSource must still reach the decoder open", decoderOpen >= 0)
        assertTrue(
            "the container refusal (at $refusal) must precede the decoder open (at $decoderOpen)",
            refusal < decoderOpen,
        )
    }

    /**
     * TA1 (what tested): Reads the one-file orchestrator's source from its local-branch
     *   `probeFormat` call onward and asserts a `catch (e: DecodedDsdRefusedException)` arm appears, and
     *   appears at an earlier position than the first `catch (e: Exception)` arm after it.
     *
     * TA2 (user-observable): A local DSD that only a decoder can reveal reaches the listener as
     *   the DSD explanation card, not as the ordinary "Couldn't decode this track." failure. The
     *   specific explanation must be chosen before the general one; were the general one chosen
     *   first, the listener would see the wrong card.
     *
     * TA3 (semantics): Preserves Rite of the Doubted Tongue INV-DT-7 and ruling F-G3-1 (the typed
     *   arm is the typed door to the DSD-container refusal), by pinning the ordering that Kotlin's
     *   in-order catch evaluation makes load-bearing.
     */
    @Test
    fun `the local probe catches the decoded DSD refusal before the generic catch`() {
        val src = readSource("engine/workflow/OneFilePlaybackOrchestrator.kt")
        val localBranch = src.indexOf("val format = resolver.probeFormat(req.uriString, req.displayName)")
        assertTrue("the probe's local-branch probeFormat call must exist", localBranch >= 0)
        val typed = src.indexOf("catch (e: DecodedDsdRefusedException)", localBranch)
        val generic = src.indexOf("catch (e: Exception)", localBranch)
        assertTrue("the local probe must catch the typed marker", typed >= 0)
        assertTrue("the local probe must keep its generic catch", generic >= 0)
        assertTrue(
            "the typed catch (at $typed) must precede the generic catch (at $generic): arms are " +
                "evaluated in order",
            typed < generic,
        )
    }

    private fun stripCommentLines(text: String): String =
        text.lineSequence().joinToString("\n") { line ->
            val trimmed = line.trimStart()
            if (trimmed.startsWith("*") || trimmed.startsWith("//") || trimmed.startsWith("/*")) "" else line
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
     * Extracts the brace-balanced body of the first function matching [signaturePrefix].
     * [bodyOpener], when given, is the text ending in the body's opening brace - needed when the
     * parameter list itself holds lambda defaults whose braces would be mistaken for the body.
     */
    private fun functionBody(src: String, signaturePrefix: String, bodyOpener: String? = null): String {
        val start = src.indexOf(signaturePrefix)
        require(start >= 0) { "function signature not found: $signaturePrefix" }
        val braceOpen = if (bodyOpener == null) {
            src.indexOf('{', start)
        } else {
            val opener = src.indexOf(bodyOpener, start)
            require(opener >= 0) { "body opener not found after signature: $signaturePrefix" }
            opener + bodyOpener.length - 1
        }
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
