# 开发进度与注意事项

这份文档记两件事：**做到哪儿了**、**有哪些坑不能再踩**。

`README.md` 是设计文档（每一块为什么这么做、数据是多少）；这份是进度和工程纪律，
是接着干活的入口。写的时候刻意只写能对得上的事实 —— 数字都是跑出来的，坑都是踩过的。

---

## 一、一页速览

| | |
|---|---|
| 仓库 | `C:\apps\dsh_workspace\pinyin-ime` |
| 模块 | `:engine` 纯 Java（切分、词库、模型、学习）／`:app` Android 外壳（键盘、面板、输入法服务） |
| 构建 | `powershell -File tools\build.ps1`（跑 `:engine:test`、`:app:testDebugUnitTest`，再打 release 包） |
| 只编译不打测试 | `powershell -File tools\build.ps1 -SkipTest` |
| 连词库一起重建 | `powershell -File tools\build.ps1 -RegenDict` |
| 当前版本 | **1.0.94**（`versionCode 95`） |
| 测试 | **438 个**（engine 193 + Android 层 245），全绿 |
| 产物 | `dist\pinyin-ime-<版本>-release.apk`，每版都复制一份到 `X:\apks` |
| 设计文档 | `README.md` |
| 最新提交 | 见 `git log -1`，tag 跟版本号同名 |

装到手机（同一个 keystore，可以直接覆盖安装）：

```
adb install -r X:\apks\pinyin-ime-1.0.83-release.apk
```

---

## 二、进度：1.0.55 之后的版本

1.0.55 之前的历史看 git log；这一段是本次连续开发的全部内容，每一版都对应一个 tag。

