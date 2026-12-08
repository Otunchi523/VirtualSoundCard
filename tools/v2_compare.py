"""对比 Kotlin 版与 Python 版的 V2 输出。

    python tools/v2_compare.py

需要 tools/v2_kotlin_out.wav 与 tools/v2_python_out.wav 同时存在。
"""
import math
import os
import sys

from v2_signal import read_wav

HERE = os.path.dirname(os.path.abspath(__file__))
KOTLIN = os.path.join(HERE, "v2_kotlin_out.wav")
PYTHON = os.path.join(HERE, "v2_python_out.wav")


def to_mono(stereo):
    left, right = stereo
    n = min(len(left), len(right))
    return [(left[i] + right[i]) * 0.5 for i in range(n)], left[:n], right[:n]


def main():
    if not (os.path.exists(KOTLIN) and os.path.exists(PYTHON)):
        print("missing one of the two outputs; run the Kotlin test and tools/v2_python_ref.py first")
        return 2

    k_mono, k_left, k_right = to_mono(read_wav(KOTLIN))
    p_mono, p_left, p_right = to_mono(read_wav(PYTHON))

    n = min(len(k_mono), len(p_mono))
    k_mono, p_mono = k_mono[:n], p_mono[:n]

    diff = [k_mono[i] - p_mono[i] for i in range(n)]
    max_diff = max(abs(d) for d in diff) if diff else 0.0
    rms_k = math.sqrt(sum(v * v for v in k_mono) / n) if n else 0.0
    rms_p = math.sqrt(sum(v * v for v in p_mono) / n) if n else 0.0
    rms_d = math.sqrt(sum(d * d for d in diff) / n) if n else 0.0

    dot = sum(k_mono[i] * p_mono[i] for i in range(n))
    norm_k = math.sqrt(sum(v * v for v in k_mono))
    norm_p = math.sqrt(sum(v * v for v in p_mono))
    corr = dot / (norm_k * norm_p) if norm_k and norm_p else 0.0

    print("frames compared : %d" % n)
    print("kotlin rms      : %.6f" % rms_k)
    print("python rms      : %.6f" % rms_p)
    print("diff rms        : %.6f" % rms_d)
    print("max abs diff    : %.6f" % max_diff)
    print("correlation     : %.6f" % corr)

    threshold = 0.01
    bad = [i for i in range(n) if abs(diff[i]) > threshold]
    if bad:
        print("\n%d samples differ by more than %.4f" % (len(bad), threshold))
        print("first divergent frame: %d (t=%.4f s)" % (bad[0], bad[0] / 48000.0))
        lo = max(0, bad[0] - 3)
        hi = min(n, bad[0] + 6)
        print("  frame      kotlin        python        diff")
        for i in range(lo, hi):
            print("  %8d  %11.6f  %11.6f  %11.6f" % (i, k_mono[i], p_mono[i], diff[i]))
    else:
        print("\nOK: the two implementations match within %.4f" % threshold)

    # 反相检查：右声道应为左声道的相反数
    def anti_phase_ok(left, right):
        limit = min(len(left), len(right))
        return all(abs(left[i] + right[i]) < 1e-4 for i in range(0, limit, 97))

    print("\nkotlin anti-phase:", anti_phase_ok(k_left, k_right))
    print("python anti-phase:", anti_phase_ok(p_left, p_right))
    return 0


if __name__ == "__main__":
    sys.exit(main())
