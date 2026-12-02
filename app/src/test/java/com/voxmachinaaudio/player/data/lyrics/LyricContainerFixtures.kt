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

package com.voxmachinaaudio.player.data.lyrics

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Minimal synthesised audio containers carrying lyric tags — one builder per container the
 * G2 reach, identity and forceTail tests exercise (Rite of the Inscribed Verse). No audio is
 * committed; each container is just structured enough for its extractor's walker to admit it
 * and read its tag carrier. Layouts mirror the existing per-container extractor tests.
 */
internal object LyricContainerFixtures {

    // ── byte helpers ─────────────────────────────────────────────────────────

    private fun leU32(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(n).array()
    private fun leI64(n: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putLong(n).array()
    private fun beI16(n: Int): ByteArray = ByteBuffer.allocate(2).order(ByteOrder.BIG_ENDIAN).putShort(n.toShort()).array()
    private fun beI32(n: Int): ByteArray = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(n).array()
    private fun beI64(n: Long): ByteArray = ByteBuffer.allocate(8).order(ByteOrder.BIG_ENDIAN).putLong(n).array()
    private fun beU24(n: Int): ByteArray =
        byteArrayOf(((n shr 16) and 0xFF).toByte(), ((n shr 8) and 0xFF).toByte(), (n and 0xFF).toByte())
    private fun ascii(s: String): ByteArray = s.toByteArray(Charsets.US_ASCII)
    private fun cat(vararg parts: ByteArray): ByteArray = Id3TestTags.cat(*parts)

    // ── tag payloads ─────────────────────────────────────────────────────────

    /** A v2.3 ID3 tag: `TIT2` + `USLT` (and a `SYLT` when [withSylt]); [lyric] null omits the USLT. */
    fun id3(title: String = "ID3 Title", lyric: String? = "id3 lyric", withSylt: Boolean = false): ByteArray {
        var frames = Id3TestTags.frame23("TIT2", Id3TestTags.textBody(title))
        if (withSylt) {
            val units = listOf("Sy" to 0L, "lt\n" to 500L, "frame" to 1_500L)
            frames += Id3TestTags.frame23("SYLT", Id3TestTags.syltBody(Id3TestTags.ISO_8859_1, 2, 1, units))
        }
        if (lyric != null) frames += Id3TestTags.frame23("USLT", Id3TestTags.usltBody(Id3TestTags.ISO_8859_1, lyric))
        return Id3TestTags.tag(3, frames)
    }

    private fun vorbisEntries(entries: List<String>): ByteArray {
        val out = ByteArrayOutputStream()
        val vendor = "test".toByteArray(Charsets.UTF_8)
        out.write(leU32(vendor.size)); out.write(vendor); out.write(leU32(entries.size))
        for (e in entries) { val b = e.toByteArray(Charsets.UTF_8); out.write(leU32(b.size)); out.write(b) }
        return out.toByteArray()
    }

    /** One APEv2 UTF-8 text item. */
    fun apeTextItem(key: String, value: String): ByteArray {
        val v = value.toByteArray(Charsets.UTF_8)
        return cat(leU32(v.size), leU32(0), ascii(key), byteArrayOf(0), v)
    }

    /**
     * An APEv2 footer tag block (items then footer) over [items]. [declaredCount] is the item
     * count the footer states (default: the real one); [declaredTagSize] overrides the tag
     * size the footer states (default: items + the 32-byte footer).
     */
    fun apeTailOf(
        items: List<ByteArray>,
        declaredCount: Int = items.size,
        declaredTagSize: Int? = null,
    ): ByteArray {
        val body = cat(*items.toTypedArray())
        return cat(
            body, ascii("APETAGEX"), leU32(2000), leU32(declaredTagSize ?: (body.size + 32)),
            leU32(declaredCount), leU32(0), ByteArray(8),
        )
    }

    /** An APEv2 footer tag block (items then footer), as found at the tail of an MP3 / WavPack. */
    fun apeTail(title: String = "APE Title", lyric: String? = "ape lyric"): ByteArray = apeTailOf(
        buildList {
            add(apeTextItem("Title", title))
            if (lyric != null) add(apeTextItem("Lyrics", lyric))
        },
    )

    // ── PCM WavPack and Monkey's Audio (the null-extractor containers, Q16 (a')) ──

    /**
     * A PCM WavPack file: one `wvpk` block header whose flags carry NO DSD bit (so
     * `WavpackHeaderProbe` returns null and the extractor falls through, by contract), filler
     * standing for the audio, then [apeTail]. Not decodable; structured enough to be the
     * file the scan hands to FFmpeg.
     */
    fun wavpackPcm(apeTail: ByteArray?): ByteArray {
        val header = ByteBuffer.allocate(32).order(ByteOrder.LITTLE_ENDIAN).apply {
            put(ascii("wvpk")); putInt(1_000 + 24); putShort(0x0410.toShort()); put(0); put(0)
            putInt(44_100); putInt(0); putInt(44_100); putInt(0x0000_0003); putInt(0)
        }.array()
        return cat(header, ByteArray(1_000) { 0x11 }, apeTail ?: ByteArray(0))
    }

    /** A Monkey's Audio (`.ape`) file: the `MAC ` signature + version, filler, then [apeTail]. */
    fun monkeysAudio(apeTail: ByteArray?): ByteArray =
        cat(ascii("MAC "), byteArrayOf(0x96.toByte(), 0x0F), ByteArray(2_000) { 0x22 }, apeTail ?: ByteArray(0))

    // ── FLAC (optionally behind a leading ID3v2) ─────────────────────────────

    private fun flacStreamInfo(): ByteArray {
        val b = ByteArray(34)
        val sr = 44_100L; val ch = 1L; val bm1 = 15L; val totalSamples = 44_100L
        b[10] = ((sr shr 12) and 0xFF).toByte()
        b[11] = ((sr shr 4) and 0xFF).toByte()
        b[12] = (((sr and 0x0F) shl 4) or (ch shl 1) or (bm1 shr 4)).toByte()
        b[13] = (((bm1 and 0x0F) shl 4) or (totalSamples shr 32)).toByte()
        b[14] = ((totalSamples shr 24) and 0xFF).toByte()
        b[15] = ((totalSamples shr 16) and 0xFF).toByte()
        b[16] = ((totalSamples shr 8) and 0xFF).toByte()
        b[17] = (totalSamples and 0xFF).toByte()
        return b
    }

    fun flac(vorbis: List<String>, leadingId3: ByteArray? = null): ByteArray {
        val si = flacStreamInfo()
        val vc = vorbisEntries(vorbis)
        val body = cat(
            ascii("fLaC"), byteArrayOf(0x00), beU24(si.size), si,
            byteArrayOf((0x80 or 4).toByte()), beU24(vc.size), vc,
        )
        return if (leadingId3 != null) leadingId3 + body else body
    }

    // ── Ogg Vorbis / Opus ────────────────────────────────────────────────────

    private fun oggPage(headerType: Int, seqno: Int, packet: ByteArray): ByteArray {
        require(packet.size < 255)
        return cat(
            ascii("OggS"), byteArrayOf(0, headerType.toByte()), leI64(0L), leU32(1), leU32(seqno),
            ByteArray(4), byteArrayOf(1, packet.size.toByte()), packet,
        )
    }

    private fun oggCommentPage(seqno: Int, header: ByteArray, entries: List<String>): ByteArray {
        // Comment packets are longer than one segment table can describe in a single 255 run, so
        // they are laced across 255-byte segments.
        val packet = cat(header, vorbisEntries(entries))
        val segments = ArrayList<Int>()
        var remaining = packet.size
        while (remaining >= 255) { segments += 255; remaining -= 255 }
        segments += remaining
        return cat(
            ascii("OggS"), byteArrayOf(0, 0), leI64(0L), leU32(1), leU32(seqno), ByteArray(4),
            byteArrayOf(segments.size.toByte()), ByteArray(segments.size) { segments[it].toByte() }, packet,
        )
    }

    fun oggVorbis(entries: List<String>): ByteArray {
        val id = cat(
            byteArrayOf(0x01), ascii("vorbis"), leU32(0), byteArrayOf(2), leU32(44_100),
            leU32(0), leU32(128_000), leU32(0), byteArrayOf(0x99.toByte(), 0x01),
        )
        return oggPage(0x02, 0, id) + oggCommentPage(1, cat(byteArrayOf(0x03), ascii("vorbis")), entries)
    }

    fun opus(entries: List<String>): ByteArray {
        val head = cat(
            ascii("OpusHead"), byteArrayOf(1, 2), leU32(312).sliceArray(0..1), leU32(48_000),
            leU32(0).sliceArray(0..1), byteArrayOf(0),
        )
        return oggPage(0x02, 0, head) + oggCommentPage(1, ascii("OpusTags"), entries)
    }

    // ── MP3 ──────────────────────────────────────────────────────────────────

    /** [id3Head] + filler audio + [apeTail]; any part may be null. */
    fun mp3(id3Head: ByteArray?, apeTail: ByteArray?): ByteArray =
        cat(id3Head ?: ByteArray(0), ByteArray(6_000) { 0x33 }, apeTail ?: ByteArray(0))

    // ── RIFF / WAVE and AIFF with an ID3 chunk ───────────────────────────────

    private fun riffChunk(id: String, body: ByteArray): ByteArray =
        cat(ascii(id), leU32(body.size), body, if (body.size % 2 == 1) byteArrayOf(0) else ByteArray(0))

    private fun formChunk(id: String, body: ByteArray): ByteArray =
        cat(ascii(id), beI32(body.size), body, if (body.size % 2 == 1) byteArrayOf(0) else ByteArray(0))

    fun wav(id3: ByteArray): ByteArray {
        val fmt = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN).apply {
            putShort(1); putShort(2); putInt(44_100); putInt(44_100 * 4); putShort(4); putShort(16)
        }.array()
        val payload = cat(riffChunk("fmt ", fmt), riffChunk("data", ByteArray(44_100 * 4)), riffChunk("ID3 ", id3))
        return cat(ascii("RIFF"), leU32(4 + payload.size), ascii("WAVE"), payload)
    }

    fun aiff(id3: ByteArray): ByteArray {
        val comm = ByteBuffer.allocate(18).order(ByteOrder.BIG_ENDIAN).apply {
            putShort(2); putInt(44_100); putShort(16)
            put(byteArrayOf(0x40, 0x0E, 0xAC.toByte(), 0x44, 0, 0, 0, 0, 0, 0))
        }.array()
        val payload = cat(formChunk("COMM", comm), formChunk("SSND", ByteArray(4_096)), formChunk("ID3 ", id3))
        return cat(ascii("FORM"), beI32(4 + payload.size), ascii("AIFF"), payload)
    }

    // ── MP4 / M4A ────────────────────────────────────────────────────────────

    private fun atom(type: String, body: ByteArray): ByteArray =
        cat(beI32(8 + body.size), type.toByteArray(Charsets.ISO_8859_1), body)

    private fun mp4Data(typeIndicator: Int, payload: ByteArray): ByteArray =
        cat(beI32(16 + payload.size), ascii("data"), beI32(typeIndicator), beI32(0), payload)

    fun mp4TextLeaf(type: String, text: String): ByteArray = atom(type, mp4Data(1, text.toByteArray(Charsets.UTF_8)))

    /** An M4A with the given `ilst` leaves. */
    fun m4a(ilstLeaves: List<ByteArray>): ByteArray {
        val ase = ByteBuffer.allocate(28).order(ByteOrder.BIG_ENDIAN).apply {
            put(ByteArray(6)); putShort(1); put(ByteArray(8)); putShort(2); putShort(16)
            put(ByteArray(4)); putShort(44_100.toShort()); putShort(0)
        }.array()
        val stsd = cat(byteArrayOf(0, 0, 0, 0), beI32(1), atom("mp4a", ase))
        val mdhd = ByteBuffer.allocate(24).order(ByteOrder.BIG_ENDIAN).apply {
            put(byteArrayOf(0, 0, 0, 0)); putInt(0); putInt(0); putInt(44_100); putInt(44_100 * 3); putShort(0); putShort(0)
        }.array()
        val stbl = atom("stbl", atom("stsd", stsd))
        val mdia = atom("mdia", atom("mdhd", mdhd) + atom("minf", stbl))
        val ilst = atom("ilst", cat(*ilstLeaves.toTypedArray()))
        val udta = atom("udta", atom("meta", byteArrayOf(0, 0, 0, 0) + ilst))
        val moov = atom("moov", atom("trak", mdia) + udta)
        val ftyp = atom("ftyp", ascii("M4A ") + beI32(0) + ascii("M4A mp42isom"))
        return ftyp + moov
    }

    // ── DSF / DFF with an ID3 chunk ──────────────────────────────────────────

    fun dsf(id3: ByteArray?): ByteArray {
        val payloadSize = 4_096L * 2
        val base = 28L + 52L + 12L + payloadSize
        val total = base + (id3?.size?.toLong() ?: 0L)
        val metadataOffset = if (id3 != null) base else 0L
        return cat(
            ascii("DSD "), leI64(28L), leI64(total), leI64(metadataOffset),
            ascii("fmt "), leI64(52L), leU32(1), leU32(0), leU32(2), leU32(2), leU32(2_822_400), leU32(1),
            leI64(2_822_400L), leU32(4_096), leU32(0),
            ascii("data"), leI64(payloadSize + 12L), ByteArray(payloadSize.toInt()) { 0x69 },
            id3 ?: ByteArray(0),
        )
    }

    private fun iffChunk(id: String, body: ByteArray): ByteArray =
        cat(ascii(id), beI64(body.size.toLong()), body, if (body.size % 2 == 1) byteArrayOf(0) else ByteArray(0))

    fun dff(id3: ByteArray): ByteArray {
        val prop = cat(
            ascii("SND "), iffChunk("FS  ", beI32(2_822_400)), iffChunk("CHNL", beI16(2)), iffChunk("CMPR", ascii("DSD ")),
        )
        val form = cat(ascii("DSD "), iffChunk("PROP", prop), iffChunk("DSD ", ByteArray(64)), iffChunk("ID3 ", id3))
        return cat(ascii("FRM8"), beI64(form.size.toLong()), form)
    }
}
