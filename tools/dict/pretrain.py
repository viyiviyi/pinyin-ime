#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
预训练内置语言模型，导出 assets/pinyin.model。

模型是什么
----------
**token 级语言模型**：给定前面 WINDOW 个 token，预测下一个 token 是谁。

    x      = concat(E[t-K+1], ..., E[t-1])     1152 维
    h      = tanh(W1 x + b1)                    448 维
    s(tok) = O[tok] · h

它不产生候选，也不认识拼音。候选是解码器算的：拼音串切成音节位置，每个位置
给出"这个拼音可能是哪些字"，模型只在这个集合里挑。所以模型要学的只有一件事 ——
**读起来像不像话**。打 `jintian` 的时候，`tian` 底下有「天」「田」「填」…，
模型该把「天」挑出来，因为前面是「今」。

这跟上一版的根本区别在这里：上一版的输入是"上一个词的字嵌入均值"，均值把字序
抹平了 —— README 的「模型的边界」里如实写着「天气」和「气天」拿到同样的分数。
这一版按位置拼接，顺序不同就是不同的输入，长句才有可能成立。

为什么用 torch 而不是 numpy
---------------------------
第一版是纯 numpy 手写的反向传播。它能跑，但慢到没法用：4.7 步/秒，跑 1.6 万步
只覆盖了 3192 万 token 语料的 **13% 一遍**。结果是模型只学到"常见字搭配"，
长句解码出来是一堆高频字堆出来的垃圾 —— 打 `luoxia` 出「罗下」而不是「落霞」，
打 `wysdshzge` 出「我也是的说知个」而不是「我要说的是这个」。

问题不在架构，在**训练量**。同一台机器上 torch + GPU(RTX 3050) 跑到
1000+ 步/秒，一万倍以上的差距，一次能把语料过好几遍。

另外三处一起改了：
  · 全 softmax 取代采样 softmax。7000 类 × batch 1024 只有 28MB logits，
    没必要再采样；采样会让"没被抽到的字"永远拿不到负梯度。
  · 学习率带 warmup + 余弦衰减。定值 3e-3 跑到底会让损失先降后升
    （上一版实测 0.81 回升到 1.07）—— 那是后期步长太大在训练集上震荡。
  · 留出验证集、按验证损失存**最佳**检查点，而不是导出最后一步。

训练数据
--------
tools/dict/data/corpus-mixed.txt —— 由 build_corpus.py 合成，中英混排。
每一行是一句。**不跨句**取上下文：句号两边是两个话题，把它们接起来只会让模型
学到"上一个句子结尾的字"和"下一个句子开头的字"之间并不存在的关联。

用法
----
  python tools/dict/pretrain.py                      # 默认 12 万步，约 10 分钟
  python tools/dict/pretrain.py --steps 2000         # 快速试跑
  python tools/dict/pretrain.py --device cpu         # 没有 GPU 时
