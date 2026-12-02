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

import com.voxmachinaaudio.player.data.AlbumFidelityClassifier
import com.voxmachinaaudio.player.data.FidelityValue
import com.voxmachinaaudio.player.data.Song
import com.voxmachinaaudio.player.data.normalizedDiscNumber
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.util.Locale
import java.util.Random

/**
 * Pressure / property test for [sectionPlan] — Rite of the Cloven Shelf.
 *
 * NOT a curated happy-path suite. This throws a large generated space of realistic AND
 * adversarial album shapes at the splitting gate and hunts for the two failure modes the
 * Regent named: **unintended splitting** (a legit single work cloven) and **regressions**
 * (any violation of a partition invariant). It checks properties that must hold for ANY
 * correct partition — independent of how [sectionPlan] computes it — so it catches design
 * bugs, not just transcription bugs; and a differential spec-oracle to catch the latter.
 *
 * Batteries:
 *  - **Invariants** (must always hold on whatever the gate returns): partition soundness
 *    (multiset union == input, pairwise-disjoint, non-empty), label truthfulness (every track
 *    in a section classifies to that section's exact [FidelityValue]), exact cover (each
 *    section holds every slot exactly once), N>=2, no unwitnessed track ever inside a split.
 *  - **Conservatism** (no unintended split): any album that is a single genuine work — every
 *    slot key distinct (no witnessed duplication at all) — MUST decline to Flat, whatever its
 *    disc/quality/artist shape.
 *  - **Order-invariance & determinism**: shuffling the input rows must not change the section
 *    partition (as a set of id-sets); two runs agree.
 *  - **Differential oracle**: an independently-written re-statement of the §3 gate agrees with
 *    [sectionPlan] on fire/decline across the whole space.
 *  - **Trigger census**: every generated shape that DOES split is recorded and independently
 *    re-verified to be a genuine N-fold-identical-tag, uniform-distinct-quality structure — so
 *    the full set of things that trigger a split is enumerated, not assumed.
 */
class AlbumSectionPlanPressureTest {

    // ── Fidelity pools ────────────────────────────────────────────────────────────
    // Each entry is (bitDepth, sampleRate, isDsd, mime). WITNESSED pool members classify to
    // mutually-distinct FidelityValues; UNWITNESSED members classify to null (must force Flat).
    private data class Fid(val depth: Int?, val rate: Int?, val dsd: Boolean, val mime: String?)

    private val witnessed = listOf(
        Fid(16, 44_100, false, "audio/flac"),
        Fid(24, 96_000, false, "audio/flac"),
        Fid(24, 192_000, false, "audio/flac"),
        Fid(null, null, true, null).copy(dsd = true, rate = 2_822_400), // DSD64
        Fid(null, 44_100, false, "audio/mpeg"),       // Lossy MP3
        Fid(null, 44_100, false, "audio/mp4a-latm"),  // Lossy AAC
    )
    private val unwitnessed = listOf(
        Fid(null, null, false, "audio/flac"),   // lossless-shaped but no rate/depth -> null
        Fid(null, null, true, null),            // DSD, no rate -> null
        Fid(null, 48_000, false, null),         // null depth + unknown codec -> null
    )

    private fun song(
        id: Long, title: String, artist: String, track: Int?, disc: Int?, fid: Fid,
    ): Song = Song(
        id = id, title = title, artist = artist, album = "Album", albumId = 1L,
        durationMs = 180_000L, uri = "content://t/$id", albumArtUri = null,
        folderPath = "/music", dateAdded = 0L,
        bitDepth = fid.depth, sampleRate = fid.rate, mimeType = fid.mime, isDsd = fid.dsd,
        trackNumber = track, discNumber = disc,
    )

    // ── Independent slot key (the §3 spec, re-stated here for oracle + checks) ──────
    private data class Slot(val disc: Int, val track: Int, val title: String, val artist: String)
    private fun slotOf(s: Song): Slot? {
        val t = s.trackNumber ?: return null
        return Slot(
            normalizedDiscNumber(s.discNumber),
            t,
            s.title.trim().lowercase(Locale.ROOT),
            s.artist.trim().lowercase(Locale.ROOT),
        )
    }

    // Differential oracle: does the §3 gate fire, and with what N? Independently written.
    private fun oracleN(tracks: List<Song>): Int? {
        if (tracks.isEmpty()) return null
        val slots = tracks.map { slotOf(it) }
        if (slots.any { it == null }) return null
        val counts = slots.groupingBy { it!! }.eachCount()
        val distinct = counts.values.toSet()
        if (distinct.size != 1) return null
        val n = distinct.single()
        if (n < 2) return null
        val values = tracks.map { AlbumFidelityClassifier.classifyTrack(it)?.value }
        if (values.any { it == null }) return null
        val byValue = tracks.indices.groupBy { values[it]!! }
        if (byValue.size != n) return null
        val allSlots = counts.keys
        for (group in byValue.values) {
            val gslots = group.map { slots[it]!! }
            if (gslots.size != allSlots.size) return null
            if (gslots.toSet() != allSlots) return null
        }
        return n
    }

