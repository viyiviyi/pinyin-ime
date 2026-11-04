#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
预训练内置语言模型，导出 assets/pinyin.model。

模型是什么
----------
**按句滑动的注意力语言模型**：1 层、d=208、4 头、RoPE，嵌入与输出**绑定共用
一份**权重。它读一段连续的文本（最多 3 句），在每个位置给出"下一个 token 最
可能是谁"的分数。

    h   = E[t]
    a   = Attention(Wq·LN1(h), Wk·LN1(h), Wv·LN1(h))      q/k 施加 RoPE
    h   = h + Wo·a
    h   = h + Wf2 · gelu(Wf1 · LN2(h))
    out = LNF(h) @ E.T                                    输出头就是嵌入的转置

它不产生候选，也不认识拼音。候选是解码器算的：拼音串切成音节位置，每个位置
给出"这个拼音可能是哪些字"，模型只在这个集合里挑。所以模型要学的只有一件事
—— **读起来像不像话**。

为什么换成注意力（上一版是 6 字窗口的前馈网）
--------------------------------------------
1. **看不见长上下文。** 6 个字约等于两三个词，分不清「公司 / 公事」这类同音。
   注意力看得是整句，最多 3 句（语料中位 23 字/句，约 69 字）。
2. **滑窗不用重算。** 1 层下 K/V 只由各 token 自己的嵌入算出，丢掉最旧那句的
   K/V 行即可，不必重算后面。两层及以上做不到这件事 —— 第 2 层的 K/V 依赖第 1
   层的输出，而第 1 层已经混了上文。

为什么 RoPE：不占参数，而且是**相对位置** —— 丢掉最旧那句时，剩下几句的位置
含义不会漂移。绝对位置编码在这里会出问题。

训练样本：按句滑窗，上下文必须真的连续
--------------------------------------
语料的每一行是「文档标识 <TAB> 句序号 <TAB> 句子」。样本**只在同一篇文档内部
取**，而且**以句为单位滑动**：每篇文档从每一个句子起，往后取连续 1~3 句。

    文档的句子：  s0  s1  s2  s3  s4 ...
    样本：        [s0 s1 s2] [s1 s2 s3] [s2 s3 s4] ...

于是同一句话会分别以"第一句""第二句""第三句"的身份进过训练 —— 只取固定窗口
（比如永远取满 3 句）的话，模型就永远没见过"这句话是开头"的情形。跨文档拼样本
更不行：那是假上下文，模型学到的句间关联在推理时根本不存在。

为什么 window 里还要插空格：语料在切句时把边界标点换成了空格（`，` 变 ` `），
句子内部也保留着词间空格。所以 token 流里的空格既是词边界也是句读，别把它
丢掉。

用法
----
  python tools/dict/pretrain.py                      # 默认步数
  python tools/dict/pretrain.py --steps 200 --limit-docs 2000    # 快速试跑
  python tools/dict/pretrain.py --device cpu         # 没有 GPU 时
