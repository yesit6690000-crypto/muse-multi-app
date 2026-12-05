#!/usr/bin/env python3
"""
apply_muse_bundle.py — safely unpack a Muse JSON bundle into a project folder.

Usage:
    python3 apply_muse_bundle.py muse-multi-app-merged-v11-pro.json            # apply to current folder
    python3 apply_muse_bundle.py muse-multi-app-merged-v11-pro.json ./MyApp    # apply to another folder
    python3 apply_muse_bundle.py muse-multi-app-merged-v11-pro.json --dry-run  # show what would change

Safety:
  * refuses absolute paths and ".." traversal
  * verifies total_files matches the files actually present
  * backs up every file it overwrites into .muse_backup/<timestamp>/
  * moves the legacy fix-pack folder (app/src/main/java/com/muse/multi) and the old patcher out of the way,
    because those files used a different package and would break or bloat the build
"""
import argparse
import json
import os
import shutil
import sys
import time

LEGACY_PATHS = [
    "app/src/main/java/com/muse/multi",
    "apply_muse_patch.py",
]


def is_safe(rel: str) -> bool:
    if not rel or os.path.isabs(rel) or rel.startswith(("/", "\\")):
        return False
    parts = rel.replace("\\", "/").split("/")
    return all(p not in ("", "..") for p in parts) and ":" not in parts[0]


def main() -> int:
    ap = argparse.ArgumentParser(description="Apply a Muse JSON bundle to a project folder")
    ap.add_argument("bundle")
    ap.add_argument("target", nargs="?", default=".")
    ap.add_argument("--dry-run", action="store_true")
    args = ap.parse_args()

    try:
        with open(args.bundle, "r", encoding="utf-8") as fh:
            data = json.load(fh)
    except Exception as exc:  # noqa: BLE001
        print("Cannot read bundle:", exc)
        return 2

    files = data.get("files")
    if not isinstance(files, dict) or not files:
        print("Bundle has no 'files' object")
        return 2
    declared = data.get("total_files")
    if declared is not None and declared != len(files):
        print("Bundle says %s files but contains %d — refusing to apply a damaged bundle" % (declared, len(files)))
        return 2

    bad = [p for p in files if not is_safe(p)]
    if bad:
        print("Unsafe paths in bundle, aborting:", bad)
        return 2

    root = os.path.abspath(args.target)
    stamp = time.strftime("%Y%m%d-%H%M%S")
    backup_root = os.path.join(root, ".muse_backup", stamp)
    written = skipped = backed = 0

    print("Project :", data.get("project", "?"))
    print("Version :", data.get("version", "?"))
    print("Target  :", root)
    print("Files   :", len(files))

    for legacy in LEGACY_PATHS:
        src = os.path.join(root, legacy)
        if os.path.exists(src):
            dst = os.path.join(backup_root, "legacy", legacy)
            print(("[dry] would move legacy " if args.dry_run else "moving legacy ") + legacy)
            if not args.dry_run:
                os.makedirs(os.path.dirname(dst), exist_ok=True)
                shutil.move(src, dst)

    for rel, content in files.items():
        dest = os.path.join(root, *rel.replace("\\", "/").split("/"))
        if not os.path.abspath(dest).startswith(root + os.sep):
            print("Skipping path outside target:", rel)
            skipped += 1
            continue

        if os.path.isfile(dest):
            with open(dest, "r", encoding="utf-8", errors="replace", newline="") as fh:
                if fh.read() == content:
                    skipped += 1
                    continue
            if not args.dry_run:
                bak = os.path.join(backup_root, *rel.replace("\\", "/").split("/"))
                os.makedirs(os.path.dirname(bak), exist_ok=True)
                shutil.copy2(dest, bak)
                backed += 1

        print(("[dry] would write " if args.dry_run else "writing ") + rel)
        if not args.dry_run:
            os.makedirs(os.path.dirname(dest), exist_ok=True)
            with open(dest, "w", encoding="utf-8", newline="\n") as fh:
                fh.write(content)
        written += 1

    print("\nDone: %d written, %d unchanged, %d backed up%s" % (
        written, skipped, backed, " (dry run — nothing changed)" if args.dry_run else ""))
    if backed or any(os.path.exists(os.path.join(backup_root, "legacy")) for _ in [0]):
        print("Backups in:", backup_root)
    return 0


if __name__ == "__main__":
    sys.exit(main())
