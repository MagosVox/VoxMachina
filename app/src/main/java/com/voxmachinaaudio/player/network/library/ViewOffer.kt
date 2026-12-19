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

package com.voxmachinaaudio.player.network.library

/**
 * What a [LibrarySource] offers for one browse view (see [LibrarySource.browseViews]).
 */
public sealed interface ViewOffer {

    /** The view is available; its listing opens at [rootContainerId]. */
    public data class Live(val rootContainerId: String) : ViewOffer

    /** The server has not yet answered whether it can serve this view. */
    public data object Checking : ViewOffer

    /** The view cannot be served; the screen words [reason] in place of navigating. */
    public data class Greyed(val reason: GreyedReason) : ViewOffer
}

/** Why a view is greyed; the lane names the kind, the screen words it. */
public enum class GreyedReason {
    /** The server does not mark which artists are performers. */
    NO_PERFORMER_ROLES,

    /** The view has no usable answer: the server's check for it got none (the next visit asks again), or the lane has no store to keep its checks in, so it cannot ask. */
    UNANSWERED,

    /** The server answered the check but listed no artists (or no songs) yet; the next visit asks again. */
    NO_ARTISTS_LISTED,

    /** The server's folders only repeat its artists and albums. */
    FOLDERS_REPEAT_ARTISTS,

    /** The server refused to list its folders. */
    NO_FOLDERS_LISTED,
}

/**
 * Which header a container listing carries over its container rows (see
 * [LibrarySource.containersHeader]). [LIBRARIES] heads the rows of a view root that lists one row per
 * music library.
 */
public enum class ContainersHeader { FOLDERS, ALBUMS, ARTISTS, LIBRARIES }
