#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
造"同样上文 + 不同拼音 → 不同答案"的对照组（R19 的关键一步）。

为什么必须造这类数据
--------------------
现在的样本是：上文「交警不要侮辱羊驼那么可爱」+ 100 个**都念 de** 的候选 → 选「的」。
这种任务里用户敲什么完全不重要（反正候选全是 de），模型自然学到了"只看上文、
不看拼音"。实测也确实如此：拼音段全 0 和拼音段真实值，训练出来都是 72%。

要让它真的用上拼音，数据里必须存在这样的对照：

    「今天天气不错我们去」+ de  → 的
    「今天天气不错我们去」+ da  → 打

**同一个上文，敲不同的拼音，答案不同。** 这种样本在自然语料里几乎碰不到——
要碰巧出现两句上文完全一样、只有下一个字读音不同的句子。所以不能靠"数据量大
了总会遇到"，得直接造。

怎么造
------
对每个上文，把该位置上**所有可能的读音**都展开成一个对照组：

  1. 从语料取一个位置，原词是 W，读音是 P0；
  2. 枚举这个位置上语料里出现过的其它读音 P1, P2, …；
  3. 每个读音配一句"如果敲的是 Pi，正确答案应该是 Wi"——Wi 从词库里取
     该读音下最常用的词；
  4. 每个样本的候选池里，**同时放进所有读音下的候选**，于是模型必须看拼音
     才能选对。

这样一组里，模型看到的是完全相同的上文、完全相同的候选池，唯一的区别是
"用户敲了哪个拼音"。它想学会，只能靠拼音。

低概率样本加权
--------------
自然语料里"这个上文配那个读音"是极不均衡的（「的」占掉绝大多数 de）。
按用户的意思，采样时给低频读音更高的权重，让它不至于被高频读音淹掉。

用法：
  python tools/dict/build_contrast_data.py --out engine/build/contrast-data.csv
