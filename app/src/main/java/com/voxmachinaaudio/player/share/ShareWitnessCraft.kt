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

package com.voxmachinaaudio.player.share

import android.content.Context
import android.graphics.Bitmap
import android.util.Log
import androidx.annotation.VisibleForTesting
import com.voxmachinaaudio.player.audio.assay.AssayDecodeDriver
import com.voxmachinaaudio.player.audio.assay.AssayDecodeGate
import com.voxmachinaaudio.player.audio.assay.AssayResult
import com.voxmachinaaudio.player.audio.assay.runAssayDecodeCore
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.loudness.scan.LoudnessDecodeBroker
import com.voxmachinaaudio.player.data.loudness.scan.harvestAssayForSong
import com.voxmachinaaudio.player.ui.viewmodel.assayEligibleForCharta
import com.voxmachinaaudio.player.ui.viewmodel.readChartaProvenance
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * The one process-lived owner of the share craft.
 *
 * It lives here, process-scoped rather than Activity-scoped, so an Activity that finishes while playback continues (a
 * Recents swipe, a root Back on API 29-30) cannot clear it and lose the card silently; it lives as long as the
 * process (the house `object` idiom, as `EnrichmentAcquisitionController`; the never-cancelled scope as the DSP store's
 * save scope): the [ShareCraft] state, the pending slot and its compare-and-set take, the hand-back and the finish, the
 * write, the toasts and the haptic. The view model is a facade: at the tap it reads every input as a value and calls
 * [start]; the job it starts here holds no reference to any view model, so a cleared view model cannot end it,
 * and the card is drawn the next time an Activity is resumed.
 *
 * Flow: [start] (idle -> crafting; the "crafting" toast) crafts the snapshot's Charta tags, cover, barcode and Source
 * Details (the tapped song's Assay, reused from the Charta's slot when the tap found it there, otherwise decoded here
 * through [AssayDecodeGate.shared]), then posts [ShareCraft.Pending]. The resumed Activity [take]s it (pending ->
 * rendering), captures the card and hands it back through [complete]: the card is finished on `Dispatchers.Default`
 * ([ShareWitnessRenderer.finishPng]), written through `MediaStore` on IO, and the craft returns to idle with the "saved"
 * toast and one click, or the failure toast. A capture the Activity stops (its cancellation) is re-pended, the same
 * request by identity, for the next resumed Activity. Only process death ends a craft with nothing.
 *
 * **Cancellation in a never-cancelled scope.** Nothing in production cancels this scope's children, so the craft and
 * the finish tell no cancellation apart: any throwable they catch, a [CancellationException] included, ends the craft
 * idle with the failure toast, once. Only [resetForTest] cancels them: a job cancelled at a suspension it has not yet
 * passed ends the same way; a job already past its last suspension posts its pending render, or saves, as usual.
 *
 * **The scope.** One [SupervisorJob], never cancelled; each launch runs on `Dispatchers.Main.immediate`, resolved at the
 * launch rather than captured once, so the object touches no dispatcher when it is loaded (the same shape and order as a
 * `viewModelScope` launch). The finish still moves to `Dispatchers.Default` and the write to IO.
 */
internal object ShareWitnessCraft {

    private const val TAG = "ShareWitness"

    /** The three share toasts. */
    const val TOAST_CRAFTING = "Crafting the card…"
    const val TOAST_SAVED = "Card saved to the Gallery"
    const val TOAST_FAILED = "The card could not be saved"

    /** The bound on [resetForTest]'s join of the cancelled children. */
    private const val RESET_JOIN_TIMEOUT_MS = 2_000L

    /** The craft's never-cancelled parent; only [resetForTest] cancels its children. */
    private val job = SupervisorJob()

    /** The owner's scope: [job] on `Dispatchers.Main.immediate`, resolved at each launch (see the class KDoc). */
    private val scope: CoroutineScope
        get() = CoroutineScope(job + Dispatchers.Main.immediate)

    private val _state = MutableStateFlow<ShareCraft>(ShareCraft.Idle)

    /** The craft state; Share is greyed in place, in every view model, while it is anything but idle. */
    val state: StateFlow<ShareCraft> = _state.asStateFlow()

    /** The application context, bound at the tap; the toasts, the haptic and the write read it. */
    @Volatile
    private var appContext: Context? = null

    // ---- Test seams; production never sets them, and [resetForTest] nulls every one ----

