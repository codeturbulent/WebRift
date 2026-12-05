(function () {
    if (window.__webriftGeckoPatched) return;
    window.__webriftGeckoPatched = true;

    const pageWin = window.wrappedJSObject || window;
    const pageDoc = document.wrappedJSObject || document;

    let currentCss = "";
    let keepVisible = false;
    let pullToRefresh = false;
    let lastCustomJs = "";
    let observerAttached = false;
    let scrollPatched = false;
    let configApplied = false;

    function exportToPage(fn) {
        return typeof exportFunction === "function" ? exportFunction(fn, pageWin) : fn;
    }

    function sendNativeSafe(payload) {
        try {
            return browser.runtime.sendNativeMessage("webrift", payload);
        } catch (e) {
            return Promise.reject(e);
        }
    }

    function applyVisibilityShim() {
        if (window.__webriftVisPatched) return;
        window.__webriftVisPatched = true;
        try {
            const docProto = Document.prototype;
            const origHidden = Object.getOwnPropertyDescriptor(docProto, "hidden");
            const origVis = Object.getOwnPropertyDescriptor(docProto, "visibilityState");
            const origWebkitHidden = Object.getOwnPropertyDescriptor(docProto, "webkitHidden");
            const origHasFocus = document.hasFocus.bind(document);

            const getHidden = exportToPage(function () {
                if (keepVisible) return false;
                try {
                    return origHidden && origHidden.get ? !!origHidden.get.call(document) : false;
                } catch (e) {
                    return false;
                }
            });
            const getVisibilityState = exportToPage(function () {
                if (keepVisible) return "visible";
                try {
                    return origVis && origVis.get ? String(origVis.get.call(document)) : "visible";
                } catch (e) {
                    return "visible";
                }
            });
            const getWebkitHidden = exportToPage(function () {
                if (keepVisible) return false;
                try {
                    return origWebkitHidden && origWebkitHidden.get ? !!origWebkitHidden.get.call(document) : false;
                } catch (e) {
                    return false;
                }
            });
            const patchedHasFocus = exportToPage(function () {
                if (keepVisible) return true;
                try {
                    return !!origHasFocus();
                } catch (e) {
                    return true;
                }
            });

            Object.defineProperty(pageDoc, "hidden", {
                configurable: true,
                get: getHidden
            });
            Object.defineProperty(pageDoc, "visibilityState", {
                configurable: true,
                get: getVisibilityState
            });
            Object.defineProperty(pageDoc, "webkitHidden", {
                configurable: true,
                get: getWebkitHidden
            });
            pageDoc.hasFocus = patchedHasFocus;

            const swallow = function (e) {
                if (keepVisible) {
                    e.stopImmediatePropagation();
                }
            };
            document.addEventListener("visibilitychange", swallow, true);
            window.addEventListener("visibilitychange", swallow, true);
            window.addEventListener("pagehide", swallow, true);
        } catch (e) {}
    }

    function setupNotificationBridge() {
        if (window.__webriftNotifyPatched) return;
        window.__webriftNotifyPatched = true;
        try {
            if (typeof pageWin.Proxy !== "function" || typeof cloneInto !== "function") {
                return;
            }
            const baseNotify = typeof pageWin.Notification === "function"
                ? pageWin.Notification
                : pageWin.Object;

            const makeNotificationInstance = function (args) {
                const title = args && args.length > 0 ? String(args[0] || "") : "";
                const opts = args && args.length > 1 ? args[1] : null;
                const body = (opts && opts.body) ? String(opts.body) : "";
                sendNativeSafe({
                    type: "notify",
                    title: title,
                    body: body
                }).catch(() => {});

                const inst = new pageWin.Object();
                inst.title = title;
                inst.body = body;
                inst.close = exportToPage(function () {});
                return inst;
            };

            const requestPermFn = exportToPage(function (cb) {
                if (typeof cb === "function") {
                    try { cb("granted"); } catch (e) {}
                }
                return pageWin.Promise ? pageWin.Promise.resolve("granted") : Promise.resolve("granted");
            });

            const notifyHandler = cloneInto({
                construct: function (target, args) {
                    return makeNotificationInstance(args);
                },
                apply: function (target, thisArg, args) {
                    return makeNotificationInstance(args);
                },
                get: function (target, prop, receiver) {
                    if (prop === "permission") return "granted";
                    if (prop === "requestPermission") return requestPermFn;
                    return pageWin.Reflect.get(target, prop, receiver);
                }
            }, pageWin, { cloneFunctions: true });

            pageWin.Notification = new pageWin.Proxy(baseNotify, notifyHandler);
        } catch (e) {}
    }

    function setupCallBridge() {
        if (window.__webriftCallPatched) return;
        window.__webriftCallPatched = true;
        try {
            const activePeers = new Set();
            const activeMicTracks = new Set();
            const syncCall = function () {
                const hasMic = activeMicTracks.size > 0;
                const hasPeer = activePeers.size > 0;
                sendNativeSafe({
                    type: "callState",
                    active: hasMic || hasPeer,
                    hasMic: hasMic
                }).catch(() => {});
            };

            if (pageWin.navigator && pageWin.navigator.mediaDevices && pageWin.navigator.mediaDevices.getUserMedia) {
                const mediaDevices = pageWin.navigator.mediaDevices;
                const origGum = mediaDevices.getUserMedia.bind(mediaDevices);
                mediaDevices.getUserMedia = exportToPage(function (constraints) {
                    const p = origGum(constraints);
                    return new pageWin.Promise(exportToPage(function (resolve, reject) {
                        p.then(
                            exportToPage(function (stream) {
                                try {
                                    const tracks = stream && stream.getAudioTracks ? stream.getAudioTracks() : [];
                                    for (let i = 0; i < tracks.length; i++) {
                                        const t = tracks[i];
                                        if (t && t.readyState === "live") {
                                            activeMicTracks.add(t);
                                            t.addEventListener("ended", exportToPage(function () {
                                                activeMicTracks.delete(t);
                                                syncCall();
                                            }));
                                        }
                                    }
                                    syncCall();
                                } catch (e) {}
                                resolve(stream);
                            }),
                            exportToPage(function (err) {
                                reject(err);
                            })
                        );
                    }));
                });
            }

            if (pageWin.RTCPeerConnection &&
                typeof pageWin.Proxy === "function" &&
                typeof cloneInto === "function"
            ) {
                const OrigRtc = pageWin.RTCPeerConnection;
                const rtcHandler = cloneInto({
                    construct: function (target, args) {
                        const pc = Reflect.construct(target, args);
                        try {
                            const updatePc = exportToPage(function () {
                                const st = pc.connectionState || pc.iceConnectionState || "";
                                if (st === "connected" || st === "connecting" || st === "checking") {
                                    activePeers.add(pc);
                                } else if (st === "closed" || st === "failed" || st === "disconnected") {
                                    activePeers.delete(pc);
                                }
                                syncCall();
                            });
                            pc.addEventListener("connectionstatechange", updatePc);
                            pc.addEventListener("iceconnectionstatechange", updatePc);
                            const origClose = pc.close.bind(pc);
                            pc.close = exportToPage(function () {
                                activePeers.delete(pc);
                                syncCall();
                                return origClose();
                            });
                        } catch (e) {}
                        return pc;
                    }
                }, pageWin, { cloneFunctions: true });

                pageWin.RTCPeerConnection = new pageWin.Proxy(OrigRtc, rtcHandler);
            }
        } catch (e) {}
    }

    function applyCss() {
        const trimmed = (currentCss || "").trim();
        if (!trimmed) {
            try {
                if (window.__webriftSheet && document.adoptedStyleSheets) {
                    document.adoptedStyleSheets = Array.from(document.adoptedStyleSheets).filter(
                        (s) => s !== window.__webriftSheet
                    );
                    window.__webriftSheetVal = "";
                }
            } catch (e) {}
            const existing = document.getElementById("webrift-custom-css");
            if (existing) existing.remove();
            return;
        }

        let applied = false;
        try {
            if (document.adoptedStyleSheets !== undefined && typeof CSSStyleSheet === "function") {
                if (!window.__webriftSheet) {
                    window.__webriftSheet = new CSSStyleSheet();
                }
                if (window.__webriftSheetVal !== trimmed) {
                    window.__webriftSheet.replaceSync(trimmed);
                    window.__webriftSheetVal = trimmed;
                }
                const sheets = Array.from(document.adoptedStyleSheets);
                if (!sheets.includes(window.__webriftSheet)) {
                    document.adoptedStyleSheets = [...sheets, window.__webriftSheet];
                }
                applied = true;
            }
        } catch (e) {}

        if (applied) {
            const oldTag = document.getElementById("webrift-custom-css");
            if (oldTag) oldTag.remove();
            return;
        }

        const host = document.head || document.documentElement;
        if (!host) return;
        let style = document.getElementById("webrift-custom-css");
        if (!style) {
            style = document.createElement("style");
            style.id = "webrift-custom-css";
            host.appendChild(style);
        }
        if (style.textContent !== trimmed) {
            style.textContent = trimmed;
        }
    }

    function ensureCssGuard() {
        applyCss();
        if (observerAttached) return;
        const root = document.head || document.documentElement;
        if (!root) {
            document.addEventListener("DOMContentLoaded", () => ensureCssGuard(), { once: true });
            return;
        }
        observerAttached = true;
        let timer = null;
        new MutationObserver(() => {
            if (!currentCss) return;
            if (timer) return;
            timer = setTimeout(() => {
                timer = null;
                applyCss();
            }, 250);
        }).observe(root, { childList: true });
    }

    function setupScrollTracking() {
        if (!pullToRefresh || scrollPatched || window !== window.top) return;
        scrollPatched = true;
        let lastAtTop = null;
        window.addEventListener("touchstart", (e) => {
            if (!pullToRefresh) return;
            try {
                let atTop = (window.scrollY || (document.documentElement && document.documentElement.scrollTop) || 0) <= 1;
                if (atTop) {
                    let el = e.target;
                    while (el && el !== document && el !== document.documentElement) {
                        if (el.scrollTop && el.scrollTop > 1) {
                            atTop = false;
                            break;
                        }
                        el = el.parentElement;
                    }
                }
                if (lastAtTop === atTop) return;
                lastAtTop = atTop;
                sendNativeSafe({ type: "scrollTop", atTop: !!atTop }).catch(() => {});
            } catch (err) {}
        }, { passive: true, capture: true });
    }

    function runCustomJs(jsCode) {
        const trimmed = (jsCode || "").trim();
        if (!trimmed || trimmed === lastCustomJs) return;
        lastCustomJs = trimmed;
        const exec = () => {
            try {
                const host = document.head || document.documentElement;
                if (host) {
                    const script = document.createElement("script");
                    script.textContent = trimmed;
                    host.appendChild(script);
                    script.remove();
                    return;
                }
            } catch (e) {}
            try {
                if (typeof pageWin.eval === "function") {
                    pageWin.eval(trimmed);
                }
            } catch (err) {}
        };
        if (document.readyState === "loading") {
            document.addEventListener("DOMContentLoaded", exec, { once: true });
        } else {
            exec();
        }
    }

    function applyConfig(cfg) {
        if (!cfg) return;
        configApplied = true;
        keepVisible = !!cfg.keepVisible;
        pullToRefresh = !!cfg.pullToRefresh;
        currentCss = cfg.customCss || "";

        ensureCssGuard();
        setupScrollTracking();
        if (cfg.customJs) {
            runCustomJs(cfg.customJs);
        }
    }

    function connectAndFetchConfig(attempt) {
        try {
            const port = browser.runtime.connectNative("webrift");
            port.onMessage.addListener((msg) => {
                if (msg && msg.type === "config") {
                    applyConfig(msg);
                }
            });
        } catch (e) {}

        sendNativeSafe({ type: "getConfig" })
            .then((cfg) => applyConfig(cfg))
            .catch(() => {
                if (!configApplied && attempt < 5) {
                    setTimeout(() => connectAndFetchConfig(attempt + 1), 150);
                }
            });
    }

    // Synchronously install page-world shims at document_start before page scripts run.
    applyVisibilityShim();
    setupNotificationBridge();
    setupCallBridge();
    document.addEventListener("DOMContentLoaded", () => {
        if (currentCss) applyCss();
    });

    connectAndFetchConfig(0);
})();
