import datetime
import html
import json
import re
from urllib.parse import urljoin, urlparse

import lxml.html

from normalize import clean_synopsis, episode_number, latest_episode, overall_episode_number


def _cls(name: str) -> str:
    return f"contains(concat(' ', normalize-space(@class), ' '), ' {name} ')"


def _text(el) -> str:
    return ' '.join(el.text_content().split())


def _first(tree, xpath: str):
    found = tree.xpath(xpath)
    return found[0] if found else None


def page_path(url: str) -> str:
    return '/' + urlparse(url).path.strip('/') + '/'


def series_list(page: str, base: str) -> list[tuple[str, str]]:
    tree = lxml.html.fromstring(page)
    seen = {}
    for a in tree.xpath(f'//div[{_cls("soralist")}]//a[{_cls("series")}][@href]'):
        seen.setdefault(urljoin(base, a.get('href')), _text(a))
    return list(seen.items())


def series_page(page: str, site: str, url: str) -> dict:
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
    nums, overall, bracketed, dated = [], [], False, []
    for li in tree.xpath(f'//div[{_cls("eplister")}]//li'):
        num = li.xpath(f'.//div[{_cls("epl-num")}]')
        label = _text(num[0]) if num else None
        n = episode_number(label)
        if n is not None:
            nums.append(n)
            day = _list_date(li.xpath(f'.//div[{_cls("epl-date")}]'))
            if day:
                dated.append([n, day])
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
        'latest_ep': latest_episode(nums),
        'first_ep': min(nums) if nums else None,
        'overall_latest_ep': max(overall) if bracketed and overall else None,
        'overall_first_ep': min(overall) if bracketed and overall else None,
        'meta': {k: v for k, v in spe.items() if k in META},
        'ep_dates': dated,
    }


META = {'Status', 'Network', 'Studio', 'Season', 'Negara', 'Country', 'Tipe', 'Type', 'Episode', 'Episodes',
        'Released', 'Tanggal rilis', 'Duration', 'Durasi'}


def _list_date(found) -> str | None:
    text = _text(found[0]) if found else ''
    try:
        return datetime.datetime.strptime(text, '%B %d, %Y').date().isoformat()
    except ValueError:
        return None


def devalue(body: str, key: str):
    for node in json.loads(body).get('nodes') or []:
        if not node or node.get('type') != 'data':
            continue
        flat = node['data']
        root = flat[0]
        if isinstance(root, dict) and key in root:
            return _hydrate(flat, root[key], {})
    raise ValueError(f'no "{key}" in the SvelteKit data')


def _hydrate(flat: list, i: int, done: dict):
    if i < 0:
        return None
    if i in done:
        return done[i]
    v = flat[i]
    if isinstance(v, list):
        if v and isinstance(v[0], str):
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
    numbered = [e for e in episodes or [] if isinstance(e.get('episode_number'), (int, float))]
    nums = [e['episode_number'] for e in numbered]
    return {
        'site': 'donghuafast',
        'key': anime['id'],
        'title': title,
        'alt': None,
        'synopsis': synopsis,
        'released': None,
        'added': (anime.get('created_at') or '')[:10] or None,
        'type': anime.get('type'),
        'latest_ep': anime.get('latest_episode'),
        'first_ep': min(nums) if nums else None,
        'meta': {k: anime[k] for k in ('status', 'type', 'created_at') if anime.get(k)},
        'ep_dates': [[int(e['episode_number']), e['created_at'][:10]] for e in numbered
                     if isinstance(e.get('created_at'), str)],
    }
