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

package com.voxmachinaaudio.player.data

import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import org.junit.After
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File

/**
 * Unit tests for [LibrarySyncManager.isWithinGrantedScope], the single
 * MS-leg cross-leg predicate consulted at the three MS-leg filter seams of
 * the Rite of the Scoped Census.
 *
 * Covers the campaign-spec Fabricator obligations that touch the predicate
 * directly:
 *  - #1 MS-leg Arbiter-entry rejection (Download seeds, Music scope).
 *  - #4 trailing-slash sibling-prefix discipline (`/Music` does not admit
 *    `/MusicVideos`; admits both `/Music` itself AND descendants).
 *  - #5 admit-none on empty `scopePrefixes`.
 *  - #8 routine sync under zero grants — the predicate's empty-list-reject
 *    branch IS the no-op upsert guard at the assembly seam.
 *
 * Pure-JVM strategy: construct LSM with `ctx = null` and exercise the
 * predicate directly. The predicate has no Android dependencies; the LSM
 * instance is only needed because the method is on the class for visibility.
 *
 * Rite of the Scoped Census — Gate 1.
 *
 * **Rite of the Ephemeral Census — Gate 1 note:** The two SAF filter sites
 * (walker root list filter + observer registration filter) now use
 * [com.voxmachinaaudio.player.data.saf.SafAdmissionPolicy.isAdmissibleAuthority]
 * rather than `canonicalPrefixForTreeUri != null`. Those sites are not
 * directly testable in this pure-JVM file (they require a DAO). This file
 * retains its scope on [isWithinGrantedScope] (the MS-leg predicate). SAF
 * admission policy is covered by
 * [com.voxmachinaaudio.player.data.saf.SafAdmissionPolicyTest].
 */
class LibrarySyncManagerScopedCensusTest {

    private val tempFiles = mutableListOf<File>()

    @Before
    fun setUp() {
        tempFiles.clear()
    }

    @After
    fun tearDown() {
        tempFiles.forEach { it.delete() }
    }

    private fun makeStore(): LibraryUpgradeStateStore {
        val f = File.createTempFile("scoped_census_test_", ".preferences_pb").also { tempFiles += it }
        val ds = PreferenceDataStoreFactory.create(produceFile = { f })
        return LibraryUpgradeStateStore(ds)
    }

    private fun makeManager(): LibrarySyncManager = LibrarySyncManager(
        ctx = null,
        songDao = NoopSongDao(),
        upgradeStateStore = makeStore(),
    )

    // =========================================================================
    // Test 1 — MS site :2719 Arbiter loop entry: out-of-scope MS entity
    //          (Download) rejected when scope is [/Music].
    // =========================================================================

    @Test
    fun `arbiter loop entry - download row rejected under Music-only scope`() {
        val lsm = makeManager()
        val prefixes = listOf("/storage/emulated/0/Music")
        val downloadLocation = "/storage/emulated/0/Download"

        val admitted = lsm.isWithinGrantedScope(downloadLocation, prefixes)

        assertFalse(
            "Download-seeded MS row must not be admitted under Music-only scope " +
                "(Soulseek-to-Download workflow leak guard).",
            admitted,
        )
    }

    // =========================================================================
    // Test 4 — Trailing-slash discipline (sibling-prefix collision guard).
    // =========================================================================

    @Test
    fun `Music admits a track under Music slash`() {
        val lsm = makeManager()
        val prefixes = listOf("/storage/emulated/0/Music")
        val descendant = "/storage/emulated/0/Music/Album"
        assertTrue(lsm.isWithinGrantedScope(descendant, prefixes))
    }

    @Test
    fun `Music admits Music itself`() {
        val lsm = makeManager()
        val prefixes = listOf("/storage/emulated/0/Music")
        // The trailing-slash discipline: ("/Music/").startsWith("/Music/") == true.
        assertTrue(lsm.isWithinGrantedScope("/storage/emulated/0/Music", prefixes))
    }

    @Test
    fun `Music does NOT admit MusicVideos (sibling-prefix collision)`() {
        val lsm = makeManager()
        val prefixes = listOf("/storage/emulated/0/Music")
        val sibling = "/storage/emulated/0/MusicVideos/clip.flac"
        assertFalse(
            "Trailing-slash discipline must prevent sibling-prefix collision.",
            lsm.isWithinGrantedScope(sibling, prefixes),
        )
    }

    @Test
    fun `empty canonicalLocation is rejected by construction`() {
        val lsm = makeManager()
        val prefixes = listOf("/storage/emulated/0/Music")
        assertFalse(lsm.isWithinGrantedScope("", prefixes))
    }

    @Test
    fun `blank canonicalLocation is rejected`() {
        val lsm = makeManager()
        val prefixes = listOf("/storage/emulated/0/Music")
        assertFalse(lsm.isWithinGrantedScope("   ", prefixes))
    }

    // =========================================================================
    // Test 5 / Test 8 — Admit-none on empty scopePrefixes (zero grants /
    //                   post-revoke / non-externalstorage-only after filter).
    // =========================================================================

    @Test
    fun `empty scopePrefixes admits nothing`() {
        val lsm = makeManager()
        val prefixes = emptyList<String>()

        assertFalse(lsm.isWithinGrantedScope("/storage/emulated/0/Music/foo.flac", prefixes))
        assertFalse(lsm.isWithinGrantedScope("/storage/emulated/0/Download/bar.flac", prefixes))
        assertFalse(lsm.isWithinGrantedScope("/anywhere/at/all", prefixes))
    }

    // =========================================================================
    // Multi-prefix coverage: any prefix matches.
    // =========================================================================

    @Test
    fun `any matching prefix in a multi-grant scope admits`() {
        val lsm = makeManager()
        val prefixes = listOf(
            "/storage/emulated/0/Music",
            "/storage/1234-5678/Albums",
        )
        assertTrue(lsm.isWithinGrantedScope("/storage/emulated/0/Music/foo.flac", prefixes))
        assertTrue(lsm.isWithinGrantedScope("/storage/1234-5678/Albums/bar.flac", prefixes))
        assertFalse(lsm.isWithinGrantedScope("/storage/emulated/0/Podcasts/baz.flac", prefixes))
    }

    // =========================================================================
    // SOURCE_FILESYSTEM-shaped canonical (no leading slash, opaque saf:
    // sentinel from CanonicalLocationSynthesizer.fromSaf for non-externalstorage)
    // is rejected by the externalstorage-shaped prefix — symmetric admit-none
    // path for Behavior Matrix #9 / #10.
    // =========================================================================

    @Test
    fun `opaque saf-sentinel canonicalLocation is rejected by externalstorage prefix`() {
        val lsm = makeManager()
        val prefixes = listOf("/storage/emulated/0/Music")
        val opaque = "saf:com.thirdparty.documents:abc"
        assertFalse(lsm.isWithinGrantedScope(opaque, prefixes))
    }

    // NoopSongDao is shared at [com.voxmachinaaudio.player.data.NoopSongDao]
    // (same package, no import needed).
}
