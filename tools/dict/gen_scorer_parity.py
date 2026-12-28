#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
生成 parity 测试要用的对照数据：同一组 (上文, 拼音, 候选)，Python 算出的分数。

Java 侧的 ScorerRerankerParityTest 读这份数据，逐项比对。两边差一点点
（浮点误差）可以接受，差一大截说明布局或公式错了 —— 那种错不报错，
只是分数全乱。

用法：
  python tools/dict/gen_scorer_parity.py
"""
import io
import json
import struct
import sys

import numpy as np
import torch

sys.path.insert(0, "tools/dict")
from train_scorer import (Scorer, build_pinyin_table, stream_contrast, build_cand_tensor,
                          _char_ids, CHARS, CAND_DIM)

OUT = "engine/build/scorer-parity.json"


def main():
    ck = torch.load("engine/build/scorer-ep3.pt", map_location="cpu", weights_only=False)
    model = Scorer(build_pinyin_table())
    model.load_state_dict(ck["state_dict"])
    model.eval()

    # 用**对照数据**做 parity —— 和真正训练用的那份一致。
    # 之前误用了 rerank-data.csv（候选全是同音字的老数据），
    # 训的是新模型、对照的是老数据，当然对不上。
    samples = next(stream_contrast("engine/build/contrast-data.csv", chunk=6))
    table = build_pinyin_table()

    cases = []
    with torch.no_grad():
        for s in samples:
            ctx_len = 64
            ctx_ids = torch.full((1, ctx_len), CHARS - 1, dtype=torch.long)
            ctx_mask = torch.zeros(1, ctx_len, dtype=torch.bool)
            ids = _char_ids(s.ctx, ctx_len)
            if ids:
                ctx_ids[0, :len(ids)] = torch.tensor(ids)
                ctx_mask[0, :len(ids)] = True
            cand = build_cand_tensor(model, [s], 1, len(s.cands), table)
            vec = model.encode_context(ctx_ids, ctx_mask)
            logits = model.score(vec, cand)[0].tolist()
            cases.append({
                "context": s.ctx,
                "typed": s.typed,
                "words": s.cands,
                "scores": [round(float(x), 5) for x in logits],
            })

    with io.open(OUT, "w", encoding="utf-8") as f:
        json.dump(cases, f, ensure_ascii=False, indent=1)
    print(f"已写 {OUT}（{len(cases)} 组）")


if __name__ == "__main__":
    main()