| 版本 | 做了什么 | 提交 |
|---|---|---|
| 1.0.55 | 界面改版：底排键位（空白键、逗号键兼上滑开数字页）、h/x 下滑、修饰键长按标识移到右上角、候选条左右键与修饰键联动 | `32b6cd8` |
| 1.0.56 | 内容替换：光标面板入口 + 键盘上方浮层两个输入框，粘贴挪到顶栏 | `6626d35` |
| 1.0.57 | 替换改成**只在选区内**做（不预填查找框）；光标面板删除键换成撤回、上滑重做 | `533f9d9` |
| 1.0.58 | 修：替换浮层开着时退格退不动已输入的拼音 | `97c928c` |
| 1.0.59 | 查找框内部右边加匹配数量 | `5a41e86` |
| 1.0.60 | 修：撤回键在很多输入框里没反应（改成**先发 Ctrl+Z**） | `b1de0b8` |
| 1.0.61 | 默认词序：常用字档位加成（不动词库） | `34c318a` |
| 1.0.62 | 完整音节时精确同音字排在前缀字前面 | `7615f8c` |
| 1.0.63 | 拼出来的候选不占候选栏第一屏；长输入解码提速一半 | `9bfe7e7` + `d210fd9`（tag 打在后者上） |
| 1.0.64 | 三段及以上的组合必须含词库真词；没有精确答案时也限制拼出来的候选 | `360e216` |
| 1.0.65 | 四字以内的组合必须**完全由词库的词**拼成 | `5cabb09` |
| 1.0.66 | 剪贴板收藏：长按菜单（收藏/编辑/置顶）+ 收藏视图 + 标题栏切换 | `fa2b5fa` |
| 1.0.67 | 收藏按钮挪到复制左边；候选底色之间留缝；浮层输入框自绘光标 | `cd97ae3` |
| 1.0.68 | 剪贴板编辑改成独立界面（浮层里自绘的光标点不了） | `50f1e55` |
| 1.0.69 | **修 1.0.67 引入的 bug**：候选底色把候选自己的左右留白也改掉了 | `29f4a32` |
| 1.0.70 | 键盘多点触控（按 pointerId 跟踪、按按下顺序出字）；横屏两端各留一个导航栏厚度 | `1bcb78c` |
| 1.0.71 | 修自建词条的拼音 bug（多音字被记到错误拼音下）；横屏去掉修饰键排 + 行距减半；按键文字改成真正的垂直居中 | 见 git log |
| 1.0.72 | 候选条滑动按方向决定光标位置；横屏改成量窗口在屏幕里的实际位置反算内缩（上一版的窗口 flag 其实没写）；崩溃日志记录/查看/导出 | `25e8840` |
| 1.0.73 | **修 1.0.72 引入的 bug**：候选条滑动的跟踪挂错了地方（setOnTouchListener 收不到 DOWN），两个方向全失效；改挂 dispatchTouchEvent | 见 git log |
| 1.0.74 | 候选词长按移除：自造词删除，词库词还原默认词频（清学习痕迹并同步减总数） | 见 git log |
| 1.0.75 | **修真机崩溃**：落盘线程遍历词库/账本/槽位表/剪贴板时被主线程改动，抛 `ConcurrentModificationException`（1.0.73 就在） | 见 git log |
| 1.0.76 | 在 Genymotion 上逐项实测此前没验过的界面行为（键盘 / 候选条 / 横屏 / 光标面板与替换 / 剪贴板 / 崩溃日志），并把点击热区与可见范围对照了一遍。**本轮没有发现需要修的代码问题**，改动只有版本号与文档 | 见 git log |
| 1.0.77 | **重定自造词库的生成口径**：单字不进（下限 2 字）、连续打满 3 次才生效（前两次只计数）、一次上屏的整串自己算一个候选（这条路原来是断的）、拼接路径挡掉「报单报单」这类重复串；上限收到 10 字；设置页把"自造词"和"应用内最常打的词"标清楚 | 见 git log |
| 1.0.78 | **语言模型换成按句滑动的 1 层注意力**：参数量 5.0M → 1.98M（嵌入与输出绑定共用一份），上下文从"固定 6 个字"换成"最多 3 句、按句滑动"；语料按停顿标点归一重切并按文档打标记；推理端换成父子链 K/V 缓存；**在线训练整个砍掉**，模型改为只读 | 见 git log |
| 1.0.79 | 修：自造词的拼接窗口只有 8 秒，用户在候选里找词稍慢就攒不出词（用户报 `shawany` 反复打也出不来「啥玩意」）；同版换上 40 万步训练的模型 —— 结论是**训练量不是瓶颈**，所有指标与 2 万步版一字不差 | `52b8c95` |
| 1.0.80 | **自造词的聚合口径改成「一次输入」**：从拼音打完开始选，一直选到这串拼音被消耗完，中间选中的内容按顺序合起来才是一个词；跨输入的绝不拼。同一个探针从"打 6 轮落下 20 条（大量跨轮垃圾）"变成 **1 条** | `f2232aa` |
| 1.0.81 | **排序改成一套统一积分**：每个词的分 = 基础词频 + 用出来的分，内置词和用户词同一个式子。用户词出生 10 万（高于 99% 的内置词），每上屏一次加 5000，久不用的按 3/7/30 天分档惰性递减且只减用出来的那份；删掉原来那笔 `W_USER = 8.0` 的布尔加成。用户报的"打了个 shawany 之后「啥」就被永久挤到后面"由此解决 —— 现在它被选十几次就自己挣回第一 | `98c0a2f` |
| 1.0.82 | **修词库对单字多音的处理**：以前一个字的**所有**读音共用同一个词频（词频表记的是整个字的总频次），于是冷门读法拿到了和常用音一样高的分 —— 打 `zhe` 时「乙」排第 5（`乙[zhe2]` 是它当"笔画名"的读法）。改成按现代汉语频率词典给每个读音分别定分（「呵」ā(392)/hē(64)、「泊」pō(26)/bó(11)），主音仍拿全分，所以每个字的最高频次一个没变、模型不受影响。另外补了一把"四种打法"的尺子 | `291ccd3` |
| 1.0.83 | **更正一条错误结论**：早先报告里写的"模型在候选排序上是负贡献"是坏尺子量出来的。那把尺子用 `setPreviousWord` 喂上下文，而该方法只设了"上一个词"（联想用的），**没设模型真正读的已上屏文本**，所以"有上下文 / 无上下文"两栏模型都没看见上文。接上之后按用户指出的口径另起一把尺子（同拼音多答案：`yijing` 在不同上文下该是「已经」「意境」「一经」）：纯词频 43.7% / 26.8% → 模型 52.5% / **35.6%**，两个口径都是 +8.8 个点 | `81b4c94` |

> 说明：1.0.69 那次是用户当场报的紧急修复，改完直接修、验证、出包，
> **没有建计划树节点**（别的版本都有）。这里补记，免得以后翻计划树以为漏了一版。

