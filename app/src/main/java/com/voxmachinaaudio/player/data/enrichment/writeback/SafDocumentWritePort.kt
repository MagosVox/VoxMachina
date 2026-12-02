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

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.util.Log

/** One directory's children, narrowed to just what the recovery decision
 *  needs — the seam [decideRecoveryActions] operates over, independent of
 *  how the listing was obtained (real [DocumentsContract] cursor in
 *  production, an in-memory fixture in tests). Top-level (not nested in
 *  [SafDocumentWritePort]'s companion) so it is importable without a
 *  `.Companion.` qualifier. */
data class SafDirEntry(val displayName: String, val uri: Uri)

/** One recovery action [decideRecoveryActions] decided for a single temp —
 *  see that function's KDoc. Top-level for the same importability reason as
 *  [SafDirEntry]. */
sealed class SafRecoveryAction {
    data class Reap(val tempUri: Uri) : SafRecoveryAction()
    data class Promote(val tempUri: Uri, val finalName: String) : SafRecoveryAction()
}

/**
 * Pure recovery decision core — deliberately separated
 * from [SafDocumentWritePort.recoverOrphanedTemps]'s [DocumentsContract] I/O
 * so the reap-vs-promote LOGIC is unit-testable without a real or
 * Robolectric-simulated SAF provider (Robolectric does not simulate
 * third-party [android.provider.DocumentsProvider] children listing).
 *
 * For every [SafDirEntry] whose name carries [SafDocumentWritePort.TEMP_SUFFIX]:
 * if a sibling entry exists at the marker-stripped name, the original is
 * present → [SafRecoveryAction.Reap]; otherwise the original is absent and
 * the temp is the sole survivor → [SafRecoveryAction.Promote].
 */
fun decideRecoveryActions(entries: List<SafDirEntry>): List<SafRecoveryAction> {
    val byName = entries.associateBy { it.displayName }
    return entries
        .filter { it.displayName.endsWith(SafDocumentWritePort.TEMP_SUFFIX) }
        .map { temp ->
            val finalName = temp.displayName.removeSuffix(SafDocumentWritePort.TEMP_SUFFIX)
            if (byName.containsKey(finalName)) {
                SafRecoveryAction.Reap(temp.uri)
            } else {
                SafRecoveryAction.Promote(temp.uri, finalName)
            }
        }
}

/**
 * Pure lookup: does [entries] already contain an entry named exactly
 * [name]? Used by [SafDocumentWritePort.createAndCopy] to find and reap a STALE same-named leftover
 * temp (from a prior aborted attempt) BEFORE creating a fresh one — left in
 * place, [DocumentsContract.createDocument] would auto-disambiguate the
 * NEW temp's name (e.g. `Track.flac.vmstmp (1)`), which
 * [decideRecoveryActions]'s exact-suffix match could never see again,
 * producing a silent, permanent, unrecoverable orphan if that disambiguated
 * temp is ever the sole survivor of a mid-swap crash — exactly
 * failure this port exists to prevent. Top-level and pure for the same
 * unit-testability reason as [decideRecoveryActions].
 */
fun findEntryNamed(entries: List<SafDirEntry>, name: String): SafDirEntry? =
    entries.firstOrNull { it.displayName == name }

/**
 * Pure check: did the provider return the temp under the EXACT name we
 * asked for, or did it auto-disambiguate ([actualName] is `null` — could
 * not be verified — or differs from [intendedName])? A `true` result means [SafDocumentWritePort.createAndCopy]
 * MUST treat the just-created temp as an abort condition (reap it, fail the
 * motion honestly) rather than proceed with a temp
 * [decideRecoveryActions]'s exact-suffix match can never recover — a `null`
 * actual name (verification itself failed) fails closed identically to a
 * genuine mismatch, never treated as "probably fine." Sibling PREVENTION
 * guard: [createMimeFor] — this function DETECTS a
 * provider-coerced name post-hoc; [createMimeFor] PREVENTS the standard
 * AOSP provider from ever coercing one onto a marker-suffixed temp in the
 * first place, for the SAME marker-integrity invariant.
 */
fun isTempNameDisambiguated(intendedName: String, actualName: String?): Boolean =
    actualName != intendedName

