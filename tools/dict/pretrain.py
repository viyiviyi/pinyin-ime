#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
预训练内置模型，导出 assets/pinyin.model。

架构和 Java 侧的 NeuralRanker 完全一致（字输入嵌入 + 应用嵌入 + 单隐层 tanh +
字输出向量），**一个词不占输出层的行**，它的向量由组成它的字拼出来：

    x    = concat(mean(E[c] for c in 上一个词), A[应用槽位])   48 维
    h    = tanh(W1 x + b1)                                     48 维
    s(w) = mean(O[c] for c in w) · h

为什么必须字级：词级模型是"一个词一行"，词表定死之后，表外的词永远拿不到分数。
用户却会造出「今天天气」这种词 —— 词级模型对它只能返回 0，也学不进去。字级
没有这个问题：生词的每个字都在字表里，拼出来就是有意义的向量。

训练目标是"真词 vs 随机字拼出来的伪词"：按词频的平方根加权采样真实词条当正
样本，从字表里随机取字拼成伪词当负样本，用采样 softmax 拉开。学到的效果是
"由常见字组成的词分数高"，于是没见过的词也能凭自己的字拿到有意义的分数 ——
这就是"新词也能排序"的来源。

两处踩过的坑，都写在对应代码旁边：
  · 负样本用"另一个真实词"不行 —— 真词之间大量共享字，正负梯度在同一个字上
    互相抵消，损失从 2.20 只降到 2.17（等于均匀分布）。必须用随机字。
  · 上下文不能塞随机的词 —— 没有真实语料就学不到词序，随机上下文只会灌噪声。
    留空之后 h 是常数，模型专心学"哪些字凑起来像词"。

这里**不使用任何外部语料**。"上一个词 → 下一个词"的词序完全交给在线学习积累
（见 LearningStore 的词对表）；出厂模型只提供"这个词本身像不像话"这一层先验。
预训练只跑通用槽位（槽位 0）—— 应用偏好是用户在自己手机上用出来的。

用法：
  python tools/dict/pretrain.py
  python tools/dict/pretrain.py --steps 300     # 快速试跑
