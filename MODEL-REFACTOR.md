# 语言模型重构：需求、架构与进度

这份文档是**做这件事的唯一依据**。上下文被压缩之后，从这里恢复全部信息。

- 项目：`C:\apps\dsh_workspace\pinyin-ime`（安卓拼音输入法，Java 内核 `engine/` + Android 层 `app/`）
- 方向：把内置语言模型从「固定 6 字窗口的一层前馈网」换成「**按句滑动的注意力模型**」，参数量 5.0M → **2M**
- 状态：① 语料已改完并验证；②③④⑤ 见 §6

---

## 1. 为什么做

现在是 6 个字窗口的前馈网（`ModelConfig.WINDOW = 6`）。两个问题：

1. **看不见长上下文。** 6 个字约等于两三个词，分不清「公司 / 公事」这类同音。
2. **每键要跑上百次前向。** `engine/build/decoder-profile-report.txt` 实测：八音节输入算 **102 次隐层**，占解码 41.87ms/81.7ms（六成）。而且这个数是**每次按键都重来**的 —— `SentenceDecoder` 的缓存 key 是**整个输入串**（第 235-236、284-294 行），多打一个字母就全废；`run()` 里的 `contextCache`/`scoreCache`（440、477 行）只在同一次解码内部去重。所以打一句话是 **O(n²)** 次前向。

注意力 + KV 缓存 + 按句滑动同时解决这两件事，而且**每键开销不涨**（见 §3）。

---

## 2. 规格（用户逐条定下的，不要改）

### 2.1 标点归一

**停顿/转折类标点，在训练和推理时一律替换成空格。**

- 边界字符：全角 `，` `。` `！` `？` `；` `：` `、` `…`，半角 `,` `.` `!` `?` `;` `:`，以及**任何空白**（空格、Tab、换行）。
- **半角 `.` 也算**（用户的理由：数字不需要推理）。代价是 `9.04` 会被切成两句，可接受 —— 语料里 `,` 出现 47270 次、`.` 只有 1896 次，边界总数只多 4%。
- **不算边界**：`(` `)` `（` `）` `《` `》` `“”` `‘’` `-` `—` `·` `【】` `"` `'` `` ` ``。
- 归类标点**换成空格保留**，不是删掉。

### 2.2 分句

- 按边界切，一段一段往当前句累计；
- **累计 ≥ 15 字且遇到边界 → 收一句**；
- **不足 15 字不作为新增一句**，继续和后面累计。

**`MIN_LEN = 15` 的含义是「防止小于 15 字的被当成一句」**（用户原话）。这条踩过一次坑，见 §7。

### 2.3 上限与丢弃

- **单个片段自身 > 50 字**（也就是一直没边界累计超 50）→ **整段丢弃**。
- 句子长度必须落在 **15 ~ 50**（含）；越界的丢掉。
- **不做强制断句**。一直没边界就到 50 字丢弃。

### 2.4 行尾

**行尾是分界点**，它终止当前这一段的累计；**但终止之后那一段够不够格算一句，仍然由 `MIN_LEN` 判**。两件事，不要混。

（Java 侧 `\n` 与文本末尾等价于"输入单元结束"。）

### 2.5 窗口

- 最多 **3 句**；
- **只有新增一句时**最旧那句才滑走，**也只有那一刻才动 KV 缓存**；句内打字一次都不重算。

### 2.6 超长句

**超过 50 字的句子不训练、也不作为推理输入。**

---

## 3. 架构（用户授权我定层数，模型大小定为 2M）

| | |
|---|---|
| 结构 | **1 层注意力，d = 208，4 头，RoPE** |
| 权重 | 嵌入与输出**绑定共用一份** 7000×208 |
| 参数量 | 嵌入 1,456,000 + QKV/O 173,056 + FFN 346,112 + LN ≈1,664 = **≈ 1.98M** |
| 上下文 | 按句滑动，最多 3 句（语料中位 23 字/句 → 约 **69 字**） |
| 每键开销 | ≈ **51.5 万次乘加**（现在是 51.6 万，基本持平） |
| 在线训练 | **砍掉**（用户已同意） |

**为什么 1 层**：单层下 K/V 只由各 token 自己的嵌入算出，滑窗时**直接丢掉最旧那句的 K/V 行即可，不必重算**。两层及以上，第 2 层的 K/V 依赖第 1 层的输出、而第 1 层已经混了上文，删掉前面就必须把后面整段重算；按"每 15~25 字滑一次"的频率，多层会把代价放大。

**为什么 RoPE**：不占参数，且是**相对位置** —— 丢掉最旧那句时，剩下几句的位置含义不会漂移。绝对位置编码在这里会出问题。

**为什么权重绑定**：不绑定的话光嵌入加输出头就 2.9M，压不到 2M。

**在线训练砍掉的后果**：现在手机上是**真在做在线训练**（每上屏一个词对每个字更新一次，`NeuralRanker.learn` + 采样 softmax，写回 `getFilesDir()/pinyin.model`）。新架构下绑定权重意味着没有便宜的输出头可单独更新，所以**改成只做推理**，在线学习全部交给现有的几本账：应用内词频（权重 1.2）、纠错账本（2.0）、否定惩罚、词对账本（联想）、用户词条（8.0）。

---

## 4. 候选打分（现状，重构时不要动的部分）

`engine/src/main/java/com/dsh/pinyin/engine/ImeEngine.java` 第 663 行一带：

```
分 = 1.0 × log(词频)
   + 0.5 × 模型分          ← 模型只在这里起作用
   + 1.2 × 应用偏好
   + 8.0 × 用户词条
   + 1.5 × 拼错救回
   + 2.0 × (纠错加成 + 否定惩罚)
   + log(匹配质量)
