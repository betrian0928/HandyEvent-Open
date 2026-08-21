#!/usr/bin/env python3
"""B0 插帧质量客观评估（无参考指标，PC 端跑在 slowmo dump 上）。

用法:
    python3 tools/evaluate_vfi.py /path/to/slowmo_session

指标:
  [1] flow 覆盖率   —— 非零 flow 的 pair 占比（断流/flow失效检测）
  [2] 时间平滑度    —— 插帧序列逐帧 |Δ| 的活帧率 / max-mean步长比 / 组内CV
                       （插帧的核心使命是把 8 倍大跳变成 8 个小匀步）
  [3] 高频能量比    —— 插帧中点帧 vs 原始帧的 Laplacian 方差比
                       （≈100% 好；≫100% = 撕裂/鬼影伪影；≪100% = 过度模糊）
"""
import sys, glob, os
import numpy as np
from PIL import Image


def gray(p, scale=2):
    im = Image.open(p).convert('L')
    return np.asarray(im.resize((im.width // scale, im.height // scale)), dtype=np.float32)


def lapvar(a):
    L = -4 * a[1:-1, 1:-1] + a[:-2, 1:-1] + a[2:, 1:-1] + a[1:-1, :-2] + a[1:-1, 2:]
    return L.var()


def main(d):
    flows = sorted(glob.glob(f'{d}/flow/flow_p*.png'))
    interp = sorted(glob.glob(f'{d}/interp/interp_*.png'))
    origs = sorted(glob.glob(f'{d}/orig/orig_*.png'))
    if not (flows and interp and origs):
        sys.exit(f'目录不完整: flow={len(flows)} interp={len(interp)} orig={len(origs)}')

    alive = sum(1 for f in flows if np.array(Image.open(f))[:, :, :3].max() > 16)
    print(f'[1] flow 覆盖率: {alive}/{len(flows)} ({100*alive/len(flows):.0f}%)  目标 ≥95%')

    deltas, prev = [], gray(interp[0])
    for p in interp[1:]:
        cur = gray(p)
        deltas.append(np.abs(cur - prev).mean())
        prev = cur
    deltas = np.array(deltas)
    moving = (deltas > 0.15).mean()
    n8 = len(deltas) // 8 * 8
    g = deltas[:n8].reshape(-1, 8)
    cv = np.median(g.std(1) / np.maximum(g.mean(1), 1e-6))
    mm = deltas.max() / max(deltas.mean(), 1e-6)
    print(f'[2] 活帧率: {100*moving:.1f}%  (frame-hold基线12.5%, 目标 ≥95%)')
    print(f'    步长 max/mean: {mm:.1f}  (完美匀速→1, frame-hold→8, 目标 <3)')
    print(f'    组内均匀度 CV: {cv:.2f}  (0=匀速, frame-hold=2.65, 目标 <0.8)')
    worst = sorted(enumerate(np.round(g.std(1) / np.maximum(g.mean(1), 1e-6), 2)),
                   key=lambda x: -x[1])[:5]
    print(f'    最差 5 个 pair: {worst}')

    o = np.mean([lapvar(gray(origs[i])) for i in range(0, len(origs), 6)])
    m = np.mean([lapvar(gray(interp[i])) for i in range(4, len(interp), 48)])
    print(f'[3] 高频能量比: {100*m/o:.0f}%  (≈100% 好; ≫100% 撕裂伪影; ≪60% 过度模糊)')


if __name__ == '__main__':
    main(sys.argv[1] if len(sys.argv) > 1 else '.')
