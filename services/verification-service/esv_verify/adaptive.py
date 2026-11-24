"""Scoped (host, rule_version) bounded element-signature adaptive relocator.

Confidence scoring in [0.0, 1.0], strict match-uniqueness check, and acceptance
threshold >= 0.75. Ambiguous multi-matches or scores < 0.75 explicitly report
DEGRADED or INSUFFICIENT and never silently promote false positives.
"""
from __future__ import annotations

from collections import OrderedDict
from dataclasses import dataclass
from typing import Any

from .extractors import DomNode, is_hidden_or_ad_node, parse_dom

ACCEPTANCE_THRESHOLD = 0.75
DEGRADED_THRESHOLD = 0.40
AMBIGUITY_MARGIN = 0.05
MAX_SCAN_NODES = 4_096
MAX_REGISTRY_SCOPES = 256
MAX_SIGNATURES_PER_SCOPE = 8

_VOLATILE_ATTRS = frozenset({'src', 'href', 'poster', 'data-src', 'style'})


@dataclass(frozen=True)
class ElementSignature:
    host: str
    rule_version: int
    tag: str
    id_attr: str | None = None
    classes: tuple[str, ...] = ()
    attributes: tuple[tuple[str, str], ...] = ()
    ancestor_tags: tuple[str, ...] = ()
    sibling_tags: tuple[str, ...] = ()
    text_hint: str | None = None

    def __post_init__(self):
        if not isinstance(self.host, str) or not self.host.strip() or len(self.host) > 253:
            raise ValueError('ADAPTIVE_SIGNATURE_HOST')
        if type(self.rule_version) is not int or self.rule_version < 1:
            raise ValueError('ADAPTIVE_SIGNATURE_RULE_VERSION')
        if not isinstance(self.tag, str) or not self.tag.strip() or len(self.tag) > 32:
            raise ValueError('ADAPTIVE_SIGNATURE_TAG')
        object.__setattr__(self, 'host', self.host.lower())
        object.__setattr__(self, 'tag', self.tag.lower())
        if len(self.classes) > 16 or len(self.attributes) > 16 or len(self.ancestor_tags) > 8 or len(self.sibling_tags) > 8:
            raise ValueError('ADAPTIVE_SIGNATURE_BOUNDS')
        if self.text_hint is not None and len(self.text_hint) > 128:
            raise ValueError('ADAPTIVE_SIGNATURE_TEXT')

    def structural_signal_count(self) -> int:
        count = 0
        if self.id_attr:
            count += 1
        if self.classes:
            count += 1
        if self.attributes:
            count += 1
        if self.ancestor_tags:
            count += 1
        return count

    @classmethod
    def from_node(cls, node: DomNode, *, host: str, rule_version: int) -> ElementSignature:
        id_attr = node.attrs.get('id') or None
        raw_classes = [c for c in node.attrs.get('class', '').split() if c]
        classes = tuple(dict.fromkeys(raw_classes))[:16]
        attrs = tuple(sorted(
            (k, v) for k, v in node.attrs.items()
            if k not in {'id', 'class'} and k not in _VOLATILE_ATTRS and len(v) <= 128
        )[:16])
        ancestors = tuple(anc.tag for anc in reversed(node.ancestors()))[-8:]
        siblings: list[str] = []
        if node.parent is not None:
            siblings = [child.tag for child in node.parent.children if child is not node][:8]
        text = ' '.join(node.own_text().split())[:128] or None
        return cls(
            host=host.lower(),
            rule_version=rule_version,
            tag=node.tag,
            id_attr=id_attr,
            classes=classes,
            attributes=attrs,
            ancestor_tags=ancestors,
            sibling_tags=tuple(siblings),
            text_hint=text,
        )


@dataclass(frozen=True)
class AdaptiveRelocationResult:
    status: str  # 'MATCHED', 'DEGRADED', or 'INSUFFICIENT'
    host: str
    rule_version: int
    score: float
    matched_count: int
    reason: str
    node: DomNode | None = None
    signature_used: ElementSignature | None = None

    @property
    def matched(self) -> bool:
        return self.status == 'MATCHED' and self.node is not None


