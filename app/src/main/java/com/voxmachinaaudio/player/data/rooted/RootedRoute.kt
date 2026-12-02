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

/** What a Rooted detail route resolves to for one id. */
sealed interface RootedRoute {
    /** Leave the page: the rules have been read, readably, and this id is in none of them (and was not just created). */
    data object Missing : RootedRoute

    /**
     * Render the PENDING page: nothing is known yet, or the rule is known with no view. [rule] is null only when
     * not even the rule is known (the store unread, or unreadable): the page then has no title.
     */
    data class Waiting(val rule: RootedScroll?) : RootedRoute

    data class Shown(val view: RootedScrollView) : RootedRoute
}

/** The pure resolution of a Rooted detail route. */
object RootedRouteResolution {

    /**
     * Keep's answer arrives after the page that asked may be gone: the new copy is opened only when the page that
     * asked ([askedId]) is still on screen ([composed]) and still showing the same playlist ([currentId]).
     * Otherwise the result is told (Toast) and the listener stays where they are.
     */
    fun keptMayOpen(askedId: String, currentId: String?, composed: Boolean): Boolean = composed && askedId == currentId

    /**
     * Order: the rule in [rules] by id, else [justCreated] when its id matches (the rule a `Created` handed the
     * host, whose list may not show it yet), else (only when [loaded] and not [unreadable]) [RootedRoute.Missing].
     * A rule with no view yet (rule present, view absent) is [RootedRoute.Waiting]: PENDING, never a fallback.
     * So a page opened by a `Created` that outran the rule list never bounces the listener off it.
     */
    fun resolve(
        id: String,
        rules: List<RootedScroll>?,
        loaded: Boolean,
        unreadable: Boolean,
        justCreated: RootedScroll?,
        scrolls: RootedScrolls,
    ): RootedRoute {
        val rule = rules?.firstOrNull { it.id == id } ?: justCreated?.takeIf { it.id == id }
        if (rule == null) return if (loaded && !unreadable) RootedRoute.Missing else RootedRoute.Waiting(null)
        val view = (scrolls as? RootedScrolls.Ready)?.views?.firstOrNull { it.rule.id == id }
        return if (view == null) RootedRoute.Waiting(rule) else RootedRoute.Shown(view)
    }
}
