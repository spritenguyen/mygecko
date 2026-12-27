"use strict";

const NATIVE_APP = "ndbUserscripts";
const EXEC_SCRIPT_TIMEOUT_MS = 2500;
let nativePort = null;
let lastVideoTabId = null;
let lastVideoFrameId = 0;

// Scoped Page-World CSP nonce rules synced from Kotlin (only modifies CSP on URLs matching enabled Page-World scripts)
let engineEnabled = true;
let pageWorldRules = [];
const frameNonces = new Map(); // "${tabId}:${frameId}" -> nonce
const urlNonces = new Map();   // url -> nonce (fallback if tabId == -1 during early navigation)

function randomNonce() {
  const bytes = new Uint8Array(12);
  if (typeof crypto !== "undefined" && crypto.getRandomValues) {
    crypto.getRandomValues(bytes);
  } else {
    for (let i = 0; i < bytes.length; i++) bytes[i] = Math.floor(Math.random() * 256);
  }
  let hex = "ndb";
  for (let i = 0; i < bytes.length; i++) {
    hex += bytes[i].toString(16).padStart(2, "0");
  }
  return hex;
}

function setBoundedMap(map, key, value, maxSize) {
  map.set(key, value);
  if (map.size > maxSize) {
    const firstKey = map.keys().next().value;
    if (firstKey !== undefined) map.delete(firstKey);
  }
}

function globToRegex(glob) {
  let out = "^";
  for (let i = 0; i < glob.length; i++) {
    const ch = glob[i];
    if (ch === "*") {
      out += ".*";
    } else {
      out += ch.replace(/[.+?^${}()|[\]\\]/g, "\\$&");
    }
  }
  out += "$";
  return new RegExp(out, "i");
}

function matchPatternRule(rawPattern, url, parsedUrl) {
  const pattern = String(rawPattern || "").trim();
  if (!pattern) return false;
  if (pattern === "*" || pattern === "<all_urls>") return true;

  const m = /^(\*|http|https):\/\/([^/]+)(\/.*)$/.exec(pattern);
  if (!m) return matchIncludeRule(pattern, url);

  const pScheme = m[1].toLowerCase();
  const pHost = m[2].toLowerCase();
  const pPath = m[3];

  const scheme = parsedUrl.protocol.replace(":", "").toLowerCase();
  if (pScheme !== "*" && pScheme !== scheme) return false;

  const host = parsedUrl.hostname.toLowerCase();
  if (pHost !== "*") {
    if (pHost.startsWith("*.")) {
      const base = pHost.slice(2);
      if (host !== base && !host.endsWith("." + base)) return false;
    } else if (pHost.includes("*")) {
      if (!globToRegex(pHost).test(host)) return false;
    } else if (host !== pHost) {
      return false;
    }
  }

  const pathAndQuery = (parsedUrl.pathname || "/") + (parsedUrl.search || "");
  return globToRegex(pPath).test(pathAndQuery);
}