### 1.0.94：把语言模型从 1 层加到 3 层

用户连问两次「2M 的模型能写故事，你训练的连句子连续性都做不到」，逼出这件事。

- **形状**：`ModelConfig.LAYERS` 1 → 3，参数量 3,432,416 → **4,472,416**，
  模型文件 13,729,682 → 17,889,682 字节，APK 13.4MB → 17.6MB。
- **两侧同步改**：`pretrain.py` 每层参数按层号后缀注册（`Wq0/Wk0/…`），
  导出顺序由 `weight_order(layers)` 生成；`ModelSerializer` 升到 **v8**；
  `NeuralRanker` 的 `Context` 从一组 K/V 变成每层一组，并新增 `layerOut`
  （每层输出，供上一层用）。**两侧数值对齐验证过：同一检查点、同一段上文，
  Java 与 PyTorch 的 20 个 logits 差在 1e-7 量级。**
- **训练**：40,000 步 / batch 64，验证损失 **3.0826 → 2.7482**（困惑度 21.6 → 15.6）。
- **质变**：句子连贯性第一次有了区分度 —— 三个通顺句子（-4.2 ~ -5.1）全部高于
  三个同音垃圾串（-5.8 ~ -7.1）。1 层时代这个关系是**反的**，当时的
  "模型判不了句子"结论是形状造成的，不是方向错了。
- **代价**：8 音节输入 53.8ms → **95.0ms**（BEAM 8→4 之后，候选质量指标一个没掉）。
  滑窗重算实测 **86ms**，每 23~50 字一次，范围恒定为三句。
- **撤回的一个改动**：把 `scoreWord` 改成逐字条件打分（条件概率上更严格）导致
  候选池 200 个词各开一条链、每字一次三层前向，单次输入 130ms → 400ms，
  已回滚，理由写在 `ImeEngine.scoreWord` 的注释里。

---

## 三、注意事项

### 3.1 词库和模型：有几个地方碰不得

- **不要改词库里单字的 `freq`。** `Vocabulary.build` 按单字词频排序决定模型词表的
  槽位顺序，而 `pinyin.model` 里存着 `vocabHash` —— 改一个单字分，模型**直接拒绝
  加载**（不是静默出错，是加载失败）。所有排序相关的活都只能在 `ImeEngine` 的
  评分和分层里做，词库一个字节都别动。
- **词库条目质量这一轮没有清理。** 55299 条多字条目里 **36.8%** 是从 rime 词频表
  补录的，抽样确实混着「回复日期」「题主」这类不是词的东西，但同一批里还有
  「的时候」「都是」「自己」这种词典漏收的口语高频词（词频前 300 名里占 41 条）。
  现有数据没有可靠信号能把"口语词"和"语料噪声"分开，按来源一刀砍掉的是口语词
  不是噪声，所以**没动**。
- **改词库要连模型一起重建**（`-RegenDict`），两者是绑定的。

### 3.2 什么信号可靠，什么不可靠

- **模型判断不了"这几个字是不是一个词"。** 实测逐字平均对数概率：
  「富国亚」-7.80、「副歌呀」-7.93，而真词「浮华」-11.58、「腐化」-13.40 ——
  **垃圾分更高**。这个 5M 字级模型学到的是"哪些字常见"，语料里没有成词这个监督
  信号。候选集合内 softmax 那一项也救不了：它只表达这一小撮候选里的相对次序，
  换个输入就不可比，设不了绝对阈值。
  **所以"限制成自然语言"这件事只能靠结构判据**（每一段是词还是字 + 词库），
  别再往"用模型分设门槛"上使劲。
- **结构判据是可靠的**：组合候选的每一段在拼接那一刻就知道对应的是词还是单字
  （`Chain.wordParts`）。**不能在事后拿整串汉字去查词库** ——「复古啊」能切出
  "复古"来，可它是 `fu`+`gu`+`a` 三段各自选字凑的，跟"复古"这个词没有关系。
- **分数只能表达"多可信"，表达不了"这是不是一类东西"。** 拼出来的候选那批垃圾
  （-5.99 ~ -9.17）和真词（-2.33）差得不多，靠罚分永远分不开 —— 分层才是对的
  做法（用户教过的 > 打完的 > 拼出来的 > 猜出来的）。
