package com.custom.multimuse.webview

import org.json.JSONObject

object MuseJsPayloads {

    /**
     * Injected at document-start AND re-verified onPageFinished.
     * Solves 4 critical issues:
     * 1. Prevents "Muse warming up" / background disconnect by spoofing Page Visibility API.
     * 2. Bridges Web Notification API & ServiceWorker showNotification to native Android Notifications.
     * 3. Captures raw Blobs BEFORE URL.revokeObjectURL() & streams chunks to native disk (fixes TypeError: Failed to fetch).
     * 4. Blocks mobile keyboard Enter key from auto-sending messages (inserts newline instead; top Send button submits).
     */
    fun buildCoreHardcoreScript(accountIndex: Int, accountLabel: String): String = """
        (function() {
            if (window.__MUSE_HARDCORE_PATCHED__) return;
            window.__MUSE_HARDCORE_PATCHED__ = true;

            const ACCOUNT_INDEX = $accountIndex;
            const ACCOUNT_LABEL = ${JSONObject.quote(accountLabel)};

            // =========================================================================
            // 1. ANTI-SLEEP & BACKGROUND KEEP-ALIVE (FIXES "MUSE WARMING UP")
            // =========================================================================
            try {
                Object.defineProperty(document, 'hidden', {
                    configurable: true,
                    get: function() { return false; }
                });
                Object.defineProperty(document, 'visibilityState', {
                    configurable: true,
                    get: function() { return 'visible'; }
                });
                Object.defineProperty(document, 'webkitHidden', {
                    configurable: true,
                    get: function() { return false; }
                });
                Object.defineProperty(document, 'webkitVisibilityState', {
                    configurable: true,
                    get: function() { return 'visible'; }
                });
                document.hasFocus = function() { return true; };

                const blockedEvents = new Set([
                    'visibilitychange',
                    'webkitvisibilitychange',
                    'pagehide',
                    'freeze',
                    'blur'
                ]);

                const origDocAddEvent = document.addEventListener.bind(document);
                document.addEventListener = function(type, listener, options) {
                    if (blockedEvents.has(String(type).toLowerCase())) {
                        return; // Swallow background detection listeners
                    }
                    return origDocAddEvent(type, listener, options);
                };

                const origWinAddEvent = window.addEventListener.bind(window);
                window.addEventListener = function(type, listener, options) {
                    if (blockedEvents.has(String(type).toLowerCase())) {
                        return;
                    }
                    return origWinAddEvent(type, listener, options);
                };

                // Keep WebSocket / SSE heartbeat alive when backgrounded
                setInterval(function() {
                    try {
                        window.dispatchEvent(new Event('mousemove'));
                    } catch (_) {}
                }, 15000);
            } catch (e) {
                console.warn('[MusePatch] Visibility spoof error:', e);
            }

            // =========================================================================
            // 2. NATIVE ANDROID PUSH NOTIFICATION BRIDGE
            // =========================================================================
            try {
                function NativeAndroidNotification(title, options) {
                    options = options || {};
                    const body = options.body || '';
                    const tag = options.tag || ('muse_' + ACCOUNT_INDEX + '_' + Date.now());
                    if (window.MuseBridge && typeof window.MuseBridge.showWebNotification === 'function') {
                        window.MuseBridge.showWebNotification(
                            String(title || ACCOUNT_LABEL),
                            String(body),
                            String(tag),
                            ACCOUNT_INDEX,
                            ACCOUNT_LABEL
                        );
                    }
                    this.title = title;
                    this.body = body;
                    this.tag = tag;
                    this.close = function() {};
                }
                NativeAndroidNotification.permission = 'granted';
                NativeAndroidNotification.requestPermission = function(cb) {
                    if (typeof cb === 'function') cb('granted');
                    return Promise.resolve('granted');
                };
                window.Notification = NativeAndroidNotification;

                if ('serviceWorker' in navigator && window.ServiceWorkerRegistration) {
                    const origShowNotif = ServiceWorkerRegistration.prototype.showNotification;
                    ServiceWorkerRegistration.prototype.showNotification = function(title, options) {
                        new NativeAndroidNotification(title, options);
                        if (origShowNotif) {
                            try { return origShowNotif.apply(this, arguments); } catch (_) {}
                        }
                        return Promise.resolve();
                    };
                }
            } catch (e) {
                console.warn('[MusePatch] Notification bridge error:', e);
            }

            // =========================================================================
            // 3. ZERO-FAIL BLOB & STREAMING DOWNLOADER (FIXES TypeError: Failed to fetch)
            // =========================================================================
            try {
                window.__MUSE_BLOB_REGISTRY__ = window.__MUSE_BLOB_REGISTRY__ || new Map();
                const origCreateObjectURL = URL.createObjectURL.bind(URL);
                const origRevokeObjectURL = URL.revokeObjectURL.bind(URL);

                URL.createObjectURL = function(obj) {
                    const url = origCreateObjectURL(obj);
                    if (obj instanceof Blob) {
                        window.__MUSE_BLOB_REGISTRY__.set(url, obj);
                    }
                    return url;
                };

                // Delay actual revocation by 3 minutes so async download hooks never race
                URL.revokeObjectURL = function(url) {
                    setTimeout(function() {
                        window.__MUSE_BLOB_REGISTRY__.delete(url);
                        try { origRevokeObjectURL(url); } catch (_) {}
                    }, 180000);
                };

                function sanitizeFileName(name, fallbackMime) {
                    let clean = (name || '').trim().replace(/[\\/:*?"<>|]/g, '_');
                    if (!clean) {
                        clean = 'Muse_Export_' + Date.now();
                    }
                    if (!clean.includes('.') && fallbackMime) {
                        if (fallbackMime.includes('epub')) clean += '.epub';
                        else if (fallbackMime.includes('pdf')) clean += '.pdf';
                        else if (fallbackMime.includes('zip')) clean += '.zip';
                        else if (fallbackMime.includes('json')) clean += '.json';
                        else if (fallbackMime.includes('markdown') || fallbackMime.includes('md')) clean += '.md';
                        else if (fallbackMime.includes('csv')) clean += '.csv';
                    }
                    return clean;
                }

                async function streamBlobToNative(blob, fileName) {
                    if (!window.MuseBridge) return false;
                    const finalName = sanitizeFileName(fileName, blob.type);
                    const mimeType = blob.type || 'application/octet-stream';
                    const downloadId = 'dl_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
                    const totalBytes = blob.size;
                    const CHUNK_SIZE = 1024 * 1024; // 1MB chunks (prevents OOM on 100MB+ files)

                    window.MuseBridge.startChunkedDownload(downloadId, finalName, mimeType, totalBytes);

                    try {
                        let offset = 0;
                        while (offset < totalBytes) {
                            const slice = blob.slice(offset, offset + CHUNK_SIZE);
                            const base64Chunk = await new Promise(function(resolve, reject) {
                                const reader = new FileReader();
                                reader.onload = function() {
                                    const res = reader.result || '';
                                    const commaIdx = res.indexOf(',');
                                    resolve(commaIdx >= 0 ? res.slice(commaIdx + 1) : res);
                                };
                                reader.onerror = function() { reject(reader.error); };
                                reader.readAsDataURL(slice);
                            });
                            window.MuseBridge.appendDownloadChunk(downloadId, base64Chunk);
                            offset += CHUNK_SIZE;
                        }
                        window.MuseBridge.finishChunkedDownload(downloadId);
                        return true;
                    } catch (err) {
                        window.MuseBridge.cancelChunkedDownload(downloadId, String(err));
                        return false;
                    }
                }

                window.__museHandleDownloadHref = async function(href, suggestedName) {
                    if (!href) return false;
                    if (href.startsWith('blob:')) {
                        const cachedBlob = window.__MUSE_BLOB_REGISTRY__.get(href);
                        if (cachedBlob) {
                            return await streamBlobToNative(cachedBlob, suggestedName);
                        }
                        // Fallback if blob wasn't captured via createObjectURL
                        try {
                            const resp = await fetch(href);
                            const fetchedBlob = await resp.blob();
                            return await streamBlobToNative(fetchedBlob, suggestedName);
                        } catch (e) {
                            if (window.MuseBridge && window.MuseBridge.notifyError) {
                                window.MuseBridge.notifyError('Blob expired before capture: ' + e.message);
                            }
                            return false;
                        }
                    } else if (href.startsWith('data:')) {
                        try {
                            const resp = await fetch(href);
                            const dataBlob = await resp.blob();
                            return await streamBlobToNative(dataBlob, suggestedName);
                        } catch (e) {
                            return false;
                        }
                    } else if (href.startsWith('http://') || href.startsWith('https://')) {
                        if (window.MuseBridge && window.MuseBridge.downloadUrlNatively) {
                            window.MuseBridge.downloadUrlNatively(
                                href,
                                navigator.userAgent,
                                suggestedName || '',
                                '',
                                document.cookie || ''
                            );
                            return true;
                        }
                    }
                    return false;
                };

                // Intercept programmatic <a>.click() used by React/Next.js download buttons
                const origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    const href = this.getAttribute('href') || this.href || '';
                    const dlAttr = this.getAttribute('download');
                    if (href.startsWith('blob:') || href.startsWith('data:') || dlAttr !== null) {
                        window.__museHandleDownloadHref(href, dlAttr || this.download || '');
                        return;
                    }
                    return origAnchorClick.apply(this, arguments);
                };

                // Also intercept user taps on <a download> or blob links
                document.addEventListener('click', function(e) {
                    const anchor = e.target && e.target.closest ? e.target.closest('a') : null;
                    if (!anchor) return;
                    const href = anchor.getAttribute('href') || anchor.href || '';
                    const dlAttr = anchor.getAttribute('download');
                    if (href.startsWith('blob:') || href.startsWith('data:') || dlAttr !== null) {
                        e.preventDefault();
                        e.stopImmediatePropagation();
                        window.__museHandleDownloadHref(href, dlAttr || anchor.download || '');
                    }
                }, true);
            } catch (e) {
                console.warn('[MusePatch] Download interceptor error:', e);
            }

            // =========================================================================
            // 4. KEYBOARD ENTER -> NEWLINE (NEVER AUTO-SEND ON MOBILE KEYBOARD ENTER)
            // =========================================================================
            try {
                function insertNewlineIntoTarget(el) {
                    if (!el) return;
                    const tag = (el.tagName || '').toUpperCase();
                    if (tag === 'TEXTAREA' || (tag === 'INPUT' && el.type === 'text')) {
                        const start = el.selectionStart || 0;
                        const end = el.selectionEnd || 0;
                        const val = el.value || '';
                        const nextVal = val.slice(0, start) + '\n' + val.slice(end);
                        const nativeSetter = Object.getOwnPropertyDescriptor(
                            window.HTMLTextAreaElement.prototype, 'value'
                        )?.set || Object.getOwnPropertyDescriptor(
                            window.HTMLInputElement.prototype, 'value'
                        )?.set;
                        if (nativeSetter) {
                            nativeSetter.call(el, nextVal);
                        } else {
                            el.value = nextVal;
                        }
                        el.selectionStart = el.selectionEnd = start + 1;
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        return;
                    }

                    if (el.isContentEditable) {
                        // Works cleanly with ProseMirror, TipTap, Lexical, and standard contentEditable
                        const shiftEnter = new KeyboardEvent('keydown', {
                            key: 'Enter',
                            code: 'Enter',
                            keyCode: 13,
                            which: 13,
                            shiftKey: true,
                            bubbles: true,
                            cancelable: true
                        });
                        el.dispatchEvent(shiftEnter);
                        if (!shiftEnter.defaultPrevented) {
                            document.execCommand('insertLineBreak');
                        }
                    }
                }

                function handleKeyInterception(e) {
                    if (e.__museSynthetic) return;
                    const isEnter = (e.key === 'Enter' || e.keyCode === 13 || e.which === 13);
                    if (!isEnter || e.shiftKey) return;

                    const active = document.activeElement;
                    if (!active) return;
                    const tag = (active.tagName || '').toUpperCase();
                    const isChatInput = tag === 'TEXTAREA' || active.isContentEditable;

                    if (isChatInput) {
                        e.preventDefault();
                        e.stopImmediatePropagation();
                        if (e.type === 'keydown') {
                            insertNewlineIntoTarget(active);
                        }
                    }
                }

                window.addEventListener('keydown', handleKeyInterception, true);
                window.addEventListener('keypress', handleKeyInterception, true);
            } catch (e) {
                console.warn('[MusePatch] Keyboard interceptor error:', e);
            }
        })();
    """.trimIndent()

