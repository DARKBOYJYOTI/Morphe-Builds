#!/usr/bin/env python3
"""Patch upstream MicroG-RE and patch-bundle sources to use a custom GmsCore vendor ID.

Usage:
  patch_vendor.py patch-microg <repo-dir> --vendor app.dbj
  patch_vendor.py patch-bundles <repo-dir> --vendor app.dbj --cert-sha256 <hex> --download-url <url>
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path


def patch_microg(repo_dir: Path, vendor: str) -> None:
    gradle = repo_dir / "build.gradle"
    if not gradle.is_file():
        raise FileNotFoundError(f"Missing {gradle}")

    text = gradle.read_text(encoding="utf-8")
    new_text, count = re.subn(
        r'ext\.basePackageName\s*=\s*"[^"]+"',
        f'ext.basePackageName = "{vendor}"',
        text,
    )
    if count == 0:
        raise RuntimeError("Could not find ext.basePackageName in MicroG-RE build.gradle")
    gradle.write_text(new_text, encoding="utf-8")
    print(f"Updated {gradle}: ext.basePackageName = \"{vendor}\"")

    gms_pkg = f"{vendor}.android.gms"

    # Keep AppPatcherDetector aware of the custom MicroG package name.
    for detector in repo_dir.rglob("AppPatcherDetector.kt"):
        d_text = detector.read_text(encoding="utf-8")
        if gms_pkg not in d_text and '"app.revanced.android.gms",' in d_text:
            d_text = d_text.replace(
                '"app.revanced.android.gms",',
                f'"app.revanced.android.gms",\n        "{gms_pkg}",',
                1,
            )
            detector.write_text(d_text, encoding="utf-8")
            print(f"Updated {detector}: added {gms_pkg} to BLACKLIST_PACKAGES")

    # Defensive replacement for any hardcoded app.revanced.android.gms in ForegroundServiceContext.
    for fsc in repo_dir.rglob("ForegroundServiceContext.java"):
        f_text = fsc.read_text(encoding="utf-8")
        if '"app.revanced.android.gms"' in f_text:
            fsc.write_text(
                f_text.replace('"app.revanced.android.gms"', f'"{gms_pkg}"'),
                encoding="utf-8",
            )
            print(f"Updated {fsc}: replaced hardcoded GMS package with {gms_pkg}")


def patch_bundles(repo_dir: Path, vendor: str, cert_sha256: str, download_url: str) -> None:
    vendor_hits = 0
    for kt_file in repo_dir.rglob("GmsCoreSupportPatch.kt"):
        text = kt_file.read_text(encoding="utf-8")
        new_text, count = re.subn(
            r'GMS_CORE_VENDOR_GROUP_ID\s*=\s*"[^"]+"',
            f'GMS_CORE_VENDOR_GROUP_ID = "{vendor}"',
            text,
        )
        if count > 0:
            vendor_hits += count
            if '"app.revanced.MICROG_PACKAGE_NAME"' in new_text:
                new_text = new_text.replace(
                    '"app.revanced.MICROG_PACKAGE_NAME"',
                    f'"{vendor}.MICROG_PACKAGE_NAME"',
                )
            kt_file.write_text(new_text, encoding="utf-8")
            print(f"Updated {kt_file}: GMS_CORE_VENDOR_GROUP_ID = \"{vendor}\"")

    if vendor_hits == 0:
        raise RuntimeError(f"Could not find GMS_CORE_VENDOR_GROUP_ID in {repo_dir}")

    cert_hex = cert_sha256.strip().lower()
    if not re.fullmatch(r"[0-9a-f]{64}", cert_hex):
        raise ValueError(f"Invalid SHA-256 certificate hex: {cert_sha256!r}")

    for java_file in repo_dir.rglob("GmsCoreSupportPatch.java"):
        text = java_file.read_text(encoding="utf-8")
        updated = False

        # Replace official MicroG signing certificate SHA-256 so patched apps trust our keystore.
        new_text, cert_count = re.subn(
            r'(OFFICIAL_MICROG_SIGNING_CERT_SHA256\s*=\s*")([0-9a-fA-F]{64})(")',
            rf"\g<1>{cert_hex}\g<3>",
            text,
        )
        if cert_count > 0:
            text = new_text
            updated = True
            print(f"Updated {java_file}: OFFICIAL_MICROG_SIGNING_CERT_SHA256")

        # Point the GmsCore download prompt to our repository releases page.
        new_text, dl_count = re.subn(
            r'case\s+"app\.revanced"\s*->\s*"[^"]+"',
            f'case "{vendor}" -> "{download_url}"',
            text,
        )
        if dl_count > 0:
            text = new_text
            updated = True
            print(f"Updated {java_file}: getGmsCoreDownload() -> {download_url}")

        if updated:
            java_file.write_text(text, encoding="utf-8")


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Patch upstream MicroG-RE and patch bundles.")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_mg = sub.add_parser("patch-microg")
    p_mg.add_argument("repo_dir", type=Path)
    p_mg.add_argument("--vendor", required=True)

    p_pb = sub.add_parser("patch-bundles")
    p_pb.add_argument("repo_dir", type=Path)
    p_pb.add_argument("--vendor", required=True)
    p_pb.add_argument("--cert-sha256", required=True)
    p_pb.add_argument("--download-url", required=True)

    args = parser.parse_args(argv)
    if args.cmd == "patch-microg":
        patch_microg(args.repo_dir, args.vendor)
    elif args.cmd == "patch-bundles":
        patch_bundles(args.repo_dir, args.vendor, args.cert_sha256, args.download_url)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