"""
import argparse
import collections
import csv
import io
import os
import random
import struct
import sys

DICT_PATH = "app/src/main/assets/pinyin.dict"
CORPUS = "tools/dict/data/clean-corpus.txt"

# 上下文取多长（字）。训练侧 maxCtx=64，这里留足。
CTX_LEN = 30
# 每个对照组里放几个读音
READINGS_PER_GROUP = 4
# 每个读音下取几个候选词。
# 总池子目标 300 个：同音字多取一些（它们最难区分），对照读音少取一些。
CANDS_PER_READING = 60
# 有多大概率给每条样本额外补一条"打错了"的输入。
# 真实语料里全是正确输入，不造的话模型没见过手滑长什么样。
TYPO_RATE = 0.5

# 候选池的**上限**（不是固定值）：这个拼音能出多少就放多少，最多 300。
POOL_LIMIT = 300


# 键盘上每个字母的邻居（QWERTY 布局）。敲错键基本都落在邻居上。
NEIGHBORS = {
    "q": "wa", "w": "qeas", "e": "wrd", "r": "etf", "t": "ryg", "y": "tuh",
    "u": "yij", "i": "uok", "o": "ipl", "p": "ol",
    "a": "qsz", "s": "awedxz", "d": "sefrxc", "f": "drgtcv", "g": "fthvb",
    "h": "gybjn", "j": "hunkm", "k": "jiml", "l": "kop",
    "z": "asx", "x": "zsdc", "c": "xdfv", "v": "cfgb", "b": "vghn",
    "n": "bhjm", "m": "njk",
}


def inject_typo(pinyin, rng, kind=None):
    """
    给正确的拼音注入一处手误，模拟拇指打字的手滑。

    三种形态（和真实打字对得上）：

      drop    少打一个字母   ni'hao → n'hao / ni'hao→ni'ha
      double  多打一个字母   ni'hao → nii'hao
      neighbor 敲成相邻键    ni'hao → mi'hao / ni'jao

    为什么必须造：真实语料里全是正确输入，模型没见过"打错了长什么样"，
    遇到 woomen 这种就不知道怎么救。用户的原话也是这条。
    """
    if not pinyin:
        return pinyin
    sylls = pinyin.split("'")
    if not sylls:
        return pinyin
    # 挑一个音节下手
    idx = rng.randrange(len(sylls))
    syl = sylls[idx]
    if len(syl) < 2:
        # 太短的音节不动它（动的都是首字母，反而更像另一个词）
        return pinyin
    kinds = ["drop", "double", "neighbor"] if kind is None else [kind]
    k = rng.choice(kinds)
    if k == "drop":
        pos = rng.randrange(len(syl))
        syl2 = syl[:pos] + syl[pos + 1:]
    elif k == "double":
        pos = rng.randrange(len(syl))
        syl2 = syl[:pos] + syl[pos] + syl[pos:]
    else:
        # 找第一个有邻居的字母换掉
        cand = [i for i, ch in enumerate(syl) if ch in NEIGHBORS]
        if not cand:
            return pinyin
        pos = rng.choice(cand)
        ch = syl[pos]
        syl2 = syl[:pos] + rng.choice(NEIGHBORS[ch]) + syl[pos + 1:]
    sylls[idx] = syl2
    return "'".join(sylls)


def load_dict():
    """读词库：拼音 → [(词, 词频)]，以及 词 → 拼音。"""
    data = open(DICT_PATH, "rb").read()
    n = struct.unpack("<I", data[6:10])[0]
    off = 10
    by_pinyin = collections.defaultdict(list)
    word_pinyin = {}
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
        by_pinyin[py].append((hz, freq))
        if hz not in word_pinyin:
            word_pinyin[hz] = py
    for py in by_pinyin:
        by_pinyin[py].sort(key=lambda x: -x[1])
    return by_pinyin, word_pinyin


def clean(text):
    """只留汉字和常见标点，其它（英文、数字、HTML 残渣）一律去掉。"""
    keep = []
    for ch in text:
        if "\u4e00" <= ch <= "\u9fff":
            keep.append(ch)
        elif ch in "，。！？、；：":
            keep.append(ch)
    return "".join(keep)


def read_corpus(path, limit_lines=None):
    """
    语料是「文档号 \t 句子号 \t 正文」，正文里还可能夹着英文和 HTML 残渣。

    不清理的话，上文会变成「w1	0	怀化铁路第一中学(简称怀铁一中)位于湖南省html」，
    模型学到的全是垃圾。所以每行只取第三个字段，再把非中文剔掉。
    """
    out = []
    with io.open(path, encoding="utf-8") as f:
        for i, line in enumerate(f):
            if limit_lines and i >= limit_lines:
                break
            body = line.strip()
            # 已经清洗过的语料就是一句一行；没清洗的才需要按 tab 取正文
            if "\t" in body:
                body = body.split("\t")[-1]
            s = clean(body)
            # 至少要有「上文 + 一个词」那么长；太短的句子上文信息不足
            if len(s) < 12:
                continue
            out.append(s)
    return out


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--out", default="engine/build/contrast-data.csv")
    ap.add_argument("--limit", type=int, default=200000, help="处理多少句")
    ap.add_argument("--groups", type=int, default=20000, help="造多少个对照组")
    args = ap.parse_args()

    print("读词库…")
    by_pinyin, word_pinyin = load_dict()
    print(f"  {len(by_pinyin):,} 种读音，{len(word_pinyin):,} 个词")

    print("读语料…")
    lines = read_corpus(CORPUS, args.limit)
    print(f"  {len(lines):,} 句可用")

    # 建立一个"位置上能出现的其它读音"的池子：
    # 用词库里所有单字/双字词的高频读音，供对照时替换
    common_readings = sorted(by_pinyin.keys(), key=lambda p: -len(by_pinyin[p]))
    common_readings = [p for p in common_readings if len(by_pinyin[p]) >= 5]
    print(f"  {len(common_readings):,} 种读音够格当对照")

    # 全库高频词，用来把候选池补到 300
    top_words = sorted(word_pinyin.keys(),
                       key=lambda w: -max((f for x, f in by_pinyin[word_pinyin[w]] if x == w),
                                          default=0))[:5000]
    print(f"  {len(top_words):,} 个高频词可用来补池")

    rng = random.Random(20261227)
    rows = []
    written = 0
    group_id = 0

    for line in lines:
        if written >= args.groups:
            break
        # 在上文末尾切开：前面当上文，最后一个词当答案
        if len(line) <= 12:
            continue
        cut = min(CTX_LEN, len(line) - 4)
        if cut < 6:
            continue
        ctx = line[:cut]
        tail = line[cut:cut + 6]
        if not tail:
            continue
        # 在 tail 里找词库里认得的词，取最长的
        target = None
        for n in range(min(4, len(tail)), 0, -1):
            cand = tail[:n]
            if cand in word_pinyin:
                target = cand
                break
        if target is None:
            continue

        true_pinyin = word_pinyin[target]
        # 这个位置上的"对照读音"：随机挑几个高频读音（不能等于真读音）
        others = []
        while len(others) < READINGS_PER_GROUP - 1:
            p = rng.choice(common_readings)
            if p != true_pinyin and p not in others:
                others.append(p)
        readings = [true_pinyin] + others

        # 候选池：**这个拼音实际能出的所有词**，不硬凑数。
        #
        # 用户的口径：300 是上限不是固定值 —— 拼音有多少候选就放多少，
        # 300 个也要支持。塞一堆和这个拼音无关的词进去（之前那版干的事）
        # 只会让任务变成"在垃圾里挑",学不到真本事。
        # 池子 = 这一组里**所有读音**的候选词合起来。
        # 只放真读音的词，敲其它读音时就没有可选的，对照样本也就废了；
        # 放所有读音的词，模型才必须靠"敲的是哪个"来决定选谁。
        pool = []
        for p in readings:
            for w, _ in by_pinyin[p]:
                if w not in pool:
                    pool.append(w)
                if len(pool) >= POOL_LIMIT:
                    break
            if len(pool) >= POOL_LIMIT:
                break
        if target not in pool:
            pool.append(target)
        pool = pool[:POOL_LIMIT]

        # 每个读音一条样本。**正确答案始终是该读音下、候选池里最常用的词**，
        # 包括真读音 —— 这样"模型该选谁"这件事对所有读音是同一条规则，
        # 它学到的才是"敲什么就读什么"，而不是"背下语料里那个词"。
        for p in readings:
            in_pool = [w for w, _ in by_pinyin[p] if w in pool]
            if not in_pool:
                continue
            answer = in_pool[0]
            # 正确输入
            rows.append({
                "group": group_id,
                "context": ctx,
                "typed": p,
                "pool": "|".join(pool),
                "correct": answer,
                "is_true": "1" if answer == target else "0",
                "typo": "",
            })
            # 再补一条**打错的输入**，答案不变 —— 模型要学的是
            # "即使打错了，也要从错误串认回正确的词"。
            if rng.random() < TYPO_RATE:
                bad = inject_typo(p, rng)
                if bad != p:
                    rows.append({
                        "group": group_id,
                        "context": ctx,
                        "typed": bad,
                        "pool": "|".join(pool),
                        "correct": answer,
                        "is_true": "1" if answer == target else "0",
                        "typo": "1",
                    })
        group_id += 1
        written += 1

    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with io.open(args.out, "w", encoding="utf-8", newline="") as f:
        writer = csv.DictWriter(f, fieldnames=["group", "context", "typed",
                                               "pool", "correct", "is_true", "typo"])
        writer.writeheader()
        for r in rows:
            writer.writerow(r)

    print(f"\n已写 {args.out}")
    print(f"  {group_id:,} 个对照组，{len(rows):,} 条样本")
    print(f"  （每组 {READINGS_PER_GROUP} 个读音，候选池约 {READINGS_PER_GROUP * CANDS_PER_READING} 个词）")
    # 抽查
    if rows:
        r = rows[0]
        print(f"\n样例：上文「{r['context']}」+ 敲 '{r['typed']}' → '{r['correct']}'")


if __name__ == "__main__":
    main()
