/*
 * 候选重排器的原生前向。
 *
 * 为什么要有这一份：Java 版一次前向（100 个候选、316 个 token）在桌面要 474 毫秒，
 * 手机更久。瓶颈不是依赖链（试过四路累加，没有收益），是 Java/Android 都不做
 * SIMD 向量化 —— 单核标量只有 2~4 GFLOPs/s，而一次前向约 1.9 GFLOPs。
 *
 * 这里把矩阵乘换成 NEON 的 vmlaq_f32（一条指令算 4 个 float），其余照抄 Java 版
 * 的计算顺序：同样的 pre-norm、同样的 RoPE 配对（headDim 的前一半配后一半）、
 * 同样的双向注意力和 GELU。数值必须和 Java 版对得上（有 parity 测试守着）。
 *
 * 文件格式（v3）：magic + 版本 + 头部 + token 表 + fp16 权重。token 编码在 Java
 * 侧做（它有自己的 char→id 映射），这里只解析权重。
 */
#include <jni.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <stdint.h>

#if defined(__aarch64__) || defined(__ARM_NEON)
#include <arm_neon.h>
#define HAVE_NEON 1
#else
#define HAVE_NEON 0
#endif

#define ROPE_BASE 10000.0f

typedef struct {
    int dim, heads, headDim, layers, ffn, sepId, endId;
    int chars;
    float *embed;   /* chars*dim */
    float *scoreW;  /* dim */
    float *wq, *wk, *wv, *wo;      /* layers*dim*dim */
    float *wf1;                    /* layers*ffn*dim */
    float *wf2;                    /* layers*dim*ffn */
    float *ln1g, *ln1b, *ln2g, *ln2b; /* layers*dim */
    float *lnfg, *lnfb;            /* dim */
    float *invFreq;                /* headDim/2 */
} Reranker;

static float half_to_float(uint16_t h) {
    uint32_t sign = (h >> 15) & 1u;
    uint32_t exp = (h >> 10) & 0x1fu;
    uint32_t mant = h & 0x3ffu;
    float value;
    if (exp == 0) {
        if (mant == 0) {
            return sign ? -0.0f : 0.0f;
        }
        value = (float) mant / 1024.0f;
        value *= ldexpf(1.0f, -14);
        return sign ? -value : value;
    }
    if (exp == 0x1f) {
        if (mant == 0) {
            return sign ? -INFINITY : INFINITY;
        }
        return NAN;
    }
    value = 1.0f + (float) mant / 1024.0f;
    value *= ldexpf(1.0f, (int) exp - 15);
    return sign ? -value : value;
}

/* 读 fp16 权重到 float 数组；返回读了多少个 float。 */
static float *read_halves(const uint8_t *p, size_t count) {
    float *out = (float *) malloc(count * sizeof(float));
    if (out == NULL) {
        return NULL;
    }
    for (size_t i = 0; i < count; i++) {
        uint16_t h = (uint16_t) (p[2 * i] | (p[2 * i + 1] << 8)); /* 小端 */
        out[i] = half_to_float(h);
    }
    return out;
}

static uint32_t read_u32_be(const uint8_t *p) {
    return ((uint32_t) p[0] << 24) | ((uint32_t) p[1] << 16) | ((uint32_t) p[2] << 8) | p[3];
}

static int read_i32_be(const uint8_t *p) {
    return (int) read_u32_be(p);
}

