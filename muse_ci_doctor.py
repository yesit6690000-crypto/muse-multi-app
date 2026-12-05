#!/usr/bin/env python3
"""
muse_ci_doctor.py — Senior-Grade Pre-Flight Static Analyzer & GitHub Actions Monitor for Muse v11 Pro.

Usage:
    python3 muse_ci_doctor.py                    # local checks + latest GitHub Actions runs
    python3 muse_ci_doctor.py --local-only       # local static integrity checks only
    python3 muse_ci_doctor.py --local-only --strict  # fail on warnings too (CI gate)
    python3 muse_ci_doctor.py --watch            # live-poll latest GitHub Actions run until finished
    python3 muse_ci_doctor.py --repo user/repo   # override GitHub repository slug
"""
import argparse
import json
import os
import re
import subprocess
import sys
import time
import urllib.error
import urllib.request
import xml.etree.ElementTree as ET

DEFAULT_REPO = "yesit6690000-crypto/muse-multi-app"

REQUIRED_CORE_FILES = [
    ".github/workflows/build.yml",
    "settings.gradle.kts",
    "build.gradle.kts",
    "gradle.properties",
    "app/build.gradle.kts",
    "app/proguard-rules.pro",
    "app/src/main/AndroidManifest.xml",
    "app/src/main/res/drawable/app_logo.xml",
    "app/src/main/res/xml/file_paths.xml",
    "app/src/main/kotlin/com/custom/multimuse/MainActivity.kt",
    "app/src/main/kotlin/com/custom/multimuse/MuseApplication.kt",
    "app/src/main/kotlin/com/custom/multimuse/service/MuseKeepAliveService.kt",
    "app/src/main/kotlin/com/custom/multimuse/bridge/MuseHardcoreBridge.kt",
    "app/src/main/kotlin/com/custom/multimuse/web/MuseJsPayloads.kt",
    "app/src/main/kotlin/com/custom/multimuse/web/MuseWebHardening.kt",
    "apply_muse_bundle.py",
    "MUSE_README.md",
]

V10_SYMBOL_INVARIANTS = {
    "app/src/main/kotlin/com/custom/multimuse/MainActivity.kt": [
        "showDownloadsManager",
        "showEngineSetupCard",
        "openOemAutostartSettings",
        "recoverTab",
        "TRIM_MEMORY_RUNNING_CRITICAL",
        "onDownloadSaved",
        "softHealSlot",
        "cleanReloadSlotKeepingDraft",
        "onHealthTelemetry",
    ],
    "app/src/main/kotlin/com/custom/multimuse/bridge/MuseHardcoreBridge.kt": [
        "executeWithRetry",
        "friendlyError",
        "onDownloadSaved",
        "StatFs",
        "reportHealthState",
    ],
    "app/src/main/kotlin/com/custom/multimuse/web/MuseJsPayloads.kt": [
        "__museSoftWake",
        "__museBackupDraft",
        "__museRefreshLayoutFix",
        "data-muse-split-fixed",
    ],
    "app/src/main/kotlin/com/custom/multimuse/service/MuseKeepAliveService.kt": [
        "ACTION_RECONNECT",
        "updateStatus",
        "postTimeoutAlert",
    ],
}

INVISIBLE_CHARS = ("\u200b", "\u200c", "\u200d", "\u2060", "\ufeff", "\u00ad")


def read_text(path: str) -> str:
    with open(path, "r", encoding="utf-8", errors="replace") as fh:
        return fh.read()


