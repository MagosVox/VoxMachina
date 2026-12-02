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

package com.voxmachinaaudio.player.audio.dsd

import com.voxmachinaaudio.player.heretical.dsd.DsdToPcmSource as HereticalDsdToPcmSource
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.lang.reflect.Modifier

/**
 * Rite of the Unfolded Descent, G2-A: the host-side SEAM fences of the DSD decimator lanes (all read the source tree as text and skip LOUDLY when it is not on disk):
 *  - I8 twin parity: the two `DsdToPcmSource` twins, the two bridges, the seam interface and the refusal exceptions are equal after normalising package, imports and comments;
 *  - DSD_REFILL_BYTES (the bench harness chunk) equals the Kotlin chunk `readChunkBytesPerChannel`, on both lanes;
 *  - the Kotlin `external` declarations of both bridges are exactly the JNI entries of `dsd_decimator_jni.cpp` of each lane, with the G2 signatures;
 *  - the deletions (filterTaps, the ratio-only create, the 44100 default) are gone from the Kotlin and the JNI.
 *
 * Models [ResamplerBridgeExportsTest][com.voxmachinaaudio.player.audio.ResamplerBridgeExportsTest]. No peer code (L7). Each test carries TA1, TA2, TA3 per Doctrine/test_attestation_charter.md.
 */
class DsdLaneSeamsTest {

    private fun repoFile(vararg rels: String): File? {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        repeat(6) {
            for (rel in rels) {
                val f = File(dir, rel)
                if (f.isFile) return f
            }
            dir = dir?.parentFile
        }
        return null
    }

    private val base = "app/src/main/java/com/voxmachinaaudio/player"

    private fun lane(name: String): Pair<String, String>? {
        val e = repoFile("$base/audio/dsd/$name.kt") ?: return null
        val h = repoFile("$base/heretical/dsd/$name.kt") ?: return null
        return e.readText() to h.readText()
    }

    private fun stripComments(text: String): String =
        text.replace(Regex("/\\*.*?\\*/", RegexOption.DOT_MATCHES_ALL), "").replace(Regex("//[^\n]*"), "")

    /** Package, imports and comments removed; lane package segments folded; whitespace collapsed. */
    private fun normalised(text: String): String = stripComments(text).lines()
        .filter { l -> !l.trim().startsWith("package ") && !l.trim().startsWith("import ") }
        .joinToString("\n")
        .replace("player.heretical.", "player.")
        .replace("player.audio.", "player.")
        .replace(Regex("\\s+"), " ").trim()

    private fun skip(what: String) = println("SKIPPED LOUDLY: $what not on disk from ${System.getProperty("user.dir")}")

    // TA1: (G2-B: DsdToPcmSource.kt left this list for its declared join divergence, next test; ClampedDsdByteReader.kt joined it) for DsdDecimatorBridge.kt, DsdDecimator.kt, DsdDecimatorRefusals.kt and ClampedDsdByteReader.kt, reads the engine and the heretical file, removes package/import lines and every comment, folds the
    //      lane package segments, collapses whitespace, and asserts the two texts are EQUAL (no divergence row exists, so none is allowed). POSITIVE CONTROL: the same normalisation of a copy with one planted
    //      code change (trim re-armed with `+ 1`) is NOT equal to the original.
    // TA2: a fix made in one lane and forgotten in the other is the way a bit-perfect session and a processing-active session come to play the same file differently (one with a clipped tail, one without).
    // TA3: Rite of the Unfolded Descent I8 (lane parity: the two DsdToPcmSource twins and the two bridges are equal by test or each divergence is a committed row); Wayward Rite complete-segregation
    //      (two lanes, one set; the MIRROR comment is documentation, this is the enforcement).
    @Test
    fun `the two lanes carry the same DSD source seam bridge and refusals`() {
        val sample = lane("DsdToPcmSource")
        if (sample == null) { skip("the DSD lane sources"); return }
        val planted = sample.first.replace("trimRemaining = decimator.leadingTrimFrames", "trimRemaining = decimator.leadingTrimFrames + 1")
        assertTrue("the planted change must be present", planted != sample.first)
        assertFalse("the normalised comparison must see a planted change", normalised(planted) == normalised(sample.first))

        // G2-B: DsdToPcmSource is NO LONGER in this list: it carries the engine's declared divergence (the join machinery),
        // pinned by `the engine DSD source carries the declared join divergence and the heretical twin none` below. The
        // clamp adapter (G2-B, "Decimator path now") is a byte-identical twin on both lanes and joins the list.
        for (name in listOf("DsdDecimatorBridge", "DsdDecimator", "DsdDecimatorRefusals", "ClampedDsdByteReader")) {
            val (engine, heretical) = lane(name) ?: run { skip(name); return }
            assertEquals("$name: engine and heretical lanes diverge (fix both, or commit a divergence row)", normalised(engine), normalised(heretical))
        }
    }

