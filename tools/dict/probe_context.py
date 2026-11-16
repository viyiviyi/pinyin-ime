#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
量上下文到底有没有参与：同一串拼音，换不同的上文，模型的选字变不变。

两件事一起量：

  1. **top1 变化**：同一串拼音配 20 条不同的真实上文（外加一条空上文），
     看每个音节位置的第一个字有多少种。如果始终只有一种，说明模型对同一
     拼音给出的答案和上文无关。
  2. **注意力占比**：最后一个音节位置（[SYL]）把注意力分给"上文汉字"的
     比例。占比接近 0 就是结构上没在用上文。

用法：
  python tools/dict/probe_context.py --ckpt tools-cache/pinyin-py-v12.model.ckpt
"""
import argparse
import io
import os
import sys

import numpy as np
import torch

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--ckpt', default='tools-cache/pinyin-py-v12.model.ckpt')
    parser.add_argument('--corpus', default=pp.DEFAULT_CORPUS)
    parser.add_argument('--docs', type=int, default=200)
    parser.add_argument('--contexts', type=int, default=20)
    parser.add_argument('--out', default='engine/build/context-effect.txt')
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
            # v12 起解拼音和纯上文各有一个输出头。这里只看解拼音那条，用 O。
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

        def forward(self, idx, mask):
            b, L = idx.shape
            h = self.E[idx]
            cos = torch.cos(torch.outer(torch.arange(L, device=idx.device).float(),
                                        inv_freq.to(idx.device)))[None, None]
            sin = torch.sin(torch.outer(torch.arange(L, device=idx.device).float(),
                                        inv_freq.to(idx.device)))[None, None]
            attn = None
            for l in range(layers):
                z = layernorm(h, getattr(self, 'ln1_g%d' % l), getattr(self, 'ln1_b%d' % l))
                q = (z @ getattr(self, 'Wq%d' % l).t()).view(b, L, heads, head_dim).transpose(1, 2)
                k = (z @ getattr(self, 'Wk%d' % l).t()).view(b, L, heads, head_dim).transpose(1, 2)
                v = (z @ getattr(self, 'Wv%d' % l).t()).view(b, L, heads, head_dim).transpose(1, 2)
                q = self.rope(q, cos, sin); k = self.rope(k, cos, sin)
                att = (q @ k.transpose(-2, -1)) / (head_dim ** 0.5)
                att = att.masked_fill(~mask, float('-inf'))
                att = torch.softmax(att, dim=-1)
                attn = att
                a = (att @ v).transpose(1, 2).contiguous().reshape(b, L, dim)
                h = h + a @ getattr(self, 'Wo%d' % l).t()
                z = layernorm(h, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
                h = h + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
            h = layernorm(h, self.lnf_g, self.lnf_b)
            return h @ self.O.t(), attn

    model = Model().to(device)
    state = torch.load(args.ckpt, map_location=device, weights_only=False)
    model.load_state_dict(state['params'])
    model.eval()
    print('载入 %s（第 %d 步）' % (args.ckpt, int(state.get('step', 0))))

    # 从语料取真实的句子末尾当上文
    contexts = []
    with io.open(args.corpus, encoding='utf-8') as f:
        prev = None
        for line in f:
            parts = line.rstrip('\n').split('\t')
            if len(parts) != 3:
                continue
            doc, _s, text = parts
            if doc != prev:
                prev = doc
                if len(contexts) >= args.docs:
                    break
            text = ''.join(c for c in text if '\u4e00' <= c <= '\u9fa5')
            if len(text) < 6:
                continue
            tail = text[-6:]
            if any(c not in ids for c in tail):
                continue
            contexts.append(tail)
    print('上文候选 %d 条' % len(contexts))

    cases = [
        ('youqu', ['you', 'qu']),
        ('shijian', ['shi', 'jian']),
        ('gongsi', ['gong', 'si']),
        ('women', ['wo', 'men']),
        ('kaipiao', ['kai', 'piao']),
        ('jintian', ['jin', 'tian']),
        ('shuoming', ['shuo', 'ming']),
    ]
    lines = ['上下文有没有参与', '=' * 30, '',
             '同一串拼音配 %d 条不同真实上文（外加一条空上文），看每个音节位置的第一个字。'
             % min(args.contexts, len(contexts)), '']

    for case, typed in cases:

        tops = []
        attn_shares = []
        for ctx_text in [''] + contexts[:args.contexts]:
            ctx = [ids[c] for c in ctx_text] if ctx_text else []
            seq = list(ctx) + [sep_id]
            positions = []
            for pinyin in typed:
                seq.extend(ids[x] for x in pinyin)
                seq.append(syl_id)
                positions.append(len(seq) - 1)
            idx = torch.tensor([seq], dtype=torch.long, device=device)
            mask = torch.ones(1, 1, 1, len(seq), dtype=torch.bool, device=device)
            with torch.no_grad():
                logits, att = model(idx, mask)
            row = logits[0]
            picked = []
            for pos in positions:
                top = int(torch.argmax(row[pos]))
                picked.append(tokens[top])
            tops.append(''.join(picked))
            # 最后一个 [SYL] 位置，各头平均，分给上文汉字（含 SEP 之前）的比例
            last = positions[-1]
            if ctx:
                share = float(att[0, :, last, :len(ctx)].mean())
            else:
                share = 0.0
            attn_shares.append(share)

        uniq = sorted(set(tops))
        lines.append('%s（%s）' % (case, ' '.join(typed)))
        lines.append('  不同上文 %d 条，出来 %d 种答案' % (len(tops), len(uniq)))
        for u in uniq:
            lines.append('    %s  ×%d' % (u, tops.count(u)))
        lines.append('  第一个字随上文变化的条数：%d'
                     % (len(set(t[0] for t in tops)) - 1))
        lines.append('  注意力分给上文的平均比例：%.1f%%'
                     % (100.0 * float(np.mean(attn_shares))))
        lines.append('  空上文时：%s' % tops[0])
        lines.append('')

    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    io.open(args.out, 'w', encoding='utf-8', newline='\n').write('\n'.join(lines))
    print('\n'.join(lines))


if __name__ == '__main__':
    main()
