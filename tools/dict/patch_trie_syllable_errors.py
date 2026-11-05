"""把容错预算从"整串 1 个错"改成"每个音节 1 个错"。

改三个地方：
1. match() 里算预算：从 maxErrors（固定 1）改成 maxErrors * 音节数上限。
2. walk() 加一个参数 lastBoundaryErrors，记录"上一个音节边界时的错误数"。
3. 容错分支前加检查：当前音节已经错过一次就不要再容错。
"""
import re

PATH = r"C:\apps\dsh_workspace\pinyin-ime\engine\src\main\java\com\dsh\pinyin\engine\PinyinTrie.java"
src = open(PATH, encoding="utf-8").read()

# 1) 预算：按音节数放大。用"字母数的一半"当音节数上限（最短的常用音节是 2 个字母）。
src = src.replace(
    "        int budget = maxErrors > 0 ? maxErrors : 0;",
    "        // 容错预算按**音节**算：每个音节允许 maxErrors 个错，而不是整串共用。\n"
    "        // 字母数的一半当音节数上限（最短的常用音节是两个字母）。\n"
    "        int budget = maxErrors > 0\n"
    "                ? maxErrors * Math.max(1, cleaned.length() / 2)\n"
    "                : 0;")

# 2) walk 签名加参数
src = src.replace(
    "    private void walk(Node node, String input, int pos, int syllables, int abbrev, int errors,\n"
    "                      int maxErrors, Set<Long> visited, int[] visitBudget,",
    "    private void walk(Node node, String input, int pos, int syllables, int abbrev, int errors,\n"
    "                      int maxErrors, int lastBoundaryErrors, Set<Long> visited, int[] visitBudget,")

# 3) 精确匹配的两处：进入新音节，边界错误数重置成当前 errors
src = src.replace(
    "                walk(child, input, pos + len, syllables + 1, abbrev, errors,\n"
    "                        maxErrors, visited, visitBudget, complete, partial,",
    "                walk(child, input, pos + len, syllables + 1, abbrev, errors,\n"
    "                        maxErrors, errors, visited, visitBudget, complete, partial,")
src = src.replace(
    "                walk(child, input, pos + 1, syllables + 1, abbrev + 1, errors,\n"
    "                        maxErrors, visited, visitBudget, complete, partial,",
    "                walk(child, input, pos + 1, syllables + 1, abbrev + 1, errors,\n"
    "                        maxErrors, errors, visited, visitBudget, complete, partial,")

# 4) 容错前加"当前音节只能错一次"的检查
src = src.replace(
    "        if (errors >= maxErrors) {\n"
    "            return;\n"
    "        }\n\n"
    "        // 第二遍：容错（打错、少打、多打一个字母）",
    "        if (errors >= maxErrors) {\n"
    "            return;\n"
    "        }\n"
    "        // 当前音节已经错过一次了，不在这个音节上再容错。整串预算放大到\n"
    "        // \"每个音节一个\"之后，这一条才是真正的约束。\n"
    "        if (errors - lastBoundaryErrors >= MAX_ERRORS_PER_SYLLABLE) {\n"
    "            return;\n"
    "        }\n\n"
    "        // 第二遍：容错（打错、少打、多打一个字母）")

# 5) 容错的三处调用：传 errors + 1 作为新的边界
src = src.replace(
    "                walk(child, input, pos + len, syllables + 1, abbrev, errors + 1,\n"
    "                        maxErrors, visited, visitBudget, complete, partial,",
    "                walk(child, input, pos + len, syllables + 1, abbrev, errors + 1,\n"
    "                        maxErrors, errors + 1, visited, visitBudget, complete, partial,")
src = src.replace(
    "                walk(child, input, pos + len - 1, syllables + 1, abbrev, errors + 1,\n"
    "                        maxErrors, visited, visitBudget, complete, partial,",
    "                walk(child, input, pos + len - 1, syllables + 1, abbrev, errors + 1,\n"
    "                        maxErrors, errors + 1, visited, visitBudget, complete, partial,")
src = src.replace(
    "                walk(child, input, pos + len + 1, syllables + 1, abbrev, errors + 1,\n"
    "                        maxErrors, visited, visitBudget, complete, partial,",
    "                walk(child, input, pos + len + 1, syllables + 1, abbrev, errors + 1,\n"
    "                        maxErrors, errors + 1, visited, visitBudget, complete, partial,")

# 6) 加常量
src = src.replace(
    "    private static final int MAX_FUZZY_ERRORS = 1;",
    "    private static final int MAX_FUZZY_ERRORS = 1;\n"
    "    /** 同一个音节内最多容错几次。配合\"每个音节一份预算\"使用。 */\n"
    "    private static final int MAX_ERRORS_PER_SYLLABLE = 1;")

open(PATH, "w", encoding="utf-8").write(src)
print("改完")
# 自查：所有 walk 调用都该带上新参数
calls = re.findall(r"walk\(child,[^;]+;", src, re.S)
print("walk 调用数:", len(calls))
for c in calls:
    ok = "maxErrors, errors" in c or "maxErrors, errors + 1" in c
    print("  ", "OK" if ok else "**缺参数**", c.split("\n")[0].strip()[:70])
