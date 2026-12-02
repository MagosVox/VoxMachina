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

import android.content.ContentResolver
import android.content.Context
import android.content.ContextWrapper
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.preferences.LibrarySyncRuntimeStore
import com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore
import com.voxmachinaaudio.player.data.sanctum.SanctumWriter
import com.voxmachinaaudio.player.data.scan.FirstCriticalPhase
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.util.Collections

/**
 * The table-rebuild window of [LibrarySyncManager.fullRescan] (D-RESCAN-GHOST-FLASH): the real
 * `fullRescan()` is driven against a REAL Room database, and the window flag
 * ([LibrarySyncManager.tableRebuilding]) is sampled at every DAO call through a delegating proxy,
 * so the sample is taken at the instant the table is touched, not inferred.
 *
 * -- Test Attestation (Doctrine/test_attestation_charter.md) --
 * TA1 (mechanical): see per-test asserted behavior below.
 * TA2 (user-observable): a listener who runs a full rescan with a playlist page open never sees the
 *   page declare a song "unavailable" for want of a refill that is still on its way: the Engine
 *   announces the span in which the songs table is being rebuilt, and ends the announcement when the
 *   rebuild ends, however it ends.
 * TA3 (invariant): the Regent's never-hide-the-truth axiom (project memory
 *   `feedback_never_hide_the_truth.md`; Borne Scroll rite doc section 10.11): "unavailable" is a
 *   verdict about the library, and while the library is being rebuilt the Engine does not yet know
 *   it, so it must not pronounce it; and, equally, a window that never closed would withhold a true
 *   verdict for ever, so the window closes on every exit.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LibrarySyncManagerRebuildWindowTest {

    private lateinit var db: AppDatabase
    private lateinit var tempDir: File

    /** Every DAO call made through the proxy: method name paired with the window flag at that instant. */
    private val daoTrace: MutableList<Pair<String, Boolean>> = Collections.synchronizedList(mutableListOf())

    /** Set by [buildManager]; the proxy reads it. */
    private var probe: LibrarySyncManager? = null

    @Suppress("DEPRECATION")
    @Before
    fun setUp() = runBlocking {
        // a class earlier in this fork may have left the singleton open
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
        db = AppDatabase.getInstance(RuntimeEnvironment.getApplication())
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir = createTempDir("rebuild_window")
        // sync() awaits this process-lifetime singleton; nothing in a JVM test completes it.
        if (!FirstCriticalPhase.complete.isCompleted) FirstCriticalPhase.complete.complete(Unit)
    }

    @After
    fun tearDown() = runBlocking {
        withContext(Dispatchers.IO) { db.clearAllTables() }
        tempDir.deleteRecursively()
        SanctumWriter.resetForTest()
        AppDatabase.resetForTest()
    }

    private fun makeContext(): Context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
        override fun getCacheDir(): File = tempDir
        override fun getContentResolver(): ContentResolver = object : ContentResolver(null) {}
        override fun getExternalFilesDirs(type: String?): Array<File?> = emptyArray()
    }

    private fun makeUpgradeStateStore(): LibraryUpgradeStateStore {
        val f = File(tempDir, "upgrade_${System.nanoTime()}.preferences_pb")
        return LibraryUpgradeStateStore(PreferenceDataStoreFactory.create(produceFile = { f }))
    }

    private fun makeRuntimeStore(): LibrarySyncRuntimeStore {
        val f = File(tempDir, "runtime_${System.nanoTime()}.preferences_pb")
        val store = LibrarySyncRuntimeStore(PreferenceDataStoreFactory.create(produceFile = { f }))
        runBlocking { store.setLastSeenMediaStoreVersionMap(mapOf("external" to "stable")) }
        return store
    }

    /** The real DAO behind a proxy that samples the window flag at every call; [failOn] makes one method throw. */
    private fun probedDao(failOn: String? = null): SongDao {
        val real = db.songDao()
        return Proxy.newProxyInstance(
            SongDao::class.java.classLoader,
            arrayOf(SongDao::class.java),
            InvocationHandler { _, method, args ->
                daoTrace += method.name to (probe?.tableRebuilding?.value ?: false)
                if (method.name == failOn) throw IllegalStateException("wipe failed")
                try {
                    method.invoke(real, *(args ?: emptyArray()))
                } catch (e: InvocationTargetException) {
                    throw e.targetException
                }
            },
        ) as SongDao
    }

    /** A manager whose MediaStore seam reports [onSeam] each time sync() asks it (an early point inside sync()). */
    private fun buildManager(
        failOn: String? = null,
        onSeam: (LibrarySyncManager) -> Unit = {},
    ): LibrarySyncManager {
        lateinit var manager: LibrarySyncManager
        manager = object : LibrarySyncManager(
            ctx = makeContext(),
            songDao = probedDao(failOn),
            upgradeStateStore = makeUpgradeStateStore(),
            librarySyncRuntimeStore = makeRuntimeStore(),
            sdkInt = 33,
        ) {
            override fun queryMediaStoreIdModified(): Map<Long, Long> {
                daoTrace += "SEAM:queryMediaStoreIdModified" to tableRebuilding.value
                onSeam(manager)
                return emptyMap()
            }
            override suspend fun queryMediaStoreSongs(ids: Set<Long>): List<SongEntity> = emptyList()
            override suspend fun acquireMediaStoreVersionMap(): VersionAcquisition =
                VersionAcquisition(mapOf("external" to "stable"), false)
        }
        probe = manager
        return manager
    }

    private fun flagAt(name: String): List<Boolean> = daoTrace.filter { it.first == name }.map { it.second }

    // -------------------------------------------------------------------------

    /**
     * TA1: the window flag is already up when `deleteAll` is called, is still up at a point deep
     *      inside `sync()` (the first DAO read of its MediaStore leg), and is down at the first DAO
     *      call of the art pass that follows `sync()`; it is down on return.
     * TA2: the page open during a rescan is held pending from before the wipe to the end of the refill,
     *      and not a moment longer (the art and enrichment passes leave the rows whole).
     * TA3: never-hide-the-truth axiom (feedback_never_hide_the_truth.md; Borne Scroll rite doc section
     *      10.11): no instant at which the table is emptied or part-refilled is unannounced.
     */
    @Test
    fun `the flag rises before deleteAll, spans sync, and falls before the art pass`() = runBlocking {
        val manager = buildManager()
        assertFalse("precondition: no window before a rescan", manager.tableRebuilding.value)
        val epochBefore = manager.tableRebuildEpoch

        manager.fullRescan()

        assertEquals("deleteAll was called exactly once", 1, flagAt("deleteAll").size)
        assertTrue("the flag is up AT deleteAll", flagAt("deleteAll").single())
        assertTrue("the flag is up at the MediaStore seam inside sync()", flagAt("SEAM:queryMediaStoreIdModified").all { it })
        assertTrue("the seam inside sync() was reached", flagAt("SEAM:queryMediaStoreIdModified").isNotEmpty())

        // Every DAO call from deleteAll up to the seam, and every call made by sync() itself, is inside the window;
        // the first call of resolveArt() (after sync() returned) is outside it.
        val names = daoTrace.map { it.first }
        val artPassStart = names.indexOfFirst { it == "unresolvedArtWithApicLocator" || it == "unresolvedArt" }
        assertTrue("the art pass issued a DAO read (trace=$names)", artPassStart >= 0)
        assertFalse("the flag is down at the first DAO call of the art pass", daoTrace[artPassStart].second)
        val wipeAt = names.indexOf("deleteAll")
        assertTrue(
            "every DAO call from the wipe to the end of sync() is inside the window (trace=$daoTrace)",
            daoTrace.subList(wipeAt, artPassStart).all { it.second },
        )
        assertFalse("the flag is down on return", manager.tableRebuilding.value)
        assertEquals("exactly one window was opened", epochBefore + 1, manager.tableRebuildEpoch)
    }

    /**
     * TA1: when `sync()` throws, `fullRescan` rethrows and the flag has fallen (the `finally`).
     * TA2: a rescan that fails does not leave the playlist pages pending for the rest of the session.
     * TA3: never-hide-the-truth axiom (feedback_never_hide_the_truth.md; Borne Scroll rite doc section
     *      10.11): after a failed rescan the table is what it truly is, and the Engine says so.
     */
    @Test
    fun `a throwing sync lowers the flag`() = runBlocking {
        val manager = buildManager(onSeam = { throw IllegalStateException("sync blew up") })
        try {
            manager.fullRescan()
            fail("fullRescan must rethrow the sync failure")
        } catch (e: IllegalStateException) {
            assertEquals("sync blew up", e.message)
        }
        assertFalse("the flag fell although sync() threw", manager.tableRebuilding.value)
        assertTrue("it had been up inside sync()", flagAt("SEAM:queryMediaStoreIdModified").single())
    }

    /**
     * TA1: when `sync()` is cancelled (a CancellationException from inside it) the flag falls.
     * TA2: leaving the screen or the process scope ending mid-rescan never strands the pages pending.
     * TA3: never-hide-the-truth axiom (feedback_never_hide_the_truth.md; Borne Scroll rite doc section
     *      10.11): a cancelled rebuild is not a reason to withhold the truth for ever.
     */
    @Test
    fun `a cancelled sync lowers the flag`() = runBlocking {
        val manager = buildManager(onSeam = { throw CancellationException("cancelled mid-sync") })
        try {
            manager.fullRescan()
            fail("the cancellation must propagate")
        } catch (e: CancellationException) {
            // expected
        }
        assertFalse("the flag fell although sync() was cancelled", manager.tableRebuilding.value)
    }

    /**
     * TA1: when the wipe itself throws (deleteAll), the window the wipe opened is closed before the
     *      failure leaves, so the flag is not left raised with no sync() to lower it.
     * TA2: a rescan that cannot even begin does not strand the pages pending.
     * TA3: never-hide-the-truth axiom (feedback_never_hide_the_truth.md; Borne Scroll rite doc section
     *      10.11): the same, at the other end of the window.
     */
    @Test
    fun `a failed wipe lowers the flag`() = runBlocking {
        val manager = buildManager(failOn = "deleteAll")
        try {
            manager.fullRescan()
            fail("the wipe failure must propagate")
        } catch (e: IllegalStateException) {
            assertEquals("wipe failed", e.message)
        }
        assertFalse("the flag fell although the wipe failed", manager.tableRebuilding.value)
        assertTrue("the wipe was attempted inside the window", flagAt("deleteAll").single())
        assertTrue("sync() never ran", flagAt("SEAM:queryMediaStoreIdModified").isEmpty())
    }

    /**
     * TA1: two overlapping windows (the second rescan's wipe lands between the first's mutex release
     *      and its sync()): the flag stays up when the first ends and falls only when the last ends;
     *      the epoch advances once per window.
     * TA2: a second rescan started during the first never lets the page show a half-refilled table
     *      because the first one finished.
     * TA3: never-hide-the-truth axiom (feedback_never_hide_the_truth.md; Borne Scroll rite doc section
     *      10.11): the window is the union of the rebuilds, not the first to end.
     */
    @Test
    fun `overlapping windows keep the flag up until the last ends`() {
        val manager = buildManager()
        val e0 = manager.tableRebuildEpoch
        manager.enterRebuild() // first rescan's wipe
        manager.enterRebuild() // second rescan's wipe, before the first's sync() took the mutex
        assertTrue(manager.tableRebuilding.value)
        manager.exitRebuild() // first rescan's sync() returns
        assertTrue("the flag must survive the FIRST end while the second rebuild is still under way", manager.tableRebuilding.value)
        manager.exitRebuild() // second rescan's sync() returns
        assertFalse("the flag falls at the LAST end", manager.tableRebuilding.value)
        assertEquals("the epoch counts windows opened, never reset", e0 + 2, manager.tableRebuildEpoch)
        manager.enterRebuild()
        assertTrue("a new window rises again", manager.tableRebuilding.value)
        manager.exitRebuild()
        assertFalse(manager.tableRebuilding.value)
    }

    /**
     * TA1: an ordinary `sync()` (observer-fired, first scan, pull-to-refresh) never raises the flag and
     *      never advances the epoch; the DAO calls it makes are all sampled with the flag down.
     * TA2: a routine library refresh does not blank playlist pages; only the emptying rescan does.
     * TA3: never-hide-the-truth axiom (feedback_never_hide_the_truth.md; Borne Scroll rite doc section
     *      10.11): a window is claimed only where the table is truly being rebuilt.
     */
    @Test
    fun `an ordinary sync never raises the flag`() = runBlocking {
        val manager = buildManager()
        val epochBefore = manager.tableRebuildEpoch

        manager.sync()

        assertTrue("the seam inside sync() was reached", flagAt("SEAM:queryMediaStoreIdModified").isNotEmpty())
        assertTrue("no DAO call or seam during an ordinary sync saw the flag up", daoTrace.none { it.second })
        assertFalse(manager.tableRebuilding.value)
        assertEquals("no window opened", epochBefore, manager.tableRebuildEpoch)
    }
}
