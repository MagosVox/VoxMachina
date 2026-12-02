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

package com.voxmachinaaudio.player.service

import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Source-structural pin — Rite of the Walked Seam, Gate 4, cure-wave-2
 * (Logis P0). `PlaybackService.onCreate`'s unconditional
 * `ScrobbleSubmissionWorker.enqueue(applicationContext)` startup re-arm
 * (P2-11 / NT-I13) re-schedules the submission worker for any rows a prior
 * process left pending. [ScrobbleOrchestrator]'s own `enqueueWork` lambda
 * only fires on a LIVE scrobble event — if the app was killed with rows
 * still queued, nothing re-arms the worker until the next such event, which
 * may never come for a track that never finishes. The startup call is the
 * sole recovery path for that stranded-row case, and it has no production
 * exercise: [PlaybackServiceScrobbleWiringTest] substitutes a no-op lambda
 * for it, so a regression deleting the startup re-arm would compile and
 * pass the full suite silently.
 *
 * **Why source-structural (house idiom, precedent:
 * [PlaybackServiceEnsureWiredReporterScopeSourceGrepTest]).**
 * `PlaybackService` is not constructible in a JVM unit test (USB engine,
 * media session, foreground-service machinery), so the call-site shape is
 * pinned by reading the source.
 *
 * **Distinguishing the startup call from the event-driven one.** The
 * orchestrator's `enqueueWork = { ScrobbleSubmissionWorker.enqueue(applicationContext) }`
 * lambda calls the identical `enqueue(applicationContext)` text, so a bare
 * substring/regex search for that call alone cannot tell the two call sites
 * apart. This pin anchors on the orchestrator construction that closes with
 * that lambda and requires the enqueue call to follow it — the
 * event-driven lambda call sits inside the construction and is followed by
 * the closing `)`, so it can never satisfy this match on its own.
 */
class PlaybackServiceScrobbleStartupRearmSourceGrepTest {

    @Test
    fun `PlaybackService onCreate carries the startup re-arm with the enqueue call as the immediate next statement after the orchestrator construction`() {
        val src = readSource("service/PlaybackService.kt")
        // Only comment-continuation lines and blank lines may sit between the
        // ScrobbleOrchestrator construction and the enqueue call — a non-comment statement
        // (e.g. an inserted `if (flag) {`) breaks the match, which is what
        // distinguishes an UNCONDITIONAL call from a merely-present one that
        // a prior DOTALL `.*?` regex could not tell apart.
        val anchoredCallRegex = Regex(
            """enqueueWork = \{ ScrobbleSubmissionWorker\.enqueue\(applicationContext\) \},\s*\)\r?\n(?:[ \t]*//[^\n]*\n|[ \t]*\r?\n)*[ \t]*ScrobbleSubmissionWorker\s*\.\s*enqueue\s*\(\s*applicationContext\s*\)""",
        )
        assertTrue(
            "PlaybackService.onCreate must carry the " +
                "ScrobbleSubmissionWorker.enqueue(applicationContext) startup re-arm as the " +
                "IMMEDIATE next non-comment statement after the ScrobbleOrchestrator construction " +
                "— deleting it, OR inserting a conditional (or any other statement) between " +
                "the construction and the call, strands any rows a prior process left pending until " +
                "the next live scrobble event (Rite of the Walked Seam, Gate 4, Logis P0). " +
                "ACKNOWLEDGED RESIDUAL (Juris-docketed, generic source-grep limitation): this " +
                "pin cannot prove the enclosing onCreate does not itself wrap the whole " +
                "construction+call block in a condition.",
            anchoredCallRegex.containsMatchIn(src),
        )
    }

    private fun readSource(relativePath: String): String =
        File(findMainRoot(), relativePath).readText()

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
