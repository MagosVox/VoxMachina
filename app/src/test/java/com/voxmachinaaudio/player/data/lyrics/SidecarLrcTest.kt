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

import android.net.Uri
import com.voxmachinaaudio.player.audio.metadata.CueSheetParser
import com.voxmachinaaudio.player.data.FolderCueFinder
import com.voxmachinaaudio.player.data.enrichment.writeback.SafDirEntry
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.IOException
import java.nio.charset.Charset

/**
 * The sidecar leg — stem match, tri-state, bounded read and charset chain. Rite of the
 * Inscribed Verse, G2 (e), campaign §2 row 1 and §4.2. Robolectric supplies `Uri`; the three
 * seams of [SidecarLrcReader] are fakes (the real provider and resolver are exercised on the
 * device leg, D3/D17/D23).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SidecarLrcTest {

    private fun entry(name: String) = SafDirEntry(name, Uri.parse("content://fake/document/${Uri.encode(name)}"))

    private fun entries(vararg names: String) = names.map(::entry)

    private fun match(track: String, vararg names: String): String? =
        SidecarStem.findLrc(entries(*names), track)?.displayName

    /**
     * TA1 (what tested): the pure name match. Extension case-insensitive (`.lrc`, `.LRC`);
     * stem compared in NFC form ignoring case (a decomposed `e` + combining acute matches a
     * precomposed `é`); a track with no extension matches `<name>.lrc`; dots inside the
     * stem are kept; `.lrc.txt`, `.lrcx`, a longer stem, another extension and an empty stem
     * never match; when several entries match, the NFC-exact stem wins over a case-variant.
     *
     * TA2 (user-observable): a `.lrc` the listener dropped beside a track is found however their
     * tools spelled the name (a Mac-decomposed accent, `SONG.LRC`), and a look-alike file is
     * never shown as the track's lyrics.
     *
     * TA3 (semantics): preserves campaign §2 row 1 ("case-insensitive extension, NFC stem").
     * The case-insensitive STEM is a judgment call the brief did not settle (reported).
     */
    @Test
    fun stem_match_table() {
        assertEquals("song.lrc", match("Song.flac", "other.lrc", "song.lrc"))
        assertEquals("Song.LRC", match("Song.flac", "Song.LRC"))
        assertEquals("Café.lrc", match("Café.flac", "Café.lrc"))
        assertEquals("Café.lrc", match("Café.flac", "Café.lrc"))
        assertEquals("Song.lrc", match("Song", "Song.lrc"))
        assertEquals("A.B.lrc", match("A.B.flac", "A.lrc", "A.B.lrc"))

        for (name in listOf("Song.lrc.txt", "Song.lrcx", "Song2.lrc", "Song.cue", ".lrc", "Song .lrc", "Songs.lrc")) {
            assertNull(name, match("Song.flac", name))
        }
        assertNull(match("Song.flac"))
        assertEquals("Song.lrc", match("Song.flac", "song.lrc", "Song.lrc", "SONG.lrc"))
    }

    private fun reader(
        parent: Uri? = Uri.parse("content://fake/document/parent"),
        children: List<SafDirEntry>? = entries("Song.lrc"),
        bytes: (Uri) -> ByteArray? = { ByteArray(0) },
    ) = SidecarLrcReader(
        parentDocumentUriFor = { parent },
        listChildren = { _ -> children },
        readBytes = { bytes(it) },
    )

    private fun read(r: SidecarLrcReader): SidecarLrcResult = runBlocking { r.read(7L, "Song.flac") }

    /**
     * TA1 (what tested): the tri-state. No resolvable parent: Undetermined. A failed listing:
     * Undetermined. A listing without the sibling: Absent. A listing with it and a read of
     * text: Found with the decoded text. A read exceeding the cap (`null`): Absent. A read that
     * throws IOException or SecurityException: Undetermined. A whitespace-only file: Absent. A
     * cancellation thrown by the read propagates as a cancellation.
     *
     * TA2 (user-observable): a track with no usable `.lrc` falls back to its own embedded lyrics;
     * a folder the Engine could not look into does not suppress them or crash the screen; a
     * cancelled read (the listener skipped) never turns into a spurious "no lyrics" answer.
     *
     * TA3 (semantics): preserves `Undetermined != Absent` discipline (campaign §4.2),
     * "over-cap -> the sidecar is skipped, nothing shown from it" (Logis #23) and structured
     * concurrency (cancellation is never swallowed).
     */
    @Test
    fun tri_state() {
        assertEquals(SidecarLrcResult.Undetermined, read(reader(parent = null)))
        assertEquals(SidecarLrcResult.Undetermined, read(reader(children = null)))
        assertEquals(SidecarLrcResult.Absent, read(reader(children = entries("Other.lrc", "Song.cue"))))
        assertEquals(SidecarLrcResult.Found("[00:01.00]a"), read(reader(bytes = { "[00:01.00]a".toByteArray() })))
        assertEquals(SidecarLrcResult.Absent, read(reader(bytes = { null })))
        assertEquals(SidecarLrcResult.Undetermined, read(reader(bytes = { throw IOException("gone") })))
        assertEquals(SidecarLrcResult.Undetermined, read(reader(bytes = { throw SecurityException("revoked") })))
        assertEquals(SidecarLrcResult.Absent, read(reader(bytes = { "  \n\t".toByteArray() })))
        assertEquals(SidecarLrcResult.Absent, read(reader(bytes = { ByteArray(0) })))
        try {
            read(reader(bytes = { throw CancellationException("skipped") }))
            fail("cancellation must propagate")
        } catch (_: CancellationException) {
            // expected
        }
    }

    /**
     * TA1 (what tested): the charset chain through the reader on the committed fixtures: the BOM
     * + CRLF file decodes without its BOM (first line `[ti:Carriage Return]`), the Windows-1252
     * file keeps its accents (invalid as UTF-8), and a UTF-8 file with CJK and RTL text survives
     * byte-for-byte; each is then parsed Synced.
     *
     * TA2 (user-observable): `.lrc` files from Windows editors and old Western code pages show
     * correctly; no mojibake.
     *
     * TA3 (semantics): preserves PL-17 / D-CJK as amended by the Regent 2026-10-20 (D15): one
     * charset chain — BOM, strict UTF-8, the bounded legacy-CJK sniff, Windows-1252 — and no
     * other detector; the sniff's own row is `legacy_cjk_sniff_through_the_reader`.
     */
    @Test
    fun charset_chain_through_the_reader() {
        val bom = read(reader(bytes = { LyricFixtures.bytes("synced_crlf_bom.lrc") })) as SidecarLrcResult.Found
        assertTrue(bom.text.startsWith("[ti:Carriage Return]"))
        assertTrue(LrcParser.parse(bom.text) is Lyrics.Synced)

        val cp = read(reader(bytes = { LyricFixtures.bytes("synced_windows1252.lrc") })) as SidecarLrcResult.Found
        assertTrue(cp.text.contains("Près du rail") && cp.text.contains("Cœur"))
        assertTrue(LrcParser.parse(cp.text) is Lyrics.Synced)

        val adv = read(reader(bytes = { LyricFixtures.bytes("synced_adversarial.lrc") })) as SidecarLrcResult.Found
        assertTrue(adv.text.contains("機械の歌は夜に響く"))

        assertEquals(SidecarLrcResult.Absent, read(reader(bytes = { LyricFixtures.bytes("empty_whitespace.lrc") })))
    }

    /**
     * TA1 (what tested): POSE-6, the sniff in the chain, through `SidecarLrcReader.read` with
     * the fake listing. A BOM-less Shift-JIS `.lrc` (built in the test from its Japanese source
     * string; not valid UTF-8) is Found with text equal to the source and parses Synced; the
     * Windows-1252 French fixture (`synced_windows1252.lrc`) is STILL Found as its Windows-1252
     * reading, byte-for-byte `String(bytes, windows-1252)`, and `LegacyCjkSniff.decodeOrNull` of
     * its bytes is `null` (the sniff returned nothing; Windows-1252 was the floor's answer); a
     * UTF-8 file with CJK text (`synced_adversarial.lrc`) is Found as its UTF-8 decode (the chain
     * answers it before the sniff is ever offered).
     *
     * TA2 (user-observable): a Japanese (or Korean, or Chinese) `.lrc` saved in its legacy code
     * page beside the track shows its own words, timed, instead of mojibake; a French file in
     * the old Western code page and any UTF-8 file show exactly as before.
     *
     * TA3 (semantics): preserves PL-17 as amended by the Regent 2026-10-20 at the device leg
     * (D15): the sidecar chain is BOM → strict UTF-8 → the bounded legacy-CJK sniff →
     * Windows-1252, and the sniff is the sidecar's alone (the `.cue` chain's witness is
     * `CueSheetParserTest`).
     */
    @Test
    fun legacy_cjk_sniff_through_the_reader() {
        val japanese = "[00:02.00]鍛冶場の火は灯り、線は温かい\n[00:05.50]歯車は闇に回る\n"
        val shiftJis = japanese.toByteArray(Charset.forName("Shift_JIS"))
        assertNull("the sample must not be valid UTF-8, or the chain never reaches the sniff", CueSheetParser.decodeUnicodeOrNull(shiftJis))
        val found = read(reader(bytes = { shiftJis })) as SidecarLrcResult.Found
        assertEquals(japanese, found.text)
        assertTrue(LrcParser.parse(found.text) is Lyrics.Synced)

        val cp1252 = LyricFixtures.bytes("synced_windows1252.lrc")
        assertNull(LegacyCjkSniff.decodeOrNull(cp1252))
        val french = read(reader(bytes = { cp1252 })) as SidecarLrcResult.Found
        assertEquals(String(cp1252, Charset.forName("windows-1252")), french.text)

        val utf8 = LyricFixtures.bytes("synced_adversarial.lrc")
        val adv = read(reader(bytes = { utf8 })) as SidecarLrcResult.Found
        assertEquals(String(utf8, Charsets.UTF_8), adv.text)
    }

    /**
     * TA1 (what tested): the production bounded read the facade wires, `readBoundedBytes` at
     * `MAX_CUE_BYTES`: the cap is 256 KiB; a stream of exactly the cap is returned whole; one
     * byte over returns `null` (which the reader maps to Absent).
     *
     * TA2 (user-observable): a pathological or mislabelled multi-megabyte `.lrc` is skipped
     * without exhausting memory, and the file's own lyrics show instead.
     *
     * TA3 (semantics): preserves campaign §2 row 1 ("256 KiB read cap; over-cap -> skipped") and
     * the I15 OOM-defence reuse (`FolderCueFinder.readBoundedBytes`, not copied).
     */
    @Test
    fun production_bounded_read_is_256_kib_and_over_cap_is_null() {
        assertEquals(256 * 1024, FolderCueFinder.MAX_CUE_BYTES)
        val cap = FolderCueFinder.MAX_CUE_BYTES
        val exact = FolderCueFinder.readBoundedBytes(ByteArrayInputStream(ByteArray(cap) { 0x41 }), cap)
        assertEquals(cap, exact!!.size)
        assertNull(FolderCueFinder.readBoundedBytes(ByteArrayInputStream(ByteArray(cap + 1) { 0x41 }), cap))
        assertEquals(
            SidecarLrcResult.Absent,
            read(reader(bytes = { FolderCueFinder.readBoundedBytes(ByteArrayInputStream(ByteArray(cap + 1)), cap) })),
        )
    }

    /**
     * TA1 (what tested): the production composition rule `SidecarLrcResult.toCandidate()` (the
     * one the facade calls): a Found sidecar becomes exactly the `SIDECAR_LRC` candidate
     * carrying its text; Absent and Undetermined become no candidate. Composed with the real
     * `LyricAssembly.assemble` over an embedded candidate: a Found sidecar wins as primary and
     * the embedded text is the alternate; an Absent or Undetermined one leaves the embedded
     * candidate standing as primary with no alternate.
     *
     * TA2 (user-observable): `.lrc` first, the file's own lyrics as the fallback and the swap
     * alternative.
     *
     * TA3 (semantics): preserves D2 (sidecar first) and campaign G2 (f); R-P2-7: the rule is
     * asserted on the production function, not restated in the test.
     */
    @Test
    fun sidecar_result_composes_into_the_read() {
        val embedded = LyricCandidate(LyricCarrier.ID3_USLT, "embedded words")
        fun compose(r: SidecarLrcResult) = LyricAssembly.assemble(listOfNotNull(r.toCandidate()) + embedded)!!

        val foundResult = SidecarLrcResult.Found("[00:01.00]a\n[00:02.00]b")
        assertEquals(LyricCandidate(LyricCarrier.SIDECAR_LRC, "[00:01.00]a\n[00:02.00]b"), foundResult.toCandidate())
        val found = compose(foundResult)
        assertEquals(LyricCarrier.SIDECAR_LRC, found.primaryCarrier)
        assertEquals(LyricCarrier.ID3_USLT, found.alternateCarrier)

        for (r in listOf(SidecarLrcResult.Absent, SidecarLrcResult.Undetermined)) {
            assertNull(r.toString(), r.toCandidate())
            val fellBack = compose(r)
            assertEquals(LyricCarrier.ID3_USLT, fellBack.primaryCarrier)
            assertNull(fellBack.alternate)
        }
    }
}
