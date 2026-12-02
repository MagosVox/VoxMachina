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

import com.voxmachinaaudio.player.data.lyrics.LyricRead

/*
 * The pure half of the verse's carrier read. Nothing here touches Compose, a ViewModel or a coroutine; the screen's
 * feed (ui/screens/NowPlayingVerseFeed.kt) runs the read and calls these functions to decide
 * WHETHER to read and WHAT the displayed track's carrier state is.
 */

/**
 * The displayed track as the carrier read sees it: its [trackKey] (the uri string, the identity
 * every Compose discriminator in `NowPlayingScreen` keys on, because network tracks all carry
 * id 0L) and its library [songId] (0L for a network track).
 */
internal data class VerseTrackRef(val trackKey: String, val songId: Long)

/**
 * A completed read: the [read] that [trackKey] answered. `null` = absent: a confirmed fact when the
 * answer was settled and recorded; for display only when it returned unsettled and the feed holds it
 * provisionally, to be read again on the next observation.
 */
internal class VerseAnswer(val trackKey: String, val read: LyricRead?)

/** What the feed hands the host: the carrier state and the read, null unless [VerseCarrierState.Present]. */
internal data class VerseCarrierView(val carrier: VerseCarrierState, val read: LyricRead?)

internal object VerseCarrierRead {

    /** What the trigger does with one observation of the displayed track. */
    enum class Decision {
        /** A new track: read it. */
        FIRE,

        /**
         * Nothing to do: the same track again (a seek, a re-announcement), or no track at all. A null
         * observation is SKIP (no read); whether the previous track's state is still SHOWN is the FEED's
         * decision, not this one's: it holds the previous track through a null observation only
         * while a queue with tracks exists; no queue means no track, and the carrier is Absent.
         */
        SKIP,

        /** Nothing lawful to read (a network track, a row-less track): the carrier is Absent without a read. */
        REFUSE,
    }

    /**
     * The trigger guard (a read per displayed key, only while the controls are
     * hidden; no network). A discriminator on the track key against the key the one-entry
     * RECORD already answers: [recordKey] is the record's key, or null when it holds nothing. A track the
     * record already answers is SKIP; an unsettled read is never recorded, so its key is still FIRE the
     * next time the screen asks.
     */
    fun decide(current: VerseTrackRef?, recordKey: String?): Decision = when {
        current == null -> Decision.SKIP
        current.trackKey == recordKey -> Decision.SKIP
        !eligible(current) -> Decision.REFUSE
        else -> Decision.FIRE
    }

    /**
     * A streamed track has no library row (sentinel id 0L, the same discriminator as
     * `chartaLibraryCarrierEligible`, which the ViewModel's read delegate applies as the last wall before
     * the facade; this package may not name the ViewModel, so the one-line discriminator is
     * restated here, not forked: it is the same sentinel) and no local file to read lyrics from; its uri
     * is an http(s) address. Both halves are checked: the id is what the facade resolves by, the uri
     * is what a future id-bearing network row would still be. Negative synthetic ids
     * (filesystem songs) are real library rows and pass.
     */
    fun eligible(track: VerseTrackRef): Boolean =
        track.songId != 0L && !isNetworkUri(track.trackKey)

    private fun isNetworkUri(uri: String): Boolean =
        uri.startsWith("http://", ignoreCase = true) || uri.startsWith("https://", ignoreCase = true)

    /**
     * The carrier state of the displayed [track], derived SYNCHRONOUSLY at render time from the
     * latest [answer] (discharged by this key guard, never by the read and the key
     * advancing together). An answer for another key is not an answer: the displayed track is
     * [VerseCarrierState.Undetermined] until its own read lands, and its lines are withheld.
     * A refused track is Absent at once (no read is in flight to wait for). An answer with no
     * read is Absent whether it was settled (the record) or returned unsettled (the feed's
     * provisional entry): once a read has RETURNED the chrome never holds on it; only a
     * read still in flight (no answer for this key yet) is Undetermined.
     */
    fun derive(track: VerseTrackRef?, answer: VerseAnswer?): VerseCarrierView = when {
        track == null -> ABSENT
        !eligible(track) -> ABSENT
        answer == null || answer.trackKey != track.trackKey -> UNDETERMINED
        answer.read == null -> ABSENT
        else -> VerseCarrierView(VerseCarrierState.Present, answer.read)
    }

    private val ABSENT = VerseCarrierView(VerseCarrierState.Absent, null)
    private val UNDETERMINED = VerseCarrierView(VerseCarrierState.Undetermined, null)
}
