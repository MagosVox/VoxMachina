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

/**
 * The position the verse tracks:
 * the seek bar's display truth, with the verse's OWN hold through a seek.
 *
 * - **A live scrub** (D22): while the finger is on the seek bar the verse follows
 *   `dragProgress * duration`, the very value the bar's timestamp shows. (The machine follows
 *   it only in TRACKING; a listener who has scrolled the verse away keeps their place, S19.)
 * - **A seek** (a drag released, or a tap) the band is present to see: the verse HOLDS the seek's
 *   **target in milliseconds**, as the screen stamped it at dispatch (the record's
 *   `lastSeekTargetMs`; NOT recomputed from the fraction and the current duration, which inside the
 *   post-track-change window is still the previous track's), until the engine speaks. **Where the hold
 *   arms:** SYNCHRONOUSLY, in the same composition that first sees the new `seekSerial` (a latch on the
 *   serial, never on the slider's anchor and never in an effect: the slider releases its anchor on the
 *   first composition after a tap inside the USB zero window, and an effect-armed hold would show one
 *   frame of 0). It is released by (a) **convergence**, the engine within the slider's own
 *   tolerance of the target ([shouldReleaseAnchor] without its zero escape); (b) **a non-zero
 *   position report after an observed zero**: the USB generation-coherence gate pins the reported
 *   position to 0 for a window after a track change (section TR6(b)), and a seek tapped inside it
 *   must hold the target line through the zeros and let go when the gate opens; (c) a track
 *   change; (d) a scrub beginning. The slider's `progress < 0.005f` release (the engine reporting
 *   zero) is NOT inherited: it would send the verse to line 0 and back.
 * - **Why (b) needs a zero first.** "The first non-zero report" alone only proves the gate opened;
 *   read literally it would also end the hold on the stale pre-seek position the engine reports
 *   for the 10-100 ms between a seek's dispatch and the pacing loop's processing, and the verse
 *   would flash back to the old line before the new one. Convergence covers that lane.
 * - **A track change** drops the hold, and the position is **gated at 0 until the engine reports
 *   a position different from the one it showed at the change** (S10): on the Heretical lane
 *   the queue snapshot and the position have separate writers and no coherence token, so the new
 *   track's band could otherwise be built at the old track's tail and glide to line 0. A seek or
 *   a scrub lifts the gate (the listener has named a place). **The gate arms at the change, not at
 *   the band's birth**: the feed notes the displayed key when it sees it
 *   ([noteKey], from its read effect, which runs on the key change while the controls are hidden)
 *   and samples the engine there; a band born later (a slow read) finds the gate already armed and,
 *   if the engine has moved since, follows it from its first frame instead of opening on line 0.
 *   [advance] notes the key itself when nothing has, so the gate also holds for a caller with no effect.
 * - **Stale drag** (S6). The slider's drag handler is a `pointerInput(durationMs)`; a duration
 *   change mid-scrub restarts it without an `onDragCancel`, leaving the record `isDragging`
 *   forever (pre-existing). A drag observed across a track change is ignored until `dragSerial`
 *   moves (the next scrub's `beginDrag`) or the flag reads false. The slider is not touched.
 * - **The band comes and goes; the hold lives at screen level.** The verse's band exists only while
 *   shown AND while the controls are hidden: it goes with a toggle, and it goes with the zone when the
 *   controls are restored while the choice stays; a seek is made on the bar whether or not it
 *   does. [reset], which the feed calls on a toggle and at the restore edge, marks the next [advance] as a
 *   RESUME: the key gate is not applied (a band built mid-song must open on the engine's line, never on
 *   line 0). **A seek the band never saw** is one made between an ARMING EVENT (a key note, [noteKey]'s
 *   new-key branch, or a [reset]) and the band's first [advance] after it: a seek first
 *   observed on that first advance is UNSEEN whether the band was toggled away (a resume) or born late after
 *   a key note (a sticky advance whose slow read landed after the listener tapped the bar; the host's
 *   `key(displayed)` builds a fresh band on every key, so a late band is a new band). **The one piece of
 *   evidence an unseen seek's hold trusts is `engineMs == 0`, the USB zero window** (the
 *   verse reads no clock): it is held only while the engine is still
 *   reporting 0, and a hold still in force at a resume is kept only while the engine reports 0 too. A non-zero
 *   engine on that first advance is the engine speaking: the verse follows it, so a seek whose target the
 *   engine can no longer be expected to reach cannot pin the verse for the rest of the track. A seek the band
 *   saw happen (first observed on a later advance) keeps the rules above whatever the engine says. The resume
 *   alone lifts the key gate; a band born late after a key note still obeys it (X5).
 *
 * **Purity.** Plain fields, no Compose state, no clock: [advance] is called from composition with
 * values read from snapshot state, and [noteKey] from the feed's effect. Each transition is a function
 * of the inputs and is monotone, so a discarded composition attempt cannot change what a later one
 * decides, and calling [advance] twice with the same inputs returns the same position.
 */