/**
 * The create-MIME to hand
 * [DocumentsContract.createDocument] so the standard AOSP
 * `ExternalStorageProvider` does NOT coerce an audio/image extension onto a
 * marker-suffixed temp name. `createDocument` routes the name through
 * `FileUtils.splitFileName(mimeType, displayName)`, which forces the file
 * extension to match the passed MIME; for a temp named `<file>.vmstmp` with
 * the real content MIME that appends `.flac`/`.jpg` → the returned name no
 * longer matches, and [isTempNameDisambiguated] aborts the whole write. An
 * unregistered `.vmstmp` extension normalizes to `application/octet-stream`
 * inside `splitFileName`, so passing that MIME makes `mimeType ==
 * mimeTypeFromExt` — the keep-name branch fires and the exact
 * `<file>.vmstmp` name is preserved. This is the PREVENTION sibling to
 * [isTempNameDisambiguated]'s post-hoc DETECTION of the SAME
 * marker-integrity invariant. Final-name writes (no [SafDocumentWritePort.TEMP_SUFFIX])
 * keep their true content MIME, so a real `folder.jpg` FILL is still created
 * as a genuine JPEG. Idiom precedent: `application/octet-stream` to defeat
 * SAF extension-coercion is already used at `SanctumScreen.kt:585`.
 */
fun createMimeFor(displayName: String, contentMimeType: String): String =
    if (displayName.endsWith(SafDocumentWritePort.TEMP_SUFFIX)) "application/octet-stream" else contentMimeType

/**
 * Production [DocumentWritePort] — backed by [DocumentsContract].
 *
 * **Self-identifying marker naming.** The temp document's
 * `displayName` is the original's `displayName` plus [TEMP_SUFFIX] — e.g.
 * `Track.flac` → `Track.flac.vmstmp`. This is the ENTIRE recovery
 * contract's substrate: [recoverOrphanedTemps] (via [decideRecoveryActions],
 * its pure decision core) enumerates a parent directory's children, finds
 * names ending in [TEMP_SUFFIX], and decides reap-vs-promote purely by
 * whether a sibling named without the suffix exists — no separate durable
 * "which temp belongs to which original" ledger is kept or needed.
 *
 * **Assumption flagged.**
 * This still assumes `displayName` is a reasonable identity signal within
 * one parent directory — true for the overwhelming common case (a user's
 * music folder does not contain two documents sharing a display name), but
 * NOT enforced by SAF itself. [DocumentsContract.createDocument]
 * auto-disambiguates on a name collision on most providers (e.g.
 * `Track.flac.vmstmp (1)`), which would defeat the suffix-strip recovery
 * match for THAT temp specifically. [createAndCopy] closes both halves
 * of this: it reaps any pre-existing STALE same-named temp before creating
 * a fresh one (so a leftover from a prior aborted attempt can never force
 * disambiguation of the NEW temp), and separately verifies the provider's
 * actual returned display name against what was asked for, treating any
 * mismatch as an abort (reap + fail honestly) rather than proceeding with a
 * temp the recovery contract could never see again. See [findEntryNamed]
 * and [isTempNameDisambiguated] for the two pure decision primitives this
 * is built from.
 *
 * **Provider-dependent swap.** [swap] removes the original
 * document, then renames the temp into the original's vacated name — the
 * temp is the sole survivor for the (bounded, retried-once) window between
 * those two operations, exactly the window [DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery]
 * and [recoverOrphanedTemps] exist to close. The original's own bytes are
 * NEVER opened for write by this class — it is deleted wholesale or not at
 * all, never truncated.
 *
 * **The temp's bytes are fsync'd to stable storage BEFORE [swap] can ever
 * be reached.** ALL THREE write legs route through
 * this SAME [fsyncDocument] primitive, exposed on the port as
 * [DocumentWritePort.fsync]:
 * [createAndCopy]/[createAndWrite]'s OWN plain
 * [ContentResolver.openOutputStream] byte writes are fsync'd by THIS class
 * at the end of each method (the pre-tag-write byte-copy and
 * [SidecarArtWritePort]'s art bytes); the TAG-MUTATION leg's bytes
 * (written by taglib's `WriteTag`, `taglib_native_bridge.cpp`, in the
 * `:tagworker` process) are fsync'd by [TagWriteBackOrchestrator] calling
 * [DocumentWritePort.fsync] on the SAME temp URI, immediately after the tag
 * worker returns Success. `fsync` is **inode-scoped, not fd/stdio-buffer-
 * scoped** — by the time `WriteTag` returns, taglib's `fclose` has already
 * completed the underlying `write(2)`, so a fresh fd to the same document,
 * opened from the main process, correctly fsyncs those bytes. [swap] is only
 * ever reached after a successful, fsync'd write — a genuine fsync failure
 * on EITHER leg aborts the write itself, one step upstream, before [swap]
 * is ever dispatched.
 */
class SafDocumentWritePort(private val resolver: ContentResolver) : DocumentWritePort {

    companion object {
        const val TEMP_SUFFIX = ".vmstmp"
        private const val TAG = "SafDocumentWritePort"
    }