- **建词条要用"用户实际敲的拼音"，不能拿字反推读音。** 词库里多音字的"最常用
  读音"经常不是用户打的那个：`canonicalPinyin("单")` 返回 **shan**（词库里 shan
  那条词频更高），于是用户打 `bao`+`dan` 造出来的「报单」被记到 `bao'shan` 下面，
  打 baodan 永远出不来，反而打 baoshan 会冒出来。改成从"上屏时选中的那个候选"
  取拼音（`ImeEngine.selectedPinyinOf`，见 1.0.71）。凡是"从汉字反推读音"的地方
  都要留这个心眼。

### 3.3 构建与环境

- **不要并发跑两个 gradle**：会锁住 `engine/build/test-results/test/binary/output.bin`，
  构建以 "Unable to delete directory" 失败。真卡住了就杀掉残留的 `jdk17` java 进程再串行重跑。
- **`--rerun-tasks` 才是真的全量重跑。** 有一次看日志写着 `:engine:test FROM-CACHE`、
  结果目录里只剩 3 个 XML（早先按 `--tests` 过滤跑的报告测试残留），
  也就是全量测试其实没在最终代码上跑过。**发布前认准 `--rerun-tasks`。**
- **PowerShell 的 `Set-Content -Encoding UTF8` 会写 BOM**，javac 会报
  `illegal character: '\ufeff'`。写文件用
  `[System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding($false)))`，
  而且**路径要给绝对路径**（PowerShell 的 `cd` 不影响 .NET 的当前目录）。
- **PowerShell 里没有 `grep`**，用 `Select-String`；中文输出先
  `[Console]::OutputEncoding = [System.Text.Encoding]::UTF8`，否则全是乱码。
- **`git add -A` 会把临时文件一起提交。** 有一次临时写的 `commit-msg.txt` 被提交
  进去了，事后 `git rm --cached` + `--amend` 才弄干净。用
  `git add <具体文件列表>` 更稳。
- 提交信息用**中文一行主题 + 详细正文**：正文写清根因、改法、数据，以及
  "哪条测试在坏代码下会红"。

### 3.4 Android 输入法环境的两条硬限制

这两条一起决定了"输入框该放哪儿"，不是样式问题，绕不过去：

1. **输入法窗口是 `FLAG_NOT_FOCUSABLE` 的**，里面的 View **永远拿不到真焦点**。
2. 窗口里的 `EditText` 为了不变成输入目标，必须 `setInputType(TYPE_NULL)` +
   `setKeyListener(null)`（否则系统会把输入法自己的输入框当成输入目标，
   和输入法本身绕成一个圈）。而这让 `isTextEditable()` 为假。

后果：**系统不可能在输入法窗口里画光标**（系统画光标要求"可编辑**且**有焦点"）。
自己画一条能显示，但**做不出"点哪改哪"** —— 所以：

- **需要点击定位/选中/粘贴的编辑 → 用独立 Activity**（剪贴板编辑就是这样，
  见 `ClipboardEditActivity`；同进程回传，`startActivity` 要带
  `FLAG_ACTIVITY_NEW_TASK`，调用方是服务不是 Activity）。
- **只输几个字、不需要点回中间的 → 留在浮层**（内容替换的两个框，
  自绘光标见 `PopupEditText`）。

### 3.5 绘制：`InsetDrawable` 会把 inset 报成 View 的 padding

**这是 1.0.67 出的事故，务必记住。** `InsetDrawable.getPadding()` 返回 true 且等于
自己的 inset，而 `View.setBackground()` **恰好拿这个值去覆盖 View 自己的 padding**。
于是候选左右各 14px 的留白被压成 3dp（6px），字几乎贴着色块边 ——
用户看到的"底色宽度和字间距全没了"就是这个，一条改动干的两件事。

要"收窄背景但不影响排版"，得让 drawable **不报告 padding**
（下面这个是 `PinyinInputMethod` 里的嵌套类）：

```java
static final class CandidateHighlightDrawable extends InsetDrawable {
    @Override public boolean getPadding(Rect padding) {
        padding.set(0, 0, 0, 0);
        return false;
    }
}
```

### 3.6 验证纪律：我在这里犯过的错（每次都要往下加一条）

写下来是因为**这比写错代码更糟**：

1. 1.0.67 那版的说明里写了"View 的 padding、宽度和点击范围一点没动" —— **是错的**，
   偏偏就是被动掉了。
