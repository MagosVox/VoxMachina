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

package com.voxmachinaaudio.player.data.enrichment.writeback

import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.room.Room
import com.voxmachinaaudio.player.data.db.AppDatabase
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.Rule
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.Executors

/**
 * [SidecarArtWritePort] — Rite of the Attested Identity, AW-N2. `memory/
 * proposed/campaign_rite_of_the_attested_identity.md` §12.2 AW-N2, §7
 * INV-2/INV-6/INV-11.
 *
 * Same fakes-for-SAF/real-Room-for-DAO shape as [TagWriteBackOrchestratorTest]
 * (this project carries no mocking framework — [TagWorkerPort]'s own KDoc).
 * Covers the four AW-N2 build-report obligations: FILL create-new, CONFLICT
 * replace-at-the-DETECTED-filename, backup-on-conflict + revert-restore
 * (including the immutable-once-captured guard), and the marker
 * record-precedes-swap / clear-follows-swap ordering the shared
 * [performMarkerGuardedSwap] choreography provides.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SidecarArtWritePortTest {

    @get:Rule
    val tempFolder = TemporaryFolder()

    private lateinit var db: AppDatabase
    private lateinit var documents: FakeSidecarDocumentWritePort
    private lateinit var pendingSwaps: FakeSidecarPendingSwapStore
    private lateinit var port: SidecarArtWritePort

    private val callLog = mutableListOf<String>()
    private val parentUri = Uri.parse("content://fake/document/parent")
    private val existingSidecarUri = Uri.parse("content://fake/document/cover.png")

    // Folder-location coordinates [parentUri] itself derives to (Rite of the
    // Rooted Sidecar) — `Uri.authority` + `SafTreeUriParsing.extractDocumentId`.
    // Hardcoded here (rather than re-deriving via the parsing helper) since
    // this suite's own `parentUri` shape is fixed and known.
    private val treeAuthority = "fake"
    private val parentDocId = "parent"

    @Before
    fun setUp() {
        db = Room.inMemoryDatabaseBuilder(
            RuntimeEnvironment.getApplication(),
            AppDatabase::class.java,
        )
            .fallbackToDestructiveMigration()
            .allowMainThreadQueries()
            .build()

        documents = FakeSidecarDocumentWritePort(tempFolder.newFolder("saf"), callLog)
        pendingSwaps = FakeSidecarPendingSwapStore(callLog)

        port = SidecarArtWritePort(
            documentWritePort = documents,
            sidecarArtBackupDao = db.sidecarArtBackupDao(),
            writeBackLock = WriteBackLock(),
            pendingSwapStore = pendingSwaps,
            clock = { 42_000L },
        )
    }

    @After
    fun tearDown() {
        if (::db.isInitialized) db.close()
    }

    // =========================================================================
    // FILL — no existing sidecar, direct create-and-write, no swap/marker/backup
    // =========================================================================

    @Test
    fun `FILL creates a fresh document at the final name directly, no swap, no marker, no backup`() = runBlocking {
        val outcome = port.writeFill(
            parentDocumentUri = parentUri,
            displayName = "folder.jpg",
            mimeType = "image/jpeg",
            bytes = "fresh-fill-bytes".toByteArray(),
        )

        assertTrue(outcome is SidecarWriteOutcome.FillSuccess)
        assertEquals(1, documents.createAndWriteCalls.size)
        assertEquals("folder.jpg", documents.createAndWriteCalls.single().displayName)
        assertEquals("fresh-fill-bytes", String(documents.createAndWriteCalls.single().bytes))
        assertTrue("FILL never swaps", documents.swapCalls.isEmpty())
        assertTrue("FILL never records a marker", pendingSwaps.recordCalls.isEmpty())
        assertNull("FILL never backs up", db.sidecarArtBackupDao().findByFolderKey(treeAuthority, parentDocId, "folder.jpg"))
    }

    @Test
    fun `FILL create failure surfaces AbortedCreateOrWriteFailed`() = runBlocking {
        documents.failCreateAndWrite = true

        val outcome = port.writeFill(parentUri, "folder.jpg", "image/jpeg", "bytes".toByteArray())

        assertEquals(SidecarWriteOutcome.AbortedCreateOrWriteFailed, outcome)
    }

    // =========================================================================
    // CONFLICT — replace at the DETECTED existing filename, never a blind
    // "folder.jpg" write when e.g. "cover.png" is what's actually there.
    // =========================================================================

    @Test
    fun `CONFLICT replace writes the temp under the DETECTED filename, promotes to that SAME name`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("original-cover-bytes"))

        val outcome = port.writeConflict(
            parentDocumentUri = parentUri,
            existingSidecarUri = existingSidecarUri,
            existingSidecarDisplayName = "cover.png",
            mimeType = "image/png",
            newBytes = "new-cover-bytes".toByteArray(),
        )

        assertTrue(outcome is SidecarWriteOutcome.ReplaceSuccess)
        val createCall = documents.createAndWriteCalls.single()
        assertEquals(
            "the temp name must derive from the DETECTED filename, never a hardcoded folder.jpg",
            "cover.png${SafDocumentWritePort.TEMP_SUFFIX}",
            createCall.displayName,
        )
        assertEquals("new-cover-bytes", String(createCall.bytes))
        val swapCall = documents.swapCalls.single()
        assertEquals(
            "the promote target must be the SAME detected filename, never a library-default",
            "cover.png",
            swapCall.finalDisplayName,
        )
    }

    @Test
    fun `CONFLICT is refused if the current sidecar cannot be read for backup capture -- never overwrites without a committed original`() = runBlocking {
        // existingSidecarUri deliberately NOT registered -- openForRead returns null.
        val outcome = port.writeConflict(
            parentDocumentUri = parentUri,
            existingSidecarUri = existingSidecarUri,
            existingSidecarDisplayName = "cover.png",
            mimeType = "image/png",
            newBytes = "new-cover-bytes".toByteArray(),
        )

        assertEquals(SidecarWriteOutcome.AbortedBackupCaptureFailed, outcome)
        assertTrue("no temp was ever created -- refused before step 4", documents.createAndWriteCalls.isEmpty())
        assertNull(db.sidecarArtBackupDao().findByFolderKey(treeAuthority, parentDocId, "cover.png"))
    }

    // =========================================================================
    // Backup-on-conflict + revert-restore, including immutable-once-captured.
    // =========================================================================

    @Test
    fun `first conflict-replace captures the ORIGINAL bytes as a durable backup`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("pristine-original-bytes"))

        port.writeConflict(
            parentDocumentUri = parentUri,
            existingSidecarUri = existingSidecarUri,
            existingSidecarDisplayName = "cover.png",
            mimeType = "image/png",
            newBytes = "enriched-bytes".toByteArray(),
        )

        val backup = db.sidecarArtBackupDao().findByFolderKey(treeAuthority, parentDocId, "cover.png")
        assertEquals("pristine-original-bytes", String(backup!!.backupArtBytes))
        assertEquals("cover.png", backup.backupFileName)
        assertEquals(42_000L, backup.backupCapturedAtMs)
    }

    @Test
    fun `a SECOND conflict-replace does NOT decay the already-captured backup -- immutable once captured`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("pristine-original-bytes"))

        port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "first-enrichment".toByteArray())
        // Re-register the (now-swapped) document under the SAME uri key so a
        // second conflict-replace has something to read/write against.
        documents.registerFile(existingSidecarUri, seedFile("first-enrichment"))

        port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "second-enrichment".toByteArray())

        val backup = db.sidecarArtBackupDao().findByFolderKey(treeAuthority, parentDocId, "cover.png")!!
        assertEquals(
            "the backup must STILL be the true pristine original, never the intermediate first-enrichment state",
            "pristine-original-bytes",
            String(backup.backupArtBytes),
        )
    }

    // =========================================================================
    // Rite of the Rooted Sidecar (2026-08-06) — INV-RS-1/INV-RS-2/INV-RS-3.
    // `memory/proposed/campaign_rite_of_the_rooted_sidecar.md`.
    // =========================================================================

    /**
     * INV-RS-1 (unit half) — verifies the port's folder-key lookup is
     * `songId`-independent BY CONSTRUCTION: [SidecarArtWritePort] has no
     * `songId` parameter at all, so a direct DAO lookup by
     * (`treeAuthority`, `parentDocId`, `backupFileName`) alone necessarily
     * finds the row no caller-supplied `songId` could have influenced.
     * This does not itself exercise a `songId` re-key — there is no
     * `songId` in scope here to re-key. The genuine end-to-end re-key proof
     * (an actual songId 1→99 re-key against this same folder-keyed table)
     * lives in `EnrichmentReviewViewModelAcceptTest`'s own INV-RS-1 test;
     * that is the authoritative evidence for the re-key claim, this test
     * only pins the port-level lookup shape it depends on.
     */
    @Test
    fun `INV-RS-1 - a folder-keyed backup is found regardless of which songId a caller currently associates with the folder`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("pristine-original-bytes"))
        port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "enriched-bytes".toByteArray())

        // The backup row carries no songId column to strand -- a direct
        // folder-key lookup (the ONLY lookup shape this table supports)
        // finds it, proving a songId re-key has nothing to orphan.
        val backup = db.sidecarArtBackupDao().findByFolderKey(treeAuthority, parentDocId, "cover.png")
        assertNotNull("the backup must be reachable by folder location alone, with no songId involved", backup)
        assertEquals("pristine-original-bytes", String(backup!!.backupArtBytes))
    }

    /**
     * INV-RS-2 — same-folder double-capture bug is cured for free. TWO
     * DIFFERENT songs' sidecar documents in the SAME folder (same
     * `parentUri`, same detected filename `"cover.png"` -- the shared
     * folder-art convention) must resolve to the SAME backup row: the
     * FIRST song's conflict-replace captures the true pristine original;
     * a SECOND song's later conflict-replace against the SAME folder+name
     * must find that existing row and never re-capture (never backing up
     * the first song's already-applied art as though it were "the
     * original").
     */
    @Test
    fun `INV-RS-2 - a second song's conflict-replace in the SAME folder finds the first song's backup, never re-captures`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("pristine-original-bytes"))

        // "Song A" conflict-replaces first -- captures the true original.
        port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "song-a-enrichment".toByteArray())
        documents.registerFile(existingSidecarUri, seedFile("song-a-enrichment"))

        // "Song B" -- a DIFFERENT song sharing the SAME folder+filename --
        // conflict-replaces next. No songId is threaded through this port at
        // all any more; the SAME folder+name IS the shared identity.
        port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "song-b-enrichment".toByteArray())

        val backup = db.sidecarArtBackupDao().findByFolderKey(treeAuthority, parentDocId, "cover.png")!!
        assertEquals(
            "the backup must still be the TRUE pristine original from before EITHER song's replace, " +
                "never song A's own already-applied art captured as though it were the original",
            "pristine-original-bytes",
            String(backup.backupArtBytes),
        )
    }

    @Test
    fun `revert restores the backed-up bytes over the current sidecar`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("pristine-original-bytes"))
        port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "enriched-bytes".toByteArray())
        documents.createAndWriteCalls.clear()
        documents.swapCalls.clear()
        // Simulate the enriched file now living at the same document key.
        documents.registerFile(existingSidecarUri, seedFile("enriched-bytes"))

        val outcome = port.revert(
            parentDocumentUri = parentUri,
            currentSidecarUri = existingSidecarUri,
            currentSidecarDisplayName = "cover.png",
            mimeType = "image/png",
        )

        assertTrue(outcome is SidecarRevertOutcome.Success)
        assertEquals(
            "revert must write the ORIGINAL pristine bytes back, never the enriched ones",
            "pristine-original-bytes",
            String(documents.createAndWriteCalls.single().bytes),
        )
        assertEquals("cover.png", documents.swapCalls.single().finalDisplayName)
    }

    @Test
    fun `revert with no backup row returns NoBackupAvailable, never a silent no-op`() = runBlocking {
        val outcome = port.revert(parentUri, existingSidecarUri, "cover.png", "image/png")
        assertEquals(SidecarRevertOutcome.NoBackupAvailable, outcome)
        assertTrue(documents.createAndWriteCalls.isEmpty())
    }

    /**
     * AW-N3 folded [P2] (Logis) — [SidecarArtWritePort.revert]'s own
     * `SidecarWriteOutcome.SwapOrphaned` branch was untested. [revert] must
     * relay the orphan verbatim (never collapse it into the generic
     * `AbortedWriteFailed` — an orphaned sole-survivor temp needs
     * [SwapMarkerRecovery], not a naive re-dispatch, exactly like
     * [WriteBackOutcome.SwapOrphaned]'s own posture on the tag-write side).
     */
    @Test
    fun `revert relays a SwapOrphaned outcome verbatim, never collapsed to AbortedWriteFailed`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("pristine-original-bytes"))
        port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "enriched-bytes".toByteArray())
        documents.registerFile(existingSidecarUri, seedFile("enriched-bytes"))

        val orphanUri = Uri.parse("content://fake/temp/revert-orphan")
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(orphanUri)

        val outcome = port.revert(
            parentDocumentUri = parentUri,
            currentSidecarUri = existingSidecarUri,
            currentSidecarDisplayName = "cover.png",
            mimeType = "image/png",
        )

        assertEquals(SidecarRevertOutcome.SwapOrphaned(orphanUri), outcome)
    }

    /**
     * AW-N3 folded [P2] (Logis) — [SidecarArtWritePort.revert]'s own
     * `AbortedWriteFailed` collapse branch (every OTHER [SidecarWriteOutcome]
     * failure — create/write failure, backup-capture failure, swap failure —
     * maps onto this one honest "the restore-write itself failed" outcome,
     * per [SidecarRevertOutcome.AbortedWriteFailed]'s own class KDoc).
     * Exercised via a create-and-write failure on the restore's own temp
     * write (the SAME primitive [SidecarArtWritePort.writeConflict] itself
     * uses for a CONFLICT replace — [revert] reuses [writeConflict]
     * verbatim, class KDoc).
     */
    @Test
    fun `revert collapses a create-and-write failure to AbortedWriteFailed`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("pristine-original-bytes"))
        port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "enriched-bytes".toByteArray())
        documents.registerFile(existingSidecarUri, seedFile("enriched-bytes"))
        documents.failCreateAndWrite = true

        val outcome = port.revert(
            parentDocumentUri = parentUri,
            currentSidecarUri = existingSidecarUri,
            currentSidecarDisplayName = "cover.png",
            mimeType = "image/png",
        )

        assertEquals(SidecarRevertOutcome.AbortedWriteFailed, outcome)
    }

    // =========================================================================
    // INV-11 marker record precedes the destructive swap; clear follows a
    // Promoted swap. Shared choreography (performMarkerGuardedSwap) proof —
    // AW-N2's own [P0] obligation.
    // =========================================================================

    @Test
    fun `marker is recorded strictly BEFORE the destructive swap, and cleared after a Promoted swap`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("original-cover-bytes"))

        val outcome = port.writeConflict(
            parentDocumentUri = parentUri,
            existingSidecarUri = existingSidecarUri,
            existingSidecarDisplayName = "cover.png",
            mimeType = "image/png",
            newBytes = "new-cover-bytes".toByteArray(),
        )

        assertTrue(outcome is SidecarWriteOutcome.ReplaceSuccess)
        val recordIndex = callLog.indexOf("record")
        val swapIndex = callLog.indexOf("swap")
        assertTrue("both calls must have happened", recordIndex >= 0 && swapIndex >= 0)
        assertTrue("record must precede swap: $callLog", recordIndex < swapIndex)

        assertEquals(1, pendingSwaps.recordCalls.size)
        val recorded = pendingSwaps.recordCalls.single()
        assertEquals(existingSidecarUri.toString(), recorded.documentUriKey)
        assertEquals("cover.png${SafDocumentWritePort.TEMP_SUFFIX}", recorded.tempName)
        assertEquals("cover.png", recorded.finalDisplayName)
        assertEquals(
            "Promoted -- the marker must be cleared, nothing left pending",
            listOf(existingSidecarUri.toString()),
            pendingSwaps.clearCalls,
        )
        assertTrue(pendingSwaps.markers.isEmpty())
    }

    @Test
    fun `marker is LEFT PENDING on an orphaned swap -- the temp genuinely IS the sole survivor`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("original-cover-bytes"))
        val orphanUri = Uri.parse("content://fake/temp/orphan")
        documents.swapOutcomeOverride = DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(orphanUri)

        val outcome = port.writeConflict(
            parentDocumentUri = parentUri,
            existingSidecarUri = existingSidecarUri,
            existingSidecarDisplayName = "cover.png",
            mimeType = "image/png",
            newBytes = "new-cover-bytes".toByteArray(),
        )

        assertEquals(SidecarWriteOutcome.SwapOrphaned(orphanUri), outcome)
        assertTrue(
            "an orphaned sole-survivor temp must NEVER be reaped",
            documents.reapedUris.isEmpty(),
        )
        assertEquals(1, pendingSwaps.markers.size)
        assertTrue(pendingSwaps.clearCalls.isEmpty())
    }

    @Test
    fun `marker record failure aborts BEFORE the destructive swap, temp reaped`() = runBlocking {
        documents.registerFile(existingSidecarUri, seedFile("original-cover-bytes"))
        pendingSwaps.recordShouldThrow = true

        val outcome = port.writeConflict(
            parentDocumentUri = parentUri,
            existingSidecarUri = existingSidecarUri,
            existingSidecarDisplayName = "cover.png",
            mimeType = "image/png",
            newBytes = "new-cover-bytes".toByteArray(),
        )

        assertEquals(SidecarWriteOutcome.AbortedSwapFailed, outcome)
        assertTrue("swap() must never be reached", callLog.none { it == "swap" })
        assertEquals(1, documents.reapedUris.size)
    }

    private fun <T> onFakeMain(block: suspend (callerThread: Thread) -> T): T {
        val mainExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "fake-main") }
        try {
            Dispatchers.setMain(mainExecutor.asCoroutineDispatcher())
            return runBlocking {
                withContext(Dispatchers.Main) {
                    val caller = Thread.currentThread()
                    assertTrue(caller.name.startsWith("fake-main"))
                    block(caller)
                }
            }
        } finally {
            Dispatchers.resetMain()
            mainExecutor.shutdownNow()
        }
    }

    private fun assertOffCaller(caller: Thread, threads: List<Thread>, expectedCount: Int) {
        assertEquals("every motion step must be observed", expectedCount, threads.size)
        for (t in threads) {
            assertTrue("sidecar motion step ran on the caller (main) thread: ${t.name}", t !== caller)
            assertTrue(!t.name.startsWith("fake-main"))
        }
    }

    /**
     * TA1: Calls `writeConflict` (port built WITHOUT a dispatcher argument, so the default) from
     * a Main caller named "fake-main" and asserts the temp write and the swap ran on a thread
     * other than the caller's. Pre-change the motion ran inline on the caller thread, so it fails.
     *
     * TA2: Replacing a folder's cover image never freezes the screen.
     *
     * TA3: Preserves `threading_charter.md` tc.Th2 (off-main-thread admission: I/O must not
     * block the main thread).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `the conflict motion runs off the caller thread under the default dispatcher`() {
        documents.registerFile(existingSidecarUri, seedFile("original-cover-bytes"))
        val caller = onFakeMain { c ->
            val outcome = port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "new-cover-bytes".toByteArray())
            assertTrue(outcome is SidecarWriteOutcome.ReplaceSuccess)
            c
        }
        assertOffCaller(caller, documents.callThreads, 2)
    }

    /**
     * TA1: Calls `writeFill` (default dispatcher) from a Main caller named "fake-main" and
     * asserts `createAndWrite` ran on another thread. Pre-change it ran on the caller thread.
     *
     * TA2: Saving a new folder cover image never freezes the screen.
     *
     * TA3: Preserves `threading_charter.md` tc.Th2 (off-main-thread admission: I/O must not
     * block the main thread).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `fill runs off the caller thread under the default dispatcher`() {
        val caller = onFakeMain { c ->
            val outcome = port.writeFill(parentUri, "folder.jpg", "image/jpeg", "fresh".toByteArray())
            assertTrue(outcome is SidecarWriteOutcome.FillSuccess)
            c
        }
        assertOffCaller(caller, documents.callThreads, 1)
    }

    /**
     * TA1: Calls `deleteFill` from a Main caller named "fake-main" and asserts the reap ran on
     * another thread and the created document is gone. Pre-change the reap ran on the caller
     * thread.
     *
     * TA2: Undoing a folder cover image never freezes the screen.
     *
     * TA3: Preserves `threading_charter.md` tc.Th2 (off-main-thread admission: I/O must not
     * block the main thread).
     */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `deleting a fill runs off the caller thread`() {
        val created = runBlocking {
            (port.writeFill(parentUri, "folder.jpg", "image/jpeg", "fresh".toByteArray()) as SidecarWriteOutcome.FillSuccess).newUri
        }
        val caller = onFakeMain { c ->
            assertTrue(port.deleteFill(created))
            c
        }
        assertOffCaller(caller, documents.reapThreads, 1)
        assertTrue(created.toString() !in documents.liveUris())
    }

    /**
     * TA1: Cancels the job inside the durable marker record during the conflict motion (temp
     * sidecar already created) and asserts the temp is reaped exactly once, swap is never
     * called and the original sidecar is still present. Pre-change nothing reaps on cancel, so
     * the reap count is 0.
     *
     * TA2: Backing out of a cover replacement at the swap boundary leaves no stray temp image in
     * the folder and the existing cover is unchanged.
     *
     * TA3: No governing-document law applies; the property held is that a replacement cancelled
     * before the swap runs leaves no temp file behind.
     */
    @Test
    fun `cancel inside the marker record reaps the sidecar temp exactly once and never swaps`() {
        documents.registerFile(existingSidecarUri, seedFile("original-cover-bytes"))
        runBlocking {
            val job: Job = launch {
                port.writeConflict(parentUri, existingSidecarUri, "cover.png", "image/png", "new-cover-bytes".toByteArray())
            }
            pendingSwaps.onRecord = { job.cancel(); yield() }
            job.join()
            assertTrue(job.isCancelled)
        }
        assertEquals("the temp must be reaped exactly once", 1, documents.reapedUris.size)
        assertTrue(documents.reapedUris.single().toString().startsWith("content://fake/created/"))
        assertTrue("swap must never run", callLog.none { it == "swap" })
        assertTrue("no temp may be left behind", documents.liveUris().none { it.startsWith("content://fake/created/") })
        assertTrue("the original sidecar is untouched", existingSidecarUri.toString() in documents.liveUris())
    }

    private fun seedFile(contents: String): File =
        File(tempFolder.root, "seed-${System.nanoTime()}").apply { writeText(contents) }
}

