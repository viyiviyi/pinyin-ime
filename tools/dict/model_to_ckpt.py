#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把导出的模型文件转回训练检查点，供 --resume 用。

为什么需要它：`--save-every` 落的 .ckpt 是 `{'params','opt','step',...}`，
而导出的 .model 是 `write_model` 那套裸权重。清理掉并发跑的训练进程之后，
最干净的续训起点反而是**当初验证过的那份导出**，所以这里把它转回来。
优化器状态丢了不影响微调：new AdamW 从零起步，只是前几百步动量要重新积累。
"""

import argparse
import sys

import torch

# 需要 pretrain_pinyin 里的形状常量，导入即可
import os
HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
import pretrain_pinyin as pp


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('model')
    parser.add_argument('ckpt')
    args = parser.parse_args()

    words = pp.read_dict(pp.DICT_PATH)
    cfg = pp.load_config(words)
    layers = cfg['LAYERS']
    dim = cfg['DIM']
    chars = cfg['CHARS']
    ffn = cfg['FFN']

    with open(args.model, 'rb') as f:
        assert f.read(4) == b'PYM1'
        import struct
        version = struct.unpack('>H', f.read(2))[0]
        if version < 11:
            raise SystemExit('模型版本 %d 没有无拼音标记，先重训' % version)
        _chars = struct.unpack('>i', f.read(4))[0]
        f.read(8)   # hash
        f.read(4)   # max sentences
        f.read(4)   # layers
        f.read(4)   # sep
        f.read(4)   # syl
        f.read(4)   # nopinyin
        import numpy as np

        def read_floats(count):
            data = f.read(count * 4)
            if len(data) != count * 4:
                raise SystemExit('模型文件不完整')
            # **注意字节序**：文件头是 struct.pack('>i') 大端，但权重是
            # `.numpy().tobytes()` 出来的**本机小端** float32。两段不一样，
            # 按大端读会得到全 NaN（试过，训练第一步 loss 就是 nan）。
            return torch.from_numpy(
                np.frombuffer(data, dtype='<f4').astype(np.float32))

        # 文件里是扁平浮点，但 state_dict 要的是原来的矩阵形状 ——
        # 不 reshape 的话 load_state_dict 会因为形状对不上直接报错。
        params = {}
        params['E'] = read_floats(chars * dim).view(chars, dim)
        # v11 及以前：导出文件里的 O 只是 E 的一份副本，训练模型里没有这个参数，
        # 放进去会报 "Unexpected key O"，所以读掉丢掉。
        # v12 起训练模型自己就有 O 和 O2 两个头，照原样收下。
        has_heads = version >= 12
        read_o = read_floats(chars * dim).view(chars, dim)
        if has_heads:
            params['O'] = read_o
            params['O2'] = read_floats(chars * dim).view(chars, dim)
        for l in range(layers):
            params['Wq%d' % l] = read_floats(dim * dim).view(dim, dim)
            params['Wk%d' % l] = read_floats(dim * dim).view(dim, dim)
            params['Wv%d' % l] = read_floats(dim * dim).view(dim, dim)
            params['Wo%d' % l] = read_floats(dim * dim).view(dim, dim)
            params['Wf1%d' % l] = read_floats(ffn * dim).view(ffn, dim)
            params['Wf2%d' % l] = read_floats(dim * ffn).view(dim, ffn)
            params['ln1_g%d' % l] = read_floats(dim)
            params['ln1_b%d' % l] = read_floats(dim)
            params['ln2_g%d' % l] = read_floats(dim)
            params['ln2_b%d' % l] = read_floats(dim)
        params['lnf_g'] = read_floats(dim)
        params['lnf_b'] = read_floats(dim)

    state = {'params': params, 'opt': None, 'step': 0, 'best_val': 0.0}
    torch.save(state, args.ckpt)
    print('  写到 %s' % args.ckpt)


if __name__ == '__main__':
    main()