    private val joinTokens = listOf("holdPermitted", "crossHold", "endHold", "takeBoundary", "isHolding", "holdCanCross", "joinFloorFrames", "deliveredFrames")

    /** The text of the function whose declaration line starts with [signature], through its matching closing brace; null when absent. */
    private fun functionBody(code: String, signature: String): String? {
        val at = code.indexOf(signature)
        if (at < 0) return null
        val open = code.indexOf('{', at)
        if (open < 0) return null
        var depth = 0
        for (i in open until code.length) {
            if (code[i] == '{') depth++
            if (code[i] == '}' && --depth == 0) return code.substring(at, i + 1)
        }
        return null
    }

    // TA1: DECLARED DIVERGENCE of the heretical twin (the I12 twin map row for G2-B). Reads engine and heretical DsdToPcmSource.kt with comments stripped and asserts: the engine file carries every join token
    //      (holdPermitted, crossHold, endHold, takeBoundary, isHolding, holdCanCross, joinFloorFrames, deliveredFrames; the write-only joinReadFailure was cut at the G2-B cure) and the heretical file carries NONE of them (G2-B is ENGINE-LANE ONLY: the heretical lane has
    //      no DSD gapless prewarm, no HOLD, no crossing); the heretical class has no constructor parameter of type Boolean (reflection: it cannot be told to hold) and no public join method; and the stream-shape
    //      routines both lanes still share are IDENTICAL after normalisation: flushTail() and discardLeadingTrim() (the trim and the flush are one law on two lanes). POSITIVE CONTROL: the normalised comparison sees a planted
    //      change to flushTail.
    // TA2: a processing-active (heretical) session plays DSD exactly as before G2-B: no track-end stall waiting for a successor, no half-held filter; and the gapless join exists only where the engine can stage a continuation.
    //      A fix to the flush or the trim made on one lane and forgotten on the other is caught.
    // TA3: Rite of the Unfolded Descent I8 (lane parity is equal by test or each divergence is a committed row) with the G2-B Scrutator pre-fab ruling "G2-B is ENGINE-LANE ONLY ... I8 holds by a declared twin-map row"; contract
    //      11.10 item 4 ("The heretical twin and the loudness lane never enter HOLD, by construction and by test").
    @Test
    fun `the engine DSD source carries the declared join divergence and the heretical twin none`() {
        val (engineText, hereticalText) = lane("DsdToPcmSource") ?: run { skip("the DSD lane sources"); return }
        val engine = stripComments(engineText)
        val heretical = stripComments(hereticalText)
        for (token in joinTokens) {
            assertTrue("the engine DsdToPcmSource lost the join token $token", engine.contains(token))
            assertFalse("the heretical DsdToPcmSource must not carry the join token $token (G2-B is engine-lane only)", heretical.contains(token))
        }
        val ctors = HereticalDsdToPcmSource::class.java.declaredConstructors.filter { !it.isSynthetic }
        assertTrue(ctors.isNotEmpty())
        for (c in ctors) assertFalse("the heretical constructor takes a Boolean (a hold switch): ${c}", c.parameterTypes.any { it == java.lang.Boolean.TYPE })
        val joinMethods = HereticalDsdToPcmSource::class.java.declaredMethods.map { it.name }.filter { n -> joinTokens.any { n.contains(it, ignoreCase = true) } }
        assertEquals("no join method on the heretical class", emptyList<String>(), joinMethods)

        for (signature in listOf("private fun flushTail(): Boolean", "private fun discardLeadingTrim()")) {
            val e = functionBody(engine, signature)
            val h = functionBody(heretical, signature)
            assertTrue("$signature not found in the engine source", e != null)
            assertTrue("$signature not found in the heretical source", h != null)
            assertEquals("$signature differs between the lanes", normalised(e!!), normalised(h!!))
        }
        val flush = functionBody(engine, "private fun flushTail(): Boolean")!!
        assertFalse("the normalised comparison must see a planted change", normalised(flush) == normalised(flush.replace("flushed <= 0", "flushed < 0")))
    }

