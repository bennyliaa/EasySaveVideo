"""Multi-tier HTML & L2 XHR video page extractors.

Integrates cleanly with Scrapling ``Selector`` when ``scrapling`` is installed,
and falls back to a bounded pure-stdlib ``HTMLParser`` DOM builder otherwise.
"""
from __future__ import annotations

from collections import deque
from dataclasses import dataclass
from html.parser import HTMLParser
import importlib.util
import re
from typing import Any, Iterable, Iterator
from urllib.parse import urljoin, urlsplit

from .protocol import InvalidRequest, page_url, public_thumbnail, strict_json, valid_title

MAX_HTML_NODES = 8_192
MAX_HTML_DEPTH = 96
MAX_JSON_LD_SCRIPTS = 16
MAX_JSON_LD_BYTES = 65_536
MAX_JSON_LD_NODES = 256
MAX_XHR_ITEMS = 32
MAX_XHR_BYTES = 65_536
MAX_DURATION_MS = 86_400_000

_VOID_TAGS = frozenset({
    'area', 'base', 'br', 'col', 'embed', 'hr', 'img', 'input',
    'link', 'meta', 'param', 'source', 'track', 'wbr',
})
_RAW_TEXT_TAGS = frozenset({'script', 'style'})
_SUPPRESSED_DOM_TAGS = frozenset({'svg', 'aside', 'template', 'noscript', 'script', 'style'})
_AD_INTENT_TOKENS = frozenset({'ad', 'ads', 'advert', 'advertisement', 'sponsored', 'promo'})
_TOKEN_SPLIT_RE = re.compile(r'[^a-z0-9]+')
_SPACE_RE = re.compile(r'\s+')
_VIDEO_OBJECT_TYPES = frozenset({'VideoObject', 'https://schema.org/VideoObject', 'http://schema.org/VideoObject'})


@dataclass(frozen=True)
class ExtractedEvidence:
    tier: str
    evidence: str
    title: str | None = None
    thumbnail_url: str | None = None
    duration_ms: int | None = None
    media_url: str | None = None
    video_id: str | None = None
    confidence: int = 0


class DomNode:
    """Lightweight bounded DOM node used uniformly across stdlib and Scrapling trees."""

    __slots__ = ('tag', 'attrs', 'children', 'parent', 'text_parts')

    def __init__(self, tag: str, attrs: dict[str, str] | None = None, parent: DomNode | None = None):
        self.tag: str = tag.lower()
        self.attrs: dict[str, str] = attrs if attrs is not None else {}
        self.children: list[DomNode] = []
        self.parent: DomNode | None = parent
        self.text_parts: list[str] = []

    def own_text(self) -> str:
        return ''.join(self.text_parts)

    def all_text(self) -> str:
        parts: list[str] = []
        stack: list[DomNode] = [self]
        while stack:
            node = stack.pop()
            if node.text_parts:
                parts.append(''.join(node.text_parts))
            # Push children in reverse order for preorder text collection.
            for child in reversed(node.children):
                stack.append(child)
        return ' '.join(parts)

    def ancestors(self) -> list[DomNode]:
        out: list[DomNode] = []
        cur = self.parent
        while cur is not None and cur.tag != '#document':
            out.append(cur)
            cur = cur.parent
        return out

    def iter_nodes(self, max_nodes: int = MAX_HTML_NODES) -> Iterator[DomNode]:
        count = 0
        stack: list[DomNode] = [self]
        while stack:
            node = stack.pop()
            if node.tag != '#document':
                count += 1
                if count > max_nodes:
                    return
                yield node
            for child in reversed(node.children):
                stack.append(child)

    def find_by_tag(self, tag: str, max_nodes: int = MAX_HTML_NODES) -> list[DomNode]:
        target = tag.lower()
        return [node for node in self.iter_nodes(max_nodes) if node.tag == target]