2. 同一版还写了"把候选栏渲染成位图去数像素" —— **当时根本没做**。那条测试只断言了
   `drawable` 自己的 `getPadding` 是 6/6，**而那个值正是会覆盖 padding 的元凶** ——
   等于把 bug 当成正确行为钉在了测试里。
3. 1.0.70 那版的记录里写了"横屏给输入法窗口加了 `FLAG_LAYOUT_IN_SCREEN` /
   `FLAG_LAYOUT_NO_LIMITS`" —— **那段代码在仓库里根本不存在**（`grep FLAG_LAYOUT`
   一无所获）。用户真机反馈"横屏还是没占满"时，原因不是"系统不配合"，而是那一步
   压根没写。1.0.72 才真的加上，并且为了不再依赖"系统会不会配合"，改用
   **量出窗口在屏幕里的实际位置再反算内缩**的办法。

三次都是同一个毛病：**写下了"我打算做/我以为做了"的事，而不是"我验证过的"事。**
所以下面这几条不是建议，是硬规矩。

**第四条是另一种病：测试全绿，功能全废。** 1.0.72 的候选条滑动改成了按方向定位，
测试写了、跑通了、三条行为断言全绿 —— 可用户装上之后反馈"两个方向都没用"。根因是
跟踪挂在了 `setOnTouchListener` 上，而 `HorizontalScrollView` 的子 View（候选项就是
可点击的 `TextView`）会消费 `ACTION_DOWN`，ViewGroup 只有"没有任何子 View 消费"时
才会把事件交给自己的 OnTouchListener。**把实现改回旧写法，那三条断言在 Robolectric
里照样全绿** —— 模拟环境的事件分发和真机不一样，消费了 DOWN 之后事件仍然落到了
OnTouchListener 上。

结论：**当一个 bug 的真实机制在模拟环境里复现不出来时，就直接断言那个结构事实**，
别指望行为断言。现在候选条多了这一条：

```java
assertTrue("候选条该自己覆写 dispatchTouchEvent 来跟踪滑动，不能靠 OnTouchListener",
        scroll.getClass() != android.widget.HorizontalScrollView.class);
```

改回旧写法它立刻红（实测过）。这不优雅，但它守住的是一个**行为断言守不住的真机差异**。

**第五条（1.0.75 这一版，性质最接近第 1~3 条）：把"打算怎么做"当成"已经做完"提交了。**
排查这次崩溃时，我一度想给 `NeuralRanker.learn` 和 `ModelSerializer.save` 加互斥，
后来决定不加（理由见 §3.9）—— 但提交给任务树的那条结果里，写的是"已给 learn 加
synchronized、save 里包了一层 synchronized (model)"。**那两处代码从头到尾没动过。**
结果节点提交后就锁定、改不回来，只能在目标的结果里更正。

和前三条完全一样：写下的是脑子里的方案，不是键盘上发生的事。防这种错只有一个办法 ——
**写结果之前回去 `git diff` 看一眼到底改了什么**，别凭记忆写。

由此定下的规矩：

- **提交结果前先看 `git diff`。** 结果里提到的每一处代码改动，都要在 diff 里找得到。
- **断言要落在"用户看到的东西"上，不是"我设进去的值"上。** 要断言候选 View 的
  `getPaddingLeft/Right`，不是断言背景 drawable 的 inset。
- **没做过的验证不许写进说明。** 渲染过就说渲染过（并给出图片路径），没渲染就不要提。
  现在候选底色那两条测试是真的：
  - `候选的底色不许改掉候选自己的留白`：直接断言候选 View 的四个 padding；
  - `候选底色的实际渲染有缝且留白不变`：measure / layout / draw 到 Bitmap、在最上面
    一行逐像素数色块边界（三个相邻色块应出现 6 次边界），并把图写到
    `app/build/candidate-highlight.png` 供人直接打开看。
- **模拟环境测不出来的真机差异，要另想办法守住**（钉结构、或者写进"必须真机确认"的
  遗留清单），并且在汇报里**明确说这条没在真机上验过**。

### 3.7 语言与测试基础设施的小坑

- **`"#".split("#")` 返回的是长度 0 的数组**（整串都是分隔符、尾部空串又被去掉），
  取 `[0]` 直接越界。处理注释行用 `indexOf('#')`。