    // TA1: asserts DSD_REFILL_BYTES in tools/resampler_bench/src/dsd_refill.h (parsed from the text) equals DsdToPcmSource.readChunkBytesPerChannel of the engine lane AND of the heretical lane (reflection
    //      on the companion constant is not needed: the constants are compile-time and read directly). POSITIVE CONTROL: the parser finds 4096 in a planted line and does not find it in a commented one.
    // TA2: the bench that proves the decimator's quality and cost (the figures behind "superior to the peers") measures the chunk the app really feeds it; a drift would let the published figures describe a
    //      different program than the one that plays.
    // TA3: Rite of the Unfolded Descent I1/I11 (the figures are of the shipped decimator), Scrutator G1 P2 ("tie the harness chunk to DSD_REFILL_BYTES with a parity test").
    @Test
    fun `the bench refill chunk equals the Kotlin chunk on both lanes`() {
        val header = repoFile("tools/resampler_bench/src/dsd_refill.h")
        if (header == null) { skip("tools/resampler_bench/src/dsd_refill.h"); return }
        val parse = { text: String -> Regex("""constexpr\s+std::size_t\s+DSD_REFILL_BYTES\s*=\s*(\d+)\s*;""").find(stripComments(text))?.groupValues?.get(1)?.toInt() }
        assertEquals(4096, parse("constexpr std::size_t DSD_REFILL_BYTES = 4096;"))
        assertEquals(null, parse("// constexpr std::size_t DSD_REFILL_BYTES = 4096;"))
        val bench = parse(header.readText())
        assertEquals("DSD_REFILL_BYTES", DsdToPcmSource.readChunkBytesPerChannel, bench)
        assertEquals("DSD_REFILL_BYTES vs the heretical chunk", HereticalDsdToPcmSource.readChunkBytesPerChannel, bench)
    }

    private fun nativeSignatures(className: String): Map<String, List<String>> {
        val c = Class.forName(className, false, javaClass.classLoader)   // initialize = false: no library load
        return c.declaredMethods.filter { Modifier.isNative(it.modifiers) }.associate { m -> m.name to (m.parameterTypes.map { it.simpleName } + m.returnType.simpleName) }
    }

    private fun exportsOf(code: String, lanePrefix: String): Set<String> =
        Regex(Regex.escape(lanePrefix) + "(native\\w+)\\(").findAll(code).map { it.groupValues[1] }.toSet()

    private val bridges = mapOf(
        "com.voxmachinaaudio.player.audio.dsd.DsdDecimatorBridge" to "Java_com_voxmachinaaudio_player_audio_dsd_DsdDecimatorBridge_",
        "com.voxmachinaaudio.player.heretical.dsd.DsdDecimatorBridge" to "Java_com_voxmachinaaudio_player_heretical_dsd_DsdDecimatorBridge_",
    )

