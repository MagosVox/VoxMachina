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

package com.voxmachinaaudio.player.ui.dialogs

import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import com.voxmachinaaudio.player.common.CreedConsumedCause
import com.voxmachinaaudio.player.persistence.AnnexPinRetirementSweep
import com.voxmachinaaudio.player.ui.components.VoxDialogTitle
import com.voxmachinaaudio.player.ui.components.auramiteBorder
import com.voxmachinaaudio.player.ui.screens.annex.annexFormatDepthBits
import com.voxmachinaaudio.player.ui.screens.annex.annexFormatRateHz
import com.voxmachinaaudio.player.ui.theme.MatteBlack
import com.voxmachinaaudio.player.ui.theme.SoftWhite
import com.voxmachinaaudio.player.ui.theme.WarmWhiteAccent

/** The notice's title (Engine voice). */
internal const val PINS_RETIRED_NOTICE_TITLE = "Annex settings retired"

/**
 * The pins-retired notice body: which output settings the listener had fixed in
 * the Artificer's Annex, in the Engine's voice (number-neutral), and where the one output format of their choosing lives now.
 * [pins] are the sweep's records, exactly as stored: `"<BELLOWS_RECORD_TAG>:VID:PID:RATE_HZ"` and
 * `"<GAUGE_RECORD_TAG>:VID:PID:DEPTH_BITS"` (the value after the last colon; the tags are the sweep's own constants). The
 * values listed are exactly the stored ones; a record that does not parse is left out, and with none left the sentence
 * carries no parentheses. Pure.
 */
internal fun pinsRetiredNoticeBody(pins: Set<String>): String {
    val rates = sortedSetOf<Int>()
    val depths = sortedSetOf<Int>()
    for (record in pins) {
        val value = record.substringAfterLast(':').toIntOrNull() ?: continue
        when (record.substringBefore(':')) {
            AnnexPinRetirementSweep.BELLOWS_RECORD_TAG -> rates += value
            AnnexPinRetirementSweep.GAUGE_RECORD_TAG -> depths += value
        }
    }
    val values = rates.map(::annexFormatRateHz) + depths.map(::annexFormatDepthBits)
    val held = if (values.isEmpty()) "" else " (${values.joinToString(", ")})"
    return "The output format settings you had fixed in the Artificer's Annex$held no longer apply. " +
        "To hold one output format of your choosing, select the Wide policy and set its output beneath it."
}

/** Whether the pins-retired dialog is up: only while PINS_RETIRED heads the notice set (a legacy cause sorts first and takes the Toast). */
internal fun pinsRetiredNoticeShown(head: CreedConsumedCause?): Boolean = head == CreedConsumedCause.PINS_RETIRED

/**
 * The pins-retired notice, shown while [head] (the first cause of the persisted notice set) is
 * [CreedConsumedCause.PINS_RETIRED]. Dismiss-only, in the shell of
 * [QuietSurfaceDialog] (registry.D1: `AlertDialog` + [auramiteBorder] + [VoxDialogTitle]).
 *
 * Reads the stored pins ONCE per show ([readPins]) and renders after the read lands. [onAcknowledge] is the persisted
 * acknowledgement; it is called ONLY from [onDismiss]'s one funnel (the button and `onDismissRequest` - scrim tap and system
 * back - both route through it), never on show, so a process death while the dialog is up leaves the cause owed and it
 * is shown again. The Toast branch keeps skipping this cause, and a legacy cause sorts first, so the two vehicles never
 * compete for one cause.
 */
@Composable
internal fun PinsRetiredNoticeHost(
    head: CreedConsumedCause?,
    readPins: suspend () -> Set<String>,
    onAcknowledge: () -> Unit,
) {
    if (!pinsRetiredNoticeShown(head)) return
    var pins by remember(head) { mutableStateOf<Set<String>?>(null) }
    // A store failure never throws in composition and never acknowledges: the neutral body (no values) is shown instead.
    LaunchedEffect(head) {
        pins = try {
            readPins()
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            emptySet()
        }
    }
    val loaded = pins ?: return
    val onDismiss = onAcknowledge
    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = MatteBlack,
        modifier = Modifier.auramiteBorder(),
        title = { VoxDialogTitle(PINS_RETIRED_NOTICE_TITLE) },
        text = {
            Text(
                text = pinsRetiredNoticeBody(loaded),
                color = SoftWhite,
                style = MaterialTheme.typography.bodyMedium,
            )
        },
        confirmButton = {
            TextButton(onClick = onDismiss) {
                Text("Understood", color = WarmWhiteAccent)
            }
        },
    )
}
