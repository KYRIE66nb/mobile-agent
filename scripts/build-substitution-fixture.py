#!/usr/bin/env python3
"""从演示录像生成替身计时的回归夹具（只含豆格采样像素，不含画面）。

用法：python3 scripts/build-substitution-fixture.py
依赖：ffmpeg。取样公式与 cellSampleRect + FrameAccess.sample 一致——改了采样口径须重跑本脚本。

格式：gzip；逐帧 × 我方/敌方 × 4 格 × 7×7 网格菱形核心的 25 点（行优先）× RGB，
每字节存与上一帧同位置的差（mod 256）。菱形外的角点不参与分类，故不入库。
"""
import gzip
import math
import subprocess
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
VIDEO = ROOT / "docs/assets/substitution-timer-demo.mp4"
OUTPUT = ROOT / "agent-core/src/test/resources/substitution/demo-bead-cells.bin.gz"

# 录像 1280x592 中贴合四颗豆的校准框 [l, t, r, b]
SELF_ROW = (140, 57, 207, 75)
ENEMY_ROW = (1078, 57, 1145, 75)
DOTS, GRID, INNER = 4, 7, 0.6
CORE = [(x, y) for y in range(GRID) for x in range(GRID) if abs(x - 3) + abs(y - 3) <= GRID / 2]


def sample_offsets(lo, hi):
    size = max(1, math.floor((hi - lo) * INNER + 0.5))
    n = min(GRID, size)
    mean = sum(i * size // n for i in range(n)) / n
    start = min(max(math.floor((lo + hi - 1) / 2 - mean + 0.5), lo), hi - size)
    return [start + i * size // n for i in range(n)]


def sampled_rows(row):
    left, top, right, bottom = row
    width, height = right - left, bottom - top
    # 显式 bt709 + 全色度插值：swscale 默认路径带抖动噪声，与设备 RGBA 帧差得更远
    video_filter = (
        "scale=in_color_matrix=bt709:flags=accurate_rnd+full_chroma_int+full_chroma_inp+bicubic,"
        f"format=rgb24,crop={width}:{height}:{left}:{top}"
    )
    raw = subprocess.run(
        ["ffmpeg", "-v", "error", "-i", str(VIDEO), "-vf", video_filter,
         "-fps_mode", "passthrough", "-f", "rawvideo", "-pix_fmt", "rgb24", "-"],
        check=True, stdout=subprocess.PIPE,
    ).stdout
    ys = sample_offsets(0, height)
    points = []
    for dot in range(DOTS):
        xs = sample_offsets(width * dot // DOTS, width * (dot + 1) // DOTS)
        points += [(ys[y] * width + xs[x]) * 3 for x, y in CORE]
    frame_size = width * height * 3
    return [
        b"".join(raw[base + p:base + p + 3] for p in points)
        for base in range(0, len(raw), frame_size)
    ]


def main():
    frames = [s + e for s, e in zip(sampled_rows(SELF_ROW), sampled_rows(ENEMY_ROW), strict=True)]
    previous = bytes(len(frames[0]))
    deltas = bytearray()
    for frame in frames:
        deltas += bytes((now - old) & 0xFF for now, old in zip(frame, previous))
        previous = frame
    OUTPUT.parent.mkdir(parents=True, exist_ok=True)
    OUTPUT.write_bytes(gzip.compress(bytes(deltas), 9, mtime=0))
    print(f"{len(frames)} frames -> {OUTPUT.relative_to(ROOT)} ({OUTPUT.stat().st_size} bytes)")


if __name__ == "__main__":
    main()
