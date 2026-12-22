import datetime
import html
import re

# ---- Chinese titles

CJK = re.compile(
    r'[\u3400-\u9fff\uf900-\ufaff]+(?:[\s·：:！!，,、\-–—0-9IVXⅠ-Ⅻ]*[\u3400-\u9fff\uf900-\ufaff]+)*[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩ]*'
)
CN = {'一': 1, '二': 2, '三': 3, '四': 4, '五': 5, '六': 6, '七': 7, '八': 8, '九': 9, '十': 10,
      'Ⅱ': 2, 'Ⅲ': 3, 'Ⅳ': 4, 'Ⅴ': 5, 'Ⅵ': 6, 'Ⅶ': 7, 'Ⅷ': 8, 'Ⅸ': 9, 'Ⅹ': 10}
MOTION = re.compile(r'动态漫|motion comic|dongtai man', re.I)


def cjk_list(*texts: str | None) -> list[str]:
    out = []
    for s in texts:
        for m in CJK.findall(s or ''):
            m = re.sub(r'[\s·：:！!，,、\-–—]', '', m)
            if len(m) >= 2:
                out.append(m)
    return list(dict.fromkeys(out))


def cjk_base(c: str) -> str:
    return re.sub(r'第[0-9一二三四五六七八九十]+[季部章]|年番|动态漫画?|动画|剧场版|特别篇|电影|番外|之?[0-9]+$'
                  r'|[ⅠⅡⅢⅣⅤⅥⅦⅧⅨⅩIVX]+$|3D|在线播放', '', c)


def cjk_seasons(cjk: list[str]) -> set[int]:
    s = set()
    for c in cjk:
        for m in re.finditer(r'第([0-9一二三四五六七八九十]+)[季部]', c):
            g = m.group(1)
            s.add(int(g) if g.isdigit() else CN.get(g, 0))
        m = re.search(r'([ⅡⅢⅣⅤⅥⅦⅧⅨⅩ])$', c)
        if m:
            s.add(CN[m.group(1)])
    s.discard(0)
    return s


# ---- seasons, kinds, years named in a title

ROM = {'i': 1, 'ii': 2, 'iii': 3, 'iv': 4, 'v': 5, 'vi': 6, 'vii': 7, 'viii': 8, 'ix': 9, 'x': 10}
WORDS = {'first': 1, 'second': 2, 'third': 3, 'fourth': 4, 'fifth': 5, 'sixth': 6, 'seventh': 7, 'eighth': 8,
         'ninth': 9, 'tenth': 10, 'kedua': 2, 'ketiga': 3, 'keempat': 4, 'kelima': 5}


def seasons_from_title(t: str | None) -> set[int]:
    t = html.unescape(t or '').lower()
    s = set()
    for m in re.finditer(r'\bseason\s*(\d+)(?:\s*(?:-|&|and|,)\s*(\d+))?', t):
        a = int(m.group(1))
        b = int(m.group(2)) if m.group(2) else a
        s.update(range(a, b + 1))
    for m in re.finditer(r'\bs(\d{1,2})(?:\s*(?:-|&|and)\s*(\d{1,2}))?\b', t):
        a = int(m.group(1))
        b = int(m.group(2)) if m.group(2) else a
        s.update(range(a, b + 1))
    for m in re.finditer(r'\b(\d+)(?:st|nd|rd|th)\s+season', t):
        s.add(int(m.group(1)))
    for m in re.finditer(r'\b(first|second|third|fourth|fifth|sixth|seventh|eighth|ninth|tenth)\s+season', t):
        s.add(WORDS[m.group(1)])
    for m in re.finditer(r'\bmusim\s+(\d+|kedua|ketiga|keempat|kelima)', t):
        s.add(int(m.group(1)) if m.group(1).isdigit() else WORDS[m.group(1)])
    m = re.search(r'\b(ii|iii|iv|vi|vii|viii|ix)\s*$', re.sub(r'\(.*?\)|\[.*?\]', '', t).strip())
    if m:
        s.add(ROM[m.group(1)])
    m = re.search(r'\b(?:nianfan|part)\s*(\d+)\b', t)
    if m:
        s.add(int(m.group(1)))
    return s


SEQ = re.compile(r'(?<=\s)(\d{1,2})(?=\s|$|[:：–-])')
ROMAN = {'ii': 2, 'iii': 3, 'iv': 4, 'v': 5, 'vi': 6, 'vii': 7}


