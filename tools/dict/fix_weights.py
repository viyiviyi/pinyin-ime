import re
src = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\decision_head_weights.java.txt"
body = open(src, encoding="utf-8").read()

# 把 W1_0..W1_31 / B1_0..B1_31 重组成二维数组和一维数组
rows = re.findall(r"static final float\[\] W1_(\d+) = \{([^}]+)\};", body)
rows.sort(key=lambda x: int(x[0]))
w1 = ",\n        ".join("{" + r[1] + "}" for _, r in rows)

bs = re.findall(r"static final float B1_(\d+) = ([^;]+);", body)
bs.sort(key=lambda x: int(x[0]))
b1 = ", ".join(b.strip() for _, b in bs)

# 留下 FH_MEAN / FH_STD / FH_PRIOR / W2 / B2
keep = []
for name in ("FH_MEAN", "FH_STD", "FH_PRIOR"):
    m = re.search(r"static final float\[\] " + name + r" = \{[^}]+\};", body)
    if m: keep.append(m.group(0))
m2 = re.search(r"static final float\[\] W2 = \{[^}]+\};", body)
if m2: keep.append(m2.group(0))
m3 = re.search(r"static final float B2 = [^;]+;", body)
if m3: keep.append(m3.group(0))

new_body = "\n".join(keep) + "\n    static final float[][] W1 = {\n        " + w1 + "\n    };\n    static final float[] B1 = {" + b1 + "};"
open(src, "w", encoding="utf-8").write(new_body)
print("重组完成：W1 %d 行，B1 %d 个" % (len(rows), len(bs)))
