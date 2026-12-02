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
 * A single breadcrumb entry in the Streaming sub-tab container navigation stack.
 *
 * Held in [PlaybackViewModel.currentNetworkContainerStack] to survive tab switches.
 * That VM-held list carries the drilled CHILD crumbs only — the root container is
 * never pushed to it, so index 0 there is the FIRST DRILLED CHILD, not the root;
 * last is always the currently-displayed container. The screen composes its own
 * local breadcrumb stack that prepends the synthetic root ahead of these children
 * (`[root] + children`) — see
 * [com.voxmachinaaudio.player.ui.screens.buildBreadcrumbSeed].
 *
 * @property containerId ContentDirectory object ID for the container (passed to
 *   [com.voxmachinaaudio.player.network.library.NetworkLibrarySource.browseTracks]).
 * @property displayName Human-readable label shown in the breadcrumb / back-button header.
 */
data class NetworkContainerCrumb(
    val containerId: String,
    val displayName: String,
)
