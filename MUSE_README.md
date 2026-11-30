# Muse Multi-Account v9.0

Merged project: the multi-app builder (v8.1) + the Hardcore Fix Pack (v2.0), re-engineered as one codebase.

## Build
* GitHub Actions → **Build Muse APK** → Run workflow → enter an app number (1–6 letters/digits).
  Each number installs as its own app (`com.custom.multimuse.m<N>`), so you can run many side by side.
* Local: `gradle assembleDebug -PappNum=5`

## Apply the bundle to an existing repo
`python3 apply_muse_bundle.py muse-multi-app-merged-v9.json` (add `--dry-run` first if you like).
It backs up anything it overwrites and moves the old `com/muse/multi` fix-pack folder out of the way.

## What is new in v9
| Area | Behaviour |
|---|---|
| Background engine | Foreground service + timed wake/wifi locks; back button sends the app to background while it is ON |
| Muse alerts | Web Notifications become Android notifications that open the right account |
| Uploads | System document picker streams 1 GB+ files; `accept=".pdf"` style lists work |
| Downloads | Blob / data / signed-URL downloads stream to `Download/Muse`, Unicode file names, progress notification |
| Keyboard | Enter inserts a new line; the on-screen Send button submits (IME-composition safe) |
| Security | Per-WebView nonce + trusted-host gate on the JS bridge, debug-only WebView inspector |

All toggles live in the tools menu (🔋 Background engine, 🔔 Muse alerts, ↵ Enter = newline, ⚡ Battery unrestricted) and the ⌘ command palette.
