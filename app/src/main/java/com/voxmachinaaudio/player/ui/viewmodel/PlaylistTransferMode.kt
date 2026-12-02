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

/**
 * The kinds of card on the Playlists tab. [ROOTED] is a folder-rooted playlist:
 * the manual card's twin, with the same controls, selectable in the export mode only while it has members.
 */
enum class PlaylistCardKind { MANUAL, ROOTED, BIT_PERFECT, AUGURY }

/** Every interactive control a Playlists-tab card carries. Not every kind has every control. */
enum class PlaylistCardControl {
    /** The card's body tap. */
    TAP,

    /**
     * The card's long-press. In the export mode it toggles the selection; out of the mode it carries no action of
     * its own (the card's long-press lifts it, and that is [DRAG]'s).
     */
    LONG_PRESS,
    PLAY,
    SHUFFLE,

    /** A manual card's ghost warning glyph (the triangle beside the name) and its popup. */
    GHOST_WARNING,

    /** The BIT-PERFECT card's Populate button. */
    POPULATE,

    /** The BIT-PERFECT card's Clear button. */
    CLEAR,

    /** The Augury shelf's disclosure toggle. */
    DISCLOSURE_TOGGLE,

    /**
     * A manual or folder card's reorder: the leading drag handle and the body long-press
     * that lift the card. Out of the mode a card is moved among its own group's cards only.
     */
    DRAG,

    /**
     * A manual or folder card's end-to-start swipe, which raises the delete confirmation.
     */
    SWIPE,
}

/** What a card control does right now. */
enum class ControlRole {
    /** Behaves as at rest. */
    NORMAL,

    /** The control's action is replaced by toggling the card's selection (a manual or folder card's tap and long-press, in the mode). */
    SELECTION_TOGGLE,

    /**
     * Disabled, and never given a swallowing `onClick = {}`. On a SELECTABLE card (a manual card, or a rooted
     * card that has members) its PLAY, SHUFFLE and GHOST_WARNING controls install NO tap handler of their
     * own, so a tap on their area reaches the card's toggle: a merely
     * `enabled = false` clickable or IconButton still consumes the tap (foundation 1.10.5
     * `ClickableNode.onPointerEvent`, Clickable.kt:909-935: the down at :923 and the up at :932, regardless of
     * `enabled`), so the screen renders such a control
     * inert instead. On the BIT-PERFECT card and the Augury shelf, which are not selectable and have nothing
     * to fall through to, it is a plain disabled control. It renders in the shipped disabled dim; there is no
     * alpha recede on those two. A selectable card's own TAP and LONG_PRESS are also SUSPENDED while a transfer
     * is Working, and so are those of a rooted card that is not selectable (Pending or NoTracks): they stay a
     * disabled combinedClickable that deliberately swallows the tap (I10: the selection cannot change while
     * bytes are written; and a card with nothing to export has no toggle); no toggle lies beneath them to fall
     * through to.
     */
    SUSPENDED,
}

/** The header-row controls that change with the export mode and the transfer. */
enum class PlaylistHeaderControl {
    /** The New · Import · Export row's New. */
    NEW,

    /** The row's Import. */
    IMPORT,

    /** The row's From Folder (opens the folder picker). Its availability beyond the transfer is the screen's gate. */
    FROM_FOLDER,

    /** The row's Export (enters the mode). */
    EXPORT,

    /** The selection header's Export action (starts the folder pick). */
    EXPORT_SELECTED,

    /** The selection header's Cancel. */
    CANCEL,
    SELECT_ALL,
    DESELECT_ALL,
}

/**
 * The export selection mode and the transfer lock as a pure predicate. It
 * answers, for every control, what it does with the mode off, with it on, and while a transfer is
 * Working, so the Compose screens carry no rule of their own.
 */
object PlaylistTransferMode {

