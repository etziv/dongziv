"""Daily matcher: crawl Anichin, DonghuaFast and DonghuaWorld, match titles with rule H, write matches.json.

    python tools/matcher/main.py --out out/matches.json [--previous data/matches.json] [--save-records DIR]

Exits non-zero, writing nothing, when no group was found or fewer than half of the previous run's groups remain.
"""
import argparse
import collections
import concurrent.futures
import datetime
import json
import logging
import sys
import time
from pathlib import Path

from crawl import crawl
from features import all_pairs
from groups import SITES, build_groups, entries
from normalize import prepare
from rules import rule_h

log = logging.getLogger('matcher')
MIN_KEPT = 0.5


def match(records: dict[str, list[dict]]) -> list[dict]:
    """Records per site to sorted matches.json group entries."""
    items = {site: [prepare(r) for r in recs] for site, recs in records.items()}
    pairs = [(a, b, f) for a, b, f in all_pairs(items) if rule_h(f)]
    return entries(build_groups(pairs))


def render(doc: dict) -> str:
    """One group per line, so a daily diff touches only the groups that changed."""
    head = json.dumps({k: v for k, v in doc.items() if k != 'groups'}, ensure_ascii=False, indent=2)[:-2]
    rows = ',\n'.join('    ' + json.dumps(g, ensure_ascii=False) for g in doc['groups'])
    return f'{head},\n  "groups": [\n{rows}\n  ]\n}}\n'


def read_previous(path: Path | None) -> dict | None:
    if not path or not path.is_file():
        return None
    try:
        doc = json.loads(path.read_text(encoding='utf-8'))
    except ValueError as e:
        log.warning('previous file unreadable, ignored: %s', e)
        return None
    return doc if isinstance(doc.get('groups'), list) else None


def summary(records: dict[str, list[dict]], groups: list[dict]) -> str:
    combos = collections.Counter('+'.join(s for s in SITES if s in g) for g in groups)
    lines = ['titles: ' + ', '.join(f'{s}={len(records.get(s, []))}' for s in SITES),
             f'groups: {len(groups)} ' + ', '.join(f'{k}={v}' for k, v in sorted(combos.items())),
             f'dwNumbering differs: {sum(g.get("dwNumbering") == "differs" for g in groups)}']
    return '\n'.join(lines)


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument('--out', type=Path, required=True)
    ap.add_argument('--previous', type=Path, help='the last published matches.json (guard and timestamp)')
    ap.add_argument('--save-records', type=Path, help='also save the crawled records as catalog_<site>.json')
    args = ap.parse_args(argv)
    logging.basicConfig(level=logging.INFO, format='%(asctime)s %(levelname)s %(message)s', stream=sys.stderr)

    start = time.monotonic()
    with concurrent.futures.ThreadPoolExecutor(len(SITES)) as ex:
        records = dict(zip(SITES, ex.map(crawl, SITES), strict=True))
    crawled = time.monotonic()
    if args.save_records:
        args.save_records.mkdir(parents=True, exist_ok=True)
        for site, recs in records.items():
            (args.save_records / f'catalog_{site}.json').write_text(
                json.dumps(sorted(recs, key=lambda r: r['key']), ensure_ascii=False, indent=1),
                encoding='utf-8', newline='\n')

    groups = match(records)
    log.info('crawl %.0fs, match %.1fs\n%s', crawled - start, time.monotonic() - crawled, summary(records, groups))

    previous = read_previous(args.previous)
    if not groups:
        log.error('no groups: nothing published')
        return 2
    if previous and len(groups) < MIN_KEPT * len(previous['groups']):
        log.error('only %d groups against %d last run: refusing to publish', len(groups), len(previous['groups']))
        return 2

    if previous and previous['groups'] == groups and previous.get('generated'):
        generated = previous['generated']  # unchanged content keeps its timestamp, so there is nothing to commit
    else:
        generated = datetime.datetime.now(datetime.UTC).strftime('%Y-%m-%dT%H:%M:%SZ')
    args.out.parent.mkdir(parents=True, exist_ok=True)
    with args.out.open('w', encoding='utf-8', newline='\n') as f:
        f.write(render({'version': 1, 'generated': generated, 'groups': groups}))
    log.info('wrote %s (%d groups) in %.0fs', args.out, len(groups), time.monotonic() - start)
    return 0


if __name__ == '__main__':
    sys.exit(main())