    /** When set, replaces the Gallery write of [complete] (it receives the finished PNG's bytes); a throw is a failed write (a null MediaStore insert throws). */
    @Volatile
    @VisibleForTesting
    internal var writerForTest: (suspend (ByteArray) -> Unit)? = null

    /**
     * When set, replaces [ShareWitnessRenderer.finishPng] in [complete] (no backdrop is painted): it receives the captured
     * card and returns the bytes the write receives; a throw is a failed craft. The card is still recycled by [complete]
     * after it returns or throws.
     */
    @Volatile
    @VisibleForTesting
    internal var finishForTest: ((Bitmap) -> ByteArray)? = null

    /** Runs first in the craft's try (before the prerender); a throw there is a craft failure before the render. */
    @Volatile
    @VisibleForTesting
    internal var prerenderHookForTest: (() -> Unit)? = null

    /** When set, receives every share toast text INSTEAD of a toast. */
    @Volatile
    @VisibleForTesting
    internal var toastSinkForTest: ((String) -> Unit)? = null

    /** When set, is called INSTEAD of the vibrator by the saved toast's vibration. */
    @Volatile
    @VisibleForTesting
    internal var hapticForTest: (() -> Unit)? = null

    /** When set, is the clock [start] reads for the stamp at its entry, the tap. */
    @Volatile
    @VisibleForTesting
    internal var clockForTest: (() -> Long)? = null

    /**
     * When set, provides the database the craft reads its DAOs from (the provenance, and the harvest's song and loudness
     * rows) INSTEAD of `AppDatabase.getInstance(appContext)`.
     */
    @Volatile
    @VisibleForTesting
    internal var databaseForTest: (() -> AppDatabase)? = null

    /**
     * Replaces the Share decode at the very place `driver.run()` is called. It is handed the song and the process gate,
     * [AssayDecodeGate.shared], so a fake can acquire the same single permit the Charta's decode does.
     */
    @Volatile
    @VisibleForTesting
    internal var shareDecodeForTest: ((song: Song, gate: AssayDecodeGate) -> (() -> AssayResult?))? = null

    /** The stamp's clock: the test seam, else the wall clock; read once, at [start]'s entry. */
    private fun stamp(): Long = clockForTest?.invoke() ?: System.currentTimeMillis()

    /**
     * The tap, every input a value read at the tap: [base] is the frozen snapshot of the screen's card (its provenance,
     * cover and barcode are filled in here), [artUri] the cover to load, [reusedAssay] the sealed Assay of the tapped song
     * when the Charta's slot held it at the tap (null otherwise), and [acquisitionEnabled] the loudness consent. The
     * stamp is read here, at entry: the tap's instant. Starts the craft only from idle (one compare-and-set, so
     * no second craft overlaps), binds [appContext], shows the "crafting" toast and crafts in the background; when all is
     * in hand it posts the pending render for the Activity. Any throwable, a cancellation included, ends the craft here,
     * idle, with the failure toast.
     */
    fun start(
        appContext: Context,
        base: ShareWitnessSnapshot,
        artUri: String?,
        reusedAssay: AssayResult?,
        acquisitionEnabled: Boolean,
    ) {
        val struckAtMillis = stamp()
        if (!_state.compareAndSet(ShareCraft.Idle, ShareCraft.Crafting)) return
        val ctx = appContext.applicationContext
        this.appContext = ctx
        toast(TOAST_CRAFTING)
        scope.launch {
            try {
                prerenderHookForTest?.invoke()
                val song = base.song
                val provenance = song?.let { readChartaProvenance(database(ctx).songDao(), it.id) }
                val barcodeDispatch = ShareWitnessPrerender.barcode(
                    provenance?.takeIf { it.id == song?.id }?.albumBarcode,
                )
                val cover = ShareWitnessPrerender.cover(ctx, artUri)
                val assay = song?.let { shareAssay(ctx, it, reusedAssay, acquisitionEnabled) }
                val snapshot = base.copy(
                    provenance = provenance,
                    cover = cover,
                    barcodeBitmap = barcodeDispatch?.first,
                    barcodeDigits = barcodeDispatch?.second,
                )
                _state.value = ShareCraft.Pending(ShareRenderRequest(snapshot, assay, struckAtMillis))
            } catch (t: Throwable) {
                // Throwable, not Exception: an OutOfMemoryError in the prerender, or a cancellation, ends the craft with
                // the failure toast like any other failure.
                Log.w(TAG, "the craft failed before the render", t)
                _state.value = ShareCraft.Idle
                toast(TOAST_FAILED)
            }
        }
    }

