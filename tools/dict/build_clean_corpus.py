#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把手上所有语料清洗成统一的"一句一行"中文文本。

为什么要清洗
------------
原始数据里混着英文、数字、HTML 残渣、拼音标注、重复句子。直接拿去训练，
模型学到的是"下一句接什么垃圾"，而且重复句子会把分布压偏（同一句出现一万次，
它就显得特别"常见"）。

清洗规则
--------
1. **只留汉字和常见中文标点**：英文、数字、符号一律去掉。输入法是中文输入，
   这些字符不在字表里，留着只会变成 UNK。
2. **按句子切开**：长段落按 。！？； 切，一句一行。
3. **长度过滤**：少于 6 个字的不要（上下文不够），多于 200 字的切段。
4. **去重**：完全相同的句子只留一次。语料里重复率很高（尤其是对话语料）。
5. **去掉含大量连续英文/数字的句子**：那种句子清洗后只剩几个字，是噪声。

输出
----
  tools/dict/data/clean-corpus.txt   一句一行，按来源分组排列

用法：
  python tools/dict/build_clean_corpus.py
"""
import argparse
import io
import os
import re
import sys
from collections import Counter

DATA = "tools/dict/data"
OUT = f"{DATA}/clean-corpus.txt"

# 句子结束符：按这些切开
SENT_SPLIT = re.compile(r"[。！？；\n]+")
# 只保留汉字和这几种中文标点（标点留着，模型能学会断句）
KEEP_RE = re.compile(r"[^\u4e00-\u9fff，、：]")

MIN_LEN = 6
MAX_LEN = 200


def looks_glued(sentence):
    """
    去掉英文和数字之后，会不会把本来断开的两截粘在一起？

    例：「所以是入境日期加也就是说最多可以待八天…如」——原文里「加」和「如」
    之间可能夹着英文或数字，剔掉之后就成了一个语义不通的长串。
    判据：一段话里连续 20 个字没有任何标点，多半就是粘出来的。
    """
    run = 0
    for ch in sentence:
        if ch in "，、：":
            run = 0
        else:
            run += 1
            if run > 20:
                return True
    return False


def clean_line(text):
    """一行原始文本 → 若干干净的句子。"""
    out = []
    for part in SENT_SPLIT.split(text):
        s = KEEP_RE.sub("", part)
        s = s.strip("，、：")
        if len(s) < MIN_LEN:
            continue
        if len(s) > MAX_LEN:
            # 太长就按逗号再切一段，别整句丢掉
            for sub in s.split("，"):
                sub = sub.strip()
                if MIN_LEN <= len(sub) <= MAX_LEN and not looks_glued(sub):
                    out.append(sub)
            continue
        if looks_glued(s):
            continue
        out.append(s)
    return out


def read_tab_corpus(path, body_field=-1):
    """「编号 \\t 序号 \\t 正文」这种格式，正文固定是最后一个字段。"""
    with io.open(path, encoding="utf-8", errors="ignore") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            if len(parts) < 2:
                continue
            yield parts[body_field]


def read_wiki(path):
    """维基 parquet：取 text 字段，按句切。"""
    try:
        import pyarrow.parquet as pq
    except ImportError:
        print("  （没有 pyarrow，跳过维基）")
        return
    table = pq.read_table(path, columns=["text"])
    for chunk in table.column("text").to_pylist():
        if not chunk:
            continue
        yield chunk


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=OUT)
    ap.add_argument("--no-wiki", action="store_true", help="跳过维基（较慢）")
    args = ap.parse_args()

    seen = set()
    total = 0
    kept = 0
    stats = Counter()

    sources = [
        ("对话语料", f"{DATA}/dialogue-corpus.txt", read_tab_corpus),
        ("混合语料", f"{DATA}/corpus-mixed.txt", read_tab_corpus),
        ("混合对话", f"{DATA}/corpus-mixed-dialogue.txt", read_tab_corpus),
    ]
    if not args.no_wiki:
        sources.append(("维基", f"{DATA}/zhwiki-20231101-sample.parquet", read_wiki))

    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with io.open(args.out, "w", encoding="utf-8") as out:
        for name, path, reader in sources:
            if not os.path.exists(path):
                print(f"  跳过 {name}（文件不在）")
                continue
            print(f"处理 {name}…")
            n_this = 0
            for raw in reader(path):
                total += 1
                for sentence in clean_line(raw):
                    if sentence in seen:
                        stats["重复"] += 1
                        continue
                    seen.add(sentence)
                    out.write(sentence + "\n")
                    kept += 1
                    n_this += 1
            print(f"  {name}：留下 {n_this:,} 句")
            stats[name] = n_this

    size = os.path.getsize(args.out)
    print(f"\n已写 {args.out}（{size/1048576:.1f} MB）")
    print(f"  读过 {total:,} 段，留下 {kept:,} 句，去重掉 {stats['重复']:,} 句")


if __name__ == "__main__":
    main()
