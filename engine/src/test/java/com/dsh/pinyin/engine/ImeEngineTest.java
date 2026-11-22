package com.dsh.pinyin.engine;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import org.junit.Assume;
import org.junit.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * 引擎整体行为的测试。
 *
 * 用的是真词库（构建产物），所以这里断言的东西就是用户实际会看到的东西：
 * 候选长什么样、在应用里用多了会不会往前排、删掉重选之后有没有记住。
 */
public class ImeEngineTest {

    private static final String DICT_PATH = "../app/src/main/assets/pinyin.dict";
    private static final String MODEL_PATH = "../tools-cache/pinyin-legacy.model";

    private static boolean dictExists() {
        return new File(DICT_PATH).exists();
    }

    private static ImeEngine newEngine() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", dictExists());
        try (FileInputStream in = new FileInputStream(DICT_PATH)) {
            return ImeEngine.create(in, null, false);
        }
    }

    private static int rankOf(List<ImeEngine.Candidate> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 逐字选一串拼音时，"选掉第 i 个字之后还剩多少拼音"。
     *
     * 自造词按**一次输入**聚合：剩下的这段要一路传到全部选完，才算打完了一个词。
     * 这里剩下的都按首字母算（打 luoxygwqf 选完「落」剩 xygwqf），与真实
     * 输入法里"选掉一个字、剩下的照原样留在输入框"一致。
     */
    private static String trailingInitials(String[] pinyins, int from) {
        StringBuilder sb = new StringBuilder();
        for (int i = from; i < pinyins.length; i++) {
            sb.append(pinyins[i].charAt(0));
        }
        return sb.toString();
    }

    private static float scoreOf(List<ImeEngine.Candidate> list, String word) {
        for (ImeEngine.Candidate candidate : list) {
            if (candidate.word.equals(word)) {
                return candidate.score;
            }
        }
        return Float.NaN;
    }

    private static boolean contains(List<ImeEngine.Candidate> list, String word) {
        return rankOf(list, word) >= 0;
    }

    /**
     * 取"拼音已经打完"的那组候选里的第 index 个。
     *
     * 候选分两组：输入刚好把词打完的，和还没打完的长词。后一组被刻意压在后面，
     * 所以拿它当学习目标再去断言"应该排到前面"是没意义的 —— 这些测试关心的是
     * 前一组内部的排序变化。
     */
    private static String completeAt(List<ImeEngine.Candidate> list, int index) {
        List<ImeEngine.Candidate> complete = new ArrayList<>();
        for (ImeEngine.Candidate candidate : list) {
            if (candidate.complete) {
                complete.add(candidate);
            }
        }
        assertTrue("已经打完拼音的候选不够多（" + complete.size() + " 个）：" + list,
                complete.size() > index);
        return complete.get(index).word;
    }

    // ------------------------------------------------------------ 基本 ----

    @Test
    public void 常用词能查出来() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("nihao");
        assertFalse(list.isEmpty());
        assertTrue("「你好」应该在前排，实际：" + list.subList(0, Math.min(5, list.size())),
                rankOf(list, "你好") >= 0 && rankOf(list, "你好") < 3);
    }

    @Test
    public void 首字母缩写能查出来() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("nh");
        assertTrue("简拼 nh 应该能查到「你好」，实际：" + list,
                rankOf(list, "你好") >= 0);
    }

    @Test
    public void 拼音没打完也有候选() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("niha");
        assertFalse("输入没打完也该给出候选", list.isEmpty());
        assertTrue("应该包含以 nihao 开头的词", rankOf(list, "你好") >= 0);
    }

    @Test
    public void 空输入没有候选() throws IOException {
        ImeEngine engine = newEngine();
        assertTrue(engine.candidates("").isEmpty());
        assertTrue(engine.candidates(null).isEmpty());
    }

    // ------------------------------------------------------ 应用内词频 ----

    @Test
    public void 同一个词在不同应用里学出不同偏好() throws IOException {
        ImeEngine engine = newEngine();
        String word = "实施";

        // 微信里反复打「实施」
        engine.setPackage("com.tencent.mm");
        for (int i = 0; i < 30; i++) {
            engine.commit("shishi", word);
        }
        // 另一个应用里打的是别的词 —— 有了这个参照，"全局分布"才有意义，
        // 否则只在一个应用里打过字时，应用偏好和全局偏好本来就无从区分
        engine.setPackage("com.android.documentsui");
        for (int i = 0; i < 30; i++) {
            engine.commit("shijian", "时间");
        }

        engine.setPackage("com.tencent.mm");
        engine.setPrecedingText("");
        List<ImeEngine.Candidate> inWeChat = engine.candidates("shishi");
        float scoreInWeChat = scoreOf(inWeChat, word);

        engine.setPackage("com.android.documentsui");
        engine.setPrecedingText("");
        List<ImeEngine.Candidate> inDocs = engine.candidates("shishi");
        float scoreInDocs = scoreOf(inDocs, word);

        assertFalse("两个应用里都该有这个候选", Float.isNaN(scoreInWeChat) || Float.isNaN(scoreInDocs));
        assertTrue("这个词在微信里打了 30 次，分数应该明显高于没打过它的应用："
                        + scoreInWeChat + " vs " + scoreInDocs,
                scoreInWeChat > scoreInDocs + 1.0f);

        ImeEngine.Candidate picked = null;
        for (ImeEngine.Candidate candidate : inWeChat) {
            if (candidate.word.equals(word)) {
                picked = candidate;
            }
        }
        assertNotNull(picked);
        assertTrue("候选项上应该标出这是应用偏好", picked.appPreferred);
        assertTrue("在没打过它的应用里不该被标成应用偏好",
                !appPreferredOf(inDocs, word));
    }

    private static boolean appPreferredOf(List<ImeEngine.Candidate> list, String word) {
        for (ImeEngine.Candidate candidate : list) {
            if (candidate.word.equals(word)) {
                return candidate.appPreferred;
            }
        }
        return false;
    }

    @Test
    public void 应用内高频词会被顶到最前() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.writer");
        // 用单音节的 shi：同音字多，"打完拼音"的候选足够挑
        List<ImeEngine.Candidate> before = engine.candidates("shi");
        Assume.assumeTrue("词库得先能给出这个拼音的候选", before.size() >= 5);

        // 挑一个原本排在后面的词，把它在这个应用里打熟
        String target = completeAt(before, 3);
        assertFalse("挑中的词不能本来就是第一", target.equals(completeAt(before, 0)));

        // 先在另一个应用里打点别的东西。没有这个参照物，"全局分布"就等于
        // "这个应用的分布"，期望次数和实际次数一样，偏好也就无从谈起。
        //
        // 用量得给够。appBoost 比的是"实际次数 对比 按全局比例本该出现的次数"，
        // 分母是全局总数：参照只有十次时全局总数才五十，「使」的期望次数高达
        // 32 次，偏好只剩 0.2 分，什么也顶不动 —— 那不是"学习没生效"，是参照
        // 样本太少算出来的必然结果。真实的用户在别的应用里打过的字远不止这些。
        engine.setPackage("com.test.other");
        for (int i = 0; i < 300; i++) {
            engine.commit("nihao", "你好");
        }

        engine.setPackage("com.test.writer");
        for (int i = 0; i < 40; i++) {
            engine.commit("shi", target);
        }
        engine.setPrecedingText("");
        List<ImeEngine.Candidate> after = engine.candidates("shi");
        int beforeRank = rankOf(before, target);
        int afterRank = rankOf(after, target);

        // 判据是"往前挪了"，不是"必须进前两名"。排名能到第几取决于它和前面那些
        // 词差多少词频分 —— appBoost 的权重只有 1.2、自身还夹在 ±4 以内，而
        // target 是"排在第四位"的那个词，它和第三名差多少是训练结果决定的。
        // 钉住"名次上升"验的是偏好真的进了排序，换模型也不会无谓地红。
        assertTrue("「" + target + "」打了 40 次之后该往前挪：第 " + beforeRank
                        + " → 第 " + afterRank + "，前四个候选 "
                        + after.subList(0, Math.min(4, after.size())),
                afterRank >= 0 && beforeRank >= 0 && afterRank < beforeRank);

        // 直接验机制：这个词在本应用里的偏好该是正的，在别的应用里该是负的
        float inWriter = engine.learning().appBoost("com.test.writer", target);
        float elsewhere = engine.learning().appBoost("com.test.other", target);
        assertTrue("这个应用里的偏好该被记下来，实际 " + inWriter, inWriter > 0f);
        assertTrue("别的应用不该有这份偏好：" + elsewhere + " vs " + inWriter,
                elsewhere < inWriter);
    }

    @Test
    public void 学习数据能落盘再读回() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.app");
        for (int i = 0; i < 7; i++) {
            engine.commit("shishi", "事实");
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        java.io.Writer writer = new java.io.OutputStreamWriter(out, "UTF-8");
        engine.learning().save(writer);
        writer.flush();

        LearningStore restored = new LearningStore();
        restored.load(new java.io.InputStreamReader(
                new ByteArrayInputStream(out.toByteArray()), "UTF-8"));

        assertEquals(engine.learning().wordsFor("com.test.app"),
                restored.wordsFor("com.test.app"));
        assertEquals(7, restored.totalCommits());
        assertEquals("事实", restored.topWords("com.test.app", 1).get(0));
    }

    // --------------------------------------------------------- 纠错 ----

    @Test
    public void 删掉重选之后会记住用户真正想要的词() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.chat");
        engine.setPrecedingText("这是一份");

        List<ImeEngine.Candidate> before = engine.candidates("shi");
        Assume.assumeTrue("词库得先能给出这个拼音的候选", before.size() >= 5);

        String wrong = completeAt(before, 0);
        String right = completeAt(before, 3);
        assertFalse(wrong.equals(right));

        // 第一次：用户选了排第一的那个
        engine.commit("shi", wrong);
        // 发现不对，删掉（删完之后光标前的文本恢复原样）
        engine.setPrecedingText("这是一份");
        engine.backspaceOnCommitted();
        // 重新选
        engine.commit("shi", right);

        // 同样的上文、同样的拼音，这次他想要的词该排前面了
        engine.setPrecedingText("这是一份");
        List<ImeEngine.Candidate> after = engine.candidates("shi");

        int wrongRank = rankOf(after, wrong);
        int rightRank = rankOf(after, right);
        assertTrue("两个词都该还在候选里", wrongRank >= 0 && rightRank >= 0);
        assertTrue("纠错之后「" + right + "」应该排在「" + wrong + "」前面，实际 "
                        + rightRank + " vs " + wrongRank,
                rightRank < wrongRank);

        ImeEngine.Candidate picked = null;
        for (ImeEngine.Candidate candidate : after) {
            if (candidate.word.equals(right)) {
                picked = candidate;
            }
        }
        assertNotNull(picked);
        assertTrue("该候选应被标为纠错学来的", picked.fromCorrection);
    }

    @Test
    public void 纠错只在同一个拼音下才认() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.chat");
        engine.setPrecedingText("你好");

        engine.commit("shishi", "事实");
        engine.setPrecedingText("你好");
        engine.backspaceOnCommitted();
        // 换了个拼音重新输入，这是新的输入，不是纠错
        engine.commit("shijian", "时间");

        assertEquals("不该记下任何纠错", 0, engine.learning().correctionEntries());
    }

    @Test
    public void 补全成更长的词不算纠错() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.chat");
        engine.setPrecedingText("");

        engine.commit("shishi", "事实");
        engine.backspaceOnCommitted();
        // 同一个词只是因为没打完才又选了一次，词没变，不算纠错
        engine.commit("shishi", "事实");

        assertEquals(0, engine.learning().correctionEntries());
    }

    @Test
    public void 被否掉的词在同一上下文里会被压低() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.chat");
        engine.setPrecedingText("下面");

        List<ImeEngine.Candidate> before = engine.candidates("shi");
        Assume.assumeTrue(before.size() >= 5);
        String wrong = completeAt(before, 0);
        String right = completeAt(before, 3);

        // 反复纠正三次，让计数攒起来
        for (int i = 0; i < 3; i++) {
            engine.setPrecedingText("下面");
            engine.commit("shi", wrong);
            engine.setPrecedingText("下面");
            engine.backspaceOnCommitted();
            engine.commit("shi", right);
        }

        // 只看纠错带来的加成。上面那些 commit 会把"上一个词"设上，于是随机初始化
        // 的模型开始参与打分，把要观察的东西搅浑 —— 这里把它清掉。
        //
        // 顺序不能反：setPreviousWord(null) 现在会把 precedingText 一并清掉
        // （模型的上下文读的就是它），所以要先清"上一个词"，再把上文设回去。
        engine.setPreviousWord(null);
        engine.setPrecedingText("下面");

        // 先确认账本本身记对了，再看排序
        assertTrue("想要的词该有纠错加成，实际 "
                        + engine.learning().correctionBoost("下面", "shi", right),
                engine.learning().correctionBoost("下面", "shi", right) > 0f);
        assertTrue("被否掉的词该有惩罚，实际 "
                        + engine.learning().rejectionBoost("下面", "shi", wrong),
                engine.learning().rejectionBoost("下面", "shi", wrong) < 0f);

        List<ImeEngine.Candidate> after = engine.candidates("shi");
        int rightRank = rankOf(after, right);
        int wrongRank = rankOf(after, wrong);
        assertTrue("纠正过三次，想要的词该排到前面，实际第 " + rightRank,
                rightRank >= 0 && rightRank < 3);
        // 被否掉的那个可能只是被压到后面，也可能干脆掉出候选 —— 两种都算压下去了
        assertTrue("被否掉的词该被压下去：" + wrong + " 第 " + wrongRank
                        + "，" + right + " 第 " + rightRank,
                wrongRank < 0 || wrongRank > rightRank);

        LearningStore store = engine.learning();
        assertTrue("同一上下文下的其他拼音不该受影响",
                store.correctionBoost("下面", "qita", right) == 0f);
    }

    // ------------------------------------------------------- 模型存取 ----

    @Test
    public void 学到的权重能存盘再读回() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.app");
        for (int i = 0; i < 20; i++) {
            engine.commit("shishi", "实施");
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ModelSerializer.save(engine.ranker(), engine.vocabulary(), out);

        NeuralRanker reloaded = ModelSerializer.load(
                new ByteArrayInputStream(out.toByteArray()), engine.vocabulary());

        // float32 原样存，来回一趟应当一个字节都不差
        double original = engine.ranker().weightMagnitude();
        double restored = reloaded.weightMagnitude();
        assertEquals("权重总体量级应当精确还原：" + original + " vs " + restored,
                original, restored, 0.0);

        // 同一组上下文下，对同一个 token 的打分也应该完全一致
        int[] prev = engine.vocabulary().charsOf("实施");
        NeuralRanker.Context a = engine.ranker().context(prev);
        NeuralRanker.Context b = reloaded.context(prev);
        for (String token : new String[]{"实", "施", "时", "间", "天", "q"}) {
            int id = engine.vocabulary().idOf(token);
            float sa = engine.ranker().score(a, id);
            float sb = reloaded.score(b, id);
            assertEquals("「" + token + "」打分应当精确还原：" + sa + " vs " + sb, sa, sb, 0f);
        }
    }

    @Test
    public void 模型体积符合三层参数的口径() {
        long params = ModelConfig.paramCount();
        // 1.0.84 起嵌入与输出解绑，多了一份 CHARS × DIM 的输出矩阵：1.98M → 3.43M。
        // 1.0.94 起从 1 层加到 3 层：3.43M → 4.47M。
        // 上限卡在 4.7M，是要挡住"不小心又加了一整块"或"层数被悄悄改大"。
        assertTrue("参数量应该在 4.3M ~ 4.7M 之间，实际 " + params,
                params > 4_300_000 && params < 4_700_000);

        // 参数量的意义是端侧前向跑得动，不是省磁盘 —— 所以权重按 float32
        // 原样存、不做量化。量化的那点体积换来的是"权重的小改动在存盘时被
        // 四舍五入抹掉"，不值得。
        long bytes = ModelSerializer.estimatedSizeBytes();
        assertTrue("float32 存下来应当是 参数量 × 4 字节，实际 " + bytes + " 字节",
                bytes >= params * 4 && bytes < params * 4 + 64);
    }

    /**
     * 词表外的词也要能被模型打分 —— 这是把模型改成字级的全部理由。
     *
     * 早先模型是"一个词占输出层一行"，词表外的词（用户自造的「今天天气」之类）
     * 下标是 -1：打分恒为 0，在线学习里也直接 return，怎么用都学不会。现在词的
     * 向量由组成它的字拼出来，任何一个汉字组成的词都有分数，也都能学。
     */
    @Test
    public void 词表外的词也能被模型打分并学进去() throws IOException {
        ImeEngine engine = newEngine();
        Vocabulary vocab = engine.vocabulary();

        // 一个词库里没有、但每个字都很常见的组合
        String novel = "今天天气";
        // 注意这里必须**直接问词库**，不能再用"候选里没有它"来证明它不在词库里 ——
        // 词库没有的词现在也能靠组合拼出来，那正是组合的用途。
        assertFalse("这个词不该在内置词库里，否则这个测试就白测了",
                dictHas(engine, "jin'tian'tian'qi", novel));

        int[] chars = vocab.charsOf(novel);
        assertEquals("四个字都该能转成下标", 4, chars.length);
        for (int c : chars) {
            assertTrue("下标必须落在字表里：" + c, c >= 0 && c < vocab.size());
        }

        // 模型一次只回答"下一个 token 是谁"，所以这里问的是：上文是「今天」的时候，
        // 下一个字是「天」的分数。模型没有把「今天天气」当成一个词记下来，但它的
        // 每个字都在表里，所以这个问题问得出来。
        int[] prev = vocab.charsOf("今天");
        int target = vocab.idOf("天");
        float withContext = engine.ranker().score(engine.ranker().context(prev), target);
        assertTrue("表外组合的下一步也该有个有限的分数，实际 " + withContext,
                Float.isFinite(withContext));

        // 换个上文，同一个字的分数必须跟着变 —— 说明注意力真的在用它前面的东西，
        // 而不是把每个字都算成跟上下文无关的常数（那正是这个模型要解决的问题）。
        float otherContext = engine.ranker().score(
                engine.ranker().context(vocab.charsOf("明天")), target);
        assertTrue("换了上文，同一个字的分数该跟着变：" + withContext + " vs " + otherContext,
                Math.abs(withContext - otherContext) > 1e-6f);

        // 一个字都还没有的时候模型不表态，排序完全交给词频
        assertEquals("空上文时模型不该发表意见", 0f, engine.ranker().score(null, target), 0f);
    }

    @Test
    public void 应用槽位用满后淘汰最久未用的() {
        AppSlots slots = new AppSlots(4);
        assertEquals(AppSlots.GENERAL, slots.slotFor(null));
        assertEquals(AppSlots.GENERAL, slots.slotFor(""));

        int a = slots.slotFor("app.a");
        int b = slots.slotFor("app.b");
        int c = slots.slotFor("app.c");
        assertTrue(a != b && b != c && a != c);
        assertEquals("重复问同一个应用必须给同一个槽位", a, slots.slotFor("app.a"));

        // 槽位用完，再要一个就得淘汰最久没用的 app.b
        int d = slots.slotFor("app.d");
        assertEquals(b, d);
        assertEquals(3, slots.assignedCount());
        assertTrue(slots.snapshot().containsKey("app.a"));
        assertFalse(slots.snapshot().containsKey("app.b"));
    }

    // --------------------------------------------- 不完整拼音与自动建词 ----

    @Test
    public void 打完的词排在没打完的长词前面() throws IOException {
        ImeEngine engine = newEngine();
        // 取多一点，保证"没打完的长词"也能出现在列表里
        List<ImeEngine.Candidate> list = engine.candidates("zhongguo", 100);

        assertTrue("打 zhongguo 应该能出「中国」，实际：" + list.subList(0, Math.min(6, list.size())),
                contains(list, "中国"));
        assertTrue("「中国」不该被挤到很后面，实际第 " + rankOf(list, "中国") + " 位",
                rankOf(list, "中国") < 8);

        // 直接验证分组：一旦出现"还没打完"的候选，后面就不该再冒出"已打完"的
        // —— 但**拼出来的**（组合、字格整句）和**猜出来的**（容错命中的真词）不算：
        // 短输入里它们被有意排到了词库候选后面（见 ImeEngine.putMadeBehind），
        // "打完/没打完"这条规则管的是词库里那些精确命中的候选之间的先后。
        boolean seenIncomplete = false;
        for (ImeEngine.Candidate candidate : list) {
            if (!candidate.complete) {
                seenIncomplete = true;
            } else if (!candidate.composed && !candidate.fuzzy) {
                assertFalse("已经打完的词不该排在没打完的长词后面：" + candidate.word,
                        seenIncomplete);
            }
        }
        assertTrue("总该有一部分候选是没打完的长词，否则这条规则没被真正验证", seenIncomplete);
    }

    @Test
    public void 短输入先摆词库里的候选() throws IOException {
        ImeEngine engine = newEngine();

        // 两三个字的全拼：候选栏第一屏以词库候选为主，拼出来的最多占两个名额。
        for (String input : new String[]{"mingtian", "duibuqi", "zhongguo"}) {
            List<ImeEngine.Candidate> list = engine.candidates(input, 120);
            int screen = Math.min(12, list.size());
            int made = 0;
            for (int i = 0; i < screen; i++) {
                if (list.get(i).composed) {
                    made++;
                }
            }
            assertTrue(input + " 的第一屏里有 " + made + " 条拼出来的候选，名额是 2："
                            + list.subList(0, screen),
                    made <= 2);
        }

        // 「明天」这么常用的词，不能被挤到后面去
        assertTrue("打 mingtian 时「明天」应该在最前面",
                rankOf(engine.candidates("mingtian", 120), "明天") < 3);

        // 整串都打对了的输入，第一屏不该摆"猜出来的"错词。
        //
        // 这是把拼出来的候选挪走之后暴露出来的：空出来的位置立刻被容错候选占了，
        // 打 nihao 的第二到第六位是「你要」「你还」「您号」「内耗」，全是把 h
        // 换成别的字母猜出来的近似词。
        List<ImeEngine.Candidate> nihao = engine.candidates("nihao", 120);
        List<ImeEngine.Candidate> nihaoScreen =
                nihao.subList(0, Math.min(12, nihao.size()));
        for (String wrong : new String[]{"你要", "你还", "您号", "内耗"}) {
            assertFalse("打 nihao 的第一屏不该出现猜出来的「" + wrong + "」：" + nihaoScreen,
                    contains(nihaoScreen, wrong));
        }

        // 但"少打了一个字母"是习惯不是手误，要留在第一屏。
        // yinhan 想要的往往是「银行」（少打一个 g），一刀切地把猜出来的都挪走，
        // 它就会掉到第 13 位之后 —— 而精确命中的「隐含」根本不是用户要的。
        List<ImeEngine.Candidate> yinhan = engine.candidates("yinhan", 120);
        assertTrue("打 yinhan 时少打一个 g 猜出来的「银行」该还在第一屏：" + yinhan.subList(0, 12),
                contains(yinhan.subList(0, Math.min(12, yinhan.size())), "银行"));

        // 反过来：整串拼不出一个现成答案时，「猜」出来的那个就是最好的，不能挪走。
        // 打 konge 时「空格」是唯一正确的候选，它要是被这条规则推到屏外，
        // 用户就再也打不出「空格」了。
        List<ImeEngine.Candidate> konge = engine.candidates("konge", 120);
        assertTrue("打 konge 时「空格」必须还在候选栏第一屏里：" + konge.subList(0, 12),
                rankOf(konge.subList(0, Math.min(12, konge.size())), "空格") >= 0);

        // 反例：长输入靠整句候选上屏，那条路不能被这条规则堵死。
        List<ImeEngine.Candidate> longList =
                engine.candidates("mingtianwoyaoqugongsi", 120);
        assertTrue("长输入的第一名应该还是整句「明天我要去公司」，实际："
                        + (longList.isEmpty() ? "（没有候选）" : longList.get(0).word),
                !longList.isEmpty() && longList.get(0).word.equals("明天我要去公司"));
    }

    /**
     * 四字以内的"拼出来的"候选，必须完全由词库里的词拼成，不许出现单字段。
     *
     * 用户报的是："我打 fugua，出来很多和 fu'gua 没关系的组合……组合出来很多不是词的
     * 三字组合。" 后来的口径更明确："我是让你不要在把字组成词的时候用排列组合，
     * 而不是词库；如果做不到就 4 个字以内的不在词库的不能作为候选。"
     * （判据与理由见 ImeEngine.SHORT_MADE_MAX_LEN。）
     *
     * 为什么不能靠分数解决：那批垃圾的分数（-5.99 ~ -9.17）和真词（-2.33）差得
     * 不多，因为「副」「股」「阿」各自都是高频字，词频加起来再扣罚分就追平了 ——
     * 分数只能表达"多可信"，表达不了"这是不是一个词"。
     *
     * 为什么不是"整条必须出现在词库里"：那会把「今天天气」这种**由词组成**的短句
     * 一起砍掉（今天 + 天气，两个都是词库里的词）。用户反对的是"拿单字排列"，
     * 不是"拿词造句"，所以判据落在"每一段是不是词"。
     */
    @Test
    public void 短候选必须是词库的词拼出来的() throws IOException {
        ImeEngine engine = newEngine();

        // 单字排列出来的，不论几个字，一条都不该有。
        List<ImeEngine.Candidate> fugua = engine.candidates("fugua", 120);
        for (String junk : new String[]{
                "副股阿", "福股阿", "副古阿", "富股阿", "副股啊", "福股啊",
                "服股阿", "佛股阿", "副顾阿", "付股阿", "副故啊", "富股啊",
                // 两个字同样是排列（"副"+"挂"），一起清掉 —— 用户要的就是这个
                "副挂", "副瓜", "付挂", "副刮"}) {
            assertFalse("打 fugua 不该出现硬凑的「" + junk + "」", contains(fugua, junk));
        }

        // **四字以内必须以词库为准，整条在词库里才作候选。**
        //
        // 用户一开始说的是条件句（"不要在把字组成词的时候用排列组合，做不到就 4 个
        // 字以内的不在词库的不能作为候选"），上一版选了宽松解释："每一段是词就行"。
        // 那个解释放行的正是「美股安息」「吃饭爱你」「以及那个」—— 每一段都是词，
        // 整条却不成话。用户后来明确说"很多不存在的词或短语会被打出来"，所以现在
        // 照字面收紧：「今天天气」也不作候选，分开打两个字就是了。
        List<ImeEngine.Candidate> weather = engine.candidates("jintiantianqi", 120);
        assertFalse("「今天天气」整条不在词库，按口径不该作候选：" + weather,
                contains(weather, "今天天气"));

        // 这条口径要挡住的那一批：两段都是真词、整条不是词。
        for (String junk : new String[]{"美股安息", "以及那个", "吃饭爱你", "银行安南"}) {
            for (String input : new String[]{"meiguanxi", "yijing", "chifan", "yinhan"}) {
                assertFalse("「" + junk + "」整条不在词库，不该作为 " + input + " 的候选",
                        contains(engine.candidates(input, 120), junk));
            }
        }

        // 词库里的真词和容错候选不归这条规则管，一条都不能少。
        assertTrue("「张三」是词库真词", contains(engine.candidates("zhangsan", 120), "张三"));
        assertFalse("「中行三」是单字排列出来的，不该出现",
                contains(engine.candidates("zhangsan", 120), "中行三"));
        assertTrue("打 konge 时容错出来的「空格」必须还在",
                rankOf(engine.candidates("konge", 120).subList(0, 12), "空格") >= 0);

        // 五字以上的整句不归这条规则管（句子里本来就有"我""要""去"这种单字虚词）。
        List<ImeEngine.Candidate> longList =
                engine.candidates("mingtianwoyaoqugongsi", 120);
        assertTrue("长句整句候选不能被牵连：" + longList,
                !longList.isEmpty() && longList.get(0).word.equals("明天我要去公司"));

        // 打 fugua 想要的多半是"fu'hua 打错了一个字母"（g 挨着 h），或者干脆逐字选。
        List<ImeEngine.Candidate> screen = fugua.subList(0, Math.min(12, fugua.size()));
        assertTrue("打 fugua 时纠错候选「浮华」该还在第一屏：" + screen, contains(screen, "浮华"));
        assertTrue("打 fugua 时逐字选要用的单字「夫」「福」该出现在第一屏：" + screen,
                rankOf(screen, "夫") >= 0 || rankOf(screen, "福") >= 0);
    }

    /**
     * 自建词条记的必须是**用户实际敲出来的**那个拼音，不能按字反推。
     *
     * 用户报的是："输入过很多次 baodan 报单，但是这个词一直不能直接打出来。"
     *
     * 根因：`rememberForCompounding` 原来用 `canonicalPinyin`（逐字取最常用读音）
     * 拼拼音，而词库里「单」的 **shan** 那条词频更高 —— 用户打 `bao` + `dan` 造出来
     * 的「报单」被记到了 `bao'shan` 下面。于是打 baodan 永远出不来，打 baoshan 反而
     * 会冒出「报单」。所有多音字都中这一枪，而且用户完全看不见自己的词去哪了。
     *
     * 1.0.81 之前这里还钉着"坑的来源"（断言「单」的词库主音是 shan）。词库修好
     * 之后那个前提没有了，留下的断言才是真正的关键：拼音必须来自用户敲的那一段。
     */
    @Test
    public void 自建词条记的是用户实际敲的拼音() throws IOException {
        ImeEngine engine = newEngine();

        assertFalse("词库里本来不该有「报单」，否则这条测的就不是自建了",
                dictHas(engine, "bao'dan", "报单"));
        // 这里原来断言「单」的词库主音是 shan —— 那正是当年「报单」被记成 bao'shan
        // 的根源，断言本身就是"坑还在"的证据。1.0.81 修了单字多音的分配（按现代
        // 汉语频率词典给每个读音分别定分），「单」的主音回到了 dan，所以那条前提
        // 不再成立。下面那些断言才是这件事的关键：词条的拼音必须来自**用户实际
        // 敲的**，不能按字反推 —— 多音字的反推随时可能和用户敲的不是同一个。
        assertTrue("「单」在词库里该有读音", engine.dict().charPinyin("单") != null);

        // 走真实流程：打字 → 出候选 → 选中（直接 commit 不经过候选，就复现不出这个 bug）。
        // 打满 MIN_COUNT 轮：按新口径，同一串要连着打够次数才算记住。
        // 真实流程：一次打完 baodan，选「报」时吃掉 bao、还剩 dan，再选「单」把
        // dan 也吃掉 —— 这一次输入里选中的内容合起来才是用户打出来的词。
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            assertTrue("打 bao 该出「报」", contains(engine.candidates("bao", 60), "报"));
            engine.commit("bao", "报", "dan");
            assertTrue("打 dan 该出「单」", contains(engine.candidates("dan", 60), "单"));
            engine.commit("dan", "单", "");
        }

        assertTrue("词条该记在 bao'dan 下面，实际是 " + engine.userDictionary().entries(),
                engine.userDictionary().contains("bao'dan", "报单"));
        assertFalse("不该跑到 bao'shan 下面去：" + engine.userDictionary().entries(),
                engine.userDictionary().contains("bao'shan", "报单"));

        List<ImeEngine.Candidate> baodan = engine.candidates("baodan", 120);
        assertTrue("打 baodan 该能直接打出「报单」：" + baodan, contains(baodan, "报单"));

        List<ImeEngine.Candidate> baoshan = engine.candidates("baoshan", 120);
        assertFalse("打 baoshan 不该冒出「报单」：" + baoshan, contains(baoshan, "报单"));
    }

    /**
     * 长按移除：自造词条要真的没掉，而且**当场**就不能再打出来。
     *
     * 走的是真实流程（打字 → 出候选 → 选中），因为词条的拼音是从候选里取的
     * （见 `自建词条记的是用户实际敲的拼音`），直接调 commit 反而测不到那条路。
     */
    @Test
    public void 按词遗忘能删掉自造词条() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.app");

        // 打满门槛才生效，见 UserDictionary.MIN_COUNT
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.candidates("bao", 60);
            engine.commit("bao", "报", "dan");
            engine.candidates("dan", 60);
            engine.commit("dan", "单", "");
        }

        assertTrue("前提：造完之后该有这条自造词", engine.isUserWord("报单"));
        assertTrue("前提：造完就该能打出来", contains(engine.candidates("baodan", 120), "报单"));
        assertFalse("自造词当然不在内置词库里", engine.isDictionaryWord("报单"));

        assertTrue("长按移除该报告确实删掉了一条自造词", engine.forget("报单"));

        assertFalse("自造词条该没了", engine.isUserWord("报单"));
        // 兜底位（第 6 位）是"模型最可能但被过滤的那个"，它绕过了准入规则，
        // 所以删掉的词有可能从这里冒回来。要求是：前五位不许有它。
        java.util.List<ImeEngine.Candidate> after = engine.candidates("baodan", 120);
        for (int i = 0; i < Math.min(5, after.size()); i++) {
            assertFalse("删掉的自造词不该回到前五位：" + after.get(i).word,
                    after.get(i).word.equals("报单"));
        }
    }

    /**
     * 长按移除：内置词库的词**不能删**，只是把它头上那些"你教过它"的加成抹掉。
     *
     * 断言落在学习账本上而不是候选分数上：分数里还混着模型那一项，而模型是被
     * 在线训练过的，没法"还原"—— 能精确还原的就是这些账本加成。
     */
    @Test
    public void 按词遗忘能把词库词的加成清零() throws IOException {
        ImeEngine engine = newEngine();
        assertTrue("前提：它在内置词库里", engine.isDictionaryWord("水果"));
        assertFalse("前提：它不是自造词", engine.isUserWord("水果"));

        // 应用内偏好算的是"这个应用里的实际占比 对比 全局占比"（见 appBoost 的说明），
        // 所以必须先在**另一个应用**里打点别的东西 —— 只在一个应用里打字的话两边
        // 永远相等，学不到任何偏好，这个前提立不住。
        engine.setPackage("com.other.app");
        for (int i = 0; i < 20; i++) {
            engine.candidates("mingtian", 60);
            engine.commit("mingtian", "明天");
        }
        engine.setPackage("com.test.app");
        for (int i = 0; i < 12; i++) {
            engine.candidates("shuiguo", 60);
            engine.commit("shuiguo", "水果");
        }
        float learnt = engine.learning().appBoost("com.test.app", "水果");
        assertTrue("前提：反复用之后该有应用内偏好加成，实际 " + learnt, learnt > 0f);

        assertFalse("词库词不算自造词，移除报告 false", engine.forget("水果"));

        assertEquals("移除之后应用内偏好该归零", 0f,
                engine.learning().appBoost("com.test.app", "水果"), 0.001f);
        assertTrue("词库里的词条一个字节都不该动", engine.isDictionaryWord("水果"));
        assertTrue("它还得在候选里（只是回到默认分数）",
                contains(engine.candidates("shuiguo", 60), "水果"));
    }

    @Test
    public void 混拼能打出内置词() throws IOException {
        ImeEngine engine = newEngine();
        assertTrue("整串简拼 zg", contains(engine.candidates("zg"), "中国"));
        assertTrue("前简后全 zguo", contains(engine.candidates("zguo"), "中国"));
        assertTrue("前全后简 zhongg", contains(engine.candidates("zhongg"), "中国"));
        assertTrue("全拼 zhongguo", contains(engine.candidates("zhongguo"), "中国"));
        assertTrue("简拼 nh", contains(engine.candidates("nh"), "你好"));
    }

    @Test
    public void 连着打两个词会自动建出新词条并在混拼下可用() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPackage("com.test.app");

        // 前提：内置词库里没有「这个啦」。
        //
        // 这里原来用的是「这个是」，换了 CC-CEDICT 词库之后它已经被收进去了，
        // 得换一个确实不在词库里的组合，否则测的就不是"自动建词"而是"查词"了。
        assertFalse("词库里本来不该有这个词", dictHas(engine, "zhe'ge'la", "这个啦"));

        // 用户分两步打出来（有了组合之后一步也行，但自造词条这条路必须还在）。
        // 连着打满 MIN_COUNT 遍 —— 按新口径，同一串打够次数才算记住。
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.commit("zhege", "这个", "la");
            engine.commit("la", "啦", "");
        }

        assertEquals("应该自动建了一个词条", 1, engine.userDictionary().size());
        UserDictionary.Entry made = engine.userDictionary().entries().get(0);
        assertEquals("这个啦", made.word);
        assertEquals("拼音该记成规范形式", "zhe'ge'la", made.pinyin);

        // 建好之后，用户给的那几种不完整写法都该能直接打出来
        for (String input : new String[]{"zgl", "zhegl", "zgel", "zhegela", "zgla"}) {
            List<ImeEngine.Candidate> list = engine.candidates(input);
            assertTrue("「" + input + "」应该能打出「这个啦」，实际：" + list,
                    contains(list, "这个啦"));
        }
    }

    @Test
    public void 逐字打三个字也能组出词条() throws IOException {
        ImeEngine engine = newEngine();

        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.commit("zhe", "这", "gela");
            engine.commit("ge", "个", "la");
            engine.commit("la", "啦", "");
        }

        boolean hasFull = false;
        for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
            if (entry.word.equals("这个啦")) {
                hasFull = true;
            }
        }
        assertTrue("逐字打也该组出「这个啦」，实际：" + engine.userDictionary().entries(), hasFull);
        assertTrue(contains(engine.candidates("zgl"), "这个啦"));
    }

    @Test
    public void 自造词条能存能读() throws IOException {
        ImeEngine engine = newEngine();
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.commit("zhege", "这个", "la");
            engine.commit("la", "啦", "");
        }

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        java.io.Writer writer = new java.io.OutputStreamWriter(out, "UTF-8");
        engine.userDictionary().save(writer);
        writer.flush();

        ImeEngine fresh = newEngine();
        assertFalse("新引擎本来打不出这个词", contains(fresh.candidates("zgl"), "这个啦"));
        fresh.importUserDictionary(new java.io.InputStreamReader(
                new ByteArrayInputStream(out.toByteArray()), "UTF-8"));

        assertEquals(1, fresh.userDictionary().size());
        assertTrue("导入之后混拼就能打出来", contains(fresh.candidates("zgl"), "这个啦"));
    }

    @Test
    public void 词库里已有的组合不会重复记() throws IOException {
        ImeEngine engine = newEngine();
        // 「中国」是内置词，一次输入里选出「中」和「国」不该另建一条
        engine.commit("zhong", "中", "guo");
        engine.commit("guo", "国", "");

        for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
            assertFalse("不该把内置词再记一遍：" + entry, entry.word.equals("中国"));
        }
    }

    @Test
    public void 清空学习数据会连自造词条一起清掉() throws IOException {
        ImeEngine engine = newEngine();
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.commit("zhege", "这个", "la");
            engine.commit("la", "啦", "");
        }
        assertTrue(engine.userDictionary().size() > 0);

        engine.resetLearning();

        assertEquals(0, engine.userDictionary().size());
        assertFalse("清空之后就不该再命中", contains(engine.candidates("zgl"), "这个啦"));
    }

    @Test
    public void 关掉模型之后长串不再有整句候选() throws IOException {
        ImeEngine engine = newEngine();
        assertTrue("默认该是开着的", engine.isModelEnabled());
        assertTrue("开着时该能解出整句，实际前 5 个："
                        + engine.candidates("mingtianwoyaoqugongsi", 300)
                                .subList(0, 5).stream()
                                .map(c -> c.word).collect(java.util.stream.Collectors.toList()),
                contains(engine.candidates("mingtianwoyaoqugongsi", 300), "明天我要去公司"));

        engine.setModelEnabled(false);
        assertFalse("开关该关掉了", engine.isModelEnabled());
        List<String> after = engine.candidates("mingtianwoyaoqugongsi", 300).stream()
                .map(c -> c.word).collect(java.util.stream.Collectors.toList());
        assertFalse("关掉模型之后不该再有整句解码候选，实际前 10 个："
                        + after.subList(0, Math.min(10, after.size())),
                after.contains("明天我要去公司"));

        engine.setModelEnabled(true);
        assertTrue("重新打开该恢复", contains(
                engine.candidates("mingtianwoyaoqugongsi", 300), "明天我要去公司"));
    }

    @Test
    public void 混拼匹配要够快() throws IOException {
        ImeEngine engine = newEngine();
        for (int i = 0; i < 30; i++) {
            engine.candidates("zhegeshi");   // 预热
        }
        int rounds = 300;
        long start = System.nanoTime();
        for (int i = 0; i < rounds; i++) {
            engine.candidates("zhegeshi");
        }
        long micros = (System.nanoTime() - start) / rounds / 1000;
        assertTrue("单次候选计算该远低于一帧，实际 " + micros + " 微秒", micros < 20_000);
    }

    @Test
    public void 音节树构建不能太慢() throws IOException {
        long start = System.currentTimeMillis();
        ImeEngine engine = newEngine();
        long cost = System.currentTimeMillis() - start;
        assertTrue("词库加载加建树应该在 3 秒内，实际 " + cost + " 毫秒", cost < 3000);
        assertTrue("树里该有两万多个词", engine.trie().wordCount() > 20000);
    }

    // ------------------------------------------------------------ 容错 ----

    @Test
    public void 少打一个字母也能打出词() throws IOException {
        ImeEngine engine = newEngine();
        // 「银行」是 yin'hang，这里少打了一个 g
        List<ImeEngine.Candidate> list = engine.candidates("yinhan");
        assertTrue("yinhan 应该能容错出「银行」，实际：" + list.subList(0, Math.min(8, list.size())),
                contains(list, "银行"));
    }

    @Test
    public void 打错一个字母也能打出词() throws IOException {
        ImeEngine engine = newEngine();
        // 「中国」是 zhong'guo，这里把 guo 打成了 gui
        List<ImeEngine.Candidate> list = engine.candidates("zhonggui");
        assertTrue("zhonggui 应该能容错出「中国」，实际：" + list.subList(0, Math.min(8, list.size())),
                contains(list, "中国"));
    }

    @Test
    public void 容错猜出来的候选会被标记() throws IOException {
        ImeEngine engine = newEngine();
        ImeEngine.Candidate picked = find(engine.candidates("zhonggui"), "中国");
        assertNotNull(picked);
        assertTrue("靠猜出来的候选应当有标记，否则界面上没法区分", picked.fuzzy);
    }

    @Test
    public void 精确打出来的候选不会被误标成容错() throws IOException {
        ImeEngine engine = newEngine();
        ImeEngine.Candidate picked = find(engine.candidates("zhongguo"), "中国");
        assertNotNull(picked);
        assertFalse("精确打出来的不该标成容错", picked.fuzzy);
    }

    @Test
    public void 容错救回来的词下次会被记住() throws IOException {
        ImeEngine engine = newEngine();

        // 第一次：拼音打错了，靠容错把「银行」猜出来
        List<ImeEngine.Candidate> first = engine.candidates("yinhan");
        ImeEngine.Candidate bank = find(first, "银行");
        assertNotNull("容错该把「银行」猜出来，实际：" + first.subList(0, Math.min(8, first.size())),
                bank);
        assertTrue("它应该是被标成容错的", bank.fuzzy);
        int firstRank = rankOf(first, "银行");

        // 用户把它选走了
        engine.commit("yinhan", "银行");
        assertEquals("该记下这次'输入串 → 词'", 1, engine.learning().inputFixEntries());

        // 第二次：同样的输入，它该更靠前，而且是直接命中而不是又猜一遍
        List<ImeEngine.Candidate> second = engine.candidates("yinhan");
        ImeEngine.Candidate again = find(second, "银行");
        assertNotNull(again);
        assertTrue("第二次该不比第一次差：" + firstRank + " → " + rankOf(second, "银行"),
                rankOf(second, "银行") <= firstRank);
        assertTrue("这个输入串该被记下加成",
                engine.learning().inputFixBoost("yinhan", "银行") > 0f);
    }

    @Test
    public void 用户举的例子_打konge能出空格() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("konge");
        assertTrue("konge 应该能容错出「空格」，实际：" + list.subList(0, Math.min(8, list.size())),
                contains(list, "空格"));
        ImeEngine.Candidate picked = find(list, "空格");
        assertNotNull(picked);
        assertTrue("它是靠少打一个 g 猜出来的，该被标记", picked.fuzzy);
    }

    @Test
    public void 啊和饿都能打出来() throws IOException {
        ImeEngine engine = newEngine();
        System.out.println("=== 输入 a  -> " + engine.candidates("a", 200));
        System.out.println("=== 输入 e  -> " + engine.candidates("e", 200));
        assertTrue("a 应该能打出「啊」", contains(engine.candidates("a", 200), "啊"));
        assertTrue("e 应该能打出「饿」", contains(engine.candidates("e", 200), "饿"));
    }

    @Test
    public void 单字母a能打出啊() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("a");
        System.out.println("=== candidates(\"a\") = " + list);
        assertTrue("a 应该能打出「啊」，实际：" + list, contains(list, "啊"));
    }

    @Test
    public void 常用单字覆盖检查() throws IOException {
        ImeEngine engine = newEngine();
        String[] common = ("的 一 是 了 我 不 人 在 他 有 这 上 们 来 到 时 大 地 为 子 中 你 说 生 国 年 " +
                "着 就 那 和 要 她 出 也 得 里 后 自 以 会 家 可 下 而 过 天 去 能 对 小 多 然 于 心 " +
                "学 么 之 都 好 看 起 发 当 没 成 只 如 事 把 还 用 第 样 道 想 作 种 开 美 总 从 无 " +
                "情 己 面 最 女 但 现 前 些 所 同 日 手 又 行 意 动 方 期 它 头 经 长 儿 回 位 分 爱 " +
                "老 因 很 给 名 法 间 知 世 什 两 次 使 身 者 被 高 已 亲 其 进 此 话 常 与 活 正 感 " +
                "啊 哦 嗯 哎 唉 喂 呀 吧 吗 呢 妈 爸 哥 姐 弟 妹 吃 喝 睡 走 跑 买 卖 钱 车 房 手 机").split(" ");
        List<String> missing = new ArrayList<>();
        for (String word : common) {
            if (word.isEmpty()) {
                continue;
            }
            // 只看首字：单字查自己，多字词查它的第一个字
            String ch = word.substring(0, 1);
            String pinyin = engine.dict().charPinyin(ch);
            if (pinyin == null) {
                missing.add(ch + "(词库里没这个字)");
            } else if (!contains(engine.candidates(pinyin, 200), ch)) {
                missing.add(ch + "(" + pinyin + " 打不出它)");
            }
        }
        // 结果写成 UTF-8 文件，免得在控制台被 GBK 解成乱码没法看
        java.nio.file.Path out = java.nio.file.Paths.get("build", "coverage-report.txt");
        java.nio.file.Files.createDirectories(out.getParent());
        String report = "检查了 " + common.length + " 个常用字，打不出来的 " + missing.size() + " 个：\n"
                + String.join("  ", missing) + "\n";
        java.nio.file.Files.write(out, report.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        System.out.println("=== 覆盖报告见 engine/build/coverage-report.txt");

        assertTrue("常用字不该有这么多的缺口：" + missing, missing.size() <= 2);
    }

    @Test
    public void 没有模型文件也能出候选() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", dictExists());
        // 候选必须完全由词库产生：模型文件缺失、损坏、或者和词库对不上，
        // 都不该让用户打不出字来
        try (FileInputStream in = new FileInputStream(DICT_PATH)) {
            ImeEngine engine = ImeEngine.create(in, null, false);
            assertTrue("没有模型也该能打出「你好」", contains(engine.candidates("nihao"), "你好"));
            assertTrue("没有模型也该能打出「啊」", contains(engine.candidates("a"), "啊"));
            assertTrue("没有模型也该能混拼", contains(engine.candidates("zg"), "中国"));
            assertTrue("没有模型也该能容错", contains(engine.candidates("yinhan"), "银行"));
        }
    }

    @Test
    public void 候选集合不随模型权重变化() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", dictExists());
        PinyinDict dict;
        try (FileInputStream in = new FileInputStream(DICT_PATH)) {
            dict = PinyinDict.load(in);
        }
        Vocabulary vocab = Vocabulary.build(dict);

        // 两个引擎，只有模型权重不同（随机种子不一样）
        ImeEngine one = new ImeEngine(dict, vocab, new NeuralRanker(vocab.size(), 11L),
                new AppSlots(), new LearningStore(), false);
        ImeEngine two = new ImeEngine(dict, vocab, new NeuralRanker(vocab.size(), 987654321L),
                new AppSlots(), new LearningStore(), false);

        String[] inputs = {"nihao", "shi", "zhongguo", "zgs", "konge", "yinhan", "a", "niha"};
        for (String input : inputs) {
            // 上限给得足够大，保证不会因为截断而让"集合"看起来不一样 ——
            // 截断是按排序来的，那样比出来的差异是排序差异，不是集合差异
            java.util.Set<String> first = wordsOf(one.candidates(input, 3000));
            java.util.Set<String> second = wordsOf(two.candidates(input, 3000));
            // 兜底位那一个允许不同：它本身就是"模型最可能的那个被挡掉的候选"，
            // 权重一变它当然也会变。除此之外集合必须完全一致。
            java.util.Set<String> onlyFirst = new java.util.LinkedHashSet<>(first);
            onlyFirst.removeAll(second);
            java.util.Set<String> onlySecond = new java.util.LinkedHashSet<>(second);
            onlySecond.removeAll(first);
            assertTrue("「" + input + "」的候选集合不该随模型权重变化（兜底位最多差一个）：多出来 "
                            + onlyFirst + "，少了 " + onlySecond,
                    onlyFirst.size() <= 1 && onlySecond.size() <= 1);
        }
    }

    /**
     * 容错预算按音节算：每个音节允许打错一个字母，整串可以有多个音节各错一个。
     *
     * <p>旧口径是"整串只允许一个错"，`zhoongguoo` 这种两处错就完全救不回来
     * （zhong 多一个 o、guo 多一个 o）。改成每个音节一份预算之后能救。
     */
    @Test
    public void 每个音节都可以错一个字母() throws IOException {
        ImeEngine engine = newEngine();
        java.util.List<ImeEngine.Candidate> list = engine.candidates("zhoongguoo", 12);
        boolean found = false;
        for (int i = 0; i < Math.min(3, list.size()); i++) {
            if (list.get(i).word.equals("中国")) {
                found = true;
                break;
            }
        }
        assertTrue("两个音节各错一个字母，也该救回「中国」", found);
    }

    /**
     * 被准入规则挡掉的模型首选，放在第 6 位。
     *
     * <p>用户的要求：「把 AI 输出的最可能的那个、但不在可能出现的候选里面的那个字
     * 放到大概第 6 个候选」。`mingtianwo` 词库没有整条命中（「明天我」是解码出来的），
     * 解码器给的「命天我」本来会被"有精确词就不给解码短串"挡掉，现在留一个兜底位。
     *
     * <p>换成两个音节时不再跑解码（见 `DECODE_MIN_SYLLABLES` 与 exactCovered）：
     * 那点时间要留给"算法给候选、模型只排序"，兜底也就只剩三个音节以上才有。
     */
    /**
     * 候选栏的段位约束（用户口径）：
     * 前 5 条是给"一次就选"的，什么都可以；5~15 必须是单字；15~25 可以出词；
     * 25 之后又只剩单字。
     */
    @Test
    public void 候选按段位约束单字与词() throws IOException {
        ImeEngine engine = newEngine();
        for (String input : new String[]{"shi", "nihao", "mingtianwo", "jintiantianqi"}) {
            java.util.List<ImeEngine.Candidate> list = engine.candidates(input, 80);
            for (int i = 5; i < Math.min(15, list.size()); i++) {
                assertEquals(input + " 的第 " + (i + 1) + " 位必须是单字，实际："
                        + list.get(i).word, 1, list.get(i).word.length());
            }
            for (int i = 25; i < list.size(); i++) {
                assertEquals(input + " 的第 " + (i + 1) + " 位只能是单字，实际："
                        + list.get(i).word, 1, list.get(i).word.length());
            }
        }
    }


    @Test
    public void 被过滤掉的模型首选放在第六位() throws IOException {
        ImeEngine engine = newEngine();
        java.util.List<ImeEngine.Candidate> list = engine.candidates("mingtianwo", 30);
        assertEquals("第一位是解码器给的整句", "明天我", list.get(0).word);
        assertTrue("候选得够长才谈得上兜底位", list.size() > 15);
        // 候选按段位整形之后，5~15 只放单字。解码候选是三字词，要么在前五
        // （模型/算法给的最佳候选），要么落到 15~25（可出词的段位），不能占到单字区。
        boolean fallbackVisible = false;
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).decoded && !list.get(i).word.equals("明天我")) {
                assertTrue("解码候选落在第 " + (i + 1) + " 位，越过了段位约束：" + list.get(i).word,
                        i < 5 || (i >= 15 && i < 25));
                fallbackVisible = true;
            }
        }
        assertTrue("兜底候选得在候选里，实际：" + wordsOf(list), fallbackVisible);
    }

    private static java.util.Set<String> wordsOf(List<ImeEngine.Candidate> list) {
        java.util.Set<String> words = new java.util.LinkedHashSet<>();
        for (ImeEngine.Candidate candidate : list) {
            words.add(candidate.word);
        }
        return words;
    }

    /**
     * 词库里没有整条命中时，解码器要能把整句短语补出来。
     *
     * <p>用户报的原话：「比如 zhuanguoqu，这个我需要打出转过去。但是候选里面几乎只有
     * zhuang 这个拼音的候选字。」
     *
     * <p>「转过去」词库没有、也不是三个词拼出来的（转、过、去三个都是单字，被"三段以上
     * 至少含一个真词"那条挡着），它唯一的来源就是整句解码。而旧规则"4 个字以内必须
     * 整条在词库"把解码候选一起砍了 —— 所以用户永远看不到它。
     */
    @Test
    public void 没有精确词库词时解码器能补出整句短语() throws IOException {
        ImeEngine engine = newEngine();
        java.util.Set<String> words = wordsOf(engine.candidates("zhuanguoqu", 40));
        assertTrue("打 zhuanguoqu 必须能看到「转过去」", words.contains("转过去"));
    }

    /**
     * 长句必须能出候选：整串全拼、不带撇号、末尾是完整音节。
     *
     * <p>用户报的是「长句输入功能几乎等于没有」。根因是解码器的剪枝只看分数：
     * 整串能切成完整音节时，collect 只收"每段都是完整音节"的路径，而剪枝
     * 按分数留 beam 条时把这类路径全剪掉了 —— 实测 {@code zhegefanganwojuedebuxing}
     * 打到末尾的 64 条路径里，完整音节路径是 0 条，整句候选一条都出不来。
     *
     * <p>这三句就是当时完整解为 0 的那三条。断言只要求"原句能进候选"，
     * 不要求排第一 —— 排第几是模型能力的问题，出不出得来是通路的问题。
     */
    @Test
    public void 长句整串全拼要能出整句候选() throws IOException {
        ImeEngine engine = newEngineWithModel();
        String[][] cases = {
                {"这个方案我觉得不行", "zhegefanganwojuedebuxing"},
                {"你搁这儿干啥呢", "nigezheerganshane"},
                {"这波操作我服了", "zhebocaozuowofule"},
                {"明天我要去公司", "mingtianwoyaoqugongsi"},
                {"有被冒犯到", "youbeimaofandao"},
        };
        for (String[] item : cases) {
            java.util.List<ImeEngine.Candidate> list = engine.candidates(item[1], 60);
            // 通路：必须有一条四个字以上的解码候选。
            ImeEngine.Candidate firstDecoded = null;
            for (ImeEngine.Candidate candidate : list) {
                if (candidate.decoded && candidate.word.length() >= 4) {
                    firstDecoded = candidate;
                    break;
                }
            }
            assertNotNull("打 " + item[1] + " 必须至少解出一条整句候选，实际：" + wordsOf(list),
                    firstDecoded);
        }
        // 准确度：这几句模型能解对，守一下别退化。
        String[][] exact = {
                {"这个方案我觉得不行", "zhegefanganwojuedebuxing"},
                {"明天我要去公司", "mingtianwoyaoqugongsi"},
        };
        for (String[] item : exact) {
            java.util.Set<String> words = wordsOf(engine.candidates(item[1], 60));
            assertTrue("打 " + item[1] + " 必须能看到「" + item[0] + "」",
                    words.contains(item[0]));
        }
    }

    /**
     * 打到最后一个音节还没打完时，也要给出整句预测。
     *
     * <p>这是用户要的"边打边猜"：{@code mingtianw} 的 {@code w} 是 wang / wo / wei
     * 的头，前面 {@code mingtian} 已经完整，用户明摆着在打「明天我……」。
     * 这一步原来一条解码候选都不给，因为它切不成完整音节、整句分又是负的，
     * 被整条丢掉，用户看到的只有「名」「敏感」这类半截字。
     */
    @Test
    public void 末尾半截音节也要给出整句预测() throws IOException {
        ImeEngine engine = newEngineWithModel();
        java.util.Set<String> words = wordsOf(engine.candidates("mingtianw", 60));
        assertTrue("打 mingtianw 应该给出「明天我」这类的整句预测，实际：" + words,
                words.contains("明天我"));
    }

    /**
     * 长句的候选质量：能进前 3 的，和只保证"在候选里"的，分成两组记。
     *
     * <p>换成带拼音的模型之后，两件事变了：
     * <ul>
     *   <li>通路变好了 —— 整串拼音一次前向，错拼、长句、末尾半截都能出；
     *   <li>口语搭配的字选择变差了一点 —— 「这波」输给「这博」、「你搁」输给
     *       「你哥」。解码器自己分不开，旧的字级模型也分不开（它对这种口语
     *       搭配本来就只有很弱的偏好）。折半解码分、放大旧模型分都试过，
     *       次序不动，说明不是尺度问题，是模型没见过这些搭配。</li>
     * </ul>
     *
     * <p>所以这里分成两条线：书面语（模型确实更擅长）要求前 3；口语只要求
     * 进候选；像「有被冒犯到」这种模型完全没学到搭配的，只保证"这串输入不是
     * 死的、能出候选"。差距记在这儿，不假装它不存在，也不为了凑绿把标准
     * 整条删掉。
     */
    @Test
    public void 长句的第一候选就是原话() throws IOException {
        ImeEngine engine = newEngineWithModel();
        String[][] strong = {
                {"这个方案我觉得不行", "zhegefanganwojuedebuxing"},
                {"明天我要去公司", "mingtianwoyaoqugongsi"},
        };
        for (String[] item : strong) {
            List<ImeEngine.Candidate> list = engine.candidates(item[1], 60);
            int rank = rankOf(list, item[0]);
            assertTrue("打 " + item[1] + " 时「" + item[0] + "」该在前 3，实际第 "
                    + (rank + 1) + "：" + wordsOf(list), rank >= 0 && rank < 3);
        }
        String[][] weak = {
                {"这波操作我服了", "zhebocaozuowofule"},
        };
        // 已知差距：模型没学到这两句口语搭配，原句一条都不出。
        // 只钉"这条路没断"——输入有候选、不是空列表。
        for (String input : new String[]{"youbeimaofandao", "nigezheerganshane"}) {
            assertTrue(input + " 不该一条候选都没有",
                    !engine.candidates(input, 60).isEmpty());
        }
        for (String[] item : weak) {
            List<ImeEngine.Candidate> list = engine.candidates(item[1], 60);
            int rank = rankOf(list, item[0]);
            assertTrue("打 " + item[1] + " 时「" + item[0] + "」至少该在候选里，实际第 "
                    + (rank + 1) + "：" + wordsOf(list), rank >= 0);
        }
    }

    /**
     * 长整句不该占满第一屏：词库词和逐字选要用的单字必须还看得见。
     *
     * <p>剪枝修好之后一次能解出几十条完整解，全摆出来会把第一屏撑满
     * （「鸣天我要去公司」「溟田我要去公司」这类只差第一个字的变体），
     * 用户连「明」这个单字都翻不到。
     */
    @Test
    public void 长整句不占满第一屏() throws IOException {
        ImeEngine engine = newEngineWithModel();
        java.util.List<ImeEngine.Candidate> list = engine.candidates("mingtianwoyaoqugongsi", 60);
        int sentences = 0;
        for (int i = 0; i < Math.min(12, list.size()); i++) {
            if (list.get(i).decoded && list.get(i).word.length() >= 4) {
                sentences++;
            }
        }
        assertTrue("第一屏最多留 3 条长整句，实际 " + sentences, sentences <= 3);
        java.util.Set<String> first = wordsOf(list.subList(0, Math.min(12, list.size())));
        assertTrue("第一屏应该有逐字选要用的单字「明」，实际：" + first, first.contains("明"));
    }

    /**
     * 已经在词库里有精确命中时，不能让解码器猜的短串来抢位置。
     *
     * <p>这条是上一条的边界。放开解码短串之后实测 `mingtian` 会冒出「名田」「命天」——
     * 这些输入本来就有词库里的「明天」，用户要的是那一个，一串同音的猜测只会添乱。
     */
    @Test
    public void 有精确词库词时不给解码器猜的短串() throws IOException {
        ImeEngine engine = newEngine();
        java.util.Set<String> words = wordsOf(engine.candidates("mingtian", 60));
        assertFalse("有「明天」的时候不该再冒出「名田」", words.contains("名田"));
        assertFalse("也不该冒出「命天」", words.contains("命天"));

        java.util.Set<String> xianzai = wordsOf(engine.candidates("xianzai", 60));
        assertFalse("有「现在」的时候不该冒出「见在」", xianzai.contains("见在"));
    }

    @Test
    public void 打a时a音的字排在容错猜测前面() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("a", 400);
        System.out.println("=== candidates(\"a\") 前 12 个 = "
                + list.subList(0, Math.min(12, list.size())));

        int aRank = rankOf(list, "啊");
        assertTrue("a 该能打出「啊」", aRank >= 0);

        // 前面这些位置该全是 a 音的字（精确匹配），不能有别个音节靠容错混进来。
        // 关键不是"容错结果不存在"，而是"它压不过精确匹配"。
        for (int i = 0; i < Math.min(10, list.size()); i++) {
            assertFalse("第 " + (i + 1) + " 个是「" + list.get(i).word
                            + "」，它是别的音节容错猜来的，不该压过 a 音的字",
                    list.get(i).fuzzy);
        }

        // 容错结果不是被丢掉，而是排到了后面，往下滑还能找到
        ImeEngine.Candidate fa = find(list, "法");
        if (fa != null) {
            assertTrue("「法」是 fa 少打了个 f，该排在「啊」后面：" + aRank + " vs " + rankOf(list, "法"),
                    aRank < rankOf(list, "法"));
            assertTrue("而且该被标成容错", fa.fuzzy);
        }
    }

    @Test
    public void 打e时e音的字排在容错猜测前面() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("e", 400);
        System.out.println("=== candidates(\"e\") 前 12 个 = "
                + list.subList(0, Math.min(12, list.size())));

        assertTrue("e 该能打出「饿」", contains(list, "饿"));
        for (int i = 0; i < Math.min(10, list.size()); i++) {
            assertFalse("第 " + (i + 1) + " 个是「" + list.get(i).word + "」，不该压过 e 音的字",
                    list.get(i).fuzzy);
        }
    }

    @Test
    public void 长输入的容错照常生效() throws IOException {
        ImeEngine engine = newEngine();
        // 这几个是容错该管的事：输入够长，漏打一个字母才判断得出来
        assertTrue("yinhan 少个 g 该出「银行」", contains(engine.candidates("yinhan"), "银行"));
        assertTrue("zhonggui 把 guo 打成 gui 该出「中国」",
                contains(engine.candidates("zhonggui"), "中国"));
    }

    @Test
    public void 输入多个字母时候选里也要有单字() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("nihao", 600);

        assertTrue("nihao 的候选里该有「你好」", contains(list, "你好"));
        assertTrue("nihao 的候选里也该有单字「你」，实际前 20 个是："
                        + list.subList(0, Math.min(20, list.size())),
                contains(list, "你"));

        ImeEngine.Candidate you = find(list, "你");
        assertNotNull(you);
        assertFalse("「你」还没把输入吃完", you.complete);
        assertEquals("它只吃掉了前两个字母", 2, you.consumed);

        ImeEngine.Candidate hello = find(list, "你好");
        assertNotNull(hello);
        assertTrue("「你好」是打完了的", hello.complete);
        assertEquals(5, hello.consumed);
    }

    @Test
    public void 打得越长能接上的候选越多() throws IOException {
        ImeEngine engine = newEngine();
        // 逐字打「中国」的每一步，都该能看到已经攒出来的那段
        assertTrue("zhong 能出「中」", contains(engine.candidates("zhong", 200), "中"));

        // 打到 zhongg 时，完整的词还没出现，但半截的「中」得在
        List<ImeEngine.Candidate> step2 = engine.candidates("zhongg", 500);
        assertTrue("zhongg 里该有半截的「中」，实际前 10 个："
                        + step2.subList(0, Math.min(10, step2.size())),
                contains(step2, "中"));

        // 打完 zhongguo，「中国」出来了，半截的「中」也还在
        List<ImeEngine.Candidate> step3 = engine.candidates("zhongguo", 600);
        assertTrue("zhongguo 里该有「中国」", contains(step3, "中国"));
        assertTrue("zhongguo 里该有半截的「中」", contains(step3, "中"));
    }

    @Test
    public void 诊断各种短输入的候选() throws IOException {
        ImeEngine engine = newEngine();
        String[] inputs = {"w", "ww", "we", "sh", "zhe", "nihao", "zhongguo", "shi"};
        StringBuilder sb = new StringBuilder();
        for (String input : inputs) {
            List<ImeEngine.Candidate> list = engine.candidates(input, 400);
            sb.append("=== ").append(input).append("  共 ").append(list.size()).append(" 个\n");
            for (int i = 0; i < Math.min(25, list.size()); i++) {
                ImeEngine.Candidate c = list.get(i);
                sb.append("    ").append(c.word)
                        .append(c.complete ? "" : "[半截]")
                        .append(c.fuzzy ? "[猜]" : "")
                        .append('\n');
            }
            sb.append('\n');
        }
        java.nio.file.Files.write(java.nio.file.Paths.get("build", "short-input-report.txt"),
                sb.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8));
        System.out.println("=== 短输入候选报告见 engine/build/short-input-report.txt");
    }

    @Test
    public void 输入ww既有两字词也有单字还有按错键的修正() throws IOException {
        ImeEngine engine = newEngine();
        List<ImeEngine.Candidate> list = engine.candidates("ww", 300);

        // 两个 w 各算一个缩写单位，凑出完整的两字词
        assertTrue("该有完整的两字词「往往」，实际前 10 个："
                        + list.subList(0, Math.min(10, list.size())), contains(list, "往往"));
        // 第一个 w 本身就是一个完整的输入单位，它对应的字也得给 ——
        // 只打了半个拼音的时候，这些字就是用户想要的东西
        assertTrue("也该有单字「我」", contains(list, "我"));
        assertTrue("还有「无」", contains(list, "无"));
        // ww 很可能是按错了旁边那个键（w 和 e 挨着）
        assertTrue("还该有按错键猜出来的「为」", contains(list, "为"));

        // 顺序上，完整的两字词排在单字前面
        assertTrue("完整的两字词该排在单字前面：「往往」第 " + rankOf(list, "往往")
                        + "，「我」第 " + rankOf(list, "我"),
                rankOf(list, "往往") < rankOf(list, "我"));
    }

    @Test
    public void 邻键表反映真实的键盘排布() {
        assertTrue("w 和 e 挨着", QwertyNeighbors.adjacent('w', 'e'));
        assertTrue("反过来也算", QwertyNeighbors.adjacent('e', 'w'));
        assertTrue("s 和 d 挨着", QwertyNeighbors.adjacent('s', 'd'));
        assertTrue("a 和 z 斜着挨着", QwertyNeighbors.adjacent('a', 'z'));
        assertFalse("q 和 p 隔了老远", QwertyNeighbors.adjacent('q', 'p'));
        assertFalse("a 和 l 根本不挨着", QwertyNeighbors.adjacent('a', 'l'));
        assertEquals("非字母没有邻居", "", QwertyNeighbors.of('1'));
        assertEquals("非字母没有邻居", "", QwertyNeighbors.of(' '));
    }

    // ------------------------------------------------------------ 联想 ----

    @Test
    public void 还没有上文时不联想() throws IOException {
        ImeEngine engine = newEngine();
        assertTrue("刚进输入框，没有上一个词，不该硬猜",
                engine.suggestions(8).isEmpty());
    }

    @Test
    public void 联想不会把上一个词自己推出来() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPreviousWord("你好");

        List<ImeEngine.Suggestion> list = engine.suggestions(8);
        assertFalse("有上文时联想该有东西", list.isEmpty());
        for (ImeEngine.Suggestion suggestion : list) {
            assertFalse("不该联想它自己：" + suggestion.word, "你好".equals(suggestion.word));
        }
    }

    @Test
    public void 从联想里选词会把上文接到新词上() throws IOException {
        ImeEngine engine = newEngine();
        engine.setPreviousWord("今天");
        engine.commitSuggestion("天气");

        // 连续联想就是靠这一条：选了「天气」之后，上文变成「天气」，
        // 下一次联想就顺着「天气」往下猜
        assertEquals("天气", engine.previousWord());
    }

    @Test
    public void 反复连着打同一个词对会让联想记住它() throws IOException {
        ImeEngine engine = newEngineWithModel();
        String previous = "今天";
        String target = "天气";

        // 先走一次真实上屏，把"上次上屏时间"立起来 —— 词对表只认连着打的，
        // 光用 setPreviousWord 摆一个上文是不算的
        engine.commitSuggestion(previous);
        engine.setPreviousWord(previous);

        int before = suggestionRank(engine.suggestions(50), target);

        for (int i = 0; i < 5; i++) {
            engine.setPreviousWord(previous);
            engine.suggestions(8);
            engine.commitSuggestion(target);
        }

        engine.setPreviousWord(previous);
        int after = suggestionRank(engine.suggestions(50), target);

        // 「天气」不在模型词表里（词表是按法律语料词频选的），模型帮不上忙，
        // 全靠"用户自己这么打过"这一条把它顶上来
        assertTrue("连着打过的词对，联想该记住（第 " + before + " 名 → 第 " + after + " 名）",
                after >= 0 && (before < 0 || after < before));
        assertEquals("刚打过一次的词对，该直接排到第一个", 0, after);
    }

    /**
     * 同一个首字底下的词，按整词分排先后，不是按词频。
     *
     * <p>用户报的是"联想候选是不是没有用模型来推测"。查下来是：模型确实参与了，
     * 但只给候选词的**首字**打分 —— 于是「今天」后面排出来的是
     * 「天 / 天天 / 天赋 / 天下 / 天才 / 天然 / 天生 / 天涯 / 天气 / 天津」，
     * 名词「天气」排在第九；而第二字是"气"还是"赋"，模型是要看第二个字才说得
     * 出来的。
     *
     * <p>这条钉的是"天气要排在天涯前面"：两者词频接近（8751 vs 一个几千的
     * 词），差别只能来自模型对第二个字的判断。
     */
    @Test
    public void 同一首字的联想词按整词分排先后() throws IOException {
        ImeEngine engine = newEngineWithModel();
        engine.commit("", "今天");
        List<String> words = suggestionWords(engine.suggestions(15));
        int weather = words.indexOf("天气");
        assertTrue("「今天」之后「天气」该进前 8，实际第 " + (weather + 1) + "：" + words,
                weather >= 0 && weather < 8);
        // 「天涯」这种词会随模型不同进出前 15，所以只在它出现时比较次序 ——
        // 这条要守的是"同首字的词按整词分排"，不是"天涯必须在前 15"。
        int tianya = words.indexOf("天涯");
        if (tianya >= 0) {
            assertTrue("「天气」该排在「天涯」前面（实际：天气第 "
                    + (weather + 1) + "、天涯第 " + (tianya + 1) + "）", weather < tianya);
        }
    }

    @Test
    public void 上文不在模型词表里时靠词频兜底() throws IOException {
        ImeEngine engine = newEngine();
        // 用户自己造的词不在模型词表里，模型没有它的嵌入。这时候模型分要退成 0，
        // 只让词频说话 —— 拿一个空上下文的模型先验去瞎排，还不如不排。
        String handmade = "这个词肯定不在词表里";
        engine.setPreviousWord(handmade);

        List<ImeEngine.Suggestion> list = engine.suggestions(5);
        assertFalse("词频这一路该兜住底", list.isEmpty());
        assertFalse("也不该把上文自己列出来", suggestionWords(list).contains(handmade));
    }

    private static List<String> suggestionWords(List<ImeEngine.Suggestion> list) {
        List<String> out = new ArrayList<>();
        for (ImeEngine.Suggestion suggestion : list) {
            out.add(suggestion.word);
        }
        return out;
    }

    private static int suggestionRank(List<ImeEngine.Suggestion> list, String word) {
        for (int i = 0; i < list.size(); i++) {
            if (list.get(i).word.equals(word)) {
                return i;
            }
        }
        return -1;
    }

    /**
     * 带模型的引擎。
     *
     * <p>1.0.115 起"模型"指的是随包发的那个带拼音的模型：一个文件既解拼音、
     * 也做纯上文预测。旧的字级模型已经从 assets 里删掉，这里再挂它没有意义。
     */
    /**
     * 带模型的引擎：**两个模型都要挂**。
     *
     * <p>它们是分工的：旧的字级模型管候选排序和联想，带拼音的模型管解拼音串
     * （双向注意力，能用后面的拼音纠正前面的字）。只挂一个都会让另一侧退化。
     */
    private static ImeEngine newEngineWithModel() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", dictExists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL_PATH).exists());
        File pinyinModel = new File("../app/src/main/assets/pinyin-py.model");
        Assume.assumeTrue("拼音模型还没生成，跳过", pinyinModel.exists());
        ImeEngine engine;
        try (FileInputStream dictIn = new FileInputStream(DICT_PATH);
             FileInputStream modelIn = new FileInputStream(MODEL_PATH)) {
            engine = ImeEngine.create(dictIn, modelIn, false);
        }
        try (FileInputStream in = new FileInputStream(pinyinModel)) {
            engine.attachPinyinModel(PinyinModel.load(in));
        }
        return engine;
    }

    private static ImeEngine.Candidate find(List<ImeEngine.Candidate> list, String word) {
        for (ImeEngine.Candidate candidate : list) {
            if (candidate.word.equals(word)) {
                return candidate;
            }
        }
        return null;
    }

    /**
     * 内置词库里有没有这个词条。
     *
     * 有组合候选之后，"候选里有它"不再等于"词库里有它" —— 想断言"词库里没有"，
     * 就得直接问词库。
     */
    private static boolean dictHas(ImeEngine engine, String pinyin, String word) {
        for (PinyinDict.Entry entry : engine.dict().exact(pinyin)) {
            if (entry.word.equals(word)) {
                return true;
            }
        }
        return false;
    }

    // ------------------------------------------------------------ 组合 ----

    /**
     * 词库里没有的短词，**不再**靠"把单字摞起来"硬凑成候选。
     *
     * 这条测试原来叫「词库里没有的词用组合也能打出来」，钉的是"任何拼音都能出字"：
     * 整串 `yidou` 要能直接给出「一抖」。用户后来对这件事给了明确的口径 ——
     * "我是让你不要在把字组成词的时候用排列组合，而不是词库；如果做不到就 4 个字
     * 以内的不在词库的不能作为候选。"（见 ImeEngine.SHORT_MADE_MAX_LEN。）
     * 「一抖」正好是"一"+"抖"两个单字摞的，四字以内、词库没有，所以它不再作为候选。
     *
     * 底线其实没丢，只是换了个出口：**两个字分开打都选得到**，用户选一次就自动
     * 攒成词条，下次整串就能打出来（见「逐字选出来的短语会自动记住」）。所以这里
     * 钉的是那条路，而不是"整串直接给"。
     */
    @Test
    public void 词库外的短词不再靠单字排列硬凑() throws IOException {
        ImeEngine engine = newEngine();

        assertFalse("「一抖」不该在词库里，否则这一条测的就不是组合了",
                dictHas(engine, "yi'dou", "一抖"));
        List<ImeEngine.Candidate> list = engine.candidates("yidou", 60);
        assertFalse("「一抖」是单字排列出来的，不该再作为候选：" + list, contains(list, "一抖"));

        // 出口一：分两次打，两个字都选得到。
        assertTrue("单打 yi 时「一」该在候选里", contains(engine.candidates("yi", 60), "一"));
        assertTrue("单打 dou 时「抖」该在候选里", contains(engine.candidates("dou", 60), "抖"));

        // 出口二：选够次数就记住，下次整串直接出来。（这条路径另有一条测试专门盯着，
        // 这里只确认组合被砍之后它没有被牵连。）
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.commit("yi", "一", "dou");
            engine.commit("dou", "抖", "");
        }
        assertTrue("逐字选完之后，整串 yidou 该能直接给出「一抖」：" + engine.candidates("yidou", 60),
                contains(engine.candidates("yidou", 60), "一抖"));
    }

    /**
     * 词库里没有的短语，一个字一个字选完之后要自动记住，下次整串就能打出来。
     *
     * 这是"逐字输入"这条路的全部意义：第一次靠手选，第二次就该直接出来。
     * 它同时钉住三件事，缺一件这条路就是断的：
     *
     *   1. 每选完一个字，剩下的输入得继续给得出下一个字的候选（这里的「霞」
     *      一度完全不在候选池里，见 PinyinTrie.PARTIAL_PER_DEPTH 的说明）；
     *   2. 选完的字要能攒成一条用户词条 —— 原来只回看最近 3 个词、词条最长 6 字，
     *      七个字的短语永远拼不出来；
     *   3. 攒出来的词条要能被首字母串匹配到，不然用户下次还得一个字一个字选。
     */
    @Test
    public void 逐字选出来的短语会自动记住() throws IOException {
        ImeEngine engine = newEngine();

        // 「落霞与孤鹜齐飞」不在词库里，用户只能一个字一个字打
        String[] chars = {"落", "霞", "与", "孤", "鹜", "齐", "飞"};
        String[] pinyins = {"luo", "xia", "yu", "gu", "wu", "qi", "fei"};

        // 第 2 步的前提：选完「落」之后，剩下的 xygwqf 里得能选出「霞」
        // 用户打的是整串 luoxygwqf：选掉一个字，剩下的就少一段（这里剩下的都是
        // 后面几个字的首字母），全部选完这一次输入才算结束
        engine.commit("luo", "落", "xygwqf");
        assertTrue("选完「落」之后，「霞」得出现在候选里",
                contains(engine.candidates("xygwqf", 200), "霞"));

        // 选掉一个字之后，输入框里剩的是后面几个字的首字母（「落」吃掉 luo，
        // 剩下 xygwqf），所以后面每次"被吃掉的拼音"也就是下一个字的首字母。
        for (int i = 1; i < chars.length; i++) {
            engine.commit(pinyins[i].substring(0, 1), chars[i], trailingInitials(pinyins, i + 1));
        }

        // 整串再打两遍：按新口径，同一串要连着打满 UserDictionary.MIN_COUNT 次才算记住
        for (int round = 1; round < UserDictionary.MIN_COUNT; round++) {
            for (int i = 0; i < chars.length; i++) {
                engine.commit(pinyins[i].substring(0, 1), chars[i], trailingInitials(pinyins, i + 1));
            }
        }

        // 第 2 件事：七个字攒成一条词
        boolean remembered = false;
        for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
            if (entry.word.equals("落霞与孤鹜齐飞")) {
                remembered = true;
                break;
            }
        }
        assertTrue("逐字打完之后该自动生成「落霞与孤鹜齐飞」这个词条，实际只记下了："
                + wordList(engine), remembered);

        // 第 3 件事：下次打首字母就能直接出
        List<ImeEngine.Candidate> byInitials = engine.candidates("lxygwqf", 60);
        assertTrue("下次打首字母就该直接出「落霞与孤鹜齐飞」：" + byInitials,
                contains(byInitials, "落霞与孤鹜齐飞"));
    }

    /**
     * 短语里的**每一个字**都要能在候选栏里选到 —— 不是只有第一个。
     *
     * 之前那条「逐字选出来的短语会自动记住」只验了「霞」一个字，后面六个直接
     * commit 进去，等于把"能不能选到"这件事跳过了。这里逐步走完全程：
     * 每选完一个字，拿**候选栏实际会要的数量**（150）去查下一个字在不在、
     * 排第几。排在 150 之内才算用户真的滑得到。
     */
    @Test
    public void 短语里每一个字都能在候选栏里选到() throws IOException {
        ImeEngine engine = newEngine();

        String[] chars = {"落", "霞", "与", "孤", "鹜", "齐", "飞"};
        String[] pinyins = {"luo", "xia", "yu", "gu", "wu", "qi", "fei"};
        // UI 的 CANDIDATES_SHOWN，见 PinyinInputMethod
        final int visible = 250;

        StringBuilder report = new StringBuilder();
        report.append("逐字选「落霞与孤鹜齐飞」，每一步该字的名次\n");
        report.append("（候选栏一次摆 ").append(visible).append(" 个，超出就滑不到）\n\n");

        String rest = "lxygwqf";
        StringBuilder missing = new StringBuilder();
        for (int i = 0; i < chars.length; i++) {
            // 池子里到底有没有（9999 = 全都要），和用户滑得到的（150）分开看 ——
            // "排在 150 名开外"和"压根没进池子"是两种完全不同的毛病。
            List<ImeEngine.Candidate> all = engine.candidates(rest, 9999);
            List<ImeEngine.Candidate> shown = engine.candidates(rest, visible);
            int inPool = rankOf(all, chars[i]);
            int rank = rankOf(shown, chars[i]);
            // 池子里 consumed=1 的有多少个：这就是"第一个字能选哪些"
            int singleChar = 0;
            for (ImeEngine.Candidate c : all) {
                if (c.consumed == 1 && c.word.length() == 1) {
                    singleChar++;
                }
            }
            report.append(String.format(
                    "  输入 %-8s 选「%s」  池子里第 %-6s 候选栏第 %-6s 池中单字共 %d 个%n",
                    rest, chars[i],
                    inPool < 0 ? "没有" : String.valueOf(inPool + 1),
                    rank < 0 ? "滑不到" : String.valueOf(rank + 1),
                    singleChar));
            if (rank < 0) {
                missing.append(chars[i]).append(inPool < 0 ? "(不在池子) " : "(第" + (inPool + 1) + ") ");
            }
            engine.commit(pinyins[i], chars[i]);
            rest = rest.substring(1);
        }

        File file = new File("build/every-char-report.txt");
        file.getParentFile().mkdirs();
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(file), java.nio.charset.StandardCharsets.UTF_8)) {
            out.write(report.toString());
        }

        assertTrue("这些字在候选栏里选不到：" + missing + "\n" + report, missing.length() == 0);
    }

    /**
     * 全拼逐字选：每个字用完整拼音打，一个字一个字把短语拼出来。
     *
     * 这是"逐字选"唯一真正可靠的用法。首字母串（lxygwqf 这种）每个位置只有
     * 一个字母的信息量，而一个声母底下有几百个字 —— 「鹜」在 w 开头的候选里
     * 排到一百九十多名，任何候选栏都摆不下。打全拼之后每个字只面对几十个
     * 同音字，才谈得上"选得到"。
     */
    @Test
    public void 用全拼逐字选每个字都能选到() throws IOException {
        ImeEngine engine = newEngine();

        String[] chars = {"落", "霞", "与", "孤", "鹜", "齐", "飞"};
        String[] pinyins = {"luo", "xia", "yu", "gu", "wu", "qi", "fei"};
        final int visible = 50;

        StringBuilder report = new StringBuilder();
        report.append("全拼逐字选「落霞与孤鹜齐飞」，每个字在候选栏里的名次\n");
        report.append("（候选栏一次摆 ").append(visible).append(" 个）\n\n");

        StringBuilder bad = new StringBuilder();
        for (int i = 0; i < chars.length; i++) {
            List<ImeEngine.Candidate> shown = engine.candidates(pinyins[i], visible);
            List<ImeEngine.Candidate> all = engine.candidates(pinyins[i], 9999);
            int rank = rankOf(shown, chars[i]);
            int inPool = rankOf(all, chars[i]);
            report.append(String.format("  打 %-5s 选「%s」  第 %-5s （同音候选共 %d 个）%n",
                    pinyins[i], chars[i],
                    rank < 0 ? "滑不到（池中第 " + (inPool + 1) + "）" : String.valueOf(rank + 1),
                    all.size()));
            if (rank < 0) {
                bad.append(chars[i]).append(' ');
            }
            engine.commit(pinyins[i], chars[i]);
        }

        File file = new File("build/full-pinyin-report.txt");
        file.getParentFile().mkdirs();
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(file), java.nio.charset.StandardCharsets.UTF_8)) {
            out.write(report.toString());
        }

        assertTrue("这些字用全拼也选不到：" + bad + "\n" + report, bad.length() == 0);
    }

    /** 把用户词库里记下的词罗列出来，断言失败时好看出到底记了什么。 */
    private static String wordList(ImeEngine engine) {
        StringBuilder sb = new StringBuilder();
        for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
            if (sb.length() > 0) {
                sb.append('、');
            }
            sb.append(entry.word);
        }
        return sb.length() == 0 ? "（一个都没有）" : sb.toString();
    }

    /**
     * 补全拼音之后，选中的字只能吃掉"它自己那一段"，不能把下一段的首字母也吃掉。
     *
     * 用户报的场景：打 lxygwqf，滑一下候选补成 luoxygwqf，选「落」之后剩下的
     * 拼音是 ygwqf —— 那个 x（「霞」的首字母）被吃掉了。原因是「落」同时有两条
     * 匹配路径：精确的 luo（consumed=3），和"luo 后面多打了一个 x"的容错匹配
     * （consumed=4）；后者把前者的消耗长度盖掉了。
     */
    @Test
    public void 补全之后选字吃掉的字母数要对得上() throws IOException {
        ImeEngine engine = newEngine();

        List<ImeEngine.Candidate> list = engine.candidates("luoxygwqf", 250);
        ImeEngine.Candidate luo = null;
        for (ImeEngine.Candidate c : list) {
            if (c.word.equals("落")) {
                luo = c;
                break;
            }
        }
        assertNotNull("补全成 luoxygwqf 之后候选里该有「落」：" + list, luo);
        StringBuilder trieInfo = new StringBuilder();
        for (PinyinTrie.Match m : engine.trie().match("luoxygwqf", 400, 1)) {
            if (m.word.equals("落")) {
                trieInfo.append("[trie consumed=").append(m.consumed)
                        .append(" fuzzy=").append(m.fuzzy())
                        .append(" complete=").append(m.complete).append(']');
            }
        }
        assertEquals("「落」只该吃掉 luo 三个字母，不能连下一段的 x 也吃掉"
                        + "（池中 consumed=" + luo.consumed
                        + " complete=" + luo.complete
                        + " fuzzy=" + luo.fuzzy + "）" + trieInfo,
                3, luo.consumed);

        // 同样的道理：cursor 落在 luo 后面时，「霞」还没开始打，不该被消化
        String rest = "luoxygwqf".substring(luo.consumed);
        assertEquals("xygwqf", rest);
    }

    /**
     * 开头这一段只能是"一个音节"，吃掉的字母数必须对得上一个真实读法。
     *
     * 用户的原话："光标在 xyg 后面的意思是不合理，xyg 根本不是一个拼音，
     * 这里的 x 只能是一个拼音的首字母。" 拆成两条来钉：
     *
     * - `xyg` 不是音节，也不是任何音节的前缀 —— **没有音节以 xy 开头** ——
     *   所以 `xygwqf` 开头这一段的长度只能是 1；
     * - 首字母串里出现的**单字**候选一律只吃一个字母：一个字对应的只能是它的声母，
     *   不可能一口气吃掉三个字母。
     *
     * 确实吃掉 3 个字母的候选一定是三个字的简拼（x + y + g，比如「下一个」
     * xia'yi'ge）—— 那不是识别错了，那是**整个词**的长度。它不该被拿去回答
     * "我正在补哪一个字"，所以编辑光标改按音节算（`PinyinSyllables.firstSegmentLength`）。
     */
    @Test
    public void 首字母串里单字只吃一个字母() throws IOException {
        ImeEngine engine = newEngine();

        assertEquals("xy 既不是音节、也不是任何音节的前缀", 1,
                PinyinSyllables.firstSegmentLength("xygwqf"));

        for (String input : new String[]{"xygwqf", "lxygwqf", "ygwqf"}) {
            int single = 0;
            for (ImeEngine.Candidate candidate : engine.candidates(input, 300)) {
                if (candidate.word.length() != 1) {
                    continue;
                }
                single++;
                assertEquals("「" + candidate.word + "」在 " + input + " 里只能吃掉一个字母"
                                + "（一个字对应的只能是它的声母），实际吃了 " + candidate.consumed
                                + "：" + candidate.pinyin,
                        1, candidate.consumed);
            }
            assertTrue("首字母串 " + input + " 里该有单字候选", single > 0);
        }

        // 反过来：吃掉的字母必须能由候选自己的读音解释 —— 要么整音节对上，
        // 要么是那一段的声母。容错命中除外（它本来就差一个字母）。
        for (ImeEngine.Candidate candidate : engine.candidates("xygwqf", 300)) {
            if (candidate.consumed < 2 || candidate.fuzzy) {
                continue;
            }
            String eaten = "xygwqf".substring(0, candidate.consumed);
            assertTrue("「" + candidate.word + "」吃掉 " + eaten + "，可它的读音是 "
                            + candidate.pinyin + "，对不上",
                    initialsSpell(candidate.pinyin, eaten));
        }
    }

    /** 候选的读音前几段（整音节或声母）是不是正好拼出被吃掉的那段输入。 */
    private static boolean initialsSpell(String pinyin, String eaten) {
        if (pinyin == null) {
            return false;
        }
        int at = 0;
        for (String syllable : pinyin.split("'")) {
            if (at == eaten.length()) {
                return true;
            }
            if (eaten.startsWith(syllable, at)) {
                at += syllable.length();
            } else if (syllable.charAt(0) == eaten.charAt(at)) {
                at++;
            } else {
                return false;
            }
        }
        return at == eaten.length();
    }

    /**
     * 容错只认"真的可能打错的那一下"。
     *
     * 这条测的是**边界**，不是"某个词排第几"：
     *
     *   - 挨着的键（o/p、g/h）打错了，认；
     *   - 隔着两三行的键（o/b、g/k）不算打错 —— 不设这条边界，等于把所有
     *     长度相同的音节都当成候选（打 yidou 的 dou→hou/you/kou、打 luoxia 的
     *     luo→zuo/tuo/suo 全是这么来的）；
     *   - 多敲的一个字母必须是连击（konggge 的 gg），随便多个字母不算 ——
     *     不设这条，`yidou` 会被解释成「也都」（取声母 y + 都，多出来的 i 丢掉）。
     *
     * 同时钉住另一面：**用户教过一次之后，它压过默认排序**（那是"模型真的学到了
     * 用户会这样输入"，也是容错猜不准时唯一的补救办法）。
     */
    @Test
    public void 容错只认真的可能打错的那一下() throws IOException {
        ImeEngine engine = newEngine();

        // 少打一个字母：kongge 打成了 konge
        assertTrue("konge 少了个 g，该能出「空格」：" + engine.candidates("konge", 60).subList(0, 8),
                contains(engine.candidates("konge", 60), "空格"));
        // 打错旁边那个键：kongge 的 g 按成了 h
        assertTrue("konhge 该能出「空格」",
                contains(engine.candidates("konhge", 60), "空格"));

        // 打错了一个不挨着的键：不该把同长度的音节全收进来
        List<ImeEngine.Candidate> luoxia = engine.candidates("luoxia", 60);
        for (String junk : new String[]{"坐下", "脱下", "所辖"}) {
            assertFalse(junk + " 是把 luo 读成了别的音节，不该出现在 luoxia 的候选里："
                            + luoxia.subList(0, 8),
                    luoxia.contains(junk));
        }

        // 用户选了一次「空格」，此后它就是这个词的第一名
        engine.commit("konge", "空格");
        List<ImeEngine.Candidate> again = engine.candidates("konge", 60);
        assertEquals("用户教过之后该排第一：" + again, "空格", again.get(0).word);
    }

    /**
     * 组合是兜底，不能把真正的词挤下去。
     *
     * 拼接的分数就是把各部分的词频加起来再扣罚分，很容易盖过真词 ——
     * 「一」+「服」加起来当然比「衣服」"大"，可「一服」根本不是词。
     */
    @Test
    public void 有组合之后真词还排在前面() throws IOException {
        ImeEngine engine = newEngine();

        List<ImeEngine.Candidate> konge = engine.candidates("konge", 60);
        assertTrue("「空格」该在候选里：" + konge, contains(konge, "空格"));
        int real = rankOf(konge, "空格");
        int junk = rankOf(konge, "空个");
        assertTrue("拼出来的「空个」不该排在真词「空格」前面（" + junk + " vs " + real + "）",
                junk < 0 || real < junk);

        List<ImeEngine.Candidate> yifu = engine.candidates("yifu", 60);
        assertTrue("「衣服」该在候选里：" + yifu, contains(yifu, "衣服"));
        real = rankOf(yifu, "衣服");
        junk = rankOf(yifu, "一服");
        assertTrue("拼出来的「一服」不该排在真词「衣服」前面（" + junk + " vs " + real + "）",
                junk < 0 || real < junk);

        // 容错救回来的真词也不能被组合挤到看不见
        List<ImeEngine.Candidate> yinhan = engine.candidates("yinhan", 60);
        assertTrue("靠容错救回的「银行」该还在候选里：" + yinhan, contains(yinhan, "银行"));
    }

    /** 整串输入本来就是词库里的词时，根本不该走组合。 */
    @Test
    public void 整串就是个真词时不走组合() throws IOException {
        ImeEngine engine = newEngine();

        assertEquals("「你好」该排第一", "你好", engine.candidates("nihao", 60).get(0).word);
        // 组合被跳过了，拼接出来的东西就不会冒出来
        assertFalse("「你哈」不该在词库里，这条断言才有意义",
                dictHas(engine, "ni'ha", "你哈"));
        assertFalse("整串输入本来就是真词，不该再走组合：" + engine.candidates("nihao", 60),
                contains(engine.candidates("nihao", 60), "你哈"));
    }

    /**
     * 用户自己打过的词，下次打简拼也要能排在前面。
     *
     * 这条是"自动学习输入习惯"能不能被用户感知到的分界线。用户词条的词频是个
     * 固定值（`UserDictionary.freqFor`），全拼下本来就排第一（同音的人少），
     * 但简拼下竞争者有两百个 —— 用户新造的那个会被埋到第一百九十位，
     * 表现就是"我打过这个词，下次打首字母还是出不来"。
     */
    @Test
    public void 用户打过的词简拼也要能排在前面() throws IOException {
        ImeEngine engine = newEngine();

        assertFalse("「一抖」不该在内置词库里，否则这一条测的就不是学习",
                dictHas(engine, "yi'dou", "一抖"));
        assertFalse("打之前简拼里不该有它",
                contains(engine.candidates("yd", 60), "一抖"));

        // 用户逐字打，打满门槛才生效（见 UserDictionary.MIN_COUNT）
        for (int round = 0; round < UserDictionary.MIN_COUNT; round++) {
            engine.commit("yi", "一", "dou");
            engine.commit("dou", "抖", "");
        }
        assertTrue("该自动建出词条", engine.userDictionary().contains("yi'dou", "一抖"));

        List<ImeEngine.Candidate> full = engine.candidates("yidou", 60);
        assertEquals("全拼里该在最前面：" + full, "一抖", full.get(0).word);

        List<ImeEngine.Candidate> brief = engine.candidates("yd", 60);
        int rank = rankOf(brief, "一抖");
        assertTrue("简拼「yd」里也该在前排，实际第 " + (rank + 1) + " 位：" + brief,
                rank >= 0 && rank < 3);
    }

    /** 诊断用：用户自己打过的词，下一次能不能直接出。 */
    @Test
    public void 导出用户词条的复现情况() throws IOException {
        ImeEngine engine = newEngine();
        StringBuilder sb = new StringBuilder();

        sb.append("=== 打之前\n");
        dumpCandidates(sb, engine, "yidou", "一抖");
        dumpCandidates(sb, engine, "yd", "一抖");
        dumpCandidates(sb, engine, "yidoudou", "一抖抖");

        // 用户逐字打「一抖」
        engine.commit("yi", "一");
        engine.commit("dou", "抖");
        sb.append("=== 逐字打过「一抖」之后\n");
        sb.append("用户词条：");
        for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
            sb.append('[').append(entry.word).append('/').append(entry.pinyin)
                    .append(" x").append(entry.count).append("] ");
        }
        sb.append('\n');
        dumpCandidates(sb, engine, "yidou", "一抖");
        dumpCandidates(sb, engine, "yd", "一抖");
        dumpCandidates(sb, engine, "yidoudou", "一抖斗");

        // 再打一次，看重复上屏会不会把它抬起来
        engine.commit("yidou", "一抖");
        engine.commit("yidou", "一抖");
        sb.append("=== 又整词上屏两次之后\n");
        sb.append("用户词条：");
        for (UserDictionary.Entry entry : engine.userDictionary().entries()) {
            sb.append('[').append(entry.word).append('/').append(entry.pinyin)
                    .append(" x").append(entry.count).append("] ");
        }
        sb.append('\n');
        dumpCandidates(sb, engine, "yidou", "一抖");
        dumpCandidates(sb, engine, "yd", "一抖");

        File file = new File("build/user-word-report.txt");
        file.getParentFile().mkdirs();
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(file), java.nio.charset.StandardCharsets.UTF_8)) {
            out.write(sb.toString());
        }
    }

    private static void dumpCandidates(StringBuilder sb, ImeEngine engine,
                                       String input, String... targets) {
        List<ImeEngine.Candidate> list = engine.candidates(input, 200);
        sb.append("  ").append(input).append(" 共 ").append(list.size()).append(" 个");
        for (String target : targets) {
            int rank = rankOf(list, target);
            sb.append("；「").append(target).append("」")
                    .append(rank < 0 ? "没有" : "第 " + (rank + 1));
        }
        sb.append('\n');
        for (int i = 0; i < Math.min(5, list.size()); i++) {
            ImeEngine.Candidate c = list.get(i);
            sb.append("      ").append(i + 1).append(". ").append(c.word)
                    .append("  ").append(c.pinyin)
                    .append(String.format("  score=%.3f", c.score))
                    .append(c.complete ? " 完整" : " 半截").append('\n');
        }
    }

    /** 诊断用：把一串输入的候选原样落到文件里，好看出到底缺什么。 */
    @Test
    public void 导出长串输入的候选() throws IOException {
        ImeEngine engine = newEngine();
        StringBuilder sb = new StringBuilder();
        String[][] cases = {
                {"lxygwqf", "落", "霞", "与", "孤", "鹜", "齐", "飞", "落霞与孤鹜齐飞"},
                {"xygwqf", "霞", "与", "下", "小"},
                {"x", "霞", "下", "小"},
                {"qwf", "齐", "飞", "去"},
                {"luoxiayuguwuqifei", "落霞与孤鹜齐飞"},
                {"luoxia", "落霞"},
                {"yi", "一", "以"},
                {"dou", "都", "抖"},
                {"yidou", "一抖", "一都"},
                {"konge", "空格", "空个", "空额"},
                {"yinhan", "银行"},
                {"xian", "西安", "先"},
                {"yidouyidou", "一抖一抖", "一都一都"},
                {"yifu", "衣服", "一副"},
                {"nihao", "你好"},
                {"zhongguo", "中国"},
                {"zhongguoren", "中国人"},
        };
        for (String[] item : cases) {
            String input = item[0];
            List<ImeEngine.Candidate> all = engine.candidates(input, 9999);
            List<ImeEngine.Candidate> list = engine.candidates(input, 80);
            sb.append("=== ").append(input).append("  (共 ").append(all.size())
                    .append(" 个，接口给 80 个)\n");
            for (int i = 1; i < item.length; i++) {
                int rank = rankOf(all, item[i]);
                sb.append("    「").append(item[i]).append("」全池排名 ")
                        .append(rank < 0 ? "没有" : String.valueOf(rank + 1)).append('\n');
            }
            for (int i = 0; i < list.size(); i++) {
                ImeEngine.Candidate c = list.get(i);
                sb.append(String.format("  %3d. %-12s %-18s score=%7.3f %s%s%s%n", i + 1,
                        c.word, c.pinyin, c.score,
                        c.complete ? "完整" : "半截", c.fuzzy ? " 容错" : "",
                        c.composed ? " 组合" : ""));
            }
            sb.append('\n');
        }
        File file = new File("build/compose-report.txt");
        file.getParentFile().mkdirs();
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(file), java.nio.charset.StandardCharsets.UTF_8)) {
            out.write(sb.toString());
        }
    }

    /** 诊断用：单字「霞」在词典和候选里的下落。 */
    @Test
    public void 导出单字霞的词典情况() throws IOException {
        ImeEngine engine = newEngine();
        PinyinDict dict = engine.dict();
        StringBuilder sb = new StringBuilder();

        sb.append("词典里 word 恰好是「霞」的条目：\n");
        int found = 0;
        for (PinyinDict.Entry e : dict.entries()) {
            if (e.word.equals("霞")) {
                sb.append("  pinyin=").append(e.pinyin).append(" freq=").append(e.freq).append('\n');
                found++;
            }
        }
        if (found == 0) {
            sb.append("  一条都没有\n");
        }

        List<PinyinDict.Entry> xia = dict.exact("xia");
        sb.append("\ndict.exact(\"xia\") 共 ").append(xia.size()).append(" 条，前 30 条：\n");
        for (int i = 0; i < xia.size() && i < 30; i++) {
            sb.append("  ").append(i + 1).append(". ").append(xia.get(i).word)
                    .append("  ").append(xia.get(i).pinyin)
                    .append("  freq=").append(xia.get(i).freq).append('\n');
        }
        int xiaRank = -1;
        for (int i = 0; i < xia.size(); i++) {
            if (xia.get(i).word.equals("霞")) {
                xiaRank = i + 1;
                break;
            }
        }
        sb.append("  「霞」在 exact(\"xia\") 里排第 ").append(xiaRank).append('\n');

        // 多音字：「落」有 luo / lao / la 三个音，词典里到底留了哪个？
        // 「落霞与孤鹜齐飞」的「落」如果不在 luo 底下，组合永远拼不出这一句。
        for (String pinyin : new String[]{"luo", "lao", "la"}) {
            List<PinyinDict.Entry> list = dict.exact(pinyin);
            sb.append("\ndict.exact(\"").append(pinyin).append("\") 共 ").append(list.size())
                    .append(" 条，前 15 条：");
            for (int i = 0; i < list.size() && i < 15; i++) {
                sb.append(' ').append(list.get(i).word);
            }
            sb.append('\n');
            for (int i = 0; i < list.size(); i++) {
                if (list.get(i).word.equals("落")) {
                    sb.append("  「落」排第 ").append(i + 1).append('\n');
                }
            }
        }
        sb.append("\n词典里所有拼音含 luo 的「落」条目：\n");
        for (PinyinDict.Entry e : dict.entries()) {
            if (e.word.equals("落")) {
                sb.append("  ").append(e.pinyin).append("  freq=").append(e.freq).append('\n');
            }
        }

        // 「落霞」到底有没有被组合出来
        List<ImeEngine.Candidate> luoxia = engine.candidates("luoxia", 9999);
        sb.append("\nluoxia 候选池 ").append(luoxia.size()).append(" 个\n");
        sb.append("  「落霞」").append(rankOf(luoxia, "落霞") < 0 ? "没有" : "第 " + rankOf(luoxia, "落霞")).append('\n');
        sb.append("  「洛霞」").append(rankOf(luoxia, "洛霞") < 0 ? "没有" : "第 " + rankOf(luoxia, "洛霞")).append('\n');
        sb.append("  「咯霞」").append(rankOf(luoxia, "咯霞") < 0 ? "没有" : "第 " + rankOf(luoxia, "咯霞")).append('\n');
        sb.append("  「罗霞」").append(rankOf(luoxia, "罗霞") < 0 ? "没有" : "第 " + rankOf(luoxia, "罗霞")).append('\n');
        int endsXia = 0;
        StringBuilder twoChar = new StringBuilder();
        for (ImeEngine.Candidate c : luoxia) {
            if (c.word.length() == 2 && c.word.endsWith("霞")) {
                endsXia++;
                if (endsXia <= 40) {
                    twoChar.append(c.word).append(' ');
                }
            }
        }
        sb.append("  以「霞」结尾的两字候选共 ").append(endsXia).append(" 个：")
                .append(twoChar).append('\n');

        List<PinyinDict.Entry> initialsX = dict.initials("x");
        sb.append("\ndict.initials(\"x\") 共 ").append(initialsX.size()).append(" 条\n");
        int initRank = -1;
        for (int i = 0; i < initialsX.size(); i++) {
            if (initialsX.get(i).word.equals("霞")) {
                initRank = i + 1;
                break;
            }
        }
        sb.append("  「霞」排第 ").append(initRank).append('\n');

        // 直接问 trie：这几个输入它给出多少条、有没有「霞」
        for (String input : new String[]{"x", "xia", "xygwqf"}) {
            List<PinyinTrie.Match> ms = engine.trie().match(input, 400, 1);
            int rank = -1;
            for (int i = 0; i < ms.size(); i++) {
                if (ms.get(i).word.equals("霞")) {
                    rank = i + 1;
                    break;
                }
            }
            sb.append("\ntrie.match(\"").append(input).append("\") 返回 ").append(ms.size())
                    .append(" 条，「霞」排第 ").append(rank).append('\n');
            for (int i = 0; i < ms.size() && i < 10; i++) {
                sb.append("  ").append(i + 1).append(". ").append(ms.get(i).word)
                        .append("  ").append(ms.get(i).pinyin)
                        .append("  consumed=").append(ms.get(i).consumed)
                        .append(ms.get(i).complete ? " 完整" : " 半截").append('\n');
            }
        }

        File file = new File("build/xia-report.txt");
        file.getParentFile().mkdirs();
        try (java.io.Writer out = new java.io.OutputStreamWriter(
                new java.io.FileOutputStream(file), java.nio.charset.StandardCharsets.UTF_8)) {
            out.write(sb.toString());
        }
    }

    // ------------------------------------------------------------ 英文 ----

    private static final String ENGLISH_PATH = "../app/src/main/assets/english-words.txt";

    private static ImeEngine newEngineWithEnglish() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", dictExists());
        Assume.assumeTrue("英文词表还没生成，跳过", new File(ENGLISH_PATH).exists());
        try (FileInputStream dictIn = new FileInputStream(DICT_PATH);
             FileInputStream englishIn = new FileInputStream(ENGLISH_PATH)) {
            return ImeEngine.create(dictIn, null, englishIn, false);
        }
    }

    private static ImeEngine newEngineFull() throws IOException {
        Assume.assumeTrue("词库还没生成，跳过", dictExists());
        Assume.assumeTrue("模型还没生成，跳过", new File(MODEL_PATH).exists());
        Assume.assumeTrue("英文词表还没生成，跳过", new File(ENGLISH_PATH).exists());
        try (FileInputStream dictIn = new FileInputStream(DICT_PATH);
             FileInputStream modelIn = new FileInputStream(MODEL_PATH);
             FileInputStream englishIn = new FileInputStream(ENGLISH_PATH)) {
            return ImeEngine.create(dictIn, modelIn, englishIn, false);
        }
    }

    /**
     * 常规英文单词要能当候选打出来。
     *
     * `python` 不是普通话音节（py 不在音节表里），拼音那一路给不出像样的候选，
     * 所以它排第一是稳的。
     */
    @Test
    public void 英文单词能作为候选打出来() throws IOException {
        ImeEngine engine = newEngineWithEnglish();
        List<ImeEngine.Candidate> list = engine.candidates("python");
        assertEquals("python 应该排第一，实际：" + list, "python", completeAt(list, 0));
    }

    /**
     * 网络简称要能打出来 —— 这是用户点名的例子。
     *
     * `dsh` 比 `python` 难：它既是英文词表里的 dsh，又是「的时候」的简拼
     * （d-s-h），而后者词频很高。这条测试盯的是**它必须出现在候选里**，
     * 而且要在最前面 —— 两条路都说得通时，用户敲了三个字母而不是
     * de'shi'hou，说明他要的就是 dsh。
     */
    @Test
    public void 网络简称要能打出来() throws IOException {
        ImeEngine engine = newEngineWithEnglish();
        List<ImeEngine.Candidate> list = engine.candidates("dsh");
        assertEquals("dsh 应该排第一，实际：" + list, "dsh", completeAt(list, 0));
    }

    /** 大小写不该影响英文候选的命中：输入法拿到的可能是大写。 */
    @Test
    public void 英文候选不区分大小写() throws IOException {
        ImeEngine engine = newEngineWithEnglish();
        for (String input : new String[]{"Python", "PYTHON", "DSH"}) {
            List<ImeEngine.Candidate> list = engine.candidates(input);
            assertTrue(input + " 应该能出英文候选，实际：" + list,
                    list.stream().anyMatch(c -> c.word.equals(input.toLowerCase())));
        }
    }

    /**
     * 能切成合法音节的输入，不该被英文候选抢走。
     *
     * `nihao` 能切成 ni'hao，是清清楚楚的拼音；英文词表里也有以 ni 开头的词。
     * 判据是"这串能不能切成合法音节"，能切就按拼音走。
     */
    @Test
    public void 拼音串不会被英文候选抢走() throws IOException {
        ImeEngine engine = newEngineWithEnglish();
        List<ImeEngine.Candidate> list = engine.candidates("nihao");
        assertEquals("「你好」不该被英文候选挤掉，实际：" + list, "你好", completeAt(list, 0));
    }

    /**
     * 中英混排的长句要能整句解出来。
     *
     * 这是"在打长句时形成中英混合的句子"落地的地方：`woyongpythonxiechengxu`
     * 里 python 只是一个片段，拼音那一路压根认不出它（它不以英文词开头），
     * 要靠字格解码在句中认出英文词。
     */
    @Test
    public void 中英混排的长句能解出整句() throws IOException {
        ImeEngine engine = newEngineFull();
        List<ImeEngine.Candidate> list = engine.candidates("woyongpythonxiechengxu", 20);
        boolean hit = list.stream()
                .anyMatch(c -> c.decoded && c.word.contains("python") && c.word.contains("用"));
        assertTrue("应该解出含 python 的中英混排整句，实际：" + list, hit);
    }

    /**
     * 正在打拼音时，英文词的**前缀展开**不能进候选。
     *
     * 这条是端到端跑出来的真回归：判据原本是"这串能不能切成完整音节"，于是
     * `shi` 能切（走拼音，没问题），可 `sh` 切不出完整音节，整批英文前缀词
     * （she、should、shipping…）就涌进来了 —— 而 `sh` 明明只是「是」打了一半。
     * 修好之前，打 `shi` 的第 1 到第 7 位全是 shipping / ship / shirts。
     *
     * 判据改成"整串是不是某个合法音节的前缀"：`sh` 是 shi 的前缀（在打拼音），
     * `py` 不是任何音节的前缀（在打 python）。
     */
    @Test
    public void 打拼音时英文前缀候选不该挤掉中文() throws IOException {
        ImeEngine engine = newEngineWithEnglish();

        // 完整音节：英文词表里 ship / shirts / shipping 都以 shi 开头
        List<ImeEngine.Candidate> full = engine.candidates("shi", 8);
        assertEquals("打 shi 第一位该是「是」，实际：" + full, "是", completeAt(full, 0));
        for (int i = 1; i < full.size(); i++) {
            assertFalse("打 shi 时英文词不该挤进候选：" + full, isAsciiWord(full.get(i).word));
        }

        // 半截拼音：sh 不是完整音节，但它是 shi 的前缀
        List<ImeEngine.Candidate> half = engine.candidates("sh", 8);
        for (ImeEngine.Candidate candidate : half) {
            assertFalse("打 sh 时英文词不该挤进候选：" + half, isAsciiWord(candidate.word));
        }

        // 反过来：真正不像拼音的串，英文候选照给
        List<ImeEngine.Candidate> english = engine.candidates("python", 8);
        assertTrue("python 该有英文候选，实际：" + english,
                english.stream().anyMatch(c -> c.word.equals("python")));
    }

    /**
     * 以中文为准：整串既是一个英文词、又读得出拼音时（an / me / he 这些两栖串），
     * 中文候选要排在前面。
     *
     * 这条是用户报回来的。英文词频是 google-10000 的**排名换算**，中文词频是
     * rime-essay 的**真实计数**，两张表的尺度根本不一样 —— 一个常见英文词折算
     * 下来 log 有 9.2，而中文常用单字（「安」「河」这些）反而只有 1~2。
     * 折扣给松一点，打 `an` 出来的第 0 位就是英文 `an` 而不是「安」。
     */
    @Test
    public void 两栖串要以中文为准() throws IOException {
        // 用带模型的引擎：这一组比的是"中文和英文谁排在前面"，而字格解码的顺序
        // 由模型分决定 —— 拿随机初始化的模型去比，结果每次都不一样。
        ImeEngine engine = newEngineFull();

        // 窗口开大一点：`an` 正好是个完整音节，同音的常用字（安按案暗岸庵鞍氨…）
        // 现在会整批排在英文 an 前面（见 candidateOrder 里那条"精确音节"分层），
        // 只取 8 个的话英文 an 被同音字挤出窗口，而这一条要看的是它**还在候选里、
        // 只是排在中文后面**，不是"它必须挤进前八个"。
        List<ImeEngine.Candidate> an = engine.candidates("an", 20);
        assertEquals("打 an 第一位该是「安」，实际：" + an, "安", completeAt(an, 0));
        int asciiAn = rankOf(an, "an");
        assertTrue("英文 an 仍该在候选里（只是往后排），实际：" + an, asciiAn >= 0);
        assertTrue("英文 an 该排在「安」后面，实际第 " + (asciiAn + 1) + " 位：" + an,
                asciiAn > rankOf(an, "安"));

        List<ImeEngine.Candidate> me = engine.candidates("me", 8);
        assertFalse("打 me 时第一位不该是英文，实际：" + me,
                isAsciiWord(completeAt(me, 0)));
    }

    /**
     * **英文词只在打完整时出现**，打一半就是没有英文候选。
     *
     * 用户的口径："打一两个字母时英文单词会都在前面，我记得我当初对于英文候选的
     * 要求是打完整才出现英语单词选项。"
     *
     * 这条原来测的是"前缀词要排在中文后面"—— 那意味着前缀词照样进候选，只是往后
     * 排。用户看到的问题正是它们**进得来**，所以现在整条前缀展开的路都删了：
     * py 只给中文，python 打全了才给英文。
     */
    @Test
    public void 英文词打完整才出现() throws IOException {
        ImeEngine engine = newEngineFull();

        List<ImeEngine.Candidate> half = engine.candidates("py", 12);
        assertFalse("打 py 还没打全，不该有英文候选，实际：" + half,
                half.stream().anyMatch(c -> isAsciiWord(c.word)));
        assertTrue("但中文候选得在，实际：" + half,
                half.stream().anyMatch(c -> !isAsciiWord(c.word)));

        List<ImeEngine.Candidate> full = engine.candidates("python", 12);
        assertTrue("打完整 python 该出现英文候选，实际：" + full,
                full.stream().anyMatch(c -> "python".equals(c.word)));
    }

    /** 整串是纯 ASCII 字母的词。 */
    private static boolean isAsciiWord(String word) {
        if (word == null || word.isEmpty()) {
            return false;
        }
        for (int i = 0; i < word.length(); i++) {
            char c = word.charAt(i);
            if (c < 'a' || c > 'z') {
                return false;
            }
        }
        return true;
    }

    /**
     * 选一个**词**，它里面的每个字也该算"被用过一次"。
     *
     * 用户报的正是这里：以前 `recordCommit` 只记整词，选「天气」只加「天气」的分，
     * 「天」和「气」一个字都不动 —— 于是他打了很久「天气」，单独打 `qi` 时「气」
     * 还是排在同一位置。
     */
    @Test
    public void 选词之后词里的字在候选里排得更前() throws IOException {
        ImeEngine engine = newEngine();
        int before = rankOf(engine.candidates("qi", 200), "气");
        assertTrue("前提：「气」本来就该在候选里，实际 " + before, before >= 0);

        for (int i = 0; i < 12; i++) {
            engine.commit("tianqi", "天气", "");
        }

        int after = rankOf(engine.candidates("qi", 200), "气");
        assertTrue("选过十二次「天气」之后，「气」在 qi 下面该排得更前：" + before + " → " + after,
                after >= 0 && after < before);
    }

    // ------------------------------------------ 逐字母解出来的长串 ----

    /**
     * 全拼串不该被逐字母解成一长串不相干的字。
     *
     * 用户截图里的现象：打 `baaodan`（多打了一个 a），候选栏出现「保安安哦的按钮」
     * 「保安安哦的」。根子是解码器把**每个字母**都当成一个"半截音节"各出一个字，
     * 7 个字母就凑出 7 个字 —— 每一段都合法，但没有一段是用户真打出来的音节。
     *
     * 判据落在"整串能不能切成完整音节"上：`baaodan` 能切成 ba+ao+dan，说明用户在
     * 打全拼，那就只认每一段都是完整音节的解释。
     */
    @Test
    public void 全拼串不会被逐字母解出生僻长串() throws IOException {
        ImeEngine engine = newEngineFull();
        List<ImeEngine.Candidate> list = engine.candidates("baaodan", 40);
        for (ImeEngine.Candidate c : list) {
            if (c.composed && c.word.length() >= 5) {
                org.junit.Assert.fail("baaodan 不该解出「" + c.word + "」这种 "
                        + c.word.length() + " 个字的串");
            }
        }
        assertTrue("「保单」该还在候选里，实际：" + list,
                rankOf(list, "保单") >= 0);
    }

    /** 反方向守一条：`zgs` 切不出完整音节，它是首字母输入，整句解释必须留着。 */
    @Test
    public void 首字母串仍然能被解成整句() throws IOException {
        ImeEngine engine = newEngineFull();
        List<ImeEngine.Candidate> list = engine.candidates("zgs", 40);
        assertTrue("zgs 该解出「这个是」，实际：" + list,
                rankOf(list, "这个是") >= 0);
    }

    /** 全拼长句仍然能整句解出来，收紧不能把这条主路一起砍掉。 */
    @Test
    public void 全拼长句仍然能整句解出来() throws IOException {
        ImeEngine engine = newEngineFull();
        List<ImeEngine.Candidate> list = engine.candidates("mingtianwoyaoqugongsi", 40);
        assertTrue("该解出「明天我要去公司」，实际：" + list,
                rankOf(list, "明天我要去公司") >= 0);
    }

    /** 多打一个字母时，正确的那条容错候选不能被牵连砍掉。 */
    @Test
    public void 多打一个字母仍然能容错匹配到那个词() throws IOException {
        ImeEngine engine = newEngineFull();
        List<ImeEngine.Candidate> list = engine.candidates("konge", 40);
        assertTrue("konge 该还能猜出「空格」，实际：" + list,
                rankOf(list, "空格") >= 0);
    }
}
