import csv
import itertools
import json
import logging
import sys
import tempfile
import unittest
from unittest import mock
from pathlib import Path
from urllib.parse import urlparse

from features import all_pairs, episode_span, pair_features, season_relation, unique_names
from groups import build_groups, dw_numbering, entries
import main
from main import match, match_all, render
from normalize import days_apart, episode_number, iso_day, latest_episode, overall_episode_number, prepare, toks
from parse import devalue, series_list, series_page
from rules import far_off_production, rule_h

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
        btth = by_an['/oyen-pertempuran-akhir-sekte-misty-cloud/']
        self.assertEqual((btth.get('donghuafast'), btth.get('donghuaworld'), btth.get('dwNumbering')),
                         ('d3eb3e93-e76f-4611-93ab-3aaed63ad4fe', '/anime/battle-through-the-heavens-season-5/', 'same'))
        soul_land_2 = by_an['/soul-land-2-the-unrivaled-tang-sect/']
        self.assertEqual(soul_land_2.get('donghuaworld'), '/anime/soul-land-2-the-unrivaled-tang-sect-3d/')
        self.assertNotEqual(by_an.get('/soul-land-season-2/', {}).get('donghuafast'), soul_land_2['donghuafast'])


class Labels(unittest.TestCase):
    FOUND = {
        ('donghuafast', '04f3df11-fb39-4d1d-9d0f-355c81b8ed3f'): '/wukong/',
        ('donghuafast', '0db961a3-f6e8-4eef-a308-4e5cc22e36ec'): '/the-great-ruler-3d/',
        ('donghuafast', '668f35a3-653c-4da6-b5c9-d04b1430cb84'): '/eclipse-of-illusion-special-the-miasma-war/',
        ('donghuafast', '73d12594-6919-45aa-8c4e-3c05612e29ee'): '/xi-xing-ji-asura-season-2/',
        ('donghuafast', 'b9373f9f-b5cc-42c5-a06a-1ffbce5f1f1d'): '/the-great-ruler-chibi-kota-kecil-great-qian/',
        ('donghuafast', 'd7568d74-dc8f-41b4-a5b5-32283cdd73f7'): '/tomb-of-fallen-gods-season-3/',
        ('donghuafast', 'e7b7bb5b-9860-42cb-a8b0-60c08f570098'): '/stellar-transformation-final-season/',
        ('donghuafast', 'fa5a04fb-22b7-48d9-a897-4b5098e3c637'): '/honor-of-kings-destiny-arc/',
        ('donghuafast', '00234fe0-d0c8-4c6f-90a1-afb415f865a4'): '/btth-movie-battle-of-two-emperors/',
        ('donghuafast', '44b88018-d660-40de-bc10-50c6c99b7706'): '/eclipse-of-illusion/',
        ('donghuaworld', '/anime/martial-master/'): '/martial-master/',
        ('donghuaworld', '/anime/swallowed-the-universe-warrior-of-galaxy/'): '/swallowed-star/',
        ('donghuaworld', '/anime/a-will-eternal-season-3/'): '/yi-nian-yong-heng-season-3/',
        ('donghuaworld', '/anime/stellar-transformations-season-7/'): '/stellar-transformation-final-season/',
        ('donghuaworld', '/anime/journey-to-the-west-the-mad-king-asura/'): '/xi-xing-ji-asura-mad-king/',
        ('donghuaworld', '/anime/the-peak-of-true-martial-arts-season-2/'): '/peak-of-true-martial-arts/',
        ('donghuaworld', '/anime/the-legend-of-sword-domain-season-3/'): '/the-legend-of-sword-domain/',
    }

    @classmethod
    def setUpClass(cls):
        records = load_records()
        items = {s: [prepare(r) for r in recs] for s, recs in records.items()}
        pairs = [(a, b, f) for a, b, f in all_pairs(items) if rule_h(f)]
        cls.accepted = {((a['site'], a['key']), (b['site'], b['key'])) for a, b, _ in pairs}
        cls.anichin_of = {}
        for g in build_groups(pairs):
            for site, it in g.items():
                if 'anichin' in g and site != 'anichin':
                    cls.anichin_of[(site, it['key'])] = g['anichin']['key']
        cls.later_of = {(site, part[site]): part['anichin'] for part in match_all(records)[1]
                        for site in ('donghuafast', 'donghuaworld') if site in part}
        with (Path(__file__).parent / 'labels.tsv').open(encoding='utf-8', newline='') as f:
            cls.rows = list(csv.DictReader(f, delimiter='\t'))

    def test_no_different_pair_is_merged(self):
        merged = [(r['title'], r['anichin_title']) for r in self.rows if r['label'] == 'DIFF' and (
            ((r['site'], r['key']), ('anichin', r['anichin_key'])) in self.accepted
            or self.anichin_of.get((r['site'], r['key'])) == r['anichin_key']
            or self.later_of.get((r['site'], r['key'])) == r['anichin_key'])]
        self.assertEqual(merged, [])

    def test_later_seasons_follow_their_anichin_title(self):
        later = [r for r in self.rows if r['label'] == 'LATER']
        missing = [(r['title'], r['anichin_title']) for r in later
                   if self.later_of.get((r['site'], r['key'])) != r['anichin_key']]
        self.assertEqual(missing, [])
        self.assertTrue(all((r['site'], r['key']) not in self.anichin_of for r in later))

    def test_same_series_with_other_titles_are_grouped(self):
        same = [r for r in self.rows if r['label'] == 'SAME']
        grouped = [r for r in same if self.anichin_of.get((r['site'], r['key'])) == r['anichin_key']]
        print(f'\nlabels: {len(grouped)} of {len(same)} same-series pairs grouped', file=sys.stderr)
        for key, anichin in self.FOUND.items():
            self.assertEqual(self.anichin_of.get(key), anichin, key)


