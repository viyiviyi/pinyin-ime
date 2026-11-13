#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
评测「拼音条件」模型：给定整串拼音，每个音节选出哪个字。

量三件事，都是输入法真正关心的：

  1. **全拼无错**：拼音和汉字一一对应时，第 1 名对不对、前 3、前 10。
  2. **注入手误**：同一句，按训练时那三种手误随机打错，再看排名。
  3. **限定同音集**：只在"这个音节能对应的汉字"里比 —— 这才是解码器的
     真实场景（候选集合本来就受拼音约束），也最接近用户看到的东西。

用法：
  python tools/dict/eval_pinyin_model.py --ckpt /tmp/pinyin-mid.model.ckpt \
      --corpus tools/dict/data/corpus-mixed-dialogue.txt --docs 300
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
    parser.add_argument('--ckpt', required=True)
    parser.add_argument('--corpus', default=pp.DEFAULT_CORPUS)
    parser.add_argument('--docs', type=int, default=300)
    parser.add_argument('--sentences', type=int, default=400)
    parser.add_argument('--typo-rate', type=float, default=0.25)
    parser.add_argument('--max-context-chars', type=int, default=80)
    parser.add_argument('--seed', type=int, default=99)
    parser.add_argument('--out', default='engine/build/pinyin-model-eval.txt')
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

    # 每个拼音音节能对应哪些字：直接来自词库，和解码器的候选集合同源
    by_syllable = {}
    for pinyin, word, _freq in words:
        if len(word) != 1:
            continue
        by_syllable.setdefault(pinyin, set()).add(word)

    # 读语料，取一批句子
    sentences = []
    with io.open(args.corpus, encoding='utf-8') as f:
        prev = None
        doc_count = 0
        cur = []
        for line in f:
            parts = line.rstrip('\n').split('\t')
            if len(parts) != 3:
                continue
            doc, _s, text = parts
            if doc != prev:
                if cur:
                    sentences.extend(cur)
                cur = []
                prev = doc
                doc_count += 1
                if doc_count > args.docs:
                    break
            text = ''.join(c for c in text if '\u4e00' <= c <= '\u9fa5')
            if not (2 <= len(text) <= 40):
                continue
            pairs = pp.syllables_of(text, word_pinyin, char_pinyin)
            if pairs is None:
                continue
            if any(c not in ids for _p, c in pairs):
                continue
            cur.append(pairs)
        if cur:
            sentences.extend(cur)
    sentences = sentences[:args.sentences]
    print('评测句子 %d 条' % len(sentences))

    chars, dim, heads, head_dim, ffn, layers = (
        cfg['CHARS'], cfg['DIM'], cfg['HEADS'], cfg['HEAD_DIM'],
        cfg['FFN'], cfg['LAYERS'])

    def layernorm(x, gain, bias, eps=pp.LAYER_NORM_EPS):
        mean = x.mean(-1, keepdim=True)
        var = x.var(-1, unbiased=False, keepdim=True)
        return (x - mean) / torch.sqrt(var + eps) * gain + bias

    def gelu(x):
        return 0.5 * x * (1.0 + torch.tanh(pp.SQRT_2_OVER_PI * (x + pp.GELU_CUBIC * x ** 3)))

    rope_base = float(cfg['ROPE_BASE'])
    inv_freq = 1.0 / (rope_base ** (torch.arange(0, head_dim, 2).float() / head_dim))

    class Model(torch.nn.Module):
        def __init__(self):
            super().__init__()
            self.E = torch.nn.Parameter(torch.empty(chars, dim))
            for l in range(layers):
                def p(name, shape):
                    setattr(self, '%s%d' % (name, l), torch.nn.Parameter(torch.empty(*shape)))
                p('Wq', (dim, dim)); p('Wk', (dim, dim)); p('Wv', (dim, dim)); p('Wo', (dim, dim))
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
            for l in range(layers):
                z = layernorm(h, getattr(self, 'ln1_g%d' % l), getattr(self, 'ln1_b%d' % l))
                q = (z @ getattr(self, 'Wq%d' % l).t()).view(b, L, heads, head_dim).transpose(1, 2)
                k = (z @ getattr(self, 'Wk%d' % l).t()).view(b, L, heads, head_dim).transpose(1, 2)
                v = (z @ getattr(self, 'Wv%d' % l).t()).view(b, L, heads, head_dim).transpose(1, 2)
                q = self.rope(q, cos, sin); k = self.rope(k, cos, sin)
                att = (q @ k.transpose(-2, -1)) / (head_dim ** 0.5)
                att = att.masked_fill(~mask, float('-inf'))
                att = torch.softmax(att, dim=-1)
                a = (att @ v).transpose(1, 2).contiguous().reshape(b, L, dim)
                h = h + a @ getattr(self, 'Wo%d' % l).t()
                z = layernorm(h, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
                h = h + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
            h = layernorm(h, self.lnf_g, self.lnf_b)
            return h @ self.E.t()

    model = Model().to(device)
    state = torch.load(args.ckpt, map_location=device, weights_only=False)
    model.load_state_dict(state['params'])
    model.eval()
    print('载入 %s（第 %d 步，验证 %.4f）'
          % (args.ckpt, int(state.get('step', 0)), float(state.get('best_val', 0))))

    rng = np.random.default_rng(args.seed)

    def run(with_typos):
        """返回 [无限制第1/前3/前10, 同音集内第1/前3, 总数]"""
        all_hit = np.zeros(3, dtype=np.int64)
        syl_hit = np.zeros(2, dtype=np.int64)
        total = 0
        for pairs in sentences:
            ctx = []
            for prev_pairs in sentences[max(0, sentences.index(pairs) - 1):
                                        sentences.index(pairs)]:
                for _p, c in prev_pairs:
                    ctx.append(ids[c])
            ctx = ctx[-args.max_context_chars:]
            seq = list(ctx) + [sep_id]
            positions = []
            targets = []
            allowed = []
            for pinyin, ch in pairs:
                letters = [ids[x] for x in pinyin]
                if with_typos and rng.random() < args.typo_rate:
                    letters = pp_corrupt(letters, rng)
                seq.extend(letters)
                seq.append(syl_id)
                positions.append(len(seq) - 1)
                targets.append(ids[ch])
                allowed.append(by_syllable.get(pinyin, set()))
            idx = torch.tensor([seq], dtype=torch.long, device=device)
            mask = torch.ones(1, 1, 1, len(seq), dtype=torch.bool, device=device)
            with torch.no_grad():
                logits = model(idx, mask)[0]
            for pos, target, allow in zip(positions, targets, allowed):
                row = logits[pos]
                order = torch.argsort(row, descending=True)
                rank = int((order == target).nonzero()[0])
                if rank == 0:
                    all_hit[0] += 1
                if rank < 3:
                    all_hit[1] += 1
                if rank < 10:
                    all_hit[2] += 1
                # 同音集内
                allow_ids = [ids[c] for c in allow if c in ids]
                # 目标字可能不在单字表里那个读音下（多音字在词里读另一音），
                # 这种样本对"同音集"这一项没有意义，跳过而不是崩。
                if allow_ids and target in allow_ids:
                    allow_scores = row[torch.tensor(allow_ids, device=device)]
                    allow_order = torch.tensor(allow_ids, device=device)[
                        torch.argsort(allow_scores, descending=True)]
                    r2 = int((allow_order == target).nonzero()[0])
                    if r2 == 0:
                        syl_hit[0] += 1
                    if r2 < 3:
                        syl_hit[1] += 1
                total += 1
        return all_hit, syl_hit, total

    def pp_corrupt(letter_ids, rng_):
        if len(letter_ids) < 2:
            return list(letter_ids)
        kind = rng_.integers(0, 3)
        out = list(letter_ids)
        if kind == 0:
            i = int(rng_.integers(0, len(out)))
            out.insert(i, out[i])
            return out
        if kind == 1:
            i = int(rng_.integers(1, len(out)))
            del out[i]
            return out
        i = int(rng_.integers(0, len(out)))
        ch = tokens[out[i]]
        near = pp.ADJACENT.get(ch, '')
        if not near:
            return out
        out[i] = ids[near[int(rng_.integers(0, len(near)))]]
        return out

    lines = ['拼音条件模型评测：给定整串拼音，每个音节选字', '=' * 44, '']
    for label, typo in (('全拼无错', False), ('注入手误（每个音节 25% 概率）', True)):
        all_hit, syl_hit, total = run(typo)
        lines.append('%s（%d 个音节）' % (label, total))
        lines.append('  整张字表：第 1 %.1f%%  前 3 %.1f%%  前 10 %.1f%%'
                     % (100.0 * all_hit[0] / total, 100.0 * all_hit[1] / total,
                        100.0 * all_hit[2] / total))
        lines.append('  限定同音集：第 1 %.1f%%  前 3 %.1f%%'
                     % (100.0 * syl_hit[0] / total, 100.0 * syl_hit[1] / total))
        lines.append('')

    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    io.open(args.out, 'w', encoding='utf-8', newline='\n').write('\n'.join(lines))
    print('\n'.join(lines))


if __name__ == '__main__':
    main()
