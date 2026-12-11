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

package com.voxmachinaaudio.player.lint

import com.android.tools.lint.client.api.UElementHandler
import com.android.tools.lint.detector.api.Category
import com.android.tools.lint.detector.api.Detector
import com.android.tools.lint.detector.api.Implementation
import com.android.tools.lint.detector.api.Issue
import com.android.tools.lint.detector.api.JavaContext
import com.android.tools.lint.detector.api.Scope
import com.android.tools.lint.detector.api.Severity
import com.android.tools.lint.detector.api.SourceCodeScanner
import org.jetbrains.uast.UCallExpression
import org.jetbrains.uast.UClass
import org.jetbrains.uast.UElement
import org.jetbrains.uast.UImportStatement
import org.jetbrains.uast.ULiteralExpression
import org.jetbrains.uast.UTypeReferenceExpression

/**
 * Lint Detector implementing Ward VI — Of the Sealed Threshold (Charter PE1).
 *
 * **AudioFlinger Output Confinement:** [android.media.AudioTrack] may only be imported or
 * instantiated inside the two permitted packages enumerated in [PERMITTED_PACKAGES]:
 *
 * 1. `service/scheduler/` — the Bound Malediction Daemon (engine-side AudioFlinger output).
 * 2. `heretical/session/` — the three sanctioned heretical-pipeline sinks
 *    ([HereticalAudioTrackSink] and [HereticalDsdAudioTrackSink] for the Resigned/HERETICAL
 *    path; [HereticalAAudioSink] for the Penitent/PENITENT path), each enumerated by
 *    `charter.PE1` and `Doctrine/audioflinger_surface_allowlist.md`.
 *
 * All other source files in the `:app` module are forbidden from referencing `AudioTrack`.
 * The narrowing-by-enumeration discipline holds: any future package addition requires an
 * explicit charter PE1 amendment + update to [PERMITTED_PACKAGES] + update to
 * `Doctrine/audioflinger_surface_allowlist.md`.
 *
 * Forbidden patterns (all detected via UAST — NOT text grep):
 *
 * 1. `import android.media.AudioTrack` outside both permitted packages.
 * 2. FQN `android.media.AudioTrack(...)` instantiation without an explicit import
 *    (Class.forName paths aside).
 * 3. Kotlin `typealias` to `android.media.AudioTrack`.
 * 4. `Class.forName("android.media.AudioTrack")` string-literal reflection.
 * 5. `import androidx.media3.exoplayer.audio.*` anywhere (ExoPlayer audio output
 *    is forbidden — it internally constructs AudioTrack and is not on the classpath today;
 *    this rule asserts it can never be added without charter amendment).
 * 6. Calls to methods annotated `@VisibleForTesting(otherwise = VisibleForTesting.NONE)`
 *    from production source sets (`src/main/`). The daemon's [BoundMaledictionDaemon.bindForTesting]
 *    bypass must only be called from `src/test/` or `src/androidTest/`.
 */
@Suppress("UnstableApiUsage")
class AudioFlingerOutputConfinementDetector : Detector(), SourceCodeScanner {

    companion object {

        private const val AUDIO_TRACK_FQN = "android.media.AudioTrack"
        private const val MEDIA3_AUDIO_PREFIX = "androidx.media3.exoplayer.audio"

        /**
         * Packages permitted to import or instantiate [android.media.AudioTrack].
         *
         * Narrowing-by-enumeration: this set is exhaustive. Any addition requires Charter PE1
         * amendment + update to `Doctrine/audioflinger_surface_allowlist.md`.
         *
         * - `service/scheduler/` — Bound Malediction Daemon (engine-side).
         * - `heretical/session/` — the three sanctioned heretical-pipeline sinks
         *   ([HereticalAudioTrackSink], [HereticalDsdAudioTrackSink], [HereticalAAudioSink]),
         *   enumerated by `charter.PE1`.
         */
        private val PERMITTED_PACKAGES: Set<String> = setOf(
            "com.voxmachinaaudio.player.service.scheduler",
            "com.voxmachinaaudio.player.heretical.session",
        )

        /** The sole Ward VI issue. Ship-blocking (ERROR severity). */
        val ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON: Issue = Issue.create(
            id = "AudioFlingerOutputConfinement",
            briefDescription = "AudioTrack usage outside the permitted AudioFlinger output packages",
            explanation = """
                Charter PE1 (Ward VI — Of the Sealed Threshold) forbids any component of
                the engine, render pipeline, queue layer, DSP layer, or session layer from
                importing or instantiating `android.media.AudioTrack` outside the two permitted
                packages: `service/scheduler/` (Bound Malediction Daemon) and `heretical/session/`
                (sanctioned heretical-pipeline sinks — HereticalAudioTrackSink, HereticalDsdAudioTrackSink
                and HereticalAAudioSink).
                All other source files are forbidden.

                Forbidden patterns: `import android.media.AudioTrack`, FQN instantiation,
                Kotlin typealias, `Class.forName("android.media.AudioTrack")` reflection,
                `androidx.media3.exoplayer.audio.*` imports, and calling
                `@VisibleForTesting(NONE)` members from production source sets.

                Adding a new permitted package requires: (1) maintainer ruling, (2) Charter PE1
                amendment, (3) update of `Doctrine/audioflinger_surface_allowlist.md`,
                (4) update of PERMITTED_PACKAGES in AudioFlingerOutputConfinementDetector.
            """.trimIndent(),
            category = Category.CORRECTNESS,
            priority = 10,
            severity = Severity.ERROR,
            implementation = Implementation(
                AudioFlingerOutputConfinementDetector::class.java,
                Scope.JAVA_FILE_SCOPE,
            ),
        )

        /**
         * Returns true if the source file resides in one of the AudioFlinger-permitted packages.
         * Checked via the file path's package fragment — same approach used by Android Lint's
         * own package-based rules.
         */
        private fun isInPermittedPackage(context: JavaContext): Boolean {
            val pkg = context.uastFile?.packageName ?: return false
            return PERMITTED_PACKAGES.any { permitted ->
                pkg == permitted || pkg.startsWith("$permitted.")
            }
        }

        /**
         * Returns true if the source file is in a test source set.
         * Test code is permitted to call `@VisibleForTesting(NONE)` members.
         */
        private fun isTestSourceSet(context: JavaContext): Boolean {
            val filePath = context.file.path.replace('\\', '/')
            return "/src/test/" in filePath || "/src/androidTest/" in filePath
        }
    }

