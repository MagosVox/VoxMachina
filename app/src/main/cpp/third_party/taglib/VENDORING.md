# Vendoring record — `third_party/taglib/`

Vendored TagLib and its Android fd wrapper.
Mirrors the Chromaprint vendoring pattern
(`third_party/fingerprint/chromaprint/upstream/`) — checked-in flattened
source, not a live git submodule. We ship the source we compile.

## What's vendored, and from where

**`kyant_wrapper/`** — two files taken from the Kyant0 taglib Android
fork. **CORRECTED 2026-08-02:**
an earlier version of this record claimed this whole
directory was Apache-2.0. That is FALSE for the files actually vendored
here — see below.
- Repo: `https://github.com/Kyant0/taglib`
- Pin: release **`1.0.6`**, commit `957fd7c2794457a14c1484fa3e3b58382aca4202`
  (2026-04-15). This is also the `main` branch tip — no newer unreleased
  work exists.
- Files taken: `fileref_ext.h` / `fileref_ext.cpp` — a `TagLib::FileRef`
  variant constructible directly from an `IOStream*` (so a JNI bridge can
  hand it a `TagLib::FileStream(fd, ...)` without taglib's own
  filename-based `FileTypeResolver` guessing needing a real path — the fd
  is resolved to a synthetic path via `/proc/self/fd/N` for extension
  sniffing only, the same trick the fork's own `taglib.cpp`/`utils.h` use).
- **License of the two vendored files: NOT Apache-2.0.** `fileref_ext.h`
  and `fileref_ext.cpp` are themselves taglib-derived — each file's own
  header (copyright Scott Wheeler et al.) carries taglib's original
  **LGPL-2.1 / MPL-1.1 dual license**, exactly as the rest of `upstream/`
  does. Kyant0 authored the IOStream-constructible *variant* of taglib's
  own `fileref.cpp` resolver, but that variant remains a taglib
  derivative work under taglib's license terms, not a new Apache-2.0
  work — the fork's top-level `LICENSE` (Apache 2.0,
  `kyant_wrapper/LICENSE-APACHE-2.0.txt`, still vendored here for
  provenance/reference) covers the fork's OWN original code (its JNI
  glue, `taglib.cpp`, `utils.h`) — neither of which is vendored (below) —
  not these two files. Vox Machina elects **LGPL 2.1** for these two
  files, uniform with the rest of `upstream/` (see the Licenses-tab entry
  in `LicensesScreen.kt`, which folds `fileref_ext.h/.cpp` into the
  taglib LGPL entry, not a separate Apache entry).
  **Not vendored**: the fork's `taglib.cpp` (its own `com.kyant.taglib.*`
  JNI entry points) and `utils.h` (its `PropertyMap`-only JNI marshalling
  helpers) — **these two ARE Apache-2.0** (genuinely new code the fork
  authored, not a taglib derivative), and Vox Machina deliberately did
  NOT vendor them, writing its **own** JNI bridge
  (`../../taglib_native_bridge.cpp`) under its own package instead,
  because INV-3 requires a complete-tag capture that goes **beyond** the
  fork's `PropertyMap`/`complexProperties("PICTURE")` surface (raw ID3v2
  `frameListMap()`, Ogg `XiphComment` `fieldListMap()`, MP4 `itemMap()`,
  APE `itemMap()` — see that file's header for the full design note). The
  fork's own wrapper files were read in full during design (not blindly
  copied) to confirm the `savePropertyMap(fd,…)`/`savePictures(fd,…)`
  fd-based API shape is real — confirmed exactly.
  **Licenses-tab consequence:** the Kyant0 entry in `LicensesScreen.kt`
  is recast as a design-attribution credit only ("fd-based construction
  technique credited to Kyant0") — it must NOT read as a claim that an
  Apache-2.0 artifact is compiled into this app, because none is; the
  only two files vendored from that fork are both taglib-licensed.

**`upstream/`** — upstream taglib, **RE-PINNED** (see below).
- Repo: `https://github.com/taglib/taglib`
- Pin: release tag **`v2.3.1`** (2026-07-19) — the latest reachable
  stable tag at time of vendoring.
- License: **dual LGPL-2.1 / MPL-1.1** (`upstream/COPYING.LGPL`,
  `upstream/COPYING.MPL`, both vendored verbatim from the `v2.3.1` tag).
- **This is a DELIBERATE RE-PIN, not the fork's own pairing.** The
  Kyant0 fork's `.gitmodules` records `src/main/cpp/taglib` as a git
  submodule of `https://github.com/taglib/taglib.git` pinned to commit
  `1cbd910c3da4818e835ee6d6e467157366d5f1bb` — **at every fork tag
  including `1.0.6`/HEAD, not just an old one.** That commit is
  **unreachable / pruned from `taglib/taglib` as of 2026-08-02**,
  verified four independent ways:
  1. GitHub REST commits API (`/repos/taglib/taglib/commits/{sha}`) →
     `422 No commit found for SHA`.
  2. GitHub git-data commits API (`/repos/taglib/taglib/git/commits/{sha}`)
     → `404 Not Found`.
  3. A full, un-shallowed clone of `taglib/taglib` (3087 commits, all
     branches/tags) contains no such object (`git cat-file -t` fails).
  4. Software Heritage archive (which retains many GitHub objects past
     upstream GC) → `NotFoundExc`.

  Best-evidence root cause: the fork's `1.0.6` release (pushed
  2026-04-15) falls between taglib's `v2.2.1` (2026-03-07) and `v2.3`
  (2026-05-10) tags — consistent with the fork pinning to taglib's
  rolling `master` HEAD at release time rather than a stable tag; that
  historical `master` point has since been superseded (`v2.3.1`
  2026-07-19, +7 more commits) and the old point is no longer reachable.
  **Anyone attempting to build `Kyant0/taglib` 1.0.6 fresh via
  `git submodule update --init` today hits the identical failure — this
  is not an artifact of this build environment.**

  Resolution (2026-08-02): keep the Kyant0 wrapper at
  its released pin (`1.0.6`, above — the wrapper's own source is
  reachable and unaffected), and re-pin the *underlying* taglib to the
  latest reachable **stable, released** tag, `v2.3.1`, rather than an
  unpinnable rolling-dev commit or taglib's own unreleased `master` tip
  (a shipping app needs a released, reproducible tag). This is a
  supply-chain substitution to carry forward into the
  compiled-surface accounting and into whatever names the CVE-tracking
  owner for the pinned fork — the actual taglib
  code compiled into this APK is `v2.3.1`, not whatever pre-release
  `master` snapshot the fork vendor originally paired with `1.0.6`.

  **Compatibility check performed:** `kyant_wrapper/fileref_ext.h/.cpp`
  calls only long-stable public taglib API (`TagLib::FileRef` pattern,
  `TagLib::Tag`, `TagLib::PropertyMap`, `TagLib::File`,
  `TagLib::AudioProperties`, `IOStream`, `complexProperties()` /
  `setComplexProperties()`) — all present unchanged in `v2.3.1`. See
  `../../CMakeLists.txt`'s `vox_taglib_core` target comment block for the
  build-time proof (clean compile, no `-Wl,--no-undefined` violations).

  **CORRECTED 2026-08-02 — "no source edits
  needed" (the previous wording of this paragraph) was FALSE.** One real
  edit was required: `fileref_ext.cpp` unconditionally `#include`s every
  taglib format header (`aifffile.h`, `asffile.h`, `wavfile.h`,
  `dsffile.h`, `dsdifffile.h`, `matroskafile.h`) because the fork itself
  always builds every `WITH_*` option on. Vox Machina's cherry-picked
  tree never vendors those fenced-format sources at all (see "Excluded
  formats" below), so the file failed to compile until patched. **Scope
  of the patch: include-guard restoration ONLY, no logic change.** Each
  excluded-format `#include` and its corresponding dispatch branch in
  `detectByExtension`/`detectByContent` was wrapped in the SAME
  `#ifdef TAGLIB_WITH_*` guards stock upstream taglib's own `fileref.cpp`
  already uses (see that file's own inline comment at the patch site).
  Nothing else in the file was touched — no new logic, no altered
  behavior for any KEPT format.

  **Licensing consequence of this patch (LGPL 2.1 §2):** because
  `fileref_ext.cpp` is a taglib-derived LGPL/MPL file (see the
  `kyant_wrapper/` license correction above, not Apache-2.0), this edit
  is a **lawful LGPL-2.1 §2 modification** — permitted, but it carries
  its own **§6 source-availability obligation** for the modified file
  (folded into the same obligation the whole re-pinned `upstream/` tree
  already carries under the dynamic-`.so`-plus-notice election). The
  Licenses-tab taglib entry (`LicensesScreen.kt`) carries an explicit
  interim **written-offer** source-availability statement discharging
  this — "The complete corresponding source for the modified taglib
  library, including Vox Machina's patches, is available on request."
  The maintainer will choose the final delivery mechanism (public mirror vs.
  written offer) before the release that ships this code; the written offer is
  the safe interim discharge. Note that both the taglib and Kyant0
  `sourceUrl`s in the Licenses tab point at UNMODIFIED upstream repos and
  so do NOT by themselves discharge §6 for this patch — the written-offer
  statement is what actually discharges it.

**`upstream/3rdparty/utfcpp/`** — UTF8-CPP (header-only), taglib's own
pinned dependency (`toolkit/tstring.cpp` `#include <utf8.h>`).
- Repo: `https://github.com/nemtrif/utfcpp`
- Pin: `819011bb01628fe1aa2f1da9f2c842a48fd5680b` — the exact commit
  taglib `v2.3.1`'s own `.gitmodules` records for `3rdparty/utfcpp`.
  **Confirmed reachable** (unlike the taglib-fork submodule above) via
  the GitHub REST commits API.
- License: Boost Software License (`upstream/3rdparty/utfcpp/LICENSE`,
  vendored verbatim).

## Excluded formats — proof by absence, not by `#ifdef` alone

By the format fence ("compile IN `WITH_VORBIS`/`WITH_MP4`/`WITH_APE` +
MPEG(ID3); compile OUT RIFF/WAV/AIFF/DSF/DSDIFF/TrueAudio/etc."), the
following upstream taglib format directories were **never copied** into
`upstream/` at all (not merely `#ifdef`'d out — the source files
physically do not exist in this tree, so they cannot be built by
accident by a future CMake edit that forgets a guard):

`asf/`, `riff/` (incl. `riff/aiff/`, `riff/wav/`), `dsf/`, `dsdiff/`,
`mod/`, `s3m/`, `it/`, `xm/`, `shorten/`, `matroska/` (incl.
`matroska/ebml/`), `trueaudio/`.

`upstream/taglib_config.h` (hand-authored — see that file's own header
comment) additionally leaves `TAGLIB_WITH_ASF` / `_DSF` / `_MATROSKA` /
`_MOD` / `_RIFF` / `_SHORTEN` / `_TRUEAUDIO` undefined, which is what
keeps `fileref.cpp`'s format-dispatch switch and `tagutils.cpp` from
ever referencing the (absent) headers for those formats — belt-and-braces
with the physical absence above. `CMakeLists.txt`'s `vox_taglib_core`
target comment records the `nm`/symbol-grep proof that no RIFF/ASF/DSF/
Matroska/tracker-module/Shorten/TrueAudio symbol exists in the built
`.a`/`.so`.

## Kept formats — what's actually compiled

Core (unconditional in upstream taglib, no `WITH_*` flag): MPEG + ID3v1 +
ID3v2 (+ all ID3v2 frame classes).
`WITH_VORBIS`: Ogg container, Vorbis, FLAC (native + Ogg-FLAC), Speex,
Opus.
`WITH_APE`: APE tag, Musepack (MPC), **WavPack** (the format the
round-trip test list names).
`WITH_MP4`: MP4/M4A (iTunes-style atoms).
