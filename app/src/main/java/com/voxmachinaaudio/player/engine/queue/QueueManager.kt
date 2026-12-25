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

package com.voxmachinaaudio.player.engine.queue

import com.voxmachinaaudio.player.engine.workflow.OneFilePlaybackRequest
import java.util.Collections
import kotlin.random.Random

/**
 * Pure Kotlin queue navigation.
 * No Android dependencies. No coordinator concerns.
 * Fully testable on plain JVM.
 *
 * Owns the shuffle permutation — sub-charter Law Q8.
 * Coordinator queries traversal order from here.
 *
 * @param random Injectable random source. Pass a seeded [Random] for
 *   deterministic shuffle in tests.
 */
class QueueManager(
    tracks: List<OneFilePlaybackRequest>,
    repeatMode: RepeatMode = RepeatMode.OFF,
    shuffleMode: ShuffleMode = ShuffleMode.OFF,
    private val random: Random = Random.Default,
) {
    companion object {
        /** If elapsed playback exceeds this, retreat restarts current track. Law Q3. */
        const val PREVIOUS_TRACK_THRESHOLD_MS = 3000L
    }

    private val _tracks = tracks.toMutableList()
    private var _currentIndex: Int = if (tracks.isEmpty()) -1 else 0
    private var _repeatMode: RepeatMode = repeatMode
    private var _shuffleMode: ShuffleMode = shuffleMode
    private var _shuffleOrder: MutableList<Int>? = null
    /** Position within the shuffle order (not the track index). */
    private var _shufflePosition: Int = 0

    /** Monotonic entry ID counter. Unique per queue lifetime. */
    private var _nextEntryId: Long = tracks.size.toLong()
    /** Stable entry IDs — parallel to [_tracks]. Survives removals and shuffles. */
    private val _entryIds: MutableList<Long> = (0L until tracks.size).toMutableList()

    /**
     * [trueNextEntryId] as of the last change (null under RepeatMode.ONE), rewritten by every change in the caller's
     * own lock hold, for a reader that may not take that lock.
     */
    @Volatile var publishedNextEntryId: Long? = null
        private set

    init {
        if (shuffleMode == ShuffleMode.ON && _tracks.isNotEmpty()) {
            activateShuffle()
        }
        publishNext()
    }

    private fun publishNext() {
        publishedNextEntryId = if (_repeatMode == RepeatMode.ONE) null else trueNextEntryId()
    }

    /** The request of the entry [entryId], or null when it has left the queue. */
    fun trackOfEntryId(entryId: Long): OneFilePlaybackRequest? = _tracks.getOrNull(_entryIds.indexOf(entryId))

    /**
     * Move the pointer to [to] only when the current entry is [from] and the true next one is [to]. Same lock rule as
     * every other mutator: the caller holds the queue lock.
     */
    fun advanceIfNext(from: Long, to: Long): Boolean =
        currentEntryId() == from && trueNextEntryId() == to && advanceToEntryId(to)


    fun currentTrack(): OneFilePlaybackRequest? =
        if (_currentIndex in _tracks.indices) _tracks[_currentIndex] else null

    val shuffleMode: ShuffleMode get() = _shuffleMode

    /**
     * Peek at the next track without advancing.
     *
     * RepeatMode.OFF → null at end of queue.
     * RepeatMode.ONE → always returns current track.
     * RepeatMode.ALL → wraps from last to first.
     */
    fun nextTrack(): OneFilePlaybackRequest? {
        if (_tracks.isEmpty()) return null
        if (_repeatMode == RepeatMode.ONE) return currentTrack()

        val nextIdx = resolveNextIndex() ?: return null
        return _tracks[nextIdx]
    }

    /**
     * Stable entry id of the current track, or null when the queue has none.
     */
    fun currentEntryId(): Long? =
        if (_currentIndex in _entryIds.indices) _entryIds[_currentIndex] else null

    /**
     * Stable entry id of the track [nextTrack] would name, or null when there is no DISTINCT next
     * track: end of queue under RepeatMode.OFF, and RepeatMode.ONE (which restarts cold; repeat-one is
     * out of the Passage's scope). A one-track queue under RepeatMode.ALL wraps to itself and is null
     * for the same reason. Wraps from last to first under RepeatMode.ALL and follows the shuffle order.
     */
    fun nextEntryId(): Long? {
        if (_tracks.isEmpty() || _repeatMode == RepeatMode.ONE) return null
        val nextIdx = resolveNextIndex() ?: return null
        if (nextIdx == _currentIndex) return null
        return if (nextIdx in _entryIds.indices) _entryIds[nextIdx] else null
    }

    /**
     * Stable entry id of the track that plays next, exactly as [peekTrack] (offset 1) names it, or null when
     * nothing follows. Unlike [nextEntryId] it is NOT distinct-from-current: RepeatMode.ONE names the current
     * entry, and a one-track queue under RepeatMode.ALL wraps to itself. Follows the shuffle order and the
     * RepeatMode.ALL wrap. The one predicate: the edit-time helper, the
     * late prewarm-result check and the bridge's staging re-verify all call it; none recomputes it.
     */
    fun trueNextEntryId(): Long? {
        if (_tracks.isEmpty()) return null
        if (_repeatMode == RepeatMode.ONE) return currentEntryId()
        val position = if (_shuffleMode == ShuffleMode.ON) {
            val order = _shuffleOrder ?: return null
            if (order.getOrNull(_shufflePosition) == _currentIndex) _shufflePosition
            else order.indexOf(_currentIndex).takeIf { it >= 0 } ?: return null
        } else {
            _shufflePosition
        }
        val nextIdx = resolveNextIndex(_currentIndex, position) ?: return null
        return if (nextIdx in _entryIds.indices) _entryIds[nextIdx] else null
    }

    /**
     * Peek at the previous track without retreating.
     */
    fun previousTrack(): OneFilePlaybackRequest? {
        if (_tracks.isEmpty()) return null
        val prevIdx = resolvePreviousIndex() ?: return null
        return _tracks[prevIdx]
    }


    /** Move to next track. No-op if no next track exists. */
    fun advance() {
        if (_tracks.isEmpty()) return
        if (_repeatMode == RepeatMode.ONE) return // current track restarts

        val nextIdx = resolveNextIndex() ?: return
        _currentIndex = nextIdx
        if (_shuffleMode == ShuffleMode.ON) {
            advanceShufflePosition()
        }
        publishNext()
    }

    /**
     * Move to previous track, or restart current track if [elapsedMs] exceeds threshold.
     * Law Q3.
     */
    fun retreat(elapsedMs: Long = 0L) {
        if (_tracks.isEmpty()) return
        if (elapsedMs > PREVIOUS_TRACK_THRESHOLD_MS) return // restart current — no index change

        val prevIdx = resolvePreviousIndex() ?: return
        _currentIndex = prevIdx
        if (_shuffleMode == ShuffleMode.ON) {
            retreatShufflePosition()
        }
        publishNext()
    }

    /** Jump to specific index. Clamps to valid range. */
    fun jumpTo(index: Int) {
        if (_tracks.isEmpty()) return
        _currentIndex = index.coerceIn(_tracks.indices)
        if (_shuffleMode == ShuffleMode.ON) {
            val pos = _shuffleOrder?.indexOf(_currentIndex)
            if (pos != null && pos >= 0) _shufflePosition = pos
        }
        publishNext()
    }

    /**
     * [jumpTo] for a restart of this queue. Under shuffle a start entry further on in the play order is first moved to
     * directly before the pointer's entry, so the pointer's entry plays after it and none is passed over; the order of the others
     * stands. [moveDisplayEntry] cannot do this, as it never moves onto the pointer's place.
     */
    fun resumeAt(index: Int) {
        val order = _shuffleOrder
        if (_shuffleMode == ShuffleMode.ON && order != null) {
            val target = order.indexOf(index.coerceAtMost(_tracks.lastIndex))
            if (target > _shufflePosition) Collections.rotate(order.subList(_shufflePosition, target + 1), 1)
        }
        jumpTo(index)
    }

    /**
     * Replace the current track list and reset navigation state.
     *
     * Clears any active shuffle permutation. Repeat and shuffle modes
     * are preserved — the caller (coordinator) controls mode state.
     *
     * @param tracks New track list.
     * @param startIndex Initial position in the new list.
     */
    fun loadTracks(tracks: List<OneFilePlaybackRequest>, startIndex: Int = 0) {
        _tracks.clear()
        _tracks.addAll(tracks)
        _currentIndex = if (_tracks.isEmpty()) -1
            else startIndex.coerceIn(_tracks.indices)
        _shuffleOrder = null
        _shufflePosition = 0
        // Re-mint entry IDs from the monotonic counter — the old queue's ids are never reused, so a
        // stale id misses in the new queue instead of naming one of its entries
        _entryIds.clear()
        for (i in tracks.indices) { _entryIds.add(_nextEntryId++) }
        if (_shuffleMode == ShuffleMode.ON && _tracks.isNotEmpty()) {
            activateShuffle()
        }
        publishNext()
    }


    fun setRepeatMode(mode: RepeatMode) {
        _repeatMode = mode
        publishNext()
    }

    /**
     * Toggle shuffle mode. Law Q7, Q9.
     *
     * OFF→ON: Compute Fisher-Yates permutation. Current track anchored.
     * ON→OFF: Clear permutation. Current track preserved at natural index.
     */
    fun setShuffleMode(mode: ShuffleMode) {
        if (mode == _shuffleMode) return
        _shuffleMode = mode
        if (mode == ShuffleMode.ON) {
            activateShuffle()
        } else {
            _shuffleOrder = null
            _shufflePosition = 0
        }
        publishNext()
    }


    fun addTrack(request: OneFilePlaybackRequest) {
        _tracks.add(request)
        _entryIds.add(_nextEntryId++)
        if (_currentIndex == -1) _currentIndex = 0
        if (_shuffleMode == ShuffleMode.ON) {
            _shuffleOrder?.let { order ->
                val newIdx = _tracks.size - 1
                val remaining = order.size - _shufflePosition
                val insertPos = if (order.isEmpty() || remaining <= 0) order.size
                    else (_shufflePosition + 1 + random.nextInt(remaining))
                        .coerceAtMost(order.size)
                order.add(insertPos, newIdx)
            }
        }
        publishNext()
    }

    /**
     * Insert tracks immediately after the currently playing track.
     * "Play next" semantics — inserted in order at currentIndex + 1.
     * Adjusts shuffle order: inserts immediately after shuffle position.
     */
    fun insertAfterCurrent(tracks: List<OneFilePlaybackRequest>) {
        if (tracks.isEmpty()) return
        val insertAt = if (_currentIndex == -1) 0 else _currentIndex + 1
        _tracks.addAll(insertAt, tracks)
        val newIds = tracks.map { _nextEntryId++ }
        _entryIds.addAll(insertAt, newIds)
        if (_currentIndex == -1) _currentIndex = 0
        if (_shuffleMode == ShuffleMode.ON) {
            _shuffleOrder?.let { order ->
                // Adjust existing indices >= insertAt
                for (i in order.indices) {
                    if (order[i] >= insertAt) {
                        order[i] = order[i] + tracks.size
                    }
                }
                // Insert new indices right after current shuffle position
                for (offset in tracks.indices) {
                    val newIdx = insertAt + offset
                    val shuffleInsertPos = (_shufflePosition + 1 + offset).coerceAtMost(order.size)
                    order.add(shuffleInsertPos, newIdx)
                }
            }
        }
        publishNext()
    }

    fun removeTrack(index: Int) {
        if (index !in _tracks.indices) return
        _tracks.removeAt(index)
        _entryIds.removeAt(index)
        if (_tracks.isEmpty()) {
            _currentIndex = -1
        } else if (index < _currentIndex) {
            _currentIndex--
        } else if (index == _currentIndex) {
            _currentIndex = _currentIndex.coerceAtMost(_tracks.size - 1)
        }
        if (_shuffleMode == ShuffleMode.ON && _tracks.isNotEmpty()) {
            rebuildShuffleAfterRemoval(index)
        } else if (_tracks.isEmpty()) {
            _shuffleOrder = null
            _shufflePosition = 0
        }
        publishNext()
    }

    /** Peek N tracks ahead without mutating state.
     *  offset=1 ≡ nextTrack(). Wraps for RepeatMode.ALL. */
    fun peekTrack(offset: Int): OneFilePlaybackRequest? {
        if (_tracks.isEmpty() || offset <= 0) return null
        if (_repeatMode == RepeatMode.ONE) return currentTrack()

        var idx = _currentIndex
        repeat(offset) {
            val next = if (_shuffleMode == ShuffleMode.ON) {
                val order = _shuffleOrder ?: return null
                val pos = order.indexOf(idx)
                if (pos < 0) return null
                val nextPos = pos + 1
                when {
                    nextPos < order.size -> order[nextPos]
                    _repeatMode == RepeatMode.ALL -> order[0]
                    else -> return null
                }
            } else {
                val nextIdx = idx + 1
                when {
                    nextIdx < _tracks.size -> nextIdx
                    _repeatMode == RepeatMode.ALL -> 0
                    else -> return null
                }
            }
            idx = next
        }
        return if (idx in _tracks.indices) _tracks[idx] else null
    }

    /**
     * The raw queue index [advanceTo] would land on for [track], or -1: identity first (a duplicate resolves to the
     * item's own queue identity, under shuffle too), then value equality. The one mapping, shared with
     * [QueueEventBridge.audibleQueueIndex].
     */
    fun indexOfTrack(track: OneFilePlaybackRequest): Int {
        val byIdentity = _tracks.indexOfFirst { it === track }
        return if (byIdentity >= 0) byIdentity else _tracks.indexOf(track)  // fallback to value equality
    }

    /** Advance queue to a specific track by identity. Prefers reference identity
     *  (===) for duplicate handling, falls back to value equality (==) for reconstructed tracks. */
    fun advanceTo(track: OneFilePlaybackRequest): Boolean = advanceToIndex(indexOfTrack(track))

    /**
     * Move the pointer to the entry with the stable [entryId], or return false and leave the pointer untouched when
     * that entry has left the queue (fails closed: no fallback to identity or value equality). A duplicate request
     * instance resolves to its own entry. Used for the pointer return of a drain-swap commit.
     */
    fun advanceToEntryId(entryId: Long): Boolean = advanceToIndex(rawIndexOfEntryId(entryId))

    private fun advanceToIndex(idx: Int): Boolean {
        if (idx < 0) return false
        _currentIndex = idx
        // Update shuffle position if shuffle is active
        if (_shuffleMode == ShuffleMode.ON) {
            val order = _shuffleOrder
            if (order != null) {
                val pos = order.indexOf(idx)
                if (pos >= 0) _shufflePosition = pos
            }
        }
        publishNext()
        return true
    }


    /**
     * Move the track at [fromDisplay] to [toDisplay] in display space.
     *
     * Display space is the playback order as seen by the UI:
     * - Shuffle OFF → display index == raw index.
     * - Shuffle ON  → display index is position within [_shuffleOrder].
     *
     * Guard: rejects if either endpoint is the currently-playing
     * display index — the current track is the immovable anchor.
     * Also rejects no-op moves ([fromDisplay] == [toDisplay]).
     *
     * No [currentGeneration] is touched here — reorder is a queue-shape
     * mutation only. The caller publishes.
     */
    fun moveDisplayEntry(fromDisplay: Int, toDisplay: Int) {
        val currentDisplayIndex = if (_shuffleMode == ShuffleMode.ON) _shufflePosition else _currentIndex
        // Guard: reject no-op and current-track anchor violations
        if (fromDisplay == toDisplay ||
            fromDisplay == currentDisplayIndex ||
            toDisplay == currentDisplayIndex
        ) return

        // Only the span between the two places moves, so the cost does not grow with the queue.
        val span = minOf(fromDisplay, toDisplay)..maxOf(fromDisplay, toDisplay)
        val distance = if (fromDisplay < toDisplay) -1 else 1

        // Move convention: removeAt(from) then add(to, …) with `to` used DIRECTLY —
        // the dragged element ends up at display index `to` in the final list. This
        // matches the sh.calvin.reorderable onMove contract that feeds this method in
        // production (see PlaybackViewModel.moveQueueItem → the rail's onMove, mirroring
        // the shipped PlaylistDetailScreen handler: `removeAt(from); add(to, moved)`).
        // (Corrects the rev3 "adjustedTo = to-1" convention, which did not match the
        // library and mis-placed every forward drag by one.)
        if (_shuffleMode == ShuffleMode.OFF) {
            // Display == raw. Mutate _tracks and parallel _entryIds.
            val from = fromDisplay
            val to = toDisplay

            Collections.rotate(_tracks.subList(span.first, span.last + 1), distance)
            Collections.rotate(_entryIds.subList(span.first, span.last + 1), distance)

            // Repin _currentIndex if a cross-boundary move shifts it. Standard
            // removeAt(from)+add(to) index-tracking; the guard excludes from/to ==
            // _currentIndex, so the >= / <= edges are reached only via cross-boundary.
            if (from < _currentIndex && to >= _currentIndex) {
                _currentIndex--
            } else if (from > _currentIndex && to <= _currentIndex) {
                _currentIndex++
            }
            // else: both-before-current or both-after-current → _currentIndex unchanged.
        } else {
            // Shuffle ON. Mutate _shuffleOrder only; _tracks/_entryIds are untouched
            // (the shuffle owns only the permutation — Q-law).
            val order = _shuffleOrder ?: return

            Collections.rotate(order.subList(span.first, span.last + 1), distance)

            // Keep _shufflePosition on the playing raw track: it shifts by one only when the move crosses it, and the
            // whole-order search is the fallback.
            val shifted = _shufflePosition + if (_shufflePosition in span) distance else 0
            _shufflePosition = if (order.getOrNull(shifted) == _currentIndex) shifted
                else order.indexOf(_currentIndex).coerceAtLeast(0)
        }
        publishNext()
    }

    /** Resolve a stable entry id to its current raw index, or -1 if absent.
     *  Identity-targeted removal (witness over surrogate) — the rail deletes by
     *  entryId so a stale display/raw index from a just-reordered tile cannot
     *  delete the wrong track. */
    fun rawIndexOfEntryId(entryId: Long): Int = _entryIds.indexOf(entryId)


    fun snapshot(): TrackQueue = TrackQueue(
        tracks = _tracks.toList(),
        currentIndex = _currentIndex,
        repeatMode = _repeatMode,
        shuffleMode = _shuffleMode,
        shuffleOrder = _shuffleOrder?.toList(),
    )

    /**
     * Display-ordered track list for the queue browser UI.
     * Shuffle-resolved when [ShuffleMode.ON]. UI never computes ordering.
     *
     * Returns (entries in playback order, currentDisplayIndex).
     */
    fun displayOrderSnapshot(): Pair<List<QueueDisplayEntry>, Int> {
        if (_tracks.isEmpty()) return emptyList<QueueDisplayEntry>() to -1
        val order = _shuffleOrder
        return if (_shuffleMode == ShuffleMode.ON && order != null) {
            val entries = order.mapIndexed { displayIdx, rawIdx ->
                QueueDisplayEntry(displayIdx, rawIdx, _entryIds[rawIdx], _tracks[rawIdx])
            }
            entries to _shufflePosition
        } else {
            val entries = _tracks.mapIndexed { idx, req ->
                QueueDisplayEntry(idx, idx, _entryIds[idx], req)
            }
            entries to _currentIndex
        }
    }

    /**
     * The current entry followed by at most [limit] later ones, in play order (no Repeat ALL wrap). Empty when there
     * is no current entry. Costs the window, not the queue.
     */
    fun displayWindow(limit: Int): List<QueueDisplayEntry> {
        if (_currentIndex !in _tracks.indices) return emptyList()
        val order = if (_shuffleMode == ShuffleMode.ON) _shuffleOrder else null
        val position = if (order != null) _shufflePosition else _currentIndex
        val last = minOf(position + limit, (order?.size ?: _tracks.size) - 1)
        return (position..last).map { display ->
            val raw = order?.get(display) ?: display
            QueueDisplayEntry(display, raw, _entryIds[raw], _tracks[raw])
        }
    }

    /**
     * The pointer facts as they would read with the pointer on another entry: what [currentTrack], [nextTrack],
     * [previousTrack], `snapshot().currentIndex` and [displayOrderSnapshot]'s current display index return, computed for
     * the entry [entryId] (when that id is null, the raw index [indexOfTrack] maps [track] to), with the live repeat
     * and shuffle modes. A held id resolves by that id alone: an id that has left the queue fails closed, with no
     * fallback to identity or value equality. Read-only: the pointer does not move. Null when the entry is not in the
     * queue (under shuffle, also when it is outside the order), so the caller keeps the raw facts.
     */
    fun pointerViewAt(entryId: Long?, track: OneFilePlaybackRequest): PointerView? {
        val idx = if (entryId != null) rawIndexOfEntryId(entryId) else indexOfTrack(track)
        if (idx !in _tracks.indices) return null
        val order = _shuffleOrder
        val position = if (_shuffleMode == ShuffleMode.ON) (order?.indexOf(idx) ?: -1) else idx
        if (position < 0) return null
        val next = if (_repeatMode == RepeatMode.ONE) idx else resolveNextIndex(idx, position)
        val previous = resolvePreviousIndex(idx, position)
        return PointerView(
            currentIndex = idx,
            currentTrack = _tracks[idx],
            nextTrack = next?.let { _tracks[it] },
            previousTrack = previous?.let { _tracks[it] },
            currentDisplayIndex = position,
        )
    }

    /** The pointer facts [pointerViewAt] computes for one entry. */
    data class PointerView(
        val currentIndex: Int,
        val currentTrack: OneFilePlaybackRequest,
        val nextTrack: OneFilePlaybackRequest?,
        val previousTrack: OneFilePlaybackRequest?,
        val currentDisplayIndex: Int,
    )


    private fun resolveNextIndex(): Int? = resolveNextIndex(_currentIndex, _shufflePosition)

    /** The raw index after raw index [index] (shuffle position [position]), in play order. */
    private fun resolveNextIndex(index: Int, position: Int): Int? {
        if (_shuffleMode == ShuffleMode.ON) {
            val order = _shuffleOrder ?: return null
            val nextPos = position + 1
            return when {
                nextPos < order.size -> order[nextPos]
                _repeatMode == RepeatMode.ALL -> order[0]
                else -> null
            }
        }
        val nextIdx = index + 1
        return when {
            nextIdx < _tracks.size -> nextIdx
            _repeatMode == RepeatMode.ALL -> 0
            else -> null
        }
    }

    private fun resolvePreviousIndex(): Int? = resolvePreviousIndex(_currentIndex, _shufflePosition)

    /** The raw index before raw index [index] (shuffle position [position]), in play order. */
    private fun resolvePreviousIndex(index: Int, position: Int): Int? {
        if (_shuffleMode == ShuffleMode.ON) {
            val order = _shuffleOrder ?: return null
            val prevPos = position - 1
            return when {
                prevPos >= 0 -> order[prevPos]
                _repeatMode == RepeatMode.ALL -> order[order.size - 1]
                else -> null
            }
        }
        val prevIdx = index - 1
        return when {
            prevIdx >= 0 -> prevIdx
            _repeatMode == RepeatMode.ALL -> _tracks.size - 1
            else -> null
        }
    }


    /**
     * Fisher-Yates shuffle of all indices, then anchor current track
     * at position 0 of the permutation. Law Q7.
     */
    private fun activateShuffle() {
        if (_tracks.isEmpty()) return
        val indices = (0 until _tracks.size).toMutableList()
        // Fisher-Yates using injectable random
        for (i in indices.size - 1 downTo 1) {
            val j = random.nextInt(i + 1)
            val tmp = indices[i]
            indices[i] = indices[j]
            indices[j] = tmp
        }
        // Anchor: move current track's index to position 0
        val currentPos = indices.indexOf(_currentIndex)
        if (currentPos > 0) {
            val tmp = indices[0]
            indices[0] = indices[currentPos]
            indices[currentPos] = tmp
        }
        _shuffleOrder = indices
        _shufflePosition = 0
    }

    private fun advanceShufflePosition() {
        val order = _shuffleOrder ?: return
        val nextPos = _shufflePosition + 1
        _shufflePosition = if (nextPos < order.size) nextPos
            else if (_repeatMode == RepeatMode.ALL) 0
            else _shufflePosition
    }

    private fun retreatShufflePosition() {
        val order = _shuffleOrder ?: return
        val prevPos = _shufflePosition - 1
        _shufflePosition = if (prevPos >= 0) prevPos
            else if (_repeatMode == RepeatMode.ALL) order.size - 1
            else _shufflePosition
    }

    private fun rebuildShuffleAfterRemoval(removedIndex: Int) {
        val order = _shuffleOrder ?: return
        val filtered = order.filter { it != removedIndex }
            .map { if (it > removedIndex) it - 1 else it }
            .toMutableList()
        _shuffleOrder = filtered
        _shufflePosition = filtered.indexOf(_currentIndex).coerceAtLeast(0)
    }
}
