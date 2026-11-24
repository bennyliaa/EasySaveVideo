"""Opt-in public HTTPS SSRF guard, bounded redirects, /robots.txt TTL cache, rate limit, and gzip/identity reader."""
from __future__ import annotations

from collections import OrderedDict
from dataclasses import dataclass
import http.client
import ipaddress
import re
import socket
import ssl
import threading
import time
from typing import Callable, Iterable
from urllib.parse import unquote, urljoin, urlsplit
from urllib.robotparser import RobotFileParser
import zlib

from .capability import is_public_dns_hostname
from .protocol import InvalidRequest, page_url

MAX_HEADER_BYTES = 16_384
MAX_HEADER_COUNT = 100
MAX_REDIRECTS = 2
MAX_ROBOTS_BYTES = 65_536
MAX_ROBOTS_CACHE_ORIGINS = 64
MAX_RATE_LIMIT_ORIGINS = 128
DEFAULT_ROBOTS_TTL_SECONDS = 600.0
READ_CHUNK_BYTES = 8_192

_UNSAFE_PCT_RE = re.compile(r'(?i)%(?:0[0-9a-f]|1[0-9a-f]|7f|5c)')
_BAD_PCT_RE = re.compile(r'%(?![0-9a-fA-F]{2})')
_REDIRECT_STATUSES = frozenset({301, 302, 303, 307, 308})
_REFUSED_STATUSES = frozenset({401, 403, 429})


class PublicPolicyError(Exception):
    pass


class PublicPolicyRejected(PublicPolicyError):
    pass


class PublicPolicyUnavailable(PublicPolicyError):
    pass


class PublicPolicyTimeout(PublicPolicyError):
    pass


@dataclass(frozen=True)
class PublicFetchResult:
    final_url: str
    status: int
    content_type: str
    body: bytes
    redirect_count: int


def is_public_ip(address: ipaddress.IPv4Address | ipaddress.IPv6Address) -> bool:
    """Return True only for globally routable unicast public IPv4/IPv6 addresses."""
    if isinstance(address, ipaddress.IPv6Address):
        if address.ipv4_mapped is not None:
            return is_public_ip(address.ipv4_mapped)
        if (address.is_loopback or address.is_private or address.is_link_local
                or address.is_multicast or address.is_unspecified or address.is_reserved
                or address.is_site_local):
            return False
        raw = address.packed
        # Only global unicast 2000::/3, excluding documentation, Teredo, ORCHID, 6to4, 3ffe::/16.
        if (raw[0] & 0xE0) != 0x20:
            return False
        if raw[0] == 0x20 and raw[1] == 0x01:
            if raw[2] < 0x02 or (raw[2] == 0x0D and raw[3] == 0xB8):
                return False
        if raw[0] == 0x20 and raw[1] == 0x02:
            return False
        if raw[0] == 0x3F and raw[1] == 0xFF and (raw[2] & 0xF0) == 0:
            return False
        return True

    if (address.is_loopback or address.is_private or address.is_link_local
            or address.is_multicast or address.is_unspecified or address.is_reserved):
        return False
    b0, b1, b2, _ = address.packed
    if b0 in (0, 10, 127) or b0 >= 224:
        return False
    if b0 == 100 and 64 <= b1 <= 127:  # CGNAT 100.64.0.0/10
        return False
    if b0 == 169 and b1 == 254:  # Link-local / cloud metadata 169.254.0.0/16
        return False
    if b0 == 172 and 16 <= b1 <= 31:
        return False
    if b0 == 192 and (b1 == 168 or b1 == 0 or b1 == 2 or (b1 == 88 and b2 == 99)):
        return False
    if b0 == 198 and (b1 in (18, 19) or (b1 == 51 and b2 == 100)):
        return False
    if b0 == 203 and b1 == 0 and b2 == 113:
        return False
    return True