/* 解析 v3 文件；返回 0 表示成功。权重指针直接指向新分配的内存。 */
static int parse_model(const uint8_t *data, size_t length, Reranker *m) {
    if (length < 34 || memcmp(data, "RRN1", 4) != 0) {
        return -1;
    }
    uint16_t version = (uint16_t) ((data[4] << 8) | data[5]);
    /* v3 与 v4 的布局相同：v4 的词表里多了 26 个拼音字母。 */
    if (version != 3 && version != 4) {
        return -1;
    }
    m->dim = read_i32_be(data + 10);
    m->heads = read_i32_be(data + 14);
    m->layers = read_i32_be(data + 18);
    m->ffn = read_i32_be(data + 22);
    m->sepId = read_i32_be(data + 26);
    m->endId = read_i32_be(data + 30);
    int tokenCount = read_i32_be(data + 34);
    size_t at = 38;
    for (int i = 0; i < tokenCount; i++) {
        if (at + 2 > length) {
            return -1;
        }
        int len = (data[at] << 8) | data[at + 1];
        at += 2 + (size_t) len;
    }
    m->chars = tokenCount + 1;
    m->headDim = m->dim / m->heads;

    size_t dim = (size_t) m->dim;
    size_t ffn = (size_t) m->ffn;
    size_t chars = (size_t) m->chars;
    size_t layerWeights = 4 * dim * dim + 2 * dim * ffn + 4 * dim;
    size_t total = chars * dim + dim + (size_t) m->layers * layerWeights + 2 * dim;
    if (at + total * 2 > length) {
        return -1;
    }

    const uint8_t *p = data + at;
    m->embed = read_halves(p, chars * dim); p += chars * dim * 2;
    m->scoreW = read_halves(p, dim); p += dim * 2;
    m->wq = (float *) malloc((size_t) m->layers * dim * dim * sizeof(float));
    m->wk = (float *) malloc((size_t) m->layers * dim * dim * sizeof(float));
    m->wv = (float *) malloc((size_t) m->layers * dim * dim * sizeof(float));
    m->wo = (float *) malloc((size_t) m->layers * dim * dim * sizeof(float));
    m->wf1 = (float *) malloc((size_t) m->layers * ffn * dim * sizeof(float));
    m->wf2 = (float *) malloc((size_t) m->layers * dim * ffn * sizeof(float));
    m->ln1g = (float *) malloc((size_t) m->layers * dim * sizeof(float));
    m->ln1b = (float *) malloc((size_t) m->layers * dim * sizeof(float));
    m->ln2g = (float *) malloc((size_t) m->layers * dim * sizeof(float));
    m->ln2b = (float *) malloc((size_t) m->layers * dim * sizeof(float));
    if (!m->embed || !m->scoreW || !m->wq || !m->wk || !m->wv || !m->wo ||
        !m->wf1 || !m->wf2 || !m->ln1g || !m->ln1b || !m->ln2g || !m->ln2b) {
        return -1;
    }
    for (int l = 0; l < m->layers; l++) {
        memcpy(m->wq + (size_t) l * dim * dim, read_halves(p, dim * dim), dim * dim * sizeof(float));
        p += dim * dim * 2;
        memcpy(m->wk + (size_t) l * dim * dim, read_halves(p, dim * dim), dim * dim * sizeof(float));
        p += dim * dim * 2;
        memcpy(m->wv + (size_t) l * dim * dim, read_halves(p, dim * dim), dim * dim * sizeof(float));
        p += dim * dim * 2;
        memcpy(m->wo + (size_t) l * dim * dim, read_halves(p, dim * dim), dim * dim * sizeof(float));
        p += dim * dim * 2;
        memcpy(m->wf1 + (size_t) l * ffn * dim, read_halves(p, ffn * dim), ffn * dim * sizeof(float));
        p += ffn * dim * 2;
        memcpy(m->wf2 + (size_t) l * dim * ffn, read_halves(p, dim * ffn), dim * ffn * sizeof(float));
        p += dim * ffn * 2;
        memcpy(m->ln1g + (size_t) l * dim, read_halves(p, dim), dim * sizeof(float)); p += dim * 2;
        memcpy(m->ln1b + (size_t) l * dim, read_halves(p, dim), dim * sizeof(float)); p += dim * 2;
        memcpy(m->ln2g + (size_t) l * dim, read_halves(p, dim), dim * sizeof(float)); p += dim * 2;
        memcpy(m->ln2b + (size_t) l * dim, read_halves(p, dim), dim * sizeof(float)); p += dim * 2;
    }
    m->lnfg = read_halves(p, dim); p += dim * 2;
    m->lnfb = read_halves(p, dim); p += dim * 2;

    int half = m->headDim / 2;
    m->invFreq = (float *) malloc((size_t) half * sizeof(float));
    if (m->invFreq == NULL) {
        return -1;
    }
    for (int i = 0; i < half; i++) {
        m->invFreq[i] = (float) (1.0 / pow((double) ROPE_BASE,
                                           (2.0 * i) / (double) m->headDim));
    }
    return 0;
}

