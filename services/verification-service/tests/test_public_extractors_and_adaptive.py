"""Unit tests for opt-in public SSRF policy, multi-tier L1/L2 extractors, and scoped adaptive relocation."""
from __future__ import annotations

import gzip
import io
import json
import socket
import subprocess
import sys
import time
import unittest
from unittest.mock import patch

from esv_verify.adaptive import (
    ACCEPTANCE_THRESHOLD,
    ElementSignature,
    ScopedAdaptiveRegistry,
    relocate_element,
    relocate_from_registry,
    score_element,
)
from esv_verify.adapter import verify, verify_public
from esv_verify.capability import PublicSourceCapability, PublicSourceRule
from esv_verify.extractors import (
    extract_html_evidence,
    extract_json_ld_video,
    extract_opengraph_video,
    extract_primary_video_dom,
    extract_xhr_evidence,
)
from esv_verify.protocol import Request
from esv_verify.public_policy import (
    OriginRateLimiter,
    PublicHttpsFetcher,
    PublicPolicyRejected,
    PublicPolicyTimeout,
    RobotsPolicyCache,
    read_bounded_body,
    resolve_public_addresses,
    validate_public_https_url,
)
from esv_verify.service import VerificationService


def make_req(url: str = 'https://video.example.org/watch/1', *, dynamic: bool = False, budget_ms: int = 10_000) -> Request:
    return Request.parse(json.dumps({
        'version': 1,
        'requestId': 'a' * 32,
        'generation': 'b' * 64,
        'candidateUrl': url,
        'budgetMs': budget_ms,
        'dynamicAllowed': dynamic,
    }).encode('utf-8'))


def fake_dns(ip_list: list[str]):
    def resolver(host, port, type=None):
        return [(socket.AF_INET6 if ':' in ip else socket.AF_INET, socket.SOCK_STREAM, 6, '', (ip, port)) for ip in ip_list]
    return resolver


class DefaultZeroAdmissionPreservationTests(unittest.TestCase):
    def test_default_service_remains_zero_admission_and_no_optional_runtime_import(self):
        with patch('socket.getaddrinfo', side_effect=AssertionError('DNS')), \
                patch('subprocess.Popen', side_effect=AssertionError('PROCESS')):
            res = VerificationService().verify(make_req('https://video.example.org/watch/1'))
            self.assertEqual(res['outcome'], 'UNSUPPORTED')
            self.assertEqual(verify(make_req('https://video.example.org/watch/1'), None, time.monotonic() + 5)['outcome'], 'UNSUPPORTED')
        subprocess.run(
            [sys.executable, '-c',
             'from esv_verify.server import Server; import sys; '
             'assert not any(n.startswith(("scrapling", "playwright", "curl_cffi")) for n in sys.modules)'],
            check=True, timeout=5,
        )