// =============================================================================
// Fakes — this project carries no mocking framework (see TagWorkerPort's own
// KDoc, TagWriteBackOrchestratorTest's own equivalent fakes).
// =============================================================================

private data class RecordedCreateAndWrite(val displayName: String, val bytes: ByteArray)
private data class RecordedSwap(val originalUri: Uri, val tempUri: Uri, val finalDisplayName: String)

private class FakeSidecarDocumentWritePort(
    private val tempDir: File,
    private val callLog: MutableList<String>,
) : DocumentWritePort {
    private val files = mutableMapOf<String, File>()
    var failCreateAndWrite = false
    var swapOutcomeOverride: DocumentWritePort.SwapOutcome? = null
    val createAndWriteCalls = mutableListOf<RecordedCreateAndWrite>()
    val swapCalls = mutableListOf<RecordedSwap>()
    val reapedUris = mutableListOf<Uri>()
    private var counter = 0

    /** Threads the temp write and the swap ran on, in call order (read only after the motion has finished). */
    val callThreads = mutableListOf<Thread>()

    /** Threads each [reap] ran on. */
    val reapThreads = mutableListOf<Thread>()

    /** Every document URI currently present, as strings. */
    fun liveUris(): Set<String> = files.keys.toSet()

    fun registerFile(uri: Uri, file: File) {
        files[uri.toString()] = file
    }

    override suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): DocumentWritePort.TempDocument? = null // unused by this suite

    override suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri? {
        callThreads += Thread.currentThread()
        createAndWriteCalls += RecordedCreateAndWrite(displayName, bytes)
        if (failCreateAndWrite) return null
        val file = File(tempDir, "$displayName-${counter++}").apply { writeBytes(bytes) }
        val uri = Uri.parse("content://fake/created/${file.name}")
        files[uri.toString()] = file
        return uri
    }

    override fun openForRead(uri: Uri): ParcelFileDescriptor? =
        files[uri.toString()]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_ONLY) }

    override fun openForWrite(uri: Uri): ParcelFileDescriptor? =
        files[uri.toString()]?.let { ParcelFileDescriptor.open(it, ParcelFileDescriptor.MODE_READ_WRITE) }

    override fun reap(tempUri: Uri): Boolean {
        reapThreads += Thread.currentThread()
        reapedUris += tempUri
        return files.remove(tempUri.toString()) != null
    }

    // Gate 2 "Kept Hand" (Shape B) — durability fsync; sidecar-art is
    // architecturally immune to the tag-leg bug (its own fsyncDocument call
    // inside createAndWrite), so this fake just always-succeeds.
    override fun fsync(uri: Uri): Boolean = true

    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome {
        callLog += "swap"
        callThreads += Thread.currentThread()
        swapCalls += RecordedSwap(originalUri, tempUri, finalDisplayName)
        swapOutcomeOverride?.let { return it }
        val tempFile = files[tempUri.toString()] ?: return DocumentWritePort.SwapOutcome.OriginalUntouched
        files.remove(originalUri.toString())
        files.remove(tempUri.toString())
        val newUri = Uri.parse("content://fake/swapped/${tempFile.name}")
        files[newUri.toString()] = tempFile
        return DocumentWritePort.SwapOutcome.Promoted(newUri)
    }

    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport =
        DocumentWritePort.RecoveryReport(emptyList(), emptyList())

    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult =
        DocumentWritePort.DocumentLookupResult.Absent
}

private class FakeSidecarPendingSwapStore(
    private val callLog: MutableList<String>,
) : PendingSwapStorePort {
    val markers = mutableListOf<PendingSwapMarker>()
    val recordCalls = mutableListOf<PendingSwapMarker>()
    val clearCalls = mutableListOf<String>()
    var recordShouldThrow = false
    var clearShouldThrow = false

    /** Runs inside [record]; a cancel here lands at the start of the guarded swap. */
    var onRecord: (suspend () -> Unit)? = null

    override suspend fun record(marker: PendingSwapMarker) {
        callLog += "record"
        onRecord?.invoke()
        if (recordShouldThrow) throw IllegalStateException("simulated record() failure")
        recordCalls += marker
        markers.removeAll { it.documentUriKey == marker.documentUriKey }
        markers += marker
    }

    override suspend fun clear(documentUriKey: String) {
        callLog += "clear"
        if (clearShouldThrow) throw IllegalStateException("simulated clear() failure")
        clearCalls += documentUriKey
        markers.removeAll { it.documentUriKey == documentUriKey }
    }

    override suspend fun all(): List<PendingSwapMarker> = markers.toList()
}
