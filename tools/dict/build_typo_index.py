#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
给词库生成"错误拼音 → 词"的索引（R20）。

解决什么
--------
用户只打首字母时（`yg` 想要「一个」），如果把 `y` 敲成 `u`，得到 `ug`。
原来的匹配是逐个首字母严格比对，错一个就彻底找不到 —— 实测召回 **0/300**，
等于简拼这一路完全没有纠错。

为什么用索引而不是让模型学
--------------------------
用户的原话：给词表生成错误拼音的索引，"比一个模型的参数数据量更少、
计算量也更少"。确实如此：

  查询是 O(1) 哈希查表，不是搜索，也不需要任何矩阵运算
  68.7 万个键，压完只有几 MB，比打分器模型（3.3MB）大不了多少

**收录哪些**（用户圈定的范围，别自作主张扩大）：

  1. 全打首字母时错一个键      `yg` → `ug` / `tg` / `hg` …
  2. 两字母音节内错一个键       `ni` → `mi` / `nu`（`bi'ru` → `mi'ru`）

**不收录**：

  - 多打一个字母 —— 用户的判断是"人不可能会多打"
  - 少打一个字母 —— 那本来就是模糊查找在做的事
  - 三字母以上音节的替换 —— 仍走原来的容错切分方案
  - 平翘舌、前后鼻音 —— 已有单独的模糊音纠错

输出格式（大端）
----------------
  'TYP1'
  short  版本 = 1
  int    键数 K
  int    词表大小 W，随后 W 个 int 是词在词库里的下标（按词频降序排好）
  每个键：
     byte  键长（字节数）
     bytes 键（ASCII，全拼不带撇号；简拼就是字母串）
     int   词个数 n
     n × int  词下标

为什么词只存下标：72,817 个词的字面量重复存一遍要多好几 MB，
用下标指向词库原表，几十 KB 就够。
"""
import argparse
import io
import os
import struct
import sys
from collections import defaultdict

DICT_PATH = "app/src/main/assets/pinyin.dict"
OUT = "app/src/main/assets/typo-index.bin"

# QWERTY 键盘上每个字母的邻居。和 Java 侧 MatchFeatures / PinyinTrie 用的是
# 同一套关系 —— 换一处就得三处一起改，否则训练和推理对不上。
NEIGHBORS = {
    "q": "wa", "w": "qes", "e": "wrd", "r": "etf", "t": "ryg", "y": "tuh",
    "u": "yij", "i": "uok", "o": "ipl", "p": "ol",
    "a": "qsz", "s": "awedxz", "d": "sefrxc", "f": "drgtcv", "g": "fthvb",
    "h": "gybjn", "j": "hunkm", "k": "jiml", "l": "kop",
    "z": "asx", "x": "zsdc", "c": "xdfv", "v": "cfgb", "b": "vghn",
    "n": "bhjm", "m": "njk",
}


def load_words():
    """读词库，返回 [(词, 拼音, 词频)]，按词频降序。"""
    data = open(DICT_PATH, "rb").read()
    n = struct.unpack("<I", data[6:10])[0]
    off = 10
    words = []
    for _ in range(n):
        pl = struct.unpack("<H", data[off:off + 2])[0]
        off += 2
        py = data[off:off + pl].decode("ascii")
        off += pl
        hl = data[off]
        off += 1
        hz = data[off:off + hl].decode("utf-8")
        off += hl
        freq = struct.unpack("<i", data[off:off + 4])[0]
        off += 4
        words.append((hz, py, freq))
    words.sort(key=lambda x: -x[2])
    return words


def build(words):
    """
    造索引。返回 {错误串: [词下标…]}。

    只收两种变体（见文件头的说明）。
    """
    index = defaultdict(set)
    for idx, (hz, py, _freq) in enumerate(words):
        syls = [s for s in py.split("'") if s]
        if not syls:
            continue

        # 0) 正确的全简拼也收进来：索引要能独立回答"yg 对应哪些词"，
        #    否则查表这条路只能纠错、不能当正常简拼用。
        initials = "".join(s[0] for s in syls)
        index[initials].add(idx)

        # 1) 全打首字母：每个位置换成邻居键
        for i, ch in enumerate(initials):
            for nb in NEIGHBORS.get(ch, ""):
                index[initials[:i] + nb + initials[i + 1:]].add(idx)

        # 2) 两字母音节：音节内任一字母换成邻居键。
        #    两个写法都收：带撇号的（全拼）和不带的（用户很少敲撇号）
        for k, s in enumerate(syls):
            if len(s) != 2:
                continue
            for i, ch in enumerate(s):
                for nb in NEIGHBORS.get(ch, ""):
                    bad = s[:i] + nb + s[i + 1:]
                    merged = syls[:k] + [bad] + syls[k + 1:]
                    index["'".join(merged)].add(idx)
                    index["".join(merged)].add(idx)
    return index


def write_bin(words, index, path):
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with open(path, "wb") as f:
        f.write(b"TYP1")
        f.write(struct.pack(">h", 1))
        f.write(struct.pack(">i", len(index)))
        f.write(struct.pack(">i", len(words)))
        # 词下标表：就是词库顺序（已按词频降序）
        for i in range(len(words)):
            f.write(struct.pack(">i", i))
        for key in sorted(index):
            kb = key.encode("ascii")
            if len(kb) > 255:
                continue
            members = sorted(index[key])
            f.write(struct.pack(">B", len(kb)))
            f.write(kb)
            f.write(struct.pack(">i", len(members)))
            for m in members:
                f.write(struct.pack(">i", m))


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default=OUT)
    args = ap.parse_args()

    print("读词库…")
    words = load_words()
    print(f"  {len(words):,} 个词")

    print("造索引…")
    index = build(words)
    entries = sum(len(v) for v in index.values())
    print(f"  {len(index):,} 个键，{entries:,} 条", end="")
    print(f"（每键平均 {entries/len(index):.2f} 个词）")

    write_bin(words, index, args.out)
    size = os.path.getsize(args.out)
    print(f"\n已写 {args.out}（{size/1048576:.2f} MB）")

    # 抽查：简拼错一个键
    probe = "ug"
    if probe in index:
        names = [words[i][0] for i in sorted(index[probe])[:5]]
        print(f"  样例：敲 '{probe}' → {names}")


if __name__ == "__main__":
    main()
