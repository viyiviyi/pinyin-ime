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
    for name in ('CHARS', 'MAX_SENTENCES', 'ROPE_BASE'):
        m = re.search(r'public static final int %s\s*=\s*(\d+)' % name, src)
        if not m:
            m = re.search(r'public static final float %s\s*=\s*([\d.]+)' % name, src)
        if not m:
            raise SystemExit('ModelConfig 里找不到 %s' % name)
        cfg[name] = float(m.group(1)) if '.' in m.group(1) else int(m.group(1))
    # 形状：优先读拼音模型专用的一套（PINYIN_*），没有就退回共用的
    for name in ('DIM', 'HEADS', 'HEAD_DIM', 'LAYERS', 'FFN'):
        m = re.search(r'public static final int PINYIN_%s\s*=\s*(\d+)' % name, src)
        if not m:
            m = re.search(r'public static final int %s\s*=\s*(\d+)' % name, src)
        if not m:
            raise SystemExit('ModelConfig 里找不到 %s' % name)
        cfg[name] = int(m.group(1))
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


def shapes_of(window_pairs, start, ids, rng, deep=True):
    """
    把一个窗口展开成输入形态。

    deep=True：**逐音节穷举**。窗口里每个音节都分别当一次出错位，各来一遍
    漏一个字母、多一个字母、打错若干个字母（换相邻键）、只打首字母。
    这样"每个字都可能输错"是逐个覆盖到的，不是只挑一个位置轮换。

    打错的字母个数是随机的，从 1 个到音节长度的四分之一，向上取整。
    拇指打字一次手滑通常只错一两个键，不会整节全错；错到四分之一已经
    是连击好几下的程度了。

    deep=False：只产全拼和全简拼两条，用在绝大多数句子上保语言多样性。

    返回 [(形态名, [每个音节的字母列表], [每个音节的目标汉字])]。
    """
    typed = [p for p, _c in window_pairs]
    targets = [c for _p, c in window_pairs]
    n = len(typed)

    def to_ids(syllables):
        return [[ids[x] for x in s] for s in syllables]

    out = [('全拼', to_ids(typed), targets)]
    out.append(('全简拼', to_ids([s[0] for s in typed]), targets))
    if not deep:
        return out

    if n >= 2:
        half = n // 2
        mixed = [s[0] if k < half else s for k, s in enumerate(typed)]
        out.append(('半简拼', to_ids(mixed), targets))

    for pos in range(n):
        pinyin = typed[pos]
        if len(pinyin) < 2:
            continue
        # 同一个音节里被改的字母位置按 (start + pos) 轮换：全铺开会再涨一个
        # 数量级，轮换能保证每个字母位置都轮到过。
        k = (start + pos) % (len(pinyin) - 1) + 1

        dropped = list(typed)
        dropped[pos] = pinyin[:k] + pinyin[k + 1:]
        out.append(('漏字母', to_ids(dropped), targets))

        doubled = list(typed)
        doubled[pos] = pinyin[:k] + pinyin[k] + pinyin[k:]
        out.append(('多字母', to_ids(doubled), targets))

        # 打错若干字母：个数随机 1 到四分之一（向上取整），位置随机，
        # 每个都换成键盘上相邻的键。整节全错不再单独产一条，它被这个覆盖。
        upper = max(1, (len(pinyin) + 3) // 4)
        errors = int(rng.integers(1, upper + 1))
        spots = rng.choice(len(pinyin), size=min(errors, len(pinyin)), replace=False)
        broken = list(pinyin)
        changed = False
        for spot in spots:
            near = ADJACENT.get(broken[spot], '')
            if not near:
                continue
            broken[spot] = near[0]
            changed = True
        if changed:
            wrong = list(typed)
            wrong[pos] = ''.join(broken)
            # 把错几个字母写进形态名，校验时能看到 1 到四分之一是不是真的展开了
            out.append(('打错%d' % sum(1 for a, b in zip(pinyin, wrong[pos]) if a != b),
                        to_ids(wrong), targets))

        # 只打首字母（这一个音节简拼，其余保持完整）
        initial = list(typed)
        initial[pos] = pinyin[0]
        out.append(('首字母', to_ids(initial), targets))

    if len(typed[-1]) > 2:
        cut = list(typed)
        cut[-1] = cut[-1][:-1]
        out.append(('末音节截断', to_ids(cut), targets))

    return out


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
    parser.add_argument('--max-context-chars', type=int, default=48,
                        help='上文最多留几个字。一句 15 字乘上文 3 句是 45，48 够。'
                             '要改上文句数得先动 ModelConfig.MAX_SENTENCES，'
                             '那个值算进模型指纹，两个模型都得重训。')
    parser.add_argument('--window-syllables', type=int, default=15,
                        help='一条样本最多预测几个音节。用户一次输入的拼音最多一句'
                             '（15 个字），窗口要能覆盖整句；改小就等于整句输入'
                             '从来没见过。')
    parser.add_argument('--dump-logits', default='',
                        help='只把固定输入的 logits 写到这里然后退出，用来和 Java 侧对平数值')
    parser.add_argument('--dump-ctx', default='今天天气')
    parser.add_argument('--dump-syllables', default='ming,tian')
    parser.add_argument('--verify-only', action='store_true',
                        help='装配完只做语料校验并退出，不训练。校验语料就用这个。')
    parser.add_argument('--max-sentence-syllables', type=int, default=15,
                        help='一句最多几个字。真实输入一句也就十几个字；超过的部分'
                             '用户是分几次打的。长句按这个长度切开当几句用。')
    parser.add_argument('--sentence-stride', type=int, default=1,
                        help='普通句每多少句抽一句（只产全拼和全简拼，保语言多样性）')
    parser.add_argument('--deep-stride', type=int, default=400,
                        help='深度句每多少句抽一句。深度句会把**每个上屏进度、'
                             '每种窗口长度、每个音节位置、每种出错形态**都展开一次，'
                             '单句两千条左右。默认 400 时全量约 2386 万条、全拼占 30%；'
                             '调小到 160 会到 4684 万条、全拼掉到 17%，装配和内存都翻倍。')
    parser.add_argument('--homophone-softmax', type=int, default=1,
                        help='1 = 只在同一音节的同音字里归一化。字频这个捷径被拿掉之后，'
                             '同一拼音下不同上文必须给出不同分布才能降低损失，'
                             '上下文才成为唯一可用的信息。0 = 退回归整张字表的交叉熵。')
    parser.add_argument('--debias', type=float, default=0.0,
                        help='先验去偏强度，0 到 1。把"这个字在这个音节下有多常见"'
                             '从打分里减掉，模型不靠上文就只能在同音字里瞎猜。'
                             '不动这个的话模型只靠字频就能把损失压得很低，实测'
                             '扣掉先验后上下文贡献只剩 5 个百分点。')
    parser.add_argument('--homophone-weight', type=float, default=0.5,
                        help='同音字内交叉熵的权重。整表那一份始终保留，用来保住'
                             '跨音节的分数校准；这一份把字频捷径拿掉。')
    parser.add_argument('--context-margin', type=float, default=1.0,
                        help='打乱上文对比的间隔。正确上文的正确字对数概率必须比'
                             '错误上文高出这么多，否则罚。0 表示关掉这一项。')
    parser.add_argument('--context-weight', type=float, default=0.5,
                        help='对比项的权重')
    parser.add_argument('--mask-letters', type=float, default=0.08,
                        help='每个音节被整段遮掉字母（换成无拼音标记）的概率。'
                             '拼音缺了只能靠上文补，逼模型把上文用起来。')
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

    # 每个读音底下的同音字。用来做"同音字内 softmax"：
    # 只在同一个音节的那几十个字里归一化，把字频这个捷径从损失里拿掉。
    # 不这么做的话，模型只靠字频就能在同音字里挑最高频的那个，损失已经很低，
    # 上文的边际收益接近零，实测交叉注意力权重一直只有百分之一二。
    reading_chars = {}
    for pinyin, word, _freq in words:
        if len(word) != 1:
            continue
        tok = ids.get(word)
        if tok is None:
            continue
        reading_chars.setdefault(pinyin, []).append(tok)
    readings = sorted(reading_chars)
    reading_id = {r: i for i, r in enumerate(readings)}
    reading_mask = np.zeros((len(readings), cfg['CHARS']), dtype=bool)
    for i, r in enumerate(readings):
        reading_mask[i, reading_chars[r]] = True
    print('  读音 %d，平均同音字 %.1f'
          % (len(readings), float(np.mean([len(v) for v in reading_chars.values()]))))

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
            # **一句最多 max_sentence 个字。** 真实输入一句也就十几个字，
            # 超过的部分用户是分几次打的。长句按这个长度切开当几句用，
            # 直接丢掉的话 40% 的语料（20 字以上）就没了。
            limit = max(2, args.max_sentence_syllables)
            for at in range(0, len(pairs), limit):
                piece = pairs[at:at + limit]
                if len(piece) < 2:
                    continue
                cur.append(piece)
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
    # 每个音节的目标读音 id，loss 里按它取同音字集合
    syl_reading = array.array('i')

    # 每条样本属于哪一类：0 = 解拼音（有拼音输入），1 = 纯上文猜下一个字。
    samp_mode = array.array('b')
    # 纯上文样本的标签单独存。**不能挤进 syl_target**：那个数组和 syl_off/syl_len
    # 是按下标并行对齐的，往里插一条就会让后面所有样本错位（试过，直接越界）。
    next_target = array.array('i')
    # 每条样本属于哪一句。**训练/验证要按句划分，不能按样本随机分**：
    # 同一句会展开上千条变体，按样本分会让同一句的变体同时出现在两边，
    # 验证损失虚低，等于自己骗自己。
    samp_group = array.array('i')
    n_sent = 0
    n_next = 0
    win = max(1, args.window_syllables)
    rng_next = np.random.default_rng(args.seed + 5)
    # 打错几个字母、错在哪，这两处按用户要求用随机。种子固定，可复现。
    shape_rng = np.random.default_rng(args.seed + 7)
    normal_stride = max(1, args.sentence_stride)
    deep_stride = max(1, args.deep_stride)
    shape_count = {}
    deep_sentences = 0
    normal_sentences = 0
    deep_samples = 0
    normal_samples = 0
    sent_no = 0
    group_no = 0

    # 覆盖校验用：每个 (上屏进度, 窗口长度) 组合出过几条，
    # 每个音节位置出过几条，以及每句被展开成几条。
    cover_progress = {}
    cover_length = {}
    cover_pos = {}
    per_sentence = []

    def add_sample(ctx, ctx_start, letters_list, targets, readings, kind):
        nonlocal n_sent
        samp_mode.append(0)
        samp_group.append(group_no)
        samp_ctx_start.append(ctx_start)
        samp_ctx_len.append(len(ctx))
        samp_syl_start.append(len(syl_target))
        samp_syl_len.append(len(letters_list))
        for letters, ch, reading in zip(letters_list, targets, readings):
            syl_off.append(len(flat_letters))
            syl_len.append(len(letters))
            flat_letters.extend(letters)
            syl_target.append(ids[ch])
            syl_reading.append(reading_id.get(reading, -1))
        n_sent += 1
        shape_count[kind] = shape_count.get(kind, 0) + 1

    for doc in docs:
        for i, pairs in enumerate(doc):
            # 上文 = 前面几篇句子的汉字 + **本句已经选过的汉字**。
            # 后者是关键：长句按窗口滑，后继窗口要把自己前半句当成已上屏的
            # 内容 —— 这正好对应"用户一路选过来"的真实状态。
            base_ctx = []
            for prev in doc[max(0, i - cfg['MAX_SENTENCES']):i]:
                for _p, c in prev:
                    base_ctx.append(ids[c])
            deep = sent_no % deep_stride == 0
            normal = (not deep) and sent_no % normal_stride == 0
            sent_no += 1
            if not (deep or normal):
                continue
            n = len(pairs)
            if deep:
                deep_sentences += 1
            else:
                normal_sentences += 1
            group_no += 1
            before = n_sent

            # 深度句每个上屏进度都做；普通句只取开头和中间两个进度。
            # 深度句的任务是把形态铺满，普通句的任务是保住语言多样性。
            starts = range(n) if deep else sorted({0, n // 2})
            for start in starts:
                ctx = list(base_ctx)
                for _p, c in pairs[:start]:
                    ctx.append(ids[c])
                if len(ctx) > args.max_context_chars:
                    ctx = ctx[-args.max_context_chars:]
                # 同一进度的所有形态共用一份上文，只写一次。
                ctx_start = len(flat_ctx)
                flat_ctx.extend(ctx)

                if deep:
                    # **窗口长度从 1 到全长都做**：用户只打了一个字、两个字、
                    # 一直到整句，每一种都要有样本。老版本固定 8 个音节一格。
                    for k in range(1, min(win, n - start) + 1):
                        cover_progress[start] = cover_progress.get(start, 0) + 1
                        cover_length[k] = cover_length.get(k, 0) + 1
                        for pos in range(k):
                            cover_pos[pos] = cover_pos.get(pos, 0) + 1
                        sub = pairs[start:start + k]
                        sub_readings = [p for p, _c in sub]
                        for kind, letters_list, targets in shapes_of(
                                sub, start, ids, shape_rng, True):
                            add_sample(ctx, ctx_start, letters_list, targets,
                                       sub_readings, kind)
                            deep_samples += 1
                else:
                    sub = pairs[start:start + win]
                    # **普通句只产全拼。** 简拼和变形全部来自深度句：普通句
                    # 基数大（上百万句），让它也产全简拼会把简拼占比推到 24%，
                    # 和全拼一样多，而真实使用里简拼远没有这么多，模型会过度
                    # 适应简拼。
                    letters_list = [[ids[x] for x in p] for p, _c in sub]
                    targets = [c for _p, c in sub]
                    add_sample(ctx, ctx_start, letters_list, targets,
                               [p for p, _c in sub], '全拼')
                    normal_samples += 1

                # 同一段上文，再产一条"没有拼音"的样本：标签就是这一窗的第一个字。
                # 它教的是"读了上文之后，下一个字是谁" —— 联想和候选排序要的正是这个。
                if ctx and rng_next.random() < args.next_char_rate:
                    samp_mode.append(1)
                    samp_group.append(group_no)
                    samp_ctx_start.append(ctx_start)
                    samp_ctx_len.append(len(ctx))
                    samp_syl_start.append(len(next_target))
                    samp_syl_len.append(0)
                    next_target.append(ids[pairs[start][1]])
                    n_next += 1
            per_sentence.append(n_sent - before)

    samp_group_arr = np.array(samp_group, dtype=np.int32)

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
    syl_reading = np.array(syl_reading, dtype=np.int32)
    flat_target = syl_target
    next_target = np.array(next_target, dtype=np.int32)
    total_samples = n_sent + n_next
    print('  样本 %d 条（解拼音 %d，纯上文 %d），上下文 token %d，拼音字母 %d'
          % (total_samples, n_sent, n_next, len(flat_ctx), len(flat_letters)))
    # 形态分布必须能看见：上一版的毛病就是"以为训了，其实一次都没抽到"。
    if shape_count:
        total_shape = sum(shape_count.values())
        print('  输入形态  ' + '  '.join(
            '%s %.1f%%' % (k, 100.0 * v / total_shape)
            for k, v in sorted(shape_count.items(), key=lambda kv: -kv[1])))
        print('  深度句 %d 条（每句 %.1f 条），普通句 %d 条（每句 %.1f 条）'
              % (deep_sentences, deep_samples / max(1, deep_sentences),
                 normal_sentences, normal_samples / max(1, normal_sentences)))

    rng = np.random.default_rng(args.seed)
    # **按句划分训练/验证。** 同一句会展开上千条变体，按样本随机分会把
    # 同一句的变体同时塞进两边，验证损失虚低，调参就是在骗自己。
    groups = np.unique(samp_group_arr)
    gperm = rng.permutation(groups)
    n_val_groups = max(1, int(len(groups) * args.val_fraction))
    val_groups = gperm[:n_val_groups]
    is_val = np.isin(samp_group_arr, val_groups)
    val_idx = np.nonzero(is_val)[0]
    train_idx = np.nonzero(~is_val)[0]
    print('  训练 %d 条（%d 句），验证 %d 条（%d 句）'
          % (len(train_idx), len(groups) - n_val_groups,
             len(val_idx), n_val_groups))
    overlap = int(np.intersect1d(samp_group_arr[train_idx],
                                 samp_group_arr[val_idx]).size)
    print('  训练与验证共用的句子：%d（必须是 0）' % overlap)
    if overlap:
        raise SystemExit('训练集与验证集共享句子，划分有问题')

    # ---- 语料校验：覆盖是不是真的铺满了 ----
    print('  ---- 语料校验 ----')
    n_all = len(samp_mode)
    empty_letters = int(np.sum(syl_len <= 0))
    print('  空音节: %d（必须是 0）' % empty_letters)
    max_ctx = int(samp_ctx_len.max()) if n_all else 0
    print('  上文最长 %d 字（上限 %d）' % (max_ctx, args.max_context_chars))
    print('  一句最长 %d 字（上限 %d）'
          % (max(len(p) for d in docs for p in d), args.max_sentence_syllables))
    if cover_progress:
        print('  上屏进度覆盖 %d 种（0 到 %d）'
              % (len(cover_progress), max(cover_progress)))
        missing = [x for x in range(0, max(cover_progress) + 1) if x not in cover_progress]
        print('    缺的上屏进度：%s' % (missing if missing else '无'))
        print('  窗口长度覆盖 %d 种（1 到 %d）'
              % (len(cover_length), max(cover_length)))
        missing = [x for x in range(1, max(cover_length) + 1) if x not in cover_length]
        print('    缺的窗口长度：%s' % (missing if missing else '无'))
        print('  音节位置覆盖 %d 种（0 到 %d）'
              % (len(cover_pos), max(cover_pos)))
        missing = [x for x in range(0, max(cover_pos) + 1) if x not in cover_pos]
        print('    缺的音节位置：%s' % (missing if missing else '无'))
    if per_sentence:
        arr = np.array(per_sentence)
        print('  每句样本 最少 %d，中位 %d，最多 %d，平均 %.1f'
              % (int(arr.min()), int(np.median(arr)), int(arr.max()), float(arr.mean())))
    # 变形和完整拼音的占比，决定模型会不会把全拼能力丢掉
    non_plain = sum(v for k, v in shape_count.items() if k not in ('全拼', '全简拼'))
    print('  完整拼音占 %.1f%%，简拼占 %.1f%%，变形占 %.1f%%'
          % (100.0 * shape_count.get('全拼', 0) / max(1, total_shape),
             100.0 * shape_count.get('全简拼', 0) / max(1, total_shape),
             100.0 * non_plain / max(1, total_shape)))
    if args.verify_only:
        print('  ---- 只校验，不训练 ----')
        return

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

        def _attend(self, x, mem, valid_mem, l, cos_q, sin_q, cos_k, sin_k):
            """
            x 的每个位置对 mem 做多头注意力。mem 就是 x 自己时是自注意力。

            只用 mem 的有效位做 key；query 侧不遮（padding 位置的输出随后丢弃），
            这样每个 query 至少有一个可看的 key，softmax 不会出 nan。
            """
            b, L, _ = x.shape
            M = mem.shape[1]
            g1 = getattr(self, 'ln1_g%d' % l)
            b1 = getattr(self, 'ln1_b%d' % l)
            zq = layernorm(x, g1, b1)
            zk = layernorm(mem, g1, b1)
            q = (zq @ getattr(self, 'Wq%d' % l).t()).view(
                b, L, heads, head_dim).transpose(1, 2)
            k = (zk @ getattr(self, 'Wk%d' % l).t()).view(
                b, M, heads, head_dim).transpose(1, 2)
            v = (zk @ getattr(self, 'Wv%d' % l).t()).view(
                b, M, heads, head_dim).transpose(1, 2)
            q = self.rope(q, cos_q, sin_q)
            k = self.rope(k, cos_k, sin_k)
            att = (q @ k.transpose(-2, -1)) / (head_dim ** 0.5)
            att = att.masked_fill(~valid_mem[:, None, None, :], float('-inf'))
            att = torch.softmax(att, dim=-1)
            a = (att @ v).transpose(1, 2).contiguous().reshape(b, L, dim)
            return a @ getattr(self, 'Wo%d' % l).t()

        def forward(self, ctx_idx, ctx_valid, pin_idx, pin_valid, sel, sel_next=None):
            """
            两路编码，拼音位置交叉读上文。

            老版本把上文汉字和拼音字母拼成一条序列过同一组自注意力，[SYL]
            位置到上文隔着几十个 token，RoPE 下注意力只剩百分之一二，实测模型
            根本不看上文（同一拼音配 20 条不同上文答案几乎不变）。这里改成：

              · 上文一路单独编码，位置从 0 起；
              · 拼音一路单独编码，位置也从 0 起；
              · 每一层让拼音每个位置对上文做一次交叉注意力，一跳就能读到。

            两路共用同一组层权重，参数量不变，所以能从旧检查点续训。
            """
            cb, C = ctx_idx.shape
            _, P = pin_idx.shape

            def rope_tables(L):
                pos = torch.arange(L, device=ctx_idx.device).float()
                cos = torch.cos(torch.outer(pos, inv_freq.to(ctx_idx.device)))[None, None]
                sin = torch.sin(torch.outer(pos, inv_freq.to(ctx_idx.device)))[None, None]
                return cos, sin

            cc, cs = rope_tables(C)
            pc, ps = rope_tables(P)
            c = self.E[ctx_idx]
            p = self.E[pin_idx]
            for l in range(layers):
                # 各自自注意力
                c = c + self._attend(c, c, ctx_valid, l, cc, cs, cc, cs)
                p = p + self._attend(p, p, pin_valid, l, pc, ps, pc, ps)
                # 交叉：拼音查上文。**每层做两次，同一组权重用两次** ——
                # 参数一个没加，但上文对结果的影响权重更高。实测只做一次时
                # 注意力只有百分之一二；第二次的 query 已经看过一遍上文，
                # 相当于再挑一次重点，不是简单地把同一件事做两遍。
                p = p + self._attend(p, c, ctx_valid, l, pc, ps, cc, cs)
                p = p + self._attend(p, c, ctx_valid, l, pc, ps, cc, cs)
                # 各自前馈
                z = layernorm(c, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
                c = c + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
                z = layernorm(p, getattr(self, 'ln2_g%d' % l), getattr(self, 'ln2_b%d' % l))
                p = p + gelu(z @ getattr(self, 'Wf1%d' % l).t()) @ getattr(self, 'Wf2%d' % l).t()
            p = layernorm(p, self.lnf_g, self.lnf_b)
            # 选中的这些位置上，属于"纯上文"的那批走 O2，其余走 O
            hs = p[sel]
            if sel_next is None:
                return hs @ self.O.t()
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

    def real_make_batch(pick, rng_, jumble=False, mask_letters=0.0):
        """
        拼一批，两类样本混在一起：

          解拼音  [上文汉字...] [SEP] [字母...] [SYL] [字母...] [SYL] ...
          纯上文  [上文汉字...] [SEP] [NOPINYIN]        ← 标签是下一个字

        每个音节的字母数在装配阶段就存下来了（syl_off / syl_len），这里直接取，
        不再反推 —— 多音字的拼写和单字表对不上，反推一定错位。

        jumble=True：**上文换成这一批里另一条样本的上文**，拼音和标签都不动。
        用来做"打乱上文"的对比损失：正确上文的正确字概率必须明显高于错误上文，
        否则就罚。这是直接对着"模型不看上文"这件事罚。

        mask_letters>0：把这么高比例的音节字母整段换成 NOPINYIN，标签保留。
        拼音缺了只能靠上文补，逼模型把上文真正用起来。
        """
        ctx_seqs, pin_seqs, label_pos, labels, read_ids = [], [], [], [], []
        total = len(pick)
        for i, si in enumerate(pick):
            cs = int(samp_ctx_start[si])
            cl = int(samp_ctx_len[si])
            if jumble:
                other = pick[(i + total // 2) % total]
                cs = int(samp_ctx_start[other])
                cl = int(samp_ctx_len[other])
            ctx = [int(x) for x in flat_ctx[cs:cs + cl]]
            # **空上文要放一个占位。** 交叉注意力没有 key 时 softmax 会出 nan。
            # 推理端同样这么处理：刚点进输入框、光标在行首时上文为空。
            if not ctx:
                ctx = [sep_id]
            ctx_seqs.append(ctx)
            ss = int(samp_syl_start[si])
            sl = int(samp_syl_len[si])
            if int(samp_mode[si]) == 1:
                pin_seqs.append([nopinyin_id])
                label_pos.append([0])
                labels.append([int(next_target[ss])])
                read_ids.append([-1])
                continue
            pin = []
            positions, targets, reads = [], [], []
            for k in range(sl):
                off = int(syl_off[ss + k])
                ln = int(syl_len[ss + k])
                # 形态已经在装配阶段穷举好写进 flat_letters 了，这里原样取出。
                # **不能再随机改**：随机改等于把已经穷举过的覆盖重新打散，
                # 又回到"样本池远比训练步数大，绝大多数形态抽不到"的老问题。
                if mask_letters > 0 and rng_.random() < mask_letters:
                    pin.append(nopinyin_id)
                else:
                    pin.extend(int(x) for x in flat_letters[off:off + ln])
                pin.append(syl_id)
                positions.append(len(pin) - 1)
                targets.append(int(syl_target[ss + k]))
                reads.append(int(syl_reading[ss + k]))
            pin_seqs.append(pin)
            label_pos.append(positions)
            labels.append(targets)
            read_ids.append(reads)

        C = max(1, max(len(x) for x in ctx_seqs))
        P = max(1, max(len(x) for x in pin_seqs))
        ctx_idx = np.zeros((len(ctx_seqs), C), dtype=np.int64)
        ctx_valid = np.zeros((len(ctx_seqs), C), dtype=bool)
        pin_idx = np.zeros((len(pin_seqs), P), dtype=np.int64)
        pin_valid = np.zeros((len(pin_seqs), P), dtype=bool)
        sel = np.zeros((len(pin_seqs), P), dtype=bool)
        tgt = np.zeros((len(pin_seqs), P), dtype=np.int64)
        wgt = np.zeros((len(pin_seqs), P), dtype=np.float32)
        is_next = np.zeros((len(pin_seqs), P), dtype=bool)
        read_at = np.full((len(pin_seqs), P), -1, dtype=np.int64)
        for i, s in enumerate(ctx_seqs):
            ctx_idx[i, :len(s)] = s
            ctx_valid[i, :len(s)] = True
        for i, s in enumerate(pin_seqs):
            pin_idx[i, :len(s)] = s
            pin_valid[i, :len(s)] = True
        for i, (positions, targets) in enumerate(zip(label_pos, labels)):
            nextChar = int(samp_mode[pick[i]]) == 1
            for p, t in zip(positions, targets):
                sel[i, p] = True
                tgt[i, p] = t
                is_next[i, p] = nextChar
                # 两个头分开之后就不再需要靠权重去抢了，纯上文一档 1.0
                wgt[i, p] = 1.0
        for i, reads in enumerate(read_ids):
            for p, r in zip(label_pos[i], reads):
                read_at[i, p] = r
        return (torch.from_numpy(ctx_idx).to(device),
                torch.from_numpy(ctx_valid).to(device),
                torch.from_numpy(pin_idx).to(device),
                torch.from_numpy(pin_valid).to(device),
                torch.from_numpy(sel).to(device),
                torch.from_numpy(tgt).to(device),
                torch.from_numpy(wgt)[sel].to(device),
                torch.from_numpy(is_next)[sel].to(device),
                torch.from_numpy(read_at)[sel].to(device))

    print('== 5/6 训练 ==')
    tr_rng = np.random.default_rng(args.seed + 1)
    va_rng = np.random.default_rng(args.seed + 2)

    reading_mask_t = torch.from_numpy(reading_mask).to(device)

    # 每个 (读音, 字) 在语料里出现的次数，用来做**先验去偏**。
    # 不去偏的话模型只要记住"这个字在这个音节下最常见"就能把损失压得很低，
    # 实测扣掉先验后上下文贡献只剩不到 5 个百分点 —— 等于拼音索引加字频表。
    # 训练时把先验从打分里减掉，模型不靠上文就只能在十几个同音字里瞎猜，
    # 损失才会逼它去找上文里的信息。
    prior_count = np.zeros((len(readings), cfg['CHARS']), dtype=np.float32)
    for i, r in enumerate(readings):
        prior_count[i, reading_chars[r]] = 1.0
    # 用全量语料统计太慢，直接用样本池里的分布（它就是语料的采样）
    for si in range(len(samp_mode)):
        if int(samp_mode[si]) != 0:
            continue
        ss = int(samp_syl_start[si])
        sl = int(samp_syl_len[si])
        for k in range(sl):
            rid = int(syl_reading[ss + k])
            tok = int(syl_target[ss + k])
            if rid >= 0:
                prior_count[rid, tok] += 1.0
    prior_count_t = torch.from_numpy(prior_count).to(device)
    if args.debias > 0:
        print('  先验去偏强度 %.2f（同音字内打分减掉先验的对数）' % args.debias)

    def target_logp(batch):
        """
        返回 (整表 log 概率, 同音字内 log 概率, 权重)。

        两个口径都要：
          · 整表交叉熵保住**跨音节的分数校准** —— 解码是逐音节累加分数的，
            只训同音字内会让不同音节的分数不可比，实测直接出「敖痧」「佃匾」
            这种荒唐组合；
          · 同音字内交叉熵把字频这个捷径拿掉 —— 同一拼音下不同上文必须给出
            不同分布才能降低损失，上下文才成为唯一可用的信息。
        """
        ctx_idx, ctx_valid, pin_idx, pin_valid, sel, tgt, wgt, sel_next, read_at = batch
        logits = model(ctx_idx, ctx_valid, pin_idx, pin_valid, sel, sel_next)
        flat_tgt = tgt[sel]
        if flat_tgt.numel() == 0:
            return None, None, None
        if args.debias > 0:
            # 先验去偏：该字在这个音节下越常见，扣得越多。扣完之后最高频的字
            # 不再自动领先，剩下的分只能来自上文。
            row_sum = prior_count_t.sum(dim=1, keepdim=True).clamp(min=1.0)
            log_prior = torch.log(prior_count_t.clamp(min=1e-9) / row_sum)
            # 不属于这个读音的字先验是 0，取对数会变 -inf，减完就是 +inf。
            # 这些位置本来就不该被调（allowed 外），直接置 0 不动。
            log_prior = torch.where(prior_count_t > 0, log_prior,
                                    torch.zeros_like(log_prior))
            adj = torch.zeros_like(logits)
            known = read_at >= 0
            if known.any():
                adj[known] = args.debias * log_prior[read_at[known]]
            logits = logits - adj
        full = torch.log_softmax(logits, dim=-1)
        p_full = full.gather(1, flat_tgt[:, None]).squeeze(1)
        if not args.homophone_softmax:
            return p_full, p_full, wgt
        allowed = torch.ones_like(logits, dtype=torch.bool)
        known = read_at >= 0
        if known.any():
            allowed[known] = reading_mask_t[read_at[known]]
        # 正确字不在同音字集合里（多音字在词里读的是另一个音）就退回整张表，
        # 否则正确字的对数概率是 -inf，loss 直接炸。
        inside = allowed.gather(1, flat_tgt[:, None]).squeeze(1)
        allowed = torch.where(inside[:, None], allowed, torch.ones_like(allowed))
        masked = logits.masked_fill(~allowed, float('-inf'))
        p_hom = torch.log_softmax(masked, dim=-1).gather(
            1, flat_tgt[:, None]).squeeze(1)
        return p_full, p_hom, wgt

    def loss_of(batch):
        """验证用：只算整表交叉熵，和之前的数字可比。"""
        p_full, _p_hom, wgt = target_logp(batch)
        if p_full is None:
            return torch.zeros((), device=device, requires_grad=True)
        return -(p_full * wgt).sum() / wgt.sum()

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

    # 数值一致性校验：把固定输入的 logits 落盘，Java 侧用同样的输入算一遍对比。
    # 两条前向任何一处不一致（权重布局、RoPE 位置、交叉注意力拿谁当 key/value），
    # 训练出来的模型在手机上就是错的。
    #
    # **必须放在加载检查点之后**：放前面的话模型还是随机初始化，导出的是一份
    # 随机权重的 logits，和 Java 读真模型算出来的自然对不上。之前几次"对平通过"
    # 是因为那几次只训练了几步、权重几乎没动，属于巧合。
    if args.dump_logits:
        ctx_text = args.dump_ctx
        ctx = [ids[c] for c in ctx_text]
        pin = []
        label_pos = []
        for s in args.dump_syllables.split(','):
            pin.extend(ids[x] for x in s)
            pin.append(syl_id)
            label_pos.append(len(pin) - 1)
        ctx_t = torch.tensor([ctx], device=device)
        ctx_v = torch.ones(1, len(ctx), dtype=torch.bool, device=device)
        pin_t = torch.tensor([pin], device=device)
        pin_v = torch.ones(1, len(pin), dtype=torch.bool, device=device)
        sel = torch.zeros(1, len(pin), dtype=torch.bool, device=device)
        for pos in label_pos:
            sel[0, pos] = True
        model.eval()
        with torch.no_grad():
            logits = model(ctx_t, ctx_v, pin_t, pin_v, sel)
        values = logits.cpu().numpy()
        np.savetxt(args.dump_logits, values, fmt='%.6f')
        print('  已写 %s，形状 %s' % (args.dump_logits, values.shape))
        return

    best_val = float('inf')
    best_state = snapshot()
    best_step = 0
    t0 = time.time()
    for step in range(start_step, args.steps):
        model.train()
        for g in opt.param_groups:
            g['lr'] = lr_at(step)
        pick = tr_rng.integers(0, len(train_idx), size=args.batch)
        rows = train_idx[pick]
        # 两次调用（正常 / 打乱上文）必须遮同样位置的音节，否则对比项比的是
        # 两种不同的输入残缺程度。用同一个种子新建 rng，调用顺序一致即可。
        batch = real_make_batch(rows, np.random.default_rng(step),
                                mask_letters=args.mask_letters)
        p_full, p_hom, wgt = target_logp(batch)
        if p_full is None:
            continue
        loss = -(p_full * wgt).sum() / wgt.sum()
        if args.homophone_softmax and args.homophone_weight > 0:
            loss = loss + args.homophone_weight * (
                -(p_hom * wgt).sum() / wgt.sum())
        if args.context_margin > 0:
            # 同一批拼音、把上文换成别的样本的上文再前向一次。
            # 正确上文的正确字概率必须高出 margin，否则罚。
            # 这一项直接对着"模型不看上文"罚，不靠它自己愿意看。
            jbatch = real_make_batch(rows, np.random.default_rng(step), jumble=True,
                                     mask_letters=args.mask_letters)
            jfull, _jhom, _jw = target_logp(jbatch)
            if jfull is not None:
                gap = p_full - jfull
                loss = loss + args.context_weight * torch.relu(
                    args.context_margin - gap).mean()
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
        f.write(struct.pack('>H', 17))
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
