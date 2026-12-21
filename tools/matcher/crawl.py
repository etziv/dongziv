"""Crawls the three sites into records: {site, key, title, alt, synopsis, released, type, latest_ep, first_ep}."""
import json
import logging
from pathlib import Path

import parse
from net import fetch, fetch_all

log = logging.getLogger('matcher')

DOMAINS_URL = 'https://raw.githubusercontent.com/etziv/zivstream/main/domains.json'
ANICHIN_FALLBACK = 'https://anichin.moe'
DONGHUAWORLD = 'https://donghuaworld.com'
DONGHUAFAST = 'https://donghuafast.site'
REPO_ROOT = Path(__file__).resolve().parents[2]


def anichin_base() -> str:
    """Anichin's current domain: domains.json in the checkout, else on GitHub, else the fallback."""
    sources = [lambda: (REPO_ROOT / 'domains.json').read_text(encoding='utf-8'),
               lambda: fetch(DOMAINS_URL, accept='application/json')]
    for read in sources:
        try:
            url = json.loads(read()).get('anichin')
        except (OSError, ValueError) as e:
            log.warning('domains.json unreadable: %s', e)
            continue
        if isinstance(url, str) and url.startswith('http'):
            return url.rstrip('/')
    return ANICHIN_FALLBACK


def crawl_theme_site(site: str, base: str) -> tuple[list[dict], list[str]]:
    """Anichin / DonghuaWorld: /anime/list-mode/, then every series page."""
    listing = parse.series_list(fetch(f'{base}/anime/list-mode/', referer=base + '/', must_contain='soralist'),
                                base + '/')
    if not listing:
        raise RuntimeError(f'{site}: empty title list')

    def one(url: str) -> dict:
        page = fetch(url, referer=base + '/', must_contain='entry-title')
        return parse.series_page(page, site, url)

    return fetch_all([url for url, _ in listing], one)


def crawl_donghuafast() -> tuple[list[dict], list[str]]:
    accept = 'application/json'
    root = fetch(f'{DONGHUAFAST}/__data.json?x-sveltekit-invalidated=01', referer=DONGHUAFAST + '/', accept=accept)
    animes = [a for a in parse.devalue(root, 'animes') or [] if isinstance(a, dict) and a.get('id')]
    if not animes:
        raise RuntimeError('donghuafast: empty title list')

    def one(anime: dict) -> dict:
        body = fetch(f'{DONGHUAFAST}/donghua/{anime["id"]}/__data.json?x-sveltekit-invalidated=01',
                     referer=DONGHUAFAST + '/', accept=accept)
        return parse.donghuafast_record(anime, (parse.devalue(body, 'anime') or {}).get('episodes'))

    return fetch_all(animes, one)


def crawl(site: str) -> list[dict]:
    """All records of one site; an unreachable site gives [] (logged), a few failed pages are skipped."""
    try:
        match site:
            case 'anichin':
                records, failures = crawl_theme_site(site, anichin_base())
            case 'donghuaworld':
                records, failures = crawl_theme_site(site, DONGHUAWORLD)
            case 'donghuafast':
                records, failures = crawl_donghuafast()
            case _:
                raise ValueError(site)
    except Exception as e:  # one site down must not stop the others
        log.error('%s: site failed: %s', site, e)
        return []
    for msg in failures[:10]:
        log.warning('%s: %s', site, msg)
    log.info('%s: %d titles, %d pages failed', site, len(records), len(failures))
    return records