function matchIncludeRule(rawPattern, url) {
  const pattern = String(rawPattern || "").trim();
  if (!pattern) return false;
  if (pattern === "*" || pattern === "<all_urls>") return true;

  if (pattern.startsWith("/") && pattern.length > 2) {
    const lastSlash = pattern.lastIndexOf("/");
    if (lastSlash > 0) {
      try {
        return new RegExp(pattern.slice(1, lastSlash), pattern.slice(lastSlash + 1)).test(url);
      } catch (_) {
        return false;
      }
    }
  }

  const expanded = pattern.replace(/\.tld\//g, ".__NDB_TLD__/").replace(/\.tld\*/g, ".__NDB_TLD__*");
  let reStr = "^";
  for (let i = 0; i < expanded.length; i++) {
    if (expanded.startsWith("__NDB_TLD__", i)) {
      reStr += "[a-z0-9-]+(?:\\.[a-z0-9-]+)?";
      i += "__NDB_TLD__".length - 1;
    } else if (expanded[i] === "*") {
      reStr += ".*";
    } else {
      reStr += expanded[i].replace(/[.+?^${}()|[\]\\]/g, "\\$&");
    }
  }
  reStr += "$";
  try {
    return new RegExp(reStr, "i").test(url);
  } catch (_) {
    return false;
  }
}

function matchesAnyPageWorldRule(url, isTopFrame) {
  if (!engineEnabled || !pageWorldRules.length) return false;
  let parsedUrl;
  try {
    parsedUrl = new URL(url);
  } catch (_) {
    return false;
  }
  if (parsedUrl.protocol !== "http:" && parsedUrl.protocol !== "https:") return false;

  for (let i = 0; i < pageWorldRules.length; i++) {
    const r = pageWorldRules[i];
    if (r.noFrames && !isTopFrame) continue;
    if ((r.excludeMatches || []).some((p) => matchPatternRule(p, url, parsedUrl))) continue;
    if ((r.excludes || []).some((p) => matchIncludeRule(p, url))) continue;
    const matches = r.matches || [];
    const includes = r.includes || [];
    if (matches.length === 0 && includes.length === 0) return true;
    if (matches.some((p) => matchPatternRule(p, url, parsedUrl))) return true;
    if (includes.some((p) => matchIncludeRule(p, url))) return true;
  }
  return false;
}

function patchCspHeaderValue(value, nonce) {
  const directives = String(value || "")
    .split(";")
    .map((d) => d.trim())
    .filter(Boolean);

  let hasScriptSrc = false;
  let hasScriptSrcElem = false;
  let hasDefaultSrc = false;
  const nonceToken = `'nonce-${nonce}'`;

  const updated = [];
  for (const dir of directives) {
    const lower = dir.toLowerCase();
    // Strip Trusted Types enforcement only on matched Page-World pages so our nonce <script> can run cleanly
    if (lower.startsWith("require-trusted-types-for")) {
      continue;
    }
    if (lower.startsWith("script-src-elem ")) {
      hasScriptSrcElem = true;
      updated.push(`${dir} ${nonceToken}`);
    } else if (lower === "script-src-elem") {
      hasScriptSrcElem = true;
      updated.push(`script-src-elem ${nonceToken}`);
    } else if (lower.startsWith("script-src ")) {
      hasScriptSrc = true;
      updated.push(`${dir} ${nonceToken}`);
    } else if (lower === "script-src") {
      hasScriptSrc = true;
      updated.push(`script-src ${nonceToken}`);
    } else if (lower.startsWith("default-src ")) {
      hasDefaultSrc = true;
      updated.push(dir);
    } else {
      updated.push(dir);
    }
  }

  if (!hasScriptSrc && !hasScriptSrcElem && hasDefaultSrc) {
    for (let i = 0; i < updated.length; i++) {
      if (updated[i].toLowerCase().startsWith("default-src ")) {
        updated[i] = `${updated[i]} ${nonceToken}`;
      }
    }
  }

  return updated.join("; ");
}

if (browser.webRequest && browser.webRequest.onHeadersReceived) {
  browser.webRequest.onHeadersReceived.addListener(
    (details) => {
      if (!details || !details.responseHeaders || !details.url) return {};
      const isTopFrame = details.frameId === 0;
      if (!matchesAnyPageWorldRule(details.url, isTopFrame)) return {};

      const nonce = randomNonce();
      if (typeof details.tabId === "number" && details.tabId >= 0) {
        setBoundedMap(frameNonces, `${details.tabId}:${details.frameId}`, nonce, 200);
      }
      setBoundedMap(urlNonces, details.url, nonce, 200);

      let modified = false;
      const headers = details.responseHeaders.map((h) => {
        const name = (h.name || "").toLowerCase();
        if (name === "content-security-policy" && h.value) {
          modified = true;
          return Object.assign({}, h, { value: patchCspHeaderValue(h.value, nonce) });
        }
        return h;
      });

      return modified ? { responseHeaders: headers } : {};
    },
    { urls: ["http://*/*", "https://*/*"], types: ["main_frame", "sub_frame"] },
    ["blocking", "responseHeaders"]
  );
}

function ensureNativePort() {
  if (nativePort) return nativePort;
  try {
    nativePort = browser.runtime.connectNative(NATIVE_APP);
    nativePort.onMessage.addListener((msg) => {
      if (!msg || typeof msg !== "object") return;
      if (msg.action === "invokeMenuCommand") {
        forwardMenuCommandToTab(msg);
      } else if (msg.action === "videoCommand") {
        forwardVideoCommandToTab(msg);
      } else if (msg.action === "syncPageWorldRules") {
        engineEnabled = msg.enabled !== false;
        pageWorldRules = Array.isArray(msg.rules) ? msg.rules : [];
      }
    });
    nativePort.onDisconnect.addListener(() => {
      nativePort = null;
    });
    // Request initial Page-World CSP rules immediately after connecting
    try {
      nativePort.postMessage({ action: "requestPageWorldRules" });
    } catch (_) {}
  } catch (e) {
    nativePort = null;
  }
  return nativePort;
}

function wantsPageWorldForScript(scriptObj) {
  const grants = (Array.isArray(scriptObj.grants) ? scriptObj.grants : [])
    .map((g) => String(g).toLowerCase());
  const isGrantNone = scriptObj.isGrantNone === true ||
    grants.length === 0 ||
    (grants.length === 1 && grants[0] === "none");
  const injectInto = String(scriptObj.injectInto || "auto").toLowerCase();
  if (injectInto === "content") return false;
  if (injectInto === "page") return isGrantNone;
  return isGrantNone;
}

function buildWrappedContentScriptCode(scriptObj, worldTag) {
  const requiresCode = Array.isArray(scriptObj.requires) && scriptObj.requires.length > 0
    ? scriptObj.requires.join("\n;\n") + "\n;\n"
    : "";
  const fullCode = requiresCode + (scriptObj.sourceCode || "");

  const meta = {
    id: scriptObj.id,
    name: scriptObj.name || "Userscript",
    namespace: scriptObj.namespace || "",
    version: scriptObj.version || "1.0.0",
    author: scriptObj.author || "",
    description: scriptObj.description || "",
    runAt: scriptObj.runAt || "document-idle",
    grants: Array.isArray(scriptObj.grants) ? scriptObj.grants : [],
    storage: scriptObj.storage || {},
    resourcesText: scriptObj.resourcesText || {},
    resourcesDataUri: scriptObj.resourcesDataUri || {}
  };

  const safeUrlTag = encodeURIComponent(meta.name || "script");
  const resolvedWorld = String(worldTag || "content");

  return `(function() {
  var host = (typeof globalThis !== "undefined" && globalThis.__NDB_US_HOST__) || window.__NDB_US_HOST__;
  if (!host) {
    return { ok: false, reason: "NO_HOST" };
  }
  var meta = ${JSON.stringify(meta)};
  if (!host.markScriptScheduled(meta.id)) {
    return { ok: true, state: "ALREADY_SCHEDULED" };
  }
  host.scheduleRunAt(meta.runAt, function() {
    if (!host.markScriptStarted(meta.id)) return;
    var gm = host.createSandbox(meta);
    var unsafeWindow = window.wrappedJSObject || window;
    var __cloneInto = typeof cloneInto === "function" ? cloneInto : function(o) { return o; };
    var __exportFunction = typeof exportFunction === "function" ? exportFunction : function(f) { return f; };
    try {
      (function(unsafeWindow, GM, GM_info, GM_getValue, GM_setValue, GM_deleteValue, GM_listValues, GM_addValueChangeListener, GM_removeValueChangeListener, GM_addStyle, GM_xmlhttpRequest, GM_openInTab, GM_setClipboard, GM_notification, GM_registerMenuCommand, GM_unregisterMenuCommand, GM_getResourceText, GM_getResourceURL, GM_log, cloneInto, exportFunction) {
${fullCode}
      }).call(window, unsafeWindow, gm.GM, gm.GM_info, gm.GM_getValue, gm.GM_setValue, gm.GM_deleteValue, gm.GM_listValues, gm.GM_addValueChangeListener, gm.GM_removeValueChangeListener, gm.GM_addStyle, gm.GM_xmlhttpRequest, gm.GM_openInTab, gm.GM_setClipboard, gm.GM_notification, gm.GM_registerMenuCommand, gm.GM_unregisterMenuCommand, gm.GM_getResourceText, gm.GM_getResourceURL, gm.GM_log, __cloneInto, __exportFunction);
      host.reportRun(meta.id, meta.name, ${JSON.stringify(resolvedWorld)}, "running", "");
    } catch (err) {
      host.reportRun(meta.id, meta.name, ${JSON.stringify(resolvedWorld)}, "error", (err && (err.stack || err.message)) ? String(err.stack || err.message) : String(err));
    }
  });
  return { ok: true, state: "SCHEDULED" };
})();
//# sourceURL=ndb-userscript://${safeUrlTag}.user.js`;
}

function reportScriptTrace(scriptObj, pageUrl, frameId, level, world, message) {
  try {
    browser.runtime
      .sendNativeMessage(NATIVE_APP, {
        action: "scriptTrace",
        scriptId: scriptObj.id,
        scriptName: scriptObj.name || "Userscript",
        pageUrl: pageUrl || "",
        frameId: typeof frameId === "number" ? frameId : 0,
        level: String(level || "stage"),
        world: String(world || "engine"),
        message: String(message || "")
      })
      .catch(() => {});
  } catch (_) {}
}

async function reportInjectionError(scriptObj, pageUrl, frameId, message) {
  try {
    await browser.runtime.sendNativeMessage(NATIVE_APP, {
      action: "scriptRunReport",
      scriptId: scriptObj.id,
      scriptName: scriptObj.name || "Userscript",
      pageUrl: pageUrl || "",
      frameId: typeof frameId === "number" ? frameId : 0,
      world: "engine",
      status: "error",
      errorMessage: String(message || "Script injection failed")
    });
  } catch (_) {}
}

function executeScriptWithTimeout(tabId, execDetails, timeoutMs) {
  return new Promise((resolve, reject) => {
    let settled = false;
    const timer = setTimeout(() => {
      if (settled) return;
      settled = true;
      resolve({ timedOut: true, results: null });
    }, timeoutMs);

    try {
      browser.tabs
        .executeScript(tabId, execDetails)
        .then((results) => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          resolve({ timedOut: false, results });
        })
        .catch((err) => {
          if (settled) return;
          settled = true;
          clearTimeout(timer);
          reject(err);
        });
    } catch (syncErr) {
      if (settled) return;
      settled = true;
      clearTimeout(timer);
      reject(syncErr);
    }
  });
}

