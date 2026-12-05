package com.custom.multimuse.web

import org.json.JSONObject

/**
 * JavaScript injected at document-start (and re-verified on page start/finish when the WebView lacks DOCUMENT_START_SCRIPT).
 *
 * v11 Ultra Engine:
 *  1. Smart Page-Visibility spoof with controlled Foreground Wake Pulse (fixes "Muse warming up" WITHOUT breaking reconnects).
 *  2. Native Android Push Notification bridge (Web Notification + ServiceWorker.showNotification -> deep-link to slot).
 *  3. Zero-fail Blob / data: / signed-URL streaming downloader (captures Blobs at createObjectURL() time, 1 MB chunks).
 *  4. Mobile keyboard Enter -> newline (IME-composition safe for Bangla / Gboard / CJK).
 *  5. WebSocket + Fetch Transport Supervisor & Zombie Socket Healer (detects silent NAT/MIUI drops, sends real HEAD heartbeats,
 *     exposes window.__museSoftWake(reason, forceWsReset) to cleanly heal stalled sockets & resync scheduled tasks).
 *  6. Stuck-State DOM Watchdog ("Still sending", "Couldn't refresh scheduled tasks", "Sorry, I ran into a problem") + Draft Vault.
 *  7. Mobile Split-Pane & Drawer Layout Rescue (fixes crushed right-side task output panels like "Start Wave 2 delivery" with
 *     horizontal snap-scroll + 1-tap "⇄ Detail / Steps" pill + top-header overlap protection).
 *
 * Every native call carries a per-WebView secret NONCE, so third-party frames cannot drive the bridge.
 */
object MuseJsPayloads {

    data class Config(
        val keepAliveSpoof: Boolean,
        val enterNewline: Boolean,
        val notifications: Boolean,
        val layoutFix: Boolean = true,
        val autoHeal: Boolean = true,
        val isDesktop: Boolean = false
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
            CFG.layoutFix = ${cfg.layoutFix};
            CFG.autoHeal = ${cfg.autoHeal};
            CFG.isDesktop = ${cfg.isDesktop};

            var ALLOW_WAKE_PULSE = false;

            function bridge() {
                return window.MuseBridge || null;
            }

            // =========================================================================
            // 1. ANTI-SLEEP & CONTROLLED FOREGROUND WAKE PULSE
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

                // Capture-phase swallow registered FIRST, so background sleep events are suppressed.
                // Controlled wake pulses (ALLOW_WAKE_PULSE) pass through so Muse reconnects dead sockets on resume.
                var swallowed = ['visibilitychange', 'webkitvisibilitychange', 'pagehide', 'freeze', 'blur'];
                function swallow(e) {
                    if (ALLOW_WAKE_PULSE) { return; }
                    if (CFG.spoof && (e.target === window || e.target === document)) {
                        e.stopImmediatePropagation();
                    }
                }
                for (var i = 0; i < swallowed.length; i++) {
                    window.addEventListener(swallowed[i], swallow, true);
                    document.addEventListener(swallowed[i], swallow, true);
                }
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
            // 3. ZERO-FAIL BLOB & STREAMING DOWNLOADER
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

                var origAnchorClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    var info = interceptable(this);
                    if (info) { handleHref(info.href, info.name); return; }
                    return origAnchorClick.apply(this, arguments);
                };

                HTMLAnchorElement.prototype.dispatchEvent = function(ev) {
                    try {
                        if (ev && ev.type === 'click') {
                            var info = interceptable(this);
                            if (info) { handleHref(info.href, info.name); return true; }
                        }
                    } catch (e) {}
                    return EventTarget.prototype.dispatchEvent.call(this, ev);
                };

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
            // 4. KEYBOARD ENTER -> NEWLINE (IME-COMPOSITION SAFE)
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