class _StdlibDomBuilder(HTMLParser):
    def __init__(self, max_nodes: int = MAX_HTML_NODES, max_depth: int = MAX_HTML_DEPTH):
        super().__init__(convert_charrefs=True)
        self.root = DomNode('#document')
        self._stack: list[DomNode] = [self.root]
        self._max_nodes = max_nodes
        self._max_depth = max_depth
        self._node_count = 0
        self._raw_tag: str | None = None

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]):
        if self._node_count >= self._max_nodes:
            return
        name = tag.lower()
        if self._raw_tag is not None:
            return
        if len(self._stack) >= self._max_depth:
            return
        attr_map: dict[str, str] = {}
        for k, v in attrs:
            if k:
                key = k.lower()
                if key not in attr_map:
                    attr_map[key] = '' if v is None else v
        parent = self._stack[-1]
        node = DomNode(name, attr_map, parent=parent)
        parent.children.append(node)
        self._node_count += 1
        if name in _VOID_TAGS:
            return
        self._stack.append(node)
        if name in _RAW_TEXT_TAGS:
            self._raw_tag = name

    def handle_startendtag(self, tag: str, attrs: list[tuple[str, str | None]]):
        if self._node_count >= self._max_nodes or self._raw_tag is not None:
            return
        if len(self._stack) >= self._max_depth:
            return
        attr_map = {}
        for k, v in attrs:
            if k:
                key = k.lower()
                if key not in attr_map:
                    attr_map[key] = '' if v is None else v
        parent = self._stack[-1]
        node = DomNode(tag.lower(), attr_map, parent=parent)
        parent.children.append(node)
        self._node_count += 1

    def handle_endtag(self, tag: str):
        name = tag.lower()
        if self._raw_tag is not None:
            if name == self._raw_tag:
                self._raw_tag = None
            else:
                return
        for idx in range(len(self._stack) - 1, 0, -1):
            if self._stack[idx].tag == name:
                del self._stack[idx:]
                break

    def handle_data(self, data: str):
        if data and self._stack:
            self._stack[-1].text_parts.append(data)


def _from_lxml_root(lxml_root: Any, max_nodes: int = MAX_HTML_NODES) -> DomNode:
    """Adapt Scrapling's lxml _root element tree into bounded DomNode."""
    doc = DomNode('#document')
    count = 0
    stack: list[tuple[Any, DomNode]] = [(lxml_root, doc)]
    while stack:
        elem, parent = stack.pop()
        tag = getattr(elem, 'tag', None)
        if not isinstance(tag, str):
            continue
        count += 1
        if count > max_nodes:
            break
        attrs = {str(k).lower(): str(v) for k, v in getattr(elem, 'attrib', {}).items()}
        node = DomNode(tag, attrs, parent=parent)
        text = getattr(elem, 'text', None)
        if isinstance(text, str) and text:
            node.text_parts.append(text)
        parent.children.append(node)
        children = list(elem)
        for child in reversed(children):
            stack.append((child, node))
        tail = getattr(elem, 'tail', None)
        if isinstance(tail, str) and tail and parent.tag != '#document':
            parent.text_parts.append(tail)
    return doc


def parse_dom(html_or_selector: Any, page_url_str: str = '') -> DomNode:
    """Parse HTML bytes/str via Scrapling Selector if available (or stdlib fallback), or wrap a Selector/DomNode."""
    if isinstance(html_or_selector, DomNode):
        return html_or_selector
    if hasattr(html_or_selector, 'css') and hasattr(html_or_selector, '_root'):
        return _from_lxml_root(html_or_selector._root)
    if isinstance(html_or_selector, (bytes, bytearray)):
        html_text = bytes(html_or_selector).decode('utf-8', errors='replace')
    elif isinstance(html_or_selector, str):
        html_text = html_or_selector
    else:
        raise TypeError('Expected HTML str/bytes, DomNode, or Scrapling Selector')
    if importlib.util.find_spec('scrapling') is not None:
        from scrapling import Selector
        selector = Selector(html_text, url=page_url_str or None, huge_tree=False, adaptive=False)
        return _from_lxml_root(selector._root)
    builder = _StdlibDomBuilder()
    builder.feed(html_text)
    builder.close()
    return builder.root


def clean_text(raw: str | None) -> str | None:
    if not isinstance(raw, str):
        return None
    normalized = ' '.join(raw.split())
    if not normalized or not valid_title(normalized):
        return None
    return normalized