class PublicPolicySsrfTests(unittest.TestCase):
    def test_https_only_and_hostname_fences(self):
        self.assertEqual(validate_public_https_url('https://video.example.org/watch?v=1')[0], 'https://video.example.org')
        for bad_url in [
            'http://video.example.org/watch/1',
            'https://127.0.0.1/watch/1',
            'https://[::1]/watch/1',
            'https://169.254.169.254/latest/meta-data',
            'https://localhost/watch',
            'https://media.internal/watch',
            'https://box.local/watch',
            'https://video.example.org:8443/watch',
            'https://user:pass@video.example.org/watch',
            'https://video.example.org/watch#frag',
            'https://video.example.org/a/../b',
        ]:
            with self.subTest(url=bad_url), self.assertRaises(PublicPolicyRejected):
                validate_public_https_url(bad_url)

    def test_dns_rejects_private_loopback_metadata_multicast_ipv6_and_mixed_answers(self):
        self.assertEqual(resolve_public_addresses('video.example.org', resolver=fake_dns(['93.184.216.34'])), ['93.184.216.34'])
        self.assertEqual(
            resolve_public_addresses('video.example.org', resolver=fake_dns(['2606:2800:220:1:248:1893:25c8:1946'])),
            ['2606:2800:220:1:248:1893:25c8:1946'],
        )
        for bad_ips in [
            ['127.0.0.1'],
            ['10.0.0.1'],
            ['172.16.5.4'],
            ['192.168.1.1'],
            ['100.64.0.1'],
            ['169.254.169.254'],
            ['224.0.0.1'],
            ['0.0.0.0'],
            ['::1'],
            ['fe80::1'],
            ['fc00::1'],
            ['fd00:ec2::254'],
            ['::ffff:127.0.0.1'],
            ['::ffff:169.254.169.254'],
            ['2001:db8::1'],
            ['93.184.216.34', '10.0.0.1'],  # Mixed answer must fail closed!
            [],
        ]:
            with self.subTest(ips=bad_ips), self.assertRaises(PublicPolicyRejected):
                resolve_public_addresses('video.example.org', resolver=fake_dns(bad_ips))

    def test_bounded_redirects_recheck_every_hop_and_reject_unsafe_target_or_over_two(self):
        seen_urls = []

        def transport(url, pinned_ip, headers, timeout):
            seen_urls.append((url, pinned_ip))
            if url.endswith('/robots.txt'):
                return 404, [('Content-Type', 'text/plain')], b''
            if url == 'https://a.example.org/start':
                return 302, [('Location', 'https://b.example.org/hop1')], b''
            if url == 'https://b.example.org/hop1':
                return 301, [('Location', '/final')], b''
            if url == 'https://b.example.org/final':
                return 200, [('Content-Type', 'text/html; charset=utf-8')], b'<main><video controls src="/v.mp4"></video></main>'
            if url == 'https://a.example.org/three':
                return 302, [('Location', '/r1')], b''
            if url == 'https://a.example.org/r1':
                return 302, [('Location', '/r2')], b''
            if url == 'https://a.example.org/r2':
                return 302, [('Location', '/r3')], b''
            if url == 'https://a.example.org/ssrf':
                return 302, [('Location', 'https://169.254.169.254/latest/meta-data/')], b''
            if url == 'https://a.example.org/private-dns':
                return 302, [('Location', 'https://private.example.org/secret')], b''
            return 404, [], b''

        def resolver(host, port, type=None):
            if host == 'private.example.org':
                return fake_dns(['10.0.0.5'])(host, port, type)
            return fake_dns(['93.184.216.34'])(host, port, type)

        fetcher = PublicHttpsFetcher(
            dns_resolver=resolver,
            transport=transport,
            sleep_fn=lambda _: None,
        )
        res = fetcher.fetch_html('https://a.example.org/start', min_request_interval_seconds=0.0)
        self.assertEqual(res.final_url, 'https://b.example.org/final')
        self.assertEqual(res.redirect_count, 2)
        self.assertIn(('https://b.example.org/robots.txt', '93.184.216.34'), seen_urls)

        with self.assertRaises(PublicPolicyRejected):
            fetcher.fetch_html('https://a.example.org/three', min_request_interval_seconds=0.0)
        with self.assertRaises(PublicPolicyRejected):
            fetcher.fetch_html('https://a.example.org/ssrf', min_request_interval_seconds=0.0)
        with self.assertRaises(PublicPolicyRejected):
            fetcher.fetch_html('https://a.example.org/private-dns', min_request_interval_seconds=0.0)

    def test_robots_404_allowed_and_ttl_cached_while_disallow_blocks(self):
        now = [100.0]
        calls = []

        def transport(url, pinned_ip, headers, timeout):
            calls.append(url)
            if url == 'https://allow.example.org/robots.txt':
                return 404, [], b''
            if url == 'https://deny.example.org/robots.txt':
                return 200, [('Content-Type', 'text/plain')], b'User-agent: *\nDisallow: /private/\nAllow: /public/\n'
            return 200, [('Content-Type', 'text/html')], b'<main><video controls src="/v.mp4"></video></main>'

        fetcher = PublicHttpsFetcher(
            dns_resolver=fake_dns(['93.184.216.34']),
            transport=transport,
            clock=lambda: now[0],
            sleep_fn=lambda _: None,
        )
        fetcher.fetch_html('https://allow.example.org/watch/1', robots_ttl_seconds=60, min_request_interval_seconds=0.0)
        fetcher.fetch_html('https://allow.example.org/watch/2', robots_ttl_seconds=60, min_request_interval_seconds=0.0)
        self.assertEqual(calls.count('https://allow.example.org/robots.txt'), 1)
        now[0] += 61.0
        fetcher.fetch_html('https://allow.example.org/watch/3', robots_ttl_seconds=60, min_request_interval_seconds=0.0)
        self.assertEqual(calls.count('https://allow.example.org/robots.txt'), 2)

        with self.assertRaises(PublicPolicyRejected):
            fetcher.fetch_html('https://deny.example.org/private/1', robots_ttl_seconds=60, min_request_interval_seconds=0.0)
        ok = fetcher.fetch_html('https://deny.example.org/public/1', robots_ttl_seconds=60, min_request_interval_seconds=0.0)
        self.assertEqual(ok.status, 200)

    def test_robots_cache_is_bounded_and_403_refused(self):
        now = [1.0]
        cache = RobotsPolicyCache(max_origins=2, default_ttl_seconds=60, clock=lambda: now[0])
        cache.put_checker('https://a.example.org', lambda _: True)
        cache.put_checker('https://b.example.org', lambda _: True)
        cache.put_checker('https://c.example.org', lambda _: True)
        self.assertIsNone(cache.get_checker('https://a.example.org'))
        self.assertIsNotNone(cache.get_checker('https://c.example.org'))
        with self.assertRaises(PublicPolicyRejected):
            RobotsPolicyCache.build_checker(403, b'', 'EasySaveVideo-Verification/1')

    def test_per_origin_rate_limiter_enforces_spacing_and_deadline(self):
        now = [10.0]
        sleeps = []

        def sleep_fn(duration):
            sleeps.append(round(duration, 4))
            now[0] += duration

        limiter = OriginRateLimiter(clock=lambda: now[0], sleep_fn=sleep_fn)
        limiter.acquire('https://a.example.org', 0.5, deadline=20.0)
        limiter.acquire('https://a.example.org', 0.5, deadline=20.0)
        self.assertEqual(sleeps, [0.5])
        with self.assertRaises(PublicPolicyTimeout):
            limiter.acquire('https://a.example.org', 2.0, deadline=11.0)

    def test_streaming_gzip_and_zip_bomb_protection(self):
        plain = b'<main><h1>Compressed Video</h1><video controls src="/v.mp4"></video></main>'
        compressed = gzip.compress(plain)
        self.assertEqual(read_bounded_body(io.BytesIO(compressed), 'gzip', max_bytes=len(plain)), plain)
        with self.assertRaises(PublicPolicyRejected):
            read_bounded_body(io.BytesIO(compressed), 'gzip', max_bytes=len(plain) - 1)

        bomb = gzip.compress(b'A' * 100_000)
        self.assertLess(len(bomb), 1024)
        with self.assertRaises(PublicPolicyRejected):
            read_bounded_body(io.BytesIO(bomb), 'gzip', max_bytes=4096)
        with self.assertRaises(PublicPolicyRejected):
            read_bounded_body(b'abc', 'br', max_bytes=1024)