    /**
     * The Source Details of the tapped [song]: its sealed Assay, or null (a network track, a failed or throwing
     * measurement), in which case the card has no section IV. The Charta's result is reused when the tap found the
     * Charta's slot holding this very song ([reused]); otherwise the result-returning core ([runAssayDecodeCore]) runs on
     * [Dispatchers.IO] (it blocks) through the process gate, [AssayDecodeGate.shared], with the production driver and its
     * throttle. It never touches the Charta's slot or the screen's flows. The broker attempt is opened on the IO thread
     * directly before the core, with nothing that can throw between them, so the core's `finally` ends every attempt
     * opened. A [CancellationException] (production never cancels this scope) is rethrown to [start]'s catch, which ends
     * the craft with the failure toast; any other exception yields no Source Details.
     */
    private suspend fun shareAssay(
        ctx: Context,
        song: Song,
        reused: AssayResult?,
        acquisitionIsEnabled: Boolean,
    ): AssayResult? {
        if (!assayEligibleForCharta(song.id)) return null
        if (reused != null) return reused
        val gate = AssayDecodeGate.shared
        val driver = AssayDecodeDriver(context = ctx, song = song, gate = gate)
        val result = try {
            withContext(Dispatchers.IO) {
                // The driver lowers the calling thread to nice +5 and never restores it; this is a pooled IO
                // thread, so its prior priority comes back in the `finally`, on this same thread, before the
                // harvest's suspensions can move the coroutine to another worker.
                val priorPriority = android.os.Process.getThreadPriority(android.os.Process.myTid())
                val token = if (acquisitionIsEnabled) LoudnessDecodeBroker.shared.assayStarted(song.id) else null
                val measured = try {
                    runAssayDecodeCore(
                        decode = shareDecodeForTest?.invoke(song, gate) ?: driver::run,
                        assayToken = token,
                    )
                } finally {
                    android.os.Process.setThreadPriority(priorPriority)
                }
                // The result is captured first: a throwing harvest never discards a sealed result.
                if (measured != null && acquisitionIsEnabled) {
                    try {
                        val db = database(ctx)
                        harvestAssayForSong(db.songDao(), db.loudnessMeasurementDao(), song.id, measured)
                    } catch (e: Exception) {
                        Log.w(TAG, "the harvest threw; the sealed result stands", e)
                    }
                }
                measured
            }
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: Exception) {
            Log.w(TAG, "the Assay threw; the card is struck without Source Details", e)
            null
        }
        return result?.takeIf { it.sealed }
    }

    /** The craft's one DAO provider: the test seam, else the process database. */
    private fun database(ctx: Context): AppDatabase = databaseForTest?.invoke() ?: AppDatabase.getInstance(ctx)

    /**
     * The resumed Activity's take of the pending render: one compare-and-set, pending -> rendering (Share stays greyed),
     * the request kept by the state so a stopped capture can be re-pended. Null when nothing is pending or another take
     * won, so a render is never taken twice at once.
     */
    fun take(): ShareRenderRequest? {
        val craft = _state.value as? ShareCraft.Pending ?: return null
        return if (_state.compareAndSet(craft, ShareCraft.Rendering(craft.request))) craft.request else null
    }

