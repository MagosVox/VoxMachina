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

package com.voxmachinaaudio.player.ui.screens

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.voxmachinaaudio.player.data.lyrics.LyricRead
import com.voxmachinaaudio.player.data.lyrics.LyricReadAnswer
import com.voxmachinaaudio.player.ui.verse.VerseAnswer
import com.voxmachinaaudio.player.ui.verse.VerseCarrierRead
import com.voxmachinaaudio.player.ui.verse.VerseCarrierState
import com.voxmachinaaudio.player.ui.verse.VerseCarrierView
import com.voxmachinaaudio.player.ui.verse.VerseFeed
import com.voxmachinaaudio.player.ui.verse.VerseTrackRef
import com.voxmachinaaudio.player.ui.viewmodel.PlaybackViewModel
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Where the listener's two verse choices and the one carrier record live:
 * the ViewModel in production ([ViewModelVerseFlagStore]), a fake in the JVM tests.
 * Reads are Compose-state reads.
 */
internal interface VerseFlagStore {
    /** The sticky verse choice: it ends only with the process; a controls restore leaves it alone. */
    val isVerseShown: Boolean

    /** The track the source swap was last set for, or null (S13: stored WITH its track). */
    val lyricAltTrackKey: String?

    /**
     * The single-entry carrier record (B2): the last SETTLED read, `(trackKey, read-or-null)`, Present or
     * Absent only (an unsettled answer, like Undetermined, is never stored). It outlives the controls, the
     * screen and the Activity, so a re-collapse on the same track shows its control at once. Inert: nothing
     * runs on its behalf.
     */
    val record: VerseAnswer?

    fun toggleVerse()
    fun toggleAlt(trackKey: String)

    /** The displayed track is now [trackKey]: a swap choice for any other track is dropped. */
    fun retainAltFor(trackKey: String?)

    /** Replaces the single entry. */
    fun writeRecord(answer: VerseAnswer)
}

/**
 * The ViewModel-backed [VerseFlagStore]: the readers are lambdas over the flows the screen collects
 * ONLY while the controls are hidden (a null collection reads as the cleared state).
 */
internal class ViewModelVerseFlagStore(
    private val viewModel: PlaybackViewModel,
    private val shown: () -> Boolean,
    private val altKey: () -> String?,
    private val recordOf: () -> VerseAnswer?,
) : VerseFlagStore {
    override val isVerseShown: Boolean get() = shown()
    override val lyricAltTrackKey: String? get() = altKey()
    override val record: VerseAnswer? get() = recordOf()
    override fun toggleVerse() = viewModel.toggleVerseShown()
    override fun toggleAlt(trackKey: String) = viewModel.toggleLyricAlt(trackKey)
    override fun retainAltFor(trackKey: String?) = viewModel.retainLyricAltFor(trackKey)
    override fun writeRecord(answer: VerseAnswer) = viewModel.recordLyricAnswer(answer)
}

