# Vox Machina
# Copyright (C) 2026 MagosVox
#
# This file is part of Vox Machina. Vox Machina is free software: you can
# redistribute it and/or modify it under the terms of the GNU General
# Public License, version 3 only, as published by the Free Software
# Foundation, with the additional terms and the additional permission in
# ADDITIONAL-TERMS.md.
#
# Vox Machina is distributed WITHOUT ANY WARRANTY; without even the implied
# warranty of MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
# GNU General Public License for more details.
#
# SPDX-License-Identifier: GPL-3.0-only

cmake_minimum_required(VERSION 3.22.1)

project("voxmachina_secundus_transport")

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# --- libFLAC (decode-only, static) ---
set(FLAC_UPSTREAM ${CMAKE_CURRENT_SOURCE_DIR}/third_party/codecs/flac/upstream)

add_library(flac_decode STATIC
    ${FLAC_UPSTREAM}/src/libFLAC/bitmath.c
    ${FLAC_UPSTREAM}/src/libFLAC/bitreader.c
    ${FLAC_UPSTREAM}/src/libFLAC/cpu.c
    ${FLAC_UPSTREAM}/src/libFLAC/crc.c
    ${FLAC_UPSTREAM}/src/libFLAC/fixed.c
    ${FLAC_UPSTREAM}/src/libFLAC/float.c
    ${FLAC_UPSTREAM}/src/libFLAC/format.c
    ${FLAC_UPSTREAM}/src/libFLAC/lpc.c
    ${FLAC_UPSTREAM}/src/libFLAC/lpc_intrin_neon.c
    ${FLAC_UPSTREAM}/src/libFLAC/md5.c
    ${FLAC_UPSTREAM}/src/libFLAC/memory.c
    ${FLAC_UPSTREAM}/src/libFLAC/metadata_iterators.c
    ${FLAC_UPSTREAM}/src/libFLAC/metadata_object.c
    ${FLAC_UPSTREAM}/src/libFLAC/stream_decoder.c
    ${FLAC_UPSTREAM}/src/libFLAC/window.c
)

target_include_directories(flac_decode PUBLIC
    ${FLAC_UPSTREAM}/include
    ${FLAC_UPSTREAM}/src/libFLAC/include
)

target_compile_definitions(flac_decode PRIVATE
    FLAC__NO_DLL
    FLAC__HAS_OGG=0
    HAVE_LROUND=1
    HAVE_INTTYPES_H=1
    HAVE_STDINT_H=1
    HAVE_STDLIB_H=1
    HAVE_STRING_H=1
    PACKAGE_VERSION="1.4.3"
)

# --- WavPack DSD static library ---
# Clean-room from the WavPack 5 File Format Specification. No vendored source.
# Linked into voxmachina_wvdsd shared library below.
add_library(vox_wvdsd_core STATIC
    audio/wavpack/wv_block.cpp
    audio/wavpack/wv_bitstream.cpp
    audio/wavpack/dsd/wv_dsd_decoder.cpp
    audio/wavpack/dsd/wv_file_engine.cpp
)

