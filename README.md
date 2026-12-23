# RokidMuse

**Rokid Glasses（RV101 / YodaOS-Sprite / Android 12）上で Meta Muse を単体動作させるネイティブ Android アプリ** です。

PC や AIUI ランチャーに依存せず、グラスのホーム画面アイコンから直接起動でき、**64×64 ドット絵キャラアニメーション・日本語字幕・外部 TTS（さくらのクラウド AppRun / edge-tts 等）による日本語音声読み上げ** まで 1 本の APK で完結します。

<p align="center">
  <img src="docs/rokid-muse-ar-launcher.jpg" width="45%" alt="Rokid Glasses ホームランチャーのMuseアイコン" />
  <img src="docs/rokid-muse-ar-chat.jpg" width="45%" alt="Rokid Glasses 上で動作するMuseのAR表示" />
</p>

![RokidMuse Architecture](docs/architecture.png)

## 主な特徴
- **グラス単体起動（PC不要）**: ホームランチャーに `Muse` アイコンを表示。グローバル版 **Hi Rokid** アプリ環境でもそのまま起動可能
- **BLE ペアリング内蔵**: スマホの Muse アプリ（開発者モード > デバイス追加）と直接ペアリングし、認証情報をアプリ専用領域へ安全に保存
- **Meta Muse クラウド直結**: `Noise_XX_25519_AESGCM_SHA256` 暗号化 WebSocket ＋ Protobuf 多重化でリアルタイム会話＆履歴同期
- **64×64 ドット絵キャラアニメーション**: M5Stack StopWatch 版と同じプロシージャルピクセルキャラを緑モノクロ Micro-LED（480×640）向けに最適化（待機・録音・思考・発話口パク・`♪` 演出）
- **外部 HTTP TTS 連携（日本語読み上げ）**: `POST /tts`（JSON `{"text": "..."}` ＋ `X-Key` 認証 → MP3 返却）対応サーバーと連携し、グラスのスピーカーから日本語で読み上げ（ON/OFF 切替・割り込み停止対応）
- **Rokid 実機最適化**:
  - `AudioSource.MIC` 固定（RV101 で `VOICE_RECOGNITION` が無音になる仕様を回避）
  - タッチパッド重複イベント吸収（`DPAD_LEFT/RIGHT` のみ 180ms デバウンス処理）
  - 長押し・カメラボタンを横取りしない衝突ゼロ設計
- **Android Studio / Gradle 不要**: OpenJDK 17 ＋ Android Command-Line Tools だけで約 5 秒でビルド可能

---

## 動作要件
- **Rokid Glasses（RV101 / YodaOS-Sprite）**＋ データ通信対応の開発用 USB ケーブル
- **Mac（macOS）**＋ Homebrew（Linux でも `JAVA_HOME` / `ANDROID_SDK_ROOT` 指定で動作可）
- **Meta Muse SDK トークン**（[gadgets.muse.ai/settings/sdk-tokens](https://gadgets.muse.ai/settings/sdk-tokens) で発行）
- （任意）日本語読み上げ用 TTS サーバー（`POST /tts` で MP3 を返すエンドポイント）

---

## クイックスタート（macOS）

### 1. ビルド環境の準備（初回のみ）
```bash
brew install --cask android-platform-tools
brew install openjdk@17
brew install --cask android-commandlinetools

JAVA_HOME=/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home \
  sdkmanager --sdk_root=/opt/homebrew/share/android-commandlinetools \
  "platforms;android-31" "build-tools;35.0.0"
```

### 2. ローカル設定ファイルの作成（APK に秘密情報を含めない設計）
```bash
mkdir -p ~/.config/muse-gadgets
cat <<'EOF' > ~/.config/muse-gadgets/sdkconfig.sdk_token
CONFIG_GADGET_SDK_TOKEN="mgst_xxxxxxxxxxxxxxxxxxxxxxxxxxxxxxxx"
# 以下2行は日本語音声読み上げを使う場合のみ設定（未設定なら字幕のみで動作）
CONFIG_MUSE_LOCAL_TTS=y
CONFIG_MUSE_LOCAL_TTS_URL="https://your-tts-server.example.com/tts"
CONFIG_MUSE_LOCAL_TTS_KEY="your_32_char_secret_key"
EOF
chmod 600 ~/.config/muse-gadgets/sdkconfig.sdk_token
```

### 3. Rokid Glasses の開発者モードを ON にする
1. スマホの **Hi Rokid** アプリ → 設定（歯車）→ **開発者オプション（Developer）** → **開発者モード / ADB デバッグを ON**
2. 開発用 USB ケーブルで Mac と接続し、`adb devices -l` で `device` 表示を確認

### 4. ビルド＆実機インストール
```bash
./build.sh
./deploy.sh
```
`deploy.sh` は APK インストール・実行時権限付与・ローカル設定のアプリ専用領域（`chmod 600`）への安全な転送・起動まで一括で行います。

### 5. 初回 BLE ペアリング（スマホ側）
1. **スマホの「設定」→「Bluetooth」で、既存の Rokid Glasses（`Glasses_XXXX`）の「このデバイスの登録を解除」を実行**（切断のみでは古い GATT キャッシュが残るため必須）
2. **Muse アプリ** → 設定 → デバイス → 開発者モード ON → **デバイス追加**
3. 表示された **`MuseGadgetXXXXXX`** をタップして承認し、Wi-Fi 選択では **`Use current connection`** を選択
4. ペアリング完了後、Rokid の Bluetooth 名は自動で元に戻ります

---

## 操作方法（右テンプルタッチパッド）
```text
[ 🎤話す ]   [ ↕読む ]   [ ♪ON ]   [ ☰設定 ]
```
- **シングルタップ**：選択中のアクションを実行（初期選択は `🎤話す` → 1 タップで録音開始、もう 1 タップで送信）
- **前後スワイプ**：下部ボタンを 1 つずつ移動（`↕読む` 選択中は会話ログの上下スクロール）
- **ダブルタップ（戻る）**：スクロール終了／メニューを閉じる／録音キャンセル／読み上げ停止／アプリ終了
- ※ **長押し（Hi Rokid）** や **カメラボタン** は横取りしません。

---

## セキュリティ設計
- `sdk-token` / `tts-config.json` / `muse-auth.json` はすべてグラス内のアプリ専用領域（`chmod 600`）にのみ保存され、**APK 本体や Git リポジトリには一切含まれません**。
- `debug.keystore`・`build/`・`deps/` は `.gitignore` で除外されています。

## ライセンス・謝辞
Apache License 2.0（詳細は [LICENSE](LICENSE) および [THIRD-PARTY.md](THIRD-PARTY.md) を参照してください）。
- Meta Platforms [muse-gadget-sdk](https://github.com/facebookincubator/muse-gadget-sdk)
- [Eis4TY/rokid-muse-aiui](https://github.com/Eis4TY/rokid-muse-aiui)