async function resolveTabId(sender) {
  if (sender && sender.tab && typeof sender.tab.id === "number" && sender.tab.id >= 0) {
    return sender.tab.id;
  }
  try {
    const activeTabs = await browser.tabs.query({ active: true });
    if (activeTabs && activeTabs[0] && typeof activeTabs[0].id === "number") {
      return activeTabs[0].id;
    }
  } catch (_) {}
  return null;
}

async function injectSingleContentScript(scriptObj, tabId, frameId, url, worldTag) {
  if (tabId === null) {
    const reason = "Không xác định được tabId từ GeckoView";
    reportScriptTrace(
      scriptObj,
      url,
      frameId,
      "warn",
      "engine",
      `${reason} -> chuyển Content Sandbox Fallback`
    );
    return { injected: false, syntaxError: false, reason };
  }

  if (!browser.tabs || typeof browser.tabs.executeScript !== "function") {
    const reason = "API tabs.executeScript không khả dụng";
    reportScriptTrace(
      scriptObj,
      url,
      frameId,
      "warn",
      "engine",
      `${reason} -> chuyển Content Sandbox Fallback`
    );
    return { injected: false, syntaxError: false, reason };
  }

  reportScriptTrace(
    scriptObj,
    url,
    frameId,
    "stage",
    "engine",
    `Đang tiêm Content World qua tabs.executeScript (tabId=${tabId}, frameId=${frameId}, run-at=${scriptObj.runAt || "document-idle"})`
  );

  const code = buildWrappedContentScriptCode(scriptObj, worldTag);
  const execDetails = {
    runAt: "document_start",
    code
  };
  // Omit frameId for top frame (0) to avoid GeckoView top-frame mismatch edge cases
  if (typeof frameId === "number" && frameId > 0) {
    execDetails.frameId = frameId;
  }

  try {
    const outcome = await executeScriptWithTimeout(tabId, execDetails, EXEC_SCRIPT_TIMEOUT_MS);
    if (outcome.timedOut) {
      const reason = `tabs.executeScript quá thời gian chờ (${EXEC_SCRIPT_TIMEOUT_MS}ms)`;
      reportScriptTrace(
        scriptObj,
        url,
        frameId,
        "warn",
        "engine",
        `${reason} -> chuyển Content Sandbox Fallback`
      );
      return { injected: false, syntaxError: false, reason };
    }

    const firstResult = Array.isArray(outcome.results) ? outcome.results[0] : null;
    if (firstResult && firstResult.ok === true) {
      return { injected: true, syntaxError: false, state: firstResult.state || "SCHEDULED" };
    }

    const reason = firstResult && firstResult.reason
      ? `Host trả về ${firstResult.reason}`
      : "tabs.executeScript không trả về xác nhận từ host";
    reportScriptTrace(
      scriptObj,
      url,
      frameId,
      "warn",
      "engine",
      `${reason} -> chuyển Content Sandbox Fallback`
    );
    return { injected: false, syntaxError: false, reason };
  } catch (err) {
    const errMsg = err && err.message ? err.message : String(err);
    if (/SyntaxError/i.test(errMsg)) {
      await reportInjectionError(scriptObj, url, frameId, `Lỗi cú pháp JavaScript: ${errMsg}`);
      return { injected: false, syntaxError: true, reason: errMsg };
    }
    reportScriptTrace(
      scriptObj,
      url,
      frameId,
      "warn",
      "engine",
      `tabs.executeScript lỗi (${errMsg}) -> chuyển Content Sandbox Fallback`
    );
    return { injected: false, syntaxError: false, reason: errMsg };
  }
}

