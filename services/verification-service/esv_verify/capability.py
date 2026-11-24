"""Constructor-only capability models. No default public-source admission."""
from __future__ import annotations

from dataclasses import dataclass
import ipaddress
import re
from urllib.parse import urlsplit

_BLOCKED_PUBLIC_TLDS = frozenset({
    'localhost', 'local', 'localdomain', 'internal', 'lan',
    'home', 'onion', 'invalid', 'test', 'example', 'alt', 'arpa',
})
_DNS_LABEL_RE = re.compile(r'[a-z0-9](?:[a-z0-9-]*[a-z0-9])?')
_TLD_RE = re.compile(r'[a-z]{2,63}|xn--[a-z0-9-]{2,59}')


def is_public_dns_hostname(host: str) -> bool:
    """Validate syntax of a non-IP, non-reserved public DNS hostname (no DNS I/O)."""
    if not isinstance(host, str) or not host.isascii() or not 4 <= len(host) <= 253 or host.endswith('.'):
        return False
    try:
        ipaddress.ip_address(host)
        return False
    except ValueError:
        pass
    labels = host.lower().split('.')
    if len(labels) < 2:
        return False
    if any(not _DNS_LABEL_RE.fullmatch(label) or len(label) > 63 for label in labels):
        return False
    if not _TLD_RE.fullmatch(labels[-1]):
        return False
    if labels[-1] in _BLOCKED_PUBLIC_TLDS or 'localhost' in labels:
        return False
    return True


@dataclass(frozen=True)
class FixtureRule:
    page_path: str
    api_path: str | None = None
    video_id: str | None = None
    dynamic_dom: bool = False


@dataclass(frozen=True)
class FixtureCapability:
    origin: str
    rules: tuple[FixtureRule, ...]
    browser_executable: str | None = None
    browser_sha256: str | None = None
    logical_origin: str | None = None

    def __post_init__(self):
        if self.logical_origin not in (None, 'https://fixture.example.org'):
            raise ValueError('FIXTURE_LOGICAL_ORIGIN')
        parts = urlsplit(self.origin)
        if (parts.scheme != 'http' or parts.hostname != '127.0.0.1' or parts.port is None
                or not 1 <= parts.port <= 65535 or self.origin != f'http://127.0.0.1:{parts.port}'):
            raise ValueError('FIXTURE_ORIGIN')
        if not 1 <= len(self.rules) <= 64 or len({rule.page_path for rule in self.rules}) != len(self.rules):
            raise ValueError('FIXTURE_RULES')
        for rule in self.rules:
            if type(rule.dynamic_dom) is not bool or rule.dynamic_dom and rule.api_path is not None:
                raise ValueError('FIXTURE_DYNAMIC_MODE')
            for path in (rule.page_path, rule.api_path):
                if path is not None and not re.fullmatch(r'/[A-Za-z0-9_./-]{1,128}', path):
                    raise ValueError('FIXTURE_PATH')
                if path is not None and ('..' in path or '//' in path):
                    raise ValueError('FIXTURE_PATH')
            if (rule.api_path is None) != (rule.video_id is None):
                raise ValueError('FIXTURE_IDENTITY')
            if rule.video_id is not None and not re.fullmatch(r'[A-Za-z0-9_-]{1,64}', rule.video_id):
                raise ValueError('FIXTURE_IDENTITY')
        if self.browser_executable is not None and (not isinstance(self.browser_executable, str)
                or not 1 <= len(self.browser_executable.encode('utf-8')) <= 4096):
            raise ValueError('FIXTURE_BROWSER_PATH')
        if (self.browser_executable is None) != (self.browser_sha256 is None):
            raise ValueError('FIXTURE_BROWSER')
        if self.browser_sha256 is not None and not re.fullmatch('[0-9a-f]{64}', self.browser_sha256):
            raise ValueError('FIXTURE_BROWSER')

    def rule_for(self, url):
        return next((rule for rule in self.rules if url == (self.logical_origin or self.origin) + rule.page_path), None)