def parse_duration_ms_value(raw: Any) -> int | None:
    if type(raw) is int and 1 <= raw <= MAX_DURATION_MS:
        return raw
    if isinstance(raw, str) and raw.isdigit() and 1 <= len(raw) <= 8:
        val = int(raw)
        if 1 <= val <= MAX_DURATION_MS:
            return val
    return None


def parse_duration_seconds_or_iso(raw: Any) -> int | None:
    """Linear-time parser (zero regex) for ISO-8601 PT#H#M#S, HH:MM:SS, MM:SS, and numeric seconds."""
    if type(raw) is bool:
        return None
    if isinstance(raw, (int, float)):
        if raw <= 0 or raw > 86_400:
            return None
        ms = int(round(raw * 1000))
        return ms if 1 <= ms <= MAX_DURATION_MS else None
    if not isinstance(raw, str):
        return None
    text = raw.strip()
    if not text or len(text) > 64 or any(ord(c) < 32 for c in text):
        return None
    if text.upper().startswith('PT'):
        return _parse_iso_duration_ms(text)
    if ':' in text:
        return _parse_colon_duration_ms(text)
    core = text[:-1] if text.endswith(('s', 'S')) else text
    if not core:
        return None
    parsed = _parse_decimal_seconds(core, max_whole=86_400)
    if parsed is None:
        return None
    whole, frac_ms = parsed
    ms = whole * 1000 + frac_ms
    return ms if 1 <= ms <= MAX_DURATION_MS else None


def _parse_iso_duration_ms(text: str) -> int | None:
    if len(text) < 4:
        return None
    idx = 2
    seen_h = seen_m = seen_s = False
    total_ms = 0
    n = len(text)
    while idx < n:
        num_start = idx
        while idx < n and '0' <= text[idx] <= '9':
            idx += 1
        if idx == num_start or idx - num_start > 9 or idx >= n:
            return None
        whole = int(text[num_start:idx])
        frac_ms = 0
        has_frac = False
        if text[idx] in ('.', ','):
            has_frac = True
            idx += 1
            frac_start = idx
            while idx < n and '0' <= text[idx] <= '9':
                idx += 1
            if idx == frac_start or idx - frac_start > 6 or idx >= n:
                return None
            frac_str = (text[frac_start:idx] + '000')[:3]
            frac_ms = int(frac_str)
        unit = text[idx]
        idx += 1
        if unit in ('H', 'h'):
            if seen_h or seen_m or seen_s or has_frac or whole > 24:
                return None
            seen_h = True
            total_ms += whole * 3_600_000
        elif unit in ('M', 'm'):
            if seen_m or seen_s or has_frac or whole > 1_440:
                return None
            seen_m = True
            total_ms += whole * 60_000
        elif unit in ('S', 's'):
            if seen_s or whole > 86_400:
                return None
            seen_s = True
            total_ms += whole * 1000 + frac_ms
        else:
            return None
        if total_ms > MAX_DURATION_MS:
            return None
    return total_ms if (seen_h or seen_m or seen_s) and 1 <= total_ms <= MAX_DURATION_MS else None


def _parse_colon_duration_ms(text: str) -> int | None:
    parts = text.split(':')
    if len(parts) not in (2, 3) or any(not p or len(p) > 10 for p in parts):
        return None
    if len(parts) == 3:
        if not parts[0].isascii() or not parts[0].isdecimal() or not parts[1].isascii() or not parts[1].isdecimal():
            return None
        hours = int(parts[0])
        minutes = int(parts[1])
        if hours > 24 or not 0 <= minutes <= 59:
            return None
        sec_part = parts[2]
    else:
        if not parts[0].isascii() or not parts[0].isdecimal():
            return None
        hours = 0
        minutes = int(parts[0])
        if minutes > 1_440:
            return None
        sec_part = parts[1]
    parsed = _parse_decimal_seconds(sec_part, max_whole=59)
    if parsed is None:
        return None
    seconds, frac_ms = parsed
    ms = ((hours * 60 + minutes) * 60 + seconds) * 1000 + frac_ms
    return ms if 1 <= ms <= MAX_DURATION_MS else None


