#!/usr/bin/env python3
"""Patch upstream MicroG-RE and patch-bundle sources for custom app.dbj.* builds.

Usage:
  patch_vendor.py patch-microg <repo-dir> --vendor app.dbj --repo DARKBOYJYOTI/Morphe-Builds
  patch_vendor.py patch-bundles <repo-dir> --vendor app.dbj --cert-sha256 <hex> --repo DARKBOYJYOTI/Morphe-Builds
"""

from __future__ import annotations

import argparse
import re
import sys
from pathlib import Path


def build_app_updater_java(manifest_url: str) -> str:
    """Return a self-contained, zero-permission in-app update checker method."""
    return f'''
    private static final String DBJ_MANIFEST_URL = "{manifest_url}";
    private static final long DBJ_UPDATE_CHECK_INTERVAL_MS = 12L * 60L * 60L * 1000L;

    private static void dbjCheckForAppUpdate(final android.app.Activity activity) {{
        if (activity == null) return;
        try {{
            final android.content.Context appCtx = activity.getApplicationContext();
            final android.content.SharedPreferences prefs =
                    appCtx.getSharedPreferences("dbj_app_updater", android.content.Context.MODE_PRIVATE);
            final long now = System.currentTimeMillis();
            final long lastCheck = prefs.getLong("last_check_ms", 0L);
            if (now >= lastCheck && (now - lastCheck) < DBJ_UPDATE_CHECK_INTERVAL_MS) {{
                return;
            }}
            prefs.edit().putLong("last_check_ms", now).apply();

            final String pkgName = appCtx.getPackageName();
            final android.content.pm.PackageInfo pInfo =
                    appCtx.getPackageManager().getPackageInfo(pkgName, 0);
            final String installedVer = pInfo.versionName != null ? pInfo.versionName : "";
            final long installedCode = android.os.Build.VERSION.SDK_INT >= 28
                    ? pInfo.getLongVersionCode()
                    : pInfo.versionCode;

            final java.lang.ref.WeakReference<android.app.Activity> actRef =
                    new java.lang.ref.WeakReference<>(activity);

            new Thread(() -> {{
                java.net.HttpURLConnection conn = null;
                try {{
                    conn = (java.net.HttpURLConnection) new java.net.URL(DBJ_MANIFEST_URL).openConnection();
                    conn.setConnectTimeout(10000);
                    conn.setReadTimeout(10000);
                    conn.setRequestProperty("User-Agent", "Morphe-Builds-InApp-Updater");
                    if (conn.getResponseCode() != 200) return;

                    java.io.BufferedReader br = new java.io.BufferedReader(
                            new java.io.InputStreamReader(conn.getInputStream(), "UTF-8"));
                    StringBuilder sb = new StringBuilder();
                    String line;
                    while ((line = br.readLine()) != null) sb.append(line);
                    br.close();

                    org.json.JSONObject root = new org.json.JSONObject(sb.toString());
                    final String repo = root.optString("repo", "");
                    final String releaseTag = root.optString("release", "");
                    org.json.JSONArray assets = root.optJSONArray("assets");
                    if (assets == null || repo.isEmpty() || releaseTag.isEmpty()) return;

                    String[] deviceAbis = android.os.Build.SUPPORTED_ABIS;
                    org.json.JSONObject best = null;
                    int bestRank = Integer.MAX_VALUE;
                    for (int i = 0; i < assets.length(); i++) {{
                        org.json.JSONObject a = assets.optJSONObject(i);
                        if (a == null) continue;
                        if (!pkgName.equals(a.optString("package"))) continue;
                        org.json.JSONArray abisArr = a.optJSONArray("abis");
                        int rank = 100;
                        if (abisArr == null || abisArr.length() == 0) {{
                            rank = 50;
                        }} else if (deviceAbis != null) {{
                            for (int j = 0; j < deviceAbis.length; j++) {{
                                for (int k = 0; k < abisArr.length(); k++) {{
                                    if (deviceAbis[j].equalsIgnoreCase(abisArr.optString(k))) {{
                                        if (j < rank) rank = j;
                                    }}
                                }}
                            }}
                        }}
                        if (rank < bestRank) {{
                            bestRank = rank;
                            best = a;
                        }}
                    }}
                    if (best == null || bestRank == 100) return;

                    final String fileName = best.optString("file", "");
                    if (fileName.isEmpty()) return;
                    final String remoteVer = best.optString("versionName", "");
                    final long remoteCode = best.optLong("versionCode", 0L);
                    final String downloadUrl =
                            "https://github.com/" + repo + "/releases/download/" + releaseTag + "/" + fileName;

                    boolean newer = false;
                    if (!remoteVer.isEmpty() && !installedVer.isEmpty()) {{
                        newer = dbjCompareVersions(remoteVer, installedVer) > 0;
                    }}
                    if (!newer && remoteCode > 0L && installedCode > 0L && remoteCode > installedCode) {{
                        newer = true;
                    }}
                    if (!newer) return;

                    final android.app.Activity uiAct = actRef.get();
                    if (uiAct == null || uiAct.isFinishing() || uiAct.isDestroyed()) return;
                    final String displayVer = remoteVer.isEmpty() ? String.valueOf(remoteCode) : remoteVer;
                    uiAct.runOnUiThread(() -> {{
                        if (uiAct.isFinishing() || uiAct.isDestroyed()) return;
                        try {{
                            new android.app.AlertDialog.Builder(uiAct)
                                    .setTitle("Update available")
                                    .setMessage("Version " + displayVer + " is available (installed: " + installedVer + "). Download the APK to install.")
                                    .setPositiveButton("Download", (d, w) -> {{
                                        try {{
                                            android.content.Intent i = new android.content.Intent(
                                                    android.content.Intent.ACTION_VIEW,
                                                    android.net.Uri.parse(downloadUrl));
                                            i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                                            uiAct.startActivity(i);
                                        }} catch (Throwable ignored) {{}}
                                    }})
                                    .setNegativeButton("Later", null)
                                    .show();
                        }} catch (Throwable ignored) {{}}
                    }});
                }} catch (Throwable ignored) {{
                }} finally {{
                    if (conn != null) conn.disconnect();
                }}
            }}, "dbj-update-check").start();
        }} catch (Throwable ignored) {{}}
    }}

    private static int dbjCompareVersions(String a, String b) {{
        String[] pa = a.replaceAll("[^0-9.]", "").split("\\\\.");
        String[] pb = b.replaceAll("[^0-9.]", "").split("\\\\.");
        int len = Math.max(pa.length, pb.length);
        for (int i = 0; i < len; i++) {{
            int va = (i < pa.length && !pa[i].isEmpty()) ? Integer.parseInt(pa[i]) : 0;
            int vb = (i < pb.length && !pb[i].isEmpty()) ? Integer.parseInt(pb[i]) : 0;
            if (va != vb) return Integer.compare(va, vb);
        }}
        return 0;
    }}
'''


