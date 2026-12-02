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

import com.voxmachinaaudio.player.data.m3u.M3uScrollWriter
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportOutcome
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportRefusal
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ExportResult
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportFailure
import com.voxmachinaaudio.player.data.m3u.PlaylistTransfer.ImportOutcome
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

/**
 * [ExportSelection] — the export selection mode's reducer (Rite of the Borne Scroll, §5.4.2, §7 G2
 * Tests; invariant I10). JVM-only: the house substitute for a Compose harness is a pure function
 * under test (there is no JVM Compose harness). `memory/completed/campaign_rite_of_the_borne_scroll.md`.
 *
 * `null` is mode off; a list — even an empty one — is mode on with that selection.
 */
class ExportSelectionTest {

    private fun sel(vararg ids: String) = arrayListOf(*ids)

    private fun written(id: String) = ExportResult.Written(id, "n-$id", "n-$id.m3u8", M3uScrollWriter.Counts(1, 0, 0, 0, 0))
    private fun failed(id: String) = ExportResult.Failed(id, "n-$id", ExportFailure.WRITE_FAILED)
    private fun export(vararg results: ExportResult) =
        TransferSummary.Export(ExportOutcome.Completed("Folder", results.toList()), vanished = 0)

    // ---- enter / toggle ----

    /**
     * TA1: Calls `enter` with the mode off, with the mode already on holding two ids, and while a
     *   transfer is Working; compares the results.
     * TA2: Tapping Export on the Playlists tab turns the selection mode on with nothing chosen; tapping
     *   it again (or a stray second entry) never wipes what the listener has already chosen.
     * TA3: Preserves I10 ("the mode is on exactly when `exportSelection != null`", an empty list is
     *   ON) and I10's Working freeze.
     */
    @Test
    fun `enter turns the mode on with an empty selection and never disturbs a live one`() {
        val entered = ExportSelection.enter(null, working = false)
        assertEquals(arrayListOf<String>(), entered)
        val live = sel("a", "b")
        assertSame(live, ExportSelection.enter(live, working = false))
        assertNull(ExportSelection.enter(null, working = true))
    }

    /**
     * TA1: Toggles an id on, then off, from an empty list and from a two-id list, checking that the input
     *   list is never mutated and that every change is a NEW list instance; also toggles with the mode off.
     * TA2: Tapping a playlist card (or long-pressing it — the same operation) selects it, tapping again
     *   deselects it, and the highlight redraws every time because the list is a fresh one.
     * TA3: Preserves I10 (the selection is replaced on every change, never mutated in place — a mutated
     *   list is the same instance and Compose recomposition misses the toggle) and library tap/long-press parity.
     */
    @Test
    fun `toggle adds then removes, always as a new list, and never mutates its input`() {
        val empty = sel()
        val one = ExportSelection.toggle(empty, "a", working = false)!!
        assertEquals(arrayListOf("a"), one)
        assertNotSame(empty, one)
        assertEquals("the input is untouched", arrayListOf<String>(), empty)

        val two = ExportSelection.toggle(one, "b", working = false)!!
        assertEquals(arrayListOf("a", "b"), two)
        assertEquals(arrayListOf("a"), one)

        val back = ExportSelection.toggle(two, "a", working = false)!!
        assertEquals(arrayListOf("b"), back)
        assertNotSame(two, back)
        assertEquals(arrayListOf("a", "b"), two)

        assertNull("mode off: a toggle is a no-op", ExportSelection.toggle(null, "a", working = false))
    }

    // ---- select all / deselect all ----

    /**
     * TA1: Calls `selectAll` with the manual playlists' ids (which exclude the BIT-PERFECT and Augury cards
     *   by construction) over a partial selection, then `deselectAll`, and with the mode off.
     * TA2: Select All chooses every one of the listener's own playlists and nothing else; Deselect All
     *   empties the choice but keeps the mode (the header stays); neither does anything outside the mode.
     * TA3: Preserves I10 (the selection holds only ids of existing manual playlists) and §5.4.2 "Select All /
     *   Deselect All, over manual playlists only".
     */
    @Test
    fun `selectAll takes exactly the manual ids and deselectAll empties but stays on`() {
        val partial = sel("a")
        val all = ExportSelection.selectAll(partial, listOf("a", "b", "c", "b"), working = false)!!
        assertEquals(arrayListOf("a", "b", "c"), all)
        assertEquals("input untouched", arrayListOf("a"), partial)

        val none = ExportSelection.deselectAll(all, working = false)
        assertEquals(arrayListOf<String>(), none)
        assertNotSame(all, none)

        assertNull(ExportSelection.selectAll(null, listOf("a"), working = false))
        assertNull(ExportSelection.deselectAll(null, working = false))
    }

