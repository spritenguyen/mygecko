"use strict";

const NATIVE_APP = "ndbVideoAssistant";
let nativePort = null;
let lastVideoTabId = null;
let lastVideoFrameId = 0;

function ensureNativePort() {
  if (nativePort) return nativePort;
  try {
    const port = browser.runtime.connectNative(NATIVE_APP);
    port.onMessage.addListener((msg) => {
      if (!msg || typeof msg !== "object") return;
      if (msg.action === "videoCommand") {
        forwardVideoCommandToTab(msg);
      }
    });
    port.onDisconnect.addListener(() => {
      if (nativePort === port) {
        nativePort = null;
      }
    });
    nativePort = port;
    return port;
  } catch (_) {
    nativePort = null;
    return null;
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
  } catch (_) {
    // Ignore transient tab navigation errors
  }
}

ensureNativePort();

browser.runtime.onMessage.addListener((message, sender) => {
  if (!message || typeof message !== "object" || message.action !== "videoState") {
    return undefined;
  }

  const port = ensureNativePort();
  const nativePayload = Object.assign({}, message);
  if (sender && typeof sender.frameId === "number") {
    nativePayload.frameId = sender.frameId;
  }
  if (sender && sender.tab && sender.tab.url && !nativePayload.tabUrl) {
    nativePayload.tabUrl = sender.tab.url;
  }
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
});
