'use strict';

(() => {
  const PAGE_APP = 'esvPageBridge';
  const MAX_OUTER_HTML_CHARS = 262144;
  const sessionToken = `${Date.now().toString(36)}-${Math.random().toString(36).slice(2, 12)}`;

  let port = null;
  try {
    port = browser.runtime.connectNative(PAGE_APP);
    port.onMessage.addListener(handleCommand);
    port.postMessage({
      type: 'hello',
      sessionToken,
      href: String(location.href || '').substring(0, 8192),
    });
  } catch (_) {
    port = null;
  }

  try {
    browser.runtime.sendMessage({
      type: 'bindTab',
      sessionToken,
      isPrivate: Boolean(browser.extension && browser.extension.inIncognitoContext),
      href: String(location.href || '').substring(0, 8192),
    });
  } catch (_) {}

  function reply(payload) {
    if (!port) return;
    try {
      port.postMessage(payload);
    } catch (_) {}
  }

  function handleCommand(msg) {
    if (!msg || typeof msg !== 'object') return;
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