/**
 * The production [VerseFeed], built for the standalone screen when no
 * harness feed is supplied. The seek-display record is the SCREEN's (a screen-level `remember` beside the
 * feed, handed in as its read-only face), so the position and the release count cannot be built outside the
 * screen. The feed lives in `ui/screens`, not `ui/verse`, so nothing under `ui/verse/` can name the
 * ViewModel or a seek (INV-IV-6).
 *
 * **Every source is injected** (a state, a lambda, a store): the displayed track, the engine track key,
 * position and duration, the flags and record, the lyric reader. Every getter reads Compose state at call
 * time, so a position tick invalidates the band slot's scope and nothing above it.
 *
 * **INV-IV-1 (the displayed track's words only), render-time.** [carrier] and [read] are derived
 * synchronously from the displayed track and the answer for it, and an answer for another key is not an
 * answer ([VerseCarrierRead.derive]): the old track's lines cannot outlive the frame in which the key
 * changed, whatever the asynchronous read is doing. This one key test is the whole guard (a burst of skips
 * can finish its reads in any order and the last key's answer is the one shown). **The key is the DISPLAYED
 * track's** (`displayedCurrent`, the staged rebind the art and title obey), not the engine's snapshot, which
 * can lead it during a manual-skip settle.
 *
 * **The read.** [ensureRead] is launched by the screen per (displayed key, collapsed): it returns at once
 * when the record already answers this key, else reads. **A read begun on the listener's call finishes
 * once into the record**: an un-collapse or a key change does not cancel it,
 * so a re-collapse on the same track is instant once the record is there; a re-collapse while a read is still
 * in flight may start a second read, a file cost only, never a visible one (the listing itself is single-flight
 * in the facade).
 * The finished write is **guarded by the key** read at write time: a result for a key that is no longer
 * displayed is discarded, so a burst of skips can never overwrite the entry of the track now on screen.
 * A refused track (network, id 0L, picker-opened files with no library row) is Absent without a read.
 * **A SETTLED answer is a fact and is written** (Present or Absent). **An UNSETTLED answer is not**
 * (the sidecar leg timed out or could not look, the row read failed, or no manager was bound): it is
 * shown now, as it answered, through the feed's own provisional entry, seamless: its read (the embedded
 * text) as Present, its absence as Absent for display (once a read has returned, the chrome never
 * holds on it); only a read still IN FLIGHT is Undetermined and holds the chrome while the verse is shown.
 * Nothing unsettled is cached, and the next collapse or key re-observation reads again (the folder listing
 * will by then have populated the per-parent slot, so the retry is warm). A failed read is unsettled (a
 * guess is never cached). A null
 * observation holds the previous key's state (S20), but only while a queue with tracks exists (X7/X11): no
 * queue means no track, and the carrier is Absent. There is NO settle delay (B1): a burst costs file opens, not a battery
 * term, and a delay would only put blank chrome in front of every ordinary advance.
 *
 * **The position.** The hold's gate is armed here at the key change ([ensureRead] notes the key), not
 * when the band is born (X5). While the ENGINE's track is not the displayed one (a manual skip: the pager
 * has not rebound, the engine already publishes the new track's coerced-0 position) the position FREEZES at
 * the last value seen for the displayed key, so the old track's band does not glide toward line 0.
 * When the controls are RESTORED the band goes with the zone while the choice stays, and the screen's
 * composable calls [onRestoreEdge] on that falling edge: the next collapse's band RESUMES, so a seek made on the
 * bar while the controls were showing is one it never saw, trusted only in the zero window, never
 * pinned on a line the engine has passed.
 *
 * **Dormancy.** The feed does nothing while the
 * transport controls are shown. [isAwake] is the standalone screen's collapsed state: asleep, every
 * getter answers its quiet value (Undetermined, no read, no position work) and no read is launched (the
 * screen launches it only while collapsed). Position and seek sources are lambdas over the screen's OWN
 * existing states, read lazily by the band alone (and once per new key by [ensureRead]): nothing here
 * collects a position, owns a flow or a scope.
 */
