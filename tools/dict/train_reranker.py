#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
训练候选重排器：一次前向给一批候选打分，按上下文排对顺序。

和原来那个"逐音节从 7000 字生成"的模型的分工：

  旧模型：输入拼音，自己生成字。每多一种切法就多一次前向，手机上要一秒。
  这个：  候选由词库给好，它只负责排序。**一次前向**打完所有候选的分数。

输入序列：

  [上文汉字...][SEP] [用户敲的拼音字母][SEP] [候选1的字][END] [候选2的字][END] ...

每个 [END] 位置输出一个标量，对同一批候选做 logistic。训练目标两条：

  1. 正确候选排第一（交叉熵）；
  2. 与正确候选**同音**的那些排在其他候选前面（组对比）。

为什么要带拼音：上一版只有 [上文][候选词]，模型看不到"用户敲了什么"，
于是"输对"和"输错"在它眼里没有区别，只能退化成按词频排。带上拼音之后，
"这个候选和敲的字母对不对得上"成了它必须判断的事。

为什么要打乱候选：导出时把候选顺序打乱，模型不能靠"谁排在前面"作弊；
它的全部依据只能是上文和拼音。

用法：
  python tools/dict/train_reranker.py --data engine/build/rerank-data.csv \
      --out tools-cache/reranker.model
  python tools/dict/train_reranker.py --eval-only   # 读回已有模型，分形态报排名

**评估结论（2026-11，验证集 1877 条、按词划分）：不接入。**

| 形态 | 原第 1 | 重排后第 1 | 差 |
|---|---|---|---|
| 完整 | 96.5% | 92.0% | -4.5 |
| 漏字母 | 86.5% | 84.2% | -2.3 |
| 多字母 | 93.2% | 89.2% | -4.0 |
| 打错字母 | 84.3% | 78.5% | -5.8 |
| 全简拼 | 31.8% | 37.5% | +5.7 |
| 合计 | 78.5% | 76.5% | -2.0 |

只有全简拼一档变好，其余全退。根因在设计上：这个模型的输入只有
[上文][候选词]，**完全没有拼音**。所以它在"这个拼音打错了一个字母"这种场景里
没有任何信息，只能靠词频和上文猜，而那正是词库的模糊匹配已经在做的事；
反过来在完整输入上，它把词库 + 主模型 + 用户学习一起算出来的首位压掉了。