    /**
     * The Activity's hand-back of a taken render: the captured [card], or the throwable that stopped the capture, and
     * the snapshot's [cover].
     *
     * - A capture stopped by the Activity (a pause or its end mid-capture arrives as `Result.failure(CancellationException)`)
     *   is re-pended, not failed: one compare-and-set, rendering -> pending, the same request by identity and the same
     *   stamp; the next resumed Activity takes it. If that compare-and-set loses, nothing is done and nothing is toasted.
     * - Any other failed capture returns the craft to idle with the failure toast, once.
     * - A captured card is finished here (the backdrop laid under it and the PNG encoded off the main thread,
     *   [ShareWitnessRenderer.finishPng]), then written to the Gallery on the application context, so the "saved" toast
     *   fires only after the file exists; the state stays rendering until then. Then the craft returns to idle with the
     *   "saved" toast and its click, or the failure toast (a throw anywhere, a cancellation included). A pause, the
     *   Activity's end or a cleared view model no longer reach it.
     *
     * The card's owner on every path its body runs: the finish recycles it (success, failure, cancellation). A failed
     * capture carries no bitmap. The cover stays Coil's and is never recycled.
     */
    fun complete(card: Result<Bitmap>, cover: Bitmap?) {
        val captured = card.getOrNull()
        if (captured == null) {
            val cause = card.exceptionOrNull()
            if (cause is CancellationException) {
                val rendering = _state.value as? ShareCraft.Rendering ?: return
                if (_state.compareAndSet(rendering, ShareCraft.Pending(rendering.request))) {
                    Log.i(TAG, "the capture was stopped; the card waits for the next resumed Activity")
                }
                return
            }
            Log.w(TAG, "the card could not be rendered", cause)
            _state.value = ShareCraft.Idle
            toast(TOAST_FAILED)
            return
        }
        val ctx = appContext
        scope.launch {
            var saved = false
            try {
                val finish = finishForTest
                val bytes = try {
                    if (finish != null) finish(captured) else ShareWitnessRenderer.finishPng(captured, cover)
                } finally {
                    // finishPng has recycled it already (a second recycle is a no-op); the seam's card is recycled here.
                    captured.recycle()
                }
                val writer = writerForTest
                if (writer != null) {
                    writer(bytes)
                } else {
                    SanctumShareWriter.writePngToMediaStore(ctx ?: error("no application context to write the card"), bytes)
                }
                saved = true
            } catch (t: Throwable) {
                // Any throwable, a cancellation included, is a failed card.
                Log.w(TAG, "the card could not be rendered or written", t)
            }
            _state.value = ShareCraft.Idle
            toast(if (saved) TOAST_SAVED else TOAST_FAILED)
            if (saved) savedHaptic()
        }
    }

    /**
     * The one toast site of the share craft. The application context, wrapped by the font-scale pin
     * (`FontScalePin.pinned`, Geometric Canon Amendment V): the toast outlives the screen that asked for it.
     */
    private fun toast(text: String) {
        toastSinkForTest?.let { it(text); return }
        val ctx = appContext ?: return
        val appCtx = com.voxmachinaaudio.player.FontScalePin.pinned(ctx)
        android.widget.Toast.makeText(
            appCtx,
            text,
            android.widget.Toast.LENGTH_SHORT,
        ).show()
    }

    /**
     * The saved toast's one short confirmation vibration (a click), after the toast and never with the crafting or
     * failure toasts. Honors the OS touch-feedback setting, and is caged whole: a fault must never disturb the toast
     * or the craft's return to Idle.
     */
    private fun savedHaptic() {
        try {
            hapticForTest?.let { it(); return }
            val ctx = appContext ?: return
            if (!com.voxmachinaaudio.player.ui.screens.studio.systemTouchFeedbackEnabled(ctx.contentResolver)) return
            // VibratorManager (API 31+) preferred; the legacy Vibrator service below (as CodexScreen's summons).
            val vibrator: android.os.Vibrator? = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.S) {
                ctx.getSystemService(android.os.VibratorManager::class.java)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(android.os.Vibrator::class.java)
            }
            if (vibrator == null || !vibrator.hasVibrator()) return
            val effect = android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_CLICK)
            // Routed as a touch effect (as StudioHaptics.dispatch), so the OS vibration-intensity setting applies.
            if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.TIRAMISU) {
                vibrator.vibrate(effect, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_TOUCH))
            } else {
                val attrs = android.media.AudioAttributes.Builder()
                    .setUsage(android.media.AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                    .setContentType(android.media.AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build()
                @Suppress("DEPRECATION")
                vibrator.vibrate(effect, attrs)
            }
        } catch (t: Throwable) {
            // Haptic unavailable / OEM fault: the toast stands alone.
        }
    }

    /**
     * Test isolation (precedent `AppDatabase.resetForTest`): cancels the craft's children and joins them,
     * bounded by [RESET_JOIN_TIMEOUT_MS], then sets idle (the request dropped), unbinds the application context and
     * nulls every seam. A job cancelled at a suspension it has not yet passed ends as any failed craft does, idle with
     * the failure toast, into the finished test's sink, during the join and before the seams are nulled; a job already
     * past its last suspension posts its pending render, or saves, as usual. Call from every share test's `@Before` and
     * `@After` (and the rig's init), never from production.
     */
    @VisibleForTesting
    internal fun resetForTest() {
        val children = job.children.toList()
        children.forEach { it.cancel() }
        runBlocking { withTimeoutOrNull(RESET_JOIN_TIMEOUT_MS) { children.joinAll() } }
        _state.value = ShareCraft.Idle
        appContext = null
        writerForTest = null
        finishForTest = null
        prerenderHookForTest = null
        toastSinkForTest = null
        hapticForTest = null
        clockForTest = null
        databaseForTest = null
        shareDecodeForTest = null
    }
}
