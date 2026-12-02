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

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * JVM unit tests for [SafTreeUriParsing.extractVolumeSegment].
 *
 * TA1 (what tested): Calls [SafTreeUriParsing.extractVolumeSegment] with a variety of
 *   SAF tree-URI shapes — standard externalstorage primary, UUID-segment with no sub-path,
 *   UUID-segment with a sub-path component (Music folder), Samsung MyFiles vendor authority,
 *   a URI containing a document sub-path after the rootDocId, a URI missing the /tree/
 *   component entirely, an empty string, a URL-encoded special character in the segment,
 *   and a docId with no colon separator. Asserts the returned segment string or null for
 *   each case.
 *
 * TA2 (user-observable): Grants from primary internal storage, SD card / AOSP USB drives,
 *   and Samsung MyFiles are correctly classified by their rootDocId segment. UUID-segment
 *   grants can proceed to StorageVolume lookup and have their UUID stored at grant time,
 *   enabling mount-rotation auto-recovery across power cycles. Malformed or vendor-opaque
 *   URIs safely yield null without crashing, anchoring the row by treeUri instead.
 *
 * TA3 (semantics): Preserves the contract of [SafTreeUriParsing.extractVolumeSegment] as
 *   the JVM-testable replacement for `DocumentsContract.getTreeDocumentId(Uri.parse(uri))`
 *   established in the Rite of the Ephemeral Census Gate 3 second-fixup. The helper must
 *   return null for any URI that yields null via the framework path (malformed, missing
 *   /tree/, no colon), and must return the leading segment string for all well-formed tree
 *   URIs. I-G3-3: vendor-authority opaque rootDocId → non-UUID segment returned, which
 *   never matches any StorageVolume.uuid.
 *
 * Rite of the Ephemeral Census — Gate 3 second-fixup (2026-06-06).
 */
class SafTreeUriParsingTest {

    // =========================================================================
    // Standard externalstorage — primary segment
    // =========================================================================