"""
import argparse
import hashlib
import os
import struct
import time

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))

DICT_PATH = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.dict')
OUT_PATH = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.model')

# 必须和 Java 的 ModelConfig 保持一致
CHARS = 6000
EMBED = 32
APP_SLOTS = 64
APP_EMBED = 16
HIDDEN = 48
INPUT = EMBED + APP_EMBED

# 训练时一个词最多看几个字。词库里的词条不超过 6 个字。
MAX_WORD_LEN = 6


# ----------------------------------------------------------- 读词库 ----
def read_dict(path):
    """返回 [(拼音, 词, 频次), ...]。"""
    with open(path, 'rb') as f:
        data = f.read()
    if data[:4] != b'PYD1':
        raise SystemExit('词库文件标识不对，先跑 build_assets.py')
    pos = 6
    count = struct.unpack_from('<I', data, pos)[0]
    pos += 4
    rows = []
    for _ in range(count):
        plen = struct.unpack_from('<H', data, pos)[0]
        pos += 2
        pinyin = data[pos:pos + plen].decode('ascii')
        pos += plen
        hlen = data[pos]
        pos += 1
        word = data[pos:pos + hlen].decode('utf-8')
        pos += hlen
        freq = struct.unpack_from('<I', data, pos)[0]
        pos += 4
        rows.append((pinyin, word, freq))
    return rows


def build_chars(rows, size):
    """
    建字表。规则必须和 Java 的 Vocabulary.build 完全一样：只取单字条目，同一个字
    取最高词频，按词频降序、词频相同按字典序，取前 size-1 个，最后一个槽位留给
    "字表里没有的字"。

    顺序对不上，模型权重的下标就和推理端错位了 —— 而且不报错，只是所有分数都
    变成乱的。
    """
    best = {}
    for _pinyin, word, freq in rows:
        if len(word) != 1:
            continue
        if word not in best or freq > best[word]:
            best[word] = freq
    ranked = sorted(best.items(), key=lambda kv: (-kv[1], kv[0]))
    chars = [w for w, _ in ranked[:size - 1]]
    return chars, {c: i for i, c in enumerate(chars)}


def build_word_table(rows, char_ids, unknown, max_len):
    """
    把词条整理成张量：每个词的字下标序列（补零到 max_len）加一个有效位掩码。

    掩码是必需的：Java 那边 s(w) 取的是各个字得分的**均值**，补零会让长度不同的
    词被稀释，训练出来的权重和推理端就对不上了。
    """
    best = {}
    for _pinyin, word, freq in rows:
        if not (1 <= len(word) <= max_len):
            continue
        if word not in best or freq > best[word]:
            best[word] = freq

    words = list(best.keys())
    freqs = np.array([max(1, best[w]) for w in words], dtype=np.float64)
    chars = np.zeros((len(words), max_len), dtype=np.int32)
    mask = np.zeros((len(words), max_len), dtype=np.float32)
    for i, word in enumerate(words):
        for j, ch in enumerate(word):
            chars[i, j] = char_ids.get(ch, unknown)
            mask[i, j] = 1.0
    return words, freqs, chars, mask


# ----------------------------------------------------------- 训练 ----
def init_params(rng):
    return {
        'E': (rng.random((CHARS, EMBED)) * 2 - 1) * 0.08,
        'O': (rng.random((CHARS, HIDDEN)) * 2 - 1) * 0.05,
        'A': (rng.random((APP_SLOTS, APP_EMBED)) * 2 - 1) * 0.08,
        'W1': (rng.random((HIDDEN, INPUT)) * 2 - 1) * np.sqrt(2.0 / INPUT),
        'b1': np.zeros(HIDDEN),
    }


def train(params, word_chars, word_mask, weights,
          steps, batch, negatives, lr, seed=7, report_every=500):
    rng = np.random.default_rng(seed)
    n = len(word_chars)
    O, A, W1, b1 = params['O'], params['A'], params['W1'], params['b1']

    m = {k: np.zeros_like(v) for k, v in params.items()}
    v = {k: np.zeros_like(v2) for k, v2 in params.items()}
    beta1, beta2, eps = 0.9, 0.999, 1e-8

    def word_scores(h, chars_idx, mask):
        """chars_idx / mask: (B, K, L) → (B, K)，取各字得分的均值。"""
        dots = np.einsum('bkld,bd->bkl', O[chars_idx], h)
        return (dots * mask).sum(axis=2) / mask.sum(axis=2)

    loss_sum = 0.0
    for step in range(1, steps + 1):
        pos = rng.choice(n, size=batch, p=weights)

        # 负样本：从字表里随机取字拼出来的伪词，长度也随机。
        #
        # 早先用"另一个真实词"当负样本，训练损失几乎不降（2.20 → 2.17，等于均匀
        # 分布）：真词之间大量共享字，正样本抬高的那个字紧接着又被负样本压下去，
        # 梯度自己抵消了。换成随机字之后，模型要区分的是"这些字凑起来像词"和
        # "这些字纯属乱凑"，这才是字级模型学得动的东西。
        neg_len = rng.integers(1, MAX_WORD_LEN + 1, size=(batch, negatives))
        neg = rng.integers(0, CHARS, size=(batch, negatives, MAX_WORD_LEN))
        neg_mask = (np.arange(MAX_WORD_LEN)[None, None, :]
                    < neg_len[:, :, None]).astype(np.float32)

        # ---- 前向 ----
        #
        # 上下文一律留空。没有真实语料就学不到"上一个词 → 下一个词"，硬塞一个随机
        # 上下文只会往梯度里灌噪声。留空之后 h 是个常数，模型专心学"哪些字组合起来
        # 更像常用词"，而这正是字级模型能给新词打分的依据。
        #
        # 上下文那一路（E 和 W1）出厂时是随机初值，交给在线学习去长 ——
        # 诚实一点，不假装知道词序。
        x = np.zeros((batch, INPUT), dtype=np.float32)
        x[:, EMBED:] = A[0]                            # 预训练只用通用槽位

        h = np.tanh(x @ W1.T + b1)

        pc = word_chars[pos][:, None, :]
        pm = word_mask[pos][:, None, :]
        s_pos = word_scores(h, pc, pm)[:, 0]
        s_neg = word_scores(h, neg, neg_mask)
        scores = np.concatenate([s_pos[:, None], s_neg], axis=1)
        scores = scores - scores.max(axis=1, keepdims=True)
        exp = np.exp(scores)
        prob = exp / exp.sum(axis=1, keepdims=True)
        loss_sum += float(-np.log(np.maximum(prob[:, 0], 1e-9)).mean())

        g = prob.copy()
        g[:, 0] -= 1.0

        # ---- 反向 ----
        pw = pm / pm.sum(axis=2, keepdims=True)
        nw = neg_mask / neg_mask.sum(axis=2, keepdims=True)

        # s(w) 对 h 的导数：w 里各个字输出向量的均值
        grad_h = np.einsum('bk,bklh->bh', g[:, 0:1], O[pc] * pw[:, :, :, None])
        grad_h += np.einsum('bk,bklh->bh', g[:, 1:], O[neg] * nw[:, :, :, None])

        # s(w) 对字输出向量的导数：h 乘上这个字在词里的权重
        grad_O = np.zeros_like(O)
        pc_contrib = (g[:, 0:1, None, None] * pw[:, :, :, None]) * h[:, None, None, :]
        np.add.at(grad_O, pc.reshape(-1), pc_contrib.reshape(-1, HIDDEN))
        nc_contrib = (g[:, 1:, None, None] * nw[:, :, :, None]) * h[:, None, None, :]
        np.add.at(grad_O, neg.reshape(-1), nc_contrib.reshape(-1, HIDDEN))

        dz = grad_h * (1 - h * h)
        grad_W1 = dz.T @ x
        grad_b1 = dz.sum(axis=0)
        dx = dz @ W1

        grad_A = np.zeros_like(A)
        grad_A[0] = dx[:, EMBED:].sum(axis=0)

        # 上下文留空，E 拿不到梯度，让它留在初值
        grads = {'E': None, 'O': grad_O, 'A': grad_A, 'W1': grad_W1, 'b1': grad_b1}

        for key in params:
            if grads.get(key) is None:
                continue
            gr = grads[key] / batch
            m[key] = beta1 * m[key] + (1 - beta1) * gr
            v[key] = beta2 * v[key] + (1 - beta2) * gr * gr
            mh = m[key] / (1 - beta1 ** step)
            vh = v[key] / (1 - beta2 ** step)
            params[key] -= lr * mh / (np.sqrt(vh) + eps)

        if step % report_every == 0 or step == steps:
            print('  第 %d/%d 步  最近平均损失 %.4f' % (step, steps, loss_sum / report_every))
            loss_sum = 0.0


# ----------------------------------------------------------- 导出 ----
def quantize_rows(matrix, row_len):
    """按行量化：每行自己的缩放系数。返回 (scales, int8 矩阵)。"""
    rows = matrix.shape[0]
    flat = matrix.reshape(rows, row_len)
    scales = np.abs(flat).max(axis=1) / 127.0
    scales[scales == 0] = 1.0
    q = np.clip(np.round(flat / scales[:, None]), -127, 127).astype(np.int8)
    return scales.astype(np.float32), q


def quantize_flat(array):
    scale = float(np.abs(array).max() / 127.0) or 1.0
    q = np.clip(np.round(array / scale), -127, 127).astype(np.int8)
    return np.float32(scale), q


def chars_hash(chars):
    """
    字表的校验和，算法必须和 Java 的 ModelSerializer.vocabHash 完全一致：
    每个字按顺序接上 '\\n' 后取 SHA-256，取前 8 字节。

    注意是按**有符号**大端解释的 —— Java 那边是一个 long 累加出来的（同样的
    位模式）。当成无符号的话，哈希值超过 2^63 时 struct.pack('>q') 会直接报错，
    而且这是随机的、跑十次可能才撞上一次。

    它的作用是防止"改了词库忘了重训模型"—— 那种情况下权重会整体错位，
    而且不报错，是最难查的一类 bug。
    """
    h = hashlib.sha256()
    for ch in chars:
        h.update(ch.encode('utf-8'))
        h.update(b'\n')
    return int.from_bytes(h.digest()[:8], 'big', signed=True)


def write_model(path, params, chars):
    """
    格式必须和 Java 的 ModelSerializer 一致（大端 float，int8 为有符号字节）。

    先写到临时文件、成功了再改名覆盖。不然中途出错就会留下一个几十字节的
    半成品，输入法加载它直接报错 —— 那比没有模型还糟。
    """
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + '.tmp'
    with open(tmp, 'wb') as f:
        f.write(b'PYM1')
        f.write(struct.pack('>H', 3))
        f.write(struct.pack('>i', CHARS))
        f.write(struct.pack('>q', chars_hash(chars)))

        scales, q = quantize_rows(params['E'], EMBED)
        for i in range(CHARS):
            f.write(struct.pack('>f', float(scales[i])))
            f.write(q[i].tobytes())

        scales, q = quantize_rows(params['O'], HIDDEN)
        for i in range(CHARS):
            f.write(struct.pack('>f', float(scales[i])))
            f.write(q[i].tobytes())

        scale, q = quantize_flat(params['A'].reshape(-1))
        f.write(struct.pack('>f', float(scale)))
        f.write(q.tobytes())

        scale, q = quantize_flat(params['W1'].reshape(-1))
        f.write(struct.pack('>f', float(scale)))
        f.write(q.tobytes())

        scale, q = quantize_flat(params['b1'].reshape(-1))
        f.write(struct.pack('>f', float(scale)))
        f.write(q.tobytes())

    os.replace(tmp, path)
    return os.path.getsize(path)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--steps', type=int, default=6000)
    parser.add_argument('--batch', type=int, default=256)
    parser.add_argument('--negatives', type=int, default=8)
    parser.add_argument('--lr', type=float, default=3e-3)
    parser.add_argument('--seed', type=int, default=7)
    args = parser.parse_args()

    started = time.time()
    print('== 1/4 读词库 ==')
    rows = read_dict(DICT_PATH)
    print('  词库条目 %d' % len(rows))

    print('== 2/4 建字表与词表 ==')
    chars, char_ids = build_chars(rows, CHARS)
    unknown = len(chars)
    print('  字表 %d 个字（含未知槽位共 %d）' % (len(chars), CHARS))
    words, freqs, word_chars, word_mask = build_word_table(
        rows, char_ids, unknown, MAX_WORD_LEN)
    print('  参与训练的词 %d 个' % len(words))
    if len(words) == 0:
        raise SystemExit('词库里没有可用的词条')

    # 正样本按词频的**平方根**加权，而不是直接按词频。
    #
    # 直接按词频的话，采样会几乎全落在「的」「了」这几个词上，几万条长尾词一个
    # epoch 都轮不到一次。
    weights = np.sqrt(freqs)
    weights = weights / weights.sum()

    print('== 3/4 训练 ==')
    rng = np.random.default_rng(args.seed)
    params = init_params(rng)
    train(params, word_chars, word_mask, weights,
          args.steps, args.batch, args.negatives, args.lr, args.seed)

    print('== 4/4 量化导出 ==')
    size = write_model(OUT_PATH, params, chars)
    params_count = (CHARS * EMBED + CHARS * HIDDEN + APP_SLOTS * APP_EMBED
                    + HIDDEN * INPUT + HIDDEN)
    print('  参数量：%d（%.3f M）' % (params_count, params_count / 1e6))
    print('  %s  (%.1f KB)' % (OUT_PATH, size / 1024.0))
    print('  用时 %.1f 秒' % (time.time() - started))


if __name__ == '__main__':
    main()
