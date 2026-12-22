from features import DAYS_CLOSE, SYN_NEAR

SYN_SAME = 0.8
DAYS_RELABELLED = 7
LONG_RUN = 20
CUMULATIVE_FIRST = 10
CUMULATIVE_SPAN = 4
FAR_OFF_RATIO = 2


def episodes_agree(f: dict) -> bool:
    la, lb = f['lat']
    return bool(la and lb and la >= 5 and lb >= 5 and abs(la - lb) <= 2)


def episodes_close(f: dict) -> bool:
    la, lb = f['lat']
    return bool(la and lb and abs(la - lb) <= max(3, 0.25 * max(la, lb)))


def episodes_contradict(f: dict) -> bool:
    la, lb = f['lat']
    return bool(la and lb and min(la, lb) >= 10 and max(la, lb) / min(la, lb) >= 2.5)


def season_side(f: dict) -> tuple | None:
    sa, sb = f['seasons']
    fa, fb = f['first']
    la, lb = f['lat']
    qa, qb = f['seqflag']
    if sa and not sb:
        return fa, la, lb, qa
    if sb and not sa:
        return fb, lb, la, qb
    return None


def continuous(f: dict) -> bool:
    side = season_side(f)
    if side is None:
        return False
    first, last, other, sequel = side
    if sequel:
        return False
    return bool(first and first > 1 and last and other and (abs(last - other) <= 2 or last <= other))


def cumulative_page(f: dict) -> bool:
    if not continuous(f):
        return False
    first, last, _, _ = season_side(f)
    return first >= CUMULATIVE_FIRST and last - first >= CUMULATIVE_SPAN


def far_off_production(f: dict) -> bool:
    la, lb = f['lat']
    return bool(f['cjk'] in ('eq', 'base', 'contain') and f['ydelta'] is not None and f['ydelta'] < 0
                and la and lb and la >= FAR_OFF_RATIO * lb)


def days_within(f: dict, limit: int) -> bool:
    return f['days'] is not None and f['days'] <= limit


def relabelled_season(f: dict) -> bool:
    return f['cjk'] == 'eq' and episodes_agree(f) and days_within(f, DAYS_RELABELLED)


def final_season(f: dict) -> bool:
    return f['final1'] and days_within(f, DAYS_CLOSE) and episodes_agree(f) and (
        f['ts'] >= 0.9 or f['head'] or f['tail'])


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
    same_text = f['syn'] >= SYN_SAME
    alike_text = f['syn'] >= SYN_NEAR
    near_day = days_within(f, DAYS_CLOSE)
    one_sided = f['seas'] in ('one', 'one1')
    season_page = one_sided and continuous(f) and (title or cjk_eq or head or acr)

    if (not f['kind'] and not (cjk_eq and date)) or f['motion'] or far_off_production(f):
        return False
    if f['seas'] == 'conflict' and not relabelled_season(f):
        return False
    if one_sided and not (season_page or final_season(f)):
        return False
    if f['seas'] == 'nianfan' and not (agree and (title or head)):
        return False
    if (f['ydiff'] is not None and f['ydiff'] >= 2
            and not (agree or (cjk_eq and title) or (title and names2) or (season_page and cumulative_page(f)))):
        return False
    if episodes_contradict(f) and not (cjk_eq and (year0 or date)) and not (same_text and near_day):
        return False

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
    if same_text and (title_mid or near_day or agree):
        return True
    if alike_text and f['lat_eq'] and min(f['lat']) >= 5:
        return True
    if near_day and (f['lat_eq'] or f['film']) and (
            head or acr or title_mid or alike_text or (f['seas'] == 'eq' and f['ts'] > 0)):
        return True
    if (head or title_mid) and f['lat_eq'] and min(f['lat']) >= LONG_RUN and f['nm'] >= 1:
        return True
    if near_day and (title_mid or head or cjk_eq or cjk_near or f['nm'] >= 1 or alike_text):
        return True
    return name and agree
