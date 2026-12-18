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

package com.voxmachinaaudio.player.network.library

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ServerPathBasenameTest {

    @Test
    fun `a POSIX path splits on slash only`() {
        assertEquals("01 Track.flac", serverPathBasename("/music/Artist/Album/01 Track.flac"))
        assertEquals("a\\b.flac", serverPathBasename("/music/a\\b.flac"))
        assertEquals("a\\b.flac", serverPathBasename("a\\b.flac"))
    }

    @Test
    fun `a drive-letter path splits on both separators`() {
        assertEquals("01 Track.flac", serverPathBasename("C:\\Music\\Artist\\Album\\01 Track.flac"))
        assertEquals("01 Track.flac", serverPathBasename("D:\\Music/Artist\\01 Track.flac"))
    }

    @Test
    fun `a UNC path splits on both separators`() {
        assertEquals("01 Track.flac", serverPathBasename("\\\\nas\\music\\Artist\\01 Track.flac"))
    }

    @Test
    fun `a null path or an empty leaf is null`() {
        assertNull(serverPathBasename(null))
        assertNull(serverPathBasename("/music/Artist/"))
        assertNull(serverPathBasename("C:\\Music\\"))
    }

    @Test
    fun `a drive-letter path with forward slashes or a lower-case drive is a Windows path`() {
        assertEquals("a.flac", serverPathBasename("C:/Music/Artist/a.flac"))
        assertEquals("a.flac", serverPathBasename("c:\\music\\a.flac"))
        assertEquals("a.flac", serverPathBasename("c:/music\\a.flac"))
        assertEquals("a.flac", serverPathBasename("Z:\\a.flac"))
    }

    @Test
    fun `a bare drive, a drive-relative name and a digit before the colon are not Windows paths`() {
        assertEquals("C:file.flac", serverPathBasename("C:file.flac"))
        assertEquals("C:", serverPathBasename("C:"))
        assertEquals("a digit is not a drive letter", "1:\\a\\b.flac", serverPathBasename("1:\\a\\b.flac"))
    }

    @Test
    fun `a POSIX path that holds a drive-looking or UNC-looking part stays POSIX`() {
        assertEquals("C:\\x.flac", serverPathBasename("/music/C:\\x.flac"))
        assertEquals("x\\y.flac", serverPathBasename("/srv\\\\nas/x\\y.flac"))
        assertEquals("b.flac", serverPathBasename("music/C:/b.flac"))
        assertEquals("a\\b\\c.flac", serverPathBasename("a\\b\\c.flac"))
    }

    @Test
    fun `mixed separators on a Windows path take the last of either`() {
        assertEquals("t.flac", serverPathBasename("C:\\a/b\\c/t.flac"))
        assertEquals("t.flac", serverPathBasename("\\\\nas/share\\dir/t.flac"))
        assertEquals("t.flac", serverPathBasename("C:/a\\t.flac"))
    }

    @Test
    fun `a trailing separator of either kind, or a root alone, has no leaf`() {
        assertNull(serverPathBasename("C:/Music/"))
        assertNull(serverPathBasename("C:\\Music\\\\"))
        assertNull(serverPathBasename("\\\\nas\\music\\"))
        assertNull(serverPathBasename("C:\\"))
        assertNull(serverPathBasename("C:/"))
        assertNull(serverPathBasename("/"))
        assertNull(serverPathBasename(""))
    }

    @Test
    fun `a UNC path with no share leaf, and a bare name, give their last part`() {
        assertEquals("nas", serverPathBasename("\\\\nas"))
        assertEquals("a.flac", serverPathBasename("a.flac"))
        assertEquals("a b (1).flac", serverPathBasename("C:\\Music\\a b (1).flac"))
        assertEquals("\u00c9t\u00e9.flac", serverPathBasename("\\\\nas\\m\\\u00c9t\u00e9.flac"))
    }
}
