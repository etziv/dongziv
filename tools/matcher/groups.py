"""Matched pairs to title groups (at most one title per site, a title in at most one group) and the matches.json doc."""
from rules import episodes_agree, episodes_close
from features import episode_span

SITES = ('anichin', 'donghuafast', 'donghuaworld')


def strength(f: dict) -> float:
    """How strongly a matched pair agrees; a stronger pair wins when two pairs claim the same title."""
    return (f['ts'] + (f['cjk'] == 'eq') + 0.5 * (f['cjk'] in ('base', 'contain')) + f['date']
            + episodes_agree(f) + episodes_close(f) + 0.5 * f['lat_eq'] + 0.5 * (f['nmu'] >= 1) + 0.5 * f['acr']
            + 0.3 * (f['head'] or f['tail']) + 0.5 * (f['seas'] == 'eq'))


def build_groups(pairs: list[tuple[dict, dict, dict]]) -> list[dict[str, dict]]:
    """pairs: (a, b, features) accepted by rule H. Returns groups as {site: item}, strongest pairs first."""
    ordered = sorted(pairs, key=lambda p: (-strength(p[2]), p[0]['site'], p[0]['key'], p[1]['site'], p[1]['key']))
    group_of: dict[tuple[str, str], dict[str, dict]] = {}
    for a, b, _ in ordered:
        ida, idb = (a['site'], a['key']), (b['site'], b['key'])
        ga = group_of.get(ida, {a['site']: a})
        gb = group_of.get(idb, {b['site']: b})
        if ga is gb or ga.keys() & gb.keys():
            continue
        ga.update(gb)
        for it in ga.values():
            group_of[(it['site'], it['key'])] = ga
    unique = {id(g): g for g in group_of.values()}
    return [g for g in unique.values() if len(g) >= 2]


def dw_numbering(group: dict[str, dict]) -> str:
    """'same' when DonghuaWorld's latest episode is within max(3, 25%) of the main source's latest."""
    main = group.get('anichin') or group.get('donghuafast')
    (lm, _), (lw, _) = episode_span(main, group['donghuaworld'])
    if lm is None or lw is None:
        return 'differs'
    return 'same' if abs(lw - lm) <= max(3, 0.25 * lm) else 'differs'


def to_entry(group: dict[str, dict]) -> dict:
    entry = {site: group[site]['key'] for site in SITES if site in group}
    if 'donghuaworld' in group:
        entry['dwNumbering'] = dw_numbering(group)
    return entry


def sort_key(entry: dict) -> tuple:
    return tuple(x for site in SITES for x in (site not in entry, entry.get(site, '')))


def entries(groups: list[dict[str, dict]]) -> list[dict]:
    return sorted((to_entry(g) for g in groups), key=sort_key)
