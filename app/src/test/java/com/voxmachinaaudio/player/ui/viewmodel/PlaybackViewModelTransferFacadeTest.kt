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

package com.voxmachinaaudio.player.ui.viewmodel

import android.content.Context
import android.content.ContextWrapper
import android.net.Uri
import androidx.datastore.preferences.core.edit
import com.voxmachinaaudio.player.data.PlaylistRepository
import com.voxmachinaaudio.player.data.PlaylistRepository.Playlist
import com.voxmachinaaudio.player.data.PlaylistRepository.PlaylistEntry
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.LoudnessAnchorScanRow
import com.voxmachinaaudio.player.data.db.SongDao
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportRefusal
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportResult
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportOutcome
import com.voxmachinaaudio.player.data.m3u.anchorRow
import com.voxmachinaaudio.player.data.playlistDataStore
import com.voxmachinaaudio.player.data.rooted.RootedScroll
import com.voxmachinaaudio.player.data.rooted.RootedScrolls
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.InputStream
import java.lang.reflect.Proxy
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * The transfer facade of [PlaybackViewModel] — `exportPlaylists`, `importPlaylists`,
 * `reportPickerUnavailable`, `dismissTransferSummary` and the `transferState` / `manualPlaylistsLoaded`
 * flows (Rite of the Borne Scroll, §5.6, §7 G2; S1, S2, S3, S4, S6, S7, S8, S12, S13, S14, S16, I11).
 * `memory/completed/campaign_rite_of_the_borne_scroll.md`.
 *
 * **Seams (no production test hook).** Constructed as the house VM suites do (a plain `PlaybackViewModel()`
 * under a test Main dispatcher); the three bound collaborators
 * have no injection point, so `appContext`, `songDao` and `playlistRepository`, and the `_manualPlaylists` /
 * `_manualPlaylistsLoaded` mirrors, are placed by reflection (the engine suites' `getDeclaredField` idiom).
 * The `songDao` is a `java.lang.reflect.Proxy` over the real [SongDao] interface answering only
 * `loudnessAnchorScanRows`. The facade's IO job is made observable by a [ProbeContext] whose
 * `getContentResolver()` (the job's first call) can park the job, fail it, or throw `Error` — the
 * facade's own code, not a mock of it, runs on the real `Dispatchers.IO`. A picked file's bytes come from
 * Robolectric's `registerInputStream`; the export's `SafDocumentWritePort` and `SafChildLister` run for real
 * over a Robolectric resolver with no provider behind it, so the run's single folder listing answers null and
 * every playlist fails as `FOLDER_LOST` at that one listing (not a per-playlist failure inside the transfer);
 * that failure is the vocabulary under test here, and it discriminates the production `listChildren` wiring
 * from an `emptyList()` stand-in, which would instead fail every write as `WRITE_FAILED`. The transfer's own
 * writing is pinned by `PlaylistTransferExportTest`. The plain
 * `android.app.Application` is pinned: the app's own `Application` starts the `VoxMachinaApplication` reconcile, which
 * clears `playlistDataStore` under a running test.
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], application = android.app.Application::class)
class PlaybackViewModelTransferFacadeTest {

