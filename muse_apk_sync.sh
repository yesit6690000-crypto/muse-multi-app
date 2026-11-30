#!/data/data/com.termux/files/usr/bin/bash
set -euo pipefail

# Muse v10 Pro — Termux APK Puller & SHA-256 Verifier
# Downloads latest successful Muse v10 APKs from GitHub Actions directly to Android Downloads/Muse-APKs/
#
# Usage:
#   bash muse_apk_sync.sh                 # pull latest completed build run
#   bash muse_apk_sync.sh <run_id>        # pull a specific GitHub Actions run ID

RUN_ID="${1:-}"
OUT_DIR="/storage/emulated/0/Download/Muse-APKs"

if ! command -v gh >/dev/null 2>&1; then
  echo "Installing GitHub CLI (gh) in Termux..."
  pkg update -y && pkg install -y gh
fi

if ! gh auth status >/dev/null 2>&1; then
  echo "GitHub CLI is not logged in yet. Run: gh auth login" >&2
  exit 1
fi

if [ ! -d "/storage/emulated/0/Download" ]; then
  termux-setup-storage || true
  sleep 2
fi

mkdir -p "$OUT_DIR"

if [ -z "$RUN_ID" ]; then
  RUN_ID="$(gh run list --status success --limit 1 --json databaseId --jq '.[0].databaseId')"
fi

if [ -z "$RUN_ID" ] || [ "$RUN_ID" = "null" ]; then
  echo "No successful workflow runs found yet." >&2
  exit 1
fi

STAMP="$(date +%Y%m%d-%H%M%S)"
DEST="${OUT_DIR}/run-${RUN_ID}-${STAMP}"
mkdir -p "$DEST"

echo "Downloading APK artifacts from GitHub Actions run #${RUN_ID} -> ${DEST}"
gh run download "$RUN_ID" -D "$DEST"

echo ""
echo "=== Verifying SHA-256 checksums ==="
find "$DEST" -name '*.sha256' | while read -r sumfile; do
  (cd "$(dirname "$sumfile")" && sha256sum -c "$(basename "$sumfile")")
done

echo ""
echo "=== Ready to install APKs ==="
find "$DEST" -name '*.apk' -print
