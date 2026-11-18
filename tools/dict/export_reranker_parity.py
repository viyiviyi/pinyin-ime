#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
导出几组"重排器分数"给 Java 侧做数值对齐。

Java 侧 {@code CandidateReranker} 是手写前向（注意力、RoPE、FFN 全是循环），
写错一个 transpose 或一处 mask 不会有异常，只会静静地排错序。所以这里用
Python 的同一份权重算一遍分数，Java 测试读同一份文本再算一遍，两边对得上
才说明 Java 实现是照抄而不是"看起来像"。

输出 engine/build/reranker-parity.txt，格式（一行一个样本，字段用 TAB 隔开）：
  上下文汉字 \\t 候选1|候选2|… \\t 分数1,分数2,…
"""
import io
import os
import sys

import numpy as np
import torch

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp
import train_reranker as tr


def main():
    data_path = os.path.join(ROOT, 'engine', 'build', 'rerank-data.csv')
    model_path = os.path.join(ROOT, 'tools-cache', 'reranker.model')
    out_path = os.path.join(ROOT, 'engine', 'build', 'reranker-parity.txt')
    if not os.path.exists(model_path):
        raise SystemExit('先训练出 tools-cache/reranker.model')

    words_list = pp.read_dict(tr.DICT_PATH)
    cfg = pp.load_config(words_list)
    tokens = pp.build_vocab(words_list, cfg)
    ids = {t: i for i, t in enumerate(tokens)}
    sep_id, end_id = len(tokens) - 3, len(tokens) - 2
    chars = cfg['CHARS']

    raw = tr.load_rows(data_path)
    # 每种输入形态挑一条，覆盖"完整/漏/多/打错/简拼"
    picked = {}
    for g in raw:
        if g['kind'] not in picked and len(g['words']) >= 3:
            picked[g['kind']] = g
        if len(picked) == 5:
            break
    if len(picked) < 2:
        raise SystemExit('数据不够')

    def encode(g):
        ctx = [ids[c] for c in g['context'][-16:] if c in ids]
        cands, keep = [], []
        for w in g['words'][:40]:
            if not w or any(c not in ids for c in w) or len(w) > 4:
                continue
            cands.append([ids[c] for c in w])
            keep.append(w)
        return ctx, cands, keep

    model = tr.Reranker(chars, 208, 4, 3, 832, float(cfg['ROPE_BASE']))
    tr.load_exported(model_path, model)
    model.eval()

    lines = []
    with torch.no_grad():
        for kind in ['完整', '漏字母', '多字母', '打错字母', '全简拼']:
            g = picked.get(kind)
            if g is None:
                continue
            ctx, cands, keep = encode(g)
            if len(cands) < 3:
                continue
            encoded = [(ctx, cands, 0)]
            idx, valid, sel, _t = tr.load_make_batch(encoded, [0], sep_id, end_id, 'cpu')
            scores, _ = model(idx, valid, sel)
            lines.append('\t'.join([
                g['context'],
                '|'.join(keep),
                ','.join('%.5f' % float(s) for s in scores),
            ]))

    io.open(out_path, 'w', encoding='utf-8').write('\n'.join(lines) + '\n')
    print('  写出 %s，%d 组' % (out_path, len(lines)))


if __name__ == '__main__':
    main()
