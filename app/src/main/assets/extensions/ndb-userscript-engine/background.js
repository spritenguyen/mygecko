"use strict";

const NATIVE_APP = "ndbUserscripts";
let nativePort = null;
let lastVideoTabId = null;
let lastVideoFrameId = 0;

// Scoped Page-World CSP nonce rules synced from Kotlin (only modifies CSP on URLs matching enabled Page-World scripts)
let engineEnabled = true;
let pageWorldRules = [];
const frameNonces = new Map(); // "${tabId}:${frameId}" -> nonce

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
      frameNonces.set(`${details.tabId}:${details.frameId}`, nonce);
      if (frameNonces.size > 200) {
        const firstKey = frameNonces.keys().next().value;
        if (firstKey) frameNonces.delete(firstKey);
      }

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

function mapRunAtForGecko(runAt) {
  const stage = String(runAt || "document-idle").toLowerCase();
  if (stage === "document-start" || stage === "document-body") return "document_start";
  if (stage === "document-end") return "document_end";
  return "document_idle";
}

function buildWrappedUserscriptCode(scriptObj, cspNonce) {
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

  const grants = meta.grants.map((g) => String(g).toLowerCase());
  const isGrantNone = scriptObj.isGrantNone === true ||
    grants.length === 0 ||
    (grants.length === 1 && grants[0] === "none");
  const injectInto = String(scriptObj.injectInto || "auto").toLowerCase();
  const wantsPageWorld = injectInto === "page"
    ? isGrantNone
    : (injectInto !== "content" && isGrantNone);
  const waitForBody = String(meta.runAt).toLowerCase() === "document-body";
  const safeUrlTag = encodeURIComponent(meta.name || "script");

  const execBody = wantsPageWorld
    ? `
      var pageRes = host.tryRunInPageWorld(meta, ${JSON.stringify(fullCode)}, ${JSON.stringify(cspNonce || "")});
      if (pageRes && pageRes.executed) {
        host.reportRun(meta.id, meta.name, "page", pageRes.error ? "error" : "running", pageRes.error || "");
        return;
      }
      var gm = host.createSandbox(meta);
      var unsafeWindow = window.wrappedJSObject || window;
      var __cloneInto = typeof cloneInto === "function" ? cloneInto : function(o) { return o; };
      var __exportFunction = typeof exportFunction === "function" ? exportFunction : function(f) { return f; };
      try {
        (function(unsafeWindow, GM, GM_info, GM_log, cloneInto, exportFunction) {
${fullCode}
        }).call(window, unsafeWindow, gm.GM, gm.GM_info, gm.GM_log, __cloneInto, __exportFunction);
        host.reportRun(meta.id, meta.name, "content-fallback", "running", "");
      } catch (err) {
        host.reportRun(meta.id, meta.name, "content-fallback", "error", (err && (err.stack || err.message)) ? String(err.stack || err.message) : String(err));
      }
    `
    : `
      var gm = host.createSandbox(meta);
      var unsafeWindow = window.wrappedJSObject || window;
      var __cloneInto = typeof cloneInto === "function" ? cloneInto : function(o) { return o; };
      var __exportFunction = typeof exportFunction === "function" ? exportFunction : function(f) { return f; };
      try {
        (function(unsafeWindow, GM, GM_info, GM_getValue, GM_setValue, GM_deleteValue, GM_listValues, GM_addValueChangeListener, GM_removeValueChangeListener, GM_addStyle, GM_xmlhttpRequest, GM_openInTab, GM_setClipboard, GM_notification, GM_registerMenuCommand, GM_unregisterMenuCommand, GM_getResourceText, GM_getResourceURL, GM_log, cloneInto, exportFunction) {
${fullCode}
        }).call(window, unsafeWindow, gm.GM, gm.GM_info, gm.GM_getValue, gm.GM_setValue, gm.GM_deleteValue, gm.GM_listValues, gm.GM_addValueChangeListener, gm.GM_removeValueChangeListener, gm.GM_addStyle, gm.GM_xmlhttpRequest, gm.GM_openInTab, gm.GM_setClipboard, gm.GM_notification, gm.GM_registerMenuCommand, gm.GM_unregisterMenuCommand, gm.GM_getResourceText, gm.GM_getResourceURL, gm.GM_log, __cloneInto, __exportFunction);
        host.reportRun(meta.id, meta.name, "content", "running", "");
      } catch (err) {
        host.reportRun(meta.id, meta.name, "content", "error", (err && (err.stack || err.message)) ? String(err.stack || err.message) : String(err));
      }
    `;

  const guardedRunner = waitForBody
    ? `host.whenBodyReady(function() { ${execBody} });`
    : execBody;

  return `(function() {
  var host = window.__NDB_US_HOST__;
  if (!host) return;
  var meta = ${JSON.stringify(meta)};
  if (!host.markScriptStarted(meta.id)) return;
  ${guardedRunner}
})();
//# sourceURL=ndb-userscript://${safeUrlTag}.user.js`;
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

async function handleInjectFrameScripts(message, sender) {
  let tabId = sender && sender.tab && typeof sender.tab.id === "number" ? sender.tab.id : null;
  const frameId = sender && typeof sender.frameId === "number" ? sender.frameId : 0;
  const url = String(message.url || (sender && sender.url) || "");
  const isTopFrame = message.isTopFrame !== false;
  const alreadyRun = new Set(Array.isArray(message.alreadyExecutedIds) ? message.alreadyExecutedIds : []);

  if (tabId === null) {
    try {
      const activeTabs = await browser.tabs.query({ active: true });
      if (activeTabs && activeTabs[0] && typeof activeTabs[0].id === "number") {
        tabId = activeTabs[0].id;
      }
    } catch (_) {}
  }

  const nativeRes = await browser.runtime
    .sendNativeMessage(NATIVE_APP, {
      action: "getMatchingScripts",
      url,
      isTopFrame,
      frameId
    })
    .catch((err) => ({ ok: false, error: err && err.message ? err.message : String(err) }));

  if (!nativeRes || !nativeRes.ok || !Array.isArray(nativeRes.scripts) || nativeRes.scripts.length === 0) {
    return { ok: true, count: 0 };
  }

  if (tabId === null) {
    for (const s of nativeRes.scripts) {
      await reportInjectionError(s, url, frameId, "Không xác định được tabId để tiêm mã");
    }
    return { ok: false, error: "Missing tabId" };
  }

  const cspNonce = frameNonces.get(`${tabId}:${frameId}`) || "";
  let injectedCount = 0;

  for (const scriptObj of nativeRes.scripts) {
    if (alreadyRun.has(scriptObj.id)) continue;
    const code = buildWrappedUserscriptCode(scriptObj, cspNonce);
    const geckoRunAt = mapRunAtForGecko(scriptObj.runAt);
    try {
      await browser.tabs.executeScript(tabId, {
        frameId,
        runAt: geckoRunAt,
        code
      });
      injectedCount++;
    } catch (err) {
      const errMsg = err && err.message ? err.message : String(err);
      await reportInjectionError(scriptObj, url, frameId, `Lỗi tiêm/cú pháp: ${errMsg}`);
    }
  }

  return { ok: true, count: injectedCount };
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

    const options = typeof msg.frameId === "number" ? { frameId: msg.frameId } : undefined;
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
