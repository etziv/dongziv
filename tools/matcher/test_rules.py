"""Rule H against the hand-labelled ground truth, plus the parsers and the output shape.

    cd tools/matcher && python -m unittest -v test_rules
"""
import itertools
import json
import logging
import sys
import tempfile
import unittest
from unittest import mock
from pathlib import Path
from urllib.parse import urlparse

from features import all_pairs, episode_span
from groups import build_groups, dw_numbering, entries
import main
from main import match, render
from normalize import episode_number, overall_episode_number, prepare
from parse import devalue, series_list, series_page
from rules import rule_h

DATA = Path(__file__).parent / 'testdata'
SITES = ('anichin', 'donghuafast', 'donghuaworld')


def gt_key(url: str) -> tuple[str, str]:
    host = urlparse(url).netloc
    site = next(s for s in SITES if s in host)
    path = urlparse(url).path
    return (site, path.rstrip('/').rsplit('/', 1)[1]) if site == 'donghuafast' else (site, path)


def load_records() -> dict[str, list[dict]]:
    return {s: json.loads((DATA / f'catalog_{s}.json').read_text(encoding='utf-8')) for s in SITES}


class GroundTruth(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.records = load_records()
        items = {s: [prepare(r) for r in recs] for s, recs in cls.records.items()}
        cls.pairs = [(a, b, f) for a, b, f in all_pairs(items) if rule_h(f)]
        cls.predicted = {((a['site'], a['key']), (b['site'], b['key'])) for a, b, _ in cls.pairs}
        truth = json.loads((DATA / 'ground_truth.json').read_text(encoding='utf-8'))
        cls.labels = {(gt_key(g['a']), gt_key(g['b'])): g['label'] for g in truth}

    def test_rule_h_precision_and_recall(self):
        tp = sum(1 for p in self.predicted if self.labels.get(p) == 'MATCH')
        fp = sorted(p for p in self.predicted if self.labels.get(p) == 'NO')
        positives = sum(1 for v in self.labels.values() if v == 'MATCH')
        precision, recall = tp / (tp + len(fp)), tp / positives
        print(f'\nrule H: TP={tp} FP={len(fp)} labelled MATCH={positives} '
              f'precision={precision:.3f} recall={recall:.3f}', file=sys.stderr)
        self.assertEqual(fp, [])
        self.assertEqual(precision, 1.0)
        self.assertGreaterEqual(recall, 0.85)

    def test_groups_hold_no_false_pair(self):
        groups = build_groups(self.pairs)
        seen = set()
        for g in groups:
            self.assertGreaterEqual(len(g), 2)
            ids = [(it['site'], it['key']) for it in g.values()]
            self.assertTrue(seen.isdisjoint(ids), ids)
            seen.update(ids)
            for x, y in itertools.permutations(ids, 2):
                self.assertNotEqual(self.labels.get((x, y)), 'NO', (x, y))
        print(f'groups: {len(groups)}', file=sys.stderr)

    def test_output_is_sorted_and_relative(self):
        groups = match(self.records)
        self.assertEqual(groups, entries(build_groups(self.pairs)))
        keys = [tuple((s not in g, g.get(s, '')) for s in SITES) for g in groups]
        self.assertEqual(keys, sorted(keys))
        for g in groups:
            for s in ('anichin', 'donghuaworld'):
                if s in g:
                    self.assertRegex(g[s], r'^/[^:]*/$')
            self.assertEqual('dwNumbering' in g, 'donghuaworld' in g)
        doc = json.loads(render({'version': 1, 'generated': '2026-01-01T00:00:00Z', 'groups': groups}))
        self.assertEqual(doc['groups'], groups)

    def test_tricky_titles(self):
        groups = match(self.records)
        by_an = {g['anichin']: g for g in groups if 'anichin' in g}
        btth = by_an['/oyen-pertempuran-akhir-sekte-misty-cloud/']  # Anichin "BTTH SEASON 5", odd slug
        self.assertEqual((btth.get('donghuafast'), btth.get('donghuaworld'), btth.get('dwNumbering')),
                         ('d3eb3e93-e76f-4611-93ab-3aaed63ad4fe', '/anime/battle-through-the-heavens-season-5/', 'same'))
        soul_land_2 = by_an['/soul-land-2-the-unrivaled-tang-sect/']
        self.assertEqual(soul_land_2.get('donghuaworld'), '/anime/soul-land-2-the-unrivaled-tang-sect-3d/')
        self.assertNotEqual(by_an.get('/soul-land-season-2/', {}).get('donghuafast'), soul_land_2['donghuafast'])


class Publishing(unittest.TestCase):
    """main(): unchanged groups keep the old timestamp; a big drop or no group publishes nothing."""

    @classmethod
    def setUpClass(cls):
        cls.records = load_records()
        cls.groups = match(cls.records)
        logging.disable(logging.CRITICAL)

    @classmethod
    def tearDownClass(cls):
        logging.disable(logging.NOTSET)

    def run_main(self, previous: dict | None, records: dict) -> tuple[int, dict | None]:
        with tempfile.TemporaryDirectory() as tmp, mock.patch.object(main, 'crawl', lambda s: records.get(s, [])):
            out, prev = Path(tmp) / 'out.json', Path(tmp) / 'prev.json'
            if previous:
                prev.write_text(render(previous), encoding='utf-8')
            code = main.main(['--out', str(out), '--previous', str(prev)])
            return code, json.loads(out.read_text(encoding='utf-8')) if out.exists() else None

    def test_unchanged_keeps_timestamp(self):
        old = {'version': 1, 'generated': '2026-01-01T00:00:00Z', 'groups': self.groups}
        code, doc = self.run_main(old, self.records)
        self.assertEqual((code, doc), (0, old))

    def test_changed_gets_new_timestamp(self):
        old = {'version': 1, 'generated': '2026-01-01T00:00:00Z', 'groups': self.groups[1:]}
        code, doc = self.run_main(old, self.records)
        self.assertEqual(code, 0)
        self.assertNotEqual(doc['generated'], old['generated'])

    def test_one_site_down_still_publishes(self):
        code, doc = self.run_main(None, {**self.records, 'donghuaworld': []})
        self.assertEqual(code, 0)
        self.assertTrue(doc['groups'])
        self.assertTrue(all(set(g) == {'anichin', 'donghuafast'} for g in doc['groups']))

    def test_big_drop_refuses(self):
        old = {'version': 1, 'generated': '2026-01-01T00:00:00Z', 'groups': self.groups}
        self.assertEqual(self.run_main(old, {**self.records, 'anichin': []}), (2, None))

    def test_nothing_found_refuses(self):
        self.assertEqual(self.run_main(None, {}), (2, None))


class Numbering(unittest.TestCase):
    def group(self, main_latest, dw_latest, main='anichin'):
        return {main: {'latest_ep': main_latest}, 'donghuaworld': {'latest_ep': dw_latest}}

    def test_within_tolerance(self):
        self.assertEqual(dw_numbering(self.group(172, 170)), 'same')
        self.assertEqual(dw_numbering(self.group(8, 5)), 'same')         # max(3, 25%) = 3
        self.assertEqual(dw_numbering(self.group(100, 76)), 'same')      # 25% of 100
        self.assertEqual(dw_numbering(self.group(100, 74)), 'differs')
        self.assertEqual(dw_numbering(self.group(404, 645, 'donghuafast')), 'differs')
        self.assertEqual(dw_numbering(self.group(12, None)), 'differs')

    def test_bracketed_overall_numbers(self):
        # Real DonghuaWorld pages holding several seasons (2026-12-22): the reading closest to the main source wins.
        def dw(latest, first, overall_latest, overall_first):
            return {'latest_ep': latest, 'first_ep': first, 'overall_latest_ep': overall_latest,
                    'overall_first_ep': overall_first}
        mortal = dw(74, 1, 205, 4)                  # "1 [125]".."46 [END]", "47 [177]".."74 [205]"
        lord = dw(13, 1, 16, 1)                     # 1..13, then "1 [14]".."3 [16]"
        self.assertEqual(dw_numbering({'anichin': {'latest_ep': 205}, 'donghuaworld': mortal}), 'same')
        self.assertEqual(dw_numbering({'anichin': {'latest_ep': 13}, 'donghuaworld': lord}), 'same')
        self.assertEqual(episode_span({'latest_ep': 205, 'first_ep': 1}, mortal), ((205, 1), (205, 4)))
        self.assertEqual(episode_span({'latest_ep': 13, 'first_ep': 1}, lord), ((13, 1), (13, 1)))

    def test_overall_episode_number(self):
        self.assertEqual(overall_episode_number('74 [205] (4K)'), 205)
        self.assertEqual(overall_episode_number('15-16 [31-32] (4K)'), 32)
        self.assertEqual(overall_episode_number('46 (4K) [END]'), 46)
        self.assertEqual(episode_number('74 [205] (4K)'), 74)


class Parsers(unittest.TestCase):
    SERIES = """<html><body><h1 class="entry-title">Renegade Immortal</h1><span class="alter">仙逆, Xian Ni</span>
    <div class="spe"><span><b>Status:</b> Ongoing</span><span><b>Released:</b> Sep 25, 2023</span>
    <span><b>Type:</b> Ai Donghua</span></div>
    <div itemprop="description"><p>Renegade Immortal: Wang Lin is a boy.</p></div>
    <div class="eplister"><ul><li><div class="epl-num">172 (4K)</div></li><li><div class="epl-num">13-25</div></li>
    <li><div class="epl-num">Part 2</div></li></ul></div></body></html>"""

    def test_series_page(self):
        r = series_page(self.SERIES, 'donghuaworld', 'https://donghuaworld.com/anime/renegade-immortal/')
        self.assertEqual(r['key'], '/anime/renegade-immortal/')
        self.assertEqual((r['title'], r['alt'], r['type'], r['released']),
                         ('Renegade Immortal', '仙逆, Xian Ni', 'Ai Donghua', 'Sep 25, 2023'))
        self.assertEqual(r['synopsis'], 'Wang Lin is a boy.')
        self.assertEqual((r['latest_ep'], r['first_ep']), (172, 2))
        self.assertEqual((r['overall_latest_ep'], r['overall_first_ep']), (None, None))
        mixed = self.SERIES.replace('172 (4K)', '74 [205] (4K)')
        r = series_page(mixed, 'donghuaworld', 'https://donghuaworld.com/anime/renegade-immortal/')
        self.assertEqual((r['latest_ep'], r['overall_latest_ep'], r['overall_first_ep']), (74, 205, 2))

    def test_list_with_relative_hrefs(self):
        page = '<div class="soralist"><a class="series" href="/renegade-immortal/">Renegade Immortal</a></div>'
        self.assertEqual(series_list(page, 'https://anichin.moe/'),
                         [('https://anichin.moe/renegade-immortal/', 'Renegade Immortal')])

    def test_devalue(self):
        body = json.dumps({'type': 'data', 'nodes': [{'type': 'skip'}, {'type': 'data', 'data': [
            {'animes': 1}, [2], {'id': 3, 'title': 4, 'latest_episode': 5, 'synopsis': -1}, 'uuid-1', 'Gu An', 23]}]})
        self.assertEqual(devalue(body, 'animes'), [{'id': 'uuid-1', 'title': 'Gu An', 'latest_episode': 23,
                                                   'synopsis': None}])


if __name__ == '__main__':
    unittest.main()