```

**模型不产生候选**，只在解码器给出的候选集合里做 log-softmax 归一化后排序。所以"纠错"的主要战场在**候选生成**（容错预算 1 次、邻键替换、半截缩写），不在排序。

---

## 5. 关键代码位置

| 文件 | 作用 |
|---|---|
| `engine/.../ModelConfig.java` | 模型形状：`CHARS=7000` `EMBED=192` `HIDDEN=448` `WINDOW=6` `INPUT=1152` `UNKNOWN=6999` |
| `engine/.../NeuralRanker.java` | 推理与**在线训练**：`embed`/`outVec`/`w1`/`b1`；`context()` = `tanh(W1·x+b1)`；`score(tok)` = `dot(outVec[tok], h)`；`learn()` = 采样 softmax |
| `engine/.../ModelSerializer.java` | 模型文件格式：magic `PYM1`、**version 5 = float32**（注释写着 3 及以前是 int8，"那个体积是用不着的"） |
| `engine/.../SentenceDecoder.java` | 整句解码：`BEAM=8`、`MAX_SEGMENT=6`、`WORD_LIMIT=60`；**缓存 key 是整个输入串** |
| `engine/.../LearningStore.java` | 几本账；纠错 key = `contextKey(precedingText, pinyin)` = **上屏文本尾 2 字 + 整串拼音**（`CONTEXT_CHARS=2`） |
| `engine/.../ImeEngine.java` | `commit(input, word)` 的 `input` 是**触发这次选择的整串拼音**（纠错表按它索引） |
| `tools/dict/build_corpus.py` | 语料构建（**已改**，见 §6） |
| `tools/dict/pretrain.py` | 预训练（**待重写**）：token 级 LM、语料 564,080 句 / 3192 万 token、长度 6 滑窗 |
| `app/.../PinyinInputMethod.java` | Android 层，候选栏与上屏 |

**模型文件现状**：`app/src/main/assets/pinyin.model` = 19,986,194 字节（`PYM1` v5，tokenCount 7000，负载 4,996,544 个 float32 = **4,996,544 ≈ 5.0M 参数**）。

---

## 6. 进度

### ① 标点归一成空格并重跑训练语料 —— **已完成**

改动：`tools/dict/build_corpus.py` 五处（常量区、`keep()` 放行边界标点、`scrub()` 末尾 translate 成空格、`split_sentences()` 重写、`main()` 写出段丢弃越界行）。

| 指标 | 旧 | 最终 |
|---|---|---|
| 行数 | 564,080 | **1,337,350** |
| 字数 | 31,921,136 | **32,416,372**（85,397,926 字节 / 81.4 MB） |
| 句长 最短/中位/p90/最长 | 6/59/84/146 | **15/23/34/50** |
| 15~50 之外 | 87.12% | **0（0.000%）** |
| 残留 `，。！？；：、…,.!?;:` | 1,498,909 | **0** |
| Tatoeba | — | 15,283 句 / 289,692 字 |

丢弃比例（分母 = 进入切句的净字数）：规则"无边界超长段" 0.99%、"收句越界" 0.77%、"末尾累计不足 15 字" 2.51%。

产物：`tools/dict/data/corpus-mixed.txt`（新）、`corpus-mixed.before.txt`（旧备份）、`tools/dict/.probe/split-report.md`（报告，含三档对照）。均未 commit。

### ② 分句与上下文窗口装配 —— **已完成**

做法：**数值只在 Java 侧写一份**，Python 从 Java 源码解析（项目既有的防漂移做法，见 `pretrain.py` 的 `read_config()` 从 `ModelConfig.java` 读参数，那里的注释解释了为什么）。

要新增：
- `engine/src/main/java/com/dsh/pinyin/engine/SentenceRules.java`
  - `public static final int MIN_LEN = 15;`
  - `public static final int MAX_LEN = 50;`
  - `public static final String BOUNDARY = "，。！？；：、…,.!?;:";`
  - `public static List<String> split(String text)` —— 规则与 `build_corpus.py` 的 `split_sentences()` 逐条一致；`\n` 与文本末尾等价于"输入单元结束"
  - `public static List<String> recent(String text, int maxSentences)` —— 取最后 ≤3 句，顺序不变；这就是模型要看的窗口
- `engine/src/test/java/com/dsh/pinyin/engine/SentenceRulesTest.java`
- `build_corpus.py` 的 `MIN_LEN`/`MAX_LEN`/`BOUNDARY` 改成从 `SentenceRules.java` 解析，解析失败当场 `SystemExit`

**验收结果（都已实测）**：

- 重跑 `build_corpus.py`，`corpus-mixed.txt` 的 SHA-256 与改前**完全相同**：
  `131DC278ABD472745A5944DA56A1E733983A58C0384EDE45EDE878B49F3B7E34`
  （1,337,350 行 / 85,397,926 字节 / 32,416,372 字 / 32,416,372 字符）。
  这条证明 Java 的 `split()` 与 Python 的 `split_sentences()` 行为一致。
- `gradle :engine:test` **BUILD SUCCESSFUL**；新增 `SentenceRulesTest` **11 项全过**（0 失败 0 错误 0 跳过）：
  窗口上下限常量 / 没有边界又超过上限的整段丢掉 / 边界字符集与语料侧一致 / 累计到十五字时边界就断开 /
  末尾不足十五字丢掉恰好十五字收下 / 恰好五十字保留五十一字丢掉 / recent 取最后三句且顺序不变 /
  累计不到十五字时边界不断开 / 换行与空格都算边界也是输入单元的结束 / recent 的边界情形 / 行尾只终止累计不降低门槛。
- Python 侧从 `SentenceRules.java` 解析出的常量核对无误：`MIN_LEN 15`、`MAX_LEN 50`、`BOUNDARY` 14 个字符
  （`! , . : ; ? … 、 。 ！ ， ： ； ？`）。

**跑测试的环境**（`build.ps1` 之外单独跑 gradle 时要自己设）：
`JAVA_HOME=<项目>\tools-cache\jdk17`、`GRADLE_USER_HOME=<项目>\tools-cache\gradle-home`、
gradle 在 `tools-cache\gradle-8.7\bin\gradle.bat`，用 `-p <项目根>`。不设 `JAVA_HOME` 会报 "no 'java' command"。

### ③ 注意力模型训练脚本 + 重训 —— 待做

重写 `tools/dict/pretrain.py`（或另起一个），输出格式与 `ModelSerializer.java` 对齐（要升版本号）。

**待用户拍板的岔口**：训练样本的窗口是「**同一篇文档里连续的 1~3 句**」还是「随机抽 1~3 句拼起来」？前者才是真实上下文，但现在 `corpus-mixed.txt` 一行一句平铺，**文档边界已丢**。要前者的话得让 `build_corpus.py` 在行尾多写一个来源标记 —— 那会改语料格式，需要用户点头。**不要擅自决定。**

### ④ 推理端改成 KV 缓存 + 增量解码 —— 待做

- `NeuralRanker` → 注意力前向 + 按句 KV 缓存；
- 解码器不再每次从头跑整串 beam，改成**保留前缀状态、只扩新增音节**（注意：追加字母会改变前面的切分，比如 `xian` 是 `xi'an`，再加 `g` 变成 `xiang`；能安全保留的是「离新字母至少 6 个字母远」的那一段）；
- 验收：拿 `decoder-profile-report` 的同一组输入量前后每键前向次数与耗时。

