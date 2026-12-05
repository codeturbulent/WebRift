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

    function exportToPage(fn) {
        return typeof exportFunction === "function" ? exportFunction(fn, pageWin) : fn;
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
                return origHidden && origHidden.get ? !!origHidden.get.call(document) : false;
            });
            const getVisibilityState = exportToPage(function () {
                if (keepVisible) return "visible";
                return origVis && origVis.get ? String(origVis.get.call(document)) : "visible";
            });
            const getWebkitHidden = exportToPage(function () {
                if (keepVisible) return false;
                return origWebkitHidden && origWebkitHidden.get ? !!origWebkitHidden.get.call(document) : false;
            });
            const patchedHasFocus = exportToPage(function () {
                return keepVisible ? true : !!origHasFocus();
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
            const LiteNotification = function (title, options) {
                const body = (options && options.body) ? String(options.body) : "";
                try {
                    browser.runtime.sendNativeMessage("webrift", {
                        type: "notify",
                        title: String(title || ""),
                        body: body
                    });
                } catch (err) {}
                this.title = String(title || "");
                this.body = body;
                this.close = exportToPage(function () {});
            };
            const exportedCtor = exportToPage(LiteNotification);
            Object.defineProperty(exportedCtor, "permission", {
                configurable: true,
                get: exportToPage(function () {
                    return "granted";
                })
            });
            exportedCtor.requestPermission = exportToPage(function (cb) {
                if (typeof cb === "function") {
                    try { cb("granted"); } catch (e) {}
                }
                return pageWin.Promise ? pageWin.Promise.resolve("granted") : Promise.resolve("granted");
            });
            pageWin.Notification = exportedCtor;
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
                try {
                    browser.runtime.sendNativeMessage("webrift", {
                        type: "callState",
                        active: hasMic || hasPeer,
                        hasMic: hasMic
                    });
                } catch (e) {}
            };

            if (pageWin.navigator && pageWin.navigator.mediaDevices && pageWin.navigator.mediaDevices.getUserMedia) {
                const mediaDevices = pageWin.navigator.mediaDevices;
                const origGum = mediaDevices.getUserMedia.bind(mediaDevices);
                mediaDevices.getUserMedia = exportToPage(function (constraints) {
                    return origGum(constraints).then(function (stream) {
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
                        return stream;
                    });
                });
            }

            if (pageWin.RTCPeerConnection) {
                const OrigRtc = pageWin.RTCPeerConnection;
                const WrappedRtc = function () {
                    const args = Array.prototype.slice.call(arguments);
                    const pc = new OrigRtc(...args);
                    try {
                        const updatePc = function () {
                            const st = pc.connectionState || pc.iceConnectionState || "";
                            if (st === "connected" || st === "connecting" || st === "checking") {
                                activePeers.add(pc);
                            } else if (st === "closed" || st === "failed" || st === "disconnected") {
                                activePeers.delete(pc);
                            }
                            syncCall();
                        };
                        const exportedUpdatePc = exportToPage(updatePc);
                        pc.addEventListener("connectionstatechange", exportedUpdatePc);
                        pc.addEventListener("iceconnectionstatechange", exportedUpdatePc);
                        const origClose = pc.close.bind(pc);
                        pc.close = exportToPage(function () {
                            activePeers.delete(pc);
                            syncCall();
                            return origClose();
                        });
                    } catch (e) {}
                    return pc;
                };
                const exportedRtc = exportToPage(WrappedRtc);
                exportedRtc.prototype = OrigRtc.prototype;
                pageWin.RTCPeerConnection = exportedRtc;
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
                browser.runtime.sendNativeMessage("webrift", { type: "scrollTop", atTop: !!atTop });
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
        keepVisible = !!cfg.keepVisible;
        pullToRefresh = !!cfg.pullToRefresh;
        currentCss = cfg.customCss || "";

        ensureCssGuard();
        setupScrollTracking();
        if (cfg.customJs) {
            runCustomJs(cfg.customJs);
        }
    }

    // Synchronously install page-world shims at document_start before page scripts run.
    applyVisibilityShim();
    setupNotificationBridge();
    setupCallBridge();
    document.addEventListener("DOMContentLoaded", () => {
        if (currentCss) applyCss();
    });

    try {
        const port = browser.runtime.connectNative("webrift");
        port.onMessage.addListener((msg) => {
            if (msg && msg.type === "config") {
                applyConfig(msg);
            }
        });
    } catch (e) {}

    try {
        browser.runtime.sendNativeMessage("webrift", { type: "getConfig" })
            .then((cfg) => applyConfig(cfg))
            .catch(() => {});
    } catch (e) {}
})();