    // ── Universal invariant checks on a returned plan ──────────────────────────────
    private fun checkInvariants(tag: String, input: List<Song>, plan: SectionPlan) {
        if (plan is SectionPlan.Flat) return
        val split = plan as SectionPlan.QualitySections
        val sections = split.sections

        assertTrue("$tag: N>=2", sections.size >= 2)
        assertTrue("$tag: no empty section", sections.all { it.tracks.isNotEmpty() })

        // Partition soundness: multiset union of ids == input ids; pairwise disjoint.
        val outIds = sections.flatMap { it.tracks }.map { it.id }
        assertEquals("$tag: union==input (multiset)", input.map { it.id }.sorted(), outIds.sorted())
        assertEquals("$tag: pairwise disjoint (no id twice)", outIds.size, outIds.toSet().size)

        // Label truthfulness: every track in a section classifies to that section's value.
        for (sec in sections) {
            for (t in sec.tracks) {
                assertEquals(
                    "$tag: track ${t.id} filed under wrong fidelity value",
                    sec.value,
                    AlbumFidelityClassifier.classifyTrack(t)?.value,
                )
            }
        }

        // No unwitnessed track ever survives into a split.
        assertTrue(
            "$tag: unwitnessed track inside a split",
            sections.all { s -> s.tracks.all { AlbumFidelityClassifier.classifyTrack(it) != null } },
        )

        // Exact cover: each section's slot-key set == the global slot set, one track per slot.
        val globalSlots = input.mapNotNull { slotOf(it) }.toSet()
        for (sec in sections) {
            val secSlots = sec.tracks.map { slotOf(it) }
            assertTrue("$tag: section has an unslotted (null-track) row", secSlots.all { it != null })
            assertEquals("$tag: section not exact-cover size", globalSlots.size, secSlots.size)
            assertEquals("$tag: section slot set != global", globalSlots, secSlots.filterNotNull().toSet())
        }
    }

    // Result as a comparable shape (set of id-sets) — for order-invariance.
    private fun shape(plan: SectionPlan): Set<Set<Long>> = when (plan) {
        is SectionPlan.Flat -> emptySet()
        is SectionPlan.QualitySections -> plan.sections.map { it.tracks.map { t -> t.id }.toSet() }.toSet()
    }

    // ── Battery 1: broad generative fuzz + all invariants + differential oracle ─────
    @Test
    fun `pressure — generated space upholds every partition invariant and matches the oracle`() {
        val rnd = Random(0xC10FE0)
        var splits = 0
        var flats = 0
        val triggerCensus = mutableSetOf<String>()

        repeat(20_000) { iter ->
            val nCopies = 1 + rnd.nextInt(3)              // 1..3 copies
            val nTracks = 1 + rnd.nextInt(6)              // 1..6 tracks
            val nDiscs = 1 + rnd.nextInt(2)               // 1..2 discs
            val discTagged = rnd.nextBoolean()            // are disc numbers witnessed?
            val sharedTitles = rnd.nextBoolean()          // do copies share titles (dup) or not?
            val sharedArtist = rnd.nextInt(4) != 0        // mostly same artist; sometimes compilation
            // per-copy quality: uniform (one Fid for the whole copy) or mixed within the copy;
            // occasionally inject an unwitnessed track.
            val tracks = mutableListOf<Song>()
            var id = 0L
            for (c in 0 until nCopies) {
                val copyUniformFid = if (rnd.nextBoolean()) witnessed[rnd.nextInt(witnessed.size)] else null
                for (d in 0 until nDiscs) {
                    for (tk in 1..nTracks) {
                        val title = when {
                            sharedTitles -> "Song d$d t$tk"                     // identical across copies
                            else -> "Song c$c d$d t$tk"                          // unique per copy
                        }
                        val artist = if (sharedArtist) "Artist" else "Artist c$c"
                        val fid = when {
                            rnd.nextInt(12) == 0 -> unwitnessed[rnd.nextInt(unwitnessed.size)]
                            copyUniformFid != null -> copyUniformFid
                            else -> witnessed[rnd.nextInt(witnessed.size)]
                        }
                        val disc = if (discTagged) d + 1 else null
                        val track: Int? = if (rnd.nextInt(20) == 0) null else tk  // rare null track#
                        tracks.add(song(id++, title, artist, track, disc, fid))
                    }
                }
            }
            if (tracks.isEmpty()) return@repeat

            val plan = sectionPlan(tracks)
            checkInvariants("iter$iter", tracks, plan)

            // Differential: sectionPlan fires iff the oracle fires, with the same N.
            val oracle = oracleN(tracks)
            when (plan) {
                is SectionPlan.Flat ->
                    assertTrue("iter$iter: sectionPlan Flat but oracle fired (N=$oracle)", oracle == null)
                is SectionPlan.QualitySections -> {
                    assertEquals("iter$iter: N disagree with oracle", oracle, plan.sections.size)
                    splits++
                    triggerCensus += "copies=$nCopies tracks=$nTracks discs=$nDiscs discTagged=$discTagged sharedTitles=$sharedTitles sharedArtist=$sharedArtist"
                }
            }
            if (plan is SectionPlan.Flat) flats++

            // Order-invariance: shuffle input rows, partition must be identical.
            val shuffled = tracks.shuffled(rnd)
            assertEquals("iter$iter: partition changed under input reorder", shape(plan), shape(sectionPlan(shuffled)))

            // Determinism.
            assertEquals("iter$iter: non-deterministic", shape(plan), shape(sectionPlan(tracks)))
        }

        // We must have exercised BOTH branches meaningfully.
        assertTrue("pressure produced no splits — space too narrow", splits > 100)
        assertTrue("pressure produced no flats — space too narrow", flats > 100)
        println("[pressure] splits=$splits flats=$flats; distinct trigger shapes=${triggerCensus.size}")
        triggerCensus.sorted().forEach { println("[pressure] TRIGGER: $it") }
    }