### ⑤ 端到端验收与出包 —— 待做

排序质量 / 短输入候选 / 常用词序等报告前后对比；真机一次输入的耗时；出包。

---

## 7. 已经踩过的坑（别踩第二次）

1. **"行尾没有边界" ≠ "这段没法确认是不是一句"。**
   句末标点被换成空格之后，正常收尾也会显得"末尾没有边界"。据此丢掉末尾那段，结果把 Tatoeba 打死（89,100 行只剩 2,926 句）。行尾**就是**分界点。
2. **`MIN_LEN` 管的是"小于 15 字的不被当成一句"，不是"边界算不算数"。**
   我一度把它理解成"边界不算数、继续说"，据此把末尾那段的下限去掉并重跑（语料变成 1,440,636 行 / Tatoeba 79,221 句）——**这是错的，已回退**。两种读法的差别只在末尾那段：中途那条两种读法一致。
3. **别让子代理写规格。** 它不知道对话里已经澄清过什么，会把理解偏差写成实现。

---

## 8. 环境与纪律

- 构建：`cd C:\apps\dsh_workspace\pinyin-ime; powershell -NoProfile -File tools\build.ps1`（含 `:app:testDebugUnitTest` + `assembleRelease`；产物在 `dist\pinyin-ime-<版本>-release.apk`）。工具链走 `tools-cache` 目录联接（JDK17 + Gradle 8.7 + SDK platform-34）。
- 测试：内核 `engine/` + Android 层 `app/`，共约 370 项。
- 语料源文件都在本地，`build_corpus.py` 不需要网络，跑一次约 60 秒。
- **本轮改动全部未 commit**：`tools/dict/build_corpus.py`、`tools/dict/data/corpus-mixed.txt`（语料在 `.gitignore` 里）、以及下面这条。
- **另有一个无关的未提交改动**：`app/src/main/java/com/dsh/pinyinime/PinyinInputMethod.java` —— 候选条滚动位置在输入/退格时归零（用户报的输入体验问题）。已编译、180 项 Android 测试全过、APK 已产出（`dist/pinyin-ime-1.0.77-release.apk`，19117.8 KB）。用户已确认**保留**"滑动候选条即进编辑模式"这个行为，不要取消。
