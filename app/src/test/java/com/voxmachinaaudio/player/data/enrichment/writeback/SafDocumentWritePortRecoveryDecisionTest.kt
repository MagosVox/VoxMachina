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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * [SafDocumentWritePort.decideRecoveryActions] — the pure INV-11 recovery
 * decision core, isolated from real [android.provider.DocumentsContract] I/O
 * (Robolectric does not simulate third-party
 * [android.provider.DocumentsProvider] children listing, so this suite
 * drives the decision function directly against fixture [DirEntry] lists).
 *
 * Rite of the Attested Identity, Gate 5 Phase C. `memory/proposed/
 * campaign_rite_of_the_attested_identity.md` §6A step 6, §7 INV-11, §11 G5
 * Phase C.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SafDocumentWritePortRecoveryDecisionTest {

    private fun uri(path: String): Uri = Uri.parse("content://provider/document/$path")

    @Test
    fun `original present reaps the temp`() {
        val entries = listOf(
            SafDirEntry("Track.flac", uri("orig")),
            SafDirEntry("Track.flac.vmstmp", uri("temp")),
        )
        val actions = decideRecoveryActions(entries)
        assertEquals(listOf(SafRecoveryAction.Reap(uri("temp"))), actions)
    }

    @Test
    fun `original absent promotes the temp as sole survivor`() {
        val entries = listOf(
            SafDirEntry("Track.flac.vmstmp", uri("temp")),
        )
        val actions = decideRecoveryActions(entries)
        assertEquals(listOf(SafRecoveryAction.Promote(uri("temp"), "Track.flac")), actions)
    }

    @Test
    fun `directory with no temps yields no actions`() {
        val entries = listOf(
            SafDirEntry("Track.flac", uri("orig")),
            SafDirEntry("Other.mp3", uri("other")),
        )
        assertTrue(decideRecoveryActions(entries).isEmpty())
    }

    @Test
    fun `mixed directory decides each temp independently`() {
        val entries = listOf(
            SafDirEntry("A.flac", uri("a-orig")),
            SafDirEntry("A.flac.vmstmp", uri("a-temp")), // original present -> reap
            SafDirEntry("B.flac.vmstmp", uri("b-temp")), // original absent -> promote
            SafDirEntry("C.mp3", uri("c-orig")), // untouched, not a temp
        )
        val actions = decideRecoveryActions(entries)
        assertEquals(
            setOf(
                SafRecoveryAction.Reap(uri("a-temp")),
                SafRecoveryAction.Promote(uri("b-temp"), "B.flac"),
            ),
            actions.toSet(),
        )
    }

    @Test
    fun `non-temp names ending coincidentally are never mistaken for the marker`() {
        // Sanity: the suffix match is exact-suffix, not substring-anywhere.
        val entries = listOf(SafDirEntry("Track.flac", uri("orig")))
        assertTrue(decideRecoveryActions(entries).isEmpty())
    }

    // =========================================================================
    // P1-2 (Veritas Phase C fold, Scrutator) — the two pure primitives
    // [SafDocumentWritePort.createAndCopy] uses to close the
    // temp-name-collision-orphan risk.
    // =========================================================================

    @Test
    fun `findEntryNamed locates a stale same-named leftover temp`() {
        val staleTemp = uri("stale-temp")
        val entries = listOf(
            SafDirEntry("Track.flac", uri("orig")),
            SafDirEntry("Track.flac.vmstmp", staleTemp),
        )
        assertEquals(SafDirEntry("Track.flac.vmstmp", staleTemp), findEntryNamed(entries, "Track.flac.vmstmp"))
    }

    @Test
    fun `findEntryNamed returns null when no entry carries that exact name`() {
        val entries = listOf(SafDirEntry("Track.flac", uri("orig")))
        assertEquals(null, findEntryNamed(entries, "Track.flac.vmstmp"))
    }

    @Test
    fun `isTempNameDisambiguated is false when the provider honored the exact requested name`() {
        assertFalse(isTempNameDisambiguated("Track.flac.vmstmp", "Track.flac.vmstmp"))
    }

    @Test
    fun `isTempNameDisambiguated is true when the provider auto-disambiguated the name`() {
        assertTrue(isTempNameDisambiguated("Track.flac.vmstmp", "Track.flac.vmstmp (1)"))
    }

    @Test
    fun `isTempNameDisambiguated fails closed when the actual name could not be verified at all`() {
        // A null actual name (the single-document query itself failed) must
        // fail closed exactly like a genuine mismatch — never "probably fine".
        assertTrue(isTempNameDisambiguated("Track.flac.vmstmp", null))
    }

    // =========================================================================
    // Rite of the Kept Name — [createMimeFor], the PREVENTION sibling to
    // [isTempNameDisambiguated]'s DETECTION. Gates the create-MIME on the
    // TEMP_SUFFIX marker so the standard AOSP ExternalStorageProvider never
    // coerces an audio/image extension onto a marker-suffixed temp name.
    // =========================================================================

    @Test
    fun `createMimeFor coerces a temp audio name to octet-stream`() {
        assertEquals("application/octet-stream", createMimeFor("Track.flac.vmstmp", "audio/flac"))
    }

    @Test
    fun `createMimeFor coerces a temp art name to octet-stream`() {
        assertEquals("application/octet-stream", createMimeFor("folder.jpg.vmstmp", "image/jpeg"))
    }

    @Test
    fun `createMimeFor leaves a final audio name's real MIME untouched`() {
        assertEquals("audio/flac", createMimeFor("Track.flac", "audio/flac"))
    }

    @Test
    fun `createMimeFor leaves a final art name's real MIME untouched`() {
        assertEquals("image/jpeg", createMimeFor("folder.jpg", "image/jpeg"))
    }

    @Test
    fun `createMimeFor leaves an extensionless final name's MIME untouched`() {
        assertEquals("text/plain", createMimeFor("README", "text/plain"))
    }
}