    /**
     * What [control] of a [kind] card does, or null when that kind has no such control.
     *
     * - **Mode off:** every control is [ControlRole.NORMAL]. A Working transfer outside the mode (an
     *   import) does not lock the cards.
     * - **Mode on:** a manual or rooted card's [PlaylistCardControl.TAP] and [PlaylistCardControl.LONG_PRESS]
     *   become [ControlRole.SELECTION_TOGGLE], provided the card is [selectable], and unless a transfer
     *   is Working, which suspends them (I10: the selection cannot change while bytes are written).
     *   Every other control, on every kind, is [ControlRole.SUSPENDED], the card's [PlaylistCardControl.DRAG]
     *   and [PlaylistCardControl.SWIPE] among them: the card then renders no drag modifier, and its swipe box (composed
     *   in every state) has its gestures disabled and so consumes no pointer event, so no consuming pointer node lies over
     *   the selection toggle. A card that is not [selectable]
     *   (a rooted card in Pending or NoTracks, which `RootedExport.exportable` leaves out) has its tap
     *   and long-press suspended too: no toggle is installed on it. The BIT-PERFECT card and the Augury
     *   shelf are never selectable. [selectable] is read only in the mode and only for a toggling kind.
     */
    fun cardControl(
        kind: PlaylistCardKind,
        control: PlaylistCardControl,
        selectionMode: Boolean,
        transfer: TransferState,
        selectable: Boolean = true,
    ): ControlRole? {
        if (control !in controlsOf(kind)) return null
        if (!selectionMode) return ControlRole.NORMAL
        val togglesSelection = (kind == PlaylistCardKind.MANUAL || kind == PlaylistCardKind.ROOTED) && selectable &&
            (control == PlaylistCardControl.TAP || control == PlaylistCardControl.LONG_PRESS)
        return if (togglesSelection && transfer !is TransferState.Working) {
            ControlRole.SELECTION_TOGGLE
        } else {
            ControlRole.SUSPENDED
        }
    }

    /**
     * Whether [control] of the header is enabled.
     *
     * - **[PlaylistHeaderControl.NEW], [PlaylistHeaderControl.IMPORT], [PlaylistHeaderControl.FROM_FOLDER],
     *   [PlaylistHeaderControl.EXPORT]** (the row, shown with the mode off): enabled only while the
     *   transfer is Idle (also disabled behind an undismissed summary). Export additionally
     *   needs something to export ([exportableCount] > 0: the manual playlists plus the folder playlists
     *   that have members). From Folder's other conditions (the library and the scroll store) are the
     *   screen's `FromFolderGate`, ANDed with this. With the mode on the row is replaced by the
     *   selection header: false.
     * - **[PlaylistHeaderControl.EXPORT_SELECTED]** (mode on): enabled at [selectedCount] > 0 while Idle.
     * - **[PlaylistHeaderControl.CANCEL], [PlaylistHeaderControl.SELECT_ALL],
     *   [PlaylistHeaderControl.DESELECT_ALL]** (mode on): enabled unless a transfer is Working.
     *   With the mode off they are not shown: false.
     */
    fun headerControl(
        control: PlaylistHeaderControl,
        selectionMode: Boolean,
        selectedCount: Int,
        exportableCount: Int,
        transfer: TransferState,
    ): Boolean = when (control) {
        PlaylistHeaderControl.NEW,
        PlaylistHeaderControl.IMPORT,
        PlaylistHeaderControl.FROM_FOLDER,
        -> !selectionMode && transfer is TransferState.Idle
        PlaylistHeaderControl.EXPORT -> !selectionMode && transfer is TransferState.Idle && exportableCount > 0
        PlaylistHeaderControl.EXPORT_SELECTED -> selectionMode && selectedCount > 0 && transfer is TransferState.Idle
        PlaylistHeaderControl.CANCEL,
        PlaylistHeaderControl.SELECT_ALL,
        PlaylistHeaderControl.DESELECT_ALL,
        -> selectionMode && transfer !is TransferState.Working
    }

    private fun controlsOf(kind: PlaylistCardKind): Set<PlaylistCardControl> = when (kind) {
        PlaylistCardKind.MANUAL, PlaylistCardKind.ROOTED -> setOf(
            PlaylistCardControl.TAP, PlaylistCardControl.LONG_PRESS, PlaylistCardControl.PLAY,
            PlaylistCardControl.SHUFFLE, PlaylistCardControl.GHOST_WARNING,
            PlaylistCardControl.DRAG, PlaylistCardControl.SWIPE,
        )
        PlaylistCardKind.BIT_PERFECT -> setOf(
            PlaylistCardControl.TAP, PlaylistCardControl.POPULATE, PlaylistCardControl.CLEAR,
        )
        PlaylistCardKind.AUGURY -> setOf(
            PlaylistCardControl.TAP, PlaylistCardControl.PLAY, PlaylistCardControl.SHUFFLE,
            PlaylistCardControl.DISCLOSURE_TOGGLE,
        )
    }
}
