#!/usr/bin/env python3
"""Check and fetch official MicroG-RE releases from MorpheApp/MicroG-RE.

Usage:
  microg_re.py check <build-md>
      Prints the latest release tag to stdout if <build-md> does not already
      record it; prints nothing if up to date.

  microg_re.py fetch <build-dir> <build-md>
      Downloads the official MicroG-RE APK(s) (preferring arm64-v8a and
      armeabi-v7a builds with launcher icon) into <build-dir> and records
      the release tag in <build-md>.
"""

from __future__ import annotations

import json
import os
import re
import sys
import urllib.request
from pathlib import Path

MICROG_REPO = "MorpheApp/MicroG-RE"
API_URL = f"https://api.github.com/repos/{MICROG_REPO}/releases/latest"
MARKER_PREFIX = f"MicroG-RE: {MICROG_REPO}/"


def api_headers() -> dict[str, str]:
    headers = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "Morphe-Builds-CI",
    }
    token = os.environ.get("GITHUB_TOKEN") or os.environ.get("GH_TOKEN")
    if token:
        headers["Authorization"] = f"Bearer {token}"
    return headers


def fetch_latest_release() -> dict:
    req = urllib.request.Request(API_URL, headers=api_headers())
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def select_assets(assets: list[dict]) -> list[dict]:
    apks = [
        a
        for a in assets
        if a.get("name", "").lower().endswith(".apk")
        and "-hw" not in a.get("name", "").lower()
        and "noicon" not in a.get("name", "").lower()
    ]
    preferred_splits = [
        a
        for a in apks
        if "-icon-" in a["name"].lower()
        and ("arm64-v8a" in a["name"].lower() or "armeabi-v7a" in a["name"].lower())
    ]
    if preferred_splits:
        return sorted(preferred_splits, key=lambda a: a["name"])

    universal = [
        a
        for a in apks
        if not any(
            abi in a["name"].lower()
            for abi in ("arm64-v8a", "armeabi-v7a", "x86", "x86_64")
        )
    ]
    if universal:
        return [universal[0]]

    return apks[:2]


def download_file(url: str, dest: Path) -> None:
    req = urllib.request.Request(url, headers={"User-Agent": "Morphe-Builds-CI"})
    tmp = dest.with_suffix(dest.suffix + ".tmp")
    with urllib.request.urlopen(req, timeout=120) as resp, tmp.open("wb") as out:
        while True:
            chunk = resp.read(1024 * 1024)
            if not chunk:
                break
            out.write(chunk)
    tmp.replace(dest)


def record_marker(build_md: Path, tag: str) -> None:
    existing = build_md.read_text(encoding="utf-8") if build_md.is_file() else ""
    lines = [
        line
        for line in existing.splitlines()
        if not line.strip().startswith("MicroG-RE:")
    ]
    if lines and lines[-1].strip():
        lines.append("")
    lines.append(f"{MARKER_PREFIX}{tag}")
    build_md.write_text("\n".join(lines) + "\n", encoding="utf-8")


def cmd_check(build_md: Path) -> int:
    release = fetch_latest_release()
    tag = str(release.get("tag_name") or "").strip()
    if not tag:
        return 0
    if build_md.is_file():
        text = build_md.read_text(encoding="utf-8")
        pattern = re.compile(rf"^{re.escape(MARKER_PREFIX + tag)}\s*$", re.MULTILINE)
        if pattern.search(text):
            return 0
    print(tag)
    return 0


def cmd_fetch(build_dir: Path, build_md: Path) -> int:
    release = fetch_latest_release()
    tag = str(release.get("tag_name") or "").strip()
    if not tag:
        print("warning: MicroG-RE latest release has no tag", file=sys.stderr)
        return 1

    chosen = select_assets(release.get("assets", []))
    if not chosen:
        print(f"warning: no compatible APK assets found in {MICROG_REPO}@{tag}", file=sys.stderr)
        return 1

    build_dir.mkdir(parents=True, exist_ok=True)
    for asset in chosen:
        name = asset["name"]
        url = asset["browser_download_url"]
        dest = build_dir / name
        print(f"Downloading official MicroG-RE asset: {name}")
        download_file(url, dest)

    record_marker(build_md, tag)
    print(f"Recorded {MARKER_PREFIX}{tag} in {build_md}")
    return 0


def main() -> int:
    if len(sys.argv) < 3:
        print(__doc__)
        return 2

    action = sys.argv[1]
    if action == "check":
        return cmd_check(Path(sys.argv[2]))
    if action == "fetch" and len(sys.argv) >= 4:
        return cmd_fetch(Path(sys.argv[2]), Path(sys.argv[3]))

    print(__doc__)
    return 2


if __name__ == "__main__":
    raise SystemExit(main())
