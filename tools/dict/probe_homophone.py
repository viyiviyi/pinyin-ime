#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
上下文对同音字选择到底贡献多少。

做法：从语料里挖"同一个音节、在不同句子里对应不同字"的样本，配上各自的前文，
然后同一个音节跑两次模型 —— 一次给正确上文、一次给空上文 —— 看正确字
排第一的比例差多少。

空上文时模型只能靠字频猜；有上文时如果能上去一截，那一截就是上下文真正
提供了信息。只看"有上文时的绝对准确率"没有意义，因为字频本身就能拿很高的分。
"""
import argparse
import io
import math
import os
import sys
from collections import defaultdict

import numpy as np
import torch

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--ckpt', default='tools-cache/pinyin-py-v16.model.ckpt')
    parser.add_argument('--corpus', default=pp.DEFAULT_CORPUS)
    parser.add_argument('--docs', type=int, default=3000)
    parser.add_argument('--context-chars', type=int, default=12)
    parser.add_argument('--per-syllable', type=int, default=20)
    parser.add_argument('--min-chars', type=int, default=3)
    parser.add_argument('--out', default='engine/build/homophone-context.txt')
    args = parser.parse_args()

    device = 'cuda' if torch.cuda.is_available() else 'cpu'
    words = pp.read_dict(pp.DICT_PATH)
    cfg = pp.load_config(words)
    tokens = pp.build_vocab(words, cfg)
    ids = {t: i for i, t in enumerate(tokens)}
    sep_id = len(tokens) - 3
    syl_id = len(tokens) - 2
    char_pinyin = pp.char_readings(words)
    word_pinyin = pp.build_word_pinyin(words)

    chars = cfg['CHARS']
    dim = cfg['DIM']
    heads = cfg['HEADS']
    head_dim = cfg['HEAD_DIM']
    ffn = cfg['FFN']
    layers = cfg['LAYERS']
    rope_base = float(cfg['ROPE_BASE'])
    inv_freq = 1.0 / (rope_base ** (torch.arange(0, head_dim, 2).float() / head_dim))

    def layernorm(x, gain, bias, eps=pp.LAYER_NORM_EPS):
        mean = x.mean(-1, keepdim=True)
        var = x.var(-1, unbiased=False, keepdim=True)
        return (x - mean) / torch.sqrt(var + eps) * gain + bias

    def gelu(x):
        return 0.5 * x * (1.0 + torch.tanh(pp.SQRT_2_OVER_PI * (x + pp.GELU_CUBIC * x ** 3)))

    class Model(torch.nn.Module):
        def __init__(self):
            super().__init__()
            self.E = torch.nn.Parameter(torch.empty(chars, dim))
            self.O = torch.nn.Parameter(torch.empty(chars, dim))
            self.O2 = torch.nn.Parameter(torch.empty(chars, dim))
            for l in range(layers):
                def p(name, shape, _l=l):
                    setattr(self, '%s%d' % (name, _l), torch.nn.Parameter(torch.empty(*shape)))
                p('Wq', (dim, dim)); p('Wk', (dim, dim))
                p('Wv', (dim, dim)); p('Wo', (dim, dim))
                setattr(self, 'ln1_g%d' % l, torch.nn.Parameter(torch.ones(dim)))
                setattr(self, 'ln1_b%d' % l, torch.nn.Parameter(torch.zeros(dim)))
                p('Wf1', (ffn, dim)); p('Wf2', (dim, ffn))
                setattr(self, 'ln2_g%d' % l, torch.nn.Parameter(torch.ones(dim)))
                setattr(self, 'ln2_b%d' % l, torch.nn.Parameter(torch.zeros(dim)))
            self.lnf_g = torch.nn.Parameter(torch.ones(dim))
            self.lnf_b = torch.nn.Parameter(torch.zeros(dim))

        def rope(self, x, cos, sin):
            half = head_dim // 2
            x1 = x[..., :half]; x2 = x[..., half:]
            return torch.cat([x1 * cos - x2 * sin, x1 * sin + x2 * cos], dim=-1)

        def attend(self, x, mem, l, cos_q, sin_q, cos_k, sin_k):
            b, L, _ = x.shape
            M = mem.shape[1]
            g1 = getattr(self, 'ln1_g%d' % l); b1 = getattr(self, 'ln1_b%d' % l)
            zq = layernorm(x, g1, b1); zk = layernorm(mem, g1, b1)
            q = (zq @ getattr(self, 'Wq%d' % l).t()).view(b, L, heads, head_dim).transpose(1, 2)
            k = (zk @ getattr(self, 'Wk%d' % l).t()).view(b, M, heads, head_dim).transpose(1, 2)
            v = (zk @ getattr(self, 'Wv%d' % l).t()).view(b, M, heads, head_dim).transpose(1, 2)
            q = self.rope(q, cos_q, sin_q); k = self.rope(k, cos_k, sin_k)
            att = (q @ k.transpose(-2, -1)) / (head_dim ** 0.5)
            att = torch.softmax(att, dim=-1)
            a = (att @ v).transpose(1, 2).contiguous().reshape(b, L, dim)
            return a @ getattr(self, 'Wo%d' % l).t()

        def forward(self, ctx, pin):
            C = ctx.shape[1]; P = pin.shape[1]

            def tables(L):
                pos = torch.arange(L, device=ctx.device).float()
                c = torch.cos(torch.outer(pos, inv_freq.to(ctx.device)))[None, None]
                s = torch.sin(torch.outer(pos, inv_freq.to(ctx.device)))[None, None]
                return c, s

            cc, cs = tables(C); pc, ps = tables(P)
            c = self.E[ctx]; p = self.E[pin]
            for l in range(layers):
                c = c + self.attend(c, c, l, cc, cs, cc, cs)
                p = p + self.attend(p, p, l, pc, ps, pc, ps)
                p = p + self.attend(p, c, l, pc, ps, cc, cs)
                z = layernorm(c, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
                c = c + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
                z = layernorm(p, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
                p = p + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
            p = layernorm(p, self.lnf_g, self.lnf_b)
            return p @ self.O.t()

    model = Model().to(device)
    state = torch.load(args.ckpt, map_location=device, weights_only=False)
    model.load_state_dict(state['params'])
    model.eval()
    print('载入 %s（第 %d 步）' % (args.ckpt, int(state.get('step', 0))))

    # ---- 从语料挖"同一音节对应不同字"的样本 ----
    # 同时统计每个 (音节, 字) 的出现次数，用来做先验去偏。
    pool = defaultdict(lambda: defaultdict(list))
    prior = defaultdict(lambda: defaultdict(int))
    doc_no = 0
    prev = None
    with io.open(args.corpus, encoding='utf-8') as f:
        for line in f:
            parts = line.rstrip('\n').split('\t')
            if len(parts) != 3:
                continue
            doc, _s, text = parts
            if doc != prev:
                prev = doc
                doc_no += 1
                if doc_no > args.docs:
                    break
            text = ''.join(c for c in text if '\u4e00' <= c <= '\u9fa5')
            if not (2 <= len(text) <= 15):
                continue
            pairs = pp.syllables_of(text, word_pinyin, char_pinyin)
            if pairs is None:
                continue
            if any(c not in ids for _p, c in pairs):
                continue
            for at, (pinyin, ch) in enumerate(pairs):
                prior[pinyin][ch] += 1
                ctx = ''.join(c for _p, c in pairs[max(0, at - args.context_chars):at])
                if len(ctx) < 4:
                    continue
                pool[pinyin][ch].append((ctx, pairs, at))

    chosen = []
    for pinyin, by_char in pool.items():
        if len(by_char) < args.min_chars:
            continue
        for ch, items in by_char.items():
            for ctx, pairs, at in items[:2]:
                chosen.append((pinyin, ch, ctx, pairs, at))
        if len(chosen) > args.per_syllable * 200:
            break
    # 每个音节最多取这么多条，避免高频音节把样本占满
    per = defaultdict(int)
    samples = []
    for pinyin, ch, ctx, pairs, at in chosen:
        if per[pinyin] >= args.per_syllable:
            continue
        per[pinyin] += 1
        samples.append((pinyin, ch, ctx, pairs, at))
    print('样本 %d 条，覆盖 %d 个有歧义音节' % (len(samples), len(per)))

    def run(use_context, debias=False):
        hit = 0
        total = 0
        for pinyin, ch, ctx, pairs, at in samples:
            ctx_ids = [ids[c] for c in ctx] if use_context else [sep_id]
            pin = [ids[x] for x in pinyin] + [syl_id]
            ct = torch.tensor([ctx_ids], device=device)
            pt = torch.tensor([pin], device=device)
            with torch.no_grad():
                logits = model(ct, pt)[0, 0].clone()
            target = ids[ch]
            # **同音字内排名。** 整张表排名会被无关字淹没，也看不出上下文作用。
            allow = [ids[c] for c in pool[pinyin] if c in ids]
            allow_t = torch.tensor(allow, device=device)
            score = logits[allow_t]
            if debias:
                # 先验去偏：从打分里减掉"这个字在这个音节下有多常见"。
                # 扣掉之后最高频的字不再自动领先，剩下的分只能来自上文。
                total_p = sum(prior[pinyin].values()) or 1
                adj = []
                for c in pool[pinyin]:
                    if c not in ids:
                        continue
                    p = max(1, prior[pinyin][c]) / total_p
                    adj.append(math.log(p))
                score = score - torch.tensor(adj, device=device)
            order = allow_t[torch.argsort(score, descending=True)]
            rank = int((order == target).nonzero()[0])
            total += 1
            if rank == 0:
                hit += 1
        return hit, total

    lines = ['上下文对同音字选择的贡献', '=' * 30, '',
             '样本：语料里同一个音节对应至少 %d 个不同字的那些位置，共 %d 条。'
             % (args.min_chars, len(samples)),
             '指标：同音字集合内，正确字排第一的比例。', '']
    for label, use in (('空上文（只能靠字频）', False), ('给正确上文', True)):
        hit, total = run(use)
        lines.append('  %-22s %5.1f%%（%d/%d）'
                     % (label, 100.0 * hit / total, hit, total))
    hit0, total0 = run(False)
    hit1, _ = run(True)
    gain = 100.0 * (hit1 - hit0) / max(1, total0)
    lines.append('')
    lines.append('  上下文带来的提升：%+.1f 个百分点' % gain)
    lines.append('')
    lines.append('  —— 扣掉字频先验之后 ——')
    d0, _ = run(False, debias=True)
    d1, _ = run(True, debias=True)
    lines.append('  %-22s %5.1f%%' % ('空上文 + 去偏', 100.0 * d0 / max(1, total0)))
    lines.append('  %-22s %5.1f%%' % ('给正确上文 + 去偏', 100.0 * d1 / max(1, total0)))
    dgain = 100.0 * (d1 - d0) / max(1, total0)
    lines.append('  去偏后上下文带来的提升：%+.1f 个百分点' % dgain)
    if dgain < 3:
        lines.append('  结论：扣掉先验后模型和瞎猜差不多，上下文确实没学到。')
    elif dgain < 10:
        lines.append('  结论：扣掉先验后上下文有一点点用，但远不够主导。')
    else:
        lines.append('  结论：扣掉先验后仍能靠上下文选字，上下文在起作用。')

    text = '\n'.join(lines)
    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    io.open(args.out, 'w', encoding='utf-8', newline='\n').write(text)
    print(text)


if __name__ == '__main__':
    main()
