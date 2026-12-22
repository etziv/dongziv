import collections
import difflib
from collections.abc import Iterator

from normalize import days_apart

SYN_NEAR = 0.25
DAYS_CLOSE = 2
PAIRS = (('donghuafast', 'anichin'), ('donghuaworld', 'anichin'), ('donghuafast', 'donghuaworld'))


def title_similarity(va: list[list[str]], vb: list[list[str]]) -> float:
    best = 0.0
    for x in va:
        for y in vb:
            if x == y or ''.join(x) == ''.join(y):
                return 1.0
            sx, sy = set(x), set(y)
            j = len(sx & sy) / len(sx | sy)
            best = max(best, j)
            if j >= 0.3:
                r = difflib.SequenceMatcher(None, ' '.join(x), ' '.join(y)).ratio()
                if r >= 0.85:
                    best = max(best, r)
    return best


def season_relation(a: dict, b: dict) -> str:
    sa, sb = a['seasons'], b['seasons']
    if a['final'] and b['final']:
        return 'eq'
    if sa and sb:
        return 'eq' if sa & sb else 'conflict'
    if a['nianfan'] or b['nianfan']:
        return 'conflict' if (sb if a['nianfan'] else sa) == {1} else 'nianfan'
    if sa or sb:
        return 'one1' if (sa or sb) == {1} else 'one'
    return 'none'


def cjk_relation(a: dict, b: dict) -> str | None:
    if a['cjk'] & b['cjk']:
        return 'eq'
    if a['cjk_base'] & b['cjk_base']:
        return 'base'
    for p in a['cjk_base']:
        for q in b['cjk_base']:
            if min(len(p), len(q)) >= 2 and (p in q or q in p):
                return 'contain'
    return None


def synopsis_similarity(a: dict, b: dict) -> float:
    x, y = a['bigrams'], b['bigrams']
    return len(x & y) / len(x | y) if x and y else 0.0


def final_on_one_side(a: dict, b: dict) -> bool:
    return (a['final'] and not a['seasons'] and bool(b['seasons'])) or (
        b['final'] and not b['seasons'] and bool(a['seasons']))


def unique_names(items: list[dict]) -> collections.Counter:
    return collections.Counter(n for x in items for n in x['names'])


def readings(rec: dict) -> list[tuple]:
    out = [(rec.get('latest_ep'), rec.get('first_ep'))]
    if rec.get('overall_latest_ep') is not None:
        out.append((rec['overall_latest_ep'], rec.get('overall_first_ep')))
    return out


def episode_span(a: dict, b: dict) -> tuple[tuple, tuple]:
    def gap(p):
        la, lb = p[0][0], p[1][0]
        return abs(la - lb) if la is not None and lb is not None else float('inf')
    return min(((ra, rb) for ra in readings(a) for rb in readings(b)), key=gap)


def pair_features(a: dict, b: dict, uniq_a: collections.Counter, uniq_b: collections.Counter) -> dict:
    shared = a['names'] & b['names']
    (la, fa), (lb, fb) = episode_span(a, b)
    ya, yb = a.get('year'), b.get('year')
    return {
        'cjk': cjk_relation(a, b),
        'ts': 1.0 if a['squashed'] & b['squashed'] else title_similarity(a['variants'], b['variants']),
        'acr': bool(a['acronyms'] & b['initials'] or b['acronyms'] & a['initials']),
        'nm': len(shared),
        'nmu': sum(1 for n in shared if uniq_a[n] == 1 and uniq_b[n] == 1),
        'kind': a['kind'] == b['kind'],
        'film': a['kind'] == 'film' and b['kind'] == 'film',
        'seas': season_relation(a, b),
        'ydiff': abs(ya - yb) if ya and yb else None,
        'ydelta': ya - yb if ya and yb else None,
        'date': bool(a['date'] and a['date'] == b['date']),
        'lat': (la, lb),
        'lat_eq': bool(la and la == lb),
        'lat_close': bool(la and lb and abs(la - lb) <= 2),
        'motion': a['motion'] != b['motion'],
        'head': bool((a['heads'] & (b['full'] | b['heads'])) or (b['heads'] & a['full'])),
        'tail': bool((a['tails'] & b['full']) or (b['tails'] & a['full']) or (a['tails'] & b['tails'])),
        'seqflag': (a['sequel_only'] and bool(a['seasons']), b['sequel_only'] and bool(b['seasons'])),
        'first': (fa, fb),
        'seasons': (sorted(a['seasons']), sorted(b['seasons'])),
        'syn': synopsis_similarity(a, b),
        'days': days_apart(a['day'], b['day']),
        'final1': final_on_one_side(a, b),
    }


def candidates(A: list[dict], B: list[dict]) -> Iterator[tuple[dict, dict]]:
    index = collections.defaultdict(set)
    for j, b in enumerate(B):
        for v in b['variants']:
            for w in v:
                if len(w) >= 3:
                    index['w:' + w].add(j)
        for c in b['cjk_base']:
            index['c:' + c[:2]].add(j)
        for q in b['squashed']:
            index['q:' + q].add(j)
        for n in b['names']:
            index['n:' + n].add(j)
        if b['date']:
            index['d:' + b['date']].add(j)
    with_acronym = {j for j, b in enumerate(B) if b['acronyms']}
    everyone = set(range(len(B)))
    for a in A:
        keys = ['w:' + w for v in a['variants'] for w in v if len(w) >= 3]
        keys += ['c:' + c[:2] for c in a['cjk_base']]
        keys += ['q:' + q for q in a['squashed']]
        keys += ['n:' + n for n in a['names']]
        if a['date']:
            keys.append('d:' + a['date'])
        cand = set().union(*(index.get(k, ()) for k in keys)) | with_acronym
        if a['acronyms']:
            cand = everyone
        for j in sorted(cand):
            yield a, B[j]


def has_evidence(f: dict) -> bool:
    near_day = f['days'] is not None and f['days'] <= DAYS_CLOSE
    return bool(f['cjk'] or f['ts'] >= 0.34 or f['acr'] or f['nm'] or (f['date'] and f['lat_close'])
                or f['syn'] >= SYN_NEAR or (near_day and f['lat_close']))


def all_pairs(items: dict[str, list[dict]]) -> Iterator[tuple[dict, dict, dict]]:
    uniq = {site: unique_names(xs) for site, xs in items.items()}
    for sa, sb in PAIRS:
        for a, b in candidates(items.get(sa, []), items.get(sb, [])):
            f = pair_features(a, b, uniq[sa], uniq[sb])
            if has_evidence(f):
                yield a, b, f