/* out = in(rows×inDim) × w(outDim×inDim)^T */
static void linear(const float *in, int rows, int inDim, const float *w, int outDim,
                   float *out) {
    for (int r = 0; r < rows; r++) {
        const float *x = in + (size_t) r * inDim;
        float *o = out + (size_t) r * outDim;
        for (int j = 0; j < outDim; j++) {
            const float *wr = w + (size_t) j * inDim;
            float sum = 0.0f;
#if HAVE_NEON
            float32x4_t acc = vdupq_n_f32(0.0f);
            int i = 0;
            for (; i + 4 <= inDim; i += 4) {
                acc = vmlaq_f32(acc, vld1q_f32(x + i), vld1q_f32(wr + i));
            }
            float32x2_t s = vadd_f32(vget_low_f32(acc), vget_high_f32(acc));
            sum = vget_lane_f32(s, 0) + vget_lane_f32(s, 1);
            for (; i < inDim; i++) {
                sum += x[i] * wr[i];
            }
#else
            for (int i = 0; i < inDim; i++) {
                sum += x[i] * wr[i];
            }
#endif
            o[j] = sum;
        }
    }
}

static void layer_norm(const float *x, const float *gain, const float *bias,
                       float *out, int n) {
    float mean = 0.0f;
    for (int i = 0; i < n; i++) {
        mean += x[i];
    }
    mean /= (float) n;
    float var = 0.0f;
    for (int i = 0; i < n; i++) {
        float d = x[i] - mean;
        var += d * d;
    }
    var /= (float) n;
    float inv = 1.0f / sqrtf(var + 1e-5f);
    for (int i = 0; i < n; i++) {
        out[i] = (x[i] - mean) * inv * gain[i] + bias[i];
    }
}

static float gelu(float x) {
    return 0.5f * x * (1.0f + tanhf(0.7978845608f * (x + 0.044715f * x * x * x)));
}

static void softmax(float *values, int n) {
    float max = values[0];
    for (int i = 1; i < n; i++) {
        if (values[i] > max) {
            max = values[i];
        }
    }
    float sum = 0.0f;
    for (int i = 0; i < n; i++) {
        values[i] = expf(values[i] - max);
        sum += values[i];
    }
    if (sum > 0.0f) {
        for (int i = 0; i < n; i++) {
            values[i] /= sum;
        }
    }
}

static void rope(float *x, int len, int dim, int heads, int headDim, const float *invFreq) {
    int half = headDim / 2;
    for (int pos = 0; pos < len; pos++) {
        for (int hd = 0; hd < heads; hd++) {
            float *base = x + (size_t) pos * dim + (size_t) hd * headDim;
            for (int i = 0; i < half; i++) {
                float angle = (float) pos * invFreq[i];
                float c = cosf(angle);
                float s = sinf(angle);
                float a = base[i];
                float b = base[half + i];
                base[i] = a * c - b * s;
                base[half + i] = a * s + b * c;
            }
        }
    }
}

static void attention(const float *q, const float *k, const float *v, int len,
                      int dim, int heads, int headDim, float *out, float *scores) {
    float scale = 1.0f / sqrtf((float) headDim);
    for (int pos = 0; pos < len; pos++) {
        for (int hd = 0; hd < heads; hd++) {
            const float *qb = q + (size_t) pos * dim + (size_t) hd * headDim;
            for (int t = 0; t < len; t++) {
                const float *kb = k + (size_t) t * dim + (size_t) hd * headDim;
                float sum = 0.0f;
#if HAVE_NEON
                float32x4_t acc = vdupq_n_f32(0.0f);
                int i = 0;
                for (; i + 4 <= headDim; i += 4) {
                    acc = vmlaq_f32(acc, vld1q_f32(qb + i), vld1q_f32(kb + i));
                }
                float32x2_t s2 = vadd_f32(vget_low_f32(acc), vget_high_f32(acc));
                sum = vget_lane_f32(s2, 0) + vget_lane_f32(s2, 1);
                for (; i < headDim; i++) {
                    sum += qb[i] * kb[i];
                }
#else
                for (int i = 0; i < headDim; i++) {
                    sum += qb[i] * kb[i];
                }
#endif
                scores[t] = sum * scale;
            }
            softmax(scores, len);
            float *ob = out + (size_t) pos * dim + (size_t) hd * headDim;
            for (int d = 0; d < headDim; d++) {
                float sum = 0.0f;
                for (int t = 0; t < len; t++) {
                    sum += scores[t] * v[(size_t) t * dim + (size_t) hd * headDim + d];
                }
                ob[d] = sum;
            }
        }
    }
}

