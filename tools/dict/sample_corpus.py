"""从**合并后的训练语料**里随机抽样，写成一份能直接看的文档。

用户怀疑语料质量，那就把真正喂给模型的东西原样摆出来：按来源分组各抽一批，
随机抽、不挑好的，同时给出几个能说明问题的统计量。
"""
import collections
import random
import re

MIXED = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\data\corpus-mixed-dialogue.txt"
OUT = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\data\corpus-sample.md"

SEED = 20261105
PER_SOURCE = 20


def source_of(line):
    name = line.split('\t', 1)[0]
    # 原语料的文档标识是 w1 / t35644 这种
    if name[:1].isalpha() and name[1:].isdigit():
        return "original"
    return ''.join(ch for ch in name if not ch.isdigit())


def main():
    rng = random.Random(SEED)

    buckets = collections.defaultdict(list)
    with open(MIXED, encoding="utf-8") as f:
        for line in f:
            line = line.rstrip("\n")
            if line:
                buckets[source_of(line)].append(line)

    lines = []
    lines.append("# 合并后训练语料抽样\n")
    lines.append("这是 `corpus-mixed-dialogue.txt` 里的实际内容，按来源分组各 **随机** 抽 "
                 "**%d** 句（不挑好的）。\n" % PER_SOURCE)
    lines.append("总览：%d 句、%d 字。\n" % (
        sum(len(v) for v in buckets.values()),
        sum(len(l.split('\t')[-1]) for v in buckets.values() for l in v)))

    lines.append("## 统计\n")
    lines.append("| 来源 | 句数 | 总字数 | 平均句长 | 含英文 | 重复标点 | 完全重复 |")
    lines.append("|---|---|---|---|---|---|---|")
    for name in sorted(buckets):
        pool = buckets[name]
        texts = [line.split('\t')[-1] for line in pool]
        total_chars = sum(len(t) for t in texts)
        english = sum(1 for t in texts if re.search(r"[A-Za-z]{2,}", t))
        doubled = sum(1 for t in texts if re.search(r"[。！？，]{2,}", t))
        counts = collections.Counter(texts)
        duplicated = sum(1 for t in texts if counts[t] > 1)
        lines.append("| %s | %d | %d | %.1f | %.1f%% | %.1f%% | %.1f%% |"
                     % (name, len(pool), total_chars, total_chars / max(len(pool), 1),
                        100.0 * english / max(len(pool), 1),
                        100.0 * doubled / max(len(pool), 1),
                        100.0 * duplicated / max(len(pool), 1)))
    lines.append("")

    for name in sorted(buckets):
        pool = buckets[name]
        sample = rng.sample(pool, min(PER_SOURCE, len(pool)))
        lines.append("## %s（随机 %d 句）\n" % (name, len(sample)))
        for line in sample:
            parts = line.split('\t')
            lines.append("- %s" % parts[-1])
        lines.append("")

    # 同一文档的句子必须挨着，这是滑窗的前提
    lines.append("## 文件头 30 行（同一文档的句子应该挨着）\n")
    with open(MIXED, encoding="utf-8") as f:
        for i, line in enumerate(f):
            if i >= 30:
                break
            parts = line.rstrip("\n").split('\t')
            lines.append("- `%s` #%s %s" % (parts[0], parts[1], parts[2]))
    lines.append("")

    with open(OUT, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")
    print("写出", OUT)


if __name__ == "__main__":
    main()