async function handleInjectFrameScripts(message, sender) {
  try {
    const tabId = await resolveTabId(sender);
    const frameId = sender && typeof sender.frameId === "number" ? sender.frameId : 0;
    const url = String(message.url || (sender && sender.url) || "");
    const isTopFrame = message.isTopFrame !== false;
    const isFreshLoad = message.isFreshLoad === true;
    const alreadyRun = new Set(Array.isArray(message.alreadyExecutedIds) ? message.alreadyExecutedIds : []);

    const nativeRes = await browser.runtime
      .sendNativeMessage(NATIVE_APP, {
        action: "getMatchingScripts",
        url,
        isTopFrame,
        isFreshLoad,
        frameId
      })
      .catch((err) => ({ ok: false, error: err && err.message ? err.message : String(err) }));

    if (!nativeRes || !nativeRes.ok || !Array.isArray(nativeRes.scripts) || nativeRes.scripts.length === 0) {
      return {
        ok: true,
        count: 0,
        cspNonce: "",
        directPageScripts: [],
        fallbackContentScripts: []
      };
    }

    const cspNonce = (tabId !== null ? frameNonces.get(`${tabId}:${frameId}`) : "") ||
      urlNonces.get(url) ||
      "";

    const directPageScripts = [];
    const contentScriptsToInject = [];

    for (const scriptObj of nativeRes.scripts) {
      if (alreadyRun.has(scriptObj.id)) continue;
      if (wantsPageWorldForScript(scriptObj)) {
        reportScriptTrace(
          scriptObj,
          url,
          frameId,
          "stage",
          "page",
          `Tiêm trực tiếp Page World (run-at=${scriptObj.runAt || "document-idle"}, CSP nonce=${cspNonce ? "có" : "không"})`
        );
        directPageScripts.push(Object.assign({}, scriptObj, { cspNonce }));
      } else {
        contentScriptsToInject.push(scriptObj);
      }
    }

    const fallbackContentScripts = [];
    let injectedCount = directPageScripts.length;

    // Inject Content-World scripts in parallel so one slow/stalled script never blocks others
    if (contentScriptsToInject.length > 0) {
      const outcomes = await Promise.all(
        contentScriptsToInject.map(async (scriptObj) => {
          const outcome = await injectSingleContentScript(scriptObj, tabId, frameId, url, "content");
          return { scriptObj, outcome };
        })
      );

      for (const item of outcomes) {
        if (item.outcome.injected) {
          injectedCount++;
        } else if (!item.outcome.syntaxError) {
          fallbackContentScripts.push(
            Object.assign({}, item.scriptObj, {
              fallbackReason: item.outcome.reason || "tabs.executeScript không khả dụng"
            })
          );
        }
      }
    }

    return {
      ok: true,
      count: injectedCount,
      cspNonce,
      directPageScripts,
      fallbackContentScripts
    };
  } catch (fatalErr) {
    return {
      ok: false,
      error: fatalErr && fatalErr.message ? fatalErr.message : String(fatalErr),
      directPageScripts: [],
      fallbackContentScripts: []
    };
  }
}