    // TA1: for each lane, the set of Kotlin `external` methods of DsdDecimatorBridge (reflection, class not initialised) equals the set of JNIEXPORT definitions of that lane in dsd_decimator_jni.cpp
    //      (comments stripped), and equals the nine natives of the G2 surface (nativeCreateForRates, nativeRefusalForRates, nativeDestroy, nativeProcess, nativeFlush, nativeFramesFor,
    //      nativeLeadingTrimFrames, nativeReset, nativeDsdBytesPerOutputFrame); the legacy ratio-only nativeCreate is on neither side. POSITIVE CONTROL: the scanner finds a planted
    //      `nativeCreate` export and ignores one inside a comment.
    // TA2: a Kotlin declaration with no native definition throws UnsatisfiedLinkError on the first DSD track a listener plays (the track will not start); a native export nobody calls is a live entry into
    //      decimator state, and the retired ratio-only create is a way to build a decimator for a pairing no plan was designed for.
    // TA3: Rite of the Unfolded Descent G2-A "Exports and signatures on both lanes" and "legacy nativeCreate deleted"; I8 (two lanes, one set); the ResamplerBridgeExportsTest precedent.
    @Test
    fun `both bridges declare exactly the natives the C++ defines and not the legacy create`() {
        val jni = repoFile("app/src/main/cpp/dsd_decimator_jni.cpp")
        if (jni == null) { skip("dsd_decimator_jni.cpp"); return }
        val planted = "JNIEXPORT jlong JNICALL\nJava_x_B_nativeCreate(JNIEnv* e) {}\n// Java_x_B_nativeCreateForRates(\n"
        assertEquals(setOf("nativeCreate"), exportsOf(stripComments(planted), "Java_x_B_"))
        val code = stripComments(jni.readText())
        val expected = setOf(
            "nativeCreateForRates", "nativeRefusalForRates", "nativeDestroy", "nativeProcess", "nativeFlush",
            "nativeFramesFor", "nativeLeadingTrimFrames", "nativeReset", "nativeDsdBytesPerOutputFrame",
        )
        for ((cls, prefix) in bridges) {
            val declared = nativeSignatures(cls).keys
            assertEquals("$cls: Kotlin externals vs C++ definitions", exportsOf(code, prefix), declared)
            assertEquals("$cls: the G2 native surface", expected, declared)
            assertFalse("$cls still declares the legacy nativeCreate", "nativeCreate" in declared)
        }
    }

    // TA1: by reflection asserts the exact parameter and return types of every external of both bridges (create(int,int,int)->long; refusal(int,int,int)->int; destroy(long); process(long,byte[],int,float[],int)->int;
    //      flush(long,float[],int)->int; framesFor(long,int)->int; leadingTrim(long)->int; reset(long); bytesPerFrame(long)->int); a Kotlin external of a changed arity is a different JNI
    //      symbol that fails to resolve at the first call.
    // TA2: a declaration left on a changed arity throws UnsatisfiedLinkError on the listener's first DSD track.
    // TA3: Rite of the Unfolded Descent G2-A exports and signatures; I8; ResamplerBridgeExportsTest 'carry the G1-B signatures'.
    @Test
    fun `both bridges carry the G2 native signatures`() {
        val want = mapOf(
            "nativeCreateForRates" to listOf("int", "int", "int", "long"),
            "nativeRefusalForRates" to listOf("int", "int", "int", "int"),
            "nativeDestroy" to listOf("long", "void"),
            "nativeProcess" to listOf("long", "byte[]", "int", "float[]", "int", "int"),
            "nativeFlush" to listOf("long", "float[]", "int", "int"),
            "nativeFramesFor" to listOf("long", "int", "int"),
            "nativeLeadingTrimFrames" to listOf("long", "int"),
            "nativeReset" to listOf("long", "void"),
            "nativeDsdBytesPerOutputFrame" to listOf("long", "int"),
        )
        for (cls in bridges.keys) assertEquals("$cls: signatures", want, nativeSignatures(cls))
    }

    // TA1: scans the Kotlin sources of both lanes (DsdToPcmSource, DsdDecimatorBridge, DsdDecimator) with comments stripped and asserts none of `filterTaps`, `nativeCreate(` (the ratio-only create),
    //      `decimationRatio:` as a bridge parameter, or a `= 44100` default remains. POSITIVE CONTROL: the scan finds them in a planted copy.
    // TA2: no DSD file can be decimated through a knob that is not the generated plan, or played at a silently chosen 44.1 kHz.
    // TA3: Rite of the Unfolded Descent G2-A "Deletions: filterTaps, the legacy constructor, legacy nativeCreate and the 44100 default"; I4 (nothing is designed at runtime).
    @Test
    fun `the deleted knobs are gone from both lanes`() {
        val forbidden = Regex("""filterTaps|\bnativeCreate\s*\(|decimationRatio\s*:|=\s*44100\b|=\s*44_100\b""")
        val plantedHits = forbidden.findAll("val x = nativeCreate(a); filterTaps: Int; targetOutputRateHz: Int = 44100").count()
        assertTrue("the scan must see the planted knobs", plantedHits >= 3)
        for (name in listOf("DsdToPcmSource", "DsdDecimatorBridge", "DsdDecimator")) {
            val (engine, heretical) = lane(name) ?: run { skip(name); return }
            for ((label, text) in listOf("engine" to engine, "heretical" to heretical)) {
                val hits = forbidden.findAll(stripComments(text)).map { it.value }.toList()
                assertTrue("$label $name still carries a deleted knob: $hits", hits.isEmpty())
            }
        }
    }

