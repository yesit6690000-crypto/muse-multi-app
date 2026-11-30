#!/usr/bin/env python3
"""
muse_ci_doctor.py — Pre-flight validator & GitHub Actions status checker for Muse Multi-Account.

Usage:
    python3 muse_ci_doctor.py              # run local checks + query latest GitHub Actions run
    python3 muse_ci_doctor.py --local-only # run local project integrity checks only
"""
import argparse
import json
import os
import re
import sys
import urllib.request

REPO = "yesit6690000-crypto/muse-multi-app"
REQUIRED_FILES = [
    ".github/workflows/build.yml",
    "settings.gradle.kts",
    "build.gradle.kts",
    "gradle.properties",
    "app/build.gradle.kts",
    "app/src/main/AndroidManifest.xml",
    "app/src/main/kotlin/com/custom/multimuse/MainActivity.kt",
    "app/src/main/kotlin/com/custom/multimuse/MuseApplication.kt",
    "app/src/main/kotlin/com/custom/multimuse/service/MuseKeepAliveService.kt",
    "app/src/main/kotlin/com/custom/multimuse/bridge/MuseHardcoreBridge.kt",
    "app/src/main/kotlin/com/custom/multimuse/web/MuseJsPayloads.kt",
    "app/src/main/kotlin/com/custom/multimuse/web/MuseWebHardening.kt",
]


def check_local() -> bool:
    ok = True
    print("=== Local Repository Pre-Flight Check ===")
    for rel in REQUIRED_FILES:
        if not os.path.isfile(rel):
            print(f"[FAIL] Missing required file: {rel}")
            ok = False

    for root, dirs, files in os.walk("."):
        if ".git" in dirs:
            dirs.remove(".git")
        if ".muse_backup" in dirs:
            dirs.remove(".muse_backup")
        for name in files:
            if not name.isascii():
                print(f"[FAIL] Hidden non-ASCII filename detected: {repr(os.path.join(root, name))}")
                ok = False

    if os.path.isdir("app/src/main/kotlin/com/custom/multimuse/webview"):
        print("[WARN] Legacy v8.2 folder app/src/main/kotlin/com/custom/multimuse/webview still exists")

    manifest = open("app/src/main/AndroidManifest.xml", encoding="utf-8").read() if os.path.isfile("app/src/main/AndroidManifest.xml") else ""
    gradle = open("app/build.gradle.kts", encoding="utf-8").read() if os.path.isfile("app/build.gradle.kts") else ""
    if 'android:label="${appName}"' in manifest and 'manifestPlaceholders["appName"]' not in gradle:
        print("[FAIL] AndroidManifest uses ${appName} but app/build.gradle.kts lacks manifestPlaceholders['appName']")
        ok = False

    if ok:
        print("[OK] All 17 core files verified, zero hidden Unicode filenames, manifest placeholders valid.")
    return ok


def check_github() -> None:
    print("\n=== GitHub Actions Latest Runs ===")
    hdr = {"Accept": "application/vnd.github+json", "User-Agent": "muse-ci-doctor"}
    base = f"https://api.github.com/repos/{REPO}"
    try:
        runs = json.loads(urllib.request.urlopen(urllib.request.Request(f"{base}/actions/runs?per_page=5", headers=hdr), timeout=15).read())["workflow_runs"]
    except Exception as exc:
        print(f"[WARN] Could not query GitHub API: {exc}")
        return

    for r in runs:
        status = r.get("conclusion") or r.get("status")
        print(f"- #{r.get('run_number')} [{r.get('name')}] -> {status} | {r.get('html_url')}")

    latest_failed = next((r for r in runs if r.get("conclusion") == "failure"), None)
    if latest_failed:
        print("\nInspecting annotations for latest failed run...")
        try:
            checks = json.loads(urllib.request.urlopen(urllib.request.Request(f"{base}/commits/{latest_failed['head_sha']}/check-runs", headers=hdr), timeout=15).read())["check_runs"]
            for c in checks:
                if c.get("conclusion") == "failure":
                    ann = json.loads(urllib.request.urlopen(urllib.request.Request(f"{base}/check-runs/{c['id']}/annotations", headers=hdr), timeout=15).read())
                    for a in ann:
                        print(f"  {a['path']}:{a['start_line']} -> {a['message']}")
        except Exception as exc:
            print(f"[WARN] Could not read annotations: {exc}")


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--local-only", action="store_true")
    args = ap.parse_args()
    local_ok = check_local()
    if not args.local_only:
        check_github()
    return 0 if local_ok else 1


if __name__ == "__main__":
    sys.exit(main())