def _parse_decimal_seconds(value: str, max_whole: int) -> tuple[int, int] | None:
    if '.' in value:
        whole_str, frac_str = value.split('.', 1)
        if not frac_str or len(frac_str) > 6 or not frac_str.isascii() or not frac_str.isdecimal():
            return None
        frac_ms = int((frac_str + '000')[:3])
    else:
        whole_str, frac_ms = value, 0
    if not whole_str or len(whole_str) > 6 or not whole_str.isascii() or not whole_str.isdecimal():
        return None
    whole = int(whole_str)
    if whole > max_whole:
        return None
    return whole, frac_ms


def safe_media_url(raw: str | None, base_url: str) -> str | None:
    if not isinstance(raw, str):
        return None
    candidate = raw.strip()
    if (not candidate or any(ord(c) <= 32 or 127 <= ord(c) <= 159 for c in candidate)
            or '\\' in candidate or '#' in candidate):
        return None
    lowered = candidate.lower()
    if lowered.startswith(('javascript:', 'data:', 'blob:', 'mailto:', 'file:')):
        return None
    try:
        if ':' in candidate.split('/', 1)[0]:
            page_url(candidate)
        resolved = urljoin(base_url, candidate)
        if '#' in resolved or resolved == base_url:
            return None
        page_url(resolved)
        return resolved
    except (InvalidRequest, ValueError):
        return None


def safe_thumb_url(raw: str | None, base_url: str) -> str | None:
    if not isinstance(raw, str):
        return None
    candidate = raw.strip()
    if not candidate or candidate.lower().startswith(('javascript:', 'data:', 'blob:', 'file:')):
        return None
    try:
        resolved = urljoin(base_url, candidate)
    except ValueError:
        return None
    return public_thumbnail(resolved)


def is_hidden_or_ad_node(node: DomNode) -> bool:
    for cur in [node, *node.ancestors()]:
        if cur.tag in _SUPPRESSED_DOM_TAGS:
            return True
        attrs = cur.attrs
        if 'hidden' in attrs or attrs.get('aria-hidden', '').lower() == 'true':
            return True
        style = _SPACE_RE.sub('', attrs.get('style', '').lower())
        if 'display:none' in style or 'visibility:hidden' in style:
            return True
        tokens = set(_TOKEN_SPLIT_RE.split((attrs.get('id', '') + ' ' + attrs.get('class', '')).lower()))
        if tokens.intersection(_AD_INTENT_TOKENS):
            return True
    return False


def _extract_json_ld_thumbnail(value: Any, base_url: str) -> str | None:
    if isinstance(value, str):
        return safe_thumb_url(value, base_url)
    if isinstance(value, dict):
        return safe_thumb_url(value.get('url') or value.get('contentUrl'), base_url)
    if isinstance(value, list):
        for item in value[:16]:
            thumb = _extract_json_ld_thumbnail(item, base_url)
            if thumb is not None:
                return thumb
    return None


def _is_video_object(obj: dict[str, Any]) -> bool:
    raw_type = obj.get('@type')
    if isinstance(raw_type, str):
        return raw_type in _VIDEO_OBJECT_TYPES
    if isinstance(raw_type, list):
        return any(isinstance(entry, str) and entry in _VIDEO_OBJECT_TYPES for entry in raw_type)
    return False


def extract_json_ld_video(html_or_dom: Any, page_url_str: str) -> ExtractedEvidence | None:
    """Tier 1A: Extract JSON-LD VideoObject from top-level dict, array, or @graph."""
    dom = parse_dom(html_or_dom, page_url_str)
    scripts = [
        node for node in dom.find_by_tag('script')
        if node.attrs.get('type', '').split(';', 1)[0].strip().lower() == 'application/ld+json'
    ][:MAX_JSON_LD_SCRIPTS]
    for script in scripts:
        raw_text = script.own_text().strip()
        if not raw_text:
            continue
        raw_bytes = raw_text.encode('utf-8', errors='strict') if isinstance(raw_text, str) else raw_text
        if len(raw_bytes) > MAX_JSON_LD_BYTES:
            continue
        try:
            parsed = strict_json(raw_bytes)
        except (InvalidRequest, UnicodeError):
            continue
        queue: deque[tuple[Any, int]] = deque([(parsed, 0)])
        visited = 0
        while queue and visited < MAX_JSON_LD_NODES:
            item, depth = queue.popleft()
            visited += 1
            if depth > 8:
                continue
            if isinstance(item, list):
                for child in item[:64]:
                    queue.append((child, depth + 1))
                continue
            if not isinstance(item, dict):
                continue
            if _is_video_object(item):
                media_url = (safe_media_url(item.get('contentUrl'), page_url_str)
                             or safe_media_url(item.get('embedUrl'), page_url_str))
                if media_url is not None:
                    title = clean_text(item.get('name') or item.get('headline'))
                    thumb = _extract_json_ld_thumbnail(item.get('thumbnailUrl'), page_url_str)
                    duration = parse_duration_seconds_or_iso(item.get('duration'))
                    return ExtractedEvidence(
                        tier='TIER_1A_JSON_LD',
                        evidence='HTML_VIDEO',
                        title=title,
                        thumbnail_url=thumb,
                        duration_ms=duration,
                        media_url=media_url,
                        confidence=90,
                    )
            graph = item.get('@graph')
            if isinstance(graph, list):
                for child in graph[:64]:
                    queue.append((child, depth + 1))
    return None


