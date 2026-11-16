#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
量多音字的缺口：语料里有多少位置是"孤立单字、而且这个字有多个读音"。

做语料时 syllables_of 是贪心最长匹配，能匹配到词就用词库里的词读音（多音字
在词里读什么音是定死的，这部分没问题）；只有孤立单字才退回到"这个字词频
最高的那个读音"。所以缺口只在这种位置。

这些位置的读音一旦标错，模型就被教成"这个字读 x"，而真实语境里它读 y，
属于训练标签本身错了，比模型弱更麻烦。
"""
import argparse
import io
import os
import sys
from collections import Counter

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--corpus', default=pp.DEFAULT_CORPUS)
    parser.add_argument('--docs', type=int, default=2000)
    parser.add_argument('--max-word', type=int, default=6)
    parser.add_argument('--out', default='engine/build/polyphone-gap.txt')
    args = parser.parse_args()

    words = pp.read_dict(pp.DICT_PATH)
    # 每个字有几种读音
    readings = {}
    for pinyin, word, _freq in words:
        if len(word) != 1:
            continue
        readings.setdefault(word, set()).add(pinyin)
    # 主音：词频最高那条
    char_pinyin = pp.char_readings(words)
    word_pinyin = pp.build_word_pinyin(words)
    poly = {ch: rs for ch, rs in readings.items() if len(rs) > 1}
    print('字表里有读音的单字 %d，其中多音字 %d' % (len(readings), len(poly)))

    total_syl = 0
    from_word = 0
    isolated = 0
    isolated_poly = 0
    poly_examples = Counter()

    doc_no = 0
    prev = None
    with io.open(args.corpus, encoding='utf-8') as f:
        for line in f:
            parts = line.rstrip('\n').split('\t')
            if len(parts) != 3:
                continue
            doc, _s, text = parts
            if doc != prev:
                prev = doc
                doc_no += 1
                if doc_no > args.docs:
                    break
            text = ''.join(c for c in text if '\u4e00' <= c <= '\u9fa5')
            if len(text) < 2:
                continue
            i = 0
            n = len(text)
            while i < n:
                hit = None
                for length in range(min(args.max_word, n - i), 1, -1):
                    piece = text[i:i + length]
                    if piece in word_pinyin:
                        hit = (word_pinyin[piece], piece)
                        i += length
                        break
                if hit is None:
                    ch = text[i]
                    pinyin = char_pinyin.get(ch)
                    i += 1
                    if pinyin is None:
                        continue
                    total_syl += 1
                    isolated += 1
                    if ch in poly:
                        isolated_poly += 1
                        poly_examples[ch] += 1
                    continue
                total_syl += len(hit[0].split('\''))

    lines = []
    lines.append('多音字缺口')
    lines.append('=' * 20)
    lines.append('')
    lines.append('语料：前 %d 篇文档' % args.docs)
    lines.append('音节总数：%d' % total_syl)
    lines.append('从词读音拿到的音节：%d（%.1f%%）'
                 % (total_syl - isolated, 100.0 * (total_syl - isolated) / max(1, total_syl)))
    lines.append('孤立单字：%d（%.1f%%）'
                 % (isolated, 100.0 * isolated / max(1, total_syl)))
    lines.append('孤立单字里是多音字的：%d（占全部音节 %.2f%%）'
                 % (isolated_poly, 100.0 * isolated_poly / max(1, total_syl)))
    lines.append('')
    lines.append('出现最多的孤立多音字：')
    for ch, count in poly_examples.most_common(20):
        lines.append('  %s  %d 次   读音：%s'
                     % (ch, count, '/'.join(sorted(poly[ch]))))
    text = '\n'.join(lines)
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    io.open(args.out, 'w', encoding='utf-8', newline='\n').write(text)
    print(text)


if __name__ == '__main__':
    main()