target_include_directories(vox_wvdsd_core PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/audio/wavpack
    ${CMAKE_CURRENT_SOURCE_DIR}/audio/wavpack/dsd
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_options(vox_wvdsd_core PRIVATE
    -Wall -Wextra -Werror -O2
)

# --- libvox_dst — DST decoder primitives ---
# Clean-room from ISO/IEC 14496-3 Subpart 10. No vendored source.
# A STATIC library linked into the main .so (voxmachina_secundus_transport) and
# compiled again from source by the vox_dst_tests harness. Hidden visibility (no-export discipline):
# nothing from this lib escapes the main .so's dynamic
# symbol table (its JNI entry points live in the bridge, not here).
add_library(libvox_dst STATIC
    audio/dsd/dst/dst_bitstream.cpp
    audio/dsd/dst/dst_arith_decoder.cpp
    audio/dsd/dst/dst_ptable.cpp
    audio/dsd/dst/dst_frame_header.cpp
    audio/dsd/dst/dst_source_model.cpp
    audio/dsd/dst/dst_frame_decoder.cpp
)

target_include_directories(libvox_dst PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}/audio/dsd/dst
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_options(libvox_dst PRIVATE
    -Wall -Wextra -Werror -O2
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)

# --- vox_dsd_modulator -- PCM -> DSD delta-sigma modulator + oversampler ---
# The loop and the interpolation chain are float64 kernels whose arithmetic is spelled out and whose
# literals (the generated tables, tools/dsd_filter_design.py) are tuned to within an ulp or two at DSD64 and
# DSD128: the guard is that the literals reach the loop EXACTLY and the arithmetic is never re-associated
# or fused. ONE flag site, VOX_DSD_MODULATOR_COMPILE_OPTIONS, covers BOTH sources:
#   -ffp-contract=off  no fused multiply-add (the loop is chaotic under contraction)
#   -fno-fast-math     no reassociation, reciprocal or flush-to-zero licence
#   -fhonor-nans -fhonor-infinities
#                      the non-finite guard of the unit (NaN -> 0, counted) must survive the optimiser.
#                      CLANG ONLY: gcc rejects both spellings; there -fno-fast-math already keeps NaN and
#                      infinity honoured (the ISO-mode default), so the semantics are the same.
# The arithmetic contract also travels with the code: dsd_modulator.cpp / dsd_oversampler.cpp #error under
# __FAST_MATH__ and switch contraction off in source where the compiler has a spelling for it, so a build
# that loses these flags fails to compile (fast-math) or fails the golden digests (contraction) instead of
# silently fusing. The digests only witness a lost -ffp-contract=off on hardware that HAS fused multiply-add:
# the host test targets therefore compile with -mfma -mavx2 on x86_64 (VOX_DSD_MODULATOR_HOST_ISA_OPTIONS).
# The JNI translation unit (dsd_modulator_jni.cpp) stays in the transport .so source list: JNI entry points
# are found by dlsym, so a static-archive member that nothing references would be dropped at link time.
# The host test targets below compile these same two sources with the SAME flag variable (not this archive),
# because the bench needs -g and, on request, ASAN/UBSAN instrumentation of the unit itself; the flags that
# shape the arithmetic are shared, the object code differs by -g, sanitizer instrumentation and the host
# ISA options (VOX_DSD_MODULATOR_HOST_ISA_OPTIONS: -mfma -mavx2 on x86_64, described above).
set(VOX_DSD_MODULATOR_COMPILE_OPTIONS
    -Wall -Wextra -Werror -O2
    -ffp-contract=off -fno-fast-math
)
if(CMAKE_CXX_COMPILER_ID MATCHES "Clang")
    list(APPEND VOX_DSD_MODULATOR_COMPILE_OPTIONS -fhonor-nans -fhonor-infinities)
endif()

# The host test targets only: fused multiply-add must EXIST in the generated code for a lost
# -ffp-contract=off to change the golden digests (measured: contract=off keeps 10/10 digests on an FMA host,
# contract=fast changes 10/10; on a host without FMA both agree and the guard would be blind). Production
# (NDK) flags are unchanged: aarch64 fuses by default and -ffp-contract=off is what stops it there.
# NOTE: a host test binary built this way needs an x86_64 CPU with AVX2 and FMA (any since Haswell, 2013).
set(VOX_DSD_MODULATOR_HOST_ISA_OPTIONS "")
if(CMAKE_SYSTEM_PROCESSOR MATCHES "^(x86_64|AMD64|amd64)$")
    list(APPEND VOX_DSD_MODULATOR_HOST_ISA_OPTIONS -mfma -mavx2)
endif()

add_library(vox_dsd_modulator STATIC
    dsd_modulator.cpp
    dsd_oversampler.cpp
)

target_include_directories(vox_dsd_modulator PUBLIC
    ${CMAKE_CURRENT_SOURCE_DIR}
)

# -fvisibility=hidden matches the sibling static libraries (libvox_dst, the iso-transport libraries): nothing
# of this archive escapes the .so. The JNI entry points are NOT in this archive (dsd_modulator_jni.cpp stays
# in the .so source list), so their exported symbols are unaffected.
target_compile_options(vox_dsd_modulator PRIVATE
    ${VOX_DSD_MODULATOR_COMPILE_OPTIONS}
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)

# --- Chromaprint (AcoustID audio fingerprinting, LGPL 2.1) ---
# Vendored from https://github.com/acoustid/chromaprint v1.5.1 into
# third_party/fingerprint/chromaprint/upstream (MIT-licensed core + an
# embedded FFmpeg-derived resampler slice, avresample/resample2.c, which is
# LGPL 2.1 — see that tree's LICENSE.md; the whole library is treated as
# LGPL 2.1 for licensing/relink purposes, uniform with the
# taglib treatment). Vendored subset excludes upstream's bundled
# googletest (src/3rdparty/googletest) and its fpcalc CLI tool (src/cmd) —
# neither is compiled here; only the library sources chromaprint's own
# src/CMakeLists.txt lists for its "chromaprint_objs" target (minus the
# unused fft_lib_matcher/decompressor plumbing this bridge never calls) are
# built below.
#
# Built against the BUNDLED KissFFT backend (BSD-3-Clause,
# third_party/fingerprint/chromaprint/upstream/src/3rdparty/kissfft) so no
# new heavy FFT dependency is pulled in — this deliberately avoids
# FFmpeg's own FFT (fft_lib_avfft.cpp, unused/excluded) or FFTW3.
#
# Ships as its OWN dynamically-linked shared library (voxmachina_chromaprint,
# below), separate from the main transport target — mirrors the existing
# voxmachina_ffmpeg .so precedent and is what the per-library relink offer
# requires (each LGPL native lib standalone + a Licenses-tab notice).
set(CHROMAPRINT_UPSTREAM ${CMAKE_CURRENT_SOURCE_DIR}/third_party/fingerprint/chromaprint/upstream)
set(KISSFFT_DIR ${CHROMAPRINT_UPSTREAM}/src/3rdparty/kissfft)

add_library(vox_chromaprint_core STATIC
    ${CHROMAPRINT_UPSTREAM}/src/audio_processor.cpp
    ${CHROMAPRINT_UPSTREAM}/src/chroma.cpp
    ${CHROMAPRINT_UPSTREAM}/src/chroma_resampler.cpp
    ${CHROMAPRINT_UPSTREAM}/src/chroma_filter.cpp
    ${CHROMAPRINT_UPSTREAM}/src/spectrum.cpp
    ${CHROMAPRINT_UPSTREAM}/src/fft.cpp
    ${CHROMAPRINT_UPSTREAM}/src/fft_lib_kissfft.cpp
    ${CHROMAPRINT_UPSTREAM}/src/fingerprinter.cpp
    ${CHROMAPRINT_UPSTREAM}/src/image_builder.cpp
    ${CHROMAPRINT_UPSTREAM}/src/simhash.cpp
    ${CHROMAPRINT_UPSTREAM}/src/silence_remover.cpp
    ${CHROMAPRINT_UPSTREAM}/src/fingerprint_calculator.cpp
    ${CHROMAPRINT_UPSTREAM}/src/fingerprint_compressor.cpp
    ${CHROMAPRINT_UPSTREAM}/src/fingerprint_decompressor.cpp
    ${CHROMAPRINT_UPSTREAM}/src/fingerprinter_configuration.cpp
    ${CHROMAPRINT_UPSTREAM}/src/utils/base64.cpp
    ${CHROMAPRINT_UPSTREAM}/src/chromaprint.cpp
    ${CHROMAPRINT_UPSTREAM}/src/avresample/resample2.c
    ${KISSFFT_DIR}/kiss_fft.c
    ${KISSFFT_DIR}/tools/kiss_fftr.c
)

target_include_directories(vox_chromaprint_core PUBLIC
    ${CHROMAPRINT_UPSTREAM}/src
    ${KISSFFT_DIR}
)

target_compile_definitions(vox_chromaprint_core PRIVATE
    USE_KISSFFT=1
    CHROMAPRINT_NODLL
)

# -fvisibility=hidden mirrors libvox_dst's discipline (this repo's existing
# hidden-viz-static-lib-plus-explicit-JNIEXPORT-bridge idiom): nothing from
# this static lib is default-visibility except what chromaprint's own public
# API macro (CHROMAPRINT_API, chromaprint.h) marks; the shared library that
# links it uses -Wl,--exclude-libs,ALL (below), which withholds archive symbols
# from its dynamic symbol table, so only the bridge's JNIEXPORT entry points
# are exported.
# No -Werror — this is vendored upstream C/C++ we do not own, mirrors the
# flac_decode / libvox_dst precedent of not forcing -Werror on vendored code.
target_compile_options(vox_chromaprint_core PRIVATE
    -O2
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)

add_library(voxmachina_chromaprint SHARED
    fingerprint/chromaprint_native_bridge.cpp
)

target_include_directories(voxmachina_chromaprint PRIVATE
    ${CHROMAPRINT_UPSTREAM}/src
)

# Each shared library's own sources are compiled hidden, so only its JNIEXPORT
# entry points are exported; -Wl,--exclude-libs,ALL withholds every statically
# linked archive (the C++ runtime, FLAC, our static libraries) from the dynamic
# symbol table.
target_compile_options(voxmachina_chromaprint PRIVATE
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)
target_link_options(voxmachina_chromaprint PRIVATE
    -Wl,--exclude-libs,ALL
)

target_link_libraries(voxmachina_chromaprint
    log
    vox_chromaprint_core
)

set_source_files_properties(fingerprint/chromaprint_native_bridge.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)

# --- taglib (tag read/write, LGPL 2.1 / MPL 1.1 dual) ---
# Vendored from upstream taglib v2.3.1 (RE-PINNED —
# see third_party/taglib/VENDORING.md for the full provenance record and
# why: the Kyant0 wrapper's own submodule pin to taglib is unreachable/
# pruned upstream as of 2026-08-02) plus the Kyant0 Android wrapper
# (`third_party/taglib/kyant_wrapper/`, Apache-2.0, release 1.0.6),
# vendored as flattened checked-in source — mirrors the Chromaprint
# vendoring pattern exactly (a checked-in tree, not a live git
# submodule; ships as its own dynamically-linked .so per the
# per-library relink offer).
#
# CHERRY-PICKED FORMAT SURFACE: compiled IN — MPEG/ID3v1/
# ID3v2 (unconditional in upstream taglib, no WITH_ flag), Ogg/Vorbis/
# FLAC/Ogg-FLAC/Speex/Opus (WITH_VORBIS), APE/Musepack/WavPack (WITH_APE),
# MP4 (WITH_MP4). Compiled OUT — never copied into upstream/ AND never
# listed below (belt-and-braces with taglib_config.h's undefined
# TAGLIB_WITH_* guards, see that file's own header comment): ASF, DSF/
# DSDIFF, Matroska, tracker modules (MOD/S3M/IT/XM), RIFF/WAV/AIFF,
# Shorten, TrueAudio. See third_party/taglib/VENDORING.md "Excluded
# formats" for the full proof-by-absence account.
set(TAGLIB_UPSTREAM ${CMAKE_CURRENT_SOURCE_DIR}/third_party/taglib/upstream)
set(TAGLIB_KYANT_WRAPPER ${CMAKE_CURRENT_SOURCE_DIR}/third_party/taglib/kyant_wrapper)

add_library(vox_taglib_core STATIC
    # Core (no WITH_ flag) — always compiled by upstream taglib.
    ${TAGLIB_UPSTREAM}/tag.cpp
    ${TAGLIB_UPSTREAM}/fileref.cpp
    ${TAGLIB_UPSTREAM}/audioproperties.cpp
    ${TAGLIB_UPSTREAM}/tagunion.cpp
    ${TAGLIB_UPSTREAM}/tagutils.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tbytevector.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tbytevectorlist.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tbytevectorstream.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tdebug.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tdebuglistener.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tfile.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tfilestream.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tiostream.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tpicturetype.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tpropertymap.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tstring.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tstringlist.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tvariant.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tversionnumber.cpp
    ${TAGLIB_UPSTREAM}/toolkit/tzlib.cpp
    ${TAGLIB_UPSTREAM}/mpeg/mpegfile.cpp
    ${TAGLIB_UPSTREAM}/mpeg/mpegheader.cpp
    ${TAGLIB_UPSTREAM}/mpeg/mpegproperties.cpp
    ${TAGLIB_UPSTREAM}/mpeg/xingheader.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v1/id3v1genres.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v1/id3v1tag.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/id3v2extendedheader.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/id3v2footer.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/id3v2frame.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/id3v2framefactory.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/id3v2header.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/id3v2synchdata.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/id3v2tag.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/attachedpictureframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/chapterframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/commentsframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/eventtimingcodesframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/generalencapsulatedobjectframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/ownershipframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/podcastframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/popularimeterframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/privateframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/relativevolumeframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/synchronizedlyricsframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/tableofcontentsframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/textidentificationframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/uniquefileidentifierframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/unknownframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/unsynchronizedlyricsframe.cpp
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames/urllinkframe.cpp
    # WITH_VORBIS
    ${TAGLIB_UPSTREAM}/ogg/oggfile.cpp
    ${TAGLIB_UPSTREAM}/ogg/oggpage.cpp
    ${TAGLIB_UPSTREAM}/ogg/oggpageheader.cpp
    ${TAGLIB_UPSTREAM}/ogg/xiphcomment.cpp
    ${TAGLIB_UPSTREAM}/ogg/vorbis/vorbisfile.cpp
    ${TAGLIB_UPSTREAM}/ogg/vorbis/vorbisproperties.cpp
    ${TAGLIB_UPSTREAM}/ogg/flac/oggflacfile.cpp
    ${TAGLIB_UPSTREAM}/ogg/speex/speexfile.cpp
    ${TAGLIB_UPSTREAM}/ogg/speex/speexproperties.cpp
    ${TAGLIB_UPSTREAM}/ogg/opus/opusfile.cpp
    ${TAGLIB_UPSTREAM}/ogg/opus/opusproperties.cpp
    ${TAGLIB_UPSTREAM}/flac/flacfile.cpp
    ${TAGLIB_UPSTREAM}/flac/flacmetadatablock.cpp
    ${TAGLIB_UPSTREAM}/flac/flacpicture.cpp
    ${TAGLIB_UPSTREAM}/flac/flacproperties.cpp
    ${TAGLIB_UPSTREAM}/flac/flacunknownmetadatablock.cpp
    # WITH_APE (APE tag + Musepack + WavPack file classes)
    ${TAGLIB_UPSTREAM}/ape/apefile.cpp
    ${TAGLIB_UPSTREAM}/ape/apefooter.cpp
    ${TAGLIB_UPSTREAM}/ape/apeitem.cpp
    ${TAGLIB_UPSTREAM}/ape/apeproperties.cpp
    ${TAGLIB_UPSTREAM}/ape/apetag.cpp
    ${TAGLIB_UPSTREAM}/mpc/mpcfile.cpp
    ${TAGLIB_UPSTREAM}/mpc/mpcproperties.cpp
    ${TAGLIB_UPSTREAM}/wavpack/wavpackfile.cpp
    ${TAGLIB_UPSTREAM}/wavpack/wavpackproperties.cpp
    # WITH_MP4
    ${TAGLIB_UPSTREAM}/mp4/mp4atom.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4chapter.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4coverart.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4file.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4item.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4itemfactory.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4nerochapterlist.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4properties.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4qtchapterlist.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4stem.cpp
    ${TAGLIB_UPSTREAM}/mp4/mp4tag.cpp
    # Kyant0 wrapper — FileRef variant constructible from an IOStream*
    # (see third_party/taglib/VENDORING.md).
    ${TAGLIB_KYANT_WRAPPER}/fileref_ext.cpp
)

target_include_directories(vox_taglib_core PUBLIC
    ${TAGLIB_UPSTREAM}
    ${TAGLIB_UPSTREAM}/toolkit
    ${TAGLIB_UPSTREAM}/mpeg
    ${TAGLIB_UPSTREAM}/mpeg/id3v1
    ${TAGLIB_UPSTREAM}/mpeg/id3v2
    ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames
    ${TAGLIB_UPSTREAM}/ogg
    ${TAGLIB_UPSTREAM}/ogg/vorbis
    ${TAGLIB_UPSTREAM}/ogg/flac
    ${TAGLIB_UPSTREAM}/ogg/speex
    ${TAGLIB_UPSTREAM}/ogg/opus
    ${TAGLIB_UPSTREAM}/flac
    ${TAGLIB_UPSTREAM}/ape
    ${TAGLIB_UPSTREAM}/mpc
    ${TAGLIB_UPSTREAM}/wavpack
    ${TAGLIB_UPSTREAM}/mp4
    ${TAGLIB_UPSTREAM}/3rdparty/utfcpp/source
    ${TAGLIB_KYANT_WRAPPER}
)

target_compile_definitions(vox_taglib_core PUBLIC
    HAVE_CONFIG_H
    TAGLIB_STATIC
)

# Hidden visibility, mirrors vox_chromaprint_core / libvox_dst — this static
# lib's symbols are hidden; the shared library that links it uses
# -Wl,--exclude-libs,ALL (below), which also withholds archive symbols from its
# dynamic symbol table. The exports are the JNIEXPORT entry points of the JNI
# bridge translation unit (taglib_native_bridge.cpp, below).
# No -Werror — vendored upstream C++ we do not own (same discipline as
# every other vendored static lib in this file).
target_compile_options(vox_taglib_core PRIVATE
    -O2
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)

# tagworker_debug_crash.cpp
# is a deliberate abort() test hook (TagWorkerCrashIsolationTest). The Kotlin
# call path is already gated BuildConfig.DEBUG-only (TagWorkerService /
# TagWorkerClient), but defense-in-depth means the nativeDebugAbort symbol
# should not exist in a release .so at all — compiled IN only for the Debug
# CMAKE_BUILD_TYPE, mirroring the fft_spike/gain_spike/dop_spike
# Debug-only-target idiom elsewhere in this file (this can't be a separate
# .so like those — the debug hook must ship inside voxmachina_taglib.so
# itself, since TagWorkerDebugCrashBridge loads that same library — so it's
# gated per-source-file instead of per-target).
set(VOXMACHINA_TAGLIB_SOURCES
    taglib/taglib_native_bridge.cpp
)

if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    list(APPEND VOXMACHINA_TAGLIB_SOURCES taglib/tagworker_debug_crash.cpp)
endif()

add_library(voxmachina_taglib SHARED
    ${VOXMACHINA_TAGLIB_SOURCES}
)

# Belt-and-braces (on top of the source-list exclusion above): even if this
# translation unit were ever accidentally added to a non-Debug source list in
# the future, TAGWORKER_DEBUG is defined ONLY here, for the Debug build type —
# tagworker_debug_crash.cpp's JNIEXPORT body is itself #ifdef-gated on it.
if(CMAKE_BUILD_TYPE STREQUAL "Debug")
    set_source_files_properties(taglib/tagworker_debug_crash.cpp PROPERTIES
        COMPILE_DEFINITIONS "TAGWORKER_DEBUG"
    )
endif()

# No explicit target_include_directories here: vox_taglib_core's own PUBLIC includes,
# propagated through target_link_libraries(voxmachina_taglib ... vox_taglib_core) below
# (see that target's own target_include_directories), are the COMPLETE, single-source-of-truth
# list for every header this bridge's #includes reach for (tag.cpp/toolkit/mpeg/mpeg-id3v1/
# mpeg-id3v2/ogg-family/flac/ape/mpc/wavpack/mp4/kyant_wrapper). Relying on that propagation
# instead of maintaining a second, driftable copy is deliberate.

target_compile_definitions(voxmachina_taglib PRIVATE
    TAGLIB_STATIC
)

target_link_libraries(voxmachina_taglib
    log
    z            # zlib — ID3v2 compressed-frame support (tzlib.cpp), HAVE_ZLIB=1
    vox_taglib_core
)

set_source_files_properties(taglib/taglib_native_bridge.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)

# `-Wl,--no-undefined` — the bridge must resolve every symbol at link
# time (no lazily-resolved undefined refs reaching a device only to
# SIGSEGV at dlopen/first-call); this is the explicit link
# proof requirement (the bridge parses untrusted files, memory safety
# paramount). A clean link with this flag proves vox_taglib_core +
# libz + liblog fully satisfy the bridge's symbol needs.
#
# Hidden compile visibility and -Wl,--exclude-libs,ALL: JNIEXPORT entry
# points are exported; statically linked archives (C++ runtime, vox_taglib_core)
# are withheld. The exception is the std::bad_function_call typeinfo, type name
# and vtable: taglib_native_bridge.cpp uses std::function, libc++ gives that type
# default visibility, and it is emitted in this target's own object, which
# --exclude-libs does not cover.
target_compile_options(voxmachina_taglib PRIVATE
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)
target_link_options(voxmachina_taglib PRIVATE
    -Wl,--no-undefined
    -Wl,--exclude-libs,ALL
)

# --- The cascade core's numeric flags ---
# resampler_cascade.cpp, resampler_fft.cpp, resampler_trig.cpp (the deterministic sin / cos / log / exp of table synthesis) and
# resampler_minphase.cpp (the cepstral transform of the minimum-phase modes) are byte-pinned, host == device == scalar == vector:
# no contracted multiply-add (-ffp-contract=off; the kernels' fused multiply-adds are SPELLED in the source, std::fma and its
# two-lane form, never left to the compiler), no reassociation or flush-to-zero licence (-fno-fast-math); the sources also #error
# under __FAST_MATH__. -O3 (adopted because it moves no output bit beyond the spelled fma: the 1088 golden inputs and a
# long multichannel and double-face render digest identically at -O2 and -O3, scalar and vector builds alike).
# ONE flag site, applied PER SOURCE, so the production library and the RESAMPLER_TESTS target compile the four translation
# units with the same arithmetic flags (the shaped-bit pattern, VOX_DSD_MODULATOR_COMPILE_OPTIONS).
set(RESAMPLER_CASCADE_COMPILE_OPTIONS
    -Wall -Wextra -Werror -O3
    -ffp-contract=off -fno-fast-math
)
set_source_files_properties(resampler_cascade.cpp resampler_fft.cpp resampler_trig.cpp resampler_minphase.cpp PROPERTIES
    COMPILE_OPTIONS "${RESAMPLER_CASCADE_COMPILE_OPTIONS}"
)

# The EQ (parametric and graphic), the convolver and the graphic synthesis run in float64 under the
# Furnace's numeric contract (-ffp-contract=off, FMA spelled, no fast-math); each of the three sources also #errors under fast-math.
# fft_real.cpp (the single-precision FFT) is no longer part of the production library: the convolver and the synthesis ride
# resampler_fft.cpp; fft_real.cpp stays only in the Debug fft_spike below, which still validates it.
set_source_files_properties(eq_processor.cpp convolver.cpp fir_synthesis.cpp PROPERTIES
    COMPILE_OPTIONS "${RESAMPLER_CASCADE_COMPILE_OPTIONS}"
)

# The loudness scan's native meter and its JNI bridge are held bit-for-bit to the Kotlin meter, so both take
# the same numeric flags (-ffp-contract=off -fno-fast-math, nothing fused, nothing reassociated) and both #error under fast-math.
set_source_files_properties(loudness_scan_meter.cpp loudness_scan_meter_jni.cpp PROPERTIES
    COMPILE_OPTIONS "${RESAMPLER_CASCADE_COMPILE_OPTIONS}"
)

# --- Main shared library ---
# Includes the WavPack DSD JNI bridge so WavpackDsdNativeBridge.kt can load it
# via System.loadLibrary("voxmachina_secundus_transport") — matching the FLAC
# bridge pattern.
add_library(voxmachina_secundus_transport SHARED
    usb_iso_transport.cpp
    flac_decoder_jni.cpp
    third_party/codecs/flac/wrapper/flac_decoder_wrapper.cpp
    third_party/codecs/util/replay_gain_parser.cpp
    dsd_decimator.cpp
    dsd_decimator_jni.cpp
    # The single-symbol-set JNI bridge of the PCM -> DSD modulator
    # (audio.dsd.DsdModulatorBridge). The modulator and its oversampler live in the
    # `vox_dsd_modulator` static library below (target-scoped numeric flags); the JNI TU
    # stays here so its entry points are resolvable by System.loadLibrary.
    dsd_modulator_jni.cpp
    eq_processor.cpp
    eq_processor_jni.cpp
    # The cascade core (ALL FOUR modes),
    # its own real FFT, the deterministic trig and the minimum-phase transform.
    resampler_cascade.cpp
    resampler_fft.cpp
    resampler_trig.cpp
    resampler_minphase.cpp
    resampler_jni.cpp
    convolver.cpp
    convolver_jni.cpp
    fir_synthesis.cpp
    seal_check.cpp
    # WavPack DSD JNI bridge
    audio/wavpack/dsd/wvdsd_native_bridge.cpp
    # DST JNI bridge + file engine.
    # The primitive source files live in `libvox_dst` (static lib, hidden
    # visibility); the JNI surface here is compiled into the main .so directly
    # so its `JNIEXPORT`-annotated entry points carry default visibility and
    # are resolvable by `System.loadLibrary("voxmachina_secundus_transport")`.
    audio/dsd/dst/dst_native_bridge.cpp
    audio/dsd/dst/dst_file_engine.cpp
    # Native AAudio sink (EXCLUSIVE + LOW_LATENCY MMAP).
    aaudio_sink.cpp
    aaudio_sink_jni.cpp
    # The Luminous ring (native-to-UI sample channel) and its JNI bridges.
    luminous_ring.cpp
    luminous_ring_jni.cpp
    # The loudness scan's native meter (raw linear state; Kotlin scores it) and its JNI bridge.
    loudness_scan_meter.cpp
    loudness_scan_meter_jni.cpp
)

target_include_directories(voxmachina_secundus_transport PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/codecs/flac/wrapper
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/codecs/util
    ${FLAC_UPSTREAM}/include
    # WavPack DSD headers for the JNI bridge
    ${CMAKE_CURRENT_SOURCE_DIR}/audio/wavpack
    ${CMAKE_CURRENT_SOURCE_DIR}/audio/wavpack/dsd
    # DST primitives headers.
    ${CMAKE_CURRENT_SOURCE_DIR}/audio/dsd/dst
)

# The True Seal's certificate table (seal_fingerprints.h, included by seal_check.cpp).
target_include_directories(voxmachina_secundus_transport PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}/../../full/cpp
)

