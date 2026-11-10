"""把对话语料按比例混进原语料，生成训练用的合并语料（第二版）。

第一版的两个问题：
  1. 对话占 43.7%，把原语料那种完整长句的连贯性稀释了。
  2. 原语料自己混着网页按钮文字（`vlog`、`logout`、`photo`、`logo`、`print`），
     这些和对话无关，但重训时一样喂进模型 —— 这次一起过滤掉。

比例目标：对话占三成左右，既补上口语，又不让模型变成"只会说微博"。
"""
import collections
import os
import re
import random

ORIGINAL = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\data\corpus-mixed.txt"
DIALOGUE = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\data\dialogue-corpus.txt"
OUT = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\data\corpus-mixed-dialogue.txt"

# 每个来源最多收多少字（0 表示全收）
# 用户问「为什么知道问题却不解决，给半成品」之后，这里不再截断对话语料。
# 上一次失败的教训是数据量不够（清洗后总量反而比旧模型还少），这次全量收。
# 用户问「为什么知道问题却不解决，给半成品」之后，这里不再按旧值截断。
# 全收会变成 91.5% 对话（1.99 亿字），模型会退化成"只会说微博"；
# 截到六成左右，书面语那一路仍然占四成。
# 77.5% 对话那版的代价：整句 4-6 字 94.1% → 78.7%，词序 2 字词 88.6% → 81.6%。
# 短句是高频场景，这个退步不能接受。降到六成左右再来一次。
CAPS = {
    "douban": 12_000_000,
    "weibo": 12_000_000,
    "duconv": 0,
    "kdconv": 0,
    "roleplay-anime": 0,
}

# 连续两个以上拉丁字母：中文语料里出现这个，基本都是抓网页带进来的按钮/广告字
LATIN_RUN = re.compile(r"[A-Za-z]{2,}")

SEED = 20261105


def source_of(line):
    name = line.split('\t', 1)[0]
    return ''.join(ch for ch in name if not ch.isdigit())


def main():
    rng = random.Random(SEED)

    original = []
    dropped_latin = 0
    dropped_dup = 0
    seen = set()
    with open(ORIGINAL, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            text = line.split('\t')[-1]
            if LATIN_RUN.search(text):
                dropped_latin += 1
                continue
            # 原语料里有 14.8% 的句子整句重复（同一个句子的不同副本），
            # 重复在训练里等于加权，模型会把那几句记得特别死
            if text in seen:
                dropped_dup += 1
                continue
            seen.add(text)
            original.append(line)
    original_chars = sum(len(line.split('\t')[-1]) for line in original)
    print("原语料 %d 句，%d 字（丢掉含拉丁字母的 %d 句、重复的 %d 句）"
          % (len(original), original_chars, dropped_latin, dropped_dup))

    buckets = collections.defaultdict(list)
    with open(DIALOGUE, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if not line:
                continue
            buckets[source_of(line)].append(line)
    for name, lines in buckets.items():
        chars = sum(len(line.split('\t')[-1]) for line in lines)
        print("  对话语料 %-16s %8d 句，%9d 字" % (name, len(lines), chars))

    picked = []
    picked_chars = 0
    for name, lines in buckets.items():
        cap = CAPS.get(name, 0)
        if cap <= 0:
            chosen = lines
        else:
            rng.shuffle(lines)
            chosen = []
            total = 0
            for line in lines:
                chosen.append(line)
                total += len(line.split('\t')[-1])
                if total >= cap:
                    break
        chars = sum(len(line.split('\t')[-1]) for line in chosen)
        picked.extend(chosen)
        picked_chars += chars
        print("  收 %-16s %8d 句，%9d 字" % (name, len(chosen), chars))

    mixed = original + picked

    # **不能打乱句子，只能打乱文档。**
    #
    # 第一版直接 rng.shuffle(mixed)，结果训练时"1 到 3 句连续样本"退化成 220 万条
    # 单句样本、2 句只剩 74 条 —— 因为滑窗靠的是"同一篇文档的句子在文件里挨着"
    # （见 pretrain.py 的 load_corpus 和 doc_first_sent）。句子一打乱，同一文档的
    # 句子就散到文件各处，模型再也学不到句与句之间的连贯，而这正是这次换语料
    # 要的东西。所以按文档分组、保持组内顺序，只打乱文档之间的先后。
    docs = {}
    order = []
    for line in mixed:
        name = line.split('\t', 1)[0]
        if name not in docs:
            docs[name] = []
            order.append(name)
        docs[name].append(line)
    rng.shuffle(order)

    with open(OUT, "w", encoding="utf-8") as f:
        for name in order:
            for line in docs[name]:
                f.write(line + "\n")

    total = original_chars + picked_chars
    print()
    print("合并后 %d 句、%d 字、%d 篇文档（对话占 %.1f%%）-> %s"
          % (len(mixed), total, len(order), 100.0 * picked_chars / total, OUT))


if __name__ == "__main__":
    main()
