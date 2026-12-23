#!/usr/bin/env python3
"""Download and verify pinned Java dependencies (OkHttp, Okio, BouncyCastle)."""
from pathlib import Path
import hashlib
import urllib.request

MIRRORS = [
    "https://repo1.maven.org/maven2/",
    "https://maven.aliyun.com/repository/central/",
]

DEPS = {
    "com/squareup/okhttp3/okhttp/3.14.9/okhttp-3.14.9.jar": "2570fab55515cbf881d7a4ceef49fc515490bc027057e666776a2832465aeca0",
    "com/squareup/okio/okio/1.17.2/okio-1.17.2.jar": "f80ce42d2ffac47ad4c47e1d6f980d604d247ceb1a886705cf4581ab0c9fe2b8",
    "org/bouncycastle/bcprov-jdk18on/1.78.1/bcprov-jdk18on-1.78.1.jar": "add5915e6acfc6ab5836e1fd8a5e21c6488536a8c1f21f386eeb3bf280b702d7",
}

root = Path(__file__).resolve().parent / "deps"
root.mkdir(exist_ok=True)

for rel_path, expected_sha in DEPS.items():
    dest = root / rel_path.rsplit("/", 1)[-1]
    if dest.exists():
        raw = dest.read_bytes()
    else:
        raw = None
        last_err = None
        for base in MIRRORS:
            try:
                raw = urllib.request.urlopen(base + rel_path, timeout=30).read()
                break
            except Exception as exc:
                last_err = exc
        if raw is None:
            raise SystemExit(f"Failed to download {dest.name}: {last_err}")
    actual_sha = hashlib.sha256(raw).hexdigest()
    if actual_sha != expected_sha:
        raise SystemExit(f"SHA-256 mismatch for {dest.name}: got {actual_sha}")
    if not dest.exists():
        dest.write_bytes(raw)
    print(f"Verified {dest.name}")