target_link_libraries(voxmachina_secundus_transport
    log
    flac_decode
    z  # zlib — Sealed Witness Phase II: CRC32 for pipeline integrity verification
    vox_wvdsd_core   # Folded Cadence: WavPack DSD decode core
    vox_dsd_modulator  # PCM -> DSD modulator + oversampler (target-scoped fp flags)
    libvox_dst       # DST primitives.
                     # libvox_dst is built with -fvisibility=hidden; nothing escapes
                     # except symbols explicitly carrying JNIEXPORT in the bridge
                     # translation unit above (no-export discipline preserved).
    aaudio           # AAudio NDK library (minSdk 29 unconditional).
                     # POSIX semaphores are in bionic; no separate pthread link needed.
)

# Hidden compile visibility and -Wl,--exclude-libs,ALL: only JNIEXPORT entry
# points are exported; statically linked archives (C++ runtime, FLAC, our
# static libraries) are withheld.
target_compile_options(voxmachina_secundus_transport PRIVATE
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)
target_link_options(voxmachina_secundus_transport PRIVATE
    -Wl,--exclude-libs,ALL
)

# Per-source -Wall -Wextra -Werror -O2 for the AAudio sink native files.
# Applied per-source (not globally) because the main target does not set
# -Werror globally — doing so would impose -Werror on the FLAC / FFmpeg
# vendored sources, which we do not own.
set_source_files_properties(aaudio_sink.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)
set_source_files_properties(aaudio_sink_jni.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)
# The Luminous ring files keep the same per-source discipline (real-time-adjacent code; -Werror on our own TUs only).
set_source_files_properties(luminous_ring.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)
set_source_files_properties(luminous_ring_jni.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)

# The PCM -> DSD modulator JNI bridge keeps the per-source warning discipline; the numeric flags of the
# modulator and oversampler (-ffp-contract=off -fno-fast-math ...) belong to the `vox_dsd_modulator`
# target, the one flag site, and the bridge does no floating-point arithmetic of its own.
set_source_files_properties(dsd_modulator_jni.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)

# The Sovereign Decimator core has a flag site of
# its own, VOX_DSD_DECIMATOR_COMPILE_OPTIONS: it no longer borrows the DSD modulator's (-O2). The decimator's arithmetic is not the modulator's: no
# chaotic loop, no NaN guard (it has no non-finite handling, so the clang -fhonor-nans -fhonor-infinities pair is not carried), and its multibit FIR stages are a
# double-precision dot product whose multiply-adds the SOURCE spells fused (vfma, the Furnace's means: the hardware fmla on arm64, one rounding everywhere).
#   -ffp-contract=off  nothing is fused but what the source spells (the same value as the old pragma-contracted a + h * x: no output bit moves)
#   -fno-fast-math     no reassociation or flush-to-zero licence (dsd_decimator.cpp also #errors under __FAST_MATH__, __FINITE_MATH_ONLY__ or __ARM_FP_FAST)
#   -O3                the Furnace's level; on the device it cut the decimator's cost by 2.5-3.8% (the loop was already fused), leaving 1.425x / 1.456x VHQ at DSD64/128.
# The host tests below and the bench (tools/resampler_bench/build.py reads this variable) compile the unit with the same variable (the host targets also carry the modulator's target-level set beneath it), so a build that loses the
# flags is the build the tests measure. The modulator and oversampler keep VOX_DSD_MODULATOR_COMPILE_OPTIONS untouched.
set(VOX_DSD_DECIMATOR_COMPILE_OPTIONS
    -Wall -Wextra -Werror -O3
    -ffp-contract=off -fno-fast-math
)
set_source_files_properties(dsd_decimator.cpp PROPERTIES
    COMPILE_OPTIONS "${VOX_DSD_DECIMATOR_COMPILE_OPTIONS}"
)

# --- FFmpeg decoder wrapper (separate shared library for LGPL dynamic linking) ---
# Links against prebuilt FFmpeg .so files in jniLibs/arm64-v8a/
# FFmpeg is decode-only, produces interleaved float32 via swresample.
# FD ownership: native layer owns the FD from OpenFromFd() through Close().

set(FFMPEG_JNILIB_DIR ${CMAKE_SOURCE_DIR}/../jniLibs/${ANDROID_ABI})

# Only build if FFmpeg prebuilt libraries exist
if(EXISTS "${FFMPEG_JNILIB_DIR}/libavformat.so")

add_library(voxmachina_ffmpeg SHARED
    ffmpeg_decoder_jni.cpp
    third_party/codecs/ffmpeg/wrapper/ffmpeg_decoder_wrapper.cpp
    third_party/codecs/util/replay_gain_parser.cpp
    # Demux-only
    # audio-payload checksum backing AudioPayloadWitness.Real. Same .so,
    # a second thin JNI entry point (reuses the existing link).
    ffmpeg_witness_jni.cpp
    third_party/codecs/ffmpeg/wrapper/ffmpeg_payload_witness.cpp
)

target_include_directories(voxmachina_ffmpeg PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/codecs/ffmpeg/include
    ${CMAKE_CURRENT_SOURCE_DIR}/third_party/codecs/util
)

target_link_libraries(voxmachina_ffmpeg
    log
    ${FFMPEG_JNILIB_DIR}/libavformat.so
    ${FFMPEG_JNILIB_DIR}/libavcodec.so
    ${FFMPEG_JNILIB_DIR}/libavutil.so
    ${FFMPEG_JNILIB_DIR}/libswresample.so
)

# Hidden compile visibility and -Wl,--exclude-libs,ALL: only JNIEXPORT entry
# points are exported; statically linked archives (C++ runtime) are withheld.
target_compile_options(voxmachina_ffmpeg PRIVATE
    -fvisibility=hidden
    -fvisibility-inlines-hidden
)
target_link_options(voxmachina_ffmpeg PRIVATE
    -Wl,--exclude-libs,ALL
)

# Per-source -Wall -Wextra -Werror -O2 for the new witness files (same
# discipline as the aaudio_sink files above — not applied to the
# whole target, which would impose -Werror on ffmpeg_decoder_jni.cpp /
# ffmpeg_decoder_wrapper.cpp, left unaudited).
set_source_files_properties(ffmpeg_witness_jni.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)
set_source_files_properties(third_party/codecs/ffmpeg/wrapper/ffmpeg_payload_witness.cpp PROPERTIES
    COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-O2"
)