            // =========================================================================
            // 5. TRANSPORT SUPERVISOR: WEBSOCKET + FETCH TELEMETRY & ZOMBIE HEALER
            // =========================================================================
            var TELE = {
                wsSet: new Set(),
                lastNetAt: Date.now(),
                fetchErrors: 0,
                consecutiveFetchErrors: 0,
                lastHttpErr: 0,
                heartbeatFailing: false,
                stuckSendSince: 0,
                lastAutoHealAt: 0,
                taskRetryCount: 0,
                taskRetryWindowStart: 0,
                seenRespErrors: 0,
                lastReportedKey: ''
            };

            try {
                var NativeWS = window.WebSocket;
                if (typeof NativeWS === 'function') {
                    var WrappedWS = function(url, protocols) {
                        var ws = (protocols !== undefined) ? new NativeWS(url, protocols) : new NativeWS(url);
                        try {
                            ws.__museOpenedAt = Date.now();
                            ws.__museLastMsgAt = Date.now();
                            TELE.wsSet.add(ws);
                            ws.addEventListener('open', function() {
                                ws.__museLastMsgAt = Date.now();
                                TELE.lastNetAt = Date.now();
                            });
                            ws.addEventListener('message', function() {
                                ws.__museLastMsgAt = Date.now();
                                TELE.lastNetAt = Date.now();
                                TELE.consecutiveFetchErrors = 0;
                            });
                            var cleanup = function() { TELE.wsSet.delete(ws); };
                            ws.addEventListener('close', cleanup);
                            ws.addEventListener('error', function() {
                                TELE.fetchErrors++;
                                if (ws.readyState >= 2) { cleanup(); }
                            });
                        } catch (_) {}
                        return ws;
                    };
                    WrappedWS.prototype = NativeWS.prototype;
                    Object.setPrototypeOf(WrappedWS, NativeWS);
                    WrappedWS.CONNECTING = NativeWS.CONNECTING;
                    WrappedWS.OPEN = NativeWS.OPEN;
                    WrappedWS.CLOSING = NativeWS.CLOSING;
                    WrappedWS.CLOSED = NativeWS.CLOSED;
                    window.WebSocket = WrappedWS;
                }

                var origFetch = window.fetch ? window.fetch.bind(window) : null;
                if (origFetch) {
                    window.fetch = function(input, init) {
                        var p = origFetch(input, init);
                        p.then(function(resp) {
                            TELE.lastNetAt = Date.now();
                            if (resp && resp.ok) {
                                TELE.consecutiveFetchErrors = 0;
                            } else if (resp && (resp.status === 401 || resp.status === 403 || resp.status >= 500)) {
                                TELE.fetchErrors++;
                                TELE.consecutiveFetchErrors++;
                                TELE.lastHttpErr = resp.status;
                            }
                        }, function() {
                            TELE.fetchErrors++;
                            TELE.consecutiveFetchErrors++;
                        });
                        return p;
                    };
                }
            } catch (e) {
                console.warn('[MusePatch] Transport wrap error:', e);
            }

            function countOpenWs() {
                var n = 0;
                TELE.wsSet.forEach(function(ws) {
                    if (ws.readyState === 1) { n++; }
                    else if (ws.readyState >= 2) { TELE.wsSet.delete(ws); }
                });
                return n;
            }

            function clickScheduledTasksRetry() {
                try {
                    var btns = document.querySelectorAll('button, [role="button"]');
                    for (var i = 0; i < btns.length; i++) {
                        var txt = (btns[i].textContent || '').trim().toLowerCase();
                        if (txt === 'try again' || txt === 'retry') {
                            var parent = btns[i].parentElement;
                            var ptxt = parent ? (parent.textContent || '').toLowerCase() : '';
                            if (ptxt.indexOf('scheduled tasks') !== -1 || ptxt.indexOf('refresh') !== -1) {
                                btns[i].click();
                                return true;
                            }
                        }
                    }
                } catch (_) {}
                return false;
            }

