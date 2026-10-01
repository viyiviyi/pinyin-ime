#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
下载构建期语料，放到 tools/dict/data/。

这些文件**不打进 APK**：它们是训练内置模型的原料，加工出来的东西才是
app/src/main/assets/。和 cedict.txt.gz / rime-essay.txt 放在一起。

下载三样：
  zhwiki-*.parquet    中文维基百科条目正文（书面的长句）
  tatoeba-cmn.tsv     中文日常短句（口语的短句）
  english-10000.txt   英文高频词表（英文候选那一层用）

为什么要句子语料：这一版的模型是**拼音条件的字级语言模型** ——
P(这个位置是哪个字 | 前面几个字)，中文候选完全靠它定序。没有真实句子，
它就只能从词典词条里学"哪些字凑起来像词"，学不到词序，长句会立刻散架。
（上一版正是如此，README 的「模型的边界」里写着"它学不到词序"。）

用法：
  python tools/dict/fetch_data.py                 # 缺什么下什么
  python tools/dict/fetch_data.py --only english  # 只下英文词表
  python tools/dict/fetch_data.py --force         # 重下
"""
import argparse
import os
import sys
import time
import urllib.error
import urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, 'data')

WIKI_PARQUET = '20231101.zh/train-00002-of-00006.parquet'

# 每个源：目标文件名、URL、说明
SOURCES = {
    'wiki': (
        'zhwiki-20231101-sample.parquet',
        'https://huggingface.co/datasets/wikimedia/wikipedia/resolve/main/' + WIKI_PARQUET,
        '中文维基百科条目正文（六分之一分片，约 12 万条）',
    ),
    'tatoeba': (
        'tatoeba-cmn.tsv.bz2',
        'https://downloads.tatoeba.org/exports/per_language/cmn/cmn_sentences.tsv.bz2',
        'Tatoeba 中文句子（约 40 万句，bz2 压缩）',
    ),
    'english': (
        'english-10000.txt',
        'https://raw.githubusercontent.com/first20hours/google-10000-english/master/google-10000-english.txt',
        '英文最高频的一万个词，按频次降序',
    ),
}

UA = 'pinyin-ime-corpus-fetcher/1.0'


def human(n):
    for unit in ('B', 'KB', 'MB', 'GB'):
        if n < 1024 or unit == 'GB':
            return '%.1f%s' % (n, unit)
        n /= 1024.0


def download(url, dest, force=False):
    """
    下到 dest。已经存在且非空就跳过（--force 除外）。

    先写 .part 再改名：中途断掉不会留下一个半截文件被后面当成完整的用。
    这一点比下载本身重要 —— 半截的 parquet 会让构建脚本报一个看不懂的错。
    """
    if os.path.exists(dest) and os.path.getsize(dest) > 0 and not force:
        print('  已存在，跳过  %s  (%s)' % (os.path.basename(dest), human(os.path.getsize(dest))))
        return False

    tmp = dest + '.part'
    req = urllib.request.Request(url, headers={'User-Agent': UA})
    started = time.time()
    with urllib.request.urlopen(req, timeout=60) as resp:
        total = int(resp.headers.get('Content-Length') or 0)
        os.makedirs(os.path.dirname(dest), exist_ok=True)
        done = 0
        last = 0.0
        with open(tmp, 'wb') as f:
            while True:
                chunk = resp.read(1 << 16)
                if not chunk:
                    break
                f.write(chunk)
                done += len(chunk)
                now = time.time()
                if now - last >= 1.0:
                    last = now
                    if total:
                        sys.stdout.write('\r  %s / %s  (%.0f%%)   ' % (
                            human(done), human(total), done * 100.0 / total))
                    else:
                        sys.stdout.write('\r  %s   ' % human(done))
                    sys.stdout.flush()
    sys.stdout.write('\r  完成 %s，用时 %.0f 秒            \n'
                     % (human(done), time.time() - started))
    os.replace(tmp, dest)
    return True


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--only', choices=sorted(SOURCES), action='append',
                        help='只下这几样，可以重复给')
    parser.add_argument('--force', action='store_true', help='已存在也重下')
    args = parser.parse_args()

    wanted = args.only or sorted(SOURCES)
    os.makedirs(DATA, exist_ok=True)
    for key in wanted:
        name, url, note = SOURCES[key]
        print('== %s：%s' % (key, note))
        print('   %s' % url)
        try:
            download(url, os.path.join(DATA, name), args.force)
        except (urllib.error.URLError, urllib.error.HTTPError, OSError) as e:
            print('   下载失败：%s' % e, file=sys.stderr)
            return 1
    print('\n语料都在 %s' % DATA)
    return 0


if __name__ == '__main__':
    sys.exit(main())
