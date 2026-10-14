#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
合成中英混合预训练语料，产出 tools/dict/data/corpus-mixed.txt。

这一步为什么存在
----------------
这一版的模型是**字级语言模型**：给定前面几个字，预测这个位置最可能是哪个字。
有拼音输入时，解码器先把"这个位置可能是哪些字"约束成候选集合（打 `zhong` 就只
考虑 zhong 的音节下的字），模型只在这个集合里挑最合上文的那一个，逐位连成句。

所以模型必须真的读过成句的文本。上一版没有句子语料，只能从词典词条里学
"哪些字凑起来像词"，README 的「模型的边界」里如实写着"它学不到词序、
「天气」和「气天」拿到同样的分数"。那一版的长句会立刻散架，这一版补的就是它。

三份原料
--------
  zhwiki-*.parquet   中文维基条目正文：书面的长句
  tatoeba-cmn.tsv    中文日常短句：口语的短句
  english-10000.txt  英文高频词：按比例插进中文句子，造出中英混排样本

中英混排是**故意造出来的**，不是碰巧：真实中文语料里中英夹杂的比例很低，
模型自己撞不到几个；而"打长句时形成中英混合的句子"是这一版明确的要求。
造样本时英文词不是随便撒的 —— 按词频的平方根加权采样，让 python、code 这类
真正会出现在中文技术文本里的词反复出现，而不是均摊到 the/of 上。

输出
----
  data/corpus-mixed.txt   每行一句，已繁转简、已清洗，供 pretrain.py 逐行读
  data/english-words.txt  英文候选词表：词<TAB>频率（排名越高频率越大）

语料的行格式
------------
    文档标识 <TAB> 句序号 <TAB> 句子正文

为什么不是"一行一句"就完了：模型是**按句滑动**的注意力模型，训练时的上文
必须是同一篇文档里真正连续的句子。只把句子平铺进文件，文档边界就丢了，
训练端只能把不相干的句子拼成一条样本，模型学到的句间关联全是假的 —— 而
推理时喂进去的是真实连续的前文，两边对不上。

  · 文档标识：维基条目是 `w<条目序号>`，Tatoeba 是 `t<行号>`。同一个标识
    的连续若干行就是这篇文档里依次相邻的句子；标识一变就是换了一篇文档，
    两句之间**没有任何上下文关系**。
  · 句序号：这句话在**切句结果**里的下标（在 good_sentence 过滤之前编号）。
    所以过滤掉的句子会在序号上留下缺口，训练端据此能分辨"两句真的挨着"和
    "中间那句被丢掉了"。
  · 句子正文里不会出现 TAB：scrub() 把任何空白都折成空格。

用法
----
  python tools/dict/build_corpus.py                 # 默认规模
  python tools/dict/build_corpus.py --limit 2000    # 先小规模试
  python tools/dict/build_corpus.py --chars 50000000
