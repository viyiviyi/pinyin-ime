#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把训练好的重排器（RRN1 v1，float32）转成随包格式：**自带词表** + fp16 权重。

为什么要自带词表：这个重排器是用 {@code pretrain_pinyin.build_vocab} 训的，
而主语言模型用的词表在标点那一段和它不是同一份（Python 读 Java 源码里的 PUNCT
时被转义符截断，少读了 10 个标点，导致汉字空间和占位符编号都差了一截）。
两套词表混用，hash 永远对不上，硬对上去还会让标点与占位符的 id 错位。

所以这里把训练用的词表**原样写进文件**，Java 侧按它建映射，彻底不依赖
{@code Vocabulary}。文件里 token 都是单字符，6999 个约 20KB，可以忽略。

格式（v4，与 v3 同一布局，区别是词表里含 26 个拼音字母）：
  magic 'RRN1' (4) | version=3 (>H) | nTokens (>i) | dim (>i) | heads (>i)
  | layers (>i) | ffn (>i) | sepId (>i) | endId (>i)
  | tokenCount (>i) | 每个 token: >H 长度 + UTF-8 字节
  | 权重：float16，顺序 E, score_w, 每层 Wq/Wk/Wv/Wo/Wf1/Wf2/ln1_g/ln1_b/ln2_g/ln2_b,
    最后 lnf_g/lnf_b

用法：
  python tools/dict/export_reranker.py --in tools-cache/reranker.model \\
      --out app/src/main/assets/reranker.model
"""
import argparse
import io
import os
import struct
import sys

import numpy as np

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp
import train_reranker as tr


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--in', dest='src', default='tools-cache/reranker.model')
    parser.add_argument('--out', default='app/src/main/assets/reranker.model')
    args = parser.parse_args()

    data = io.open(args.src, 'rb').read()
    if data[:4] != b'RRN1':
        raise SystemExit('不是 RRN1 文件：%s' % args.src)
    version = struct.unpack_from('>H', data, 4)[0]
    if version != 1:
        raise SystemExit('只认识 v1（fp32），实际 %d' % version)
    n_tokens = struct.unpack_from('>i', data, 6)[0]
    _hash = struct.unpack_from('>q', data, 10)[0]
    dim, heads, layers, ffn, sep_id, end_id = struct.unpack_from('>6i', data, 18)
    body = np.frombuffer(data, dtype='<f4', offset=42)

    words = pp.read_dict(tr.DICT_PATH)
    cfg = pp.load_config(words)
    # 词表必须和训练时一模一样：v4 里还含 26 个拼音字母（输入带拼音）。
    tokens, _sep, _end, _pad, _chars = tr.build_tokens(words, cfg)
    if len(tokens) != n_tokens:
        raise SystemExit('词表长度对不上：文件 %d，当前 %d' % (n_tokens, len(tokens)))

    os.makedirs(os.path.dirname(args.out), exist_ok=True)
    with io.open(args.out, 'wb') as f:
        f.write(b'RRN1')
        f.write(struct.pack('>H', 4))
        f.write(struct.pack('>6i', n_tokens, dim, heads, layers, ffn, sep_id))
        f.write(struct.pack('>i', end_id))
        f.write(struct.pack('>i', len(tokens)))
        for token in tokens:
            raw = token.encode('utf-8')
            f.write(struct.pack('>H', len(raw)))
            f.write(raw)
        f.write(body.astype('<f2').tobytes())
    print('  %s  %d 个 token，%d 个权重  %.1f MB'
          % (args.out, len(tokens), body.size,
             os.path.getsize(args.out) / 1048576.0))


if __name__ == '__main__':
    main()
