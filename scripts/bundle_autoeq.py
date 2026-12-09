#!/usr/bin/env python3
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

"""
AutoEQ bundle generator.

Produces two binary assets from a ThePBone/AutoEqPackages release:
  app/src/main/assets/autoeq_index.bin   -- headphone/source name → byte offset table
  app/src/main/assets/autoeq_profiles.bin -- concatenated GraphicEQ profile text (UTF-8)

Lockfile  :  autoeq_bundle.lock  (tag + sha256 of archive.tar.gz)
Source    :  https://github.com/timschneeb/AutoEqPackages

Usage
-----
  # First-time initialisation (downloads archive, writes lockfile, generates assets):
  python scripts/bundle_autoeq.py --init --tag autoeq-2026-04-10

  # Refresh from locked tag (verify checksum, regenerate assets):
  python scripts/bundle_autoeq.py

  # Generate from a locally extracted archive directory (no download):
  python scripts/bundle_autoeq.py --local-dir /path/to/EQ

Fail conditions (non-zero exit)
--------------------------------
  - SHA-256 of downloaded archive does not match lockfile
  - Combined asset size exceeds 12 MB ceiling
  - No profiles extracted from archive

Binary format — autoeq_index.bin
----------------------------------
  [0..3]   magic       4 bytes   "AEQI"
  [4..7]   version     int32 LE  1
  [8..11]  count       int32 LE  N (number of entries)
  entries (sorted case-insensitively by headphone name, then by source):
    name_len   uint16 LE
    name       name_len bytes, UTF-8
    source_len uint16 LE
    source     source_len bytes, UTF-8
    offset     int64 LE   byte offset in autoeq_profiles.bin
    length     int32 LE   byte count of profile data in autoeq_profiles.bin

Binary format — autoeq_profiles.bin
-------------------------------------
  Raw concatenation of graphic.txt file contents, in index order.
  No delimiters. Access via (offset, length) from the index.
"""

import argparse
import hashlib
import io
import json
import os
import struct
import sys
import tarfile
import urllib.request
from pathlib import Path

REPO_OWNER     = "timschneeb"
REPO_NAME      = "AutoEqPackages"
ARCHIVE_ASSET  = "archive.tar.gz"
PROFILE_FILE   = "graphic.txt"
MAX_ASSET_BYTES = 12 * 1024 * 1024  # 12 MB ceiling
INDEX_MAGIC    = b"AEQI"
INDEX_VERSION  = 1

# These measurement sources are excluded from the bundled assets on licensing
# grounds. Their measurement data is commercially controlled and redistribution
# in a packaged product is not permitted without explicit authorisation.
#
#   crinacle      — all four rigs (~2 036 profiles). Actively commercial;
#                   redistribution of derived works explicitly restricted.
#   Rtings        — both rigs (~795 profiles). Commercial entity; measurement
#                   data is licensed, not freely redistributable.
#
# All other sources in the AutoEqPackages archive are community reviewers
# (Super Review, oratory1990, ToneDeafMonk, HypetheSonics, freeryder05, …)
# or defunct open databases (Innerfidelity, Headphone.com Legacy) whose data
# is broadly permissive for this use.
#
# Total excluded ≈ 2 831 of 8 848 profiles (~32 %). Retained ≈ 6 017.
EXCLUDED_SOURCES: set[str] = {
    # crinacle — four measurement rigs
    "crinacle on 711",
    "crinacle on GRAS 43AG-7",
    "crinacle on Bruel & Kjaer 4620",
    "crinacle on EARS + 711",
    # Rtings — two measurement rigs
    "Rtings on HMS II.3",
    "Rtings on Bruel & Kjaer 5128",
}

SCRIPT_DIR = Path(__file__).parent
REPO_ROOT  = SCRIPT_DIR.parent
LOCKFILE   = SCRIPT_DIR / "autoeq_bundle.lock"
ASSETS_DIR = REPO_ROOT / "app" / "src" / "main" / "assets"
INDEX_OUT  = ASSETS_DIR / "autoeq_index.bin"
PROFILES_OUT = ASSETS_DIR / "autoeq_profiles.bin"