    /**
     * Two guards beyond the plain create-then-copy shape, both closing the same
     * silent-permanent-orphan risk (see [findEntryNamed] and
     * [isTempNameDisambiguated] KDoc for the full rationale):
     *  1. Reap a pre-existing STALE same-named temp (a prior aborted
     *     attempt's leftover) BEFORE creating a fresh one — safe, because
     *     the ORIGINAL is present at this point in the motion, so any
     *     same-named sibling is by definition dead, never the live original.
     *  2. Verify the provider's ACTUAL returned display name matches what
     *     was asked for; a disambiguated name is treated as an ABORT
     *     condition (reap the disambiguated temp, return `null`), never a
     *     proceed-anyway.
     */
    override suspend fun createAndCopy(
        parentDocumentUri: Uri,
        originalUri: Uri,
        originalDisplayName: String,
        mimeType: String,
    ): DocumentWritePort.TempDocument? {
        val tempName = originalDisplayName + TEMP_SUFFIX

        listChildren(parentDocumentUri)
            ?.let { findEntryNamed(it, tempName) }
            ?.let { staleTemp ->
                Log.w(TAG, "createAndCopy: reaping stale same-named leftover temp before creating a fresh one: ${staleTemp.uri}")
                reap(staleTemp.uri)
            }

        val tempUri = runCatching {
            DocumentsContract.createDocument(resolver, parentDocumentUri, createMimeFor(tempName, mimeType), tempName)
        }.getOrNull() ?: return null

        val actualName = queryDisplayName(tempUri)
        if (isTempNameDisambiguated(tempName, actualName)) {
            Log.e(
                TAG,
                "createAndCopy: provider disambiguated temp name (wanted \"$tempName\", got \"$actualName\") " +
                    "— aborting, reaping the disambiguated temp so it never becomes an unrecoverable orphan",
            )
            reap(tempUri)
            return null
        }

        val copied = runCatching {
            resolver.openInputStream(originalUri)?.use { input ->
                resolver.openOutputStream(tempUri)?.use { output ->
                    input.copyTo(output)
                    true
                }
            }
        }.getOrNull()

        if (copied != true) {
            Log.e(TAG, "createAndCopy: byte-copy failed, reaping temp $tempUri")
            reap(tempUri)
            return null
        }
        if (!fsyncDocument(tempUri)) {
            Log.e(TAG, "createAndCopy: post-copy fsync failed for $tempUri — reaping, refusing to hand back an unsynced temp")
            reap(tempUri)
            return null
        }
        return DocumentWritePort.TempDocument(tempUri, tempName)
    }

    /**
     * See [DocumentWritePort.createAndWrite] — the
     * create-and-write-FRESH-bytes primitive. Shares its
     * name-disambiguation-is-an-abort discipline with [createAndCopy]
     * (reuses the SAME pure [isTempNameDisambiguated] check — that helper's
     * name is a holdover from the temp-suffix use case, but the check itself
     * is generic: "did the provider honor the exact name I asked for?"),
     * but does NOT attempt [createAndCopy]'s stale-same-named-temp reap —
     * that guard exists because a temp shares its PARENT with a still-live
     * original; a caller of THIS method decides for itself whether
     * [displayName] is a final target (FILL, nothing to collide with) or a
     * temp name it already owns the uniqueness of (CONFLICT, the caller's
     * own [SidecarArtWritePort] never calls this twice for the same temp
     * name concurrently — the CALLER'S write-lock, not this port, owns that
     * invariant).
     */
    override suspend fun createAndWrite(
        parentDocumentUri: Uri,
        displayName: String,
        mimeType: String,
        bytes: ByteArray,
    ): Uri? {
        val docUri = runCatching {
            DocumentsContract.createDocument(resolver, parentDocumentUri, createMimeFor(displayName, mimeType), displayName)
        }.getOrNull() ?: return null

        val actualName = queryDisplayName(docUri)
        if (isTempNameDisambiguated(displayName, actualName)) {
            Log.e(
                TAG,
                "createAndWrite: provider disambiguated name (wanted \"$displayName\", got \"$actualName\") " +
                    "— aborting, reaping so it never becomes an unrecoverable orphan",
            )
            reap(docUri)
            return null
        }

        val written = runCatching {
            resolver.openOutputStream(docUri)?.use { output ->
                output.write(bytes)
                true
            }
        }.getOrNull()

        if (written != true) {
            Log.e(TAG, "createAndWrite: byte-write failed, reaping $docUri")
            reap(docUri)
            return null
        }
        if (!fsyncDocument(docUri)) {
            Log.e(TAG, "createAndWrite: post-write fsync failed for $docUri — reaping, refusing to hand back an unsynced document")
            reap(docUri)
            return null
        }
        return docUri
    }

