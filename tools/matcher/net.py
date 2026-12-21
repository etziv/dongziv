"""Polite HTTP: desktop Chrome UA, 25 s timeout, 2 retries with backoff, at most 6 requests in flight per site."""
import concurrent.futures
import http.client
import time
import urllib.error
import urllib.request
from collections.abc import Callable, Iterable

UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36'
TIMEOUT = 25
RETRIES = 2
CONCURRENCY = 6


class FetchError(Exception):
    pass


class Blocked(FetchError):
    """A network web filter (FortiGuard and the like) answered instead of the site."""


def fetch(url: str, referer: str | None = None, accept: str = 'text/html,application/xhtml+xml,*/*;q=0.8',
          must_contain: str | None = None) -> str:
    """GET url as text. Retries network errors, 429/5xx and pages missing `must_contain`; raises FetchError."""
    headers = {'User-Agent': UA, 'Accept': accept, 'Accept-Language': 'en-US,en;q=0.9,id;q=0.8'}
    if referer:
        headers['Referer'] = referer
    last = ''
    for attempt in range(RETRIES + 1):
        if attempt:
            time.sleep(2 * attempt)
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
    """Runs fn over jobs with CONCURRENCY workers; returns (results in job order, failure messages)."""
    results: list[T] = []
    failures: list[str] = []
    with concurrent.futures.ThreadPoolExecutor(CONCURRENCY) as ex:
        for fut in [ex.submit(fn, j) for j in jobs]:
            try:
                results.append(fut.result())
            except FetchError as e:
                failures.append(str(e))
            except Exception as e:  # a parser bug on one page must not sink the whole site
                failures.append(f'{type(e).__name__}: {e}')
    return results, failures
