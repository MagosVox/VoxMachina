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

package com.voxmachinaaudio.player.doctrine

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-level pins on the Rite of the Arrayed Shelf's Gate 3 (the Playlists tab's surfaces): the wiring of the card's
 * gestures, the confinement, the settle edge, the delete layer and the host, which no JVM test can run, because there is
 * no JVM Compose harness (the house substitute is a structural grep, as [RootedScrollG2SurfacesGrepTest]). The decisions
 * themselves are attested by `ShelfOrderSettleTest`, `ShelfOrderSettleStoreTest`, `ShelfReorderTest`,
 * `PlaylistTransferModeTest` and `RootedDetailSeamsTest`; the composed chain, on the real list, by the instrumented
 * `PlaylistListShelfComposeTest`. What none of those sees is whether the REAL screen and host are wired as the lock
 * requires: that is pinned here.
 * Attestation charter: `Doctrine/test_attestation_charter.md`. Rite document:
 * `memory/completed/campaign_rite_of_the_arrayed_shelf.md` §5.1, §5.3, §5.4, §5.7 (I-AS-1 to I-AS-4, I-AS-7).
 */
class ArrayedShelfG3SurfacesGrepTest {

    private val projectRoot: File by lazy { File(System.getProperty("user.dir") ?: ".").parentFile ?: File(".") }
    private val pkg = "app/src/main/java/com/voxmachinaaudio/player"

    private fun source(relative: String): String =
        File(projectRoot, "$pkg/$relative").readText().replace("\r\n", "\n")

    private val list: String by lazy { stripComments(source("ui/screens/PlaylistListScreen.kt")) }
    private val reorder: String by lazy { stripComments(source("ui/screens/ShelfReorder.kt")) }

    private fun count(haystack: String, needle: String): Int = Regex(Regex.escape(needle)).findAll(haystack).count()