- **Java 字符串里别混进 ASCII 双引号**（想写中文引号时尤其容易），会截断字符串。
- **基准测试先 `engine.decoder().invalidate()`**：解码器只缓存最后一次输入，
  不先失效就重复测同一串，第二遍起全程命中缓存，耗时会量成实际值的 1/5。
  第一版耗时报告就是这么被带偏的。
- **报告类测试不写死断言**（命中率是模型质量的函数，写死数字只会在每次重训后变红），
  只钉"样本够不够""有没有整个坏掉"这类硬事实，其余输出到 `engine/build/*.txt` 看趋势。

### 3.8 现成的"尺子"都在哪

改行为之前先跑一遍这些，改完再跑一遍对比 —— 这是这个项目一贯的做法：

| 尺子 | 产出 | 看什么 |
|---|---|---|
| `WordOrderReportTest` | `engine/build/word-order-report.txt` | 常见 2/3 字词全拼后真词排第几 |
| `CandidateScreenReportTest` | `candidate-screen-report.txt` | 候选栏第一屏真正摆出来的是什么 |
| `CommonCharRankTest` | `common-char-rank-report.txt` | 519 个常用字的默认排名 |
| `InputLatencyTest` | `input-latency-report.txt` | 2/3/5/8 音节逐字加长的耗时 |
| `DecoderProfileTest` | `phase-profile-report.txt`、`decoder-profile-report.txt` | 解码耗时花在哪、模型前向多少次 |
| `InputProbeTest` | `probe-report.txt` | **任意输入串**的逐条候选（来路/分段/语义分/成词覆盖率），输入写在 `engine/build/probe-inputs.txt` |
| `tools/dict/analyze_dict_quality.py` | `dict-quality-report.txt` | 词库条目来源与抽样 |
| `RankingQualityTest` | `decode-report.txt` | 整句解码质量 |

### 3.9 并发：落盘是在后台线程上，主线程随时在改同一批数据

**1.0.75 修的就是这个。** 真机崩溃日志：

```
java.util.ConcurrentModificationException
    at java.util.HashMap$HashIterator.nextNode(HashMap.java:1603)
    at com.dsh.pinyin.engine.UserDictionary.save(UserDictionary.java:223)
    at com.dsh.pinyinime.PinyinInputMethod.lambda$saveNow$5(PinyinInputMethod.java:970)
    at java.lang.Thread.run(Thread.java:1119)          // 线程名 ime-engine-save
```

`saveNow()` 把整段落盘丢给一个后台线程（为了不卡键盘），而输入法主线程在
造词、记学习账本、切应用分配槽位、往剪贴板里塞东西。后台线程遍历的正是那几个
普通 `HashMap` / `ArrayList`，主线程一改结构，迭代器下一次 `next()` 就抛。

两个要记住的点：

1. **`synchronized (engine)` 那种"看起来在互斥"的写法，如果没有写入方去拿同一把锁，
   就是一句空话。** 1.0.75 之前 `saveNow` 里确实有 `synchronized (target)`，而且注释
   写着"和在线训练互斥、避免读到改了一半的权重" —— 但 `grep synchronized` 全仓只有
   那一处，没有任何一个写入方拿过这把锁。**这条注释是假的**，1.0.75 直接把它删了。
   （删掉之后没有改成"真的锁上"：`learn` 是每次上屏都在主线程跑的，锁在模型对象上
   意味着主线程要等后台把几 MB 权重写完，那是拿键盘卡顿换一个没意义的保证 ——
   权重是一个个 float 改的，读写单个 float 是原子的，混进紧邻一两步的训练结果
   对模型没有任何影响。这个取舍写在 `saveNow` 的注释里。）
2. **写入方只有一个（输入法主线程），读出方只有落盘线程** —— 这种"一写多读"要的是
   **弱一致遍历**，不是多写方之间的原子性。所以用 `ConcurrentHashMap` /
   `CopyOnWriteArrayList`，不加锁。**别再改回 `HashMap`**：它省不了多少内存，却会让
   落盘随机炸一次，而这种现象在模拟环境里几乎复现不出来（要靠数据量大到缓冲区中途
   刷出去才会撞上）。