    /**
     * Forces [uri]'s just-written bytes to stable storage. Reopens [uri] via a FRESH [ContentResolver.openFileDescriptor]
     * (the writer above has already closed its own handle via its own
     * `.use { }` block by the time this runs — this is a deliberate,
     * SEPARATE fd, never a reuse of an already-closed one) and calls
     * [Os.fsync] on its raw fd.
     *
     * **ALL THREE write legs share this one primitive.** [createAndCopy]/[createAndWrite]
     * call this privately at the end of each method, covering the byte-copy
     * and [SidecarArtWritePort]'s art (`folder.jpg`-family) bytes, neither
     * of which ever touch taglib. The TAG-MUTATION leg — written by
     * taglib's native `WriteTag` (`taglib_native_bridge.cpp`) in the
     * `:tagworker` process — is fsync'd by [TagWriteBackOrchestrator]
     * calling this SAME method via the public [DocumentWritePort.fsync]
     * override, immediately after the tag worker returns Success. This is
     * correct because `fsync` is **inode-scoped, not fd/stdio-buffer-
     * scoped**: `WriteTag`'s `fclose` has already completed the `write(2)`
     * by the time it returns, so a fresh fd to the same document opened
     * here fsyncs exactly those bytes. A raw absolute-path `open()` is illegal under scoped
     * storage, so the tag leg reopens a SAF fd through THIS method.
     *
     * **Fail-closed, but not indiscriminately (mirrors the native leg's
     * own posture).** Some SAF/FUSE-backed providers throw
     * [ErrnoException] with [OsConstants.EINVAL] from `fsync()` on a
     * document they simply do not support syncing at all — that SPECIFIC
     * errno is logged and treated as "proceed" (the bytes are already
     * durable by the time the write call returned, on those providers;
     * this fsync is defense-in-depth, not the only strap, and refusing
     * every write on every such provider would be a worse regression than
     * the narrow power-loss window this closes). Any OTHER
     * [ErrnoException], or a failure even reopening the fresh fd, is a
     * genuine, actionable I/O problem — returns `false`, and the caller
     * reaps the temp/document and aborts rather than let an unsynced write
     * ever reach the destructive [swap].
     */
    private fun fsyncDocument(uri: Uri): Boolean {
        val pfd = runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()
        if (pfd == null) {
            Log.e(TAG, "fsyncDocument: could not reopen $uri for fsync — cannot verify durability, failing closed")
            return false
        }
        return pfd.use {
            try {
                Os.fsync(it.fileDescriptor)
                true
            } catch (e: ErrnoException) {
                if (e.errno == OsConstants.EINVAL) {
                    Log.w(TAG, "fsyncDocument: provider does not support fsync on $uri (EINVAL) — proceeding, not a genuine I/O failure")
                    true
                } else {
                    Log.e(TAG, "fsyncDocument: fsync failed for $uri (errno=${e.errno}) — genuine I/O failure, aborting", e)
                    false
                }
            }
        }
    }