def check_kotlin_braces(src: str) -> list[str]:
    """String- and comment-aware delimiter balance check for Kotlin files."""
    errors = []
    stack = []
    pairs = {"{": "}", "(": ")", "[": "]"}
    closing = set(pairs.values())
    i = 0
    n = len(src)
    line = 1
    in_line_comment = False
    block_comment_depth = 0
    in_string = False
    in_raw_string = False
    in_char = False

    while i < n:
        ch = src[i]
        nxt = src[i + 1] if i + 1 < n else ""
        tri = src[i : i + 3]

        if ch == "\n":
            line += 1
            in_line_comment = False
            i += 1
            continue

        if in_line_comment:
            i += 1
            continue

        if block_comment_depth > 0:
            if ch == "/" and nxt == "*":
                block_comment_depth += 1
                i += 2
            elif ch == "*" and nxt == "/":
                block_comment_depth -= 1
                i += 2
            else:
                i += 1
            continue

        if in_raw_string:
            if tri == '"""':
                # Consume any extra trailing quotes belonging to the raw string
                end = i + 3
                while end < n and src[end] == '"':
                    end += 1
                in_raw_string = False
                i = end
            else:
                i += 1
            continue

        if in_string:
            if ch == "\\":
                i += 2
            elif ch == '"':
                in_string = False
                i += 1
            else:
                i += 1
            continue

        if in_char:
            if ch == "\\":
                i += 2
            elif ch == "'":
                in_char = False
                i += 1
            else:
                i += 1
            continue

        # Normal code state
        if ch == "/" and nxt == "/":
            in_line_comment = True
            i += 2
            continue
        if ch == "/" and nxt == "*":
            block_comment_depth = 1
            i += 2
            continue
        if tri == '"""':
            in_raw_string = True
            i += 3
            continue
        if ch == '"':
            in_string = True
            i += 1
            continue
        if ch == "'":
            in_char = True
            i += 1
            continue

        if ch in pairs:
            stack.append((ch, line))
        elif ch in closing:
            if not stack:
                errors.append(f"unmatched '{ch}' at line {line}")
            else:
                top_ch, top_line = stack.pop()
                if pairs[top_ch] != ch:
                    errors.append(
                        f"mismatched '{ch}' at line {line} (opened '{top_ch}' at line {top_line})"
                    )
        i += 1

    if stack:
        top_ch, top_line = stack[-1]
        errors.append(f"unclosed '{top_ch}' from line {top_line}")
    return errors


