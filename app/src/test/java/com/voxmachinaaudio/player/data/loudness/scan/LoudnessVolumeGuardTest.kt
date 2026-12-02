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

package com.voxmachinaaudio.player.data.loudness.scan

import com.voxmachinaaudio.player.data.saf.FakeStorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.NullStorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.StorageVolumeProvider
import com.voxmachinaaudio.player.data.saf.VolumeSnapshot
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Rite of the Released Measure G2, I13 (L6): the pure volume guard. Pure JVM, no clock, no Room.
 *
 * TA1: each test feeds a location and a provider double and asserts the verdict of the one public function.
 * TA2: a track on an unplugged volume is never counted against the file; a provider that cannot say is never read as
 *      "absent" (fail-open), so no charge is ever invented and none is withheld on a guess.
 * TA3: I13; campaign section 6c G2 item 1 (resolution, absent definition, fail-open).
 */
class LoudnessVolumeGuardTest {

    private fun vol(uuid: String?, state: String = "mounted", directory: String? = null, removable: Boolean = true) =
        VolumeSnapshot(uuid = uuid, description = "v", isRemovable = removable, state = state, directory = directory)

    /** The primary: not removable, null uuid. */
    private val primary = vol(null, directory = "/storage/emulated/0", removable = false)

    private val throwing = object : StorageVolumeProvider {
        override fun getStorageVolumes(): List<VolumeSnapshot> = throw IllegalStateException("provider down")
    }

    // ---- volumeIdOf ----

    @Test
    fun `volumeIdOf resolves both canonicalLocation shapes`() {
        assertEquals("ABCD-1234", LoudnessVolumeGuard.volumeIdOf("/storage/ABCD-1234/Music/x.flac"))
        assertEquals("abcd-1234", LoudnessVolumeGuard.volumeIdOf("abcd-1234:Music/x.flac"))
        assertEquals(
            "0123-4567-89AB-CDEF",
            LoudnessVolumeGuard.volumeIdOf("/storage/0123-4567-89AB-CDEF/a/b.dsf"),
        )
    }

