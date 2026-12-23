# Third-Party Notices & Attributions

This project (`rokid-muse`) is an independent, community-built standalone Android app for Rokid Glasses.
It builds upon and references the following open-source projects and libraries:

## 1. Meta Muse Gadgets SDK
- Repository: https://github.com/facebookincubator/muse-gadget-sdk
- License: Apache License 2.0 (protocol/SDK code)
- Files adapted: `Noise.java`, `PairProtocol.java`, `MuseWire.java`, `MusePixelAvatar.java`
- Note: Per upstream `muse-gadget-sdk/README.md`, the Apache License does not cover the Jollybot character rights/trademarks. Use of Meta Muse services is subject to Meta's Gadget SDK Terms (`https://gadgets.muse.ai/sdk-terms`).

## 2. Eis4TY/rokid-muse-aiui
- Repository: https://github.com/Eis4TY/rokid-muse-aiui
- License: Apache License 2.0
- Referenced for Rokid RV101 BLE pairing handshake, Noise XX Java port, and Muse cloud endpoint/frame handling.

## 3. Runtime Java Libraries (fetched via `fetch-deps.py` with SHA-256 verification)
- **OkHttp 3.14.9** (`com.squareup.okhttp3:okhttp:3.14.9`) — Apache License 2.0
- **Okio 1.17.2** (`com.squareup.okio:okio:1.17.2`) — Apache License 2.0
- **BouncyCastle Provider 1.78.1** (`org.bouncycastle:bcprov-jdk18on:1.78.1`) — MIT License
