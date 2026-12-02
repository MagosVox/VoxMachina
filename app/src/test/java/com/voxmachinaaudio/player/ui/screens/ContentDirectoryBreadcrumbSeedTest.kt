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

package com.voxmachinaaudio.player.ui.screens

import com.voxmachinaaudio.player.ui.viewmodel.NetworkContainerCrumb
import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [buildBreadcrumbSeed] — Rite of the Mirrored Hand, Gate 4
 * cure wave (P1, Scrutator; Logis corroborating seeding asymmetry).
 *
 * Prior shape: the fresh-entry seed prepended a synthetic root
 * `(rootContainerId, rootLabel)`; the tab-switch-restore seed did NOT, because
 * it mapped `initialContainerStack` (the VM-hoisted `currentNetworkContainerStack`,
 * which holds children only — the root is never pushed to it) directly. That
 * asymmetry meant a restore rendered the first drilled child AS the root and
 * made the true root unreachable in the breadcrumb trail. [buildBreadcrumbSeed]
 * fixes this by prepending the root unconditionally on both paths.
 */
class ContentDirectoryBreadcrumbSeedTest {

    /**
     * TA1 (what tested): Calls `buildBreadcrumbSeed(emptyList(), "root-id",
     *   "Browse")` (the fresh-entry shape — no persisted VM stack yet);
     *   asserts the result is exactly `[("root-id", "Browse")]`.
     * TA2 (user-observable): opening a network server for the first time
     *   shows a breadcrumb trail with just the root crumb, matching local
     *   storage's own always-visible root-at-empty-path behavior.
     * TA3 (semantics): Preserves the fresh-entry half of the
     *   `containerStack == [root] + persistedChildren` invariant.
     */
    @Test
    fun `fresh entry with no persisted stack seeds to just the root`() {
        val seed = buildBreadcrumbSeed(
            initialContainerStack = emptyList(),
            rootContainerId = "root-id",
            rootLabel = "Browse",
        )
        assertEquals(listOf(Pair("root-id", "Browse")), seed)
    }

    /**
     * TA1 (what tested): Calls `buildBreadcrumbSeed` with a non-empty
     *   `initialContainerStack` of two [NetworkContainerCrumb] entries (the
     *   tab-switch-restore shape — the VM-hoisted children-only stack);
     *   asserts the result is `[root, child1, child2]` — the root PREPENDED,
     *   not substituted for the first child.
     * TA2 (user-observable): switching away from the Streaming sub-tab mid-drill
     *   and back restores the FULL breadcrumb trail including the true root —
     *   before this cure, the first drilled child rendered as the root and the
     *   real root was unreachable via the trail.
     * TA3 (semantics): Preserves the Gate 4 cure-wave P1 fix directly — this
     *   is the restore-branch case that was previously asymmetric with the
     *   fresh-entry case above; both must now agree on the `[root] +
     *   persistedChildren` shape.
     */
    @Test
    fun `restore with a persisted stack prepends the root ahead of the VM-hoisted children`() {
        val persisted = listOf(
            NetworkContainerCrumb(containerId = "child-1", displayName = "Music"),
            NetworkContainerCrumb(containerId = "child-2", displayName = "Coltrane"),
        )
        val seed = buildBreadcrumbSeed(
            initialContainerStack = persisted,
            rootContainerId = "root-id",
            rootLabel = "Browse",
        )
        assertEquals(
            listOf(
                Pair("root-id", "Browse"),
                Pair("child-1", "Music"),
                Pair("child-2", "Coltrane"),
            ),
            seed,
        )
    }

    /**
     * TA1 (what tested): Calls `buildBreadcrumbSeed` with a single-entry
     *   `initialContainerStack`; asserts the seed's first element is the root
     *   pair and its second (and only other) element is the persisted child,
     *   in that order.
     * TA2 (user-observable): restoring one level deep shows root → folder,
     *   not folder alone (which would read as though the folder WERE the
     *   root, hiding the true root as a navigable crumb).
     * TA3 (semantics): Preserves ordering — root always occupies index 0,
     *   matching [NetworkContainerCrumb]'s own "index 0 = root" documentation
     *   contract for the COMPOSED local seed (as distinct from the VM's own
     *   children-only stack, which carries no root at all).
     */
    @Test
    fun `single persisted child yields root then child in order`() {
        val persisted = listOf(NetworkContainerCrumb(containerId = "child-1", displayName = "Music"))
        val seed = buildBreadcrumbSeed(
            initialContainerStack = persisted,
            rootContainerId = "root-id",
            rootLabel = "Browse",
        )
        assertEquals(2, seed.size)
        assertEquals(Pair("root-id", "Browse"), seed[0])
        assertEquals(Pair("child-1", "Music"), seed[1])
    }
}
