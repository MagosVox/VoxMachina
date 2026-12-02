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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Structural wiring witness for the metadata-first art sequencing — Rite of
 * the Risen Wire, Gate 6 (The Seamless Voice), stream-mechanics clave, item 2.
 *
 * [PlaybackService] cannot be instantiated on the JVM test runner (Android
 * Service + native engine dependencies), so — per the codebase's established
 * source-grep idiom ([PlaybackServiceForegroundTypeNarrowingTest],
 * [PlaybackServiceAlbumArtNullCacheStructureTest]) — this file pins the
 * STRUCTURAL shape of the wiring in the service source. The sequencing
 * DECISION itself is behaviorally pinned in [MediaSyncArtSequencerTest]; this
 * file proves the service actually consumes that decision at the sync seam.
 *
 * The defect these pins keep closed: `syncMediaSessionAndNotification` used to
 * `await loadAlbumArtIfNeeded(...)` BEFORE `mediaSessionManager.updateMetadata`,
 * so a slow/dead HTTP art URL (~10 s of stacked timeouts) held title/artist/
 * duration off the lockscreen and queued later emissions behind it on the
 * single serial media-sync collector.
 */
class PlaybackServiceMetadataFirstArtStructureTest {

    private val source: String by lazy {
        readAppSource("src/main/java/com/voxmachinaaudio/player/service/PlaybackService.kt")
    }

    private val syncBody: String by lazy {
        // The sync function body, up to the next private fun declaration.
        val start = source.indexOf("private suspend fun syncMediaSessionAndNotification(")
        assertTrue("syncMediaSessionAndNotification must exist in PlaybackService", start >= 0)
        val end = source.indexOf("private suspend fun peekMemoizedArt", start)
        assertTrue("peekMemoizedArt must follow syncMediaSessionAndNotification", end > start)
        source.substring(start, end)
    }

    @Test
    fun `sync no longer opens with a blocking art load before updateMetadata`() {
        // The pre-cure shape awaited loadAlbumArtIfNeeded(state.albumArtUri) as the
        // function's first act, ahead of every MediaSession write. The only lawful
        // remaining calls inside the sync body are the null-clear (memo semantics)
        // and the launched fetch — never a direct load of state.albumArtUri ahead
        // of the metadata publish.
        assertTrue(
            "the blocking `loadAlbumArtIfNeeded(state.albumArtUri)` pre-publish await " +
                "was repealed by Gate 6 item 2 — metadata must never wait for art",
            !syncBody.contains("loadAlbumArtIfNeeded(state.albumArtUri)"),
        )
    }

    @Test
    fun `sync consults the pure sequencer for its plan`() {
        assertTrue(
            "syncMediaSessionAndNotification must route its shape through " +
                "MediaSyncArtSequencer.plan(...)",
            syncBody.contains("MediaSyncArtSequencer.plan("),
        )
    }

    @Test
    fun `metadata-first branches publish without art before any fetch starts`() {
        // Both metadata-first plans publish with artBitmap = null; the fetch launch
        // (serviceScope.launch) appears strictly AFTER the START_FETCH branch's
        // publish call in source order.
        val publishNullArt = syncBody.indexOf("publishMetadataAndNotification(state, artBitmap = null)")
        assertTrue(
            "a metadata-first branch must publish with artBitmap = null",
            publishNullArt >= 0,
        )
        val fetchLaunch = syncBody.indexOf("artFetchJob = serviceScope.launch")
        assertTrue("the art fetch must be launched off the collector", fetchLaunch >= 0)
        assertTrue(
            "the immediate no-art publish must precede the fetch launch",
            syncBody.lastIndexOf("publishMetadataAndNotification(state, artBitmap = null)", fetchLaunch) >= 0,
        )
    }

    @Test
    fun `the landed patch is guarded by shouldApplyPatch`() {
        assertTrue(
            "the art patch must consult MediaSyncArtSequencer.shouldApplyPatch — a slow " +
                "fetch landing after a track advance must never stamp stale art",
            syncBody.contains("MediaSyncArtSequencer.shouldApplyPatch("),
        )
    }

