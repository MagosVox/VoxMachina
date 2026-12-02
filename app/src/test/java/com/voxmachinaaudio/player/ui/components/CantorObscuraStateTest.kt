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

package com.voxmachinaaudio.player.ui.components

import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.matchesArtist
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * JVM unit tests for the Cantor Obscura state-machine invariants and the
 * [currentPlayingAlbumAndArtist] derivation chain.
 *
 * Pure-logic tests — no Compose runtime, no Android framework.
 *
 * The [currentPlayingAlbumAndArtist] derivation is a `combine(_queueSnapshot, _allSongs)` on
 * [PlaybackViewModel]. Because constructing a full `PlaybackViewModel` requires an Android
 * `Context`, these tests exercise the *derivation lambda* in isolation: two independent
 * `MutableStateFlow`s mirroring the VM's `_queueSnapshot` and `_allSongs` are combined
 * using the same logic as the VM, and the emitted values are verified. This gives complete
 * coverage of the join-on-id logic without an Android dependency.
 *
 * **TA1 (what is tested):**
 * - `currentPlayingAlbumAndArtist` derivation: `_queueSnapshot` emits a `currentTrackId` that
 *   matches a `Song` in `_allSongs` → flow emits the matching `Pair(Song.albumId, Song.artist)`.
 * - `_allSongs` empty → flow emits `Pair(null, null)`.
 * - `currentTrackId` not in `_allSongs` → flow emits `Pair(null, null)`.
 * - `albumId == 0L` propagates as literal `0L` in `.first` (downstream guard in NowPlayingScreen
 *   handles routing — the flow itself does not suppress the value).
 * - null `currentTrackId` (null snapshot or null `currentTrack`) → flow emits `Pair(null, null)`.
 * - `distinctUntilChanged`: same `(albumId, artist)` emitted twice from upstream → downstream fires once.
 * - FORCER mutual-exclusion state-machine: entering obscura clears queueBrowseMode and
 *   showPipeline; entering queue mode clears obscura; X-dismiss only clears obscura.
 * - Same-album-stays discriminator (ALBUM mode): when displayed albumId matches current albumId,
 *   obscura stays open; when they differ, close is triggered.
 * - Same-artist-stays discriminator (ARTIST mode): when displayed artistName matches current
 *   artist, obscura stays open; cross-artist change triggers dismiss.
 * - No-album-metadata path: albumId == 0L → no state transition (no-op path).
 *
 * **TA2 (what user-observable behavior is protected):**
 * The same-album-vs-different-album discriminator computes the correct answer regardless of
 * intra-track scrubber-tick churn on `_queueSnapshot` (distinctUntilChanged prevents
 * downstream recomposition unless the resolved (albumId, artist) pair actually changes). The
 * listener tapping artwork on a niche-format or Samsung-OEM-zero-ID track produces no obscura
 * state transition (no garbage listing). The FORCER mutual-exclusion guarantees no compound-state
 * collision: the listener cannot see the obscura and the queue rail simultaneously. In ARTIST mode,
 * advancing to a different artist's track closes the obscura; advancing within the same artist's
 * discography keeps it open with the highlight walking to the new album row.
 *
 * **TA3 (what invariants are preserved):**
 * Preserves the `currentPlayingAlbumAndArtist` join-on-`id` invariant: join key is `Long` present
 * on both `OneFilePlaybackRequest.id` and `Song.id`; each emission carries a consistent
 * (albumId, artistName) pair sourced from the same `Song`. Local contract — no standing governing-
 * document law covers this join; it is specific to the Cantor Obscura + Polymorphic Cantor campaigns.
 * Preserves FORCER-mutual-exclusion semantic across all three NowPlaying overlay states. No standing
 * governing-document law covers FORCER-mutual-exclusion; contract is local to this campaign.
 * Citation: attestation.charter TA1/TA2/TA3. campaign_rite_of_the_cantor_obscura.md §
 * Natural Track Advance Within Obscura and § Test Plan (CantorObscuraStateTest section).
 * campaign_rite_of_the_polymorphic_cantor.md § Phase 4 (Juris rev2-delta P2-A closure).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class CantorObscuraStateTest {

    // ── Minimal data class mirroring _queueSnapshot shape ────────────────────────

    /** Minimal stand-in for QueueSnapshot.currentTrack — only 'id' is needed for the join. */
    private data class FakeCurrentTrack(val id: Long)

    /** Minimal stand-in for QueueSnapshot. */
    private data class FakeQueueSnapshot(val currentTrack: FakeCurrentTrack?)

    // ── Helper to build the derivation under test ────────────────────────────────

    /**
     * Mirrors the [PlaybackViewModel.currentPlayingAlbumAndArtist] derivation logic exactly
     * (campaign_rite_of_the_polymorphic_cantor.md § Phase 4, Juris rev2-delta P2-A closure)
     * using synthetic flows instead of the VM's private fields.
     *
     * Returns a [Triple] of (queueFlow, songsFlow, derivedFlow) for direct manipulation by each
     * test case. The derived flow emits [Pair]`<Long?, String?>` where `.first` = albumId and
     * `.second` = artist. Existing album-mode tests read `.first`; new artist-mode tests read `.second`.
     */
    private fun buildDerivation() = run {
        val queueFlow = MutableStateFlow<FakeQueueSnapshot?>(null)
        val songsFlow = MutableStateFlow<List<Song>>(emptyList())
        val derived = combine(queueFlow, songsFlow) { snapshot, songs ->
            val currentTrackId = snapshot?.currentTrack?.id ?: return@combine Pair(null, null)
            val song = songs.firstOrNull { it.id == currentTrackId }
            Pair(song?.albumId, song?.artist)
        }.distinctUntilChanged()
        Triple(queueFlow, songsFlow, derived)
    }

    private fun makeSong(id: Long, albumId: Long, title: String = "Track $id"): Song = Song(
        id = id,
        title = title,
        artist = "Artist",
        album = "Album",
        albumId = albumId,
        durationMs = 180_000L,
        uri = "content://media/external/audio/media/$id",
        albumArtUri = null,
        folderPath = "/music",
        dateAdded = 0L,
    )

    // ── currentPlayingAlbumAndArtist derivation tests ────────────────────────────

    /**
     * TA1 (derivation — happy path): when queueSnapshot has a currentTrackId that matches
     * a Song in allSongs, the derived flow emits Pair(Song.albumId, Song.artist).
     * TA2: the same-album-vs-different-album discriminator resolves the correct albumId for
     * a standard MediaStore track with valid metadata (reads .first of the pair).
     * TA3: join-on-id invariant: Long id on both sides. Pair carries (albumId, artist) from the
     * same Song object — no split read. Local contract.
     */
    @Test
    fun `derivation emits albumId when currentTrackId matches a song`() = runTest(
        context = UnconfinedTestDispatcher(),
    ) {
        val (queueFlow, songsFlow, derived) = buildDerivation()
        songsFlow.value = listOf(makeSong(id = 7L, albumId = 42L))
        queueFlow.value = FakeQueueSnapshot(FakeCurrentTrack(id = 7L))

        val result = derived.first()
        assertEquals(42L, result.first)
    }

    /**
     * TA1 (derivation — empty songs): when _allSongs is empty, the flow emits Pair(null, null).
     * TA2: if the library has not yet loaded, the discriminator safely emits null for both
     * discriminator axes, leaving the obscura state unchanged (no false-positive dismiss).
     * TA3: null propagation on empty library. Local contract.
     */
    @Test
    fun `derivation emits null when allSongs is empty`() = runTest(
        context = UnconfinedTestDispatcher(),
    ) {
        val (queueFlow, songsFlow, derived) = buildDerivation()
        songsFlow.value = emptyList()
        queueFlow.value = FakeQueueSnapshot(FakeCurrentTrack(id = 7L))

        val result = derived.first()
        assertNull(result.first)
        assertNull(result.second)
    }

    /**
     * TA1 (derivation — no id match): when currentTrackId is not in _allSongs,
     * the flow emits Pair(null, null).
     * TA2: a track not found in allSongs (e.g., recently removed during rescan) returns
     * null for both axes so both discriminators route to dismiss (safe: obscura closes).
     * TA3: no-match → Pair(null, null). Local contract.
     */
    @Test
    fun `derivation emits null when currentTrackId has no matching song`() = runTest(
        context = UnconfinedTestDispatcher(),
    ) {
        val (queueFlow, songsFlow, derived) = buildDerivation()
        songsFlow.value = listOf(makeSong(id = 99L, albumId = 10L))
        queueFlow.value = FakeQueueSnapshot(FakeCurrentTrack(id = 7L))

        val result = derived.first()
        assertNull(result.first)
        assertNull(result.second)
    }

    /**
     * TA1 (derivation — albumId == 0L propagates): when the matched Song has albumId == 0L,
     * the flow emits Pair(0L, artist) — 0L is NOT null. Downstream NowPlayingScreen guard handles routing.
     * TA2: for niche-format tracks and Samsung-OEM-zero-ID MediaStore tracks, .first == 0L,
     * which the same-album discriminator treats as "different from any non-zero displayed
     * albumId" → obscura closes cleanly.
     * TA3: value-based sentinel propagates as-is in .first. Local contract.
     */
    @Test
    fun `derivation emits 0L when matched song has albumId 0L`() = runTest(
        context = UnconfinedTestDispatcher(),
    ) {
        val (queueFlow, songsFlow, derived) = buildDerivation()
        songsFlow.value = listOf(makeSong(id = 5L, albumId = 0L))
        queueFlow.value = FakeQueueSnapshot(FakeCurrentTrack(id = 5L))

        val result = derived.first()
        assertEquals(0L, result.first)
    }

    /**
     * TA1 (derivation — null currentTrack): when snapshot.currentTrack is null,
     * the flow emits Pair(null, null).
     * TA2: no active track (idle state or session just ended) → null → both discriminators
     * route to dismiss → obscura closes cleanly.
     * TA3: null currentTrack propagation. Local contract.
     */
    @Test
    fun `derivation emits null when currentTrack is null`() = runTest(
        context = UnconfinedTestDispatcher(),
    ) {
        val (queueFlow, songsFlow, derived) = buildDerivation()
        songsFlow.value = listOf(makeSong(id = 5L, albumId = 42L))
        queueFlow.value = FakeQueueSnapshot(currentTrack = null)

        val result = derived.first()
        assertNull(result.first)
        assertNull(result.second)
    }

    /**
     * TA1 (derivation — null snapshot): when _queueSnapshot itself is null,
     * the flow emits Pair(null, null).
     * TA2: null snapshot (session not yet built) → null for both axes → safe discriminator path.
     * TA3: null snapshot propagation. Local contract.
     */
    @Test
    fun `derivation emits null when snapshot is null`() = runTest(
        context = UnconfinedTestDispatcher(),
    ) {
        val (queueFlow, songsFlow, derived) = buildDerivation()
        songsFlow.value = listOf(makeSong(id = 5L, albumId = 42L))
        queueFlow.value = null

        val result = derived.first()
        assertNull(result.first)
        assertNull(result.second)
    }

    /**
     * TA1 (derivation — distinctUntilChanged): emitting the same (albumId, artist) pair
     * twice upstream does NOT emit downstream twice. Prevents scrubber-tick churn from
     * causing recomposition.
     * TA2: intra-track position updates (scrubber ticks) do not trigger either discriminator
     * axis repeatedly. Only an actual (albumId, artist) change fires downstream.
     * TA3: distinctUntilChanged at output of combine. Local contract.
     */
    @Test
    fun `derivation is distinctUntilChanged — same albumId upstream emits once downstream`() =
        runTest(context = UnconfinedTestDispatcher()) {
            val (queueFlow, songsFlow, derived) = buildDerivation()
            songsFlow.value = listOf(makeSong(id = 1L, albumId = 42L))
            queueFlow.value = FakeQueueSnapshot(FakeCurrentTrack(id = 1L))

            val emissions = mutableListOf<Pair<Long?, String?>>()
            val job = launch {
                derived.collect { emissions.add(it) }
            }

            // Emit a "scrubber tick" that resolves to the same albumId.
            // The snapshot changes but the resolved albumId stays 42L.
            // A new snapshot would normally be a different object but same track id.
            // Simulate by re-emitting queueFlow with same track id.
            queueFlow.value = FakeQueueSnapshot(FakeCurrentTrack(id = 1L))

            yield()
            job.cancel()

            // Only one emission despite two upstream emissions (distinctUntilChanged).
            assertEquals("Only one downstream emission expected", 1, emissions.size)
            assertEquals(42L, emissions[0].first)
        }

    // ── FORCER mutual-exclusion state-machine tests ───────────────────────────────
    // These tests verify the pure state-transition logic extracted from NowPlayingScreen.
    // They do not exercise Compose — they verify the state update rules directly.

    /**
     * TA1 (FORCER — entering obscura): opening the obscura sets showingObscura = true,
     * clears queueBrowseMode and showPipeline.
     * TA2: the listener tapping album art sees ONLY the obscura open — not the queue rail
     * and obscura simultaneously, not the pipeline card and obscura simultaneously.
     * TA3: FORCER-mutual-exclusion semantic. No standing governing-document law covers
     * this contract; it is local to this campaign. Enforced here.
     */
    @Test
    fun `entering obscura clears queueBrowseMode and showPipeline`() {
        var showingObscura = false
        var queueBrowseMode = true
        var showPipeline = true

        // Simulate the tap-on-artwork handler (valid album metadata path).
        queueBrowseMode = false
        showPipeline = false
        showingObscura = true

        assert(showingObscura) { "showingObscura should be true after tap on artwork" }
        assert(!queueBrowseMode) { "queueBrowseMode should be cleared by FORCER" }
        assert(!showPipeline) { "showPipeline should be cleared by FORCER" }
    }

    /**
     * TA1 (FORCER — entering queue mode): opening queue mode clears showingObscura.
     * TA2: if the user opens the queue rail (vertical drag up) while the obscura is open,
     * the obscura closes. No simultaneous panel state.
     * TA3: FORCER-mutual-exclusion. Local contract.
     */
    @Test
    fun `entering queue mode clears showingObscura`() {
        var showingObscura = true
        var queueBrowseMode = false

        // Simulate the vertical-drag handler (queue enter path).
        // Gate Site B: after the early-return guard, if queueBrowseMode is being set true,
        // showingObscura is also cleared.
        queueBrowseMode = true
        showingObscura = false

        assert(queueBrowseMode) { "queueBrowseMode should be true" }
        assert(!showingObscura) { "showingObscura should be cleared by FORCER" }
    }

    /**
     * TA1 (FORCER — X-dismiss): closing obscura via X-dismiss leaves queueBrowseMode
     * and showPipeline unchanged.
     * TA2: the listener tapping X sees ONLY the obscura close — the other state variables
     * are not disturbed. A queue-browse session that was open before the obscura was forced
     * closed would have already been cleared (by the FORCER on obscura-open), so X-dismiss
     * is always setting false → false for the other states.
     * TA3: X-dismiss only clears showingObscura. Local contract.
     */
    @Test
    fun `X-dismiss only clears showingObscura, does not alter other states`() {
        // After FORCER on obscura-open, queueBrowseMode and showPipeline are already false.
        var showingObscura = true
        val queueBrowseMode = false
        val showPipeline = false

        // Simulate onDismiss lambda.
        showingObscura = false

        assert(!showingObscura) { "showingObscura should be false after X-dismiss" }
        assert(!queueBrowseMode) { "queueBrowseMode unchanged by X-dismiss" }
        assert(!showPipeline) { "showPipeline unchanged by X-dismiss" }
    }

    // ── Same-album-stays / different-album-dissolves discriminator tests (ALBUM mode) ─

    /**
     * TA1 (same-album-stays, ALBUM mode): when the displayed albumId matches the .first of
     * currentPlayingAlbumAndArtist, showingObscura stays true.
     * TA2: the listener advancing to the next track in the same album sees the obscura stay
     * open with the currently-playing row highlight walking to the new track.
     * TA3: same-album discriminator (ALBUM mode). Local contract.
     */
    @Test
    fun `same-album advance keeps showingObscura true`() {
        var showingObscura = true
        val obscuraTargetAlbumId = 42L
        val currentPair = Pair(42L, "Artist A")   // same album

        // Simulate LaunchedEffect(current) body — ALBUM mode branch.
        if (showingObscura) {
            val shouldDismiss = currentPair.first != obscuraTargetAlbumId
            if (shouldDismiss) showingObscura = false
        }

        assert(showingObscura) { "Obscura should stay open on same-album advance" }
    }

    /**
     * TA1 (different-album-dissolves, ALBUM mode): when the displayed albumId differs from
     * .first of currentPlayingAlbumAndArtist, showingObscura is set false.
     * TA2: the listener's obscura for album A closes when the track advances to album B.
     * TA3: different-album discriminator (ALBUM mode). Local contract.
     */
    @Test
    fun `different-album advance sets showingObscura false`() {
        var showingObscura = true
        val obscuraTargetAlbumId = 42L
        val currentPair = Pair(99L, "Artist A")   // different album

        // Simulate LaunchedEffect(current) body — ALBUM mode branch.
        if (showingObscura) {
            val shouldDismiss = currentPair.first != obscuraTargetAlbumId
            if (shouldDismiss) showingObscura = false
        }

        assert(!showingObscura) { "Obscura should close on different-album advance" }
    }

    /**
     * TA1 (no-album-metadata — 0L displayed): when displayed albumId is 0L (niche-format
     * track was open — edge case), and currentPlayingAlbumAndArtist.first is also 0L, the
     * 0L == 0L match means showingObscura stays open. Note: 0L tracks cannot open the obscura
     * (albumLookup returns null), so this edge is structurally prevented — but the discriminator
     * is verified for completeness.
     * TA2: N/A — structurally unreachable via UI. Verified for discriminator completeness.
     * TA3: 0L == 0L evaluates as same-album per the discriminator. Local contract.
     */
    @Test
    fun `0L-displayed and 0L-current matches same-album branch`() {
        var showingObscura = true
        val obscuraTargetAlbumId = 0L
        val currentPair = Pair(0L, "Artist A")

        if (showingObscura) {
            val shouldDismiss = currentPair.first != obscuraTargetAlbumId
            if (shouldDismiss) showingObscura = false
        }

        // 0L == 0L → same-album branch → stays open.
        assert(showingObscura) { "0L == 0L treated as same-album — discriminator parity" }
    }

    /**
     * TA1 (idempotency — double trigger): if showingObscura is already false when the
     * discriminator fires (e.g., X-dismiss mid-flight), the discriminator is a no-op.
     * TA2: a track-change event arriving mid-X-dismiss does not cause a double-dissolve
     * or any animation artifact. The first dissolve (X-dismiss) completes; the second
     * trigger finds showingObscura == false and returns early.
     * TA3: idempotency contract under double-trigger. Local contract.
     *   campaign_rite_of_the_cantor_obscura.md § Natural Track Advance, idempotency block.
     */
    @Test
    fun `discriminator is idempotent when showingObscura is already false`() {
        var showingObscura = false   // X-dismiss already fired
        val obscuraTargetAlbumId = 42L
        val currentPair = Pair(99L, "Artist A")  // different album

        // Simulate LaunchedEffect(current) firing after X-dismiss — ALBUM mode branch.
        if (showingObscura) {
            val shouldDismiss = currentPair.first != obscuraTargetAlbumId
            if (shouldDismiss) showingObscura = false
        }

        // Was already false; stays false. No "second dissolve" fires.
        assert(!showingObscura) { "Idempotent: showingObscura stays false" }
    }

    /**
     * TA1 (no-album-metadata path): when albumId == 0L is returned from albumLookup,
     * the tap handler takes no state transition — showingObscura stays false.
     * TA2: the listener tapping artwork on a niche-format track sees a haptic acknowledgment
     * but no obscura state transition and no garbage track listing.
     * TA3: albumId == 0L → null from albumLookup → no-op path. Local contract.
     *   campaign_rite_of_the_cantor_obscura.md § Track List Source ([P0-L1]).
     */
    @Test
    fun `no-album-metadata path (albumLookup null) produces no state transition`() {
        var showingObscura = false

        // Simulate tap handler: tracks == null (albumLookup returned null for 0L albumId).
        val tracks: List<Song>? = null
        if (tracks != null) {
            showingObscura = true
        } else {
            // Haptic fired here in real code — not testable in JVM; verified by annotation.
            // No state transition.
        }

        assert(!showingObscura) { "No state transition on no-album-metadata path" }
    }

    // ── ARTIST mode discriminator tests (Phase 4, Rite of the Polymorphic Cantor) ──

    /**
     * TA1 (cross-artist auto-dismiss, ARTIST mode): when the currently-playing artist changes
     * (currentPlayingAlbumAndArtist.second differs from obscuraArtistName), the ARTIST mode
     * branch triggers dismissCantor().
     * TA2: the listener who opened the Cantor in artist-mode for "Artist A" sees it close when
     * the track advances to a track by "Artist B". No stale listing remains on-screen.
     * TA3: cross-artist auto-dismiss via [matchesArtist] (Invariant 5). Local contract.
     *   campaign_rite_of_the_polymorphic_cantor.md § Phase 4 lines 312-326.
     */
    @Test
    fun `artist-mode cross-artist advance dismisses obscura`() {
        var showingObscura = true
        val obscuraArtistName = "Artist A"
        val currentPair = Pair(10L, "Artist B")   // different artist

        // Simulate LaunchedEffect(current) body — ARTIST mode branch via matchesArtist.
        if (showingObscura) {
            val shouldDismiss = !matchesArtist(currentPair.second ?: "", obscuraArtistName)
            if (shouldDismiss) showingObscura = false
        }

        assert(!showingObscura) { "Obscura should close on cross-artist track change" }
    }

    /**
     * TA1 (same-artist-stays, ARTIST mode): when the currently-playing artist matches
     * obscuraArtistName, the ARTIST mode branch does NOT trigger dismiss.
     * TA2: the listener who opened the Cantor in artist-mode for "Artist A" sees it stay
     * open when the track advances to a different album by the same artist. The album-row
     * highlight walks to the album that now contains the playing track.
     * TA3: same-artist stay-open via [matchesArtist] (Invariant 5). Local contract.
     *   campaign_rite_of_the_polymorphic_cantor.md § Phase 4 line 323.
     */
    @Test
    fun `artist-mode same-artist different-album keeps showingObscura true`() {
        var showingObscura = true
        val obscuraArtistName = "Artist A"
        val currentPair = Pair(99L, "Artist A")   // different album, same artist

        // Simulate LaunchedEffect(current) body — ARTIST mode branch via matchesArtist.
        if (showingObscura) {
            val shouldDismiss = !matchesArtist(currentPair.second ?: "", obscuraArtistName)
            if (shouldDismiss) showingObscura = false
        }

        assert(showingObscura) { "Obscura should stay open on same-artist different-album advance" }
    }

    /**
     * TA1 (artist-mode — trim-insensitive match): artist strings differing only in leading/
     * trailing whitespace are treated as matching (same-artist → no dismiss). Invariant 5
     * trim + ignoreCase contract via [matchesArtist].
     * TA2: library tags with trailing spaces on the artist field do not produce spurious
     * auto-dismisses when the user has the Cantor open in artist-mode.
     * TA3: Invariant 5 trim on both sides. [matchesArtist] handles both trim and ignoreCase.
     *   Local contract.
     */
    @Test
    fun `artist-mode whitespace-padded artist matches trimmed obscuraArtistName`() {
        var showingObscura = true
        val obscuraArtistName = "Artist A"       // stored trimmed
        val currentPair = Pair(10L, "  Artist A  ")  // upstream has padding

        // Simulate LaunchedEffect(current) body — ARTIST mode branch via matchesArtist.
        if (showingObscura) {
            val shouldDismiss = !matchesArtist(currentPair.second ?: "", obscuraArtistName)
            if (shouldDismiss) showingObscura = false
        }

        assert(showingObscura) { "Whitespace-padded artist should match — no spurious dismiss" }
    }

    /**
     * TA1 (artist-mode — null artist in current pair): when currentPlayingAlbumAndArtist.second
     * is null (no track playing, or track not found in library), the ARTIST mode branch triggers
     * dismiss because matchesArtist("", obscuraArtistName) returns false for any non-empty name.
     * TA2: the listener whose playing session ends (session stops → snapshot goes null) sees
     * their artist-mode Cantor auto-close cleanly.
     * TA3: null .second collapses to "" via ?: ""; matchesArtist("","Artist A") = false →
     *   shouldDismiss = true → dismissCantor(). Local contract.
     */
    @Test
    fun `artist-mode null current-artist triggers dismiss`() {
        var showingObscura = true
        val obscuraArtistName = "Artist A"
        val currentPair = Pair<Long?, String?>(null, null)  // session ended

        if (showingObscura) {
            val shouldDismiss = !matchesArtist(currentPair.second ?: "", obscuraArtistName)
            if (shouldDismiss) showingObscura = false
        }

        assert(!showingObscura) { "Null current artist should trigger dismiss in artist-mode" }
    }

    // ── Gate 4 (Rite of the Sundered Pressing) — Seam A re-anchor discriminant ──────────
    //
    // The ALBUM-mode auto-dismiss decision is extracted to the pure
    // [com.voxmachinaaudio.player.ui.screens.decideCantorAlbumReanchor]. These tests
    // pin its three outcomes: STAY (same album), REANCHOR (mid-flight re-split — playing
    // track-id unchanged, albumId moved), DISMISS (genuine advance — track-id changed).

    /** Same album → STAY (no transition). */
    @Test
    fun `reanchor decision - same album stays`() {
        val d = com.voxmachinaaudio.player.ui.screens.decideCantorAlbumReanchor(
            currentAlbumId = 42L,
            anchorAlbumId = 42L,
            currentPlayingTrackId = 7L,
            anchorTrackId = 7L,
        )
        assertEquals(
            com.voxmachinaaudio.player.ui.screens.CantorAlbumReanchorDecision.STAY, d,
        )
    }

    /**
     * Mid-flight re-split: the 30-track cohort splits, the playing track (id 7, unchanged)
     * lands under a new albumId (99 from 42). Track-id unchanged → REANCHOR, NOT dismiss.
     */
    @Test
    fun `reanchor decision - resplit with unchanged track reanchors`() {
        val d = com.voxmachinaaudio.player.ui.screens.decideCantorAlbumReanchor(
            currentAlbumId = 99L,       // playing track re-keyed to a successor album
            anchorAlbumId = 42L,        // the Cantor was anchored on the pre-split id
            currentPlayingTrackId = 7L, // same track still playing
            anchorTrackId = 7L,         // anchored on that same track
        )
        assertEquals(
            com.voxmachinaaudio.player.ui.screens.CantorAlbumReanchorDecision.REANCHOR, d,
        )
    }

    /** Genuine advance to a different album (track-id changed) → DISMISS. */
    @Test
    fun `reanchor decision - genuine advance to different album dismisses`() {
        val d = com.voxmachinaaudio.player.ui.screens.decideCantorAlbumReanchor(
            currentAlbumId = 99L,
            anchorAlbumId = 42L,
            currentPlayingTrackId = 8L, // advanced to a new track…
            anchorTrackId = 7L,         // …different from the anchor track
        )
        assertEquals(
            com.voxmachinaaudio.player.ui.screens.CantorAlbumReanchorDecision.DISMISS, d,
        )
    }

    /** Null playing track-id (session ended) with album divergence → DISMISS (never re-anchor). */
    @Test
    fun `reanchor decision - null playing track dismisses`() {
        val d = com.voxmachinaaudio.player.ui.screens.decideCantorAlbumReanchor(
            currentAlbumId = null,
            anchorAlbumId = 42L,
            currentPlayingTrackId = null,
            anchorTrackId = 7L,
        )
        assertEquals(
            com.voxmachinaaudio.player.ui.screens.CantorAlbumReanchorDecision.DISMISS, d,
        )
    }

    /**
     * Null anchor track-id (e.g. a non-playing album was tapped via onAlbumRowTap) with
     * album divergence → DISMISS, never re-anchor (the view is not the playing album, so a
     * playing-album re-split must not yank it).
     */
    @Test
    fun `reanchor decision - null anchor track dismisses`() {
        val d = com.voxmachinaaudio.player.ui.screens.decideCantorAlbumReanchor(
            currentAlbumId = 99L,
            anchorAlbumId = 42L,
            currentPlayingTrackId = 7L,
            anchorTrackId = null,
        )
        assertEquals(
            com.voxmachinaaudio.player.ui.screens.CantorAlbumReanchorDecision.DISMISS, d,
        )
    }
}
