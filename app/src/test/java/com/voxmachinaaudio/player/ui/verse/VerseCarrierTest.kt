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

package com.voxmachinaaudio.player.ui.verse

import com.voxmachinaaudio.player.data.lyrics.LyricCarrier
import com.voxmachinaaudio.player.data.lyrics.LyricLine
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.Lyrics
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The pure half of the verse's carrier read (Rite of the Inscribed Verse, G3): the trigger guard
 * [VerseCarrierRead.decide], the network wall [VerseCarrierRead.eligible], and the render-time
 * derivation [VerseCarrierRead.derive] that discharges INV-IV-1. Lines come from
 * [VerseFixtures] (invented text), never from a real lyric.
 *
 * Attestations are per test (`Doctrine/test_attestation_charter.md`, TA1 / TA2 / TA3).
 */
class VerseCarrierTest {

    private val a = VerseTrackRef("content://media/external/audio/media/1", 1L)
    private val b = VerseTrackRef("content://media/external/audio/media/2", 2L)
    private val network = VerseTrackRef("https://music.example.invalid/rest/stream?id=77", 0L)

    private val readA = LyricRead(VerseFixtures.SYNCED_ADVERSARIAL, LyricCarrier.SIDECAR_LRC, null, null)
    private val readB = LyricRead(Lyrics.Unsynced(listOf(LyricLine(null, VerseFixtures.LINE_15))), LyricCarrier.ID3_USLT, null, null)

    /**
     * TA1 (what tested): [VerseCarrierRead.decide] over the observation table: a first sight of a
     *   library track FIRES; the same key again SKIPs (a seek, a re-announcement); a new key
     *   FIREs; a null observation SKIPs (S20); an id-0L track and an http(s) uri REFUSE (even
     *   with a library-looking id); a negative filesystem id FIREs.
     * TA2 (user-observable): lyrics are looked for exactly once per track the listener lands on, never
     *   again on a seek or a repaint, and never for a streamed track (no network traffic of the
     *   rite's own); a queue that blinks to nothing does not make the verse forget the track.
     * TA3 (semantics preserved): campaign section 4.8 as narrowed (a read per displayed key, judged against the
     *   key the one-entry record already answers, never against the last key merely observed) and INV-IV-5 / section 1 (no network, ruled).
     */
    @Test
    fun decide_firesOnNewKey_skipsSameKeyAndNull_refusesNetwork() {
        assertEquals(VerseCarrierRead.Decision.FIRE, VerseCarrierRead.decide(a, recordKey = null))
        assertEquals(VerseCarrierRead.Decision.SKIP, VerseCarrierRead.decide(a, recordKey = a.trackKey))
        assertEquals(VerseCarrierRead.Decision.FIRE, VerseCarrierRead.decide(b, recordKey = a.trackKey))
        assertEquals(VerseCarrierRead.Decision.SKIP, VerseCarrierRead.decide(null, recordKey = a.trackKey))
        assertEquals(VerseCarrierRead.Decision.SKIP, VerseCarrierRead.decide(null, recordKey = null))
        assertEquals(VerseCarrierRead.Decision.REFUSE, VerseCarrierRead.decide(network, recordKey = a.trackKey))
        assertEquals(VerseCarrierRead.Decision.REFUSE, VerseCarrierRead.decide(VerseTrackRef("https://x.invalid/a.flac", 5L), recordKey = null))
        assertEquals(VerseCarrierRead.Decision.REFUSE, VerseCarrierRead.decide(VerseTrackRef("content://picker/doc", 0L), recordKey = null))
        // A negative synthetic id (a filesystem song) is a real library row.
        assertEquals(VerseCarrierRead.Decision.FIRE, VerseCarrierRead.decide(VerseTrackRef("content://tree/doc/a.flac", -7L), recordKey = null))
    }

    /**
     * TA1 (what tested): [VerseCarrierRead.eligible] on id 0L, on `http://` / `HTTPS://` uris of any
     *   case with a non-zero id, and on a negative filesystem id.
     * TA2 (user-observable): a streamed track never makes the Engine touch the network for words, and a
     *   file the listener owns, however it was indexed, is read.
     * TA3 (semantics preserved): the id half agrees with `chartaLibraryCarrierEligible` for every id (Gate 5
     *   network sentinel; the ViewModel applies that very function, this package may not name it); INV-IV-5.
     */
    @Test
    fun eligible_wall() {
        assertFalse(VerseCarrierRead.eligible(VerseTrackRef("content://x", 0L)))
        assertFalse(VerseCarrierRead.eligible(VerseTrackRef("http://h/a", 9L)))
        assertFalse(VerseCarrierRead.eligible(VerseTrackRef("HTTPS://h/a", 9L)))
        assertTrue(VerseCarrierRead.eligible(VerseTrackRef("content://x", -3L)))
        assertTrue(VerseCarrierRead.eligible(a))
        // The id half is the ViewModel wall's own discriminator (R-P2-1: one predicate, not a fork).
        for (id in listOf(0L, -1L, 5L)) {
            assertEquals(
                com.voxmachinaaudio.player.ui.viewmodel.chartaLibraryCarrierEligible(id),
                VerseCarrierRead.eligible(VerseTrackRef("content://x", id)),
            )
        }
    }

    /**
     * TA1 (what tested): [VerseCarrierRead.derive] with the OLD track's answer and the NEW track's key
     *   returns Undetermined with a null read (S3), and with a matching answer returns Present with the
     *   same read instance; a matching null answer is Absent; no answer is Undetermined; a refused
     *   track is Absent at once even with no answer (nothing is in flight); no track is Absent.
     * TA2 (user-observable): skipping to the next song never shows the previous song's words under the
     *   new song's title, not for a frame, while the new song's own words are still being looked up.
     * TA3 (semantics preserved): INV-IV-1 discharged by the synchronous key guard, "never by
     *   key-sharing alone" (campaign section 6; the Charta trio comment on `produceState`).
     */
    @Test
    fun derive_oldAnswerWithNewKey_isUndetermined_neverTheOldRead() {
        val answerA = VerseAnswer(a.trackKey, readA)
        val stale = VerseCarrierRead.derive(b, answerA)
        assertEquals(VerseCarrierState.Undetermined, stale.carrier)
        assertNull(stale.read)

        val live = VerseCarrierRead.derive(a, answerA)
        assertEquals(VerseCarrierState.Present, live.carrier)
        assertSame(readA, live.read)

        assertEquals(VerseCarrierState.Absent, VerseCarrierRead.derive(b, VerseAnswer(b.trackKey, null)).carrier)
        assertEquals(VerseCarrierState.Undetermined, VerseCarrierRead.derive(b, null).carrier)
        assertEquals(VerseCarrierState.Absent, VerseCarrierRead.derive(network, null).carrier)
        assertEquals(VerseCarrierState.Absent, VerseCarrierRead.derive(network, VerseAnswer(a.trackKey, readA)).carrier)
        assertEquals(VerseCarrierState.Absent, VerseCarrierRead.derive(null, VerseAnswer(a.trackKey, readA)).carrier)
        assertNull(VerseCarrierRead.derive(null, VerseAnswer(a.trackKey, readA)).read)
        // The read is null unless Present, for every carrier state (the host trusts this).
        for (t in listOf(a, b, network, null)) for (ans in listOf(null, VerseAnswer(a.trackKey, readA), VerseAnswer(b.trackKey, readB), VerseAnswer(b.trackKey, null))) {
            val v = VerseCarrierRead.derive(t, ans)
            assertEquals("$t / $ans", v.carrier == VerseCarrierState.Present, v.read != null)
        }
    }
}