            function softWake(reason, forceWsReset) {
                var now = Date.now();
                var closedCount = 0;
                try {
                    TELE.wsSet.forEach(function(ws) {
                        if (ws.readyState === 1) {
                            var idleMs = now - (ws.__museLastMsgAt || ws.__museOpenedAt || 0);
                            if (forceWsReset || idleMs > 60000) {
                                try {
                                    ws.close(4000, 'MuseSoftWake');
                                    closedCount++;
                                } catch (_) {}
                            }
                        }
                    });
                } catch (_) {}

                // Allow ONE controlled visibility/online/focus wake pulse so Muse's React/Relay client re-syncs
                try {
                    ALLOW_WAKE_PULSE = true;
                    window.dispatchEvent(new Event('online'));
                    window.dispatchEvent(new Event('focus'));
                    document.dispatchEvent(new Event('visibilitychange'));
                } catch (_) {
                } finally {
                    ALLOW_WAKE_PULSE = false;
                }

                setTimeout(function() {
                    clickScheduledTasksRetry();
                }, 650);

                return 'healed:' + String(reason || 'manual') + ':ws=' + closedCount;
            }
            Object.defineProperty(window, '__museSoftWake', { value: softWake, configurable: true });

            // Real lightweight network heartbeat (replaces dead mousemove-only approach)
            setInterval(function() {
                if (!CFG.spoof || !origFetch || !/^https?:/i.test(location.origin || '')) { return; }
                var now = Date.now();
                if (now - TELE.lastNetAt < 38000) { return; }
                if (!navigator.onLine) {
                    TELE.heartbeatFailing = true;
                    return;
                }
                var ctrl = (typeof AbortController !== 'undefined') ? new AbortController() : null;
                var timer = ctrl ? setTimeout(function() { try { ctrl.abort(); } catch (_) {} }, 8000) : null;
                origFetch(location.origin + '/favicon.ico?_mh=' + now, {
                    method: 'HEAD',
                    cache: 'no-store',
                    credentials: 'same-origin',
                    signal: ctrl ? ctrl.signal : undefined
                }).then(function() {
                    if (timer) { clearTimeout(timer); }
                    var wasFailing = TELE.heartbeatFailing;
                    TELE.heartbeatFailing = false;
                    TELE.lastNetAt = Date.now();
                    if (wasFailing) { softWake('heartbeat-recovered', true); }
                }, function() {
                    if (timer) { clearTimeout(timer); }
                    TELE.heartbeatFailing = true;
                });
            }, 45000);

            // =========================================================================
            // 6. STUCK-STATE DOM WATCHDOG + DRAFT VAULT (ZERO-REFLOW)
            // =========================================================================
            var DRAFT_KEY = '__muse_draft_v11_' + SLOT;

            function findActiveComposer() {
                var ta = document.querySelector('textarea:not([disabled]):not([readonly])');
                if (ta) { return ta; }
                var ce = document.querySelector('[contenteditable="true"]');
                return ce || null;
            }

            function backupDraft() {
                try {
                    var el = findActiveComposer();
                    if (!el) { return ''; }
                    var val = (el.tagName === 'TEXTAREA') ? (el.value || '') : (el.textContent || '');
                    if (val.trim().length > 0) {
                        sessionStorage.setItem(DRAFT_KEY, val);
                        return val;
                    }
                } catch (_) {}
                return '';
            }
            Object.defineProperty(window, '__museBackupDraft', { value: backupDraft, configurable: true });

            function restoreDraftIfSaved() {
                try {
                    var saved = sessionStorage.getItem(DRAFT_KEY);
                    if (!saved) { return; }
                    var el = findActiveComposer();
                    if (!el) { return; }
                    var cur = (el.tagName === 'TEXTAREA') ? (el.value || '') : (el.textContent || '');
                    if (cur.trim().length > 0) {
                        sessionStorage.removeItem(DRAFT_KEY);
                        return;
                    }
                    if (el.tagName === 'TEXTAREA') {
                        var desc = Object.getOwnPropertyDescriptor(HTMLTextAreaElement.prototype, 'value');
                        if (desc && desc.set) { desc.set.call(el, saved); } else { el.value = saved; }
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                    } else {
                        el.textContent = saved;
                        el.dispatchEvent(new Event('input', { bubbles: true }));
                    }
                    sessionStorage.removeItem(DRAFT_KEY);
                } catch (_) {}
            }