def sequel_number(title: str) -> set[int]:
    t = re.sub(r'[\(\[][^\)\]]*[\)\]]', '', html.unescape(title)).strip()
    m = SEQ.search(t)
    if m and not re.match(r'^\d', t):
        return {int(m.group(1))}
    m = re.search(r'\b(II|III|IV|V|VI|VII)\b', t)
    if m:
        return {ROMAN[m.group(1).lower()]}
    return set()


def year_of(s: str | None) -> int | None:
    m = re.search(r'(19|20)\d\d', s or '')
    return int(m.group(0)) if m else None


ISO_DAY = re.compile(r'(\d{4})-(\d{2})-(\d{2})')


def iso_day(s: str | None) -> str | None:
    m = ISO_DAY.fullmatch(s or '')
    if not m:
        return None
    try:
        return datetime.date(int(m.group(1)), int(m.group(2)), int(m.group(3))).isoformat()
    except ValueError:
        return None


def days_apart(a: str | None, b: str | None) -> int | None:
    if not a or not b:
        return None
    return abs(datetime.date.fromisoformat(a).toordinal() - datetime.date.fromisoformat(b).toordinal())


def release_date(s: str | None) -> str | None:
    s = (s or '').strip()
    for f in ('%b %d, %Y', '%B %d, %Y'):
        try:
            return datetime.datetime.strptime(s, f).date().isoformat()
        except ValueError:
            pass
    return None


def kind(title: str, typ: str | None, alt: str | None) -> str:
    t = (title + ' ').lower()
    ty = (typ or '').lower()
    if re.search(r'\bmovie\b|\bfilm\b|剧场版', t + (alt or '')) or ty == 'movie':
        return 'film'
    if re.search(r'\bspecial\b|\bspesial\b|\bova\b', t) or ty in ('special', 'ova'):
        return 'film'
    return 'series'


# ---- episode labels ("13-25", "172 (4K)", "Part 2")

def episode_number(label: str | None) -> int | None:
    m = re.search(r'(\d+)(?:\s*-\s*(\d+))?', label or '')
    if not m:
        return None
    return int(m.group(2) or m.group(1))


STRAY_FACTOR = 3
STRAY_MARGIN = 20


def latest_episode(nums: list[int]) -> int | None:
    present = set(nums)
    if not present:
        return None
    backed = [n for n in present if any(n - d in present for d in (1, 2, 3))]
    latest = max(present)
    if backed and latest > STRAY_FACTOR * max(backed) + STRAY_MARGIN:
        return max(backed)
    return latest


def overall_episode_number(label: str | None) -> int | None:
    b = re.search(r'\[\s*(\d+)(?:\s*-\s*(\d+))?\s*\]', label or '')
    if b:
        return int(b.group(2) or b.group(1))
    return episode_number(label)


def clean_synopsis(s: str | None, title: str | None) -> str:
    s = s or ''
    t = (title or '').strip()
    if t and s.startswith(t):
        s = s[len(t):].lstrip(' :-–[]')
    s = re.sub(r'^\[[^\]]*\]\s*', '', s)
    return s.strip()


# ---- character names