def _meta_map(dom: DomNode) -> dict[str, list[str]]:
    values: dict[str, list[str]] = {}
    for meta in dom.find_by_tag('meta'):
        if is_hidden_or_ad_node(meta):
            continue
        key = (meta.attrs.get('property') or meta.attrs.get('name') or '').strip().lower()
        content = meta.attrs.get('content')
        if key and isinstance(content, str) and content.strip():
            values.setdefault(key, []).append(content.strip())
    return values


def _first_doc_title(dom: DomNode) -> str | None:
    for title_node in dom.find_by_tag('title'):
        if not is_hidden_or_ad_node(title_node):
            cleaned = clean_text(title_node.all_text())
            if cleaned:
                return cleaned
    return None


def extract_opengraph_video(html_or_dom: Any, page_url_str: str) -> ExtractedEvidence | None:
    """Tier 1B: Extract OpenGraph og:video* and Twitter Player Card metadata."""
    dom = parse_dom(html_or_dom, page_url_str)
    meta = _meta_map(dom)
    media_url: str | None = None
    for key in ('og:video:secure_url', 'og:video:url', 'og:video', 'twitter:player'):
        for raw_val in meta.get(key, ()):
            media_url = safe_media_url(raw_val, page_url_str)
            if media_url is not None:
                break
        if media_url is not None:
            break
    if media_url is None:
        return None
    title = None
    for key in ('og:title', 'twitter:title'):
        for raw_val in meta.get(key, ()):
            title = clean_text(raw_val)
            if title is not None:
                break
        if title is not None:
            break
    if title is None:
        title = _first_doc_title(dom)
    thumb = None
    for key in ('og:image:secure_url', 'og:image', 'twitter:image'):
        for raw_val in meta.get(key, ()):
            thumb = safe_thumb_url(raw_val, page_url_str)
            if thumb is not None:
                break
        if thumb is not None:
            break
    duration = None
    for key in ('video:duration', 'og:video:duration'):
        for raw_val in meta.get(key, ()):
            duration = parse_duration_seconds_or_iso(raw_val)
            if duration is not None:
                break
        if duration is not None:
            break
    return ExtractedEvidence(
        tier='TIER_1B_OPENGRAPH',
        evidence='HTML_VIDEO',
        title=title,
        thumbnail_url=thumb,
        duration_ms=duration,
        media_url=media_url,
        confidence=85,
    )


def _video_sources(video_node: DomNode, page_url_str: str) -> list[str]:
    candidates: list[str] = []
    if 'src' in video_node.attrs:
        candidates.append(video_node.attrs['src'])
    for child in video_node.children:
        if child.tag == 'source' and 'src' in child.attrs:
            candidates.append(child.attrs['src'])
    valid: list[str] = []
    seen: set[str] = set()
    for raw in candidates:
        resolved = safe_media_url(raw, page_url_str)
        if resolved is None:
            return []
        if resolved not in seen:
            seen.add(resolved)
            valid.append(resolved)
    return valid