static void rerank(const Reranker *m, const int *seq, int len, const int *selPos, int nSel,
                   float *scoresOut) {
    int dim = m->dim, ffn = m->ffn, heads = m->heads, headDim = m->headDim;
    size_t dlen = (size_t) len * dim;
    float *h = (float *) malloc(dlen * sizeof(float));
    float *z = (float *) malloc(dlen * sizeof(float));
    float *q = (float *) malloc(dlen * sizeof(float));
    float *k = (float *) malloc(dlen * sizeof(float));
    float *v = (float *) malloc(dlen * sizeof(float));
    float *att = (float *) malloc(dlen * sizeof(float));
    float *tmp = (float *) malloc(dlen * sizeof(float));
    float *ffnBuf = (float *) malloc((size_t) len * ffn * sizeof(float));
    float *scores = (float *) malloc((size_t) len * sizeof(float));
    if (!h || !z || !q || !k || !v || !att || !tmp || !ffnBuf || !scores) {
        goto done;
    }
    for (int i = 0; i < len; i++) {
        int id = seq[i];
        if (id < 0 || id >= m->chars) {
            id = 0;
        }
        memcpy(h + (size_t) i * dim, m->embed + (size_t) id * dim, dim * sizeof(float));
    }
    for (int l = 0; l < m->layers; l++) {
        const float *ln1g = m->ln1g + (size_t) l * dim;
        const float *ln1b = m->ln1b + (size_t) l * dim;
        const float *ln2g = m->ln2g + (size_t) l * dim;
        const float *ln2b = m->ln2b + (size_t) l * dim;
        const float *wq = m->wq + (size_t) l * dim * dim;
        const float *wk = m->wk + (size_t) l * dim * dim;
        const float *wv = m->wv + (size_t) l * dim * dim;
        const float *wo = m->wo + (size_t) l * dim * dim;
        const float *wf1 = m->wf1 + (size_t) l * ffn * dim;
        const float *wf2 = m->wf2 + (size_t) l * dim * ffn;

        for (int i = 0; i < len; i++) {
            layer_norm(h + (size_t) i * dim, ln1g, ln1b, z + (size_t) i * dim, dim);
        }
        linear(z, len, dim, wq, dim, q);
        linear(z, len, dim, wk, dim, k);
        linear(z, len, dim, wv, dim, v);
        rope(q, len, dim, heads, headDim, m->invFreq);
        rope(k, len, dim, heads, headDim, m->invFreq);
        attention(q, k, v, len, dim, heads, headDim, att, scores);
        linear(att, len, dim, wo, dim, tmp);
        for (size_t i = 0; i < dlen; i++) {
            h[i] += tmp[i];
        }

        for (int i = 0; i < len; i++) {
            layer_norm(h + (size_t) i * dim, ln2g, ln2b, z + (size_t) i * dim, dim);
        }
        linear(z, len, dim, wf1, ffn, ffnBuf);
        for (size_t i = 0; i < (size_t) len * ffn; i++) {
            ffnBuf[i] = gelu(ffnBuf[i]);
        }
        linear(ffnBuf, len, ffn, wf2, dim, tmp);
        for (size_t i = 0; i < dlen; i++) {
            h[i] += tmp[i];
        }
    }
    for (int i = 0; i < len; i++) {
        layer_norm(h + (size_t) i * dim, m->lnfg, m->lnfb, z + (size_t) i * dim, dim);
    }
    for (int s = 0; s < nSel; s++) {
        int pos = selPos[s];
        if (pos < 0 || pos >= len) {
            scoresOut[s] = 0.0f;
            continue;
        }
        const float *zv = z + (size_t) pos * dim;
        float sum = 0.0f;
#if HAVE_NEON
        float32x4_t acc = vdupq_n_f32(0.0f);
        int i = 0;
        for (; i + 4 <= dim; i += 4) {
            acc = vmlaq_f32(acc, vld1q_f32(zv + i), vld1q_f32(m->scoreW + i));
        }
        float32x2_t s2 = vadd_f32(vget_low_f32(acc), vget_high_f32(acc));
        sum = vget_lane_f32(s2, 0) + vget_lane_f32(s2, 1);
        for (; i < dim; i++) {
            sum += zv[i] * m->scoreW[i];
        }
#else
        for (int i = 0; i < dim; i++) {
            sum += zv[i] * m->scoreW[i];
        }
#endif
        scoresOut[s] = sum;
    }

done:
    free(h); free(z); free(q); free(k); free(v);
    free(att); free(tmp); free(ffnBuf); free(scores);
}

