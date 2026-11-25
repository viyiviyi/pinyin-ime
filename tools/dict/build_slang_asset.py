#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
生成网络用语词表 `slang_words.txt`（build_assets.py 的一个词表来源）。

来源：
  · re-skylar/chinese-meme-dict（中文网络梗词库，CC BY 4.0）
    https://github.com/re-skylar/chinese-meme-dict
  · 下面 SUPPLEMENT 里人工补的少量经典网络用语 —— 那个库按"近年的梗"收，
    「气抖冷」「火钳刘明」这类早期的反而漏了，而它们在中文互联网里一直在用。

为什么要有这个脚本而不是手改 slang_words.txt：
  词表是别人维护的，隔一段时间会更新。重新生成只要一条命令，产物还能 diff ——
  手改的话，下次同步就分不清"哪几条是我们自己加的"。

用法：
  python tools/dict/build_slang_asset.py [memes.json 的路径]
  不给路径就用 tools-cache/slang-src/memes.json（下载命令见 README.txt）。

只收**纯汉字、2~4 个字**的词条：
  · 带字母/数字的（yyds、栓Q）目前打不出来 —— 引擎把输入当纯拼音，见 README
    里"中英混排"那一节的结论，先不收，免得词库里躺着一批永远出不了的词；
  · 5 个字以上基本是句子（"一个人过年""一卡难求"），全拼打出来的机会很小，
    收进来只会给长输入添乱。
"""

import json
import os
import re
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, 'slang_words.txt')
DEFAULT_SRC = os.path.join(os.path.dirname(os.path.dirname(HERE)),
                           'tools-cache', 'slang-src', 'memes.json')

HAN_WORD = re.compile(r'^[\u4e00-\u9fff]{2,4}$')

# 两个字的小词条**只收高频档里那几个**。
#
# 原来源词库里两字词有两千多条（「飘窗」「站子」「集度」「占楼」这类），全收进来
# 会直接压坏候选顺序：引擎对"没打完的输入"是按前缀匹配的，打 konge 时「空耳」
# （kong'er）作为半截匹配排在第三，把真正该出现的「空格」挤出第一屏 —— 三条
# 回归测试当场红了。三四个字的词条不存在这个问题（同前缀的长词少得多），所以只
# 收紧两个字这一档。
SHORT_ONLY_IF_TOP = True

# 高频网络用语的档位；其余统一给 SLANG_FLOOR。
# 为什么不全部给一个档：词库是按词频排序的，2 字词的中位数在一千上下。
# 全部给 900 会让「绝绝子」压过「天气」这种日常词；给得更低又会被词数上限截掉。
#
# SLANG_FLOOR 为什么是 450 而不是 300：词库构建最后按词频截断到 MAX_WORDS
# （build_assets.py），而候选池里**词频 ≥ 300 的词有十万出条**，截断线正好落在
# 300 附近 —— 给 300 的网络用语一个都留不下（实测 7611 条只剩 1552 条，
# 剩下的全是本来就在词典里的）。450 在截断线以上、仍远低于两字词中位数。
TIER_TOP = 900
SLANG_FLOOR = 450

# 天天见的那些。这里只放**确实有人整词打**的，不放解释性说法。
TOP = """
破防 内卷 躺平 摆烂 躺赢 凡尔赛 社死 社牛 社恐 绝绝子
显眼包 电子榨菜 柠檬精 干饭 退退退 搭子 破圈 塌房 尬聊 取关
老六 铁子 真香 出圈 带货 种草 安利 摸鱼 划水 打工人
内耗 卷王 键盘侠 复读机 鸡娃 硬控 上分 鬼畜 名场面
弹幕 二次元 官宣 拉黑 装死 韭菜 神回复 破大防 蹲后续 催更
不明觉厉 人艰不拆 十动然拒 喜大普奔 细思恐极 男默女泪 累觉不爱
火钳刘明 我伙呆 打酱油
""".split()

# 两个来源都没有、但确实常用的，人工补。
SUPPLEMENT = """
气抖冷 梗王 真敢说 顶帖 五毛党 病毒式 刷屏 爆梗 梗图 沙雕
前方高能 高能预警 饭圈 应援 围观 路人 冒泡 对线 内味 扎心
电子木鱼 塑料姐妹花 蹲一个 打个卡 狠狠共情 康康 六学 梗百科
""".split()


def load_terms(path):
    with open(path, encoding='utf-8') as f:
        data = json.load(f)
    entries = data.get('entries') or []
    terms = []
    for item in entries:
        t = (item.get('t') or '').strip()
        if HAN_WORD.match(t):
            terms.append(t)
    return terms


def main():
    src = sys.argv[1] if len(sys.argv) > 1 else DEFAULT_SRC
    if not os.path.exists(src):
        raise SystemExit('缺少梗词库：%s\n下载：curl -L %s -o %s' % (
            src,
            'https://raw.githubusercontent.com/re-skylar/chinese-meme-dict/main/data/memes.json',
            src))
    terms = load_terms(src)
    print('  源词条（纯汉字 2~4 字）：%d' % len(terms))

    top = {w for w in TOP if HAN_WORD.match(w)}
    freq = {}
    for word in terms:
        if SHORT_ONLY_IF_TOP and len(word) == 2 and word not in top:
            continue
        freq.setdefault(word, TIER_TOP if word in top else SLANG_FLOOR)
    for word in SUPPLEMENT:
        if HAN_WORD.match(word):
            freq.setdefault(word, TIER_TOP if word in top else SLANG_FLOOR)

    print('  去重后：%d（其中高频档 %d）' % (len(freq), sum(1 for f in freq.values() if f == TIER_TOP)))

    lines = [
        '# 网络用语词表（build_slang_asset.py 生成，别手改）',
        '# 格式：词<TAB>词频',
        '# 来源：re-skylar/chinese-meme-dict（CC BY 4.0，署名见 tools/dict/data/README.txt）',
        '#       + build_slang_asset.py 里的 SUPPLEMENT（人工补的早期网络用语）',
        '',
    ]
    # 高频档在前，其余按词条排：同样的输入每次构建结果一致
    for word in sorted(freq, key=lambda w: (-freq[w], w)):
        lines.append('%s\t%d' % (word, freq[word]))
    with open(OUT, 'w', encoding='utf-8', newline='\n') as f:
        f.write('\n'.join(lines) + '\n')
    print('  写出 %s（%d 条）' % (OUT, len(freq)))


if __name__ == '__main__':
    main()
