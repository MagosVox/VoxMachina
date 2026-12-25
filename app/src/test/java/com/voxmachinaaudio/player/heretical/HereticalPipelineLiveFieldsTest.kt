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

package com.voxmachinaaudio.player.heretical

import com.voxmachinaaudio.player.heretical.session.HereticalHeard
import com.voxmachinaaudio.player.heretical.session.HereticalSongRecord
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalCodecShift
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnostics
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalDiagnosticsSnapshot
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalPosture
import com.voxmachinaaudio.player.heretical.diagnostics.HereticalRoute
import com.voxmachinaaudio.player.heretical.diagnostics.RouteKind
import com.voxmachinaaudio.player.heretical.dsd.HereticalDsdWitness
import com.voxmachinaaudio.player.heretical.session.HereticalStreamingSession
import com.voxmachinaaudio.player.heretical.session.RgComputed
import com.voxmachinaaudio.player.heretical.transform.ResamplerFilterMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import sun.misc.Unsafe
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Rite of the Basshead's Benediction G4 final cure C1 (G4-I5, shown equals applied): [HereticalPipeline]'s private `withLiveFields` carries the live Filter row and the live
 * returned level (and the gain fields) from the current `_diagnostics` onto the session's BORN snapshot, in `refreshGain`, `notifyCodecShift`, `handleRouteChanged` and
 * `handlePostureChanged`, so none of them reverts what the card already shows.
 *
 * ## Rig (the pipeline IS driven on the JVM)
 * A real [HereticalPipeline] under Robolectric (as `RouteDisconnectBarrierBehavioralTest`). The one thing no JVM seam builds is a live session, so a [HereticalStreamingSession] is
 * Unsafe-allocated with only its two read fields set (`diagnosticSnapshot` = the BORN snapshot, `_codecShiftHistory`) and installed as the lifecycle manager's `activeSession`
 * by reflection: `currentDiagSnapshotOrNull()` then returns that born snapshot, exactly as a running session does. `_diagnostics` is seeded with the born snapshot (what
 * `onSessionInstalled` does). The live swap is the factory's own `onFilterModeApplied` callback (the production wiring), the gain refresh is the public `refreshGain()` through the
 * pipeline's own `computeRg` lambda; the route and posture handlers are private and are called by reflection; the codec shift is the public `notifyCodecShift`.
 *
 * TA1: each test names its kind (all behavioural). TA2: a listener who swaps the filter or whose level is re-read keeps seeing that, across a route change, a posture change and a codec shift.
 * TA3: G4-I5.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class HereticalPipelineLiveFieldsTest {

    private val dispatcher = StandardTestDispatcher()
    private var returnedNow = 1.5f

    private val noOpQueueSource = object : HereticalQueueSource {
        override val currentTrackUri: String? = null
        override val currentTrackTitle: String? = null
        override val currentTrackArtist: String? = null
        override val currentTrackAlbumArtUri: String? = null
        override val currentTrackDurationMs: Long = -1L
        override val currentTrackSongId: Long? = null
        override fun hasNext(): Boolean = false
        override fun advance() = Unit
        override fun previous() = Unit
    }

    private val born = HereticalDiagnosticsSnapshot(
        codec = null, sampleRateHz = 48_000, bitsPerSample = 24, isCodecWitnessed = false, deviceProductName = "Born", profile = null,
        resamplerFilterMode = ResamplerFilterMode.MATHEMATICAL,
        temperedActive = true, temperedReturnedDb = 1.5f,
    )

    private class Rig(val pipeline: HereticalPipeline, val diagnostics: MutableStateFlow<HereticalDiagnostics?>) {
        val current: HereticalDiagnosticsSnapshot get() = diagnostics.value!!.snapshot
    }

    private fun rig(): Rig {
        val pipeline = HereticalPipeline(
            appContext = RuntimeEnvironment.getApplication(), scope = CoroutineScope(dispatcher), queueSource = noOpQueueSource,
            readRequestIdentity = { com.voxmachinaaudio.player.heretical.session.RequestIdentity(songId = null, uri = null, mime = null, dsdWitness = HereticalDsdWitness.Absent) }, getDisplayName = { null },
            getEqConfiguration = { null }, getConvolverConfiguration = { null }, getLoadedConvolverIr = { null }, getCrossfeedConfiguration = { null },
            getAuditoryCompConfiguration = { null }, getResamplerFilterMode = { ResamplerFilterMode.MATHEMATICAL },
            computeRg = { _, _, _, _, _, _, _ -> RgComputed(linear = 1.0f, active = false, modeLabel = null, returnedDb = returnedNow) },
            abandonRoomRestore = {},
        )
        val unsafe = Unsafe::class.java.getDeclaredField("theUnsafe").also { it.isAccessible = true }.get(null) as Unsafe
        val session = unsafe.allocateInstance(HereticalStreamingSession::class.java) as HereticalStreamingSession
        setField(session, "diagnosticSnapshot", born)
        setField(
            session, "heard",
            HereticalHeard(HereticalSongRecord(null, null, null, 0L, -1L, born, null), 0L),
        )
        setField(session, "_codecShiftHistory", CopyOnWriteArrayList<HereticalCodecShift>())
        setField(getField(pipeline, "lifecycleManager"), "activeSession", session)
        @Suppress("UNCHECKED_CAST")
        val flow = getField(pipeline, "_diagnostics") as MutableStateFlow<HereticalDiagnostics?>
        flow.value = HereticalDiagnostics(born) // what onSessionInstalled does
        return Rig(pipeline, flow)
    }

    private fun findField(target: Any, name: String): java.lang.reflect.Field =
        generateSequence<Class<*>>(target.javaClass) { it.superclass }.mapNotNull { c -> c.declaredFields.firstOrNull { it.name == name } }.first().also { it.isAccessible = true }

    private fun getField(target: Any, name: String): Any = findField(target, name).get(target)!!

    private fun setField(target: Any, name: String, value: Any?) = findField(target, name).set(target, value)

    private fun Rig.route() {
        HereticalPipeline::class.java.getDeclaredMethod("handleRouteChanged", HereticalRoute::class.java, String::class.java)
            .also { it.isAccessible = true }.invoke(pipeline, HereticalRoute.Wired, "Headset")
    }

    private fun Rig.posture() {
        HereticalPipeline::class.java.getDeclaredMethod("handlePostureChanged", HereticalPosture::class.java)
            .also { it.isAccessible = true }.invoke(pipeline, HereticalPosture.Resigned(RouteKind.WiredHeadset))
    }

    private fun Rig.codecShift() = pipeline.notifyCodecShift(HereticalCodecShift(timestampMs = 1L, fromCodec = null, toCodec = null))

    /** The factory's own filter-swap callback (the production wiring `onFilterModeApplied`). */
    private fun Rig.swapTo(mode: ResamplerFilterMode) {
        val factory = getField(pipeline, "sessionFactory")
        @Suppress("UNCHECKED_CAST")
        val cb = getField(factory, "onFilterModeApplied") as (ResamplerFilterMode, Int) -> Unit
        cb(mode, 48_000)
    }

    private fun Rig.assertShows(label: String, filter: ResamplerFilterMode, returned: Float) {
        assertEquals("$label: the Filter row", filter, current.resamplerFilterMode)
        assertEquals("$label: the returned level", returned, current.temperedReturnedDb, 0f)
    }

    /**
     * TA1 (behavioural): born shows filter A and returned level R0; a live swap to B and a gain refresh that moves the level to R1 are then followed by a route change, a posture change and a
     *   codec shift, each rebuilding from the BORN snapshot (still A, R0); after every one the Filter row is B and the returned level R1. The swap and the refresh are shown first (the
     *   carry is not vacuous: they changed the shown values), and each handler is asserted in turn.
     */
    @Test
    fun `a live swap and a refreshed level survive a route change, a posture change and a codec shift`() {
        val r = rig()
        r.assertShows("born", ResamplerFilterMode.MATHEMATICAL, 1.5f)
        r.swapTo(ResamplerFilterMode.BRICKWALL)
        r.assertShows("after the swap", ResamplerFilterMode.BRICKWALL, 1.5f)
        returnedNow = 4.25f
        r.pipeline.refreshGain()
        r.assertShows("after the refresh (the swap survives the refresh)", ResamplerFilterMode.BRICKWALL, 4.25f)

        r.route()
        r.assertShows("after the route change", ResamplerFilterMode.BRICKWALL, 4.25f)
        assertEquals("and the route itself landed", HereticalRoute.Wired, r.current.outputRoute)

        r.posture()
        r.assertShows("after the posture change", ResamplerFilterMode.BRICKWALL, 4.25f)
        assertEquals(HereticalPosture.Resigned(RouteKind.WiredHeadset), r.current.posture)

        r.codecShift()
        r.assertShows("after the codec shift", ResamplerFilterMode.BRICKWALL, 4.25f)
        assertEquals("and the shift itself landed", 1, r.current.codecShiftHistory.size)

        returnedNow = 0.75f
        r.pipeline.refreshGain()
        r.assertShows("after a second refresh", ResamplerFilterMode.BRICKWALL, 0.75f)
    }

    /** TA1 (behavioural): each handler alone, from the born state with only a swap (filter B, level still R0), keeps both: the level is not invented, the filter is not reverted. */
    @Test
    fun `each handler alone keeps a swap with the born level`() {
        for ((name, act) in listOf<Pair<String, Rig.() -> Unit>>("route" to { route() }, "posture" to { posture() }, "codec shift" to { codecShift() })) {
            val r = rig()
            r.swapTo(ResamplerFilterMode.APODIZING)
            r.act()
            r.assertShows("swap then $name", ResamplerFilterMode.APODIZING, 1.5f)
        }
    }

    /** TA1 (behavioural): the control. With no swap and no refresh, a route change, a posture change and a codec shift leave the born values (A, R0). */
    @Test
    fun `control - without a swap or a refresh the handlers leave the born values`() {
        val r = rig()
        r.route(); r.assertShows("route", ResamplerFilterMode.MATHEMATICAL, 1.5f)
        r.posture(); r.assertShows("posture", ResamplerFilterMode.MATHEMATICAL, 1.5f)
        r.codecShift(); r.assertShows("codec shift", ResamplerFilterMode.MATHEMATICAL, 1.5f)
    }

    // ------------------------------------------------------------------------------------------------------------------------------ G4 P2-a: the birth stamp

    /**
     * TA1 (behavioural, G4 P2-a): the install stamps the session's birth (`sessionStartTs`) on the snapshot it hands the pipeline, and `withLiveFields` carries it unchanged through every
     *   re-emit (a route change, a posture change, a codec shift, a gain refresh, a live filter swap), so the view model's collector sees ONE stamp per session and a re-emit never reads as a new
     *   session (the 275 ms settle cannot loop). The session's own snapshot carries no stamp (0): the stamp lives on what the install emitted, and `withLiveFields` takes it from the live value.
     *   The control: with the born snapshot's stamp 0 the stamp stays 0.
     */
    @Test
    fun `the birth stamp rides every re-emit unchanged`() {
        val r = rig()
        val installed = born.copy(sessionStartTs = 1_700_000_123_456L)
        // what the install does: the pipeline's own onSessionInstalled wiring, handed the stamped snapshot
        @Suppress("UNCHECKED_CAST")
        val onInstalled = getField(getField(r.pipeline, "lifecycleManager"), "onSessionInstalled") as (HereticalDiagnosticsSnapshot) -> Unit
        onInstalled(installed)
        assertEquals("the install carries the stamp into the card's stream", 1_700_000_123_456L, r.current.sessionStartTs)
        r.route(); assertEquals("route", 1_700_000_123_456L, r.current.sessionStartTs)
        r.posture(); assertEquals("posture", 1_700_000_123_456L, r.current.sessionStartTs)
        r.codecShift(); assertEquals("codec shift", 1_700_000_123_456L, r.current.sessionStartTs)
        returnedNow = 3.0f
        r.pipeline.refreshGain(); assertEquals("gain refresh", 1_700_000_123_456L, r.current.sessionStartTs)
        r.swapTo(ResamplerFilterMode.APODIZING); assertEquals("filter swap", 1_700_000_123_456L, r.current.sessionStartTs)
    }

    /** TA1 (behavioural, control): an unstamped install (0) stays 0 through the re-emits, so a snapshot that is not a session's birth never reads as one. */
    @Test
    fun `control - an unstamped snapshot stays unstamped through the re-emits`() {
        val r = rig()
        assertEquals(0L, r.current.sessionStartTs)
        r.route(); r.posture(); r.codecShift(); r.pipeline.refreshGain()
        assertEquals(0L, r.current.sessionStartTs)
    }
}