"""
import argparse
import array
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

# gelu 用 tanh 近似（精确版要 erf，Java 侧写起来容易出错）。两边必须一致。
SQRT_2_OVER_PI = 0.7978845608028654
GELU_CUBIC = 0.044715

# LayerNorm 的 eps，Java 推理端必须用同一个数
LAYER_NORM_EPS = 1e-6

FORMAT_VERSION = 8

# 权重写出的**固定顺序**，Java 的 ModelSerializer 按同一顺序读。顺序错一个就
# 全体错位，而且不报错 —— 只是所有分数都变成乱的。
#
# v7 起多了一块 'O'（输出矩阵）。**训练这边嵌入与输出仍然是绑定的**（forward
# 里就是 h @ E.t()），导出时把同一份 E 写两遍 —— 两边内容一样，前向结果和绑定
# 版逐位相同。解绑是给推理端的**在线学习**用的：端上只更新 O 那几行，训练这边
# 不需要为它多学一份。
#
# v8 起支持**多层**：每层的权重按层号后缀展开（Wq0/Wq1/Wq2…），层数从 Java 的
# ModelConfig.LAYERS 读。最后那一组最终的 LayerNorm（lnf）只有一份，放在所有层
# 之后 —— 它是对最后一层输出做归一化，不属于任何单独一层。
def weight_order(layers):
    order = ['E', 'O']
    for l in range(layers):
        order += ['Wq%d' % l, 'Wk%d' % l, 'Wv%d' % l, 'Wo%d' % l,
                  'ln1_g%d' % l, 'ln1_b%d' % l,
                  'Wf1%d' % l, 'Wf2%d' % l,
                  'ln2_g%d' % l, 'ln2_b%d' % l]
    order += ['lnf_g', 'lnf_b']
    return order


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
        'DIM': java_int(cfg, 'DIM'),
        'HEADS': java_int(cfg, 'HEADS'),
        'HEAD_DIM': java_int(cfg, 'HEAD_DIM'),
        'LAYERS': java_int(cfg, 'LAYERS'),
        'FFN': java_int(cfg, 'FFN'),
        'MAX_SENTENCES': java_int(cfg, 'MAX_SENTENCES'),
        'ROPE_BASE': java_int(cfg, 'ROPE_BASE'),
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


def tokens_hash(tokens, max_sentences):
    """
    token 表的校验和，算法必须和 Java 的 ModelSerializer.vocabHash 完全一致：
    每个 token 按顺序接上 '\\n' 后取 SHA-256，最后再混一个窗口长度，取前 8 字节。

    混进去的那个数原来是前馈网的 WINDOW，现在是按句滑动的 MAX_SENTENCES ——
    窗口的形状一变，权重就不能再被信任。

    注意是按**有符号**大端解释的 —— Java 那边是一个 long 累加出来的（同样的
    位模式）。当成无符号的话，哈希值超过 2^63 时 struct.pack('>q') 会直接报错，
    而且这是随机的、跑十次可能才撞上一次。
    """
    h = hashlib.sha256()
    for token in tokens:
        h.update(token.encode('utf-8'))
        h.update(b'\n')
    h.update(bytes([max_sentences & 0xFF]))
    return int.from_bytes(h.digest()[:8], 'big', signed=True)


# ----------------------------------------------------------- 读语料 ----
def load_corpus(path, ids, unknown, space_id, limit_docs=0):
    """
    读语料，把 token 存成一整条流，另外记下每句、每篇文档的边界。

    为什么不是"每句一个数组"：同一句话会出现在最多 3 条训练样本里（作为第一句、
    第二句、第三句各一次），存成流之后这些样本共享同一段内存，不必复制 3 份。

    语料行是「文档标识 <TAB> 句序号 <TAB> 句子」。文档标识一变就是换了一篇文档，
    两句之间**没有任何上下文关系** —— 训练样本绝不允许跨过这个边界。

    **每句末尾都往流里写一个空格**（最后一句也写）。这样"文档里从第 i 句到第 j 句"
    在流里就是一段连续区间，取样本时一次索引就够，不必再逐句 np.concatenate；
    取的时候把末尾那个空格去掉，就与推理端"句间补一个空格、末尾不补"完全同形。
    这一条是性能关键：原来每个 batch 都要在 Python 里逐条拼样本，一步要 69ms。
    """
    stream = array.array('h')          # token id，int16 足够（表长 7000）
    sent_start = array.array('i')      # 每句在流里的起点
    sent_end = array.array('i')        # 每句在流里的终点（不含）
    sent_doc = array.array('i')        # 每句属于哪篇文档
    doc_first_sent = array.array('i')  # 每篇文档的第一句在"句下标"里的位置
    unknown_hits = 0
    cur_id = None
    doc_index = -1

    with io.open(path, encoding='utf-8') as f:
        for line in f:
            line = line.rstrip('\n')
            if not line:
                continue
            parts = line.split('\t')
            if len(parts) != 3:
                raise SystemExit('语料行格式不对（应当是 文档标识<TAB>句序号<TAB>句子）：'
                                 + line[:80])
            doc_id, _seq, text = parts
            if doc_id != cur_id:
                if limit_docs and doc_index + 1 >= limit_docs:
                    break
                cur_id = doc_id
                doc_index += 1
                doc_first_sent.append(len(sent_start))
            sent_start.append(len(stream))
            sent_doc.append(doc_index)
            for ch in text:
                tid = ids.get(ch)
                if tid is None:
                    tid = unknown
                    unknown_hits += 1
                stream.append(tid)
            # 句尾的空格：见上面 docstring，它是"取样本时一次索引就够"的前提
            stream.append(space_id)
            sent_end.append(len(stream))
    doc_first_sent.append(len(sent_start))

    if len(sent_start) != len(sent_end) or len(sent_start) != len(sent_doc):
        raise SystemExit('语料读取时句子边界没对齐，这不该发生')
    return (np.array(stream, dtype=np.int16),
            np.array(sent_start, dtype=np.int32),
            np.array(sent_end, dtype=np.int32),
            np.array(sent_doc, dtype=np.int32),
            np.array(doc_first_sent, dtype=np.int32),
            unknown_hits)


def build_samples(doc_first_sent, max_sentences):
    """
    按句滑窗枚举训练样本：每篇文档从每一个句子起，往后取连续 1~3 句。

    返回三个等长数组 (文档下标, 起始句下标, 句数)。样本本身不预先展开成 token
    —— 同一句话要出现在最多 3 条样本里，展开就是 3 倍内存。
    """
    n_docs = len(doc_first_sent) - 1
    s_doc = array.array('i')
    s_sent = array.array('i')
    s_len = array.array('b')           # 句数 1~3，byte 够
    for d in range(n_docs):
        a = int(doc_first_sent[d])
        b = int(doc_first_sent[d + 1])
        for i in range(a, b):
            j = min(i + max_sentences, b)
            s_doc.append(d)
            s_sent.append(i)
            s_len.append(j - i)
    return (np.array(s_doc, dtype=np.int32),
            np.array(s_sent, dtype=np.int32),
            np.array(s_len, dtype=np.int8))


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--steps', type=int, default=200000)
    parser.add_argument('--corpus', default='',
                        help='语料路径；留空就用 data/corpus-mixed.txt')
    parser.add_argument('--batch', type=int, default=128)
    parser.add_argument('--lr', type=float, default=3e-3)
    parser.add_argument('--min-lr-ratio', type=float, default=0.05)
    parser.add_argument('--warmup', type=int, default=500)
    parser.add_argument('--seed', type=int, default=7)
    parser.add_argument('--report-every', type=int, default=200)
    parser.add_argument('--val-every', type=int, default=500)
    parser.add_argument('--val-batches', type=int, default=40)
    parser.add_argument('--val-fraction', type=float, default=0.01)
    parser.add_argument('--limit-docs', type=int, default=0,
                        help='只读前若干篇文档（试跑用，0 = 全部）')
    parser.add_argument('--out', default=OUT_PATH,
                        help='模型写到哪儿；试跑一定要换一个地方，'
                             '否则会把正式模型覆盖成一个只训了几十步的垃圾')
    parser.add_argument('--save-every', type=int, default=0,
                        help='每多少步存一次检查点（0 = 不存）。长训练要开，'
                             '不然进程被中断就全白跑了')
    parser.add_argument('--resume', default='',
                        help='从检查点继续（总步数仍由 --steps 决定）')
    parser.add_argument('--device', default=None)
    args = parser.parse_args()

    import torch

    device = args.device or ('cuda' if torch.cuda.is_available() else 'cpu')
    torch.manual_seed(args.seed)
    torch.set_num_threads(max(1, os.cpu_count() or 1))

    started = time.time()
    cfg = read_config()
    print('== 1/6 模型形状 ==')
    print('  CHARS=%d DIM=%d HEADS=%d HEAD_DIM=%d LAYERS=%d FFN=%d 最多 %d 句  设备=%s'
          % (cfg['CHARS'], cfg['DIM'], cfg['HEADS'], cfg['HEAD_DIM'], cfg['LAYERS'],
             cfg['FFN'], cfg['MAX_SENTENCES'], device))

    print('== 2/6 词库与 token 表 ==')
    rows = read_dict(DICT_PATH)
    tokens = build_tokens(rows, cfg)
    ids = {t: i for i, t in enumerate(tokens)}
    unknown = len(tokens)
    pad_id = cfg['CHARS'] - 2          # 最后一个占位槽位，永远不对应真实字符
    space_id = ids[' ']
    print('  词条 %d，token 表 %d 个（含未知槽位共 %d）'
          % (len(rows), len(tokens), cfg['CHARS']))

    print('== 3/6 读语料（按句滑窗）==')
    corpus_path = args.corpus or CORPUS_PATH
    if not os.path.exists(corpus_path):
        raise SystemExit('缺少语料：%s\n先跑 build_corpus.py' % corpus_path)
    (stream, sent_start, sent_end, sent_doc, doc_first_sent,
     unknown_hits) = load_corpus(corpus_path, ids, unknown, space_id, args.limit_docs)
    n_docs = len(doc_first_sent) - 1
    n_sents = len(sent_start)
    print('  文档 %d，句子 %d，token %d，其中落到未知槽位的 %d (%.2f%%)'
          % (n_docs, n_sents, len(stream), unknown_hits,
             unknown_hits * 100.0 / max(1, len(stream))))

    s_doc, s_sent, s_len = build_samples(doc_first_sent, cfg['MAX_SENTENCES'])
    # 每条样本在流里是一段连续区间：从第 s_sent 句的开头，到第 s_sent+s_len-1 句
    # 末尾那个空格**之前**（减 1 = 末尾不补空格，与推理端同形）。
    # 用 int64 相加，避免 int32 下标 + int8 长度在极端下标上回绕。
    _sent = s_sent.astype(np.int64)
    _len = s_len.astype(np.int64)
    s_start = sent_start[s_sent].astype(np.int64)
    s_end = (sent_end[_sent + _len - 1].astype(np.int64)) - 1
    print('  训练样本 %d 条（每条 = 同一篇文档里连续的 1~%d 句）'
          % (len(s_sent), cfg['MAX_SENTENCES']))
    print('  句数分布：1 句 %d，2 句 %d，3 句 %d'
          % (int((s_len == 1).sum()), int((s_len == 2).sum()), int((s_len == 3).sum())))

    # 验证集**按文档切**，不能按句切 —— 同一篇文档的相邻句一个在训练集、一个在
    # 验证集的话，它们本来就是连着说的，验证损失会被压得虚低。
    rng = np.random.default_rng(args.seed)
    perm = rng.permutation(n_docs)
    val_docs = max(1, int(n_docs * args.val_fraction))
    val_set = np.zeros(n_docs, dtype=bool)
    val_set[perm[:val_docs]] = True
    is_val = val_set[s_doc]
    va_start, va_end = s_start[is_val], s_end[is_val]
    tr_start, tr_end = s_start[~is_val], s_end[~is_val]
    print('  训练样本 %d，验证样本 %d（来自 %d 篇文档）'
          % (len(tr_start), len(va_start), val_docs))

    print('== 4/6 建模型 ==')
    chars, dim, heads, head_dim, ffn, layers = (
        cfg['CHARS'], cfg['DIM'], cfg['HEADS'],
        cfg['HEAD_DIM'], cfg['FFN'], cfg['LAYERS'])
    rope_base = float(cfg['ROPE_BASE'])

    def layernorm(x, gain, bias):
        mean = x.mean(-1, keepdim=True)
        var = x.var(-1, unbiased=False, keepdim=True)
        return (x - mean) / torch.sqrt(var + LAYER_NORM_EPS) * gain + bias

    def gelu(x):
        return 0.5 * x * (1.0 + torch.tanh(SQRT_2_OVER_PI * (x + GELU_CUBIC * x ** 3)))

    inv_freq = 1.0 / (rope_base ** (torch.arange(0, head_dim, 2).float() / head_dim))

    class Model(torch.nn.Module):
        def __init__(self):
            super().__init__()
            self.E = torch.nn.Parameter(torch.empty(chars, dim).normal_(0, 0.02))
            # 每层一套参数，用带层号的属性名注册 —— state_dict 的 key 就是
            # Wq0 / Wf2 这种，和 weight_order() 一一对应，导出时不必再翻译一遍。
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
            # x: [B, H, L, HD]；前后半配对旋转
            half = head_dim // 2
            x1 = x[..., :half]
            x2 = x[..., half:]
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
                q = self.rope(q, cos, sin)
                k = self.rope(k, cos, sin)
                att = (q @ k.transpose(-2, -1)) / (head_dim ** 0.5)
                # mask 的形状已经是 [B, 1, L, L]，直接广播到 [B, H, L, L]；
                # 多套一层 [:, None] 会变成五维，和 att 广播出 [B, B, H, L, L]
                att = att.masked_fill(~mask, float('-inf'))
                att = torch.softmax(att, dim=-1)
                a = (att @ v).transpose(1, 2).contiguous().reshape(b, L, dim)
                h = h + a @ getattr(self, 'Wo%d' % l).t()
                z = layernorm(h, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
                h = h + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
            h = layernorm(h, self.lnf_g, self.lnf_b)
            return h @ self.E.t()

    model = Model().to(device)
    param_count = sum(p.numel() for p in model.parameters())
    print('  参数量 %d（%.3f M）' % (param_count, param_count / 1e6))

    opt = torch.optim.AdamW(model.parameters(), lr=args.lr, weight_decay=0.01,
                            betas=(0.9, 0.95), eps=1e-8)

    def lr_at(step):
        if step < args.warmup:
            return args.lr * (step + 1) / args.warmup
        t = (step - args.warmup) / max(1, args.steps - args.warmup)
        t = min(1.0, max(0.0, t))
        cos = 0.5 * (1 + np.cos(np.pi * t))
        return args.lr * (args.min_lr_ratio + (1 - args.min_lr_ratio) * cos)

    # causal 掩码只跟长度 L 有关，缓存起来；顺带避免每个 batch 都把 [B,1,L,L]
    # 从内存搬到显存（那是 1.4MB 一次）。
    causal_cache = {}

    def make_batch(starts, ends, batch, rng_):
        pick = rng_.integers(0, len(starts), size=batch)
        st = starts[pick]
        ln = ends[pick] - st                      # 每条样本的 token 数
        L = int(ln.max())
        cols = np.arange(L, dtype=np.int64)
        valid = cols[None, :] < ln[:, None]
        pos = st[:, None] + cols[None, :]
        np.clip(pos, 0, len(stream) - 1, out=pos)
        # 一次索引把整批取出。原来是 batch 次 np.concatenate 加一次 Python
        # 循环填表 —— 那才是这一步 69ms 里的绝大部分。
        idx = np.where(valid, stream[pos], pad_id).astype(np.int64)
        valid_t = torch.from_numpy(valid).to(device)
        idx_t = torch.from_numpy(idx).to(device)
        causal = causal_cache.get(L)
        if causal is None:
            causal = torch.tril(torch.ones(L, L, dtype=torch.bool, device=device))
            causal_cache[L] = causal
        mask = causal[None, None] & valid_t[:, None, None, :]
        return idx_t, mask, valid_t

    def loss_of(idx, mask, valid):
        logits = model(idx, mask)
        lg = logits[:, :-1].reshape(-1, chars)
        tg = idx[:, 1:].reshape(-1)
        keep = valid[:, 1:].reshape(-1)
        raw = torch.nn.functional.cross_entropy(lg, tg, reduction='none')
        return (raw * keep).sum() / keep.sum().clamp(min=1)

    @torch.no_grad()
    def validate(rng_):
        model.eval()
        total = 0.0
        for _ in range(args.val_batches):
            idx, mask, valid = make_batch(va_start, va_end, args.batch, rng_)
            total += float(loss_of(idx, mask, valid))
        model.train()
        return total / args.val_batches

    def snapshot():
        return {k: v.detach().clone() for k, v in model.state_dict().items()}

    print('== 5/6 训练（warmup + 余弦衰减）==')
    tr_rng = np.random.default_rng(args.seed + 1)
    va_rng = np.random.default_rng(args.seed + 2)
    loss_sum = 0.0
    show = 0
    best_val = float('inf')
    best_state = snapshot()
    best_step = 0

    start_step = 0
    if args.resume:
        if not os.path.exists(args.resume):
            raise SystemExit('检查点不存在：' + args.resume)
        ck = torch.load(args.resume, map_location=device, weights_only=False)
        model.load_state_dict(ck['params'])
        opt.load_state_dict(ck['opt'])
        start_step = int(ck['step'])
        best_val = float(ck.get('best_val', float('inf')))
        best_step = int(ck.get('best_step', 0)) or start_step
        best_state = snapshot()
        print('  从第 %d 步的检查点继续（之前最佳验证损失 %.4f，第 %d 步）'
              % (start_step, best_val, best_step))

    started_train = time.time()

    for step in range(start_step + 1, args.steps + 1):
        for group in opt.param_groups:
            group['lr'] = lr_at(step - 1)
        idx, mask, valid = make_batch(tr_start, tr_end, args.batch, tr_rng)
        loss = loss_of(idx, mask, valid)
        opt.zero_grad(set_to_none=True)
        loss.backward()
        torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
        opt.step()

        loss_sum += float(loss.detach())
        show += 1

        if step % args.report_every == 0 or step == args.steps:
            if device == 'cuda':
                # 只在打印时同步一次。每一步都同步的话，CPU 提交下一个 kernel 会和
                # GPU 计算串成一条线，在 WDDM 驱动下这个开销非常大（实测每步多花
                # 20ms 以上，batch 8 和 batch 16 一样慢就是它造成的）；不同步时
                # CPU 可以跑在前面把命令排进队列。
                torch.cuda.synchronize()
            speed = step / max(1e-9, time.time() - started_train)
            print('  第 %d/%d 步  训练损失 %.4f  困惑度 %.1f  学习率 %.2e  (%.1f 步/秒)'
                  % (step, args.steps, loss_sum / show,
                     float(np.exp(loss_sum / show)), lr_at(step - 1), speed))
            loss_sum = 0.0
            show = 0

        if args.save_every and step % args.save_every == 0:
            torch.save({'params': model.state_dict(), 'opt': opt.state_dict(),
                        'step': step, 'best_val': best_val, 'best_step': best_step},
                       args.out + '.ckpt')

        if step % args.val_every == 0 or step == args.steps:
            vloss = validate(va_rng)
            mark = ''
            if vloss < best_val:
                best_val = vloss
                best_state = snapshot()
                best_step = step
                mark = '  ← 最佳'
            print('    验证损失 %.4f  困惑度 %.1f%s'
                  % (vloss, float(np.exp(vloss)), mark))

    model.load_state_dict(best_state)
    print('  用第 %d 步的检查点，验证损失 %.4f（困惑度 %.1f）'
          % (best_step, best_val, float(np.exp(best_val))))
    if device == 'cuda':
        print('  显存峰值：分配 %.1f MB，保留 %.1f MB'
              % (torch.cuda.max_memory_allocated() / 1048576.0,
                 torch.cuda.max_memory_reserved() / 1048576.0))

    print('== 6/6 导出 ==')
    params = {k: v.detach().cpu().numpy() for k, v in model.state_dict().items()}
    size = write_model(args.out, params, tokens, cfg['MAX_SENTENCES'], layers)
    print('  参数量：%d（%.3f M）' % (param_count, param_count / 1e6))
    print('  %s  (%.1f MB)' % (args.out, size / 1048576.0))
    print('  用时 %.0f 秒' % (time.time() - started))


# ----------------------------------------------------------- 导出 ----
def write_model(path, params, tokens, max_sentences, layers):
    """
    格式必须和 Java 的 ModelSerializer 一致（大端 float32），布局见
    MODEL-REFACTOR.md §3.2。

    先写到临时文件、成功了再改名覆盖。不然中途出错就会留下一个几十字节的
    半成品，输入法加载它直接报错 —— 那比没有模型还糟。
    """
    os.makedirs(os.path.dirname(path), exist_ok=True)
    tmp = path + '.tmp'
    with open(tmp, 'wb') as f:
        f.write(b'PYM1')
        f.write(struct.pack('>H', FORMAT_VERSION))
        f.write(struct.pack('>i', len(tokens) + 1))
        f.write(struct.pack('>q', tokens_hash(tokens, max_sentences)))
        for key in weight_order(layers):
            if key == 'O':
                # 训练时嵌入与输出绑定，导出时把 E 再写一遍当 O
                f.write(np.asarray(params['E'], dtype='>f4').tobytes())
                continue
            f.write(np.asarray(params[key], dtype='>f4').tobytes())
    os.replace(tmp, path)
    return os.path.getsize(path)


if __name__ == '__main__':
    main()
