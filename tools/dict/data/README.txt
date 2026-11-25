词库数据源
==========

这里放的是**构建期**用的原始数据，不打进 APK。生成出来的词库是
app/src/main/assets/pinyin.dict。

cedict.txt.gz
-------------
CC-CEDICT —— 社区维护的汉英词典，12.5 万条词条。
下载：https://www.mdbg.net/chinese/export/cedict/cedict_1_0_ts_utf-8_mdbg.txt.gz
许可：Creative Commons Attribution-ShareAlike 4.0 International (CC BY-SA 4.0)
      https://creativecommons.org/licenses/by-sa/4.0/
原始 CEDICT 版权 (C) 1997, 1998 Paul Andrew Denisowski

格式（每行一条，`#` 开头是注释）：

    繁體 简体 [pin1 yin1] /英文释义/

用到的部分：简体词条 + 拼音。拼音是数字声调，转成输入法要的无调形式
（tian1 qi4 → tianqi）。

**CC-CEDICT 没有词频**，所以排序用的词频来自下面那份。

rime-essay.txt
--------------
Rime 输入法方案的"八股文"词频表，44 万行，每行 `词<TAB>频次`。
下载：https://raw.githubusercontent.com/rime/rime-essay/master/essay.txt
许可：GNU Lesser General Public License v3.0 (LGPL-3.0)
      https://www.gnu.org/licenses/lgpl-3.0.html

只取词频数值，用来给 CC-CEDICT 的词条排序。

网络用语（slang_words.txt，由 build_slang_asset.py 生成）
--------------------------------------------------------
中文网络梗词库，10808 条（词条 + 解释 + 出处）。
仓库：https://github.com/re-skylar/chinese-meme-dict
下载：curl -L https://raw.githubusercontent.com/re-skylar/chinese-meme-dict/main/data/memes.json \
        -o tools-cache/slang-src/memes.json
许可：Creative Commons Attribution 4.0 International (CC BY 4.0)
      https://creativecommons.org/licenses/by/4.0/
版权：sky（整理）+ 楠（分词），见该仓库 ATTRIBUTION.md

只取**纯汉字、2~4 字**的词条（带字母/数字的如 yyds、栓Q 目前打不出来，
5 字以上基本是句子），再加 build_slang_asset.py 里人工补的少量早期网络用语。
生成：python tools/dict/build_slang_asset.py

为什么不用《新华字典》《现代汉语词典》《成语词典》
------------------------------------------------
那几部词典都是在版作品（商务印书馆等），数据不能内置进 APK 再分发。
CC-CEDICT、rime-essay、chinese-meme-dict 的许可都允许再分发，代价是必须署名并附上
许可声明 —— 见仓库根目录 README 的"第三方数据与许可"一节。

怎么更新
--------
重新下载覆盖这三个文件，然后：

    python tools/dict/build_slang_asset.py
    python tools/dict/build_assets.py
    python tools/dict/pretrain.py
