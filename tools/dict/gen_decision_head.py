# 读导出的权重，套进模板（用占位符替换，避开 % 格式化）
src = r"C:\apps\dsh_workspace\pinyin-ime\tools\dict\decision_head_weights.java.txt"
body = open(src, encoding="utf-8").read()

template = '''package com.dsh.pinyin.engine;

/**
 * 候选排序的“决策头”：给用户看到的第一个候选打一个**校准过的能不能相信的分**。
 *
 * <p>借鉴的是 Jev 那类决策模型的思路：不是“预测下一个字是谁”，而是直接学
 * “应该选哪个”。中间只是一个 6 维特征、32 个隐藏单元的小网络，参数不到两百个。
 *
 * <p><b>它不重排。</b> 只给“列表第 0 个”算一个概率，排序规则一字不改。重排会把
 * “精确词优先”这些档位规则打破，而用户要的只是“这个候选到底能不能直接上屏”。
 *
 * <p>为什么需要它：现有排序分的置信度根本不携带信息（ECE 0.2030，分差对
 * “top1 对不对”的 AUC 只有 0.5147，和瞎猜一样）。这个头把 ECE 压到 0.0356，
 * 于是才能做“概率高到 95 就直接上屏”。
 *
 * <p>权重来自 tools/dict/train_export_decision_head.py，训练数据是 6229 条
 * 同音字难样本（同一拼音下有好几个都常见的词）。
 */
final class DecisionHead {

    private DecisionHead() {
    }

    /** 输入特征个数：候选概率、词频、词长、名次、上文长度、名次先验。 */
    static final int FEATURES = 6;
    /** 隐藏单元个数。 */
    static final int HIDDEN = 32;
    /** 只给前这么多个候选算（训练时就是前 20 个）。 */
    static final int TOP = 20;

__WEIGHTS__

    /**
     * 给列表里的候选打分，返回候选内 softmax 的概率。
     *
     * @param logProbs   候选在现有排序里的对数分（候选内 softmax 后的值）
     * @param freqs      对应的词库词频，查不到用 -1
     * @param lengths    词长
     * @param contextLen 上文长度
     */
    static float[] probabilities(float[] logProbs, int[] freqs, int[] lengths, int contextLen) {
        int n = Math.min(logProbs.length, TOP);
        float[] scores = new float[n];
        for (int i = 0; i < n; i++) {
            float[] x = new float[FEATURES];
            x[0] = (float) Math.log(Math.max(logProbs[i], 1e-9f));
            x[1] = (float) Math.log(1 + Math.max(freqs[i], 0));
            x[2] = lengths[i];
            x[3] = i;
            x[4] = contextLen;
            x[5] = priorOf(i);
            for (int f = 0; f < FEATURES; f++) {
                x[f] = (x[f] - FH_MEAN[f]) / FH_STD[f];
            }
            float sum = B2;
            for (int h = 0; h < HIDDEN; h++) {
                float z = B1[h];
                float[] w = W1[h];
                for (int f = 0; f < FEATURES; f++) {
                    z += w[f] * x[f];
                }
                if (z > 0f) {
                    sum += W2[h] * z;
                }
            }
            scores[i] = sum;
        }
        float max = Float.NEGATIVE_INFINITY;
        for (float s : scores) {
            max = Math.max(max, s);
        }
        float total = 0f;
        float[] out = new float[n];
        for (int i = 0; i < n; i++) {
            out[i] = (float) Math.exp(scores[i] - max);
            total += out[i];
        }
        for (int i = 0; i < n; i++) {
            out[i] /= total;
        }
        return out;
    }

    /** 名次先验：第 i 位的候选有多大可能是答案（训练集统计）。 */
    private static float priorOf(int rank) {
        return rank >= 0 && rank < FH_PRIOR.length ? FH_PRIOR[rank] : 0.01f;
    }
}
'''

out = template.replace("__WEIGHTS__", body)
open(r"C:\apps\dsh_workspace\pinyin-ime\engine\src\main\java\com\dsh\pinyin\engine\DecisionHead.java", "w", encoding="utf-8").write(out)
print("生成 DecisionHead.java，", len(out), "字节")
