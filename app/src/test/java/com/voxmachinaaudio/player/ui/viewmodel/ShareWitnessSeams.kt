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

import com.voxmachinaaudio.player.audio.PayloadFormat
import com.voxmachinaaudio.player.audio.SyncType
import com.voxmachinaaudio.player.audio.assay.AssayDecodeGate
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.audio.diagnostics.DecoderPath
import com.voxmachinaaudio.player.audio.diagnostics.DeviceDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.PlaybackDiagnostics
import com.voxmachinaaudio.player.audio.diagnostics.QueueSnapshot
import com.voxmachinaaudio.player.audio.diagnostics.SourceMetadata
import com.voxmachinaaudio.player.common.CodecClass
import com.voxmachinaaudio.player.common.PipelineDiagnostics
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.engine.queue.QueueDisplayEntry
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode
import com.voxmachinaaudio.player.engine.queue.TransitionPolicy
import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.share.ShareCraft
import com.voxmachinaaudio.player.share.ShareRenderRequest
import com.voxmachinaaudio.player.share.ShareWitnessCraft
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.launch
import org.robolectric.RuntimeEnvironment
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * Rite of the Shared Witness, G1 and Amendment B: the ONE adapter between the share test files in this package and the
 * production names. Test bodies call only [ShareRig], [SeamDriver], [SeamPending], [SeamCraftState], [SeamToast],
 * [seamShareEnabled] and the helpers below. Every [ShareRig] user must run under Robolectric (the rig binds an application
 * context; the Share job builds a QR bitmap).
 *
 * Amendment B ("Keep the card"): the craft is owned by the process-lived `ShareWitnessCraft` (share/), so its seams are the
 * OWNER's (`writerForTest`, `finishForTest`, `toastSinkForTest`, `hapticForTest`, `prerenderHookForTest`, `clockForTest`,
 * `databaseForTest`, `shareDecodeForTest`) and are process-wide; `resetForTest()` clears them. The view model keeps only its
 * own: `assayDecodeForTest` (the Charta's decode), `seedStaticDiagnosticsForTest`, `seedPipelineDiagnosticsForTest`,
 * `setAcquisitionEnabledForTest`, `bindAppContextForTest`, `seedSongsForTest` + `seedQueueSnapshotForTest`, and its forwards
 * `startShareWitness`, `takeShareRender`, `completeShareRender`, `shareCraft`, `shareAvailable` (the Activity's step is
 * driven directly on the forwards; `MainActivity.renderPendingShareCards` is private).
 *
 * ISOLATION (Amendment B.7). A first rig ([ShareRig] constructor) RESETS the owner and installs its seams; a second view
 * model's rig ([ShareRig.attach]) shares the first's seams and logs and never resets (a reset would end the first's craft).
 * Every share test calls [resetShareOwnerForTest] in `@Before` (after `setMain`) and, after [releaseShareLatches], in
 * `@After` (before `resetMain`); [holdingDriver] registers every release latch so a failed assertion can never leave a fake
 * parked on the process gate. The owner's DAO provider defaults to a fresh in-memory Room database per first rig (never
 * `AppDatabase.getInstance`); [ShareRig.setDaoProvider] replaces it. Since "Cut them" (Amendment B.7 amended) the reset's
 * bounded join is the whole of the isolation: a craft the reset cancels ends idle with the failure toast, into its own rig's
 * log during the join (the seams are nulled after it, and each first rig mints a fresh log), so toast assertions are taken
 * in the test body, before `@After`; a seam that parks on a latch uses [ShareRig.latch], so the join never times out.
 *
 * Test-side only: `observeAssayTrackChange` (private, normally launched from `bindService`) is started by reflection, so a
 * skip resets the Charta's slot exactly as in production.
 *
 * The Share decode (the owner's seam) and the Charta decode (each view model's seam) are separate hooks, each with its own
 * FIFO queue of [SeamDriver]s; both log to [ShareRig.hookLog]. The hooks receive no progress sink, so a fake cannot report
 * progress: progress assertions below check only that the screen's flow stays null.
 */
internal fun unwired(seam: String): Nothing =
    throw NotImplementedError("Shared Witness G1 test seam not wired: $seam (see ShareWitnessSeams.kt)")

/**
 * The failure [block] raises, or null when it completes. An unwired seam's [NotImplementedError] is RETHROWN, never
 * returned, so a test of the form "this must fail" can never pass because a seam is missing.
 */
internal inline fun failureOf(block: () -> Unit): Throwable? {
    try {
        block()
    } catch (e: NotImplementedError) {
        throw e
    } catch (t: Throwable) {
        return t
    }
    return null
}

/**
 * The craft state as the tests name it. RENDERING added by Amendment B (declared, lock proof "ShareWitnessSeams.kt:104"): the
 * take moves Pending -> Rendering(request), and the owner keeps the request through the capture, the finish and the write.
 */
internal enum class SeamCraftState { IDLE, CRAFTING, PENDING, RENDERING }

internal enum class SeamToast { CRAFTING, SAVED, FAILED }

/** What the Activity claims: the tapped song and the Assay figures the card will carry (null: a card without Source Details). */
internal data class SeamPending(val songId: Long, val assay: AssayResult?)

/**
 * A fake of the Assay decode. [run] is handed the gate the production seam hands the decode (Amendment B: the process gate,
 * `AssayDecodeGate.shared`, for the Charta and the Share alike) and acquires it as the real driver does. [onCancel] is kept for symmetry; the production seam does not surface a
 * cancel to a fake.
 */
internal class SeamDriver(
    val run: (gate: AssayDecodeGate) -> AssayResult?,
    val onCancel: () -> Unit = {},
)

private val seamSource = SourceMetadata(
    codec = "FLAC", codecClass = CodecClass.LOSSLESS, sampleRateHz = 44_100, bitDepth = 16, channelCount = 2,
    durationMs = 300_000L, decoderPath = DecoderPath.SOFTWARE_FLAC, bitrateKbps = null,
)

private val seamDevice = DeviceDiagnostics(
    vendorId = 0x152A, productId = 0x8750, deviceName = "Test DAC", audioSpecVersion = 0x0200, altSettingCount = 1,
    chosenAltSetting = 1, endpointAddress = 0x01, feedbackEndpointAddress = 0x81, syncType = SyncType.ASYNCHRONOUS,
    clockRangeQuerySucceeded = true, setCurSucceeded = true, discoveredSampleRates = setOf(44_100), scanLog = emptyList(),
)

private fun seamDiag(heretical: Boolean, session: Boolean): PipelineDiagnostics =
    if (heretical) {
        HereticalDiagnostics(
            HereticalDiagnosticsSnapshot(
                codec = null, sampleRateHz = 48_000, bitsPerSample = 24, isCodecWitnessed = false,
                deviceProductName = "Test", profile = null, sessionStartTs = if (session) 1L else 0L,
            ),
        )
    } else {
        PlaybackDiagnostics()
    }

/** Pure Share enable predicate: the production `shareCardWhole` over the named inputs. */
internal fun seamShareEnabled(heretical: Boolean, hasSource: Boolean, hasDevice: Boolean, hereticalHasSession: Boolean): Boolean =
    shareCardWhole(
        source = if (hasSource) seamSource else null,
        device = if (hasDevice) seamDevice else null,
        diag = seamDiag(heretical, hereticalHasSession),
    )

/** Amendment B.7: the owner's test reset (cancels and joins its children, bounded; Idle; every owner seam nulled). */
internal fun resetShareOwnerForTest() = ShareWitnessCraft.resetForTest()

/** Every release latch [holdingDriver] has handed out, process-wide; [releaseShareLatches] opens them all. */
private val shareLatches = ConcurrentLinkedQueue<CountDownLatch>()

/** Opens every release latch a fake decode may still park on (call in `@After`, BEFORE [resetShareOwnerForTest]). */
internal fun releaseShareLatches() {
    while (true) shareLatches.poll()?.countDown() ?: break
}

/** Every view model a [ShareRig] has wired, process-wide; [quiesceShareRigs] ends their scopes. */
private val shareRigViewModels = ConcurrentLinkedQueue<PlaybackViewModel>()

/**
 * Ends every registered rig view model's `viewModelScope` and joins it (bounded), so no coroutine of a finished test is left
 * to dispatch through `Dispatchers.Main`. Those scopes are never cleared, and each resolves its dispatcher through the test
 * main dispatcher on every resumption (a `delay`, a state-flow collector woken from another thread), which reads the
 * dispatcher's value; a read in flight when `Dispatchers.resetMain()` writes it fails the test with "Dispatchers.Main is used
 * concurrently with setting it". Call in `@After`, after [resetShareOwnerForTest] and BEFORE `resetMain()`.
 */
internal fun quiesceShareRigs() {
    val jobs = generateSequence { shareRigViewModels.poll() }
        .mapNotNull { it.viewModelScope.coroutineContext[kotlinx.coroutines.Job] }
        .toList()
    jobs.forEach { it.cancel() }
    kotlinx.coroutines.runBlocking { kotlinx.coroutines.withTimeoutOrNull(2_000L) { jobs.forEach { it.join() } } }
}

/** The owner-side logs and queues one craft's rigs share (a first rig makes it; an attached rig reuses it). */
internal class ShareOwnerLog {
    val shareQueue = ConcurrentLinkedQueue<SeamDriver>()
    val toastLog = CopyOnWriteArrayList<SeamToast>()
    val hookLog = CopyOnWriteArrayList<String>()
    val events = CopyOnWriteArrayList<String>()
    val finished = CopyOnWriteArrayList<android.graphics.Bitmap>()
    val takenRequests = CopyOnWriteArrayList<ShareRenderRequest>()
    val daoProviderCalls = AtomicInteger(0)
    @Volatile var clockMs: Long? = null
}

internal class ShareRig private constructor(val vm: PlaybackViewModel, attachTo: ShareRig?) {

    constructor(vm: PlaybackViewModel = PlaybackViewModel()) : this(vm, null)

    companion object {
        /** A rig for a SECOND view model during [first]'s craft: wires [vm]'s own seams only; never resets the owner. */
        fun attach(vm: PlaybackViewModel, first: ShareRig): ShareRig = ShareRig(vm, first)
    }

    private val songs = LinkedHashMap<Long, Song>()
    private val chartaQueue = ConcurrentLinkedQueue<SeamDriver>()
    private val log: ShareOwnerLog = attachTo?.log ?: ShareOwnerLog()
    private val shareQueue get() = log.shareQueue
    private val toastLog get() = log.toastLog
    val hookLog: CopyOnWriteArrayList<String> get() = log.hookLog

    /** Toasts and haptic pulses in the order they happened: "CRAFTING", "SAVED", "FAILED", "HAPTIC" (Amendment A). */
    val events: CopyOnWriteArrayList<String> get() = log.events

    /** G2: every card bitmap the owner handed to the finish seam, in order. */
    val finished: CopyOnWriteArrayList<android.graphics.Bitmap> get() = log.finished

    /** Every request a driven Activity step took, in order (Amendment B: a re-pend hands out the same request). */
    val takenRequests: CopyOnWriteArrayList<ShareRenderRequest> get() = log.takenRequests

    /** How many times the owner asked its DAO provider for the database. */
    val daoProviderCalls: Int get() = log.daoProviderCalls.get()

    init {
        shareRigViewModels += vm
        if (attachTo == null) {
            resetShareOwnerForTest()
            val memoryDb by lazy {
                androidx.room.Room.inMemoryDatabaseBuilder(
                    RuntimeEnvironment.getApplication(), com.voxmachinaaudio.player.data.db.AppDatabase::class.java,
                ).fallbackToDestructiveMigration().allowMainThreadQueries().build()
            }
            ShareWitnessCraft.databaseForTest = { log.daoProviderCalls.incrementAndGet(); memoryDb }
            ShareWitnessCraft.clockForTest = { log.clockMs ?: System.currentTimeMillis() }
            setFinish { SEAM_FINISH_BYTES.copyOf() }
            ShareWitnessCraft.hapticForTest = { log.events += "HAPTIC" }
            ShareWitnessCraft.toastSinkForTest = { text ->
                val t = when (text) {
                    ShareWitnessCraft.TOAST_CRAFTING -> SeamToast.CRAFTING
                    ShareWitnessCraft.TOAST_SAVED -> SeamToast.SAVED
                    ShareWitnessCraft.TOAST_FAILED -> SeamToast.FAILED
                    else -> throw AssertionError("unknown share toast: $text")
                }
                log.toastLog += t
                log.events += t.name
            }
            ShareWitnessCraft.shareDecodeForTest = { _, gate ->
                val driver = log.shareQueue.poll()
                log.hookLog += "${Thread.currentThread().name} charta=false driver=${driver != null}"
                if (driver == null) throw IllegalStateException("no fake Share decode queued for ${Thread.currentThread().name}")
                val decode: () -> AssayResult? = { driver.run(gate) }
                decode
            }
        }
        vm.bindAppContextForTest(RuntimeEnvironment.getApplication())
        vm.assayDecodeForTest = { _, gate ->
            val driver = chartaQueue.poll()
            log.hookLog += "${Thread.currentThread().name} charta=true driver=${driver != null}"
            if (driver == null) throw IllegalStateException("no fake Charta decode queued for ${Thread.currentThread().name}")
            val decode: () -> AssayResult? = { driver.run(gate) }
            decode
        }
        // The Charta's track-change collector is launched by bindService in production; start it the same way here.
        PlaybackViewModel::class.java.getDeclaredMethod("observeAssayTrackChange").apply { isAccessible = true }.invoke(vm)
    }

    /** A release latch registered for [releaseShareLatches] (so `@After` frees any fake still parked on it). */
    fun latch(): CountDownLatch = CountDownLatch(1).also { shareLatches += it }

    /** Opens every registered latch (the process-wide registry; see [releaseShareLatches]). */
    fun releaseLatches() = releaseShareLatches()

    /** Seats [song] as the playing track (currentSong), keeping every earlier song in the library list. */
    fun seat(song: Song) = seatWithQueueNames(song, song.title, song.artist, song.album)

    /** As [seat], with the QUEUE track's display fields set apart from the library song's (to prove which one a snapshot reads). */
    fun seatWithQueueNames(song: Song, queueTitle: String, queueArtist: String, queueAlbum: String = "stale queue album") {
        songs[song.id] = song
        vm.seedSongsForTest(songs.values.toList())
        val r = OneFilePlaybackRequest(id = song.id, uriString = song.uri, displayName = queueTitle, artist = queueArtist, album = queueAlbum)
        vm.seedQueueSnapshotForTest(
            QueueSnapshot(
                currentIndex = 0, queueSize = 1, currentTrack = r, nextTrack = null, previousTrack = null,
                repeatMode = RepeatMode.OFF, shuffleMode = ShuffleMode.OFF,
                transitionPolicy = TransitionPolicy.PREWARMED_HARD_CUT, prewarmState = "IDLE",
                transitionFeasibility = null, lastCommitPath = null, currentGeneration = 0L,
                displayOrder = listOf(QueueDisplayEntry(0, 0, song.id, r)), currentDisplayIndex = 0,
            ),
        )
    }

    fun setAcquisition(enabled: Boolean) = vm.setAcquisitionEnabledForTest(enabled)

    fun setScreenCardState(heretical: Boolean, usbSourcePresent: Boolean, devicePresent: Boolean, hereticalHasSession: Boolean) {
        vm.seedStaticDiagnosticsForTest(
            PlaybackViewModel.StaticDiagnostics(
                source = if (usbSourcePresent) seamSource else null,
                device = if (devicePresent) seamDevice else null,
            ),
        )
        vm.seedPipelineDiagnosticsForTest(seamDiag(heretical, hereticalHasSession))
    }

    /** Amendment B.3: the owner's DAO provider reads [db] (counted in [daoProviderCalls]). */
    fun setDaoProvider(db: com.voxmachinaaudio.player.data.db.AppDatabase) {
        ShareWitnessCraft.databaseForTest = { log.daoProviderCalls.incrementAndGet(); db }
    }

    /** Amendment B.5: the owner's clock (the stamp) reads [ms] from now on. */
    fun setClock(ms: Long) {
        log.clockMs = ms
    }

    /** The owner's haptic seam replaced by [haptic] (Amendment A: the vibration is caged). */
    fun setHaptic(haptic: () -> Unit) {
        ShareWitnessCraft.hapticForTest = haptic
    }

    /**
     * The Share tap: calls `startShareWitness()` directly (there is no `canShareNow`) and reports its OUTCOME: true when the
     * craft started (the "crafting" toast fired, which happens only after the live re-check and the Idle -> Crafting swap),
     * false when the tap was refused. [driver] is queued as the Share decode and left unused when the tap is refused.
     */
    fun tapShare(driver: SeamDriver): Boolean {
        shareQueue.add(driver)
        val before = toastLog.count { it == SeamToast.CRAFTING }
        vm.startShareWitness()
        val started = toastLog.count { it == SeamToast.CRAFTING } > before
        if (!started) shareQueue.remove(driver)
        return started
    }

    fun tapShareWithPrerenderFailure(failure: Throwable = IllegalStateException("simulated prerender failure")): Boolean {
        ShareWitnessCraft.prerenderHookForTest = { throw failure }
        try {
            val before = toastLog.count { it == SeamToast.CRAFTING }
            vm.startShareWitness()
            return toastLog.count { it == SeamToast.CRAFTING } > before
        } finally {
            ShareWitnessCraft.prerenderHookForTest = null
        }
    }

    fun skipTo(song: Song) = seat(song)

    /** The Charta's own summon on the playing track, with [driver] as its decode. */
    fun openCharta(driver: SeamDriver) {
        chartaQueue.add(driver)
        vm.triggerAssay()
    }

    fun craftState(): SeamCraftState = when (vm.shareCraft.value) {
        ShareCraft.Idle -> SeamCraftState.IDLE
        ShareCraft.Crafting -> SeamCraftState.CRAFTING
        is ShareCraft.Pending -> SeamCraftState.PENDING
        is ShareCraft.Rendering -> SeamCraftState.RENDERING
    }

    fun peekPending(): SeamPending? =
        peekPendingRequest()?.let { SeamPending(it.snapshot.song?.id ?: -1L, it.assay) }

    /** The pending request itself (Amendment B: compared by identity across a re-pend), or null. */
    fun peekPendingRequest(): ShareRenderRequest? = (vm.shareCraft.value as? ShareCraft.Pending)?.request

    /** The frozen snapshot of the pending card (title, artist, album, song). */
    fun pendingSnapshot() = peekPendingRequest()?.snapshot

    fun toasts(): List<SeamToast> = toastLog.toList()

    /** How many times the vibration seam fired (it replaces the Vibrator; Amendment A). */
    fun haptics(): Int = events.count { it == "HAPTIC" }

    /** The composed enable flag (`shareAvailable`), a lagging StateFlow: the value now. */
    fun available(): Boolean = vm.shareAvailable.value

    /** Waits (bounded) for the composed flag to equal [expected]; true when it does. Use for greyed and un-greyed alike. */
    fun awaitAvailable(expected: Boolean, timeoutMs: Long = 3_000): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (vm.shareAvailable.value != expected) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(5)
        }
        return true
    }

    // ---- the hand-off (Idle / Crafting / Pending / Rendering) ----

    /** The owner's Gallery write, replaced: [write] returns false for a null MediaStore insert (that throws, a failed write) and may throw. */
    fun setWriter(write: (ByteArray) -> Boolean) {
        ShareWitnessCraft.writerForTest = { bytes -> if (!write(bytes)) throw java.io.IOException("null MediaStore insert") }
    }

    /**
     * The owner's Gallery write replaced by a SUSPENDING [write] (as the production `MediaStore` write on IO is): a cancelled
     * craft's scope throws at its dispatch, so a write that lands in a cancelled scope records nothing.
     */
    fun setSuspendingWriter(write: suspend (ByteArray) -> Unit) {
        ShareWitnessCraft.writerForTest = write
    }

    /**
     * G2: the owner's finish (backdrop, composite, encode: `ShareWitnessRenderer.finishPng`), replaced by [finish], which returns
     * the PNG bytes the owner then writes. The rig installs one returning [SEAM_FINISH_BYTES] at construction; every card handed
     * in is recorded in [finished].
     */
    fun setFinish(finish: (android.graphics.Bitmap) -> ByteArray) {
        ShareWitnessCraft.finishForTest = { card -> log.finished += card; finish(card) }
    }

    /** G2: the finish seam removed, so the production `finishPng` (and its default backdrop) runs. */
    fun clearFinish() {
        ShareWitnessCraft.finishForTest = null
    }

    private fun awaitIdle() {
        val deadline = System.nanoTime() + 5_000_000_000L
        while (vm.shareCraft.value !is ShareCraft.Idle && System.nanoTime() < deadline) Thread.sleep(5)
    }

    /**
     * One resumed Activity's turn, driven directly on the VM's take and complete (MainActivity's own loop is private): take
     * Pending with the one CAS (nothing pending: do nothing), capture with [render] (G2: the card's bitmap, `captureCard`), hand
     * the bitmap, or any Throwable, back with the snapshot's cover; then wait (bounded) for the owner's finish and write to
     * return the craft to Idle.
     */
    fun activityStep(render: (SeamPending) -> android.graphics.Bitmap) {
        val request = vm.takeShareRender() ?: return
        takenRequests += request
        val card = try {
            Result.success(render(SeamPending(request.snapshot.song?.id ?: -1L, request.assay)))
        } catch (t: Throwable) {
            Result.failure(t)
        }
        vm.completeShareRender(card, request.snapshot.cover)
        awaitIdle()
    }

    /**
     * G2: the resumed Activity's collect, as `MainActivity.renderPendingShareCards` runs it (private there, so mirrored here), launched
     * in [scope]: on Pending, take with the one CAS, [capture] the card (suspending, cancellable, as `captureCard`), and hand it back
     * with the snapshot's cover; a capture's throwable (its cancellation included) is handed back as the failure, and a
     * cancellation is rethrown. [afterComplete] runs once each `completeShareRender` call has RETURNED.
     */
    fun activityCollect(
        scope: kotlinx.coroutines.CoroutineScope,
        afterComplete: () -> Unit = {},
        capture: suspend (SeamPending) -> android.graphics.Bitmap,
    ): kotlinx.coroutines.Job = scope.launch {
        vm.shareCraft.collect { craft ->
            if (craft is ShareCraft.Pending) {
                val request = vm.takeShareRender() ?: return@collect
                takenRequests += request
                val card = try {
                    capture(SeamPending(request.snapshot.song?.id ?: -1L, request.assay))
                } catch (t: Throwable) {
                    vm.completeShareRender(Result.failure(t), null)   // as MainActivity: a failed capture carries no cover
                    afterComplete()
                    if (t is kotlinx.coroutines.CancellationException) throw t
                    return@collect
                }
                vm.completeShareRender(Result.success(card), request.snapshot.cover)
                afterComplete()
            }
        }
    }

    /** Waits (bounded) for the craft to return to Idle; true when it did. */
    fun awaitCraftIdle(timeoutMs: Long = 5_000): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000
        while (vm.shareCraft.value !is ShareCraft.Idle) {
            if (System.nanoTime() > deadline) return false
            Thread.sleep(5)
        }
        return true
    }

    /**
     * An Activity that takes Pending and is destroyed (its capture coroutine cancelled) mid-capture: MainActivity hands the
     * CancellationException back as the failure and rethrows. Amendment B.4: the owner re-pends the same request (the state
     * returns to PENDING at once, synchronously in `completeShareRender`). [started] is opened once the take has been made.
     * Returns the request taken (null when nothing was pending).
     */
    fun activityDestroyedMidRender(started: CountDownLatch = CountDownLatch(1)): ShareRenderRequest? {
        val request = vm.takeShareRender() ?: return null
        takenRequests += request
        started.countDown()
        // As MainActivity: a failed capture carries no cover.
        vm.completeShareRender(Result.failure(java.util.concurrent.CancellationException("the Activity was destroyed")), null)
        return request
    }

    /** Amendment B.4: a Home press or pause during the capture (the same hand-back as [activityDestroyedMidRender]). */
    fun activityCancelledMidCapture(): ShareRenderRequest? = activityDestroyedMidRender()

    // ---- the screen's own Assay flows, public ----
    val screenResult: AssayResult? get() = vm.assayResult.value
    val screenProgress: Float? get() = vm.assayProgress.value
}