def validate_public_https_url(url: str) -> tuple[str, str, int, str]:
    """Validate public HTTPS URL syntax without network/DNS resolution."""
    try:
        page_url(url)
    except InvalidRequest as error:
        raise PublicPolicyRejected('INVALID_PUBLIC_URL') from error
    parts = urlsplit(url)
    if parts.scheme != 'https' or not parts.hostname or parts.port not in (None, 443):
        raise PublicPolicyRejected('HTTPS_REQUIRED')
    host = parts.hostname.lower()
    expected_netloc = host + (':443' if parts.port is not None else '')
    if parts.netloc.lower() != expected_netloc:
        raise PublicPolicyRejected('INVALID_AUTHORITY')
    if not is_public_dns_hostname(host):
        raise PublicPolicyRejected('NON_PUBLIC_HOSTNAME')
    if (_BAD_PCT_RE.search(url) or _UNSAFE_PCT_RE.search(url)
            or any(c in url for c in '<>"{}|^`')
            or '//' in parts.path
            or any(seg in {'.', '..'} or '\\' in seg for seg in unquote(parts.path).split('/'))):
        raise PublicPolicyRejected('UNSAFE_URL_PATH')
    path = parts.path or '/'
    path_and_query = path + (f'?{parts.query}' if parts.query else '')
    return f'https://{host}', host, 443, path_and_query


def resolve_public_addresses(
    hostname: str,
    port: int = 443,
    resolver: Callable[..., list] = socket.getaddrinfo,
) -> list[str]:
    """Resolve DNS and reject the entire answer if any returned address is non-public."""
    try:
        records = resolver(hostname, port, type=socket.SOCK_STREAM)
    except OSError as error:
        raise PublicPolicyUnavailable('DNS_FAILED') from error
    if not records:
        raise PublicPolicyRejected('EMPTY_DNS')
    public_ips: list[str] = []
    seen: set[str] = set()
    for record in records:
        sockaddr = record[4]
        if not sockaddr or not isinstance(sockaddr[0], str):
            raise PublicPolicyRejected('INVALID_DNS_RECORD')
        raw_ip = sockaddr[0]
        if '%' in raw_ip:
            raise PublicPolicyRejected('LINK_LOCAL_ZONE_IP')
        try:
            ip_obj = ipaddress.ip_address(raw_ip)
        except ValueError as error:
            raise PublicPolicyRejected('INVALID_IP_ADDRESS') from error
        if not is_public_ip(ip_obj):
            raise PublicPolicyRejected('NON_PUBLIC_IP')
        canonical = str(ip_obj)
        if canonical not in seen:
            seen.add(canonical)
            public_ips.append(canonical)
    if not public_ips:
        raise PublicPolicyRejected('EMPTY_DNS')
    return public_ips


def _iter_chunks(body_or_stream, chunk_size: int = READ_CHUNK_BYTES) -> Iterable[bytes]:
    if isinstance(body_or_stream, (bytes, bytearray)):
        view = memoryview(body_or_stream)
        for offset in range(0, len(view), chunk_size):
            yield bytes(view[offset:offset + chunk_size])
        return
    if hasattr(body_or_stream, 'read'):
        while True:
            chunk = body_or_stream.read(chunk_size)
            if not chunk:
                break
            yield chunk
        return
    for chunk in body_or_stream:
        if chunk:
            yield chunk


def read_bounded_body(
    body_or_stream,
    content_encoding: str | None,
    max_bytes: int,
    max_compressed_bytes: int | None = None,
) -> bytes:
    """Streamingly read identity or gzip payload with strict decompressed + wire caps."""
    if max_bytes < 1:
        raise ValueError('max_bytes must be positive')
    encoding = (content_encoding or 'identity').strip().lower()
    if encoding not in {'', 'identity', 'gzip'}:
        raise PublicPolicyRejected('UNSUPPORTED_CONTENT_ENCODING')
    wire_cap = max_compressed_bytes if max_compressed_bytes is not None else max_bytes * 2
    out = bytearray()
    if encoding in {'', 'identity'}:
        for chunk in _iter_chunks(body_or_stream):
            if len(out) + len(chunk) > max_bytes:
                raise PublicPolicyRejected('RESPONSE_TOO_LARGE')
            out.extend(chunk)
        return bytes(out)

    decompressor = zlib.decompressobj(wbits=16 + zlib.MAX_WBITS)
    compressed_total = 0
    for chunk in _iter_chunks(body_or_stream):
        compressed_total += len(chunk)
        if compressed_total > wire_cap:
            raise PublicPolicyRejected('COMPRESSED_RESPONSE_TOO_LARGE')
        remaining = max_bytes - len(out)
        try:
            piece = decompressor.decompress(chunk, max_length=remaining + 1)
        except zlib.error as error:
            raise PublicPolicyRejected('CORRUPT_GZIP') from error
        if len(out) + len(piece) > max_bytes or decompressor.unconsumed_tail:
            raise PublicPolicyRejected('RESPONSE_TOO_LARGE')
        out.extend(piece)
    try:
        tail = decompressor.flush(max_bytes - len(out) + 1)
    except zlib.error as error:
        raise PublicPolicyRejected('CORRUPT_GZIP') from error
    if len(out) + len(tail) > max_bytes or not decompressor.eof:
        raise PublicPolicyRejected('RESPONSE_TOO_LARGE' if len(out) + len(tail) > max_bytes else 'TRUNCATED_GZIP')
    out.extend(tail)
    return bytes(out)