JNIEXPORT jlong JNICALL
Java_com_dsh_pinyin_engine_CandidateReranker_nativeInit(JNIEnv *env, jclass cls,
                                                       jbyteArray model) {
    (void) cls;
    jsize length = (*env)->GetArrayLength(env, model);
    jbyte *bytes = (*env)->GetByteArrayElements(env, model, NULL);
    if (bytes == NULL) {
        return 0;
    }
    Reranker *m = (Reranker *) calloc(1, sizeof(Reranker));
    if (m == NULL || parse_model((const uint8_t *) bytes, (size_t) length, m) != 0) {
        free(m);
        m = NULL;
    }
    (*env)->ReleaseByteArrayElements(env, model, bytes, JNI_ABORT);
    return (jlong) (intptr_t) m;
}

JNIEXPORT jfloatArray JNICALL
Java_com_dsh_pinyin_engine_CandidateReranker_nativeScore(JNIEnv *env, jclass cls, jlong handle,
                                                        jintArray seq, jintArray selPos) {
    (void) cls;
    Reranker *m = (Reranker *) (intptr_t) handle;
    if (m == NULL) {
        return NULL;
    }
    jsize len = (*env)->GetArrayLength(env, seq);
    jsize nSel = (*env)->GetArrayLength(env, selPos);
    jint *seqBuf = (*env)->GetIntArrayElements(env, seq, NULL);
    jint *selBuf = (*env)->GetIntArrayElements(env, selPos, NULL);
    float *out = (float *) malloc((size_t) nSel * sizeof(float));
    jfloatArray result = NULL;
    if (seqBuf != NULL && selBuf != NULL && out != NULL) {
        rerank(m, (const int *) seqBuf, len, (const int *) selBuf, nSel, out);
        result = (*env)->NewFloatArray(env, nSel);
        if (result != NULL) {
            (*env)->SetFloatArrayRegion(env, result, 0, nSel, out);
        }
    }
    free(out);
    if (seqBuf != NULL) {
        (*env)->ReleaseIntArrayElements(env, seq, seqBuf, JNI_ABORT);
    }
    if (selBuf != NULL) {
        (*env)->ReleaseIntArrayElements(env, selPos, selBuf, JNI_ABORT);
    }
    return result;
}

JNIEXPORT void JNICALL
Java_com_dsh_pinyin_engine_CandidateReranker_nativeRelease(JNIEnv *env, jclass cls, jlong handle) {
    (void) env;
    (void) cls;
    Reranker *m = (Reranker *) (intptr_t) handle;
    if (m == NULL) {
        return;
    }
    free(m->embed); free(m->scoreW); free(m->wq); free(m->wk); free(m->wv); free(m->wo);
    free(m->wf1); free(m->wf2); free(m->ln1g); free(m->ln1b); free(m->ln2g); free(m->ln2b);
    free(m->lnfg); free(m->lnfb); free(m->invFreq);
    free(m);
}
