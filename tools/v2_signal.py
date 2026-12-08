"""生成 V2 对拍用的参考输入信号（48 kHz 单声道 16 bit PCM）。

信号按顺序覆盖 V2 链路的每一条分支：

    0.00-0.50 s  静音           -> 噪声门未命中 / 背景音不 duck
    0.50-1.50 s  1 kHz 人声     -> 噪声门命中 / 背景音 duck
    1.50-2.00 s  静音           -> 回到衰减分支
    2.00-3.00 s  60 Hz 低频隆隆声 -> 高通滤波
    3.00-4.00 s  极低电平噪声   -> 门限附近的临界行为
"""
import math
import os
import struct
import wave

RATE = 48000
DURATION = 4.0
HERE = os.path.dirname(os.path.abspath(__file__))
OUT = os.path.join(HERE, "v2_input_mono.wav")


def build():
    total = int(RATE * DURATION)
    samples = [0.0] * total

    def place(start, end, fn):
        a = int(start * RATE)
        b = min(int(end * RATE), total)
        for i in range(a, b):
            samples[i] = fn(i - a)

    place(0.00, 0.50, lambda n: 0.0)
    place(0.50, 1.50, lambda n: 0.5 * math.sin(2 * math.pi * 1000.0 * n / RATE))
    place(1.50, 2.00, lambda n: 0.0)
    place(2.00, 3.00, lambda n: 0.4 * math.sin(2 * math.pi * 60.0 * n / RATE))
    # 门限附近的临界噪声（0.01 的正弦，RMS 约 0.007，略低于 0.012 门限）
    place(3.00, 4.00, lambda n: 0.01 * math.sin(2 * math.pi * 440.0 * n / RATE))
    return samples


def write_wav(path, samples, channels=1):
    frames = bytearray()
    for value in samples:
        v = max(-1.0, min(1.0, value))
        frames += struct.pack("<h", int(round(v * 32767.0)))
    with wave.open(path, "wb") as fh:
        fh.setnchannels(channels)
        fh.setsampwidth(2)
        fh.setframerate(RATE)
        fh.writeframes(bytes(frames))


def read_wav(path):
    """返回归一化到 [-1, 1] 的样本。单声道返回 (mono, rate)，立体声返回 (left, right, rate)。"""
    with wave.open(path, "rb") as fh:
        channels = fh.getnchannels()
        width = fh.getsampwidth()
        rate = fh.getframerate()
        raw = fh.readframes(fh.getnframes())
    if width != 2:
        raise ValueError("only 16 bit PCM is supported")
    count = len(raw) // 2
    values = struct.unpack("<%dh" % count, raw)
    if channels == 1:
        return [v / 32768.0 for v in values], rate
    left = [v / 32768.0 for v in values[0::2]]
    right = [v / 32768.0 for v in values[1::2]]
    return left, right, rate


if __name__ == "__main__":
    write_wav(OUT, build())
    print("wrote", OUT)