def extract_primary_video_dom(html_or_dom: Any, page_url_str: str) -> ExtractedEvidence | None:
    """Tier 2: General primary <video> DOM extractor filtering ads/hidden nodes."""
    dom = parse_dom(html_or_dom, page_url_str)
    meta = _meta_map(dom)
    scored: list[tuple[tuple[int, int], DomNode, list[str]]] = []
    for idx, video in enumerate(dom.find_by_tag('video')):
        if is_hidden_or_ad_node(video):
            continue
        sources = _video_sources(video, page_url_str)
        if not sources:
            continue
        ancestors = {anc.tag for anc in video.ancestors()}
        score = 0
        if video.attrs.get('data-esv-primary') == 'true':
            score += 100
        if 'main' in ancestors:
            score += 30
        if 'controls' in video.attrs:
            score += 20
        if 'article' not in ancestors:
            score += 10
        if 'poster' in video.attrs:
            score += 5
        scored.append(((score, -idx), video, sources))
    if not scored:
        return None
    scored.sort(key=lambda item: item[0], reverse=True)
    _, best_video, best_sources = scored[0]

    title = None
    for raw_val in meta.get('og:title', ()):
        title = clean_text(raw_val)
        if title is not None:
            break
    if title is None:
        for h1 in dom.find_by_tag('h1'):
            if is_hidden_or_ad_node(h1):
                continue
            if any(anc.tag == 'main' for anc in h1.ancestors()):
                title = clean_text(h1.all_text())
                if title is not None:
                    break
    if title is None:
        for h1 in dom.find_by_tag('h1'):
            if not is_hidden_or_ad_node(h1):
                title = clean_text(h1.all_text())
                if title is not None:
                    break
    if title is None:
        title = _first_doc_title(dom)

    thumb = safe_thumb_url(best_video.attrs.get('poster'), page_url_str)
    if thumb is None:
        for raw_val in meta.get('og:image', ()):
            thumb = safe_thumb_url(raw_val, page_url_str)
            if thumb is not None:
                break

    duration = parse_duration_ms_value(best_video.attrs.get('data-duration-ms'))
    if duration is None:
        duration = parse_duration_seconds_or_iso(best_video.attrs.get('data-duration'))
    if duration is None:
        for raw_val in meta.get('video:duration', ()):
            duration = parse_duration_seconds_or_iso(raw_val)
            if duration is not None:
                break

    raw_vid = (best_video.attrs.get('data-video-id') or best_video.attrs.get('data-id') or '').strip()
    video_id = (raw_vid if 1 <= len(raw_vid) <= 128 and not any(ord(c) < 32 or 127 <= ord(c) <= 159 for c in raw_vid)
                else None)

    return ExtractedEvidence(
        tier='TIER_2_DOM_VIDEO',
        evidence='HTML_VIDEO',
        title=title,
        thumbnail_url=thumb,
        duration_ms=duration,
        media_url=best_sources[0],
        video_id=video_id,
        confidence=80,
    )


def extract_html_evidence(html_or_selector: Any, page_url_str: str) -> ExtractedEvidence | None:
    """Run Tier 1A (JSON-LD) -> Tier 1B (OpenGraph/Twitter) -> Tier 2 (Primary <video> DOM)."""
    dom = parse_dom(html_or_selector, page_url_str)
    return (
        extract_json_ld_video(dom, page_url_str)
        or extract_opengraph_video(dom, page_url_str)
        or extract_primary_video_dom(dom, page_url_str)
    )


def _xhr_entry_parts(entry: Any) -> tuple[str | None, int | None, bytes | None]:
    if isinstance(entry, dict):
        url = entry.get('url')
        status = entry.get('status')
        body = entry.get('body')
    else:
        url = getattr(entry, 'url', None)
        status = getattr(entry, 'status', None)
        body = getattr(entry, 'body', None)
    if isinstance(body, str):
        body = body.encode('utf-8', errors='strict')
    elif isinstance(body, bytearray):
        body = bytes(body)
    elif not isinstance(body, bytes):
        body = None
    return url, status, body


def _valid_xhr_video_id(value: Any) -> str | None:
    if not isinstance(value, str):
        return None
    stripped = value.strip()
    if not 1 <= len(stripped) <= 128 or any(ord(c) < 32 or 127 <= ord(c) <= 159 for c in stripped):
        return None
    return stripped