    @Test
    fun `volumeIdOf is null for every unresolvable shape`() {
        assertNull(LoudnessVolumeGuard.volumeIdOf(null))
        assertNull(LoudnessVolumeGuard.volumeIdOf(""))
        assertNull(LoudnessVolumeGuard.volumeIdOf("/storage/emulated/0/Music/x.flac"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("external_primary:Music/x.flac"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("saf:provider/x"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("https://host/x.flac"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("/data/user/0/x.flac"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("loc/1"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("/storage/self/primary/x"))
    }

    // ---- isVolumeAbsent ----

    @Test
    fun `a volume missing from the provider is absent in both location shapes`() {
        val provider = FakeStorageVolumeProvider(listOf(primary, vol("1111-2222")))
        assertTrue(LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", provider))
        assertTrue(LoudnessVolumeGuard.isVolumeAbsent("abcd-1234:Music/x", provider))
    }

    @Test
    fun `a mounted or read-only volume is present, compared case-insensitively`() {
        val provider = FakeStorageVolumeProvider(listOf(vol("abcd-1234", "mounted"), vol("5555-6666", "mounted_ro")))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", provider))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("5555-6666:Music/x", provider))
    }

    @Test
    fun `a listed volume in any other state is absent`() {
        for (state in listOf("removed", "unmounted", "ejecting", "checking", "bad_removal", "unmountable")) {
            val provider = FakeStorageVolumeProvider(listOf(vol("ABCD-1234", state)))
            assertTrue("state $state", LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", provider))
        }
    }

    @Test
    fun `fail-open - a throwing provider, an empty list and an unresolvable location are never absent`() {
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", throwing))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", NullStorageVolumeProvider))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("abcd-1234:Music/x", NullStorageVolumeProvider))
        val absentEverything = FakeStorageVolumeProvider(listOf(vol("1111-2222")))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("/storage/emulated/0/x", absentEverything))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("saf:x/y", absentEverything))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent(null, absentEverything))
    }

    @Test
    fun `a non-removable primary with a null uuid never matches, so the track reads absent`() {
        // The provider returned a non-empty list that does not name the id: absent (the primary has a null uuid).
        val provider = FakeStorageVolumeProvider(listOf(primary))
        assertTrue(LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", provider))
    }

    // ---- directory match, no-hyphen ids, untrustworthy snapshot, SAF, excluded prefixes ----

    @Test
    fun `a volume matches by the last segment of its directory`() {
        for (dir in listOf("/mnt/media_rw/ext-sd", "/storage/ext-sd", "/storage/ext-sd/")) {
            val present = FakeStorageVolumeProvider(listOf(primary, vol(null, directory = dir)))
            assertFalse(dir, LoudnessVolumeGuard.isVolumeAbsent("/storage/ext-sd/x", present))
            val unmounted = FakeStorageVolumeProvider(listOf(primary, vol(null, "unmounted", directory = dir)))
            assertTrue(dir, LoudnessVolumeGuard.isVolumeAbsent("/storage/ext-sd/x", unmounted))
        }
        val other = FakeStorageVolumeProvider(listOf(primary, vol(null, directory = "/mnt/media_rw/other")))
        assertTrue(LoudnessVolumeGuard.isVolumeAbsent("/storage/ext-sd/x", other))
    }

    @Test
    fun `a no-hyphen volume id is resolved, present and absent`() {
        val id = "6A3C0F5D3C0F2A1B"
        assertEquals(id, LoudnessVolumeGuard.volumeIdOf("/storage/$id/x"))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("/storage/$id/x", FakeStorageVolumeProvider(listOf(primary, vol(id)))))
        assertFalse(
            LoudnessVolumeGuard.isVolumeAbsent("/storage/$id/x", FakeStorageVolumeProvider(listOf(primary, vol(id.lowercase())))),
        )
        assertTrue(LoudnessVolumeGuard.isVolumeAbsent("/storage/$id/x", FakeStorageVolumeProvider(listOf(primary, vol("1111-2222")))))
    }

    @Test
    fun `a mounted removable volume with neither uuid nor directory makes the snapshot untrustworthy`() {
        val provider = FakeStorageVolumeProvider(listOf(primary, vol("1111-2222"), vol(null), vol("  ", directory = " ")))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", provider))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("abcd-1234:Music/x", provider))
        // An UNMOUNTED nameless removable volume does not poison the snapshot.
        val unmountedNameless = FakeStorageVolumeProvider(listOf(primary, vol(null, "unmounted")))
        assertTrue(LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", unmountedNameless))
    }

    @Test
    fun `SAF-shaped ids resolve present and absent`() {
        assertEquals("abcd-1234", LoudnessVolumeGuard.volumeIdOf("abcd-1234:Music/x"))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("abcd-1234:Music/x", FakeStorageVolumeProvider(listOf(primary, vol("ABCD-1234")))))
        assertTrue(LoudnessVolumeGuard.isVolumeAbsent("abcd-1234:Music/x", FakeStorageVolumeProvider(listOf(primary, vol("1111-2222")))))
    }

    @Test
    fun `a matched volume that is not mounted is absent, and one mounted match among several makes it present`() {
        assertTrue(
            LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", FakeStorageVolumeProvider(listOf(primary, vol("ABCD-1234", "ejecting")))),
        )
        val both = FakeStorageVolumeProvider(
            listOf(primary, vol("ABCD-1234", "unmounted"), vol(null, directory = "/storage/ABCD-1234")),
        )
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("/storage/ABCD-1234/x", both))
    }

    @Test
    fun `every excluded prefix names no volume and is never absent`() {
        val provider = FakeStorageVolumeProvider(listOf(primary, vol("1111-2222")))
        val prefixes = listOf(
            "primary", "external_primary", "saf", "http", "https", "content", "file", "ftp", "ftps", "sftp", "smb",
            "dav", "webdav", "cloud",
        )
        for (prefix in prefixes) {
            for (p in listOf(prefix, prefix.uppercase())) {
                assertNull(p, LoudnessVolumeGuard.volumeIdOf("$p:Music/x"))
                assertFalse(p, LoudnessVolumeGuard.isVolumeAbsent("$p:Music/x", provider))
            }
        }
        assertNull(LoudnessVolumeGuard.volumeIdOf("abcd://host/x"))
        assertNull(LoudnessVolumeGuard.volumeIdOf(":Music/x"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("a/b:x"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("/storage/emulated/0/x"))
        assertNull(LoudnessVolumeGuard.volumeIdOf("/mnt/media_rw/ABCD-1234/x"))
        assertFalse(LoudnessVolumeGuard.isVolumeAbsent("https://h/x", provider))
    }

    @Test
    fun `MediaStore external and internal volume names name no volume and are never absent`() {
        val onlyPrimary = FakeStorageVolumeProvider(listOf(primary))
        for (loc in listOf("external:Music/x", "internal:x", "EXTERNAL:x")) {
            assertNull(loc, LoudnessVolumeGuard.volumeIdOf(loc))
            assertFalse(loc, LoudnessVolumeGuard.isVolumeAbsent(loc, onlyPrimary))
        }
    }
}
