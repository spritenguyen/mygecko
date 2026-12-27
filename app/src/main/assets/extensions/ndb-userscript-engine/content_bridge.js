"use strict";

(function () {
  // Guard against double initialization in the same frame
  if (window.__NDB_USERSCRIPT_BRIDGE_LOADED__) return;
  window.__NDB_USERSCRIPT_BRIDGE_LOADED__ = true;

  const isTopFrame = (function () {
    try {
      return window === window.top;
    } catch (_) {
      return false;
    }
  })();

  const menuCallbacks = new Map();
  const executedScriptIds = new Set();
  let menuCounter = 0;
  let lastKnownUrl = window.location.href;

  browser.runtime.onMessage.addListener((msg) => {
    if (!msg || msg.action !== "invokeMenuCommand") return;
    const cb = menuCallbacks.get(msg.commandId);
    if (typeof cb === "function") {
      try {
        cb();
      } catch (err) {
        console.error("[NDB Userscript] Menu command error:", err);
      }
    }
  });

  function sendToNative(payload) {
    return browser.runtime.sendMessage(payload).catch((err) => ({
      ok: false,
      error: err && err.message ? err.message : String(err)
    }));
  }

  function decodeBase64ToUint8Array(base64) {
    const binary = atob(base64 || "");
    const len = binary.length;
    const bytes = new Uint8Array(len);
    for (let i = 0; i < len; i++) {
      bytes[i] = binary.charCodeAt(i);
    }
    return bytes;
  }

  function encodeArrayBufferToBase64(buf) {
    const bytes = new Uint8Array(buf);
    let binary = "";
    const chunk = 0x8000;
    for (let i = 0; i < bytes.length; i += chunk) {
      binary += String.fromCharCode.apply(null, bytes.subarray(i, i + chunk));
    }
    return btoa(binary);
  }

  function findPageScriptNonce() {
    try {
      const el = document.querySelector("script[nonce]");
      return el ? (el.nonce || el.getAttribute("nonce") || "") : "";
    } catch (_) {
      return "";
    }
  }

  function injectStyle(cssText) {
    const style = document.createElement("style");
    style.type = "text/css";
    style.textContent = String(cssText || "");
    const parent = document.head || document.documentElement;
    if (parent) {
      parent.appendChild(style);
    } else {
      document.addEventListener(
        "DOMContentLoaded",
        () => {
          (document.head || document.documentElement).appendChild(style);
        },
        { once: true }
      );
    }
    return style;
  }

  function whenBodyReady(fn) {
    if (document.body) {
      fn();
      return;
    }
    const obs = new MutationObserver(() => {
      if (document.body) {
        obs.disconnect();
        fn();
      }
    });
    obs.observe(document.documentElement || document, { childList: true, subtree: true });
  }

  function reportRun(scriptId, scriptName, world, status, errorMessage) {
    sendToNative({
      action: "scriptRunReport",
      scriptId,
      scriptName: String(scriptName || "Userscript"),
      pageUrl: window.location.href,
      world: String(world || "content"),
      status: String(status || "running"),
      errorMessage: String(errorMessage || "")
    });
  }

  function reportLog(scriptId, scriptName, level, message) {
    sendToNative({
      action: "scriptLog",
      scriptId,
      scriptName: String(scriptName || "Userscript"),
      pageUrl: window.location.href,
      level: String(level || "log"),
      message: String(message || "")
    });
  }

  function formatLogArgs(args) {
    const parts = [];
    for (let i = 0; i < args.length; i++) {
      const v = args[i];
      if (typeof v === "string") {
        parts.push(v);
      } else {
        try {
          parts.push(JSON.stringify(v));
        } catch (_) {
          parts.push(String(v));
        }
      }
    }
    return parts.join(" ").slice(0, 1000);
  }

  function createGmSandbox(scriptObj) {
    const scriptId = scriptObj.id;
    const storageCache = Object.create(null);
    if (scriptObj.storage && typeof scriptObj.storage === "object") {
      for (const key of Object.keys(scriptObj.storage)) {
        try {
          storageCache[key] = JSON.parse(scriptObj.storage[key]);
        } catch (_) {
          storageCache[key] = scriptObj.storage[key];
        }
      }
    }

    const valueListeners = new Map();
    let listenerSeq = 0;

    function notifyValueListeners(name, oldVal, newVal) {
      valueListeners.forEach((entry) => {
        if (entry.key === name && typeof entry.cb === "function") {
          try {
            entry.cb(name, oldVal, newVal, false);
          } catch (e) {
            console.error("[NDB Userscript] Value listener error:", e);
          }
        }
      });
    }

    function GM_getValue(key, defaultValue) {
      const k = String(key);
      return Object.prototype.hasOwnProperty.call(storageCache, k)
        ? storageCache[k]
        : defaultValue;
    }

    function GM_setValue(key, value) {
      const k = String(key);
      const oldVal = storageCache[k];
      storageCache[k] = value;
      const serialized = JSON.stringify(value === undefined ? null : value);
      sendToNative({
        action: "gmSetValue",
        scriptId,
        key: k,
        valueJson: serialized
      });
      notifyValueListeners(k, oldVal, value);
    }

    function GM_deleteValue(key) {
      const k = String(key);
      const oldVal = storageCache[k];
      delete storageCache[k];
      sendToNative({
        action: "gmDeleteValue",
        scriptId,
        key: k
      });
      notifyValueListeners(k, oldVal, undefined);
    }

    function GM_listValues() {
      return Object.keys(storageCache);
    }

    function GM_addValueChangeListener(key, cb) {
      const id = ++listenerSeq;
      valueListeners.set(id, { key: String(key), cb });
      return id;
    }

    function GM_removeValueChangeListener(id) {
      valueListeners.delete(id);
    }

    function GM_addStyle(css) {
      return injectStyle(css);
    }

    function GM_openInTab(url, optionsOrLoadInBackground) {
      let active = true;
      if (typeof optionsOrLoadInBackground === "boolean") {
        active = !optionsOrLoadInBackground;
      } else if (optionsOrLoadInBackground && typeof optionsOrLoadInBackground === "object") {
        if (typeof optionsOrLoadInBackground.active === "boolean") {
          active = optionsOrLoadInBackground.active;
        }
      }
      sendToNative({
        action: "gmOpenInTab",
        url: String(url || ""),
        active
      });
      return { close: function () {}, closed: false };
    }

    function GM_setClipboard(data) {
      sendToNative({
        action: "gmSetClipboard",
        text: String(data == null ? "" : data)
      });
    }

    function GM_notification(detailsOrText, title) {
      let notifTitle = scriptObj.name || "Userscript";
      let notifText = "";
      if (detailsOrText && typeof detailsOrText === "object") {
        notifTitle = detailsOrText.title || notifTitle;
        notifText = detailsOrText.text || "";
      } else {
        notifText = String(detailsOrText || "");
        if (title) notifTitle = String(title);
      }
      sendToNative({
        action: "gmNotification",
        title: notifTitle,
        text: notifText
      });
    }

    function GM_registerMenuCommand(caption, callback) {
      const commandId = `ndb_cmd_${scriptId}_${++menuCounter}`;
      menuCallbacks.set(commandId, callback);
      sendToNative({
        action: "gmRegisterMenuCommand",
        commandId,
        scriptId,
        scriptName: scriptObj.name || "Userscript",
        caption: String(caption || "Command"),
        pageUrl: window.location.href
      });
      return commandId;
    }

    function GM_unregisterMenuCommand(commandId) {
      menuCallbacks.delete(commandId);
      sendToNative({
        action: "gmUnregisterMenuCommand",
        commandId: String(commandId || ""),
        pageUrl: window.location.href
      });
    }

    function GM_getResourceText(name) {
      const map = scriptObj.resourcesText || {};
      return Object.prototype.hasOwnProperty.call(map, name) ? map[name] : null;
    }

    function GM_getResourceURL(name) {
      const map = scriptObj.resourcesDataUri || {};
      return Object.prototype.hasOwnProperty.call(map, name) ? map[name] : null;
    }

    function GM_log() {
      const formatted = formatLogArgs(arguments);
      console.log.apply(console, [`[${scriptObj.name}]`].concat(Array.prototype.slice.call(arguments)));
      reportLog(scriptId, scriptObj.name, "log", formatted);
    }

    function GM_xmlhttpRequest(details) {
      if (!details || !details.url) {
        return { abort: function () {} };
      }
      let aborted = false;
      const responseType = (details.responseType || "text").toLowerCase();

      const prepareAndSend = async () => {
        let dataStr = null;
        let isDataBase64 = false;
        if (details.data !== undefined && details.data !== null) {
          if (typeof details.data === "string") {
            dataStr = details.data;
          } else if (details.data instanceof URLSearchParams) {
            dataStr = details.data.toString();
          } else if (details.data instanceof ArrayBuffer) {
            dataStr = encodeArrayBufferToBase64(details.data);
            isDataBase64 = true;
          } else if (ArrayBuffer.isView(details.data)) {
            dataStr = encodeArrayBufferToBase64(details.data.buffer);
            isDataBase64 = true;
          } else if (typeof Blob !== "undefined" && details.data instanceof Blob) {
            const buf = await details.data.arrayBuffer();
            dataStr = encodeArrayBufferToBase64(buf);
            isDataBase64 = true;
          } else {
            dataStr = String(details.data);
          }
        }

        if (aborted) return;

        const res = await sendToNative({
          action: "gmXhr",
          method: (details.method || "GET").toUpperCase(),
          url: String(details.url),
          headers: details.headers || {},
          data: dataStr,
          isDataBase64,
          timeout: typeof details.timeout === "number" ? details.timeout : 20000,
          responseType
        });

        if (aborted) return;

        if (!res || !res.ok) {
          const errResp = {
            readyState: 4,
            status: 0,
            statusText: "",
            responseHeaders: "",
            responseText: "",
            response: null,
            finalUrl: details.url,
            context: details.context,
            error: (res && res.error) || "Network error"
          };
          if (res && res.errorType === "timeout" && typeof details.ontimeout === "function") {
            details.ontimeout(errResp);
          } else if (typeof details.onerror === "function") {
            details.onerror(errResp);
          }
          if (typeof details.onloadend === "function") {
            details.onloadend(errResp);
          }
          return;
        }

        let parsedResponse = res.responseText || "";
        if (responseType === "json") {
          try {
            parsedResponse = JSON.parse(res.responseText || "null");
          } catch (_) {
            parsedResponse = null;
          }
        } else if (responseType === "arraybuffer") {
          parsedResponse = decodeBase64ToUint8Array(res.responseBase64).buffer;
        } else if (responseType === "blob") {
          const bytes = decodeBase64ToUint8Array(res.responseBase64);
          parsedResponse = new Blob([bytes], { type: res.contentType || "application/octet-stream" });
        }

        const finalResp = {
          readyState: 4,
          status: res.status || 200,
          statusText: res.statusText || "",
          responseHeaders: res.responseHeaders || "",
          responseText: res.responseText || "",
          response: parsedResponse,
          finalUrl: res.finalUrl || details.url,
          context: details.context
        };

        if (typeof details.onreadystatechange === "function") {
          try { details.onreadystatechange(finalResp); } catch (e) { console.error(e); }
        }
        if (typeof details.onload === "function") {
          try { details.onload(finalResp); } catch (e) { console.error(e); }
        }
        if (typeof details.onloadend === "function") {
          try { details.onloadend(finalResp); } catch (e) { console.error(e); }
        }
      };

      prepareAndSend();

      return {
        abort: function () {
          aborted = true;
          if (typeof details.onabort === "function") {
            try { details.onabort({ readyState: 4, status: 0 }); } catch (_) {}
          }
        }
      };
    }

    const GM_info = {
      scriptHandler: "NDB Userscript Engine",
      version: "1.1.0",
      script: {
        name: scriptObj.name || "",
        namespace: scriptObj.namespace || "",
        version: scriptObj.version || "1.0.0",
        author: scriptObj.author || "",
        description: scriptObj.description || "",
        grants: Array.isArray(scriptObj.grants) ? scriptObj.grants.slice() : [],
        "run-at": scriptObj.runAt || "document-idle"
      }
    };

    const GM = {
      info: GM_info,
      getValue: (k, def) => Promise.resolve(GM_getValue(k, def)),
      setValue: (k, v) => { GM_setValue(k, v); return Promise.resolve(); },
      deleteValue: (k) => { GM_deleteValue(k); return Promise.resolve(); },
      listValues: () => Promise.resolve(GM_listValues()),
      addStyle: (css) => Promise.resolve(GM_addStyle(css)),
      openInTab: (url, opts) => Promise.resolve(GM_openInTab(url, opts)),
      setClipboard: (text) => { GM_setClipboard(text); return Promise.resolve(); },
      notification: (d, t) => { GM_notification(d, t); return Promise.resolve(); },
      registerMenuCommand: (cap, cb) => Promise.resolve(GM_registerMenuCommand(cap, cb)),
      unregisterMenuCommand: (id) => { GM_unregisterMenuCommand(id); return Promise.resolve(); },
      getResourceText: (name) => Promise.resolve(GM_getResourceText(name)),
      getResourceUrl: (name) => Promise.resolve(GM_getResourceURL(name)),
      xmlHttpRequest: (details) => GM_xmlhttpRequest(details)
    };

    return {
      GM,
      GM_info,
      GM_getValue,
      GM_setValue,
      GM_deleteValue,
      GM_listValues,
      GM_addValueChangeListener,
      GM_removeValueChangeListener,
      GM_addStyle,
      GM_xmlhttpRequest,
      GM_openInTab,
      GM_setClipboard,
      GM_notification,
      GM_registerMenuCommand,
      GM_unregisterMenuCommand,
      GM_getResourceText,
      GM_getResourceURL,
      GM_log
    };
  }

  function tryRunInPageWorld(meta, fullCode, injectedCspNonce) {
    try {
      const markerKey = "__ndb_us_ran_" + Math.random().toString(36).slice(2);
      const errKey = "__ndb_us_err_" + Math.random().toString(36).slice(2);
      const gmInfoJson = JSON.stringify({
        scriptHandler: "NDB Userscript Engine",
        version: "1.1.0",
        script: {
          name: meta.name || "",
          namespace: meta.namespace || "",
          version: meta.version || "1.0.0",
          author: meta.author || "",
          description: meta.description || ""
        }
      });

      const wrapped =
        `(function(){\n` +
        `  try { window[${JSON.stringify(markerKey)}] = true; } catch(_) {}\n` +
        `  var unsafeWindow = window;\n` +
        `  var GM_info = ${gmInfoJson};\n` +
        `  try {\n${fullCode}\n  } catch (e) {\n` +
        `    try { window[${JSON.stringify(errKey)}] = (e && (e.stack || e.message)) ? String(e.stack || e.message) : String(e); } catch(_) {}\n` +
        `  }\n` +
        `})();\n//# sourceURL=ndb-userscript://${encodeURIComponent(meta.name || "script")}.user.js`;

      const scriptEl = document.createElement("script");
      const nonce = injectedCspNonce || findPageScriptNonce();
      if (nonce) scriptEl.setAttribute("nonce", nonce);

      // Handle Trusted Types if present on page
      const pageWin = window.wrappedJSObject || window;
      try {
        if (pageWin && pageWin.trustedTypes && typeof pageWin.trustedTypes.createPolicy === "function") {
          if (!window.__ndbTrustedPolicy) {
            try {
              const policyOpts = { createScript: function (s) { return s; } };
              const exportedOpts = typeof cloneInto === "function"
                ? cloneInto(policyOpts, pageWin, { cloneFunctions: true })
                : policyOpts;
              window.__ndbTrustedPolicy = pageWin.trustedTypes.createPolicy("ndb-userscript-policy", exportedOpts);
            } catch (_) {
              window.__ndbTrustedPolicy = null;
            }
          }
          if (window.__ndbTrustedPolicy) {
            scriptEl.textContent = window.__ndbTrustedPolicy.createScript(wrapped);
          } else {
            scriptEl.textContent = wrapped;
          }
        } else {
          scriptEl.textContent = wrapped;
        }
      } catch (_) {
        return { executed: false, error: "" };
      }

      const parent = document.head || document.documentElement;
      if (!parent) return { executed: false, error: "" };
      parent.appendChild(scriptEl);
      scriptEl.remove();

      const didRun = Boolean(pageWin && pageWin[markerKey]);
      const errText = (pageWin && pageWin[errKey]) ? String(pageWin[errKey]) : "";
      try { if (pageWin) delete pageWin[markerKey]; } catch (_) {}
      try { if (pageWin) delete pageWin[errKey]; } catch (_) {}
      return { executed: didRun, error: errText };
    } catch (_) {
      return { executed: false, error: "" };
    }
  }

  function markScriptStarted(scriptId) {
    if (executedScriptIds.has(scriptId)) return false;
    executedScriptIds.add(scriptId);
    return true;
  }

  // Expose zero-eval host API to scripts compiled via browser.tabs.executeScript
  window.__NDB_US_HOST__ = {
    createSandbox: createGmSandbox,
    tryRunInPageWorld,
    whenBodyReady,
    reportRun,
    reportLog,
    markScriptStarted
  };

  function requestInjectionForCurrentUrl() {
    sendToNative({
      action: "injectFrameScripts",
      url: window.location.href,
      isTopFrame,
      alreadyExecutedIds: Array.from(executedScriptIds)
    });
  }

  // Initial injection request at document_start
  requestInjectionForCurrentUrl();

  // SPA navigation watcher (YouTube, X/Twitter, Facebook, Reddit, GitHub Turbo)
  function checkSpaUrlChange() {
    const nowUrl = window.location.href;
    if (nowUrl && nowUrl !== lastKnownUrl) {
      lastKnownUrl = nowUrl;
      requestInjectionForCurrentUrl();
    }
  }

  window.addEventListener("popstate", checkSpaUrlChange, true);
  window.addEventListener("hashchange", checkSpaUrlChange, true);
  window.addEventListener("yt-navigate-finish", checkSpaUrlChange, true);
  setInterval(checkSpaUrlChange, 650);
})();
