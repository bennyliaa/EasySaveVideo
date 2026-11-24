package com.easysavevideo.app.browser

/** Bounded DOM + structured declaration presence check. No media URLs, cookies, or observers are accessed. */
internal object BrowserVideoPresenceScript {
    // Bounded to 64 traversed DOM elements/roots and 32 KiB JSON-LD prefix.
    // Never access media properties, cookies, document URLs, network APIs, or timers.
    val SCRIPT = """
        (function() {
          'use strict';
          try {
            if (document.querySelector('video')) return true;
            var MAX_VISITED = 64;
            var visited = 0;
            var overflow = false;
            var queue = [];
            var seen = [];
            var qi = 0;
            function pushNode(n) {
              if (!n || seen.indexOf(n) !== -1) return;
              if (queue.length > MAX_VISITED) { overflow = true; return; }
              seen.push(n);
              queue.push(n);
            }
            var iframes = document.querySelectorAll('iframe');
            for (var f = 0; f < iframes.length; f++) {
              if (f >= MAX_VISITED) { overflow = true; break; }
              pushNode(iframes[f]);
            }
            var entry = document.body || document.documentElement;
            if (entry) pushNode(entry);
            while (qi < queue.length) {
              if (visited >= MAX_VISITED) { overflow = true; break; }
              var node = queue[qi++];
              visited++;
              if (node.localName === 'video') return true;
              if (node.shadowRoot) {
                if (node.shadowRoot.querySelector && node.shadowRoot.querySelector('video')) return true;
                pushNode(node.shadowRoot);
              }
              if (node.localName === 'iframe') {
                try {
                  var doc = node.contentDocument;
                  if (doc) {
                    if (doc.querySelector && doc.querySelector('video')) return true;
                    var sub = doc.body || doc.documentElement;
                    if (sub) pushNode(sub);
                  }
                } catch (_) {}
              }
              var kids = node.children;
              if (kids) {
                for (var k = 0; k < kids.length; k++) {
                  if (queue.length > MAX_VISITED) { overflow = true; break; }
                  pushNode(kids[k]);
                }
              }
            }
            var metas = document.querySelectorAll('meta[property="og:video"],meta[property="og:video:url"],meta[property="og:video:secure_url"],meta[name="twitter:player"]');
            for (var m = 0; m < metas.length && m < 16; m++) {
              var c = metas[m].getAttribute('content');
              if (c && c.trim().length > 0) return true;
            }
            var scripts = document.querySelectorAll('script[type="application/ld+json"],script[type^="application/ld+json;"]');
            for (var s = 0; s < scripts.length && s < 16; s++) {
              var txt = scripts[s].textContent;
              if (txt && txt.substring(0, 32768).indexOf('VideoObject') !== -1) return true;
            }
            return overflow ? null : false;
          } catch (_) { return null; }
        })();
    """.trimIndent()
}