internal class NowPlayingVerseFeed(
    private val displayedTrack: State<VerseTrackRef?>,
    /** True while a queue with at least one track exists: a null displayed track is held (S20) only then (X7/X11). */
    private val hasQueue: () -> Boolean,
    /** The ENGINE's current track key (the queue snapshot's), or null; used only to freeze the position. */
    private val engineTrackKey: () -> String?,
    private val isAwake: () -> Boolean,
    private val engineMs: () -> Long,
    private val durationMs: () -> Long,
    private val flags: VerseFlagStore,
    private val seekDisplay: SeekDisplayReader,
    private val readLyrics: suspend (Long) -> LyricReadAnswer,
) : VerseFeed {

    private val hold = VerseSeekHold()
    private var held by mutableStateOf<VerseTrackRef?>(null)

    /**
     * The last RETURNED but unsettled answer for the CURRENT key, Present or Absent as it returned:
     * never in the record, replaced by the next settled write, and CLEARED when the feed turns to another key,
     * so a return to that track is in flight again (Undetermined, the chrome held) until its re-read
     * answers, never a stale Absent that blinks back to Present.
     */
    private var provisional by mutableStateOf<VerseAnswer?>(null)

    private var lastPositionKey: String? = null
    private var lastPositionMs = 0L

    /** The displayed track, holding the previous one through a null observation (S20) while a queue with tracks exists (X7/X11). */
    private fun ref(): VerseTrackRef? = displayedTrack.value ?: held?.takeIf { hasQueue() }

    private fun view(): VerseCarrierView {
        val track = ref()
        val answer = flags.record?.takeIf { it.trackKey == track?.trackKey } ?: provisional
        return VerseCarrierRead.derive(track, answer)
    }

    override val trackKey: String get() = if (isAwake()) ref()?.trackKey ?: "" else ""
    override val carrier: VerseCarrierState get() = if (isAwake()) view().carrier else VerseCarrierState.Undetermined
    override val read: LyricRead? get() = if (isAwake()) view().read else null
    override val isVerseShown: Boolean get() = isAwake() && flags.isVerseShown
    override val lyricAltShown: Boolean
        get() = isAwake() && (ref()?.trackKey?.let { it == flags.lyricAltTrackKey } ?: false)

    /** Read by the band alone; asleep it is not read, and answers 0 without touching the engine's state. */
    override val positionMs: Long
        get() {
            if (!isAwake()) return 0L
            val key = ref()?.trackKey ?: return engineMs()
            val engineKey = engineTrackKey()
            if (engineKey != null && engineKey != key) {
                // The engine already speaks of another track (a manual skip not yet rebound): its position is
                // not this track's. Hold the last value seen for the displayed key.
                return if (lastPositionKey == key) lastPositionMs else 0L
            }
            val position = hold.advance(key, engineMs(), durationMs(), seekDisplay)
            lastPositionKey = key
            lastPositionMs = position
            return position
        }

    override val seekReleaseCount: Int get() = seekDisplay.seekSerial

    override fun onToggleVerse() {
        hold.reset() // the band appears or goes: its position truth resumes from the engine
        flags.toggleVerse()
    }

    override fun onToggleAlt() {
        ref()?.let { flags.toggleAlt(it.trackKey) }
    }

    /**
     * The controls were restored (the screen's collapsed flag fell): the band is gone with the zone while
     * the verse choice stays, so only the position hold is reset. The next collapse's first advance is then a
     * RESUME, and a seek made on the bar in between is one the band never saw (trusted only while the engine
     * reports 0), never pinned on a line the engine has passed. Touches no flag; called by
     * [rememberNowPlayingVerseFeed]'s effect on the falling edge.
     */
    fun onRestoreEdge() {
        hold.reset()
    }

    /**
     * The carrier read for [observed], the displayed track (null: nothing displayed). Called by the
     * screen's effect, keyed on (displayed key, collapsed), only while collapsed. It first notes the key
     * with the position hold (X5, once per new key), then returns at once when the record already answers
     * this key (re-collapse, navigate away and back, a recreated Activity) or when the track is refused
     * (the derivation makes it Absent without a read).
     *
     * **It finishes what it began** (X1): the read and its key-guarded write run in [NonCancellable], so an
     * un-collapse or a key change that cancels the calling effect does not discard a file the Engine has
     * already opened; the answer lands once in the record (or, unsettled, in the provisional entry) and
     * the next call for that key returns at once. The write guard reads the CURRENT displayed key at write
     * time, which keeps a superseded key's answer out.
     */
    suspend fun ensureRead(observed: VerseTrackRef?) {
        if (observed != null) {
            held = observed
            flags.retainAltFor(observed.trackKey)
            hold.noteKey(observed.trackKey, engineMs, seekDisplay)
            // A returned answer stands only for the key it answered; turned to another key (refused or
            // not), the feed drops it, so a return to that track is in flight until its re-read lands.
            if (provisional?.trackKey != observed.trackKey) provisional = null
        }
        if (VerseCarrierRead.decide(observed, flags.record?.trackKey) != VerseCarrierRead.Decision.FIRE) return
        val track = checkNotNull(observed)
        withContext(NonCancellable) {
            val answer = try {
                readLyrics(track.songId)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                LyricReadAnswer(null, settled = false) // a failed read is not a fact: never cached
            }
            if (ref()?.trackKey != track.trackKey) return@withContext
            if (answer.settled) {
                provisional = null
                flags.writeRecord(VerseAnswer(track.trackKey, answer.read))
            } else {
                provisional = VerseAnswer(track.trackKey, answer.read) // as it returned, Present or Absent, cached nowhere
            }
        }
    }
}

