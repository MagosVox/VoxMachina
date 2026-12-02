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

package com.voxmachinaaudio.player.network.credential

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Native Tongues G1 Gate A, R-G1-1
 * (`memory/proposed/campaign_rite_of_the_first_tongue.md` §2).
 *
 * **Why source-structural (house idiom, precedent:
 * [com.voxmachinaaudio.player.network.library.LaneNeutralBrowseModelSourceGrepTest]):**
 * the invariant under proof is a bounded SET of call sites — "decorateUrl is
 * invoked nowhere but these three named places" — and a NEGATIVE property —
 * "its return value is never assigned to a stored property" — neither of
 * which a behavioral JVM test can witness (an absent extra call site or an
 * absent assignment compiles to nothing observable at runtime). Reading the
 * source and grepping is the only test that goes RED against a regression
 * that adds a fourth decoration call site or starts caching a decorated URL.
 *
 * **Three sanctioned sites (R-G1-1, pin amended per R-G1-11):**
 * [com.voxmachinaaudio.player.network.stream.NetworkInputStream.buildOpenRequest]
 * and [com.voxmachinaaudio.player.network.stream.NetworkInputStream.buildRangeRequest]
 * (built THIS gate), plus `NetworkArtAuthInterceptor`'s request-time
 * decoration (R-G1-11 — a sibling clave's deliverable, now landed as a real,
 * unit-tested call site: `NetworkArtAuthInterceptor.kt` invokes
 * `provider.decorateUrl(originalUrl)` inline at request time before handing
 * the (possibly rewritten) request to `chain.proceed`. The branch is
 * production-DORMANT — Gate A registers no resolver that ever returns
 * non-null, so `resolveProvider` defaults to `{ null }` and every request
 * passes through unmodified — but the invocation itself is live code, not a
 * stub or a textual mention. This pin asserts the invocation SET found on
 * disk is a SUBSET of the three allowed sites and CONTAINS the two stream
 * sites this gate builds — it does not require all three to be present in
 * every gate's diff, only that none but these three ever appear.
 */
class CredentialProviderDecorateUrlGrepTest {

    private val invocationPattern = Regex("""\.decorateUrl\(""")

    /** The interface declaration itself (`fun decorateUrl(...)`) — excluded from the invocation sweep. */
    private val declarationPattern = Regex("""fun\s+decorateUrl\(""")

    private val allowedFiles = setOf(
        "network/stream/NetworkInputStream.kt",
        // Sibling clave's third sanctioned site (R-G1-11) — a real,
        // request-time `provider.decorateUrl(originalUrl)` call inside
        // `NetworkArtAuthInterceptor.intercept`. Production-dormant only
        // because the resolver constructor default (`{ null }`) never
        // returns a live `CredentialProvider` yet; Gate C's enrollment
        // facade wires a real resolver into the construction site. Allowed
        // here because it is a sanctioned site, not because it is inert.
        "network/NetworkArtAuthInterceptor.kt",
    )

    @Test
    fun `decorateUrl is invoked nowhere but the sanctioned call sites`() {
        val mainRoot = findMainRoot()
        val offenders = mutableListOf<String>()
        val foundInAllowed = mutableSetOf<String>()

        mainRoot.walkTopDown()
            .filter { it.isFile && it.extension == "kt" }
            .forEach { file ->
                val src = file.readText()
                // Strip the interface's own declaration line before scanning for
                // call sites — `fun decorateUrl(baseUrl: String)` is not a call.
                val withoutDeclaration = declarationPattern.replace(src) { "" }
                if (invocationPattern.containsMatchIn(withoutDeclaration)) {
                    val relPath = file.relativeTo(mainRoot).path.replace('\\', '/')
                    if (relPath in allowedFiles) {
                        foundInAllowed += relPath
                    } else {
                        offenders += relPath
                    }
                }
            }

        assertTrue(
            "decorateUrl invoked outside the sanctioned call sites: $offenders " +
                "(allowed: $allowedFiles)",
            offenders.isEmpty(),
        )
        assertTrue(
            "decorateUrl must be invoked at NetworkInputStream.kt (buildOpenRequest + " +
                "buildRangeRequest) -- this gate's two mandatory sites; found in: $foundInAllowed",
            "network/stream/NetworkInputStream.kt" in foundInAllowed,
        )
    }

    @Test
    fun `NetworkInputStream calls decorateUrl at exactly the two build-request sites`() {
        val src = readNetworkInputStreamSource()
        val withoutDeclaration = declarationPattern.replace(src) { "" }
        val count = invocationPattern.findAll(withoutDeclaration).count()
        assertTrue(
            "expected exactly 2 decorateUrl call sites in NetworkInputStream.kt " +
                "(buildOpenRequest, buildRangeRequest), found $count",
            count == 2,
        )
    }

    /**
     * Pragmatic regex, documented limits: this catches the shape
     * `val`/`var` <name> `=` ... `.decorateUrl(` ... on a single logical
     * assignment — the pattern this campaign forbids (R-G1-1: decoration is
     * transient, passed inline into `.url(...)`, never assigned to a
     * stored/cached property). It does NOT prove the absence of every
     * possible indirection (e.g. decorateUrl's result threaded through an
     * intermediate function before assignment) — a determined regression
     * could route around a textual pin. It DOES catch the direct-assignment
     * shape a straightforward regression (or an innocent refactor) would
     * produce, and is a strictly stronger check than "no `this.url =`"
     * (compiler-vacuous, since `url` is a `val`).
     */
    @Test
    fun `decorateUrl's return value is never assigned to a stored or local property`() {
        val src = readNetworkInputStreamSource()
        val assignmentPattern = Regex("""(val|var)\s+\w+\s*(:[^=]+)?=\s*[^\n]*\.decorateUrl\(""")
        assertFalse(
            "decorateUrl's return value must be passed INLINE into Request.Builder().url(...) " +
                "and never assigned to a val/var -- found a direct-assignment pattern",
            assignmentPattern.containsMatchIn(src),
        )
    }

    private fun readNetworkInputStreamSource(): String =
        File(findMainRoot(), "network/stream/NetworkInputStream.kt").readText()

    private fun findMainRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".").absoluteFile
        while (dir != null) {
            for (candidate in listOf(
                File(dir, "app/src/main/java/com/voxmachinaaudio/player"),
                File(dir, "src/main/java/com/voxmachinaaudio/player"),
            )) {
                if (candidate.exists()) return candidate
            }
            dir = dir.parentFile
        }
        throw IllegalStateException("main source root not found")
    }
}
