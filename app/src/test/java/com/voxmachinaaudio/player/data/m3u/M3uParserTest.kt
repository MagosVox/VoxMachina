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

package com.voxmachinaaudio.player.data.m3u

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class M3uParserTest {

    @Test
    fun `standard M3U with EXTINF and absolute paths`() {
        val input = """
            #EXTM3U
            #EXTINF:180,Pink Floyd - Comfortably Numb
            /storage/emulated/0/Music/Pink Floyd/The Wall/Comfortably Numb.flac
            #EXTINF:200,Tool - Lateralus
            /storage/emulated/0/Music/Tool/Lateralus/Lateralus.flac
        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals(2, result!!.tracks.size)

        val t0 = result.tracks[0]
        assertEquals("/storage/emulated/0/Music/Pink Floyd/The Wall/Comfortably Numb.flac", t0.path)
        assertEquals("Comfortably Numb", t0.title)
        assertEquals("Pink Floyd", t0.artist)
        assertEquals(180, t0.durationSeconds)

        val t1 = result.tracks[1]
        assertEquals("Lateralus", t1.title)
        assertEquals("Tool", t1.artist)
        assertEquals(200, t1.durationSeconds)
    }

    @Test
    fun `M3U without EXTINF — paths only`() {
        val input = """
            /music/track1.flac
            /music/track2.mp3
        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals(2, result!!.tracks.size)
        assertEquals("/music/track1.flac", result.tracks[0].path)
        assertNull(result.tracks[0].title)
        assertNull(result.tracks[0].artist)
        assertNull(result.tracks[0].durationSeconds)
    }

    @Test
    fun `Windows backslash paths normalized`() {
        val input = "C:\\Music\\Artist\\Album\\track.flac"
        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals("C:/Music/Artist/Album/track.flac", result!!.tracks[0].path)
    }

    @Test
    fun `relative paths preserved`() {
        val input = """
            #EXTM3U
            #EXTINF:120,Artist - Song
            ../Music/song.flac
        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals("../Music/song.flac", result!!.tracks[0].path)
        assertEquals("Song", result.tracks[0].title)
        assertEquals("Artist", result.tracks[0].artist)
    }

    @Test
    fun `UTF-8 BOM stripped`() {
        val input = "\uFEFF#EXTM3U\n/music/track.flac"
        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals(1, result!!.tracks.size)
    }

    @Test
    fun `empty file returns null`() {
        assertNull(M3uParser.parse(""))
        assertNull(M3uParser.parse("   \n  \n  "))
        assertNull(M3uParser.parse("#EXTM3U"))
    }

    @Test
    fun `dangling EXTINF without following path is dropped`() {
        val input = """
            #EXTM3U
            #EXTINF:180,Artist - Track
            #EXTINF:200,Another - Song
            /music/song.flac
        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals(1, result!!.tracks.size)
        // Second EXTINF overwrites first; only the path line produces a track
        assertEquals("Song", result.tracks[0].title)
        assertEquals("Another", result.tracks[0].artist)
        assertEquals(200, result.tracks[0].durationSeconds)
    }

    @Test
    fun `comments and directives skipped`() {
        val input = """
            #EXTM3U
            # This is a comment
            #PLAYLIST:My Playlist
            /music/track.flac
        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals(1, result!!.tracks.size)
    }

    @Test
    fun `EXTINF with no metadata — just duration`() {
        val input = """
            #EXTINF:300
            /music/track.flac
        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals(300, result!!.tracks[0].durationSeconds)
        assertNull(result.tracks[0].title)
        assertNull(result.tracks[0].artist)
    }

    @Test
    fun `EXTINF with title but no artist dash`() {
        val input = """
            #EXTINF:180,Just A Title
            /music/track.flac
        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals("Just A Title", result!!.tracks[0].title)
        assertNull(result.tracks[0].artist)
    }

    @Test
    fun `paths with spaces and special characters`() {
        val input = "/storage/emulated/0/Music/Sigur Rós/( )/Track (1).flac"
        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals("/storage/emulated/0/Music/Sigur Rós/( )/Track (1).flac", result!!.tracks[0].path)
    }

    @Test
    fun `blank lines and whitespace handled`() {
        val input = """

            #EXTM3U

            /music/track1.flac

            /music/track2.flac

        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals(2, result!!.tracks.size)
    }

    @Test
    fun `extractFilename strips directory and extension`() {
        assertEquals("01 - Track", M3uParser.extractFilename("/storage/Music/Artist/01 - Track.flac"))
        assertEquals("song", M3uParser.extractFilename("song.mp3"))
        assertEquals("noext", M3uParser.extractFilename("noext"))
        assertEquals("deep", M3uParser.extractFilename("/a/b/c/d/deep.wav"))
    }

    @Test
    fun `case-insensitive EXTM3U and EXTINF`() {
        val input = """
            #extm3u
            #extinf:120,artist - title
            /music/track.flac
        """.trimIndent()

        val result = M3uParser.parse(input)
        assertNotNull(result)
        assertEquals("title", result!!.tracks[0].title)
        assertEquals("artist", result.tracks[0].artist)
    }

    @Test
    fun `mixed content — large playlist`() {
        val lines = buildString {
            appendLine("#EXTM3U")
            for (i in 1..100) {
                appendLine("#EXTINF:${i * 10},Artist $i - Track $i")
                appendLine("/music/artist_$i/track_$i.flac")
            }
        }

        val result = M3uParser.parse(lines)
        assertNotNull(result)
        assertEquals(100, result!!.tracks.size)
        assertEquals("Track 50", result.tracks[49].title)
        assertEquals("Artist 50", result.tracks[49].artist)
        assertEquals(500, result.tracks[49].durationSeconds)
    }
}
