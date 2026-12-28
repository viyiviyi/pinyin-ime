#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把训练好的打分器权重导出成 Java 能读的 PSC1 格式。

格式（全部大端，和 Java 的 DataOutputStream 一致）：

  4 字节  'PSC1'
  short   版本 = 1
  int     chars
  int     dim / ffn / layers / heads / headDim
  int     wordDim / senseDim / pinyinDim / matchDim / maxCtx
  long    pinyinSeed

  float[] sense      chars × senseDim
  float[] pos        maxCtx × dim
  每层：wq wk wv wo  各 dim × dim
        ln1g ln1b    各 dim
        wf1          ffn × dim
        wf2          dim × ffn
        ln2g ln2b    各 dim
  float[] lnfg lnfb  dim
  float[] head       (wordDim + matchDim) × dim
  float   bias

用法：
  python tools/dict/export_scorer.py --ckpt engine/build/scorer-final.pt \\
      --out app/src/main/assets/scorer.model
"""
import argparse
import io
import struct
import sys

import torch


def write_floats(f, tensor):
    """按行优先写 float32，大端。"""
    t = tensor.detach().float().cpu().contiguous().numpy()
    f.write(t.astype(">f4").tobytes())


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--ckpt", default="engine/build/scorer-final.pt")
    ap.add_argument("--out", default="app/src/main/assets/scorer.model")
    ap.add_argument("--pinyin-seed", type=int, default=20261227)
    args = ap.parse_args()

    ck = torch.load(args.ckpt, map_location="cpu", weights_only=False)
    sd = ck["state_dict"]

    dim = ck["dim"]
    ffn = ck["ffn"]
    layers = ck["layers"]
    heads = ck["heads"]
    word_dim = ck["word_dim"]
    sense_dim = ck["sense_dim"]
    pinyin_dim = ck["pinyin_dim"]
    match_dim = ck["match_dim"]

    sense = sd["sense.weight"]                      # [chars, sense_dim]
    chars = sense.shape[0]
    pos = sd["pos.weight"]                          # [maxCtx, dim]
    max_ctx = pos.shape[0]
    head_dim = dim // heads

    with io.open(args.out, "wb") as f:
        f.write(b"PSC1")
        f.write(struct.pack(">H", 1))
        f.write(struct.pack(">i", chars))
        f.write(struct.pack(">i", dim))
        f.write(struct.pack(">i", ffn))
        f.write(struct.pack(">i", layers))
        f.write(struct.pack(">i", heads))
        f.write(struct.pack(">i", head_dim))
        f.write(struct.pack(">i", word_dim))
        f.write(struct.pack(">i", sense_dim))
        f.write(struct.pack(">i", pinyin_dim))
        f.write(struct.pack(">i", match_dim))
        f.write(struct.pack(">i", max_ctx))
        f.write(struct.pack(">q", args.pinyin_seed))

        write_floats(f, sense)
        write_floats(f, pos)

        for l in range(layers):
            p = f"layers.{l}."
            write_floats(f, sd[p + "q.weight"])
            write_floats(f, sd[p + "k.weight"])
            write_floats(f, sd[p + "v.weight"])
            write_floats(f, sd[p + "o.weight"])
            write_floats(f, sd[p + "n1.weight"])
            write_floats(f, sd[p + "n1.bias"])
            write_floats(f, sd[p + "f1.weight"])
            write_floats(f, sd[p + "f2.weight"])
            write_floats(f, sd[p + "n2.weight"])
            write_floats(f, sd[p + "n2.bias"])

        write_floats(f, sd["norm.weight"])
        write_floats(f, sd["norm.bias"])
        write_floats(f, sd["head.weight"])
        f.write(struct.pack(">f", float(sd["bias"][0])))

    import os
    print(f"已导出 {args.out}（{os.path.getsize(args.out):,} 字节）")
    print(f"  chars={chars} dim={dim} ffn={ffn} 层={layers} "
          f"头={heads}×{head_dim} maxCtx={max_ctx}")
    print(f"  wordDim={word_dim} senseDim={sense_dim} pinyinDim={pinyin_dim} "
          f"matchDim={match_dim}")


if __name__ == "__main__":
    main()
