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

package com.voxmachinaaudio.player.data.saf

import java.net.URLDecoder
import java.nio.charset.StandardCharsets

/**
 * Pure-string SAF tree-URI parsing utilities — JVM-testable without Android framework
 * dependencies.
 *
 * **Why this exists.** Extracting the rootDocId
 * via `DocumentsContract.getTreeDocumentId(Uri.parse(uri))` wrapped in `runCatching` is untestable on the JVM.
 * In JVM unit tests both calls are unmocked Android framework statics that throw
 * `RuntimeException("Method ... not mocked")`; the `runCatching` swallows the
 * exception, silently returning null for every test case. UUID-resolution tests
 * could not exercise the production path. This helper does the same
 * extraction via pure string operations so the production code and its tests
 * verify identical logic.
 *
 * **Why not `DocumentsContract.getTreeDocumentId`.** That framework method does
 * the same path-segment + URL-decode shape this helper implements. Avoiding the
 * framework call costs nothing on Android (the URI shape is contract-stable per
 * `ACTION_OPEN_DOCUMENT_TREE`) and buys complete JVM-test parity.
 */
object SafTreeUriParsing {

    /**
     * Locate the `/tree/<doc-id>` path component of a SAF tree URI, strip any
     * trailing sub-tree suffix (`/document/...`), and URL-decode the remainder.
     *
     * Shared prefix logic for [extractVolumeSegment] and [extractTreeDocId] — both
     * need the fully-decoded rootDocId string; they differ only in what they do
     * with it once decoded (leading-segment-before-colon vs. the whole string).
     *
     * Returns null when:
     * - The URI lacks the canonical `/tree/<doc-id>` path component.
     * - The encoded docId segment is empty.
     * - URL-decode fails.
     */
    private fun decodedTreeDocId(treeUri: String): String? {
        val treePath = "/tree/"
        val treeIdx = treeUri.indexOf(treePath)
        if (treeIdx < 0) return null
        val afterTree = treeUri.substring(treeIdx + treePath.length)
        // Strip any sub-tree portion ("/tree/ROOT_DOC_ID/document/...") if present.
        val encodedDocId = afterTree.substringBefore('/')
        if (encodedDocId.isEmpty()) return null
        return try {
            URLDecoder.decode(encodedDocId, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Extract the leading "<segment>:" portion of the rootDocId from a SAF tree URI.
     *
     * For externalstorage authorities the segment is either "primary" (primary
     * emulated storage; StorageVolume.uuid is null by Android contract) or a volume
     * UUID like "1234-5678" (SD card, AOSP-routed USB). For opaque vendor
     * authorities (Samsung MyFiles, Sony Files, etc.) the segment is a non-UUID
     * string (e.g. "root") that will never match any StorageVolume.uuid.
     *
     * Returns null when:
     * - The URI lacks the canonical `/tree/<doc-id>` path component.
     * - The URL-decoded docId carries no `:` separator (no parseable segment).
     * - URL-decode fails.
     *
     * Examples:
     * - `content://com.android.externalstorage.documents/tree/primary%3A` → `"primary"`
     * - `content://com.android.externalstorage.documents/tree/1234-5678%3A` → `"1234-5678"`
     * - `content://com.android.externalstorage.documents/tree/1234-5678%3AMusic` → `"1234-5678"`
     * - `content://com.sec.android.app.myfiles.FileProvider/tree/root%3A` → `"root"`
     * - Malformed URI → null
     */
    fun extractVolumeSegment(treeUri: String): String? {
        val decoded = decodedTreeDocId(treeUri) ?: return null
        val colonIdx = decoded.indexOf(':')
        return if (colonIdx > 0) decoded.substring(0, colonIdx) else null
    }

    /**
     * Extract the FULL decoded rootDocId from a SAF tree URI — `"<segment>:<path>"`
     * for a sub-tree grant, or `"<segment>:"` (trailing colon, empty path) for a
     * root-document grant.
     *
     * Unlike [extractVolumeSegment] (which discards everything from the colon
     * onward), this returns the complete docId string — the shape
     * [android.provider.DocumentsContract.buildDocumentUriUsingTree] requires as its
     * `documentId` argument. Passing the bare volume segment
     * (`"XXXX-XXXX"`) where the provider expects the full docId
     * (`"XXXX-XXXX:Music"`) produces a colon-less docId the provider rejects.
     *
     * Returns null on the same failure gates as [extractVolumeSegment]: no `/tree/`
     * component, URL-decode failure, or no `:` separator in the decoded docId (a
     * colon-less decoded string cannot be a valid tree rootDocId regardless of
     * segment shape).
     *
     * Examples:
     * - `content://com.android.externalstorage.documents/tree/1234-5678%3A` → `"1234-5678:"`
     * - `content://com.android.externalstorage.documents/tree/1234-5678%3AMusic` → `"1234-5678:Music"`
     * - `content://com.sec.android.app.myfiles.FileProvider/tree/root%3A` → `"root:"`
     * - Malformed URI → null
     */
    fun extractTreeDocId(treeUri: String): String? {
        val decoded = decodedTreeDocId(treeUri) ?: return null
        // Same colonIdx > 0 gate as extractVolumeSegment (non-empty segment before
        // the colon required) — but here the WHOLE decoded string is returned,
        // trailing colon and all, rather than just the leading segment.
        return if (decoded.indexOf(':') > 0) decoded else null
    }

    /**
     * Dual of [extractVolumeSegment]: build the canonical tree-URI for a mounted
     * volume's UUID under
     * [com.voxmachinaaudio.player.data.scan.CanonicalLocationSynthesizer.EXTERNAL_STORAGE_AUTHORITY].
     *
     * Produces the shape that the SAF `ACTION_OPEN_DOCUMENT_TREE` flow returns for
     * a root-document grant on an externalstorage volume:
     * `content://com.android.externalstorage.documents/tree/<uuid>%3A`.
     *
     * Single source of truth for URI-shape synthesis in the sync-time re-resolve path.
     *
     * Round-trip invariant: `extractVolumeSegment(buildExternalStorageTreeUri(uuid)) == uuid`
     * for any non-blank `uuid` that does not itself contain `:` or `/`.
     */
    fun buildExternalStorageTreeUri(uuid: String): String =
        "content://com.android.externalstorage.documents/tree/${uuid}%3A"

    private const val DOCUMENT_PATH = "/document/"

    /**
     * Extract a document's OWN docId from a SAF document URI (the
     * `/document/<docId>` path component) — sibling of [extractTreeDocId], which
     * extracts the TREE's rootDocId from the `/tree/<docId>` component instead.
     * A single child-document URI carries both segments:
     * `content://authority/tree/<rootDocId>/document/<docId>`.
     *
     * Returns null when: the URI lacks a `/document/` path
     * component, the encoded docId segment is empty, or URL-decode fails — the
     * same failure gates [decodedTreeDocId] applies to the `/tree/` segment,
     * deliberately mirrored so both extractors degrade identically on a
     * malformed URI.
     */
    fun extractDocumentId(documentUri: String): String? {
        val docIdx = documentUri.indexOf(DOCUMENT_PATH)
        if (docIdx < 0) return null
        val afterDoc = documentUri.substring(docIdx + DOCUMENT_PATH.length)
        val encodedDocId = afterDoc.substringBefore('/')
        if (encodedDocId.isEmpty()) return null
        return try {
            URLDecoder.decode(encodedDocId, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            null
        }
    }

    /**
     * Single-sourced "is this URI already a SAF document URI (SAF-origin), or must a
     * caller derive one from coordinates (MediaStore-origin)?" predicate.
     * Both origin-discrimination call sites on the
     * write-back path key on this SAME question and MUST NOT re-derive it independently:
     * [com.voxmachinaaudio.player.data.enrichment.writeback.SongDaoParentDocumentUriResolver.resolve]
     * (parent leg — via [parentDocumentUriStringOf], which itself gates on
     * [extractDocumentId]) and
     * [com.voxmachinaaudio.player.ui.viewmodel.EnrichmentReviewViewModel.performAccept]
     * (child leg — calls this directly). Equivalent to `extractDocumentId(uri) != null`;
     * exposed as a named predicate so both legs read the same intent and can't drift if
     * one is edited without the other.
     */
    fun isDocumentShaped(uri: String): Boolean = extractDocumentId(uri) != null

    /**
     * Derive a document's PARENT docId by stripping the last path segment from
     * its own decoded docId — pure string manipulation, no
     * [android.provider.DocumentsContract] call. SAF has no generic
     * child-docId -> parent-docId API; this is the string-shape substitute,
     * extending the [SafTreeUriParsing] idiom (avoid framework calls, keep the
     * logic JVM-testable) to the write-back path's parent-resolution need
     * (`SafDocumentWritePort.createAndCopy`'s `parentDocumentUri` argument).
     *
     * DocId shape: `"<segment>:<path>"` — e.g.
     * `"primary:Music/Artist/Album/Track.flac"`. [segment] is the volume/root
     * identifier (see [extractVolumeSegment]); [path] is a `/`-delimited
     * hierarchical path — true of externalstorage and any other provider whose
     * docIds are literal paths, not opaque tokens (see
     * [com.voxmachinaaudio.player.data.saf.SafConstants.HIERARCHICAL_DOCID_AUTHORITIES]).
     * Stripping the last `/`-segment from [path] yields the parent directory's
     * own path; recombining with [segment] yields the parent's docId.
     *
     * Examples:
     * - `"primary:Music/Artist/Album/Track.flac"` -> `"primary:Music/Artist/Album"`
     * - `"primary:Music/Track.flac"` (one level deep) -> `"primary:Music"`
     * - `"primary:Track.flac"` (file at the volume root) -> `"primary:"`
     *   (the tree root itself — trailing colon, empty path, matching
     *   [extractTreeDocId]'s own root-grant shape)
     * - `"root:"` (already a bare root/tree docId, no path at all) -> null (no
     *   parent to derive — the caller is already AT the tree root)
     * - a docId with no `:` separator at all -> null (malformed / an
     *   opaque-authority docId this function was never meant to parse — fail
     *   closed, no guess)
     *
     * Returns null on any of the above malformed/no-parent shapes. Callers
     * (e.g. the write-back parent-URI resolver) MUST treat null as "cannot
     * determine a parent," never substitute a guess.
     */
    fun parentDocumentIdOf(docId: String): String? {
        val colonIdx = docId.indexOf(':')
        if (colonIdx < 0) return null
        val segment = docId.substring(0, colonIdx)
        val path = docId.substring(colonIdx + 1)
        if (path.isEmpty()) return null // already at the tree root — no parent
        val slashIdx = path.lastIndexOf('/')
        val parentPath = if (slashIdx < 0) "" else path.substring(0, slashIdx)
        return "$segment:$parentPath"
    }

    /**
     * Derive the PARENT document's tree-document URI STRING from a child
     * document's own tree-document URI string.
     *
     * Preserves the URI's `/tree/<rootDocId>/` prefix VERBATIM (untouched,
     * still percent-encoded exactly as the child URI carried it) and rebuilds
     * only the trailing `/document/<docId>` segment with [parentDocumentIdOf]'s
     * result, freshly percent-encoded via [percentEncodeDocId] — deliberately
     * NOT `java.net.URLEncoder` ([java.net.URLEncoder.encode] is
     * `application/x-www-form-urlencoded`: it emits `+` for a space, which a
     * SAF provider's docId parser would reject; [percentEncodeDocId] emits
     * `%20`, matching the percent-encoding shape [android.net.Uri]-produced
     * URIs already use elsewhere in this file, e.g. `primary%3AMusic`).
     *
     * Returns null when: [childDocumentUri] has no `/document/` component
     * ([extractDocumentId] failure) or [parentDocumentIdOf] cannot derive a
     * parent (malformed docId, or the child is already at the tree root) —
     * fails closed, never guesses a parent.
     *
     * Deliberately returns a `String`, not an [android.net.Uri] — same
     * discipline as [buildExternalStorageTreeUri]: keeps this object
     * dependency-free of the Android framework so it stays fully JVM-testable.
     * Callers wrap the result in `Uri.parse(...)` at the production call site
     * (e.g. [com.voxmachinaaudio.player.data.enrichment.writeback.SongDaoParentDocumentUriResolver]).
     */
    fun parentDocumentUriStringOf(childDocumentUri: String): String? {
        val docIdx = childDocumentUri.indexOf(DOCUMENT_PATH)
        if (docIdx < 0) return null
        val prefix = childDocumentUri.substring(0, docIdx + DOCUMENT_PATH.length)
        val docId = extractDocumentId(childDocumentUri) ?: return null
        val parentDocId = parentDocumentIdOf(docId) ?: return null
        return prefix + percentEncodeDocId(parentDocId)
    }

    /**
     * Minimal RFC 3986-flavored percent-encoder: every byte outside the
     * unreserved set `[A-Za-z0-9\-_.~]` is emitted as `%XX` (uppercase hex,
     * UTF-8 byte-wise) — including space as `%20`. Pure String/byte
     * manipulation, no `java.net` or `android.net` dependency, so
     * [parentDocumentUriStringOf] stays JVM-testable without a mocked
     * framework jar.
     */
    private fun percentEncodeDocId(raw: String): String {
        val bytes = raw.toByteArray(StandardCharsets.UTF_8)
        val sb = StringBuilder(bytes.size * 3)
        for (b in bytes) {
            val c = b.toInt() and 0xFF
            val isUnreserved = (c in 'A'.code..'Z'.code) || (c in 'a'.code..'z'.code) ||
                (c in '0'.code..'9'.code) || c == '-'.code || c == '_'.code ||
                c == '.'.code || c == '~'.code
            if (isUnreserved) {
                sb.append(c.toChar())
            } else {
                sb.append('%')
                sb.append(String.format("%02X", c))
            }
        }
        return sb.toString()
    }
}
