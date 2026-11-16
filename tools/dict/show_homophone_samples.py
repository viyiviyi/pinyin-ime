#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""抽查同音字探针的样本：这些位置的上下文到底能不能确定该用哪个字。"""
import argparse
import io
import os
import sys
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import pretrain_pinyin as pp


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--corpus', default=pp.DEFAULT_CORPUS)
    parser.add_argument('--docs', type=int, default=3000)
    parser.add_argument('--show', type=int, default=40)
    parser.add_argument('--context-chars', type=int, default=12)
    args = parser.parse_args()

    words = pp.read_dict(pp.DICT_PATH)
    char_pinyin = pp.char_readings(words)
    word_pinyin = pp.build_word_pinyin(words)
    readings = {}
    for pinyin, word, _freq in words:
        if len(word) != 1:
            continue
        readings.setdefault(word, set()).add(pinyin)

    pool = defaultdict(lambda: defaultdict(list))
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
            if not (2 <= len(text) <= 15):
                continue
            pairs = pp.syllables_of(text, word_pinyin, char_pinyin)
            if pairs is None:
                continue
            for at, (pinyin, ch) in enumerate(pairs):
                ctx = ''.join(c for _p, c in pairs[max(0, at - args.context_chars):at])
                if len(ctx) < 4:
                    continue
                pool[pinyin][ch].append((ctx, at))

    # 挑"同一个音节下至少有 3 个不同字"的那些，每个字给两例
    shown = 0
    for pinyin, by_char in sorted(pool.items()):
        if len(by_char) < 3:
            continue
        if shown >= args.show:
            break
        print('音节 %s  同音字 %d 种：%s'
              % (pinyin, len(by_char), ' '.join(sorted(by_char))))
        for ch, items in by_char.items():
            for ctx, at in items[:2]:
                print('   %-12s 在位置 %d 取「%s」' % (ctx + '_', at, ch))
        print()
        shown += 1


if __name__ == '__main__':
    main()
