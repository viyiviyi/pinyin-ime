"""在导出的候选数据上训练一个小的"选哪个"分类器。

背景：现有排序分的置信度没有信息量（ECE 0.2030，分差对错对的 AUC 0.5147）。
要回答的问题是：**换一种"学选择"的目标函数，而不是"预测下一个字"，能不能提升
top-1 准确率？**

做法：条件 logit 模型 —— 每个样本的 N 个候选一起过打分函数，样本内做 softmax，
交叉熵。这正是 Jev 那种"在选项上分类"的做法，只是这里用现有特征，不碰模型。

特征全部来自现在就能拿到的东西：候选内 softmax 概率、词频、词长、名次、上文长度。
"""
import collections
import csv
import math
import random

import torch
import torch.nn as nn

DATA = r"C:\apps\dsh_workspace\pinyin-ime\engine\build\calibration-data.csv"

FEATURES = ["logProb", "logFreq", "len", "rank", "contextLen", "prior"]


def load():
    groups = collections.defaultdict(list)
    with open(DATA, encoding="utf-8") as f:
        for row in csv.DictReader(f):
            groups[int(row["sample"])].append(row)
    return [g for g in groups.values() if any(int(r["correct"]) == 1 for r in g)]


def featurize(rows):
    feats = []
    for r in rows:
        log_prob = float(r["logProb"])
        freq = int(r["wordFreq"])
        rank = int(r["rank"])
        length = int(r["len"])
        context = int(r["contextLen"])
        feats.append([
            math.log(max(log_prob, 1e-9)),
            math.log(1 + max(freq, 0)),
            float(length),
            float(rank),
            float(context),
            0.0,           # prior：占位，等下面统计出"先验正确率"再填
        ])
    return feats


def main():
    groups = load()
    random.seed(20261104)
    random.shuffle(groups)
    split = int(len(groups) * 0.7)
    train, test = groups[:split], groups[split:]
    print("样本 %d 条（train %d / test %d），平均候选 %.1f 个"
          % (len(groups), len(train), len(test),
             sum(len(g) for g in groups) / len(groups)))

    # 先验：每个名次的候选有多大比例是正确答案（从训练集统计）
    prior = collections.defaultdict(lambda: [0, 0])
    for g in train:
        for i, r in enumerate(g):
            prior[int(r["rank"])][1] += 1
            if int(r["correct"]) == 1:
                prior[int(r["rank"])][0] += 1
    prior_rate = {}
    for rank, (hit, total) in prior.items():
        prior_rate[rank] = (hit + 1) / (total + 2)   # 拉普拉斯平滑

    def build(groups_):
        out = []
        for g in groups_:
            feats = featurize(g)
            target = None
            for i, f in enumerate(feats):
                f[5] = prior_rate.get(i, 0.01)
                if int(g[i]["correct"]) == 1:
                    target = i
            out.append((torch.tensor(feats, dtype=torch.float32), target))
        return out

    train_data = build(train)
    test_data = build(test)

    # 标准化用的均值方差只从训练集算
    all_feats = torch.cat([f for f, _ in train_data], dim=0)
    mean = all_feats.mean(dim=0)
    std = all_feats.std(dim=0).clamp(min=1e-6)

    def normalize(x):
        return (x - mean) / std

    n_features = len(FEATURES)

    class Scorer(nn.Module):
        def __init__(self):
            super().__init__()
            self.net = nn.Sequential(
                nn.Linear(n_features, 32),
                nn.ReLU(),
                nn.Linear(32, 1),
            )

        def forward(self, x):
            return self.net(x).squeeze(-1)

    model = Scorer()
    optimizer = torch.optim.Adam(model.parameters(), lr=3e-3)

    for epoch in range(30):
        model.train()
        total_loss = 0.0
        for feats, target in train_data:
            scores = model(normalize(feats))
            loss = torch.nn.functional.cross_entropy(scores.unsqueeze(0),
                                                     torch.tensor([target]))
            optimizer.zero_grad()
            loss.backward()
            optimizer.step()
            total_loss += loss.item()
        if epoch % 5 == 0 or epoch == 29:
            print("  epoch %2d  train loss %.4f" % (epoch, total_loss / len(train_data)))

    def evaluate(data, pick):
        hits = 0
        for feats, target in data:
            with torch.no_grad():
                index = pick(feats, model)
            if index == target:
                hits += 1
        return 100.0 * hits / len(data)

    baseline = evaluate(test_data, lambda f, m: int(torch.argmax(f[:, 0])))
    learned = evaluate(test_data, lambda f, m: int(torch.argmax(m(normalize(f)))))
    print()
    print("test 集（%d 条样本）：" % len(test_data))
    print("  现有排序（按候选内 softmax 概率取第一）：%.1f%%" % baseline)
    print("  学出来的选择器（6 个特征 + 小 MLP）：     %.1f%%" % learned)
    print("  提升：%+.1f 个百分点" % (learned - baseline))

    # 只看"现有排序第一是错的"那部分样本，学出来的救回多少
    rescued = 0
    total_wrong = 0
    for feats, target in test_data:
        with torch.no_grad():
            if int(torch.argmax(feats[:, 0])) != target:
                total_wrong += 1
                if int(torch.argmax(model(normalize(feats)))) == target:
                    rescued += 1
    print("  现有排序第一就错的 %d 条里，学出来的救回 %d 条"
          % (total_wrong, rescued))


if __name__ == "__main__":
    main()