@dataclass(frozen=True)
class PublicSourceRule:
    """Explicit opt-in public source admission rule scoped to one public HTTPS host and path prefix."""
    host: str
    path_prefix: str = '/'
    rule_version: int = 1
    allow_dynamic: bool = False
    allow_adaptive: bool = False
    robots_ttl_seconds: int = 600
    min_request_interval_seconds: float = 0.25

    def __post_init__(self):
        if not isinstance(self.host, str) or self.host != self.host.lower() or not is_public_dns_hostname(self.host):
            raise ValueError('PUBLIC_RULE_HOST')
        if (not isinstance(self.path_prefix, str) or not self.path_prefix.startswith('/')
                or not 1 <= len(self.path_prefix) <= 256
                or any(ord(c) <= 32 or ord(c) == 127 for c in self.path_prefix)
                or any(bad in self.path_prefix for bad in ('..', '//', '\\', '?', '#'))):
            raise ValueError('PUBLIC_RULE_PATH')
        if type(self.rule_version) is not int or self.rule_version < 1:
            raise ValueError('PUBLIC_RULE_VERSION')
        if type(self.allow_dynamic) is not bool or type(self.allow_adaptive) is not bool:
            raise ValueError('PUBLIC_RULE_FLAGS')
        if type(self.robots_ttl_seconds) is not int or not 0 <= self.robots_ttl_seconds <= 86_400:
            raise ValueError('PUBLIC_RULE_ROBOTS_TTL')
        if (not isinstance(self.min_request_interval_seconds, (int, float))
                or type(self.min_request_interval_seconds) is bool
                or not 0.0 <= float(self.min_request_interval_seconds) <= 60.0):
            raise ValueError('PUBLIC_RULE_RATE_LIMIT')


@dataclass(frozen=True)
class PublicSourceCapability:
    """Constructor-only opt-in public source capability (zero ambient admission)."""
    rules: tuple[PublicSourceRule, ...]
    max_redirects: int = 2
    max_html_bytes: int = 524_288
    max_xhr_bytes: int = 65_536
    user_agent: str = 'EasySaveVideo-Verification/1'

    def __post_init__(self):
        if not isinstance(self.rules, tuple) or not 1 <= len(self.rules) <= 64:
            raise ValueError('PUBLIC_CAPABILITY_RULES')
        if any(not isinstance(rule, PublicSourceRule) for rule in self.rules):
            raise ValueError('PUBLIC_CAPABILITY_RULES')
        keys = {(rule.host, rule.path_prefix) for rule in self.rules}
        if len(keys) != len(self.rules):
            raise ValueError('PUBLIC_CAPABILITY_DUPLICATE_RULE')
        if type(self.max_redirects) is not int or not 0 <= self.max_redirects <= 2:
            raise ValueError('PUBLIC_CAPABILITY_REDIRECTS')
        if type(self.max_html_bytes) is not int or not 1 <= self.max_html_bytes <= 524_288:
            raise ValueError('PUBLIC_CAPABILITY_HTML_BYTES')
        if type(self.max_xhr_bytes) is not int or not 1 <= self.max_xhr_bytes <= 65_536:
            raise ValueError('PUBLIC_CAPABILITY_XHR_BYTES')
        if (not isinstance(self.user_agent, str) or not 1 <= len(self.user_agent) <= 128
                or any(ord(c) < 32 or ord(c) >= 127 for c in self.user_agent)):
            raise ValueError('PUBLIC_CAPABILITY_USER_AGENT')

    def rule_for(self, url: str) -> PublicSourceRule | None:
        if not isinstance(url, str):
            return None
        try:
            parts = urlsplit(url)
        except ValueError:
            return None
        if (parts.scheme != 'https' or not parts.hostname or parts.port not in (None, 443)
                or parts.username is not None or parts.password is not None or parts.fragment):
            return None
        host = parts.hostname.lower()
        path = parts.path or '/'
        matched: list[PublicSourceRule] = []
        for rule in self.rules:
            if host != rule.host:
                continue
            if rule.path_prefix == '/':
                matched.append(rule)
            else:
                prefix = rule.path_prefix.rstrip('/')
                if path == prefix or path.startswith(prefix + '/'):
                    matched.append(rule)
        if not matched:
            return None
        return max(matched, key=lambda r: len(r.path_prefix))