def _validate_response_headers(headers_items: Iterable[tuple[str, str]]) -> tuple[dict[str, str], str | None]:
    items = list(headers_items)
    if len(items) > MAX_HEADER_COUNT:
        raise PublicPolicyRejected('TOO_MANY_HEADERS')
    total_bytes = 0
    lowered: dict[str, str] = {}
    location: str | None = None
    content_encodings: list[str] = []
    content_lengths: list[str] = []
    for key, value in items:
        total_bytes += len(key.encode('latin-1', errors='replace')) + len(value.encode('latin-1', errors='replace')) + 4
        if total_bytes > MAX_HEADER_BYTES:
            raise PublicPolicyRejected('HEADERS_TOO_LARGE')
        k = key.lower()
        if k == 'location':
            if location is not None:
                raise PublicPolicyRejected('DUPLICATE_LOCATION')
            location = value.strip()
        elif k == 'content-encoding':
            content_encodings.append(value.strip().lower())
        elif k == 'content-length':
            content_lengths.append(value.strip())
        elif k != 'set-cookie':
            lowered[k] = value.strip()
    if len(content_encodings) > 1 or len(content_lengths) > 1:
        raise PublicPolicyRejected('DUPLICATE_FRAMING_HEADER')
    if content_encodings:
        lowered['content-encoding'] = content_encodings[0]
    if content_lengths:
        if not content_lengths[0].isascii() or not content_lengths[0].isdecimal():
            raise PublicPolicyRejected('INVALID_CONTENT_LENGTH')
        lowered['content-length'] = content_lengths[0]
    return lowered, location


class RobotsPolicyCache:
    """Bounded per-origin /robots.txt TTL cache (HTTP 404 treated as ALLOW per RFC 9309)."""

    def __init__(
        self,
        max_origins: int = MAX_ROBOTS_CACHE_ORIGINS,
        default_ttl_seconds: float = DEFAULT_ROBOTS_TTL_SECONDS,
        clock: Callable[[], float] = time.monotonic,
    ):
        self._max_origins = max_origins
        self._default_ttl = default_ttl_seconds
        self._clock = clock
        self._lock = threading.Lock()
        self._entries: OrderedDict[str, tuple[Callable[[str], bool], float]] = OrderedDict()

    def get_checker(self, origin: str) -> Callable[[str], bool] | None:
        now = self._clock()
        with self._lock:
            entry = self._entries.get(origin)
            if entry is None:
                return None
            checker, expires_at = entry
            if now >= expires_at:
                del self._entries[origin]
                return None
            self._entries.move_to_end(origin)
            return checker

    def put_checker(self, origin: str, checker: Callable[[str], bool], ttl_seconds: float | None = None):
        ttl = self._default_ttl if ttl_seconds is None else float(ttl_seconds)
        if ttl <= 0:
            return
        expires_at = self._clock() + ttl
        with self._lock:
            self._entries[origin] = (checker, expires_at)
            self._entries.move_to_end(origin)
            while len(self._entries) > self._max_origins:
                self._entries.popitem(last=False)

    @staticmethod
    def build_checker(status: int, body: bytes, user_agent: str) -> Callable[[str], bool]:
        if status == 404:
            return lambda _path: True
        if status in _REFUSED_STATUSES:
            raise PublicPolicyRejected(f'ROBOTS_HTTP_{status}')
        if status != 200:
            raise PublicPolicyUnavailable(f'ROBOTS_HTTP_{status}')
        text = body.decode('utf-8', errors='replace')
        parser = RobotFileParser()
        parser.parse(text.splitlines())
        return lambda path_and_query: parser.can_fetch(user_agent, path_and_query)

    def clear(self):
        with self._lock:
            self._entries.clear()


