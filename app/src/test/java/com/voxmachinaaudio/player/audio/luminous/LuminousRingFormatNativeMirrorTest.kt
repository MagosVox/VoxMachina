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

package com.voxmachinaaudio.player.audio.luminous

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import com.voxmachinaaudio.player.heretical.native.NativeLuminousBridge
import org.junit.Test
import java.io.File

/**
 * Rite of the Luminous Immersion G1 -- the seam between the native ring's copy-out layout and the Kotlin reader that decodes it.
 *
 * Source-structural (the repo's precedent for native/Kotlin ABI pins, e.g. TruthfulTierSharingModeAbiTest): the numbers are parsed
 * out of `luminous_ring.h` (the source of truth) and compared with [LuminousRingFormat]. A divergence means the reader would
 * decode native bytes at the wrong offsets, which no JVM test with a modelled ring could ever see.
 *
 * Parsing rules (derived from the header's documented layout, not from the Kotlin side): `entry::` is a sequential enum of 4-byte
 * words starting at `kInfo = 0`; `copy_off::` carries explicit byte offsets; constants are `constexpr ... kName = value;`.
 */
class LuminousRingFormatNativeMirrorTest {

    private val header: String by lazy {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        var found: File? = null
        while (dir != null && found == null) {
            for (rel in listOf("app/src/main/cpp/luminous_ring.h", "src/main/cpp/luminous_ring.h")) {
                val f = File(dir, rel)
                if (f.exists()) { found = f; break }
            }
            dir = dir.parentFile
        }
        (found ?: throw IllegalStateException("luminous_ring.h not found")).readText()
    }

    private fun constant(name: String): Long {
        val m = Regex("""\b$name\s*=\s*([0-9'x]+)\s*;""").find(header) ?: throw IllegalStateException("constant $name not found")
        return m.groupValues[1].replace("'", "").let { if (it.startsWith("0x")) it.substring(2).toLong(16) else it.toLong() }
    }

    private fun block(startMarker: String): String {
        val s = header.indexOf(startMarker)
        require(s >= 0) { "marker $startMarker not found" }
        val open = header.indexOf('{', s)
        val close = header.indexOf("};", open)
        return header.substring(open + 1, close)
    }

