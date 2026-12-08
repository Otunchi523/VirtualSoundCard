"""用 Python 版 V2 引擎生成参考输出，供 Kotlin 版对拍。

用法:
    python tools/v2_python_ref.py <douyin_v2_engine.py 的路径>

产出:
    tools/v2_python_out.wav   16 bit 立体声 48 kHz
"""
import importlib.util
import os
import sys

import numpy as np

from v2_signal import OUT as INPUT_WAV, write_wav, read_wav

HERE = os.path.dirname(os.path.abspath(__file__))
OUTPUT_WAV = os.path.join(HERE, "v2_python_out.wav")
BLOCK = 1024


def load_engine(path):
    spec = importlib.util.spec_from_file_location("douyin_v2_engine", path)
    module = importlib.util.module_from_spec(spec)
    sys.modules["douyin_v2_engine"] = module
    spec.loader.exec_module(module)
    return module


def main():
    if len(sys.argv) < 2:
        print(__doc__)
        return 2
    engine_path = sys.argv[1]
    engine = load_engine(engine_path)

    mono, rate = read_wav(INPUT_WAV)
    params = engine.V2Params(sample_rate=rate)
    processor = engine.DouyinV2Processor(params)

    chunks = []
    for start in range(0, len(mono), BLOCK):
        block = np.asarray(mono[start:start + BLOCK], dtype=np.float32)
        if block.size == 0:
            break
        stereo = processor.process(block)
        stereo = np.asarray(stereo, dtype=np.float32)
        if stereo.ndim == 1:
            stereo = np.stack([stereo, stereo], axis=1)
        chunks.append(stereo)

    output = np.concatenate(chunks, axis=0) if chunks else np.zeros((0, 2), dtype=np.float32)
    interleaved = output.reshape(-1)
    write_wav(OUTPUT_WAV, interleaved.tolist(), channels=2)

    peak = float(np.max(np.abs(output))) if output.size else 0.0
    print("wrote %s  frames=%d  peak=%.6f" % (OUTPUT_WAV, output.shape[0], peak))
    print("gain=%.4f duck=%.4f" % (getattr(processor, "current_gain", float("nan")),
                                    getattr(processor, "current_duck", float("nan"))))
    return 0


if __name__ == "__main__":
    sys.exit(main())