    @Test
    fun `the patch never re-issues playback state`() {
        // Exactly one updatePlaybackState call in the sync body (the per-pass one);
        // the patch closure must not contain another — a stale position re-issue
        // would bounce the lockscreen seek bar.
        val count = Regex("""updatePlaybackState\(""").findAll(syncBody).count()
        assertTrue(
            "expected exactly one updatePlaybackState site in the sync body " +
                "(the per-pass publish; never one inside the art patch) but found $count",
            count == 1,
        )
    }

    @Test
    fun `the shared publish helper carries metadata and notification together`() {
        assertTrue(
            "publishMetadataAndNotification must exist and be shared by the immediate " +
                "publish and the patch",
            source.contains("private fun publishMetadataAndNotification(state: MediaSyncState, artBitmap: Bitmap?)"),
        )
    }

    @Test
    fun `the memo probe never fetches — it only stats and consults the memo`() {
        val start = source.indexOf("private suspend fun peekMemoizedArt")
        assertTrue(start >= 0)
        val end = source.indexOf("private fun publishMetadataAndNotification", start)
        assertTrue(end > start)
        val peekBody = source.substring(start, end)
        assertTrue(
            "peekMemoizedArt must not fetch or decode — only the freshness token stat " +
                "plus the memo lookup",
            !peekBody.contains("fetchArtBytesOverHttp") &&
                !peekBody.contains("BitmapFactory") &&
                peekBody.contains("albumArtMemo.get("),
        )
    }

    // ---- in-flight Call cancellation (mechanical-wave Noosphericus [P1] cure) ----

    private val fetchBody: String by lazy {
        val start = source.indexOf("private fun fetchArtBytesOverHttp(")
        assertTrue("fetchArtBytesOverHttp must exist in PlaybackService", start >= 0)
        // Body ends where the next function (the notification builder) begins.
        val end = source.indexOf("private fun buildMediaNotification(", start)
        assertTrue("buildMediaNotification must follow fetchArtBytesOverHttp", end > start)
        source.substring(start, end)
    }

    @Test
    fun `the art fetch retains its OkHttp Call before executing`() {
        // Job.cancel() never interrupts a blocking execute(); the retained Call
        // is what lets the supersede path free the shared dispatcher slot.
        val retain = fetchBody.indexOf("artFetchCall = call")
        val execute = fetchBody.indexOf("call.execute()")
        assertTrue("fetchArtBytesOverHttp must retain the Call in artFetchCall", retain >= 0)
        assertTrue("fetchArtBytesOverHttp must execute the retained Call", execute >= 0)
        assertTrue(
            "the Call must be retained BEFORE execute() — a cancel landing between " +
                "the two must find the Call, not a null slot",
            retain < execute,
        )
    }

    @Test
    fun `the fetch clears its retained Call identity-guarded in a finally`() {
        assertTrue(
            "the retained Call must be cleared on completion, identity-guarded so a " +
                "newer fetch's retained Call is never nulled by a superseded one unwinding",
            fetchBody.contains("if (artFetchCall === call) artFetchCall = null"),
        )
    }

    @Test
    fun `the supersede path cancels BOTH the job and the retained Call`() {
        val supersede = syncBody.indexOf("artFetchJob?.cancel()")
        assertTrue("the supersede path must cancel the art fetch job", supersede >= 0)
        val callCancel = syncBody.indexOf("artFetchCall?.cancel()")
        assertTrue(
            "the supersede path must also cancel the retained OkHttp Call — rapid skips " +
                "against a dead art host must not stack zombie calls on the shared " +
                "dispatcher (maxRequestsPerHost) ahead of real audio GETs",
            callCancel >= 0,
        )
    }

    @Test
    fun `the retained Call slot is volatile`() {
        assertTrue(
            "artFetchCall must be @Volatile — written on the IO fetch thread, " +
                "cancelled from the Main-confined supersede path",
            source.contains("@Volatile private var artFetchCall: okhttp3.Call? = null"),
        )
    }

    // ---- helpers (mirrors PlaybackServiceForegroundTypeNarrowingTest) ----

    private fun readAppSource(relativePath: String): String {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            val candidates = listOf(File(dir, "app/$relativePath"), File(dir, relativePath))
            for (candidate in candidates) {
                if (candidate.isFile) return candidate.readText()
            }
            dir = dir.parentFile
        }
        error("Could not locate $relativePath from ${System.getProperty("user.dir")}")
    }
}