/** View models each held by their own store, so a clear is a real clear (`ViewModelStore.clear`: `onCleared`, scope cancelled). */
internal class VmStores {
    private val stores = CopyOnWriteArrayList<androidx.lifecycle.ViewModelStore>()

    fun stored(): Pair<PlaybackViewModel, androidx.lifecycle.ViewModelStore> {
        val store = androidx.lifecycle.ViewModelStore().also { stores += it }
        val vm = androidx.lifecycle.ViewModelProvider(store, object : androidx.lifecycle.ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : androidx.lifecycle.ViewModel> create(modelClass: Class<T>): T = PlaybackViewModel() as T
        })[PlaybackViewModel::class.java]
        return vm to store
    }

    /** A stored view model (cleared in [clearAll]). */
    fun vm(): PlaybackViewModel = stored().first

    fun clearAll() {
        stores.forEach { it.clear() }
        stores.clear()
    }
}

// ---- shared fixtures and helpers ----

internal fun seamSong(id: Long, title: String = "Song $id") = Song(
    id = id, title = title, artist = "Artist", album = "Album", albumId = 10L, durationMs = 200_000L,
    uri = "content://media/$id", albumArtUri = null, folderPath = "/music", dateAdded = 0L,
)

/** Hand-built literals; never derived from the code under test. A and B differ in every field the tests read. */
internal val RESULT_A = AssayResult(sealed = true, effectiveBitDepthStrict = 16, integratedLoudnessLufs = -14.0, truePeakDbtp = -1.0)
internal val RESULT_B = AssayResult(sealed = true, effectiveBitDepthStrict = 24, integratedLoudnessLufs = -9.0, truePeakDbtp = -0.5)