def extract_xhr_evidence(
    captured_xhr: Iterable[Any],
    page_url_str: str,
    *,
    max_xhr_bytes: int = MAX_XHR_BYTES,
    expected_video_id: str | None = None,
    dom_evidence: ExtractedEvidence | None = None,
) -> ExtractedEvidence | None:
    """L2 XHR capture extractor parsing JSON responses with strict type/bounds validation."""
    for idx, entry in enumerate(captured_xhr):
        if idx >= MAX_XHR_ITEMS:
            break
        _, status, body = _xhr_entry_parts(entry)
        if status != 200 or body is None or not 1 <= len(body) <= max_xhr_bytes:
            continue
        try:
            root = strict_json(body)
        except InvalidRequest:
            continue
        if not isinstance(root, dict):
            continue
        candidates = [root]
        for key in ('data', 'video', 'result', 'item'):
            nested = root.get(key)
            if isinstance(nested, dict):
                candidates.append(nested)
        for payload in candidates:
            parsed = _parse_xhr_payload(
                payload, page_url_str,
                expected_video_id=expected_video_id, dom_evidence=dom_evidence,
            )
            if parsed is not None:
                return parsed
    return None


def _parse_xhr_payload(
    data: dict[str, Any],
    page_url_str: str,
    *,
    expected_video_id: str | None = None,
    dom_evidence: ExtractedEvidence | None = None,
) -> ExtractedEvidence | None:
    raw_page_url = data.get('pageUrl')
    if raw_page_url is not None:
        if not isinstance(raw_page_url, str) or raw_page_url != page_url_str:
            return None

    vid_val = None
    for key in ('videoId', 'video_id', 'id'):
        if key in data and data[key] is not None:
            vid_val = _valid_xhr_video_id(data[key])
            if vid_val is None:
                return None
            break
    if vid_val is None:
        return None
    if expected_video_id is not None and vid_val != expected_video_id:
        return None

    title: str | None = None
    for key in ('title', 'name'):
        if key in data and data[key] is not None:
            raw_title = data[key]
            if not isinstance(raw_title, str):
                return None
            title = clean_text(raw_title)
            if title is None:
                return None
            break

    thumb: str | None = None
    for key in ('thumbnailUrl', 'thumbnail_url', 'thumbnail', 'poster'):
        if key in data and data[key] is not None:
            raw_thumb = data[key]
            if not isinstance(raw_thumb, str):
                return None
            thumb = safe_thumb_url(raw_thumb, page_url_str)
            break

    duration_ms: int | None = None
    if 'durationMs' in data and data['durationMs'] is not None:
        duration_ms = parse_duration_ms_value(data['durationMs'])
        if duration_ms is None or type(data['durationMs']) is not int:
            return None
    elif 'duration_ms' in data and data['duration_ms'] is not None:
        duration_ms = parse_duration_ms_value(data['duration_ms'])
        if duration_ms is None or type(data['duration_ms']) is not int:
            return None
    elif 'duration' in data and data['duration'] is not None:
        raw_dur = data['duration']
        if type(raw_dur) is bool or not isinstance(raw_dur, (int, float)):
            return None
        duration_ms = parse_duration_seconds_or_iso(raw_dur)
        if duration_ms is None:
            return None

    media_url: str | None = None
    for key in ('mediaUrl', 'streamUrl', 'playbackUrl', 'contentUrl'):
        if key in data and data[key] is not None:
            if not isinstance(data[key], str):
                return None
            media_url = safe_media_url(data[key], page_url_str)
            if media_url is None:
                return None
            break

    if not any(v is not None for v in (media_url, raw_page_url, duration_ms, title)):
        return None

    if dom_evidence is not None:
        if dom_evidence.video_id is not None and vid_val != dom_evidence.video_id:
            return None
        if dom_evidence.title is not None and title is not None and title != dom_evidence.title:
            return None
        if dom_evidence.duration_ms is not None and duration_ms is not None and duration_ms != dom_evidence.duration_ms:
            return None

    return ExtractedEvidence(
        tier='L2_XHR_JSON',
        evidence='DYNAMIC_VIDEO_XHR',
        title=title,
        thumbnail_url=thumb,
        duration_ms=duration_ms,
        media_url=media_url,
        video_id=vid_val,
        confidence=92,
    )
