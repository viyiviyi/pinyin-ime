#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把模型文件里的权重从 fp32 转成 fp16，其余原样保留。

两种文件格式的**字节序不一样**，这是踩过的坑：

  · 旧的字级模型（PYM1，版本 8）：权重是大端 `>f4`
  · 新的拼音模型（PYM1，版本 12/11）：权重是小端 `<f4`

所以输出也要分别用 `>f2` 和 `<f2`，Java 侧对应 `readShort()`（大端）
和小端拼字节两条路径。版本号各加一（旧 8→9，新 12→13）。
"""

import argparse
import io
import struct

import numpy as np


def convert_old(src, dst):
    """旧字级模型：头 + 大端 float32 权重。"""
    with open(src, 'rb') as f:
        magic = f.read(4)
        if magic != b'PYM1':
            raise SystemExit('不是 PYM1 文件：' + src)
        version = struct.unpack('>H', f.read(2))[0]
        if version != 8:
            raise SystemExit('旧模型版本 %d，只认 8' % version)
        tokens = struct.unpack('>i', f.read(4))[0]
        hash_value = struct.unpack('>q', f.read(8))[0]
        payload = f.read()
    data = np.frombuffer(payload, dtype='>f4')
    with io.open(dst, 'wb') as out:
        out.write(b'PYM1')
        out.write(struct.pack('>H', 9))
        out.write(struct.pack('>i', tokens))
        out.write(struct.pack('>q', hash_value))
        out.write(data.astype('>f2').tobytes())
    return len(data)


def convert_pinyin(src, dst):
    """拼音模型：头 + 小端 float32 权重。"""
    with open(src, 'rb') as f:
        magic = f.read(4)
        if magic != b'PYM1':
            raise SystemExit('不是 PYM1 文件：' + src)
        version = struct.unpack('>H', f.read(2))[0]
        if version not in (11, 12, 15, 17):
            raise SystemExit('拼音模型版本 %d，只认 11、12、15、17' % version)
        head_ints = [
            struct.unpack('>i', f.read(4))[0],   # chars
            struct.unpack('>q', f.read(8))[0],   # hash
            struct.unpack('>i', f.read(4))[0],   # maxSentences
            struct.unpack('>i', f.read(4))[0],   # layers
            struct.unpack('>i', f.read(4))[0],   # sep
            struct.unpack('>i', f.read(4))[0],   # syl
            struct.unpack('>i', f.read(4))[0],   # nopinyin
        ]
        payload = f.read()
    data = np.frombuffer(payload, dtype='<f4')
    with io.open(dst, 'wb') as out:
        out.write(b'PYM1')
        # 11（单头）→ 13；12（双头）→ 14。Java 侧靠号码区分"有没有第二个头"。
        # 15 = fp32 双塔 208 维，16 = 它的 fp16 版本
        # 17 = fp32 双塔 320 维放大版，18 = 它的 fp16 版本
        out.write(struct.pack('>H', 18 if version == 17
                              else (16 if version == 15
                                    else (14 if version == 12 else 13))))
        out.write(struct.pack('>i', head_ints[0]))
        out.write(struct.pack('>q', head_ints[1]))
        for value in head_ints[2:]:
            out.write(struct.pack('>i', value))
        out.write(data.astype('<f2').tobytes())
    return len(data)


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('kind', choices=['old', 'pinyin'])
    parser.add_argument('src')
    parser.add_argument('dst')
    args = parser.parse_args()
    if args.kind == 'old':
        count = convert_old(args.src, args.dst)
    else:
        count = convert_pinyin(args.src, args.dst)
    import os
    print('  %s → %s：%d 个权重，%.1f MB' % (
        args.src, args.dst, count, os.path.getsize(args.dst) / 1048576.0))


if __name__ == '__main__':
    main()
