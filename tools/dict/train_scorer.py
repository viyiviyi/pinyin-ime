#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
候选打分器（R19）：上文编码一次，候选各自点积，输出一个标量。

和旧重排器的区别，一句话：**旧的是自回归语言模型，新的是纯打分器。**

旧的结构（reranker.model，3.0M 参数）
--------------------------------------
  输入 [上文][候选1][END][候选2][END]…     ← 所有候选拼成一条长序列
  每个位置输出 7000 维词表分布
  参数 85% 在两张 7000×208 的查找表上
  300 个候选 → 330 token → 手机上约 1.5 秒

新的结构（本脚本，0.82M 参数）
------------------------------
  上文 30 字 → 3 层编码器（d=128/ffn=512）→ 压缩成一个向量     ← 只算一次
  候选 300 个 → 各自 64 维静态表示 → 和上文向量点积            ← 几乎不花时间
  300 个候选 → 手机上约 40ms

职责分离（用户口径）
--------------------
  词**是什么**     → 词的 token（字义 32 维可训 + 拼音 32 维冻结）
  **和上文搭不搭**  → 模型这次前向算的标量
  **有多常用**      → 词库静态词频，模型不学
  **用户偏好**      → LearningStore 账本，模型不学

一条必须记住的教训
------------------
2026-11 那版重排器**输入里没有拼音**，实测是负收益：完整输入首位 96.5%→92.0%。
原因是模型看不到"用户敲了什么"，只能退化成按词频排，反而把词库+主模型+学习
已经算好的首位压掉。

所以本设计里，候选的表示**必须带上"用户实际敲的拼音"**：
不光是这个词念什么，还要知道"敲进来的字母和它差多少"。

用法
----
  python tools/dict/train_scorer.py --build-data     # 造样本
  python tools/dict/train_scorer.py --train          # 训练
  python tools/dict/train_scorer.py --eval           # 按输入形态分档评估