    // TA1: asserts `heretical/dsd/BufferedDsdPcmPipeline.kt` is ABSENT from the tree while `audio/dsd/BufferedDsdPcmPipeline.kt` (the engine's producer) is present, and that no Kotlin file under
    //      `heretical/` (comments stripped) names `BufferedDsdPcmPipeline`. POSITIVE CONTROL: the name scan finds a planted use and ignores one inside a comment.
    // TA2: the heretical lane has no DSD gapless producer (G2-B is engine-lane only); a resurrected orphan copy would be a second, unfenced producer thread beside the engine's, holding a decimator no
    //      session owns.
    // TA3: Rite of the Unfolded Descent campaign close, the orphan heretical `BufferedDsdPcmPipeline` (Juris carried P2, cut by the Fabricator); I8 (the heretical twin map has no row for it).
    @Test
    fun `the orphan heretical BufferedDsdPcmPipeline stays deleted and the engine one stays`() {
        val engine = repoFile("$base/audio/dsd/BufferedDsdPcmPipeline.kt")
        if (engine == null) { skip("BufferedDsdPcmPipeline.kt"); return }
        assertTrue("the engine producer is present", engine.isFile)
        assertFalse("the heretical copy is back", File(engine.parentFile.parentFile.parentFile, "heretical/dsd/BufferedDsdPcmPipeline.kt").exists())
        val name = Regex("""\bBufferedDsdPcmPipeline\b""")
        assertEquals(1, name.findAll(stripComments("// BufferedDsdPcmPipeline in a comment\nval x = BufferedDsdPcmPipeline.wrap()")).count())
        val heretical = File(engine.parentFile.parentFile.parentFile, "heretical")
        val users = heretical.walkTopDown().filter { it.isFile && it.extension == "kt" && name.containsMatchIn(stripComments(it.readText())) }.map { it.name }.toList()
        assertEquals("a heretical file names BufferedDsdPcmPipeline", emptyList<String>(), users)
    }

    // ---- Widened parity (G2-B cure, Logis P2): the routines that carry the stream shape, equal OUTSIDE the declared join rows ----

    private fun squash(s: String) = s.replace(Regex("\\s+"), " ").trim()

    /** One declared join row of the engine source: a regex over the whitespace-squashed, comment-free body, and the text the heretical twin has in its place ("" = nothing). */
    private class JoinRow(val label: String, val engine: Regex, val hereticalText: String)

    private val readInterleavedRows = listOf(
        JoinRow("hold answers 0", Regex("""if \(holding\) return 0 """), ""),
        JoinRow("pending boundary answers 0", Regex("""if \(boundaryReached\) return 0 """), ""),
        JoinRow("the read is truncated at N_A", Regex("""val request = if \(boundaryAtFrames < 0L\) requestedFrames else minOf\(requestedFrames\.toLong\(\), boundaryAtFrames - delivered\)\.toInt\(\) """), ""),
        JoinRow("loop bound", Regex("""while \(framesWritten < request\)"""), "while (framesWritten < requestedFrames)"),
        JoinRow("copy bound", Regex("""minOf\(available, request - framesWritten\)"""), "minOf(available, requestedFrames - framesWritten)"),
        JoinRow("the refill verdict", Regex("""when \(readAndDecimate\(\)\) \{ Refill\.DATA -> Unit Refill\.EOF -> flushing = true Refill\.HOLD -> \{ holding = true break \} \}"""), "if (!readAndDecimate()) flushing = true"),
        JoinRow("the delivered count and the boundary", Regex("""delivered \+= framesWritten deliveredSnapshot = delivered if \(boundaryAtFrames >= 0L && delivered == boundaryAtFrames\) \{ boundaryReached = true if \(endAtBoundary\) _isExhausted = true \} """), ""),
    )