def read_lockfile() -> dict:
    if not LOCKFILE.exists():
        sys.exit(f"[FAIL] Lockfile {LOCKFILE} not found. Run with --init to create it.")
    lock = {}
    for line in LOCKFILE.read_text().splitlines():
        line = line.strip()
        if "=" in line and not line.startswith("#"):
            k, _, v = line.partition("=")
            lock[k.strip()] = v.strip()
    return lock


def write_lockfile(tag: str, sha256: str) -> None:
    LOCKFILE.write_text(
        f"# AutoEQ bundle lockfile\n"
        f"#\n"
        f"# Governs: scripts/bundle_autoeq.py\n"
        f"# Assets : app/src/main/assets/autoeq_index.bin\n"
        f"#          app/src/main/assets/autoeq_profiles.bin\n"
        f"#\n"
        f"# Update procedure (before each Vox release):\n"
        f"#   1. Find the latest ThePBone/AutoEqPackages release tag at\n"
        f"#      https://github.com/timschneeb/AutoEqPackages/releases\n"
        f"#   2. Run: python scripts/bundle_autoeq.py --init --tag <new-tag>\n"
        f"#   3. Commit the updated lockfile + regenerated assets\n"
        f"#\n"
        f"tag={tag}\n"
        f"sha256={sha256}\n"
    )
    print(f"[lock] Written: tag={tag}  sha256={sha256[:16]}...")


def download_archive(tag: str) -> bytes:
    url = (
        f"https://github.com/{REPO_OWNER}/{REPO_NAME}/releases/download"
        f"/{tag}/{ARCHIVE_ASSET}"
    )
    print(f"[download] {url}")
    with urllib.request.urlopen(url, timeout=300) as r:
        data = r.read()
    print(f"[download] {len(data) / 1024 / 1024:.1f} MB received")
    return data