endif()

# --- WavPack DSD unit tests (host-only) ---
# Gated on WVDSD_TESTS=ON. Never included in production Android builds.
# Build on host (Linux/macOS/Windows) with:
#   cmake -DWVDSD_TESTS=ON -DCMAKE_BUILD_TYPE=Debug \
#         -DCMAKE_CXX_STANDARD=20 .
#   cmake --build . --target wvdsd_tests
# Sanitizer build:
#   cmake -DWVDSD_TESTS=ON -DWVDSD_SANITIZERS=ON ...
# Requires GTest installed (e.g. via vcpkg or apt install libgtest-dev).
option(WVDSD_TESTS    "Build WavPack DSD unit tests (host only)" OFF)
option(WVDSD_SANITIZERS "Enable ASAN+UBSAN on wvdsd_tests"       OFF)

if(WVDSD_TESTS)
    # GTest — attempt to find a system or installed version; fall back to FetchContent.
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    add_executable(wvdsd_tests
        audio/wavpack/wv_block.cpp
        audio/wavpack/wv_bitstream.cpp
        audio/wavpack/dsd/wv_dsd_decoder.cpp
        audio/wavpack/dsd/wv_file_engine.cpp   # engine-level tests
        audio/wavpack/tests/wvdsd_tests.cpp
    )

    target_include_directories(wvdsd_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/audio/wavpack
        ${CMAKE_CURRENT_SOURCE_DIR}/audio/wavpack/dsd
    )

    target_compile_options(wvdsd_tests PRIVATE
        -Wall -Wextra -Werror -O0 -g
    )

    if(WVDSD_SANITIZERS)
        target_compile_options(wvdsd_tests PRIVATE
            -fsanitize=address,undefined
        )
        target_link_options(wvdsd_tests PRIVATE
            -fsanitize=address,undefined
        )
    endif()

    target_link_libraries(wvdsd_tests
        GTest::gtest
        GTest::gtest_main
    )

    include(GoogleTest)
    gtest_discover_tests(wvdsd_tests)
endif()

# --- DST primitive unit tests (host-only) ---
# Gated on VOX_DST_TESTS=ON. Never included in production Android builds.
# Build on host (Linux/macOS/Windows) with:
#   cmake -DVOX_DST_TESTS=ON -DCMAKE_BUILD_TYPE=Debug \
#         -DCMAKE_CXX_STANDARD=20 .
#   cmake --build . --target vox_dst_tests
# Sanitizer build:
#   cmake -DVOX_DST_TESTS=ON -DVOX_DST_SANITIZERS=ON ...
# Requires GTest (system install or auto-fetched via FetchContent).
option(VOX_DST_TESTS      "Build DST primitive unit tests (host only)" OFF)
option(VOX_DST_SANITIZERS "Enable ASAN+UBSAN on vox_dst_tests"          OFF)
# Quickened Stream: compile vox_dst_tests at the shipped library's -O2 so the frozen
# golden digests are proven at the optimisation level that ships, not only at -O0.
option(VOX_DST_TESTS_OPT  "Build vox_dst_tests at -O2 -g instead of -O0 -g" OFF)

if(VOX_DST_TESTS)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    add_executable(vox_dst_tests
        audio/dsd/dst/dst_bitstream.cpp
        audio/dsd/dst/dst_arith_decoder.cpp
        audio/dsd/dst/dst_ptable.cpp
        audio/dsd/dst/dst_frame_header.cpp
        audio/dsd/dst/dst_source_model.cpp
        audio/dsd/dst/dst_frame_decoder.cpp
        audio/dsd/dst/test/dst_tests.cpp
    )

    # The frozen golden digests. Unconditional: a missing file
    # must break the build, never silently drop the bit-exactness spine.
    target_sources(vox_dst_tests PRIVATE audio/dsd/dst/test/dst_golden_tests.cpp)

    target_include_directories(vox_dst_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/audio/dsd/dst
    )

    if(VOX_DST_TESTS_OPT)
        set(VOX_DST_TESTS_OLEVEL -O2)
    else()
        set(VOX_DST_TESTS_OLEVEL -O0)
    endif()
    target_compile_options(vox_dst_tests PRIVATE
        -Wall -Wextra -Werror ${VOX_DST_TESTS_OLEVEL} -g
    )

    if(VOX_DST_SANITIZERS)
        target_compile_options(vox_dst_tests PRIVATE
            -fsanitize=address,undefined
        )
        target_link_options(vox_dst_tests PRIVATE
            -fsanitize=address,undefined
        )
    endif()

    target_link_libraries(vox_dst_tests
        GTest::gtest
        GTest::gtest_main
    )

    include(GoogleTest)
    gtest_discover_tests(vox_dst_tests)
endif()

# --- DST on-device decode bench (NDK arm64) ---
# Gated on VOX_DST_BENCH=ON. Never included in production Android builds; no gtest, no JNI.
# Drives the production DstFileEngine over a real DST-DFF and prints the real-time multiple, the frame-time
# tail and an output digest (dst_bench.cpp). The decode primitives are the production `libvox_dst` archive
# itself (its own -O2 -fvisibility=hidden, as in the shipped library); dst_file_engine.cpp is compiled here at
# -O2, as the release variant (RelWithDebInfo: -O2 -g -DNDEBUG) compiles it in the main library. The explicit
# -O2 also overrides the NDK's -O3 when this is configured as Release.
# Cross-build (reference_ondevice_native_gtest_via_adb):
#   cmake -S app/src/main/cpp -B <dir> -G Ninja -DCMAKE_MAKE_PROGRAM=<sdk>/cmake/3.22.1/bin/ninja.exe
#         -DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake -DANDROID_ABI=arm64-v8a
#         -DANDROID_PLATFORM=android-29 -DANDROID_STL=c++_static -DCMAKE_BUILD_TYPE=Release -DVOX_DST_BENCH=ON
#   cmake --build <dir> --target vox_dst_bench
option(VOX_DST_BENCH "Build the on-device DST decode bench (NDK arm64 only)" OFF)

if(VOX_DST_BENCH)
    add_executable(vox_dst_bench
        audio/dsd/dst/dst_file_engine.cpp
        audio/dsd/dst/test/dst_bench.cpp
    )
    target_include_directories(vox_dst_bench PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/audio/dsd/dst
    )
    target_compile_options(vox_dst_bench PRIVATE -O2 -DNDEBUG)
    set_source_files_properties(audio/dsd/dst/test/dst_bench.cpp PROPERTIES
        COMPILE_OPTIONS "-Wall;-Wextra;-Werror"
    )
    target_link_libraries(vox_dst_bench libvox_dst)
endif()

# --- PCM -> DSD modulator bench (host-only) ---
# Gated on DSD_MODULATOR_TESTS=ON. Never included in production Android builds.
# Unlike the correctness-only host suites above this one MEASURES (in-band noise,
# stability, idle line, leading-delay trim, composite track boundary, CPU cost, front-end filter figures) and
# PRINTS every figure with a "[bench]" prefix, so it builds at -O2 (a cost figure
# taken at -O0 would be meaningless).
# Build + run on host (Linux/WSL) with:
#   cmake -DDSD_MODULATOR_TESTS=ON -DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_STANDARD=20 \
#         -S <this dir> -B dsdmod_host_build
#   cmake --build dsdmod_host_build --target dsd_modulator_tests
#   ctest --test-dir dsdmod_host_build --output-on-failure
#   cmake --build dsdmod_host_build --target dsd_modulator_jni_tests   # the real JNI TU over a stub <jni.h>
# Sanitizer build: add -DDSD_MODULATOR_SANITIZERS=ON (the CPU figures are then void).
option(DSD_MODULATOR_TESTS      "Build PCM->DSD modulator bench (host only)" OFF)
option(DSD_MODULATOR_SANITIZERS "Enable ASAN+UBSAN on dsd_modulator_tests"    OFF)

if(DSD_MODULATOR_TESTS)
    find_package(Threads REQUIRED)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    add_executable(dsd_modulator_tests
        dsd_modulator.cpp
        dsd_oversampler.cpp
        dsd_modulator_tests.cpp
    )

    target_include_directories(dsd_modulator_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )

    # The unit's own flag variable (see vox_dsd_modulator above), the host ISA options (FMA must exist for the
    # digests to witness a lost -ffp-contract=off) and -g: the test's reference loop must
    # round exactly like the unit in THIS binary (deterministic per binary x libm; host and device agree
    # statistically, not bytewise).
    target_compile_options(dsd_modulator_tests PRIVATE
        ${VOX_DSD_MODULATOR_COMPILE_OPTIONS} ${VOX_DSD_MODULATOR_HOST_ISA_OPTIONS} -g
    )

    if(DSD_MODULATOR_SANITIZERS)
        target_compile_options(dsd_modulator_tests PRIVATE
            -fsanitize=address,undefined
        )
        target_link_options(dsd_modulator_tests PRIVATE
            -fsanitize=address,undefined
        )
    endif()

    target_link_libraries(dsd_modulator_tests
        GTest::gtest
        GTest::gtest_main
    )

    include(GoogleTest)
    gtest_discover_tests(dsd_modulator_tests DISCOVERY_TIMEOUT 120)

    # The REAL dsd_modulator_jni.cpp executed on the host through a stub <jni.h> / <android/log.h>
    # (test/jni_host/): create / process / finish / reset / destroy / describe / supports, every
    # argument-error and stale-handle path, the array pins and their release modes. The stub include
    # directory comes FIRST and exists only for this target: the production .so never sees it.
    add_executable(dsd_modulator_jni_tests
        dsd_modulator.cpp
        dsd_oversampler.cpp
        dsd_modulator_jni.cpp
        test/dsd_modulator_jni_tests.cpp
    )

    target_include_directories(dsd_modulator_jni_tests BEFORE PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/test/jni_host
    )
    target_include_directories(dsd_modulator_jni_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )

    target_compile_options(dsd_modulator_jni_tests PRIVATE
        ${VOX_DSD_MODULATOR_COMPILE_OPTIONS} ${VOX_DSD_MODULATOR_HOST_ISA_OPTIONS} -g
    )

    if(DSD_MODULATOR_SANITIZERS)
        target_compile_options(dsd_modulator_jni_tests PRIVATE
            -fsanitize=address,undefined
        )
        target_link_options(dsd_modulator_jni_tests PRIVATE
            -fsanitize=address,undefined
        )
    endif()

    target_link_libraries(dsd_modulator_jni_tests
        GTest::gtest
        GTest::gtest_main
        Threads::Threads
    )

    gtest_discover_tests(dsd_modulator_jni_tests DISCOVERY_TIMEOUT 120)
endif()

