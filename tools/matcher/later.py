import collections

from features import candidates, pair_features, unique_names
from rules import far_off_production

PARTS = ('donghuafast', 'donghuaworld')
SAME_RUN_YEARS = 1
FINAL_RANK = 100
SAME_TITLE = 1.0


def season_rank(item: dict) -> int:
    if item['seasons']:
        return max(item['seasons'])
    if item['final']:
        return FINAL_RANK
    return 2 if item['nianfan'] else 1


def same_franchise(x: dict, y: dict, f: dict) -> bool:
    if not f['kind'] or f['motion'] or far_off_production(f) or any(f['seqflag']):
        return False
    if x['cjk'] and y['cjk'] and f['cjk'] is None:
        return False
    return f['cjk'] in ('eq', 'base') or f['ts'] >= SAME_TITLE


def covered(x: dict, y: dict) -> bool:
    first, low, high = x.get('first_ep'), y.get('first_ep'), y.get('latest_ep')
    if not (first and low and high and low <= first <= high):
        return False
    if first == 1 and season_rank(x) > season_rank(y):
        return False
    return not (x.get('year') and y.get('year') and x['year'] - y['year'] > SAME_RUN_YEARS)


def comes_after(x: dict, y: dict) -> bool:
    if x.get('year') and y.get('year') and x['year'] < y['year']:
        return False
    first, latest = x.get('first_ep'), y.get('latest_ep')
    if first and latest and first > latest:
        return True
    rx, ry = season_rank(x), season_rank(y)
    if rx != ry:
        return rx > ry
    return bool(x.get('year') and y.get('year') and x['year'] > y['year'])


def order_key(item: dict) -> tuple:
    return item.get('year') or 0, season_rank(item), item.get('latest_ep') or 0


def predecessor(x: dict, anichin: list[dict], uniq: dict) -> dict | None:
    found = []
    for y in anichin:
        f = pair_features(x, y, uniq[x['site']], uniq['anichin'])
        if not same_franchise(x, y, f):
            continue
        if covered(x, y):
            return None
        if comes_after(x, y):
            found.append(y)
    return max(found, key=order_key, default=None)


def later_parts(items: dict[str, list[dict]], groups: list[dict[str, dict]]) -> list[dict]:
    group_of = {(site, it['key']): g for g in groups for site, it in g.items()}
    uniq = {site: unique_names(xs) for site, xs in items.items()}
    parts: dict[tuple, dict] = {}
    for site in PARTS:
        open_titles = [x for x in items.get(site, []) if x.get('latest_ep')
                       and 'anichin' not in group_of.get((site, x['key']), {})]
        near = collections.defaultdict(list)
        for x, y in candidates(open_titles, items.get('anichin', [])):
            near[x['key']].append(y)
        for x in open_titles:
            group = group_of.get((site, x['key']), {site: x})
            y = predecessor(x, near[x['key']], uniq)
            if y is None:
                continue
            members = tuple(sorted((s, it['key']) for s, it in group.items()))
            parts.setdefault(members, {'anichin': y, 'members': group, 'votes': set()})['votes'].add(y['key'])
    out = []
    for part in parts.values():
        if len(part['votes']) != 1:
            continue
        y, members = part['anichin'], part['members']
        lead = min(members.values(), key=lambda m: PARTS.index(m['site']))
        out.append({'anichin': y['key'], **{s: members[s]['key'] for s in PARTS if s in members},
                    '_order': (y['key'], order_key(lead), lead['key'])})
    out.sort(key=lambda p: p['_order'])
    return [{k: v for k, v in p.items() if k != '_order'} for p in out]