async function handleInjectContentFallbackScript(message, sender) {
  try {
    const scriptObj = message.script;
    if (!scriptObj || !scriptObj.id) {
      return { ok: false, injected: false, reason: "Thiếu dữ liệu script" };
    }
    const tabId = await resolveTabId(sender);
    const frameId = sender && typeof sender.frameId === "number" ? sender.frameId : 0;
    const url = String(message.url || (sender && sender.url) || "");
    const outcome = await injectSingleContentScript(scriptObj, tabId, frameId, url, "content-fallback");
    return {
      ok: outcome.injected,
      injected: outcome.injected,
      syntaxError: outcome.syntaxError,
      reason: outcome.reason || ""
    };
  } catch (err) {
    return {
      ok: false,
      injected: false,
      syntaxError: false,
      reason: err && err.message ? err.message : String(err)
    };
  }
}

async function forwardMenuCommandToTab(msg) {
  try {
    const tabs = await browser.tabs.query({ active: true });
    let targetTab = tabs.find((t) => t.url === msg.pageUrl) || tabs[0];
    if (!targetTab) {
      const allTabs = await browser.tabs.query({});
      targetTab = allTabs.find((t) => t.url === msg.pageUrl);
    }
    if (!targetTab || typeof targetTab.id !== "number") return;

    const options = typeof msg.frameId === "number" && msg.frameId > 0
      ? { frameId: msg.frameId }
      : undefined;
    await browser.tabs.sendMessage(
      targetTab.id,
      {
        action: "invokeMenuCommand",
        commandId: msg.commandId
      },
      options
    );
  } catch (e) {
    // Ignore if tab navigated away before command fired
  }
}