# --- Sovereign Decimator witness (host-only) ---
# Gated on DSD_DECIMATOR_TESTS=ON; never part of a production Android build. TWO targets. dsd_decimator_tests: the PRODUCTION dsd_decimator.cpp (unforked), the
# DSD modulator and oversampler (the 1-bit test vectors) and test/dsd_decimator_tests.cpp; the JNI TU is not in it.
# A SECOND target, dsd_decimator_jni_tests, executes the REAL dsd_decimator_jni.cpp (both symbol sets) on the host through the stub <jni.h> /
# <android/log.h> of test/jni_host (the dsd_modulator_jni_tests pattern; the stub directory comes FIRST on that target's include path only).
# The floors the tests read (test/dsd_decimator_floors.generated.h) are emitted by tools/resampler_bench/bench.py dsd-emit and re-derived by
# dsd-check-tables. No peer (libsoxr, FFmpeg) is linked here or anywhere in this file: they live only in the bench drivers under tools/ (L7).
# The production core takes its own flags (VOX_DSD_DECIMATOR_COMPILE_OPTIONS, -O3) through a source-file property on dsd_decimator.cpp, which applies in
# this directory to every target that compiles it and follows the target-level options on the command line; the host ISA options (-mfma -mavx2) and -g are
# the targets' (a cost figure at -O0 would mean nothing). The modulator and oversampler sources keep the modulator's set, -O2.
# Build and run on the host (Windows: the VS clang++ inside a vcvars64 environment):
#   cmake -DDSD_DECIMATOR_TESTS=ON -DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_STANDARD=20 -S <this dir> -B build-dsddec-host
#   cmake --build build-dsddec-host --target dsd_decimator_tests
#   ctest --test-dir build-dsddec-host --output-on-failure
# -DDSD_DECIMATOR_TESTS_PYTHON=<interpreter> names the Python for the generator checks (default `python`; numpy + scipy + soxr).
option(DSD_DECIMATOR_TESTS "Build the DSD->PCM decimator witness gtest (host only)" OFF)
option(DSD_DECIMATOR_SANITIZERS "Enable ASAN+UBSAN on dsd_decimator_tests and dsd_decimator_jni_tests (the cost figures are then void)" OFF)
# ASAN + UBSAN spellings: on a Windows clang the full UBSan runtime is a static-CRT library that cannot link against the dynamic CRT the host targets
# use, and the minimal UBSan runtime cannot be combined with ASAN; there the option is ASAN alone (UBSan runs on a Linux/WSL host).
if(WIN32)
    set(DSD_DECIMATOR_SANITIZE_FLAGS -fsanitize=address -shared-libsan -fno-omit-frame-pointer)
    # the MSVC STL annotates containers under ASAN; the gtest library here is built without it (a link-time RuntimeLibrary-style mismatch otherwise)
    set(DSD_DECIMATOR_SANITIZE_DEFS _DISABLE_STRING_ANNOTATION _DISABLE_VECTOR_ANNOTATION)
    set(DSD_DECIMATOR_SANITIZE_LINK_EXTRA -Xlinker /force:multiple)   # asan_cxx and the MSVC runtime both define operator new/delete
else()
    set(DSD_DECIMATOR_SANITIZE_FLAGS -fsanitize=address,undefined -fno-omit-frame-pointer)
    set(DSD_DECIMATOR_SANITIZE_DEFS "")
    set(DSD_DECIMATOR_SANITIZE_LINK_EXTRA "")
endif()
set(DSD_DECIMATOR_TESTS_PYTHON "python" CACHE STRING
    "Python interpreter for the generator checks run by DSD_DECIMATOR_TESTS (dsd_filter_design.py / resampler_bench --check-tables / dsd-check-tables)")

if(DSD_DECIMATOR_TESTS)
    find_package(Threads REQUIRED)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    get_filename_component(DSD_DECIMATOR_TESTS_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)

    add_executable(dsd_decimator_tests
        dsd_decimator.cpp
        dsd_modulator.cpp
        dsd_oversampler.cpp
        test/dsd_decimator_tests.cpp
    )

    target_include_directories(dsd_decimator_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )

    target_compile_options(dsd_decimator_tests PRIVATE
        ${VOX_DSD_MODULATOR_COMPILE_OPTIONS} ${VOX_DSD_MODULATOR_HOST_ISA_OPTIONS} -g
    )

    if(DSD_DECIMATOR_SANITIZERS)
        target_compile_options(dsd_decimator_tests PRIVATE ${DSD_DECIMATOR_SANITIZE_FLAGS})
        target_link_options(dsd_decimator_tests PRIVATE ${DSD_DECIMATOR_SANITIZE_FLAGS} ${DSD_DECIMATOR_SANITIZE_LINK_EXTRA})
        target_compile_definitions(dsd_decimator_tests PRIVATE ${DSD_DECIMATOR_SANITIZE_DEFS})
    endif()

    target_compile_definitions(dsd_decimator_tests PRIVATE
        DSD_DECIMATOR_TESTS_PYTHON="${DSD_DECIMATOR_TESTS_PYTHON}"
        DSD_DECIMATOR_TESTS_REPO_ROOT="${DSD_DECIMATOR_TESTS_REPO_ROOT}"
        DSD_DECIMATOR_TESTS_CPP_DIR="${CMAKE_CURRENT_SOURCE_DIR}"
    )
    if(WIN32)
        # dsd_decimator.cpp spells M_PI: the MSVC CRT defines it only under _USE_MATH_DEFINES
        target_compile_definitions(dsd_decimator_tests PRIVATE _USE_MATH_DEFINES _CRT_SECURE_NO_WARNINGS)
    endif()

    target_link_libraries(dsd_decimator_tests
        GTest::gtest
        GTest::gtest_main
        Threads::Threads
    )

    enable_testing()
    include(GoogleTest)
    gtest_discover_tests(dsd_decimator_tests DISCOVERY_TIMEOUT 120)

    # The REAL dsd_decimator_jni.cpp on the host: create (refusals return 0) / process / flush / group delay / trim /
    # reset / destroy on BOTH symbol sets, every stale-handle path, the array pins. Nothing else of the Engine is linked.
    add_executable(dsd_decimator_jni_tests
        dsd_decimator.cpp
        dsd_decimator_jni.cpp
        test/dsd_decimator_jni_tests.cpp
    )

    target_include_directories(dsd_decimator_jni_tests BEFORE PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/test/jni_host
    )
    target_include_directories(dsd_decimator_jni_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )

    target_compile_options(dsd_decimator_jni_tests PRIVATE
        ${VOX_DSD_MODULATOR_COMPILE_OPTIONS} ${VOX_DSD_MODULATOR_HOST_ISA_OPTIONS} -g
    )

    if(DSD_DECIMATOR_SANITIZERS)
        target_compile_options(dsd_decimator_jni_tests PRIVATE ${DSD_DECIMATOR_SANITIZE_FLAGS})
        target_link_options(dsd_decimator_jni_tests PRIVATE ${DSD_DECIMATOR_SANITIZE_FLAGS} ${DSD_DECIMATOR_SANITIZE_LINK_EXTRA})
        target_compile_definitions(dsd_decimator_jni_tests PRIVATE ${DSD_DECIMATOR_SANITIZE_DEFS})
    endif()

    if(WIN32)
        target_compile_definitions(dsd_decimator_jni_tests PRIVATE _USE_MATH_DEFINES _CRT_SECURE_NO_WARNINGS)
    endif()

    target_link_libraries(dsd_decimator_jni_tests
        GTest::gtest
        GTest::gtest_main
        Threads::Threads
    )

    gtest_discover_tests(dsd_decimator_jni_tests DISCOVERY_TIMEOUT 120)
endif()

# --- PCM resampler witness (host-only) ---
# Gated on RESAMPLER_TESTS=ON. Never included in production Android builds.
# ONE target, its own and not a member of the modulator host family above: the
# production cascade core (resampler_cascade.cpp, resampler_fft.cpp, resampler_trig.cpp, resampler_minphase.cpp) + BOTH JNI lanes
# of resampler_jni.cpp (engine `audio.*` and heretical `heretical.native.*`, executed on the host through the
# test/jni_host stubs (extended ADDITIVELY with the double-array pins the decimator's JNI needs; no call the Furnace's
# JNI makes changed), which come FIRST on the include path for this target only) + the
# test/resampler_tests.cpp.
#   -O2 -g: the production flags (app/build.gradle.kts debug arguments) for the whole target. The cascade core's four sources
#   carry RESAMPLER_CASCADE_COMPILE_OPTIONS PER SOURCE
#   (-O3 -ffp-contract=off -fno-fast-math) plus, on an x86_64 host, VOX_DSD_MODULATOR_HOST_ISA_OPTIONS (-mfma -mavx2:
#   fused multiply-add must EXIST in the generated code for a lost -ffp-contract=off to change the host digests; the
#   the DSD modulator's precedent, see VOX_DSD_MODULATOR_HOST_ISA_OPTIONS; and the spelled std::fma of the kernels compiles to the
#   hardware FMA3 instruction, a correctly rounded fused multiply-add, the same operation as arm64's fmadd / fmla). A host test
#   binary so built needs AVX2 + FMA.
# The floors the tests read (test/resampler_floors.generated.h) and the per-pair cells are EMITTED
# by tools/resampler_bench/bench.py --emit; --check-tables re-derives and diffs them
# (one acceptance home). That check, and the fence (no DSD modulator output moves:
# tools/dsd_filter_design.py --check-tables against dsd_modulator_tables.h), each run ONCE, as
# gtest bodies in the test file (so they also run on-device); they read the
# interpreter and the repository root from the RESAMPLER_TESTS_* compile definitions below.
# Build + run on host (the Windows host needs the VS clang++ inside a vcvars64 environment; Linux/WSL
# any clang++/g++) with:
#   cmake -DRESAMPLER_TESTS=ON -DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_STANDARD=20 \
#         -S <this dir> -B build-rs-host
#   cmake --build build-rs-host --target resampler_tests
#   ctest --test-dir build-rs-host --output-on-failure
# -DRESAMPLER_TESTS_PYTHON=<interpreter> names the Python that runs the two generator checks
# (default: `python`; it needs numpy + scipy, and soxr for the resampler bench).
# The cascade core's flags (RESAMPLER_CASCADE_COMPILE_OPTIONS, declared beside the production library above) apply to
# resampler_cascade.cpp / resampler_fft.cpp / resampler_trig.cpp / resampler_minphase.cpp in BOTH this target and the library.

option(RESAMPLER_TESTS "Build the PCM resampler witness gtest (host only)" OFF)
set(RESAMPLER_TESTS_PYTHON "python" CACHE STRING
    "Python interpreter for the generator checks run by RESAMPLER_TESTS (dsd_filter_design.py / resampler_bench --check-tables)")

