'use strict';

(() => {
  const NET_APP = 'esvNetBridge';
  const MAX_REQUEST_META = 256;
  const MAX_PENDING_PER_TAB = 24;
  const MAX_COOKIES_LEN = 16384;
  const MAX_PORT_RETRIES = 6;
  const PORT_RETRY_DELAY_MS = 400;

  let netPort = null;
  let netRetryCount = 0;
  let netRetryTimer = null;
  const tabSessions = new Map(); // tabId -> { sessionToken, isPrivate, href }
  const offlineUrls = new Map(); // oneShotUrl -> { consumed: boolean, tabId: number|null }
  const offlineTabIds = new Set(); // tabIds strictly restricted from all non-local requests
  const requestMeta = new Map(); // requestId -> { referer, origin, hasRange, url, tabId, isMainFrame }
  const pendingByTab = new Map(); // tabId -> Array<payload>

  function rememberRequestMeta(requestId, entry) {
    if (!requestId) return;
    if (requestMeta.has(requestId)) requestMeta.delete(requestId);
    requestMeta.set(requestId, entry);
    while (requestMeta.size > MAX_REQUEST_META) {
      const oldestKey = requestMeta.keys().next().value;
      requestMeta.delete(oldestKey);
    }
  }

  function scheduleNetRetry() {
    if (netPort || netRetryTimer !== null || netRetryCount >= MAX_PORT_RETRIES) return;
    netRetryCount++;
    netRetryTimer = setTimeout(() => {
      netRetryTimer = null;
      if (!netPort) connectNetPort();
    }, PORT_RETRY_DELAY_MS);
  }

  function postNet(message) {
    const port = connectNetPort();
    if (!port) return false;
    try {
      port.postMessage(message);
      netRetryCount = 0;
      return true;
    } catch (_) {
      return false;
    }
  }

  function connectNetPort() {
    if (netPort) return netPort;
    if (netRetryTimer !== null) {
      clearTimeout(netRetryTimer);
      netRetryTimer = null;
    }
    try {
      const port = browser.runtime.connectNative(NET_APP);
      netPort = port;
      port.onMessage.addListener((msg) => {
        netRetryCount = 0;
        handleNativeCommand(msg);
      });
      port.onDisconnect.addListener(() => {
        if (netPort === port) {
          netPort = null;
          scheduleNetRetry();
        }
      });
      return port;
    } catch (_) {
      netPort = null;
      scheduleNetRetry();
      return null;
    }
  }

  async function handleNativeCommand(msg) {
    if (!msg || typeof msg !== 'object') return;
    if (msg.cmd === 'registerOfflineUrl' && typeof msg.url === 'string' && typeof msg.reqId === 'string') {
      offlineUrls.set(msg.url, { consumed: false, tabId: null });
      postNet({ type: 'offlineRegistered', reqId: msg.reqId, url: msg.url });
      return;
    }
    if (msg.cmd === 'unregisterOfflineUrl' && typeof msg.url === 'string') {
      const info = offlineUrls.get(msg.url);
      if (info && typeof info.tabId === 'number') {
        offlineTabIds.delete(info.tabId);
      }
      offlineUrls.delete(msg.url);
      return;
    }
    if (msg.cmd === 'getCookies' && typeof msg.reqId === 'string' && typeof msg.url === 'string') {
      let header = null;
      try {
        const storeId = msg.privateMode ? 'firefox-private' : 'firefox-default';
        const cookies = await browser.cookies.getAll({ url: msg.url, storeId });
        if (Array.isArray(cookies) && cookies.length > 0) {
          const joined = cookies
            .filter((c) => c && typeof c.name === 'string' && typeof c.value === 'string')
            .map((c) => `${c.name}=${c.value}`)
            .join('; ');
          if (joined.length > 0 && joined.length <= MAX_COOKIES_LEN) {
            header = joined;
          } else if (joined.length > MAX_COOKIES_LEN) {
            header = joined.substring(0, MAX_COOKIES_LEN);
          }
        }
      } catch (_) {
        header = null;
      }
      postNet({ type: 'cookiesResult', reqId: msg.reqId, cookie: header });
    }
  }

  browser.runtime.onMessage.addListener((msg, sender) => {
    if (!msg || typeof msg !== 'object') return;
    if (msg.type === 'subframeVideoEnded' && sender && sender.tab && typeof sender.tab.id === 'number') {
      if (browser.tabs && browser.tabs.sendMessage) {
        browser.tabs.sendMessage(sender.tab.id, { type: 'esvTopFsVideoEnded' }, { frameId: 0 }).catch(() => {});
      }
      return;
    }
    if (msg.type === 'forwardFsCmd' && sender && sender.tab && typeof sender.tab.id === 'number' &&
        (sender.frameId === 0 || sender.frameId === undefined)) {
      if (browser.tabs && browser.tabs.sendMessage) {
        return browser.tabs.sendMessage(sender.tab.id, {
          type: 'esvSubframeFsCmd',
          cmd: msg.cmd,
          hidden: Boolean(msg.hidden),
          paused: Boolean(msg.paused),
          awaitPlaying: Boolean(msg.awaitPlaying),
          seconds: typeof msg.seconds === 'number' ? msg.seconds : 0,
          loop: Boolean(msg.loop),
        }).catch(() => null);
      }
      return Promise.resolve(null);
    }
    if (msg.type === 'bindTab' && sender && sender.tab && typeof sender.tab.id === 'number') {
      const tabId = sender.tab.id;
      const sessionToken = typeof msg.sessionToken === 'string' ? msg.sessionToken : '';
      const isPrivate = Boolean(sender.tab.incognito || msg.isPrivate);
      tabSessions.set(tabId, { sessionToken, isPrivate, href: typeof msg.href === 'string' ? msg.href : '' });
      postNet({
        type: 'tabBound',
        tabId,
        sessionToken,
        isPrivate,
      });
      const queued = pendingByTab.get(tabId);
      if (queued && queued.length > 0) {
        pendingByTab.delete(tabId);
        for (const item of queued) {
          item.sessionToken = sessionToken;
          item.isPrivate = isPrivate;
          postNet(item);
        }
      }
    }
  });

  if (browser.tabs && browser.tabs.onRemoved) {
    browser.tabs.onRemoved.addListener((tabId) => {
      tabSessions.delete(tabId);
      pendingByTab.delete(tabId);
      offlineTabIds.delete(tabId);
    });
  }

  function findHeader(headers, targetLower) {
    if (!Array.isArray(headers)) return null;
    for (let i = 0; i < headers.length; i++) {
      const h = headers[i];
      if (h && typeof h.name === 'string' && h.name.toLowerCase() === targetLower && typeof h.value === 'string') {
        return h.value;
      }
    }
    return null;
  }

  function isChallengeSubresource(rawUrl, isMainFrame) {
    if (isMainFrame || typeof rawUrl !== 'string' || rawUrl.length === 0) return false;
    try {
      const u = new URL(rawUrl);
      const host = u.hostname.toLowerCase();
      const path = (u.pathname || '').toLowerCase();
      if (host === 'challenges.cloudflare.com' || host.endsWith('.challenges.cloudflare.com')) return true;
      if (host === 'hcaptcha.com' || host.endsWith('.hcaptcha.com')) return true;
      if (host === 'www.recaptcha.net') return true;
      if (host === 'www.google.com' && (path === '/recaptcha' || path.startsWith('/recaptcha/'))) return true;
      return false;
    } catch (_) {
      return false;
    }
  }

  function looksMediaUrlOrHeader(rawUrl, contentTypeLower, hasRange, isMainFrame) {
    if (contentTypeLower) {
      if (contentTypeLower.includes('application/vnd.apple.mpegurl') ||
          contentTypeLower.includes('application/x-mpegurl')) return true;
      if (contentTypeLower.startsWith('video/') && !contentTypeLower.includes('video/mp2t')) return true;
      if (contentTypeLower.includes('application/dash+xml')) return true;
    }
    if (typeof rawUrl !== 'string' || !rawUrl.startsWith('https://')) return false;
    const lower = rawUrl.toLowerCase();
    const pathPart = lower.split('#')[0].split('?')[0];
    if (pathPart.endsWith('.ts') || pathPart.endsWith('.m4s') || pathPart.endsWith('.m4f') ||
        pathPart.endsWith('.js') || pathPart.endsWith('.mjs') || pathPart.endsWith('.css') ||
        pathPart.endsWith('.png') || pathPart.endsWith('.jpg') || pathPart.endsWith('.jpeg') ||
        pathPart.endsWith('.gif') || pathPart.endsWith('.webp') || pathPart.endsWith('.svg') ||
        pathPart.endsWith('.woff') || pathPart.endsWith('.woff2') || pathPart.endsWith('.ico') ||
        pathPart.endsWith('.vtt') || pathPart.endsWith('.srt') || pathPart.endsWith('.key')) {
      return false;
    }
    if (pathPart.endsWith('.m3u8') || pathPart.endsWith('.mp4') ||
        pathPart.endsWith('.mov') || pathPart.endsWith('.webm')) {
      return true;
    }
    if (isMainFrame) return false;
    if (lower.includes('/hls') || lower.includes('/manifest') || lower.includes('/playlist') ||
        lower.includes('videoplayback') || lower.includes('m3u8') || lower.includes('.mp4')) {
      return true;
    }
    if (hasRange && (lower.includes('mime=video') || lower.includes('format=mp4') ||
        contentTypeLower.includes('application/octet-stream'))) {
      return true;
    }
    return false;
  }

  browser.webRequest.onBeforeRequest.addListener(
    (details) => {
      if (!details || typeof details.tabId !== 'number') return {};
      const offEntry = offlineUrls.get(details.url);
      if (offEntry) {
        if (!offEntry.consumed && details.type === 'main_frame') {
          offEntry.consumed = true;
          offEntry.tabId = details.tabId;
          offlineTabIds.add(details.tabId);
          return {};
        }
        return { cancel: true };
      }
      if (offlineTabIds.has(details.tabId)) {
        return { cancel: true };
      }
      return {};
    },
    { urls: ['http://*/*', 'https://*/*'] },
    ['blocking']
  );

  browser.webRequest.onBeforeSendHeaders.addListener(
    (details) => {
      if (!details || offlineTabIds.has(details.tabId)) return;
      const referer = findHeader(details.requestHeaders, 'referer');
      const origin = findHeader(details.requestHeaders, 'origin');
      const range = findHeader(details.requestHeaders, 'range');
      const accept = findHeader(details.requestHeaders, 'accept');
      rememberRequestMeta(details.requestId, {
        referer: referer || null,
        origin: origin || null,
        hasRange: Boolean(range && range.toLowerCase().trim().startsWith('bytes=')),
        range: range || null,
        accept: accept || null,
        url: details.url,
        tabId: details.tabId,
        isMainFrame: details.type === 'main_frame',
      });
    },
    { urls: ['http://*/*', 'https://*/*'] },
    ['requestHeaders']
  );

  browser.webRequest.onHeadersReceived.addListener(
    (details) => {
      if (!details || offlineTabIds.has(details.tabId)) return;
      const meta = requestMeta.get(details.requestId);
      requestMeta.delete(details.requestId);

      const isMainFrame = details.type === 'main_frame';
      const contentType = findHeader(details.responseHeaders, 'content-type') || '';
      const contentTypeLower = contentType.toLowerCase().split(';')[0].trim();
      const contentLength = findHeader(details.responseHeaders, 'content-length');
      const cfMitigated = findHeader(details.responseHeaders, 'cf-mitigated');
      const challengeSubresource = isChallengeSubresource(details.url, isMainFrame);
      const challengeMain = isMainFrame &&
        (details.statusCode === 403 || details.statusCode === 503) &&
        Boolean(cfMitigated && cfMitigated.toLowerCase().includes('challenge'));
      const potentialMedia = looksMediaUrlOrHeader(
        details.url,
        contentTypeLower,
        Boolean(meta && meta.hasRange),
        isMainFrame
      );

      if (!challengeSubresource && !challengeMain && !potentialMedia) {
        return;
      }

      const tabInfo = typeof details.tabId === 'number' ? tabSessions.get(details.tabId) : null;
      const payload = {
        type: 'netCue',
        tabId: typeof details.tabId === 'number' ? details.tabId : -1,
        sessionToken: tabInfo ? tabInfo.sessionToken : '',
        isPrivate: Boolean(details.incognito || (tabInfo && tabInfo.isPrivate)),
        url: details.url,
        documentUrl: typeof details.documentUrl === 'string' ? details.documentUrl : '',
        originUrl: typeof details.originUrl === 'string' ? details.originUrl : '',
        isMainFrame,
        statusCode: typeof details.statusCode === 'number' ? details.statusCode : 0,
        referer: meta ? meta.referer : null,
        origin: meta ? meta.origin : null,
        range: meta ? meta.range : null,
        accept: meta ? meta.accept : null,
        contentType: contentTypeLower || null,
        contentLength: contentLength || null,
        cfMitigated: cfMitigated || null,
        isChallengeSubresource: challengeSubresource,
        isChallengeMain: challengeMain,
      };

      if (payload.tabId >= 0 && !payload.sessionToken) {
        const list = pendingByTab.get(payload.tabId) || [];
        if (list.length < MAX_PENDING_PER_TAB) {
          list.push(payload);
          pendingByTab.set(payload.tabId, list);
        }
      }
      postNet(payload);
    },
    { urls: ['http://*/*', 'https://*/*'] },
    ['responseHeaders']
  );

  connectNetPort();
})();
