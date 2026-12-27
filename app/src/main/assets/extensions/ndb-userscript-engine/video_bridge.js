"use strict";

(function () {
  if (window.__NDB_VIDEO_BRIDGE_LOADED__) return;
  window.__NDB_VIDEO_BRIDGE_LOADED__ = true;

  let activeVideo = null;
  let activeVideoId = "";
  let videoSeq = 0;
  let lastReportTs = 0;
  let currentAspectMode = "fit";
  let isCssFullscreen = false;
  let isControlsSuppressed = false;
  let savedOriginalControlsAttr = null;
  let styleElement = null;

  function ensureHelperStyle() {
    if (styleElement && styleElement.isConnected) return;
    styleElement = document.createElement("style");
    styleElement.id = "ndb-video-assistant-style";
    styleElement.textContent = `
      video.ndb-va-css-fs {
        position: fixed !important;
        inset: 0 !important;
        top: 0 !important;
        left: 0 !important;
        right: 0 !important;
        bottom: 0 !important;
        width: 100vw !important;
        height: 100vh !important;
        max-width: none !important;
        max-height: none !important;
        min-width: 100vw !important;
        min-height: 100vh !important;
        margin: 0 !important;
        padding: 0 !important;
        transform: none !important;
        background: #000000 !important;
        z-index: 2147483647 !important;
      }
      video.ndb-va-fit {
        object-fit: contain !important;
      }
      video.ndb-va-fill {
        object-fit: cover !important;
        width: 100vw !important;
        height: 100vh !important;
        top: 0 !important;
        left: 0 !important;
        max-width: none !important;
        max-height: none !important;
      }
      video.ndb-va-stretch {
        object-fit: fill !important;
        width: 100vw !important;
        height: 100vh !important;
        top: 0 !important;
        left: 0 !important;
        max-width: none !important;
        max-height: none !important;
      }
      html.ndb-va-suppress-controls .ytp-chrome-top,
      html.ndb-va-suppress-controls .ytp-chrome-bottom,
      html.ndb-va-suppress-controls .ytp-gradient-top,
      html.ndb-va-suppress-controls .ytp-gradient-bottom,
      html.ndb-va-suppress-controls .player-controls-content,
      html.ndb-va-suppress-controls .vjs-control-bar,
      html.ndb-va-suppress-controls .jw-controls,
      html.ndb-va-suppress-controls .plyr__controls {
        opacity: 0 !important;
        pointer-events: none !important;
      }
      video.ndb-va-hide-native-controls::-webkit-media-controls {
        display: none !important;
      }
    `;
    const target = document.head || document.documentElement;
    if (target) target.appendChild(styleElement);
  }

  function isMeaningfulVideo(video) {
    if (!video || video.tagName !== "VIDEO") return false;
    if (isElementFullscreen(video) || isCssFullscreen) return true;
    const rect = video.getBoundingClientRect();
    if (rect.width < 100 || rect.height < 65) return false;
    const dur = video.duration;
    // Allow live streams (Infinity) or videos >= 3 seconds or still loading metadata
    if (Number.isFinite(dur) && dur > 0 && dur < 3) return false;
    return true;
  }

  function isElementFullscreen(video) {
    const fsEl = document.fullscreenElement || document.mozFullScreenElement;
    if (!fsEl) return false;
    return fsEl === video || fsEl.contains(video);
  }

  function ensureVideoId(video) {
    if (!video.__ndbVideoId) {
      video.__ndbVideoId = "v_" + (++videoSeq) + "_" + Math.random().toString(36).slice(2, 7);
    }
    return video.__ndbVideoId;
  }

  function resolveBestTitle() {
    try {
      if (window.top && window.top.document && window.top.document.title) {
        return window.top.document.title.trim();
      }
    } catch (_) {
      // Cross-origin iframe: fall back to own document title
    }
    return (document.title || "").trim();
  }

  function reportVideoState(force) {
    const now = Date.now();
    if (!force && now - lastReportTs < 250) return;
    lastReportTs = now;

    if (!activeVideo || !activeVideo.isConnected) {
      if (activeVideoId) {
        const oldId = activeVideoId;
        activeVideo = null;
        activeVideoId = "";
        isCssFullscreen = false;
        browser.runtime
          .sendMessage({
            action: "videoState",
            hasActiveVideo: false,
            videoId: oldId,
            pageUrl: window.location.href
          })
          .catch(() => {});
      }
      return;
    }

    const v = activeVideo;
    const dur = Number.isFinite(v.duration) ? v.duration : 0;
    const cur = Number.isFinite(v.currentTime) ? v.currentTime : 0;
    const isBuffering = !v.paused && v.readyState < 3;

    browser.runtime
      .sendMessage({
        action: "videoState",
        hasActiveVideo: true,
        videoId: activeVideoId,
        isPlaying: !v.paused && !v.ended,
        isBuffering,
        currentTime: cur,
        duration: dur,
        playbackRate: v.playbackRate || 1.0,
        muted: Boolean(v.muted),
        videoWidth: v.videoWidth || 16,
        videoHeight: v.videoHeight || 9,
        aspectMode: currentAspectMode,
        title: resolveBestTitle(),
        pageUrl: window.location.href,
        isPageFullscreen: isElementFullscreen(v),
        isCssFullscreenFallback: isCssFullscreen
      })
      .catch(() => {});
  }

  function bindActiveVideo(video) {
    if (!video || !isMeaningfulVideo(video)) return;
    const id = ensureVideoId(video);
    if (activeVideo !== video) {
      if (activeVideo) {
        cleanupVideoOverrides(activeVideo);
      }
      activeVideo = video;
      activeVideoId = id;
      currentAspectMode = "fit";
    }
    reportVideoState(true);
  }

  function findFallbackVideo() {
    const videos = Array.from(document.querySelectorAll("video"));
    const playing = videos.find((v) => !v.paused && isMeaningfulVideo(v));
    if (playing) return playing;
    const fsEl = document.fullscreenElement || document.mozFullScreenElement;
    if (fsEl) {
      if (fsEl.tagName === "VIDEO") return fsEl;
      const nested = fsEl.querySelector && fsEl.querySelector("video");
      if (nested) return nested;
    }
    return videos.find((v) => isMeaningfulVideo(v)) || null;
  }

  function applyAspectMode(video, mode) {
    ensureHelperStyle();
    currentAspectMode = mode || "fit";
    video.classList.remove("ndb-va-fit", "ndb-va-fill", "ndb-va-stretch");
    if (currentAspectMode === "fill") {
      video.classList.add("ndb-va-fill");
    } else if (currentAspectMode === "stretch") {
      video.classList.add("ndb-va-stretch");
    } else if (isElementFullscreen(video) || isCssFullscreen) {
      video.classList.add("ndb-va-fit");
    }
  }

  function setControlsSuppressed(video, suppressed) {
    ensureHelperStyle();
    isControlsSuppressed = Boolean(suppressed);
    const root = document.documentElement;
    if (isControlsSuppressed) {
      if (savedOriginalControlsAttr === null && video) {
        savedOriginalControlsAttr = video.controls;
      }
      if (video) {
        video.controls = false;
        video.classList.add("ndb-va-hide-native-controls");
      }
      if (root) root.classList.add("ndb-va-suppress-controls");
    } else {
      if (video) {
        if (savedOriginalControlsAttr !== null) {
          video.controls = savedOriginalControlsAttr;
          savedOriginalControlsAttr = null;
        }
        video.classList.remove("ndb-va-hide-native-controls");
      }
      if (root) root.classList.remove("ndb-va-suppress-controls");
    }
  }

  function cleanupVideoOverrides(video) {
    if (!video) return;
    video.classList.remove("ndb-va-css-fs", "ndb-va-fit", "ndb-va-fill", "ndb-va-stretch");
    setControlsSuppressed(video, false);
    isCssFullscreen = false;
    currentAspectMode = "fit";
  }

  async function enterFullscreenForVideo(video) {
    ensureHelperStyle();
    const requestFn = video.requestFullscreen || video.mozRequestFullScreen || video.webkitRequestFullscreen;
    if (typeof requestFn === "function") {
      try {
        await requestFn.call(video);
        isCssFullscreen = false;
        reportVideoState(true);
        return;
      } catch (_) {
        // User activation wasn't propagated from native pill tap; engage clean CSS Fullscreen Fallback
      }
    }
    video.classList.add("ndb-va-css-fs");
    applyAspectMode(video, currentAspectMode);
    isCssFullscreen = true;
    reportVideoState(true);
  }

  function exitFullscreenForVideo(video) {
    if (isCssFullscreen && video) {
      video.classList.remove("ndb-va-css-fs");
      isCssFullscreen = false;
    }
    if (video) {
      video.classList.remove("ndb-va-fit", "ndb-va-fill", "ndb-va-stretch");
      currentAspectMode = "fit";
      setControlsSuppressed(video, false);
    }
    const exitFn = document.exitFullscreen || document.mozCancelFullScreen;
    if ((document.fullscreenElement || document.mozFullScreenElement) && typeof exitFn === "function") {
      try {
        exitFn.call(document).catch(() => {});
      } catch (_) {}
    }
    reportVideoState(true);
  }

  // Capture-phase media event listeners catch every <video> dynamically (zero polling)
  const immediateEvents = ["play", "playing", "pause", "waiting", "ended", "durationchange", "ratechange", "volumechange", "loadedmetadata"];
  for (const evtName of immediateEvents) {
    document.addEventListener(
      evtName,
      (e) => {
        const target = e.target;
        if (!target || target.tagName !== "VIDEO") return;
        if (evtName === "play" || evtName === "playing") {
          bindActiveVideo(target);
        } else if (target === activeVideo) {
          reportVideoState(true);
        } else if (!activeVideo && isMeaningfulVideo(target)) {
          bindActiveVideo(target);
        }
      },
      true
    );
  }

  document.addEventListener(
    "timeupdate",
    (e) => {
      const target = e.target;
      if (!target || target.tagName !== "VIDEO") return;
      if (target === activeVideo) {
        reportVideoState(false);
      } else if (!activeVideo && !target.paused && isMeaningfulVideo(target)) {
        bindActiveVideo(target);
      }
    },
    true
  );

  const onFullscreenChange = () => {
    const fsEl = document.fullscreenElement || document.mozFullScreenElement;
    if (fsEl) {
      const vid = fsEl.tagName === "VIDEO" ? fsEl : (fsEl.querySelector && fsEl.querySelector("video"));
      if (vid) {
        bindActiveVideo(vid);
        return;
      }
    } else if (activeVideo && !isCssFullscreen) {
      cleanupVideoOverrides(activeVideo);
    }
    reportVideoState(true);
  };
  document.addEventListener("fullscreenchange", onFullscreenChange, true);
  document.addEventListener("mozfullscreenchange", onFullscreenChange, true);

  window.addEventListener("pagehide", () => {
    if (activeVideoId) {
      browser.runtime
        .sendMessage({
          action: "videoState",
          hasActiveVideo: false,
          videoId: activeVideoId,
          pageUrl: window.location.href
        })
        .catch(() => {});
    }
  });

  // Receive instant playback commands from Kotlin VideoPlayerHudController
  browser.runtime.onMessage.addListener((msg) => {
    if (!msg || msg.action !== "ndbVideoCommand") return;

    const video = (activeVideo && activeVideo.isConnected) ? activeVideo : findFallbackVideo();
    if (!video) return;
    if (activeVideo !== video) {
      activeVideo = video;
      activeVideoId = ensureVideoId(video);
    }

    switch (msg.command) {
      case "play":
        video.play().catch(() => {});
        break;
      case "pause":
        video.pause();
        break;
      case "togglePlay":
        if (video.paused || video.ended) {
          video.play().catch(() => {});
        } else {
          video.pause();
        }
        break;
      case "seekTo":
        if (typeof msg.time === "number" && Number.isFinite(msg.time)) {
          const maxDur = Number.isFinite(video.duration) && video.duration > 0 ? video.duration : msg.time;
          video.currentTime = Math.max(0, Math.min(msg.time, maxDur));
        }
        break;
      case "seekBy":
        if (typeof msg.delta === "number" && Number.isFinite(msg.delta)) {
          const next = (video.currentTime || 0) + msg.delta;
          const maxDur = Number.isFinite(video.duration) && video.duration > 0 ? video.duration : next;
          video.currentTime = Math.max(0, Math.min(next, maxDur));
        }
        break;
      case "setPlaybackRate":
        if (typeof msg.rate === "number" && Number.isFinite(msg.rate)) {
          video.playbackRate = Math.max(0.25, Math.min(4.0, msg.rate));
        }
        break;
      case "setMuted":
        video.muted = Boolean(msg.muted);
        break;
      case "setAspectMode":
        applyAspectMode(video, msg.mode || "fit");
        break;
      case "setNativeControlsSuppressed":
        setControlsSuppressed(video, Boolean(msg.suppressed));
        break;
      case "enterFullscreen":
        enterFullscreenForVideo(video);
        break;
      case "exitFullscreen":
        exitFullscreenForVideo(video);
        break;
    }

    reportVideoState(true);
  });
})();