    /**
     * TA1: Calls `selectAll` over a selection that already holds every id, and `deselectAll` over an already-empty
     *   selection, with the mode on and no transfer Working; compares each result with its input by value and by
     *   instance.
     * TA2: Tapping Select All when everything is chosen, or Deselect All when nothing is, leaves the choice as it
     *   was but hands the screen a fresh list - the "nothing changed" instance shortcut is NOT taken for these two,
     *   and the KDoc that tells callers so is true.
     * TA3: Preserves the `ExportSelection` KDoc contract (G2 Veritas P0): exactly which functions return their input
     *   instance, and that `selectAll` and `deselectAll` are not among them.
     */
    @Test
    fun `selectAll over a full selection and deselectAll over an empty one return fresh equal lists`() {
        val full = sel("a", "b")
        val sameFull = ExportSelection.selectAll(full, listOf("a", "b"), working = false)!!
        assertEquals(full, sameFull)
        assertNotSame(full, sameFull)

        val empty = sel()
        val sameEmpty = ExportSelection.deselectAll(empty, working = false)!!
        assertEquals(empty, sameEmpty)
        assertNotSame(empty, sameEmpty)
    }

    /**
     * TA1: Calls `selectAll` over a selection holding every id but in the opposite order to the manual list
     *   (`["b","a"]` against `["a","b"]`), and over the same ids with a repeated manual id; compares the results
     *   by value and by instance.
     * TA2: Choosing Select All when everything was already chosen, in the order the listener tapped them, leaves
     *   the same playlists chosen but in the order the screen lists them, as a fresh list - the KDoc's claim
     *   ("the same ids, in the manual list's order") is the one that is true, not "equal to the input".
     * TA3: Preserves the `ExportSelection` KDoc contract (Logis P0, G2-B: the "equal to the input" wording was
     *   false for a reordered selection) and the `distinct()` clause of `selectAll`.
     */
    @Test
    fun `selectAll over a full-but-reordered selection`() {
        val reordered = sel("b", "a")
        val result = ExportSelection.selectAll(reordered, listOf("a", "b"), working = false)!!
        assertEquals(listOf("a", "b"), result)
        assertNotSame(reordered, result)
        assertEquals("the input is not mutated", listOf("b", "a"), reordered)

        assertEquals(listOf("a", "b"), ExportSelection.selectAll(sel("b", "a"), listOf("a", "b", "a"), working = false))
    }

    // ---- prune / auto-exit / load gate ----

    /**
     * TA1: Calls `prune` over a selection holding a deleted playlist's id, with the list loaded; then
     *   over an all-known selection (expecting the same instance), then with an EMPTY manual list loaded.
     * TA2: When a playlist is deleted elsewhere while the mode is on, it quietly drops out of the choice
     *   and nothing else changes; deleting the last playlist ends the mode by itself — the header never
     *   hangs over an empty list.
     * TA3: Preserves I10 ("once `manualPlaylistsLoaded` is true, the selection contains only ids of
     *   existing manual playlists"; auto-exit on an empty list once loaded).
     */
    @Test
    fun `prune drops unknown ids once loaded and exits on an empty manual list`() {
        val pruned = ExportSelection.prune(sel("a", "gone", "b"), listOf("a", "b", "c"), loaded = true, working = false)!!
        assertEquals(arrayListOf("a", "b"), pruned)

        val clean = sel("a", "b")
        assertSame("nothing to drop: the same instance, so no recomposition", clean, ExportSelection.prune(clean, listOf("a", "b", "c"), loaded = true, working = false))

        assertNull("loaded and empty: the mode exits on its own", ExportSelection.prune(sel("a"), emptyList(), loaded = true, working = false))
        assertNull("mode off stays off", ExportSelection.prune(null, listOf("a"), loaded = true, working = false))
    }

    /**
     * TA1: Calls `prune` with `loaded = false` over a restored selection against the still-empty seed
     *   list, and against a list that lacks the restored ids.
     * TA2: After the app is killed and relaunched mid-selection, the listener's restored choice is not
     *   wiped the instant the screen appears — it waits, intact, until the playlists have actually loaded.
     * TA3: Preserves I10 ("before the load, a restored selection is held unpruned"; "no prune and no
     *   auto-exit while not loaded") — the process-death wipe cure of §5.4.2.
     */
    @Test
    fun `prune holds a restored selection untouched and never auto-exits before the load`() {
        val restored = sel("a", "b")
        assertSame(restored, ExportSelection.prune(restored, emptyList(), loaded = false, working = false))
        assertSame(restored, ExportSelection.prune(restored, listOf("z"), loaded = false, working = false))
        assertEquals(arrayListOf("a", "b"), restored)
    }

