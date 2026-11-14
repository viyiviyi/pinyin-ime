#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
训练「带拼音输入」的模型：一次前向看完整串拼音，在每个音节边界输出汉字分布。

为什么换成这个形状
------------------
上一版的模型只吃汉字：给定已上屏的汉字，预测下一个汉字。它有两个硬伤：

  1. **看不见拼音。** 用户敲错了哪个字母，它完全没有感知，纠错只能靠词库的
     编辑距离硬匹配。
  2. **只能看左边。** 自回归逐字生成，「jintian」的第一个字只能靠 jin 和上
     文决定，后面那个 tian 帮不上忙 —— 而这恰恰是人打字时最常用的线索：
     后面几个音节能把前面拼错的音节纠正过来。

新形状把整串拼音作为输入的一部分，**一次前向**给每个音节一个汉字分布。
因为注意力是双向的，第 1 个音节在预测时就能看到整套拼音，包括后面那些。
这同时满足了长拼（一次输入一串音节）和输错（拼音本身就是带噪声的字母）。
"""
import argparse
import array
import gzip
import io
import json
import math
import os
import re
import struct
import sys
import time

import numpy as np
import torch

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))

DICT_PATH = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.dict')
OUT_PATH = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.model')
DEFAULT_CORPUS = os.path.join(HERE, 'data', 'corpus-mixed-dialogue.txt')

LAYER_NORM_EPS = 1e-5
SQRT_2_OVER_PI = math.sqrt(2.0 / math.pi)
GELU_CUBIC = 0.044715


# ---------------------------------------------------------------- 词库 ----
def read_dict(path):
    """
    读二进制词库，返回 (词条列表, 单字读音表)。

    词条是 (pinyin, word, freq)，拼音用 ' 分隔音节。
    """
    data = io.open(path, 'rb').read()
    if data[:4] != b'PYD1':
        raise SystemExit('词库格式不对：%s' % path)
    pos = 6
    count = struct.unpack_from('<I', data, pos)[0]
    pos += 4
    words = []
    for _ in range(count):
        plen = struct.unpack_from('<H', data, pos)[0]
        pos += 2
        pinyin = data[pos:pos + plen].decode('ascii')
        pos += plen
        hlen = struct.unpack_from('<B', data, pos)[0]
        pos += 1
        word = data[pos:pos + hlen].decode('utf-8')
        pos += hlen
        freq = struct.unpack_from('<I', data, pos)[0]
        pos += 4
        words.append((pinyin, word, freq))
    return words


def build_vocab(words, cfg):
    """
    和 Java 侧 Vocabulary.build 逐字节一致的 token 表。

    顺序：汉字（按单字词频降序，同频按字排序）→ a-z → 0-9 → 标点 → 占位。
    最后一位固定是 UNKNOWN。
    """
    freq = {}
    for _pinyin, word, f in words:
        single = len(word) == 1
        for ch in word:
            if not ('\u4e00' <= ch <= '\u9fff'):
                continue
            value = f if single else 0
            old = freq.get(ch)
            if old is None or value > old:
                freq[ch] = value
    ranked = sorted(freq.items(), key=lambda kv: (-kv[1], kv[0]))
    hanzi_room = cfg['CHARS'] - 1 - len(cfg['LETTERS']) - len(cfg['DIGITS']) - len(cfg['PUNCT'])
    tokens = [ch for ch, _ in ranked[:hanzi_room]]
    tokens += list(cfg['LETTERS'])
    tokens += list(cfg['DIGITS'])
    tokens += list(cfg['PUNCT'])
    while len(tokens) < cfg['CHARS'] - 1:
        tokens.append('\ue000' + str(len(tokens)))
    return tokens


def load_config(dict_words):
    """从 Java 源码里读形状常量，避免两边抄成两份。"""
    config_java = os.path.join(ROOT, 'engine', 'src', 'main', 'java', 'com', 'dsh',
                               'pinyin', 'engine', 'ModelConfig.java')
    vocab_java = os.path.join(ROOT, 'engine', 'src', 'main', 'java', 'com', 'dsh',
                              'pinyin', 'engine', 'Vocabulary.java')
    cfg = {}
    with io.open(config_java, encoding='utf-8') as f:
        src = f.read()
    for name in ('CHARS', 'DIM', 'HEADS', 'HEAD_DIM', 'LAYERS', 'FFN',
                 'MAX_SENTENCES', 'ROPE_BASE'):
        m = re.search(r'public static final int %s\s*=\s*(\d+)' % name, src)
        if not m:
            m = re.search(r'public static final float %s\s*=\s*([\d.]+)' % name, src)
        if not m:
            raise SystemExit('ModelConfig 里找不到 %s' % name)
        cfg[name] = float(m.group(1)) if '.' in m.group(1) else int(m.group(1))
    with io.open(vocab_java, encoding='utf-8') as f:
        src = f.read()
    for name in ('LETTERS', 'DIGITS', 'PUNCT'):
        m = re.search(r'public static final String %s\s*=\s*"([^"]*)"' % name, src)
        if not m:
            raise SystemExit('Vocabulary 里找不到 %s' % name)
        cfg[name] = m.group(1)
    return cfg


# ------------------------------------------------------- 汉字 → 音节 ----
def build_word_pinyin(words):
    """
    词 → 拼音。同一个词有多个读音时留词频最高的那个。

    用它做贪心最长匹配，就能拿到**正确的多音字读音**：单字表里「重」最高频的
    读音是 zhong，可「重联」读 chong'lian；只按单字推的话，训练数据和用户
    真正敲进去的字母永远对不上，这个模型就白训了。
    """
    best = {}
    for pinyin, word, freq in words:
        if len(word) < 2 or len(word) > 6:
            continue
        old = best.get(word)
        if old is None or freq > old[1]:
            best[word] = (pinyin, freq)
    return {word: pinyin for word, (pinyin, _f) in best.items()}


def char_readings(words):
    """单字读音：同字取词频最高那条。词库里没有的字返回 None。"""
    best = {}
    for pinyin, word, freq in words:
        if len(word) != 1:
            continue
        old = best.get(word)
        if old is None or freq > old[1]:
            best[word] = (pinyin, freq)
    return {ch: pinyin for ch, (pinyin, _f) in best.items()}


def syllables_of(sentence, word_pinyin, char_pinyin, max_word=6):
    """
    把一句话切成 (拼音, 汉字) 对，贪心最长匹配。

    匹配不到的词退到单字读音；单字也没有读音的字符（英文、生僻字）原样跳过，
    整句因此可能被截断 —— 调用方要检查长度对不对得上。
    """
    out = []
    i = 0
    n = len(sentence)
    while i < n:
        hit = None
        for length in range(min(max_word, n - i), 1, -1):
            piece = sentence[i:i + length]
            pinyin = word_pinyin.get(piece)
            if pinyin is not None:
                hit = (pinyin, piece)
                i += length
                break
        if hit is None:
            ch = sentence[i]
            pinyin = char_pinyin.get(ch)
            if pinyin is None or "'" in pinyin:
                return None
            hit = (pinyin, ch)
            i += 1
        # 一个词拆成多个音节，逐音节对齐到汉字
        parts = hit[0].split("'")
        chars = hit[1]
        if len(parts) != len(chars):
            return None
        for p, c in zip(parts, chars):
            if not p or not all('a' <= x <= 'z' for x in p):
                return None
            out.append((p, c))
    return out


# ------------------------------------------------------------ 手误 ----
ADJACENT = {
    'q': 'wa', 'w': 'qes', 'e': 'wrd', 'r': 'etf', 't': 'ryg', 'y': 'tuh',
    'u': 'yij', 'i': 'uok', 'o': 'ipl', 'p': 'ol',
    'a': 'qsz', 's': 'awdx', 'd': 'sefc', 'f': 'drgv', 'g': 'fthb',
    'h': 'gyjn', 'j': 'hukm', 'k': 'jil', 'l': 'kop',
    'z': 'asx', 'x': 'zsdc', 'c': 'xdfv', 'v': 'cfgb', 'b': 'vghn',
    'n': 'bhjm', 'm': 'njk',
}


def corrupt(pinyin, rng, rate):
    """
    给一个音节注入一处手误。三种形态，都是拇指打字的真实样子：
      · 多打一个重复字母（手指哆嗦连击）
      · 少打一个字母
      · 敲到旁边那个键
    """
    if rng.random() >= rate or len(pinyin) < 2:
        return pinyin
    kind = rng.integers(0, 3)
    if kind == 0:
        i = int(rng.integers(0, len(pinyin)))
        return pinyin[:i + 1] + pinyin[i] + pinyin[i + 1:]
    if kind == 1:
        # 只删中间的字母：删首字母会让整串面目全非，那不是手误
        i = int(rng.integers(1, len(pinyin)))
        return pinyin[:i] + pinyin[i + 1:]
    i = int(rng.integers(0, len(pinyin)))
    near = ADJACENT.get(pinyin[i], '')
    if not near:
        return pinyin
    return pinyin[:i] + near[int(rng.integers(0, len(near)))] + pinyin[i + 1:]


# ------------------------------------------------------------ 主流程 ----
def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--corpus', default=DEFAULT_CORPUS)
    parser.add_argument('--out', default=OUT_PATH)
    parser.add_argument('--steps', type=int, default=120000)
    parser.add_argument('--batch', type=int, default=96)
    parser.add_argument('--lr', type=float, default=3e-3)
    parser.add_argument('--min-lr-ratio', type=float, default=0.05)
    parser.add_argument('--warmup', type=int, default=500)
    parser.add_argument('--seed', type=int, default=7)
    parser.add_argument('--report-every', type=int, default=200)
    parser.add_argument('--val-every', type=int, default=1000)
    parser.add_argument('--val-batches', type=int, default=30)
    parser.add_argument('--val-fraction', type=float, default=0.01)
    parser.add_argument('--limit-docs', type=int, default=0)
    parser.add_argument('--max-context-chars', type=int, default=48)
    parser.add_argument('--window-syllables', type=int, default=8,
                        help='一条样本最多预测几个音节；长句按这个窗口滑')
    parser.add_argument('--typo-rate', type=float, default=0.12,
                        help='每个音节注入手误的概率')
    parser.add_argument('--truncate-rate', type=float, default=0.15,
                        help='末音节被打一半就停下的概率（训练模型容忍半截拼音）')
    parser.add_argument('--next-char-rate', type=float, default=0.5,
                        help='每个窗口额外产一条"纯上文猜下一个字"样本的概率')
    parser.add_argument('--next-char-weight', type=float, default=8.0,
                        help='纯上文样本那一个标签的损失权重。解拼音样本一条有 8 个'
                             '左右的标签，按样本数 1:1 混会把这个分支饿死（实测联想'
                             '前 10 命中从 5.8% 掉到 3.2%），所以要按标签加权。')
    parser.add_argument('--save-every', type=int, default=0)
    parser.add_argument('--resume', default='')
    parser.add_argument('--export-ckpt', default='',
                        help='只从这个检查点导出模型，不训练')
    args = parser.parse_args()

    torch.manual_seed(args.seed)
    device = 'cuda' if torch.cuda.is_available() else 'cpu'
    started = time.time()

    print('== 1/6 读词库 ==')
    words = read_dict(DICT_PATH)
    cfg = load_config(words)
    tokens = build_vocab(words, cfg)
    ids = {t: i for i, t in enumerate(tokens)}
    letters = set(cfg['LETTERS'])
    sep_id = len(tokens) - 1          # UNKNOWN 槽位之前是占位，这里另用两个占位
    # 分隔符和音节结束标记占用两个占位槽位：它们永远不会出现在真实文本里，
    # 拿来做标记最省事，字表大小不用改。
    sep_id = len(tokens) - 3
    syl_id = len(tokens) - 2
    # "这里没有拼音，请按上文直接猜下一个字"的标记。
    #
    # 有了它，同一个模型就能做两件事：有拼音时逐音节出字（解码），
    # 没有拼音时纯上文预测下一个字（候选排序、联想）。原来这是两个模型，
    # 各占 17 MB。
    nopinyin_id = len(tokens) - 4
    unknown = len(tokens)
    print('  词条 %d，字表 %d，分隔符 %d，音节标记 %d，无拼音标记 %d'
          % (len(words), len(tokens), sep_id, syl_id, nopinyin_id))

    char_pinyin = char_readings(words)
    word_pinyin = build_word_pinyin(words)
    print('  有读音的单字 %d，多字词读音 %d' % (len(char_pinyin), len(word_pinyin)))

    print('== 2/6 读语料并转拼音 ==')
    docs = []          # 每篇文档 = [句子, ...]
    cur = []
    unknown_chars = 0
    with io.open(args.corpus, encoding='utf-8') as f:
        prev_doc = None
        for line in f:
            line = line.rstrip('\n')
            if not line:
                continue
            parts = line.split('\t')
            if len(parts) != 3:
                continue
            doc, _seq, text = parts
            if doc != prev_doc:
                if cur:
                    docs.append(cur)
                cur = []
                prev_doc = doc
                if args.limit_docs and len(docs) >= args.limit_docs:
                    break
            # 只保留汉字：标点、数字、字母都不是字表里的字，留着会让整句
            # 在 syllables_of 里被判失败（实测 200 篇文档里 71% 的句子是这么丢的）。
            # 同时也和推理端对齐：解码器的上文只由汉字组成。
            text = ''.join(c for c in text if '\u4e00' <= c <= '\u9fa5')
            if not (2 <= len(text) <= 40):
                continue
            pairs = syllables_of(text, word_pinyin, char_pinyin)
            if pairs is None:
                unknown_chars += 1
                continue
            # 汉字必须都在字表里，否则学不了
            if any(c not in ids for _p, c in pairs):
                unknown_chars += 1
                continue
            cur.append(pairs)
        if cur and (not args.limit_docs or len(docs) < args.limit_docs):
            docs.append(cur)
    print('  文档 %d，句子 %d，跳过的句子 %d'
          % (len(docs), sum(len(d) for d in docs), unknown_chars))

    print('== 3/6 装配样本 ==')
    # 每条样本 = (上文汉字 id 列表, [每个音节的字母 id 列表], [每个音节的汉字 id])
    # 事先做成扁平数组，避免每个 batch 都重新跑一遍 Python
    flat_ctx = array.array('i')
    samp_ctx_start = array.array('i')
    samp_ctx_len = array.array('i')
    flat_letters = array.array('i')
    samp_syl_start = array.array('i')
    samp_syl_len = array.array('i')
    flat_target = array.array('i')
    syl_off = array.array('i')
    syl_len = array.array('i')
    syl_target = array.array('i')

    # 每条样本属于哪一类：0 = 解拼音（有拼音输入），1 = 纯上文猜下一个字。
    samp_mode = array.array('b')
    # 纯上文样本的标签单独存。**不能挤进 syl_target**：那个数组和 syl_off/syl_len
    # 是按下标并行对齐的，往里插一条就会让后面所有样本错位（试过，直接越界）。
    next_target = array.array('i')
    n_sent = 0
    n_next = 0
    win = max(1, args.window_syllables)
    rng_next = np.random.default_rng(args.seed + 5)
    for doc in docs:
        for i, pairs in enumerate(doc):
            # 上文 = 前面几篇句子的汉字 + **本句已经选过的汉字**。
            # 后者是关键：长句按窗口滑，后继窗口要把自己前半句当成已上屏的
            # 内容 —— 这正好对应"用户一路选过来"的真实状态。
            base_ctx = []
            for prev in doc[max(0, i - cfg['MAX_SENTENCES']):i]:
                for _p, c in prev:
                    base_ctx.append(ids[c])
            for start in range(0, len(pairs), win):
                window_pairs = pairs[start:start + win]
                ctx = list(base_ctx)
                for _p, c in pairs[:start]:
                    ctx.append(ids[c])
                if len(ctx) > args.max_context_chars:
                    ctx = ctx[-args.max_context_chars:]
                samp_ctx_start.append(len(flat_ctx))
                samp_ctx_len.append(len(ctx))
                flat_ctx.extend(ctx)

                samp_mode.append(0)
                samp_syl_start.append(len(syl_target))
                samp_syl_len.append(len(window_pairs))
                for pinyin, ch in window_pairs:
                    syl_off.append(len(flat_letters))
                    syl_len.append(len(pinyin))
                    flat_letters.extend(ids[x] for x in pinyin)
                    syl_target.append(ids[ch])
                n_sent += 1

                # 同一段上文，再产一条"没有拼音"的样本：标签就是这一窗的第一个字。
                # 它教的是"读了上文之后，下一个字是谁" —— 联想和候选排序要的正是这个。
                if ctx and rng_next.random() < args.next_char_rate:
                    samp_mode.append(1)
                    samp_ctx_start.append(len(flat_ctx))
                    samp_ctx_len.append(len(ctx))
                    flat_ctx.extend(ctx)
                    samp_syl_start.append(len(next_target))
                    samp_syl_len.append(0)
                    next_target.append(ids[window_pairs[0][1]])
                    n_next += 1

    samp_mode = np.array(samp_mode, dtype=np.int8)
    samp_ctx_start = np.array(samp_ctx_start, dtype=np.int32)
    samp_ctx_len = np.array(samp_ctx_len, dtype=np.int32)
    samp_syl_start = np.array(samp_syl_start, dtype=np.int32)
    samp_syl_len = np.array(samp_syl_len, dtype=np.int32)
    flat_ctx = np.array(flat_ctx, dtype=np.int32)
    flat_letters = np.array(flat_letters, dtype=np.int32)
    syl_off = np.array(syl_off, dtype=np.int32)
    syl_len = np.array(syl_len, dtype=np.int32)
    syl_target = np.array(syl_target, dtype=np.int32)
    flat_target = syl_target
    next_target = np.array(next_target, dtype=np.int32)
    total_samples = n_sent + n_next
    print('  样本 %d 条（解拼音 %d，纯上文 %d），上下文 token %d，拼音字母 %d'
          % (total_samples, n_sent, n_next, len(flat_ctx), len(flat_letters)))

    rng = np.random.default_rng(args.seed)
    perm = rng.permutation(total_samples)
    n_val = max(1, int(total_samples * args.val_fraction))
    val_idx = perm[:n_val]
    train_idx = perm[n_val:]
    print('  训练 %d，验证 %d' % (len(train_idx), len(val_idx)))

    print('== 4/6 建模型 ==')
    chars, dim, heads, head_dim, ffn, layers = (
        cfg['CHARS'], cfg['DIM'], cfg['HEADS'], cfg['HEAD_DIM'],
        cfg['FFN'], cfg['LAYERS'])
    rope_base = float(cfg['ROPE_BASE'])

    def layernorm(x, gain, bias):
        mean = x.mean(-1, keepdim=True)
        var = x.var(-1, unbiased=False, keepdim=True)
        return (x - mean) / torch.sqrt(var + LAYER_NORM_EPS) * gain + bias

    def gelu(x):
        return 0.5 * x * (1.0 + torch.tanh(SQRT_2_OVER_PI * (x + GELU_CUBIC * x ** 3)))

    inv_freq = 1.0 / (rope_base ** (torch.arange(0, head_dim, 2).float() / head_dim))

    class Model(torch.nn.Module):
        """
        双向前向：整串（上文汉字 + 分隔符 + 拼音字母 + 音节标记）一起过注意力。

        关键点是掩码只有 padding，没有 causal —— 第 1 个音节在算自己的隐状态
        时就能看到后面所有音节的字母，这正是"后面拼音纠正前面的字"。
        """

        def __init__(self):
            super().__init__()
            self.E = torch.nn.Parameter(torch.empty(chars, dim).normal_(0, 0.02))
            # **两个输出头。** 解拼音一个（O），纯上文猜下一个字一个（O2）。
            #
            # 合成一个头的代价实测过：一条解拼音样本有 8 个左右的标签、一条纯上文
            # 样本只有 1 个，标签数按样本 1:1 混时纯上文只拿到约 11% 的梯度，
            # 联想前 10 命中从 5.8% 掉到 3.9%（加权到 8 也只回到这个数）。
            # 分开之后两边各训各的，谁也不挤谁。
            self.O = torch.nn.Parameter(torch.empty(chars, dim).normal_(0, 0.02))
            self.O2 = torch.nn.Parameter(torch.empty(chars, dim).normal_(0, 0.02))
            for l in range(layers):
                def p(name, shape):
                    setattr(self, '%s%d' % (name, l),
                            torch.nn.Parameter(torch.empty(*shape).normal_(0, 0.02)))
                p('Wq', (dim, dim))
                p('Wk', (dim, dim))
                p('Wv', (dim, dim))
                p('Wo', (dim, dim))
                setattr(self, 'ln1_g%d' % l, torch.nn.Parameter(torch.ones(dim)))
                setattr(self, 'ln1_b%d' % l, torch.nn.Parameter(torch.zeros(dim)))
                p('Wf1', (ffn, dim))
                p('Wf2', (dim, ffn))
                setattr(self, 'ln2_g%d' % l, torch.nn.Parameter(torch.ones(dim)))
                setattr(self, 'ln2_b%d' % l, torch.nn.Parameter(torch.zeros(dim)))
            self.lnf_g = torch.nn.Parameter(torch.ones(dim))
            self.lnf_b = torch.nn.Parameter(torch.zeros(dim))

        def rope(self, x, cos, sin):
            half = head_dim // 2
            x1 = x[..., :half]
            x2 = x[..., half:]
            return torch.cat([x1 * cos - x2 * sin, x1 * sin + x2 * cos], dim=-1)

        def forward(self, idx, mask, sel, sel_next=None):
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
                q = self.rope(q, cos, sin)
                k = self.rope(k, cos, sin)
                att = (q @ k.transpose(-2, -1)) / (head_dim ** 0.5)
                att = att.masked_fill(~mask, float('-inf'))
                att = torch.softmax(att, dim=-1)
                a = (att @ v).transpose(1, 2).contiguous().reshape(b, L, dim)
                h = h + a @ getattr(self, 'Wo%d' % l).t()
                z = layernorm(h, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
                h = h + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
            h = layernorm(h, self.lnf_g, self.lnf_b)
            # **只投影需要的位置。** 整条序列都投影到 7000 维字表的话，一条样本
            # 46 个位置里有 38 个是拼音字母和分隔符，白算 84% 的矩阵乘 ——
            # 实测这么干只有 0.8 步/秒（120k 步要 41 小时）。
            hs = h[sel]
            if sel_next is None:
                return hs @ self.O.t()
            # 选中的这些位置上，属于"纯上文"的那批走 O2，其余走 O
            return torch.where(sel_next[:, None].bool(),
                               hs @ self.O2.t(), hs @ self.O.t())

    model = Model().to(device)
    print('  参数量 %d（%.3f M）'
          % (sum(p.numel() for p in model.parameters()),
             sum(p.numel() for p in model.parameters()) / 1e6))

    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.01,
                            betas=(0.9, 0.95), eps=1e-8)

    def lr_at(step):
        if step < args.warmup:
            return args.lr * (step + 1) / args.warmup
        t = (step - args.warmup) / max(1, args.steps - args.warmup)
        t = min(1.0, max(0.0, t))
        cos = 0.5 * (1 + np.cos(np.pi * t))
        return args.lr * (args.min_lr_ratio + (1 - args.min_lr_ratio) * cos)

    def corrupt_ids(letter_ids, rng_):
        """在字母 id 上做三种手误。"""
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
        near = ADJACENT.get(ch, '')
        if not near:
            return out
        out[i] = ids[near[int(rng_.integers(0, len(near)))]]
        return out

    def real_make_batch(pick, rng_):
        """
        拼一批，两类样本混在一起：

          解拼音  [上文汉字...] [SEP] [字母...] [SYL] [字母...] [SYL] ...
          纯上文  [上文汉字...] [SEP] [NOPINYIN]        ← 标签是下一个字

        每个音节的字母数在装配阶段就存下来了（syl_off / syl_len），这里直接取，
        不再反推 —— 多音字的拼写和单字表对不上，反推一定错位。
        """
        seqs, label_pos, labels = [], [], []
        for si in pick:
            cs = int(samp_ctx_start[si])
            cl = int(samp_ctx_len[si])
            seq = [int(x) for x in flat_ctx[cs:cs + cl]]
            seq.append(sep_id)
            ss = int(samp_syl_start[si])
            sl = int(samp_syl_len[si])
            if int(samp_mode[si]) == 1:
                seq.append(nopinyin_id)
                seqs.append(seq)
                label_pos.append([len(seq) - 1])
                labels.append([int(next_target[ss])])
                continue
            positions, targets = [], []
            last = sl - 1
            truncate = last > 0 and rng_.random() < args.truncate_rate
            for k in range(sl):
                off = int(syl_off[ss + k])
                ln = int(syl_len[ss + k])
                letters = [int(x) for x in flat_letters[off:off + ln]]
                if rng_.random() < args.typo_rate:
                    letters = corrupt_ids(letters, rng_)
                if truncate and k == last and len(letters) > 2:
                    letters = letters[:-1]
                seq.extend(letters)
                seq.append(syl_id)
                positions.append(len(seq) - 1)
                targets.append(int(syl_target[ss + k]))
            seqs.append(seq)
            label_pos.append(positions)
            labels.append(targets)

        L = max(len(x) for x in seqs)
        idx = np.full((len(seqs), L), syl_id, dtype=np.int64)
        valid = np.zeros((len(seqs), L), dtype=bool)
        sel = np.zeros((len(seqs), L), dtype=bool)
        tgt = np.zeros((len(seqs), L), dtype=np.int64)
        # 每个标签的损失权重：解拼音 1，纯上文预测用 next_char_weight。
        wgt = np.zeros((len(seqs), L), dtype=np.float32)
        is_next = np.zeros((len(seqs), L), dtype=bool)
        for i, s in enumerate(seqs):
            idx[i, :len(s)] = s
            valid[i, :len(s)] = True
        for i, (positions, targets) in enumerate(zip(label_pos, labels)):
            nextChar = int(samp_mode[pick[i]]) == 1
            for p, t in zip(positions, targets):
                sel[i, p] = True
                tgt[i, p] = t
                is_next[i, p] = nextChar
                # 两个头分开之后就不再需要靠权重去抢了，纯上文一档 1.0
                wgt[i, p] = 1.0
        return (torch.from_numpy(idx).to(device),
                torch.from_numpy(valid)[:, None, None, :].to(device),
                torch.from_numpy(sel).to(device),
                torch.from_numpy(tgt).to(device),
                torch.from_numpy(wgt)[sel].to(device),
                torch.from_numpy(is_next)[sel].to(device))

    print('== 5/6 训练 ==')
    tr_rng = np.random.default_rng(args.seed + 1)
    va_rng = np.random.default_rng(args.seed + 2)

    def loss_of(batch):
        idx, mask, sel, tgt, wgt, sel_next = batch
        logits = model(idx, mask, sel, sel_next)
        flat_logits = logits
        flat_tgt = tgt[sel]
        if flat_tgt.numel() == 0:
            return torch.zeros((), device=device, requires_grad=True)
        per = torch.nn.functional.cross_entropy(flat_logits, flat_tgt, reduction='none')
        return (per * wgt).sum() / wgt.sum()

    def snapshot():
        return {k: v.detach().clone() for k, v in model.state_dict().items()}

    start_step = 0
    if args.resume and os.path.exists(args.resume):
        state = torch.load(args.resume, map_location=device, weights_only=False)
        params = dict(state['params'])
        # 从 v11 的检查点续训时它还没有两个输出头：用 E 的副本顶上。
        # 数值上等价于"权重绑定"，比从随机初始化起训稳得多。
        if 'O' not in params:
            params['O'] = params['E'].clone()
        if 'O2' not in params:
            params['O2'] = params['E'].clone()
        model.load_state_dict(params)
        # 从"导出模型转回来的检查点"续训时没有优化器状态（见 model_to_ckpt.py），
        # 那就从零起步；前几步动量要重新积累，不影响结果。
        if state.get('opt'):
            opt.load_state_dict(state['opt'])
        start_step = int(state.get('step', 0))
        print('  从 %s 续训，第 %d 步' % (args.resume, start_step))

    best_val = float('inf')
    best_state = snapshot()
    best_step = 0
    t0 = time.time()
    for step in range(start_step, args.steps):
        model.train()
        for g in opt.param_groups:
            g['lr'] = lr_at(step)
        pick = tr_rng.integers(0, len(train_idx), size=args.batch)
        batch = real_make_batch(train_idx[pick], tr_rng)
        loss = loss_of(batch)
        opt.zero_grad(set_to_none=True)
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        opt.step()
        if step % args.report_every == 0:
            rate = (step - start_step + 1) / max(1e-9, time.time() - t0)
            print('  step %6d  loss %.4f  lr %.2e  %.1f 步/秒'
                  % (step, float(loss.detach()), lr_at(step), rate))
        if step > 0 and step % args.val_every == 0:
            model.eval()
            total = 0.0
            with torch.no_grad():
                for _ in range(args.val_batches):
                    pick = va_rng.integers(0, len(val_idx), size=args.batch)
                    total += float(loss_of(real_make_batch(val_idx[pick], va_rng)))
            val = total / args.val_batches
            print('  >>> 验证 %.4f（困惑度 %.2f）%s'
                  % (val, math.exp(val), '  ← 最好' if val < best_val else ''))
            if val < best_val:
                best_val = val
                best_state = snapshot()
                best_step = step
            model.train()
        if args.save_every and step > 0 and step % args.save_every == 0:
            torch.save({'params': model.state_dict(), 'opt': opt.state_dict(),
                        'step': step, 'best_val': best_val,
                        'best_step': best_step}, args.out + '.ckpt')

    model.load_state_dict(best_state)
    print('  用第 %d 步的权重（验证 %.4f）' % (best_step, best_val))
    print('== 6/6 导出 ==')
    write_model(args.out, model.state_dict(), tokens, cfg, layers, sep_id, syl_id,
                nopinyin_id,
                word_pinyin, char_pinyin)
    print('  用时 %.1f 分钟' % ((time.time() - started) / 60.0))


def write_model(path, state, tokens, cfg, layers, sep_id, syl_id, nopinyin_id,
                word_pinyin, char_pinyin):
    """
    格式 v10（旧的是 v9）。

    v9 → v10 只多了一样东西：**独立的输出矩阵 O**。

    v9 的输出投影直接复用字嵌入 E（权重绑定），于是"在线学习"想改一个字的输出
    分数就会连带改掉它作为上文被读进来的表示 —— 那是两件事。解绑之后手机上只动
    O 的那几行，E 一个字节都不碰（这一套在老的词级模型上已经验证过，见
    ModelConfig 的说明）。导出时把 E 复制一份当 O，数值上和解绑前完全等价，
    所以这条不需要重训。
    """
    os.makedirs(os.path.dirname(path), exist_ok=True)
    with io.open(path, 'wb') as f:
        f.write(b'PYM1')
        f.write(struct.pack('>H', 12))
        f.write(struct.pack('>i', cfg['CHARS']))
        f.write(struct.pack('>q', tokens_hash(tokens)))
        f.write(struct.pack('>i', int(cfg['MAX_SENTENCES'])))
        f.write(struct.pack('>i', layers))
        f.write(struct.pack('>i', sep_id))
        f.write(struct.pack('>i', syl_id))
        f.write(struct.pack('>i', nopinyin_id))
        order = ['E', 'O']
        # v12 起有独立的"纯上文"输出头；旧检查点没有它，就复制一份 O 顶上
        if 'O2' in state:
            order = ['E', 'O', 'O2']
        else:
            state = dict(state)
            state['O2'] = state['O']
        for l in range(layers):
            order += ['Wq%d' % l, 'Wk%d' % l, 'Wv%d' % l, 'Wo%d' % l,
                      'Wf1%d' % l, 'Wf2%d' % l,
                      'ln1_g%d' % l, 'ln1_b%d' % l,
                      'ln2_g%d' % l, 'ln2_b%d' % l]
        order += ['lnf_g', 'lnf_b']
        if 'O' not in state:
            # 检查点里没有独立的输出矩阵（v9 及以前的训练）：把 E 复制一份。
            # 数值上和绑定完全等价，所以不需要重训。
            state = dict(state)
            state['O'] = state['E']
        for name in order:
            f.write(state[name].detach().to(torch.float32).cpu().numpy().tobytes())
    print('  %s  (%.1f MB)' % (path, os.path.getsize(path) / 1048576.0))


def tokens_hash(tokens):
    """和 Java 侧 ModelSerializer.vocabHash 一致：对 token 表算 SHA-256 取前 8 字节。"""
    import hashlib
    digest = hashlib.sha256()
    for token in tokens:
        digest.update(token.encode('utf-8'))
        digest.update(b'\x00')
    h = digest.digest()
    value = 0
    for i in range(8):
        value = (value << 8) | h[i]
    if value >= 1 << 63:
        value -= 1 << 64
    return value


if __name__ == '__main__':
    main()