            setTimeout(restoreDraftIfSaved, 1800);
            setTimeout(restoreDraftIfSaved, 4000);

            function runHealthWatchdog() {
                try {
                    var body = document.body;
                    if (!body) { return; }
                    // Use cheap textContent (never innerText) to avoid forcing synchronous layout reflow!
                    var rawText = body.textContent || '';
                    var low = rawText.toLowerCase();
                    var now = Date.now();

                    // 1) Detect "Still sending" stall
                    var hasStillSending = low.indexOf('still sending') !== -1;
                    if (hasStillSending) {
                        if (TELE.stuckSendSince === 0) { TELE.stuckSendSince = now; }
                    } else {
                        TELE.stuckSendSince = 0;
                    }
                    var stuckSec = TELE.stuckSendSince > 0 ? Math.floor((now - TELE.stuckSendSince) / 1000) : 0;

                    // 2) Detect "Couldn't refresh scheduled tasks"
                    var tasksFailed = low.indexOf("couldn't refresh scheduled tasks") !== -1 ||
                                      low.indexOf('could not refresh scheduled tasks') !== -1;

                    // 3) Detect NEW "Sorry, I ran into a problem while responding"
                    var respErrMatches = low.split('ran into a problem while responding').length - 1;
                    var newRespError = respErrMatches > TELE.seenRespErrors;
                    if (newRespError) { TELE.seenRespErrors = respErrMatches; }
                    if (respErrMatches < TELE.seenRespErrors) { TELE.seenRespErrors = respErrMatches; }

                    // 4) Detect active agent work
                    var activeTasks = 0;
                    if (low.indexOf('in progress') !== -1 || low.indexOf('checking ') !== -1 || low.indexOf('launched subagent') !== -1) {
                        activeTasks = 1;
                    }

                    // 5) Autonomous Soft-Heal (rate-limited so it never loops)
                    if (CFG.autoHeal && navigator.onLine) {
                        if (stuckSec >= 22 && now - TELE.lastAutoHealAt > 60000) {
                            TELE.lastAutoHealAt = now;
                            softWake('auto-stuck-send', true);
                        } else if (tasksFailed) {
                            if (now - TELE.taskRetryWindowStart > 90000) {
                                TELE.taskRetryWindowStart = now;
                                TELE.taskRetryCount = 0;
                            }
                            if (TELE.taskRetryCount < 2 && now - TELE.lastAutoHealAt > 12000) {
                                TELE.taskRetryCount++;
                                TELE.lastAutoHealAt = now;
                                softWake('auto-tasks-retry', TELE.taskRetryCount >= 2);
                            }
                        }
                    }

                    var openWs = countOpenWs();
                    var state = 'OK';
                    var detail = '';
                    if (!navigator.onLine) {
                        state = 'OFFLINE';
                        detail = 'Device offline';
                    } else if (stuckSec >= 18) {
                        state = 'STUCK_SEND';
                        detail = 'Message stuck sending (' + stuckSec + 's)';
                    } else if (tasksFailed) {
                        state = 'TASKS_FAILED';
                        detail = 'Scheduled tasks refresh failed';
                    } else if (TELE.heartbeatFailing || TELE.consecutiveFetchErrors >= 3) {
                        state = 'STALE';
                        detail = TELE.lastHttpErr ? ('HTTP ' + TELE.lastHttpErr + ' / stalled link') : 'Network heartbeat stalled';
                    } else if (newRespError) {
                        state = 'RESPONSE_ERROR';
                        detail = 'Muse reported a response error';
                    }

                    var key = state + '|' + openWs + '|' + activeTasks + '|' + (stuckSec >= 18 ? Math.floor(stuckSec / 5) : 0) + '|' + TELE.fetchErrors;
                    if (key !== TELE.lastReportedKey) {
                        TELE.lastReportedKey = key;
                        var b = bridge();
                        if (b && typeof b.reportHealthState === 'function') {
                            b.reportHealthState(NONCE, state, openWs, activeTasks, stuckSec, TELE.fetchErrors, detail);
                        }
                    }
                } catch (_) {}
            }
            setInterval(runHealthWatchdog, 4000);