if(RESAMPLER_TESTS)
    find_package(Threads REQUIRED)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    get_filename_component(RESAMPLER_TESTS_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)

    add_executable(resampler_tests
        resampler_cascade.cpp
        resampler_fft.cpp
        resampler_trig.cpp
        resampler_minphase.cpp
        resampler_jni.cpp
        test/resampler_tests.cpp
    )

    # The host ISA options ride the cascade core's four sources.
    # set_source_files_properties is DIRECTORY-scoped and replaces the library-side property above: under RESAMPLER_TESTS=ON
    # the library's copies of these sources inherit it too, inert in production configures (which never set RESAMPLER_TESTS).
    set(RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS ${RESAMPLER_CASCADE_COMPILE_OPTIONS} ${VOX_DSD_MODULATOR_HOST_ISA_OPTIONS})
    set_source_files_properties(resampler_cascade.cpp resampler_fft.cpp resampler_trig.cpp resampler_minphase.cpp PROPERTIES
        COMPILE_OPTIONS "${RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS}"
    )

    target_include_directories(resampler_tests BEFORE PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}/test/jni_host
    )
    target_include_directories(resampler_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )

    target_compile_options(resampler_tests PRIVATE
        -Wall -Wextra -Werror -O2 -g
    )

    target_compile_definitions(resampler_tests PRIVATE
        RESAMPLER_TESTS_PYTHON="${RESAMPLER_TESTS_PYTHON}"
        RESAMPLER_TESTS_REPO_ROOT="${RESAMPLER_TESTS_REPO_ROOT}"
        RESAMPLER_TESTS_CPP_DIR="${CMAKE_CURRENT_SOURCE_DIR}"
    )

    target_link_libraries(resampler_tests
        GTest::gtest
        GTest::gtest_main
        Threads::Threads
    )

    enable_testing()
    include(GoogleTest)
    # The EXPECTED-RED witnesses (suites named ExpectedRed*) are RED by design until a cure lands, and the FREEZERS (suites named *Freezer*) and the scalar/vector PARITY check (ResamplerStrictParity; driven by run_strict.py parity) only run
    # under their environment variables; ctest registers everything but them (TEST_FILTER, CMake >= 3.22), so a default run has no skips. The witnesses run alone with
    # the target resampler_claim below (resampler_tests --gtest_filter=*ExpectedRed*).
    gtest_discover_tests(resampler_tests DISCOVERY_TIMEOUT 120 TEST_FILTER -*ExpectedRed*:*Freezer*:ResamplerStrictParity.*)
    # THE CLAIM GATE (not part of ctest): the claim is licensed only by this target GREEN on the final tree.
    add_custom_target(resampler_claim
        COMMAND resampler_tests --gtest_filter=*ExpectedRed*
        DEPENDS resampler_tests
        USES_TERMINAL
        COMMENT "resampler_claim: every ExpectedRed witness (T1..T12) must be green")

    # The SCALAR TWIN (resampler_cascade.h "Scalar twin"): the same witness built with -DRESAMPLER_CASCADE_SCALAR, which forces the
    # scalar polyphase and halfband inner loops. It runs ResamplerGoldens only: the committed goldens are the host-scalar basis, so
    # scalar == vector is pinned by BOTH binaries reproducing the same 1088 vectors bit for bit (the vector build above runs the
    # same test under gtest_discover_tests). The source properties above are directory-scoped, so this target's cascade sources carry
    # the same per-source options; the macro is target-wide and read only by resampler_cascade.cpp.
    add_executable(resampler_tests_scalar
        resampler_cascade.cpp
        resampler_fft.cpp
        resampler_trig.cpp
        resampler_minphase.cpp
        resampler_jni.cpp
        test/resampler_tests.cpp
    )
    target_include_directories(resampler_tests_scalar BEFORE PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/test/jni_host)
    target_include_directories(resampler_tests_scalar PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_compile_options(resampler_tests_scalar PRIVATE -Wall -Wextra -Werror -O2 -g)
    target_compile_definitions(resampler_tests_scalar PRIVATE
        RESAMPLER_CASCADE_SCALAR
        RESAMPLER_TESTS_PYTHON="${RESAMPLER_TESTS_PYTHON}"
        RESAMPLER_TESTS_REPO_ROOT="${RESAMPLER_TESTS_REPO_ROOT}"
        RESAMPLER_TESTS_CPP_DIR="${CMAKE_CURRENT_SOURCE_DIR}"
    )
    target_link_libraries(resampler_tests_scalar GTest::gtest GTest::gtest_main Threads::Threads)
    add_test(NAME resampler_goldens_scalar_twin COMMAND resampler_tests_scalar --gtest_filter=ResamplerGoldens.*)
endif()

# --- Parametric EQ witness (host-only) ---
# Gated on EQUAL_DEPTH_TESTS=ON. Never included in production Android builds. The production eq_processor.cpp (float64 DF-II-T; fir_synthesis.cpp,
# convolver.cpp as they ship; resampler_fft.cpp and resampler_trig.cpp for the transform and every transcendental) driven through the test/jni_host stubs by
# test/equal_depth_tests.cpp. TWO targets: equal_depth_tests (the vector build, all suites) and equal_depth_tests_scalar (-DEQUAL_DEPTH_SCALAR, the
# scalar twin, EqualDepthGoldens.* only: vector == scalar is pinned by BOTH binaries reproducing the same committed digests).
# eq_processor.cpp, convolver.cpp and fir_synthesis.cpp carry RESAMPLER_CASCADE_COMPILE_OPTIONS plus the host ISA options (-mfma -mavx2 on
# x86_64) (inline; the property is directory-scoped and names exactly those three, so both test options may be ON in one configure).
#   cmake -DEQUAL_DEPTH_TESTS=ON -DCMAKE_BUILD_TYPE=Release -S <this dir> -B build-ed-host
#   cmake --build build-ed-host --target equal_depth_tests equal_depth_tests_scalar
# -DEQUAL_DEPTH_TESTS_PYTHON=<interpreter> names the Python that runs the scipy peer (default `python`; numpy + scipy).
option(EQUAL_DEPTH_TESTS "Build the parametric-EQ float64 witness gtest (host only)" OFF)
set(EQUAL_DEPTH_TESTS_PYTHON "python" CACHE STRING
    "Python interpreter for the scipy peer run by EQUAL_DEPTH_TESTS (tools/resampler_bench/equal_depth_peer.py)")

if(EQUAL_DEPTH_TESTS)
    find_package(Threads REQUIRED)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    get_filename_component(EQUAL_DEPTH_TESTS_REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)

    # The host ISA options ride the three sources: the cascade flag site plus VOX_DSD_MODULATOR_HOST_ISA_OPTIONS, spelled inline (no second
    # RESAMPLER_CASCADE_HOST_COMPILE_OPTIONS definition: the Furnace's engine-flags pin reads every such line).
    set_source_files_properties(eq_processor.cpp convolver.cpp fir_synthesis.cpp PROPERTIES
        COMPILE_OPTIONS "${RESAMPLER_CASCADE_COMPILE_OPTIONS};${VOX_DSD_MODULATOR_HOST_ISA_OPTIONS}"
    )

    set(EQUAL_DEPTH_TEST_SOURCES
        eq_processor.cpp
        fir_synthesis.cpp
        convolver.cpp
        resampler_fft.cpp
        resampler_trig.cpp
        test/equal_depth_tests.cpp
    )
    foreach(ED_TARGET equal_depth_tests equal_depth_tests_scalar)
        add_executable(${ED_TARGET} ${EQUAL_DEPTH_TEST_SOURCES})
        target_include_directories(${ED_TARGET} BEFORE PRIVATE ${CMAKE_CURRENT_SOURCE_DIR}/test/jni_host)
        target_include_directories(${ED_TARGET} PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
        target_compile_options(${ED_TARGET} PRIVATE -O2 -g)
        target_compile_definitions(${ED_TARGET} PRIVATE
            EQUAL_DEPTH_TESTS_PYTHON="${EQUAL_DEPTH_TESTS_PYTHON}"
            EQUAL_DEPTH_TESTS_REPO_ROOT="${EQUAL_DEPTH_TESTS_REPO_ROOT}"
            EQUAL_DEPTH_TESTS_CPP_DIR="${CMAKE_CURRENT_SOURCE_DIR}"
        )
        target_link_libraries(${ED_TARGET} GTest::gtest GTest::gtest_main Threads::Threads)
    endforeach()
    # -Wall -Wextra -Werror on the TEST translation unit only (the shipped convolver.cpp / fir_synthesis.cpp keep their production flags).
    set_source_files_properties(test/equal_depth_tests.cpp PROPERTIES COMPILE_OPTIONS "-Wall;-Wextra;-Werror;-ffp-contract=off")
    # The scalar twin: -DEQUAL_DEPTH_SCALAR forces the scalar kernel for stereo too (read by eq_processor.cpp and convolver.cpp: both compile their vector kernels out).
    target_compile_definitions(equal_depth_tests_scalar PRIVATE EQUAL_DEPTH_SCALAR)

    enable_testing()
    include(GoogleTest)
    # EqualDepthFreezer.* only runs under EQUAL_DEPTH_EMIT_GOLDENS; ctest registers everything but it.
    gtest_discover_tests(equal_depth_tests DISCOVERY_TIMEOUT 120 TEST_FILTER -EqualDepthFreezer.*)
    add_test(NAME equal_depth_goldens_scalar_twin COMMAND equal_depth_tests_scalar --gtest_filter=EqualDepthGoldens.*)
endif()

# --- Patient Teardown ordering-invariant tests (host-only) ---
# Mechanical witness for the regime-break
# teardown ordering invariant (no FreeIsoUrbSlot before the matching reap; free ==
# reaped + retired; OUT *and* feedback; wedge -> retain). Built over an EXTRACTED
# PURE SEQUENCER (teardown_sequencer.h) so the proof stays out of the ioctl path.
# Never included in production Android builds.
#
# Build + run on host (Linux/macOS/WSL/MSYS) with:
#   cmake -DPATIENT_TEARDOWN_TESTS=ON -DPATIENT_TEARDOWN_SANITIZERS=ON \
#         -DCMAKE_BUILD_TYPE=Debug -DCMAKE_CXX_STANDARD=20 -S . -B build-pt
#   cmake --build build-pt
#   ctest --test-dir build-pt --output-on-failure
#
# Two targets are built:
#   patient_teardown_tests           — the REAL sequencer; MUST PASS.
#   patient_teardown_tests_inverted  — the deliberately-wrong (free-before-reap)
#                                      sequencer; registered WILL_FAIL in CTest so
#                                      the suite proves the assertions + ASAN are
#                                      load-bearing (a test that can't fail proves
#                                      nothing). Built ONLY when sanitizers are on,
#                                      since the FAIL it demonstrates is the ASAN UAF.
option(PATIENT_TEARDOWN_TESTS      "Build Patient Teardown ordering tests (host only)" OFF)
option(PATIENT_TEARDOWN_SANITIZERS "Enable ASAN+UBSAN on patient teardown tests"        OFF)

if(PATIENT_TEARDOWN_TESTS)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    enable_testing()
    include(GoogleTest)

    # --- The real sequencer: MUST PASS ---
    add_executable(patient_teardown_tests
        test/patient_teardown_tests.cpp
    )
    target_include_directories(patient_teardown_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )
    target_compile_options(patient_teardown_tests PRIVATE
        -Wall -Wextra -Werror -O0 -g
    )
    if(PATIENT_TEARDOWN_SANITIZERS)
        target_compile_options(patient_teardown_tests PRIVATE
            -fsanitize=address,undefined -fno-omit-frame-pointer)
        target_link_options(patient_teardown_tests PRIVATE
            -fsanitize=address,undefined)
    endif()
    target_link_libraries(patient_teardown_tests GTest::gtest GTest::gtest_main)
    gtest_discover_tests(patient_teardown_tests)

    # --- The inverted (deliberately-wrong) sequencer: MUST FAIL (FAIL-proof) ---
    # Only meaningful under sanitizers — the demonstrated failure includes the ASAN
    # use-after-free from the kernel writeback into a prematurely-freed slot.
    if(PATIENT_TEARDOWN_SANITIZERS)
        add_executable(patient_teardown_tests_inverted
            test/patient_teardown_tests.cpp
        )
        target_include_directories(patient_teardown_tests_inverted PRIVATE
            ${CMAKE_CURRENT_SOURCE_DIR}
        )
        target_compile_definitions(patient_teardown_tests_inverted PRIVATE
            PATIENT_TEARDOWN_INVERTED)
        target_compile_options(patient_teardown_tests_inverted PRIVATE
            -Wall -Wextra -O0 -g
            -fsanitize=address,undefined -fno-omit-frame-pointer)
        target_link_options(patient_teardown_tests_inverted PRIVATE
            -fsanitize=address,undefined)
        target_link_libraries(patient_teardown_tests_inverted
            GTest::gtest GTest::gtest_main)
        # Register as a single CTest case expected to FAIL (non-zero exit from the
        # assertion failures and/or the ASAN abort). WILL_FAIL inverts the verdict:
        # CTest reports this case as "passed" only when the binary FAILS.
        add_test(NAME patient_teardown_inverted_must_fail
                 COMMAND patient_teardown_tests_inverted)
        set_tests_properties(patient_teardown_inverted_must_fail
            PROPERTIES WILL_FAIL TRUE
                       ENVIRONMENT "ASAN_OPTIONS=abort_on_error=1")
    endif()
endif()


# --- AAudio sink unit tests (host-only) ---
# Gated on AAUDIO_SINK_TESTS=ON. Never included in production Android builds.
# Exercises device-independent logic: ring sizing table, latency formula,
# SPSC ring wraparound/zero-fill/flush, watchdog FSM state machine.
# AAudio C API calls are absent (host has no NDK); the test file compiles with
# -DVOX_AAUDIO_HOST_TEST which stubs the AAudio types in aaudio_sink.h.
#
# Build on host (Linux/macOS/Windows) with:
#   cmake -S app/src/main/cpp -B <builddir> \
#         -DAAUDIO_SINK_TESTS=ON -DCMAKE_BUILD_TYPE=Debug \
#         -DCMAKE_CXX_STANDARD=20
#   cmake --build <builddir> --target aaudio_sink_tests
#   <builddir>/aaudio_sink_tests
# Requires GTest (system install or auto-fetched via FetchContent).
option(AAUDIO_SINK_TESTS      "Build AAudio sink unit tests (host only)" OFF)
option(AAUDIO_SINK_SANITIZERS "Enable ASAN+UBSAN on aaudio_sink_tests"   OFF)

if(AAUDIO_SINK_TESTS)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    add_executable(aaudio_sink_tests
        # Device-independent units compiled with host stub for AAudio types.
        aaudio_sink.cpp
        aaudio_sink_tests.cpp
        # aaudio_sink.cpp owns a luminous::Producer.
        luminous_ring.cpp
    )

    target_include_directories(aaudio_sink_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )

    target_compile_definitions(aaudio_sink_tests PRIVATE
        # Stubs out AAudio C API and android/log.h so the code compiles on host.
        VOX_AAUDIO_HOST_TEST
    )

    target_compile_options(aaudio_sink_tests PRIVATE
        -Wall -Wextra -Werror -O0 -g
    )

    if(AAUDIO_SINK_SANITIZERS)
        target_compile_options(aaudio_sink_tests PRIVATE
            -fsanitize=address,undefined
        )
        target_link_options(aaudio_sink_tests PRIVATE
            -fsanitize=address,undefined
        )
    endif()

    target_link_libraries(aaudio_sink_tests
        GTest::gtest
        GTest::gtest_main
    )

    include(GoogleTest)
    gtest_discover_tests(aaudio_sink_tests)
endif()

# --- Luminous ring witness gtest (host only) ---
# Gated on LUMINOUS_RING_TESTS=ON. Never included in production Android builds. This target only wires the test
# source (test/luminous_ring_tests.cpp). luminous_ring.cpp is host-compilable (no
# Android header). Build on the host with:
#   cmake -S app/src/main/cpp -B <builddir> -DLUMINOUS_RING_TESTS=ON -DCMAKE_BUILD_TYPE=Debug
#   cmake --build <builddir> --target luminous_ring_tests
option(LUMINOUS_RING_TESTS      "Build the Luminous ring witness gtest (host only)" OFF)
option(LUMINOUS_RING_SANITIZERS "Enable ASAN+UBSAN on luminous_ring_tests"          OFF)

if(LUMINOUS_RING_TESTS AND EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/test/luminous_ring_tests.cpp")
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()
    find_package(Threads REQUIRED)

    add_executable(luminous_ring_tests
        luminous_ring.cpp
        test/luminous_ring_tests.cpp
        test/luminous_ring_binding.cpp
        test/luminous_ring_seqlock_tests.cpp
        test/luminous_ring_placement_tests.cpp
        test/luminous_dsd_tests.cpp
    )
    target_include_directories(luminous_ring_tests PRIVATE ${CMAKE_CURRENT_SOURCE_DIR})
    target_compile_options(luminous_ring_tests PRIVATE -Wall -Wextra -Werror -O1 -g)
    if(LUMINOUS_RING_SANITIZERS)
        target_compile_options(luminous_ring_tests PRIVATE -fsanitize=address,undefined)
        target_link_options(luminous_ring_tests PRIVATE -fsanitize=address,undefined)
    endif()
    target_link_libraries(luminous_ring_tests GTest::gtest GTest::gtest_main Threads::Threads)
    include(GoogleTest)
    gtest_discover_tests(luminous_ring_tests DISCOVERY_TIMEOUT 120)
endif()

# --- taglib complete-tag round-trip gtest (on-device) ---
# Gated on TAGLIB_ROUNDTRIP_TESTS=ON. Never included in production Android
# builds. Exercises `voxtaglib::CaptureCompleteTag`/`WriteTag` directly (no
# JNI/JVM) against real files for every KEPT format (MP3/FLAC/Ogg Vorbis/
# M4A/WavPack) — see taglib/tests/taglib_roundtrip_tests.cpp's own header
# for the exact methodology (stamp via taglib's own API -> capture -> write
# to a fresh copy -> re-capture -> assert byte-identical blobs + an
# independent taglib-API cross-check of the known values).
#
# Build (NDK cross-compile):
#   cmake -S app/src/main/cpp -B <builddir> -G Ninja \
#         -DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake \
#         -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
#         -DANDROID_STL=c++_static \
#         -DTAGLIB_ROUNDTRIP_TESTS=ON -DCMAKE_BUILD_TYPE=Debug \
#         -DCMAKE_CXX_STANDARD=20
#   cmake --build <builddir> --target taglib_roundtrip_tests
#   adb push <builddir>/taglib_roundtrip_tests /data/local/tmp/
#   adb push app/src/main/cpp/taglib/tests/fixtures /data/local/tmp/taglib_fixtures
#   adb shell /data/local/tmp/taglib_roundtrip_tests
option(TAGLIB_ROUNDTRIP_TESTS "Build taglib complete-tag round-trip gtest (on-device)" OFF)

if(TAGLIB_ROUNDTRIP_TESTS)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    add_executable(taglib_roundtrip_tests
        taglib/taglib_native_bridge.cpp
        taglib/tests/taglib_roundtrip_tests.cpp
    )

    target_include_directories(taglib_roundtrip_tests PRIVATE
        ${TAGLIB_UPSTREAM}
        ${TAGLIB_UPSTREAM}/toolkit
        ${TAGLIB_UPSTREAM}/mpeg
        ${TAGLIB_UPSTREAM}/mpeg/id3v1
        ${TAGLIB_UPSTREAM}/mpeg/id3v2
        ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames
        ${TAGLIB_UPSTREAM}/ogg
        ${TAGLIB_UPSTREAM}/ogg/vorbis
        ${TAGLIB_UPSTREAM}/ogg/flac
        ${TAGLIB_UPSTREAM}/ogg/speex
        ${TAGLIB_UPSTREAM}/ogg/opus
        ${TAGLIB_UPSTREAM}/flac
        ${TAGLIB_UPSTREAM}/ape
        ${TAGLIB_UPSTREAM}/mpc
        ${TAGLIB_UPSTREAM}/wavpack
        ${TAGLIB_UPSTREAM}/mp4
        ${TAGLIB_KYANT_WRAPPER}
    )

    target_compile_definitions(taglib_roundtrip_tests PRIVATE
        TAGLIB_STATIC
    )

    target_compile_options(taglib_roundtrip_tests PRIVATE
        -Wall -Wextra -O0 -g
    )

    target_link_libraries(taglib_roundtrip_tests
        log
        z
        vox_taglib_core
        GTest::gtest
        GTest::gtest_main
    )

    include(GoogleTest)
endif()

# --- taglib field-level MERGE gtest (on-device) ---
# Gated on TAGLIB_MERGE_TESTS=ON. Never included in production Android
# builds. Exercises voxtaglib::MergeTagBlobs directly (no JNI/JVM) against
# real files for every KEPT format (MP3/FLAC/M4A/WavPack) — see
# taglib/tests/taglib_merge_tests.cpp's own header for the exact
# methodology, plus a cross-TagKind-refusal test and a truncated/hostile-
# blob test. Shares the same fixtures directory as taglib_roundtrip_tests
# (see that target's own build recipe comment above).
#
# Build (NDK cross-compile):
#   cmake -S app/src/main/cpp -B <builddir> -G Ninja \
#         -DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake \
#         -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
#         -DANDROID_STL=c++_static \
#         -DTAGLIB_MERGE_TESTS=ON -DCMAKE_BUILD_TYPE=Debug \
#         -DCMAKE_CXX_STANDARD=20
#   cmake --build <builddir> --target taglib_merge_tests
#   adb push <builddir>/taglib_merge_tests /data/local/tmp/
#   adb push app/src/main/cpp/taglib/tests/fixtures /data/local/tmp/taglib_fixtures
#   adb shell /data/local/tmp/taglib_merge_tests
option(TAGLIB_MERGE_TESTS "Build taglib field-level merge gtest (on-device)" OFF)

if(TAGLIB_MERGE_TESTS)
    # Guard against a double FetchContent_Declare/find_package if this
    # option is turned on ALONGSIDE TAGLIB_ROUNDTRIP_TESTS in the same
    # configure — GTest::gtest already exists as a target in that case.
    if(NOT TARGET GTest::gtest)
        find_package(GTest QUIET)
        if(NOT GTest_FOUND)
            include(FetchContent)
            FetchContent_Declare(
                googletest
                URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
                DOWNLOAD_EXTRACT_TIMESTAMP TRUE
            )
            set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
            set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
            FetchContent_MakeAvailable(googletest)
        endif()
    endif()

    add_executable(taglib_merge_tests
        taglib/taglib_native_bridge.cpp
        taglib/tests/taglib_merge_tests.cpp
    )

    target_include_directories(taglib_merge_tests PRIVATE
        ${TAGLIB_UPSTREAM}
        ${TAGLIB_UPSTREAM}/toolkit
        ${TAGLIB_UPSTREAM}/mpeg
        ${TAGLIB_UPSTREAM}/mpeg/id3v1
        ${TAGLIB_UPSTREAM}/mpeg/id3v2
        ${TAGLIB_UPSTREAM}/mpeg/id3v2/frames
        ${TAGLIB_UPSTREAM}/ogg
        ${TAGLIB_UPSTREAM}/ogg/vorbis
        ${TAGLIB_UPSTREAM}/ogg/flac
        ${TAGLIB_UPSTREAM}/ogg/speex
        ${TAGLIB_UPSTREAM}/ogg/opus
        ${TAGLIB_UPSTREAM}/flac
        ${TAGLIB_UPSTREAM}/ape
        ${TAGLIB_UPSTREAM}/mpc
        ${TAGLIB_UPSTREAM}/wavpack
        ${TAGLIB_UPSTREAM}/mp4
        ${TAGLIB_KYANT_WRAPPER}
    )

    target_compile_definitions(taglib_merge_tests PRIVATE
        TAGLIB_STATIC
    )

    target_compile_options(taglib_merge_tests PRIVATE
        -Wall -Wextra -O0 -g
    )

    target_link_libraries(taglib_merge_tests
        log
        z
        vox_taglib_core
        GTest::gtest
        GTest::gtest_main
    )

    include(GoogleTest)
endif()

# --- FFmpeg demux-payload-checksum gtest (on-device) ---
# Gated on FFMPEG_WITNESS_TESTS=ON. Never included in production Android
# builds. Exercises `voxmachina::ffmpeg::ComputeAudioPayloadChecksum`
# directly (no JNI/JVM) against the SAME fixtures as the taglib gtests —
# see test/ffmpeg_witness_tests.cpp's own header for the exact methodology
# (stable-across-tag-rewrite / differs-on-corruption / fails-on-undemuxable).
# Only built when the prebuilt FFmpeg .so set is present (same guard as the
# production voxmachina_ffmpeg target above) and links vox_taglib_core
# ONLY to stamp fixtures with TagLib's own generic FileRef API for the
# tag-rewrite test — this target does NOT touch the taglib write-back
# bridge (`taglib/taglib_native_bridge.*`).
#
# Build (NDK cross-compile):
#   cmake -S app/src/main/cpp -B <builddir> -G Ninja \
#         -DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake \
#         -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-29 \
#         -DANDROID_STL=c++_static \
#         -DFFMPEG_WITNESS_TESTS=ON -DCMAKE_BUILD_TYPE=Debug \
#         -DCMAKE_CXX_STANDARD=20
#   cmake --build <builddir> --target ffmpeg_witness_tests
#   adb push <builddir>/ffmpeg_witness_tests /data/local/tmp/
#   adb push app/src/main/cpp/taglib/tests/fixtures /data/local/tmp/taglib_fixtures
#   adb shell /data/local/tmp/ffmpeg_witness_tests
option(FFMPEG_WITNESS_TESTS "Build FFmpeg demux-payload-checksum gtest (on-device)" OFF)

if(FFMPEG_WITNESS_TESTS AND EXISTS "${FFMPEG_JNILIB_DIR}/libavformat.so")
    if(NOT TARGET GTest::gtest)
        find_package(GTest QUIET)
        if(NOT GTest_FOUND)
            include(FetchContent)
            FetchContent_Declare(
                googletest
                URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
                DOWNLOAD_EXTRACT_TIMESTAMP TRUE
            )
            set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
            set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
            FetchContent_MakeAvailable(googletest)
        endif()
    endif()

    add_executable(ffmpeg_witness_tests
        third_party/codecs/ffmpeg/wrapper/ffmpeg_payload_witness.cpp
        test/ffmpeg_witness_tests.cpp
    )

    target_include_directories(ffmpeg_witness_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/third_party/codecs/ffmpeg/include
        ${TAGLIB_UPSTREAM}
        ${TAGLIB_UPSTREAM}/toolkit
        ${TAGLIB_KYANT_WRAPPER}
    )

    target_compile_definitions(ffmpeg_witness_tests PRIVATE
        TAGLIB_STATIC
    )

    target_compile_options(ffmpeg_witness_tests PRIVATE
        -Wall -Wextra -Werror -O0 -g
    )

    target_link_libraries(ffmpeg_witness_tests
        log
        z
        vox_taglib_core
        ${FFMPEG_JNILIB_DIR}/libavformat.so
        ${FFMPEG_JNILIB_DIR}/libavcodec.so
        ${FFMPEG_JNILIB_DIR}/libavutil.so
        GTest::gtest
        GTest::gtest_main
    )

    # $ORIGIN rpath so the prebuilt FFmpeg .so trio resolves when pushed
    # alongside the test binary at /data/local/tmp — the adb-push recipe
    # above does not install into a linker-namespace-visible system path.
    # Set via CMake's own RPATH properties (NOT a raw -Wl,-rpath,$ORIGIN
    # link flag routed through target_link_options — the Ninja generator's
    # own "$" variable-expansion syntax mangles an unescaped literal
    # "$ORIGIN" passed that way; CMake's RPATH machinery escapes it
    # correctly for whichever generator is active).
    set_target_properties(ffmpeg_witness_tests PROPERTIES
        BUILD_RPATH_USE_ORIGIN TRUE
        BUILD_RPATH "\$ORIGIN"
    )

    include(GoogleTest)
endif()

# --- FFmpeg decoder wrapper gtest (on-device) ---
# Gated on FFMPEG_DECODER_WITNESS_TESTS=ON. Never included in production builds.
# Compiles the production FfmpegDecoderWrapper and drives it directly (no JNI, no
# JVM) against real files pushed to the device, beside FFmpeg's own decode of the
# same files. Build and run: see test/ffmpeg_decoder_witness_tests.cpp's header.
option(FFMPEG_DECODER_WITNESS_TESTS "Build the FFmpeg decoder wrapper gtest (on-device)" OFF)

if(FFMPEG_DECODER_WITNESS_TESTS AND EXISTS "${FFMPEG_JNILIB_DIR}/libavformat.so")
    if(NOT TARGET GTest::gtest)
        find_package(GTest QUIET)
        if(NOT GTest_FOUND)
            include(FetchContent)
            FetchContent_Declare(
                googletest
                URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
                DOWNLOAD_EXTRACT_TIMESTAMP TRUE
            )
            set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
            set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
            FetchContent_MakeAvailable(googletest)
        endif()
    endif()

    add_executable(ffmpeg_decoder_witness_tests
        third_party/codecs/ffmpeg/wrapper/ffmpeg_decoder_wrapper.cpp
        third_party/codecs/ffmpeg/wrapper/ffmpeg_payload_witness.cpp
        third_party/codecs/util/replay_gain_parser.cpp
        test/ffmpeg_decoder_witness_tests.cpp
    )

    target_include_directories(ffmpeg_decoder_witness_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/third_party/codecs/ffmpeg/include
        ${CMAKE_CURRENT_SOURCE_DIR}/third_party/codecs/util
    )

    target_compile_options(ffmpeg_decoder_witness_tests PRIVATE -O0 -g)

    target_link_libraries(ffmpeg_decoder_witness_tests
        log
        ${FFMPEG_JNILIB_DIR}/libavformat.so
        ${FFMPEG_JNILIB_DIR}/libavcodec.so
        ${FFMPEG_JNILIB_DIR}/libavutil.so
        ${FFMPEG_JNILIB_DIR}/libswresample.so
        GTest::gtest
        GTest::gtest_main
    )

    # The FFmpeg .so files are pushed beside the binary at /data/local/tmp/fdw; the emulator's
    # arm64 translation does not honour LD_LIBRARY_PATH, so the path is written into the binary.
    target_link_options(ffmpeg_decoder_witness_tests PRIVATE -Wl,-rpath,/data/local/tmp/fdw)
endif()

# --- USB ISO integrity gtest (on-device) ---
# Gated on INTEGRITY_TEST_HARNESS_ENABLED, defined exclusively for this
# target. Recompiles usb_iso_transport.cpp with its macro-gated
# TestHarness_* block unlocked (mirrors the gain_spike/dop_spike
# harness-recompile pattern) so the gtest binary calls the REAL production
# statics (UpdateLChannelCrc/UpdateRChannelCrc, ApplyGain, FlushReservoir,
# BumpIntegrityGenerationOnly) in-process — no JNI, no JVM, no USB device
# required. This is an ANDROID-only target (usb_iso_transport.cpp includes
# linux/usb/ch9.h + linux/usbdevice_fs.h and android/log.h) — cross-compile
# with the NDK toolchain and run on-device via adb.
#
# Build (NDK cross-compile, per the reference doc):
#   cmake -S app/src/main/cpp -B <builddir> -G Ninja \
#         -DCMAKE_TOOLCHAIN_FILE=<ndk>/build/cmake/android.toolchain.cmake \
#         -DANDROID_ABI=<abi> -DANDROID_PLATFORM=android-29 \
#         -DANDROID_STL=c++_static \
#         -DUSB_ISO_INTEGRITY_TESTS=ON -DCMAKE_BUILD_TYPE=Debug \
#         -DFETCHCONTENT_SOURCE_DIR_GOOGLETEST=<path-to-googletest-1.14.0>
#   cmake --build <builddir> --target usb_iso_integrity_tests
#   adb push <builddir>/usb_iso_integrity_tests /data/local/tmp/
#   adb shell /data/local/tmp/usb_iso_integrity_tests
option(USB_ISO_INTEGRITY_TESTS "Build USB ISO integrity gtest (on-device)" OFF)

if(USB_ISO_INTEGRITY_TESTS)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    add_executable(usb_iso_integrity_tests
        usb_iso_transport.cpp
        luminous_ring.cpp   # the USB worker's Luminous tap
        test/usb_iso_integrity_tests.cpp
    )

    target_include_directories(usb_iso_integrity_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )

    target_compile_definitions(usb_iso_integrity_tests PRIVATE
        INTEGRITY_TEST_HARNESS_ENABLED
    )

    target_compile_options(usb_iso_integrity_tests PRIVATE
        -Wall -Wextra -O0 -g
    )

    target_link_libraries(usb_iso_integrity_tests
        log
        z
        GTest::gtest
        GTest::gtest_main
    )

    include(GoogleTest)
    gtest_discover_tests(usb_iso_integrity_tests)

    # Capture-stream pacing tests. This target does not link usb_iso_transport.cpp: its test source
    # includes it (with the harness macro) so the tests reach the transport's file-static functions
    # and state by their real names. Same NDK cross-compile and on-device run as above.
    add_executable(usb_iso_answering_tests
        luminous_ring.cpp   # the USB worker's Luminous tap
        test/usb_iso_answering_tests.cpp
    )
    target_include_directories(usb_iso_answering_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
        ${CMAKE_CURRENT_SOURCE_DIR}/test
    )
    target_compile_options(usb_iso_answering_tests PRIVATE -Wall -Wextra -O0 -g)
    target_link_libraries(usb_iso_answering_tests
        log
        z
        GTest::gtest
        GTest::gtest_main
    )
endif()

# --- FFT correctness spike (debug-only) ---
# Exposes a single JNI entry runAllExperiments() that validates fft_real.cpp
# against the double-precision resampler_fft::RealFft as its golden reference (resampler_fft.cpp
# needs resampler_trig.cpp, and both carry RESAMPLER_CASCADE_COMPILE_OPTIONS here too, the property being directory-scoped). The
# production library no longer links fft_real.cpp (the convolver rides RealFft); this spike is its only
# consumer, and its experiment 6 runs the production double convolver through the float entry. Never
# built for release; only loaded by an instrumented test in androidTest/. Compiles fft_real.cpp and the reference a second time
# into its own SHARED library so it has zero coupling to the main transport library's symbol visibility.
#
# Gate uses STREQUAL for exact match — "Release" and "RelWithDebInfo" MUST NOT
# match, only a literal "Debug" build type.
if(CMAKE_BUILD_TYPE STREQUAL "Debug")

add_library(fft_spike SHARED
    fft_real.cpp
    resampler_fft.cpp
    resampler_trig.cpp
    convolver.cpp
    fir_synthesis.cpp
    spikes/fft_real_spike.cpp
)

target_include_directories(fft_spike PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_link_libraries(fft_spike
    log
)

endif()

# --- Gain path test harness (debug-only, WL-FC2) ---
# Re-compiles usb_iso_transport.cpp with GAIN_TEST_HARNESS_ENABLED defined,
# which unlocks the nativeApplyGainForTest JNI entry point inside that file.
# This entry point calls the real ApplyGain() with explicit configuration
# parameters so the instrumented tests in androidTest/ can exercise every
# (subslotSize, gainShiftBits, gain-state) combination without a live USB
# session.
#
# seal_check.cpp is intentionally excluded: test builds are not signed with
# the production certificate, so the fingerprint check would fail. The gain
# harness has no dependency on seal_check whatsoever.
#
# Gated on Debug build type, matching the fft_spike pattern. Never ships in
# release APKs.
if(CMAKE_BUILD_TYPE STREQUAL "Debug")

add_library(gain_spike SHARED
    usb_iso_transport.cpp
    luminous_ring.cpp   # the USB worker's Luminous tap
)

target_include_directories(gain_spike PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_definitions(gain_spike PRIVATE
    GAIN_TEST_HARNESS_ENABLED
)

target_link_libraries(gain_spike
    log
    z
)

endif()

# --- DoP packing test harness (debug-only) ---
# Re-compiles usb_iso_transport.cpp with DOP_TEST_HARNESS_ENABLED defined,
# which unlocks the nativePackDsdToDopForTest JNI entry point inside that
# file. This entry point calls the real static PackDsdToDop() with explicit
# raw-DSD input and marker-parity seed so the instrumented tests in
# androidTest/ can exercise the actual production DoP packer — S24_3LE wire
# layout, marker alternation, and bit-reversal — without a live USB session.
#
# seal_check.cpp is intentionally excluded: test builds are not signed with
# the production certificate, so the fingerprint check would fail. The DoP
# harness has no dependency on seal_check whatsoever.
#
# Gated on Debug build type, matching the gain_spike/fft_spike pattern. Never
# ships in release APKs.
if(CMAKE_BUILD_TYPE STREQUAL "Debug")

add_library(dop_spike SHARED
    usb_iso_transport.cpp
    luminous_ring.cpp   # the USB worker's Luminous tap
)

target_include_directories(dop_spike PRIVATE
    ${CMAKE_CURRENT_SOURCE_DIR}
)

target_compile_definitions(dop_spike PRIVATE
    DOP_TEST_HARNESS_ENABLED
)

target_link_libraries(dop_spike
    log
    z
)

endif()


# --- SET_INTERFACE retry witness (host-only) ---
# Gated on SET_INTERFACE_RETRY_TESTS=ON. Never included in production Android builds.
# set_interface_retry.h is header-only and free of Linux/USB headers (the ioctl and the sleep are injected), so
# ONE translation unit (test/set_interface_retry_tests.cpp) builds and runs on the host.
#   cmake -S app/src/main/cpp -B <builddir> -DSET_INTERFACE_RETRY_TESTS=ON -DCMAKE_BUILD_TYPE=Debug -DCMAKE_CXX_STANDARD=20
#   cmake --build <builddir> --target set_interface_retry_tests
#   ctest --test-dir <builddir> --output-on-failure
option(SET_INTERFACE_RETRY_TESTS "Build the SET_INTERFACE retry witness gtest (host only)" OFF)

if(SET_INTERFACE_RETRY_TESTS)
    find_package(GTest QUIET)
    if(NOT GTest_FOUND)
        include(FetchContent)
        FetchContent_Declare(
            googletest
            URL https://github.com/google/googletest/archive/v1.14.0.tar.gz
            DOWNLOAD_EXTRACT_TIMESTAMP TRUE
        )
        set(INSTALL_GTEST OFF CACHE BOOL "" FORCE)
        set(BUILD_GMOCK   OFF CACHE BOOL "" FORCE)
        FetchContent_MakeAvailable(googletest)
    endif()

    enable_testing()
    include(GoogleTest)

    add_executable(set_interface_retry_tests
        test/set_interface_retry_tests.cpp
    )
    target_include_directories(set_interface_retry_tests PRIVATE
        ${CMAKE_CURRENT_SOURCE_DIR}
    )
    target_compile_options(set_interface_retry_tests PRIVATE
        -Wall -Wextra -Werror -O0 -g
    )
    target_link_libraries(set_interface_retry_tests GTest::gtest GTest::gtest_main)
    gtest_discover_tests(set_interface_retry_tests)
endif()