    private val app get() = RuntimeEnvironment.getApplication()
    private val tree: Uri = Uri.parse("content://com.android.externalstorage.documents/tree/primary%3AMusic")

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        runBlocking { app.playlistDataStore.edit { it.clear() }; Unit }
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
        runBlocking { app.playlistDataStore.edit { it.clear() }; Unit }
    }

    // ---- seams ----

    /** A context whose `getContentResolver()` — the IO job's first call — can park, fail, or count. */
    private class ProbeContext(base: Context) : ContextWrapper(base) {
        val resolverCalls = AtomicInteger()
        val entered = CountDownLatch(1)

        @Volatile var gate: CountDownLatch? = null

        @Volatile var failWith: Throwable? = null

        override fun getContentResolver(): android.content.ContentResolver {
            resolverCalls.incrementAndGet()
            entered.countDown()
            gate?.await(10, TimeUnit.SECONDS)
            failWith?.let { throw it }
            return super.getContentResolver()
        }
    }

    private fun daoReturning(rows: List<LoudnessAnchorScanRow>, calls: AtomicInteger = AtomicInteger()): SongDao =
        Proxy.newProxyInstance(SongDao::class.java.classLoader, arrayOf(SongDao::class.java)) { _, m, _ ->
            when (m.name) {
                "loudnessAnchorScanRows" -> { calls.incrementAndGet(); rows }
                "toString" -> "SongDaoProxy"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException(m.name)
            }
        } as SongDao

    private fun setField(vm: PlaybackViewModel, name: String, value: Any?) {
        PlaybackViewModel::class.java.getDeclaredField(name).apply { isAccessible = true; set(vm, value) }
    }

    @Suppress("UNCHECKED_CAST")
    private fun <T> mirror(vm: PlaybackViewModel, name: String): MutableStateFlow<T> =
        PlaybackViewModel::class.java.getDeclaredField(name).apply { isAccessible = true }.get(vm) as MutableStateFlow<T>

    /** A VM bound the way `bindService` leaves it, over [manual] playlists already loaded (unless [loaded] is false). */
    private fun boundVm(
        ctx: Context = app,
        dao: SongDao? = daoReturning(emptyList()),
        repo: PlaylistRepository? = PlaylistRepository(app),
        manual: List<Playlist> = emptyList(),
        loaded: Boolean = true,
        libraryReady: Boolean = true,
        rootedLoaded: Boolean = true,
    ): PlaybackViewModel {
        val vm = PlaybackViewModel()
        // The library has been read and can be vouched for (the transfers refuse otherwise, D-RESCAN-GHOST-FLASH).
        if (libraryReady) vm.seedSongsForTest(emptyList())
        setField(vm, "appContext", ctx)
        setField(vm, "songDao", dao)
        setField(vm, "playlistRepository", repo)
        mirror<List<Playlist>>(vm, "_manualPlaylists").value = manual
        mirror<Boolean>(vm, "_manualPlaylistsLoaded").value = loaded
        // The folder playlists have been read (an empty list), as the export gate now requires (FG-2).
        if (rootedLoaded) mirror<List<RootedScroll>?>(vm, "_rootedScrollRules").value = emptyList()
        return vm
    }

    private fun playlist(id: String) = Playlist(id, "Name $id", listOf(PlaylistEntry.Resolved(1)))

    private inline fun <reified S : TransferState> awaitState(vm: PlaybackViewModel): S {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            val s = vm.transferState.value
            if (s is S) return s
            Thread.sleep(10)
        }
        throw AssertionError("transferState never became ${S::class.simpleName}; stuck at ${vm.transferState.value}")
    }

    private fun awaitWorking(vm: PlaybackViewModel, done: Int, total: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (System.nanoTime() < deadline) {
            if (vm.transferState.value == TransferState.Working(done, total)) return
            Thread.sleep(10)
        }
        throw AssertionError("transferState never became Working($done, $total); stuck at ${vm.transferState.value}")
    }

    private fun doneSummary(vm: PlaybackViewModel) = awaitState<TransferState.Done>(vm).summary

    // ---- NOT_READY ----

    /**
     * TA1: On a `PlaybackViewModel` whose service never bound (`appContext`, `songDao`, `playlistRepository` all null)
     *   calls `exportPlaylists`, dismisses, then `importPlaylists` with two uris, and reads `transferState`; also calls
     *   `importPlaylists(emptyList())`.
     * TA2: Tapping Export or Import straight after a cold start, before the service is up, shows a clear summary that
     *   the Engine has not yet gathered its library — never a silent nothing — and an empty file pick (a cancelled
     *   picker) still does nothing at all.
     * TA3: Preserves S6 (`NOT_READY` raised by the facade itself, a typed `Done`, never silence), §5.6 "Not ready", and
     *   `charter.md` §VI.4.
     */
    @Test
    fun `an unbound view model reports NOT_READY as a typed summary on both directions`() {
        val vm = PlaybackViewModel()

        vm.exportPlaylists(tree, listOf("a"))
        assertEquals(
            TransferState.Done(TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), vanished = 0)),
            vm.transferState.value,
        )
        vm.dismissTransferSummary()
        assertEquals(TransferState.Idle, vm.transferState.value)

        vm.importPlaylists(emptyList())
        assertEquals("a cancelled picker is a silent no-op", TransferState.Idle, vm.transferState.value)

        vm.importPlaylists(listOf(Uri.parse("content://x/1"), Uri.parse("content://x/2")))
        assertEquals(
            TransferState.Done(
                TransferSummary.Import(List(2) { ImportOutcome.Failed(null, ImportFailure.NOT_READY) }),
            ),
            vm.transferState.value,
        )
    }

    /**
     * TA1: On a bound view model whose playlists have not loaded (`manualPlaylistsLoaded` false) calls `exportPlaylists`
     *   with an id; reads `transferState` and the library-row calls.
     * TA2: Exporting before the playlist list has loaded says the Engine has not yet gathered its library and playlists
     *   instead of reporting every chosen playlist as deleted, and writes nothing.
     * TA3: Preserves S6/S14 (the vanished count is only meaningful once the list is loaded) and §5.4.2's load gate.
     */
    @Test
    fun `an export before the playlists have loaded is NOT_READY, not an all-vanished run`() {
        val calls = AtomicInteger()
        val vm = boundVm(dao = daoReturning(emptyList(), calls), manual = emptyList(), loaded = false)

        vm.exportPlaylists(tree, listOf("a", "b"))

        assertEquals(
            TransferState.Done(TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), vanished = 0)),
            vm.transferState.value,
        )
        assertEquals(0, calls.get())
    }

    // ---- the library not ready (D-RESCAN-GHOST-FLASH) ----

    /** A rebuild window the test moves by hand, handed to the VM exactly as production hands it the sync manager's. */
    private class Window {
        val rebuilding = MutableStateFlow(false)
        val epoch = AtomicLong(0)

        /** A window opens: the epoch advances, then the flag rises (the producer's order). */
        fun open() { epoch.incrementAndGet(); rebuilding.value = true }
    }

    private fun armWindow(vm: PlaybackViewModel, window: Window) {
        vm.startLibraryCollector(source = { emptyFlow() }, rebuilding = window.rebuilding, epoch = { window.epoch.get() })
    }

    /**
     * TA1: On a bound view model whose library was read, opens a rebuild window (flag up) and calls `exportPlaylists` for an
     *   existing playlist; then does the same on a view model whose library has not been read at all (ready false, no
     *   window). Reads `transferState`, the library-row calls and whether the IO job started (the resolver call).
     * TA2: Choosing Export during Settings' full rescan says the Engine has not yet gathered its library and playlists,
     *   "export again once the Engine has finished", and writes nothing, instead of writing a file in which every real
     *   track is marked removed.
     * TA3: The Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite
     *   doc section 10.11) and S6 (`NOT_READY` is a typed `Done`, never silence): a table under rebuild is not read to
     *   say a song is gone.
     */
    @Test
    fun `an export while the library is not ready is refused at launch as NOT_READY`() {
        val calls = AtomicInteger()
        val ctx = ProbeContext(app)
        val vm = boundVm(ctx = ctx, dao = daoReturning(emptyList(), calls), manual = listOf(playlist("a")))
        val window = Window().also { armWindow(vm, it) }
        window.open()

        vm.exportPlaylists(tree, listOf("a"))

        assertEquals(
            TransferState.Done(TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), vanished = 0)),
            vm.transferState.value,
        )
        assertEquals("the library was not read", 0, calls.get())
        assertEquals("no IO job was launched", 0, ctx.resolverCalls.get())

        val unread = boundVm(ctx = ProbeContext(app), dao = daoReturning(emptyList(), calls), manual = listOf(playlist("a")), libraryReady = false)
        unread.exportPlaylists(tree, listOf("a"))
        assertEquals(
            TransferState.Done(TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), vanished = 0)),
            unread.transferState.value,
        )
        assertEquals(0, calls.get())
    }

    /**
     * TA1: As the export case, for `importPlaylists` with two picked files: a window open at launch, and a library not read.
     * TA2: Choosing Import during a full rescan says the Engine has not yet gathered its library, "import this file
     *   again once the Engine has finished", for each file, instead of saving a playlist whose real tracks are stored
     *   as unavailable Ghosts, a loss that does not heal when the rescan ends.
     * TA3: The Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite
     *   doc section 10.11) and S6: the typed NOT_READY for every file, and the repository is never written.
     */
    @Test
    fun `an import while the library is not ready fails every file as NOT_READY at launch`() {
        val calls = AtomicInteger()
        val ctx = ProbeContext(app)
        val vm = boundVm(ctx = ctx, dao = daoReturning(emptyList(), calls))
        val window = Window().also { armWindow(vm, it) }
        window.open()
        val uris = listOf(Uri.parse("content://x/1"), Uri.parse("content://x/2"))

        vm.importPlaylists(uris)

        assertEquals(
            TransferState.Done(TransferSummary.Import(List(2) { ImportOutcome.Failed(null, ImportFailure.NOT_READY) })),
            vm.transferState.value,
        )
        assertEquals(0, calls.get())
        assertEquals("no IO job was launched", 0, ctx.resolverCalls.get())

        val unread = boundVm(ctx = ProbeContext(app), dao = daoReturning(emptyList(), calls), libraryReady = false)
        unread.importPlaylists(uris)
        assertEquals(
            TransferState.Done(TransferSummary.Import(List(2) { ImportOutcome.Failed(null, ImportFailure.NOT_READY) })),
            unread.transferState.value,
        )
        assertEquals(0, calls.get())
    }

    /**
     * TA1: Launches an export and an import while the library is ready and no window is open, parks the IO job before it
     *   reads the library, opens a window (the tap-to-read gap), releases the job, and reads the summary and the
     *   library-row calls.
     * TA2: A rescan that begins after Export or Import was tapped but before the library is read still refuses, with
     *   no file written and no playlist saved.
     * TA3: The Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite
     *   doc section 10.11): the gate is checked at the moment the rows are read, not only at launch.
     */
    @Test
    fun `a window that opens between the launch and the read refuses at the read`() {
        val calls = AtomicInteger()
        val exportCtx = ProbeContext(app).also { it.gate = CountDownLatch(1) }
        val vm = boundVm(ctx = exportCtx, dao = daoReturning(emptyList(), calls), manual = listOf(playlist("a")))
        val window = Window().also { armWindow(vm, it) }

        vm.exportPlaylists(tree, listOf("a"))
        assertTrue("the job launched past the launch gate", exportCtx.entered.await(10, TimeUnit.SECONDS))
        window.open()
        exportCtx.gate!!.countDown()
        assertEquals(
            TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), vanished = 0),
            doneSummary(vm),
        )
        assertEquals("the library was not read inside the window", 0, calls.get())

        val importCtx = ProbeContext(app).also { it.gate = CountDownLatch(1) }
        val ivm = boundVm(ctx = importCtx, dao = daoReturning(emptyList(), calls))
        val iwindow = Window().also { armWindow(ivm, it) }
        ivm.importPlaylists(listOf(Uri.parse("content://x/1")))
        assertTrue(importCtx.entered.await(10, TimeUnit.SECONDS))
        iwindow.open()
        importCtx.gate!!.countDown()
        val outcomes = (doneSummary(ivm) as TransferSummary.Import).outcomes
        assertEquals(1, outcomes.size)
        assertTrue(outcomes.single() is ImportOutcome.Failed && (outcomes.single() as ImportOutcome.Failed).reason == ImportFailure.NOT_READY)
        assertEquals(0, calls.get())
    }

    /**
     * TA1: The library-row read itself is the moment a window opens (the fake DAO calls `Window.open()` while answering,
     *   which advances the epoch AND leaves the rebuilding flag raised), for an export; reads the summary and that the
     *   rows were read once. `Window.open()` advances the epoch and leaves the flag up, so both legs of the post-read
     *   check would refuse (the epoch leg is evaluated first). This test isolates neither leg alone; the
     *   opened-and-closed-inside-one-read case is held only by the code order of `gatedLibraryRows`.
     * TA2: Rows read from a table that was wiped under the read are never used: Export refuses rather than write
     *   removed tracks from them.
     * TA3: The Regent's never-hide-the-truth axiom (project memory `feedback_never_hide_the_truth.md`; Borne Scroll rite
     *   doc section 10.11): a window opened during the read discards the read.
     */
    @Test
    fun `a window that opens during the library read discards the rows`() {
        val window = Window()
        val opening = AtomicInteger()
        val dao = Proxy.newProxyInstance(SongDao::class.java.classLoader, arrayOf(SongDao::class.java)) { _, m, _ ->
            when (m.name) {
                "loudnessAnchorScanRows" -> { opening.incrementAndGet(); window.open(); emptyList<LoudnessAnchorScanRow>() }
                "toString" -> "SongDaoProxy"
                "hashCode" -> 0
                "equals" -> false
                else -> throw UnsupportedOperationException(m.name)
            }
        } as SongDao
        val vm = boundVm(dao = dao, manual = listOf(playlist("a")))
        armWindow(vm, window)

        vm.exportPlaylists(tree, listOf("a"))
        assertEquals(
            TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), vanished = 0),
            doneSummary(vm),
        )
        assertEquals("the rows were read once and discarded", 1, opening.get())
    }

    // ---- manualPlaylistsLoaded ----

    /**
     * TA1: Reads `manualPlaylistsLoaded` on a fresh view model; then starts the playlists collector
     *   (`observeManualPlaylists`, invoked reflectively) over a real repository holding one playlist, awaits the flip,
     *   and reads the list.
     * TA2: A restored export selection is not wiped when the screen first appears: until the saved playlists have
     *   actually been read the app says "not loaded yet", and only then — with the list in place — "loaded".
     * TA3: Preserves §5.4.2 / I10 ("`manualPlaylistsLoaded` turns true on the first emission from the repository, and
     *   never before"; pruning waits for it).
     */
    @Test
    fun `manualPlaylistsLoaded is false until the repository first emits, then true with the list in place`() = runBlocking {
        val repository = PlaylistRepository(app)
        val created = repository.importPlaylist("Mix", listOf(PlaylistEntry.Resolved(1)))
        val vm = PlaybackViewModel()
        assertFalse(vm.manualPlaylistsLoaded.value)
        assertEquals(emptyList<Playlist>(), vm.manualPlaylists.value)

        PlaybackViewModel::class.java.getDeclaredMethod("observeManualPlaylists", PlaylistRepository::class.java)
            .apply { isAccessible = true }
            .invoke(vm, repository)

        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (!vm.manualPlaylistsLoaded.value && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue(vm.manualPlaylistsLoaded.value)
        assertEquals(listOf(created), vm.manualPlaylists.value)
    }

    // ---- picker unavailable / dismissal ----

    /**
     * TA1: Calls `reportPickerUnavailable(EXPORT)` from Idle, again from Done, dismisses, calls it for IMPORT; later
     *   (a second view model) calls it while a run is Working.
     * TA2: If the phone has no file picker, the listener is told which transfer could not open it — once; the notice
     *   never replaces a summary they have not read, and never interrupts a transfer that is running.
     * TA3: Preserves S16 (a typed outcome for the picker's `ActivityNotFoundException`, only from Idle), I11 and `charter.md`
     *   §VI.4.
     */
    @Test
    fun `a picker that cannot open publishes a typed summary only from idle`() {
        val vm = boundVm()
        vm.reportPickerUnavailable(TransferKind.EXPORT)
        assertEquals(TransferState.Done(TransferSummary.PickerUnavailable(TransferKind.EXPORT)), vm.transferState.value)
        vm.reportPickerUnavailable(TransferKind.IMPORT)
        assertEquals("an unread summary is not replaced", TransferState.Done(TransferSummary.PickerUnavailable(TransferKind.EXPORT)), vm.transferState.value)
        vm.dismissTransferSummary()
        vm.reportPickerUnavailable(TransferKind.IMPORT)
        assertEquals(TransferState.Done(TransferSummary.PickerUnavailable(TransferKind.IMPORT)), vm.transferState.value)

        val ctx = ProbeContext(app).also { it.gate = CountDownLatch(1) }
        val running = boundVm(ctx = ctx, manual = listOf(playlist("a")))
        running.exportPlaylists(tree, listOf("a"))
        assertTrue(ctx.entered.await(10, TimeUnit.SECONDS))
        running.reportPickerUnavailable(TransferKind.EXPORT)
        assertEquals(TransferState.Working(0, 1), running.transferState.value)
        ctx.gate!!.countDown()
        awaitState<TransferState.Done>(running)
    }

    // ---- single-flight ----

    /**
     * TA1: Parks the first export's IO job at its first call; while it is parked, calls `exportPlaylists` and
     *   `importPlaylists` again and reads state and the job-entry count; releases it; then calls `exportPlaylists` from
     *   Done (refused), dismisses, and calls it once more.
     * TA2: Tapping Export twice, or tapping Import while an export is writing — or while the last summary is still
     *   on screen — starts nothing extra: one run at a time, the count does not reset, the summary is not lost; after
     *   OK a new run starts normally.
     * TA3: Preserves I11 (a transfer starts only from Idle; at most one is ever Working) and S12 (the claim is taken
     *   synchronously on the calling thread: the state is Working the instant `exportPlaylists` returns).
     */
    @Test
    fun `a second launch is refused from working and from done`() {
        val ctx = ProbeContext(app).also { it.gate = CountDownLatch(1) }
        val vm = boundVm(ctx = ctx, manual = listOf(playlist("a")))

        vm.exportPlaylists(tree, listOf("a"))
        assertEquals("claimed synchronously, before the job even starts", TransferState.Working(0, 1), vm.transferState.value)
        assertTrue(ctx.entered.await(10, TimeUnit.SECONDS))

        vm.exportPlaylists(tree, listOf("a"))
        vm.importPlaylists(listOf(Uri.parse("content://x/1")))
        assertEquals(TransferState.Working(0, 1), vm.transferState.value)
        assertEquals("the refused launches never reached the IO job", 1, ctx.resolverCalls.get())

        ctx.gate!!.countDown()
        val first = awaitState<TransferState.Done>(vm)

        vm.exportPlaylists(tree, listOf("a"))
        vm.importPlaylists(listOf(Uri.parse("content://x/1")))
        assertEquals("refused from Done: the unread summary stays", first, vm.transferState.value)
        assertEquals(1, ctx.resolverCalls.get())

        vm.dismissTransferSummary()
        assertEquals(TransferState.Idle, vm.transferState.value)
        vm.exportPlaylists(tree, listOf("a"))
        awaitState<TransferState.Done>(vm)
        assertEquals("after the dismissal a new run ran", 2, ctx.resolverCalls.get())
    }

    // ---- never left Working ----

    /**
     * TA1: Makes the IO job throw an `IllegalStateException`, then (fresh view model) an `Error`, from inside the
     *   facade's own code on export and on import; reads `transferState` while parked and after.
     * TA2: If a transfer dies from something nobody planned for, the progress display does not hang forever and the
     *   buttons do not stay locked: the listener gets a summary saying the transfer stopped unexpectedly, with how many
     *   of the items had finished.
     * TA3: Preserves S3 (amended: `try/catch/finally` around the whole run, including `Error`) and S13 (the facade
     *   always publishes `Done` or resets to Idle, never leaves Working), `charter.md` §VI.4.
     */
    @Test
    fun `an unexpected throw or Error ends in a stopped-unexpectedly summary, never in working`() {
        for (failure in listOf<Throwable>(IllegalStateException("boom"), NotImplementedError("an Error, not an Exception"))) {
            val exportCtx = ProbeContext(app).also { it.gate = CountDownLatch(1); it.failWith = failure }
            val exporting = boundVm(ctx = exportCtx, manual = listOf(playlist("a"), playlist("b")))
            exporting.exportPlaylists(tree, listOf("a", "b"))
            assertTrue(exportCtx.entered.await(10, TimeUnit.SECONDS))
            assertEquals(TransferState.Working(0, 2), exporting.transferState.value)
            exportCtx.gate!!.countDown()
            assertEquals(
                TransferSummary.StoppedUnexpectedly(TransferKind.EXPORT, finished = 0, total = 2),
                doneSummary(exporting),
            )

            val importCtx = ProbeContext(app).also { it.gate = CountDownLatch(1); it.failWith = failure }
            val importing = boundVm(ctx = importCtx)
            importing.importPlaylists(listOf(Uri.parse("content://x/1"), Uri.parse("content://x/2"), Uri.parse("content://x/3")))
            assertTrue(importCtx.entered.await(10, TimeUnit.SECONDS))
            importCtx.gate!!.countDown()
            assertEquals(
                TransferSummary.StoppedUnexpectedly(TransferKind.IMPORT, finished = 0, total = 3),
                doneSummary(importing),
            )
            importing.dismissTransferSummary()
            assertEquals("the lock is released: Idle again", TransferState.Idle, importing.transferState.value)
        }
    }

    /**
     * TA1: Imports two files — the first unreadable, the second a stream that parks and then reads empty — and reads
     *   `transferState` while the second is parked; then lets it finish. In a second run, the second file's stream throws
     *   an `Error` mid-read after the first has finished.
     * TA2: The "Writing N of M" the listener watches moves as files finish (1 of 2 while the second is read); and if a run
     *   dies partway, the summary says how many had finished before it stopped.
     * TA3: Preserves S2 (the transfer's `onProgress` feeds `Working(done, total)`) and S3/S13 (the stopped-unexpectedly
     *   variant carries the finished count — truthfully partial, §VI.4).
     */
    @Test
    fun `progress reaches transferState and a mid-run Error reports how many had finished`() {
        val rows = listOf(anchorRow(1))
        val first = Uri.parse("content://borne.facade.test/progress/0")
        val second = Uri.parse("content://borne.facade.test/progress/1")
        val parked = CountDownLatch(1)
        val release = CountDownLatch(1)
        Shadows.shadowOf(app.contentResolver).registerInputStream(
            second,
            object : InputStream() {
                override fun read(): Int {
                    parked.countDown()
                    release.await(10, TimeUnit.SECONDS)
                    return -1
                }
            },
        )
        val vm = boundVm(dao = daoReturning(rows))
        vm.importPlaylists(listOf(first, second))

        assertTrue(parked.await(10, TimeUnit.SECONDS))
        awaitWorking(vm, done = 1, total = 2)
        release.countDown()
        assertEquals(
            TransferSummary.Import(
                listOf(
                    ImportOutcome.Failed(null, ImportFailure.UNREADABLE),
                    ImportOutcome.Failed(null, ImportFailure.NO_ENTRIES),
                ),
            ),
            doneSummary(vm),
        )

        val third = Uri.parse("content://borne.facade.test/progress/2")
        val fourth = Uri.parse("content://borne.facade.test/progress/3")
        Shadows.shadowOf(app.contentResolver).registerInputStream(
            fourth,
            object : InputStream() {
                override fun read(): Int = throw NotImplementedError("an Error mid-read")
            },
        )
        val dying = boundVm(dao = daoReturning(rows))
        dying.importPlaylists(listOf(third, fourth))
        assertEquals(
            TransferSummary.StoppedUnexpectedly(TransferKind.IMPORT, finished = 1, total = 2),
            doneSummary(dying),
        )
    }

    /**
     * TA1: Makes the IO job throw a `CancellationException` from inside the facade's own code and reads `transferState`
     *   while it is parked and after.
     * TA2: If the owner of a transfer is torn down mid-run, the working display ends cleanly (back to normal) instead
     *   of hanging with locked buttons — and no misleading "stopped unexpectedly" notice is shown for a deliberate cancel.
     * TA3: Preserves S3 (amended: "CancellationException -> reset to Idle and rethrow") and S13.
     */
    @Test
    fun `a cancellation resets to idle without a summary`() {
        val ctx = ProbeContext(app).also { it.gate = CountDownLatch(1); it.failWith = CancellationException("scope cancelled") }
        val vm = boundVm(ctx = ctx, manual = listOf(playlist("a")))
        vm.exportPlaylists(tree, listOf("a"))
        assertTrue(ctx.entered.await(10, TimeUnit.SECONDS))
        assertEquals(TransferState.Working(0, 1), vm.transferState.value)

        ctx.gate!!.countDown()
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (vm.transferState.value !is TransferState.Idle && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(TransferState.Idle, vm.transferState.value)
    }

    // ---- export ----

    /**
     * TA1: Exports with `ids = [p3, p1, ghost1, ghost2, p1]` (p1 appears twice) over a loaded list `[p1, p2, p3]`,
     *   records every `transferState` value from Idle, and reads the Done summary. The real `SafChildLister` runs
     *   against a resolver with no provider, so it answers null; asserts both results are `ExportResult.Failed` with
     *   `reason == FOLDER_LOST` (an `emptyList()` stand-in would give `WRITE_FAILED`).
     * TA2: Only the playlists the listener chose are exported, in the list's own order, a playlist chosen twice is
     *   exported once, the "N of M" counts the ones that still exist (2, not 5), the summary says two chosen
     *   playlists no longer existed, and every failed playlist names itself so the selection can keep exactly those.
     *   A folder the Engine cannot list is reported as "the folder could no longer be reached" for each playlist,
     *   never mistaken for an empty folder whose every write then fails as "not written" on every retry.
     * TA3: Preserves S8 (the input is `_manualPlaylists` filtered by the selected ids; failed outcomes carry `playlistId`),
     *   S14 (M counts present ids; the vanished count is stated), S1 (the run is the transfer layer's, on IO), and the
     *   D-LEG-4 wiring (I8: the facade hands the transfer `SafChildLister.list` over the same resolver as the write
     *   port; a null listing is `FOLDER_LOST`, never an empty folder - an unread folder is not a confirmed-empty one).
     */
    @Test
    fun `an export takes only the chosen playlists in list order and counts the vanished`() = runBlocking {
        val vm = boundVm(manual = listOf(playlist("p1"), playlist("p2"), playlist("p3")))
        // An Unconfined collector runs inside each setter call, so no intermediate state is conflated away.
        val history = CopyOnWriteArrayList<TransferState>()
        val watcher = launch(Dispatchers.Unconfined, start = CoroutineStart.UNDISPATCHED) {
            vm.transferState.collect { history.add(it) }
        }

        vm.exportPlaylists(tree, listOf("p3", "p1", "ghost1", "ghost2", "p1"))

        val summary = doneSummary(vm) as TransferSummary.Export
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (history.lastOrNull() !is TransferState.Done && System.nanoTime() < deadline) Thread.sleep(5)
        watcher.cancel()
        assertEquals(2, summary.vanished)
        val outcome = summary.outcome as ExportOutcome.Completed
        assertEquals(listOf("p1", "p3"), outcome.results.map { it.playlistId })
        assertEquals(
            "no provider answered, so the real SafChildLister listed null and every playlist failed FOLDER_LOST, by id",
            listOf(ExportFailure.FOLDER_LOST, ExportFailure.FOLDER_LOST),
            outcome.results.map { (it as ExportResult.Failed).reason },
        )
        assertEquals(
            "Working(done, total) advanced one playlist at a time, and the run ended in a summary, never in Working",
            listOf(
                TransferState.Idle,
                TransferState.Working(0, 2),
                TransferState.Working(1, 2),
                TransferState.Working(2, 2),
                TransferState.Done(summary),
            ),
            history.toList(),
        )
    }

    /**
     * TA1: Exports into a URI that is not a tree (no tree id) and reads the summary.
     * TA2: A folder the Engine cannot read is reported as exactly that — a refusal of the whole run — not as a run
     *   in which every playlist mysteriously failed.
     * TA3: Preserves §5.4.3 (a null tree id is the typed failure `FOLDER_UNREADABLE`, converted at the edge) and S17.
     */
    @Test
    fun `an unreadable folder is a typed run refusal`() {
        val vm = boundVm(manual = listOf(playlist("p1")))

        vm.exportPlaylists(Uri.parse("content://com.android.externalstorage.documents/document/primary%3AMusic"), listOf("p1"))

        assertEquals(
            TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.FOLDER_UNREADABLE), vanished = 0),
            doneSummary(vm),
        )
    }

    // ---- folder playlists in the export (Rite of the Rooted Scroll, G2, section 5.6, FG-2) ----

    private fun song(id: Long, folderPath: String) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 1_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = folderPath, dateAdded = 0L, fileName = "$id.flac",
    )

    /**
     * TA1: On a view model whose manual playlists and library are ready but whose folder playlists have not been
     *   read (rule list null, store not unreadable), calls `exportPlaylists` for a manual playlist; reads the
     *   gate and the summary; then declares the store unreadable and exports again.
     * TA2: Export waits until the Engine knows whether the listener has folder playlists, so a selection that
     *   names one is never judged against an unread list; and a folder-playlist store that cannot be read never
     *   holds the listener's own playlists hostage: their export proceeds.
     * TA3: Preserves FG-2 (`manualLoaded && (rootedLoaded || rootedUnreadable) && librarySongsReady`) and S6 (NOT_READY
     *   is a typed summary, never silence).
     */
    @Test
    fun `an export waits for the folder playlists to be read, or declared unreadable`() {
        val calls = AtomicInteger()
        val vm = boundVm(dao = daoReturning(emptyList(), calls), manual = listOf(playlist("p1")), rootedLoaded = false)
        assertFalse(vm.exportGateOpen())

        vm.exportPlaylists(tree, listOf("p1"))
        assertEquals(
            TransferState.Done(TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.NOT_READY), vanished = 0)),
            vm.transferState.value,
        )
        assertEquals(0, calls.get())
        vm.dismissTransferSummary()

        mirror<Boolean>(vm, "_rootedScrollsUnreadable").value = true
        assertTrue(vm.exportGateOpen())
        vm.exportPlaylists(tree, listOf("p1"))
        val outcome = (doneSummary(vm) as TransferSummary.Export).outcome as ExportOutcome.Completed
        assertEquals(listOf("p1"), outcome.results.map { it.playlistId })
    }

    /**
     * TA1: Seeds a library with one track in the chosen folder, gives the view model two folder rules (one with a
     *   track, one with none, the library settled) and two manual playlists, waits for the derived views, and
     *   exports `[p2, rooted-full, rooted-empty, p1]`.
     * TA2: A folder playlist that has tracks is written like any playlist, after the listener's own, under its own
     *   name; one that has none at the moment of writing is counted as no longer existing, never written as an empty
     *   file; the run counts what is written.
     * TA3: Preserves F1 and I9 (the export input is read at WRITE time: the manual playlists plus every folder
     *   playlist in Members now; one that left Members is vanished) and S14 (the vanished count is stated).
     */
    @Test
    fun `an export writes a folder playlist that has members and counts one that has none as vanished`() = runBlocking {
        val vm = boundVm(manual = listOf(playlist("p1"), playlist("p2")))
        vm.seedSongsForTest(listOf(song(7, "/Music/Rock")))
        vm.seedScanStateForTest(scanCompleted = true, isScanning = false)
        val full = RootedScroll("rooted-full", "Rock", "/Music/Rock", includeSubfolders = false)
        val empty = RootedScroll("rooted-empty", "Jazz", "/Music/Jazz", includeSubfolders = false)
        mirror<List<RootedScroll>?>(vm, "_rootedScrollRules").value = listOf(full, empty)
        withTimeout(15_000) { vm.rootedScrolls.first { it is RootedScrolls.Ready && it.views.size == 2 } }

        vm.exportPlaylists(tree, listOf("p2", "rooted-full", "rooted-empty", "p1"))

        val summary = doneSummary(vm) as TransferSummary.Export
        assertEquals(1, summary.vanished)
        val outcome = summary.outcome as ExportOutcome.Completed
        assertEquals(listOf("p1", "p2", "rooted-full"), outcome.results.map { it.playlistId })
    }

    // ---- Keep a copy as a playlist (Rite of the Rooted Scroll, G2, section 5.6, I8, FG-3) ----

    /**
     * TA1: Calls `keepRootedScroll` with an empty member list on a bound view model, and with members on a view model
     *   whose repository never bound; reads what `onResult` received.
     * TA2: Choosing "Keep a copy as a playlist" on a folder playlist with nothing in it, or before the playlists are
     *   available, reports that no copy was made, never silence and never an empty playlist.
     * TA3: Preserves I8 (a copy is only ever written through `importPlaylist`; with no repository nothing is written)
     *   and `charter.md` section VI.4 (a failure is a typed answer).
     */
    @Test
    fun `keeping an empty folder playlist or with no repository reports no copy`() {
        val results = mutableListOf<Playlist?>()
        boundVm().keepRootedScroll("Rock", emptyList(), { _, _ -> error("no prompt") }, { results += it })
        val unbound = PlaybackViewModel()
        unbound.keepRootedScroll("Rock", listOf(1L, 2L), { _, _ -> error("no prompt") }, { results += it })
        assertEquals(listOf<Playlist?>(null, null), results)
    }

    /**
     * TA1: Keeps three members as "Rock" on a view model over a real repository; then keeps the same members again
     *   under the same name; waits (bounded to 15 s, by a flow, not a poll) for both answers; reads the returned
     *   playlists and the repository's stored playlists.
     * TA2: The copy is an ordinary playlist holding exactly the folder playlist's tracks at that moment, in that
     *   order, and the name the listener sees in the confirmation is the name it finally carries (a second copy
     *   under the same name is numbered, not refused and not overwritten).
     * TA3: Preserves I8 and FG-3 (a copy as of now, not a link) and the Borne Scroll import naming (`importPlaylist`
     *   numbers a taken name); the playlist store is written by `importPlaylist` alone. ASSUMES the two concurrent
     *   keeps answer in the order they were made (each launches in the view model's scope, and DataStore runs their
     *   edits first in, first out); the `["Rock", "Rock (2)"]` order assertion rests on that, not on anything Keep
     *   itself orders.
     */
    @Test
    fun `keeping a folder playlist writes an ordinary playlist and returns the name it carries`() = runBlocking {
        val repository = PlaylistRepository(app)
        val vm = boundVm(repo = repository)
        // The answers arrive from the view model's own scope; a flow holds them and the wait below is bounded.
        val answers = MutableStateFlow<List<Playlist?>>(emptyList())

        vm.keepRootedScroll("Rock", listOf(3L, 1L, 2L), { _, _ -> error("no overlap, no prompt") }, { answers.update { list -> list + it } })
        vm.keepRootedScroll("Rock", listOf(3L, 1L, 2L), { _, _ -> error("no overlap, no prompt") }, { answers.update { list -> list + it } })

        val results = withTimeout(15_000) { answers.first { it.size >= 2 } }
        assertEquals(listOf("Rock", "Rock (2)"), results.map { it?.name })
        val first = results.first()!!
        assertEquals(listOf<PlaylistEntry>(PlaylistEntry.Resolved(3L), PlaylistEntry.Resolved(1L), PlaylistEntry.Resolved(2L)), first.entries)
        val stored = repository.playlists.first()
        assertEquals(setOf("Rock", "Rock (2)"), stored.map { it.name }.toSet())
    }

    // ---- Keep's dedupe prompt branch (I8, library.L1 (a)): a decision before any write ----

    private fun dupSong(id: Long, bitDepth: Int, fileSize: Long, dateModified: Long) = Song(
        id = id, title = "T$id", artist = "A", album = "Al", albumId = 1L, durationMs = 200_000L,
        uri = "content://stub/$id", albumArtUri = null, folderPath = "/Music/Rock", dateAdded = 0L,
        bitDepth = bitDepth, fileName = "$id.flac", dateModified = dateModified, fileSize = fileSize,
    )

    /** A DAO whose flows are empty and whose other calls answer nothing: enough for a `LibrarySyncManager` to be constructed. */
    private fun quietDao(): SongDao =
        Proxy.newProxyInstance(SongDao::class.java.classLoader, arrayOf(SongDao::class.java)) { _, m, _ ->
            when {
                m.returnType == kotlinx.coroutines.flow.Flow::class.java -> emptyFlow<Any>()
                m.name == "toString" -> "QuietSongDao"
                m.name == "hashCode" -> 0
                m.name == "equals" -> false
                else -> null
            }
        } as SongDao

    private fun musicRepositoryForCanonicals(): com.voxmachinaaudio.player.data.MusicRepository {
        val file = java.io.File.createTempFile("keep_prompt", ".preferences_pb").also { it.delete(); it.deleteOnExit() }
        val store = androidx.datastore.preferences.core.PreferenceDataStoreFactory.create(produceFile = { file })
        val sync = com.voxmachinaaudio.player.data.LibrarySyncManager(
            ctx = null,
            songDao = quietDao(),
            upgradeStateStore = com.voxmachinaaudio.player.data.preferences.LibraryUpgradeStateStore(store),
        )
        return com.voxmachinaaudio.player.data.MusicRepository(sync, logicalSongDao = null)
    }

    /** The members dispatched to Keep: ids 5 and 9 are one logical song (two rips); 9 is the better copy in every respect. */
    private val keepMembers = listOf(1L, 5L, 2L, 9L, 3L)

    /** A view model over a real repository whose logical memberships and songs make [keepMembers] hold a duplicate pair. */
    private fun keepVm(repository: PlaylistRepository): PlaybackViewModel {
        val vm = boundVm(repo = repository)
        vm.seedSongsForTest(
            listOf(
                dupSong(1, 16, 1_000, 1), dupSong(5, 16, 1_000, 1), dupSong(2, 16, 1_000, 1),
                dupSong(9, 24, 9_000, 9), dupSong(3, 16, 1_000, 1),
            ),
        )
        mirror<List<com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity>>(vm, "_logicalMemberships").value = listOf(
            com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity(songId = 5L, logicalSongId = 100L),
            com.voxmachinaaudio.player.data.db.SongLogicalMembershipEntity(songId = 9L, logicalSongId = 100L),
        )
        vm.bindMusicRepositoryForTest(musicRepositoryForCanonicals())
        return vm
    }

    private class PromptCapture {
        var payload: PlaybackViewModel.DedupePromptPayload? = null
        var decide: ((PlaybackViewModel.DedupePromptDecision) -> Unit)? = null
        var prompts = 0
        val result = kotlinx.coroutines.CompletableDeferred<Playlist?>()
    }

    private fun PlaybackViewModel.keepWithCapture(name: String, ids: List<Long>, c: PromptCapture) =
        keepRootedScroll(
            name = name,
            memberIds = ids,
            onPromptRequired = { payload, onDecision -> c.prompts++; c.payload = payload; c.decide = onDecision },
            onResult = { c.result.complete(it) },
        )

    /** A second, overlap-free keep as a BARRIER: its result arriving means every earlier write has been made. */
    private suspend fun barrier(vm: PlaybackViewModel): Playlist? {
        val done = kotlinx.coroutines.CompletableDeferred<Playlist?>()
        vm.keepRootedScroll("Barrier", listOf(40L, 41L), { _, _ -> error("no overlap, no prompt") }, { done.complete(it) })
        return withTimeout(15_000) { done.await() }
    }

    /**
     * TA1: Keeps members holding a logical duplicate pair (5 and 9) on a view model over a real repository; reads the
     *   prompt payload, how many times `onPromptRequired` fired, whether `onResult` has been called and what the
     *   repository holds, all before any decision is made.
     * TA2: When the copy of a folder playlist would hold two rips of one song, the Engine stops and asks the listener
     *   first (Skip Duplicates, Add All Anyway, or Cancel); until they answer, no playlist exists and nothing has been
     *   reported.
     * TA3: Preserves I8 and `library.L1` (a): the dedupe prompt precedes the write, and a decision is made before any
     *   write. Catches the mutation that writes unconditionally (it would write before the decision and never prompt).
     */
    @Test
    fun `keeping members that hold a logical duplicate asks first and writes nothing before the answer`() = runBlocking {
        val repository = PlaylistRepository(app)
        val vm = keepVm(repository)
        val capture = PromptCapture()

        vm.keepWithCapture("Rock", keepMembers, capture)

        assertEquals("the prompt fired once", 1, capture.prompts)
        val payload = capture.payload!!
        assertEquals(listOf(5L, 9L), payload.duplicateIds)
        assertEquals(listOf(1L, 2L, 3L), payload.uniqueIds)
        assertFalse("nothing is reported before a decision", capture.result.isCompleted)
        assertEquals("barrier arrives first", "Barrier", barrier(vm)?.name)
        assertFalse("still nothing reported for Rock", capture.result.isCompleted)
        assertEquals(listOf("Barrier"), repository.playlists.first().map { it.name })
    }

    /**
     * TA1: Keeps the duplicate-holding members, answers the prompt with Cancel, then runs an overlap-free keep as a
     *   barrier (its result arriving means any earlier write has been made); reads the first keep's result and the
     *   repository's playlists.
     * TA2: Cancelling the prompt makes no copy and says nothing: no playlist is made, no "kept" message and no "could not
     *   be saved" message, and the listener is left where they were.
     * TA3: Preserves I8 (Cancel writes nothing and reports nothing; the KDoc of `keepRootedScroll`) and the default of the
     *   dedupe prompt (Cancel). Catches the mutation that turns Cancel into a write (the barrier would find "Rock" stored).
     */
    @Test
    fun `cancelling the prompt writes nothing and yields no result`() = runBlocking {
        val repository = PlaylistRepository(app)
        val vm = keepVm(repository)
        val capture = PromptCapture()
        vm.keepWithCapture("Rock", keepMembers, capture)

        capture.decide!!(PlaybackViewModel.DedupePromptDecision.Cancel)

        assertEquals("Barrier", barrier(vm)?.name)
        assertFalse("Cancel yields no result", capture.result.isCompleted)
        assertEquals("Cancel writes no playlist", listOf("Barrier"), repository.playlists.first().map { it.name })
    }

    /**
     * TA1: Keeps the duplicate-holding members and answers Add All Anyway; reads the returned playlist and the stored one.
     * TA2: When the listener says to add everything anyway, the copy holds every member, both rips included, in the order
     *   the folder playlist showed them.
     * TA3: Preserves I8 and `library.L1` (a) (the explicit consent to add all). Catches the mutation that writes only the
     *   unique ids or drops the duplicates on this branch.
     */
    @Test
    fun `add all anyway writes every member in order`() = runBlocking {
        val repository = PlaylistRepository(app)
        val vm = keepVm(repository)
        val capture = PromptCapture()
        vm.keepWithCapture("Rock", keepMembers, capture)

        capture.decide!!(PlaybackViewModel.DedupePromptDecision.AddAllAnyway)

        val written = withTimeout(15_000) { capture.result.await() }!!
        assertEquals(keepMembers.map<Long, PlaylistEntry> { PlaylistEntry.Resolved(it) }, written.entries)
        assertEquals(listOf("Rock"), repository.playlists.first().map { it.name })
    }

    /**
     * TA1: Keeps the duplicate-holding members and answers Skip Duplicates; reads the returned playlist's entries.
     * TA2: When the listener says to skip the duplicates, the copy keeps the tracks that are unique and ONE copy of the
     *   pair (the better rip, 9), and it keeps them in the order the folder playlist showed them: the kept rip stands where
     *   it stood, not after the others.
     * TA3: Preserves I8, `library.L1` (a) and the Ordained Sequence rite (the kept set is restored to dispatch order).
     *   Catches the mutation that writes everything on this branch, drops the canonical, or appends the canonical after the
     *   unique ids (1, 2, 3, 9).
     */
    @Test
    fun `skip duplicates writes the unique ids and the canonical in dispatch order`() = runBlocking {
        val repository = PlaylistRepository(app)
        val vm = keepVm(repository)
        val capture = PromptCapture()
        vm.keepWithCapture("Rock", keepMembers, capture)

        capture.decide!!(PlaybackViewModel.DedupePromptDecision.SkipDuplicates)

        val written = withTimeout(15_000) { capture.result.await() }!!
        assertEquals(
            listOf<PlaylistEntry>(PlaylistEntry.Resolved(1L), PlaylistEntry.Resolved(2L), PlaylistEntry.Resolved(9L), PlaylistEntry.Resolved(3L)),
            written.entries,
        )
    }

    // ---- Ghost removal by position ----

    /**
     * TA1: Imports a playlist `[G(""), R(1), G(""), G("", "T")]` through a real repository, calls the view model's
     *   `removeGhostAt(id, 2, G(""))`, and awaits the persisted result.
     * TA2: Swiping the second of two identical "unknown track" rows in a playlist's detail removes that row — the
     *   screen's swipe reaches the position-addressed delete, not the older delete-the-first-match.
     * TA3: Preserves §5.5.7 / S5 (the ViewModel wrapper over the instance compare-and-remove by entry index).
     */
    @Test
    fun `the view model's removeGhostAt removes the swiped position`() = runBlocking {
        val repository = PlaylistRepository(app)
        val vm = boundVm(repo = repository)
        val id = repository.importPlaylist(
            "Mix",
            listOf(
                PlaylistEntry.Ghost("", null, null), PlaylistEntry.Resolved(1),
                PlaylistEntry.Ghost("", null, null), PlaylistEntry.Ghost("", "T", null),
            ),
        ).id

        vm.removeGhostAt(id, 2, PlaylistEntry.Ghost("", null, null))

        val expected = listOf(PlaylistEntry.Ghost("", null, null), PlaylistEntry.Resolved(1), PlaylistEntry.Ghost("", "T", null))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (repository.playlists.first().single().entries != expected && System.nanoTime() < deadline) Thread.sleep(10)
        assertEquals(expected, repository.playlists.first().single().entries)
    }

    // ---- import ----

    /**
     * TA1: Imports one picked file (a `#PLAYLIST:` name, one path that is in the library rows and one that is not) through
     *   a real `PlaylistRepository` and a `songDao` proxy; compares the Done summary with the persisted playlist.
     * TA2: Importing a file makes exactly one new playlist under the file's own name, with the track it recognised and
     *   an unavailable entry for the one it did not, and the summary hands back the id of THAT playlist — the one the
     *   Engine opens next.
     * TA3: Preserves S4 (the writer is `PlaylistRepository.importPlaylist`, captured from the facade), S7 (the source is
     *   built per picked uri over the app's resolver), S1 (IO), I6 and §3 D9 (the id is the write's own).
     */
    @Test
    fun `an import creates the playlist through the repository and reports its id`() = runBlocking {
        val repository = PlaylistRepository(app)
        val vm = boundVm(dao = daoReturning(listOf(anchorRow(1, dir = "/storage/emulated/0/Music/Rock", name = "a.flac"))), repo = repository)
        val uri = Uri.parse("content://borne.facade.test/import/0")
        val text = "#EXTM3U\n#PLAYLIST:Mix\n/storage/emulated/0/Music/Rock/a.flac\n/storage/emulated/0/Music/Gone/b.flac\n"
        Shadows.shadowOf(app.contentResolver).registerInputStream(uri, ByteArrayInputStream(text.toByteArray(Charsets.UTF_8)))

        vm.importPlaylists(listOf(uri))

        val summary = doneSummary(vm) as TransferSummary.Import
        val created = summary.outcomes.single() as ImportOutcome.Created
        val persisted = repository.playlists.first().single()
        assertEquals(persisted.id, created.playlistId)
        assertEquals("Mix", created.playlistName)
        assertEquals(1, created.counts.resolved)
        assertEquals(1, created.counts.ghosts)
        assertEquals(PlaylistEntry.Resolved(1), persisted.entries.first())
        assertTrue(persisted.entries[1] is PlaylistEntry.Ghost)
    }

    // ---- the Ghost swipe's refusal ----

    private fun awaitAtLeast(counter: AtomicInteger, n: Int) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (counter.get() < n && System.nanoTime() < deadline) Thread.sleep(10)
        assertTrue("the refusal callback never reached $n", counter.get() >= n)
    }

    /**
     * TA1: Over a real `PlaylistRepository` holding `[Ghost(null title), Resolved(1)]`, calls `removeGhostAt` with a
     *   stale index, with a Ghost that is not equal to the stored one, and with the stored Ghost at its place;
     *   counts how often the `onRefused` callback is invoked and re-reads the persisted entries each time.
     * TA2: When a swipe is refused (the playlist changed under it) the screen is told, once, so the row that already
     *   collapsed comes back instead of pretending the track was removed; when the removal succeeds the row simply
     *   goes and nothing is reported as refused.
     * TA3: Preserves §5.5.7 / S5 (compare-and-remove refuses a stale or changed entry and writes nothing) and
     *   `charter.md` §VI.4 (the listener is never shown a removal that did not happen).
     */
    @Test
    fun `a refused ghost removal reports back once and a successful one does not`() = runBlocking {
        val repository = PlaylistRepository(app)
        val stored = PlaylistEntry.Ghost("/a.flac", null, "Artist")
        val id = repository.importPlaylist("Mix", listOf(stored, PlaylistEntry.Resolved(1))).id
        val vm = boundVm(repo = repository)
        val refusals = AtomicInteger()

        vm.removeGhostAt(id, 5, stored) { refusals.incrementAndGet() }
        awaitAtLeast(refusals, 1)
        vm.removeGhostAt(id, 0, stored.copy(displayArtist = "Other")) { refusals.incrementAndGet() }
        awaitAtLeast(refusals, 2)
        assertEquals("both refusals wrote nothing", 2, repository.playlists.first().single().entries.size)

        vm.removeGhostAt(id, 0, stored) { refusals.incrementAndGet() }
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15)
        while (repository.playlists.first().single().entries.size != 1 && System.nanoTime() < deadline) Thread.sleep(10)
        Thread.sleep(300)
        assertEquals(listOf<PlaylistEntry>(PlaylistEntry.Resolved(1)), repository.playlists.first().single().entries)
        assertEquals("a removal that happened is never reported as refused", 2, refusals.get())
    }

    /**
     * TA1: Calls `removeGhostAt` on a view model whose service never bound (`playlistRepository` null) and counts the
     *   `onRefused` invocations.
     * TA2: A swipe made before the Engine is ready removes nothing, and the screen is told so — the row is restored,
     *   never left collapsed over a track that is still in the playlist.
     * TA3: Preserves §5.6 "Not ready" (an unbound collaborator is a refusal, never silence) and `charter.md` §VI.4.
     */
    @Test
    fun `a ghost removal on an unbound view model is a refusal`() {
        val vm = PlaybackViewModel()
        val refusals = AtomicInteger()

        vm.removeGhostAt("p", 0, PlaylistEntry.Ghost("/a.flac", null, null)) { refusals.incrementAndGet() }

        awaitAtLeast(refusals, 1)
        assertEquals(1, refusals.get())
    }
}
