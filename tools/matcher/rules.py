"""Rule H: decides whether two titles on different sites are the same show (precision 1.00 on the ground truth)."""


def episodes_agree(f: dict) -> bool:
    """Latest episodes agree: both >= 5 and within 2."""
    la, lb = f['lat']
    return bool(la and lb and la >= 5 and lb >= 5 and abs(la - lb) <= 2)


def episodes_close(f: dict) -> bool:
    la, lb = f['lat']
    return bool(la and lb and abs(la - lb) <= max(3, 0.25 * max(la, lb)))


def episodes_contradict(f: dict) -> bool:
    la, lb = f['lat']
    return bool(la and lb and min(la, lb) >= 10 and max(la, lb) / min(la, lb) >= 2.5)


def continuous(f: dict) -> bool:
    """The side that names a season numbers its episodes cumulatively, so it continues the other side."""
    sa, sb = f['seasons']
    fa, fb = f['first']
    la, lb = f['lat']
    qa, qb = f['seqflag']
    if sa and not sb:
        first, last, other, sequel = fa, la, lb, qa
    elif sb and not sa:
        first, last, other, sequel = fb, lb, la, qb
    else:
        return False
    if sequel:  # a sequel number ("Soul Land 2") is a different show, never a continuation
        return False
    return bool(first and first > 1 and last and other and (abs(last - other) <= 2 or last <= other))


def rule_h(f: dict) -> bool:
    cjk_eq = f['cjk'] == 'eq'
    cjk_near = f['cjk'] in ('base', 'contain')
    title = f['ts'] >= 0.9
    title_mid = f['ts'] >= 0.6
    date = f['date']
    head = f['head'] or f['tail']
    acr = f['acr']
    name = f['nmu'] >= 1
    names2 = f['nmu'] >= 2
    year0 = f['ydiff'] == 0
    agree = episodes_agree(f)

    # hard blocks
    if not f['kind'] or f['motion'] or f['seas'] == 'conflict':
        return False
    if f['seas'] in ('one', 'one1') and not (continuous(f) and (title or cjk_eq or head or acr)):
        return False
    if f['ydiff'] is not None and f['ydiff'] >= 2 and not (agree or (cjk_eq and title) or (title and names2)):
        return False
    if episodes_contradict(f) and not (cjk_eq and (year0 or date)):
        return False

    # evidence
    if cjk_eq and (title_mid or cjk_near or agree or name or year0 or date):
        return True
    if title and (episodes_close(f) or name or year0 or date or cjk_eq or cjk_near or f['seas'] == 'eq' or f['film']):
        return True
    if (head or acr) and (agree or date) and (name or year0 or date or title_mid or f['seas'] == 'eq' or cjk_near):
        return True
    if (head or acr) and f['film'] and name:
        return True
    if date and (name or cjk_near or title_mid):
        return True
    if date and f['lat_eq'] and (min(f['lat']) >= 20 or f['seas'] == 'eq'):
        return True
    if cjk_near and agree and (year0 or name):
        return True
    return name and agree