internal class VerseSeekHold {
    private var knownTrackKey: String? = null
    private var handledSerial = 0
    private var holding = false
    private var sawZero = false
    private var targetMs = 0L
    private var targetProgress = 0f
    private var staleDragSerial: Int? = null
    private var awaitingReport = false
    private var engineAtChange = 0L
    private var resume = false

    /** False from an arming event (a key note, a [reset]) until the first [advance] after it. */
    private var advancedSinceArm = false

    /**
     * The band is going or coming: the next [advance] resumes, and a seek it first observes is one the band
     * never saw (see the class KDoc). Cheap and idempotent; the seek state is kept, only its trust is judged
     * at the resume.
     */
    fun reset() {
        resume = true
        // Deliberate belt-and-braces: [resume] already forces "unseen" on the next advance; kept so a later edit does not "fix" it into a seam.
        advancedSinceArm = false
    }

    /**
     * The displayed track is [trackKey]: on a key not yet known, consumes whatever seek was
     * pending on the old track (so a seek made on the NEW track while the band is absent carries a newer
     * serial and is seen as such), drops a live hold, arms the position gate at the engine's value now,
     * distrusts a drag left standing across the change, and arms the unseen-seek rule (a seek first
     * observed on the next [advance] is one the band never saw). A key already known does nothing, and
     * [engineMs] is not even read. The feed calls this from its read effect; [advance] calls it too.
     *
     * @param engineMs the engine-reported position, asked for only on a new key.
     */
    fun noteKey(trackKey: String, engineMs: () -> Long, seek: SeekDisplayReader) {
        if (trackKey == knownTrackKey) return
        val first = knownTrackKey == null
        knownTrackKey = trackKey
        // On the first key the flag already starts false; clearing it there is deliberate belt-and-braces, so a later edit does not "fix" it into a seam.
        advancedSinceArm = false // an arming event, first key and later keys alike
        if (!first) {
            // A track change consumes whatever seek was pending on the old track.
            handledSerial = seek.seekSerial
            holding = false
            sawZero = false
        }
        staleDragSerial = if (seek.isDragging && !first) seek.dragSerial else null
        awaitingReport = !first
        engineAtChange = engineMs()
    }

    /**
     * @param engineMs the engine-reported position.
     * @param durationMs the track duration, scaling a fraction to milliseconds (0 when unknown).
     * @param seek the facts of the seek-display record, read-only.
     * @return the position the verse follows, in ms.
     */
    fun advance(trackKey: String, engineMs: Long, durationMs: Long, seek: SeekDisplayReader): Long {
        val resumed = resume
        resume = false
        noteKey(trackKey, { engineMs }, seek)
        if (resumed) {
            awaitingReport = false // a band built mid-song opens on the engine's line, never line 0
            if (holding && engineMs != 0L) holding = false // the engine has spoken: follow it
        }
        // A seek first observed on the FIRST advance after an arming event (a key note or a reset) is one
        // the band never saw. Read here, then the flag is set before any return path below.
        val unseen = resumed || !advancedSinceArm
        advancedSinceArm = true
        val stale = staleDragSerial
        if (stale != null && (!seek.isDragging || seek.dragSerial != stale)) staleDragSerial = null
        val dragging = seek.isDragging && staleDragSerial == null

        val newSeek = seek.seekSerial != handledSerial
        if (newSeek) {
            handledSerial = seek.seekSerial
            // A seek the band was present for is always held; one it never saw (first observed on the band's
            // first advance after an arming event) only inside the zero window, the one evidence it can
            // still trust.
            if (!unseen || engineMs == 0L) {
                holding = true
                sawZero = engineMs == 0L
                targetMs = seek.lastSeekTargetMs
                targetProgress = seek.lastSeekTargetProgress
            } else {
                holding = false
            }
        }
        if ((newSeek && holding) || dragging) awaitingReport = false
        if (dragging) {
            // A scrub supersedes a held target (the slider drops its anchor at drag start); a
            // release observed mid-drag (a new seek) keeps the target it has just armed.
            if (!newSeek) holding = false
            return (seek.dragProgress * durationMs).toLong()
        }
        if (awaitingReport) {
            if (engineMs == engineAtChange) return 0L
            awaitingReport = false
        }
        if (holding) {
            if (engineMs == 0L) {
                sawZero = true
            } else if (sawZero || converged(engineMs, durationMs)) {
                holding = false
            }
        }
        return if (holding) targetMs else engineMs
    }

    /**
     * The slider's own convergence term, reused (not copied): [shouldReleaseAnchor] with its USB
     * zero-escape switched off, which is exactly `|progress - anchor| < 0.005f`.
     */
    private fun converged(engineMs: Long, durationMs: Long): Boolean =
        durationMs > 0L && shouldReleaseAnchor(engineMs.toFloat() / durationMs, targetProgress, hasCoherenceGateZero = false)
}