    // ── Battery 2: conservatism — a genuine single work must NEVER split ───────────
    // Any album whose slot keys are all distinct (no witnessed duplication) is a single work
    // and must decline to Flat, regardless of disc/quality/artist mix. This is the direct
    // "no unintended split on a normal library" guarantee.
    @Test
    fun `conservatism — albums with no duplicated slot key never split`() {
        val rnd = Random(0x5A1E)
        var checked = 0
        repeat(20_000) {
            val nTracks = 1 + rnd.nextInt(14)
            val nDiscs = 1 + rnd.nextInt(3)
            val discTagged = rnd.nextBoolean()
            val tracks = mutableListOf<Song>()
            var id = 0L
            val usedSlots = HashSet<Slot>()
            for (d in 0 until nDiscs) {
                for (tk in 1..nTracks) {
                    // Force distinct slot keys: unique title per (disc,track). Vary quality freely
                    // (incl. mixed per-track and unwitnessed) — none of that should induce a split.
                    val title = "Uniq d$d t$tk"
                    val artist = if (rnd.nextInt(3) == 0) "VA c${rnd.nextInt(5)}" else "Artist"
                    val fid = if (rnd.nextInt(10) == 0) unwitnessed[rnd.nextInt(unwitnessed.size)]
                        else witnessed[rnd.nextInt(witnessed.size)]
                    val disc = if (discTagged) d + 1 else null
                    val s = song(id++, title, artist, tk, disc, fid)
                    slotOf(s)?.let { usedSlots.add(it) }
                    tracks.add(s)
                }
            }
            // Only assert on inputs that genuinely have all-distinct slot keys.
            val slots = tracks.mapNotNull { slotOf(it) }
            if (slots.size == slots.toSet().size) {
                val plan = sectionPlan(tracks)
                if (plan !is SectionPlan.Flat) {
                    fail("UNINTENDED SPLIT on a single work (all slot keys distinct): " +
                        tracks.joinToString { "id${it.id}/${it.title}/${it.bitDepth}-${it.sampleRate}" })
                }
                checked++
            }
        }
        assertTrue("conservatism battery exercised nothing", checked > 500)
        println("[conservatism] verified $checked distinct-slot albums all declined to Flat")
    }

