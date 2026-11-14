#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
从训练检查点直接导出一份模型文件，不重新训练。

训练跑到一半想先验通路时用：`pretrain_pinyin.py --save-every` 落的是
`{'params', 'opt', 'step', 'best_val', ...}`，而推理端要的是
`write_model` 写出来的那套裸权重。两者差一层转换，这个脚本补的
就是那一层。
"""

import argparse
import io
import os
import sys

import numpy as np
import torch

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('ckpt')
    parser.add_argument('out')
    args = parser.parse_args()

    words = pp.read_dict(pp.DICT_PATH)
    cfg = pp.load_config(words)
    tokens = pp.build_vocab(words, cfg)
    sep_id = len(tokens) - 3
    syl_id = len(tokens) - 2
    nopinyin_id = len(tokens) - 4

    state = torch.load(args.ckpt, map_location='cpu', weights_only=False)
    params = state.get('params', state)
    layers = cfg['LAYERS']

    pp.write_model(args.out, params, tokens, cfg, layers, sep_id, syl_id,
                   nopinyin_id, None, None)
    print('  step=%s  best_val=%s' % (state.get('step'), state.get('best_val')))


if __name__ == '__main__':
    main()
