import concurrent.futures
import hashlib
import http.client
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
from collections.abc import Callable, Iterable
from pathlib import Path

UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
TIMEOUT = 25
RETRIES = 2
CONCURRENCY = 6
MIN_INTERVAL = 1.0


class FetchError(Exception):
    pass


class Blocked(FetchError):
    pass


class _Throttle:
    def __init__(self, interval: float):
        self.interval = interval
        self.lock = threading.Lock()
        self.next_at: dict[str, float] = {}

    def wait(self, url: str) -> None:
        host = urllib.parse.urlsplit(url).netloc
        with self.lock:
            now = time.monotonic()
            at = max(now, self.next_at.get(host, now))
            self.next_at[host] = at + self.interval
        time.sleep(max(0.0, at - now))


_throttle = _Throttle(MIN_INTERVAL)
_cache_dir: Path | None = None


def use_cache(directory: Path | None) -> None:
    global _cache_dir
    _cache_dir = directory


def _cache_file(url: str) -> Path | None:
    if _cache_dir is None:
        return None
    parts = urllib.parse.urlsplit(url)
    return _cache_dir / parts.netloc / (hashlib.sha1(url.encode()).hexdigest() + '.txt')


def fetch(url: str, referer: str | None = None, accept: str = 'text/html,application/xhtml+xml,*/*;q=0.8',
          must_contain: str | None = None) -> str:
    cached = _cache_file(url)
    if cached and cached.is_file():
        body = cached.read_text(encoding='utf-8').split('\n', 1)[1]
        if not must_contain or must_contain in body:
            return body
    body = _fetch_network(url, referer, accept, must_contain)
    if cached:
        cached.parent.mkdir(parents=True, exist_ok=True)
        cached.write_text(url + '\n' + body, encoding='utf-8', newline='')
    return body


def _fetch_network(url: str, referer: str | None, accept: str, must_contain: str | None) -> str:
    headers = {'User-Agent': UA, 'Accept': accept, 'Accept-Language': 'en-US,en;q=0.9,id;q=0.8'}
    if referer:
        headers['Referer'] = referer
    last = ''
    for attempt in range(RETRIES + 1):
        if attempt:
            time.sleep(2 * attempt)
        _throttle.wait(url)
        try:
            with urllib.request.urlopen(urllib.request.Request(url, headers=headers), timeout=TIMEOUT) as r:
                body = r.read().decode('utf-8', 'replace')
        except urllib.error.HTTPError as e:
            body = e.read().decode('utf-8', 'replace')
            if 'Web Filter Violation' in body or 'FortiGuard' in body:
                raise Blocked(f'{url}: blocked by a web filter (HTTP {e.code})') from None
            last = f'HTTP {e.code}'
            if e.code != 429 and e.code < 500:
                break
            continue
        except (OSError, http.client.HTTPException) as e:
            last = str(getattr(e, 'reason', e))
            continue
        if 'Web Filter Violation' in body or 'FortiGuard' in body:
            raise Blocked(f'{url}: blocked by a web filter')
        if must_contain and must_contain not in body:
            last = f'no "{must_contain}" in the page'
            continue
        return body
    raise FetchError(f'{url}: {last}')


def fetch_all[J, T](jobs: Iterable[J], fn: Callable[[J], T]) -> tuple[list[T], list[str]]:
    results: list[T] = []
    failures: list[str] = []
    with concurrent.futures.ThreadPoolExecutor(CONCURRENCY) as ex:
        for fut in [ex.submit(fn, j) for j in jobs]:
            try:
                results.append(fut.result())
            except FetchError as e:
                failures.append(str(e))
            except Exception as e:
                failures.append(f'{type(e).__name__}: {e}')
    return results, failures
