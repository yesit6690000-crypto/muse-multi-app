#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

# Muse Multi-Account v11.0 Pro — Zero-Friction Termux + GitHub Auto-Deployer
#
# Usage:
#   bash termux_deploy.sh                                    # auto-find bundle & push to main
#   bash termux_deploy.sh --bundle ~/storage/downloads/muse-multi-app-merged-v11-pro.json
#   bash termux_deploy.sh --repo https://github.com/USER/REPO.git --batch 4,5,6 --watch
#   bash termux_deploy.sh --dry-run                          # preview changes without pushing

REPO_URL=""
REPO_DIR="${HOME}/muse-multi-app"
BUNDLE_ARG=""
BATCH_NUMS=""
WATCH_CI=0
DRY_RUN=0

while [[ $# -gt 0 ]]; do
  case "$1" in
    --repo)    REPO_URL="${2:-}"; shift 2 ;;
    --dir)     REPO_DIR="${2:-}"; shift 2 ;;
    --bundle)  BUNDLE_ARG="${2:-}"; shift 2 ;;
    --batch)   BATCH_NUMS="${2:-}"; shift 2 ;;
    --watch)   WATCH_CI=1; shift ;;
    --dry-run) DRY_RUN=1; shift ;;
    -h|--help)
      sed -n '3,12p' "$0"
      exit 0
      ;;
    http*|git@*)
      REPO_URL="$1"; shift ;;
    *)
      echo "Unknown option: $1 (use --help)" >&2
      exit 2 ;;
  esac
done

echo "=== [1/7] Checking Termux packages ==="
NEED_PKGS=()
for cmd_pkg in "git:git" "python3:python" "curl:curl"; do
  cmd="${cmd_pkg%%:*}"
  pkg_name="${cmd_pkg##*:}"
  if ! command -v "$cmd" >/dev/null 2>&1; then
    NEED_PKGS+=("$pkg_name")
  fi
