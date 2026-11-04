"""把下载来的对话语料清洗成训练用的句子文件。

输出格式和 corpus-mixed.txt 一致：`文档标识 TAB 句子序号 TAB 句子`。

为什么要清洗对话语料：
  · duconv 是**分词**过的（"知道 外国 有 个 明星"），中文之间的空格必须去掉，
    否则模型学的是"字之间有空格"这种不存在的写法。
  · 微博、豆瓣里混着 URL、表情符号、HTML 实体、重复标点。
  · 对话的每一轮通常只有几个字，而分句规则要求一句至少 15 字（见
    SentenceRules.MIN_LEN），所以**把连续几轮拼成一句**，而不是丢掉短句。
"""
import json
import os
import re
import sys

SRC = r"C:\apps\dsh_workspace\tools-cache\dialogue"
OUT = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\data\dialogue-corpus.txt"

MIN_LEN = 15
MAX_LEN = 50

# 中文之间夹的空格：只在两边都是中文时才删，英文词之间的空格要留着
CJK_GAP = re.compile(r"(?<=[\u4e00-\u9fa5]) +(?=[\u4e00-\u9fa5])")
URL = re.compile(r"https?://\S+|www\.\S+")
HTML = re.compile(r"<[^>]{1,40}>|&[a-zA-Z]+;|&#\d+;")
# 只保留中文、英文、数字和这些标点
KEEP = re.compile(r"[^\u4e00-\u9fa5A-Za-z0-9，。！？、；：“”‘’（）《》…—\-.%]")
SPACES = re.compile(r"\s+")


def clean(text):
    if not isinstance(text, str):
        return ""
    text = URL.sub("", text)
    text = HTML.sub("", text)
    text = CJK_GAP.sub("", text)
    text = KEEP.sub("", text)
    text = SPACES.sub(" ", text).strip()
    return text


def split_into_sentences(turns):
    """把若干轮对话拼成 15 到 50 字的句子。

    轮与轮之间用句号隔开（它们本来就是不同人说的话，不该连成一个词），
    然后按累计长度收句：够 MIN_LEN 就收，超过 MAX_LEN 就硬切。
    """
    buffer = ""
    out = []
    for turn in turns:
        piece = turn.strip()
        if not piece:
            continue
        if buffer:
            buffer += "。" + piece
        else:
            buffer = piece
        # 收句：够长了就收
        while len(buffer) >= MIN_LEN:
            if len(buffer) <= MAX_LEN:
                out.append(buffer)
                buffer = ""
                break
            out.append(buffer[:MAX_LEN])
            buffer = buffer[MAX_LEN:]
    # 尾巴不够 MIN_LEN 的和上一句合并（如果合起来不超上限）
    if buffer:
        if out and len(out[-1]) + len(buffer) + 1 <= MAX_LEN:
            out[-1] = out[-1] + "。" + buffer
        elif len(buffer) >= MIN_LEN:
            out.append(buffer)
    return out


def read_jsonl_array(path):
    """每行一个 JSON 数组，数组里是若干轮对话。"""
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
    """[{instruction, input, output, ...}]：取 input 里的对话和 output 的回应。"""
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
        # "当前对话：xxx" 之后是这一轮对方说的话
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

    lines = []
    stats = {}
    for name, path, reader in files:
        if not os.path.exists(path):
            print("跳过（没有文件）:", name)
            continue
        dialogues = 0
        sentences = 0
        chars = 0
        for turns in reader(path):
            dialogues += 1
            cleaned = [clean(t) for t in turns]
            cleaned = [t for t in cleaned if t]
            if not cleaned:
                continue
            for index, sentence in enumerate(split_into_sentences(cleaned)):
                if len(sentence) < MIN_LEN or len(sentence) > MAX_LEN:
                    continue
                lines.append("%s%06d\t%d\t%s" % (name, dialogues, index, sentence))
                sentences += 1
                chars += len(sentence)
        stats[name] = (dialogues, sentences, chars)
        print("%-16s 对话 %7d 条   句子 %7d 条   字 %9d" % (name, dialogues, sentences, chars))

    os.makedirs(os.path.dirname(OUT), exist_ok=True)
    with open(OUT, "w", encoding="utf-8") as f:
        f.write("\n".join(lines) + "\n")

    total_chars = sum(s[2] for s in stats.values())
    print()
    print("总计 %d 句、%d 字 -> %s" % (len(lines), total_chars, OUT))


if __name__ == "__main__":
    main()
