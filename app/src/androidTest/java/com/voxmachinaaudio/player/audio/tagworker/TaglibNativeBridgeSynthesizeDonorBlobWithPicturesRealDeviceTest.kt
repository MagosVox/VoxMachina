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

package com.voxmachinaaudio.player.audio.tagworker

import android.os.ParcelFileDescriptor
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.voxmachinaaudio.player.audio.flac.FlacMetadataBlockWalker
import com.voxmachinaaudio.player.data.enrichment.EnrichmentVerdictClassifier.EnrichmentField
import com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoder
import com.voxmachinaaudio.player.data.enrichment.revert.FieldRevertCodes
import java.io.File
import java.io.RandomAccessFile
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Rite of the Graven Verso, Gate B — the [P1, architect] pin carried out of
 * Gate A's own post-close disposition (`memory/proposed/
 * campaign_rite_of_the_graven_verso.md` §15): "JVM-crossing test of
 * `nativeSynthesizeDonorBlobWithPictures` (the JNI marshalling is untested by
 * native gtests — PASSTHROUGH-miss lesson)." Gate A's own native gtests prove
 * TagLib-write <-> TagLib-read (one implementation, self-consistent); this
 * instrumented test is the seam those gtests cannot reach — the REAL
 * marshalling: Kotlin `List<TaglibNativeBridge.ArtPicture>` -> FOUR parallel
 * JNI arrays (`jintArray` + three `jobjectArray`s of `jbyteArray`) ->
 * `std::vector<ArtEntry>` -> `voxtaglib::SynthesizeDonorBlob`'s N-picture
 * overload -> `MergeId3v2`-sibling XIPH picture-tail relay -> a REAL on-disk
 * FLAC file, read back by the INDEPENDENT Kotlin
 * [FlacMetadataBlockWalker] scan decoder (Gate A's own read-side widening) —
 * never TagLib reading its own write.
 *
 * Mirrors [com.voxmachinaaudio.player.data.enrichment.review.EnrichmentApplyEncoderIsrcComposerJniMarshallingRealDeviceTest]'s
 * own `copyAsset`/`captureCompleteTag`/`mergeTagBlobs`/`writeTag` idiom
 * verbatim, substituting that test's TEXT-field JNI crossing for THIS gate's
 * N-picture one. Reuses the SAME vendored `flac_clean.flac` fixture (no new
 * binary test asset — Antecessor reuse posture, that sibling test's own
 * class KDoc).
 *
 * **Front+back byte content, deliberately non-image.** TagLib's FLAC PICTURE
 * block stores whatever bytes it is handed as the picture DATA field — it
 * never decodes/validates image content on write, and neither does this
 * test's own independent readback (a raw byte-range comparison, not a bitmap
 * decode). Two short, DISTINCT, human-legible byte sequences are therefore
 * both a simpler fixture AND a stronger proof than two real-but-similar PNGs
 * — a front/back swap or truncation is immediately visible as a wrong
 * substring, not merely a wrong pixel.
 *
 * Revived for the Rite of the Trued Obverse, Gate 3 (acquisition) — parked
 * verbatim from `rite/graven-verso` (`b9eb39977`); no drift found at the
 * decoder/walker seam this test crosses (Gate 2's typed slot-B capture ships
 * `pictureFileOffsetBack`/`pictureBodySizeBack` on [FlacMetadataBlockWalker.FlacWalkResult]
 * exactly as this test expects).
 */
@RunWith(AndroidJUnit4::class)
class TaglibNativeBridgeSynthesizeDonorBlobWithPicturesRealDeviceTest {

    private companion object {
        const val FIXTURE = "flac_clean.flac"
    }

    private val frontBytes = "GRAVEN-VERSO-FRONT-COVER-PICTURE-BYTES-0123456789".toByteArray(Charsets.US_ASCII)
    private val backBytes = "GRAVEN-VERSO-BACK-COVER-PICTURE-BYTES-ABCDEFGHIJ".toByteArray(Charsets.US_ASCII)

    private fun copyAsset(name: String, destName: String): File {
        val instrumentationCtx = InstrumentationRegistry.getInstrumentation().context
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val out = File(target.cacheDir, destName)
        instrumentationCtx.assets.open(name).use { input ->
            out.outputStream().use { input.copyTo(it) }
        }
        return out
    }

    /** Reads [length] raw bytes at [offset] from [file]'s CURRENT on-disk
     *  content — the independent readback this suite's own class KDoc
     *  documents; never routes through TagLib. */
    private fun readRange(file: File, offset: Long, length: Int): ByteArray {
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            val buf = ByteArray(length)
            raf.readFully(buf)
            return buf
        }
    }

    @Test
    fun synthesizeDonorBlobWithPictures_writes_a_real_front_and_back_pair_readable_by_the_independent_kotlin_decoder() = runBlocking {
        val workingFile = copyAsset(FIXTURE, "graven_verso_pair_jni_${System.nanoTime()}.flac")
        try {
            // --- Premise: the clean fixture carries no embedded picture at all. ---
            val baselineWalk = FlacMetadataBlockWalker.walk(workingFile.inputStream())
            assertNotNull("this test's own premise: the fixture must parse as valid FLAC", baselineWalk)
            assertNull(
                "this test's own premise: the fixture must carry no pre-existing front picture",
                baselineWalk?.pictureFileOffset,
            )
            assertNull(
                "this test's own premise: the fixture must carry no pre-existing back picture",
                baselineWalk?.pictureFileOffsetBack,
            )

            // The pre-write capture is the "current" blob mergeTagBlobs splices
            // the donor's picture section INTO — the exact production shape
            // TagWriteBackOrchestrator's own field-merge step 2.5 uses.
            val originalFd = ParcelFileDescriptor.open(workingFile, ParcelFileDescriptor.MODE_READ_ONLY)
            val originalBlob = TaglibNativeBridge.captureCompleteTag(originalFd.detachFd())
            assertNotNull("in-process capture must succeed on the clean FLAC fixture", originalBlob)

            // --- The JNI crossing under test: EnrichmentApplyEncoder.Real.encodeWithPictures
            // -> TaglibNativeBridge.synthesizeDonorBlobWithPictures -> the native
            // nativeSynthesizeDonorBlobWithPictures JNI entry -- the SAME production
            // call EnrichmentReviewViewModel.performAccept dispatches for a GV-16
            // coherent pair. pictures[0] is the FRONT (type 3, native's own
            // front-first requirement), pictures[1] the BACK (type 4). ---
            val donorBlob = EnrichmentApplyEncoder.Real.encodeWithPictures(
                "audio/flac",
                mapOf(EnrichmentField.ART to "ignored-per-contract"),
                listOf(
                    TaglibNativeBridge.ArtPicture(
                        typeCode = TaglibNativeBridge.ART_TYPE_FRONT_COVER,
                        mimeType = "image/png",
                        description = "cover",
                        bytes = frontBytes,
                    ),
                    TaglibNativeBridge.ArtPicture(
                        typeCode = TaglibNativeBridge.ART_TYPE_BACK_COVER,
                        mimeType = "image/png",
                        description = "back cover",
                        bytes = backBytes,
                    ),
                ),
            )
            assertNotNull("Real.encodeWithPictures must produce a real N-picture donor blob", donorBlob)

            val mergedBlob = TaglibNativeBridge.mergeTagBlobs(
                currentBlob = originalBlob!!,
                backupBlob = donorBlob!!,
                fieldCodes = FieldRevertCodes.codesOf(setOf(EnrichmentField.ART)),
            )
            assertNotNull("mergeTagBlobs must accept the N-picture donor and splice its picture section in", mergedBlob)

            val writeFd = ParcelFileDescriptor.open(workingFile, ParcelFileDescriptor.MODE_READ_WRITE)
            assertTrue(
                "writeTag must land the merged blob (front+back pair) to the real on-disk file",
                TaglibNativeBridge.writeTag(writeFd.detachFd(), mergedBlob!!),
            )

            // --- Independent readback -- the INDEPENDENT Kotlin scan decoder
            // (FlacMetadataBlockWalker, Gate A's own widened read side), never
            // TagLib reading its own write. This is the seam Gate A's native
            // gtests (TagLib-write <-> TagLib-read) cannot prove. ---
            val walked = FlacMetadataBlockWalker.walk(workingFile.inputStream())
            assertNotNull("the written file must still parse as valid FLAC", walked)

            assertNotNull("the independent decoder must resolve a FRONT picture offset", walked?.pictureFileOffset)
            assertEquals(
                "the FRONT picture's byte length must match what was written",
                frontBytes.size,
                walked?.pictureBodySize,
            )
            val readFront = readRange(workingFile, walked!!.pictureFileOffset!!, walked.pictureBodySize!!)
            assertArrayEquals(
                "the FRONT picture bytes read back via the independent decoder must be BYTE-IDENTICAL to what was written -- not truncated, not swapped with the back",
                frontBytes,
                readFront,
            )

            assertNotNull("the independent decoder must resolve a BACK picture offset (GV-16 coherent pair)", walked.pictureFileOffsetBack)
            assertEquals(
                "the BACK picture's byte length must match what was written",
                backBytes.size,
                walked.pictureBodySizeBack,
            )
            val readBack = readRange(workingFile, walked.pictureFileOffsetBack!!, walked.pictureBodySizeBack!!)
            assertArrayEquals(
                "the BACK picture bytes read back via the independent decoder must be BYTE-IDENTICAL to what was written -- not truncated, not swapped with the front",
                backBytes,
                readBack,
            )
        } finally {
            workingFile.delete()
        }
    }
}
