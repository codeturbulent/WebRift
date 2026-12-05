(function () {
    if (window.__webriftGeckoPatched) return;
    window.__webriftGeckoPatched = true;

    let currentCss = "";
    let keepVisible = false;
    let pullToRefresh = false;

    function applyVisibilityShim() {
        if (window.__webriftVisPatched) return;
        window.__webriftVisPatched = true;
        try {
            const docProto = Document.prototype;
            const origHidden = Object.getOwnPropertyDescriptor(docProto, "hidden");
            const origVis = Object.getOwnPropertyDescriptor(docProto, "visibilityState");
            const origHasFocus = document.hasFocus.bind(document);

            Object.defineProperty(document, "hidden", {
                configurable: true,
                get: () => (keepVisible ? false : (origHidden && origHidden.get ? origHidden.get.call(document) : false))
            });
            Object.defineProperty(document, "visibilityState", {
                configurable: true,
                get: () => (keepVisible ? "visible" : (origVis && origVis.get ? origVis.get.call(document) : "visible"))
            });
            document.hasFocus = () => (keepVisible ? true : origHasFocus());

            const swallow = (e) => {
                if (keepVisible) e.stopImmediatePropagation();
            };
            document.addEventListener("visibilitychange", swallow, true);
            window.addEventListener("visibilitychange", swallow, true);
            window.addEventListener("pagehide", swallow, true);
        } catch (e) {}
    }

    function applyCss() {
        if (!currentCss) return;
        try {
            if (document.adoptedStyleSheets !== undefined && typeof CSSStyleSheet !== "undefined") {
                if (!window.__webriftSheet) {
                    window.__webriftSheet = new CSSStyleSheet();
                }
                if (window.__webriftSheetVal !== currentCss) {
                    window.__webriftSheet.replaceSync(currentCss);
                    window.__webriftSheetVal = currentCss;
                }
                const sheets = Array.from(document.adoptedStyleSheets);
                if (!sheets.includes(window.__webriftSheet)) {
                    document.adoptedStyleSheets = [...sheets, window.__webriftSheet];
                }
                return;
            }
        } catch (e) {}

        let style = document.getElementById("webrift-custom-css");
        if (!style) {
            style = document.createElement("style");
            style.id = "webrift-custom-css";
            (document.head || document.documentElement).appendChild(style);
        }
        if (style.textContent !== currentCss) {
            style.textContent = currentCss;
        }
    }

    function setupScrollTracking() {
        if (!pullToRefresh || window.__webriftScrollPatched) return;
        window.__webriftScrollPatched = true;
        let lastAtTop = null;
        window.addEventListener("touchstart", (e) => {
            try {
                let atTop = (window.scrollY || document.documentElement.scrollTop || 0) <= 1;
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

    function setupNotificationBridge() {
        if (window.__webriftNotifyPatched) return;
        window.__webriftNotifyPatched = true;
        try {
            const target = window.wrappedJSObject || window;
            const LiteNotification = function (title, options) {
                const body = (options && options.body) ? String(options.body) : "";
                browser.runtime.sendNativeMessage("webrift", {
                    type: "notify",
                    title: String(title || ""),
                    body: body
                });
                this.title = title;
                this.body = body;
                this.close = function () {};
            };
            LiteNotification.permission = "granted";
            LiteNotification.requestPermission = (cb) => {
                if (typeof cb === "function") cb("granted");
                return Promise.resolve("granted");
            };
            target.Notification = exportFunction ? exportFunction(LiteNotification, target) : LiteNotification;
        } catch (e) {}
    }

    function setupCustomJs(jsCode) {
        if (!jsCode || window.__webriftCustomJsDone) return;
        window.__webriftCustomJsDone = true;
        try {
            const script = document.createElement("script");
            script.textContent = jsCode;
            (document.head || document.documentElement).appendChild(script);
            script.remove();
        } catch (e) {}
    }

    browser.runtime.sendNativeMessage("webrift", { type: "getConfig" })
        .then((cfg) => {
            if (!cfg) return;
            keepVisible = !!cfg.keepVisible;
            pullToRefresh = !!cfg.pullToRefresh;
            currentCss = cfg.customCss || "";

            applyVisibilityShim();
            setupScrollTracking();
            setupNotificationBridge();

            if (currentCss) {
                applyCss();
                if (document.documentElement) {
                    let timer = null;
                    new MutationObserver(() => {
                        if (timer) return;
                        timer = setTimeout(() => {
                            timer = null;
                            applyCss();
                        }, 300);
                    }).observe(document.head || document.documentElement, { childList: true });
                }
            }

            if (cfg.customJs) {
                if (document.readyState === "loading") {
                    document.addEventListener("DOMContentLoaded", () => setupCustomJs(cfg.customJs), { once: true });
                } else {
                    setupCustomJs(cfg.customJs);
                }
            }
        })
        .catch(() => {});
})();