    // ── Battery 3: hand-built realistic library shapes that must NOT split ─────────
    @Test
    fun `realistic non-duplicate library shapes decline to flat`() {
        // (a) Ordinary single album, mixed per-track quality (a "hi-res sampler": some tracks
        //     16/44, some 24/96) — one copy each, distinct tracks. Must be Flat.
        val sampler = (1..10).map { n ->
            val fid = if (n % 2 == 0) witnessed[0] else witnessed[1]
            song(n.toLong(), "Sampler $n", "Various", n, null, fid)
        }
        assertEquals(SectionPlan.Flat, sectionPlan(sampler))

        // (b) Legit multi-disc box, TAGGED discs, some shared movement titles across discs.
        val box = buildList {
            for (d in 1..3) for (tk in 1..4)
                add(song((d * 10 + tk).toLong(), listOf("Allegro","Andante","Menuetto","Presto")[tk-1],
                    "Composer", tk, d, witnessed[0]))
        }
        assertEquals(SectionPlan.Flat, sectionPlan(box))

        // (c) Compilation: 12 different tracks, different artists, mixed quality. Flat.
        val comp = (1..12).map { n ->
            song(n.toLong(), "Comp $n", "Artist $n", n, null, witnessed[n % witnessed.size])
        }
        assertEquals(SectionPlan.Flat, sectionPlan(comp))

        // (d) Two copies but SAME quality (dup that dedup owns, not us) -> one value -> Flat.
        val sameQ = (1..6).flatMap { n ->
            listOf(
                song(n.toLong(), "Same $n", "A", n, null, witnessed[0]),
                song((100 + n).toLong(), "Same $n", "A", n, null, witnessed[0]),
            )
        }
        assertEquals(SectionPlan.Flat, sectionPlan(sameQ))

        // (e) Asymmetric: copy A complete (14) + copy B missing 3 -> mixed counts -> Flat.
        val asym = (1..14).map { song(it.toLong(), "Asy $it", "A", it, null, witnessed[0]) } +
            (1..11).map { song((200 + it).toLong(), "Asy $it", "A", it, null, witnessed[1]) }
        assertEquals(SectionPlan.Flat, sectionPlan(asym))

        // (f) Two copies, one fully unwitnessed (corrupt) -> null classify -> Flat.
        val corrupt = (1..8).map { song(it.toLong(), "Cor $it", "A", it, null, witnessed[1]) } +
            (1..8).map { song((300 + it).toLong(), "Cor $it", "A", it, null, unwitnessed[0]) }
        assertEquals(SectionPlan.Flat, sectionPlan(corrupt))
    }

    // ── Battery 4: the §5c shape + adversarial single-release shapes ───────────────
    // The generator in Battery 1 embeds the disc index in each title, so it never produces the
    // untagged-disc SAME-TITLES-ACROSS-DISCS shape (the "two-night live / same-title bonus disc"
    // the Errant raised). This battery covers it EXPLICITLY and asserts the ruling in campaign
    // doc §5c: it DOES split (a single release whose two untagged discs carry the same titles at
    // two uniform qualities is, by every witnessed tag, "the same tracklist twice at two
    // qualities"), and the split is INVARIANT-SOUND — labels truthful, exact cover, disjoint.
    // Not a defect: the rite claims only witnessed-quality arrangement, never recording identity.
    @Test
    fun `§5c untagged-disc same-titles mixed-quality splits truthfully (not a false claim)`() {
        val disc1 = (1..5).map { n -> song(n.toLong(), "Cochise $n", "Band", n, null, witnessed[0]) }       // 16/44.1
        val disc2 = (1..5).map { n -> song((50 + n).toLong(), "Cochise $n", "Band", n, null, witnessed[1]) } // 24/96
        val plan = sectionPlan(disc1 + disc2)
        assertTrue("§5c shape must split (identical-by-tags, two uniform qualities)", plan is SectionPlan.QualitySections)
        // The split must be sound: truthful labels + exact cover + disjoint (checkInvariants).
        checkInvariants("§5c", disc1 + disc2, plan)
        val sections = (plan as SectionPlan.QualitySections).sections
        assertEquals(2, sections.size)
        assertEquals(FidelityValue.Lossless(16, 44_100), sections[0].value)
        assertEquals(FidelityValue.Lossless(24, 96_000), sections[1].value)

        // Adversarial guard: if that SAME release carried WITNESSED distinct disc numbers, the
        // discs are distinguishable and it must NOT split (test 10's guarantee, re-proven here).
        val tagged = (1..5).map { n -> song(n.toLong(), "Cochise $n", "Band", n, 1, witnessed[0]) } +
            (1..5).map { n -> song((50 + n).toLong(), "Cochise $n", "Band", n, 2, witnessed[1]) }
        assertEquals("witnessed distinct discs must NOT split", SectionPlan.Flat, sectionPlan(tagged))

        // And if the two untagged discs are the SAME quality, there is nothing to arrange -> Flat.
        val sameQualUntagged = (1..5).map { n -> song(n.toLong(), "Cochise $n", "Band", n, null, witnessed[0]) } +
            (1..5).map { n -> song((50 + n).toLong(), "Cochise $n", "Band", n, null, witnessed[0]) }
        val sq = sectionPlan(sameQualUntagged)
        // One quality value across all -> single value -> declines (byValue.size 1 != n 2).
        assertEquals(SectionPlan.Flat, sq)
    }
}