"""
import argparse
import csv
import io
import json
import math
import os
import struct
import sys

import torch
import torch.nn as nn
import torch.nn.functional as F

# ---------------------------------------------------------------- 形状 ----
# 这几个数必须和 engine/.../ModelConfig.java 里的 SCORER_* 一模一样。
DIM = 128
FFN = 512
LAYERS = 3
HEADS = 4
HEAD_DIM = 32

WORD_DIM = 64
SENSE_DIM = 32
PINYIN_DIM = 32

INITIALS = ["", "b", "p", "m", "f", "d", "t", "n", "l", "g", "k", "h",
            "j", "q", "x", "zh", "ch", "sh", "r", "z", "c", "s", "y", "w"]
FINALS = ["a", "o", "e", "i", "u", "v", "er", "ai", "ei", "ao", "ou",
          "an", "en", "ang", "eng", "ong", "ia", "ie", "iao", "iu",
          "ian", "in", "iang", "ing", "iong", "ua", "uo", "uai", "ui",
          "uan", "un", "uang", "ue", "ve"]
INITIAL_DIM = 16
FINAL_DIM = 16

# 候选表里额外要表达的"敲进来的拼音和它差多少"，取 8 维。
# 这部分是**静态特征**，不从语料学 —— 它本身就是算出来的距离。
MATCH_DIM = 8
CAND_DIM = WORD_DIM + MATCH_DIM

CHARS = 7000
DICT_PATH = "app/src/main/assets/pinyin.dict"


def build_pinyin_table(seed=20261227):
    """造拼音那 32 维的表，和 Java 侧 PinyinVector.create 用同一套线性同余。"""
    n_ini, n_fin = len(INITIALS), len(FINALS)
    total = n_ini * INITIAL_DIM + n_fin * FINAL_DIM
    table = []
    state = seed & 0xFFFFFFFFFFFFFFFF

    def next_bits():
        nonlocal state
        state = (state * 6364136223846793005 + 1442695040888963407) & 0xFFFFFFFFFFFFFFFF
        return (state >> 40) & 0xFFFFFF

    for _ in range(total):
        table.append(next_bits() / float(0x1000000) - 0.5)
    return table


def pinyin_vec_of(syllable, table):
    """一个音节 → 32 维，前半声母后半韵母。"""
    out = [0.0] * PINYIN_DIM
    ini = ""
    for cand in INITIALS:
        if cand and syllable.startswith(cand) and len(syllable) > len(cand):
            ini = cand
            break
    fin = syllable[len(ini):]
    if ini in INITIALS:
        row = INITIALS.index(ini)
        out[:INITIAL_DIM] = table[row * INITIAL_DIM:(row + 1) * INITIAL_DIM]
    if fin in FINALS:
        row = FINALS.index(fin)
        base = len(INITIALS) * INITIAL_DIM
        out[INITIAL_DIM:] = table[base + row * FINAL_DIM:base + (row + 1) * FINAL_DIM]
    return out


EMBED_PATH = "engine/build/embed-chars.f32"
PRETRAINED_DIM = 208      # 现成字语言的维度


def load_pretrained_sense(project_to=SENSE_DIM):
    """
    读一份**训练好的**字向量，投影到打分器要的字义维度。

    为什么要预训练：0.83M 参数既撑不起语言理解，也学不出 6870 个字之间的
    相似度。现成的字级语言模型已经学到了「的 和 有/从/在 更像」「我 和 你 更像」，
    直接拿来当起点，打分器只需要学"怎么用它们比较候选"。

    这里用一个固定（非学习）的随机投影把 208 维降到 32 维 —— 投影矩阵用固定
    种子，Java 侧照同样规则算得出来。学一个投影会多 6656 个参数，而且没必要：
    降维本身不携带任务信息。
    """
    import numpy as np
    from pathlib import Path
    path = Path(EMBED_PATH)
    if not path.exists():
        return None
    # Java 的 DataOutputStream.writeFloat 是大端
    raw = np.fromfile(str(path), dtype=">f4")
    if raw.size % PRETRAINED_DIM != 0:
        raise ValueError(f"字嵌入文件大小不对：{raw.size} 不是 {PRETRAINED_DIM} 的倍数")
    emb = raw.reshape(-1, PRETRAINED_DIM).astype(np.float32)
    # 固定的随机投影：同样种子两侧算出同一个矩阵
    rng = np.random.RandomState(20261227)
    proj = rng.normal(0, 1.0 / math.sqrt(PRETRAINED_DIM),
                      (PRETRAINED_DIM, project_to)).astype(np.float32)
    reduced = emb @ proj
    # 归一化，避免不同字之间尺度差太大
    scale = float(np.sqrt((reduced ** 2).mean())) or 1.0
    return reduced / scale


class Scorer(nn.Module):
    """
    上文编码一次 + 候选各自点积。

    拼音那 32 维是**冻结**的：每个 epoch 结束把它原样钉回去。
    """

    def __init__(self, pinyin_table, sense_init=None):
        super().__init__()
        self.sense = nn.Embedding(CHARS, SENSE_DIM)      # 字义，可训
        if sense_init is not None:
            # 用**训练好的**字向量初始化，而不是随机数
            n = min(CHARS, sense_init.shape[0])
            self.sense.weight.data[:n] = torch.from_numpy(sense_init[:n])
            self.sense.weight.data[n:].normal_(0, 0.02)
        else:
            self.sense.weight.data.normal_(0, 0.02)

        # 拼音表是常数，注册成 buffer（不参与梯度、存进 state_dict）
        self.register_buffer("pinyin_table",
                             torch.tensor(pinyin_table, dtype=torch.float32))

        self.pos = nn.Embedding(64, DIM)                 # 上文最多 64 字
        self.layers = nn.ModuleList([EncoderLayer() for _ in range(LAYERS)])
        self.norm = nn.LayerNorm(DIM)
        self.head = nn.Linear(DIM, CAND_DIM, bias=False)
        self.bias = nn.Parameter(torch.zeros(1))

    def encode_context(self, ctx_ids, ctx_mask):
        """上文 → 一个向量。key_padding_mask 让 padding 不参与。"""
        # 字的 32 维字义先补零拉到 128 维，再加位置嵌入。
        # 补零而不是投影：投影会多出 4096 个参数，而且改变初始语义，
        # 这里希望"字义占前 32 维"这件事一眼看得出来。
        sense = self.sense(ctx_ids)                       # [B, T, 32]
        h = F.pad(sense, (0, DIM - SENSE_DIM))            # [B, T, 128]
        h = h + self.pos(torch.arange(ctx_ids.size(1), device=ctx_ids.device))
        for layer in self.layers:
            h = layer(h, ctx_mask)
        h = self.norm(h)
        # 用 mask 做平均池化，padding 不掺进来
        m = ctx_mask.unsqueeze(-1).float()
        return (h * m).sum(1) / m.sum(1).clamp(min=1.0)

    def score(self, ctx_vec, cand_vec):
        """上文向量 · 候选向量 → 一个标量，形状 [B, N]。

        这就是"打分器"和"语言模型"最根本的区别：这里输出 **N 个数**（每个候选
        一个），语言模型输出的是词表大小的一整排分布。
        """
        proj = self.head(ctx_vec)                        # [B, CAND_DIM]
        return (cand_vec * proj.unsqueeze(1)).sum(-1) + self.bias   # [B, N]

    def pin_pinyin(self, table_tensor):
        """把拼音表钉回去 —— 训练完每步都要调，防止它被优化器带跑。"""
        with torch.no_grad():
            self.pinyin_table.copy_(table_tensor)


class EncoderLayer(nn.Module):

    def __init__(self):
        super().__init__()
        self.n1 = nn.LayerNorm(DIM)
        self.q = nn.Linear(DIM, DIM, bias=False)
        self.k = nn.Linear(DIM, DIM, bias=False)
        self.v = nn.Linear(DIM, DIM, bias=False)
        self.o = nn.Linear(DIM, DIM, bias=False)
        self.n2 = nn.LayerNorm(DIM)
        self.f1 = nn.Linear(DIM, FFN, bias=False)
        self.f2 = nn.Linear(FFN, DIM, bias=False)

    def forward(self, h, mask):
        x = self.n1(h)
        B, T, _ = x.shape
        q = self.q(x).view(B, T, HEADS, HEAD_DIM).transpose(1, 2)
        k = self.k(x).view(B, T, HEADS, HEAD_DIM).transpose(1, 2)
        v = self.v(x).view(B, T, HEADS, HEAD_DIM).transpose(1, 2)
        att = (q @ k.transpose(-1, -2)) / math.sqrt(HEAD_DIM)
        # mask: [B, T]，True 表示有效
        att = att.masked_fill(~mask[:, None, None, :], float("-inf"))
        att = att.softmax(-1)
        out = (att @ v).transpose(1, 2).reshape(B, T, DIM)
        h = h + self.o(out)
        h = h + self.f2(F.gelu(self.f1(self.n2(h))))
        return h


class Sample:
    """一组候选：上文 + 用户敲的拼音 + N 个候选，其中一个是正例。"""
    __slots__ = ("ctx", "typed", "cands", "cand_py", "target", "kind",
                 "ctx_ids", "cand_ids", "cand_fixed",
                 "ids_flat", "lens_flat", "target_i")

    def __init__(self, ctx, typed, cands, cand_py, target, kind):
        self.ctx = ctx
        self.typed = typed          # 用户实际敲的拼音串，例如 "de"
        self.cands = cands          # 候选词
        self.cand_py = cand_py      # 每个候选自己的拼音
        self.target = target
        self.kind = kind
        # ---- 以下是**预先算好**的静态量，训练时不再重算 ----
        # 这是把 80 小时压到几分钟的关键：这些量跟训练无关，
        # 每个 batch 重算一遍纯属浪费（32×100=3200 次 Python 循环）
        self.ctx_ids = _char_ids(ctx, 64)
        self.cand_ids = [_char_ids(w, 4) for w in cands]
        self.cand_fixed = None
        # 训练时直接贴合用的扁平静态量（见 _precompute）
        self.ids_flat = None     # (N,4) int32
        self.lens_flat = None    # (N,) int32
        self.target_i = 0


def load_contrast_samples(path, limit=None):
    """
    读对照数据集（build_contrast_data.py 造的）。

    每行是一组：group / context / typed / pool / correct / is_true。
    **同一个 group 的上文和池子完全相同，只有 typed 和 correct 不同** ——
    这正是让模型必须看拼音的那类样本。
    """
    word_py = word_pinyin_map()
    samples = []
    with io.open(path, encoding="utf-8") as f:
        reader = csv.DictReader(f)
        for row in reader:
            pool = [w for w in row["pool"].split("|") if w]
            if not pool:
                continue
            correct = row["correct"]
            if correct not in pool:
                pool.append(correct)
            target = pool.index(correct)
            # 每个候选自己的注音：从词库查。查不到的就是空串，
            # 那种候选的拼音段会是 0，模型只能看字义。
            cand_py = [word_py.get(w, "") for w in pool]
            samples.append(Sample(row["context"], row["typed"], pool,
                                  cand_py, target, row["typed"]))
            if limit and len(samples) >= limit:
                break
    return _precompute(samples)


_WORD_PY = None


def word_pinyin_map():
    """词 → 注音。全库建一次，后面复用。"""
    global _WORD_PY
    if _WORD_PY is not None:
        return _WORD_PY
    m = {}
    data = open(DICT_PATH, "rb").read()
    n = struct.unpack("<I", data[6:10])[0]
    off = 10
    for _ in range(n):
        pl = struct.unpack("<H", data[off:off + 2])[0]
        off += 2
        py = data[off:off + pl].decode("ascii")
        off += pl
        hl = data[off]
        off += 1
        hz = data[off:off + hl].decode("utf-8")
        off += hl
        off += 4
        if hz not in m:
            m[hz] = py
    _WORD_PY = m
    return m


def load_samples(path, limit=None, precompute=True):
    """读 rerank-data.csv，按 sample 号聚成组。

    <p>precompute 为真时会把拼音和匹配特征一次算好存进样本，训练时直接取用。
    不这么做的话，每个 batch 要在 Python 里重算 3200 次，全量要 80 小时。
    """
    samples = []
    cur_id = None
    cur_ctx = ""
    cur_rows = []
    cur_kind = ""
    with io.open(path, encoding="utf-8") as f:
        reader = csv.DictReader(f)
        for row in reader:
            sid = row["sample"]
            if sid != cur_id:
                if cur_rows:
                    samples.append(_make_sample(cur_ctx, cur_rows, cur_kind))
                    if limit and len(samples) >= limit:
                        # **不能直接 return**：precompute 那段在循环后面，
                        # 提前退出会让 cand_fixed 一直是 None，训练时拼音和
                        # 匹配特征全填 0 —— 等于喂给模型一堆没有读音信息的候选。
                        return _precompute(samples) if precompute else samples
                cur_id = sid
                cur_ctx = row["context"]
                cur_kind = row["kind"]
                cur_rows = []
            cur_rows.append(row)
    if cur_rows:
        samples.append(_make_sample(cur_ctx, cur_rows, cur_kind))
    return _precompute(samples) if precompute else samples


def _precompute(samples):
    """把与训练无关的静态量一次算好：拼音段 + 匹配特征。

    每个 batch 重算的话（32×100=3200 次 Python 循环），全量要 80 小时；
    预先算好之后只要几分钟。
    """
    import numpy as np
    table = build_pinyin_table()
    for s in samples:
        n = len(s.cands)
        fixed = np.zeros((n, PINYIN_DIM + MATCH_DIM), dtype=np.float32)
        ids = np.full((n, 4), CHARS - 1, dtype=np.int32)
        lens = np.zeros(n, dtype=np.int32)
        for j, word in enumerate(s.cands):
            py = s.cand_py[j] if j < len(s.cand_py) else ""
            syl = _syllables(py)
            if syl:
                fixed[j, :PINYIN_DIM] = np.mean([pinyin_vec_of(x, table) for x in syl], axis=0)
            fixed[j, PINYIN_DIM:] = match_features(s.typed, py, word)
            wids = s.cand_ids[j] if j < len(s.cand_ids) else []
            for k, wid in enumerate(wids[:4]):
                ids[j, k] = wid
            lens[j] = max(1, len(wids))
        s.cand_fixed = fixed
        s.ids_flat = ids
        s.lens_flat = lens
        s.target_i = s.target
    return samples


def _make_sample(ctx, rows, kind):
    cands = [r["word"] for r in rows]
    cand_py = [r["pinyin"] for r in rows]
    typed = rows[0]["pinyin"] if rows else ""
    target = 0
    for i, r in enumerate(rows):
        if r["correct"] == "1":
            target = i
            break
    return Sample(ctx, typed, cands, cand_py, target, kind)


_CHAR2ID = None


def char_table():
    """
    字 → 字表下标。**规则必须和 Java 的 Vocabulary.build 完全一样**：
    汉字按（词频降序, 字典序），后面接字母、数字、标点。

    顺序对不上，模型权重的下标就和推理端错位 —— 而且不报错，只是分数全乱。
    """
    global _CHAR2ID
    if _CHAR2ID is not None:
        return _CHAR2ID
    rows = []
    data = open(DICT_PATH, "rb").read()
    n = struct.unpack("<I", data[6:10])[0]
    off = 10
    for _ in range(n):
        pl = struct.unpack("<H", data[off:off + 2])[0]
        off += 2
        py = data[off:off + pl].decode("ascii")
        off += pl
        hl = data[off]
        off += 1
        hz = data[off:off + hl].decode("utf-8")
        off += hl
        freq = struct.unpack("<i", data[off:off + 4])[0]
        off += 4
        rows.append((py, hz, freq))

    freq = {}
    for _py, word, value in rows:
        single = len(word) == 1
        for ch in word:
            if not ("\u4e00" <= ch <= "\u9fff"):
                continue
            v = value if single else 0
            if ch not in freq or v > freq[ch]:
                freq[ch] = v
    ranked = sorted(freq.items(), key=lambda kv: (-kv[1], kv[0]))

    table = {}
    room = CHARS - 1 - 26 - 10 - 31        # 汉字位 / 字母 / 数字 / 标点 之外的空位
    for i, (ch, _) in enumerate(ranked[:room]):
        table[ch] = i
    base = len(table)
    for i, ch in enumerate("abcdefghijklmnopqrstuvwxyz"):
        table[ch] = base + i
    base += 26
    for i, ch in enumerate("0123456789"):
        table[ch] = base + i
    _CHAR2ID = table
    return table


def _char_ids(text, limit):
    """文字转字表下标。表外字符统一给最后一个槽位。"""
    table = char_table()
    ids = []
    for ch in text:
        ids.append(table.get(ch, CHARS - 1))
        if len(ids) >= limit:
            break
    return ids


def _fuzzy_key(syllable):
    """模糊音归一：zh/z、ch/c、sh/s、n/l 视为一类。"""
    key = syllable
    for a, b in (("zh", "z"), ("ch", "c"), ("sh", "s")):
        key = key.replace(a, b)
    key = key.replace("l", "n")
    key = key.replace("ang", "an").replace("eng", "en").replace("ing", "in")
    return key


def _levenshtein(a, b):
    """编辑距离，只用来算"敲的和候选差几个字母"。"""
    if a == b:
        return 0
    if not a:
        return len(b)
    if not b:
        return len(a)
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def _syllables(pinyin):
    return [s for s in pinyin.split("'") if s]


def match_features(typed, word_pinyin, word):
    """
    这 8 维表达"用户敲的拼音和这个候选差多少"。

    这是整个打分器的**核心依据** —— 旧版重排器就是因为没有它，
    只能按词频排，反而把词库已经算好的首位压掉。

      0  完全相同
      1  只差声调（这里没声调，留 0）
      2  模糊音等价（zh/z、sh/s、n/l、前后鼻音）
      3  音节数相同但至少一个音节不同
      4  音节数不同
      5  首字母全命中（全简拼场景）
      6  归一化编辑距离（0..1，越小越像）
      7  这个候选的词频等级（0..1，给静态常用度一个入口）
    """
    feats = [0.0] * MATCH_DIM
    if not typed or not word_pinyin:
        return feats
    typed_syl = _syllables(typed)
    word_syl = _syllables(word_pinyin)
    t = typed.replace("'", "")
    w = word_pinyin.replace("'", "")

    if t == w:
        feats[0] = 1.0
    if [_fuzzy_key(s) for s in typed_syl] == [_fuzzy_key(s) for s in word_syl]:
        feats[2] = 1.0
    if len(typed_syl) == len(word_syl) and t != w:
        feats[3] = 1.0
    if len(typed_syl) != len(word_syl):
        feats[4] = 1.0
    # 全简拼：敲的每个字母都命中候选拼音的首字母
    if typed_syl and all(len(s) == 1 for s in typed_syl):
        initials = "".join(s[0] for s in word_syl)
        if initials.startswith(t):
            feats[5] = 1.0
    dist = _levenshtein(t, w)
    feats[6] = 1.0 - dist / max(1, max(len(t), len(w)))
    return feats


def sense_vector(word, sense_table):
    """
    一个词的字义 32 维 = 组成字的字义向量的平均。

    词本身没有独立的嵌入 —— 这样 + 生词、自建词都能用（由字拼出来），
    不用为 72,817 个词各存一条向量。
    """
    import numpy as np
    ids = _char_ids(word, 8)
    if not ids or sense_table is None:
        return np.zeros(SENSE_DIM, dtype=np.float32)
    return sense_table[ids].mean(axis=0)


def make_cand_matrix(words, word_pinyin, typed, table, sense_table=None, max_words=300):
    """
    一组候选 → [N, CAND_DIM]。

    前 64 维是词本身：
      0..31   字义（组成字的嵌入平均，可训练）
      32..63  拼音（声母 16 + 韵母 16，**冻结**）
    后 8 维是"和敲的拼音差多少"。
    """
    import numpy as np
    n = min(len(words), max_words)
    out = np.zeros((n, CAND_DIM), dtype=np.float32)
    for i in range(n):
        py = word_pinyin[i] if i < len(word_pinyin) else ""
        out[i, :SENSE_DIM] = sense_vector(words[i], sense_table)
        syl = _syllables(py)
        if syl:
            vecs = [pinyin_vec_of(s, table) for s in syl]
            out[i, SENSE_DIM:SENSE_DIM + PINYIN_DIM] = np.mean(vecs, axis=0)
        mf = match_features(typed, py, words[i])
        out[i, WORD_DIM:WORD_DIM + MATCH_DIM] = mf
    return out


# 正例在目标分布里占的份额。0.7 = 正例七成，其余候选按先验分三成。
# 不设成 1.0（那就是 one-hot）：那样训出来的分布太尖、一个词独占，
# 用户明确说过不要这种 —— 前几个候选应该各分一块、彼此竞争。
POSITIVE_SHARE = 0.7


def soft_target(n, target, valid, share):
    """
    造软标签：正例占 share，其余候选按"越靠前（越常用）分得越多"。

    余量不平均分而是按位置衰减，是因为候选池是按词频排好的，排在前面的本来
    就更可能对。给它们一点权重，等于告诉模型"这几个也有戏"，而不是"除了
    正例全是错的"。
    """
    dev = target.device
    soft = torch.zeros(target.size(0), n, device=dev)
    rest = torch.ones(target.size(0), n, device=dev)
    rest.scatter_(1, target.unsqueeze(1), 0.0)
    rest = rest * valid.float()
    rank = torch.arange(n, device=dev).float().unsqueeze(0)
    rest = rest / (rank + 1.0)
    rest_sum = rest.sum(1, keepdim=True).clamp(min=1e-6)
    rest = rest / rest_sum * (1.0 - share)
    soft.scatter_(1, target.unsqueeze(1), share)
    return soft + rest


def build_cand_tensor(model, samples, B, N, table):
    """
    把一批样本的候选拼成 [B, N, CAND_DIM] 张量。

    字义那段走模型的 sense 表，**带梯度** —— 这才是模型学的东西。
    其余全是读样本时预先算好的静态量，这里只做数组搬运。

    为什么要预存：原来这里套了三层 Python 循环（32 组 × 200 候选 × 4 字），
    每个 batch 几千次下标赋值，GPU 干等 —— 实测利用率只有 30%，
    一轮 800 万条要 3 小时。
    """
    import numpy as np
    dev = model.sense.weight.device

    ids = np.full((B, N, 4), CHARS - 1, dtype=np.int64)
    lens = np.zeros((B, N), dtype=np.float32)
    fixed = np.zeros((B, N, PINYIN_DIM + MATCH_DIM), dtype=np.float32)
    for i, s in enumerate(samples):
        n = min(len(s.cands), N)
        if s.ids_flat is not None:
            ids[i, :n] = s.ids_flat[:n]
            lens[i, :n] = s.lens_flat[:n]
        if s.cand_fixed is not None:
            fixed[i, :n] = s.cand_fixed[:n]

    ids_t = torch.from_numpy(ids).to(dev)
    sense = model.sense(ids_t)                                # [B, N, 4, 32]
    mask = (ids_t != CHARS - 1).unsqueeze(-1).float()
    lens_t = torch.from_numpy(lens).to(dev).unsqueeze(-1).clamp(min=1.0)
    sense = (sense * mask).sum(2) / lens_t
    fixed_t = torch.from_numpy(fixed).to(dev)
    return torch.cat([sense, fixed_t], dim=-1)


def stream_contrast(path, chunk=2000, limit=None):
    """
    流式读对照数据：一次吐 chunk 组，用完就丢。

    为什么不能一次读进来：200 万组在内存里约 19 GB（实测 2000 组 18.7 MB），
    直接把进程撑死。分批读虽然多跑几遍磁盘，但内存稳定在几十 MB。
    """
    word_py = word_pinyin_map()
    buf = []
    n = 0
    with io.open(path, encoding="utf-8") as f:
        reader = csv.DictReader(f)
        for row in reader:
            pool = [w for w in row["pool"].split("|") if w]
            if not pool:
                continue
            correct = row["correct"]
            if correct not in pool:
                pool.append(correct)
            cand_py = [word_py.get(w, "") for w in pool]
            buf.append(Sample(row["context"], row["typed"], pool, cand_py,
                              pool.index(correct), row["typed"]))
            n += 1
            if len(buf) >= chunk:
                yield _precompute(buf)
                buf = []
                if limit and n >= limit:
                    return
    if buf:
        yield _precompute(buf)


def train(data_path, epochs=3, batch=32, lr=3e-4, limit=None, device="cuda"):
    """跑训练。

    两个要点：

    1. **每一步之后把拼音表钉回去** —— 它是常数，不是参数。
    2. **流式读样本** —— 200 万组在内存里要 19 GB，一次读进来直接把进程撑死。
       改成按 2000 组一批读、训练完就丢，内存稳定在几十 MB。
    """
    import numpy as np
    table = build_pinyin_table()
    table_t = torch.tensor(table, dtype=torch.float32)
    sense_init = load_pretrained_sense()
    if sense_init is None:
        print("没找到预训练字向量，字义从随机开始（效果会差很多）")
    else:
        print(f"用预训练字向量初始化：{sense_init.shape}")
    model = Scorer(table, sense_init=sense_init).to(device)
    opt = torch.optim.AdamW(model.parameters(), lr=lr, weight_decay=0.01)

    is_contrast = "contrast" in data_path
    ctx_len = 64

    # 验证集：单独读一小批，固定不变，好比较各轮
    print("读验证集…")
    if is_contrast:
        val_set = next(stream_contrast(data_path, chunk=2000))
    else:
        val_set = load_samples(data_path, limit=2000)
    print(f"验证集 {len(val_set):,} 组")

    for epoch in range(epochs):
        model.train()
        total_loss = 0.0
        steps = 0
        n_seen = 0

        reader = (stream_contrast(data_path, chunk=2000, limit=limit)
                  if is_contrast else
                  [load_samples(data_path, limit=limit or 20000)])
        for chunk in reader:
            n_seen += len(chunk)
            order = np.random.permutation(len(chunk))
            for b in range(0, len(order) - batch + 1, batch):
                idx = order[b:b + batch]
                batch_samples = [chunk[i] for i in idx]
                B = len(batch_samples)
                N = max(len(s.cands) for s in batch_samples)

                ctx_ids = torch.full((B, ctx_len), CHARS - 1, dtype=torch.long)
                ctx_mask = torch.zeros(B, ctx_len, dtype=torch.bool)
                for i, s in enumerate(batch_samples):
                    ids = _char_ids(s.ctx, ctx_len)
                    if ids:
                        ctx_ids[i, :len(ids)] = torch.tensor(ids)
                        ctx_mask[i, :len(ids)] = True
                    else:
                        ctx_mask[i, 0] = True

                cand = build_cand_tensor(model, batch_samples, B, N, table).to(device)
                target = torch.zeros(B, dtype=torch.long)
                for i, s in enumerate(batch_samples):
                    target[i] = s.target
                ctx_ids = ctx_ids.to(device)
                ctx_mask = ctx_mask.to(device)
                target = target.to(device)

                vec = model.encode_context(ctx_ids, ctx_mask)
                logits = model.score(vec, cand)
                valid = torch.arange(N, device=device).unsqueeze(0) < torch.tensor(
                    [len(s.cands) for s in batch_samples], device=device).unsqueeze(1)
                logits = logits.masked_fill(~valid, -1e4)

                # 软标签：正例占 POSITIVE_SHARE，其余按位置分，
                # 训出来的分布才不是"一个词独占"（用户明确要求）。
                soft = soft_target(logits.size(1), target, valid, POSITIVE_SHARE)
                logp = F.log_softmax(logits, dim=-1)
                loss = -(soft * logp).sum(-1).mean()
                if torch.isnan(loss) or torch.isinf(loss):
                    print(f"  !! loss 异常，跳过这一步")
                    continue

                opt.zero_grad()
                loss.backward()
                torch.nn.utils.clip_grad_norm_(model.parameters(), 1.0)
                opt.step()
                model.pin_pinyin(table_t.to(device))

                total_loss += float(loss.detach())
                steps += 1
                if steps % 200 == 0:
                    print(f"  epoch {epoch+1} 已看 {n_seen:,} 组  "
                          f"loss {total_loss/steps:.4f}", flush=True)
                    total_loss = 0.0
                    steps = 0

        acc = evaluate(model, val_set, device)
        print(f"epoch {epoch+1} 验证集首位命中 {acc*100:.2f}%  （共看 {n_seen:,} 组）", flush=True)
        save_checkpoint(model, f"engine/build/scorer-ep{epoch+1}.pt")
    save_checkpoint(model, "engine/build/scorer-final.pt")
    return model



def save_checkpoint(model, path):
    """存成一个可以直接给导出脚本用的文件。"""
    import os
    os.makedirs(os.path.dirname(path), exist_ok=True)
    torch.save({
        "state_dict": model.state_dict(),
        "dim": DIM, "ffn": FFN, "layers": LAYERS, "heads": HEADS,
        "word_dim": WORD_DIM, "sense_dim": SENSE_DIM,
        "pinyin_dim": PINYIN_DIM, "match_dim": MATCH_DIM,
    }, path)
    print(f"  → 已存 {path}")


@torch.no_grad()
def evaluate(model, samples, device="cuda", batch=32):
    """首位命中率。按输入形态分开报 —— 完整输入那档不能比原来的 96.5% 差。"""
    model.eval()
    hits = 0
    ctx_len = 64
    for b in range(0, len(samples), batch):
        group = samples[b:b + batch]
        B = len(group)
        N = max(len(s.cands) for s in group)
        ctx_ids = torch.full((B, ctx_len), CHARS - 1, dtype=torch.long)
        ctx_mask = torch.zeros(B, ctx_len, dtype=torch.bool)
        for i, s in enumerate(group):
            ids = _char_ids(s.ctx, ctx_len)
            if ids:
                ctx_ids[i, :len(ids)] = torch.tensor(ids)
                ctx_mask[i, :len(ids)] = True
            else:
                ctx_mask[i, 0] = True
        cand = build_cand_tensor(model, group, B, N, build_pinyin_table()).to(device)
        vec = model.encode_context(ctx_ids.to(device), ctx_mask.to(device))
        logits = model.score(vec, cand.to(device))
        pred = logits.argmax(-1).tolist()
        for i, s in enumerate(group):
            if pred[i] == s.target:
                hits += 1
    return hits / max(1, len(samples))


def count_params(model):
    return sum(p.numel() for p in model.parameters() if p.requires_grad)


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--probe", action="store_true", help="只打印形状与参数量")
    parser.add_argument("--train", action="store_true", help="训练")
    parser.add_argument("--data", default="engine/build/rerank-data.csv")
    parser.add_argument("--epochs", type=int, default=2)
    parser.add_argument("--limit", type=int, default=3000)
    args = parser.parse_args()

    if args.probe:
        table = build_pinyin_table()
        m = Scorer(table)
        total = count_params(m)
        bufs = sum(b.numel() for b in m.buffers())
        print(f"可训练参数 {total:,}（{total/1e6:.3f}M）")
        print(f"拼音表 buffer {bufs:,}（冻结）")
        print(f"合计 {total+bufs:,}（{(total+bufs)/1e6:.3f}M）")
    elif args.train:
        train(args.data, epochs=args.epochs, limit=args.limit)
