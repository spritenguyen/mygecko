"use strict";

const NATIVE_APP = "ndbUserscripts";
let nativePort = null;
let lastVideoTabId = null;
let lastVideoFrameId = 0;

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
      }
    });
    nativePort.onDisconnect.addListener(() => {
      nativePort = null;
    });
  } catch (e) {
    nativePort = null;
  }
  return nativePort;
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
      // Broadcast to all frames in active tab if frameId shifted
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
