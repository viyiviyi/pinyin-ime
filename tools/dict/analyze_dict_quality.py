#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
词库质量诊断：pinyin.dict 里的多字条目都是些什么。

要回答的问题（用户报的"词库里面有很多不是词的字组合"）：
  · 词库里的多字条目，有多少是 CC-CEDICT 里真有的词，有多少是构建时从
    rime 词频表补进来的（RIME_ONLY_MIN 那一路，拼音还是从单字推的）；
  · 这些补进来的条目长什么样、词频多高；
  · 在词库按词频排名里，前 N 名有多少条属于哪一类。

只读，不写词库。产出：engine/build/dict-quality-report.txt
"""

import gzip
import io
import os
import re
import struct
import sys
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)
import build_assets as ba  # noqa: E402  复用它的 Syllables / CEDICT 解析

DICT = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.dict')
OUT = os.path.join(ROOT, 'engine', 'build', 'dict-quality-report.txt')
HAN = re.compile(r'[\u4e00-\u9fff]')


def load_dict(path):
    """读 PYD1 二进制，返回 [(pinyin, word, freq), ...]。"""
    with io.open(path, 'rb') as f:
        data = f.read()
    if data[:4] != b'PYD1':
        raise SystemExit('词库文件标识不符：%r' % data[:4])
    pos = 6
    count = struct.unpack_from('<I', data, pos)[0]
    pos += 4
    rows = []
    for _ in range(count):
        plen = struct.unpack_from('<H', data, pos)[0]
        pos += 2
        pinyin = data[pos:pos + plen].decode('ascii')
        pos += plen
        hlen = data[pos]
        pos += 1
        word = data[pos:pos + hlen].decode('utf-8')
        pos += hlen
        freq = struct.unpack_from('<I', data, pos)[0]
        pos += 4
        rows.append((pinyin, word, freq))
    return rows


def main():
    rows = load_dict(DICT)
    print('词库条目：%d' % len(rows))

    print('载入 CC-CEDICT …')
    cedict, trad2simp, _, _, _ = ba.load_cedict()
    print('CEDICT 简体词条：%d' % len(cedict))
    print('载入 rime 词频表 …')
    essay_raw = ba.load_essay_freq()
    essay = {}
    for word, value in essay_raw.items():
        simp = ba.to_simplified(word, trad2simp)
        if value > essay.get(simp, -1):
            essay[simp] = value
    print('rime 词频表（转简体）：%d' % len(essay))

    core_words = set(ba.load_core_words())

    # 每条多字条目归一个来源
    source_of = {}
    for pinyin, word, freq in rows:
        if len(word) < 2:
            continue
        if word in cedict:
            source_of[word] = 'cedict'
        elif word in core_words:
            source_of[word] = 'core'
        elif word in essay:
            source_of[word] = 'rime-only'
        else:
            source_of[word] = 'nowhere'

    words = []
    seen = set()
    for pinyin, word, freq in rows:
        if len(word) < 2 or word in seen:
            continue
        seen.add(word)
        words.append((freq, word, source_of.get(word, 'nowhere')))
    words.sort(reverse=True)

    counts = Counter(source for _, _, source in words)
    report = []
    report.append('词库质量诊断\n')
    report.append('============\n\n')
    report.append('多字条目去重后共 %d 条：\n' % len(words))
    label = {
        'cedict': 'CC-CEDICT 词典词条',
        'core': '人工核心词表',
        'rime-only': '构建时从 rime 词频表补进来（拼音由单字推）',
        'nowhere': '两边都查不到（不该出现）',
    }
    for key in ('cedict', 'core', 'rime-only', 'nowhere'):
        n = counts.get(key, 0)
        report.append('  %-40s %6d  (%.1f%%)\n'
                      % (label[key], n, 100.0 * n / max(1, len(words))))
    report.append('\n')

    report.append('按词频排前 300 名里，各来源占多少：\n')
    top = words[:300]
    top_counts = Counter(source for _, _, source in top)
    for key in ('cedict', 'core', 'rime-only', 'nowhere'):
        n = top_counts.get(key, 0)
        report.append('  %-40s %6d\n' % (label[key], n))
    report.append('\n')

    report.append('“只有 rime 词频表收录”的条目里，词频最高的 150 条：\n')
    rime_only = [(f, w) for f, w, s in words if s == 'rime-only']
    for i in range(0, min(150, len(rime_only)), 6):
        chunk = rime_only[i:i + 6]
        report.append('  ' + '  '.join('%s(%d)' % (w, f) for f, w in chunk) + '\n')
    report.append('\n')

    report.append('“只有 rime 词频表收录”的条目里，二字词与三字词各 120 条（按词频）：\n')
    for length in (2, 3):
        picked = [(f, w) for f, w in rime_only if len(w) == length][:120]
        report.append('  %d 字词 %d 条：\n' % (length, len(picked)))
        for i in range(0, len(picked), 8):
            chunk = picked[i:i + 8]
            report.append('    ' + ' '.join(w for _, w in chunk) + '\n')
    report.append('\n')

    # 词频排名垫底那一段：截断线附近的条目长什么样
    report.append('词频排名最后 200 条里各来源（截断线附近）：\n')
    tail = words[-200:]
    tail_counts = Counter(source for _, _, source in tail)
    for key in ('cedict', 'core', 'rime-only', 'nowhere'):
        report.append('  %-40s %6d\n' % (label[key], tail_counts.get(key, 0)))
    report.append('\n  样例：\n')
    for i in range(0, 200, 8):
        report.append('    ' + ' '.join(w for _, w, _ in tail[i:i + 8]) + '\n')

    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with io.open(OUT, 'w', encoding='utf-8') as f:
        f.write(''.join(report))
    print('报告：%s' % OUT)


if __name__ == '__main__':
    main()