"""
import argparse
import bz2
import gzip
import io
import os
import re
import struct
import sys
import time
from collections import Counter

import pyarrow.parquet as pq

HERE = os.path.dirname(os.path.abspath(__file__))
DATA = os.path.join(HERE, 'data')
ROOT = os.path.dirname(os.path.dirname(HERE))

CEDICT = os.path.join(DATA, 'cedict.txt.gz')
WIKI = os.path.join(DATA, 'zhwiki-20231101-sample.parquet')
TATOEBA = os.path.join(DATA, 'tatoeba-cmn.tsv.bz2')
ENGLISH = os.path.join(DATA, 'english-10000.txt')
# 词库现在就在 assets 里（build_assets.py 的产物）。这里借它来分词 ——
# 见 word_boundaries 的说明。
DICT_BIN = os.path.join(ROOT, 'app', 'src', 'main', 'assets', 'pinyin.dict')

OUT_CORPUS = os.path.join(DATA, 'corpus-mixed.txt')
OUT_ENGLISH = os.path.join(DATA, 'english-words.txt')


# --------------------------------------------------------------- 字符集 ----

# 语料里保留的标点。中英两套都要：中文句子里夹着英文词是常态，
# 英文词后面跟一个半角逗号也很常见。
KEEP_PUNCT = set('，。！？；：、（）《》“”‘’—…·【】,.!?;:()"\'`-')

# 分句规则（边界标点、句长上下界）**只在 Java 侧写一份**，这里从
# engine/src/main/java/com/dsh/pinyin/engine/SentenceRules.java 里解析出来。
#
# 为什么：推理侧用的是同一个 Java 类，训练和推理必须是同一条规则。两个语言各写
# 一份常量、靠人去同步，迟早会出现"改了 Java 忘了改 Python"，而那种错误的症状
# 是"模型好像变笨了"，不是报错 —— 是最难查的一类。这与 pretrain.py 从
# ModelConfig.java 读模型形状是同一个做法，那里的注释也是这么写的。
SENTENCE_RULES_JAVA = os.path.join(ROOT, 'engine', 'src', 'main', 'java', 'com', 'dsh',
                                   'pinyin', 'engine', 'SentenceRules.java')


def java_int(src, name):
    m = re.search(r'\b' + name + r'\s*=\s*(\d+)\s*;', src)
    if not m:
        raise SystemExit('没能从 SentenceRules.java 里解析出 ' + name)
    return int(m.group(1))


def java_string(src, name):
    m = re.search(r'\b' + name + r'\s*=\s*"((?:[^"\\]|\\.)*)"\s*;', src)
    if not m:
        raise SystemExit('没能从 SentenceRules.java 里解析出 ' + name)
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


def read_sentence_rules():
    """
    读 Java 侧那份唯一定义。解析失败当场炸掉 —— 静默回落到默认值等于把漂移藏起来。
    """
    try:
        with io.open(SENTENCE_RULES_JAVA, encoding='utf-8') as f:
            src = f.read()
    except IOError as error:
        raise SystemExit('读不到 %s：%s' % (SENTENCE_RULES_JAVA, error))
    return {
        'BOUNDARY': set(java_string(src, 'BOUNDARY')),
        'MIN_LEN': java_int(src, 'MIN_LEN'),
        'MAX_LEN': java_int(src, 'MAX_LEN'),
    }


_RULES = read_sentence_rules()

# 边界标点：停顿/转折的地方。**是否算边界的唯一出处是 SentenceRules.BOUNDARY**；
# 任何空白也算边界（见 SentenceRules.isBoundary）。
#
# 括号、书名号、引号、破折号、间隔号**不算**边界：它们夹在一个整体里面
# （书名、引语、参数表），在那里断句会把一个整体切成两半。
BOUNDARY = _RULES['BOUNDARY']

# 语料里每句的字数窗口，同样来自 Java 侧。下界：小于这个字数的**不作为一句**；
# 上界：训练窗口的硬上限。
MIN_LEN = _RULES['MIN_LEN']
MAX_LEN = _RULES['MAX_LEN']

# 边界标点 → 空格，一次 translate 换完
BOUNDARY_SPACE = {ord(ch): ' ' for ch in BOUNDARY}


def is_han(ch):
    return '\u4e00' <= ch <= '\u9fff'


def keep(ch):
    """这个字符要不要留下。"""
    if is_han(ch):
        return True
    if ch in BOUNDARY:
        return True          # 先收下，scrub 末尾统一换成空格
    if ch.isascii():
        return ch.isalnum() or ch in KEEP_PUNCT
    # 全角字母数字（ＡＢＣ１２３）折成半角，不然同一件事会有两个 token
    return False


def fold_fullwidth(text):
    """全角 ASCII 折成半角。中文语料里全角数字和全角字母不算少见。"""
    out = []
    for ch in text:
        code = ord(ch)
        if 0xFF01 <= code <= 0xFF5E:
            out.append(chr(code - 0xFEE0))
        elif code == 0x3000:
            out.append(' ')
        else:
            out.append(ch)
    return ''.join(out)


# ----------------------------------------------------------- 繁转简 ----

CEDICT_LINE = re.compile(r'^(\S+)\s+(\S+)\s+\[([^\]]*)\]\s+/.*/$')


def load_trad2simp():
    """
    从 CC-CEDICT 抽繁简映射。

    为什么非要转：维基和 Tatoeba 都是繁简混排的 —— 同一篇文章里「曼聯」和
    「曼联」并存。不归一的话，「联」和「聯」会拿到两个字表下标，模型要分别
    学两遍同样的上下文，字表还被撑大一倍，纯属浪费。

    逐字对齐地抽（`什麼 什么` 这种多字词条照样能给出「麼→么」），不能只认
    "两边都是单个字"的行 —— 那样会漏掉一大批常用字。
    """
    mapping = {}
    with gzip.open(CEDICT, 'rt', encoding='utf-8', errors='replace') as f:
        for line in f:
            if not line or line.startswith('#'):
                continue
            m = CEDICT_LINE.match(line.rstrip('\n'))
            if not m:
                continue
            trad, simp = m.group(1), m.group(2)
            if trad != simp and len(trad) == len(simp):
                for a, b in zip(trad, simp):
                    if a != b:
                        mapping.setdefault(a, b)
    return mapping


def to_simplified(text, trad2simp):
    return ''.join(trad2simp.get(ch, ch) for ch in text)


# 异体字与方言字。CC-CEDICT 给的是标准繁简对应，「什麼→什么」能覆盖，
# 但语料里写的是「什幺」这种异体写法，映射表里没有 —— 不归一的话同一个词
# 会以两种写法各学一遍，还各占一个字表槽位。
# 右边一律取普通话里对应的那个常用字。
VARIANT = {
    '幺': '么', '祗': '只', '衹': '只', '甚': '什',
    '嘅': '的', '喺': '在', '咁': '这', '唔': '不', '係': '是', '睇': '看',
    '啲': '的', '佢': '他', '哋': '们', '攞': '拿', '揾': '找', '嘢': '东',
    '冇': '没', '乜': '什', '畀': '给', '嚟': '来', '嗰': '那', '咗': '了',
}


def normalize_variants(text):
    return ''.join(VARIANT.get(ch, ch) for ch in text)


# --------------------------------------------------------------- 清洗 ----

# 维基标记。按"先长后短"的顺序剥，模板要迭代几轮 —— 嵌套的 {{ }} 一层剥不掉。
RE_REF = re.compile(r'<ref[^>/]*/>|<ref.*?</ref>', re.S | re.I)
RE_COMMENT = re.compile(r'<!--.*?-->', re.S)
RE_TAG = re.compile(r'</?[a-zA-Z][^>]*>')
RE_FILE = re.compile(r'\[\[(?:File|Image|Category|文件|图像|分类)\s*:[^\]]*\]\]', re.I)
RE_TEMPLATE = re.compile(r'\{\{[^{}]*\}\}')
RE_TABLE = re.compile(r'\{\|[^{}]*\|\}')
RE_LINK = re.compile(r'\[\[([^\]|]*)\|([^\]]*)\]\]')
RE_LINK_PLAIN = re.compile(r'\[\[([^\]]*)\]\]')
RE_EXTLINK = re.compile(r'\[https?://[^\]]*\]')
RE_URL = re.compile(r'https?://\S+')
RE_HEADING = re.compile(r'={2,}[^=\n]*={2,}')
RE_QUOTE = re.compile(r"'{2,}")
RE_MULTI_SPACE = re.compile(r'[ \t\u3000]+')


def clean_wiki(text):
    """剥掉维基标记，只留正文。"""
    if not text:
        return ''
    text = RE_COMMENT.sub(' ', text)
    text = RE_REF.sub(' ', text)
    for _ in range(4):                      # 嵌套模板，多剥几轮
        new = RE_TEMPLATE.sub(' ', text)
        if new == text:
            break
        text = new
    text = RE_TABLE.sub(' ', text)
    text = RE_FILE.sub(' ', text)
    text = RE_EXTLINK.sub(' ', text)
    text = RE_URL.sub(' ', text)
    text = RE_LINK.sub(r'\2', text)         # [[目标|显示]] → 显示
    text = RE_LINK_PLAIN.sub(r'\1', text)   # [[目标]] → 目标
    text = RE_HEADING.sub('\n', text)       # 小标题当一个断句点
    text = RE_QUOTE.sub('', text)           # '''粗体''' 的引号
    text = RE_TAG.sub(' ', text)            # HTML 标签和 <br>
    return text


def scrub(text, trad2simp):
    """
    统一到"干净的一串字"：繁转简、全角折半角、字母折小写、丢掉不认识的字符、
    空白折成一个空格、连续标点收敛成一个。

    字母折小写是有意的：token 表里只有一套小写字母（见 Vocabulary.LETTERS）。
    语料里 `Python` 和 `python` 如果各占一个 token，模型就要把同一件事学两遍，
    字表还白多 26 行。大小写对语言模型没有信息量，显示用什么大小写由词表决定。
    """
    text = to_simplified(fold_fullwidth(text), trad2simp)
    text = normalize_variants(text)
    out = []
    last_punct = False
    for ch in text:
        if ch.isspace():
            if out and out[-1] != ' ':
                out.append(' ')
            last_punct = False
            continue
        if ch == ' ':
            continue
        if not keep(ch):
            continue
        if ch.isascii() and ch.isalpha():
            ch = ch.lower()
        # 连续标点只留一个：「。。。」「！！！」，重复对模型没有信息量
        punct = ch in KEEP_PUNCT
        if punct and last_punct:
            continue
        out.append(ch)
        last_punct = punct
    # 停顿/转折处的边界标点统一换成一个空格（**不是**删掉）：切句规则训练和
    # 推理共用同一条，模型在推理时也是"读到一个边界就当这句话完了"，两边必须
    # 看到同样的东西。换完之后语料里不该再出现 ，。！？；：、… ,.!?;:
    text = ''.join(out).translate(BOUNDARY_SPACE)
    return RE_MULTI_SPACE.sub(' ', text).strip()


# --------------------------------------------------------------- 切句 ----

def split_sentences(text):
    """
    按"停顿/转折的边界"切句，切出来的每一句独占一行。

    为什么不再"只在句末标点断、逗号不断"：这一版的语言模型是**按句滑动的
    注意力模型**，推理时它每读到一个边界就把上下文截一次、当这句话读完了。
    语料要是还按老办法切，"逗号不断"的长句在训练里到处都是，推理时却根本
    不会出现这种句子 —— 训练和推理必须是同一条规则，所以先在语料里落实。

    规则（就是推理侧那一条）：
      1. 文本按边界拆成片段 —— scrub() 已经把标点换成了空格，所以这里
         "按空白拆"就是"按停顿拆"；
      2. 片段依次往当前句里累计，累计到 MIN_LEN 字、**又碰到了下一个边界**，
         就收成一句、重新开始累计；不到 MIN_LEN 不算一句，继续和后面的一起攒；
      3. 一段里一直没有边界、自己就超过 MAX_LEN 字 → 整段丢掉（没边界就没法
         确认它是一句）；
      4. 收出来的句子长度必须落在 MIN_LEN~MAX_LEN，越界的丢掉；
      5. 文本末尾剩下的那一段，按 15~50 **正常收**（哪怕它后面没有边界）。

    第 5 条踩过一次坑，写在这里免得再踩：句末标点被换成空格、末尾再 strip
    之后，一段正常的收尾也会显得"末尾没有边界"。一度按"没边界就没法确认它
    是一句"把末尾整段丢掉，结果把 Tatoeba 那种"一行就是一句"的短句打掉了
    93% —— 一行只有一个末尾，丢的就是整句。
    注意别把"行尾是分界点"和"这一段算不算一句"搅成一件东西：行尾是分界点，
    它终止当前这一段的累计；终止之后那一段够不够格算一句，仍然由 MIN_LEN 判。
    实测数字见 tools/dict/.probe/split-report.md。
    """
    out = []
    buf = []
    total = 0
    pieces = text.split()
    last = len(pieces) - 1
    for i, piece in enumerate(pieces):
        if len(piece) > MAX_LEN:
            # 规则 3：这一整段里一个边界都没有，自己就越过了上限
            buf = []
            total = 0
            continue
        buf.append(piece)
        total += len(piece)
        if i == last:
            # 末尾这一段后面没有"下一个边界"，交给循环后统一收
            break
        if total < MIN_LEN:
            continue
        # 走到这里说明第 i 段之后就是边界、累计也够了 → 收成一句
        s = ' '.join(buf)
        buf = []
        total = 0
        if len(s) <= MAX_LEN:
            out.append(s)
    # 规则 5：末尾这一段照 15~50 正常收。行尾是分界点 —— 句末标点换成空格
    # 再 strip 之后，正常收尾也会显得"末尾没有边界"，那是换标点带来的假象，
    # 不是"没法确认它是不是一句"（见 docstring）。但 15 字这道门槛照样适用：
    # 行尾只是终止累计，累计出来的这一段够不够格算一句，仍由 MIN_LEN 判。
    if buf:
        s = ' '.join(buf)
        if MIN_LEN <= len(s) <= MAX_LEN:
            out.append(s)
    return out


def good_sentence(s):
    """
    收不收这一句。

    门槛都是被语料本身逼出来的：维基正文里混着大量列表项、信息框残渣和英文原文，
    不过滤的话训练集里一半是噪声。

    空格数那条专治列表项 ——「授予中国人民解放军少将 参考 G 天水人 中国人民
    解放军开国少将 …」这种正是信息框被剥掉标记之后剩下的碎片：正常的中文句子
    里不会有那么多空格。
    """
    n = len(s)
    if n < 6 or n > 130:
        return False
    if s.count(' ') > 2:
        return False
    han = sum(1 for ch in s if is_han(ch))
    if han < n * 0.55:
        return False
    # 至少两个汉字连着，否则是"1 2 3 a b"这类残渣
    if not re.search(r'[\u4e00-\u9fff]{2}', s):
        return False
    return True


# ------------------------------------------------------- 英文词与混排 ----

def load_word_set(path, max_len=6):
    """
    从已生成的词库 assets/pinyin.dict 里读出全部**多字词**，用来分词。

    为什么要分词：英文词必须插在**词边界**上。随机插会插出「疫p情」「可ky以」
    这种把中文词劈成两半的东西 —— 那不是中英混排，那是往语料里灌噪声，模型
    会学到"p 前面可能是疫"这种没有意义的接法。

    没有词库文件时返回空集合，调用方退化成"只在标点旁插入"（不会劈词，但
    混排样本的位置就没那么自然）。
    """
    words = set()
    if not os.path.exists(path):
        return words
    with open(path, 'rb') as f:
        data = f.read()
    if data[:4] != b'PYD1':
        return words
    pos = 6
    count = struct.unpack_from('<I', data, pos)[0]
    pos += 4
    for _ in range(count):
        plen = struct.unpack_from('<H', data, pos)[0]
        pos += 2 + plen
        hlen = data[pos]
        pos += 1
        word = data[pos:pos + hlen].decode('utf-8')
        pos += hlen + 4
        if 2 <= len(word) <= max_len and all(is_han(c) for c in word):
            words.add(word)
    return words


def word_boundaries(sentence, words, max_len=6):
    """
    句子里可以插英文的位置：**一个已知多字词的末尾**。

    只认"匹配到一个 ≥2 字的词"的位置。早先的版本匹配不到词也照样逐字前进、
    每个字后面都算边界，于是「旧鞋」这种词库里没有的说法会被从中间切开
    （「旧await鞋」）。能匹配到词才插，虽然位置少了一些，但每个位置都落在
    一个真正说完了的词后面。

    这不是严格分词（没有歧义消解），但用来找插英文的位置足够了 ——
    要的只是"别把词劈开"，不是标出正确的词性。
    """
    n = len(sentence)
    bounds = set()
    i = 0
    while i < n:
        if not is_han(sentence[i]):
            i += 1
            continue
        step = 1
        for length in range(min(max_len, n - i), 1, -1):
            if sentence[i:i + length] in words:
                step = length
                break
        i += step
        if step >= 2 and i < n and is_han(sentence[i]):
            bounds.add(i)
    return bounds


# 这些词插进中文句子最不违和：技术、产品、日常借词。
# 不靠人工挑也行，但那样 the/of/and 会占掉大半，模型学不到"中文里夹英文"的样子。
MIX_FAVOR = {
    'python', 'java', 'code', 'app', 'api', 'bug', 'data', 'ai', 'ok', 'id',
    'cpu', 'gpu', 'usb', 'wifi', 'ip', 'url', 'http', 'html', 'css', 'js',
    'sql', 'json', 'git', 'linux', 'windows', 'mac', 'android', 'ios',
    'email', 'mail', 'file', 'log', 'test', 'demo', 'model', 'server',
    'client', 'user', 'admin', 'root', 'token', 'cache', 'memory', 'disk',
    'pdf', 'word', 'excel', 'ppt', 'photo', 'video', 'audio', 'logo',
    'design', 'ui', 'ux', 'mvp', 'kpi', 'ceo', 'cto', 'hr', 'pr', 'qa',
    'pm', 'seo', 'vip', 'gdp', 'pc', 'tv', 'gps', 'atm', 'nu',
    'wordpress', 'github', 'google', 'apple', 'windows', 'office', 'chrome',
    'python3', 'numpy', 'pandas', 'tensorflow', 'pytorch', 'docker', 'nginx',
    'mysql', 'redis', 'mongodb', 'linux', 'ubuntu', 'centos', 'debian',
    'chrome', 'firefox', 'safari', 'edge', 'wechat', 'alipay', 'taobao',
    'zoom', 'teams', 'slack', 'notion', 'figma', 'sketch', 'photoshop',
    'excel', 'powerpoint', 'outlook', 'onedrive', 'dropbox', 'kindle',
    'iphone', 'ipad', 'macbook', 'airpods', 'huawei', 'xiaomi', 'oppo',
    'vlog', 'vtuber', 'up', 'host', 'bug', 'debug', 'deploy', 'build',
    'commit', 'push', 'pull', 'merge', 'branch', 'fork', 'issue', 'patch',
    'cache', 'cookie', 'session', 'socket', 'thread', 'process', 'daemon',
    'hash', 'map', 'list', 'array', 'string', 'int', 'float', 'bool',
    'class', 'object', 'method', 'function', 'module', 'package', 'import',
    'loop', 'break', 'return', 'print', 'input', 'output', 'error', 'warn',
    'info', 'debug', 'trace', 'stack', 'heap', 'queue', 'pool', 'lock',
    'mutex', 'async', 'await', 'promise', 'callback', 'event', 'handler',
    'buffer', 'stream', 'socket', 'route', 'view', 'controller', 'service',
    'deploy', 'release', 'version', 'update', 'upgrade', 'install', 'setup',
    'config', 'option', 'setting', 'profile', 'account', 'password', 'login',
    'logout', 'signup', 'verify', 'confirm', 'cancel', 'submit', 'reset',
}

# 网络简称：公开词表里没有，但中文互联网上天天见。
# 这张表同时是引擎侧"网络简称候选"的种子，两处要一致。
NET_SHORTCUTS = [
    'dsh', 'yyds', 'xswl', 'zqsg', 'nsdd', 'u1s1', 'awsl', 'bdjw', 'yygq',
    'emo', 'pk', 'ddl', 'oc', 'cp', 'up', 'gua', 'kpi', 'okr', 'nb', 'yz',
    'diy', 'emoji', 'vlog', 'plog', 'otaku', 'lsp', 'ky', 'mm', 'gg',
]


def load_english_words():
    """读英文高频词表，返回 [(词, 频率)]，频率按排名给。"""
    words = []
    with io.open(ENGLISH, encoding='utf-8', errors='replace') as f:
        for i, line in enumerate(f):
            word = line.strip().lower()
            if not word or not word.isalpha():
                continue
            words.append((word, max(1, 10001 - i)))
    return words


def build_mix_pool(english):
    """
    混排采样池 = 人工借词表 + 网络简称，两个都在英文候选词表里。

    早先的做法是"放宽到词表里长度 ≥4 的常见词"，结果 administered、stuart、
    inkjet、raleigh 这些天天往中文句子里钻。问题不在于它们生僻，而在于**用户
    根本不会在中文里打它们** —— 模型却要为这些位置留出概率质量，真正会混用的
    python、code 反而被摊薄。语料是给"中文里夹英文"这个模式用的，不是给
    英文词汇量用的；词汇量由英文候选词表负责，那张表有一万个词。

    所以这里只收真正会混进中文的那一批。混排样本的多样性来自**位置和上下文**
    （句首、词间、标点前，名词后、动词后都有），不来自生僻词。
    """
    seen = {word for word, _ in english}
    freq_of = dict(english)
    words = []
    weights = []
    for word in sorted(MIX_FAVOR):
        if not word.isalpha():
            continue                      # python3 这种不算词，交给简称表
        words.append(word)
        # 词表里有就按它的排名给权重，没有再给一个保底值
        weights.append((freq_of.get(word, 3000) ** 0.5) * 3.0)
    for word in NET_SHORTCUTS:
        words.append(word)
        weights.append(120.0)
    return words, weights, seen


def mix_english(sentence, pool, weights, bounds, rng):
    """
    往中文句子里插英文词，插在**词边界**上。

    不加空格 —— 中文里写「我用python写的」比「我用 python 写的」更常见，
    输入法要能打出前者那种连法。
    """
    if not bounds:
        return sentence
    spots = sorted(bounds)
    count = 1 if rng.random() < 0.75 else 2
    pieces = list(sentence)
    used = set()
    for _ in range(count):
        # 两个词不插在同一个位置上 —— 「printai」这种连体词不是要教的样式
        available = [p for p in spots if p not in used]
        if not available:
            break
        anchor = available[rng.randrange(len(available))]
        used.add(anchor)
        word = rng.choices(pool, weights=weights, k=1)[0]
        if anchor > len(pieces):
            anchor = len(pieces)
        pieces.insert(anchor, word)
    return ''.join(pieces)


# --------------------------------------------------------------- 产出 ----

def iter_wiki_paragraphs(row_batch, columns):
    """从 parquet 的批里逐条吐正文。"""
    texts = row_batch.column(columns.index('text')).to_pylist()
    for text in texts:
        if text:
            yield text


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--chars', type=int, default=30_000_000,
                        help='中文语料的目标字符数（默认 3000 万）')
    parser.add_argument('--limit', type=int, default=0,
                        help='只处理维基前 N 条，用来快速试跑')
    parser.add_argument('--mix-rate', type=float, default=0.30,
                        help='多大比例的句子要插英文词')
    parser.add_argument('--tatoeba-ratio', type=float, default=0.25,
                        help='Tatoeba 口语短句占维基语料的比例上限')
    parser.add_argument('--seed', type=int, default=20260501)
    args = parser.parse_args()

    import random
    rng = random.Random(args.seed)
    started = time.time()

    print('== 1/6 繁简映射 ==')
    trad2simp = load_trad2simp()
    print('  繁→简字对：%d' % len(trad2simp))

    print('== 2/6 英文词表 ==')
    english = load_english_words()
    if not english:
        raise SystemExit('英文词表是空的，先跑 fetch_data.py')
    pool_words, pool_weights, known = build_mix_pool(english)
    print('  英文词 %d 个，混排采样池 %d 个' % (len(english), len(pool_words)))

    print('== 3/6 分词词表 ==')
    word_set = load_word_set(DICT_BIN)
    if word_set:
        print('  多字词 %d 个（借它把英文插在词边界上）' % len(word_set))
    else:
        print('  没有词库文件，跳过混排（先跑 build_assets.py）')

    print('== 4/6 读维基正文 ==')
    # 每一句带上"它来自哪篇文档、在文档里是第几句"，见文件开头「语料的行格式」。
    records = []                     # (文档标识, 句序号, 句子)
    char_count = 0
    if not os.path.exists(WIKI):
        raise SystemExit('缺少维基语料：%s\n先跑 fetch_data.py' % WIKI)
    pf = pq.ParquetFile(WIKI)
    columns = pf.schema_arrow.names
    print('  列：%s' % ', '.join(columns))
    rows_seen = 0
    for batch in pf.iter_batches(batch_size=2000):
        for text in iter_wiki_paragraphs(batch, columns):
            rows_seen += 1
            if args.limit and rows_seen > args.limit:
                break
            cleaned = scrub(clean_wiki(text), trad2simp)
            if not cleaned:
                continue
            # seq 按**切句结果**编号，不按过滤后的结果 —— 中间被 good_sentence
            # 丢掉的句子要在序号上留下缺口，训练端才知道那两句不是挨着的。
            for seq, s in enumerate(split_sentences(cleaned)):
                if good_sentence(s):
                    records.append(('w%d' % rows_seen, seq, s))
                    char_count += len(s)
            if char_count >= args.chars:
                break
        if (args.limit and rows_seen > args.limit) or char_count >= args.chars:
            break
        if rows_seen % 20000 == 0:
            sys.stdout.write('\r  条目 %d，句子 %d，字符 %d   '
                             % (rows_seen, len(records), char_count))
            sys.stdout.flush()
    sys.stdout.write('\r  条目 %d，句子 %d，字符 %d\n'
                     % (rows_seen, len(records), char_count))

    print('== 5/6 读 Tatoeba 口语短句 ==')
    # 口语短句是**配角**：维基给的是书面长句（词汇面宽、上下文长），Tatoeba 给的是
    # 日常短句（"你吃了吗"这种，书面语料里反而少）。不设上限的话 Tatoeba 会以条数
    # 压倒维基（七万多句对一两千条），整个语料变成短句集，长句就学不出来了。
    tatoeba_limit = int(args.chars * args.tatoeba_ratio)
    tatoeba_count = 0
    tatoeba_chars = 0
    if os.path.exists(TATOEBA):
        with bz2.open(TATOEBA, 'rt', encoding='utf-8', errors='replace') as f:
            for line_no, line in enumerate(f):
                if tatoeba_chars >= tatoeba_limit:
                    break
                parts = line.rstrip('\n').split('\t')
                if len(parts) < 3:
                    continue
                cleaned = scrub(parts[2], trad2simp)
                if not cleaned:
                    continue
                # Tatoeba 一行就是独立的一句，所以一行自成一"篇文档"（句序号 0），
                # 它的上下句之间没有任何关系。同一行切出多句时才用行内序号区分。
                for seq, s in enumerate(split_sentences(cleaned)):
                    if good_sentence(s):
                        records.append(('t%d' % line_no, seq, s))
                        tatoeba_count += 1
                        tatoeba_chars += len(s)
        print('  收下口语短句 %d 句、%d 字符（上限 %d）'
              % (tatoeba_count, tatoeba_chars, tatoeba_limit))
    else:
        print('  没有 Tatoeba 文件，跳过')

    print('== 6/6 合成中英混排并写出 ==')
    # **不打乱**：同一篇文档的句子必须保持先后相邻，训练端要靠「文档标识 + 句序号」
    # 才能找出真正连续的 1~3 句。要随机是训练端的事，不是这里的事。
    out_path = OUT_CORPUS
    mixed = 0
    dropped_over = 0
    total_chars = 0
    docs = {}
    for doc_id, _, _ in records:
        docs[doc_id] = docs.get(doc_id, 0) + 1
    with io.open(out_path, 'w', encoding='utf-8', newline='\n') as f:
        for doc_id, seq, s in records:
            inserted = False
            if word_set and rng.random() < args.mix_rate:
                bounds = word_boundaries(s, word_set)
                if bounds:
                    s = mix_english(s, pool_words, pool_weights, bounds, rng)
                    inserted = True
            # 插英文会把句子撑长，而训练窗口的硬上限就是 MAX_LEN 字：51 字以上
            # 的行留着会撑破窗口，只能丢掉。切句本身不会产出越界句（它卡在
            # MIN_LEN~MAX_LEN），越界全部来自这一轮的插词。
            if not (MIN_LEN <= len(s) <= MAX_LEN):
                dropped_over += 1
                continue
            if inserted:
                mixed += 1
            f.write('%s\t%d\t%s\n' % (doc_id, seq, s))
            total_chars += len(s)
    if docs:
        print('  文档 %d 篇，最长一篇 %d 句' % (len(docs), max(docs.values())))
    print('  写出 %d 行（其中插了英文的 %d），字符 %d；插词后越界丢掉 %d 句'
          % (len(records) - dropped_over, mixed, total_chars, dropped_over))

    with io.open(OUT_ENGLISH, 'w', encoding='utf-8', newline='\n') as f:
        f.write('# 英文候选词表：词<TAB>频率（按 google-10000-english 的排名换算）\n')
        f.write('# 来源见 data/README.txt，不要手改这个文件 —— 由 build_corpus.py 生成\n')
        for word, freq in english:
            f.write('%s\t%d\n' % (word, freq))
        # 借词表里没被 google 词表收进去的那些（wordpress、pytorch 之类）也补上，
        # 否则语料里混排过的词，用户反而打不出来 —— 两边必须是同一批词。
        for word in sorted(MIX_FAVOR):
            if word.isalpha() and word not in known:
                f.write('%s\t%d\n' % (word, 3000))
        for word in NET_SHORTCUTS:
            f.write('%s\t%d\n' % (word, 30000))

    print('  %s  (%.1f MB)' % (out_path, os.path.getsize(out_path) / 1048576.0))
    print('  %s' % OUT_ENGLISH)
    print('  用时 %.0f 秒' % (time.time() - started))


if __name__ == '__main__':
    main()
