"""拉取官方 Shizuku 安装包到 app/src/main/assets/shizuku.apk。

版本与 SHA-256 都写死，保证 CI 与本地构建出来的包一致。

    python tools/fetch_shizuku.py
"""
import hashlib
import os
import sys
import urllib.request

VERSION = "13.6.0"
FILE_NAME = "shizuku-v13.6.0.r1086.2650830c-release.apk"
URL = ("https://github.com/RikkaApps/Shizuku/releases/download/v%s/%s" % (VERSION, FILE_NAME))
# 官方 GitHub Release 的 asset 下载会 302 到 CDN，这里直接用 API 的 asset 端点更稳。
API_URL = "https://api.github.com/repos/RikkaApps/Shizuku/releases/assets/257967798"
SHA256 = "6E273AB0E991C4E79BC8B1BBB9B9DD739CCAC1A8712A541A214078886B7B790F"

HERE = os.path.dirname(os.path.abspath(__file__))
TARGET = os.path.join(HERE, "..", "app", "src", "main", "assets", "shizuku.apk")


def sha256_of(path):
    digest = hashlib.sha256()
    with open(path, "rb") as fh:
        for chunk in iter(lambda: fh.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def main():
    target = os.path.normpath(TARGET)
    os.makedirs(os.path.dirname(target), exist_ok=True)

    if os.path.exists(target):
        current = sha256_of(target)
        if current == SHA256:
            print("already up to date: %s" % target)
            return 0
        print("existing file has wrong checksum, re-downloading")

    print("downloading %s" % URL)
    request = urllib.request.Request(
        API_URL,
        headers={
            "Accept": "application/octet-stream",
            "User-Agent": "VirtualSoundCard-build",
        },
    )
    with urllib.request.urlopen(request, timeout=300) as response, open(target, "wb") as fh:
        total = 0
        while True:
            chunk = response.read(1 << 20)
            if not chunk:
                break
            fh.write(chunk)
            total += len(chunk)

    print("downloaded %d bytes" % total)
    actual = sha256_of(target)
    if actual != SHA256:
        os.remove(target)
        print("SHA-256 mismatch!\n  expected %s\n  actual   %s" % (SHA256, actual))
        return 1
    print("SHA-256 verified: %s" % actual)
    return 0


if __name__ == "__main__":
    sys.exit(main())