/** Concurrency witness shared by every fake decode in one test. */
internal class DecodeLedger {
    val calls = AtomicInteger(0)
    val running = AtomicInteger(0)
    val maxRunning = AtomicInteger(0)
}

/**
 * A fake decode that behaves as the real driver does around the gate: it takes the handed gate's permit, announces
 * [entered], parks on [release] (bounded), and returns [result]. When [throwAfterRelease] is set it throws instead.
 */
internal fun holdingDriver(
    ledger: DecodeLedger,
    entered: CountDownLatch,
    release: CountDownLatch,
    result: AssayResult?,
    throwAfterRelease: Boolean = false,
): SeamDriver = registeredRelease(release).let { SeamDriver(
    run = { gate ->
        val permit = gate.acquire()
        try {
            ledger.calls.incrementAndGet()
            val now = ledger.running.incrementAndGet()
            ledger.maxRunning.accumulateAndGet(now) { a, b -> maxOf(a, b) }
            entered.countDown()
            release.await(5, TimeUnit.SECONDS)
            if (throwAfterRelease) throw IllegalStateException("simulated decode throw")
            result
        } finally {
            ledger.running.decrementAndGet()
            permit.release()
        }
    },
) }

/** Registers [release] for [releaseShareLatches] and returns it. */
private fun registeredRelease(release: CountDownLatch): CountDownLatch = release.also { shareLatches += it }

/** G2: the bytes the rig's default finish seam returns (and the owner therefore writes). */
internal val SEAM_FINISH_BYTES = byteArrayOf(1, 1, 1)

/** G2: a small test card bitmap, what the Activity's capture hands the VM (the craft tests run no backdrop). */
internal fun seamCard(): android.graphics.Bitmap =
    android.graphics.Bitmap.createBitmap(8, 8, android.graphics.Bitmap.Config.ARGB_8888)

/** A latch that is already open. */
internal fun openLatch() = CountDownLatch(1).also { it.countDown() }

/** Polls [cond] up to [timeoutMs]; the tests' only wait (every wait is bounded). */
internal fun awaitTrue(timeoutMs: Long = 5_000, what: String, cond: () -> Boolean) {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000
    while (!cond()) {
        if (System.nanoTime() > deadline) throw AssertionError("timed out waiting for: $what")
        Thread.sleep(5)
    }
}