    // ---- cancel / back / picker cancel ----

    /**
     * TA1: Calls `cancel` with a live selection, an empty selection, and the mode off.
     * TA2: Pressing Cancel on the selection header, or the system Back, leaves the mode and discards the
     *   choice — nothing stays highlighted afterwards.
     * TA3: Preserves I10 ("leaving through Cancel, through Back ... leaves `exportSelection == null`");
     *   Cancel and Back are one operation (§5.4.2 "Back").
     */
    @Test
    fun `cancel and back exit the mode and clear the selection`() {
        assertNull(ExportSelection.cancel(sel("a", "b"), working = false))
        assertNull(ExportSelection.cancel(sel(), working = false))
        assertNull(ExportSelection.cancel(null, working = false))
    }

    /**
     * TA1: Calls `pickerCancelled` with a live selection, an empty selection and the mode off, and
     *   compares for identity.
     * TA2: Backing out of the system folder picker without choosing a folder leaves the listener exactly
     *   where they were — still in selection mode, with the same playlists still chosen.
     * TA3: Preserves §5.4.3 "Cancelled picker (null result): the mode and the selection are unchanged"
     *   and I10.
     */
    @Test
    fun `a cancelled folder picker changes nothing`() {
        val live = sel("a", "b")
        assertSame(live, ExportSelection.pickerCancelled(live))
        val empty = sel()
        assertSame(empty, ExportSelection.pickerCancelled(empty))
        assertNull(ExportSelection.pickerCancelled(null))
    }

    // ---- summary dismissal ----

    /**
     * TA1: Calls `afterSummaryDismissed` with a completed export in which every playlist was written;
     *   then with one in which two of four failed (a vanished id also in the selection); compares results.
     * TA2: After a fully successful export the selection mode ends by itself. After a partly failed one
     *   it stays on with EXACTLY the failed playlists still chosen, so retrying is one tap — and nothing
     *   that was written is left chosen to be written twice.
     * TA3: Preserves I10 ("an all-success export leaves `exportSelection == null`") and §5.4.5 "Any failed:
     *   the mode stays, with exactly the failed playlists still selected".
     */
    @Test
    fun `an all-written export exits the mode and a partial failure keeps exactly the failed ids`() {
        val allWritten = export(written("a"), written("b"))
        assertNull(ExportSelection.afterSummaryDismissed(sel("a", "b"), allWritten, working = false))

        val partial = export(written("a"), failed("b"), written("c"), failed("d"))
        val retained = ExportSelection.afterSummaryDismissed(sel("a", "b", "c", "d", "vanished"), partial, working = false)!!
        assertEquals(arrayListOf("b", "d"), retained)
    }

    /**
     * TA1: Calls `afterSummaryDismissed` with a completed export whose failed ids (`b`, `d`) are exactly the
     *   selection, in the same order, and compares the result with the input by value and by instance.
     * TA2: When the listener's whole choice is what failed, the screen is still handed a new list — so it redraws
     *   — rather than the old one; retrying one tap later still has the same playlists chosen.
     * TA3: Preserves the `ExportSelection` KDoc contract, quoted verbatim: "[afterSummaryDismissed] over a
     *   completed export" / "never hands back its input" (the sentence opens "With the mode on and no transfer
     *   Working," and this call has the mode on and `working = false`) and "fresh even when those ids equal the
     *   selection"; and I10 (a replaced, never aliased, selection).
     */
    @Test
    fun `a partial failure whose failed ids equal the selection still returns a fresh list`() {
        val selection = sel("b", "d")
        val retained = ExportSelection.afterSummaryDismissed(
            selection,
            export(failed("b"), failed("d")),
            working = false,
        )!!
        assertEquals(selection, retained)
        assertNotSame(selection, retained)
    }