守住这条的是 `SaveWhileWritingTest`：构造一个"第一次被写入时就去改数据"的 `Writer`
交给 `save()` —— `save` 内部包了 `BufferedWriter`，回调被调到就说明缓冲区满过一次，
只要总输出比缓冲区大，这次调用必然发生在**遍历还没结束**的时候。改回 `HashMap`，
这条测试当场红（1.0.75 之前把四个文件还原成修复前的版本实测：引擎 4 条 + 剪贴板 2 条
共 6 条全红，堆栈和真机一样）。测试里另有一句
`assertTrue(writer.calls >= 2)`，专门防止"数据量太小、缓冲没满"导致的假绿。

---

### 3.10 在 Genymotion 上做验证：能用的办法和四个坑

模拟器序列号 `192.168.56.102:5555`（Genymobile Phone / Android 12 / API 31 / x86_64 / 570x1230）。
验机脚本 `tools/device.ps1`，子命令：`ktap / klong / kswipe`（点输入法窗口）、
`tap / long / swipe`（点应用界面）、`search`（进输入靶子）、`ink`（数候选栏墨量）、
`boxtxt`（读输入框文字）、`shot`、`rot`、`key`、`text`、`status`。坐标一律用设备物理像素。

四个必须知道的坑：

1. **`show_ime_with_hard_keyboard` 必须是 1**。Genymotion 模拟了硬件键盘，而系统这条设置
   默认是 0，意思就是"有硬件键盘时不弹软键盘"。表现很有迷惑性：`dumpsys input_method`
   里 `mInputShown=true`、`mCurMethodId` 也对，但屏幕上根本没有键盘，输入法窗口
   `mViewVisibility=0x8`。一条命令解决：`settings put secure show_ime_with_hard_keyboard 1`。

2. **adb 的 `input tap` 点不动输入法窗口**。Android 有意不让注入的触摸事件分发给输入法
   （防止应用伪造输入法按键），但 `input keyevent` 反而能被输入法收到。所以点键盘必须
   直接写内核输入设备：`sendevent /dev/input/event5 ...`。选 event5 的依据：它是
   "Genymotion Virtual Input"，`getevent -pl` 显示 ABS 范围 0-569 / 0-1229 正好等于屏幕
   分辨率（不用换算），且 `/dev/input/event*` 是 `crw-rw---- root input`、adb shell 用户
   属于 input 组，可写。

3. **`uiautomator dump` 拿不到输入法窗口里的任何节点**。键盘、候选栏、剪贴板面板、光标面板
   在 UI 树里全是空的，只有应用侧的控件可见。所以输入法界面只能靠截图判读，或者用像素判据
   （`ink` 数候选栏那一行的墨量；`boxtxt` 读搜索框文字）。

4. **`am start` 对已在栈顶的 Activity 只投递 intent、不触发 `onStartInput`**，输出是
   `Warning: Activity not started, intent has been delivered to currently running top-most instance.`
   要强制重建得加 `-f 0x04000000`（CLEAR_TOP）。这条直接卡住过剪贴板的验证：历史是在
   `onStartInput` 里调 `captureClipboard()` 读系统剪贴板记下来的，Activity 不重建就永远捕不到，
   看起来像"剪贴板功能坏了"。

另外三条测出来的事实，避免误判：

- **候选行的 y 会随候选内容变**（实测出现过 750/751/757/760/771），键盘也整体跟着下移。
  用记忆里的坐标会点错键。现量的办法：在 x=200~560 里找暗像素最多的那一行。
- **`input text` 不是直接写编辑器**，它注入的是按键事件、被输入法收下当拼音（所以搜索框
  看着还是空的）。要真正上屏必须点候选；在搜索框里按回车不会上屏拼音。
- **判断"系统剪贴板有没有内容"**：长按空输入框。只出 Paste 说明剪贴板空；出现
  Cut/Copy/Paste/Share 说明输入框里确实有选中的文字。

**多点触控在这台模拟器上验不了**，不是功能问题：`getevent -pl` 显示 event5 只有
`ABS_MT_POSITION_X/Y` 与 `ABS_MT_PRESSURE`，**没有 `ABS_MT_SLOT`、没有 `ABS_MT_TRACKING_ID`**，
是个单点设备。注入的第二根手指会被内核当成"按下后移动"，所以先按 1 再按 2 得到的是 1 而不是 2。
用 `settings put system pointer_location 1` 可以独立确认屏幕上只有一个触点。要验多点触控只能用真机。

---

## 四、待办与已知问题