class OriginRateLimiter:
    """Bounded per-origin rate limiter enforcing minimum spacing without cross-origin blocking."""

    def __init__(self, max_origins: int = MAX_RATE_LIMIT_ORIGINS, clock: Callable[[], float] = time.monotonic,
                 sleep_fn: Callable[[float], None] = time.sleep):
        self._max_origins = max_origins
        self._clock = clock
        self._sleep = sleep_fn
        self._lock = threading.Lock()
        self._next_allowed: OrderedDict[str, float] = OrderedDict()

    def acquire(self, origin: str, min_interval_seconds: float, deadline: float | None = None):
        interval = max(0.0, float(min_interval_seconds))
        wait = 0.0
        with self._lock:
            now = self._clock()
            scheduled = self._next_allowed.get(origin, now)
            if scheduled > now:
                wait = scheduled - now
                slot = scheduled + interval
            else:
                slot = now + interval
            if deadline is not None and now + wait >= deadline:
                raise PublicPolicyTimeout('RATE_LIMIT_DEADLINE')
            self._next_allowed[origin] = slot
            self._next_allowed.move_to_end(origin)
            while len(self._next_allowed) > self._max_origins:
                self._next_allowed.popitem(last=False)
        if wait > 0.0:
            self._sleep(wait)
            if deadline is not None and self._clock() >= deadline:
                raise PublicPolicyTimeout('DEADLINE_EXCEEDED')


class _PinnedHttpsConnection(http.client.HTTPSConnection):
    """Connects directly to the already-validated public IP with SNI + hostname verification."""

    def __init__(self, host: str, pinned_ip: str, timeout: float, ssl_context: ssl.SSLContext):
        super().__init__(host=host, port=443, timeout=timeout, context=ssl_context)
        self._pinned_ip = pinned_ip

    def connect(self):
        raw_sock = socket.create_connection((self._pinned_ip, 443), timeout=self.timeout)
        try:
            self.sock = self._context.wrap_socket(raw_sock, server_hostname=self.host)
        except Exception:
            raw_sock.close()
            raise


def default_pinned_https_transport(
    url: str,
    pinned_ip: str,
    headers: dict[str, str],
    timeout: float,
) -> tuple[int, list[tuple[str, str]], bytes]:
    parts = urlsplit(url)
    host = parts.hostname
    assert host is not None
    path_and_query = (parts.path or '/') + (f'?{parts.query}' if parts.query else '')
    ctx = ssl.create_default_context()
    conn = _PinnedHttpsConnection(host, pinned_ip, max(0.05, timeout), ctx)
    try:
        conn.request('GET', path_and_query, headers=headers)
        resp = conn.getresponse()
        resp_headers = resp.getheaders()
        # Read bounded raw wire bytes here; PublicHttpsFetcher performs single-pass gzip/identity decoding.
        body = read_bounded_body(resp, 'identity', max_bytes=1_048_576)
        return resp.status, resp_headers, body
    except PublicPolicyError:
        raise
    except TimeoutError as error:
        raise PublicPolicyTimeout('HTTP_TIMEOUT') from error
    except (OSError, http.client.HTTPException, ssl.SSLError) as error:
        raise PublicPolicyUnavailable('HTTP_TRANSPORT_ERROR') from error
    finally:
        conn.close()