    /**
     * TA1: Calls `afterSummaryDismissed` with a refused run, a picker-unavailable summary, a stopped-
     *   unexpectedly summary and an import summary, each over a live selection; and with the mode off.
     * TA2: When no playlist is known to have been written — the folder could not be read, the picker would
     *   not open, or the run stopped partway — the listener's choice is kept whole for a one-tap retry,
     *   and an import's summary never touches the export choice.
     * TA3: Preserves §5.4.3/§5.4.5 retention and §VI.4 (the Engine does not drop a playlist from the
     *   retry set on a guess that it was written).
     */
    @Test
    fun `a summary that proves nothing was written keeps the whole selection`() {
        val live = sel("a", "b")
        val nothingKnown = listOf(
            TransferSummary.Export(ExportOutcome.Refused(ExportRefusal.FOLDER_UNREADABLE), vanished = 0),
            TransferSummary.PickerUnavailable(TransferKind.EXPORT),
            TransferSummary.StoppedUnexpectedly(TransferKind.EXPORT, finished = 1, total = 2),
            TransferSummary.Import(listOf(ImportOutcome.Failed("x.m3u8", ImportFailure.UNREADABLE))),
        )
        for (summary in nothingKnown) {
            assertSame("$summary", live, ExportSelection.afterSummaryDismissed(live, summary, working = false))
        }
        assertNull(ExportSelection.afterSummaryDismissed(null, export(failed("a")), working = false))
    }

    // ---- Working freeze ----

    /**
     * TA1: Calls every reducer operation with `working = true` over a live selection and compares each
     *   result for identity with the input.
     * TA2: While a transfer is running, taps, Select All, Cancel and Back change nothing — the choice and
     *   the mode cannot move under the files being written, so a failed playlist is always still chosen
     *   when the run ends.
     * TA3: Preserves I10 ("while `transferState is Working`, `exportSelection` is unchanged") and §5.4.2
     *   "Working lock".
     */
    @Test
    fun `every operation returns its input unchanged while a transfer is working`() {
        val live = sel("a", "b")
        assertSame(live, ExportSelection.enter(live, working = true))
        assertSame(live, ExportSelection.toggle(live, "c", working = true))
        assertSame(live, ExportSelection.toggle(live, "a", working = true))
        assertSame(live, ExportSelection.selectAll(live, listOf("a", "b", "c"), working = true))
        assertSame(live, ExportSelection.deselectAll(live, working = true))
        assertSame(live, ExportSelection.prune(live, emptyList(), loaded = true, working = true))
        assertSame(live, ExportSelection.cancel(live, working = true))
        assertSame(live, ExportSelection.afterSummaryDismissed(live, export(written("a"), written("b")), working = true))
        assertEquals(arrayListOf("a", "b"), live)
    }

    // ---- folder playlists in the selection (Rite of the Rooted Scroll, G2, section 5.6, FG-2) ----

    /**
     * TA1: Calls `selectAll` with the exportable ids of two manual playlists and two folder playlists, with a
     *   duplicate, in the mode and out of it.
     * TA2: Select All chooses every playlist that can be exported, the listener's own and the folder playlists that
     *   have tracks, once each, in the order shown; with the mode off it chooses nothing.
     * TA3: Preserves I10 (a fresh list on every change) and section 5.6 (the exportable list is the one source).
     */
    @Test
    fun `selectAll takes the exportable ids, manual then folder, once each`() {
        val ids = listOf("m1", "m2", "r1", "r2", "r1")
        assertEquals(arrayListOf("m1", "m2", "r1", "r2"), ExportSelection.selectAll(sel(), ids, working = false))
        assertNull(ExportSelection.selectAll(null, ids, working = false))
    }

    /**
     * TA1: Prunes a selection restored with a folder playlist's id while the gate is closed (nothing has spoken),
     *   then with it open and the id still exportable, then open and the id gone (the playlist lost its tracks or was
     *   struck), then open with nothing exportable.
     * TA2: A selection restored after the app was killed keeps a chosen folder playlist until the Engine knows the
     *   playlists, the folder playlists and the library; then it keeps what still exists and drops what no longer can
     *   be exported, and leaves the mode only when nothing remains.
     * TA3: Preserves I10 and the `ExportSelection.prune` contract (a selection is held untouched while `loaded` is
     *   false, and reconciled with the exportable list once it is true) and the standing ruling that
     *   self-healing during a scan is left as it is. WHICH moment `loaded` becomes true for a folder playlist
     *   (rules, library and derived views all current) is `RootedExport.pruneGateOpen`'s contract, attested in
     *   `RootedExportTest`, not here.
     */
    @Test
    fun `prune holds a restored folder playlist id until the gate opens, then keeps only what is exportable`() {
        val restored = sel("m1", "r1")
        assertSame(restored, ExportSelection.prune(restored, listOf("m1"), loaded = false, working = false))
        assertSame(restored, ExportSelection.prune(restored, listOf("m1", "r1"), loaded = true, working = false))
        assertEquals(arrayListOf("m1"), ExportSelection.prune(restored, listOf("m1"), loaded = true, working = false))
        assertNull(ExportSelection.prune(restored, emptyList(), loaded = true, working = false))
    }
}
