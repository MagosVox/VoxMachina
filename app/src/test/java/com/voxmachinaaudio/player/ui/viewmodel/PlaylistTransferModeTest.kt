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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * [PlaylistTransferMode] — what each Playlists-tab control does with the export mode off, on, and
 * while a transfer is Working (Rite of the Borne Scroll, §5.4.2 "Suspended in the mode" and "While a
 * transfer is Working", §5.6; §7 G2 Tests "the mode predicate"). JVM-only pure predicate: the house
 * substitute for a Compose harness. `memory/completed/campaign_rite_of_the_borne_scroll.md`.
 */
class PlaylistTransferModeTest {

    private val idle = TransferState.Idle
    private val working = TransferState.Working(1, 3)
    private val done = TransferState.Done(TransferSummary.PickerUnavailable(TransferKind.IMPORT))

    private val manual = listOf(
        PlaylistCardControl.TAP, PlaylistCardControl.LONG_PRESS, PlaylistCardControl.PLAY,
        PlaylistCardControl.SHUFFLE, PlaylistCardControl.GHOST_WARNING,
        PlaylistCardControl.DRAG, PlaylistCardControl.SWIPE,
    )
    private val bitPerfect = listOf(PlaylistCardControl.TAP, PlaylistCardControl.POPULATE, PlaylistCardControl.CLEAR)
    private val augury = listOf(
        PlaylistCardControl.TAP, PlaylistCardControl.PLAY, PlaylistCardControl.SHUFFLE, PlaylistCardControl.DISCLOSURE_TOGGLE,
    )

    private fun role(kind: PlaylistCardKind, c: PlaylistCardControl, mode: Boolean, t: TransferState) =
        PlaylistTransferMode.cardControl(kind, c, mode, t)

    // ---- cards, mode off ----

    /**
     * TA1: Calls `cardControl` for every control of every card kind with the mode off, under Idle, Working
     *   and Done transfers (a manual card's now includes DRAG and SWIPE); asserts each is NORMAL.
     * TA2: Outside the selection mode every card behaves exactly as it always has — playlists open, play,
     *   shuffle, the Bit-Perfect card populates and clears, the Augury shelf expands — and a playlist card can be
     *   dragged and swiped, even while an import is running in the background (an import in flight locks neither,
     *   Arrayed Shelf F3).
     * TA3: Preserves §5.4.2 ("unselected cards are pixel-identical to rest"; the suspension applies only in
     *   the mode), Arrayed Shelf lock §5.4 (the existing rule yields NORMAL with the mode off) and F3, and "disturb
     *   nothing that works".
     */
    @Test
    fun `with the mode off every control of every kind is normal whatever the transfer`() {
        for (t in listOf(idle, working, done)) {
            manual.forEach { assertEquals(ControlRole.NORMAL, role(PlaylistCardKind.MANUAL, it, false, t)) }
            bitPerfect.forEach { assertEquals(ControlRole.NORMAL, role(PlaylistCardKind.BIT_PERFECT, it, false, t)) }
            augury.forEach { assertEquals(ControlRole.NORMAL, role(PlaylistCardKind.AUGURY, it, false, t)) }
        }
    }

    // ---- cards, mode on ----

    /**
     * TA1: Calls `cardControl` for a manual card in the mode with the transfer Idle, for every manual control,
     *   DRAG and SWIPE included.
     * TA2: In the selection mode tapping or long-pressing a playlist card chooses it (the long-press lift and the
     *   swipe are off in the mode), while its Play, Shuffle and ghost warning triangle are dimmed and inert, and it
     *   cannot be dragged or swiped — so a stray tap never starts playback or opens a popup mid-selection, and no
     *   gesture node lies over the selection toggle.
     * TA3: Preserves §5.4.2 "Suspended in the mode" (manual: Play, Shuffle, the ghost warning triangle, long-press ->
     *   toggle), Arrayed Shelf lock §5.4 (DRAG and SWIPE are SUSPENDED in the mode, so the card renders no drag
     *   modifier and its swipe box, composed in every state, has its gestures disabled and consumes no pointer event) and library tap/long-press parity. Catches the mutation that leaves DRAG or SWIPE
     *   NORMAL in the mode.
     */
    @Test
    fun `in the mode a manual card toggles on tap and long-press and suspends the rest`() {
        assertEquals(ControlRole.SELECTION_TOGGLE, role(PlaylistCardKind.MANUAL, PlaylistCardControl.TAP, true, idle))
        assertEquals(ControlRole.SELECTION_TOGGLE, role(PlaylistCardKind.MANUAL, PlaylistCardControl.LONG_PRESS, true, idle))
        assertEquals(ControlRole.SUSPENDED, role(PlaylistCardKind.MANUAL, PlaylistCardControl.PLAY, true, idle))
        assertEquals(ControlRole.SUSPENDED, role(PlaylistCardKind.MANUAL, PlaylistCardControl.SHUFFLE, true, idle))
        assertEquals(ControlRole.SUSPENDED, role(PlaylistCardKind.MANUAL, PlaylistCardControl.GHOST_WARNING, true, idle))
        assertEquals(ControlRole.SUSPENDED, role(PlaylistCardKind.MANUAL, PlaylistCardControl.DRAG, true, idle))
        assertEquals(ControlRole.SUSPENDED, role(PlaylistCardKind.MANUAL, PlaylistCardControl.SWIPE, true, idle))
    }

    /**
     * TA1: Calls `cardControl` for DRAG and SWIPE on a manual card and on a folder card, with the mode off and on,
     *   under Idle and Working, with `selectable` true and false; and for DRAG and SWIPE on the BIT-PERFECT card and
     *   the Augury shelf.
     * TA2: A playlist card of either kind can be dragged and swiped whenever the listener is not choosing playlists to
     *   export, whether or not it has tracks; while choosing, neither works, whatever the card's own state; and the
     *   BIT-PERFECT card and the Augury shelf, which are not the listener's authored playlists, can be neither
     *   dragged nor swiped.
     * TA3: Preserves Arrayed Shelf lock §5.4 ("DRAG and SWIPE, carried by MANUAL and ROOTED only"; NORMAL with the mode
     *   off, SUSPENDED in it), §9 (the BIT-PERFECT card and the Augury shelf are not reordered) and I-AS-7 ("in the
     *   export mode only tap and long-press toggle"). Catches the mutation that gives DRAG or SWIPE to another kind,
     *   that lets `selectable` or the transfer decide them out of the mode, or that lets them through in the mode.
     */
    @Test
    fun `drag and swipe belong to the manual and folder cards, live out of the mode and suspended in it`() {
        for (kind in listOf(PlaylistCardKind.MANUAL, PlaylistCardKind.ROOTED)) {
            for (c in listOf(PlaylistCardControl.DRAG, PlaylistCardControl.SWIPE)) {
                for (t in listOf(idle, working)) {
                    for (selectable in listOf(true, false)) {
                        assertEquals("$kind $c off $t", ControlRole.NORMAL, PlaylistTransferMode.cardControl(kind, c, false, t, selectable))
                        assertEquals("$kind $c on $t", ControlRole.SUSPENDED, PlaylistTransferMode.cardControl(kind, c, true, t, selectable))
                    }
                }
            }
        }
        for (kind in listOf(PlaylistCardKind.BIT_PERFECT, PlaylistCardKind.AUGURY)) {
            for (c in listOf(PlaylistCardControl.DRAG, PlaylistCardControl.SWIPE)) {
                assertNull("$kind $c off", role(kind, c, false, idle))
                assertNull("$kind $c on", role(kind, c, true, idle))
            }
        }
    }

    /**
     * TA1: Calls `cardControl` for every BIT-PERFECT and Augury control in the mode, under Idle, Working and Done.
     * TA2: In the selection mode the Bit-Perfect card and the Augury shelf cannot be chosen and none of their
     *   buttons act — no Populate, Clear, play, shuffle or expand while the listener is picking playlists.
     * TA3: Preserves §5.4.2 "Suspended in the mode" (BIT-PERFECT tap/Populate/Clear; Augury tap/Play/Shuffle/
     *   disclosure toggle) and "the tint marks the selectable set" (manual cards only).
     */
    @Test
    fun `in the mode the bit-perfect card and the augury shelf are wholly suspended`() {
        for (t in listOf(idle, working, done)) {
            bitPerfect.forEach { assertEquals("$it $t", ControlRole.SUSPENDED, role(PlaylistCardKind.BIT_PERFECT, it, true, t)) }
            augury.forEach { assertEquals("$it $t", ControlRole.SUSPENDED, role(PlaylistCardKind.AUGURY, it, true, t)) }
        }
    }

    /**
     * TA1: Calls `cardControl` for every manual control (DRAG and SWIPE included) in the mode while a transfer is Working.
     * TA2: While files are being written, tapping a playlist card does nothing — the choice cannot change
     *   under the running export.
     * TA3: Preserves I10 ("while Working, `exportSelection` is unchanged") and §5.4.2 "While a transfer is
     *   Working ... every card toggle" disabled.
     */
    @Test
    fun `while working in the mode the manual card toggles are suspended too`() {
        manual.forEach { assertEquals("$it", ControlRole.SUSPENDED, role(PlaylistCardKind.MANUAL, it, true, working)) }
    }

    /**
     * TA1: Calls `cardControl` with a control the kind does not have (Populate on a manual card, Play on the
     *   BIT-PERFECT card, Clear on Augury, a ghost warning on Augury).
     * TA2: A control a card does not carry never claims to be enabled or suspended — the screen has nothing
     *   to draw for it.
     * TA3: Preserves the §5.4.2 per-kind control inventory (manual / BIT-PERFECT / Augury).
     */
    @Test
    fun `a control the kind does not carry has no role`() {
        assertNull(role(PlaylistCardKind.MANUAL, PlaylistCardControl.POPULATE, true, idle))
        assertNull(role(PlaylistCardKind.MANUAL, PlaylistCardControl.DISCLOSURE_TOGGLE, false, idle))
        assertNull(role(PlaylistCardKind.BIT_PERFECT, PlaylistCardControl.PLAY, true, idle))
        assertNull(role(PlaylistCardKind.BIT_PERFECT, PlaylistCardControl.LONG_PRESS, false, idle))
        assertNull(role(PlaylistCardKind.AUGURY, PlaylistCardControl.CLEAR, true, idle))
        assertNull(role(PlaylistCardKind.AUGURY, PlaylistCardControl.GHOST_WARNING, false, idle))
    }

    // ---- header ----

    private fun header(c: PlaylistHeaderControl, mode: Boolean, selected: Int = 0, manual: Int = 2, t: TransferState = idle) =
        PlaylistTransferMode.headerControl(c, mode, selected, manual, t)

    /**
     * TA1: Calls `headerControl` for New, Import and Export with the mode off under Idle, Working and Done, and
     *   Export with no manual playlists.
     * TA2: New, Import and Export are available only when nothing is running and no summary is waiting; Export
     *   greys out when the listener has no playlists of their own to export; Import cannot start while an
     *   export is running.
     * TA3: Preserves §5.6 ("the New · Import · Export row is disabled whenever `transferState != Idle`"),
     *   §5.4.1 ("disabled when there are no manual playlists") and I11.
     */
    @Test
    fun `the new import export row is enabled only from idle and export needs a manual playlist`() {
        for (c in listOf(PlaylistHeaderControl.NEW, PlaylistHeaderControl.IMPORT, PlaylistHeaderControl.EXPORT)) {
            assertTrue("$c idle", header(c, mode = false))
            assertFalse("$c working", header(c, mode = false, t = working))
            assertFalse("$c done", header(c, mode = false, t = done))
        }
        assertFalse(header(PlaylistHeaderControl.EXPORT, mode = false, manual = 0))
        assertTrue("New and Import do not need a manual playlist", header(PlaylistHeaderControl.NEW, mode = false, manual = 0))
        assertTrue(header(PlaylistHeaderControl.IMPORT, mode = false, manual = 0))
    }

    /**
     * TA1: Calls `headerControl` for the row's three controls with the mode on.
     * TA2: Once selecting, the New · Import · Export row is replaced by the selection header, so the row's
     *   buttons are not available.
     * TA3: Preserves §5.4.2 (the row's item becomes the sticky selection header).
     */
    @Test
    fun `with the mode on the row's own controls are not available`() {
        for (c in listOf(PlaylistHeaderControl.NEW, PlaylistHeaderControl.IMPORT, PlaylistHeaderControl.EXPORT)) {
            assertFalse("$c", header(c, mode = true, selected = 1))
        }
    }

    /**
     * TA1: Calls `headerControl` for the selection header's Export with zero and with some selected, under
     *   Idle, Working and Done.
     * TA2: The header's Export button is disabled until at least one playlist is chosen and while any transfer
     *   is running or a summary is waiting, so no second export can start.
     * TA3: Preserves §5.4.2 ("Export, disabled at N = 0"; the Working lock) and I11 (a transfer starts only
     *   from Idle).
     */
    @Test
    fun `the selection header's export needs a choice and an idle transfer`() {
        assertFalse(header(PlaylistHeaderControl.EXPORT_SELECTED, mode = true, selected = 0))
        assertTrue(header(PlaylistHeaderControl.EXPORT_SELECTED, mode = true, selected = 1))
        assertFalse(header(PlaylistHeaderControl.EXPORT_SELECTED, mode = true, selected = 2, t = working))
        assertFalse(header(PlaylistHeaderControl.EXPORT_SELECTED, mode = true, selected = 2, t = done))
        assertFalse("not shown outside the mode", header(PlaylistHeaderControl.EXPORT_SELECTED, mode = false, selected = 2))
    }

    /**
     * TA1: Calls `headerControl` for Cancel, Select All and Deselect All, with the mode on under Idle, Working
     *   and Done, and with the mode off.
     * TA2: Cancel, Select All and Deselect All work while choosing and are locked while files are being written,
     *   so the mode cannot be left or changed mid-write.
     * TA3: Preserves §5.4.2 "While a transfer is Working ... the whole header: Export, Cancel, Select All /
     *   Deselect All" disabled, and I10.
     */
    @Test
    fun `cancel and select-all controls are locked only while working`() {
        for (c in listOf(PlaylistHeaderControl.CANCEL, PlaylistHeaderControl.SELECT_ALL, PlaylistHeaderControl.DESELECT_ALL)) {
            assertTrue("$c idle", header(c, mode = true, selected = 0))
            assertFalse("$c working", header(c, mode = true, selected = 1, t = working))
            assertTrue("$c done", header(c, mode = true, selected = 1, t = done))
            assertFalse("$c not shown with the mode off", header(c, mode = false))
        }
    }

    // ---- the folder playlist's card and the From Folder button (Rite of the Rooted Scroll, G2) ----

    /**
     * TA1: Calls `cardControl` for every control of a ROOTED card (DRAG and SWIPE included) with the mode off, and in the mode with
     *   `selectable` true (Idle and Working) and false (Idle and Working); also a control the kind does not carry.
     * TA2: A folder playlist behaves as a manual one: outside the mode all its controls act; in the mode a tap or
     *   long-press chooses it only while it has tracks, and its Play, Shuffle and warning triangle are inert; one
     *   with nothing to export (waiting for the library, or empty) can be neither chosen nor played from, and its
     *   tap installs no toggle.
     * TA3: Preserves section 5.4.2 (a suspended control installs no pointer node on a selectable card), I10 (no change
     *   while Working) and Rooted Scroll section 5.6 (Pending and NoTracks are not exportable).
     */
    @Test
    fun `a rooted card toggles in the mode only while it is selectable`() {
        manual.forEach { assertEquals(ControlRole.NORMAL, PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, it, false, idle, selectable = false)) }
        for (c in listOf(PlaylistCardControl.TAP, PlaylistCardControl.LONG_PRESS)) {
            assertEquals(ControlRole.SELECTION_TOGGLE, PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, c, true, idle, selectable = true))
            assertEquals(ControlRole.SUSPENDED, PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, c, true, working, selectable = true))
            assertEquals(ControlRole.SUSPENDED, PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, c, true, idle, selectable = false))
            assertEquals(ControlRole.SUSPENDED, PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, c, true, working, selectable = false))
        }
        for (c in listOf(PlaylistCardControl.PLAY, PlaylistCardControl.SHUFFLE, PlaylistCardControl.GHOST_WARNING)) {
            assertEquals(ControlRole.SUSPENDED, PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, c, true, idle, selectable = true))
        }
        assertNull(PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, PlaylistCardControl.POPULATE, true, idle))
        assertNull(PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, PlaylistCardControl.DISCLOSURE_TOGGLE, false, idle))
    }

    /**
     * TA1: Calls `cardControl` for every manual control (DRAG and SWIPE included), in the mode and out of it, once WITHOUT the `selectable`
     *   argument and once with it true, and compares the two; calls the manual and the folder-playlist card's tap and
     *   long-press in the mode with it false, and a folder-playlist tap out of the mode with it false; calls the
     *   Bit-Perfect card's and the Augury shelf's tap in the mode with it true.
     * TA2: The flag is true unless a caller says otherwise, so every Borne Scroll call keeps behaving as it did and a
     *   manual playlist is always choosable; a folder playlist that cannot be exported (no tracks yet) is told not
     *   selectable and then its tap and long-press do nothing in the mode, while out of the mode it opens as ever; the
     *   Bit-Perfect card and the Augury shelf are not choosable even when the flag says true.
     * TA3: Preserves section 5.4.2 ("a card that cannot be exported has its tap suspended", the shelf and the
     *   Bit-Perfect card are never selectable) and "disturb nothing that works" (the default keeps every Borne Scroll
     *   call as it was). Catches the mutation that makes the default false, or that lets the flag choose the two
     *   unselectable kinds.
     */
    @Test
    fun `the selectable flag defaults to true and never makes the unselectable kinds selectable`() {
        for (mode in listOf(false, true)) {
            for (c in manual) {
                assertEquals(
                    "default equals explicit true for $c, mode=$mode",
                    PlaylistTransferMode.cardControl(PlaylistCardKind.MANUAL, c, mode, idle, selectable = true),
                    role(PlaylistCardKind.MANUAL, c, mode, idle),
                )
            }
        }
        assertEquals(ControlRole.SELECTION_TOGGLE, role(PlaylistCardKind.MANUAL, PlaylistCardControl.TAP, true, idle))
        for (kind in listOf(PlaylistCardKind.MANUAL, PlaylistCardKind.ROOTED)) {
            for (c in listOf(PlaylistCardControl.TAP, PlaylistCardControl.LONG_PRESS)) {
                assertEquals(ControlRole.SUSPENDED, PlaylistTransferMode.cardControl(kind, c, true, idle, selectable = false))
            }
        }
        assertEquals(ControlRole.NORMAL, PlaylistTransferMode.cardControl(PlaylistCardKind.ROOTED, PlaylistCardControl.TAP, false, idle, selectable = false))
        for (kind in listOf(PlaylistCardKind.BIT_PERFECT, PlaylistCardKind.AUGURY)) {
            assertEquals(ControlRole.SUSPENDED, PlaylistTransferMode.cardControl(kind, PlaylistCardControl.TAP, true, idle, selectable = true))
        }
    }

    /**
     * TA1: Calls `headerControl` for From Folder with the mode off under Idle, Working and Done, with the mode on,
     *   and for Export with zero exportable playlists and with some.
     * TA2: From Folder is available only when nothing is running, no summary waits and the listener is not choosing
     *   playlists to export; Export needs something that can be exported, folder playlists with tracks included.
     * TA3: Preserves section 5.6 (the row is disabled whenever the transfer is not Idle), I11 and section 5.4.1
     *   (Export is disabled when there is nothing to export).
     */
    @Test
    fun `from folder is enabled only from idle outside the mode and export counts the exportable`() {
        assertTrue(header(PlaylistHeaderControl.FROM_FOLDER, mode = false))
        assertFalse(header(PlaylistHeaderControl.FROM_FOLDER, mode = false, t = working))
        assertFalse(header(PlaylistHeaderControl.FROM_FOLDER, mode = false, t = done))
        assertFalse(header(PlaylistHeaderControl.FROM_FOLDER, mode = true, selected = 1))
        assertTrue("From Folder needs no exportable playlist", header(PlaylistHeaderControl.FROM_FOLDER, mode = false, manual = 0))
        assertFalse(header(PlaylistHeaderControl.EXPORT, mode = false, manual = 0))
        assertTrue("one folder playlist with tracks is enough to export", header(PlaylistHeaderControl.EXPORT, mode = false, manual = 1))
    }
}
