#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

REPO_URL="${1:-https://github.com/yesit6690000-crypto/muse-multi-app.git}"
REPO_DIR="${HOME}/muse-multi-app"
BUNDLE_NAME="muse-multi-app-merged-v9-pro.json"

echo "=== [1/6] Checking Termux packages ==="
for pkg in git python; do
  if ! command -v "$pkg" >/dev/null 2>&1; then
    pkg update -y && pkg install -y git python
    break
  fi
done

echo "=== [2/6] Checking Android shared storage ==="
if [ ! -d "/storage/emulated/0/Download" ]; then
  echo "Requesting storage permission — tap Allow on Android popup, then re-run if needed..."
  termux-setup-storage || true
  sleep 2
fi

BUNDLE_SRC=""
for candidate in   "./${BUNDLE_NAME}"   "${REPO_DIR}/${BUNDLE_NAME}"   "/storage/emulated/0/Download/${BUNDLE_NAME}"   "/storage/emulated/0/Download/Telegram/${BUNDLE_NAME}"   "./muse-multi-app-merged-v9.json"   "/storage/emulated/0/Download/muse-multi-app-merged-v9.json"   "/storage/emulated/0/Download/Telegram/muse-multi-app-merged-v9.json"; do
  if [ -f "$candidate" ]; then
    BUNDLE_SRC="$candidate"
    break
  fi
done

if [ -z "$BUNDLE_SRC" ]; then
  echo "ERROR: Could not find ${BUNDLE_NAME} in Download/ or Download/Telegram/"
  exit 1
fi
echo "Found bundle: ${BUNDLE_SRC}"

echo "=== [3/6] Preparing local Git repository ==="
git config --global --add safe.directory "${REPO_DIR}" || true
git config --global credential.helper store
if [ -z "$(git config --global user.name || true)" ]; then
  git config --global user.name "Muse Builder"
fi
if [ -z "$(git config --global user.email || true)" ]; then
  git config --global user.email "builder@users.noreply.github.com"
fi

if [ ! -d "${REPO_DIR}/.git" ]; then
  git clone "${REPO_URL}" "${REPO_DIR}"
fi
cd "${REPO_DIR}"
git fetch origin main || true
git checkout -B main

echo "=== [4/6] Cleaning legacy v8.2 & hidden Unicode duplicate files ==="
rm -rf "app/src/main/kotlin/com/custom/multimuse/webview" "app/src/main/java/com/muse/multi" "apply_muse_patch.py"
python3 - <<'PY'
import os
for root, dirs, files in os.walk(".", topdown=False):
    if ".git" in root.split(os.sep):
        continue
    for name in files:
        if not name.isascii():
            full = os.path.join(root, name)
            print("Removing non-ASCII filename:", repr(full))
            os.remove(full)
PY

echo "=== [5/6] Applying v9.0 Pro bundle ==="
cp -f "${BUNDLE_SRC}" "./${BUNDLE_NAME}"
python3 -c "import json; open('apply_muse_bundle.py','w',encoding='utf-8').write(json.load(open('${BUNDLE_NAME}',encoding='utf-8'))['files']['apply_muse_bundle.py'])"
python3 apply_muse_bundle.py "${BUNDLE_NAME}"
rm -f "./${BUNDLE_NAME}"
chmod +x termux_deploy.sh muse_ci_doctor.py apply_muse_bundle.py || true

echo "=== [6/6] Running pre-flight doctor & pushing to GitHub ==="
python3 muse_ci_doctor.py --local-only
git add -A
if git diff --cached --quiet; then
  echo "No file changes to commit — triggering empty CI rebuild commit..."
  git commit --allow-empty -m "Trigger Muse v9.0 Pro CI build"
else
  git commit -m "Deploy Muse Multi-Account v9.0 Pro"
fi
git push -u origin main
echo "DONE! Open GitHub Actions to download Muse-5-v9-APK or run 'Build Multiple Muse APKs (Batch Matrix)' for 4,5,6."