按"用户提过、但还没解决"和"知道的限制"排：

1. **整串只打首字母的长句还是不行。** `wysdshzge` 这类输入，字格解码会给出一屏像
   「我也是的是这个」「有一定是」这样的候选。原因和信息量少 + 模型只会挑常见字有关
   （见 3.2），和"限制成自然语言"那个问题同源。这类输入目前仍要靠逐字选。
2. **词库里那 36.8% 的补录词没有清理**（原因见 3.1）。要清就得先找到能把"口语词"
   和"语料噪声"分开的信号，目前没有。
3. **候选栏一屏实际能显示几个没有在真机上确认过。** 第一屏的规则（`SCREEN_SLOTS`）
   是按 12 位写的，如果真机上不是 12 个，这些规则的分界就要跟着调。
4. **词库里没有的四字以内短词，整串打不出来。** 这是按用户明确要求换来的
   （"4 个字以内的不在词库的不能作为候选"）：拿单字排列出来的短候选
   （「一抖」这类）一条都不进候选栏。出口是**分开打**（逐字选）或者
   **选一次就记住**（自动攒成词条，下次整串直接出来）。
5. **打开剪贴板编辑界面时输入法会先收起来**（新界面抢焦点），关掉之后要重新点一下
   输入框。这是独立界面的固有代价（见 3.4），别的输入法也这样。
6. **光标粗细（2dp）和闪烁节奏（500ms）是写死的**，不跟随系统主题 ——
   只影响替换浮层那两个框。
7. **横屏按键对称性已在 Genymotion 上确认**（1.0.76 实测）。横屏 1230x570、导航栏在右侧宽 70：
   按键区横跨 x=71..1092，左留白 71、右留白 68，两端对称且都约等于一个导航栏厚度；键盘背景
   从 x=0 铺到 x=1160（导航栏左缘），没有哪一侧留空。修饰键排在横屏不显示、行距从竖屏的
   15px 收到 6px，也都与 1.0.71 的设计一致。
8. **崩溃日志已经就位，等用户导出。** 输入法崩溃会被系统自动拉起，用户看到的是
   "闪一下又好了"；现在每次崩溃都会留下一条记录（含版本、机型、屏幕、完整堆栈），
   设置页可以导出成文本。下次拿到崩溃日志就能直接定位，不用再靠猜。

---

## 五、常用命令

```powershell
# 全量测试 + 打 release 包 + 落到 dist\
powershell -File tools\build.ps1

# 只跑引擎侧（快）
# 工具链的宿主在工作区根（不在任何项目目录里），各项目的 tools-cache 是指向它的目录联接
$cache='C:\apps\dsh_workspace\tools-cache'
$env:JAVA_HOME="$cache\jdk17"; $env:ANDROID_HOME="$cache\android-sdk"
$env:GRADLE_USER_HOME="$cache\gradle-home"
& "$cache\gradle-8.7\bin\gradle.bat" -p . --no-daemon --console=plain :engine:test

# 发布前：确认是真的全量重跑
& "$cache\gradle-8.7\bin\gradle.bat" -p . --no-daemon --console=plain `
    :engine:test :app:testDebugUnitTest --rerun-tasks

# 看任意输入串的候选长什么样（先把拼音写进 engine/build/probe-inputs.txt）
& "$cache\gradle-8.7\bin\gradle.bat" -p . --no-daemon --console=plain `
    :engine:test --tests "*InputProbeTest*"

# 出包之后
Copy-Item dist\pinyin-ime-<版本>-release.apk X:\apks\ -Force

# 在 Genymotion 上验输入法（模拟器先跑起来，并设好软键盘开关）
#   adb shell settings put secure show_ime_with_hard_keyboard 1
# 坑与用法见 §3.10：点键盘必须 ktap（input tap 到不了输入法窗口）
powershell -File tools\device.ps1 status       # 设备、默认输入法、软键盘开关
powershell -File tools\device.ps1 search       # 打开设置搜索页当输入靶子
powershell -File tools\device.ps1 ktap 31 830  # 点 q 键
powershell -File tools\device.ps1 ink          # 数候选栏墨量，判断键盘有没有被点动
powershell -File tools\device.ps1 shot "$env:TEMP\pinyin-ime\x.png"
adb install -r X:\apks\pinyin-ime-<版本>-release.apk
```