/**
 * Builds the production feed for [viewModel] and, **only while [collapsed]**, reads the carrier of the
 * displayed track. Standalone screen only (the caller never invokes it for the embedded pane,
 * INV-RT-7, S16): no read can run in the pane because no feed exists there.
 *
 * **Inop until called upon.** While the controls are shown there is no read, no collector, no
 * snapshot subscription: the VM flags and the record are collected only while collapsed, and the
 * read effect returns at once when not collapsed. The engine position and duration are NOT collected
 * here (and nothing is a `snapshotFlow`): the caller passes lambdas over the states the screen
 * already holds for the seek bar, and only the band reads them.
 *
 * **The key source** is the displayed track, a State derived from the lifecycle-gated queue snapshot
 * the screen already collects (STARTED), exactly as the Charta trio does; no gate stricter than STARTED,
 * so a split-screen window keeps its control. At screen-off the key freezes; at resume one read.
 *
 * @param displayedTrack the displayed track's key and id (a derived state over `displayedCurrent`).
 * @param hasQueue whether a queue with at least one track exists (a null displayed track is held only while it
 *   does, X7; a null snapshot and an emptied one are both "no queue", X11).
 * @param engineTrackKey the engine's current track key (freezes the position while it differs).
 * @param collapsed `embeddedAwareCollapsed` of the standalone screen.
 * @param seekDisplay the screen's seek-display record (read-only face).
 */
@Composable
internal fun rememberNowPlayingVerseFeed(
    viewModel: PlaybackViewModel,
    displayedTrack: State<VerseTrackRef?>,
    hasQueue: () -> Boolean,
    engineTrackKey: () -> String?,
    collapsed: Boolean,
    engineMs: () -> Long,
    durationMs: () -> Long,
    seekDisplay: SeekDisplayReader,
): NowPlayingVerseFeed {
    val shown = if (collapsed) viewModel.isVerseShown.collectAsStateWithLifecycle() else null
    val altKey = if (collapsed) viewModel.lyricAltTrackKey.collectAsStateWithLifecycle() else null
    val record = if (collapsed) viewModel.lyricRecord.collectAsStateWithLifecycle() else null
    val shownNow = rememberUpdatedState(shown)
    val altKeyNow = rememberUpdatedState(altKey)
    val recordNow = rememberUpdatedState(record)
    val awake = rememberUpdatedState(collapsed)
    val hasQueueNow = rememberUpdatedState(hasQueue)
    val engineKeyNow = rememberUpdatedState(engineTrackKey)
    val engineNow = rememberUpdatedState(engineMs)
    val durationNow = rememberUpdatedState(durationMs)
    val feed = remember(viewModel, displayedTrack, seekDisplay) {
        NowPlayingVerseFeed(
            displayedTrack = displayedTrack,
            hasQueue = { hasQueueNow.value() },
            engineTrackKey = { engineKeyNow.value() },
            isAwake = { awake.value },
            engineMs = { engineNow.value() },
            durationMs = { durationNow.value() },
            flags = ViewModelVerseFlagStore(
                viewModel,
                shown = { shownNow.value?.value ?: false },
                altKey = { altKeyNow.value?.value },
                recordOf = { recordNow.value?.value },
            ),
            seekDisplay = seekDisplay,
            readLyrics = viewModel::readLyrics,
        )
    }
    // The carrier read runs only while the controls are hidden. The trigger key is (displayed key,
    // collapsed); standalone only, so (trackKey, collapsed, !embedded) in full. An un-collapse or a key
    // change ends the effect, but a read it has begun FINISHES once into the ViewModel's one-entry record,
    // so a re-collapse on the same track needs no read and shows its control at once.
    val track = displayedTrack.value
    LaunchedEffect(track?.trackKey, collapsed) {
        if (collapsed) feed.ensureRead(track)
    }
    // The restore edge resets the position hold and nothing else, as an effect keyed on
    // the flag alone, which fires on the frame the controls come back, strictly before any later collapse composes
    // a band (whose first advance runs in composition), with no remembered previous value to carry.
    LaunchedEffect(collapsed) {
        if (!collapsed) feed.onRestoreEdge()
    }
    return feed
}
