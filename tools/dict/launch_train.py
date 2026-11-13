#!/usr/bin/env python
# -*- coding: utf-8 -*-
"""
把训练进程**真正脱离**当前 shell 启动。

为什么要单独一个启动器：在 Windows 上用 bash 的 `&` 起后台进程，子进程会继承
shell 的 stdout 管道，调用方会一直等这个管道关闭 —— 表现为"命令跑完了却挂住"，
再往后连 exec tree 都建不出来。这里用 DETACHED_PROCESS 起一个完全独立的进程，
父进程立刻返回。

用法：
    python tools/dict/launch_train.py --steps 60000 --out tools-cache/pinyin-py2.model
其余参数原样转给 pretrain_pinyin.py。
"""

import os
import subprocess
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
LOG = os.path.join(ROOT, 'tools-cache', 'train-py2.log')


def main():
    args = sys.argv[1:]
    cmd = [sys.executable, '-u', os.path.join(HERE, 'pretrain_pinyin.py')] + args
    os.makedirs(os.path.dirname(LOG), exist_ok=True)
    log = open(LOG, 'w', encoding='utf-8')
    flags = 0
    if os.name == 'nt':
        # DETACHED_PROCESS | CREATE_NEW_PROCESS_GROUP
        flags = 0x00000008 | 0x00000200
    proc = subprocess.Popen(cmd, stdout=log, stderr=subprocess.STDOUT,
                            stdin=subprocess.DEVNULL, cwd=ROOT,
                            creationflags=flags, close_fds=True)
    print('训练已脱离启动，pid=%d，日志 %s' % (proc.pid, LOG))


if __name__ == '__main__':
    main()
