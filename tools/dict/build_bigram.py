#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
从语料统计"文字链"：每个字后面最常接哪几个字。

用户的原话是「从数据集里面取一个每个字可能出现的下一个字记录下来，有标点符号
隔开的不记」。所以这里按标点切段，只在段内统计相邻的两个汉字；标点、字母、
数字都当作断点 —— 跨过它们的两条字不算一条链。

产物：
  app/src/main/assets/bigram.model   —— 给 Java 读的紧凑版
  engine/build/bigram-report.txt     —— 人看的抽样（前几个字的后继）

格式（小端，全部是 int16）：
  magic 'BGRM' (4) | version=1 (u16) | chars (i32) | 每个字: 后继数 (u16) + 后继 × (i16 id, i16 logP×1000)
其中 logP 是 log(该后继次数 / 该字总次数)，乘 1000 取整（int16 够放 -30000..0）。
"""
import argparse
import io
import math
import os
import re
import struct
import sys
import time
from collections import Counter, defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp
import train_reranker as tr

# 和 build_corpus.py 的 KEEP_PUNCT 一致：这些都要当断点
PUNCT = set(" ，。！？；：、（）《》“”‘’—…·【】,.!?;:()\"'-/`\n\r\t")
MAX_SUCCESSORS = 32


def java_punct():
    """从 Vocabulary.java 里读 PUNCT 字面量（按 Java 转义规则解）。

    <p>不能直接用 pp.load_config 读到的那个：它的正则不处理 `\\"`，会在引号处
    截断，丢掉最后 10 个标点。模型文件是按完整 40 个标点导出的，文字链必须和
    模型用同一份词表，否则 id 会整体错位。
    """
    src = io.open(os.path.join(ROOT, 'engine', 'src', 'main', 'java', 'com', 'dsh',
                               'pinyin', 'engine', 'Vocabulary.java'),
                  encoding='utf-8').read()
    m = re.search(r'public static final String PUNCT = "(.*?)";', src, re.S)
    if not m:
        raise SystemExit('Vocabulary 里找不到 PUNCT')
    raw = m.group(1)
    out = []
    i = 0
    while i < len(raw):
        c = raw[i]
        if c == '\\' and i + 1 < len(raw):
            out.append(raw[i + 1])
            i += 2
        else:
            out.append(c)
            i += 1
    return ''.join(out)


def java_tokens(words, cfg):
    """与 Java 的 Vocabulary.build 逐字节一致的 token 表（含 40 个标点）。"""
    letters = cfg['LETTERS']
    digits = cfg['DIGITS']
    punct = java_punct()
    freq = {}
    for _pinyin, word, f in words:
        single = len(word) == 1
        for ch in word:
            if not is_han(ch):
                continue
            value = f if single else 0
            old = freq.get(ch)
            if old is None or value > old:
                freq[ch] = value
    ranked = sorted(freq.items(), key=lambda kv: (-kv[1], kv[0]))
    room = cfg['CHARS'] - 1 - len(letters) - len(digits) - len(punct)
    tokens = [ch for ch, _ in ranked[:room]]
    tokens += list(letters) + list(digits) + list(punct)
    while len(tokens) < cfg['CHARS'] - 1:
        tokens.append('\ue000' + str(len(tokens)))
    return tokens


def is_han(ch):
    return '\u4e00' <= ch <= '\u9fff'


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--corpus', default='tools/dict/data/corpus-mixed.txt')
    parser.add_argument('--out', default='app/src/main/assets/bigram.model')
    parser.add_argument('--report', default='engine/build/bigram-report.txt')
    args = parser.parse_args()

    started = time.time()
    counts = defaultdict(Counter)
    pairs = 0
    lines = 0
    with io.open(os.path.join(ROOT, args.corpus), encoding='utf-8', errors='ignore') as f:
        for line in f:
            lines += 1
            prev = None
            for ch in line:
                if not is_han(ch):
                    prev = None
                    continue
                if prev is not None:
                    counts[prev][ch] += 1
                    pairs += 1
                prev = ch
    print('  读了 %d 行，%d 条字链，%d 个字' % (lines, pairs, len(counts)))

    words = pp.read_dict(tr.DICT_PATH)
    cfg = pp.load_config(words)
    tokens = java_tokens(words, cfg)
    ids = {t: i for i, t in enumerate(tokens)}
    chars = len(tokens) + 1  # 多一行给 UNKNOWN

    table = []
    for token in tokens:
        counter = counts.get(token)
        if not counter:
            table.append([])
            continue
        total = float(sum(counter.values()))
        top = counter.most_common(MAX_SUCCESSORS)
        table.append([(ids.get(ch, len(tokens)), math.log(c / total))
                      for ch, c in top if ch in ids])
    while len(table) < chars:
        table.append([])

    os.makedirs(os.path.dirname(os.path.join(ROOT, args.out)), exist_ok=True)
    with io.open(os.path.join(ROOT, args.out), 'wb') as f:
        f.write(b'BGRM')
        f.write(struct.pack('<H', 1))
        f.write(struct.pack('<i', chars))
        for successors in table:
            f.write(struct.pack('<H', len(successors)))
            for token, logp in successors:
                quantized = max(-30000, min(0, int(round(logp * 1000))))
                f.write(struct.pack('<hh', token, quantized))

    report = ['文字链抽样（每个字后面最常接的字）\n', '=' * 40 + '\n']
    for sample in ['会', '议', '回', '忆', '苹', '平', '果', '过', '的', '我', '是', '在']:
        counter = counts.get(sample)
        if not counter:
            report.append('%s：没有记录\n' % sample)
            continue
        total = float(sum(counter.values()))
        top = counter.most_common(8)
        report.append('%s（共 %d 次）：%s\n' % (
            sample, total, '  '.join('%s %.3f' % (ch, c / total) for ch, c in top)))
    report.append('\n字链总数 %d，字数 %d，文件 %.1f KB\n'
                  % (pairs, len(counts),
                     os.path.getsize(os.path.join(ROOT, args.out)) / 1024.0))
    io.open(os.path.join(ROOT, args.report), 'w', encoding='utf-8').write(''.join(report))
    print('  写出 %s（%.1f KB），用时 %.1f 秒'
          % (args.out, os.path.getsize(os.path.join(ROOT, args.out)) / 1024.0,
             time.time() - started))


if __name__ == '__main__':
    main()