SYLLABLES = set("""a ai an ang ao ba bai ban bang bao bei ben beng bi bian biao bie bin bing bo bu ca cai can cang cao
ce cen ceng cha chai chan chang chao che chen cheng chi chong chou chu chua chuai chuan chuang chui chun chuo ci cong cou
cu cuan cui cun cuo da dai dan dang dao de dei den deng di dian diao die ding diu dong dou du duan dui dun duo e ei en eng
er fa fan fang fei fen feng fo fou fu ga gai gan gang gao ge gei gen geng gong gou gu gua guai guan guang gui gun guo ha
hai han hang hao he hei hen heng hong hou hu hua huai huan huang hui hun huo ji jia jian jiang jiao jie jin jing jiong jiu
ju juan jue jun ka kai kan kang kao ke ken keng kong kou ku kua kuai kuan kuang kui kun kuo la lai lan lang lao le lei leng
li lia lian liang liao lie lin ling liu long lou lu luan lue lun luo lv ma mai man mang mao me mei men meng mi mian miao
mie min ming miu mo mou mu na nai nan nang nao ne nei nen neng ni nian niang niao nie nin ning niu nong nou nu nuan nue nuo
nv o ou pa pai pan pang pao pei pen peng pi pian piao pie pin ping po pou pu qi qia qian qiang qiao qie qin qing qiong qiu
qu quan que qun ran rang rao re ren reng ri rong rou ru ruan rui run ruo sa sai san sang sao se sen seng sha shai shan
shang shao she shei shen sheng shi shou shu shua shuai shuan shuang shui shun shuo si song sou su suan sui sun suo ta tai
tan tang tao te teng ti tian tiao tie ting tong tou tu tuan tui tun tuo wa wai wan wang wei wen weng wo wu xi xia xian
xiang xiao xie xin xing xiong xiu xu xuan xue xun ya yan yang yao ye yi yin ying yo yong you yu yuan yue yun za zai zan
zang zao ze zei zen zeng zha zhai zhan zhang zhao zhe zhei zhen zheng zhi zhong zhou zhu zhua zhuai zhuan zhuang zhui zhun
zhuo zi zong zou zu zuan zui zun zuo""".split())
SURNAMES = set("""wang li zhang liu chen yang huang zhao wu zhou xu sun ma zhu hu guo he lin luo gao zheng liang xie song
tang han feng deng cao peng zeng xiao tian dong pan yuan cai jiang yu du ye cheng wei su lu ding ren shen yao cui zhong tan
fan jin shi liao jia xia fu fang zou xiong bai meng qin qiu hou yin xue yan duan lei long tao mao hao gu gong shao wan qian
dai mo kong xiang chang ling mu ji chu bu ning yun lan hua qing ning jun nie kang huo ouyang nangong shangguan situ murong
dongfang zhuge huangfu ximen linghu yuwen beiming duanmu zhangsun gongsun xuanyuan tuoba baili""".split())
COMMON = set("""he she a an in on long man can ran die ten men hen sun fan run gun king me we be no so go do to hi den pan
lie tie ban bin win tin pin sin chin shin dan ye yang di ke dia ada ini itu bagi lagi pula namun juga saat agar oleh untuk
dengan tetapi bahwa sang dari pada kota benua dunia jiwa naga raja bela dua tiga kuno diri awan racun mutiara tuan nona ibu
ayah kakak adik guru murid sekte klan istana kaisar dewa iblis tanah langit hutan gunung lembah sungai laut pulau desa
kerajaan kekaisaran surga neraka bumi bulan bintang matahari pedang tombak darah tulang api air angin petir es salju emas
perak besi batu giok mutiara naga harimau phoenix singa serigala rubah ular kura burung mulia agung suci""".split())


def is_pinyin(w: str) -> bool:
    w = w.lower()
    n = len(w)

    def rec(i: int, k: int) -> bool:
        if i == n:
            return k >= 1
        if k == 3:
            return False
        return any(w[i:i + size] in SYLLABLES and rec(i + size, k + 1) for size in range(min(6, n - i), 0, -1))

    return rec(0, 0)


def names(text: str | None) -> set[str]:
    out = set()
    if not text:
        return out
    for m in re.finditer(r"\b[A-Z][a-z]+(?:[ -][A-Z][a-z]+){1,2}\b", text):
        ws = re.split(r'[ -]', m.group(0))
        for i in range(len(ws) - 1):
            s, g = ws[i].lower(), ws[i + 1].lower()
            if s in SURNAMES and is_pinyin(g) and g not in COMMON and not (s in COMMON and g in COMMON):
                nm = s + ' ' + g
                if (i + 2 < len(ws) and is_pinyin(ws[i + 2]) and ws[i + 2].lower() not in COMMON
                        and len(g) <= 4 and len(ws[i + 2]) <= 4):
                    nm += ' ' + ws[i + 2].lower()
                out.add(nm)
                break
    return out


# ---- English/Indonesian title tokens

STOP = {'the', 'of', 'a', 'an', 'and', 'to', 'in', 'on', 'for', 'is', 'subtitle', 'indonesia', 'sub', 'indo', 'donghua',
        'svip', 'vip', 'special', 'spesial', 'final', '3d', '2d', 'ai', 'season', 's', 'part', 'multi', 'subtitles', '4k',
        'di', 'dan', 'ke', 'yang', 'eng', 'english', 'anime', 'animation', 'chibi', 'movie', 'film'}
NUM = {'one': '1', 'two': '2', 'three': '3', 'four': '4', 'five': '5'}


def toks(t: str | None) -> list[str]:
    t = html.unescape(t or '').lower().replace('’', "'").replace('‘', "'")
    t = re.sub(r'[\u3400-\u9fff]+', '', t)
    t = re.sub(r"'s\b", '', t).replace("'", '')
    t = re.sub(r'(\d)[.,](\d{3})\b', r'\1\2', t)
    t = re.sub(r'\b(?:one )?hundred thousand\b', '100000', t)
    t = re.sub(r'\bten thousand\b', '10000', t)
    t = re.sub(r'\bseason\s*\d+(\s*(-|and|&)\s*\d+)?|\bs\d{1,2}\b|\b\d+(st|nd|rd|th) season\b|\bmusim \w+'
               r'|\bnianfan(?:\s*\d+)?\b', '', t)
    t = re.sub(r'\b(ii|iii|iv|vi|vii)\b\s*$', '', t.strip())
    t = re.sub(r'[^a-z0-9]+', ' ', t)
    out = []
    for w in t.split():
        w = NUM.get(w, w)
        if w in STOP:
            continue
        if len(w) > 4 and w.endswith('s') and not w.endswith('ss'):
            w = w[:-1]
        out.append(w)
    return out


