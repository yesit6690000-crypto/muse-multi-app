# Muse Multi-Account v11.0 Pro

Merged project: the multi-app builder (v8.1) + the Hardcore Fix Pack (v2.0), re-engineered as one codebase.

## Build
* GitHub Actions → **Build Muse APK** → Run workflow → enter an app number (1–6 letters/digits).
  Each number installs as its own app (`com.custom.multimuse.m<N>`), so you can run many side by side.
* Local: `gradle assembleDebug -PappNum=5`

## Apply the bundle to an existing repo
`python3 apply_muse_bundle.py muse-multi-app-merged-v11-pro.json` (add `--dry-run` first if you like).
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

## New in v10
| Area | Behaviour |
|---|---|
| 📥 Downloads | In-app list of everything saved from Muse: Open, Share, Delete, Clear list |
| 🛠 Setup check | One screen for engine, notifications, battery and phone-maker autostart, each with a one-tap fix |
| Survival | Xiaomi / Huawei / Oppo / Vivo / Samsung / OnePlus / Asus autostart screens are opened directly |
| Crash-loop guard | A crashed account is rebuilt with back-off, other tabs are freed first, gives up after 6 strikes |
| Memory | With the engine ON, background tabs are only dropped when Android reports critical memory |
| Downloads | Free-space check, integrity check, 3 retries, plain-language error messages, history recorded |
| CI | Build reports are uploaded automatically when a build fails |

## New in v11.0 Pro (Production Stability & Mobile UX Overhaul)
| Area | Behaviour |
|---|---|
| ⚡ Self-Healing Transport | Tracks live WebSockets & fetches; closes zombie sockets and fires a controlled wake pulse on foreground resume, WiFi/4G handoff, or 1-tap **Heal / Reconnect** |
| 🤖 Stuck-State Watchdog | Auto-detects `"Still sending"` stalls, `"Couldn't refresh scheduled tasks"` (auto-clicks retry), and `"Sorry, I ran into a problem"` without forcing DOM reflows |
| 📝 Draft Vault | Automatically saves unsent prompts in `sessionStorage` before any clean reload and restores them |
| 📐 Mobile Split-Pane Fix | Fixes crushed 2-column task drawers (e.g. Wave delivery panel) with smooth horizontal snap-scroll + floating **⇄ Detail / Steps** button |
| 🔋 Live Telemetry Engine | Ongoing notification displays live WS / active task / stall state, adds a **Reconnect** action, syncs **Stop** cleanly, and alerts on Android 15 FGS timeout |
| 🚀 Zero-Reflow Perf Fix | Removes the per-mutation `document.body.innerText` reflow storm during fast AI streaming |