def patch_microg(repo_dir: Path, vendor: str, repo: str) -> None:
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
    microg_json_url = f"https://raw.githubusercontent.com/{repo}/update/microg-release.json"
    releases_latest_url = f"https://github.com/{repo}/releases/latest"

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

    # Point MicroG-RE's built-in self-updater and icon/noicon switcher to our repository.
    updater_hits = 0
    for updater in repo_dir.rglob("AppUpdater.kt"):
        u_text = updater.read_text(encoding="utf-8")
        orig = u_text
        u_text = re.sub(
            r'private const val RELEASE_JSON_URL\s*=\s*"[^"]+"',
            f'private const val RELEASE_JSON_URL = "{microg_json_url}"',
            u_text,
        )
        u_text = re.sub(
            r'private const val WEBSITE_DOWNLOAD_URL\s*=\s*"[^"]+"',
            f'private const val WEBSITE_DOWNLOAD_URL = "{releases_latest_url}"',
            u_text,
        )
        u_text = u_text.replace(
            'https://github.com/MorpheApp/MicroG-RE/releases/download/$tag/',
            f'https://github.com/{repo}/releases/latest/download/',
        )
        u_text = u_text.replace(
            'https://github.com/MorpheApp/MicroG-RE/releases/latest/download/',
            f'https://github.com/{repo}/releases/latest/download/',
        )
        if u_text != orig:
            updater.write_text(u_text, encoding="utf-8")
            updater_hits += 1
            print(f"Updated {updater}: pointed self-updater & icon/noicon URLs to {repo}")

    if updater_hits == 0:
        raise RuntimeError(f"Could not find/patch AppUpdater.kt in {repo_dir}")


