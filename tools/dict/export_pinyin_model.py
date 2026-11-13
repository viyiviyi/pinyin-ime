#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
从检查点导出模型文件，**只读词库，不碰语料**。

`pretrain_pinyin.py --export-ckpt` 会照常走"读词库 → 读语料 → 装配样本"的
前两个阶段，而导出只需要词库（字表、读音、模型形状）。实测那份语料 4553 万字
读一遍要二十多分钟，导出根本用不上。

用法：
    python tools/dict/export_pinyin_model.py \\
        --ckpt tools-cache/pinyin-py2.model.ckpt \\
        --out app/src/main/assets/pinyin-v9.model
"""

import argparse
import io
import os
import sys
import time

import torch

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

import pretrain_pinyin as pp


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument('--ckpt', required=True)
    parser.add_argument('--out', required=True)
    args = parser.parse_args()

    started = time.time()
    print('== 读词库 ==')
    words = pp.read_dict(pp.DICT_PATH)
    cfg = pp.load_config(words)
    tokens = pp.build_vocab(words, cfg)
    sep_id = len(tokens) - 3
    syl_id = len(tokens) - 2
    char_pinyin = pp.char_readings(words)
    word_pinyin = pp.build_word_pinyin(words)
    print('  词条 %d，字表 %d' % (len(words), len(tokens)))

    print('== 载入检查点 ==')
    checkpoint = torch.load(args.ckpt, map_location='cpu', weights_only=False)
    state = checkpoint['params'] if 'params' in checkpoint else checkpoint
    # 训练用的键名带着 module. 前缀或者 dim/ffn 由 cfg 决定，形状必须对上
    layers = cfg['LAYERS']
    pp.write_model(args.out, state, tokens, cfg, layers, sep_id, syl_id,
                   word_pinyin, char_pinyin)
    size = os.path.getsize(args.out)
    step = checkpoint.get('step', -1) if isinstance(checkpoint, dict) else -1
    print('== 写出 ==')
    print('  %s  %d 字节 (%.1f MB)  训练步数 %s' % (
        args.out, size, size / 1048576.0, step))
    print('  用时 %.1f 秒' % (time.time() - started))


if __name__ == '__main__':
    main()