def title_strings(title: str, alt: str | None) -> list[str]:
    t = html.unescape(title).strip()
    out = [t]
    parts = [t]
    if alt:
        parts += [p.strip() for p in re.split(r'[,;/]', alt)]
    for p in parts:
        if not p or re.search(r'[\u3400-\u9fff]', p) and not re.search(r'[A-Za-z]{3}', p):
            continue
        out.append(p)
        out.extend(m.group(1) for m in re.finditer(r'[\(\[]([^\)\]]+)[\)\]]', p))
        out.append(re.sub(r'[\(\[][^\)\]]*[\)\]]', '', p))
    return out


def variants(strings: list[str]) -> list[list[str]]:
    vs = []
    for s in strings:
        tk = toks(s)
        if tk and tk not in vs:
            vs.append(tk)
    return vs


def initials(strings: list[str]) -> set[str]:
    out = set()
    for s in strings[:3]:
        ws = [w for w in re.findall(r'[a-z0-9]+', s.lower().replace("'", ''))
              if not re.fullmatch(r's?\d+|season|movie', w)]
        for n in range(3, min(7, len(ws)) + 1):
            out.add(''.join(w[0] for w in ws[:n]))
    return out


def acronyms(title: str) -> set[str]:
    t = html.unescape(title)
    caps = t.upper() == t
    return {w.lower() for w in re.findall(r'\b[A-Z]{3,5}\b', t) if not caps or not re.search(r'[AEIOU]', w)}


def heads(strings: list[str]) -> set[str]:
    out = set()
    for s in strings[:1] + [p for p in strings[1:] if len(p) < 60]:
        h = re.split(r'\s*(?::|：| – | - |\(|\[)\s*', s, maxsplit=1)[0]
        tk = toks(h)
        if tk:
            out.add(' '.join(tk))
    return out


def tails(strings: list[str]) -> set[str]:
    out = set()
    for s in strings[:3]:
        m = re.split(r'\s*(?::|：| – )\s*', s, maxsplit=1)
        if len(m) == 2:
            tk = toks(m[1])
            if len(tk) >= 2:
                out.add(' '.join(tk))
    return out


# ---- synopsis text

WORD = re.compile(r'[a-z]+')


def bigrams(text: str | None) -> set[str]:
    ws = WORD.findall((text or '').lower())
    return {a + ' ' + b for a, b in zip(ws, ws[1:])}


# ---- a crawled record to a prepared item

def prepare(rec: dict) -> dict:
    title = html.unescape(rec['title'] or '').strip()
    alt = rec.get('alt')
    strings = title_strings(title, alt)
    cjk = cjk_list(alt, title)
    cjk_clean = {k for k in cjk if not MOTION.search(k)}
    k = kind(title, rec.get('type'), alt)
    named = seasons_from_title(title) or cjk_seasons(cjk)
    seasons = set() if k == 'film' else (named or sequel_number(title))
    date = release_date(rec.get('released'))
    full = [' '.join(v) for v in variants(strings)]
    return {
        **rec,
        'title': title,
        'year': year_of(rec.get('released')),
        'date': date,
        'day': date or iso_day(rec.get('added')),
        'kind': k,
        'seasons': seasons,
        'sequel_only': not named,
        'final': bool(re.search(r'final season', title.lower())),
        'nianfan': not seasons and bool(re.search(r'\bnianfan\b', title.lower())),
        'motion': bool(MOTION.search((alt or '') + title)),
        'variants': variants(strings),
        'squashed': {q for q in (re.sub(r'[^a-z0-9]', '', html.unescape(z).lower()) for z in strings) if len(q) >= 4},
        'initials': initials(strings),
        'acronyms': acronyms(title),
        'cjk': cjk_clean,
        'cjk_base': {b for b in (cjk_base(c) for c in cjk_clean) if len(b) >= 2},
        'names': names(rec.get('synopsis')),
        'bigrams': bigrams(rec.get('synopsis')),
        'heads': heads(strings),
        'tails': tails(strings),
        'full': set(full),
    }