    /** [source] with every `//` and block comment removed; strings and char literals are copied whole. */
    private fun stripComments(source: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < source.length) {
            val c = source[i]
            when {
                source.startsWith("//", i) -> i = source.indexOf('\n', i).let { if (it < 0) source.length else it }
                source.startsWith("/*", i) -> i = source.indexOf("*/", i).let { if (it < 0) source.length else it + 2 }
                source.startsWith("\"\"\"", i) -> {
                    val end = source.indexOf("\"\"\"", i + 3).let { if (it < 0) source.length else it + 3 }
                    out.append(source, i, end)
                    i = end
                }
                c == '"' || c == '\'' -> {
                    val begin = i
                    i++
                    while (i < source.length && source[i] != c) { if (source[i] == '\\') i++; i++ }
                    i = minOf(i + 1, source.length)
                    out.append(source, begin, i)
                }
                else -> { out.append(c); i++ }
            }
        }
        return out.toString()
    }

    /** The text of the top-level function that starts at [signature] in [text], up to the next line that is a lone `}`. */
    private fun functionBody(text: String, signature: String): String {
        val start = text.indexOf(signature)
        assertTrue("$signature must exist", start >= 0)
        val end = text.indexOf("\n}\n", start)
        assertTrue("$signature must end", end > start)
        return text.substring(start, end)
    }

    private fun assertInOrder(text: String, label: String, vararg parts: String) {
        var from = -1
        for (part in parts) {
            val at = text.indexOf(part)
            assertTrue("$label: '$part' must exist", at >= 0)
            assertTrue("$label: '$part' must come after the previous part", at > from)
            from = at
        }
    }

    /**
     * TA1: In `PlaylistListScreen.kt` with comments removed, takes `ManualPlaylistCard` and asserts the card Column's
     *   modifier order (the lifted card's opaque base, the fill, the lift tint, the selected tint, the border, the
     *   clickable) with NO body drag among them; that its `combinedClickable` carries a long-click only for the selection
     *   toggle (NORMAL and SUSPENDED answer null) and a tap that is the plain `onClick` (no guard: see TA3); that the Row
     *   starts with the handle before the art and has no start padding; that the body drag (`gestures.body`) is carried by
     *   exactly three STABLE carriers: a Box around the art (the crossfade's images, which come and go, carry nothing), the
     *   title Text, and one Box around the count line's three branches (none of them carries it); and by nothing from the
     *   warning glyph on through Play and Shuffle; and that the handle is given `gestures.handle`, never `body`.
     * TA2: A tap on a card opens it; a hold on its art, title or count line lifts it, and letting go in place does not open
     *   it, and never deletes it; a long-press on Play, Shuffle or the warning glyph is theirs and lifts nothing; the
     *   handle leads the card and the card's art, title and buttons keep their places.
     * TA3: Preserves Arrayed Shelf lock §5.1.1 ("the card's body (art, title, count line)"; a long-press that begins on
     *   Play, Shuffle or the glyph "does not start a drag"), §5.3.5 ("Long-press delete is retired ... `onLongClick =
     *   null`"), §5.3.6 (the modifier order is recorded) and the handle's leading 48dp footprint (it absorbs the 12dp start
     *   padding), and why the carriers are stable (Logis P1-1: a carrier that leaves composition mid-gesture drops the lift,
     *   leaves the up unconsumed and lets the Column's tap open the playlist). The tap needs no guard because the drag rides on a CHILD: the stock detector consumes the up that ends a
     *   lift, before the Column's clickable can see it (witnessed in real time, `PlaylistListShelfRealTimeTest`); a detector
     *   on the Column would be outer to the clickable and the hold-and-release would open the playlist (Ergonomicus F1).
     *   Catches the mutation that puts the body drag back on the Column (it would start from Play, the Errant's F2 and C3,
     *   and reopen F1), that drops it from the art, title or a count line, that restores a long-press Delete, or that moves
     *   the handle after the art.
     *   Settled Shelf amendment (a6e258dc6, 2026-11-02): the title's marquee is gated, `.basicMarquee(iterations = if
     *   (marqueeActive) Int.MAX_VALUE else 0)`, on its own line, followed on the next line by `.then(gestures.body)`;
     *   the source is not whitespace-collapsed, so the pin is the two lines as one fragment (marquee, newline, then the body carrier;
     *   a bare `.then(gestures.body))` would also match the art Box's earlier carrier, and `assertInOrder` searches from the start).
     */
    @Test
    fun `the card keeps the recorded modifier order, has no long-press delete and leads with the handle`() {
        val card = functionBody(list, "private fun ManualPlaylistCard(")
        assertInOrder(
            card, "the card Column's modifiers",
            "if (gestures.lifted) Modifier.background(MatteBlack, shape)",
            ".background(MatteBlack.copy(alpha = 0.45f), shape)",
            "if (gestures.lifted) Modifier.background(WarmWhiteAccent.copy(alpha = 0.15f), shape)",
            "if (selected) Modifier.background(WarmWhiteAccent.copy(alpha = 0.12f), shape)",
            ".border(1.dp, DimWhite.copy(alpha = 0.10f), shape)",
            ".combinedClickable(",
            "onClick = if (tapRole == ControlRole.SELECTION_TOGGLE) onToggleSelection else onClick,",
        )
        assertFalse("no tap guard: the drag is on a child", list.contains("latch"))
        val columnModifiers = card.substring(card.indexOf("    Column(\n        modifier = Modifier"), card.indexOf("DragHandleSlot("))
        assertFalse("the body drag is not on the Column", columnModifiers.contains("gestures.body"))
        assertTrue(card.contains("ControlRole.SUSPENDED, ControlRole.NORMAL -> null"))
        assertTrue(card.contains("drag = gestures.handle)"))
        assertEquals("the art's Box, the title, the count line's Box", 3, count(card, "gestures.body"))
        assertInOrder(
            card, "the body drag's carriers",
            "Box(modifier = Modifier.size(44.dp).clip(RoundedCornerShape(6.dp)).then(gestures.body)) {",
            "CyclingPlaylistArt(artUris = artUris, modifier = Modifier.fillMaxSize())",
            ".basicMarquee(iterations = if (marqueeActive) Int.MAX_VALUE else 0)\n                            .then(gestures.body))",
            "Icons.Outlined.WarningAmber",
            "Box(modifier = gestures.body) {",
            "CardActionButton(",
        )
        val glyphThroughCount = card.substring(card.indexOf("imageVector = Icons.Outlined.WarningAmber"))
            .let { it.substring(0, it.indexOf("Box(modifier = gestures.body) {")) }
        assertFalse("not on the warning glyph", glyphThroughCount.contains("gestures.body"))
        val countBranches = card.substring(card.indexOf("Box(modifier = gestures.body) {") + "Box(modifier = gestures.body) {".length, card.indexOf("CardActionButton("))
        assertFalse("not on any branch of the count line", countBranches.contains("gestures.body"))
        assertFalse("not on Play or Shuffle", card.substring(card.indexOf("CardActionButton(")).contains("gestures.body"))
        assertFalse("no long-press Delete", list.contains("onLongClick:"))
        assertFalse("no long-press Delete", list.contains("onLongClick = { playlistToDelete"))
        assertInOrder(
            card, "the Row's children",
            ".padding(top = 8.dp, bottom = 8.dp, end = 4.dp)",
            "DragHandleSlot(live = gestures.dragLive, drag = gestures.handle)",
            "CyclingPlaylistArt(",
        )
    }

    /**
     * TA1: Takes `DragHandleSlot` and asserts it is a `Box` of 48dp holding a 24dp `DragHandle` glyph, that its tint is
     *   `DimWhite` live and `DisabledDimWhite` otherwise, that its disabled state is semantics only, that the drag
     *   modifier is applied with `.then(drag)`, and that it names no `IconButton`, `clickable`, `combinedClickable`,
     *   `pointerInput` or `onClick` anywhere.
     * TA2: In the export mode a tap on the handle's place chooses the playlist, as a tap anywhere else on the card does:
     *   nothing under the handle swallows it; and the handle never shifts the card's content when the mode begins or ends.
     * TA3: Preserves Arrayed Shelf lock §5.1.1 ("The handle is not a button ... a plain `Box` carrying `draggableHandle`,
     *   never the detail page's `IconButton`"), §5.4 ("The handle stays composed ... drawn in `DisabledDimWhite` and
     *   carries no pointer node") and `reference_compose_disabled_clickable_swallows_taps.md`. Catches the mutation that
     *   makes the handle an `IconButton` or gives it a click handler, drops the disabled tint, or removes the handle in the
     *   mode.
     */
    @Test
    fun `the handle is a plain box with no pointer node of its own`() {
        val handle = functionBody(list, "private fun DragHandleSlot(")
        assertTrue(handle.contains("Box("))
        assertTrue(handle.contains(".size(48.dp)"))
        assertTrue(handle.contains("imageVector = Icons.Filled.DragHandle"))
        assertTrue(handle.contains("modifier = Modifier.size(24.dp)"))
        assertTrue(handle.contains("tint = if (live) DimWhite else DisabledDimWhite"))
        assertTrue(handle.contains(".semantics(mergeDescendants = true) { if (!live) disabled() }"))
        assertTrue(handle.contains(".then(drag)"))
        for (forbidden in listOf("IconButton", "clickable", "combinedClickable", "pointerInput", "onClick")) {
            assertFalse("the handle must not contain $forbidden", handle.contains(forbidden))
        }
    }

    /**
     * TA1: Takes the screen's `gesturesOf` and asserts the drag is live only where the card's DRAG role is NORMAL and its
     *   group is idle, and the swipe only where SWIPE is (both asked of `roleOf`, the one mapping to the
     *   `PlaylistTransferMode` predicate); that each drag modifier is built only under `if (dragLive)` and is the empty
     *   `Modifier` otherwise; that the handle carries BOTH the library's vertical detector and the hold (CC-2, ruled a), the
     *   hold chained after the vertical detector and built once for the body and the handle under the one `dragLive` flag;
     *   that the hold gives the `LongPress` haptic; and takes `DeleteSwipe` and asserts the one `SwipeToDismissBox` is
     *   composed UNCONDITIONALLY (no `if (live)` before it, no bare-card `else`, no `movableContentOf`) and is given
     *   `gesturesEnabled = live`.
     * TA2: In the export mode and while a group's write is pending, a card renders no drag modifier (and so its handle has no
     *   pointer node at all) and its swipe box has its gestures disabled but stays composed, so the card's content is never
     *   re-parented and no consuming pointer node lies over the selection toggle; the long-press is felt when a card is
     *   lifted, by its body or by its handle.
     * TA3: Preserves lock §5.4 as AMENDED by name at fork G3-F2 (Regent, 2026-10-30, "A: keep box composed": the box stays
     *   composed, gestures disabled while suspended) and §5.1.7 (DRAG and SWIPE inert while the window is open), I-AS-7 ("In
     *   the export mode only tap and long-press toggle, and nothing is swallowed"), and fork CC-2 with its C3 dual-start
     *   check (the order of the two detectors on the handle is what lets exactly one of them start). Catches the mutation
     *   that builds a drag modifier unconditionally, gates the handle's hold apart from its drag, chains the hold before the
     *   vertical detector, drops the hold from the handle, brings back the `if (live)` bypass (re-parenting the content and
     *   restarting every marquee in the group), or drops `gesturesEnabled = live`.
     */
    @Test
    fun `a card renders a drag modifier and a swipe box only where its roles are normal and its group idle`() {
        // A local function: it ends at the first line that is a lone four-space `}`.
        val gesturesAt = list.indexOf("fun ReorderableCollectionItemScope.gesturesOf(")
        assertTrue(gesturesAt >= 0)
        val gestures = list.substring(gesturesAt, list.indexOf("\n    }\n", gesturesAt))
        assertTrue(gestures.contains("val idle = !groupOf(group).busy"))
        assertTrue(gestures.contains("val dragLive = idle && roleOf(kind, PlaylistCardControl.DRAG, selectionMode, transfer) == ControlRole.NORMAL"))
        assertTrue(gestures.contains("val swipeLive = idle && roleOf(kind, PlaylistCardControl.SWIPE, selectionMode, transfer) == ControlRole.NORMAL"))
        // The hold (CC-2) is built once, under dragLive, and is the body's AND the handle's second detector.
        assertEquals(1, count(gestures, "val lift = if (dragLive) {\n            Modifier.longPressDraggableHandle("))
        assertEquals(1, count(gestures, "handle = if (dragLive) {\n                Modifier.draggableHandle("))
        assertEquals("both fall back to the empty Modifier, under one and the same flag", 2, count(gestures, "if (dragLive) {"))
        assertEquals("the hold falls back to the empty Modifier", 1, count(gestures, "} else {\n            Modifier\n        }"))
        assertEquals("the handle falls back to the empty Modifier", 1, count(gestures, "} else {\n                Modifier\n            },"))
        assertTrue(gestures.contains("dragGestureDetector = VerticalPressDrag"))
        assertEquals("one hold modifier in the file", 1, count(list, "Modifier.longPressDraggableHandle("))
        assertEquals("one press-drag handle modifier in the file", 1, count(list, "Modifier.draggableHandle("))
        // The hold is chained AFTER the vertical detector, so it is the innermost node and sees each event first: the C3
        // dual-start guarantee. Reversing the order would let both start on a hold followed by a move.
        assertInOrder(
            gestures, "the handle's two detectors",
            "Modifier.draggableHandle(", "dragGestureDetector = VerticalPressDrag", ").then(lift)",
        )
        assertEquals("the handle carries the hold once", 1, count(gestures, ").then(lift)"))
        assertEquals("the body is the hold alone", 1, count(gestures, "body = lift,"))
        assertTrue(gestures.contains("haptic.performHapticFeedback(HapticFeedbackType.LongPress)"))
        assertInOrder(
            gestures.substring(gestures.indexOf("Modifier.longPressDraggableHandle(")), "the hold",
            "onDragStarted = {", "liftedGroup = group", "haptic.performHapticFeedback(HapticFeedbackType.LongPress)",
            "onDragStopped = { liftedGroup = null }",
        )

        val swipe = functionBody(list, "private fun DeleteSwipe(")
        assertEquals("one swipe box in the file", 1, count(list, "SwipeToDismissBox("))
        assertEquals(1, count(swipe, "SwipeToDismissBox("))
        assertFalse("the swipe box is NOT conditional on the live flag", swipe.contains("if (live)"))
        assertFalse("no bare-card branch beside the box", swipe.contains("} else {"))
        assertFalse("the content is never moved between parents", swipe.contains("movableContentOf"))
        assertInOrder(
            swipe, "the box is composed unconditionally, its gestures from the live flag",
            ".wrapContentHeight(Alignment.Top, unbounded = true)", "SwipeToDismissBox(", "gesturesEnabled = live,", "backgroundContent = {",
        )
        assertEquals("the content is placed once", 1, count(swipe, "content()"))
    }

    /**
     * TA1: Asserts both groups' `ReorderableItem`s pass the library's `animateItemModifier` as `shelfItemMotion(` of their OWN
     *   group's glide; that each group's glide is live while a drag is in progress, while the group is frozen, or while its
     *   window is open (`busy`), and has a keeper; that no `animateItem()` with the library's default fades appears in the
     *   screen; and, in the state file, that `shelfItemMotion` gives `animateItem` a null fade-in, a null fade-out and the
     *   placement spring only under `glide.active`, and is the empty `Modifier` otherwise; that a glide is active while live
     *   or lingering, and its linger is held by a `delay` of `SHELF_GLIDE_LINGER_MS` that a return to live cancels.
     * TA2: The playlist cards slide when they are being reordered, and at no other time: the tab's other rows, which never
     *   animate, and the cards stay together when the list above them changes height; a swap, the drop and a failed save's
     *   revert are still seen to move.
     * TA3: Preserves fork CC-1 B' (RULED by the Regent, 2026-10-30: "the library's own `animateItemModifier` with no fades,
     *   and a placement spring only while a drag is live or the group's window is open") and lock I-AS-6. Catches the
     *   mutation that drops the argument (the library's default `animateItem()` returns), that gives a card a fade, that
     *   springs always, or that lets the spring go the moment the window closes (the revert would snap).
     */
    @Test
    fun `a shelf card glides only while its group is reordered, with no fades`() {
        assertEquals(1, count(list, "key = key, enabled = liftedGroup.let { it == null || it == ShelfGroup.FOLDER }, animateItemModifier = shelfItemMotion(folderGlide)) {"))
        assertEquals(1, count(list, "key = key, enabled = liftedGroup.let { it == null || it == ShelfGroup.MANUAL }, animateItemModifier = shelfItemMotion(manualGlide)) {"))
        assertTrue(list.contains("ShelfGlide { reorderState.isAnyItemDragging || folderGroup.frozen || folderGroup.busy }"))
        assertTrue(list.contains("ShelfGlide { reorderState.isAnyItemDragging || manualGroup.frozen || manualGroup.busy }"))
        assertEquals(1, count(list, "ShelfGlideKeeper(folderGlide)"))
        assertEquals(1, count(list, "ShelfGlideKeeper(manualGlide)"))
        assertFalse("the library's default animateItem (spring and fades) is gone", list.contains("animateItem()"))
        assertFalse("nor is it called in the screen at all", list.contains("animateItem("))

        val motion = reorder.substring(reorder.indexOf("internal fun LazyItemScope.shelfItemMotion("))
            .let { it.substring(0, it.indexOf("\n    }\n") + 7) }
        assertInOrder(
            motion, "shelfItemMotion",
            "if (glide.active) {",
            "Modifier.animateItem(fadeInSpec = null, placementSpec = ShelfPlacementSpring, fadeOutSpec = null)",
            "} else {\n        Modifier\n    }",
        )
        assertTrue(reorder.contains("val active: Boolean get() = live() || lingering"))
        assertInOrder(
            reorder.substring(reorder.indexOf("suspend fun follow(isLive: Boolean) {")), "the linger",
            "if (isLive) {", "lingering = true", "} else if (lingering) {", "delay(SHELF_GLIDE_LINGER_MS)", "lingering = false",
        )
        assertTrue(reorder.contains("LaunchedEffect(live) { glide.follow(live) }"))
        assertTrue(reorder.contains("spring<IntOffset>(\n    stiffness = Spring.StiffnessMediumLow,"))
    }

    /**
     * TA1: Takes the `rememberReorderableLazyListState` block and asserts it resolves the move by key through
     *   `resolveShelfMove` against the order each group shows, returns when it is refused, freezes both groups before the
     *   first mirror move, records the start before the move, counts the move and writes nothing to a store; and asserts
     *   both groups' cards are `ReorderableItem`s whose `enabled` flag excludes them while the OTHER group is lifted.
     * TA2: A card carried over the other group of cards lands in its own group, and the other group's cards do not shuffle
     *   aside for it; nothing is written until the card is let go.
     * TA3: Preserves I-AS-1 (confinement in two layers: the model guard by key, and the visual exclusion
     *   `enabled = false` on the other group) and I-AS-2 (no write mid-drag). Catches the mutation that maps the move by
     *   index, drops the refusal, writes in `onMove`, or leaves the other group enabled while a card is lifted.
     */
    @Test
    fun `the move is resolved by key, refused across groups, and the other group is excluded while a card is lifted`() {
        val start = list.indexOf("val reorderState = rememberReorderableLazyListState(listState) { from, to ->")
        assertTrue(start >= 0)
        val onMove = list.substring(start, list.indexOf("\n    }\n", start))
        assertInOrder(
            onMove, "onMove",
            "resolveShelfMove(",
            "?: return@rememberReorderableLazyListState",
            "folderGroup.freeze(folderFeed.storeOrder)",
            "manualGroup.freeze(manualFeed.storeOrder)",
            "state.tracker.onMove { state.mirror.toList() }",
            "moveTick++",
            "state.mirror.add(move.to, state.mirror.removeAt(move.from))",
        )
        assertFalse("nothing is written mid-drag", onMove.contains("reorder("))
        assertFalse("nothing is written mid-drag", onMove.contains("settle("))
        assertFalse("the move is by key, not by the LazyColumn's index", onMove.contains("from.index") || onMove.contains("to.index"))
        assertEquals(1, count(list, "key = key, enabled = liftedGroup.let { it == null || it == ShelfGroup.FOLDER }"))
        assertEquals(1, count(list, "key = key, enabled = liftedGroup.let { it == null || it == ShelfGroup.MANUAL }"))
        assertEquals("exactly two reorderable groups", 2, count(list, "ReorderableItem(reorderState,"))
    }

    /**
     * TA1: Takes the settle collect and asserts it reads the drag state with the move counter through one `snapshotFlow`,
     *   asks each group's tracker, opens each group's window through `settle` BEFORE it releases the group's freeze, and
     *   clears the lifted group; takes `settle` and asserts the window is set synchronously, then the write is launched
     *   once and its answer is evaluated against the LATEST feed.
     * TA2: Letting go of a card saves the order once, and the cards never show the old order between the drop and the
     *   waiting state; an answer that arrives after the flow has already ticked still releases the cards.
     * TA3: Preserves lock §5.1.4 (settle once, at the settle edge), §5.1.6 (opened at the settle edge, synchronously) and the
     *   G2 carry (2) (`Applied.order` evaluated against the latest flow value). Catches the mutation that releases the freeze
     *   before the window opens (a one-frame snap-back), launches the write per move, or reads the feed captured at the
     *   settle for the answer.
     */
    @Test
    fun `the settle opens each window before releasing its group and answers against the latest feed`() {
        val collect = list.substring(list.indexOf("snapshotFlow { reorderState.isAnyItemDragging to moveTick }"))
            .let { it.substring(0, it.indexOf("\n    }\n")) }
        assertInOrder(
            collect, "the settle collect",
            "folderGroup.tracker.onDragState(dragging,",
            "manualGroup.tracker.onDragState(dragging,",
            "folderSettled?.let { settle(ShelfGroup.FOLDER, it) }",
            "manualSettled?.let { settle(ShelfGroup.MANUAL, it) }",
            "folderGroup.frozen = false",
            "manualGroup.frozen = false",
            "liftedGroup = null",
        )
        val settle = list.substring(list.indexOf("fun settle(group: ShelfGroup, settledIds: List<String>) {"))
            .let { it.substring(0, it.indexOf("\n    }\n")) }
        assertInOrder(
            settle, "settle",
            "ShelfOrderSettle.settle(state.window, settledIds, feed.readable)",
            "state.window = step.window",
            "scope.launch {",
            "feed.reorder(write)",
            "val latest = feedOf(group)",
            "ShelfOrderSettle.answered(state.window, result, latest.storeOrder, latest.readable)",
            "state.window = answer.window",
            "if (answer.told) currentOnShelfOrderFailed()",
        )
        assertEquals("one write per settle", 1, count(list, "feed.reorder(write)"))
        assertTrue(reorder.contains("LaunchedEffect(group.window, storeOrder, readable) {"))
        assertTrue(reorder.contains("group.window = ShelfOrderSettle.ticked(group.window, storeOrder, readable)"))
        assertEquals(1, count(list, "ShelfWindowTick(folderGroup, folderStoreOrder, !rootedUnreadable)"))
        assertEquals(1, count(list, "ShelfWindowTick(manualGroup, manualStoreOrder, true)"))
    }

    /**
     * TA1: Takes `DeleteSwipe` and asserts the delete layer is drawn in a `drawBehind` that reads `requireOffset()` (once,
     *   and only there), draws nothing at an offset of zero or less revealed, clips to the card's corner, draws only from
     *   the revealed left edge; that no `currentValue` is read for the layer; that the reset rule is
     *   `raised && !pending && !collapsing` running `dismissState.reset()` and lowering `raised` only AFTER it, in a `finally`
     *   (the effect's own key: lowered first, the recomposition cancels the reset at its first frame, found on the emulator
     *   at the G3 first run); that the collapse is over the measured height,
     *   not a constant; and that the swipe is end to start only.
     * TA2: A card at rest looks exactly as it did; as it is swiped, a red strip with a bin appears only where the card has
     *   moved away, with the card's rounded corner; cancelling by Cancel, the scrim or Back puts the card back, and the
     *   next swipe asks again; a confirmed delete shrinks the card over its own height.
     * TA3: Preserves lock §5.3.2 (reset on every non-confirm exit), §5.3.3 (collapse over the card's own measured height),
     *   §5.3.4 (the layer is read from the offset in the draw phase, drawn only in the uncovered strip, clipped to the
     *   10dp shape, nothing at offset zero) and I-AS-4. Catches the mutation that reads `currentValue` for the layer,
     *   draws it under the card, collapses over 64dp, or drops the reset.
     */
    @Test
    fun `the delete layer is drawn in the draw phase, the card resets on every non-confirm exit and collapses over its own height`() {
        val swipe = functionBody(list, "private fun DeleteSwipe(")
        assertEquals(1, count(swipe, "requireOffset()"))
        assertInOrder(
            swipe, "the layer",
            "drawBehind {", "val revealed = -dismissState.requireOffset()", "if (revealed <= 0f) return@drawBehind",
            "clipPath(shape) {", "clipRect(left = (size.width - revealed).coerceAtLeast(0f)) {", "drawRect(error.copy(alpha = 0.2f))",
        )
        assertTrue(swipe.contains("CornerRadius(CardCorner.toPx())"))
        assertEquals("the swipe's value is read only to raise the dialog", 2, count(swipe, "dismissState.currentValue"))
        assertFalse(swipe.contains("dismissState.targetValue"))
        assertInOrder(swipe, "the reset", "if (raised && !pending && !collapsing) {", "dismissState.reset()", "} finally {", "raised = false")
        assertInOrder(swipe, "the raise", "dismissState.currentValue == SwipeToDismissBoxValue.EndToStart && !raised", "raised = true", "onSwiped()")
        assertTrue(swipe.contains("enableDismissFromStartToEnd = false"))
        assertTrue(swipe.contains("enableDismissFromEndToStart = true"))
        assertTrue(swipe.contains("Modifier.height(collapseHeight).clipToBounds().alpha(collapseAlpha)"))
        assertTrue(swipe.contains("onSizeChanged { if (!collapsing) measuredHeightPx = it.height }"))
        assertFalse("not the track row's constant", swipe.contains("64.dp"))
        assertFalse(swipe.contains("heightIn(max = collapseHeight)"))
        assertTrue("the card's own corner", list.contains("private val CardCorner = 10.dp"))
        assertTrue(list.contains("val shape = RoundedCornerShape(CardCorner)"))
    }

    /**
     * TA1: Reads `MainActivity.kt`, `PlaybackViewModel.kt` and `RootedScrollTexts.kt`; asserts the Playlists route hands
     *   the list `onReorderManual`, `onReorderRooted` and `onShelfOrderFailed` (saying `SHELF_ORDER_NOT_SAVED`), that each
     *   ViewModel entry point returns `ShelfOrderResult.Failed` for an unbound store, runs the store call in
     *   `viewModelScope` and awaits it, and that the `Failed` line is a constant of `RootedScrollTexts`.
     * TA2: A reorder the Engine could not save is told to the listener, and a save that is under way when the listener leaves
     *   the tab still completes.
     * TA3: Preserves `charter.md` §VI.1 / "never hide truth" (a failed order write is said, never swallowed; lock §3) and the
     *   house shape of `rootedEdit` (a write is run in `viewModelScope`, so a cancelled caller cannot orphan it). Catches the
     *   mutation that drops the telling, runs the write in the caller's scope, or answers success for an unbound store.
     */
    @Test
    fun `the host wires both reorders and tells a failure, and the view model awaits each write in its own scope`() {
        val main = source("MainActivity.kt")
        assertEquals(1, count(main, "onReorderManual = { viewModel.reorderManualPlaylists(it) },"))
        assertEquals(1, count(main, "onReorderRooted = { viewModel.reorderRootedPlaylists(it) },"))
        assertEquals(1, count(main, "RootedScrollTexts.SHELF_ORDER_NOT_SAVED"))
        assertTrue(main.contains("onShelfOrderFailed = {"))
        val vm = source("ui/viewmodel/PlaybackViewModel.kt")
        assertTrue(vm.contains("suspend fun reorderManualPlaylists(orderedIds: List<String>): ShelfOrderResult {"))
        assertTrue(vm.contains("suspend fun reorderRootedPlaylists(orderedIds: List<String>): ShelfOrderResult {"))
        assertTrue(vm.contains("val repo = playlistRepository ?: return ShelfOrderResult.Failed\n        return viewModelScope.async { repo.reorderPlaylists(orderedIds) }.await()"))
        assertTrue(vm.contains("val store = rootedScrollStore ?: return ShelfOrderResult.Failed\n        return viewModelScope.async { store.reorder(orderedIds) }.await()"))
        val texts = source("ui/viewmodel/RootedScrollTexts.kt")
        assertTrue(texts.contains("const val SHELF_ORDER_NOT_SAVED ="))
    }

    /**
     * TA1: Takes `feedOf` and `groupOf` and the two `ShelfFeed(` lines of `PlaylistListScreen.kt`, and the ViewModel's
     *   `observeManualPlaylists`; asserts the folder group is wired to the folder rules and `onReorderRooted` and
     *   `!rootedUnreadable`, the manual group to the manual playlists, `onReorderManual` and `true`, that each group's
     *   window tick is given its own order and readability, and that the manual collector has no `.catch`.
     * TA2: A drag in the folder cards writes the folder store and a drag in the manual cards writes the manual store, each
     *   judged against its own flow; and the manual cards are always "readable" because their reader cannot end quietly:
     *   a failure there ends the process rather than leaving the cards waiting.
     *   This is also where the reducer's ids-only keying is pinned at source (`rootedRules.map { it.id }`,
     *   `manualPlaylists.map { it.id }`): a card whose content changed under an unchanged id set closes the window by
     *   projection BECAUSE the reducer is only ever handed ids (the Scrutator's "same id set, one id's content changed" row;
     *   its reducer-level test could not fail on content and was removed).
     * TA3: Preserves I-AS-1 (a group is only ever written through its own store), I-AS-3 (no window without an exit; the
     *   manual group's `readable == true` rests on the collector having no `catch`, G3 Veritas, Juris and Scrutator) and the
     *   Scrutator's G2 carry (3). Catches the mutation that swaps the two groups' feeds, hands a group the other's order or
     *   store, or adds a `.catch` to the manual collector (its flow could then end quietly with a window open over
     *   a `readable` that is still true).
     */
    @Test
    fun `each group is wired to its own order, store and readability, and the manual collector has no catch`() {
        assertTrue(list.contains("fun groupOf(group: ShelfGroup) = if (group == ShelfGroup.FOLDER) folderGroup else manualGroup"))
        assertTrue(list.contains("fun feedOf(group: ShelfGroup) = if (group == ShelfGroup.FOLDER) folderFeed else manualFeed"))
        assertEquals(1, count(list, "val folderFeed by rememberUpdatedState(ShelfFeed(folderStoreOrder, !rootedUnreadable, onReorderRooted))"))
        assertEquals(1, count(list, "val manualFeed by rememberUpdatedState(ShelfFeed(manualStoreOrder, true, onReorderManual))"))
        assertTrue(list.contains("val folderStoreOrder = remember(rootedRules) { rootedRules.map { it.id } }"))
        assertTrue(list.contains("val manualStoreOrder = remember(manualPlaylists) { manualPlaylists.map { it.id } }"))
        assertEquals(1, count(list, "ShelfWindowTick(folderGroup, folderStoreOrder, !rootedUnreadable)"))
        assertEquals(1, count(list, "ShelfWindowTick(manualGroup, manualStoreOrder, true)"))
        val vm = source("ui/viewmodel/PlaybackViewModel.kt")
        val start = vm.indexOf("private fun observeManualPlaylists(")
        assertTrue(start >= 0)
        val collector = vm.substring(start, vm.indexOf("\n    }\n", start))
        assertTrue(collector.contains("plRepo.playlists.collect {"))
        assertFalse("the manual group's readable == true rests on this", collector.contains(".catch"))
    }

    /**
     * TA1: Reads the detail screen and the shelf's state file; asserts `DragSettleTracker` is declared generic over its key,
     *   the detail page constructs it with `Long`, the shelf's groups with `String`, and the folder and manual groups each
     *   hold their own tracker.
     * TA2: The detail page's track reorder and the Playlists tab's card reorder are one settle-edge mechanism, not two.
     * TA3: Preserves lock §5.1.4 ("`DragSettleTracker` is generalized over its key type ... one mechanism") and the
     *   Reductor's posed question (generalize, not a string-keyed sibling). Catches the mutation that forks a second tracker
     *   class.
     */
    @Test
    fun `one tracker serves the detail page and the shelf`() {
        val detail = stripComments(source("ui/screens/PlaylistDetailScreen.kt"))
        assertEquals(1, count(detail, "internal class DragSettleTracker<K> {"))
        assertEquals(1, count(detail, "DragSettleTracker<Long>()"))
        assertEquals(1, count(reorder, "val tracker = DragSettleTracker<String>()"))
        assertEquals("no second tracker class", 0, count(list, "class DragSettleTracker") + count(reorder, "class DragSettleTracker"))
    }
}