class PublicHttpsFetcher:
    """Executes opt-in public HTTPS GETs with full SSRF, redirect, robots.txt, rate-limit, and gzip guards."""

    def __init__(
        self,
        *,
        dns_resolver: Callable[..., list] = socket.getaddrinfo,
        transport: Callable[[str, str, dict[str, str], float], tuple[int, list[tuple[str, str]] | dict[str, str], bytes]] | None = None,
        robots_cache: RobotsPolicyCache | None = None,
        rate_limiter: OriginRateLimiter | None = None,
        clock: Callable[[], float] = time.monotonic,
        sleep_fn: Callable[[float], None] = time.sleep,
    ):
        self._dns_resolver = dns_resolver
        self._transport = transport or default_pinned_https_transport
        self._clock = clock
        self._robots = robots_cache or RobotsPolicyCache(clock=clock)
        self._limiter = rate_limiter or OriginRateLimiter(clock=clock, sleep_fn=sleep_fn)

    def _remaining(self, deadline: float | None) -> float:
        if deadline is None:
            return 10.0
        rem = deadline - self._clock()
        if rem <= 0:
            raise PublicPolicyTimeout('DEADLINE_EXCEEDED')
        return rem

    def _check_robots(
        self,
        origin: str,
        pinned_ip: str,
        path_and_query: str,
        user_agent: str,
        robots_ttl_seconds: int,
        min_interval_seconds: float,
        deadline: float | None,
    ):
        checker = self._robots.get_checker(origin)
        if checker is None:
            self._limiter.acquire(origin, min_interval_seconds, deadline)
            timeout = self._remaining(deadline)
            robots_url = f'{origin}/robots.txt'
            headers = {'User-Agent': user_agent, 'Accept': 'text/plain', 'Accept-Encoding': 'gzip, identity'}
            status, raw_headers, raw_body = self._transport(robots_url, pinned_ip, headers, timeout)
            header_items = list(raw_headers.items()) if isinstance(raw_headers, dict) else list(raw_headers)
            norm_headers, _ = _validate_response_headers(header_items)
            if status in _REDIRECT_STATUSES:
                raise PublicPolicyRejected('ROBOTS_REDIRECT_FORBIDDEN')
            decoded_body = (read_bounded_body(raw_body, norm_headers.get('content-encoding'), MAX_ROBOTS_BYTES)
                            if status == 200 else b'')
            checker = self._robots.build_checker(status, decoded_body, user_agent)
            self._robots.put_checker(origin, checker, robots_ttl_seconds)
        if not checker(path_and_query):
            raise PublicPolicyRejected('ROBOTS_DISALLOWED')

    def fetch_html(
        self,
        url: str,
        *,
        user_agent: str = 'EasySaveVideo-Verification/1',
        max_redirects: int = MAX_REDIRECTS,
        max_bytes: int = 524_288,
        robots_ttl_seconds: int = 600,
        min_request_interval_seconds: float = 0.25,
        deadline: float | None = None,
    ) -> PublicFetchResult:
        if not 0 <= max_redirects <= MAX_REDIRECTS:
            raise ValueError('max_redirects must be in 0..2')
        current_url = url
        for hop in range(max_redirects + 1):
            self._remaining(deadline)
            origin, host, port, path_and_query = validate_public_https_url(current_url)
            addrs = resolve_public_addresses(host, port, resolver=self._dns_resolver)
            pinned_ip = addrs[0]
            self._check_robots(
                origin, pinned_ip, path_and_query, user_agent,
                robots_ttl_seconds, min_request_interval_seconds, deadline,
            )
            self._limiter.acquire(origin, min_request_interval_seconds, deadline)
            timeout = self._remaining(deadline)
            req_headers = {
                'User-Agent': user_agent,
                'Accept': 'text/html, application/xhtml+xml',
                'Accept-Encoding': 'gzip, identity',
            }
            status, raw_headers, raw_body = self._transport(current_url, pinned_ip, req_headers, timeout)
            header_items = list(raw_headers.items()) if isinstance(raw_headers, dict) else list(raw_headers)
            norm_headers, location = _validate_response_headers(header_items)
            if 'content-length' in norm_headers:
                declared = int(norm_headers['content-length'])
                if norm_headers.get('content-encoding', 'identity') == 'identity' and declared > max_bytes:
                    raise PublicPolicyRejected('DECLARED_RESPONSE_TOO_LARGE')
            if status in _REDIRECT_STATUSES:
                if hop >= max_redirects:
                    raise PublicPolicyRejected('TOO_MANY_REDIRECTS')
                if not location:
                    raise PublicPolicyRejected('MISSING_REDIRECT_LOCATION')
                current_url = urljoin(current_url, location)
                continue
            if status in _REFUSED_STATUSES:
                raise PublicPolicyRejected(f'HTTP_{status}')
            if status != 200:
                raise PublicPolicyUnavailable(f'HTTP_{status}')
            content_type = norm_headers.get('content-type', '').split(';', 1)[0].strip().lower()
            if content_type not in {'text/html', 'application/xhtml+xml'}:
                raise PublicPolicyRejected('UNSUPPORTED_CONTENT_TYPE')
            body = read_bounded_body(raw_body, norm_headers.get('content-encoding'), max_bytes)
            body.decode('utf-8', errors='strict')
            return PublicFetchResult(
                final_url=current_url,
                status=200,
                content_type=content_type,
                body=body,
                redirect_count=hop,
            )
        raise PublicPolicyRejected('TOO_MANY_REDIRECTS')
