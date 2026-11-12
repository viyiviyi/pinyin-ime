#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把 tools/dict/domain_words.txt 编译成 assets/domain-words.txt。

为什么要单独出一份，而不是并进 pinyin.dict：

  pinyin.dict 一改，模型的 vocabHash 就对不上了（它是按**单字**词频算的，
  而重建词库会重新截断 6 万条，单字表跟着变），模型当场拒绝加载。
  领域词全部是多字词条，本来就不该碰单字表，所以放到一个独立的 asset 里，
  由输入法启动时注入音节树 —— 词能查到，模型不重训。

输出格式（每行一条，制表符分隔）：
    拼音<TAB>词<TAB>词频

拼音从 Unihan + 多音字表推，和 build_assets.py 用的是同一套读数逻辑。
"""

import io
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import build_assets as ba

OUT = os.path.join(ba.OUT_DIR, 'domain-words.txt')
SOURCE = os.path.join(HERE, 'domain_words.txt')
HAN = re.compile(r'[\u4e00-\u9fff]')


def load_domain_words():
    """读 tools/dict/domain_words.txt，每行 `词<TAB>词频`。"""
    entries = []
    with io.open(SOURCE, encoding='utf-8') as f:
        for line in f:
            line = line.split('#')[0].strip()
            if not line:
                continue
            parts = line.split()
            if len(parts) != 2:
                raise SystemExit('领域词表格式不对（应当是 词<TAB>词频）：' + line)
            word, freq = parts[0], int(parts[1])
            if not (2 <= len(word) <= 8) or not all(HAN.match(c) for c in word):
                raise SystemExit('领域词表里有不该出现的词条：' + line)
            entries.append((word, freq))
    return entries


def main():
    entries = load_domain_words()
    if not entries:
        raise SystemExit('tools/dict/domain_words.txt 是空的或不存在')

    readings, _pinlu = ba.load_readings()
    lines = []
    skipped = []
    for word, freq in entries:
        pinyins = ba.readings_of(word, readings)
        if not pinyins:
            skipped.append(word)
            continue
        # 多音字有多个读音时全写出来：用户按哪个音打都该出这个词。
        for pinyin in pinyins:
            lines.append('%s\t%s\t%d' % (pinyin, word, freq))

    with io.open(OUT, 'w', encoding='utf-8', newline='\n') as f:
        f.write('# 领域词表（由 tools/dict/build_domain_asset.py 生成，别手改）\n')
        f.write('# 格式：拼音<TAB>词<TAB>词频\n')
        for line in lines:
            f.write(line + '\n')

    print('== 领域词注入表 ==')
    print('  词 %d 个，读音条目 %d 条' % (len(entries), len(lines)))
    if skipped:
        print('  查不到注音、跳过：%s' % ' '.join(skipped))
    print('  %s  (%.1f KB)' % (OUT, os.path.getsize(OUT) / 1024.0))


if __name__ == '__main__':
    main()
