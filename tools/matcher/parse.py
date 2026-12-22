"""Pure parsers: animestream-theme pages (Anichin, DonghuaWorld) and SvelteKit __data.json (DonghuaFast)."""
import html
import json
import re
from urllib.parse import urljoin, urlparse

import lxml.html

from normalize import clean_synopsis, episode_number, overall_episode_number


def _cls(name: str) -> str:
    return f"contains(concat(' ', normalize-space(@class), ' '), ' {name} ')"


def _text(el) -> str:
    return ' '.join(el.text_content().split())


def _first(tree, xpath: str):
    found = tree.xpath(xpath)
    return found[0] if found else None


def page_path(url: str) -> str:
    """Series page path, starting and ending with '/'."""
    return '/' + urlparse(url).path.strip('/') + '/'


def series_list(page: str, base: str) -> list[tuple[str, str]]:
    """(absolute url, title) of every title in /anime/list-mode/ (hrefs may be relative)."""
    tree = lxml.html.fromstring(page)
    seen = {}
    for a in tree.xpath(f'//div[{_cls("soralist")}]//a[{_cls("series")}][@href]'):
        seen.setdefault(urljoin(base, a.get('href')), _text(a))
    return list(seen.items())


def series_page(page: str, site: str, url: str) -> dict:
    """A series page to a record: {site, key, title, alt, synopsis, released, type, latest_ep, first_ep}."""
    tree = lxml.html.fromstring(page)
    h1 = _first(tree, f'//h1[{_cls("entry-title")}]')
    alter = _first(tree, f'//span[{_cls("alter")}]')
    desc = _first(tree, '//div[@itemprop="description"]')
    spe = {}
    for span in tree.xpath(f'//div[{_cls("spe")}]//span'):
        b = span.xpath('./b')
        if b:
            label = _text(b[0])
            spe[label.rstrip(':').strip()] = _text(span)[len(label):].strip()
    nums, overall, bracketed = [], [], False
    for li in tree.xpath(f'//div[{_cls("eplister")}]//li'):
        num = li.xpath(f'.//div[{_cls("epl-num")}]')
        label = _text(num[0]) if num else None
        n = episode_number(label)
        if n is not None:
            nums.append(n)
        o = overall_episode_number(label)
        if o is not None:
            overall.append(o)
        bracketed = bracketed or '[' in (label or '')
    title = html.unescape(_text(h1)) if h1 is not None else ''
    return {
        'site': site,
        'key': page_path(url),
        'title': title,
        'alt': _text(alter) if alter is not None else None,
        'synopsis': clean_synopsis(_text(desc) if desc is not None else None, title),
        'released': spe.get('Released') or spe.get('Tanggal rilis'),
        'type': spe.get('Type') or spe.get('Tipe'),
        'latest_ep': max(nums) if nums else None,
        'first_ep': min(nums) if nums else None,
        'overall_latest_ep': max(overall) if bracketed and overall else None,
        'overall_first_ep': min(overall) if bracketed and overall else None,
    }


def devalue(body: str, key: str):
    """The value of `key` in the first data node of a SvelteKit __data.json response (devalue encoding)."""
    for node in json.loads(body).get('nodes') or []:
        if not node or node.get('type') != 'data':
            continue
        flat = node['data']
        root = flat[0]
        if isinstance(root, dict) and key in root:
            return _hydrate(flat, root[key], {})
    raise ValueError(f'no "{key}" in the SvelteKit data')


def _hydrate(flat: list, i: int, done: dict):
    if i < 0:  # -1 undefined, -2 null, -3 NaN ...
        return None
    if i in done:
        return done[i]
    v = flat[i]
    if isinstance(v, list):
        if v and isinstance(v[0], str):  # a typed value such as ["Date", "..."]: keep as is
            done[i] = v
            return v
        out = done[i] = []
        out.extend(_hydrate(flat, x, done) for x in v)
        return out
    if isinstance(v, dict):
        out = done[i] = {}
        for k, x in v.items():
            out[k] = _hydrate(flat, x, done)
        return out
    return v


def donghuafast_record(anime: dict, episodes: list[dict] | None) -> dict:
    title = (anime.get('title') or '').strip()
    synopsis = re.split(r'\n\s*\nNonton ', anime.get('synopsis') or '')[0].strip()
    nums = [e['episode_number'] for e in episodes or [] if isinstance(e.get('episode_number'), (int, float))]
    return {
        'site': 'donghuafast',
        'key': anime['id'],
        'title': title,
        'alt': None,
        'synopsis': synopsis,
        'released': None,
        'type': anime.get('type'),
        'latest_ep': anime.get('latest_episode'),
        'first_ep': min(nums) if nums else None,
    }