要让决策头真正有价值，输入里必须带拼音（[上文][拼音][候选…]），那是另一个
模型、另一次训练，且与"让上文参与选字"是同一件事。这里保留脚本与数据导出，
作为这条路的评估工具与结论证据，运行时一行都不接。
"""
import argparse
import csv
import io
import json
import math
import os
import struct
import sys
import time
from collections import defaultdict

import numpy as np
import torch

BUCKET_MIN = 1.0
BUCKET_WIDTH = 2.0
BUCKET_COUNT = 10


def bucket_of(score):
    """引擎分 → 档位字符（0~9）。和 Java 侧同一个公式，两边必须一致。"""
    index = int((score - BUCKET_MIN) / BUCKET_WIDTH)
    if index < 0:
        index = 0
    if index >= BUCKET_COUNT:
        index = BUCKET_COUNT - 1
    return str(index)


HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp

DICT_PATH = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.dict')


def layernorm(x, gain, bias, eps=pp.LAYER_NORM_EPS):
    mean = x.mean(-1, keepdim=True)
    var = x.var(-1, unbiased=False, keepdim=True)
    return (x - mean) / torch.sqrt(var + eps) * gain + bias


def gelu(x):
    return 0.5 * x * (1.0 + torch.tanh(pp.SQRT_2_OVER_PI * (x + pp.GELU_CUBIC * x ** 3)))


class Reranker(torch.nn.Module):
    """候选重排器：一次前向给所有候选打分。

    和主模型的分工是这件事的关键。主模型输出全词表的"下一个字是谁"，
    候选之间再比大小；这里直接把候选当成选项，只在每个 [END] 位置取一个
    标量，同一批候选做 softmax，训练目标就是"上下文下选哪个"。没有别的
    路可走，这是和 Jev 决策头最接近的做法。
    """

    def __init__(self, chars, dim, heads, layers, ffn, rope_base):
        super().__init__()
        self.dim, self.heads, self.layers, self.ffn = dim, heads, layers, ffn
        self.head_dim = dim // heads
        self.E = torch.nn.Parameter(torch.empty(chars, dim).normal_(0, 0.02))
        for l in range(layers):
            def p(name, shape):
                setattr(self, '%s%d' % (name, l),
                        torch.nn.Parameter(torch.empty(*shape).normal_(0, 0.02)))
            p('Wq', (dim, dim)); p('Wk', (dim, dim))
            p('Wv', (dim, dim)); p('Wo', (dim, dim))
            setattr(self, 'ln1_g%d' % l, torch.nn.Parameter(torch.ones(dim)))
            setattr(self, 'ln1_b%d' % l, torch.nn.Parameter(torch.zeros(dim)))
            p('Wf1', (ffn, dim)); p('Wf2', (dim, ffn))
            setattr(self, 'ln2_g%d' % l, torch.nn.Parameter(torch.ones(dim)))
            setattr(self, 'ln2_b%d' % l, torch.nn.Parameter(torch.zeros(dim)))
        self.lnf_g = torch.nn.Parameter(torch.ones(dim))
        self.lnf_b = torch.nn.Parameter(torch.zeros(dim))
        self.score_w = torch.nn.Parameter(torch.empty(dim).normal_(0, 0.02))
        self.register_buffer(
            'inv_freq',
            1.0 / (rope_base ** (torch.arange(0, self.head_dim, 2).float()
                                 / self.head_dim)))

    def rope(self, x, cos, sin):
        half = self.head_dim // 2
        x1 = x[..., :half]; x2 = x[..., half:]
        return torch.cat([x1 * cos - x2 * sin, x1 * sin + x2 * cos], dim=-1)

    def forward(self, idx, valid, sel):
        b, L = idx.shape
        h = self.E[idx]
        cos = torch.cos(torch.outer(torch.arange(L, device=idx.device).float(),
                                    self.inv_freq))[None, None]
        sin = torch.sin(torch.outer(torch.arange(L, device=idx.device).float(),
                                    self.inv_freq))[None, None]
        mask = valid[:, None, None, :]
        for l in range(self.layers):
            z = layernorm(h, getattr(self, 'ln1_g%d' % l), getattr(self, 'ln1_b%d' % l))
            q = (z @ getattr(self, 'Wq%d' % l).t()).view(b, L, self.heads, self.head_dim).transpose(1, 2)
            k = (z @ getattr(self, 'Wk%d' % l).t()).view(b, L, self.heads, self.head_dim).transpose(1, 2)
            v = (z @ getattr(self, 'Wv%d' % l).t()).view(b, L, self.heads, self.head_dim).transpose(1, 2)
            q = self.rope(q, cos, sin); k = self.rope(k, cos, sin)
            att = (q @ k.transpose(-2, -1)) / (self.head_dim ** 0.5)
            att = att.masked_fill(~mask, float('-inf'))
            att = torch.softmax(att, dim=-1)
            a = (att @ v).transpose(1, 2).contiguous().reshape(b, L, self.dim)
            h = h + a @ getattr(self, 'Wo%d' % l).t()
            z = layernorm(h, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
            h = h + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
        h = layernorm(h, self.lnf_g, self.lnf_b)
        return (h[sel] @ self.score_w), sel


def build_tokens(words, cfg):
    """给重排器用的词表：字符表 + 26 个拼音字母 + 三个专用标记。

    字母必须进词表：这一版模型的输入带着"用户到底敲了什么"，那是判断
    "输对/输错"的唯一依据。放在专用标记之前，字符那一段的 id 保持不变。
    """
    base = pp.build_vocab(words, cfg)
    specials = base[-3:]
    letters = list('abcdefghijklmnopqrstuvwxyz')
    # 10 个引擎分档位（'0'~'9'）。候选顺序会被打乱，但"引擎给它的分"不能丢：
    # 没有这个信息，模型只能从语料里重新学"哪个词常见"，那件事它学不过词频表。
    buckets = list('0123456789')
    tokens = base[:-3] + letters + buckets + specials
    sep_id = len(tokens) - 3
    end_id = len(tokens) - 2
    pad_id = len(tokens) - 1
    return tokens, sep_id, end_id, pad_id, len(tokens) + 1


def load_make_batch(encoded, picks, sep_id, end_id, device, max_len=None):
    """按 picks 拼一批序列：[上文][SEP][拼音][SEP][候选1][END][候选2][END]…"""
    seqs, cand_pos, targets, homos = [], [], [], []
    for i in picks:
        ctx, pinyin, cands, correct, homo = encoded[i]
        seq = list(ctx) + [sep_id] + list(pinyin) + [sep_id]
        ends = []
        for cand in cands:
            seq.extend(cand)
            seq.append(end_id)
            ends.append(len(seq) - 1)
        seqs.append(seq)
        cand_pos.append(ends)
        targets.append(correct)
        homos.append(homo)
    L = max(len(s) for s in seqs) if max_len is None else max_len
    idx = np.zeros((len(seqs), L), dtype=np.int64)
    valid = np.zeros((len(seqs), L), dtype=bool)
    sel = np.zeros((len(seqs), L), dtype=bool)
    for i, s in enumerate(seqs):
        idx[i, :len(s)] = s
        valid[i, :len(s)] = True
        for p in cand_pos[i]:
            sel[i, p] = True
    return (torch.from_numpy(idx).to(device),
            torch.from_numpy(valid).to(device),
            torch.from_numpy(sel).to(device),
            targets, homos)


def load_exported(path, model):
    """把导出的 RRN1 读回模型参数，供 --eval-only 用。

    <p>导出格式是给 Java 读的，没有 torch 的键名，所以这里按写入顺序反推。
    读回来只为了评估，不参与训练，不需要可写。
    """
    data = io.open(path, 'rb').read()
    at = 4  # magic 'RRN1'
    _version = struct.unpack_from('>H', data, at)[0]; at += 2
    n_tokens = struct.unpack_from('>i', data, at)[0]; at += 4
    _hash = struct.unpack_from('>q', data, at)[0]; at += 8
    dim, heads, layers, ffn, _sep, _end = struct.unpack_from('>6i', data, at)
    at += 24
    chars = n_tokens + 1  # 导出写的是 len(tokens)，E 比它多一行

    def take(n):
        nonlocal at
        arr = np.frombuffer(data, dtype='<f4', count=n, offset=at).copy()
        at += n * 4
        return torch.from_numpy(arr)

    state = {
        'E': take(chars * dim).reshape(chars, dim),
        'score_w': take(dim),
    }
    for l in range(layers):
        for name, shape in (('Wq', (dim, dim)), ('Wk', (dim, dim)), ('Wv', (dim, dim)),
                            ('Wo', (dim, dim)), ('Wf1', (ffn, dim)), ('Wf2', (dim, ffn))):
            state['%s%d' % (name, l)] = take(int(np.prod(shape))).reshape(shape)
        for name in ('ln1_g', 'ln1_b', 'ln2_g', 'ln2_b'):
            state['%s%d' % (name, l)] = take(dim)
    for name in ('lnf_g', 'lnf_b'):
        state[name] = take(dim)
    model.load_state_dict(state, strict=False)  # inv_freq 是算出来的，文件里没有
    return model


def augment_context(ctx, rng):
    """把一段上文弄"不连续"：截短、打乱前半、随机丢字。

    真实输入的上文从来不是整齐的：切到别的窗口再回来、引用半句、从句子中间开始。
    模型只在"完整连续的 12 个字"上训练，遇到这些就会退化成看词频。
    """
    if len(ctx) < 6:
        return ctx
    pick = rng.random()
    if pick < 0.35:
        keep = int(rng.integers(2, len(ctx) + 1))
        return ctx[-keep:]
    if pick < 0.65:
        half = len(ctx) // 2
        head = list(ctx[:half])
        rng.shuffle(head)
        return head + ctx[half:]
    if pick < 0.85:
        return [c for c in ctx if rng.random() > 0.3]
    return ctx


def load_rows(path):
    """读导出数据，按 sample 分组。每组 = (上文, [候选...], 正确下标)。"""
    groups = defaultdict(lambda: {'kind': '', 'pinyin': '', 'context': '',
                                  'words': [], 'homo': [], 'scores': [],
                                  'rank': [], 'correct': -1})
    with io.open(path, encoding='utf-8', newline='') as f:
        reader = csv.DictReader(f)
        for row in reader:
            sid = row['sample']
            g = groups[sid]
            g['kind'] = row['kind']
            g['pinyin'] = row['pinyin']
            g['context'] = row['context']
            g['words'].append(row['word'])
            g['homo'].append(row.get('homo') == '1')
            try:
                g['scores'].append(float(row.get('score') or 0.0))
            except ValueError:
                g['scores'].append(0.0)
            try:
                g['rank'].append(int(row.get('rank') or 0))
            except ValueError:
                g['rank'].append(len(g['words']) - 1)
            if row['correct'] == '1':
                g['correct'] = len(g['words']) - 1
    return [g for g in groups.values() if g['correct'] >= 0 and len(g['words']) >= 2]


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--data', default='engine/build/rerank-data.csv')
    parser.add_argument('--out', default='tools-cache/reranker.model')
    parser.add_argument('--model', default='tools-cache/reranker.model',
                        help='--eval-only 时要读回的模型文件')
    parser.add_argument('--eval-only', action='store_true',
                        help='不训练，直接读回模型文件做评估')
    parser.add_argument('--augment', type=float, default=0.5,
                        help='训练时多大比例的样本用"打乱过的上文"。0 表示关掉。'
                             '真实输入的上文经常不连续（切窗口、换句、引用），'
                             '所以训练时把上文截短、打乱前段、随机丢字，'
                             '让模型学会在不完整的上文上判断。')
    parser.add_argument('--steps', type=int, default=20000)
    parser.add_argument('--batch', type=int, default=16)
    parser.add_argument('--lr', type=float, default=1e-3)
    parser.add_argument('--max-candidates', type=int, default=40,
                        help='每条只用前多少个候选。100 个时序列太长，训练慢；'
                             '重排要解决的是"好候选排在后面"，前 40 已经覆盖大部分场景')
    parser.add_argument('--max-context', type=int, default=16)
    parser.add_argument('--max-word', type=int, default=4)
    parser.add_argument('--max-pinyin', type=int, default=32,
                        help='拼音串最多喂几个字母')
    parser.add_argument('--homo-weight', type=float, default=0.5,
                        help='同音组对比损失的权重：目标排第一之外，还要让同音的'
                             '候选整体排在其他候选前面')
    parser.add_argument('--dim', type=int, default=208)
    parser.add_argument('--heads', type=int, default=4)
    parser.add_argument('--layers', type=int, default=3)
    parser.add_argument('--ffn', type=int, default=832)
    parser.add_argument('--report-every', type=int, default=500)
    parser.add_argument('--val-every', type=int, default=2000)
    parser.add_argument('--seed', type=int, default=11)
    args = parser.parse_args()

    torch.manual_seed(args.seed)
    device = 'cuda' if torch.cuda.is_available() else 'cpu'
    started = time.time()

    print('== 1/5 读词表 ==')
    words = pp.read_dict(DICT_PATH)
    cfg = pp.load_config(words)
    tokens, sep_id, end_id, pad_id, chars = build_tokens(words, cfg)
    ids = {t: i for i, t in enumerate(tokens)}
    print('  字表 %d（含 26 个拼音字母），分隔 %d，候选结束 %d'
          % (chars, sep_id, end_id))

    print('== 2/5 读数据 ==')
    groups = load_rows(args.data)
    print('  可用样本 %d 条' % len(groups))
    if not groups:
        raise SystemExit('没有可用样本')

    # 只留候选里全是字表内单字的（有英文候选就跳过，这个模型只管中文）
    def encode(g):
        ctx = [ids[c] for c in g['context'][-args.max_context:] if c in ids]
        # 拼音只留字母和撇号：那是用户真正敲的东西，手误也照原样留着。
        pinyin = [ids[c] for c in g['pinyin'][:args.max_pinyin] if c in ids]
        cands, homo, scores = [], [], []
        correct = -1
        for i, w in enumerate(g['words'][:args.max_candidates]):
            if not w or any(c not in ids for c in w) or len(w) > args.max_word:
                continue
            bucket = ids.get(bucket_of(g['scores'][i]))
            if bucket is None:
                continue
            cands.append([bucket] + [ids[c] for c in w])
            homo.append(g['homo'][i])
            scores.append(g['rank'][i])
            if i == g['correct']:
                correct = len(cands) - 1
        # 正确候选必须还在筛选后的列表里
        if correct < 0 or len(cands) < 2:
            return None
        return ctx, pinyin, cands, correct, homo, scores

    encoded = []
    base_scores = []
    keys = []
    for g in groups:
        item = encode(g)
        if item is not None and len(item[2]) >= 2:
            encoded.append(item[:5])
            base_scores.append(item[5])
            keys.append(g['words'][g['correct']])
    print('  编码后 %d 条，平均候选 %.1f 个，平均拼音 %d 个字母'
          % (len(encoded), np.mean([len(c) for _x, _p, c, _y, _h in encoded]),
             np.mean([len(p) for _x, p, _c, _y, _h in encoded])))
    contrast = sum(1 for e in encoded
                   if any(e[4]) and not all(e[4]))
    print('  带同音对比的样本 %d 条（%.1f%%）'
          % (contrast, 100.0 * contrast / max(1, len(encoded))))

    # **按词划分训练/验证。** 同一个词会导出五种输入形态（完整、漏、多、打错、
    # 简拼），按样本随机分会把同一个词的不同形态同时塞进两边，验证分数虚高。
    uniq = sorted(set(keys))
    rng = np.random.default_rng(args.seed)
    perm = rng.permutation(len(uniq))
    n_val = max(1, int(len(uniq) * 0.1))
    val_keys = set(uniq[i] for i in perm[:n_val])
    val_idx = np.array([i for i, k in enumerate(keys) if k in val_keys])
    train_idx = np.array([i for i, k in enumerate(keys) if k not in val_keys])
    print('  训练 %d 条（%d 个词），验证 %d 条（%d 个词）'
          % (len(train_idx), len(uniq) - n_val, len(val_idx), n_val))

    print('== 3/5 建模型 ==')
    model = Reranker(chars, args.dim, args.heads, args.layers, args.ffn,
                     float(cfg['ROPE_BASE'])).to(device)
    if args.eval_only:
        load_exported(args.model, model)
        print('  从 %s 读回权重' % args.model)
    params = sum(p.numel() for p in model.parameters())
    print('  参数量 %d（%.2f M）' % (params, params / 1e6))
    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.01,
                            betas=(0.9, 0.95), eps=1e-8)

    def make_batch(picks):
        return load_make_batch(encoded, picks, sep_id, end_id, device)

    def loss_of(picks, rng_):
        if augmented is not None and rng_ is not None:
            items = [augmented[i] if rng_.random() < args.augment else encoded[i]
                     for i in picks]
            idx, valid, sel, targets, homos = load_make_batch(
                items, list(range(len(items))), sep_id, end_id, device)
        else:
            idx, valid, sel, targets, homos = make_batch(picks)
        scores, _ = model(idx, valid, sel)
        # 每条样本的候选数不同，按候选分组算损失
        counts = [len(e[2]) for e in [encoded[i] for i in picks]]
        losses = []
        at = 0
        for n, t, homo in zip(counts, targets, homos):
            chunk = scores[at:at + n]
            at += n
            loss = torch.nn.functional.cross_entropy(
                chunk[None], torch.tensor([t], device=device))
            # 同音组对比：把"同音的那一批"当成一个整体，要求它排在其他候选前面。
            # 这是用户要的第二条 —— 目标排第一，同音的排在其他候选之前。
            mask = torch.tensor(homo[:n], dtype=torch.bool, device=device)
            if mask.any() and (~mask).any():
                lse_all = torch.logsumexp(chunk, 0)
                lse_homo = torch.logsumexp(chunk[mask], 0)
                loss = loss + args.homo_weight * (lse_all - lse_homo)
            losses.append(loss)
        return torch.stack(losses).mean()

    def lr_at(step):
        if step < 300:
            return args.lr * (step + 1) / 300
        t = min(1.0, max(0.0, (step - 300) / max(1, args.steps - 300)))
        return args.lr * (0.05 + 0.95 * 0.5 * (1 + math.cos(math.pi * t)))

    augmented = None
    if not args.eval_only and args.augment > 0:
        aug_rng = np.random.default_rng(args.seed + 7)
        augmented = [(augment_context(ctx, aug_rng), pinyin, cands, correct, homo)
                     for ctx, pinyin, cands, correct, homo in encoded]
        print('  上文增强：每批 %.0f%% 的样本用截短/打乱/丢字后的上文'
              % (args.augment * 100))

    if args.eval_only:
        print('== 4/5 跳过训练，直接评估 ==')
    else:
        print('== 4/5 训练 ==')
        best_val = float('inf')
        best_state = {k: v.detach().clone() for k, v in model.state_dict().items()}
        best_step = 0
        t0 = time.time()
        tr_rng = np.random.default_rng(args.seed + 1)
        for step in range(args.steps):
            model.train()
            for g in opt.param_groups:
                g['lr'] = lr_at(step)
            pick = tr_rng.integers(0, len(train_idx), size=args.batch)
            loss = loss_of([train_idx[i] for i in pick], tr_rng)
            opt.zero_grad(set_to_none=True)
            loss.backward()
            torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
            opt.step()
            if step % args.report_every == 0:
                rate = (step + 1) / max(1e-9, time.time() - t0)
                print('  step %6d  loss %.4f  %.1f 步/秒' % (step, float(loss), rate))
            if step > 0 and step % args.val_every == 0:
                model.eval()
                with torch.no_grad():
                    va_rng = np.random.default_rng(args.seed + 2 + step)
                    picks = [val_idx[i] for i in
                             va_rng.integers(0, len(val_idx), min(16, len(val_idx)))]
                    va = float(loss_of(picks, tr_rng))
                print('  >>> 验证 %.4f' % va)
                if va < best_val:
                    best_val = va
                    best_state = {k: v.detach().clone() for k, v in model.state_dict().items()}
                    best_step = step
                model.train()

        model.load_state_dict(best_state)
        print('  用第 %d 步的权重（验证 %.4f）' % (best_step, best_val))

    # 排序质量：正确候选排第一的比例，和"候选原来的顺序"对比。
    # 原来的顺序就是词库先验，重排的全部价值都体现在这两个数的差上。
    # 分形态报，因为五种输入的结果差得很远（完整 89%，打错只有 67%）。
    print('== 排序质量 ==')
    model.eval()
    stats = {}
    bylen = {}
    with torch.no_grad():
        for at in range(0, len(val_idx), 16):
            picks = val_idx[at:at + 16]
            idx, valid, sel, targets, homos = make_batch(list(picks))
            scores, _ = model(idx, valid, sel)
            offset = 0
            for n, t, homo, i in zip([len(encoded[j][2]) for j in picks],
                                     targets, homos, picks):
                chunk = scores[offset:offset + n]
                offset += n
                order = torch.argsort(chunk, descending=True)
                rank = int((order == t).nonzero()[0])
                # 基线：引擎原来的排位（导出时记下的 rank，打乱前的顺序）。
                base_rank = base_scores[i][t]
                kind = groups[i]['kind']
                s = stats.setdefault(kind, {'n': 0, 'base1': 0, 'base3': 0,
                                            're1': 0, 're3': 0,
                                            'homo_n': 0, 'homo1': 0})
                s['n'] += 1
                s['base1'] += 1 if base_rank == 0 else 0
                s['base3'] += 1 if base_rank < 3 else 0
                s['re1'] += 1 if rank == 0 else 0
                s['re3'] += 1 if rank < 3 else 0
                # 同音对比样本：目标排第一才算真的会靠上下文消歧。
                if any(homo) and not all(homo):
                    s['homo_n'] += 1
                    s['homo1'] += 1 if rank == 0 else 0
                # 按目标词长度分开看：单字靠上下文选字，词靠成词先验，两者不是一回事。
                length = len(groups[i]['words'][groups[i]['correct']])
                b = bylen.setdefault(length, {'n': 0, 'base1': 0, 're1': 0})
                b['n'] += 1
                b['base1'] += 1 if base_rank == 0 else 0
                b['re1'] += 1 if rank == 0 else 0
    print('  目标长度  样本   引擎第1   重排后第1')
    for length in sorted(bylen):
        b = bylen[length]
        print('  %-8d %5d  %7.1f%%  %8.1f%%'
              % (length, b['n'], 100.0 * b['base1'] / b['n'],
                 100.0 * b['re1'] / b['n']))
    print()
    print('  形态        样本   引擎第1   重排后第1   引擎前3   重排后前3   同音消歧')
    order_of_kinds = ['完整', '漏字母', '多字母', '打错字母', '全简拼']
    keys = [k for k in order_of_kinds if k in stats] + \
           [k for k in stats if k not in order_of_kinds]
    total = {'n': 0, 'base1': 0, 'base3': 0, 're1': 0, 're3': 0,
             'homo_n': 0, 'homo1': 0}
    for k in keys:
        s = stats[k]
        print('  %-10s %5d  %7.1f%%  %8.1f%%  %7.1f%%  %8.1f%%   %6s'
              % (k, s['n'], 100.0 * s['base1'] / s['n'], 100.0 * s['re1'] / s['n'],
                 100.0 * s['base3'] / s['n'], 100.0 * s['re3'] / s['n'],
                 '%.1f%%' % (100.0 * s['homo1'] / s['homo_n']) if s['homo_n'] else '-'))
        for f in ('n', 'base1', 'base3', 're1', 're3', 'homo_n', 'homo1'):
            total[f] += s[f]
    n = total['n']
    print('  %-10s %5d  %7.1f%%  %8.1f%%  %7.1f%%  %8.1f%%   %6s'
          % ('合计', n, 100.0 * total['base1'] / n, 100.0 * total['re1'] / n,
             100.0 * total['base3'] / n, 100.0 * total['re3'] / n,
             '%.1f%%' % (100.0 * total['homo1'] / total['homo_n'])
             if total['homo_n'] else '-'))

    # 耗时：手机上重排要挤进"停手 160 毫秒出候选"这个窗口，先量桌面 CPU。
    # 手机大约是这个数的 2~3 倍。
    cpu = Reranker(chars, args.dim, args.heads, args.layers, args.ffn,
                   float(cfg['ROPE_BASE']))
    cpu.load_state_dict({k: v.detach().cpu() for k, v in model.state_dict().items()})
    cpu.eval()
    probe = sorted(val_idx, key=lambda i: -sum(len(c) for c in encoded[i][2]))[:1]
    with torch.no_grad():
        idx, valid, sel, _t, _h = load_make_batch(encoded, probe, sep_id, end_id, 'cpu')
        cpu(idx, valid, sel)
        t0 = time.time()
        for _ in range(10):
            cpu(idx, valid, sel)
        cost = (time.time() - t0) / 10.0
    print('  最长样本 %d 个 token，CPU 一次前向 %.1f 毫秒（手机约 %.0f~%.0f 毫秒）'
          % (idx.shape[1], cost * 1000, cost * 2000, cost * 3000))

    print('== 5/5 导出 ==')
    export(args.out, model.state_dict(), tokens, args, sep_id, end_id)
    print('  用时 %.1f 分钟' % ((time.time() - started) / 60.0))


def export(path, state, tokens, args, sep_id, end_id):
    """导出给 Java 读的格式：头部 + 字嵌入 + 层权重 + 打分的向量。"""
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with io.open(path, 'wb') as f:
        f.write(b'RRN1')
        f.write(struct.pack('>H', 1))
        f.write(struct.pack('>i', len(tokens)))
        f.write(struct.pack('>q', pretrain_hash(tokens)))
        f.write(struct.pack('>i', args.dim))
        f.write(struct.pack('>i', args.heads))
        f.write(struct.pack('>i', args.layers))
        f.write(struct.pack('>i', args.ffn))
        f.write(struct.pack('>i', sep_id))
        f.write(struct.pack('>i', end_id))
        for key in ('E', 'score_w'):
            f.write(np.asarray(state[key].cpu().numpy(), dtype='<f4').tobytes())
        for l in range(args.layers):
            for name in ('Wq', 'Wk', 'Wv', 'Wo', 'Wf1', 'Wf2'):
                f.write(np.asarray(state['%s%d' % (name, l)].cpu().numpy(),
                                   dtype='<f4').tobytes())
            for name in ('ln1_g', 'ln1_b', 'ln2_g', 'ln2_b'):
                f.write(np.asarray(state['%s%d' % (name, l)].cpu().numpy(),
                                   dtype='<f4').tobytes())
        for key in ('lnf_g', 'lnf_b'):
            f.write(np.asarray(state[key].cpu().numpy(), dtype='<f4').tobytes())
    print('  %s  (%.1f MB)' % (path, os.path.getsize(path) / 1048576.0))


def pretrain_hash(tokens):
    h = 1469598103934665603
    for t in tokens:
        for ch in t.encode('utf-8'):
            h ^= ch
            h = (h * 1099511628211) & 0xFFFFFFFFFFFFFFFF
    return h if h < (1 << 63) else h - (1 << 64)


if __name__ == '__main__':
    main()
