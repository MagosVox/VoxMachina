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

package com.voxmachinaaudio.player.audio

/**
 * A DAC's refusal of the interface select (SET_INTERFACE) at transport open, parsed from the text the
 * native open leaves behind.
 *
 * The native string is `setinterface_failed_errno=N_attempts=M[_timeout=1]` (`usb_iso_transport.cpp`,
 * `g_last_error = "setinterface_failed_errno=..."`); it reaches Kotlin inside
 * `Native transport open failed: <string>`. N is the errno of the last attempt, M the number of attempts
 * made. This one parser serves the open re-walk
 * (`SecondAsking`) and both error-humanizer tables, so the three can never disagree on what a refusal is.
 *
 * A trailing `_timeout=1` ([timeoutSeen]) means some attempt of the walk ended in ETIMEDOUT, whatever the last
 * errno was; such a refusal is never re-walked.
 *
 * Errno numbers are the Linux values, hard-coded: Android is Linux, and `OsConstants` read 0 in JVM tests.
 * The sets match the native `ClassifySetInterfaceErrno` (`set_interface_retry.h`): transient, timeout
 * (ETIMEDOUT), and fatal = everything else, of which [Kind.DEVICE_GONE]
 * (ENODEV, ENOENT, ESHUTDOWN) is the subset that means the device left.
 */
data class SetInterfaceRefusal(val errno: Int, val attempts: Int, val timeoutSeen: Boolean = false) {

    /** How the refusal's errno is to be treated. */
    enum class Kind { DEVICE_GONE, TRANSIENT, TIMEOUT, OTHER }

    /** The class of [errno]. */
    val kind: Kind
        get() = when (errno) {
            ENODEV, ENOENT, ESHUTDOWN -> Kind.DEVICE_GONE
            EPROTO, EINTR, EPIPE, EIO, EBUSY, ENOSPC, ENOMEM -> Kind.TRANSIENT
            ETIMEDOUT -> Kind.TIMEOUT
            else -> Kind.OTHER
        }

    companion object {
        /** The native string's prefix; the errno digits follow it. */
        const val NATIVE_PREFIX = "setinterface_failed_errno="

        private const val ATTEMPTS_INFIX = "_attempts="
        private const val TIMEOUT_SUFFIX = "_timeout=1"

        private const val ENOENT = 2
        private const val EINTR = 4
        private const val EIO = 5
        private const val ENOMEM = 12
        private const val EBUSY = 16
        private const val ENODEV = 19
        private const val ENOSPC = 28
        private const val EPIPE = 32
        private const val EPROTO = 71
        private const val ESHUTDOWN = 108
        private const val ETIMEDOUT = 110

        private val PATTERN = Regex(
            Regex.escape(NATIVE_PREFIX) + "(\\d+)" + Regex.escape(ATTEMPTS_INFIX) + "(\\d+)(" + Regex.escape(TIMEOUT_SUFFIX) + "(?!\\d))?",
        )

        /**
         * Finds `setinterface_failed_errno=N_attempts=M` anywhere in [message]; null if [message] is null,
         * the marker is absent, or its numbers are malformed.
         */
        fun parse(message: String?): SetInterfaceRefusal? {
            val match = PATTERN.find(message ?: return null) ?: return null
            val errno = match.groupValues[1].toIntOrNull() ?: return null
            val attempts = match.groupValues[2].toIntOrNull() ?: return null
            return SetInterfaceRefusal(errno, attempts, match.groupValues[3].isNotEmpty())
        }
    }
}
