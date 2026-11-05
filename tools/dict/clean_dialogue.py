"""把下载来的对话语料清洗成训练用的句子文件（第二版，比第一版严）。

第一版的毛病，抽样之后一眼能看出来：
  · **原语料里混着网页按钮文字**：`东南vlog接上索恩省`、`与接壤logout的市镇`、
    `无法photo形成多数票`、`京广logo线上的铁路车站`、`位于print法国`。这是抓网页时
    把广告/登录/分享按钮的字混进正文了，模型会学到"接上vlog"这种不存在的搭配。
  · **微博 25.3% 的句子完全重复、36.8% 带连续重复标点**（"。。"）。重复句在训练里
    等于加权，模型会记住那几句。
  · **duconv/kdconv 拼接时产生了双句号**：上一轮本来以"？"结尾，我又加了个"。"。

这一版做四件事：去重复句、合并连续标点、过滤含拉丁字母的句子、拼接时不重复加标点。
"""
import json
import os
import re

SRC = r"C:\apps\dsh_workspace\tools-cache\dialogue"
OUT = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\data\dialogue-corpus.txt"

MIN_LEN = 15
MAX_LEN = 50

CJK_GAP = re.compile(r"(?<=[\u4e00-\u9fa5]) +(?=[\u4e00-\u9fa5])")
URL = re.compile(r"https?://\S+|www\.\S+")
HTML = re.compile(r"<[^>]{1,40}>|&[a-zA-Z]+;|&#\d+;")
# 连续两个及以上的拉丁字母：中文语料里出现这个，基本都是抓网页带进来的按钮/广告字
LATIN_RUN = re.compile(r"[A-Za-z]{2,}")
# 连续重复的标点（"。。"、"！！"）
DOUBLE_PUNCT = re.compile(r"([。！？，；：、])\1+")
# 相邻的**不同**标点（"？。"、"！。"）：微博和对话里很常见，模型学到的是不存在的写法
PUNCT_RUN = re.compile(r"([。！？，；：、])[。！？，；：、]+")
# 只保留中文、英文、数字和这些标点
KEEP = re.compile(r"[^\u4e00-\u9fa5A-Za-z0-9，。！？、；：“”‘’（）《》…—\-.%]")
SPACES = re.compile(r"\s+")
# 句末标点
SENTENCE_END = "。！？…"


def clean(text):
    if not isinstance(text, str):
        return ""
    text = URL.sub("", text)
    text = HTML.sub("", text)
    text = CJK_GAP.sub("", text)
    text = KEEP.sub("", text)
    text = DOUBLE_PUNCT.sub(r"\1", text)
    text = PUNCT_RUN.sub(r"\1", text)
    text = SPACES.sub(" ", text).strip()
    return text


def split_into_sentences(turns):
    """把若干轮对话拼成 15 到 50 字的句子。

    拼接时**不重复加标点**：上一轮已经以"？""。""！"结尾就直接接，不补句号。
    第一版无条件加"。"，于是"这位明星是一位美女？"变成了"美女？。"。
    """
    buffer = ""
    out = []
    for turn in turns:
        piece = turn.strip()
        if not piece:
            continue
        if buffer:
            separator = "" if buffer[-1] in SENTENCE_END else "。"
            buffer += separator + piece
        else:
            buffer = piece
        while len(buffer) >= MIN_LEN:
            if len(buffer) <= MAX_LEN:
                out.append(buffer)
                buffer = ""
                break
            out.append(buffer[:MAX_LEN])
            buffer = buffer[MAX_LEN:]
    if buffer:
        if out and len(out[-1]) + len(buffer) + 1 <= MAX_LEN:
            out[-1] = out[-1] + "。" + buffer
        elif len(buffer) >= MIN_LEN:
            out.append(buffer)
    return out


def read_jsonl_array(path):
    with open(path, encoding="utf-8", errors="ignore") as f:
        for line in f:
            line = line.strip()
            if not line:
                continue
            try:
                obj = json.loads(line)
            except json.JSONDecodeError:
                continue
            if isinstance(obj, list) and all(isinstance(x, str) for x in obj):
                yield obj
            elif isinstance(obj, dict):
                for key in ("dialogue", "conversation", "turns", "content"):
                    value = obj.get(key)
                    if isinstance(value, list) and all(isinstance(x, str) for x in value):
                        yield value
                        break


def read_alpaca(path):
    with open(path, encoding="utf-8", errors="ignore") as f:
        try:
            data = json.load(f)
        except json.JSONDecodeError:
            return
    if not isinstance(data, list):
        return
    for item in data:
        if not isinstance(item, dict):
            continue
        turns = []
        text = item.get("input") or ""
        for line in text.split("\n"):
            line = line.strip()
            if line.startswith("当前对话：") or line.startswith("当前对话:"):
                line = line.split("：", 1)[-1].split(":", 1)[-1]
            if line.startswith("Human:") or line.startswith("User:"):
                line = line.split(":", 1)[-1]
            if line and not line.startswith("場景") and not line.startswith("场景") \
                    and not line.startswith("過去的對話") and not line.startswith("过去的对话"):
                turns.append(line)
        output = item.get("output") or ""
        if output:
            turns.append(output)
        if turns:
            yield turns


def main():
    files = [
        ("duconv", os.path.join(SRC, "duconv.jsonl"), read_jsonl_array),
        ("kdconv", os.path.join(SRC, "kdconv.jsonl"), read_jsonl_array),
        ("douban", os.path.join(SRC, "douban.jsonl"), read_jsonl_array),
        ("weibo", os.path.join(SRC, "weibo.jsonl"), read_jsonl_array),
        ("roleplay-anime", os.path.join(SRC, "roleplay_anime.json"), read_alpaca),
    ]

    seen = set()
    lines = []
    stats = {}
    for name, path, reader in files:
        if not os.path.exists(path):
            print("跳过（没有文件）:", name)
            continue
        dialogues = 0
        kept = 0
        dropped_latin = 0
        dropped_dup = 0
        dropped_len = 0
        chars = 0
        for turns in reader(path):
            dialogues += 1
            cleaned = [clean(t) for t in turns]
            cleaned = [t for t in cleaned if t]
            if not cleaned:
                continue
            for index, sentence in enumerate(split_into_sentences(cleaned)):
                # 拼接之后再合一次标点：某一轮本身就是"。"时，会拼出"！。"这种。
                # 首尾也要去掉孤立标点 —— 某一轮本身是"，"时，会拼出"。啊，那..."。
                sentence = PUNCT_RUN.sub(r"\1", sentence).strip().strip("。！？，；：、 ")
                if len(sentence) < MIN_LEN or len(sentence) > MAX_LEN:
                    dropped_len += 1
                    continue
                if LATIN_RUN.search(sentence):
                    dropped_latin += 1
                    continue
                if sentence in seen:
                    dropped_dup += 1
                    continue
                seen.add(sentence)
                lines.append("%s%06d\t%d\t%s" % (name, dialogues, index, sentence))
                kept += 1
                chars += len(sentence)
        stats[name] = (dialogues, kept, chars, dropped_latin, dropped_dup, dropped_len)
        print("%-16s 对话 %7d   保留 %7d 句 %9d 字   丢：英文 %6d 重复 %6d 长度 %6d"
              % (name, dialogues, kept, chars, dropped_latin, dropped_dup, dropped_len))

    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")

    total = sum(s[2] for s in stats.values())
    print()
    print("总计 %d 句、%d 字 -> %s" % (len(lines), total, OUT))


if __name__ == "__main__":
    main()
