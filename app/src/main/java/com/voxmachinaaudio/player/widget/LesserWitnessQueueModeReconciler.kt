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

package com.voxmachinaaudio.player.widget

import android.content.SharedPreferences
import android.util.Log
import com.voxmachinaaudio.player.engine.queue.RepeatMode
import com.voxmachinaaudio.player.engine.queue.ShuffleMode

/**
 * Queue-mode reconciler, extracted for testability.
 *
 * Owns the heretical-road shuffle/repeat widget reconciliation write path. Extracted from
 * [LesserWitnessController.reconcileQueueModes] so the field-write logic is testable without
 * constructing the full controller (which requires [android.content.Context] +
 * [com.voxmachinaaudio.player.engine.PlaybackEngine]).
 *
 * [LesserWitnessController.reconcileQueueModes] delegates here; all production code reaches
 * this path through the controller, not this class directly.
 *
 * Writes ONLY [LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL] and
 * [LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL]. Does NOT touch
 * [LesserWitnessRemoteViewsBuilder.PREF_KEY_IS_HERETICAL], title, or artist.
 *
 * @param prefs Widget shared-preferences bag — the same instance held by [LesserWitnessController].
 * @param onShadowUpdate Called after pref writes to propagate the new modes to the controller's
 *   [LesserWitnessController.lastShuffleMode]/[lastRepeatMode] shadow fields. In production
 *   this is a lambda that sets both `@Volatile` fields; in tests it is an in-memory map write.
 * @param onTriggerUpdate Called when pref writes complete and a full RemoteViews update should
 *   be dispatched. In production this is [LesserWitnessController.triggerFullUpdate]; in tests
 *   it is a counter increment.
 */
internal class LesserWitnessQueueModeReconciler(
    private val prefs: SharedPreferences,
    private val onShadowUpdate: (ShuffleMode, RepeatMode) -> Unit,
    private val onTriggerUpdate: () -> Unit,
) {
    private companion object {
        private const val TAG = "LesserWitness"
    }

    /**
     * Write the shuffle/repeat ordinals and shadows, then trigger a widget update.
     *
     * Reads [shuffle] and [repeat] from the live post-mutation
     * [com.voxmachinaaudio.player.engine.queue.QueueManager.snapshot] passed by the caller.
     * INV-A5: overwrites the [WidgetActionReceiver] optimistic echo within one update cycle.
     */
    fun reconcile(shuffle: ShuffleMode, repeat: RepeatMode) {
        prefs.edit()
            .putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_SHUFFLE_ORDINAL, shuffle.ordinal)
            .putInt(LesserWitnessRemoteViewsBuilder.PREF_KEY_REPEAT_ORDINAL, repeat.ordinal)
            .apply()
        onShadowUpdate(shuffle, repeat)
        Log.d(TAG, "QueueModeReconciler.reconcile: shuffle=$shuffle repeat=$repeat")
        onTriggerUpdate()
    }
}