    private val readAndDecimateRows = listOf(
        JoinRow("the refill result type", Regex("""private fun readAndDecimate\(\): Refill"""), "private fun readAndDecimate(): Boolean"),
        JoinRow("the contained read failure", Regex("""val bytesPerChannel = try \{ dsdSource\.readBytes\(dsdBlockBuffer, readChunkBytesPerChannel\) \} catch \(e: Exception\) \{.*?return Refill\.EOF \}"""), "val bytesPerChannel = dsdSource.readBytes(dsdBlockBuffer, readChunkBytesPerChannel)"),
        JoinRow("the zero-byte read", Regex("""if \(bytesPerChannel <= 0\) return if \(holdPermitted && trimRemaining <= 0 && boundaryAtFrames < 0L\) Refill\.HOLD else Refill\.EOF"""), "if (bytesPerChannel <= 0) return false"),
        JoinRow("the refill result", Regex("""return Refill\.DATA"""), "return true"),
    )

    private val seekRows = listOf(
        JoinRow("the join state cleared by a seek", Regex("""holding = false boundaryAtFrames = -1L boundaryReached = false endAtBoundary = false """), ""),
        JoinRow("the delivered count restarts", Regex("""delivered = 0L deliveredSnapshot = 0L """), ""),
    )

    private val closeRows = listOf(
        JoinRow("the decimator close is a helper", Regex("""closeDecimator\(\)"""), "decimator.close()"),
        JoinRow("the byte source close is a helper", Regex("""closeByteSource\(\)"""), "dsdSource.close()"),
    )

    /** The engine body with every declared row replaced by its heretical text; null with the reason when a row is absent or ambiguous - a row that no longer matches is as loud as a drift. */
    private fun elided(engineBody: String, rows: List<JoinRow>): Pair<String?, String?> {
        var text = squash(engineBody)
        for (row in rows) {
            val hits = row.engine.findAll(text).count()
            if (hits != 1) return null to "row '${row.label}' matched $hits times (expected exactly 1)"
            text = row.engine.replace(text) { row.hereticalText + (if (row.hereticalText.isEmpty()) "" else " ") }
        }
        return squash(text) to null
    }