done
if [ ${#NEED_PKGS[@]} -gt 0 ]; then
  pkg update -y && pkg install -y "${NEED_PKGS[@]}"
fi

echo "=== [2/7] Checking Android shared storage ==="
if [ ! -d "/storage/emulated/0/Download" ] && [ ! -d "${HOME}/storage/downloads" ]; then
  echo "Requesting Android storage permission — tap Allow on the popup..."
  termux-setup-storage || true
  sleep 2
fi

echo "=== [3/7] Locating Muse v11 Pro bundle ==="
BUNDLE_SRC=""
if [ -n "$BUNDLE_ARG" ]; then
  if [ ! -f "$BUNDLE_ARG" ]; then
    echo "ERROR: Specified bundle not found: $BUNDLE_ARG" >&2
    exit 1
  fi
  BUNDLE_SRC="$BUNDLE_ARG"
else
  SEARCH_NAMES=(
    "muse-multi-app-merged-v11-pro.json"
    "muse-multi-app-merged-v11.json"
  )
  SEARCH_DIRS=(
    "."
    "${HOME}"
    "${REPO_DIR}"
    "${HOME}/storage/downloads"
    "/storage/emulated/0/Download"
    "/storage/emulated/0/Download/Telegram"
    "/storage/emulated/0/Download/WhatsApp"
    "/storage/emulated/0/Android/media/com.whatsapp/WhatsApp/Media/WhatsApp Documents"
  )
  for fname in "${SEARCH_NAMES[@]}"; do
    for dir in "${SEARCH_DIRS[@]}"; do
      if [ -f "${dir}/${fname}" ]; then
        BUNDLE_SRC="${dir}/${fname}"
        break 2
      fi
    done
  done
fi

if [ -z "$BUNDLE_SRC" ]; then
  echo "ERROR: Could not find muse-multi-app-merged-v11-pro.json in Download/ or Telegram/." >&2
  echo "Tip: Pass explicit path with: bash termux_deploy.sh --bundle /path/to/bundle.json" >&2
  exit 1
fi
BUNDLE_SRC="$(realpath "$BUNDLE_SRC")"
echo "Using bundle: ${BUNDLE_SRC}"

# Validate JSON bundle integrity BEFORE touching repository
python3 - "$BUNDLE_SRC" <<'PY'
import json, sys
path = sys.argv[1]
with open(path, "r", encoding="utf-8") as fh:
    data = json.load(fh)
files = data.get("files")
if not isinstance(files, dict) or not files:
    raise SystemExit("ERROR: Bundle missing 'files' map")
declared = data.get("total_files")
if declared is not None and declared != len(files):
    raise SystemExit(f"ERROR: Bundle damaged (declared {declared} files, found {len(files)})")
print(f"Verified bundle: {data.get('project', '?')} | v{data.get('version', '?')} | {len(files)} files")
PY

echo "=== [4/7] Preparing local Git repository ==="
git config --global --add safe.directory "${REPO_DIR}" || true
git config --global credential.helper store
if [ -z "$(git config --global user.name || true)" ]; then
  git config --global user.name "Muse Builder"
fi
if [ -z "$(git config --global user.email || true)" ]; then
  git config --global user.email "builder@users.noreply.github.com"
fi

if [ ! -d "${REPO_DIR}/.git" ]; then
  if [ -z "$REPO_URL" ]; then
    REPO_URL="https://github.com/yesit6690000-crypto/muse-multi-app.git"
  fi
  echo "Cloning ${REPO_URL} -> ${REPO_DIR}"
  git clone "${REPO_URL}" "${REPO_DIR}"
fi

cd "${REPO_DIR}"
if [ -n "$REPO_URL" ]; then
  git remote set-url origin "${REPO_URL}"
fi
CURRENT_REMOTE="$(git remote get-url origin)"
echo "Remote origin: ${CURRENT_REMOTE}"

git fetch origin main || true
if git show-ref --verify --quiet refs/remotes/origin/main; then
  git checkout -B main
  if ! git merge --ff-only origin/main 2>/dev/null; then
    echo "Local main diverged from origin/main — rebasing local commits cleanly..."
    git rebase --autostash origin/main || {
      echo "WARN: Rebase conflict; resetting working branch to origin/main before applying fresh bundle..."
      git rebase --abort || true
      git reset --hard origin/main
    }
  fi
else
  git checkout -B main
fi

echo "=== [5/7] Purging legacy conflicts & invisible Unicode filenames ==="
if [ "$DRY_RUN" -eq 0 ]; then
  rm -rf "app/src/main/kotlin/com/custom/multimuse/webview" \
         "app/src/main/java/com/muse/multi" \
         "apply_muse_patch.py"
  python3 - <<'PY'
import os
for root, dirs, files in os.walk(".", topdown=False):
    if ".git" in root.split(os.sep) or ".muse_backup" in root.split(os.sep):
        continue
    for name in files:
        if not name.isascii():
            full = os.path.join(root, name)
            print("Removing non-ASCII filename:", repr(full))
            os.remove(full)
PY
fi

echo "=== [6/7] Applying Muse v11 Pro bundle ==="
TMP_BUNDLE="${REPO_DIR}/.tmp_apply_bundle.json"
cp -f "${BUNDLE_SRC}" "${TMP_BUNDLE}"
trap 'rm -f "${TMP_BUNDLE}"' EXIT

python3 - "${TMP_BUNDLE}" <<'PY'
import json, sys
data = json.load(open(sys.argv[1], encoding="utf-8"))
installer = data["files"].get("apply_muse_bundle.py")
if installer:
    with open("apply_muse_bundle.py", "w", encoding="utf-8", newline="\n") as fh:
        fh.write(installer)
PY

if [ "$DRY_RUN" -eq 1 ]; then
  python3 apply_muse_bundle.py "${TMP_BUNDLE}" --dry-run
  echo "[DRY RUN COMPLETE] No files modified and nothing pushed."
  exit 0
fi

python3 apply_muse_bundle.py "${TMP_BUNDLE}"
rm -f "${TMP_BUNDLE}"
chmod +x termux_deploy.sh muse_ci_doctor.py apply_muse_bundle.py muse_apk_sync.sh || true

# Ensure backup directories are never tracked by git
git rm -r --cached --ignore-unmatch .muse_backup >/dev/null 2>&1 || true

echo "=== [7/7] Running strict pre-flight doctor & pushing to GitHub ==="
python3 muse_ci_doctor.py --local-only --strict

git add -A
if git diff --cached --quiet; then
  echo "No file changes detected — creating empty commit to trigger fresh CI build..."
  git commit --allow-empty -m "Trigger Muse v11.0 Pro CI build"
else
  git commit -m "Deploy Muse Multi-Account v11.0 Pro"
fi

git push -u origin main

REPO_SLUG="$(python3 -c 'import re,sys; m=re.search(r"github\.com[:/]([^/]+/[^/.]+?)(?:\.git)?$", sys.argv[1]); print(m.group(1) if m else "")' "$CURRENT_REMOTE")"
echo ""
echo "=========================================================="
echo " DEPLOYED SUCCESSFULLY TO GITHUB!"
if [ -n "$REPO_SLUG" ]; then
  echo " Actions URL: https://github.com/${REPO_SLUG}/actions"
fi
echo "=========================================================="

if [ -n "$BATCH_NUMS" ]; then
  if command -v gh >/dev/null 2>&1 && gh auth status >/dev/null 2>&1; then
    echo "Triggering parallel Batch Matrix build for apps: ${BATCH_NUMS}..."
    gh workflow run build-batch.yml -f app_numbers="${BATCH_NUMS}" -f build_variant=debug
  else
    echo "Tip: Install & login GitHub CLI ('pkg install gh && gh auth login') to auto-trigger --batch builds."
  fi
fi

if [ "$WATCH_CI" -eq 1 ]; then
  sleep 4
  python3 muse_ci_doctor.py --watch
fi