class MultiTierExtractorTests(unittest.TestCase):
    PAGE_URL = 'https://video.example.org/watch/123'

    def test_tier_1a_json_ld_video_object_graph_and_arrays(self):
        html_graph = """
        <html><head>
        <script type="application/ld+json">
        {
          "@context": "https://schema.org",
          "@graph": [
            {"@type": "WebPage", "name": "Ignored"},
            {
              "@type": ["CreativeWork", "VideoObject"],
              "name": "Deep Ocean Documentary",
              "thumbnailUrl": {"@type": "ImageObject", "url": "https://cdn.example.org/thumb.jpg"},
              "duration": "PT1H2M3.5S",
              "contentUrl": "https://cdn.example.org/video.mp4"
            }
          ]
        }
        </script>
        </head><body><h1>Fallback</h1></body></html>
        """
        ev = extract_json_ld_video(html_graph, self.PAGE_URL)
        self.assertIsNotNone(ev)
        self.assertEqual(ev.tier, 'TIER_1A_JSON_LD')
        self.assertEqual(ev.title, 'Deep Ocean Documentary')
        self.assertEqual(ev.thumbnail_url, 'https://cdn.example.org/thumb.jpg')
        self.assertEqual(ev.duration_ms, 3_723_500)
        self.assertEqual(ev.media_url, 'https://cdn.example.org/video.mp4')

        html_array = """
        <script type="application/ld+json; charset=utf-8">
        [{"@type": "VideoObject", "name": "Clip Two", "thumbnailUrl": ["/t2.png"], "duration": "PT45S", "embedUrl": "/embed/2"}]
        </script>
        """
        ev2 = extract_json_ld_video(html_array, self.PAGE_URL)
        self.assertIsNotNone(ev2)
        self.assertEqual(ev2.title, 'Clip Two')
        self.assertEqual(ev2.thumbnail_url, 'https://video.example.org/t2.png')
        self.assertEqual(ev2.duration_ms, 45_000)
        self.assertEqual(ev2.media_url, 'https://video.example.org/embed/2')

        # Deceptive VideoObject without media evidence must be rejected.
        self.assertIsNone(extract_json_ld_video('<script type="application/ld+json">{"@type":"VideoObject"}</script>', self.PAGE_URL))

    def test_tier_1b_opengraph_and_twitter_player(self):
        html_og = """
        <html><head>
          <meta property="og:type" content="video.other">
          <meta property="og:title" content="OpenGraph Video Title">
          <meta property="og:image" content="https://cdn.example.org/og.jpg">
          <meta property="og:video:secure_url" content="https://cdn.example.org/stream.mp4">
          <meta property="video:duration" content="125">
        </head></html>
        """
        ev = extract_opengraph_video(html_og, self.PAGE_URL)
        self.assertIsNotNone(ev)
        self.assertEqual(ev.tier, 'TIER_1B_OPENGRAPH')
        self.assertEqual(ev.title, 'OpenGraph Video Title')
        self.assertEqual(ev.thumbnail_url, 'https://cdn.example.org/og.jpg')
        self.assertEqual(ev.duration_ms, 125_000)

        html_twitter = """
        <html><head>
          <meta name="twitter:title" content="Twitter Card Video">
          <meta name="twitter:image" content="https://cdn.example.org/tw.jpg">
          <meta name="twitter:player" content="https://player.example.org/embed/9">
        </head></html>
        """
        ev_tw = extract_opengraph_video(html_twitter, self.PAGE_URL)
        self.assertIsNotNone(ev_tw)
        self.assertEqual(ev_tw.title, 'Twitter Card Video')
        self.assertEqual(ev_tw.media_url, 'https://player.example.org/embed/9')

        # Article OG without og:video / twitter:player must stay None.
        self.assertIsNone(extract_opengraph_video('<meta property="og:title" content="Article"><meta property="og:image" content="https://cdn.example.org/a.jpg">', self.PAGE_URL))

    def test_tier_2_primary_video_filters_ads_hidden_and_prefers_main_controls(self):
        html = """
        <html>
          <head><title>Doc Title</title></head>
          <body>
            <div class="ad-banner sponsored"><video controls src="/ad.mp4"></video></div>
            <video hidden controls src="/hidden.mp4"></video>
            <div style="display: none"><video controls src="/none.mp4"></video></div>
            <aside><video src="/sidebar.mp4"></video></aside>
            <main>
              <h1>Main Player Title</h1>
              <video controls data-duration-ms="42000" data-video-id="vid-99" poster="https://cdn.example.org/p.jpg">
                <source src="/main-video.mp4" type="video/mp4">
              </video>
            </main>
          </body>
        </html>
        """
        ev = extract_html_evidence(html, self.PAGE_URL)
        self.assertIsNotNone(ev)
        self.assertEqual(ev.tier, 'TIER_2_DOM_VIDEO')
        self.assertEqual(ev.title, 'Main Player Title')
        self.assertEqual(ev.thumbnail_url, 'https://cdn.example.org/p.jpg')
        self.assertEqual(ev.duration_ms, 42_000)
        self.assertEqual(ev.media_url, 'https://video.example.org/main-video.mp4')
        self.assertEqual(ev.video_id, 'vid-99')

        # Ad-only or poster-only or javascript: source must stay None.
        self.assertIsNone(extract_primary_video_dom('<div class="sponsored"><video controls src="/ad.mp4"></video></div>', self.PAGE_URL))
        self.assertIsNone(extract_primary_video_dom('<main><video poster="https://cdn.example.org/p.jpg"></video></main>', self.PAGE_URL))
        self.assertIsNone(extract_primary_video_dom('<main><video controls src="javascript:alert(1)"></video></main>', self.PAGE_URL))

    def test_l2_xhr_extractor_validates_types_bounds_and_dom_crosscheck(self):
        good_xhr = [{'url': 'https://api.example.org/v/1', 'status': 200, 'body': json.dumps({
            'data': {
                'videoId': 'vid-99',
                'pageUrl': self.PAGE_URL,
                'title': 'XHR Video Title',
                'thumbnailUrl': 'https://cdn.example.org/xhr.jpg',
                'durationMs': 95_000,
                'streamUrl': 'https://cdn.example.org/master.m3u8',
            }
        }).encode()}]
        ev = extract_xhr_evidence(good_xhr, self.PAGE_URL)
        self.assertIsNotNone(ev)
        self.assertEqual(ev.tier, 'L2_XHR_JSON')
        self.assertEqual(ev.evidence, 'DYNAMIC_VIDEO_XHR')
        self.assertEqual(ev.video_id, 'vid-99')
        self.assertEqual(ev.duration_ms, 95_000)

        # Bad types/bounds must be rejected.
        for bad_payload in [
            {'videoId': 123, 'title': 'Numeric ID'},
            {'videoId': 'vid-1', 'durationMs': True},
            {'videoId': 'vid-1', 'durationMs': -5},
            {'videoId': 'vid-1', 'durationMs': 86_400_001},
            {'videoId': 'vid-1', 'title': ['wrong']},
            {'videoId': 'vid-1', 'mediaUrl': 'javascript:alert(1)'},
            {'videoId': 'vid-1', 'pageUrl': 'https://other.example.org/wrong'},
        ]:
            with self.subTest(payload=bad_payload):
                self.assertIsNone(extract_xhr_evidence([{'url': 'https://api.example.org/v', 'status': 200, 'body': json.dumps(bad_payload).encode()}], self.PAGE_URL))

        # Cross-check conflict with DOM evidence must fail closed.
        dom_conflict = extract_primary_video_dom(
            '<main><h1>Different DOM Title</h1><video data-video-id="vid-99" controls src="/v.mp4"></video></main>',
            self.PAGE_URL,
        )
        self.assertIsNone(extract_xhr_evidence(good_xhr, self.PAGE_URL, dom_evidence=dom_conflict))