def patch_bundles(repo_dir: Path, vendor: str, cert_sha256: str, repo: str) -> None:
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
            # Ensure Android 11+ package visibility (<queries>) includes our custom GmsCore package.
            pot_query = 'queries.appendChild("package") { setAttribute("android:name", "app.morphe.pot.helper") }'
            gms_query = 'queries.appendChild("package") { setAttribute("android:name", "$GMS_CORE_VENDOR_GROUP_ID.android.gms") }'
            if pot_query in new_text and gms_query not in new_text:
                new_text = new_text.replace(
                    pot_query,
                    f"{pot_query}\n                    {gms_query}",
                    1,
                )
                print(f"Updated {kt_file}: added {vendor}.android.gms to AndroidManifest <queries>")
            kt_file.write_text(new_text, encoding="utf-8")
            print(f"Updated {kt_file}: GMS_CORE_VENDOR_GROUP_ID = \"{vendor}\"")

    if vendor_hits == 0:
        raise RuntimeError(f"Could not find GMS_CORE_VENDOR_GROUP_ID in {repo_dir}")

    cert_hex = cert_sha256.strip().lower()
    if not re.fullmatch(r"[0-9a-f]{64}", cert_hex):
        raise ValueError(f"Invalid SHA-256 certificate hex: {cert_sha256!r}")

    download_url = f"https://github.com/{repo}/releases/latest"
    microg_json_url = f"https://raw.githubusercontent.com/{repo}/update/microg-release.json"
    manifest_url = f"https://raw.githubusercontent.com/{repo}/update/manifest.json"
    updater_java = build_app_updater_java(manifest_url)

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

        # Point YouTube/YT Music's MicroG update check to our microg-release.json.
        new_text, mg_url_count = re.subn(
            r'https://raw\.githubusercontent\.com/MorpheApp/MicroG-RE/main/app-release\.json',
            microg_json_url,
            text,
        )
        if mg_url_count > 0:
            text = new_text
            updated = True
            print(f"Updated {java_file}: MICROG_LATEST_RELEASE_URL -> {microg_json_url}")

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

        # Inject lightweight zero-permission in-app update checker into checkGmsCore(Activity).
        if "dbjCheckForAppUpdate" not in text:
            m = re.search(r'public\s+static\s+void\s+checkGmsCore\s*\(\s*Activity\s+(\w+)\s*\)\s*\{', text)
            if m:
                param = m.group(1)
                insert_pos = m.end()
                text = (
                    text[:insert_pos]
                    + f"\n        dbjCheckForAppUpdate({param});"
                    + text[insert_pos:]
                )
                last_brace = text.rfind("}")
                if last_brace != -1:
                    text = text[:last_brace] + updater_java + "\n}\n"
                    updated = True
                    print(f"Injected lightweight in-app update checker into {java_file}")

        if updated:
            java_file.write_text(text, encoding="utf-8")


def main(argv: list[str]) -> int:
    parser = argparse.ArgumentParser(description="Patch upstream MicroG-RE and patch bundles.")
    sub = parser.add_subparsers(dest="cmd", required=True)

    p_mg = sub.add_parser("patch-microg")
    p_mg.add_argument("repo_dir", type=Path)
    p_mg.add_argument("--vendor", required=True)
    p_mg.add_argument("--repo", required=True)

    p_pb = sub.add_parser("patch-bundles")
    p_pb.add_argument("repo_dir", type=Path)
    p_pb.add_argument("--vendor", required=True)
    p_pb.add_argument("--cert-sha256", required=True)
    p_pb.add_argument("--repo", required=True)

    args = parser.parse_args(argv)
    if args.cmd == "patch-microg":
        patch_microg(args.repo_dir, args.vendor, args.repo)
    elif args.cmd == "patch-bundles":
        patch_bundles(args.repo_dir, args.vendor, args.cert_sha256, args.repo)
    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
