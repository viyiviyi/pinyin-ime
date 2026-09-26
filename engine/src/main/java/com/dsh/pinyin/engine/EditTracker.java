package com.dsh.pinyin.engine;

/**
 * 从「上屏 → 退格 → 换成另一个词」这个动作序列里，认出用户其实想要的是什么。
 *
 * 判据有三条，缺一不可：
 *   1. 用户刚刚上屏过一个词；
 *   2. 在**没有正在拼写**的情况下按了退格（如果退格删的是还没上屏的拼音字母，
 *      那只是正常的改输入，不是选错了词）；
 *   3. 紧接着他上屏了同一个拼音下的另一个词。
 *
 * 第 3 条用"同一个拼音"来卡，是为了把"其实想补全成更长的词"这类情况排除掉 ——
 * 用户打完 ni'hao 选了「你好」，删掉再打 ni'hao'ma 选「你好吗」，这是补全，
 * 不是纠错。
 */
public final class EditTracker {

    /** 超过这个时间还没等到后续动作，就把"刚被删掉的词"忘掉。 */
    static final long PENDING_TIMEOUT_MS = 60_000L;

    /** 一次被识别出来的纠错。 */
    public static final class Correction {
        /** 触发这次选择的拼音串。 */
        public final String pinyin;
        /** 用户先选了、随后删掉的词。 */
        public final String rejected;
        /** 用户最终想要的词。 */
        public final String accepted;
        /** 出错位置之前的已上屏文本。 */
        public final String precedingText;

        Correction(String pinyin, String rejected, String accepted, String precedingText) {
            this.pinyin = pinyin;
            this.rejected = rejected;
            this.accepted = accepted;
            this.precedingText = precedingText;
        }

        @Override
        public String toString() {
            return rejected + " → " + accepted + "（" + pinyin + "）";
        }
    }

    private String lastWord;
    private String lastPinyin;
    private String lastPreceding;
    private long lastCommitAt;

    private String pendingWord;
    private String pendingPinyin;
    private String pendingPreceding;
    private long pendingAt;

    /** 上屏一个词。如果这构成了对上一个词的纠正，返回纠错信息，否则返回 null。 */
    public Correction commit(String pinyin, String word, String precedingText, long nowMs) {
        Correction correction = null;
        if (pendingWord != null
                && nowMs - pendingAt <= PENDING_TIMEOUT_MS
                && word != null
                && !word.equals(pendingWord)
                && pinyin != null
                && pinyin.equals(pendingPinyin)) {
            correction = new Correction(pendingPinyin, pendingWord, word, pendingPreceding);
        }
        pendingWord = null;
        pendingPinyin = null;
        pendingPreceding = null;

        lastWord = word;
        lastPinyin = pinyin;
        lastPreceding = precedingText;
        lastCommitAt = nowMs;
        return correction;
    }

    /**
     * 用户在非拼写状态下按了退格，把刚上屏的词记为"可能被否掉了"。
     * 记下来的东西要等到下一次上屏才知道算不算数。
     */
    public void backspaceOnCommitted(long nowMs) {
        if (lastWord == null || nowMs - lastCommitAt > PENDING_TIMEOUT_MS) {
            return;
        }
        pendingWord = lastWord;
        pendingPinyin = lastPinyin;
        pendingPreceding = lastPreceding;
        pendingAt = nowMs;
        // 同一个词只记一次，连续退格不该把它记两遍
        lastWord = null;
        lastPinyin = null;
    }

    /** 当前是否有一个"等着被确认"的纠错。 */
    public boolean hasPending() {
        return pendingWord != null;
    }

    /** 切换输入框或应用时调用，清掉跨场景的残留状态。 */
    public void reset() {
        lastWord = null;
        lastPinyin = null;
        lastPreceding = null;
        pendingWord = null;
        pendingPinyin = null;
        pendingPreceding = null;
    }
}
