import csv, collections
DATA = r"C:\apps\dsh_workspace\pinyin-ime\engine\build\calibration-data.csv"
groups = collections.defaultdict(list)
with open(DATA, encoding="utf-8") as f:
    for row in csv.DictReader(f):
        groups[int(row["sample"])].append(row)
first = 0
maxscore = 0
total = 0
for s, rows in groups.items():
    # 只有恰好一个 correct 的样本
    if sum(1 for r in rows if int(r["correct"]) == 1) != 1:
        continue
    total += 1
    if rows[0]["correct"] == "1":
        first += 1
    best = max(rows, key=lambda r: float(r["logProb"]))
    if best["correct"] == "1":
        maxscore += 1
print("样本 %d" % total)
print("列表第 0 个正确的比例      : %.1f%%" % (100.0 * first / total))
print("候选内概率最大的正确的比例  : %.1f%%" % (100.0 * maxscore / total))
