"""统计语料里每个汉字的出现次数，和 CommonChars.HOT 表对比。

用途：找出"语料里高频、但常用字表里没有"的字。这些字现在拿不到档位分，
只能靠词库的原始 freq 和别人抢位置。
"""
import collections
import re
import sys
from pathlib import Path

ROOT = Path(r"C:\apps\dsh_workspace\pinyin-ime")
COMMON_JAVA = ROOT / "engine/src/main/java/com/dsh/pinyin/engine/CommonChars.java"
CORPUS = ROOT / "tools/dict/data/corpus-mixed.txt"


def java_string_constant(path, name):
    """从 Java 源码里取一个 String 常量（多行 + 用 + 拼接的那种）。"""
    text = path.read_text(encoding="utf-8")
    # 找到 "private static final String NAME =" 之后，到第一个分号为止
    m = re.search(r"String\s+%s\s*=\s*(.*?);" % re.escape(name), text, re.S)
    if not m:
        raise SystemExit("找不到常量 " + name)
    body = m.group(1)
    parts = re.findall(r'"([^"\\]*(?:\\.[^"\\]*)*)"', body)
    return "".join(parts)


def main():
    hot = java_string_constant(COMMON_JAVA, "HOT")
    spoken = java_string_constant(COMMON_JAVA, "SPOKEN")
    in_table = set(hot) | set(spoken)
    print("常用字表：HOT %d 字，SPOKEN %d 字，去重 %d"
          % (len(hot), len(spoken), len(in_table)))

    counter = collections.Counter()
    total = 0
    with open(CORPUS, encoding="utf-8") as f:
        for line in f:
            parts = line.rstrip("\n").split("\t")
            sentence = parts[-1]
            for ch in sentence:
                if "\u4e00" <= ch <= "\u9fa5":
                    counter[ch] += 1
                    total += 1

    print("语料汉字总数 %d，不同汉字 %d" % (total, len(counter)))
    print()

    ranked = counter.most_common()
    print("覆盖度：语料前 N 个高频字占全部字次的百分比")
    cum = 0
    marks = [500, 1000, 1500, 2000, 2500, 3000, 3500, 4000, 5000, 6000]
    idx = 0
    for i, (ch, n) in enumerate(ranked, 1):
        cum += n
        while idx < len(marks) and i == marks[idx]:
            print("  前 %5d 字  %5.1f%%" % (i, 100.0 * cum / total))
            idx += 1
    print()

    missing = [(ch, n) for ch, n in ranked if ch not in in_table]
    print("语料里高频、但常用字表里没有的字（前 200）：")
    for i, (ch, n) in enumerate(missing[:200], 1):
        rank = next(j for j, (c, _) in enumerate(ranked, 1) if c == ch)
        print("  %2d. %s  语料第 %d 名，出现 %d 次" % (i, ch, rank, n))
    print()

    # 反过来：表里有、但语料里几乎不出现的字
    rare = [(ch, counter.get(ch, 0)) for ch in hot]
    rare.sort(key=lambda kv: kv[1])
    print("常用字表里、语料里出现最少的 30 个字：")
    for ch, n in rare[:30]:
        print("  %s  出现 %d 次" % (ch, n))


if __name__ == "__main__":
    main()
