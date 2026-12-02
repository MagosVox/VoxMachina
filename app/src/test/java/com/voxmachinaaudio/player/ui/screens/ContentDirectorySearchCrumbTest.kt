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

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Unit tests for [searchCrumb] — Rite of the Mirrored Hand, Gate 5 ("SEARCH").
 * Mirrors [ContentDirectoryBreadcrumbTruncationTest]'s own executed-JVM-test
 * discharge for pure query-mapping logic extracted alongside
 * [buildBreadcrumbSeed]/[breadcrumbPopCount] (Gate-4 P0 lesson: pure logic
 * gets an executed test, not just a source-grep pin).
 */
class ContentDirectorySearchCrumbTest {

    /**
     * TA1 (what tested): Calls `searchCrumb(searchId, query)` with an
     *   ordinary alphanumeric query; asserts the returned `Pair.first` is
     *   exactly the [searchId] argument (round-tripped, not re-derived) and
     *   `Pair.second` is exactly `"Search: <query>"`.
     * TA2 (user-observable): after submitting a search, the breadcrumb trail's
     *   new leaf crumb reads "Search: <exactly what was typed>" — the
     *   containerId used to actually fetch results is whatever the lane's own
     *   [com.voxmachinaaudio.player.network.library.LibrarySource.searchContainerId]
     *   built, never re-derived or mangled by this label-construction step.
     * TA3 (semantics): Preserves the Gate 5 containment ruling — [searchCrumb]
     *   takes the already-built [searchId] as an opaque value and never
     *   constructs or assumes any prefix shape of its own.
     */
    @Test
    fun `searchCrumb pairs the given searchId verbatim with a Search-prefixed label`() {
        val (id, label) = searchCrumb("search:agnus", "agnus")
        assertEquals("search:agnus", id)
        assertEquals("Search: agnus", label)
    }

    /**
     * TA1 (what tested): Calls `searchCrumb` with a query containing a colon
     *   (a character that is also the separator inside every lane's own
     *   `SEARCH_PREFIX` scheme, e.g. `"artist: agnus"`); asserts the label is
     *   built from the RAW query text verbatim, colon included, with no
     *   escaping or truncation at the colon.
     * TA2 (user-observable): a listener searching for text that happens to
     *   contain a colon (e.g. an album subtitle like "Litanies: Book One")
     *   sees their exact search text echoed back in the breadcrumb, not a
     *   silently truncated or mangled fragment.
     * TA3 (semantics): Preserves that [searchCrumb] performs no
     *   prefix-stripping or escaping of its own — that responsibility belongs
     *   entirely to each lane's own [com.voxmachinaaudio.player.network.library.LibrarySource.searchContainerId]/
     *   `removePrefix` pairing, never to this pure label-construction helper.
     */
    @Test
    fun `searchCrumb does not escape or truncate a query containing a colon`() {
        val (_, label) = searchCrumb("search:artist%3A%20agnus", "artist: agnus")
        assertEquals("Search: artist: agnus", label)
    }

    /**
     * TA1 (what tested): Calls `searchCrumb` with a query carrying leading and
     *   trailing whitespace; asserts the label preserves it verbatim (this
     *   function performs no trimming of its own).
     * TA2 (user-observable): whitespace-trimming is the submit handler's own
     *   responsibility (trimmed BEFORE this function is ever called, per the
     *   screen's submit-handler contract) — this pure helper must not
     *   silently re-trim or otherwise second-guess whatever query string it
     *   is handed, so a caller that (incorrectly) forgot to trim would fail
     *   its OWN test, not have the symptom hidden here.
     * TA3 (semantics): Preserves single-responsibility: trimming lives at the
     *   call site (the search-submit handler), not inside this pure mapping
     *   function.
     */
    @Test
    fun `searchCrumb performs no trimming of its own`() {
        val (_, label) = searchCrumb("search:%20agnus%20", " agnus ")
        assertEquals("Search:  agnus ", label)
    }

    /**
     * TA1 (what tested): Calls `searchCrumb` with an empty query string;
     *   asserts the label is exactly `"Search: "` (no special-casing) and the
     *   `searchId` is round-tripped verbatim regardless.
     * TA2 (user-observable): this pure function itself performs no
     *   empty-query guard — the submit handler is the sole gate against an
     *   empty/blank submitted query ever reaching this function at all (see
     *   the screen's own submit-handler `if (trimmed.isNotEmpty())` guard);
     *   this test documents that boundary belongs to the CALLER, not here.
     * TA3 (semantics): Preserves single-responsibility — [searchCrumb] is a
     *   total function over any [String] pair, with no partial/guarded
     *   behavior of its own.
     */
    @Test
    fun `searchCrumb has no empty-query special case of its own`() {
        val (id, label) = searchCrumb("search:", "")
        assertEquals("search:", id)
        assertEquals("Search: ", label)
    }
}