    /** Queries [uri]'s OWN current display name directly (a single-document
     *  query, not a children listing) — the ground truth [createAndCopy]
     *  checks its just-created temp against, since
     *  [DocumentsContract.createDocument]'s own return value is only the
     *  URI, not a confirmation the requested name was actually honored. */
    private fun queryDisplayName(uri: Uri): String? {
        val cursor = runCatching {
            resolver.query(uri, arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME), null, null, null)
        }.getOrNull() ?: return null
        return cursor.use { c ->
            if (!c.moveToFirst()) return@use null
            val idx = c.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
            if (idx < 0) null else c.getString(idx)
        }
    }

    override fun openForRead(uri: Uri): ParcelFileDescriptor? =
        runCatching { resolver.openFileDescriptor(uri, "r") }.getOrNull()

    override fun openForWrite(uri: Uri): ParcelFileDescriptor? =
        runCatching { resolver.openFileDescriptor(uri, "rw") }.getOrNull()

    override fun reap(tempUri: Uri): Boolean =
        runCatching { DocumentsContract.deleteDocument(resolver, tempUri) }.getOrDefault(false)

    /** [DocumentWritePort.fsync] — thin delegate to the private [fsyncDocument]
     *  body already used by [createAndCopy]/[createAndWrite]'s own post-write
     *  fsync legs; the tag-mutation leg reuses this SAME primitive, called from
     *  [TagWriteBackOrchestrator] after the tag worker returns Success. */
    override fun fsync(uri: Uri): Boolean = fsyncDocument(uri)

    override fun swap(originalUri: Uri, tempUri: Uri, finalDisplayName: String): DocumentWritePort.SwapOutcome {
        val originalDeleted = runCatching {
            DocumentsContract.deleteDocument(resolver, originalUri)
        }.getOrDefault(false)
        if (!originalDeleted) return DocumentWritePort.SwapOutcome.OriginalUntouched

        // From here on the temp is the sole survivor until the rename below
        // succeeds. One in-process retry absorbs a transient provider
        // hiccup; a persistent failure needs the startup recovery pass
        // regardless, so a bounded retry — not an unbounded one —
        // is the right shape here.
        repeat(2) {
            val renamed = runCatching {
                DocumentsContract.renameDocument(resolver, tempUri, finalDisplayName)
            }.getOrNull()
            if (renamed != null) return DocumentWritePort.SwapOutcome.Promoted(renamed)
        }
        Log.e(TAG, "swap: original deleted but temp rename failed twice — orphaned, needs recoverOrphanedTemps ($tempUri)")
        return DocumentWritePort.SwapOutcome.OrphanedNeedsRecovery(tempUri)
    }

    override suspend fun recoverOrphanedTemps(parentDocumentUris: List<Uri>): DocumentWritePort.RecoveryReport {
        val promoted = mutableListOf<Uri>()
        val reaped = mutableListOf<Uri>()

        for (parentUri in parentDocumentUris) {
            val entries = listChildren(parentUri) ?: continue
            for (action in decideRecoveryActions(entries)) {
                when (action) {
                    is SafRecoveryAction.Reap -> {
                        if (reap(action.tempUri)) reaped += action.tempUri
                    }
                    is SafRecoveryAction.Promote -> {
                        val renamed = runCatching {
                            DocumentsContract.renameDocument(resolver, action.tempUri, action.finalName)
                        }.getOrNull()
                        if (renamed != null) {
                            promoted += renamed
                        } else {
                            Log.e(TAG, "recoverOrphanedTemps: promote-rename failed for ${action.tempUri} — left for next pass")
                        }
                    }
                }
            }
        }
        return DocumentWritePort.RecoveryReport(promoted, reaped)
    }

    /**
     * See [DocumentWritePort.documentNamed] — a bounded reuse of the same
     * [listChildren] + [findEntryNamed] primitives [recoverOrphanedTemps] and
     * [createAndCopy] already use, never a new SAF scanner.
     *
     * **Tri-state mapping.** [listChildren]
     * already distinguishes "listing failed" (returns `null` — an exception
     * building the children URI or querying it) from "listing succeeded"
     * (returns a `List`, possibly empty) — this method's ONLY job is to map
     * that existing distinction onto [DocumentWritePort.DocumentLookupResult]:
     * `null` → [DocumentWritePort.DocumentLookupResult.Undetermined], a
     * successful listing with no match → [DocumentWritePort.DocumentLookupResult.Absent],
     * a successful listing WITH a match → [DocumentWritePort.DocumentLookupResult.Present].
     */
    override suspend fun documentNamed(parentDocumentUri: Uri, displayName: String): DocumentWritePort.DocumentLookupResult {
        val entries = listChildren(parentDocumentUri)
            ?: return DocumentWritePort.DocumentLookupResult.Undetermined
        val match = findEntryNamed(entries, displayName)
        return if (match != null) {
            DocumentWritePort.DocumentLookupResult.Present(match.uri)
        } else {
            DocumentWritePort.DocumentLookupResult.Absent
        }
    }

    /** Lists [parentUri]'s direct children as [SafDirEntry]s, or `null` if the
     *  listing itself failed (permission revoked, provider gone, a cursor
     *  missing its requested columns — etc; the caller skips that parent for
     *  this pass rather than treating it as "zero temps found"). Narrow,
     *  single-directory, single-level — deliberately NOT
     *  [com.voxmachinaaudio.player.data.SafFilesystemScanner]'s own
     *  recursive tree walker (class KDoc: "do not invent a parallel scanner" —
     *  this is a bounded lookup, not a scan).
     *
     *  **A malformed cursor (requested columns absent) returns `null`, not
     *  `emptyList()`.** That is closer to
     *  "the listing failed" than "confirmed empty" — mapping it to `null`
     *  keeps [documentNamed]'s tri-state fail-safe (a marker is only ever
     *  cleared on a genuine [DocumentWritePort.DocumentLookupResult.Absent],
     *  never on an ambiguous provider result). */
    private fun listChildren(parentUri: Uri): List<SafDirEntry>? = SafChildLister.list(resolver, parentUri)
}