"""
import argparse
import hashlib
import io
import os
import re
import struct
import time

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))

CONFIG_JAVA = os.path.join(ROOT, 'engine', 'src', 'main', 'java', 'com', 'dsh',
                           'pinyin', 'engine', 'ModelConfig.java')
VOCAB_JAVA = os.path.join(ROOT, 'engine', 'src', 'main', 'java', 'com', 'dsh',
                          'pinyin', 'engine', 'Vocabulary.java')
DICT_PATH = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.dict')
CORPUS_PATH = os.path.join(HERE, 'data', 'corpus-mixed.txt')
OUT_PATH = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.model')

# 占位槽位的前缀字符，必须和 Vocabulary.java 的 PLACEHOLDER 一致
PLACEHOLDER = '\ue000'


# ------------------------------------------------- 从 Java 源码读形状 ----
# 形状只允许有一个出处。两个语言各写一份常量、靠人去同步，迟早会出现
# "改了 Java 忘了改 Python"，而那种错误的症状是"模型好像变笨了"，
# 不是报错 —— 是最难查的一类。

def java_int(src, name):
    m = re.search(r'\b' + name + r'\s*=\s*(\d+)\s*;', src)
    if not m:
        raise SystemExit('没能从 Java 源码里解析出 ' + name)
    return int(m.group(1))


def java_string(src, name):
    m = re.search(r'\b' + name + r'\s*=\s*"((?:[^"\\]|\\.)*)"\s*;', src)
    if not m:
        raise SystemExit('没能从 Java 源码里解析出 ' + name)
    raw = m.group(1)
    out = []
    i = 0
    while i < len(raw):
        ch = raw[i]
        if ch == '\\' and i + 1 < len(raw):
            nxt = raw[i + 1]
            out.append({'n': '\n', 't': '\t', '"': '"', '\\': '\\'}.get(nxt, nxt))
            i += 2
            continue
        out.append(ch)
        i += 1
    return ''.join(out)


def read_config():
    with io.open(CONFIG_JAVA, encoding='utf-8') as f:
        cfg = f.read()
    with io.open(VOCAB_JAVA, encoding='utf-8') as f:
        voc = f.read()
    return {
        'CHARS': java_int(cfg, 'CHARS'),
        'EMBED': java_int(cfg, 'EMBED'),
        'HIDDEN': java_int(cfg, 'HIDDEN'),
        'WINDOW': java_int(cfg, 'WINDOW'),
        'LETTERS': java_string(voc, 'LETTERS'),
        'DIGITS': java_string(voc, 'DIGITS'),
        'PUNCT': java_string(voc, 'PUNCT'),
    }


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


def build_tokens(rows, cfg):
    """
    建 token 表。规则必须和 Java 的 Vocabulary.build 完全一样：
    汉字按（词频降序, 字典序），后面依次接字母、数字、标点，不足的用占位槽位补满。
    最后一个槽位留给未知字符。

    顺序对不上，模型权重的下标就和推理端错位了 —— 而且不报错，只是所有分数
    都变成乱的。
    """
    freq = {}
    for _pinyin, word, value in rows:
        single = len(word) == 1
        for ch in word:
            if not ('\u4e00' <= ch <= '\u9fff'):
                continue
            v = value if single else 0
            if ch not in freq or v > freq[ch]:
                freq[ch] = v
    ranked = sorted(freq.items(), key=lambda kv: (-kv[1], kv[0]))

    room = cfg['CHARS'] - 1 - len(cfg['LETTERS']) - len(cfg['DIGITS']) - len(cfg['PUNCT'])
    tokens = [ch for ch, _ in ranked[:room]]
    tokens += list(cfg['LETTERS'])
    tokens += list(cfg['DIGITS'])
    tokens += list(cfg['PUNCT'])
    n = 0
    while len(tokens) < cfg['CHARS'] - 1:
        tokens.append(PLACEHOLDER + str(n))
        n += 1
    return tokens


def tokens_hash(tokens, window):
    """
    token 表的校验和，算法必须和 Java 的 ModelSerializer.vocabHash 完全一致：
    每个 token 按顺序接上 '\\n' 后取 SHA-256，最后再混一个窗口长度，取前 8 字节。

    注意是按**有符号**大端解释的 —— Java 那边是一个 long 累加出来的（同样的
    位模式）。当成无符号的话，哈希值超过 2^63 时 struct.pack('>q') 会直接报错，
    而且这是随机的、跑十次可能才撞上一次。
    """
    h = hashlib.sha256()
    for token in tokens:
        h.update(token.encode('utf-8'))
        h.update(b'\n')
    h.update(bytes([window & 0xFF]))
    return int.from_bytes(h.digest()[:8], 'big', signed=True)


# ----------------------------------------------------------- 读语料 ----
def load_corpus(path, ids, unknown):
    """
    把语料编码成一维 token 流，并记下每一句的起止下标。

    存成一整条流而不是"每句一个数组"，是为了采样时能用一次随机数批量取
    (句子, 位置)。句子的边界单独记，取上下文时不许越过它。
    """
    stream = []
    starts = []
    ends = []
    unknown_hits = 0
    with io.open(path, encoding='utf-8') as f:
        for line in f:
            line = line.rstrip('\n')
            if len(line) < 2:
                continue
            ids_line = []
            for ch in line:
                tid = ids.get(ch)
                if tid is None:
                    tid = unknown
                    unknown_hits += 1
                ids_line.append(tid)
            starts.append(len(stream))
            stream.extend(ids_line)
            ends.append(len(stream))
    return (np.asarray(stream, dtype=np.int64),
            np.asarray(starts, dtype=np.int64),
            np.asarray(ends, dtype=np.int64),
            unknown_hits)


# ----------------------------------------------------------- 训练 ----
def batch_indices(starts, ends, window, batch, rng, stream_len):
    """
    取一批 (上下文窗口, 目标) 的下标。

    上下文**不跨句**：越过句首的位置用 0 号哨兵填掉，训练时按 valid 掩码置零
    （和 Java 的 NeuralNetwork.context() 一致 —— 它把"历史不足"当成"这里什么
    都没说过"，而不是当成某个具体的字）。
    """
    s = rng.integers(0, len(starts), size=batch)
    lo = starts[s] + 1
    hi = ends[s]
    # span 至少为 1：短句（token 数正好等于 2）的 hi - lo 会等于 1，这里没问题；
    # 但句子长度只有 1 时 hi - lo 会是 0，p 就落到 ends 上 —— 那是**下一句的开头**，
    # 也是最后一句的越界位置。上游已经过滤了长度 <2 的行，这里再兜一道。
    span = np.maximum(hi - lo, 1)
    p = np.minimum(lo + (rng.random(batch) * span).astype(np.int64), hi - 1)
    rel = np.arange(-window, 0)
    idx = p[:, None] + rel[None, :]
    valid = idx >= starts[s][:, None]
    idx = np.clip(idx, 0, None)
    # token 下标必须落在 [0, CHARS)：越界一个就是 CUDA 上的 device-side assert，
    # 而且报的位置和真正的原因差着十万八千里。宁可在这里当场炸掉。
    if idx.size and (idx.min() < 0 or idx.max() >= stream_len or p.max() >= stream_len):
        raise SystemExit('采样越界：idx 落在 [%d, %d]，pos 最大 %d，流长 %d'
                         % (idx.min(), idx.max(), p.max(), stream_len))
    return idx, valid, p


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--steps', type=int, default=120000)
    parser.add_argument('--batch', type=int, default=1024)
    parser.add_argument('--lr', type=float, default=6e-3)
    parser.add_argument('--min-lr-ratio', type=float, default=0.05)
    parser.add_argument('--warmup', type=int, default=2000)
    parser.add_argument('--seed', type=int, default=7)
    parser.add_argument('--report-every', type=int, default=2000)
    parser.add_argument('--val-every', type=int, default=4000)
    parser.add_argument('--val-batches', type=int, default=40)
    parser.add_argument('--val-fraction', type=float, default=0.01)
    parser.add_argument('--device', default=None)
    args = parser.parse_args()

    import torch

    device = args.device or ('cuda' if torch.cuda.is_available() else 'cpu')
    torch.manual_seed(args.seed)

    started = time.time()
    cfg = read_config()
    print('== 1/6 模型形状 ==')
    print('  CHARS=%d EMBED=%d HIDDEN=%d WINDOW=%d  设备=%s'
          % (cfg['CHARS'], cfg['EMBED'], cfg['HIDDEN'], cfg['WINDOW'], device))

    print('== 2/6 词库与 token 表 ==')
    rows = read_dict(DICT_PATH)
    tokens = build_tokens(rows, cfg)
    ids = {t: i for i, t in enumerate(tokens)}
    unknown = len(tokens)
    print('  词条 %d，token 表 %d 个（含未知槽位共 %d）'
          % (len(rows), len(tokens), cfg['CHARS']))

    print('== 3/6 读语料 ==')
    if not os.path.exists(CORPUS_PATH):
        raise SystemExit('缺少语料：%s\n先跑 build_corpus.py' % CORPUS_PATH)
    stream, starts, ends, unknown_hits = load_corpus(CORPUS_PATH, ids, unknown)
    print('  句子 %d，token %d，其中落到未知槽位的 %d (%.2f%%)'
          % (len(starts), len(stream), unknown_hits,
             unknown_hits * 100.0 / max(1, len(stream))))

    # 按**句子**切验证集，不能按 token 切 —— 同一句的前半段在训练集、后半段在
    # 验证集的话，验证损失会被"它见过这几句话"压得虚低。
    rng = np.random.default_rng(args.seed)
    perm = rng.permutation(len(starts))
    val_n = max(1, int(len(starts) * args.val_fraction))
    val_idx = np.sort(perm[:val_n])
    train_idx = np.sort(perm[val_n:])
    tr_starts, tr_ends = starts[train_idx], ends[train_idx]
    va_starts, va_ends = starts[val_idx], ends[val_idx]
    print('  训练句 %d，验证句 %d' % (len(tr_starts), len(va_starts)))

    print('== 4/6 建模型 ==')
    chars, embed, hidden, window = cfg['CHARS'], cfg['EMBED'], cfg['HIDDEN'], cfg['WINDOW']
    inp = window * embed

    class Model(torch.nn.Module):
        def __init__(self):
            super().__init__()
            # 初始化和旧版一致：小随机数，W1 走 Xavier
            self.E = torch.nn.Parameter(torch.empty(chars, embed).uniform_(-0.08, 0.08))
            self.O = torch.nn.Parameter(torch.empty(chars, hidden).uniform_(-0.05, 0.05))
            self.W1 = torch.nn.Parameter(
                torch.empty(hidden, inp).uniform_(-1, 1) * (2.0 / inp) ** 0.5)
            self.b1 = torch.nn.Parameter(torch.zeros(hidden))

        def forward(self, idx, valid):
            # 越界位置整块置零 —— 与 Java 的 context() 对齐
            emb = self.E[idx] * valid[:, :, None]
            x = emb.reshape(idx.shape[0], inp)
            h = torch.tanh(x @ self.W1.t() + self.b1)
            return h @ self.O.t()

    model = Model().to(device)
    param_count = sum(p.numel() for p in model.parameters())
    print('  参数量 %d（%.3f M）' % (param_count, param_count / 1e6))

    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.0,
                            betas=(0.9, 0.999), eps=1e-8)

    def lr_at(step):
        if step < args.warmup:
            return args.lr * (step + 1) / args.warmup
        t = (step - args.warmup) / max(1, args.steps - args.warmup)
        t = min(1.0, max(0.0, t))
        cos = 0.5 * (1 + np.cos(np.pi * t))
        return args.lr * (args.min_lr_ratio + (1 - args.min_lr_ratio) * cos)

    def make_batch(st, en, batch, rng_):
        idx, valid, pos = batch_indices(st, en, window, batch, rng_, len(stream))
        # idx / pos 是**流里的位置**，不是 token 下标 —— 先查流拿到 token 再送进
        # 模型。直接把位置当 token 用会拿 400 多万去索引 7000 行的嵌入表。
        tok = stream[idx]
        target = stream[pos]
        return (torch.from_numpy(tok).to(device),
                torch.from_numpy(valid.astype(np.float32)).to(device),
                torch.from_numpy(target).to(device))

    @torch.no_grad()
    def validate(rng_):
        model.eval()
        total = 0.0
        for _ in range(args.val_batches):
            idx, valid, pos = make_batch(va_starts, va_ends, args.batch, rng_)
            logits = model(idx, valid)
            loss = torch.nn.functional.cross_entropy(logits, pos)
            total += float(loss)
        model.train()
        return total / args.val_batches

    def snapshot():
        return {k: v.detach().clone() for k, v in model.state_dict().items()}

    print('== 5/6 训练（全 softmax + warmup + 余弦衰减）==')
    tr_rng = np.random.default_rng(args.seed + 1)
    va_rng = np.random.default_rng(args.seed + 2)
    loss_sum = 0.0
    show = 0
    best_val = float('inf')
    best_state = snapshot()
    best_step = 0
    started_train = time.time()

    for step in range(1, args.steps + 1):
        for group in opt.param_groups:
            group['lr'] = lr_at(step - 1)
        idx, valid, pos = make_batch(tr_starts, tr_ends, args.batch, tr_rng)
        logits = model(idx, valid)
        loss = torch.nn.functional.cross_entropy(logits, pos)
        opt.zero_grad(set_to_none=True)
        loss.backward()
        # 梯度裁剪：warmup 期偶发的大梯度会把 E 里几行推飞，之后再也拉不回来
        torch.nn.utils.clip_grad_norm_(model.parameters(), 5.0)
        opt.step()

        loss_sum += float(loss)
        show += 1

        if step % args.report_every == 0 or step == args.steps:
            speed = step / max(1e-9, time.time() - started_train)
            print('  第 %d/%d 步  训练损失 %.4f  学习率 %.2e  (%.0f 步/秒)'
                  % (step, args.steps, loss_sum / show, lr_at(step - 1), speed))
            loss_sum = 0.0
            show = 0

        if step % args.val_every == 0 or step == args.steps:
            vloss = validate(va_rng)
            mark = ''
            if vloss < best_val:
                best_val = vloss
                best_state = snapshot()
                best_step = step
                mark = '  ← 最佳'
            print('    验证损失 %.4f%s' % (vloss, mark))

    model.load_state_dict(best_state)
    print('  用第 %d 步的检查点，验证损失 %.4f' % (best_step, best_val))

    print('== 6/6 导出 ==')
    params = {k: v.detach().cpu().numpy() for k, v in model.state_dict().items()}
    size = write_model(OUT_PATH, params, tokens, cfg['WINDOW'])
    print('  参数量：%d（%.3f M）' % (param_count, param_count / 1e6))
    print('  %s  (%.1f MB)' % (OUT_PATH, size / 1048576.0))
    print('  用时 %.0f 秒' % (time.time() - started))


# ----------------------------------------------------------- 导出 ----
def write_model(path, params, tokens, window):
    """
    格式必须和 Java 的 ModelSerializer 一致（大端 float32）。

    先写到临时文件、成功了再改名覆盖。不然中途出错就会留下一个几十字节的
    半成品，输入法加载它直接报错 —— 那比没有模型还糟。
    """
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + '.tmp'
    with open(tmp, 'wb') as f:
        f.write(b'PYM1')
        f.write(struct.pack('>H', 5))
        f.write(struct.pack('>i', len(tokens) + 1))
        f.write(struct.pack('>q', tokens_hash(tokens, window)))
        for key in ('E', 'O', 'W1', 'b1'):
            f.write(np.asarray(params[key], dtype='>f4').tobytes())
    os.replace(tmp, path)
    return os.path.getsize(path)


if __name__ == '__main__':
    main()
