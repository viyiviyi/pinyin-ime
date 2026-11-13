#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""从训练检查点导出模型文件（不重训）。"""
import os, sys, argparse
sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import io, torch
import pretrain_pinyin as pp

def main():
    ap = argparse.ArgumentParser()
    ap.add_argument('--ckpt', required=True)
    ap.add_argument('--out', required=True)
    args = ap.parse_args()
    words = pp.read_dict(pp.DICT_PATH)
    cfg = pp.load_config(words)
    tokens = pp.build_vocab(words, cfg)
    sep_id = len(tokens) - 3
    syl_id = len(tokens) - 2
    state = torch.load(args.ckpt, map_location='cpu', weights_only=False)
    print('检查点第 %d 步，验证 %.4f' % (int(state.get('step', 0)), float(state.get('best_val', 0))))
    pp.write_model(args.out, state['params'], tokens, cfg, cfg['LAYERS'],
                   sep_id, syl_id, {}, {})

if __name__ == '__main__':
    main()