    override fun getApplicableUastTypes(): List<Class<out UElement>> = listOf(
        UImportStatement::class.java,
        UCallExpression::class.java,
        UClass::class.java,
        ULiteralExpression::class.java,
    )

    override fun createUastHandler(context: JavaContext): UElementHandler =
        object : UElementHandler() {

            override fun visitImportStatement(node: UImportStatement) {
                val importRef = node.importReference?.asSourceString() ?: return

                if (importRef == AUDIO_TRACK_FQN || importRef.startsWith("$AUDIO_TRACK_FQN.")) {
                    if (!isInPermittedPackage(context)) {
                        context.report(
                            ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON,
                            node,
                            context.getLocation(node),
                            "Charter PE1: `android.media.AudioTrack` may only be imported from " +
                                "the `service/scheduler/` daemon package or the `heretical/session/` " +
                                "sanctioned sinks package. This file is outside both permitted packages.",
                        )
                    }
                }

                // ExoPlayer audio output import — forbidden everywhere
                if (importRef.startsWith(MEDIA3_AUDIO_PREFIX)) {
                    context.report(
                        ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON,
                        node,
                        context.getLocation(node),
                        "Charter PE1: `androidx.media3.exoplayer.audio.*` is forbidden. ExoPlayer audio " +
                            "output internally constructs AudioTrack and is not on the classpath. " +
                            "Adding it requires a charter amendment.",
                    )
                }
            }

            override fun visitCallExpression(node: UCallExpression) {
                val receiver = node.receiverType?.canonicalText ?: ""

                if (receiver == AUDIO_TRACK_FQN || receiver.startsWith("$AUDIO_TRACK_FQN.")) {
                    if (!isInPermittedPackage(context)) {
                        context.report(
                            ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON,
                            node,
                            context.getLocation(node),
                            "Charter PE1: FQN `android.media.AudioTrack` instantiation outside the " +
                                "permitted packages (`service/scheduler/`, `heretical/session/`).",
                        )
                    }
                }

                // @VisibleForTesting(NONE) calls from production source sets
                if (!isTestSourceSet(context)) {
                    val resolvedMethod = node.resolve() ?: return
                    val visibleAnnotation = resolvedMethod.getAnnotation(
                        "androidx.annotation.VisibleForTesting"
                    ) ?: return
                    // VisibleForTesting.NONE = 0x0; check via text representation of the
                    // enum constant or its integer literal.
                    val otherwiseAttr = visibleAnnotation.findAttributeValue("otherwise")
                    val otherwiseText = otherwiseAttr?.text ?: return
                    if ("NONE" in otherwiseText || otherwiseText.trim() == "0") {
                        context.report(
                            ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON,
                            node,
                            context.getLocation(node),
                            "Charter PE1: calling `@VisibleForTesting(NONE)` method " +
                                "`${resolvedMethod.name}` from production source set is forbidden. " +
                                "This bypass is only permitted from `src/test/` or `src/androidTest/`.",
                        )
                    }
                }
            }

            override fun visitClass(node: UClass) {
                // Kotlin typealias is represented in UAST as a class with a supertype
                // equal to the aliased type. The class name does not matter; the supertype does.
                node.superTypes.forEach { superTypeRef ->
                    val fqn = superTypeRef.canonicalText
                    if (fqn == AUDIO_TRACK_FQN || fqn.startsWith("$AUDIO_TRACK_FQN.")) {
                        if (!isInPermittedPackage(context)) {
                            context.report(
                                ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON,
                                node,
                                context.getLocation(node as UElement),
                                "Charter PE1: typealias to `android.media.AudioTrack` outside the " +
                                    "permitted packages (`service/scheduler/`, `heretical/session/`).",
                            )
                        }
                    }
                }
            }

            // Class.forName string literal — scan all string literals.
            // This handles the case where type resolution fails (allowCompilationErrors)
            // so the visitCallExpression receiver check cannot resolve "java.lang.Class".
            // A string literal equal to the AudioTrack FQN inside any call named "forName"
            // is unconditionally forbidden everywhere (including inside permitted packages).

            override fun visitLiteralExpression(node: ULiteralExpression) {
                val value = node.value as? String ?: return
                if (value != AUDIO_TRACK_FQN) return

                // Walk up the parent chain to find an enclosing call named "forName".
                // The literal may not be the direct child of the UCallExpression in the UAST
                // tree — there may be intermediate expression wrappers.
                var parent = node.uastParent
                var depth = 0
                while (parent != null && depth < 4) {
                    if (parent is UCallExpression && parent.methodName == "forName") {
                        context.report(
                            ISSUE_AUDIO_TRACK_OUTSIDE_DAEMON,
                            node,
                            context.getLocation(node),
                            "Charter PE1: `Class.forName(\"android.media.AudioTrack\")` reflection is forbidden.",
                        )
                        return
                    }
                    parent = parent.uastParent
                    depth++
                }
            }
        }
}