            // =========================================================================
            // 7. MOBILE SPLIT-PANE & DRAWER LAYOUT RESCUE (FIXES CRUSHED RIGHT PANE)
            // =========================================================================
            var SPLIT_STYLE_ID = '__muse_mobile_fix_style__';
            var TOGGLE_BTN_ID = '__muse_pane_toggle__';
            var activeSplitContainer = null;

            function ensureLayoutStyle() {
                if (document.getElementById(SPLIT_STYLE_ID)) { return; }
                var st = document.createElement('style');
                st.id = SPLIT_STYLE_ID;
                st.textContent =
                    'html.muse-mobile-fix [data-muse-split-fixed="1"]{' +
                    '  display:flex !important;' +
                    '  flex-direction:row !important;' +
                    '  flex-wrap:nowrap !important;' +
                    '  overflow-x:auto !important;' +
                    '  -webkit-overflow-scrolling:touch !important;' +
                    '  scroll-snap-type:x proximity !important;' +
                    '  scroll-behavior:smooth !important;' +
                    '}' +
                    'html.muse-mobile-fix [data-muse-pane="left"]{' +
                    '  flex:0 0 88vw !important;' +
                    '  min-width:88vw !important;' +
                    '  max-width:92vw !important;' +
                    '  scroll-snap-align:start !important;' +
                    '  overflow-y:auto !important;' +
                    '}' +
                    'html.muse-mobile-fix [data-muse-pane="right"]{' +
                    '  flex:0 0 94vw !important;' +
                    '  min-width:94vw !important;' +
                    '  max-width:96vw !important;' +
                    '  scroll-snap-align:start !important;' +
                    '  overflow-y:auto !important;' +
                    '  overflow-x:auto !important;' +
                    '  word-break:normal !important;' +
                    '  overflow-wrap:break-word !important;' +
                    '  padding-right:16px !important;' +
                    '  box-sizing:border-box !important;' +
                    '}' +
                    '#' + TOGGLE_BTN_ID + '{' +
                    '  position:fixed;right:14px;bottom:76px;z-index:2147483640;' +
                    '  background:linear-gradient(135deg,#4F46E5,#7C3AED);color:#FFFFFF;' +
                    '  border:1px solid rgba(255,255,255,0.22);border-radius:999px;' +
                    '  padding:9px 14px;font:700 12px/1 system-ui,-apple-system,sans-serif;' +
                    '  box-shadow:0 6px 20px rgba(0,0,0,0.45);display:none;align-items:center;gap:6px;' +
                    '  touch-action:manipulation;user-select:none;-webkit-user-select:none;' +
                    '}';
                (document.head || document.documentElement).appendChild(st);
            }

            function ensurePaneToggleBtn() {
                var btn = document.getElementById(TOGGLE_BTN_ID);
                if (btn) { return btn; }
                btn = document.createElement('button');
                btn.id = TOGGLE_BTN_ID;
                btn.type = 'button';
                btn.textContent = '⇄ Detail';
                btn.addEventListener('click', function(ev) {
                    ev.preventDefault();
                    ev.stopPropagation();
                    if (!activeSplitContainer) { return; }
                    var maxScroll = activeSplitContainer.scrollWidth - activeSplitContainer.clientWidth;
                    if (activeSplitContainer.scrollLeft < maxScroll * 0.45) {
                        activeSplitContainer.scrollTo({ left: maxScroll, behavior: 'smooth' });
                        btn.textContent = '⇄ Steps';
                    } else {
                        activeSplitContainer.scrollTo({ left: 0, behavior: 'smooth' });
                        btn.textContent = '⇄ Detail';
                    }
                }, true);
                if (document.body) { document.body.appendChild(btn); }
                return btn;
            }

