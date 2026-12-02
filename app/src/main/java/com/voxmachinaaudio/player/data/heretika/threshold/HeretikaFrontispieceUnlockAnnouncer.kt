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

package com.voxmachinaaudio.player.data.heretika.threshold

import com.voxmachinaaudio.player.data.preferences.SanctumPreferenceStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.first

/**
 * Heretika Frontispiece summons announcer — fires a one-shot
 * `SharedFlow<Unit>` signal when the listener crosses the XXVII
 * dwell-sentinel (named for the Sanctum's old numeral; the Sanctum is now Entry XXXIV) for the first time on this device install.
 *
 * The UI (`CodexScreen`) collects the signal and delivers the paired
 * **toast + haptic** (the "rumble beat" — see [HeretikaCeremonialCopy.FRONTISPIECE_SUMMONS_TOAST]
 * for the toast string).
 *
 * ## Doctrinal frame — narrated modality
 *
 * This announcer ships **toast + haptic**, in deliberate divergence from
 * the shipping `AuguryUnlockAnnouncer` precedent which ships **toast only
 * (haptic stripped)**. The divergence rests on the **narrated-modality** doctrinal
 * frame:
 *
 * - The Augury announcer's design forbids *parallel redundant modalities both
 *   announcing one achievement* (toast says "you unlocked X"; tap says
 *   "you unlocked X" — classic dopamine-buzz gamification).
 * - The Heretika rumble beat is **narrated modality**: the haptic IS the
 *   rumble; the toast NAMES the rumble. One sensory event across two
 *   channels — sign-relationship, not parallel signs. The toast text
 *   ("The floor rumbles; a passage below beckons") describes what the
 *   listener's body just felt; without the haptic, the toast would be a
 *   false claim about a sensation the listener never had.
 *
 * **Scope-boundary clause:** the narrated-modality carve-out
 * applies ONLY when (a) the toast names a bodily sensation AND (b) the
 * toast would be a false claim without the haptic. Functional affordances
 * (tap-toggle), generic ceremonial announcements (e.g.
 * `AuguryUnlockAnnouncer.UNLOCK_TOAST`), and any toast whose text would
 * remain honest without the haptic are NOT covered by the carve-out and
 * remain bound by the Augury announcer's no-parallel-modality rule.
 *
 * **This class is NOT a haptic-precedent for sibling announcers.** A future
 * announcer cannot cite the toast+haptic shape here as license to ship
 * the same combination without independently re-satisfying conditions
 * (a) and (b) of the scope-boundary clause. The class-level KDoc is not a
 * general haptic permission; the carve-out is NON-TRANSFERABLE. Copy-paste
 * fabrication of this surface to a sibling without that re-satisfaction is a
 * doctrinal violation, not a derivation.
 *
 * **Floor-character honesty:** the honesty rests on **delivery**
 * (a rumble effect was issued to the haptic hardware), not on perceptual
 * quality. A weak-haptic device where the listener barely feels the rumble
 * does NOT break the honesty axiom — the toast is still true (a rumble
 * was delivered); it merely delivers the narrated modality at lower
 * fidelity.
 *
 * ## One-shot architecture
 *
 * Two distinct concerns, separated:
 *
 * - **Witness substrate:** the existing `sanctum_events` row with
 *   `axis='one_shot' value='codex_xxvii_read'` — written by
 *   `SanctumWriter.recordCodexXxviiRead()` at the dwell-sentinel
 *   transition. Permanent record that the XXVII read-sentinel fired; consumed by future
 *   Memoriae Sacrae provenance.
 * - **Announce guard:** [SanctumPreferenceStore.heretikaSummonsAnnounced]
 *   — set by [checkAndAnnounce] at the first call where the guard reads
 *   `false`. Persists across process death; one-shot per device install.
 *
 * The architecture mirrors `AuguryUnlockAnnouncer` exactly. Future
 * Memoriae Sacrae reads the row for "first Heretika beckoning on {date}";
 * the preference governs whether the announce actually delivered.
 *
 * **Persist-first trade-off:** the preference is set BEFORE the
 * `SharedFlow` emit. Process death between the persist and the emit
 * leaves the preference set (announce-already-fired) without the
 * listener having seen the toast. This is the Augury-precedent
 * trade-off — persist-first guarantees no double-fire across re-launch,
 * at the cost of a narrow listener-loss window.
 *
 * ## Lifecycle / DI
 *
 * **Single instance held by MainActivity** (Vox manual-DI pattern; no
 * Hilt in the codebase). The same instance MUST be reachable from both
 * the writer-side fire site (the `onXxviiRead` lambda's post-true branch)
 * and the UI-side flow collector (`CodexScreen` LaunchedEffect on
 * [announcementSignal]).
 *
 * **DO NOT replicate the Augury two-site-instantiation pattern**
 * (`MainActivity:3060` for `maybeRunInstallFixup` + `:7021` for runtime).
 * That works for Augury only because the install-fixup instance never
 * calls `checkAndAnnounce()` — its `SharedFlow` is never read. The
 * Heretika rumble beat has no install-fixup analog; splitting the
 * SharedFlow across instances loses the emit.
 */
public class HeretikaFrontispieceUnlockAnnouncer(
    private val preferenceStore: SanctumPreferenceStore,
) {

    private val _announcementSignal =
        MutableSharedFlow<Unit>(replay = 0, extraBufferCapacity = 1)

    /**
     * One-shot announcement signal. Emits a single [Unit] on the first
     * invocation of [checkAndAnnounce] after which the preference guard
     * is not yet set.
     *
     * **UI consumption:** collect with a `LaunchedEffect` that responds
     * to each emission by firing
     * [HeretikaCeremonialCopy.FRONTISPIECE_SUMMONS_TOAST] as a Toast AND
     * delivering the haptic rumble.
     *
     * Both must fire — neither alone. The toast is the authoritative
     * signal (posted to WindowManager before the haptic call); the
     * haptic is the narrated sensation the toast names.
     */
    public val announcementSignal: Flow<Unit> = _announcementSignal.asSharedFlow()

    /**
     * Fire the announcement if the one-shot preference is not yet set.
     *
     * Called by `MainActivity`'s `onXxviiRead` lambda on the post-true
     * branch (i.e., when [com.voxmachinaaudio.player.data.sanctum.SanctumWriter.recordCodexXxviiRead]
     * returned `true` — row was newly inserted by that call).
     *
     * **Persist-first ordering:** the preference write commits BEFORE the
     * SharedFlow emit. Process death between the two leaves the
     * preference set without the listener seeing the toast — the
     * accepted Augury-precedent trade-off.
     */
    public suspend fun checkAndAnnounce() {
        val alreadyAnnounced = preferenceStore.heretikaSummonsAnnounced.first()
        if (alreadyAnnounced) return

        // Set the one-shot flag before emitting — guarantees no double-fire
        // across re-launch even if the emit is lost to process death.
        preferenceStore.setHeretikaSummonsAnnounced(value = true)

        _announcementSignal.tryEmit(Unit)
    }
}
