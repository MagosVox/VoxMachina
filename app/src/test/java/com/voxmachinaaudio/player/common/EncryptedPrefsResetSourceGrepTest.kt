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

package com.voxmachinaaudio.player.common

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Pins the single opening point for encrypted preferences. Android deletes an app's Keystore
 * keys at uninstall but keeps its shared_prefs, so every encrypted store must open through
 * [openEncryptedPrefsOrReset], which resets an unreadable file once. A direct
 * `EncryptedSharedPreferences.create` call anywhere else would bring the reinstall crash back.
 */
class EncryptedPrefsResetSourceGrepTest {

    private val mainRoot: File by lazy {
        listOf(File("src/main/java"), File("app/src/main/java")).firstOrNull { it.isDirectory }
            ?: throw AssertionError("app/src/main/java not found from ${File(".").absolutePath}")
    }

    private val pkg = "com/voxmachinaaudio/player"

    /** Blanks comment-only lines so KDoc mentions never count as code. */
    private fun code(text: String): String = text.lines().joinToString("\n") { line ->
        val t = line.trimStart()
        if (t.startsWith("//") || t.startsWith("*") || t.startsWith("/*")) "" else line
    }

    private fun relativeOf(file: File): String =
        file.relativeTo(mainRoot).path.replace('\\', '/').removePrefix("$pkg/")

    private fun census(regex: Regex): Map<String, Int> =
        mainRoot.walkTopDown().filter { it.isFile && (it.extension == "kt" || it.extension == "java") }
            .associate { relativeOf(it) to regex.findAll(code(it.readText())).count() }
            .filterValues { it > 0 }

    @Test
    fun encryptedSharedPreferencesCreate_appearsOnlyInTheResetHelper() {
        assertEquals(
            mapOf("common/EncryptedPrefsReset.kt" to 1),
            census(Regex("""EncryptedSharedPreferences\s*\.\s*create\s*\(""")),
        )
    }

    @Test
    fun everyEncryptedStore_opensThroughTheResetHelper() {
        val stores = listOf(
            "audio/scrobble/lastfm/LastFmKeystore.kt",
            "audio/scrobble/listenbrainz/ListenBrainzKeystore.kt",
            "data/enrichment/submission/AcoustIdKeystore.kt",
            "network/credential/NetworkCredentialKeystore.kt",
            "network/credential/PlexDeviceKeyStore.kt",
        )
        val callers = census(Regex("""\bopenEncryptedPrefsOrReset\s*\(""")) - "common/EncryptedPrefsReset.kt"
        for (store in stores) {
            assertTrue("$store must open its prefs through openEncryptedPrefsOrReset", (callers[store] ?: 0) >= 1)
        }
        assertEquals("a new caller must be registered here", stores.toSet(), callers.keys)
    }

    @Test
    fun resetHelper_resetsOnlyOnTheLostKeySignatureAndOpensOnceMore() {
        val helper = code(File(mainRoot, "$pkg/common/EncryptedPrefsReset.kt").readText())
        // One try, one delete, one retry: the retry is unguarded, so a second failure propagates.
        assertEquals(1, Regex("""\btry\s*\{""").findAll(helper).count())
        assertEquals(1, Regex("""deleteSharedPreferences\(name\)""").findAll(helper).count())
        assertEquals(1, Regex("""\breset\(context,\s*name\)""").findAll(helper).count())
        assertEquals(2, Regex("""(?<!fun )\bopen\(\)""").findAll(helper).count())
        // The only catch rethrows unless the failure is the lost-key signature.
        val catches = Regex("""catch\s*\(\s*(\w+)\s*:\s*([\w.]+)\s*\)""").findAll(helper).toList()
        assertEquals(1, catches.size)
        val v = catches.single().groupValues[1]
        val body = helper.substring(catches.single().range.last + 1)
        val gate = Regex("""^\s*\{\s*if\s*\(\s*!\s*isLostKey\(\s*$v\s*\)\s*\)\s*throw\s+$v\b""")
        assertTrue("the catch must rethrow before resetting unless isLostKey", gate.containsMatchIn(body))
        // isLostKey names AEADBadTagException and Tink's InvalidProtocolBufferException, nothing broader.
        val lostKey = Regex("""fun\s+isLostKey\([^)]*\)\s*:\s*Boolean\s*=([^\n]*\n[^\n]*)""").find(helper)
            ?.groupValues?.get(1) ?: throw AssertionError("isLostKey not found")
        assertTrue(lostKey.contains("is AEADBadTagException"))
        assertTrue(lostKey.contains("simpleName == TINK_BAD_PROTO") || lostKey.contains("simpleName == \"InvalidProtocolBufferException\""))
        assertTrue(helper.contains("TINK_BAD_PROTO = \"InvalidProtocolBufferException\""))
        assertTrue("no unconditional true in isLostKey", !Regex("""\|\|\s*true\b|=\s*true\b""").containsMatchIn(lostKey))
    }

    @Test
    fun proguard_keepsTinksInvalidProtocolBufferExceptionName() {
        val rules = listOf(File("proguard-rules.pro"), File("app/proguard-rules.pro")).first { it.isFile }.readText()
        val keep = Regex("""(?m)^\s*-keepnames\s+class\s+com\.google\.crypto\.tink\.shaded\.protobuf\.InvalidProtocolBufferException\b""")
        assertTrue("app/proguard-rules.pro must keep the Tink exception's name", keep.containsMatchIn(rules))
    }
}
