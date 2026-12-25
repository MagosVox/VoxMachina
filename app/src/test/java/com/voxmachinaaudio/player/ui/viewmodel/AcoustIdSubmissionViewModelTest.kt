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

import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import com.voxmachinaaudio.player.data.db.SongEntity
import com.voxmachinaaudio.player.data.enrichment.EnrichmentFetchPass
import com.voxmachinaaudio.player.data.enrichment.EnrichmentStage
import com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentEntity
import com.voxmachinaaudio.player.data.enrichment.SubmittableFingerprintCandidate
import com.voxmachinaaudio.player.data.enrichment.SubmittedContributionRow
import com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionOutcome
import com.voxmachinaaudio.player.data.enrichment.submission.AcoustIdSubmissionRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/**
 * [AcoustIdSubmissionViewModel] — Rite of the Retired Offering, Gates 1 and 2.
 * `memory/proposed/campaign_rite_of_the_retired_offering.md` §2 G1/G2 ("Update
 * the sealed G2 tests that exercised the synchronous submit... to the new
 * enqueue behavior. Do NOT weaken the OS-INV-4 assertion — re-express it for
 * the enqueue path"; §2 G2 "Reactive Flow Unsubmitted/Submitted pair... rows
 * move tab live").
 *
 * **Drives the ViewModel against a REAL [AcoustIdSubmissionRepository] backed
 * by a real in-memory Room DB** — no [okhttp3.OkHttpClient]/[mockwebserver3.MockWebServer]
 * anywhere in this file: [submit] performs no network I/O itself — it
 * durably attests, then calls the injected [enqueueContribution] lambda (a
 * fake here, mirroring [loadKey]/[storeKey]/[clearKey]'s own Context-free
 * seam shape) and returns.
 *
 * **The OS-INV-4 "no silent submission" regression, re-expressed for the
 * enqueue path (was: "AcoustID never receives a request the attestation
 * dialog did not authorize"; now: "no `pending_enrichment` row is ever
 * stamped `attestedAtMs`, and [enqueueContribution] is never called, outside
 * [AcoustIdSubmissionViewModel.submit]").** Every state-mutating VM call is
 * `.join()`ed inside `runBlocking` — same test-await idiom this file's own
 * prior build already established.
 *
 * **[unsubmittedCandidates]/[submittedRows] are `WhileSubscribed`-backed
 * [kotlinx.coroutines.flow.StateFlow]s — a `.value` read with NO active
 * collector never runs their upstream Room `Flow`** (`stateIn`'s own
 * contract). Every test that asserts against either flow actively collects
 * it first, polling until the expected shape appears — the SAME idiom
 * [EnrichmentReviewViewModelAcceptTest] already established for its own
 * `WhileSubscribed`-backed `queueRows` (Antecessor ADAPTABLE reuse, not a
 * fresh test idiom).
 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AcoustIdSubmissionViewModelTest {

    private lateinit var db: AppDatabase
    private var storedKey: String? = null
    private var enqueueCallCount = 0

    @Before
    fun setUp() {
        Dispatchers.setMain(UnconfinedTestDispatcher())
        db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), AppDatabase::class.java)
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()
        storedKey = null
        enqueueCallCount = 0
    }

    @After
    fun tearDown() {
        db.close()
        Dispatchers.resetMain()
    }

    private fun song(id: Long) = SongEntity(
        id = id,
        title = "Title $id",
        artist = "Artist $id",
        album = "Album $id",
        albumId = 0L,
        durationMs = 200_000L,
        uri = "content://stub/$id",
        albumArtUri = null,
        embeddedArtPath = null,
        artResolved = false,
        canonicalLocation = "/storage/x/$id",
        dateAdded = 0L,
        bitDepth = 16,
        sampleRate = 44_100,
        dateModified = 0L,
        mimeType = "audio/flac",
        fileSize = 40_000_000L,
        compressionType = null,
    )

    private fun submittableRow(songId: Long) = PendingEnrichmentEntity(
        songId = songId,
        stage = EnrichmentStage.FAILED,
        fingerprint = "fp-$songId",
        failureReason = EnrichmentFetchPass.FAILURE_REASON_ACOUSTID_NO_MATCH,
        createdAtMs = 0L,
        updatedAtMs = 0L,
    )

    private fun newViewModel(submissionConsentEnabled: suspend () -> Boolean = { true }): AcoustIdSubmissionViewModel {
        val repository = AcoustIdSubmissionRepository(db.pendingEnrichmentDao())
        return AcoustIdSubmissionViewModel(
            repository = repository,
            loadKey = { storedKey },
            storeKey = { key -> storedKey = key },
            clearKey = { storedKey = null },
            submissionConsentEnabled = submissionConsentEnabled,
            enqueueContribution = { enqueueCallCount++ },
        )
    }

    /** Actively collects [flow] until [predicate] holds, then cancels —
     *  forces a `WhileSubscribed`-backed [kotlinx.coroutines.flow.StateFlow]
     *  to actually start its upstream (see class KDoc). Mirrors
     *  [EnrichmentReviewViewModelAcceptTest]'s own poll idiom. */
    private fun <T> awaitCondition(
        flow: kotlinx.coroutines.flow.StateFlow<T>,
        timeoutMs: Long = 5_000,
        predicate: (T) -> Boolean,
    ): T = runBlocking {
        withTimeout(timeoutMs) {
            var latest = flow.value
            coroutineScope {
                val collectJob = launch { flow.collect { latest = it } }
                while (!predicate(latest)) {
                    delay(10)
                }
                collectJob.cancel()
            }
            latest
        }
    }

    @Test
    fun `with no key stored, userKeyPresent starts false and the unsubmitted list stays empty`() {
        val vm = newViewModel()
        assertFalse(vm.uiState.value.userKeyPresent)
        val rows = awaitCondition(vm.unsubmittedCandidates) { true }
        assertTrue(rows.isEmpty())
    }

    @Test
    fun `saveKey stores the key and does not itself touch the reactive candidate list`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val vm = newViewModel()

        vm.saveKey("my-personal-key").join()

        assertEquals("my-personal-key", storedKey)
        assertTrue(vm.uiState.value.userKeyPresent)
        // Rite of the Retired Offering, Gate 2 — unsubmittedCandidates is
        // LIVE, sourced independently of saveKey; it already carries the
        // submittable row regardless of key presence (the same "no identity
        // floor" candidate set G1's own DAO query established).
        val rows = awaitCondition(vm.unsubmittedCandidates) { it.isNotEmpty() }
        assertEquals(listOf(1L), rows.map { it.songId })
    }

    @Test
    fun `removeKey clears the key but the reactive candidate list is unaffected`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val vm = newViewModel()
        vm.saveKey("k").join()

        vm.removeKey().join()

        assertFalse(vm.uiState.value.userKeyPresent)
        assertNull(storedKey)
        assertTrue(vm.uiState.value.selectedSongIds.isEmpty())
        val rows = awaitCondition(vm.unsubmittedCandidates) { it.isNotEmpty() }
        assertEquals(listOf(1L), rows.map { it.songId })
    }

    @Test
    fun `setSelected toggles a songId in and out of the selection`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))
        val vm = newViewModel()
        vm.saveKey("k").join()

        vm.setSelected(1L, true)
        assertEquals(setOf(1L), vm.uiState.value.selectedSongIds)
        vm.setSelected(2L, true)
        assertEquals(setOf(1L, 2L), vm.uiState.value.selectedSongIds)
        vm.setSelected(1L, false)
        assertEquals(setOf(2L), vm.uiState.value.selectedSongIds)
    }

    @Test
    fun `selectAll reads the live unsubmittedCandidates value, selectNone clears it`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))
        val vm = newViewModel()
        vm.saveKey("k").join()
        // Warm the WhileSubscribed StateFlow so selectAll's own `.value` read
        // is current (class KDoc — a UI caller always collects this flow
        // first via collectAsStateWithLifecycle; this test reproduces that).
        awaitCondition(vm.unsubmittedCandidates) { it.size == 2 }

        vm.selectAll()
        assertEquals(setOf(1L, 2L), vm.uiState.value.selectedSongIds)
        vm.selectNone()
        assertTrue(vm.uiState.value.selectedSongIds.isEmpty())
    }

    @Test
    fun `submit with no selection is a no-op — returns null, submitState never leaves Idle, nothing attested or enqueued`() = runBlocking {
        val vm = newViewModel()
        vm.saveKey("k").join()

        val job = vm.submit()

        assertNull(job)
        assertEquals(AcoustIdSubmitUiState.Idle, vm.uiState.value.submitState)
        assertEquals(0, enqueueCallCount)
    }

    @Test
    fun `submit attests the selection, enqueues the worker exactly once, reports Queued, and the row leaves the Unsubmitted tab live`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val vm = newViewModel()
        vm.saveKey("my-personal-key").join()
        awaitCondition(vm.unsubmittedCandidates) { it.size == 1 }
        vm.selectAll()

        vm.submit()?.join()

        assertEquals(AcoustIdSubmitUiState.Queued, vm.uiState.value.submitState)
        assertEquals(1, enqueueCallCount)
        // RO-INV-1 firewall write — the DAO row is durably attested.
        assertEquals(true, db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs != null)
        // Selection is cleared post-queue — re-tapping Send with no new
        // selection cannot re-fire the same batch.
        assertTrue(vm.uiState.value.selectedSongIds.isEmpty())
        // Rite of the Retired Offering, Gate 2 — the just-attested row drops
        // out of the LIVE Unsubmitted stream with no explicit refresh call
        // (RO-INV-2's "a row leaves the Unsubmitted pool at ATTESTATION").
        val remaining = awaitCondition(vm.unsubmittedCandidates) { it.isEmpty() }
        assertTrue(remaining.isEmpty())
    }

    @Test
    fun `submit resolves FeatureFatal and preserves the selection when no key is stored — nothing attested, nothing enqueued`() = runBlocking {
        // Rite of the Retired Offering, Gate 1 — OS-INV-4 re-expressed for
        // the enqueue path: a blank/missing key must stop BEFORE any
        // attestation write, not merely before a (now nonexistent, at this
        // layer) network call.
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val vm = newViewModel()
        vm.saveKey("my-personal-key").join()
        vm.setSelected(1L, true)
        storedKey = ""

        vm.submit()?.join()

        val done = vm.uiState.value.submitState as AcoustIdSubmitUiState.Done
        assertTrue(done.outcome is AcoustIdSubmissionOutcome.FeatureFatal)
        assertEquals(setOf(1L), vm.uiState.value.selectedSongIds)
        assertEquals(0, enqueueCallCount)
        assertNull(
            "no key means no attestation write — RO-INV-1 firewall regression",
            db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs,
        )
    }

    @Test
    fun `submit resolves ConsentRevoked and never attests or enqueues when the boundary-level consent re-check reads false`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val vm = newViewModel(submissionConsentEnabled = { false })
        vm.saveKey("my-personal-key").join()
        vm.setSelected(1L, true)

        vm.submit()?.join()

        val done = vm.uiState.value.submitState as AcoustIdSubmitUiState.Done
        assertTrue(done.outcome is AcoustIdSubmissionOutcome.ConsentRevoked)
        assertEquals(setOf(1L), vm.uiState.value.selectedSongIds)
        assertEquals(0, enqueueCallCount)
        assertNull(
            "consent OFF means no attestation write — the RO-INV-1 firewall's own upstream gate",
            db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs,
        )
    }

    @Test
    fun `dismissSubmitResult resets submitState to Idle`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val vm = newViewModel()
        vm.saveKey("k").join()
        vm.setSelected(1L, true)
        vm.submit()?.join()

        vm.dismissSubmitResult()

        assertEquals(AcoustIdSubmitUiState.Idle, vm.uiState.value.submitState)
    }

    // ---- Gate B.4 (Rite of the Truthful Passage) — submission fault-isolation ----

    @Test
    fun `submit catches a throw from enqueueContribution, resolves Done(UnexpectedFailure), and preserves the selection for a retry`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val repository = AcoustIdSubmissionRepository(db.pendingEnrichmentDao())
        val vm = AcoustIdSubmissionViewModel(
            repository = repository,
            loadKey = { storedKey },
            storeKey = { key -> storedKey = key },
            clearKey = { storedKey = null },
            submissionConsentEnabled = { true },
            enqueueContribution = { throw IllegalStateException("boom") },
        )
        vm.saveKey("my-personal-key").join()
        awaitCondition(vm.unsubmittedCandidates) { it.size == 1 }
        vm.selectAll()

        vm.submit()?.join()

        val done = vm.uiState.value.submitState as AcoustIdSubmitUiState.Done
        assertTrue(done.outcome is AcoustIdSubmissionOutcome.UnexpectedFailure)
        // CRITICAL (Ergonomicus P1) — selection survives so the listener can
        // retry by re-tapping; only the Queued success path clears it.
        assertEquals(setOf(1L), vm.uiState.value.selectedSongIds)
        // attest() itself is a single guarded UPDATE that ran to completion
        // before the throw (which came from enqueueContribution) — the row
        // IS durably attested even though this dispatch reports failure,
        // proving the partial-effect window the outcome's own KDoc names is
        // real and this test exercises it, not merely a hypothetical.
        assertEquals(true, db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs != null)
    }

    @Test
    fun `submit catches a throw from repository attest (before any enqueue), resolves Done(UnexpectedFailure), preserves the selection, and never calls enqueueContribution`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        // AcoustIdSubmissionRepository is a plain (non-open) class in
        // production; simplest fault-injection is a DAO wrapper (Kotlin
        // interface delegation) that throws from recordAttested alone,
        // delegating every other call through to the real Room DAO — proves
        // the SAME catch in submit() handles a throw originating BEFORE
        // enqueueContribution is ever reached, not only one from it.
        val faultyDao = ThrowingRecordAttestedDao(db.pendingEnrichmentDao())
        val vm = AcoustIdSubmissionViewModel(
            repository = AcoustIdSubmissionRepository(faultyDao),
            loadKey = { storedKey },
            storeKey = { key -> storedKey = key },
            clearKey = { storedKey = null },
            submissionConsentEnabled = { true },
            enqueueContribution = { enqueueCallCount++ },
        )
        vm.saveKey("my-personal-key").join()
        awaitCondition(vm.unsubmittedCandidates) { it.size == 1 }
        vm.selectAll()

        vm.submit()?.join()

        val done = vm.uiState.value.submitState as AcoustIdSubmitUiState.Done
        assertTrue(done.outcome is AcoustIdSubmissionOutcome.UnexpectedFailure)
        assertEquals(setOf(1L), vm.uiState.value.selectedSongIds)
        assertEquals(0, enqueueCallCount)
        assertNull(
            "attest itself threw before ever committing -- nothing was attested",
            db.pendingEnrichmentDao().findBySongId(1L)!!.attestedAtMs,
        )
    }

    // ---- Rite of the Retired Offering, Gate 2 — tab-switching + reactive counts ----

    @Test
    fun `selectedTab defaults to UNSUBMITTED and selectTab switches it`() {
        val vm = newViewModel()
        assertEquals(AcoustIdSubmissionTab.UNSUBMITTED, vm.selectedTab.value)

        vm.selectTab(AcoustIdSubmissionTab.SUBMITTED)
        assertEquals(AcoustIdSubmissionTab.SUBMITTED, vm.selectedTab.value)

        vm.selectTab(AcoustIdSubmissionTab.UNSUBMITTED)
        assertEquals(AcoustIdSubmissionTab.UNSUBMITTED, vm.selectedTab.value)
    }

    @Test
    fun `submittedRows is empty until a row is durably acked, then reflects it live`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val vm = newViewModel()
        vm.saveKey("k").join()

        val beforeAck = awaitCondition(vm.submittedRows) { true }
        assertTrue(beforeAck.isEmpty())

        // Simulate the durable worker's own ack write (ContributionPass
        // scope, not this ViewModel's — this test only proves the ledger
        // reads it live, not that this ViewModel writes it).
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 1L)
        db.pendingEnrichmentDao().recordSubmissionAck(
            songId = 1L,
            submissionId = "sub-1",
            submissionStatus = "pending",
            submittedAtMs = 2L,
        )

        val afterAck = awaitCondition(vm.submittedRows) { it.isNotEmpty() }
        assertEquals(listOf(1L), afterAck.map { it.songId })
        assertEquals("pending", afterAck.first().submissionStatus)
    }

    @Test
    fun `submittedRows advances live when Phase B resolves a status`() = runBlocking {
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().recordAttested(listOf(1L), attestedAtMs = 1L)
        db.pendingEnrichmentDao().recordSubmissionAck(
            songId = 1L,
            submissionId = "sub-1",
            submissionStatus = "pending",
            submittedAtMs = 2L,
        )
        val vm = newViewModel()
        vm.saveKey("k").join()
        awaitCondition(vm.submittedRows) { it.isNotEmpty() && it.first().submissionStatus == "pending" }

        db.pendingEnrichmentDao().recordSubmissionStatus(songId = 1L, submissionStatus = "imported")

        val resolved: List<SubmittedContributionRow> = awaitCondition(vm.submittedRows) {
            it.isNotEmpty() && it.first().submissionStatus == "imported"
        }
        assertEquals("imported", resolved.first().submissionStatus)
    }

    // ---- G2 gate-close remediation (Ergonomicus P1) — the attested-but-unsent window ----

    @Test
    fun `an attested-but-not-yet-acked row appears in submittedRows as queued and leaves unsubmittedCandidates — closes the invisible window`() = runBlocking {
        // Rite of the Retired Offering, Gate 2 — the finding this test
        // proves closed: before RO-INV-2's amendment, a row that had been
        // attested (Contribute tapped) but not yet acked by
        // ContributionWorker (submittedAtMs still null) vanished from BOTH
        // tabs — excluded from Unsubmitted by its own attestedAtMs IS NULL
        // clause, and excluded from Submitted by the ORIGINAL submittedAtMs
        // IS NOT NULL clause. This test attests WITHOUT ever acking, and
        // asserts the row now surfaces in submittedRows with submittedAtMs
        // still null (the queued display-state signal).
        db.songDao().upsert(listOf(song(1L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        val vm = newViewModel()
        vm.saveKey("my-personal-key").join()
        awaitCondition(vm.unsubmittedCandidates) { it.size == 1 }
        vm.selectAll()

        vm.submit()?.join()

        assertEquals(AcoustIdSubmitUiState.Queued, vm.uiState.value.submitState)
        // Leaves the Unsubmitted tab (already covered by the sibling test
        // above, re-asserted here as the OTHER half of the partition this
        // fix closes).
        val remainingUnsubmitted = awaitCondition(vm.unsubmittedCandidates) { it.isEmpty() }
        assertTrue(remainingUnsubmitted.isEmpty())
        // Appears in the Submitted tab, queued (submittedAtMs null) — no
        // ContributionWorker ack has run in this test.
        val submitted = awaitCondition(vm.submittedRows) { it.isNotEmpty() }
        assertEquals(listOf(1L), submitted.map { it.songId })
        assertNull(
            "a queued row has not been acked yet — submittedAtMs stays null until the worker's own write",
            submitted.single().submittedAtMs,
        )
        assertNull(
            "submissionStatus also stays null for a queued row — the display status is derived from " +
                "submittedAtMs, never from this column",
            submitted.single().submissionStatus,
        )
    }

    @Test
    fun `switching tabs preserves selectedSongIds`() = runBlocking {
        db.songDao().upsert(listOf(song(1L), song(2L)))
        db.pendingEnrichmentDao().upsert(submittableRow(1L))
        db.pendingEnrichmentDao().upsert(submittableRow(2L))
        val vm = newViewModel()
        vm.saveKey("k").join()
        awaitCondition(vm.unsubmittedCandidates) { it.size == 2 }
        vm.setSelected(1L, true)

        vm.selectTab(AcoustIdSubmissionTab.SUBMITTED)
        assertEquals(
            "the selection is a plain UI-state field independent of selectedTab",
            setOf(1L),
            vm.uiState.value.selectedSongIds,
        )

        vm.selectTab(AcoustIdSubmissionTab.UNSUBMITTED)
        assertEquals(setOf(1L), vm.uiState.value.selectedSongIds)
    }
}

/**
 * Gate B.4 (Rite of the Truthful Passage) fault-injection fake — delegates
 * every [com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao]
 * call to [delegate] EXCEPT [recordAttested], which always throws. Kotlin
 * interface delegation (`by delegate`) keeps this to the ONE overridden
 * method rather than hand-implementing the full DAO surface.
 */
private class ThrowingRecordAttestedDao(
    private val delegate: com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao,
) : com.voxmachinaaudio.player.data.enrichment.PendingEnrichmentDao by delegate {
    override suspend fun recordAttested(songIds: List<Long>, attestedAtMs: Long) {
        throw IllegalStateException("boom")
    }
}
