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

import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricLine
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import com.voxmachinaaudio.player.ui.verse.VerseAnswer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * The verse's two ViewModel-held choices and the lyric read delegate (Rite of the Inscribed Verse,
 * G3; campaign sections 4.5.1, 4.7 as amended by POSE-7): `isVerseShown` (sticky; it ends only with
 * the process, a controls restore leaves it alone), `lyricAltTrackKey` (the swap, stored with its
 * track, cleared on a track change only), and [PlaybackViewModel.readLyrics] (the network wall before
 * the facade).
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
@OptIn(ExperimentalCoroutinesApi::class)
class PlaybackViewModelVerseStateTest {

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
    }

    @After
    fun tearDown() {
        Dispatchers.resetMain()
    }

    /**
     * TA1 (what tested): `toggleVerseShown` flips the flag; a track change (`retainLyricAltFor` with a new
     *   key, the call the feed makes on every displayed-track change) leaves it set (S1); a controls round trip
     *   (`setPlayerLevel(PlayerLevel.NORMAL)`, then `setPlayerLevel(PlayerLevel.COLLAPSED)`) leaves it set (POSE-7), and so does a repeated
     *   `setPlayerLevel(PlayerLevel.NORMAL)`; `setPlayerLevel(PlayerLevel.COLLAPSED)` never sets it; a second `toggleVerseShown`, the only
     *   writer, turns it off, and a round trip after that does not turn it back on.
     * TA2 (user-observable): the lyric view, once opened, stays open from song to song, and is still open when the
     *   listener shows the transport controls and hides them again, even on a song that has no words; only the
     *   lyric control itself closes it.
     * TA3 (semantics preserved): Q3 "Ah. Sticky then." (campaign section 9.3); POSE-7 (the Regent 2026-10-21,
     *   "users expect the lyrics toggle to be sticky"), amending section 4.7's last paragraph: the choice ends only
     *   with the process; S1 (the brief's per-track clear of `isVerseShown` is struck). NOT covered: the process
     *   end itself (a fresh VM starts false, the first assertion) and what the screen composes on it (the host rows).
     */
    @Test
    fun isVerseShown_stickyAcrossTracks_andAcrossAControlsRoundTrip() {
        val vm = PlaybackViewModel()
        assertFalse(vm.isVerseShown.value)
        vm.setPlayerLevel(PlayerLevel.COLLAPSED)
        assertFalse(vm.isVerseShown.value)
        vm.toggleVerseShown()
        assertTrue(vm.isVerseShown.value)
        vm.retainLyricAltFor("content://media/2")
        vm.retainLyricAltFor("content://media/3")
        assertTrue("sticky across track changes", vm.isVerseShown.value)
        vm.setPlayerLevel(PlayerLevel.NORMAL)
        assertTrue("the restore leaves the choice alone (POSE-7)", vm.isVerseShown.value)
        vm.setPlayerLevel(PlayerLevel.COLLAPSED)
        assertTrue("the next collapse finds it still on, no tap", vm.isVerseShown.value)
        vm.setPlayerLevel(PlayerLevel.NORMAL)
        vm.setPlayerLevel(PlayerLevel.NORMAL)
        assertTrue("a repeated restore is as harmless", vm.isVerseShown.value)
        vm.toggleVerseShown()
        assertFalse("the only writer turns it off", vm.isVerseShown.value)
        vm.setPlayerLevel(PlayerLevel.NORMAL)
        vm.setPlayerLevel(PlayerLevel.COLLAPSED)
        assertFalse("a round trip does not turn it on either", vm.isVerseShown.value)
    }

    /**
     * TA1 (what tested): `toggleLyricAlt(a)` stores key a; toggling again clears it; `retainLyricAltFor(b)` clears
     *   a swap set for a; coming back to a does not resurrect it; `retainLyricAltFor(a)` while it is set for a keeps it;
     *   a controls round trip (`setPlayerLevel(PlayerLevel.NORMAL)`, then true) leaves it set (POSE-7: untouched by a restore);
     *   `retainLyricAltFor(b)` after the round trip still clears it (the unchanged rule).
     * TA2 (user-observable): choosing the other lyric source applies to this song only; the next song, and this
     *   song when it returns, open on their own first source; showing and hiding the controls on the same song keeps
     *   the choice.
     * TA3 (semantics preserved): section 4.5.1 (cleared on every track change; one value, no per-folder memory);
     *   S13 (stored with the track it was set for); POSE-7 (the per-track swap keeps today's rule: cleared on a track
     *   change via `retainLyricAltFor`, untouched by a restore). NOT covered: the feed's call of `retainLyricAltFor`
     *   on a track change (`NowPlayingVerseFeedTest`).
     */
    @Test
    fun lyricAlt_isPerTrack_clearedOnChangeOnly() {
        val vm = PlaybackViewModel()
        vm.toggleLyricAlt("A")
        assertEquals("A", vm.lyricAltTrackKey.value)
        vm.toggleLyricAlt("A")
        assertNull(vm.lyricAltTrackKey.value)
        vm.toggleLyricAlt("A")
        vm.retainLyricAltFor("A")
        assertEquals("A", vm.lyricAltTrackKey.value)
        vm.retainLyricAltFor("B")
        assertNull(vm.lyricAltTrackKey.value)
        vm.retainLyricAltFor("A")
        assertNull("A to B to A does not resurrect the swap", vm.lyricAltTrackKey.value)
        vm.toggleLyricAlt("A")
        vm.setPlayerLevel(PlayerLevel.NORMAL)
        assertEquals("the restore leaves the swap alone (POSE-7)", "A", vm.lyricAltTrackKey.value)
        vm.setPlayerLevel(PlayerLevel.COLLAPSED)
        assertEquals("A", vm.lyricAltTrackKey.value)
        vm.retainLyricAltFor("B")
        assertNull("a track change still clears it", vm.lyricAltTrackKey.value)
    }

    /**
     * TA1 (what tested): `readLyrics(0L)` answers a SETTLED empty answer WITHOUT calling the installed reader (the
     *   network wall); a library id reaches the reader and its answer is returned as is; a settled null reader
     *   result is a settled empty answer; with no reader installed and no manager bound the answer is an UNSETTLED
     *   empty one (X2: an unbound manager is not a confirmed absence).
     * TA2 (user-observable): a streamed track is never looked up for words; a local track is; and a song played
     *   before the library service is ready is looked at again once it is, instead of being written off.
     * TA3 (semantics preserved): INV-IV-5 / section 1 (no network, ruled); the `chartaProvenance` delegate call
     *   shape; X2 (Sc-F9: null from an unbound manager is unsettled).
     */
    @Test
    fun readLyrics_wallsId0_thenDelegates() = runTest {
        val vm = PlaybackViewModel()
        val called = mutableListOf<Long>()
        val record = LyricRead(Lyrics.Unsynced(listOf(LyricLine(null, "line"))), LyricCarrier.ID3_USLT, null, null)
        vm.bindLyricReaderForTest { id -> called += id; LyricReadAnswer(if (id == 5L) record else null, settled = true) }
        assertEquals(LyricReadAnswer(null, settled = true), vm.readLyrics(0L))
        assertTrue(called.isEmpty())
        assertSame(record, vm.readLyrics(5L).read)
        assertEquals(LyricReadAnswer(null, settled = true), vm.readLyrics(6L))
        assertEquals(listOf(5L, 6L), called)
        vm.bindLyricReaderForTest(null)
        assertEquals("no manager bound: unsettled, never confirmed absent", LyricReadAnswer(null, settled = false), vm.readLyrics(5L))
    }

    /**
     * TA1 (what tested): the one-entry carrier record starts empty; `recordLyricAnswer` replaces the single
     *   entry (a second write for another key leaves only that one); a controls round trip (`setPlayerLevel(PlayerLevel.NORMAL)`,
     *   then true) does not clear it: nothing but a write replaces it.
     * TA2 (user-observable): the control for a song that has words is still there the moment you go ambient
     *   again, without the Engine reading the file a second time.
     * TA3 (semantics preserved): the battery seat's B2 (a VM-held single-entry record, Present or Absent only,
     *   outliving the controls and the screen); the dormancy lock "VM Booleans and one inert record".
     */
    @Test
    fun lyricRecord_isOneEntry_survivesARestore() {
        val vm = PlaybackViewModel()
        assertNull(vm.lyricRecord.value)
        val record = LyricRead(Lyrics.Unsynced(listOf(LyricLine(null, "line"))), LyricCarrier.ID3_USLT, null, null)
        val first = VerseAnswer("content://media/1", record)
        vm.recordLyricAnswer(first)
        assertSame(first, vm.lyricRecord.value)
        val second = VerseAnswer("content://media/2", null)
        vm.recordLyricAnswer(second)
        assertSame(second, vm.lyricRecord.value)
        vm.setPlayerLevel(PlayerLevel.NORMAL)
        vm.setPlayerLevel(PlayerLevel.COLLAPSED)
        assertSame("the record is not session state", second, vm.lyricRecord.value)
    }
}
