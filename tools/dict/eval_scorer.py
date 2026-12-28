#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
逐轮评测打分器：命中率、输出分布、换拼音会不会变。

只看"首位命中"不够 —— 用户明确要求输出不能一个词独大，前几个候选要各分
一块。所以这里同时报：

  1. 首位命中率 / 前 3 命中率
  2. 首位平均概率、前 3 累计概率（看分布是不是尖的）
  3. 换拼音后答案变化率（看模型到底有没有在用拼音）

用法：
  python tools/dict/eval_scorer.py --ckpts engine/build/scorer-ep1.pt \\
      engine/build/scorer-ep2.pt engine/build/scorer-ep3.pt
"""
import argparse
import collections
import io
import sys

import torch
import torch.nn.functional as F

sys.path.insert(0, "tools/dict")
from train_scorer import (Scorer, build_pinyin_table, stream_contrast,
                          build_cand_tensor, _char_ids, CHARS, POSITIVE_SHARE)


@torch.no_grad()
def evaluate(model, samples, device="cuda", batch=16):
    model.eval()
    table = build_pinyin_table()
    ctx_len = 64

    top1 = top3 = n = 0
    p1_sum = p3_sum = 0.0
    # 同一个上文 + 同一池子、不同拼音，答案该不同
    by_group = collections.defaultdict(list)
    for s in samples:
        by_group[(s.ctx, tuple(s.cands))].append(s)
    changed = group_n = 0

    for b in range(0, len(samples), batch):
        group = samples[b:b + batch]
        B = len(group)
        N = max(len(s.cands) for s in group)
        ctx_ids = torch.full((B, ctx_len), CHARS - 1, dtype=torch.long)
        ctx_mask = torch.zeros(B, ctx_len, dtype=torch.bool)
        for i, s in enumerate(group):
            ids = _char_ids(s.ctx, ctx_len)
            if ids:
                ctx_ids[i, :len(ids)] = torch.tensor(ids)
                ctx_mask[i, :len(ids)] = True
            else:
                ctx_mask[i, 0] = True
        cand = build_cand_tensor(model, group, B, N, table)
        vec = model.encode_context(ctx_ids.to(device), ctx_mask.to(device))
        logits = model.score(vec, cand.to(device))
        valid = (torch.arange(N, device=device).unsqueeze(0)
                 < torch.tensor([len(s.cands) for s in group], device=device).unsqueeze(1))
        logits = logits.masked_fill(~valid, -1e4)
        probs = F.softmax(logits, -1)
        topk = torch.topk(probs, k=min(3, N), dim=-1)

        for i, s in enumerate(group):
            t = s.target
            p = probs[i]
            n += 1
            if int(topk.indices[i, 0]) == t:
                top1 += 1
            if t in topk.indices[i].tolist():
                top3 += 1
            p1_sum += float(p[t])
            p3_sum += float(topk.values[i].sum())

    # 换拼音后答案变化率
    for key, group in by_group.items():
        if len(group) < 2:
            continue
        group_n += 1
        picks = []
        B = len(group)
        N = max(len(s.cands) for s in group)
        ctx_ids = torch.full((B, ctx_len), CHARS - 1, dtype=torch.long)
        ctx_mask = torch.zeros(B, ctx_len, dtype=torch.bool)
        for i, s in enumerate(group):
            ids = _char_ids(s.ctx, ctx_len)
            ctx_ids[i, :len(ids)] = torch.tensor(ids)
            ctx_mask[i, :len(ids)] = True
        cand = build_cand_tensor(model, group, B, N, table)
        vec = model.encode_context(ctx_ids.to(device), ctx_mask.to(device))
        logits = model.score(vec, cand.to(device))
        valid = (torch.arange(N, device=device).unsqueeze(0)
                 < torch.tensor([len(s.cands) for s in group], device=device).unsqueeze(1))
        logits = logits.masked_fill(~valid, -1e4)
        idx = logits.argmax(-1).tolist()
        for i, s in enumerate(group):
            picks.append(s.cands[idx[i]])
        if len(set(picks)) > 1:
            changed += 1

    return {
        "n": n,
        "top1": top1 / max(1, n),
        "top3": top3 / max(1, n),
        "p_true": p1_sum / max(1, n),
        "p_top3": p3_sum / max(1, n),
        "changed": changed / max(1, group_n),
        "groups": group_n,
    }


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ckpts", nargs="+", required=True)
    ap.add_argument("--data", default="engine/build/contrast-data.csv")
    ap.add_argument("--limit", type=int, default=3000)
    args = ap.parse_args()

    device = "cuda" if torch.cuda.is_available() else "cpu"
    print(f"验证集：从对照数据取 {args.limit} 组（和训练不是同一段）")
    samples = next(stream_contrast(args.data, chunk=args.limit))
    print(f"  实际 {len(samples)} 组\n")

    print(f"{'checkpoint':<28} {'首位':>7} {'前3':>7} {'真值概率':>9} "
          f"{'前3累计':>8} {'换拼音变':>8}")
    print("-" * 78)
    for path in args.ckpts:
        ck = torch.load(path, map_location="cpu", weights_only=False)
        model = Scorer(build_pinyin_table())
        model.load_state_dict(ck["state_dict"])
        model.to(device)
        m = evaluate(model, samples, device)
        name = path.split("/")[-1]
        print(f"{name:<28} {m['top1']*100:>6.2f}% {m['top3']*100:>6.2f}% "
              f"{m['p_true']:>9.3f} {m['p_top3']:>8.3f} {m['changed']*100:>7.1f}%")


if __name__ == "__main__":
    main()