    /**
     * TA1 (what tested): URI with primary%3A rootDocId → segment "primary".
     * TA2 (user-observable): Internal storage grants resolve to null UUID (primary never
     *   matches a StorageVolume.uuid); the user's internal-storage library scans normally.
     * TA3 (semantics): "primary" is a non-UUID segment per Android contract; I-G3-3 applies
     *   downstream — no StorageVolume match expected.
     */
    @Test
    fun `primary externalstorage URI returns primary segment`() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3A"
        assertEquals("primary", SafTreeUriParsing.extractVolumeSegment(uri))
    }

    // =========================================================================
    // UUID-segment externalstorage — no sub-path
    // =========================================================================

    /**
     * TA1 (what tested): URI with 1234-5678%3A rootDocId (SD card or AOSP USB) and no
     *   sub-directory component → segment "1234-5678".
     * TA2 (user-observable): SD card and AOSP-USB grants yield their UUID segment so the
     *   UUID can be matched against mounted StorageVolumes and stored at grant time.
     * TA3 (semantics): UUID-shaped segment (hyphenated hex) is the primary use case for
     *   mount-rotation auto-recovery (Rite of the Ephemeral Census G3).
     */
    @Test
    fun `UUID-segment externalstorage URI returns UUID segment`() {
        val uri = "content://com.android.externalstorage.documents/tree/1234-5678%3A"
        assertEquals("1234-5678", SafTreeUriParsing.extractVolumeSegment(uri))
    }

    // =========================================================================
    // UUID-segment externalstorage — with sub-path (Music folder)
    // =========================================================================

    /**
     * TA1 (what tested): URI with 1234-5678%3AMusic rootDocId (user picked a sub-folder
     *   instead of the root). The segment before the colon is "1234-5678" regardless of
     *   the sub-path suffix.
     * TA2 (user-observable): Users who grant a sub-folder of an SD card still get their
     *   UUID resolved and stored — the drive's UUID is in the leading segment regardless
     *   of which folder was chosen in the picker.
     * TA3 (semantics): Segment extraction must strip everything after the first colon per
     *   the rootDocId contract; the sub-path is irrelevant to volume identification.
     */
    @Test
    fun `UUID-segment URI with sub-path returns UUID segment only`() {
        val uri = "content://com.android.externalstorage.documents/tree/1234-5678%3AMusic"
        assertEquals("1234-5678", SafTreeUriParsing.extractVolumeSegment(uri))
    }

    // =========================================================================
    // Samsung MyFiles vendor authority — opaque "root" segment
    // =========================================================================

    /**
     * TA1 (what tested): Samsung MyFiles vendor URI with root%3A rootDocId → segment "root".
     * TA2 (user-observable): Samsung MyFiles USB grants are accepted without crashing —
     *   the opaque "root" segment never matches any StorageVolume.uuid so volumeUuid lands
     *   null, and the row anchors by treeUri. Manual re-grant required after hub power cycle.
     * TA3 (semantics): I-G3-3 — opaque vendor-authority segment returned correctly;
     *   StorageVolume matching is the caller's concern, not the parser's.
     */
    @Test
    fun `Samsung MyFiles vendor URI returns opaque root segment`() {
        val uri = "content://com.sec.android.app.myfiles.FileProvider/tree/root%3A"
        assertEquals("root", SafTreeUriParsing.extractVolumeSegment(uri))
    }

    // =========================================================================
    // Sub-document URI — /tree/ROOT/document/CHILD shape
    // =========================================================================

    /**
     * TA1 (what tested): A document URI with both a /tree/ and a /document/ component
     *   (e.g. "…/tree/1234-5678%3A/document/1234-5678%3AMusic%2Ftrack.flac"). The
     *   helper must extract the segment from the rootDocId portion (before the first
     *   slash after /tree/), not from the document component.
     * TA2 (user-observable): SAF document URIs for specific files are handled correctly —
     *   if this parsing were to bleed into the document portion the UUID would be wrong
     *   or null, breaking mount-rotation recovery.
     * TA3 (semantics): The encodedDocId is the fragment between /tree/ and the next slash;
     *   document sub-paths are irrelevant to rootDocId segment extraction.
     */
    @Test
    fun `sub-document URI extracts segment from tree rootDocId not document path`() {
        val uri = "content://com.android.externalstorage.documents/tree/1234-5678%3A/document/1234-5678%3AMusic%2Ftrack.flac"
        assertEquals("1234-5678", SafTreeUriParsing.extractVolumeSegment(uri))
    }

    // =========================================================================
    // Malformed URI — no /tree/ component
    // =========================================================================

    /**
     * TA1 (what tested): A URI without a /tree/ path component → null.
     * TA2 (user-observable): Malformed or non-SAF URIs that somehow reach the grant path
     *   yield null UUID and store the row without crashing; the user's grant is persisted
     *   safely even if volume resolution is impossible.
     * TA3 (semantics): I-G3-3 — failure to parse → null; null is first-class, not an error.
     *   Mirrors the previous runCatching null contract for the malformed-URI case.
     */
    @Test
    fun `URI without tree path component returns null`() {
        val uri = "content://com.android.externalstorage.documents/primary%3A"
        assertNull(SafTreeUriParsing.extractVolumeSegment(uri))
    }

    // =========================================================================
    // Empty URI
    // =========================================================================

    /**
     * TA1 (what tested): Empty string → null.
     * TA2 (user-observable): Defensive edge case — an empty URI (programming error in
     *   caller) does not crash; returns null so the caller lands volumeUuid = null.
     * TA3 (semantics): No /tree/ component in an empty string; null returned per contract.
     */
    @Test
    fun `empty URI returns null`() {
        assertNull(SafTreeUriParsing.extractVolumeSegment(""))
    }

    // =========================================================================
    // URL-encoded special characters in segment (defensive)
    // =========================================================================

    /**
     * TA1 (what tested): A synthetic URI where the segment contains URL-encoded characters
     *   beyond %3A — specifically a segment like "AB%2FCD%3A" (containing a slash before
     *   the colon). After URL-decode this becomes "AB/CD:" whose colonIdx > 0, so the
     *   segment "AB/CD" is returned. Exercises the URL-decode path without triggering the
     *   IllegalArgumentException branch.
     * TA2 (user-observable): Unusual vendor authority URIs with special characters in the
     *   segment are handled without crashing; a best-effort segment is returned.
     * TA3 (semantics): [URLDecoder.decode] is applied before colon-splitting; special
     *   characters in the segment do not cause an exception on the happy path.
     */
    @Test
    fun `URL-encoded characters in segment are decoded before splitting`() {
        // segment = "AB/CD" after decode; colon at index 5 → "AB/CD" returned
        val uri = "content://vendor.authority/tree/AB%2FCD%3A"
        assertEquals("AB/CD", SafTreeUriParsing.extractVolumeSegment(uri))
    }

    // =========================================================================
    // DocId with no colon separator → null
    // =========================================================================

    /**
     * TA1 (what tested): A URI whose rootDocId decodes to a string with no colon (e.g.
     *   a bare volume label with no ":path" portion) → null.
     * TA2 (user-observable): Vendor authorities that emit rootDocIds without a colon
     *   separator yield null UUID; the grant is still persisted safely by treeUri.
     * TA3 (semantics): colonIdx <= 0 → null per contract; no colon means no parseable
     *   leading segment.
     */
    @Test
    fun `docId without colon separator returns null`() {
        // "nocolon" decodes without a colon → colonIdx = -1 → null
        val uri = "content://vendor.authority/tree/nocolon"
        assertNull(SafTreeUriParsing.extractVolumeSegment(uri))
    }

    // =========================================================================
    // buildExternalStorageTreeUri — dual of extractVolumeSegment
    // =========================================================================

    /**
     * TA1 (what tested): Round-trip — `extractVolumeSegment(buildExternalStorageTreeUri(u))`
     *   returns `u` for a representative volume UUID.
     * TA2 (user-observable): The reconcile path that synthesises a candidate tree-URI for
     *   a mounted volume and then re-parses it (LSM.reconcileVolumeUuids) cannot drift —
     *   the build and parse are duals of each other.
     * TA3 (semantics): Single source of truth for the externalstorage tree-URI shape; any
     *   future shape change must update both functions together or this test breaks.
     */
    @Test
    fun `buildExternalStorageTreeUri is a round-trip dual of extractVolumeSegment`() {
        val uuid = "1234-5678"
        val built = SafTreeUriParsing.buildExternalStorageTreeUri(uuid)
        assertEquals("content://com.android.externalstorage.documents/tree/1234-5678%3A", built)
        assertEquals(uuid, SafTreeUriParsing.extractVolumeSegment(built))
    }

    @Test
    fun `buildExternalStorageTreeUri round-trip holds for primary segment`() {
        val built = SafTreeUriParsing.buildExternalStorageTreeUri("primary")
        assertEquals("primary", SafTreeUriParsing.extractVolumeSegment(built))
    }

    // =========================================================================
    // extractTreeDocId — Rite of the Kept Covenant, Gate 1 (2026-07-20)
    // =========================================================================

    /**
     * TA1 (what tested): Calls [SafTreeUriParsing.extractTreeDocId] with a root-document
     *   grant URI (no sub-path) → returns the FULL decoded docId including the trailing
     *   colon, "1234-5678:" — unlike [SafTreeUriParsing.extractVolumeSegment], which
     *   would discard everything from the colon onward and return only "1234-5678".
     * TA2 (user-observable): The permission probe for a root-document grant receives a
     *   docId shape [android.provider.DocumentsContract.buildDocumentUriUsingTree]
     *   actually accepts as a descendant of the tree, rather than a colon-less segment
     *   the provider would reject.
     * TA3 (semantics): This is the D1 cure's core contract — the full docId, trailing
     *   colon included for root grants, is what the probe must receive.
     */
    @Test
    fun `extractTreeDocId returns full docId with trailing colon for root grant`() {
        val uri = "content://com.android.externalstorage.documents/tree/1234-5678%3A"
        assertEquals("1234-5678:", SafTreeUriParsing.extractTreeDocId(uri))
    }

    /**
     * TA1 (what tested): Calls [SafTreeUriParsing.extractTreeDocId] with a sub-tree grant
     *   URI (path suffix "Music") → returns the FULL decoded docId "1234-5678:Music",
     *   preserving the path portion that [SafTreeUriParsing.extractVolumeSegment] discards.
     * TA2 (user-observable): A listener who granted a sub-folder of an SD card or USB
     *   drive gets a probe call carrying the exact docId the OS actually granted — the
     *   D1 live defect this gate cures (the pre-rite probe passed only "1234-5678", a
     *   colon-less docId the provider rejects as not-a-descendant).
     * TA3 (semantics): Preserves the sub-path in the returned docId — the whole point of
     *   the function existing alongside [SafTreeUriParsing.extractVolumeSegment].
     */
    @Test
    fun `extractTreeDocId returns full docId with sub-path for sub-tree grant`() {
        val uri = "content://com.android.externalstorage.documents/tree/1234-5678%3AMusic"
        assertEquals("1234-5678:Music", SafTreeUriParsing.extractTreeDocId(uri))
    }

    /**
     * TA1 (what tested): Calls [SafTreeUriParsing.extractTreeDocId] with an opaque vendor
     *   authority root grant (Samsung MyFiles "root%3A" shape) → returns "root:" (full
     *   docId, trailing colon, no path).
     * TA2 (user-observable): Vendor-authority grants (opaque, non-UUID segment) still get
     *   a syntactically correct full docId if ever probed — though in production these
     *   rows carry null `volumeUuid` and never reach [reconcileVolumeUuids]'s probe call
     *   (Branch 1 skip).
     * TA3 (semantics): [extractTreeDocId] makes no UUID-shape assumption about the
     *   segment — it is purely a decode-and-gate operation, same discipline as
     *   [SafTreeUriParsing.extractVolumeSegment].
     */
    @Test
    fun `extractTreeDocId returns full docId for opaque vendor authority root grant`() {
        val uri = "content://com.sec.android.app.myfiles.FileProvider/tree/root%3A"
        assertEquals("root:", SafTreeUriParsing.extractTreeDocId(uri))
    }

    /**
     * TA1 (what tested): Calls [SafTreeUriParsing.extractTreeDocId] with a URI missing the
     *   `/tree/` path component entirely → null.
     * TA2 (user-observable): A malformed or corrupted persisted treeUri is detected as
     *   unparseable rather than crashing; [LibrarySyncManager.reconcileVolumeUuids] routes
     *   this to the malformed-URI-cohort probe-failure path (campaign PL-8).
     * TA3 (semantics): Mirrors [SafTreeUriParsing.extractVolumeSegment]'s failure gate —
     *   no `/tree/` component → null.
     */
    @Test
    fun `extractTreeDocId returns null for URI without tree path component`() {
        val uri = "content://com.android.externalstorage.documents/primary%3A"
        assertNull(SafTreeUriParsing.extractTreeDocId(uri))
    }

    /**
     * TA1 (what tested): Calls [SafTreeUriParsing.extractTreeDocId] with a decoded docId
     *   carrying no `:` separator at all → null.
     * TA2 (user-observable): A vendor authority that emits a colon-less rootDocId is
     *   treated as unparseable rather than silently probed with a garbage docId.
     * TA3 (semantics): Mirrors [SafTreeUriParsing.extractVolumeSegment]'s colonIdx > 0
     *   gate — [extractTreeDocId] requires the SAME gate (a colon must be present and
     *   not at index 0) even though it returns the whole string rather than a substring.
     */
    @Test
    fun `extractTreeDocId returns null when decoded docId has no colon separator`() {
        val uri = "content://vendor.authority/tree/nocolon"
        assertNull(SafTreeUriParsing.extractTreeDocId(uri))
    }

    /**
     * TA1 (what tested): Round-trip — for a root grant synthesised by
     *   [SafTreeUriParsing.buildExternalStorageTreeUri], [SafTreeUriParsing.extractTreeDocId]
     *   returns the UUID plus a trailing colon (the full docId shape), while
     *   [SafTreeUriParsing.extractVolumeSegment] on the SAME URI returns just the UUID —
     *   the two functions' contracts diverge exactly at the colon, by design.
     * TA2 (user-observable): The reconcile path's Branch-3 candidate-URI construction and
     *   the corrected permission-probe docId argument stay mutually consistent — both
     *   derive from the same underlying URI shape.
     * TA3 (semantics): Single source of truth for the externalstorage tree-URI shape;
     *   [extractTreeDocId] and [SafTreeUriParsing.extractVolumeSegment] share the private
     *   `decodedTreeDocId` prefix helper and cannot drift relative to each other.
     */
    @Test
    fun `extractTreeDocId and extractVolumeSegment agree up to the trailing colon`() {
        val built = SafTreeUriParsing.buildExternalStorageTreeUri("1234-5678")
        assertEquals("1234-5678", SafTreeUriParsing.extractVolumeSegment(built))
        assertEquals("1234-5678:", SafTreeUriParsing.extractTreeDocId(built))
    }

    // =========================================================================
    // extractDocumentId — Rite of the Attested Identity, Gate 5 Phase C
    // =========================================================================

    /**
     * TA1 (what tested): [SafTreeUriParsing.extractDocumentId] on a full child-document
     *   URI (tree + document components both present) → the DECODED `/document/` docId,
     *   not the `/tree/` rootDocId.
     * TA2 (user-observable): The write-back re-read seam resolves the SWAPPED document's
     *   own docId, not its grant root — needed to derive the parent directory correctly.
     * TA3 (semantics): Sibling of [SafTreeUriParsing.extractTreeDocId] over the `/document/`
     *   path component instead of `/tree/`.
     */
    @Test
    fun `extractDocumentId returns the document docId not the tree rootDocId`() {
        val uri = "content://com.android.externalstorage.documents/tree/1234-5678%3A/document/1234-5678%3AMusic%2FArtist%2FAlbum%2FTrack.flac"
        assertEquals("1234-5678:Music/Artist/Album/Track.flac", SafTreeUriParsing.extractDocumentId(uri))
    }

    /**
     * TA1 (what tested): URI missing the `/document/` path component → null.
     * TA2 (user-observable): A bare tree URI (no specific document) is recognized as
     *   unparseable for document-level derivation rather than silently returning garbage.
     * TA3 (semantics): Mirrors [SafTreeUriParsing.extractTreeDocId]'s no-component failure gate.
     */
    @Test
    fun `extractDocumentId returns null when URI has no document path component`() {
        val uri = "content://com.android.externalstorage.documents/tree/1234-5678%3A"
        assertNull(SafTreeUriParsing.extractDocumentId(uri))
    }

    /**
     * TA1 (what tested): Empty string → null.
     * TA2 (user-observable): Defensive edge case — no crash on an empty URI.
     * TA3 (semantics): No `/document/` component in an empty string.
     */
    @Test
    fun `extractDocumentId returns null for empty URI`() {
        assertNull(SafTreeUriParsing.extractDocumentId(""))
    }

    // =========================================================================
    // parentDocumentIdOf — Rite of the Attested Identity, Gate 5 Phase C
    // =========================================================================

    /**
     * TA1 (what tested): A nested-path docId → parent is the last path segment stripped.
     * TA2 (user-observable): The write-back path's temp-document creation resolves the
     *   correct parent directory for a deeply-nested album track.
     * TA3 (semantics): Core contract example from the campaign brief:
     *   `"root:path/to/parent/file"` -> `"root:path/to/parent"`.
     */
    @Test
    fun `parentDocumentIdOf strips the last path segment for a nested file`() {
        assertEquals(
            "primary:Music/Artist/Album",
            SafTreeUriParsing.parentDocumentIdOf("primary:Music/Artist/Album/Track.flac"),
        )
    }

    /**
     * TA1 (what tested): A one-level-deep docId → parent is the single remaining segment.
     * TA2 (user-observable): A track filed directly under a top-level folder (no deep
     *   nesting) still resolves its parent correctly.
     * TA3 (semantics): Same strip-last-segment rule; one segment is the trivial case.
     */
    @Test
    fun `parentDocumentIdOf strips the last path segment for a one-level-deep file`() {
        assertEquals("primary:Music", SafTreeUriParsing.parentDocumentIdOf("primary:Music/Track.flac"))
    }

    /**
     * TA1 (what tested): A file directly at the volume root (single path segment, no
     *   nested `/`) → parent is the bare `"<segment>:"` (trailing colon, empty path) —
     *   the tree-root shape [SafTreeUriParsing.extractTreeDocId] itself uses for a root
     *   grant.
     * TA2 (user-observable): A track dropped straight into the root of a granted volume
     *   (no album folder) still resolves a valid parent — the tree root itself.
     * TA3 (semantics): No `/` in the path portion → parentPath is empty, not null; the
     *   root IS a valid, resolvable parent, distinct from the "no parent at all" case.
     */
    @Test
    fun `parentDocumentIdOf yields the bare tree root for a file at the volume root`() {
        assertEquals("primary:", SafTreeUriParsing.parentDocumentIdOf("primary:Track.flac"))
    }

    /**
     * TA1 (what tested): A docId that IS already a bare tree root (`"root:"`, empty path)
     *   → null — there is no parent above the tree root to derive.
     * TA2 (user-observable): Calling the resolver on the tree root itself (should never
     *   happen for a real write-back target, but must not fabricate a garbage parent) is
     *   refused cleanly.
     * TA3 (semantics): Distinguishes "parent IS the root" (previous test, non-null) from
     *   "already AT the root, no parent exists" (this test, null) — the empty-path gate
     *   fires before the last-slash strip is even attempted.
     */
    @Test
    fun `parentDocumentIdOf returns null when the docId is already a bare tree root`() {
        assertNull(SafTreeUriParsing.parentDocumentIdOf("root:"))
    }

    /**
     * TA1 (what tested): A docId with no colon separator at all → null.
     * TA2 (user-observable): An opaque-authority docId this function was never meant to
     *   parse is refused rather than mis-parsed into a garbage parent.
     * TA3 (semantics): Mirrors [SafTreeUriParsing.extractVolumeSegment]'s colonIdx-gate —
     *   no colon means no `<segment>:<path>` shape to operate on.
     */
    @Test
    fun `parentDocumentIdOf returns null when docId has no colon separator`() {
        assertNull(SafTreeUriParsing.parentDocumentIdOf("nocolon"))
    }

    // =========================================================================
    // parentDocumentUriStringOf — Rite of the Attested Identity, Gate 5 Phase C
    // =========================================================================

    /**
     * TA1 (what tested): A real externalstorage nested-path child document URI →
     *   the parent tree-document URI string, tree prefix preserved verbatim, document
     *   segment rebuilt with the percent-encoded parent docId.
     * TA2 (user-observable): [SongDaoParentDocumentUriResolver] (the production caller)
     *   can hand [SafDocumentWritePort.createAndCopy] a real parent tree-document URI for
     *   a nested album track without an extra SAF round-trip.
     * TA3 (semantics): The full end-to-end shape this function exists for — mirrors the
     *   `primary%3AMusic` percent-encoding convention already established elsewhere in
     *   this file.
     */
    @Test
    fun `parentDocumentUriStringOf derives the parent tree-document URI for a nested file`() {
        val child = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FArtist%2FAlbum%2FTrack.flac"
        val expectedParent = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AMusic%2FArtist%2FAlbum"
        assertEquals(expectedParent, SafTreeUriParsing.parentDocumentUriStringOf(child))
    }

    /**
     * TA1 (what tested): A child document URI whose filename contains a space → the
     *   rebuilt parent segment percent-encodes the space as `%20`, never `+`.
     * TA2 (user-observable): Real music libraries routinely have spaces in folder names
     *   ("Various Artists"); a `+`-encoded parent docId would be rejected by most SAF
     *   providers' `createDocument` call, silently breaking every tag write under such a
     *   folder.
     * TA3 (semantics): This is exactly why [SafTreeUriParsing.percentEncodeDocId]
     *   (private) is used instead of `java.net.URLEncoder` — the whole reason this test
     *   exists, per the function's own KDoc.
     */
    @Test
    fun `parentDocumentUriStringOf percent-encodes a space as percent-20 not plus`() {
        val child = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3AVarious%20Artists%2FTrack.flac"
        // The stored docId path segment "Various Artists" is itself already
        // percent-decoded to "Various Artists" by extractDocumentId, then the
        // derived parent docId "primary:Various Artists" is re-encoded whole —
        // its OWN literal '%' (none here) or space becomes %20, never '+'.
        // Re-derive the true expectation directly from the documented contract
        // rather than hand-computing nested percent-escapes: assert the space
        // survives as %20 and no '+' appears anywhere in the result.
        val actual = SafTreeUriParsing.parentDocumentUriStringOf(child)
        assertNotNull(actual)
        assertTrue("must not contain '+' (URLEncoder artifact)", actual!!.none { it == '+' })
        assertTrue("space must be encoded as %20", actual.contains("%20"))
    }

    /**
     * TA1 (what tested): A child document URI at the volume root (single path segment,
     *   no album nesting) → the parent is the bare tree root's document URI (trailing
     *   `%3A`, matching [SafTreeUriParsing.extractTreeDocId]'s own root shape).
     * TA2 (user-observable): A track dropped straight into a granted volume's root still
     *   resolves a usable parent for a tag write's temp-file creation.
     * TA3 (semantics): Exercises [SafTreeUriParsing.parentDocumentIdOf]'s
     *   root-parent-is-valid branch end-to-end through the URI-string layer.
     */
    @Test
    fun `parentDocumentUriStringOf resolves the bare tree root for a volume-root file`() {
        val child = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3ATrack.flac"
        val expectedParent = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3A"
        assertEquals(expectedParent, SafTreeUriParsing.parentDocumentUriStringOf(child))
    }

    /**
     * TA1 (what tested): A URI with no `/document/` path component → null.
     * TA2 (user-observable): A bare tree URI (not a specific document) is refused, never
     *   fabricated into a bogus parent.
     * TA3 (semantics): [SafTreeUriParsing.extractDocumentId]'s own failure gate propagates.
     */
    @Test
    fun `parentDocumentUriStringOf returns null when URI has no document component`() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3A"
        assertNull(SafTreeUriParsing.parentDocumentUriStringOf(uri))
    }

    /**
     * TA1 (what tested): A child document URI whose docId is already a bare tree root
     *   (no parent above it) → null, propagated from [SafTreeUriParsing.parentDocumentIdOf].
     * TA2 (user-observable): Calling the resolver on a document that is somehow the tree
     *   root itself (should never happen for a real audio file) fails closed rather than
     *   fabricating a parent.
     * TA3 (semantics): End-to-end propagation of the "already at root" null gate through
     *   the URI-string layer.
     */
    @Test
    fun `parentDocumentUriStringOf returns null when the child docId is already a bare tree root`() {
        val uri = "content://com.android.externalstorage.documents/tree/primary%3A/document/primary%3A"
        assertNull(SafTreeUriParsing.parentDocumentUriStringOf(uri))
    }

    /**
     * TA1 (what tested): A malformed shape — a document docId with no colon separator
     *   (opaque-authority-style token) → null.
     * TA2 (user-observable): Vendor authorities whose docIds are not `<segment>:<path>`
     *   shaped (opaque tokens) are refused cleanly rather than mis-parsed into a garbage
     *   parent that would corrupt a real write.
     * TA3 (semantics): [SafTreeUriParsing.parentDocumentIdOf]'s no-colon gate propagates
     *   end-to-end through the URI-string layer — "fail to null cleanly on an unexpected
     *   shape" per the campaign brief.
     */
    @Test
    fun `parentDocumentUriStringOf returns null for a malformed opaque docId shape`() {
        val uri = "content://vendor.authority/tree/opaque123/document/opaquetoken456"
        assertNull(SafTreeUriParsing.parentDocumentUriStringOf(uri))
    }
}