    // TA1: the routines of DsdToPcmSource that carry the STREAM SHAPE - readInterleaved, readAndDecimate and seekTo (the three the narrowed G2-B lane test no longer compared), plus flushTail, discardLeadingTrim and
    //      close - are equal between the engine and the heretical twin after comments and whitespace are removed, EXCEPT for the DECLARED join rows, each a named regex over the engine text with the text the twin has in its
    //      place (the hold and pending-boundary early returns, the N_A truncation of the read, the refill verdict, the delivered count and boundary, the contained read failure, the zero-byte read's HOLD, the join state cleared
    //      by a seek; and, for close, the two rows Rite of the Released Measure G3a (0c8e77229) introduced when it split the engine's close() so the loudness scanner can unblock a stalled read from another thread:
    //      the engine's closeDecimator() stands for the twin's decimator.close() and closeByteSource() for the twin's dsdSource.close(); the twin needs no helpers). A PIN in the same test asserts the engine's two helpers
    //      have exactly those one-line bodies, so the rows cannot hide a later divergence in what the helpers do. Each row must match EXACTLY ONCE (a vanished or doubled row fails loudly: the table cannot rot). POSITIVE CONTROLS on the real bodies: a planted change OUTSIDE the rows (the sample count of the
    //      PCM copy in readInterleaved; the decimator reset in seekTo; the room check and the bit-reversal mask in readAndDecimate; the trim subtraction) is NOT equal after elision, in the engine copy and in the
    //      heretical copy alike.
    // TA2: a fix to the way the DSD stream is read, decimated, trimmed, flushed or sought made on one lane and forgotten on the other is the way a bit-perfect session and a processing-active session come to play the same file
    //      differently; the join rows, which exist on one lane only, may not hide such a drift.
    // TA3: Rite of the Unfolded Descent I8 (lane parity is equal by test or each divergence is a committed row) and the G2-B Veritas Logis P2 ("widen DsdLaneSeamsTest parity so readInterleaved/readAndDecimate/seekTo drift
    //      outside the join rows is still caught"); the narrowed form kept only flushTail and discardLeadingTrim.
    @Test
    fun `the stream shape routines are equal between the lanes outside the declared join rows`() {
        val (engineText, hereticalText) = lane("DsdToPcmSource") ?: run { skip("the DSD lane sources"); return }
        val engine = stripComments(engineText)
        val heretical = stripComments(hereticalText)

        val cases = listOf(
            Triple("override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int", readInterleavedRows, "readInterleaved"),
            Triple("private fun readAndDecimate()", readAndDecimateRows, "readAndDecimate"),
            Triple("override fun seekTo(framePosition: Long)", seekRows, "seekTo"),
            Triple("private fun flushTail(): Boolean", emptyList<JoinRow>(), "flushTail"),
            Triple("private fun discardLeadingTrim()", emptyList<JoinRow>(), "discardLeadingTrim"),
            Triple("override fun close()", closeRows, "close"),
        )
        for ((signature, rows, name) in cases) {
            val e = functionBody(engine, signature) ?: error("$name not found in the engine source")
            val h = functionBody(heretical, signature) ?: error("$name not found in the heretical source")
            val (elidedEngine, problem) = elided(e, rows)
            assertTrue("$name: $problem", elidedEngine != null)
            // The rows rewrite the engine's readAndDecimate header to the twin's return type, so the headers compare equal as squashed text.
            assertEquals("$name differs between the lanes outside the declared join rows", squash(h), elidedEngine)
        }

        // THE PIN: the close rows stand for the helpers' bodies only while those bodies are exactly the twin's one-liners.
        assertEquals("closeDecimator body", "internal fun closeDecimator() { decimator.close() }", squash(functionBody(engine, "internal fun closeDecimator()") ?: error("closeDecimator not found in the engine source")))
        assertEquals("closeByteSource body", "internal fun closeByteSource() { dsdSource.close() }", squash(functionBody(engine, "internal fun closeByteSource()") ?: error("closeByteSource not found in the engine source")))

        // POSITIVE CONTROLS: drift outside the rows is seen, in either lane.
        val drifts = listOf(
            Triple("override fun readInterleaved(target: FloatArray, requestedFrames: Int): Int", readInterleavedRows, "val samplesToCopy = framesToCopy * channelCount" to "val samplesToCopy = framesToCopy * channelCount + 1"),
            Triple("override fun seekTo(framePosition: Long)", seekRows, "decimator.reset()" to "decimator.close()"),
            Triple("private fun readAndDecimate()", readAndDecimateRows, "check(room <= pcmBufferFrames)" to "check(room < pcmBufferFrames)"),
            Triple("private fun readAndDecimate()", readAndDecimateRows, "BIT_REVERSE[dsdBlockBuffer[i].toInt() and 0xFF]" to "BIT_REVERSE[dsdBlockBuffer[i].toInt() and 0x7F]"),
            Triple("private fun discardLeadingTrim()", emptyList<JoinRow>(), "trimRemaining -= drop" to "trimRemaining -= drop + 1"),
        )
        for ((signature, rows, change) in drifts) {
            val e = functionBody(engine, signature)!!
            val h = functionBody(heretical, signature)!!
            assertTrue("the planted text must exist in the engine body: ${change.first}", e.contains(change.first))
            assertTrue("the planted text must exist in the heretical body: ${change.first}", h.contains(change.first))
            val (plantedEngine, p1) = elided(e.replace(change.first, change.second), rows)
            assertTrue(p1, plantedEngine != null)
            assertFalse("an engine-side drift (${change.second}) must be seen", plantedEngine == squash(h))
            val (cleanEngine, p2) = elided(e, rows)
            assertTrue(p2, cleanEngine != null)
            assertFalse("a heretical-side drift (${change.second}) must be seen", cleanEngine == squash(h.replace(change.first, change.second)))
        }
    }
}