class ScopedAdaptiveRelocatorTests(unittest.TestCase):
    def test_unique_match_above_threshold_relocates_within_exact_scope(self):
        original_html = '<main><section class="player-shell"><video id="main-vid" class="vjs-tech primary" controls data-role="main" src="/a.mp4"></video></section></main>'
        from esv_verify.extractors import parse_dom
        orig_node = parse_dom(original_html).find_by_tag('video')[0]
        sig = ElementSignature.from_node(orig_node, host='video.example.org', rule_version=2)

        # Layout shifts slightly (extra wrapper div + class tweak), but signature still uniquely matches >= 0.75.
        redesigned_html = '<main><div class="wrapper"><section class="player-shell"><video id="main-vid" class="vjs-tech" controls data-role="main" src="/b.mp4"></video></section></div></main>'
        res = relocate_element(redesigned_html, sig, host='video.example.org', rule_version=2)
        self.assertTrue(res.matched)
        self.assertEqual(res.status, 'MATCHED')
        self.assertGreaterEqual(res.score, ACCEPTANCE_THRESHOLD)
        self.assertEqual(res.matched_count, 1)
        self.assertEqual(res.node.attrs.get('src'), '/b.mp4')

        # Cross-host or cross-rule-version MUST refuse via SCOPE_MISMATCH.
        wrong_host = relocate_element(redesigned_html, sig, host='other.example.org', rule_version=2)
        self.assertEqual(wrong_host.status, 'INSUFFICIENT')
        self.assertEqual(wrong_host.reason, 'SCOPE_MISMATCH')
        wrong_ver = relocate_element(redesigned_html, sig, host='video.example.org', rule_version=3)
        self.assertEqual(wrong_ver.status, 'INSUFFICIENT')
        self.assertEqual(wrong_ver.reason, 'SCOPE_MISMATCH')

    def test_ambiguous_multi_match_and_low_confidence_report_degraded_or_insufficient(self):
        sig = ElementSignature(
            host='video.example.org',
            rule_version=1,
            tag='video',
            id_attr='player',
            classes=('vjs-tech', 'primary'),
            attributes=(('data-role', 'main'),),
            ancestor_tags=('body', 'main', 'section'),
        )
        # Ambiguous: two identical candidates both score >= 0.75.
        ambiguous_html = """
        <main>
          <section><video id="player" class="vjs-tech primary" data-role="main" src="/one.mp4"></video></section>
          <section><video id="player" class="vjs-tech primary" data-role="main" src="/two.mp4"></video></section>
        </main>
        """
        res_amb = relocate_element(ambiguous_html, sig, host='video.example.org', rule_version=1)
        self.assertFalse(res_amb.matched)
        self.assertEqual(res_amb.status, 'DEGRADED')
        self.assertEqual(res_amb.reason, 'AMBIGUOUS_MATCH')
        self.assertIsNone(res_amb.node)

        # Below threshold (< 0.75, >= 0.40) -> DEGRADED, never promoted.
        degraded_html = '<main><section><video id="other" class="vjs-tech" data-role="main" src="/weak.mp4"></video></section></main>'
        res_degraded = relocate_element(degraded_html, sig, host='video.example.org', rule_version=1)
        self.assertFalse(res_degraded.matched)
        self.assertEqual(res_degraded.status, 'DEGRADED')
        self.assertEqual(res_degraded.reason, 'BELOW_THRESHOLD')
        self.assertGreaterEqual(res_degraded.score, 0.40)
        self.assertLess(res_degraded.score, ACCEPTANCE_THRESHOLD)
        self.assertIsNone(res_degraded.node)

        # Very low score (< 0.40) or ad-only -> INSUFFICIENT.
        weak_html = '<main><section><video id="other" class="vjs-tech" src="/weak.mp4"></video></section></main>'
        res_weak = relocate_element(weak_html, sig, host='video.example.org', rule_version=1)
        self.assertFalse(res_weak.matched)
        self.assertEqual(res_weak.status, 'INSUFFICIENT')
        self.assertLess(res_weak.score, 0.40)
        self.assertIsNone(res_weak.node)

        unrelated_html = '<aside class="ad"><video src="/ad.mp4"></video></aside>'
        res_insuff = relocate_element(unrelated_html, sig, host='video.example.org', rule_version=1)
        self.assertFalse(res_insuff.matched)
        self.assertEqual(res_insuff.status, 'INSUFFICIENT')
        self.assertIsNone(res_insuff.node)

        # Registry lookup keeps strict (host, rule_version) scoping.
        reg = ScopedAdaptiveRegistry()
        reg.register(sig)
        self.assertEqual(relocate_from_registry(degraded_html, reg, host='video.example.org', rule_version=2).status, 'INSUFFICIENT')
        self.assertEqual(score_element(parse_dom_single(unrelated_html, 'video'), sig), 0.0)


