import argparse
import csv
import json
import sys
from pathlib import Path

ROOT = Path(__file__).resolve().parents[4]
MATCHER = ROOT / 'tools' / 'matcher'
sys.path.insert(0, str(MATCHER))

from features import PAIRS, candidates, has_evidence, pair_features, unique_names, all_pairs  # noqa: E402
from normalize import prepare  # noqa: E402
from rules import rule_h  # noqa: E402
from test_rules import gt_key, load_records  # noqa: E402

OUT = ROOT / 'common' / 'src' / 'test' / 'resources' / 'donghua-matcher'
LABELS = {'SAME': 'MATCH', 'DIFF': 'NO'}


def esc(v) -> str:
    if v is None:
        return '\\N'
    if isinstance(v, bool):
        return '1' if v else '0'
    s = str(v)
    return s.replace('\\', '\\\\').replace('\t', '\\t').replace('\n', '\\n').replace('\r', '\\r')


def joined(xs) -> str:
    return '|'.join(sorted(xs))


def prepared_row(p: dict) -> list:
    return [p['site'], p['key'], p['year'], p['date'], p['kind'],
            ','.join(str(s) for s in sorted(p['seasons'])), p['sequel_only'], p['final'], p['motion'],
            '|'.join(' '.join(v) for v in p['variants']), joined(p['squashed']), joined(p['initials']),
            joined(p['acronyms']), joined(p['cjk']), joined(p['cjk_base']), joined(p['names']),
            joined(p['heads']), joined(p['tails']), p['nianfan'], p['day']]


def opt(v) -> str:
    return '-' if v is None else str(v)


def feature_text(f: dict) -> str:
    b = lambda x: '1' if x else '0'  # noqa: E731
    la, lb = f['lat']
    fa, fb = f['first']
    qa, qb = f['seqflag']
    sa, sb = f['seasons']
    return ';'.join([
        f"cjk={opt(f['cjk'])}", f"acr={b(f['acr'])}", f"nm={f['nm']}", f"nmu={f['nmu']}", f"kind={b(f['kind'])}",
        f"film={b(f['film'])}", f"seas={f['seas']}", f"ydiff={opt(f['ydiff'])}", f"ydelta={opt(f['ydelta'])}",
        f"date={b(f['date'])}",
        f"lat={opt(la)},{opt(lb)}", f"lat_eq={b(f['lat_eq'])}", f"lat_close={b(f['lat_close'])}",
        f"motion={b(f['motion'])}", f"head={b(f['head'])}", f"tail={b(f['tail'])}", f"seqflag={b(qa)},{b(qb)}",
        f"first={opt(fa)},{opt(fb)}", f"seasons={','.join(map(str, sa))}/{','.join(map(str, sb))}",
        f"days={opt(f['days'])}", f"final1={b(f['final1'])}",
    ])


def write(out: Path, name: str, rows: list[list]) -> None:
    text = ''.join('\t'.join(esc(c) for c in r) + '\n' for r in rows)
    (out / name).write_bytes(text.encode('utf-8'))
    print(f'{name}: {len(rows)} rows, {len(text.encode("utf-8")) / 1024:.0f} KB')


def labelled_pairs() -> list[dict]:
    pairs = json.loads((MATCHER / 'testdata' / 'ground_truth.json').read_text(encoding='utf-8'))
    seen = {(gt_key(g['a']), gt_key(g['b'])) for g in pairs}
    with (MATCHER / 'labels.tsv').open(encoding='utf-8', newline='') as f:
        for r in csv.DictReader(f, delimiter='\t'):
            key = ((r['site'], r['key']), ('anichin', r['anichin_key']))
            if r['label'] in LABELS and key not in seen:
                seen.add(key)
                pairs.append({'key': key, 'label': LABELS[r['label']]})
    return pairs


def main() -> None:
    ap = argparse.ArgumentParser(description='Write the DonghuaMatcher test fixture from tools/matcher.')
    ap.add_argument('--out', type=Path, default=OUT)
    out = ap.parse_args().out
    out.mkdir(parents=True, exist_ok=True)
    records = load_records()
    items = {s: [prepare(r) for r in recs] for s, recs in records.items()}
    by_id = {(p['site'], p['key']): p for ps in items.values() for p in ps}
    uniq = {s: unique_names(ps) for s, ps in items.items()}

    cols = ('site', 'key', 'title', 'alt', 'synopsis', 'released', 'type', 'latest_ep', 'first_ep', 'added',
            'overall_latest_ep', 'overall_first_ep')
    write(out, 'records.tsv', [[r.get(c) for c in cols] for recs in records.values() for r in recs])
    write(out, 'prepared.tsv', [prepared_row(p) for ps in items.values() for p in ps])

    cand = set()
    for sa, sb in PAIRS:
        for a, b in candidates(items[sa], items[sb]):
            cand.add(((a['site'], a['key']), (b['site'], b['key'])))
    accepted = sorted(((a['site'], a['key']), (b['site'], b['key']))
                      for a, b, f in all_pairs(items) if rule_h(f))
    write(out, 'accepted.tsv', [[a[0], a[1], b[0], b[1]] for a, b in accepted])

    rows = []
    for g in labelled_pairs():
        ka, kb = g.get('key') or (gt_key(g['a']), gt_key(g['b']))
        a, b = by_id[ka], by_id[kb]
        f = pair_features(a, b, uniq[a['site']], uniq[b['site']])
        is_cand, ev, rule = (ka, kb) in cand, has_evidence(f), rule_h(f)
        decision = (ka, kb) in set(accepted)
        assert decision == (is_cand and ev and rule), (ka, kb)
        rows.append([ka[0], ka[1], kb[0], kb[1], g['label'], is_cand, ev, rule, decision, feature_text(f),
                     repr(float(f['ts'])), a['title'], b['title'], repr(float(f['syn']))])
    write(out, 'pairs.tsv', rows)


if __name__ == '__main__':
    main()
