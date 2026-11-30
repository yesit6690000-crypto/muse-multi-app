package com.custom.multimuse.web

import org.json.JSONObject

/**
 * JavaScript injected at document-start (and re-verified on page start/finish when the WebView lacks DOCUMENT_START_SCRIPT).
 *
 * Fixes / features:
 *  1. Page-Visibility spoof (fixes "Muse warming up" after leaving the app) — runtime toggleable, no addEventListener monkey-patching.
 *  2. Web Notification + ServiceWorker.showNotification -> native Android notifications (deep-links back to the account).
 *  3. Zero-fail Blob / data: downloader: captures Blobs at createObjectURL() time, before revokeObjectURL(), and streams them in 1 MB chunks.
 *  4. Mobile keyboard Enter -> newline (only the on-screen Send button submits). IME-composition safe (Bangla / CJK / Gboard).
 *
 * Every native call carries a per-WebView secret NONCE, so third-party frames cannot drive the bridge.
 */
object MuseJsPayloads {

    data class Config(
        val keepAliveSpoof: Boolean,
        val enterNewline: Boolean,
        val notifications: Boolean
    )

    fun buildCoreScript(accountIndex: Int, accountLabel: String, nonce: String, cfg: Config): String = """
        (function() {
            'use strict';
            if (window.__MUSE_CORE_PATCHED__) { return; }
            try {
                Object.defineProperty(window, '__MUSE_CORE_PATCHED__', { value: true });
            } catch (e) {
                window.__MUSE_CORE_PATCHED__ = true;
            }

            var SLOT = $accountIndex;
            var LABEL = ${JSONObject.quote(accountLabel)};
            var NONCE = ${JSONObject.quote(nonce)};

            // Runtime flags: MainActivity flips these live through evaluateJavascript().
            var CFG = window.__MUSE_CFG = window.__MUSE_CFG || {};
            CFG.spoof = ${cfg.keepAliveSpoof};
            CFG.enterNewline = ${cfg.enterNewline};
            CFG.notifications = ${cfg.notifications};

            function bridge() {
                return window.MuseBridge || null;
            }

            // =========================================================================
            // 1. ANTI-SLEEP & BACKGROUND KEEP-ALIVE (FIXES "MUSE WARMING UP")
            // =========================================================================
            try {
                var hiddenDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'hidden');
                var visDesc = Object.getOwnPropertyDescriptor(Document.prototype, 'visibilityState');

                function defineSpoof(name, spoofValue, desc) {
                    Object.defineProperty(document, name, {
                        configurable: true,
                        get: function() {
                            if (CFG.spoof) { return spoofValue; }
                            return (desc && desc.get) ? desc.get.call(document) : spoofValue;
                        }
                    });
                }
                defineSpoof('hidden', false, hiddenDesc);
                defineSpoof('visibilityState', 'visible', visDesc);
                defineSpoof('webkitHidden', false, hiddenDesc);
                defineSpoof('webkitVisibilityState', 'visible', visDesc);

                var origHasFocus = document.hasFocus ? document.hasFocus.bind(document) : function() { return true; };
                document.hasFocus = function() { return CFG.spoof ? true : origHasFocus(); };

                // Capture-phase swallow registered FIRST, so it runs before every site listener.
                // Only events aimed at window/document are swallowed - element blur events are untouched.
                var swallowed = ['visibilitychange', 'webkitvisibilitychange', 'pagehide', 'freeze', 'blur'];
                function swallow(e) {
                    if (CFG.spoof && (e.target === window || e.target === document)) {
                        e.stopImmediatePropagation();
                    }
                }
                for (var i = 0; i < swallowed.length; i++) {
                    window.addEventListener(swallowed[i], swallow, true);
                    document.addEventListener(swallowed[i], swallow, true);
                }

                // Keep WebSocket / SSE heartbeat logic awake while backgrounded.
                setInterval(function() {
                    if (!CFG.spoof) { return; }
                    try { window.dispatchEvent(new Event('mousemove')); } catch (_) {}
                }, 15000);
            } catch (e) {
                console.warn('[MusePatch] Visibility spoof error:', e);
            }

            // =========================================================================
            // 2. NATIVE ANDROID PUSH NOTIFICATION BRIDGE
            // =========================================================================
            try {
                function sendNative(title, options) {
                    options = options || {};
                    if (!CFG.notifications) { return; }
                    var b = bridge();
                    if (!b || typeof b.showWebNotification !== 'function') { return; }
                    try {
                        b.showWebNotification(
                            NONCE,
                            String(title == null ? LABEL : title),
                            String(options.body == null ? '' : options.body),
                            String(options.tag || ('muse_' + SLOT + '_' + Date.now()))
                        );
                    } catch (e) {}
                }

                var MuseNotification = function(title, options) {
                    options = options || {};
                    var self = this;
                    this.title = String(title);
                    this.body = options.body == null ? '' : String(options.body);
                    this.tag = options.tag || '';
                    this.icon = options.icon || '';
                    this.data = options.data;
                    this.silent = !!options.silent;
                    this.onclick = null;
                    this.onshow = null;
                    this.onclose = null;
                    this.onerror = null;
                    this.close = function() {};
                    this.addEventListener = function() {};
                    this.removeEventListener = function() {};
                    this.dispatchEvent = function() { return true; };
                    sendNative(title, options);
                    setTimeout(function() {
                        try { if (typeof self.onshow === 'function') { self.onshow(new Event('show')); } } catch (e) {}
                    }, 0);
                };
                Object.defineProperty(MuseNotification, 'permission', { get: function() { return 'granted'; } });
                MuseNotification.requestPermission = function(cb) {
                    if (typeof cb === 'function') { try { cb('granted'); } catch (e) {} }
                    return Promise.resolve('granted');
                };
                MuseNotification.maxActions = 2;
                Object.defineProperty(window, 'Notification', { value: MuseNotification, writable: true, configurable: true });

                if (window.ServiceWorkerRegistration && ServiceWorkerRegistration.prototype) {
                    ServiceWorkerRegistration.prototype.showNotification = function(title, options) {
                        sendNative(title, options);
                        return Promise.resolve();
                    };
                }

                if (navigator.permissions && navigator.permissions.query) {
                    var origQuery = navigator.permissions.query.bind(navigator.permissions);
                    navigator.permissions.query = function(desc) {
                        if (desc && desc.name === 'notifications') {
                            return Promise.resolve({
                                state: 'granted',
                                onchange: null,
                                addEventListener: function() {},
                                removeEventListener: function() {}
                            });
                        }
                        return origQuery(desc);
                    };
                }
            } catch (e) {
                console.warn('[MusePatch] Notification bridge error:', e);
            }

            // =========================================================================
            // 3. ZERO-FAIL BLOB & STREAMING DOWNLOADER (FIXES "TypeError: Failed to fetch")
            // =========================================================================
            try {
                var REG = new Map();
                var REG_MAX = 12;
                var origCreate = URL.createObjectURL.bind(URL);
                var origRevoke = URL.revokeObjectURL.bind(URL);

                URL.createObjectURL = function(obj) {
                    var url = origCreate(obj);
                    try {
                        if (typeof Blob !== 'undefined' && obj instanceof Blob) {
                            REG.set(url, obj);
                            while (REG.size > REG_MAX) { REG.delete(REG.keys().next().value); }
                        }
                    } catch (e) {}
                    return url;
                };

                // Delay the real revoke so async download hooks never race a revoked URL.
                URL.revokeObjectURL = function(url) {
                    setTimeout(function() {
                        REG.delete(url);
                        try { origRevoke(url); } catch (e) {}
                    }, 120000);
                };

                function readSliceBase64(slice) {
                    return new Promise(function(resolve, reject) {
                        var reader = new FileReader();
                        reader.onload = function() {
                            var res = reader.result || '';
                            var comma = res.indexOf(',');
                            resolve(comma >= 0 ? res.slice(comma + 1) : res);
                        };
                        reader.onerror = function() { reject(reader.error); };
                        reader.readAsDataURL(slice);
                    });
                }

                async function streamBlob(blob, name) {
                    var b = bridge();
                    if (!b || typeof b.startChunkedDownload !== 'function') { return false; }
                    var mime = blob.type || 'application/octet-stream';
                    var id = 'dl_' + Date.now() + '_' + Math.random().toString(36).slice(2, 8);
                    var total = blob.size;
                    var CHUNK = 1024 * 1024;
                    if (!b.startChunkedDownload(NONCE, id, String(name || ''), mime, total)) { return false; }
                    try {
                        for (var off = 0; off < total; off += CHUNK) {
                            var b64 = await readSliceBase64(blob.slice(off, Math.min(off + CHUNK, total)));
                            if (!b.appendDownloadChunk(NONCE, id, b64)) { throw new Error('native write failed'); }
                        }
                        return !!b.finishChunkedDownload(NONCE, id);
                    } catch (err) {
                        try { b.cancelChunkedDownload(NONCE, id, String((err && err.message) || err)); } catch (e) {}
                        return false;
                    }
                }

                async function handleHref(href, suggestedName) {
                    try {
                        if (!href) { return false; }
                        if (href.indexOf('blob:') === 0) {
                            var blob = REG.get(href);
                            if (!blob) {
                                var r1 = await fetch(href);
                                blob = await r1.blob();
                            }
                            return await streamBlob(blob, suggestedName);
                        }
                        if (href.indexOf('data:') === 0) {
                            var r2 = await fetch(href);
                            return await streamBlob(await r2.blob(), suggestedName);
                        }
                        var b = bridge();
                        if (/^https?:/i.test(href) && b && typeof b.downloadUrlNatively === 'function') {
                            b.downloadUrlNatively(
                                NONCE,
                                href,
                                navigator.userAgent,
                                suggestedName ? ("attachment; filename*=UTF-8''" + encodeURIComponent(suggestedName)) : '',
                                ''
                            );
                            return true;
                        }
                    } catch (e) {
                        var bb = bridge();
                        if (bb && typeof bb.notifyError === 'function') {
                            try { bb.notifyError(NONCE, 'Download link expired or was blocked - please retry the export'); } catch (_) {}
                        }
                    }
                    return false;
                }
                Object.defineProperty(window, '__museHandleDownloadHref', { value: handleHref, configurable: true });

                function interceptable(a) {
                    if (!a || !a.hasAttribute || !a.hasAttribute('download')) { return null; }
                    var href = a.getAttribute('href') || a.href || '';
                    if (href.indexOf('blob:') === 0 || href.indexOf('data:') === 0) {
                        return { href: href, name: a.getAttribute('download') || a.download || '' };
                    }
                    return null;
                }

                // Programmatic <a download>.click() used by React / Next.js export buttons.
                var origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    var info = interceptable(this);
                    if (info) { handleHref(info.href, info.name); return; }
                    return origAnchorClick.apply(this, arguments);
                };

                // FileSaver-style detached anchors: a.dispatchEvent(new MouseEvent('click')).
                HTMLAnchorElement.prototype.dispatchEvent = function(ev) {
                    try {
                        if (ev && ev.type === 'click') {
                            var info = interceptable(this);
                            if (info) { handleHref(info.href, info.name); return true; }
                        }
                    } catch (e) {}
                    return EventTarget.prototype.dispatchEvent.call(this, ev);
                };

                // Real user taps on blob: / data: download links.
                document.addEventListener('click', function(e) {
                    var t = e.target;
                    var a = (t && t.closest) ? t.closest('a') : null;
                    var info = interceptable(a);
                    if (info) {
                        e.preventDefault();
                        e.stopImmediatePropagation();
                        handleHref(info.href, info.name);
                    }
                }, true);
            } catch (e) {
                console.warn('[MusePatch] Download interceptor error:', e);
            }

            // =========================================================================
            // 4. KEYBOARD ENTER -> NEWLINE (ON-SCREEN SEND BUTTON IS THE ONLY SUBMIT)
            // =========================================================================
            try {
                function isChatField(el) {
                    if (!el || el.nodeType !== 1) { return false; }
                    var tag = (el.tagName || '').toUpperCase();
                    if (tag === 'TEXTAREA') { return !el.readOnly && !el.disabled; }
                    return !!el.isContentEditable;
                }

                function insertNewline(el) {
                    var tag = (el.tagName || '').toUpperCase();
                    if (tag === 'TEXTAREA') {
                        var ok = false;
                        try { ok = document.execCommand('insertText', false, '\n'); } catch (e) {}
                        if (ok) { return; }
                        var start = el.selectionStart || 0;
                        var end = el.selectionEnd || 0;
                        var val = el.value || '';
                        var desc = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value');
                        if (desc && desc.set) { desc.set.call(el, val.slice(0, start) + '\n' + val.slice(end)); }
                        else { el.value = val.slice(0, start) + '\n' + val.slice(end); }
                        el.selectionStart = el.selectionEnd = start + 1;
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                        return;
                    }
                    // ProseMirror / TipTap / Lexical / plain contentEditable
                    var synth = new KeyboardEvent('keydown', {
                        key: 'Enter', code: 'Enter', keyCode: 13, which: 13,
                        shiftKey: true, bubbles: true, cancelable: true
                    });
                    try { Object.defineProperty(synth, '__museSynthetic', { value: true }); } catch (e) {}
                    el.dispatchEvent(synth);
                    if (!synth.defaultPrevented) {
                        try { document.execCommand('insertLineBreak'); } catch (e) {}
                    }
                }

                function onKey(e) {
                    if (!CFG.enterNewline || e.__museSynthetic || !e.isTrusted) { return; }
                    if (e.isComposing || e.keyCode === 229) { return; }
                    if (!(e.key === 'Enter' || e.keyCode === 13)) { return; }
                    if (e.shiftKey || e.ctrlKey || e.metaKey || e.altKey) { return; }
                    var el = document.activeElement;
                    if (!isChatField(el)) { return; }
                    e.preventDefault();
                    e.stopImmediatePropagation();
                    if (e.type === 'keydown') { insertNewline(el); }
                }

                window.addEventListener('keydown', onKey, true);
                window.addEventListener('keypress', onKey, true);
            } catch (e) {
                console.warn('[MusePatch] Keyboard interceptor error:', e);
            }
        })();
    """.trimIndent()
}