def check_local(strict: bool = False) -> bool:
    fails = []
    warns = []

    print("=== Muse v11 Pro — Local Repository Static Analysis ===")

    # 1. Required files
    for rel in REQUIRED_CORE_FILES:
        if not os.path.isfile(rel):
            fails.append(f"Missing required core file: {rel}")
        elif os.path.getsize(rel) == 0:
            fails.append(f"Core file is empty: {rel}")

    # 2. v10 feature invariants
    for rel, symbols in V10_SYMBOL_INVARIANTS.items():
        if os.path.isfile(rel):
            text = read_text(rel)
            for sym in symbols:
                if sym not in text:
                    fails.append(f"Expected v10 symbol '{sym}' missing in {rel}")

    # 3. Non-ASCII filenames & invisible Unicode inside build/CI files
    check_invisible_exts = (".kts", ".yml", ".yaml", ".sh", ".py", ".xml", ".properties")
    for root, dirs, files in os.walk("."):
        for skip in (".git", ".muse_backup", ".gradle", "build"):
            if skip in dirs:
                dirs.remove(skip)
        for name in files:
            full = os.path.join(root, name)
            if not name.isascii():
                fails.append(f"Hidden non-ASCII filename detected: {repr(full)}")
            if name.endswith(check_invisible_exts):
                content = read_text(full)
                for bad_ch in INVISIBLE_CHARS:
                    if bad_ch in content:
                        fails.append(f"Invisible Unicode char {repr(bad_ch)} inside {full}")
                        break

    # 4. Legacy conflicting directories
    for legacy in (
        "app/src/main/kotlin/com/custom/multimuse/webview",
        "app/src/main/java/com/muse/multi",
    ):
        if os.path.isdir(legacy):
            fails.append(f"Legacy conflicting source directory still exists: {legacy}")

    # 5. XML well-formedness check
    for root, dirs, files in os.walk("app/src/main"):
        for name in files:
            if name.endswith(".xml"):
                full = os.path.join(root, name)
                try:
                    ET.parse(full)
                except ET.ParseError as exc:
                    fails.append(f"Malformed XML in {full}: {exc}")

    # 6. Kotlin brace balance, package declarations, duplicate top-level types
    top_types = {}
    kt_root = "app/src/main/kotlin"
    if os.path.isdir(kt_root):
        for root, _, files in os.walk(kt_root):
            for name in files:
                if not name.endswith(".kt"):
                    continue
                full = os.path.join(root, name)
                text = read_text(full)
                if "package com.muse.multi" in text or "import com.muse.multi" in text:
                    fails.append(f"Forbidden legacy package reference in {full}")
                brace_errs = check_kotlin_braces(text)
                for err in brace_errs:
                    fails.append(f"Kotlin syntax/brace issue in {full}: {err}")
                pkg_m = re.search(r"^\s*package\s+([\w.]+)", text, re.MULTILINE)
                pkg = pkg_m.group(1) if pkg_m else ""
                for m in re.finditer(
                    r"^(?:public\s+|internal\s+)?(?:class|object|interface)\s+([A-Za-z_][A-Za-z0-9_]*)",
                    text,
                    re.MULTILINE,
                ):
                    fqn = f"{pkg}.{m.group(1)}"
                    if fqn in top_types:
                        fails.append(f"Duplicate Kotlin type '{fqn}' in {top_types[fqn]} and {full}")
                    top_types[fqn] = full

    # 7. Manifest / Gradle / CI consistency
    if os.path.isfile("app/src/main/AndroidManifest.xml") and os.path.isfile("app/build.gradle.kts"):
        manifest = read_text("app/src/main/AndroidManifest.xml")
        gradle = read_text("app/build.gradle.kts")
        if 'android:label="${appName}"' in manifest and 'manifestPlaceholders["appName"]' not in gradle:
            fails.append("AndroidManifest uses ${appName} but app/build.gradle.kts lacks manifestPlaceholders['appName']")
        if 'versionName = "11.0"' not in gradle:
            warns.append("app/build.gradle.kts versionName is not 11.0")
        if "MuseKeepAliveService" in manifest and not os.path.isfile(
            "app/src/main/kotlin/com/custom/multimuse/service/MuseKeepAliveService.kt"
        ):
            fails.append("Manifest declares MuseKeepAliveService but source file is missing")

    # 8. Git hygiene check
    if os.path.isfile(".gitignore"):
        gi = read_text(".gitignore")
        if ".muse_backup" not in gi:
            warns.append(".gitignore does not exclude .muse_backup/")
    else:
        warns.append("Missing .gitignore (.muse_backup/ or APKs could be committed accidentally)")

    for w in warns:
        print(f"[WARN] {w}")
    for f in fails:
        print(f"[FAIL] {f}")

    if not fails and (not strict or not warns):
        print(
            f"[OK] All {len(REQUIRED_CORE_FILES)} core v11 files, XML configs, Kotlin syntax/symbols, "
            "and repo hygiene passed."
        )
        return True
    if not fails and strict and warns:
        print("[FAIL] Strict mode failed due to warnings above.")
        return False
    return False


def detect_repo(explicit_repo: str | None) -> str:
    if explicit_repo:
        return explicit_repo.strip()
    try:
        url = subprocess.check_output(
            ["git", "remote", "get-url", "origin"],
            stderr=subprocess.DEVNULL,
            text=True,
        ).strip()
        m = re.search(r"github\.com[:/]([^/]+/[^/.]+?)(?:\.git)?$", url)
        if m:
            return m.group(1)
    except Exception:
        pass
    return DEFAULT_REPO


def resolve_github_token() -> str | None:
    for env_key in ("GITHUB_TOKEN", "GH_TOKEN"):
        val = os.environ.get(env_key, "").strip()
        if val:
            return val
    try:
        tok = subprocess.check_output(
            ["gh", "auth", "token"], stderr=subprocess.DEVNULL, text=True
        ).strip()
        if tok:
            return tok
    except Exception:
        pass
    return None


