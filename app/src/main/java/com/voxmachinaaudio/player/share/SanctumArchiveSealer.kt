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

package com.voxmachinaaudio.player.share

import com.voxmachinaaudio.player.BuildConfig
import java.nio.ByteBuffer
import java.security.SecureRandom
import javax.crypto.AEADBadTagException
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Archive sealer.
 *
 * AES-256-GCM with the embedded `SANCTUM_SHARE_KEY_V*` secret (it serves the
 * archives only; the Listener's Card is unsigned). The GCM tag IS the seal — one primitive handles both obfuscation (file is
 * opaque outside Vox) and authentication (tampering fails decryption with
 * [AEADBadTagException]). AAD = the full header bytes preceding ciphertext.
 *
 * Threat model — theatre-tier. Anyone with `apktool` extracts
 * the embedded key; the seal is forgery resistance, not confidentiality.
 *
 * Wire format:
 *   ┌──── header (AAD, 18 bytes) ────┐
 *   magic(4B "VANL") | version(1B) | kid(1B ASCII digit) | nonce(12B)
 *                                                          | ciphertext(N B) | gcm_tag(16B)
 *
 * `kid` rotation: the running APK keeps all historical key bytes so any
 * past archive remains decryptable. [resolveKeyHex] holds the kid→hex map.
 */
object SanctumArchiveSealer {

    private const val MAGIC_0: Byte = 'V'.code.toByte()
    private const val MAGIC_1: Byte = 'A'.code.toByte()
    private const val MAGIC_2: Byte = 'N'.code.toByte()
    private const val MAGIC_3: Byte = 'L'.code.toByte()
    private const val ARCHIVE_FORMAT_VERSION: Byte = 1
    private const val NONCE_LEN = 12
    private const val GCM_TAG_BITS = 128
    private const val HEADER_LEN = 4 + 1 + 1 + NONCE_LEN
    /** Default `kid` byte for fresh archives — the current sealing key. */
    const val DEFAULT_KID_BYTE: Byte = '1'.code.toByte()

    /** Thrown for any structural failure (bad magic, unknown kid, GCM tag mismatch). */
    class ArchiveSealException(message: String, cause: Throwable? = null) :
        IllegalStateException(message, cause)

    /**
     * Encrypt [plaintext] under the kid identified by [kidByte] (default v1).
     * Returns the full file bytes: header || ciphertext || gcm_tag.
     */
    fun seal(plaintext: ByteArray, kidByte: Byte = DEFAULT_KID_BYTE): ByteArray {
        val keyHex = resolveKeyHex(kidByte)
            ?: throw ArchiveSealException("no key registered for kid byte 0x${"%02x".format(kidByte)}")
        val nonce = ByteArray(NONCE_LEN).also { SecureRandom().nextBytes(it) }
        val header = packHeader(kidByte, nonce)

        val keyBytes = hexDecode(keyHex)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(header)
            val ctAndTag = cipher.doFinal(plaintext)
            return ByteBuffer.allocate(header.size + ctAndTag.size)
                .put(header).put(ctAndTag).array()
        } finally {
            // Heap-byte zeroing is HYGIENE ONLY, not security-load-bearing.
            // `SecretKeySpec` copies the key bytes into its own private array
            // we cannot reach; the cipher object retains that copy until GC.
            // The design explicitly accepts apktool static-key extraction at
            // the theatre tier — the key is recoverable from any installed APK.
            // The fill(0) here narrows the local-heap window only: do NOT
            // premise downstream code on key-material confidentiality.
            keyBytes.fill(0)
        }
    }

    /**
     * Decrypt [archive] bytes. Returns plaintext, or throws [ArchiveSealException]
     * on bad magic / unknown kid / tampered ciphertext (GCM tag mismatch).
     */
    fun open(archive: ByteArray): ByteArray {
        if (archive.size < HEADER_LEN + 16) {
            throw ArchiveSealException("archive too short (${archive.size} bytes)")
        }
        if (archive[0] != MAGIC_0 || archive[1] != MAGIC_1 || archive[2] != MAGIC_2 || archive[3] != MAGIC_3) {
            throw ArchiveSealException("bad magic — not a Vox archive")
        }
        val formatVersion = archive[4]
        if (formatVersion != ARCHIVE_FORMAT_VERSION) {
            throw ArchiveSealException("unsupported archive format version $formatVersion")
        }
        val kidByte = archive[5]
        val keyHex = resolveKeyHex(kidByte)
            ?: throw ArchiveSealException("archive sealed under unknown kid byte 0x${"%02x".format(kidByte)}")
        val nonce = archive.copyOfRange(6, 6 + NONCE_LEN)
        val header = archive.copyOfRange(0, HEADER_LEN)
        val ctAndTag = archive.copyOfRange(HEADER_LEN, archive.size)

        val keyBytes = hexDecode(keyHex)
        try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(keyBytes, "AES"), GCMParameterSpec(GCM_TAG_BITS, nonce))
            cipher.updateAAD(header)
            return cipher.doFinal(ctAndTag)
        } catch (e: AEADBadTagException) {
            throw ArchiveSealException("seal mismatch — archive tampered or sealed under foreign key", e)
        } finally {
            // Heap-byte zeroing is HYGIENE ONLY, not security-load-bearing.
            // `SecretKeySpec` copies the key bytes into its own private array
            // we cannot reach; the cipher object retains that copy until GC.
            // The design explicitly accepts apktool static-key extraction at
            // the theatre tier — the key is recoverable from any installed APK.
            // The fill(0) here narrows the local-heap window only: do NOT
            // premise downstream code on key-material confidentiality.
            keyBytes.fill(0)
        }
    }

    private fun packHeader(kidByte: Byte, nonce: ByteArray): ByteArray {
        require(nonce.size == NONCE_LEN)
        val buf = ByteArray(HEADER_LEN)
        buf[0] = MAGIC_0; buf[1] = MAGIC_1; buf[2] = MAGIC_2; buf[3] = MAGIC_3
        buf[4] = ARCHIVE_FORMAT_VERSION
        buf[5] = kidByte
        System.arraycopy(nonce, 0, buf, 6, NONCE_LEN)
        return buf
    }

    /**
     * Map a one-byte ASCII digit kid (`'1'` → "v1", `'2'` → "v2", …) to the
     * 64-hex-char secret pulled from BuildConfig. Returns null if unknown.
     *
     * Every historical kid must remain mapped in the running APK or
     * archives sealed under that kid become permanently unreadable. Adding v2:
     * extend this `when` to map `'2'.code.toByte()` to `BuildConfig.SANCTUM_SHARE_KEY_V2`.
     */
    private fun resolveKeyHex(kidByte: Byte): String? = when (kidByte) {
        '1'.code.toByte() -> BuildConfig.SANCTUM_SHARE_KEY_V1.takeIf { it.length == 64 }
        else -> null
    }

    private fun hexDecode(hex: String): ByteArray {
        require(hex.length % 2 == 0)
        val out = ByteArray(hex.length / 2)
        var i = 0
        while (i < hex.length) {
            out[i / 2] = ((hexNibble(hex[i]) shl 4) or hexNibble(hex[i + 1])).toByte()
            i += 2
        }
        return out
    }

    private fun hexNibble(c: Char): Int = when (c) {
        in '0'..'9' -> c - '0'
        in 'a'..'f' -> c - 'a' + 10
        in 'A'..'F' -> c - 'A' + 10
        else -> throw IllegalArgumentException("not hex: '$c'")
    }
}