class Helpers(unittest.TestCase):
    def test_stray_episode_number_is_not_the_latest(self):
        self.assertEqual(latest_episode(list(range(1, 721)) + [7574]), 720)
        self.assertEqual(latest_episode(list(range(1, 13)) + [227, 389]), 12)
        self.assertEqual(latest_episode([89, 91, 98, 99, 100]), 100)
        self.assertEqual(latest_episode([1, 2, 3, 13]), 13)
        self.assertEqual(latest_episode([4]), 4)
        self.assertIsNone(latest_episode([]))

    def test_nianfan_is_a_season_word(self):
        self.assertEqual(toks('The Great Ruler Nianfan 2'), ['great', 'ruler'])
        self.assertEqual(toks('Tomb of Fallen Gods Nianfan'), ['tomb', 'fallen', 'gods'])
        nianfan = prepare({'site': 'donghuafast', 'key': 'x', 'title': 'Tomb of Fallen Gods Nianfan'})
        self.assertTrue(nianfan['nianfan'])
        self.assertEqual(prepare({'site': 'donghuafast', 'key': 'y', 'title': 'The Great Ruler Nianfan 2'})['seasons'], {2})
        for title, relation in (('Tomb of Fallen Gods Season 3', 'nianfan'), ('Tomb of Fallen Gods Season 1', 'conflict')):
            anichin = prepare({'site': 'anichin', 'key': title, 'title': title})
            self.assertEqual(season_relation(nianfan, anichin), relation)

    def test_days_between_release_and_added_dates(self):
        self.assertEqual(iso_day('2025-05-31'), '2025-05-31')
        self.assertIsNone(iso_day('2025-02-30'))
        self.assertIsNone(iso_day('20250531'))
        self.assertEqual(days_apart('2026-11-21', '2026-11-22'), 1)
        self.assertEqual(days_apart('2024-12-31', '2025-01-01'), 1)
        self.assertIsNone(days_apart(None, '2025-01-01'))
        added = prepare({'site': 'donghuafast', 'key': 'x', 'title': 'X', 'added': '2025-05-31'})
        released = prepare({'site': 'anichin', 'key': 'y', 'title': 'Y', 'released': 'May 31, 2025'})
        self.assertEqual(days_apart(added['day'], released['day']), 0)

    def test_far_off_donghuaworld_entry_is_a_motion_comic(self):
        dw = prepare({'site': 'donghuaworld', 'key': 'x', 'title': 'Spirit Controller', 'alt': '驭灵师',
                      'released': 'Oct 02, 2023', 'latest_ep': 100, 'first_ep': 89})
        an = prepare({'site': 'anichin', 'key': 'y', 'title': 'B.King', 'alt': '驭灵师, Tamers, Spirit Master',
                      'released': 'Feb 26, 2026', 'latest_ep': 18, 'first_ep': 1})
        none = unique_names([])
        f = pair_features(dw, an, none, none)
        self.assertTrue(far_off_production(f))
        self.assertFalse(rule_h(f))
        self.assertFalse(far_off_production(pair_features({**dw, 'latest_ep': 20}, an, none, none)))
        new_season = {**dw, 'year': 2027, 'latest_ep': 3, 'first_ep': 1}
        self.assertFalse(far_off_production(pair_features(new_season, an, none, none)))
        longer_later = {**dw, 'year': 2027}
        self.assertFalse(far_off_production(pair_features(longer_later, an, none, none)))

    def test_same_release_day_needs_a_title_signal(self):
        df = prepare({'site': 'donghuafast', 'key': 'x', 'title': 'Yun Shen Buzhi Meng', 'latest_ep': 3,
                      'added': '2025-07-05'})
        dw = prepare({'site': 'donghuaworld', 'key': 'y', 'title': 'Eclipse of Illusion',
                      'alt': 'Veiled Dreams ,Yun Shen Bu Zhi Meng , 云深不知梦', 'released': 'Jul 05, 2025',
                      'latest_ep': 26, 'first_ep': 1})
        other = prepare({'site': 'donghuaworld', 'key': 'z', 'title': 'Kisah Lain', 'released': 'Jul 05, 2025',
                         'latest_ep': 26, 'first_ep': 1})
        none = unique_names([])
        self.assertTrue(rule_h(pair_features(df, dw, none, none)))
        self.assertFalse(rule_h(pair_features(df, {**dw, 'day': '2025-08-05'}, none, none)))
        self.assertFalse(rule_h(pair_features(df, other, none, none)))

    def test_same_synopsis_overrides_a_stray_latest_episode(self):
        text = 'Saat kekuatan jahat menyebar dan ajaran sesat berkuasa, banyak orang hidup dalam kesengsaraan.'
        df = prepare({'site': 'donghuafast', 'key': 'x', 'title': 'Wu Kong', 'synopsis': text, 'latest_ep': 389,
                      'added': '2025-06-02'})
        an = prepare({'site': 'anichin', 'key': 'y', 'title': 'WUKONG', 'synopsis': text, 'latest_ep': 12,
                      'released': 'Jun 02, 2025'})
        none = unique_names([])
        self.assertTrue(rule_h(pair_features(df, an, none, none)))
        self.assertFalse(rule_h(pair_features(df, {**an, 'day': '2025-09-02'}, none, none)))


class Publishing(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.records = load_records()
        cls.groups, cls.later = match_all(cls.records)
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
        old = {'version': 1, 'generated': '2026-01-01T00:00:00Z', 'groups': self.groups, 'later': self.later}
        code, doc = self.run_main(old, self.records)
        self.assertEqual((code, doc), (0, old))
        self.assertTrue(self.later)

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
        self.assertEqual(dw_numbering(self.group(8, 5)), 'same')
        self.assertEqual(dw_numbering(self.group(100, 76)), 'same')
        self.assertEqual(dw_numbering(self.group(100, 74)), 'differs')
        self.assertEqual(dw_numbering(self.group(404, 645, 'donghuafast')), 'differs')
        self.assertEqual(dw_numbering(self.group(12, None)), 'differs')

    def test_bracketed_overall_numbers(self):
        def dw(latest, first, overall_latest, overall_first):
            return {'latest_ep': latest, 'first_ep': first, 'overall_latest_ep': overall_latest,
                    'overall_first_ep': overall_first}
        mortal = dw(74, 1, 205, 4)
        lord = dw(13, 1, 16, 1)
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