def sha256_of(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def verify_checksum(data: bytes, expected: str) -> None:
    actual = sha256_of(data)
    if actual != expected:
        sys.exit(
            f"[FAIL] SHA-256 mismatch!\n"
            f"  expected: {expected}\n"
            f"  actual  : {actual}\n"
            "The downloaded archive does not match the lockfile. "
            "Re-run with --init --tag to update the lockfile."
        )
    print(f"[verify] SHA-256 OK ({actual[:16]}...)")


def extract_profiles_from_bytes(archive_bytes: bytes) -> list[tuple[str, str, bytes]]:
    """Return list of (headphone_name, source, content_bytes), sorted by (name.lower(), source.lower())."""
    profiles = []
    with tarfile.open(fileobj=io.BytesIO(archive_bytes), mode="r:gz") as tf:
        for member in tf.getmembers():
            parts = Path(member.name).parts
            # Expected structure: {headphone}/{source}/graphic.txt
            if len(parts) == 3 and parts[2] == PROFILE_FILE:
                name, source = parts[0], parts[1]
                f = tf.extractfile(member)
                if f is not None:
                    if source in EXCLUDED_SOURCES:
                        continue
                    content = f.read()
                    profiles.append((name, source, content))
    profiles.sort(key=lambda x: (x[0].lower(), x[1].lower()))
    print(f"[extract] {len(profiles)} profiles from archive (excluded sources: {sorted(EXCLUDED_SOURCES)})")
    return profiles


def extract_profiles_from_dir(eq_dir: Path) -> list[tuple[str, str, bytes]]:
    """Return list of (headphone_name, source, content_bytes), sorted by (name.lower(), source.lower())."""
    profiles = []
    for name_dir in eq_dir.iterdir():
        if not name_dir.is_dir():
            continue
        for source_dir in name_dir.iterdir():
            if not source_dir.is_dir():
                continue
            profile_path = source_dir / PROFILE_FILE
            if profile_path.exists():
                if source_dir.name in EXCLUDED_SOURCES:
                    continue
                profiles.append((name_dir.name, source_dir.name, profile_path.read_bytes()))
    profiles.sort(key=lambda x: (x[0].lower(), x[1].lower()))
    print(f"[extract] {len(profiles)} profiles from {eq_dir} (excluded sources: {sorted(EXCLUDED_SOURCES)})")
    return profiles


def build_assets(profiles: list[tuple[str, str, bytes]]) -> tuple[bytes, bytes]:
    """Build (index_bytes, profiles_bytes). Raises on empty or over-ceiling."""
    if not profiles:
        sys.exit("[FAIL] No profiles extracted — cannot build assets.")

    profiles_buf = io.BytesIO()
    index_entries = []

    for name, source, content in profiles:
        offset = profiles_buf.tell()
        profiles_buf.write(content)
        index_entries.append((name, source, offset, len(content)))

    profiles_bytes = profiles_buf.getvalue()

    # Index binary
    idx_buf = io.BytesIO()
    idx_buf.write(INDEX_MAGIC)
    idx_buf.write(struct.pack("<i", INDEX_VERSION))
    idx_buf.write(struct.pack("<i", len(index_entries)))
    for name, source, offset, length in index_entries:
        name_b   = name.encode("utf-8")
        source_b = source.encode("utf-8")
        idx_buf.write(struct.pack("<H", len(name_b)))
        idx_buf.write(name_b)
        idx_buf.write(struct.pack("<H", len(source_b)))
        idx_buf.write(source_b)
        idx_buf.write(struct.pack("<q", offset))
        idx_buf.write(struct.pack("<i", length))
    index_bytes = idx_buf.getvalue()

    total = len(index_bytes) + len(profiles_bytes)
    print(
        f"[build] index={len(index_bytes)/1024:.1f} KB  "
        f"profiles={len(profiles_bytes)/1024/1024:.2f} MB  "
        f"total={total/1024/1024:.2f} MB"
    )
    if total > MAX_ASSET_BYTES:
        sys.exit(
            f"[FAIL] Combined asset size {total/1024/1024:.2f} MB exceeds "
            f"{MAX_ASSET_BYTES/1024/1024:.0f} MB ceiling."
        )
    return index_bytes, profiles_bytes


def write_assets(index_bytes: bytes, profiles_bytes: bytes) -> None:
    ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    INDEX_OUT.write_bytes(index_bytes)
    PROFILES_OUT.write_bytes(profiles_bytes)
    print(f"[write] {INDEX_OUT}")
    print(f"[write] {PROFILES_OUT}")


def main() -> None:
    parser = argparse.ArgumentParser(description="Generate AutoEQ binary bundle assets.")
    parser.add_argument("--init", action="store_true",
                        help="Download archive, write/update lockfile, generate assets.")
    parser.add_argument("--tag", default=None,
                        help="Release tag to pin (required with --init).")
    parser.add_argument("--local-dir", default=None, metavar="DIR",
                        help="Use a locally extracted archive directory instead of downloading.")
    args = parser.parse_args()

    ASSETS_DIR.mkdir(parents=True, exist_ok=True)

    if args.local_dir:
        # Local directory mode — no download, no lockfile check
        eq_dir = Path(args.local_dir)
        if not eq_dir.is_dir():
            sys.exit(f"[FAIL] --local-dir {eq_dir} is not a directory.")
        profiles = extract_profiles_from_dir(eq_dir)
        index_bytes, profiles_bytes = build_assets(profiles)
        write_assets(index_bytes, profiles_bytes)
        print("[done] Assets generated from local directory. Lockfile not updated.")
        return

    if args.init:
        if not args.tag:
            sys.exit("[FAIL] --init requires --tag <release-tag>.")
        data = download_archive(args.tag)
        sha256 = sha256_of(data)
        write_lockfile(args.tag, sha256)
        profiles = extract_profiles_from_bytes(data)
        index_bytes, profiles_bytes = build_assets(profiles)
        write_assets(index_bytes, profiles_bytes)
        print(f"[done] Bundle initialised from tag={args.tag}.")
        return

    # Normal refresh mode — read lockfile, download, verify, generate
    lock = read_lockfile()
    tag    = lock.get("tag")
    expected_sha256 = lock.get("sha256")
    if not tag or not expected_sha256:
        sys.exit("[FAIL] Lockfile missing 'tag' or 'sha256'. Re-run with --init.")
    data = download_archive(tag)
    verify_checksum(data, expected_sha256)
    profiles = extract_profiles_from_bytes(data)
    index_bytes, profiles_bytes = build_assets(profiles)
    write_assets(index_bytes, profiles_bytes)
    print(f"[done] Bundle refreshed from locked tag={tag}.")


if __name__ == "__main__":
    main()
