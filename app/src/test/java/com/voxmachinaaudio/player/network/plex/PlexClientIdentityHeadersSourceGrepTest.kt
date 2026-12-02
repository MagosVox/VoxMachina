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

package com.voxmachinaaudio.player.network.plex

import org.junit.Assert.assertFalse
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G4 Gate A, NT-I2 ("credentials/
 * tokens never in logs, toString, URLs, or queue keys"), narrowed here to
 * [PlexIdentityHeaders]'s own class KDoc claim: this module never carries
 * `X-Plex-Token`. House idiom precedent:
 * [com.voxmachinaaudio.player.network.RedactingHttpLoggerSourceGrepTest].
 * Behavioral tests ([PlexIdentityHeadersTest]) already prove [PlexIdentityHeaders.build]'s
 * OUTPUT carries no token entry; this pin additionally proves the literal
 * string `X-Plex-Token` never appears in the file's EXECUTABLE code at all —
 * a future edit that adds a token field could otherwise still pass every
 * output-shape test if it were, say, misnamed.
 */
class PlexClientIdentityHeadersSourceGrepTest {

    private fun readSource(): String {
        val rel = "src/main/java/com/voxmachinaaudio/player/network/plex/PlexIdentityHeaders.kt"
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (f in listOf(File(dir, "app/$rel"), File(dir, rel))) if (f.exists()) return f.readText()
            dir = dir.parentFile
        }
        throw IllegalStateException("source not found: $rel")
    }

    private fun stripComments(src: String): String =
        src.replace(Regex("""/\*.*?\*/""", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("""//[^\n]*"""), "")

    @Test
    fun `PlexIdentityHeaders source code never mentions X-Plex-Token`() {
        val code = stripComments(readSource())
        assertFalse(
            "PlexIdentityHeaders.kt must never carry X-Plex-Token -- that credential header " +
                "is Gate B territory (CredentialProvider.currentHeaders), never this identity module.",
            code.contains("X-Plex-Token"),
        )
    }
}