    private fun enumIndexed(blockText: String): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        var i = 0
        for (raw in blockText.lines()) {
            val line = raw.substringBefore("//").trim().trimEnd(',')
            if (line.isEmpty()) continue
            val m = Regex("""^(k\w+)(\s*=\s*(\d+))?$""").find(line) ?: continue
            if (m.groupValues[3].isNotEmpty()) i = m.groupValues[3].toInt()
            out[m.groupValues[1]] = i
            i++
        }
        return out
    }

    private fun enumExplicit(blockText: String): Map<String, Int> {
        val out = linkedMapOf<String, Int>()
        for (raw in blockText.lines()) {
            val m = Regex("""^\s*(k\w+)\s*=\s*(0x[0-9a-fA-F]+|\d+)""").find(raw.substringBefore("//").let { raw }) ?: continue
            val v = m.groupValues[2]
            out[m.groupValues[1]] = if (v.startsWith("0x")) v.substring(2).toInt(16) else v.toInt()
        }
        return out
    }

    /**
     * TA1 (what tested): compares the scalar constants (format version, header and entry sizes, slice span, lease) between
     *   `luminous_ring.h` and [LuminousRingFormat].
     * TA2 (user-observable): the live waveform and the 500 ms lease behave the same on both sides of the JNI boundary; a skewed
     *   constant would draw the stage at the wrong time scale or let the audio thread disarm while the screen is reading.
     * TA3 (semantics): campaign section 5.1 "The entry, fixed whole at G1"; L10 Timing (a fixed time span); Arm by lease (500 ms).
     */
    @Test
    fun scalar_constants_agree_with_the_native_header() {
        assertEquals(constant("kFormatVersion").toInt(), LuminousRingFormat.FORMAT_VERSION)
        assertEquals(constant("kCopyHeaderBytes").toInt(), LuminousRingFormat.HEADER_BYTES)
        assertEquals((constant("kEntryWords") * 4).toInt(), LuminousRingFormat.ENTRY_BYTES)
        assertEquals(constant("kScreenMillis") * 1000 / constant("kScreenPoints"), LuminousRingFormat.SLICE_MICROS)   // kSliceMicros is derived in the header
        assertEquals(constant("kScreenMillis"), LuminousRingFormat.SCREEN_MILLIS)
        assertEquals(constant("kScreenPoints"), LuminousRingFormat.SCREEN_POINTS)
        assertEquals(constant("kRingCapacity").toInt(), LuminousRingFormat.RING_CAPACITY)
        assertEquals("a point is the screen span over the point count", 125L, LuminousRingFormat.SCREEN_MILLIS * 1000 / LuminousRingFormat.SCREEN_POINTS)
        assertEquals(constant("kLeaseNs"), LuminousRingFormat.LEASE_NS)
    }

    /**
     * TA1 (what tested): the entry word indices (sequential enum, 4 bytes each) times 4 equal the Kotlin entry byte offsets for
     *   every field (epoch, stamp, span, min/max, RMS, side RMS, zero-crossings, full-scale count, DSD meta).
     * TA2 (user-observable): the stage reads each point's true min/max and RMS rather than another field's bytes.
     * TA3 (semantics): section 5.1 entry fields, fixed whole at G1 so G2 only fills them.
     */
    @Test
    fun entry_field_offsets_agree_with_the_native_header() {
        val w = enumIndexed(block("namespace entry"))
        fun off(n: String) = (w[n] ?: error("entry::$n missing")) * 4
        assertEquals(off("kInfo"), LuminousRingFormat.E_INFO)
        assertEquals(off("kEpoch"), LuminousRingFormat.E_EPOCH)
        assertEquals(off("kStampLo"), LuminousRingFormat.E_STAMP)
        assertEquals(off("kStampHi"), LuminousRingFormat.E_STAMP + 4)
        assertEquals(off("kSpanFrames"), LuminousRingFormat.E_SPAN)
        assertEquals(off("kMinL"), LuminousRingFormat.E_MIN_L)
        assertEquals(off("kMaxL"), LuminousRingFormat.E_MAX_L)
        assertEquals(off("kMinR"), LuminousRingFormat.E_MIN_R)
        assertEquals(off("kMaxR"), LuminousRingFormat.E_MAX_R)
        assertEquals(off("kSumSqL"), LuminousRingFormat.E_SUMSQ_L)
        assertEquals(off("kSumSqR"), LuminousRingFormat.E_SUMSQ_R)
        assertEquals(off("kSumSqSide"), LuminousRingFormat.E_SUMSQ_SIDE)
        assertEquals(off("kZeroCross"), LuminousRingFormat.E_ZERO_CROSS)
        assertEquals(off("kFullScaleCount"), LuminousRingFormat.E_FULL_SCALE_COUNT)
        assertEquals(off("kDsdMeta"), LuminousRingFormat.E_DSD_META)
        assertEquals(off("kReserved"), LuminousRingFormat.E_RESERVED)
        assertEquals("sixteen 4-byte words", 16, w.size)
    }

    /**
     * TA1 (what tested): the copy-out header's byte offsets (`copy_off::`), the copy flags, the entry flags, the route, mode and
     *   presentation-kind enums in the native header equal the Kotlin constants.
     * TA2 (user-observable): the full-scale ring lights for full-scale flags, the epoch and the lap/placement state reach the
     *   stage intact; a swapped flag bit would light the ring for the wrong reason or never.
     * TA3 (semantics): L10 Full scale (flags carry exact full scale); section 5.1 Epoch and Placement fields.
     */
    @Test
    fun header_offsets_flags_and_enums_agree_with_the_native_header() {
        val h = enumExplicit(block("namespace copy_off"))
        fun ho(n: String) = h[n] ?: error("copy_off::$n missing")
        assertEquals(ho("kVersion"), LuminousRingFormat.H_VERSION)
        assertEquals(ho("kEntryCount"), LuminousRingFormat.H_ENTRY_COUNT)
        assertEquals(ho("kFlags"), LuminousRingFormat.H_FLAGS)
        assertEquals(ho("kEpoch"), LuminousRingFormat.H_EPOCH)
        assertEquals(ho("kNextSeq"), LuminousRingFormat.H_NEXT_SEQ)
        assertEquals(ho("kHeadSeq"), LuminousRingFormat.H_HEAD_SEQ)
        assertEquals(ho("kOwnerToken"), LuminousRingFormat.H_OWNER_TOKEN)
        assertEquals(ho("kOwnerRoute"), LuminousRingFormat.H_OWNER_ROUTE)
        assertEquals(ho("kPresEpoch"), LuminousRingFormat.H_PRES_EPOCH)
        assertEquals(ho("kPresKind"), LuminousRingFormat.H_PRES_KIND)
        assertEquals(ho("kPresPlaying"), LuminousRingFormat.H_PRES_PLAYING)
        assertEquals(ho("kPresRoute"), LuminousRingFormat.H_PRES_ROUTE)
        assertEquals(ho("kPresValid"), LuminousRingFormat.H_PRES_VALID)
        assertEquals(ho("kPresSps"), LuminousRingFormat.H_PRES_SPS)
        assertEquals(ho("kPresHeardStamp"), LuminousRingFormat.H_PRES_HEARD_STAMP)
        assertEquals(ho("kPresAtNs"), LuminousRingFormat.H_PRES_AT_NS)
        assertEquals(ho("kCopiedAtNs"), LuminousRingFormat.H_COPIED_AT_NS)

        val cf = enumExplicit(block("enum CopyFlags"))
        assertEquals(cf["kCopyLapped"], LuminousRingFormat.COPY_LAPPED)
        assertEquals(cf["kCopyPresentationValid"], LuminousRingFormat.COPY_PRESENTATION_VALID)
        assertEquals(cf["kCopyOwned"], LuminousRingFormat.COPY_OWNED)
        assertEquals(cf["kCopyArmedByThisCall"], LuminousRingFormat.COPY_ARMED_BY_THIS_CALL)

        val ef = enumExplicit(block("enum EntryFlags"))
        assertEquals(ef["kFsPosL"], LuminousRingFormat.FLAG_FS_POS_L)
        assertEquals(ef["kFsNegL"], LuminousRingFormat.FLAG_FS_NEG_L)
        assertEquals(ef["kFsPosR"], LuminousRingFormat.FLAG_FS_POS_R)
        assertEquals(ef["kFsNegR"], LuminousRingFormat.FLAG_FS_NEG_R)
        assertEquals(ef["kEntryPartial"], LuminousRingFormat.FLAG_PARTIAL)

        val route = enumExplicit(block("enum Route"))
        assertEquals(route["kRouteUsb"], LuminousRingFormat.ROUTE_USB)
        assertEquals(route["kRouteAAudio"], LuminousRingFormat.ROUTE_AAUDIO)
        assertEquals(route["kRouteAudioTrack"], LuminousRingFormat.ROUTE_AUDIO_TRACK)
        val mode = enumExplicit(block("enum Mode"))
        assertEquals(mode["kModeDsdNative"], LuminousRingFormat.MODE_DSD_NATIVE)
        assertEquals(mode["kModeDsdDop"], LuminousRingFormat.MODE_DSD_DOP)
        assertEquals(mode["kModeDsdByte"], LuminousRingFormat.MODE_DSD_BYTE)
        val pk = enumExplicit(block("enum PresentationKind"))
        assertEquals(pk["kPresentationTimestamp"], LuminousRingFormat.PRESENTATION_TIMESTAMP)
        assertEquals(pk["kPresentationHead"], LuminousRingFormat.PRESENTATION_HEAD)
        assertEquals(pk["kPresentationWire"], LuminousRingFormat.PRESENTATION_WIRE)
        assertTrue(h.isNotEmpty() && cf.isNotEmpty() && ef.isNotEmpty())
    }

    /**
     * TA1 (what tested): the HERETICAL producer bridge's constants (`heretical.native.NativeLuminousBridge`: ROUTE_AUDIO_TRACK and
     *   the KIND_* sample containers) equal the native header's `Route` and `SampleKind` enums. The bridge's presentation
     *   constants no longer exist (placement is decided natively); the reader-side PRESENTATION_* are pinned above.
     * TA2 (user-observable): an AudioTrack session's samples are reduced as the container they really are (16-bit as 16-bit, not
     *   as float), and its points carry the AudioTrack route; a skewed id would draw noise.
     * TA3 (semantics): campaign section 5.1 Layering (heretical code imports no `audio.*`, so its mirror must be pinned to the
     *   native source of truth) and the entry format fixed whole at G1. The constants are compile-time `const val`s: reading them
     *   does not load the native library.
     */
    @Test
    fun heretical_bridge_constants_agree_with_the_native_header() {
        val route = enumExplicit(block("enum Route"))
        assertEquals(route["kRouteAudioTrack"], NativeLuminousBridge.ROUTE_AUDIO_TRACK)
        val kind = enumExplicit(block("enum SampleKind"))
        assertEquals(kind["kS16"], NativeLuminousBridge.KIND_S16)
        assertEquals(kind["kS24Packed"], NativeLuminousBridge.KIND_S24_PACKED)
        assertEquals(kind["kS32"], NativeLuminousBridge.KIND_S32)
        assertEquals(kind["kF32"], NativeLuminousBridge.KIND_F32)
        assertEquals(kind["kDsdByte"], NativeLuminousBridge.KIND_DSD_BYTE)
        assertEquals("the DSD kinds follow the PCM kinds", listOf(5, 6, 7), listOf(kind["kDsdNative"], kind["kDsdDop"], kind["kDsdByte"]))
    }
}
