'use strict';

(() => {
  const PAGE_APP = 'esvPageBridge';
  const MAX_OUTER_HTML_CHARS = 262144;
  const IS_TOP_FRAME = (() => {
    try { return window === window.top; } catch (_) { return false; }
  })();
  const sessionToken = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;

  let port = null;
  function sendBindTab() {
    if (!IS_TOP_FRAME) return;
    try {
      browser.runtime.sendMessage({
        type: 'bindTab',
        sessionToken,
        isPrivate: Boolean(browser.extension && browser.extension.inIncognitoContext),
        href: String(location.href || '').substring(0, 8192),
      });
    } catch (_) {}
  }

  function ensurePort() {
    if (!IS_TOP_FRAME) return null;
    if (port) return port;
    try {
      const next = browser.runtime.connectNative(PAGE_APP);
      port = next;
      next.onMessage.addListener(handleCommand);
      next.onDisconnect.addListener(() => {
        if (port === next) port = null;
      });
      next.postMessage({
        type: 'hello',
        sessionToken,
        href: String(location.href || '').substring(0, 8192),
      });
    } catch (_) {
      port = null;
    }
    sendBindTab();
    return port;
  }

  function notifyDomReady() {
    if (!IS_TOP_FRAME) return;
    try {
      const state = document.readyState;
      if (state === 'interactive' || state === 'complete') {
        reply({
          type: 'domReady',
          sessionToken,
          href: String(location.href || '').substring(0, 8192),
        });
      }
    } catch (_) {}
  }
  if (IS_TOP_FRAME) {
    ensurePort();
    try {
      const state = document.readyState;
      if (state === 'interactive' || state === 'complete') {
        notifyDomReady();
      } else {
        document.addEventListener('DOMContentLoaded', () => {
          notifyDomReady();
        }, { once: true });
      }
      window.addEventListener('pageshow', () => {
        if (!port) ensurePort();
        else sendBindTab();
        notifyDomReady();
      });
    } catch (_) {}
  }

  function reply(payload) {
    if (!IS_TOP_FRAME) return;
    const activePort = port || ensurePort();
    if (!activePort) return;
    try {
      activePort.postMessage(payload);
    } catch (_) {
      port = null;
    }
  }

  function collectVideosInRoot(root, out, seen) {
    if (!root || out.length >= 32) return;
    try {
      if (root.localName === 'video' && seen.indexOf(root) === -1) {
        seen.push(root);
        out.push(root);
      }
      if (root.querySelectorAll) {
        const direct = root.querySelectorAll('video');
        for (let i = 0; i < direct.length && out.length < 32; i++) {
          if (seen.indexOf(direct[i]) === -1) {
            seen.push(direct[i]);
            out.push(direct[i]);
          }
        }
        const frames = root.querySelectorAll('iframe');
        for (let f = 0; f < frames.length && out.length < 32; f++) {
          try {
            const doc = frames[f].contentDocument;
            if (doc) collectVideosInRoot(doc, out, seen);
          } catch (_) {}
        }
        const all = root.querySelectorAll('*');
        for (let k = 0; k < all.length && k < 1024 && out.length < 32; k++) {
          if (all[k].shadowRoot) collectVideosInRoot(all[k].shadowRoot, out, seen);
        }
      }
    } catch (_) {}
  }

  function pickBestVideo(videos) {
    let best = null;
    let bestScore = -1;
    for (let i = 0; i < videos.length; i++) {
      const v = videos[i];
      let score = 0;
      if (!v.paused && !v.ended && (v.readyState || 0) > 0) score += 1000000;
      if (Number.isFinite(v.duration) && v.duration > 0) score += 10000;
      try {
        const r = v.getBoundingClientRect ? v.getBoundingClientRect() : null;
        if (r && r.width > 0 && r.height > 0) score += Math.min(9999, Math.round((r.width * r.height) / 100));
      } catch (_) {}
      if (score > bestScore) {
        bestScore = score;
        best = v;
      }
    }
    return best;
  }

  function findActiveVideo() {
    try {
      const fs = document.fullscreenElement || document.webkitFullscreenElement;
      if (fs) {
        const fsVideos = [];
        collectVideosInRoot(fs, fsVideos, []);
        if (fsVideos.length > 0) return pickBestVideo(fsVideos);
        if (fs.localName === 'iframe' || (fs.querySelector && fs.querySelector('iframe'))) {
          return null;
        }
      }
      const allVideos = [];
      collectVideosInRoot(document, allVideos, []);
      if (allVideos.length > 0) return pickBestVideo(allVideos);
    } catch (_) {}
    return null;
  }

  function readVideoState(v, overridePaused) {
    if (!v) return { found: false, paused: false, ended: false, currentTime: 0, duration: 0, loop: false };
    const dur = Number.isFinite(v.duration) && v.duration >= 0 ? v.duration : 0;
    const pos = Number.isFinite(v.currentTime) && v.currentTime >= 0 ? v.currentTime : 0;
    const nearEndPaused = Boolean(v.paused && dur > 1.5 && pos >= dur - 0.35);
    const ended = Boolean(v.ended || nearEndPaused);
    const paused = typeof overridePaused === 'boolean' ? overridePaused : Boolean(v.paused || ended);
    if (fsNativeControlsHidden) {
      observeFsPlaybackProgress(v);
    }
    return {
      found: true,
      paused,
      ended,
      currentTime: pos,
      duration: dur,
      loop: Boolean(v.__esvLoopEnabled),
    };
  }

  function applyLoopState(v, loop) {
    if (!v) return;
    const enabled = Boolean(loop);
    v.__esvLoopEnabled = enabled;
    v.loop = enabled;
    if (!v.__esvLoopListenerAttached && v.addEventListener) {
      v.__esvLoopListenerAttached = true;
      v.addEventListener('ended', () => {
        if (!v.__esvLoopEnabled) return;
        try {
          v.currentTime = 0;
          const p = v.play();
          if (p && typeof p.catch === 'function') p.catch(() => {});
        } catch (_) {}
      });
    }
  }

  const FS_STYLE_ID = 'esv-fs-hide-controls-style';
  const FS_ROOT_ATTR = 'data-esv-fs-root';
  const FS_KEEP_ATTR = 'data-esv-fs-keep';
  const FS_VIDEO_ATTR = 'data-esv-fs-video';
  const FS_FRAME_ATTR = 'data-esv-fs-frame';
  const FS_IGNORE_TAGS = {
    source: 1, track: 1, style: 1, link: 1, script: 1, template: 1, slot: 1,
  };
  const FS_MEDIA_CONTROLS_CSS =
    'video::-moz-media-controls,' +
    'video::-webkit-media-controls,' +
    'video::-webkit-media-controls-enclosure,' +
    'video::-webkit-media-controls-panel {' +
    'display: none !important; opacity: 0 !important; visibility: hidden !important; pointer-events: none !important;' +
    '}';
  const FS_CENTER_MEDIA_CSS =
    '[' + FS_ROOT_ATTR + '="1"] {' +
    'background: #000 !important; width: 100% !important; height: 100% !important; max-width: none !important; max-height: none !important; margin: 0 !important; padding: 0 !important; overflow: hidden !important;' +
    '}' +
    '[' + FS_KEEP_ATTR + '="1"] {' +
    'transform: none !important; filter: none !important; perspective: none !important; contain: none !important;' +
    '}' +
    'video[' + FS_VIDEO_ATTR + '="1"] {' +
    'position: fixed !important; top: 0 !important; left: 0 !important; right: 0 !important; bottom: 0 !important;' +
    'width: 100% !important; height: 100% !important; max-width: 100% !important; max-height: 100% !important;' +
    'min-width: 0 !important; min-height: 0 !important; margin: 0 !important; padding: 0 !important;' +
    'transform: none !important; object-fit: contain !important; background: #000 !important;' +
    '}' +
    'iframe[' + FS_FRAME_ATTR + '="1"] {' +
    'position: fixed !important; top: 0 !important; left: 0 !important; right: 0 !important; bottom: 0 !important;' +
    'width: 100% !important; height: 100% !important; max-width: 100% !important; max-height: 100% !important;' +
    'border: 0 !important; margin: 0 !important; padding: 0 !important; transform: none !important; background: #000 !important;' +
    '}';
  const FS_DOC_CSS =
    FS_MEDIA_CONTROLS_CSS +
    FS_CENTER_MEDIA_CSS +
    '[' + FS_ROOT_ATTR + '="1"] :not([' + FS_KEEP_ATTR + '="1"]):not(source):not(track):not(style):not(link):not(script):not(template) {' +
    'display: none !important; opacity: 0 !important; visibility: hidden !important; height: 0 !important; max-height: 0 !important; overflow: hidden !important; pointer-events: none !important;' +
    '}';
  const FS_SHADOW_CSS =
    FS_MEDIA_CONTROLS_CSS +
    FS_CENTER_MEDIA_CSS +
    ':host([' + FS_KEEP_ATTR + '="1"]) :not([' + FS_KEEP_ATTR + '="1"]):not(source):not(track):not(style):not(link):not(script):not(template):not(slot),' +
    '[' + FS_ROOT_ATTR + '="1"] :not([' + FS_KEEP_ATTR + '="1"]):not(source):not(track):not(style):not(link):not(script):not(template):not(slot) {' +
    'display: none !important; opacity: 0 !important; visibility: hidden !important; height: 0 !important; max-height: 0 !important; overflow: hidden !important; pointer-events: none !important;' +
    '}';

  let fsNativeControlsHidden = false;
  let fsSyncRunning = false;
  let fsResyncTimer = null;
  let fsCatchupTimer = null;
  let fsCatchupTimer2 = null;
  let fsObserver = null;
  let fsMediaListenersAttached = false;
  const suppressedVideos = [];
  const hiddenCustomOverlays = [];
  const markedRoots = [];
  const markedKeepNodes = [];
  const markedVideos = [];
  const markedFrames = [];
  const injectedStyleNodes = [];

  function ensureStyleInRoot(rootNode, cssText) {
    try {
      if (!rootNode) return;
      if (rootNode.nodeType === 9) {
        if (rootNode.getElementById && rootNode.getElementById(FS_STYLE_ID)) return;
        const parent = rootNode.head || rootNode.documentElement;
        if (!parent) return;
        const style = rootNode.createElement('style');
        style.id = FS_STYLE_ID;
        style.textContent = cssText;
        parent.appendChild(style);
        injectedStyleNodes.push(style);
        return;
      }
      if (rootNode.querySelector && rootNode.querySelector('#' + FS_STYLE_ID)) return;
      const docOwner = rootNode.ownerDocument || document;
      const style = docOwner.createElement('style');
      style.id = FS_STYLE_ID;
      style.textContent = cssText;
      rootNode.appendChild(style);
      injectedStyleNodes.push(style);
    } catch (_) {}
  }

  function removeAllInjectedStyles() {
    try {
      const topStyle = document.getElementById(FS_STYLE_ID);
      if (topStyle && topStyle.parentNode) topStyle.parentNode.removeChild(topStyle);
    } catch (_) {}
    while (injectedStyleNodes.length > 0) {
      const s = injectedStyleNodes.pop();
      try { if (s && s.parentNode) s.parentNode.removeChild(s); } catch (_) {}
    }
  }

  function collectMediaTargets(root, videosOut, framesOut, shadowRootsOut, docsOut, seenNodes) {
    if (!root || videosOut.length + framesOut.length >= 64) return;
    try {
      if (root.nodeType === 9 && docsOut.indexOf(root) === -1) docsOut.push(root);
      if (root.localName === 'video' && seenNodes.indexOf(root) === -1) {
        seenNodes.push(root);
        videosOut.push(root);
      } else if (root.localName === 'iframe' && seenNodes.indexOf(root) === -1) {
        seenNodes.push(root);
        framesOut.push(root);
      }
      if (root.querySelectorAll) {
        const directVideos = root.querySelectorAll('video');
        for (let i = 0; i < directVideos.length && videosOut.length < 32; i++) {
          if (seenNodes.indexOf(directVideos[i]) === -1) {
            seenNodes.push(directVideos[i]);
            videosOut.push(directVideos[i]);
          }
        }
        const frames = root.querySelectorAll('iframe');
        for (let f = 0; f < frames.length && framesOut.length < 32; f++) {
          const fr = frames[f];
          if (seenNodes.indexOf(fr) === -1) {
            seenNodes.push(fr);
            framesOut.push(fr);
          }
          try {
            const doc = fr.contentDocument;
            if (doc) collectMediaTargets(doc, videosOut, framesOut, shadowRootsOut, docsOut, seenNodes);
          } catch (_) {}
        }
        const all = root.querySelectorAll('*');
        for (let k = 0; k < all.length && k < 1024; k++) {
          const sr = all[k].shadowRoot;
          if (sr) {
            if (shadowRootsOut.indexOf(sr) === -1) shadowRootsOut.push(sr);
            collectMediaTargets(sr, videosOut, framesOut, shadowRootsOut, docsOut, seenNodes);
          }
        }
      }
    } catch (_) {}
  }

  function markRootNode(el) {
    if (!el || !el.setAttribute) return;
    try {
      if (el.getAttribute(FS_ROOT_ATTR) !== '1') {
        el.setAttribute(FS_ROOT_ATTR, '1');
      }
      if (markedRoots.indexOf(el) === -1) markedRoots.push(el);
    } catch (_) {}
  }

  function markKeepNode(el) {
    if (!el || !el.setAttribute) return;
    try {
      if (el.getAttribute(FS_KEEP_ATTR) !== '1') {
        el.setAttribute(FS_KEEP_ATTR, '1');
      }
      if (markedKeepNodes.indexOf(el) === -1) markedKeepNodes.push(el);
    } catch (_) {}
  }

  function markKeepAncestors(el, stopRoot) {
    let cur = el;
    let steps = 0;
    while (cur && steps++ < 128) {
      if (cur.nodeType === 1) {
        markKeepNode(cur);
        if (cur === stopRoot) break;
      }
      if (cur.parentElement) {
        cur = cur.parentElement;
      } else {
        const rootNode = cur.getRootNode ? cur.getRootNode() : null;
        if (rootNode && rootNode.host) {
          ensureStyleInRoot(rootNode, FS_SHADOW_CSS);
          if (fsObserver) {
            try {
              fsObserver.observe(rootNode, {
                childList: true,
                subtree: true,
                attributes: true,
                attributeFilter: ['controls', 'style', 'class', 'hidden'],
              });
            } catch (_) {}
          }
          cur = rootNode.host;
        } else if (rootNode && rootNode.nodeType === 9 && rootNode !== document) {
          ensureStyleInRoot(rootNode, FS_DOC_CSS);
          let fe = null;
          try { fe = rootNode.defaultView && rootNode.defaultView.frameElement; } catch (_) {}
          cur = fe || null;
        } else {
          cur = null;
        }
      }
    }
  }

  function hideNonKeepElementInline(el) {
    if (!el || !el.style || el.nodeType !== 1) return;
    const tag = el.localName || '';
    if (Object.prototype.hasOwnProperty.call(FS_IGNORE_TAGS, tag)) return;
    try {
      if (el.getAttribute && (el.getAttribute(FS_KEEP_ATTR) === '1' || el.getAttribute(FS_ROOT_ATTR) === '1')) return;
      let tracked = false;
      for (let i = 0; i < hiddenCustomOverlays.length; i++) {
        if (hiddenCustomOverlays[i].el === el) {
          tracked = true;
          break;
        }
      }
      if (!tracked) {
        hiddenCustomOverlays.push({
          el,
          display: el.style.getPropertyValue('display') || '',
          displayPrio: el.style.getPropertyPriority('display') || '',
          visibility: el.style.getPropertyValue('visibility') || '',
          visibilityPrio: el.style.getPropertyPriority('visibility') || '',
        });
      }
      if (el.style.getPropertyValue('display') !== 'none' || el.style.getPropertyPriority('display') !== 'important') {
        el.style.setProperty('display', 'none', 'important');
      }
      if (el.style.getPropertyValue('visibility') !== 'hidden' || el.style.getPropertyPriority('visibility') !== 'important') {
        el.style.setProperty('visibility', 'hidden', 'important');
      }
    } catch (_) {}
  }

  function hideBoundaryChildren(parentNode) {
    if (!parentNode || !parentNode.children) return;
    const kids = parentNode.children;
    for (let i = 0; i < kids.length; i++) {
      const child = kids[i];
      if (!child || child.nodeType !== 1) continue;
      if (child.getAttribute && child.getAttribute(FS_KEEP_ATTR) === '1') {
        hideBoundaryChildren(child);
        if (child.shadowRoot) {
          hideBoundaryChildren(child.shadowRoot);
        }
      } else {
        hideNonKeepElementInline(child);
      }
    }
  }

  function clearMarkedMedia() {
    while (markedVideos.length > 0) {
      const v = markedVideos.pop();
      try { if (v && v.removeAttribute) v.removeAttribute(FS_VIDEO_ATTR); } catch (_) {}
    }
    while (markedFrames.length > 0) {
      const f = markedFrames.pop();
      try { if (f && f.removeAttribute) f.removeAttribute(FS_FRAME_ATTR); } catch (_) {}
    }
  }

  function syncMarkedMedia(primaryVideo, primaryFrame) {
    for (let i = markedVideos.length - 1; i >= 0; i--) {
      if (markedVideos[i] !== primaryVideo) {
        const old = markedVideos.splice(i, 1)[0];
        try { if (old && old.removeAttribute) old.removeAttribute(FS_VIDEO_ATTR); } catch (_) {}
      }
    }
    for (let i = markedFrames.length - 1; i >= 0; i--) {
      if (markedFrames[i] !== primaryFrame) {
        const old = markedFrames.splice(i, 1)[0];
        try { if (old && old.removeAttribute) old.removeAttribute(FS_FRAME_ATTR); } catch (_) {}
      }
    }
    if (primaryVideo && primaryVideo.setAttribute) {
      try {
        if (primaryVideo.getAttribute(FS_VIDEO_ATTR) !== '1') {
          primaryVideo.setAttribute(FS_VIDEO_ATTR, '1');
        }
        if (markedVideos.indexOf(primaryVideo) === -1) markedVideos.push(primaryVideo);
      } catch (_) {}
    } else if (primaryFrame && primaryFrame.setAttribute) {
      try {
        if (primaryFrame.getAttribute(FS_FRAME_ATTR) !== '1') {
          primaryFrame.setAttribute(FS_FRAME_ATTR, '1');
        }
        if (markedFrames.indexOf(primaryFrame) === -1) markedFrames.push(primaryFrame);
      } catch (_) {}
    }
  }

  function notifyFullscreenVideoEnded() {
    if (IS_TOP_FRAME) {
      reply({ type: 'fullscreenVideoEnded', sessionToken });
    } else {
      try {
        if (browser && browser.runtime && browser.runtime.sendMessage) {
          browser.runtime.sendMessage({ type: 'subframeVideoEnded' }).catch(() => {});
        }
      } catch (_) {}
    }
  }

  let fsTrackHref = '';
  let fsTrackSrc = '';
  let fsTrackDuration = 0;
  let fsTrackReachedNearEnd = false;
  let fsTrackEndSignaled = false;

  function resetFsPlaybackTracker() {
    fsTrackHref = '';
    fsTrackSrc = '';
    fsTrackDuration = 0;
    fsTrackReachedNearEnd = false;
    fsTrackEndSignaled = false;
  }

  function observeFsPlaybackProgress(v) {
    if (!fsNativeControlsHidden || !v || v.localName !== 'video') return;
    if (v.__esvLoopEnabled) {
      fsTrackReachedNearEnd = false;
      fsTrackEndSignaled = false;
      return;
    }
    const href = String(location.href || '');
    const src = String(v.currentSrc || v.src || '');
    const dur = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : 0;
    const pos = Number.isFinite(v.currentTime) && v.currentTime >= 0 ? v.currentTime : 0;

    if (fsTrackReachedNearEnd && !fsTrackEndSignaled) {
      const switchedVideo = (fsTrackHref && href !== fsTrackHref) ||
        (fsTrackSrc && src && src !== fsTrackSrc) ||
        (fsTrackDuration > 2.0 && dur > 2.0 && Math.abs(dur - fsTrackDuration) > 1.0);
      const wrappedToStart = fsTrackDuration > 2.0 && pos < 1.0;
      if (switchedVideo || wrappedToStart) {
        fsTrackEndSignaled = true;
        fsTrackReachedNearEnd = false;
        notifyFullscreenVideoEnded();
      }
    }

    if (dur > 2.0 && pos >= dur - 2.5) {
      fsTrackReachedNearEnd = true;
    } else if (pos < dur - 4.0) {
      fsTrackReachedNearEnd = false;
      fsTrackEndSignaled = false;
    }
    if (v.ended || (v.paused && dur > 1.5 && pos >= dur - 0.35)) {
      if (!fsTrackEndSignaled) {
        fsTrackEndSignaled = true;
        notifyFullscreenVideoEnded();
      }
    }
    fsTrackHref = href;
    if (src) fsTrackSrc = src;
    if (dur > 0) fsTrackDuration = dur;
  }

  function onFsMediaEvent(evt) {
    if (!fsNativeControlsHidden) return;
    applyFullscreenControlSuppression(true);
    scheduleFsResync();
    const target = evt && evt.target ? evt.target : null;
    if (target && target.localName === 'video') {
      observeFsPlaybackProgress(target);
    }
  }

  function onFsTimeUpdate(evt) {
    if (!fsNativeControlsHidden) return;
    const target = evt && evt.target ? evt.target : null;
    if (!target || target.localName !== 'video') return;
    observeFsPlaybackProgress(target);
  }

  function onFsMediaEnded(evt) {
    if (!fsNativeControlsHidden) return;
    onFsMediaEvent(evt);
    const target = evt && evt.target ? evt.target : null;
    if (!target || target.localName !== 'video') return;
    if (target.__esvLoopEnabled) return;
    const active = findActiveVideo();
    if (!active || active === target) {
      fsTrackEndSignaled = true;
      notifyFullscreenVideoEnded();
    }
  }

  function attachFsMediaListeners() {
    if (fsMediaListenersAttached) return;
    fsMediaListenersAttached = true;
    resetFsPlaybackTracker();
    try {
      document.addEventListener('pause', onFsMediaEvent, true);
      document.addEventListener('play', onFsMediaEvent, true);
      document.addEventListener('timeupdate', onFsTimeUpdate, true);
      document.addEventListener('ended', onFsMediaEnded, true);
    } catch (_) {}
  }

  function detachFsMediaListeners() {
    if (!fsMediaListenersAttached) return;
    fsMediaListenersAttached = false;
    resetFsPlaybackTracker();
    try {
      document.removeEventListener('pause', onFsMediaEvent, true);
      document.removeEventListener('play', onFsMediaEvent, true);
      document.removeEventListener('timeupdate', onFsTimeUpdate, true);
      document.removeEventListener('ended', onFsMediaEnded, true);
    } catch (_) {}
  }

  function ensureFsObserver(targetRoot) {
    if (typeof MutationObserver === 'undefined' || !targetRoot) return;
    if (!fsObserver) {
      fsObserver = new MutationObserver(() => {
        if (!fsNativeControlsHidden || fsSyncRunning) return;
        scheduleFsResync();
      });
    } else {
      try { fsObserver.disconnect(); } catch (_) {}
    }
    try {
      const isVideoOnly = targetRoot.localName === 'video';
      fsObserver.observe(
        targetRoot,
        isVideoOnly
          ? { attributes: true, attributeFilter: ['controls', 'style', 'class'] }
          : { childList: true, subtree: true, attributes: true, attributeFilter: ['controls', 'style', 'class', 'hidden'] },
      );
    } catch (_) {}
  }

  function disconnectFsObserver() {
    if (fsObserver) {
      try { fsObserver.disconnect(); } catch (_) {}
      fsObserver = null;
    }
  }

  function clearFsTimers() {
    if (fsResyncTimer !== null) {
      clearTimeout(fsResyncTimer);
      fsResyncTimer = null;
    }
    if (fsCatchupTimer !== null) {
      clearTimeout(fsCatchupTimer);
      fsCatchupTimer = null;
    }
    if (fsCatchupTimer2 !== null) {
      clearTimeout(fsCatchupTimer2);
      fsCatchupTimer2 = null;
    }
  }

  function scheduleFsResync() {
    if (!fsNativeControlsHidden || fsResyncTimer !== null) return;
    fsResyncTimer = setTimeout(() => {
      fsResyncTimer = null;
      if (fsNativeControlsHidden) applyFullscreenControlSuppression(true);
    }, 16);
  }

  function applyFullscreenControlSuppression(hide) {
    if (fsSyncRunning) return;
    fsSyncRunning = true;
    try {
      if (hide) {
        fsNativeControlsHidden = true;
        ensureStyleInRoot(document, FS_DOC_CSS);
        attachFsMediaListeners();
        const fs = document.fullscreenElement || document.webkitFullscreenElement;
        const videos = [];
        const frames = [];
        const shadowRoots = [];
        const docs = [document];
        if (fs) {
          collectMediaTargets(fs, videos, frames, shadowRoots, docs, []);
        }
        if (videos.length === 0) {
          collectMediaTargets(document, videos, frames, shadowRoots, docs, []);
        }
        for (let d = 0; d < docs.length; d++) {
          ensureStyleInRoot(docs[d], FS_DOC_CSS);
        }
        for (let s = 0; s < shadowRoots.length; s++) {
          ensureStyleInRoot(shadowRoots[s], FS_SHADOW_CSS);
        }
        for (let i = 0; i < videos.length; i++) {
          const v = videos[i];
          if (!v.__esvControlsSuppressed) {
            v.__esvControlsSuppressed = true;
            v.__esvOrigControlsAttr = Boolean(v.hasAttribute && v.hasAttribute('controls'));
            v.__esvOrigControlsProp = Boolean(v.controls);
            suppressedVideos.push(v);
          }
          try { if (v.controls) v.controls = false; } catch (_) {}
          try { if (v.hasAttribute && v.hasAttribute('controls')) v.removeAttribute('controls'); } catch (_) {}
        }
        const candidateRoot = fs || (!IS_TOP_FRAME && videos.length > 0 ? (document.body || document.documentElement) : null);
        if (candidateRoot) {
          ensureFsObserver(candidateRoot);
          if (candidateRoot.localName === 'video') {
            syncMarkedMedia(candidateRoot, null);
          } else if (candidateRoot.localName === 'iframe') {
            syncMarkedMedia(null, candidateRoot);
          } else {
            const rootVideos = [];
            const rootFrames = [];
            const rootShadows = [];
            const rootDocs = [];
            collectMediaTargets(candidateRoot, rootVideos, rootFrames, rootShadows, rootDocs, []);
            if (rootVideos.length > 0 || rootFrames.length > 0) {
              markRootNode(candidateRoot);
              for (let i = 0; i < rootVideos.length; i++) {
                markKeepAncestors(rootVideos[i], candidateRoot);
              }
              for (let i = 0; i < rootFrames.length; i++) {
                markKeepAncestors(rootFrames[i], candidateRoot);
              }
              hideBoundaryChildren(candidateRoot);
              const bestVideo = rootVideos.length > 0 ? pickBestVideo(rootVideos) : null;
              syncMarkedMedia(bestVideo, bestVideo ? null : (rootFrames[0] || null));
            }
          }
        }
      } else {
        fsNativeControlsHidden = false;
        clearFsTimers();
        disconnectFsObserver();
        detachFsMediaListeners();
        removeAllInjectedStyles();
        clearMarkedMedia();
        while (hiddenCustomOverlays.length > 0) {
          const entry = hiddenCustomOverlays.pop();
          if (!entry || !entry.el || !entry.el.style) continue;
          try {
            if (entry.display) entry.el.style.setProperty('display', entry.display, entry.displayPrio);
            else entry.el.style.removeProperty('display');
            if (entry.visibility) entry.el.style.setProperty('visibility', entry.visibility, entry.visibilityPrio);
            else entry.el.style.removeProperty('visibility');
          } catch (_) {}
        }
        while (markedRoots.length > 0) {
          const r = markedRoots.pop();
          try { if (r && r.removeAttribute) r.removeAttribute(FS_ROOT_ATTR); } catch (_) {}
        }
        while (markedKeepNodes.length > 0) {
          const n = markedKeepNodes.pop();
          try { if (n && n.removeAttribute) n.removeAttribute(FS_KEEP_ATTR); } catch (_) {}
        }
        while (suppressedVideos.length > 0) {
          const v = suppressedVideos.pop();
          if (!v) continue;
          const hadProp = Boolean(v.__esvOrigControlsProp);
          const hadAttr = Boolean(v.__esvOrigControlsAttr);
          delete v.__esvControlsSuppressed;
          delete v.__esvOrigControlsProp;
          delete v.__esvOrigControlsAttr;
          try { v.controls = hadProp || hadAttr; } catch (_) {}
          try { if (hadAttr && v.setAttribute) v.setAttribute('controls', ''); } catch (_) {}
        }
      }
    } catch (_) {
    } finally {
      if (fsObserver && typeof fsObserver.takeRecords === 'function') {
        try { fsObserver.takeRecords(); } catch (_) {}
      }
      fsSyncRunning = false;
    }
  }

  try {
    const syncFsControls = () => {
      const active = Boolean(document.fullscreenElement || document.webkitFullscreenElement);
      applyFullscreenControlSuppression(active);
      if (active) {
        if (fsCatchupTimer !== null) clearTimeout(fsCatchupTimer);
        if (fsCatchupTimer2 !== null) clearTimeout(fsCatchupTimer2);
        fsCatchupTimer = setTimeout(() => {
          fsCatchupTimer = null;
          if (fsNativeControlsHidden || document.fullscreenElement || document.webkitFullscreenElement) {
            applyFullscreenControlSuppression(true);
          }
        }, 80);
        fsCatchupTimer2 = setTimeout(() => {
          fsCatchupTimer2 = null;
          if (fsNativeControlsHidden || document.fullscreenElement || document.webkitFullscreenElement) {
            applyFullscreenControlSuppression(true);
          }
        }, 250);
      }
    };
    document.addEventListener('fullscreenchange', syncFsControls);
    document.addEventListener('webkitfullscreenchange', syncFsControls);
  } catch (_) {}

  function forwardCommandToSubframes(msg) {
    try {
      if (!browser || !browser.runtime || !browser.runtime.sendMessage) {
        return Promise.resolve(null);
      }
      return browser.runtime.sendMessage({
        type: 'forwardFsCmd',
        cmd: msg.cmd,
        hidden: Boolean(msg.hidden),
        paused: Boolean(msg.paused),
        awaitPlaying: Boolean(msg.awaitPlaying),
        seconds: typeof msg.seconds === 'number' ? msg.seconds : 0,
        loop: Boolean(msg.loop),
      }).catch(() => null);
    } catch (_) {
      return Promise.resolve(null);
    }
  }

  function awaitVideoResumePaint(v, startTime) {
    return new Promise((resolve) => {
      let settled = false;
      let timerId = null;
      let rvfcId = null;
      let firstMediaTime = null;
      let rvfcCount = 0;
      const cleanup = () => {
        if (timerId !== null) {
          try { clearTimeout(timerId); } catch (_) {}
          timerId = null;
        }
        if (rvfcId !== null && typeof v.cancelVideoFrameCallback === 'function') {
          try { v.cancelVideoFrameCallback(rvfcId); } catch (_) {}
          rvfcId = null;
        }
        try { v.removeEventListener('timeupdate', onProgress); } catch (_) {}
        try { v.removeEventListener('playing', onProgress); } catch (_) {}
      };
      const finishAfterRaf = () => {
        if (settled) return;
        settled = true;
        cleanup();
        const raf = typeof window.requestAnimationFrame === 'function'
          ? window.requestAnimationFrame
          : (cb) => setTimeout(cb, 16);
        raf(() => raf(() => resolve(readVideoState(v, false))));
      };
      const onProgress = () => {
        if (settled || v.paused || v.ended || v.readyState < 2) return;
        if (Number.isFinite(v.currentTime) && v.currentTime > startTime + 0.03) {
          finishAfterRaf();
        }
      };
      timerId = setTimeout(finishAfterRaf, 1200);
      if (typeof v.requestVideoFrameCallback === 'function') {
        const onFrame = (_now, metadata) => {
          if (settled) return;
          rvfcCount += 1;
          const mediaTime = metadata && typeof metadata.mediaTime === 'number' ? metadata.mediaTime : v.currentTime;
          if (firstMediaTime === null) firstMediaTime = mediaTime;
          if (!v.paused && !v.ended && (rvfcCount >= 3 || (rvfcCount >= 2 && mediaTime > firstMediaTime + 0.015))) {
            rvfcId = null;
            finishAfterRaf();
            return;
          }
          rvfcId = v.requestVideoFrameCallback(onFrame);
        };
        try {
          rvfcId = v.requestVideoFrameCallback(onFrame);
        } catch (_) {}
      }
      try {
        v.addEventListener('timeupdate', onProgress);
        v.addEventListener('playing', onProgress);
      } catch (_) {}
    });
  }

  function executeVideoCommand(msg) {
    if (fsNativeControlsHidden || document.fullscreenElement || document.webkitFullscreenElement) {
      applyFullscreenControlSuppression(true);
    }
    const v = findActiveVideo();
    if (!v) return null;
    if (msg.cmd === 'getVideoState') {
      return readVideoState(v);
    }
    if (msg.cmd === 'toggleVideoPlayPause') {
      let nextPaused = false;
      if (v.paused || v.ended) {
        nextPaused = false;
        try {
          if (v.ended || (Number.isFinite(v.duration) && v.duration > 0 && v.currentTime >= v.duration - 0.15)) {
            v.currentTime = 0;
          }
          const p = v.play();
          if (p && typeof p.catch === 'function') p.catch(() => {});
        } catch (_) {}
      } else {
        nextPaused = true;
        try { v.pause(); } catch (_) {}
      }
      if (fsNativeControlsHidden || document.fullscreenElement || document.webkitFullscreenElement) {
        applyFullscreenControlSuppression(true);
        scheduleFsResync();
      }
      return readVideoState(v, nextPaused);
    }
    if (msg.cmd === 'setVideoPaused') {
      const desiredPaused = Boolean(msg.paused);
      const startTime = Number.isFinite(v.currentTime) ? v.currentTime : 0;
      if (desiredPaused) {
        try { v.pause(); } catch (_) {}
      } else {
        try {
          if (v.ended || (Number.isFinite(v.duration) && v.duration > 0 && v.currentTime >= v.duration - 0.15)) {
            v.currentTime = 0;
          }
          const p = v.play();
          if (p && typeof p.catch === 'function') p.catch(() => {});
        } catch (_) {}
      }
      if (fsNativeControlsHidden || document.fullscreenElement || document.webkitFullscreenElement) {
        applyFullscreenControlSuppression(true);
        scheduleFsResync();
      }
      if (!desiredPaused && msg.awaitPlaying) {
        return awaitVideoResumePaint(v, startTime);
      }
      return readVideoState(v, desiredPaused);
    }
    if (msg.cmd === 'seekVideo') {
      const raw = typeof msg.seconds === 'number' && Number.isFinite(msg.seconds) ? msg.seconds : 0;
      const dur = Number.isFinite(v.duration) && v.duration > 0 ? v.duration : raw;
      const clamped = Math.max(0, Math.min(raw, dur));
      try { v.currentTime = clamped; } catch (_) {}
      return readVideoState(v);
    }
    if (msg.cmd === 'setVideoLoop') {
      applyLoopState(v, Boolean(msg.loop));
      return readVideoState(v);
    }
    return null;
  }

  if (!IS_TOP_FRAME) {
    try {
      if (browser && browser.runtime && browser.runtime.onMessage) {
        browser.runtime.onMessage.addListener((msg) => {
          if (!msg || typeof msg !== 'object' || msg.type !== 'esvSubframeFsCmd') return;
          if (msg.cmd === 'setFullscreenControlsHidden') {
            applyFullscreenControlSuppression(Boolean(msg.hidden));
            return;
          }
          const state = executeVideoCommand(msg);
          if (state) return Promise.resolve(state);
        });
      }
    } catch (_) {}
  } else {
    try {
      if (browser && browser.runtime && browser.runtime.onMessage) {
        browser.runtime.onMessage.addListener((msg) => {
          if (!msg || typeof msg !== 'object' || msg.type !== 'esvTopFsVideoEnded') return;
          if (fsNativeControlsHidden || document.fullscreenElement || document.webkitFullscreenElement) {
            reply({ type: 'fullscreenVideoEnded', sessionToken });
          }
        });
      }
    } catch (_) {}
  }

  function handleCommand(msg) {
    if (!IS_TOP_FRAME || !msg || typeof msg !== 'object') return;
    const reqId = typeof msg.reqId === 'string' ? msg.reqId : '';
    if (!reqId) return;
    if (msg.cmd === 'checkVideoPresence') {
      reply({ type: 'presenceResult', reqId, result: checkVideoPresence() });
      return;
    }
    if (msg.cmd === 'inspectPageSave') {
      reply({ type: 'saveInspectResult', reqId, payload: inspectPageSave() });
      return;
    }
    if (msg.cmd === 'setFullscreenControlsHidden') {
      applyFullscreenControlSuppression(Boolean(msg.hidden));
      forwardCommandToSubframes(msg);
      reply({ type: 'fullscreenControlsResult', reqId, ok: true });
      return;
    }
    if (msg.cmd === 'getVideoState' || msg.cmd === 'toggleVideoPlayPause' ||
        msg.cmd === 'setVideoPaused' || msg.cmd === 'seekVideo' || msg.cmd === 'setVideoLoop') {
      const localState = executeVideoCommand(msg);
      if (localState) {
        Promise.resolve(localState).then((resolved) => {
          reply({ type: 'videoStateResult', reqId, state: JSON.stringify(resolved) });
        });
        return;
      }
      forwardCommandToSubframes(msg).then((subState) => {
        const finalState = subState && typeof subState === 'object' ? subState : readVideoState(null);
        reply({ type: 'videoStateResult', reqId, state: JSON.stringify(finalState) });
      });
      return;
    }
    if (msg.cmd === 'extractOuterHtml') {
      const limit = typeof msg.maxBytes === 'number' && msg.maxBytes > 0 ? msg.maxBytes : MAX_OUTER_HTML_CHARS;
      let html = null;
      try {
        const raw = document.documentElement ? document.documentElement.outerHTML : '';
        if (typeof raw === 'string' && raw.length <= limit) html = raw;
      } catch (_) {
        html = null;
      }
      reply({ type: 'outerHtmlResult', reqId, html });
    }
  }

  function checkVideoPresence() {
    try {
      if (document.querySelector('video')) return 'true';
      const MAX_VISITED = 64;
      let visited = 0;
      let overflow = false;
      const queue = [];
      const seen = [];
      let qi = 0;
      function pushNode(n) {
        if (!n || seen.indexOf(n) !== -1) return;
        if (queue.length > MAX_VISITED) { overflow = true; return; }
        seen.push(n);
        queue.push(n);
      }
      const iframes = document.querySelectorAll('iframe');
      for (let f = 0; f < iframes.length; f++) {
        if (f >= MAX_VISITED) { overflow = true; break; }
        pushNode(iframes[f]);
      }
      const entry = document.body || document.documentElement;
      if (entry) pushNode(entry);
      while (qi < queue.length) {
        if (visited >= MAX_VISITED) { overflow = true; break; }
        const node = queue[qi++];
        visited++;
        if (node.localName === 'video') return 'true';
        if (node.shadowRoot) {
          if (node.shadowRoot.querySelector && node.shadowRoot.querySelector('video')) return 'true';
          pushNode(node.shadowRoot);
        }
        if (node.localName === 'iframe') {
          try {
            const doc = node.contentDocument;
            if (doc) {
              if (doc.querySelector && doc.querySelector('video')) return 'true';
              const sub = doc.body || doc.documentElement;
              if (sub) pushNode(sub);
            }
          } catch (_) {}
        }
        const kids = node.children;
        if (kids) {
          for (let k = 0; k < kids.length; k++) {
            if (queue.length > MAX_VISITED) { overflow = true; break; }
            pushNode(kids[k]);
          }
        }
      }
      const metas = document.querySelectorAll('meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"],meta[name="twitter:player"]');
      for (let m = 0; m < metas.length && m < 16; m++) {
        const c = metas[m].getAttribute('content');
        if (c && c.trim().length > 0) return 'true';
      }
      const scripts = document.querySelectorAll('script[type="application/ld+json"],script[type^="application/ld+json;"]');
      for (let s = 0; s < scripts.length && s < 16; s++) {
        const txt = scripts[s].textContent;
        if (txt && txt.substring(0, 32768).indexOf('VideoObject') !== -1) return 'true';
      }
      return overflow ? null : 'false';
    } catch (_) {
      return null;
    }
  }

  function inspectPageSave() {
    try {
      const items = [], jsonLd = [];
      let unsupported = false;
      const seenRoots = [], rootQueue = [document];
      let ri = 0;
      const seenVideos = [];
      let videoIndex = 0;
      const adRe = /(?:^|[\s_-])(ad|ads|advert|advertisement|ad-container|ad-slot|ad-wrapper|adbox|adunit|preroll|midroll|postroll|sponsored|doubleclick|googlesyndication|imasdk)(?:$|[\s_-])/i;

      function enqueueRoot(r) {
        if (!r || seenRoots.length >= 64) return;
        if (seenRoots.indexOf(r) !== -1) return;
        seenRoots.push(r);
        rootQueue.push(r);
      }

      function isInAdContainer(el) {
        let cur = el;
        for (let depth = 0; cur && depth < 8; depth++) {
          if (cur.nodeType === 1) {
            const id = typeof cur.id === 'string' ? cur.id : '';
            const cls = typeof cur.className === 'string' ? cur.className : '';
            if ((id && adRe.test(id)) || (cls && adRe.test(cls))) return true;
            if (cur.getAttribute) {
              const dataAd = cur.getAttribute('data-ad');
              if (dataAd === 'true' || dataAd === '1' || cur.getAttribute('data-ad-slot') || cur.getAttribute('data-google-query-id')) return true;
            }
          }
          let parent = cur.parentElement;
          if (!parent && cur.getRootNode) {
            const root = cur.getRootNode();
            if (root && root.host) parent = root.host;
            else if (root && root.nodeType === 9) {
              try { if (root.defaultView && root.defaultView.frameElement) parent = root.defaultView.frameElement; } catch (_) {}
            }
          }
          cur = parent;
        }
        return false;
      }

      function cleanMetaTitle(raw) {
        if (typeof raw !== 'string') return '';
        const t = raw.replace(/\s+/g, ' ').trim();
        return t ? t.substring(0, 256) : '';
      }

      function extractPageTitle() {
        try {
          const og = document.querySelector('meta[property="og:title"],meta[name="twitter:title"]');
          const ogContent = og && og.getAttribute ? cleanMetaTitle(og.getAttribute('content')) : '';
          if (ogContent) return ogContent;
        } catch (_) {}
        try {
          const dt = cleanMetaTitle(document.title);
          if (dt) return dt;
        } catch (_) {}
        return '';
      }

      function add(v, url, type, idx, meta) {
        if (!url || typeof url !== 'string' || url.length > 8192 || items.length >= 32) return;
        const isBlob = url.indexOf('blob:') === 0;
        if (!isBlob && url.indexOf('https://') !== 0) { unsupported = true; return; }
        items.push({
          url: String(url),
          type: (typeof type === 'string' ? type.substring(0, 128) : ''),
          video: Number(idx),
          width: Number(meta.width) || 0,
          height: Number(meta.height) || 0,
          duration: meta.duration,
          audio: Boolean(meta.audio),
          protected: Boolean(meta.protected),
          playing: Boolean(meta.playing),
          readyState: Number(meta.readyState) || 0,
          rectArea: Number(meta.rectArea) || 0,
          inAdContainer: Boolean(meta.inAdContainer),
          isBlob: Boolean(isBlob),
          title: typeof meta.title === 'string' ? meta.title : ''
        });
      }

      function scanRoot(root) {
        if (!root || !root.querySelectorAll) return;
        try {
          const videos = root.querySelectorAll('video');
          for (let i = 0; i < videos.length && seenVideos.length < 32 && items.length < 32; i++) {
            const v = videos[i];
            if (seenVideos.indexOf(v) !== -1) continue;
            seenVideos.push(v);
            videoIndex++;
            let rectArea = 0;
            try {
              const rect = v.getBoundingClientRect ? v.getBoundingClientRect() : null;
              if (rect && Number.isFinite(rect.width) && Number.isFinite(rect.height) && rect.width > 0 && rect.height > 0) {
                rectArea = Math.round(rect.width * rect.height);
              }
            } catch (_) {}
            const meta = {
              width: Number(v.videoWidth) || 0,
              height: Number(v.videoHeight) || 0,
              duration: Number.isFinite(v.duration) ? v.duration : null,
              audio: !!(v.webkitAudioDecodedByteCount > 0 || v.mozHasAudio === true || (v.audioTracks && v.audioTracks.length > 0)),
              protected: !!v.mediaKeys,
              playing: !!(!v.paused && !v.ended && (v.readyState || 0) > 2),
              readyState: Number(v.readyState) || 0,
              rectArea: rectArea,
              inAdContainer: isInAdContainer(v),
              title: cleanMetaTitle(v.getAttribute ? (v.getAttribute('title') || v.getAttribute('aria-label')) : '')
            };
            add(v, v.currentSrc, '', videoIndex, meta);
            add(v, v.src, v.type, videoIndex, meta);
            const children = v.getElementsByTagName ? v.getElementsByTagName('source') : [];
            for (let j = 0; j < children.length && j < 32 && items.length < 32; j++) {
              add(v, children[j].src, children[j].type, videoIndex, meta);
            }
          }
        } catch (_) {}
        try {
          const frames = root.querySelectorAll('iframe');
          for (let f = 0; f < frames.length && f < 32 && seenRoots.length < 64; f++) {
            try {
              const doc = frames[f].contentDocument;
              if (doc) enqueueRoot(doc);
            } catch (_) {}
          }
        } catch (_) {}
        try {
          const all = root.querySelectorAll('*');
          for (let k = 0; k < all.length && k < 2048 && seenRoots.length < 64; k++) {
            const sr = all[k].shadowRoot;
            if (sr) enqueueRoot(sr);
          }
        } catch (_) {}
      }

      seenRoots.push(document);
      while (ri < rootQueue.length && seenRoots.length <= 64 && items.length < 32) {
        scanRoot(rootQueue[ri++]);
      }

      function collectJsonLdMedia(media, dw, dh, ddur) {
        if (!media || jsonLd.length >= 16) return;
        if (Array.isArray(media)) {
          for (let i = 0; i < media.length && i < 8 && jsonLd.length < 16; i++) collectJsonLdMedia(media[i], dw, dh, ddur);
          return;
        }
        if (typeof media !== 'object') return;
        const cu = typeof media.contentUrl === 'string' ? media.contentUrl.substring(0, 8192) : '';
        if (!cu) return;
        const ef = typeof media.encodingFormat === 'string' ? media.encodingFormat.substring(0, 128) : '';
        const dur = typeof media.duration === 'string' ? media.duration.substring(0, 64) : (typeof media.duration === 'number' && Number.isFinite(media.duration) ? String(media.duration) : ddur);
        const w = typeof media.width === 'number' && Number.isFinite(media.width) ? Math.round(media.width) : dw;
        const h = typeof media.height === 'number' && Number.isFinite(media.height) ? Math.round(media.height) : dh;
        jsonLd.push({ contentUrl: cu, embedUrl: '', encodingFormat: ef, duration: dur, width: w, height: h });
      }

      function collectJsonLd(node, depth, visited) {
        if (!node || typeof node !== 'object' || depth > 8 || visited.count >= 64 || jsonLd.length >= 16) return;
        visited.count++;
        if (Array.isArray(node)) {
          for (let i = 0; i < node.length && i < 32 && jsonLd.length < 16; i++) collectJsonLd(node[i], depth + 1, visited);
          return;
        }
        const t = node['@type'];
        let isVideo = false;
        if (typeof t === 'string') isVideo = t === 'VideoObject' || t.slice(-12) === '/VideoObject';
        else if (Array.isArray(t)) {
          for (let j = 0; j < t.length; j++) {
            if (typeof t[j] === 'string' && (t[j] === 'VideoObject' || t[j].slice(-12) === '/VideoObject')) { isVideo = true; break; }
          }
        }
        if (isVideo) {
          const cu = typeof node.contentUrl === 'string' ? node.contentUrl.substring(0, 8192) : '';
          const eu = typeof node.embedUrl === 'string' ? node.embedUrl.substring(0, 8192) : '';
          const ef = typeof node.encodingFormat === 'string' ? node.encodingFormat.substring(0, 128) : '';
          const name = cleanMetaTitle(node.name);
          const dur = typeof node.duration === 'string' ? node.duration.substring(0, 64) : (typeof node.duration === 'number' && Number.isFinite(node.duration) ? String(node.duration) : '');
          const w = typeof node.width === 'number' && Number.isFinite(node.width) ? Math.round(node.width) : (node.width && typeof node.width.value === 'number' ? Math.round(node.width.value) : 0);
          const h = typeof node.height === 'number' && Number.isFinite(node.height) ? Math.round(node.height) : (node.height && typeof node.height.value === 'number' ? Math.round(node.height.value) : 0);
          if (cu || eu) jsonLd.push({ contentUrl: cu, embedUrl: eu, encodingFormat: ef, duration: dur, width: w, height: h, name: name });
          if (node.encoding) collectJsonLdMedia(node.encoding, w, h, dur);
          if (node.associatedMedia) collectJsonLdMedia(node.associatedMedia, w, h, dur);
        }
        if (node['@graph']) collectJsonLd(node['@graph'], depth + 1, visited);
        if (node.mainEntity) collectJsonLd(node.mainEntity, depth + 1, visited);
        if (node.subjectOf) collectJsonLd(node.subjectOf, depth + 1, visited);
        if (node.video) collectJsonLd(node.video, depth + 1, visited);
      }

      try {
        const ldScripts = document.querySelectorAll('script[type="application/ld+json"],script[type^="application/ld+json;"]');
        for (let s = 0; s < ldScripts.length && s < 8 && jsonLd.length < 16; s++) {
          const raw = ldScripts[s].textContent;
          if (!raw || raw.length > 32768) continue;
          try { collectJsonLd(JSON.parse(raw), 0, { count: 0 }); } catch (_) {}
        }
      } catch (_) {}

      const resources = [];
      try {
        if (typeof performance !== 'undefined' && performance && typeof performance.getEntriesByType === 'function') {
          const perfEntries = performance.getEntriesByType('resource');
          if (perfEntries && perfEntries.length) {
            const seenRes = Object.create ? Object.create(null) : {};
            const ignoredResExt = {
              '.ts': 1, '.m4s': 1, '.m4f': 1, '.aac': 1, '.vtt': 1, '.srt': 1, '.key': 1, '.mpd': 1,
              '.js': 1, '.mjs': 1, '.css': 1, '.png': 1, '.jpg': 1, '.jpeg': 1, '.gif': 1, '.webp': 1,
              '.svg': 1, '.ico': 1, '.bmp': 1, '.avif': 1, '.woff': 1, '.woff2': 1, '.ttf': 1, '.otf': 1, '.eot': 1,
              '.json': 1, '.xml': 1, '.html': 1, '.htm': 1, '.xhtml': 1, '.map': 1, '.txt': 1, '.wasm': 1,
              '.pdf': 1, '.zip': 1, '.gz': 1, '.tar': 1, '.rar': 1, '.7z': 1, '.mp3': 1, '.m4a': 1, '.ogg': 1, '.wav': 1, '.flac': 1
            };
            const startIdx = perfEntries.length > 64 ? perfEntries.length - 64 : 0;
            for (let p = perfEntries.length - 1; p >= startIdx && resources.length < 32; p--) {
              const pe = perfEntries[p];
              if (!pe || typeof pe.name !== 'string') continue;
              const resUrl = pe.name;
              if (!resUrl || resUrl.length > 8192 || resUrl.indexOf('https://') !== 0) continue;
              const initType = typeof pe.initiatorType === 'string' ? pe.initiatorType.toLowerCase() : '';
              if (initType !== 'video' && initType !== 'audio' && initType !== 'media' &&
                  initType !== 'fetch' && initType !== 'xmlhttprequest' && initType !== 'other' && initType !== '') continue;
              const resPathOnly = resUrl.split('#')[0].split('?')[0].split(';')[0].split(',')[0].toLowerCase();
              const resSlash = resPathOnly.lastIndexOf('/');
              const resSeg = resSlash >= 0 ? resPathOnly.substring(resSlash + 1) : resPathOnly;
              const resDot = resSeg.lastIndexOf('.');
              const resExt = resDot >= 0 ? resSeg.substring(resDot) : '';
              if ((resExt && Object.prototype.hasOwnProperty.call(ignoredResExt, resExt)) ||
                  resSeg.indexOf('.ts.') !== -1 || resSeg.indexOf('.m4s.') !== -1) continue;
              if (Object.prototype.hasOwnProperty.call(seenRes, resUrl)) continue;
              seenRes[resUrl] = true;
              resources.push({ url: String(resUrl), initiatorType: String(initType) });
            }
          }
        }
      } catch (_) {}

      return JSON.stringify({
        page: String(location.href).substring(0, 8192),
        pageTitle: extractPageTitle(),
        items: items,
        jsonLd: jsonLd,
        resources: resources,
        unsupported: unsupported
      });
    } catch (_) {
      return null;
    }
  }
})();
