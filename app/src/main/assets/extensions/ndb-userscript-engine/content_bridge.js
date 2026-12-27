"use strict";

(function () {
  // Guard against double initialization in the same frame
  if (window.__NDB_USERSCRIPT_BRIDGE_LOADED__) return;
  window.__NDB_USERSCRIPT_BRIDGE_LOADED__ = true;

  const pageUrl = window.location.href;
  const isTopFrame = (function () {
    try {
      return window === window.top;
    } catch (_) {
      return false;
    }
  })();

  const menuCallbacks = new Map();
  let menuCounter = 0;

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

  function runAtStage(runAt, fn) {
    const stage = (runAt || "document-idle").toLowerCase();
    if (stage === "document-start") {
      fn();
      return;
    }
    if (stage === "document-body") {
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
      return;
    }
    if (stage === "document-end") {
      if (document.readyState !== "loading") {
        fn();
      } else {
        document.addEventListener("DOMContentLoaded", fn, { once: true });
      }
      return;
    }
    // document-idle (default)
    const scheduleIdle = () => {
      if (typeof window.requestIdleCallback === "function") {
        window.requestIdleCallback(() => fn(), { timeout: 300 });
      } else {
        setTimeout(fn, 0);
      }
    };
    if (document.readyState === "complete" || document.readyState === "interactive") {
      scheduleIdle();
    } else {
      document.addEventListener("DOMContentLoaded", scheduleIdle, { once: true });
    }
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

    function GM_notification(detailsOrText, title, image, onclick) {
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
        pageUrl
      });
      return commandId;
    }

    function GM_unregisterMenuCommand(commandId) {
      menuCallbacks.delete(commandId);
      sendToNative({
        action: "gmUnregisterMenuCommand",
        commandId: String(commandId || ""),
        pageUrl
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
      console.log.apply(console, [`[${scriptObj.name}]`].concat(Array.prototype.slice.call(arguments)));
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
      version: "1.0.0",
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
      notification: (d, t, i, c) => { GM_notification(d, t, i, c); return Promise.resolve(); },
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

  function tryInjectIntoPageWorld(combinedCode, scriptName) {
    try {
      const markerKey = "__ndb_us_ran_" + Math.random().toString(36).slice(2);
      const wrapped =
        `try { window[${JSON.stringify(markerKey)}] = true; } catch(_) {}\n` +
        `(function(){\n${combinedCode}\n})();\n//# sourceURL=ndb-userscript://${encodeURIComponent(scriptName || "script")}.user.js`;
      const scriptEl = document.createElement("script");
      const nonce = findPageScriptNonce();
      if (nonce) scriptEl.setAttribute("nonce", nonce);
      scriptEl.textContent = wrapped;
      const parent = document.head || document.documentElement;
      if (!parent) return false;
      parent.appendChild(scriptEl);
      scriptEl.remove();

      const pageWin = window.wrappedJSObject || window;
      const didRun = Boolean(pageWin[markerKey]);
      try { delete pageWin[markerKey]; } catch (_) {}
      return didRun;
    } catch (_) {
      return false;
    }
  }

  function executeUserscript(scriptObj) {
    const requiresCode = Array.isArray(scriptObj.requires) && scriptObj.requires.length > 0
      ? scriptObj.requires.join("\n;\n") + "\n;\n"
      : "";
    const fullCode = requiresCode + (scriptObj.sourceCode || "");

    const grants = Array.isArray(scriptObj.grants) ? scriptObj.grants : [];
    const isGrantNone = grants.length === 1 && String(grants[0]).toLowerCase() === "none";

    // When @grant none, try native page-world injection first (Tampermonkey semantics),
    // falling back to isolated sandbox with wrappedJSObject if page CSP blocks inline scripts.
    if (isGrantNone) {
      if (tryInjectIntoPageWorld(fullCode, scriptObj.name)) {
        return;
      }
    }

    const gm = createGmSandbox(scriptObj);
    const unsafeWin = window.wrappedJSObject || window;

    try {
      const runner = new Function(
        "unsafeWindow",
        "GM",
        "GM_info",
        "GM_getValue",
        "GM_setValue",
        "GM_deleteValue",
        "GM_listValues",
        "GM_addValueChangeListener",
        "GM_removeValueChangeListener",
        "GM_addStyle",
        "GM_xmlhttpRequest",
        "GM_openInTab",
        "GM_setClipboard",
        "GM_notification",
        "GM_registerMenuCommand",
        "GM_unregisterMenuCommand",
        "GM_getResourceText",
        "GM_getResourceURL",
        "GM_log",
        fullCode + `\n//# sourceURL=ndb-userscript://${encodeURIComponent(scriptObj.name || "script")}.user.js`
      );
      runner.call(
        window,
        unsafeWin,
        gm.GM,
        gm.GM_info,
        gm.GM_getValue,
        gm.GM_setValue,
        gm.GM_deleteValue,
        gm.GM_listValues,
        gm.GM_addValueChangeListener,
        gm.GM_removeValueChangeListener,
        gm.GM_addStyle,
        gm.GM_xmlhttpRequest,
        gm.GM_openInTab,
        gm.GM_setClipboard,
        gm.GM_notification,
        gm.GM_registerMenuCommand,
        gm.GM_unregisterMenuCommand,
        gm.GM_getResourceText,
        gm.GM_getResourceURL,
        gm.GM_log
      );
    } catch (err) {
      console.error(`[NDB Userscript] Failed executing "${scriptObj.name}":`, err);
    }
  }

  // Request matching scripts immediately at document_start
  sendToNative({
    action: "getMatchingScripts",
    url: pageUrl,
    isTopFrame
  }).then((res) => {
    if (!res || !res.ok || !Array.isArray(res.scripts) || res.scripts.length === 0) {
      return;
    }
    for (const scriptObj of res.scripts) {
      runAtStage(scriptObj.runAt, () => executeUserscript(scriptObj));
    }
  });
})();
