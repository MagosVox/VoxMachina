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

package com.voxmachinaaudio.player.data.rooted

/**
 * A Rooted Scroll's stored RULE: a playlist whose members are derived live from a library folder
 * Only the rule is ever persisted; the members are computed at
 * every read by [RootedMembership] and are never stored, synced or reconciled. The one thing stored beside
 * the rule is the listener's [order] of path keys, a sort key over the derived members.
 *
 * @property id Identity, a UUID string. Nothing is keyed by [name].
 * @property name The listener's name for the scroll. Unique among scrolls ([RootedScrollStore] enforces
 *   it); a scroll may share a name with a manual playlist.
 * @property folder A `FolderNode.path` of the library's own folder tree (`canonicalLocation`, trimmed),
 *   chosen from that tree and never typed.
 * @property includeSubfolders True: every track in or beneath [folder]. False: the tracks directly in
 *   [folder] only.
 * @property order The listener's order: path keys ([RootedScrollOrder.keyOf]), never song ids and
 *   never membership. `null` means never reordered, and then the stored JSON carries no `order` key at all
 *   (byte-identical to a rule written before the order key existed). Merged over the live members by [RootedScrollOrder.apply].
 */
data class RootedScroll(
    val id: String,
    val name: String,
    val folder: String,
    val includeSubfolders: Boolean,
    val order: List<String>? = null,
)