class ScopedAdaptiveRegistry:
    """Bounded in-memory signature registry strictly keyed by (host, rule_version)."""

    def __init__(self, max_scopes: int = MAX_REGISTRY_SCOPES):
        self._max_scopes = max_scopes
        self._entries: OrderedDict[tuple[str, int], list[ElementSignature]] = OrderedDict()

    def register(self, signature: ElementSignature):
        key = (signature.host.lower(), signature.rule_version)
        bucket = self._entries.get(key)
        if bucket is None:
            bucket = []
            self._entries[key] = bucket
        self._entries.move_to_end(key)
        if signature not in bucket:
            if len(bucket) >= MAX_SIGNATURES_PER_SCOPE:
                bucket.pop(0)
            bucket.append(signature)
        while len(self._entries) > self._max_scopes:
            self._entries.popitem(last=False)

    def lookup(self, host: str, rule_version: int) -> tuple[ElementSignature, ...]:
        key = (host.lower(), rule_version)
        bucket = self._entries.get(key)
        if bucket is None:
            return ()
        self._entries.move_to_end(key)
        return tuple(bucket)

    def clear(self):
        self._entries.clear()


def _ancestor_similarity(expected: tuple[str, ...], actual: tuple[str, ...]) -> float:
    if not expected:
        return 0.0
    if not actual:
        return 0.0
    # Longest common subsequence length over bounded <= 8 ancestor tags.
    m, n = len(expected), len(actual)
    dp = [0] * (n + 1)
    for i in range(1, m + 1):
        prev = 0
        for j in range(1, n + 1):
            cur = dp[j]
            if expected[i - 1] == actual[j - 1]:
                dp[j] = prev + 1
            else:
                dp[j] = dp[j] if dp[j] >= dp[j - 1] else dp[j - 1]
            prev = cur
    return dp[n] / max(m, n)


def _jaccard(a: tuple[str, ...] | set[str], b: tuple[str, ...] | set[str]) -> float:
    set_a, set_b = set(a), set(b)
    if not set_a and not set_b:
        return 0.0
    return len(set_a & set_b) / len(set_a | set_b)


def score_element(node: DomNode, signature: ElementSignature) -> float:
    """Compute bounded confidence score in [0.0, 1.0] for one candidate DOM node."""
    if node.tag != signature.tag or is_hidden_or_ad_node(node):
        return 0.0
    weight_sum = 0.0
    weighted_score = 0.0

    if signature.id_attr is not None:
        weight_sum += 0.25
        if node.attrs.get('id') == signature.id_attr:
            weighted_score += 0.25

    if signature.classes:
        weight_sum += 0.25
        node_classes = tuple(c for c in node.attrs.get('class', '').split() if c)
        weighted_score += 0.25 * _jaccard(signature.classes, node_classes)

    if signature.attributes:
        weight_sum += 0.25
        attr_hits = 0.0
        for k, v in signature.attributes:
            if k in node.attrs:
                attr_hits += 1.0 if node.attrs[k] == v else 0.25
        weighted_score += 0.25 * (attr_hits / len(signature.attributes))

    if signature.ancestor_tags:
        weight_sum += 0.15
        actual_ancestors = tuple(anc.tag for anc in reversed(node.ancestors()))[-8:]
        weighted_score += 0.15 * _ancestor_similarity(signature.ancestor_tags, actual_ancestors)

    if signature.sibling_tags:
        weight_sum += 0.05
        actual_siblings = (tuple(child.tag for child in node.parent.children if child is not node)[:8]
                           if node.parent is not None else ())
        weighted_score += 0.05 * _jaccard(signature.sibling_tags, actual_siblings)

    if signature.text_hint:
        weight_sum += 0.05
        actual_tokens = set(' '.join(node.own_text().lower().split()).split())
        expected_tokens = set(signature.text_hint.lower().split())
        weighted_score += 0.05 * _jaccard(expected_tokens, actual_tokens)

    if weight_sum <= 0.0:
        return 0.0
    return round(min(1.0, max(0.0, weighted_score / weight_sum)), 4)