def parse_dom_single(html: str, tag: str):
    from esv_verify.extractors import parse_dom
    return parse_dom(html).find_by_tag(tag)[0]


class OptInPublicAdapterEndToEndTests(unittest.TestCase):
    def test_verify_public_supports_l1_adaptive_l2_and_refuses_unadmitted_or_ambiguous(self):
        cap = PublicSourceCapability((
            PublicSourceRule('video.example.org', '/watch', rule_version=1, allow_dynamic=True, allow_adaptive=True, min_request_interval_seconds=0.0),
        ))
        unadmitted = verify_public(make_req('https://other.example.org/watch/1'), cap, time.monotonic() + 5)
        self.assertEqual(unadmitted['outcome'], 'UNSUPPORTED')

        # L1 Tier 1A via mock public transport (gzipped response).
        body_l1 = gzip.compress(b'<script type="application/ld+json">{"@type":"VideoObject","name":"Public Clip","contentUrl":"/v.mp4","duration":"PT30S"}</script>')
        fetcher_l1 = PublicHttpsFetcher(
            dns_resolver=fake_dns(['93.184.216.34']),
            transport=lambda u, ip, h, t: (404, [], b'') if u.endswith('/robots.txt') else (200, [('Content-Type', 'text/html'), ('Content-Encoding', 'gzip')], body_l1),
            sleep_fn=lambda _: None,
        )
        res_l1 = verify_public(make_req('https://video.example.org/watch/1'), cap, time.monotonic() + 5, fetcher=fetcher_l1)
        self.assertEqual(res_l1['outcome'], 'PAGE_EVIDENCE')
        self.assertEqual(res_l1['evidence'], 'HTML_VIDEO')
        self.assertEqual(res_l1['title'], 'Public Clip')
        self.assertEqual(res_l1['durationMs'], 30_000)

        # Ambiguous adaptive DOM + no L2 -> must return INSUFFICIENT, never false positive.
        reg = ScopedAdaptiveRegistry()
        reg.register(ElementSignature('video.example.org', 1, 'video', id_attr='p', classes=('v',), ancestor_tags=('body', 'div')))
        ambiguous_body = b'<div><video id="p" class="v"></video><video id="p" class="v"></video></div>'
        fetcher_amb = PublicHttpsFetcher(
            dns_resolver=fake_dns(['93.184.216.34']),
            transport=lambda u, ip, h, t: (404, [], b'') if u.endswith('/robots.txt') else (200, [('Content-Type', 'text/html')], ambiguous_body),
            sleep_fn=lambda _: None,
        )
        res_amb = verify_public(make_req('https://video.example.org/watch/1', dynamic=False), cap, time.monotonic() + 5, fetcher=fetcher_amb, adaptive_registry=reg)
        self.assertEqual(res_amb['outcome'], 'INSUFFICIENT')

        # L2 XHR fallback when static L1 is insufficient and dynamicAllowed=True.
        shell_body = b'<html><body><div id="app">Loading...</div></body></html>'
        fetcher_shell = PublicHttpsFetcher(
            dns_resolver=fake_dns(['93.184.216.34']),
            transport=lambda u, ip, h, t: (404, [], b'') if u.endswith('/robots.txt') else (200, [('Content-Type', 'text/html')], shell_body),
            sleep_fn=lambda _: None,
        )

        def dyn_fetcher(url, c, r, dl):
            dom_html = b'<main><h1>Dynamic Stream</h1><video data-video-id="dyn-1" src="/dyn.mp4"></video></main>'
            xhr = [{'url': 'https://video.example.org/api/v/dyn-1', 'status': 200, 'body': json.dumps({
                'videoId': 'dyn-1',
                'pageUrl': url,
                'title': 'Dynamic Stream',
                'thumbnailUrl': 'https://cdn.example.org/dyn.jpg',
                'durationMs': 15_000,
            }).encode()}]
            return dom_html, xhr

        res_l2 = verify_public(
            make_req('https://video.example.org/watch/1', dynamic=True),
            cap, time.monotonic() + 5, fetcher=fetcher_shell, dynamic_fetcher=dyn_fetcher,
        )
        self.assertEqual(res_l2['outcome'], 'PAGE_EVIDENCE')
        self.assertEqual(res_l2['evidence'], 'DYNAMIC_VIDEO_XHR')
        self.assertEqual(res_l2['title'], 'Dynamic Stream')
        self.assertEqual(res_l2['thumbnailUrl'], 'https://cdn.example.org/dyn.jpg')
        self.assertEqual(res_l2['durationMs'], 15_000)

    def test_public_capability_validation_and_selector_ducktype_compatibility(self):
        for bad_host in ['127.0.0.1', 'localhost', 'video.local', 'Video.Example.org']:
            with self.subTest(host=bad_host), self.assertRaises(ValueError):
                PublicSourceRule(bad_host)
        with self.assertRaises(ValueError):
            PublicSourceCapability((PublicSourceRule('video.example.org', '/watch'),), max_redirects=3)
        with self.assertRaises(ValueError):
            PublicSourceCapability((PublicSourceRule('video.example.org', '/watch'),), max_html_bytes=524_289)

        # Simulate Scrapling Selector._root (lxml-style element interface) without requiring scrapling wheel.
        class FakeElem:
            def __init__(self, tag, attrib=None, text=None, children=()):
                self.tag = tag
                self.attrib = attrib or {}
                self.text = text
                self.tail = None
                self._children = list(children)
            def __iter__(self):
                return iter(self._children)

        class FakeSelector:
            def __init__(self, root):
                self._root = root
            def css(self, _):
                return []

        root = FakeElem('html', children=[
            FakeElem('body', children=[
                FakeElem('main', children=[
                    FakeElem('h1', text='Selector Title'),
                    FakeElem('video', {'controls': '', 'poster': 'https://cdn.example.org/s.jpg'}, children=[
                        FakeElem('source', {'src': '/stream.mp4'}),
                    ]),
                ]),
            ]),
        ])
        ev = extract_html_evidence(FakeSelector(root), 'https://video.example.org/watch/9')
        self.assertIsNotNone(ev)
        self.assertEqual(ev.title, 'Selector Title')
        self.assertEqual(ev.thumbnail_url, 'https://cdn.example.org/s.jpg')
        self.assertEqual(ev.media_url, 'https://video.example.org/stream.mp4')

        # Opt-in VerificationService(public_capability=...) enforces public capability while keeping others UNSUPPORTED.
        cap = PublicSourceCapability((PublicSourceRule('video.example.org', '/watch', min_request_interval_seconds=0.0),))
        service = VerificationService(public_capability=cap)
        self.assertEqual(service.verify(make_req('https://other.example.org/watch/1'))['outcome'], 'UNSUPPORTED')
        with patch('esv_verify.public_policy.PublicHttpsFetcher.fetch_html') as mock_fetch:
            mock_fetch.return_value = type('R', (), {
                'final_url': 'https://video.example.org/watch/1',
                'status': 200,
                'content_type': 'text/html',
                'body': b'<meta property="og:video" content="https://cdn.example.org/v.mp4"><meta property="og:title" content="Service Public">',
                'redirect_count': 0,
            })()
            ok = service.verify(make_req('https://video.example.org/watch/1'))
            self.assertEqual(ok['outcome'], 'PAGE_EVIDENCE')
            self.assertEqual(ok['title'], 'Service Public')


if __name__ == '__main__':
    unittest.main(verbosity=2)