def gh_get_json(url: str, token: str | None):
    hdr = {
        "Accept": "application/vnd.github+json",
        "User-Agent": "muse-ci-doctor-v11-pro",
    }
    if token:
        hdr["Authorization"] = f"Bearer {token}"
    req = urllib.request.Request(url, headers=hdr)
    with urllib.request.urlopen(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


def check_github(repo: str, watch: bool = False) -> int:
    token = resolve_github_token()
    base = f"https://api.github.com/repos/{repo}"
    auth_label = "authenticated" if token else "unauthenticated"
    print(f"\n=== GitHub Actions ({repo}) [{auth_label}] ===")

    try:
        runs = gh_get_json(f"{base}/actions/runs?per_page=8", token).get("workflow_runs", [])
    except urllib.error.HTTPError as exc:
        print(f"[WARN] GitHub API HTTP {exc.code}: {exc.reason}")
        if exc.code in (401, 403, 404):
            print("       Tip: Set GITHUB_TOKEN or run 'gh auth login' for private repos / higher limits.")
        return 0
    except Exception as exc:
        print(f"[WARN] Could not query GitHub API: {exc}")
        return 0

    if not runs:
        print("No workflow runs found yet.")
        return 0

    for r in runs:
        state = r.get("conclusion") or r.get("status")
        sha = (r.get("head_sha") or "")[:7]
        print(
            f"- #{r.get('run_number')} [{r.get('name')}] ({r.get('head_branch')}@{sha}) "
            f"-> {state} | {r.get('html_url')}"
        )

    if watch:
        target = runs[0]
        run_id = target["id"]
        print(f"\nWatching latest run #{target.get('run_number')} ({target.get('name')})...")
        while True:
            cur = gh_get_json(f"{base}/actions/runs/{run_id}", token)
            status = cur.get("status")
            concl = cur.get("conclusion")
            print(f"  [{time.strftime('%H:%M:%S')}] status={status} conclusion={concl or '-'}")
            if status == "completed":
                if concl != "success":
                    inspect_annotations(base, cur["head_sha"], token)
                    return 1
                print(f"[OK] Workflow succeeded: {cur.get('html_url')}")
                return 0
            time.sleep(10)

    latest_failed = next((r for r in runs if r.get("conclusion") == "failure"), None)
    if latest_failed:
        inspect_annotations(base, latest_failed["head_sha"], token)
    return 0


def inspect_annotations(base: str, head_sha: str, token: str | None) -> None:
    print(f"\nInspecting failure annotations for commit {head_sha[:7]}...")
    try:
        checks = gh_get_json(f"{base}/commits/{head_sha}/check-runs", token).get("check_runs", [])
        found = False
        for c in checks:
            if c.get("conclusion") == "failure":
                ann = gh_get_json(f"{base}/check-runs/{c['id']}/annotations", token)
                for a in ann:
                    found = True
                    print(f"  {a.get('path')}:{a.get('start_line')} -> {a.get('message')}")
        if not found:
            print("  No inline annotations — download the failure build-reports artifact from Actions.")
    except Exception as exc:
        print(f"[WARN] Could not read annotations: {exc}")


def main() -> int:
    ap = argparse.ArgumentParser(description="Muse v11 Pro Pre-Flight Validator & CI Monitor")
    ap.add_argument("--local-only", action="store_true", help="Run local repository checks only")
    ap.add_argument("--strict", action="store_true", help="Treat warnings as failures")
    ap.add_argument("--watch", action="store_true", help="Poll latest GitHub Actions run until finished")
    ap.add_argument("--repo", default=None, help="Override GitHub repo (owner/name)")
    args = ap.parse_args()

    local_ok = check_local(strict=args.strict)
    if not local_ok:
        return 1
    if not args.local_only:
        repo = detect_repo(args.repo)
        return check_github(repo, watch=args.watch)
    return 0


if __name__ == "__main__":
    sys.exit(main())
