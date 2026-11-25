#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
生成输入法内置词库（全部离线，不联网）。

数据来源：
  1. Unihan_Readings.txt  —— 汉字注音（kMandarin 主音）
  2. polyphones.txt       —— 人工整理的常见多音字附加读音
  3. core_words.txt       —— 人工整理的核心常用词（口语场景，词典里也偏少）
  4. data/cedict.txt.gz   —— CC-CEDICT，12.5 万条规范词条，自带拼音
  5. data/rime-essay.txt  —— rime 词频表，用来给词条排序

流程：
  注音表 → 解析词典词条与拼音 → 合并词频 → 并上核心词表 → 按档定单字分 → 写出

为什么不再用语料统计：
  早先的词库是从一份法律语料里用凝固度 + 邻接熵"筛"出来的。那套办法能发现
  语料里的新词，但词表结构完全跟着语料走 —— 法律文书里「十」出现三万八千次、
  「天气」一次都没有。词库是要给日常输入用的，词表得来自词典而不是某一份
  领域语料，所以现在直接拿 CC-CEDICT 的词条，词频用 rime 的通用词频表。
"""

import gzip
import io
import os
import re
import struct
import sys
import time
import unicodedata
from collections import defaultdict

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))          # pinyin-ime
WORKSPACE = os.path.dirname(ROOT)                      # dsh_workspace

UNIHAN = os.path.join(WORKSPACE, 'bounded-memory-lm', 'data', 'Unihan_Readings.txt')
CEDICT = os.path.join(HERE, 'data', 'cedict.txt.gz')
ESSAY = os.path.join(HERE, 'data', 'rime-essay.txt')
SYLLABLE_JAVA = os.path.join(ROOT, 'engine', 'src', 'main', 'java', 'com', 'dsh',
                             'pinyin', 'engine', 'PinyinSyllables.java')
COMMON_JAVA = os.path.join(ROOT, 'engine', 'src', 'main', 'java', 'com', 'dsh',
                           'pinyin', 'engine', 'CommonChars.java')
OUT_DIR = os.path.join(ROOT, 'app', 'src', 'main', 'assets')
OUT_DICT = os.path.join(OUT_DIR, 'pinyin.dict')

HAN = re.compile(r'[\u4e00-\u9fff]')

# 词条最长几个字。CC-CEDICT 里有长到十九个字的条目，那种当词组看没有意义；
# 保留到 6 是为了收下成语和「中华人民共和国」这类固定说法，再长的一次打不完。
MAX_WORD_LEN = 6
# 词库保留的词数上限。
#
# 这个数只决定"常规词"收多少条；网络用语不走这条线（见下面的硬保底），
# 否则怎么调档位都会被截掉 —— 候选池里词频上千的词有十几万条。
# 保持 60000 还有一个理由：上限一抬，多出来的全是「赫哲语」「趋力」这种
# 平时不会打的生僻词，它们会和常用词抢同一个拼音的候选位置。
MAX_WORDS = 60000
# 核心词表的保底词频
CORE_FLOOR = 350
# 词典里有、rime 词频表里没有的词给这个分：能查得到，但排在常用词后面
UNSEEN_FREQ = 5
# rime 词频表里有、CC-CEDICT 没收的词，词频到这个数才补进词库。
# 词典没收录的多半是口语词或新词，值得收；但门槛低了会把拼错的、专名的也拖进来，
# 而且这些词的拼音是从单字推的，收太多会放大推错的代价。
RIME_ONLY_MIN = 800
# 高频字表里第一名的基础分，往后每个字递减 HOT_STEP，最低不低于 HOT_FLOOR。
HOT_TOP = 3000
HOT_STEP = 3
HOT_FLOOR = 1500
# 口语高频字的档位（啊、哦、嗯…）：要压过普通一级字，但低于高频表靠前的那些。
SPOKEN_WEIGHT = 2200
# 词频表只用来微调同档内的顺序，所以封顶，不然「的」的百万次会压过一切
HOT_BONUS_CAP = 200
# GB2312 一级常用字的档位。整个区间要和二级字拉开，不能重叠。
PRIMARY_FLOOR = 400
PRIMARY_BONUS_CAP = 900
# GB2312 二级字（次常用）的档位，排在一级字后面。
SECONDARY_FLOOR = 10
SECONDARY_BONUS_CAP = 300
# 一个词最多允许几种拼音（多音字组合）
MAX_READINGS_PER_WORD = 4
# 每个字最多保留几个读音（主音 + 附加音）
MAX_READINGS_PER_CHAR = 3
# 读音在 kHanyuPinlu 里查不到时，给它主音词频的百分之几。
# 不删它（生僻读音也得打得出来），但也不让它挤到常用读音前面 ——
# 「乙」的 zhe2（笔画名读法）就是这么处理的。
UNLISTED_READING_SHARE = 0.01


# --------------------------------------------------------------- 音节表 ----
def load_syllables():
    """从 Java 源里读音节表，保证 Python 与 Java 用的是同一份数据。"""
    with io.open(SYLLABLE_JAVA, encoding='utf-8') as f:
        src = f.read()
    m = re.search(r'private static final String RAW\s*=\s*(.*?);', src, re.S)
    if not m:
        raise SystemExit('没能从 PinyinSyllables.java 里解析出音节表')
    text = ' '.join(re.findall(r'"([^"]*)"', m.group(1)))
    syllables = set(text.split())
    syllables |= {'lv', 'nv', 'lve', 'nve'}
    syllables.discard('')
    return syllables


SYLLABLES = load_syllables()


# --------------------------------------------------------------- 注音 ----
TONE_MARKS = {'\u0304', '\u0301', '\u030c', '\u0300'}  # 一声二声三声四声


def strip_tone(raw):
    """把带声调的拼音转成无声调写法；ü 统一写成 v。"""
    s = raw.strip().lower().replace('u:', 'v').replace('ü', 'v')
    decomposed = unicodedata.normalize('NFD', s)
    out = []
    for ch in decomposed:
        if ch == '\u0308':            # ü 的两点
            if out and out[-1] == 'u':
                out[-1] = 'v'
            else:
                out.append('v')
        elif ch in TONE_MARKS:
            continue
        else:
            out.append(ch)
    return unicodedata.normalize('NFC', ''.join(out))


def load_readings():
    """
    返回 ({汉字: [读音, ...]}, {汉字: {读音: 频次}})。

    读音的来源有三层，按可信度从高到低：

      1. **kHanyuPinlu**（现代汉语频率词典）—— 它直接给出"这个字每个读音被用过
         多少次"（如「呵」的 ā(392) hē(64)），是判断"这个读音算不算数"最硬的证据；
      2. **kMandarin**（Unihan 主音）—— 只有一个音，用作没有频次数据时的兜底；
      3. **polyphones.txt** —— 人工整理的主音之外的常用读音。

    为什么不能只用 CEDICT 的读音：它会把冷门读法也写进来。「乙」在 CEDICT 里有
    zhe2（它当"笔画名"时的读法），而词频表记的是"整个字"的总频次、不分读音，
    照搬的话这个几乎没人用的音会拿到和常用音一样高的分，打 zhe 时排到第 5。
    按 kHanyuPinlu 判，「乙」只有 yǐ(45)，zhe 直接出局；而「泊」的 pō(26) bó(11)
    两个都有证据，照留不误。
    """
    primary = {}
    pinlu = {}
    with io.open(UNIHAN, encoding='utf-8') as f:
        for line in f:
            if not line.startswith('U+'):
                continue
            parts = line.rstrip('\n').split('\t')
            if len(parts) < 3:
                continue
            try:
                ch = chr(int(parts[0][2:], 16))
            except ValueError:
                continue
            if parts[1] == 'kMandarin':
                pinyin = strip_tone(parts[2].split(' ')[0])
                if pinyin in SYLLABLES:
                    primary[ch] = pinyin
            elif parts[1] == 'kHanyuPinlu':
                counts = {}
                for item in parts[2].split():
                    # 形如 yǐ(45)
                    idx = item.find('(')
                    if idx <= 0 or not item.endswith(')'):
                        continue
                    pinyin = strip_tone(item[:idx])
                    try:
                        counts[pinyin] = int(item[idx + 1:-1])
                    except ValueError:
                        continue
                if counts:
                    pinlu[ch] = counts

    extra = defaultdict(list)
    poly_path = os.path.join(HERE, 'polyphones.txt')
    if os.path.exists(poly_path):
        with io.open(poly_path, encoding='utf-8') as f:
            for line in f:
                line = line.split('#')[0].strip()
                if not line:
                    continue
                parts = line.split()
                if len(parts) < 2 or len(parts[0]) != 1:
                    continue
                ch = parts[0]
                for pinyin in parts[1:]:
                    pinyin = pinyin.strip().lower()
                    if pinyin in SYLLABLES and pinyin not in extra[ch]:
                        extra[ch].append(pinyin)

    readings = {}
    for ch, main in primary.items():
        seq = [main]
        for pinyin in extra.get(ch, []):
            if pinyin != main and len(seq) < MAX_READINGS_PER_CHAR:
                seq.append(pinyin)
        readings[ch] = seq
    # 主干表里没有、但手工表里提到的字，也收进来
    for ch, extra_list in extra.items():
        if ch not in readings and extra_list:
            readings[ch] = extra_list[:MAX_READINGS_PER_CHAR]
    return readings, pinlu


# --------------------------------------------------------------- 词典 ----
# 繁體 简体 [pin1 yin1] /英文释义/
CEDICT_LINE = re.compile(r'^(\S+)\s+(\S+)\s+\[([^\]]*)\]\s+/.*/$')


def cedict_pinyin(raw):
    """
    把 CC-CEDICT 的 `tian1 qi4` 转成词库用的 `tian'qi`。

    要注意三种写法：数字声调、`u:` 形式的 ü、以及专有名词的大写首字母。
    儿化音在词典里写作独立的 `r5` 音节，这里并回 `er` —— 用户打 huaer 能出
    「花儿」，打成 huar 是另一回事，词库这一层不支持。
    解析不出来的音节直接放弃整个词条：拼音错一个音，输入的整串就对不上了。
    """
    out = []
    for syl in raw.split():
        s = syl.strip().lower().replace('u:', 'v').replace('ü', 'v')
        s = re.sub(r'[0-9]', '', s)
        s = re.sub(r'[^a-z]', '', s)
        if s == 'r':                  # 儿化音
            s = 'er'
        if s not in SYLLABLES:
            return None
        out.append(s)
    return "'".join(out) if out else None


def load_cedict():
    """
    返回 ({简体词: [拼音], ...}, {繁体字: 简体字})。

    拼音无声调、音节用撇号分隔。繁简映射由"繁体词条和简体词条都是单个字"的那些
    行得到 —— rime 词频表里写的是繁体（「一上臺」「一並」），要靠它转成简体才
    对得上。
    """
    if not os.path.exists(CEDICT):
        raise SystemExit('缺少 CC-CEDICT：%s\n见 tools/dict/data/README.txt' % CEDICT)

    words = {}
    trad2simp = {}
    lines = bad = short = 0
    with gzip.open(CEDICT, 'rt', encoding='utf-8', errors='replace') as f:
        for line in f:
            if not line or line.startswith('#'):
                continue
            line = line.rstrip('\n')
            if not line:
                continue
            lines += 1
            m = CEDICT_LINE.match(line)
            if not m:
                bad += 1
                continue
            trad, simp, raw = m.groups()
            # 逐字对齐地抽繁简映射：`什麼 什么` 这种多字词条照样能给出「麼→么」。
            # 只认"两个字条都是单个字"的那些行会漏掉一大批 —— rime 词频表里的
            # 「什麽」「那麽」就转不过来，会以繁体形式混进候选。
            if trad != simp and len(trad) == len(simp):
                for a, b in zip(trad, simp):
                    if a != b:
                        trad2simp.setdefault(a, b)
            if not (1 <= len(simp) <= MAX_WORD_LEN):
                short += 1
                continue
            if not all(HAN.match(c) for c in simp):
                continue
            pinyin = cedict_pinyin(raw)
            if pinyin is None:
                bad += 1
                continue
            found = words.setdefault(simp, [])
            if pinyin not in found:
                found.append(pinyin)
    return words, trad2simp, lines, bad, short


def to_simplified(word, trad2simp):
    """按字把繁体词转成简体；没有对应关系的字原样保留。"""
    return ''.join(trad2simp.get(ch, ch) for ch in word)


def load_essay_freq():
    """rime-essay：每行 `词<TAB>频次`，返回 {词: 频次}。"""
    freq = {}
    if not os.path.exists(ESSAY):
        raise SystemExit('缺少 rime 词频表：%s\n见 tools/dict/data/README.txt' % ESSAY)
    with io.open(ESSAY, encoding='utf-8', errors='replace') as f:
        for line in f:
            parts = line.rstrip('\n').split('\t')
            if len(parts) < 2:
                continue
            word = parts[0].strip()
            if not word:
                continue
            try:
                value = int(parts[1])
            except ValueError:
                continue
            if value > freq.get(word, -1):
                freq[word] = value
    return freq


# --------------------------------------------------------------- 单字表 ----
def gb2312_levels():
    """
    GB2312 里的全部汉字，分成常用（一级）和次常用（二级）两组。

    一级 3755 个在 0xB0A1–0xD7F9，二级 3008 个在 0xD8A1–0xF7FE。
    直接按编码区间穷举就能拿到，不需要额外的字表文件，也不依赖网络。

    为什么需要它：输入法必须能打出常用字，而"常用"这件事不能交给一份
    领域语料去决定 —— 法律文书里没有"啊"和"哦"，但它们显然得能打出来。
    """
    primary = []
    secondary = []
    for high in range(0xB0, 0xF8):
        for low in range(0xA1, 0xFF):
            try:
                ch = bytes([high, low]).decode('gb2312')
            except UnicodeDecodeError:
                continue
            if not ('\u4e00' <= ch <= '\u9fff'):
                continue
            if high <= 0xD7:
                primary.append(ch)
            else:
                secondary.append(ch)
    return primary, secondary


def java_string_constant(path, name):
    """
    从一份 Java 源码里读常量字符串（`NAME = "a" + "b";`），拼回一整串。

    音节表、常用字表都这么取：运行时要用它，构建期也要用它，两边各存一份迟早会漂。
    """
    with io.open(path, encoding='utf-8') as f:
        src = f.read()
    m = re.search(r'\b' + name + r'\b\s*=\s*(.*?);', src, re.S)
    if not m:
        raise SystemExit('没能从 %s 里解析出 %s' % (path, name))
    return ''.join(re.findall(r'"([^"]*)"', m.group(1)))


def load_hot_chars():
    """
    读常用字表，返回 ({字: 权重}, {口语字: 权重})。

    表在 engine 的 `CommonChars.java` 里（见那份源码的说明）：引擎运行时拿它给单字
    加档位分，构建期拿它定单字的档位。表内按书写顺序给递减权重 —— 越靠前越常用；
    口语字单独一个档位，因为它们在高频表里排不上（书面语统计看不到），但日常输入里
    天天要用。
    """
    hot_text = java_string_constant(COMMON_JAVA, 'HOT')
    spoken_text = java_string_constant(COMMON_JAVA, 'SPOKEN')

    hot = {}
    order = 0
    for ch in hot_text:
        if not HAN.match(ch):
            continue
        if ch not in hot:
            hot[ch] = max(HOT_TOP - HOT_STEP * order, HOT_FLOOR)
            order += 1

    spoken = {}
    for ch in spoken_text:
        if not HAN.match(ch):
            continue
        spoken.setdefault(ch, SPOKEN_WEIGHT)
    return hot, spoken


def load_core_words():
    core = []
    path = os.path.join(HERE, 'core_words.txt')
    if not os.path.exists(path):
        return core
    with io.open(path, encoding='utf-8') as f:
        for line in f:
            line = line.split('#')[0].strip()
            if line and not line.startswith('#'):
                for word in line.split():
                    if 1 <= len(word) <= 8 and all(HAN.match(c) for c in word):
                        core.append(word)
    return core


def load_slang_words():
    """
    读网络用语词表，返回 [(词, 词频), ...]。

    格式 `词<TAB>词频`，`#` 开头是注释。词频已经按档给好（见
    build_slang_asset.py）：高频档 900、其余 300，都在两字词词频中位数
    （一千出头）以下 —— 同音时排得上第一屏，但压不过日常词。
    """
    path = os.path.join(HERE, 'slang_words.txt')
    out = []
    if not os.path.exists(path):
        return out
    with io.open(path, encoding='utf-8') as f:
        for line in f:
            line = line.split('#')[0].strip()
            if not line:
                continue
            parts = line.split('\t')
            word = parts[0].strip()
            if not (2 <= len(word) <= 4) or not all(HAN.match(c) for c in word):
                continue
            try:
                freq = int(parts[1]) if len(parts) > 1 else 300
            except ValueError:
                freq = 300
            out.append((word, max(1, freq)))
    return out


# --------------------------------------------------------- 拼音生成 ----
def readings_of(word, char_readings):
    """给出一个词的所有可能拼音组合（多音字笛卡尔积，做了数量上限）。"""
    options = []
    for ch in word:
        rs = char_readings.get(ch)
        if not rs:
            return []
        options.append(rs)
    combos = [[]]
    for rs in options:
        nxt = []
        for prefix in combos:
            for r in rs:
                nxt.append(prefix + [r])
                if len(nxt) > MAX_READINGS_PER_WORD * 4:
                    break
            if len(nxt) > MAX_READINGS_PER_WORD * 4:
                break
        combos = nxt
        if not combos:
            return []
    combos.sort(key=lambda c: sum(1 for i, r in enumerate(c)
                                  if char_readings[word[i]][0] != r))
    # 音节之间必须用撇号分隔：查询键、简拼提取都依赖这个分隔符
    return ["'".join(c) for c in combos[:MAX_READINGS_PER_WORD]]


# --------------------------------------------------------------- 输出 ----
def write_dict(words, path):
    """
    二进制格式（小端）：
      magic  "PYD1"
      u16    version
      u32    wordCount
      wordCount 条： u16 pinyinLen + ASCII 拼音（音节用 ' 连接）
                    u8  hanziLen + UTF-8
                    u32 freq

    单字（长度 1 的词）和词共用这张表 —— 它们本来就是同一种东西，
    这样查词路径只有一条，不用为单字单独开一套索引。
    """
    os.makedirs(os.path.dirname(path), exist_ok=True)
    buf = io.BytesIO()
    buf.write(b'PYD1')
    buf.write(struct.pack('<H', 1))

    buf.write(struct.pack('<I', len(words)))
    for pinyin, hanzi, freq in words:
        py = pinyin.encode('ascii')
        hz = hanzi.encode('utf-8')
        buf.write(struct.pack('<H', len(py)))
        buf.write(py)
        buf.write(struct.pack('<B', len(hz)))
        buf.write(hz)
        buf.write(struct.pack('<I', min(freq, 0xFFFFFFFF)))

    data = buf.getvalue()
    with open(path, 'wb') as f:
        f.write(data)
    return len(data)


def main():
    started = time.time()
    print('== 1/5 载入注音表 ==')
    readings, pinlu = load_readings()
    print('  有注音的汉字：%d，有读音频次数据的：%d' % (len(readings), len(pinlu)))

    def reading_score(ch, pinyin, freq):
        """
        单字的一个读音该给多少分。

        主音拿**全部**，其余读音按它在现代汉语频率词典里的相对频次折算。这样：
          · 「呵」在 ā(392) 拿全分、在 hē(64) 拿 64/392 —— 打 a 时「呵」很靠前，
            打 he 时也不会消失；
          · 「乙」的 zhe2 在 kHanyuPinlu 里根本没有，只拿到 1%。
        两个结果都对。

        为什么主音必须拿全分：模型的 token 顺序是按单字词频排的
        （Vocabulary.build 取每个字的**最高**频次），主音占着那个最高值，
        词库的 vocabHash 才不会因为这次调整而变、模型才不会被判成"格式不符"。
        """
        if full_reading.get(ch) == pinyin:
            return freq
        counts = pinlu.get(ch)
        if counts:
            top = max(counts.values())
            share = counts.get(pinyin)
            if share:
                return max(1, int(freq * share / top))
        return max(1, int(freq * UNLISTED_READING_SHARE))

    print('== 2/5 解析 CC-CEDICT ==')
    cedict, trad2simp, lines, bad, short = load_cedict()
    print('  词条行：%d，解析失败：%d，超长跳过：%d' % (lines, bad, short))
    print('  不同简体词：%d，繁简字对：%d' % (len(cedict), len(trad2simp)))

    print('== 3/5 载入 rime 词频 ==')
    essay_raw = load_essay_freq()
    # rime 词频表写的是繁体，先按字转成简体，同一个简体词取最大的那个频次
    essay = {}
    for word, value in essay_raw.items():
        simp = to_simplified(word, trad2simp)
        if value > essay.get(simp, -1):
            essay[simp] = value
    print('  词频表条目：%d，转简体去重后：%d' % (len(essay_raw), len(essay)))

    print('== 4/5 合并词表 ==')
    # 词频：优先用 rime 的通用词频；词典里有、词频表里没有的给一个低保底
    word_freq = {}
    word_pinyin = {}
    for word, pinyins in cedict.items():
        word_freq[word] = essay.get(word, UNSEEN_FREQ)
        word_pinyin[word] = list(pinyins)
    matched = sum(1 for w in cedict if w in essay)
    print('  词典词条命中词频表：%d / %d' % (matched, len(cedict)))

    # 词频表里有、词典没收的高频词也补进来。它们多半是口语词或新词，词典偏书面，
    # 恰恰容易漏掉这一批；拼音只能从单字推，所以门槛卡得比词典词高。
    rime_only = 0
    rime_only_words = []
    for word, value in essay.items():
        if word in word_freq or value < RIME_ONLY_MIN:
            continue
        if not (2 <= len(word) <= MAX_WORD_LEN):
            continue
        if not all(HAN.match(c) for c in word):
            continue
        pinyins = readings_of(word, readings)
        if not pinyins:
            continue
        word_freq[word] = value
        word_pinyin[word] = pinyins
        rime_only_words.append((value, word))
        rime_only += 1
    print('  补进词典之外的常用词：%d 个' % rime_only)
    rime_only_words.sort(reverse=True)
    print('    词频最高的几个：%s' % ' '.join(w for _, w in rime_only_words[:40]))

    # 核心词直接保留，频次取词频表里的实际值；表里没有的给保底值，
    # 保证它不会因为"没在通用词频表里出现过"而被压到候选末尾。
    core_words = load_core_words()
    added = 0
    for word in core_words:
        if word in word_freq:
            word_freq[word] = max(word_freq[word], CORE_FLOOR)
            continue
        pinyins = readings_of(word, readings)
        if not pinyins:
            continue
        word_freq[word] = CORE_FLOOR
        word_pinyin[word] = pinyins
        added += 1
    print('  核心词表：%d 个（补进词典里没有的 %d 个）' % (len(core_words), added))

    # 网络用语：词典和通用词频表都偏书面，破防、绝绝子、显眼包这类基本收不到
    # （实测抽样 46 个常见网络用语，词库里缺 14 个）。词表见 build_slang_asset.py。
    #
    # **不并进 word_freq**，单独放一张表，等截断之后再按字表过滤着补进去。
    # 并进去的话它们会参与排序，把截断线附近的正词挤掉 —— 实测挤掉了带「淂」的
    # 那条词，字表就少一个字，模型当场对不上。词典里已有的词条一律不覆盖。
    slang = load_slang_words()
    print('  网络用语词表：%d 条' % len(slang))

    # 按词频排序后截断。词频相同按词条本身排，保证每次构建结果一致。
    ranked = sorted(word_freq.items(), key=lambda kv: (-kv[1], kv[0]))
    if len(ranked) > MAX_WORDS:
        print('  超过上限，按词频截断：%d → %d' % (len(ranked), MAX_WORDS))
        ranked = ranked[:MAX_WORDS]

    # 网络用语是**特意要的词**，不受词数上限管（理由见 slang 的合并处）。
    # 但补回来的时候必须**按字过滤**，见下面 char_freq 之后那段。

    entries = []
    seen = set()
    # 单字：CEDICT 里同一个字可能带着冷门读法（「乙」有 zhe2，那是它当"笔画名"
    # 时的读法），而词频表记的是"整个字"的总频次、并不分读音 —— 照搬的话这个
    # 几乎没人用的音会拿到和常用音一样高的分，打 zhe 时排到第 5。
    # 所以单字的每个读音按它自己的使用频次分别给分（见 reading_score）。
    #
    # 先定下"每个字哪个读音拿全分"。不光是排序问题：模型的 token 顺序按单字词频
    # 排，每个字的最高频次必须和以前一模一样，否则 vocabHash 变了、模型会拒绝加载。
    # 所以哪怕 kHanyuPinlu 里一个都没对上（生僻字、或者 CEDICT 只收了次读音），
    # 也要从 CEDICT 给的读音里挑一个给全分。
    full_reading = {}
    for word in word_freq:
        if len(word) != 1:
            continue
        pinyins = word_pinyin.get(word, [])
        if not pinyins:
            continue
        main = None
        counts = pinlu.get(word)
        if counts:
            for pinyin, _count in sorted(counts.items(), key=lambda kv: -kv[1]):
                if pinyin in pinyins:
                    main = pinyin
                    break
        if main is None:
            for pinyin in readings.get(word, []):
                if pinyin in pinyins:
                    main = pinyin
                    break
        full_reading[word] = main if main is not None else pinyins[0]

    discounted = 0
    for word, freq in ranked:
        for pinyin in word_pinyin.get(word, []):
            score = freq
            if len(word) == 1:
                score = reading_score(word, pinyin, freq)
                if score < freq:
                    discounted += 1
            key = (pinyin, word)
            if key in seen:
                continue
            seen.add(key)
            entries.append((pinyin, word, score))
    if discounted:
        print('  单字的非主音按使用频次折算：%d 条（如「乙」的 zhe2 只拿到 1%%）' % discounted)
    print('  词条：%d（含多音组合）' % len(entries))

    # 单字表，按"这个字有多常用"分档定分。
    #
    # 分数不能直接用语料/词频表的统计值：那里「的」出现上百万次、「啊」排得很后，
    # 照搬的话打 de 会先出一堆同音字，打 a 根本见不到「啊」。所以定档靠人工的
    # 高频字表和 GB2312 的两级常用字，词频只用来微调同一档内的先后。
    #
    #   高频字表       1500 ~ 3000+      （按表内顺序递减）
    #   口语高频字     2200+             （啊、哦、嗯…）
    #   GB2312 一级字   400 ~ 1300
    #   GB2312 二级字    10 ~ 310
    char_freq = {}

    def bump(ch, floor):
        if ch not in readings:
            return
        char_freq[ch] = max(char_freq.get(ch, 0), floor)

    def essay_bonus(ch, cap):
        return min(essay.get(ch, 0), cap)

    hot, spoken = load_hot_chars()
    for ch, weight in hot.items():
        bump(ch, weight + essay_bonus(ch, HOT_BONUS_CAP))
    for ch, weight in spoken.items():
        bump(ch, weight + essay_bonus(ch, HOT_BONUS_CAP))

    primary, secondary = gb2312_levels()
    for ch in primary:
        bump(ch, PRIMARY_FLOOR + essay_bonus(ch, PRIMARY_BONUS_CAP))
    for ch in secondary:
        bump(ch, SECONDARY_FLOOR + essay_bonus(ch, SECONDARY_BONUS_CAP))
    # 词里的字也要能单打，但只从核心词表扩 —— 从整个词表扩的话，八万词条里
    # 地名、人名用的生僻字会一股脑挤进单字表（试过，单字表涨到一万多个），
    # 打拼音时会冒出一堆谁也不认识的字。
    for word in core_words:
        for ch in word:
            bump(ch, CORE_FLOOR)

    char_count = 0

    # 网络用语补回（截断之后，见上面 ranked 那一段）。**只补字表里已有的字**。
    #
    # 为什么卡这一条：模型的 token 表是拿词库里的字排出来的（Vocabulary.build），
    # 往词库里塞一个从来没出现过的字（「又双叒叕」的叒、叕，「侘」这类），
    # 字表就整体错位 —— 模型文件是按旧字表训练的，加载时 vocabHash 一对不上就直接
    # 报错「改过词库但没重训模型」（实测加完网络用语，跑测试当场红在这里）。
    # 重训代价太大，而这些生僻字对输入法本来就没什么用，所以带生字的词条直接不收。
    slang_universe = set(char_freq)
    for word, _ in ranked:
        slang_universe.update(word)
    # 已经在词库里的（词频表里排得上号的）不动；被截断线卡在外面的才补。
    # 注意判据是"**写进去了**没有"，不是"词频表里有没有" —— CC-CEDICT 收了
    # 「不明觉厉」「尬聊」这类词，但词频是 UNSEEN_FREQ（5），排在六万名以外，
    # 早就被截掉了。按"词频表里有就跳过"来写的话，最该补的那批正好一条都补不上
    # （实测就是这么漏的）。
    rescued = skipped = 0
    kept_words = set(word for word, _ in ranked)
    for word, value in slang:
        if word in kept_words:
            continue
        pinyins = word_pinyin.get(word) or readings_of(word, readings)
        if not pinyins:
            continue
        if any(ch not in slang_universe for ch in word):
            skipped += 1
            continue
        for pinyin in pinyins:
            key = (pinyin, word)
            if key in seen:
                continue
            seen.add(key)
            entries.append((pinyin, word, value))
            rescued += 1
    if slang:
        print('  网络用语补回：%d 条（含生僻字跳过 %d 条）' % (rescued, skipped))

    for ch, freq in sorted(char_freq.items(), key=lambda item: -item[1]):
        for pinyin in readings[ch]:
            key = (pinyin, ch)
            if key in seen:
                continue
            seen.add(key)
            entries.append((pinyin, ch, freq))
            char_count += 1

    size = write_dict(entries, OUT_DICT)
    print('== 5/5 写出 ==')
    print('  %s  (%.1f KB)' % (OUT_DICT, size / 1024.0))
    print('  用时 %.1f 秒' % (time.time() - started))

    if '--stats' in sys.argv:
        print('\n高频词抽样（按词频）：')
        print('  ' + ' '.join(w for w, _ in ranked[:80]))
        print('\n低频词抽样（截断线附近）：')
        print('  ' + ' '.join(w for w, _ in ranked[-80:]))
        print('\n核心词里没进榜的：')
        missing = [w for w in core_words if w not in word_freq]
        print('  ' + ('（无）' if not missing else ' '.join(missing[:80])))


if __name__ == '__main__':
    main()