            function hidePaneToggle() {
                activeSplitContainer = null;
                var btn = document.getElementById(TOGGLE_BTN_ID);
                if (btn) { btn.style.display = 'none'; }
            }

            function scanAndFixSplitPanes() {
                try {
                    var html = document.documentElement;
                    if (!CFG.layoutFix || CFG.isDesktop || window.innerWidth >= 700) {
                        html.classList.remove('muse-mobile-fix');
                        hidePaneToggle();
                        return;
                    }
                    html.classList.add('muse-mobile-fix');
                    ensureLayoutStyle();

                    // Already fixed and still mounted/visible?
                    if (activeSplitContainer && document.body && document.body.contains(activeSplitContainer)) {
                        var ar = activeSplitContainer.getBoundingClientRect();
                        if (ar.width > 120 && ar.height > 180) {
                            var bExist = ensurePaneToggleBtn();
                            if (bExist) { bExist.style.display = 'inline-flex'; }
                            return;
                        }
                    }

                    // Scan visible containers inside overlays/dialogs/drawers for crushed 2-column split views
                    var vw = window.innerWidth;
                    var found = null;
                    var candidates = document.querySelectorAll('[role="dialog"] div, aside div, section div, main div');
                    var limit = Math.min(candidates.length, 450);
                    for (var i = 0; i < limit; i++) {
                        var el = candidates[i];
                        if (el.getAttribute('data-muse-split-fixed') === '1') {
                            var rr = el.getBoundingClientRect();
                            if (rr.width > 120 && rr.height > 180) { found = el; break; }
                            continue;
                        }
                        if (el.children.length < 2 || el.children.length > 3) { continue; }
                        var rect = el.getBoundingClientRect();
                        if (rect.width < vw * 0.72 || rect.height < 220) { continue; }
                        var c0 = el.children[0];
                        var c1 = el.children[1];
                        if (!c0 || !c1) { continue; }
                        var r0 = c0.getBoundingClientRect();
                        var r1 = c1.getBoundingClientRect();
                        // Side-by-side layout where right pane is crushed to a narrow unreadable strip (< 180px)
                        var sideBySide = Math.abs(r0.top - r1.top) < 60 && r1.left >= r0.right - 12;
                        var rightCrushed = r0.width >= vw * 0.48 && r1.width >= 18 && r1.width < Math.min(185, vw * 0.44);
                        var tallEnough = r0.height > 180 && r1.height > 120;
                        if (sideBySide && rightCrushed && tallEnough) {
                            el.setAttribute('data-muse-split-fixed', '1');
                            c0.setAttribute('data-muse-pane', 'left');
                            c1.setAttribute('data-muse-pane', 'right');
                            found = el;
                            break;
                        }
                    }

                    if (found) {
                        activeSplitContainer = found;
                        var btn = ensurePaneToggleBtn();
                        if (btn) {
                            btn.style.display = 'inline-flex';
                            var isRight = found.scrollLeft > (found.scrollWidth - found.clientWidth) * 0.45;
                            btn.textContent = isRight ? '⇄ Steps' : '⇄ Detail';
                        }
                    } else {
                        hidePaneToggle();
                    }
                } catch (_) {}
            }

            Object.defineProperty(window, '__museRefreshLayoutFix', { value: scanAndFixSplitPanes, configurable: true });
            setInterval(scanAndFixSplitPanes, 1200);
        })();
    """.trimIndent()
}