def relocate_element(
    html_or_dom: Any,
    signature: ElementSignature,
    *,
    host: str,
    rule_version: int,
    page_url_str: str = '',
) -> AdaptiveRelocationResult:
    """Relocate a single DOM element under strict (host, rule_version) scope and uniqueness fences."""
    norm_host = host.lower()
    if norm_host != signature.host or rule_version != signature.rule_version:
        return AdaptiveRelocationResult(
            status='INSUFFICIENT',
            host=norm_host,
            rule_version=rule_version,
            score=0.0,
            matched_count=0,
            reason='SCOPE_MISMATCH',
        )
    if signature.structural_signal_count() < 2:
        return AdaptiveRelocationResult(
            status='INSUFFICIENT',
            host=norm_host,
            rule_version=rule_version,
            score=0.0,
            matched_count=0,
            reason='INSUFFICIENT_SIGNATURE',
        )
    dom = parse_dom(html_or_dom, page_url_str)
    scored: list[tuple[float, int, DomNode]] = []
    for idx, node in enumerate(dom.iter_nodes(MAX_SCAN_NODES)):
        if node.tag != signature.tag:
            continue
        score = score_element(node, signature)
        if score > 0.0:
            scored.append((score, -idx, node))
    if not scored:
        return AdaptiveRelocationResult(
            status='INSUFFICIENT',
            host=norm_host,
            rule_version=rule_version,
            score=0.0,
            matched_count=0,
            reason='NO_CANDIDATES',
        )
    scored.sort(key=lambda item: (item[0], item[1]), reverse=True)
    best_score, _, best_node = scored[0]
    above = [item for item in scored if item[0] >= ACCEPTANCE_THRESHOLD]

    if len(above) > 1:
        return AdaptiveRelocationResult(
            status='DEGRADED',
            host=norm_host,
            rule_version=rule_version,
            score=best_score,
            matched_count=len(above),
            reason='AMBIGUOUS_MATCH',
        )
    if len(above) == 1:
        second_score = scored[1][0] if len(scored) > 1 else 0.0
        if best_score - second_score < AMBIGUITY_MARGIN:
            return AdaptiveRelocationResult(
                status='DEGRADED',
                host=norm_host,
                rule_version=rule_version,
                score=best_score,
                matched_count=1,
                reason='AMBIGUOUS_MATCH',
            )
        return AdaptiveRelocationResult(
            status='MATCHED',
            host=norm_host,
            rule_version=rule_version,
            score=best_score,
            matched_count=1,
            reason='UNIQUE_MATCH',
            node=best_node,
            signature_used=signature,
        )
    if best_score >= DEGRADED_THRESHOLD:
        return AdaptiveRelocationResult(
            status='DEGRADED',
            host=norm_host,
            rule_version=rule_version,
            score=best_score,
            matched_count=0,
            reason='BELOW_THRESHOLD',
        )
    return AdaptiveRelocationResult(
        status='INSUFFICIENT',
        host=norm_host,
        rule_version=rule_version,
        score=best_score,
        matched_count=0,
        reason='BELOW_THRESHOLD',
    )


def relocate_from_registry(
    html_or_dom: Any,
    registry: ScopedAdaptiveRegistry,
    *,
    host: str,
    rule_version: int,
    page_url_str: str = '',
) -> AdaptiveRelocationResult:
    """Evaluate all signatures in exact (host, rule_version) scope; never promote ambiguous or weak results."""
    signatures = registry.lookup(host, rule_version)
    if not signatures:
        return AdaptiveRelocationResult(
            status='INSUFFICIENT',
            host=host.lower(),
            rule_version=rule_version,
            score=0.0,
            matched_count=0,
            reason='SCOPE_MISMATCH',
        )
    dom = parse_dom(html_or_dom, page_url_str)
    results = [
        relocate_element(dom, sig, host=host, rule_version=rule_version, page_url_str=page_url_str)
        for sig in signatures
    ]
    matched = [res for res in results if res.status == 'MATCHED']
    if len(matched) == 1:
        return matched[0]
    if len(matched) > 1:
        return AdaptiveRelocationResult(
            status='DEGRADED',
            host=host.lower(),
            rule_version=rule_version,
            score=max(r.score for r in matched),
            matched_count=len(matched),
            reason='AMBIGUOUS_MATCH',
        )
    degraded = [res for res in results if res.status == 'DEGRADED']
    if degraded:
        return max(degraded, key=lambda r: r.score)
    return max(results, key=lambda r: r.score)