async function forwardVideoCommandToTab(msg) {
  try {
    const frameId = typeof msg.frameId === "number" ? msg.frameId : lastVideoFrameId;
    const payload = Object.assign({}, msg, { action: "ndbVideoCommand" });

    if (typeof lastVideoTabId === "number") {
      try {
        await browser.tabs.sendMessage(lastVideoTabId, payload, { frameId });
        return;
      } catch (_) {
        // Fallback to querying active tab below
      }
    }

    const tabs = await browser.tabs.query({ active: true });
    const targetTab = tabs[0];
    if (!targetTab || typeof targetTab.id !== "number") return;
    try {
      await browser.tabs.sendMessage(targetTab.id, payload, { frameId });
    } catch (_) {
      await browser.tabs.sendMessage(targetTab.id, payload);
    }
  } catch (e) {
    // Ignore transient tab navigation errors
  }
}

ensureNativePort();

browser.runtime.onMessage.addListener((message, sender) => {
  if (!message || typeof message !== "object" || !message.action) {
    return undefined;
  }

  const port = ensureNativePort();

  if (message.action === "injectFrameScripts") {
    return handleInjectFrameScripts(message, sender);
  }

  if (message.action === "injectContentFallbackScript") {
    return handleInjectContentFallbackScript(message, sender);
  }

  const nativePayload = Object.assign({}, message);
  if (sender && typeof sender.frameId === "number") {
    nativePayload.frameId = sender.frameId;
  }
  if (sender && sender.tab && sender.tab.url && !nativePayload.tabUrl) {
    nativePayload.tabUrl = sender.tab.url;
  }

  // Fast-path telemetry for Video Assistant over persistent native Port
  if (message.action === "videoState") {
    if (sender && sender.tab && typeof sender.tab.id === "number") {
      lastVideoTabId = sender.tab.id;
    }
    if (sender && typeof sender.frameId === "number") {
      lastVideoFrameId = sender.frameId;
    }
    if (port) {
      try {
        port.postMessage(nativePayload);
        return Promise.resolve({ ok: true });
      } catch (_) {
        nativePort = null;
      }
    }
    return browser.runtime
      .sendNativeMessage(NATIVE_APP, nativePayload)
      .catch(() => ({ ok: false }));
  }

  return browser.runtime
    .sendNativeMessage(NATIVE_APP, nativePayload)
    .catch((err) => ({
      ok: false,
      error: (err && err.message) ? err.message : String(err)
    }));
});