    /**
     * Unified document-start script combining v8.1 anti-detection (Sec-CH-UA / navigator.userAgentData,
     * per-account Canvas hash, Meta sign-up block monitor) AND the Hardcore Fix Pack v2.0 runtime.
     */
    fun buildUnifiedDocumentStartScript(
        accountIndex: Int,
        accountLabel: String,
        slotSeed: Int,
        isDesktop: Boolean,
        platform: String,
        model: String,
        platformVer: String,
        chromeMajor: String,
        chromeFull: String
    ): String {
        val isMobileJs = if (isDesktop) "false" else "true"
        val platformJs = JSONObject.quote(platform)
        val modelJs = JSONObject.quote(model)
        val platformVerJs = JSONObject.quote(platformVer)
        val qMajor = JSONObject.quote(chromeMajor)
        val qFull = JSONObject.quote(chromeFull)

        val antiDetectJs = """
            (function() {
                try {
                    Object.defineProperty(navigator, 'webdriver', { get: function() { return false; } });
                    if (!window.chrome) { window.chrome = { runtime: {} }; }

                    var cleanBrands = [
                        { brand: 'Chromium', version: $qMajor },
                        { brand: 'Google Chrome', version: $qMajor },
                        { brand: 'Not-A.Brand', version: '99' }
                    ];
                    var fullBrands = [
                        { brand: 'Chromium', version: $qFull },
                        { brand: 'Google Chrome', version: $qFull },
                        { brand: 'Not-A.Brand', version: '99.0.0.0' }
                    ];
                    var fakeUaData = {
                        brands: cleanBrands,
                        mobile: $isMobileJs,
                        platform: $platformJs,
                        getHighEntropyValues: function(hints) {
                            return Promise.resolve({
                                brands: cleanBrands,
                                fullVersionList: fullBrands,
                                mobile: $isMobileJs,
                                model: $modelJs,
                                platform: $platformJs,
                                platformVersion: $platformVerJs,
                                uaFullVersion: $qFull
                            });
                        },
                        toJSON: function() {
                            return { brands: cleanBrands, mobile: $isMobileJs, platform: $platformJs };
                        }
                    };
                    Object.defineProperty(navigator, 'userAgentData', { get: function() { return fakeUaData; } });

                    var seed = $slotSeed;
                    var origToDataURL = HTMLCanvasElement.prototype.toDataURL;
                    HTMLCanvasElement.prototype.toDataURL = function() {
                        try {
                            var ctx = this.getContext('2d');
                            if (ctx && this.width > 0 && this.height > 0) {
                                var img = ctx.getImageData(0, 0, 1, 1);
                                img.data[0] = (img.data[0] ^ (seed & 3));
                                ctx.putImageData(img, 0, 0);
                            }
                        } catch (e) {}
                        return origToDataURL.apply(this, arguments);
                    };

                    var notified = false;
                    function scanForBlock() {
                        if (notified) return;
                        var body = document.body;
                        if (!body) return;
                        var t = (body.innerText || '').toLowerCase();
                        if (t.indexOf("can't create a new account at the moment") !== -1 ||
                            t.indexOf("cannot create a new account at the moment") !== -1) {
                            notified = true;
                            if (window.MuseBlobBridge && window.MuseBlobBridge.onSignupBlocked) {
                                window.MuseBlobBridge.onSignupBlocked();
                            }
                        }
                    }
                    var obs = new MutationObserver(function() { scanForBlock(); });
                    obs.observe(document.documentElement, { childList: true, subtree: true, characterData: true });
                    setInterval(scanForBlock, 1500);
                } catch (e) {}
            })();
        """.trimIndent()

        return antiDetectJs + "\n\n" + buildCoreHardcoreScript(accountIndex, accountLabel)
    }
}
