package com.takemako.rokidmuse;

import android.Manifest;
import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.net.wifi.WifiInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/**
 * Standalone native Android app for Rokid Glasses (480x640 green monochrome Micro-LED).
 * Uses ONLY YodaOS-Sprite conflict-free gestures:
 *   - Swipe (DPAD UP/DOWN/LEFT/RIGHT): switch action bar / scroll / navigate menu
 *   - Single Tap (ENTER / DPAD_CENTER): activate highlighted button (default: Talk)
 *   - Double Tap (BACK): exit scroll/menu, cancel recording, or exit app
 * Long-press is intentionally NOT intercepted so Rokid's native controls never conflict.
 */
public class MainActivity extends Activity
        implements MuseCloudClient.Listener,
                BlePairManager.Listener,
                VoiceRecorder.Listener,
                TtsPlayer.Listener {

    private static final String TAG = "RokidMuseUI";

    private static final int ACTION_TALK = 0;
    private static final int ACTION_SCROLL = 1;
    private static final int ACTION_SPEAKER = 2;
    private static final int ACTION_MENU = 3;
    private static final int ACTION_COUNT = 4;

    private CredentialStore store;
    private MuseCloudClient cloud;
    private BlePairManager pairManager;
    private VoiceRecorder recorder;
    private TtsPlayer tts;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private TextView headerView;
    private MuseHudView hudView;
    private TextView statusView;
    private ScrollView chatScroll;
    private TextView chatView;
    private TextView menuView;
    private LinearLayout actionBar;
    private final TextView[] actionButtons = new TextView[ACTION_COUNT];
    private TextView hintView;

    private String connectionState = "connecting";
    private boolean ttsSpeaking = false;
    private boolean menuOpen = false;
    private boolean scrollMode = false;
    private int actionIndex = ACTION_TALK;
    private int menuIndex = 0;
    private long lastTapMs = 0L;

    private final Runnable animTick =
            new Runnable() {
                @Override
                public void run() {
                    if (hudView != null) hudView.tick();
                    long delay =
                            (hudView != null && hudView.getMode() == MuseHudView.Mode.IDLE)
                                    ? 100L
                                    : 40L;
                    ui.postDelayed(this, delay);
                }
            };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);

        store = new CredentialStore(this);
        buildUi();
        requestMissingPermissions();

        try {
            DeviceIdentity.init(this);
        } catch (Exception e) {
            Log.w(TAG, "DeviceIdentity init warning: " + e.getMessage());
        }

        tts = new TtsPlayer(this, store, this);
        recorder = new VoiceRecorder(this);
        pairManager = new BlePairManager(this, store, this);
        cloud = new MuseCloudClient(store, this);

        updateHeader();
        refreshActionBar();
        ui.post(animTick);
        handleStartIntent(getIntent());
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleStartIntent(intent);
    }

    private void handleStartIntent(Intent intent) {
        if (intent != null && intent.getBooleanExtra("start_pair", false)) {
            startPairingMode();
            return;
        }
        String testText = intent != null ? intent.getStringExtra("test_text") : null;

        JSONObject auth = store.loadAuth();
        if (auth == null || auth.optString("access_token").isEmpty()) {
            startPairingMode();
        } else {
            pairManager.stop();
            cloud.start();
            if (testText != null && !testText.trim().isEmpty()) {
                ui.postDelayed(() -> cloud.sendTextMessage(testText.trim()), 3500L);
            }
        }
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(0xFF000000);
        root.setPadding(dp(12), dp(10), dp(12), dp(8));

        // Top header bar
        headerView = new TextView(this);
        headerView.setTextColor(0xFF00FF44);
        headerView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        headerView.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
        headerView.setSingleLine(true);
        root.addView(
                headerView,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));

        // StopWatch-style pixel character view (centered 192x192 dot-matrix Jollybot)
        hudView = new MuseHudView(this);
        LinearLayout.LayoutParams hudLp =
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, dp(148));
        hudLp.topMargin = dp(2);
        hudLp.bottomMargin = dp(2);
        root.addView(hudView, hudLp);

        // Status line
        statusView = new TextView(this);
        statusView.setTextColor(0xFF00FF44);
        statusView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        statusView.setTypeface(Typeface.DEFAULT_BOLD);
        statusView.setGravity(Gravity.CENTER_HORIZONTAL);
        statusView.setText("Muse 起動中...");
        LinearLayout.LayoutParams stLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        stLp.bottomMargin = dp(4);
        root.addView(statusView, stLp);

        // Divider
        View div = new View(this);
        div.setBackgroundColor(0xFF006622);
        root.addView(div, new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 2));

        // Chat transcript scroll view
        chatScroll = new ScrollView(this);
        chatScroll.setVerticalScrollBarEnabled(true);
        chatView = new TextView(this);
        chatView.setTextColor(0xFF00FF44);
        chatView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        chatView.setLineSpacing(dp(3), 1.0f);
        chatView.setPadding(0, dp(6), 0, dp(6));
        chatView.setText("タップで話しかけられます。\nスワイプで下のボタン切替、ダブルタップで戻る／終了です。");
        chatScroll.addView(
                chatView,
                new ScrollView.LayoutParams(
                        ScrollView.LayoutParams.MATCH_PARENT,
                        ScrollView.LayoutParams.WRAP_CONTENT));
        root.addView(
                chatScroll,
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Menu view (hidden by default)
        menuView = new TextView(this);
        menuView.setTextColor(0xFF00FF44);
        menuView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        menuView.setLineSpacing(dp(6), 1.0f);
        menuView.setPadding(0, dp(8), 0, dp(8));
        menuView.setVisibility(View.GONE);
        root.addView(
                menuView,
                new LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));

        // Bottom conflict-free action bar (controlled by swipe + tap)
        actionBar = new LinearLayout(this);
        actionBar.setOrientation(LinearLayout.HORIZONTAL);
        actionBar.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams barLp =
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT);
        barLp.topMargin = dp(4);
        barLp.bottomMargin = dp(3);
        for (int i = 0; i < ACTION_COUNT; i++) {
            TextView btn = new TextView(this);
            btn.setGravity(Gravity.CENTER);
            btn.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            btn.setTypeface(Typeface.DEFAULT_BOLD);
            btn.setPadding(dp(4), dp(5), dp(4), dp(5));
            btn.setSingleLine(true);
            LinearLayout.LayoutParams blp =
                    new LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f);
            if (i > 0) blp.leftMargin = dp(4);
            actionButtons[i] = btn;
            actionBar.addView(btn, blp);
        }
        root.addView(actionBar, barLp);

        // Bottom hint bar
        hintView = new TextView(this);
        hintView.setTextColor(0xFF00AA33);
        hintView.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        hintView.setGravity(Gravity.CENTER_HORIZONTAL);
        hintView.setText("タップ:決定 / スワイプ:切替 / ダブルタップ:戻る");
        root.addView(
                hintView,
                new LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT));

        setContentView(root);
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void requestMissingPermissions() {
        List<String> needed = new ArrayList<>();
        String[] perms =
                Build.VERSION.SDK_INT >= 31
                        ? new String[] {
                            Manifest.permission.RECORD_AUDIO,
                            Manifest.permission.BLUETOOTH_ADVERTISE,
                            Manifest.permission.BLUETOOTH_CONNECT,
                            Manifest.permission.BLUETOOTH_SCAN
                        }
                        : new String[] {Manifest.permission.RECORD_AUDIO};
        for (String p : perms) {
            if (checkSelfPermission(p) != PackageManager.PERMISSION_GRANTED) {
                needed.add(p);
            }
        }
        if (!needed.isEmpty()) {
            requestPermissions(needed.toArray(new String[0]), 100);
        }
    }

    private void updateHeader() {
        ui.post(
                () -> {
                    String spk = store.isSpeakerOn() ? "♪ON" : "♪OFF";
                    String net = isNetworkOnline() ? "NET:OK" : "NET:OFF";
                    String st =
                            pairManager.isActive()
                                    ? "PAIR"
                                    : ("connected".equals(connectionState) ? "ONLINE" : "WAIT");
                    headerView.setText("MUSE  |  " + st + "  |  " + net + "  |  " + spk);
                });
    }

    private void refreshActionBar() {
        ui.post(
                () -> {
                    boolean rec = recorder != null && recorder.isRecording();
                    boolean spk = store.isSpeakerOn();
                    String[] labels =
                            new String[] {
                                rec ? "■送信" : "🎤話す",
                                scrollMode ? "読了" : "↕読む",
                                spk ? "♪ON" : "♪OFF",
                                "☰設定"
                            };
                    for (int i = 0; i < ACTION_COUNT; i++) {
                        TextView btn = actionButtons[i];
                        btn.setText(labels[i]);
                        boolean focused = !menuOpen && (i == actionIndex);
                        if (focused) {
                            // High-contrast inverted pill for monochrome green display
                            btn.setBackgroundColor(0xFF00FF44);
                            btn.setTextColor(0xFF000000);
                        } else {
                            btn.setBackgroundColor(0xFF00260B);
                            btn.setTextColor(0xFF00BB33);
                        }
                    }
                    actionBar.setVisibility(menuOpen ? View.GONE : View.VISIBLE);
                    if (menuOpen) {
                        hintView.setText("スワイプ:選択 / タップ:決定 / ダブルタップ:閉じる");
                    } else if (scrollMode) {
                        hintView.setText("スワイプ:上下スクロール / タップ:戻る");
                    } else if (rec) {
                        hintView.setText("タップ:送信 / ダブルタップ:録音キャンセル");
                    } else {
                        hintView.setText("タップ:実行 / スワイプ:ボタン切替 / ダブルタップ:終了");
                    }
                });
    }

    private boolean isNetworkOnline() {
        try {
            ConnectivityManager cm =
                    (ConnectivityManager) getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return false;
            Network nw = cm.getActiveNetwork();
            if (nw == null) return false;
            NetworkCapabilities caps = cm.getNetworkCapabilities(nw);
            return caps != null && caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET);
        } catch (Exception e) {
            return false;
        }
    }

    private String wifiSummary() {
        try {
            WifiManager wm =
                    (WifiManager) getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            if (wm == null) return "Wi-Fi情報取得不可";
            if (!wm.isWifiEnabled()) return "Wi-Fi: OFF";
            WifiInfo info = wm.getConnectionInfo();
            String ssid = info != null ? info.getSSID() : "";
            int ip = info != null ? info.getIpAddress() : 0;
            String ipStr =
                    ip == 0
                            ? "未取得"
                            : String.format(
                                    "%d.%d.%d.%d",
                                    (ip & 0xff),
                                    (ip >> 8 & 0xff),
                                    (ip >> 16 & 0xff),
                                    (ip >> 24 & 0xff));
            return "Wi-Fi: ON\nSSID: "
                    + ssid
                    + "\nIP: "
                    + ipStr
                    + "\nInternet: "
                    + (isNetworkOnline() ? "接続OK" : "未接続");
        } catch (Exception e) {
            return "Wi-Fi確認エラー: " + e.getMessage();
        }
    }

    private void startPairingMode() {
        menuOpen = false;
        scrollMode = false;
        actionIndex = ACTION_MENU;
        updateViewVisibility();
        tts.cancel();
        recorder.cancel();
        cloud.stop();
        hudView.setMode(MuseHudView.Mode.PAIRING);
        statusView.setText("🔗 ペアリング待機中");
        pairManager.start();
        updateHeader();
        refreshActionBar();
    }

    private void openMenu() {
        if (recorder.isRecording()) {
            recorder.cancel();
            hudView.setMode(MuseHudView.Mode.IDLE);
        }
        scrollMode = false;
        menuOpen = true;
        menuIndex = 0;
        updateViewVisibility();
        renderMenu();
        refreshActionBar();
    }

    private void closeMenu() {
        menuOpen = false;
        updateViewVisibility();
        refreshActionBar();
    }

    private void updateViewVisibility() {
        chatScroll.setVisibility(menuOpen ? View.GONE : View.VISIBLE);
        menuView.setVisibility(menuOpen ? View.VISIBLE : View.GONE);
    }

    private String[] menuItems() {
        boolean spk = store.isSpeakerOn();
        return new String[] {
            "スピーカー読み上げ: " + (spk ? "ON → OFF" : "OFF → ON"),
            "Museクラウドへ再接続",
            "Wi-Fi / ネットワーク状態確認",
            "Muse BLEペアリング開始",
            "メニューを閉じる",
            "アプリを終了"
        };
    }

    private void renderMenu() {
        String[] items = menuItems();
        StringBuilder sb = new StringBuilder("【設定メニュー】\n\n");
        for (int i = 0; i < items.length; i++) {
            sb.append(i == menuIndex ? "▶ " : "　 ");
            sb.append(items[i]).append("\n");
        }
        menuView.setText(sb.toString());
    }

    private void activateMenuItem() {
        int idx = menuIndex;
        closeMenu();
        switch (idx) {
            case 0:
                toggleSpeaker();
                break;
            case 1:
                pairManager.stop();
                actionIndex = ACTION_TALK;
                cloud.reconnect();
                updateHeader();
                refreshActionBar();
                break;
            case 2:
                chatView.setText("【ネットワーク状態】\n\n" + wifiSummary());
                statusView.setText("ネットワーク確認");
                updateHeader();
                break;
            case 3:
                startPairingMode();
                break;
            case 4:
                actionIndex = ACTION_TALK;
                refreshActionBar();
                break;
            case 5:
                finish();
                break;
            default:
                break;
        }
    }

    private void toggleSpeaker() {
        boolean next = !store.isSpeakerOn();
        store.setSpeakerOn(next);
        if (!next) tts.cancel();
        statusView.setText(next ? "♪ スピーカー ON" : "スピーカー OFF（字幕のみ）");
        updateHeader();
        refreshActionBar();
    }

    private void handleTalkAction() {
        if (pairManager.isActive()) {
            statusView.setText("ペアリング待機中（☰設定で操作可）");
            return;
        }
        if (ttsSpeaking) {
            tts.cancel();
        }
        if (recorder.isRecording()) {
            statusView.setText("🎤 録音終了・Museへ送信中...");
            hudView.setMode(MuseHudView.Mode.THINKING);
            recorder.stopAndSend();
            refreshActionBar();
            return;
        }
        if (!cloud.isConnected()) {
            statusView.setText("再接続を試みています...");
            cloud.reconnect();
            updateHeader();
            return;
        }
        if (cloud.isSending()) {
            statusView.setText("送信中です。しばらくお待ちください...");
            return;
        }
        statusView.setText("🎤 録音中...（話し終えたらタップ）");
        hudView.setMode(MuseHudView.Mode.LISTENING);
        recorder.start();
        refreshActionBar();
    }

    private void onShortTap() {
        long now = System.currentTimeMillis();
        if (now - lastTapMs < 180L) return;
        lastTapMs = now;

        if (menuOpen) {
            activateMenuItem();
            return;
        }
        if (recorder.isRecording()) {
            handleTalkAction();
            return;
        }
        if (scrollMode) {
            scrollMode = false;
            actionIndex = ACTION_TALK;
            statusView.setText("オンライン（タップして話す）");
            refreshActionBar();
            return;
        }

        switch (actionIndex) {
            case ACTION_TALK:
                handleTalkAction();
                break;
            case ACTION_SCROLL:
                scrollMode = true;
                statusView.setText("↕ スワイプで会話スクロール");
                refreshActionBar();
                break;
            case ACTION_SPEAKER:
                toggleSpeaker();
                break;
            case ACTION_MENU:
                openMenu();
                break;
            default:
                break;
        }
    }

    private long lastSwipeMs = 0L;

    private void onSwipeStep(int dir) {
        long now = System.currentTimeMillis();
        if (now - lastSwipeMs < 180L) return;
        lastSwipeMs = now;
        if (menuOpen) {
            int len = menuItems().length;
            menuIndex = (menuIndex + dir + len) % len;
            renderMenu();
            return;
        }
        if (scrollMode) {
            chatScroll.smoothScrollBy(0, dir * dp(110));
            return;
        }
        if (recorder.isRecording()) {
            return;
        }
        actionIndex = (actionIndex + dir + ACTION_COUNT) % ACTION_COUNT;
        refreshActionBar();
    }

    @Override
    public boolean dispatchKeyEvent(KeyEvent event) {
        int code = event.getKeyCode();
        int action = event.getAction();
        Log.d(TAG, "KeyEvent action=" + action + " code=" + code + " repeat=" + event.getRepeatCount());

        boolean isConfirm =
                code == KeyEvent.KEYCODE_ENTER
                        || code == KeyEvent.KEYCODE_DPAD_CENTER
                        || code == KeyEvent.KEYCODE_NUMPAD_ENTER;

        if (isConfirm) {
            if (action == KeyEvent.ACTION_DOWN) {
                return true;
            }
            if (action == KeyEvent.ACTION_UP) {
                onShortTap();
                return true;
            }
        }

        if (action == KeyEvent.ACTION_DOWN) {
            if (code == KeyEvent.KEYCODE_MENU) {
                if (menuOpen) closeMenu();
                else openMenu();
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_LEFT) {
                onSwipeStep(-1);
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_RIGHT) {
                onSwipeStep(1);
                return true;
            }
            if (code == KeyEvent.KEYCODE_DPAD_UP || code == KeyEvent.KEYCODE_DPAD_DOWN) {
                // Rokid touchpad (ROKID,PSOC-TP-R) emits DPAD_LEFT+UP or DPAD_RIGHT+DOWN
                // for a single physical swipe; consume UP/DOWN so 1 swipe = exactly 1 step.
                return true;
            }
            if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
                if (menuOpen) {
                    closeMenu();
                    return true;
                }
                if (scrollMode) {
                    scrollMode = false;
                    actionIndex = ACTION_TALK;
                    refreshActionBar();
                    return true;
                }
                if (recorder.isRecording()) {
                    recorder.cancel();
                    hudView.setMode(MuseHudView.Mode.IDLE);
                    statusView.setText("録音をキャンセルしました");
                    refreshActionBar();
                    return true;
                }
                if (ttsSpeaking) {
                    tts.cancel();
                    return true;
                }
                finish();
                return true;
            }
        }
        return super.dispatchKeyEvent(event);
    }

    // ---- MuseCloudClient.Listener ----

    @Override
    public void onConnectionState(String state, String detail) {
        ui.post(
                () -> {
                    connectionState = state;
                    statusView.setText(detail);
                    if ("connected".equals(state)) {
                        if (!recorder.isRecording() && !ttsSpeaking) {
                            hudView.setMode(MuseHudView.Mode.IDLE);
                        }
                    } else if ("connecting".equals(state) || "reconnecting".equals(state)) {
                        hudView.setMode(MuseHudView.Mode.CONNECTING);
                    } else if ("unpaired".equals(state)) {
                        hudView.setMode(MuseHudView.Mode.PAIRING);
                    } else {
                        hudView.setMode(MuseHudView.Mode.ERROR);
                    }
                    updateHeader();
                    refreshActionBar();
                });
    }

    @Override
    public void onMessagesUpdated(List<MuseCloudClient.ChatMessage> messages) {
        ui.post(
                () -> {
                    if (messages.isEmpty()) return;
                    StringBuilder sb = new StringBuilder();
                    boolean streaming = false;
                    for (int i = 0; i < messages.size(); i++) {
                        MuseCloudClient.ChatMessage m = messages.get(i);
                        if (i > 0) sb.append("\n\n");
                        if ("user".equals(m.role)) {
                            sb.append("▶ あなた\n").append(m.text);
                        } else {
                            sb.append("◆ Muse\n").append(m.text);
                            if (!m.done) streaming = true;
                        }
                    }
                    chatView.setText(sb.toString());
                    if (!scrollMode) {
                        chatScroll.post(() -> chatScroll.fullScroll(View.FOCUS_DOWN));
                    }
                    if (streaming) {
                        statusView.setText("Muse が返答中...");
                        hudView.setMode(MuseHudView.Mode.SPEAKING);
                    } else if (!ttsSpeaking
                            && !recorder.isRecording()
                            && "connected".equals(connectionState)) {
                        statusView.setText("オンライン（タップして話す）");
                        hudView.setMode(MuseHudView.Mode.IDLE);
                    }
                });
    }

    @Override
    public void onUserTranscript(String transcript) {
        ui.post(
                () -> {
                    statusView.setText("Muse が考え中...");
                    hudView.setMode(MuseHudView.Mode.THINKING);
                });
    }

    @Override
    public void onAssistantReplyDone(String finalText) {
        ui.post(
                () -> {
                    if (store.isSpeakerOn()) {
                        tts.speak(finalText);
                    } else {
                        statusView.setText("オンライン（タップして話す）");
                        hudView.setMode(MuseHudView.Mode.IDLE);
                    }
                });
    }

    @Override
    public void onAuthExpired() {
        ui.post(this::startPairingMode);
    }

    // ---- BlePairManager.Listener ----

    @Override
    public void onPairStatus(String message) {
        ui.post(
                () -> {
                    chatView.setText("【Muse BLEペアリング】\n\n" + message);
                    updateHeader();
                });
    }

    @Override
    public void onPaired(JSONObject authRecord) {
        ui.post(
                () -> {
                    actionIndex = ACTION_TALK;
                    statusView.setText("✅ ペアリング完了！Museへ接続します...");
                    chatView.setText("ペアリングが完了しました。\nMuseクラウドへ接続しています...");
                    hudView.setMode(MuseHudView.Mode.CONNECTING);
                    cloud.reconnect();
                    updateHeader();
                    refreshActionBar();
                });
    }

    @Override
    public void onPairError(String message) {
        ui.post(
                () -> {
                    statusView.setText("ペアリングエラー");
                    chatView.setText("【ペアリングエラー】\n\n" + message);
                    hudView.setMode(MuseHudView.Mode.ERROR);
                    updateHeader();
                });
    }

    // ---- VoiceRecorder.Listener ----

    @Override
    public void onRecordLevel(float level) {
        ui.post(() -> hudView.setAudioLevel(level));
    }

    @Override
    public void onRecordDone(byte[] wavBytes, float seconds) {
        ui.post(
                () -> {
                    statusView.setText(String.format("Museへ送信中 (%.1f秒)...", seconds));
                    hudView.setMode(MuseHudView.Mode.THINKING);
                    refreshActionBar();
                });
        cloud.sendVoiceNote(wavBytes, seconds);
    }

    @Override
    public void onRecordError(String message) {
        ui.post(
                () -> {
                    statusView.setText(message);
                    hudView.setMode(MuseHudView.Mode.IDLE);
                    refreshActionBar();
                });
    }

    // ---- TtsPlayer.Listener ----

    @Override
    public void onTtsStateChanged(boolean speaking) {
        ui.post(
                () -> {
                    ttsSpeaking = speaking;
                    if (speaking) {
                        statusView.setText("♪ Muse が話しています...");
                        hudView.setMode(MuseHudView.Mode.SPEAKING);
                    } else if (!recorder.isRecording() && "connected".equals(connectionState)) {
                        statusView.setText("オンライン（タップして話す）");
                        hudView.setMode(MuseHudView.Mode.IDLE);
                    }
                });
    }

    @Override
    protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        recorder.cancel();
        pairManager.stop();
        tts.shutdown();
        cloud.shutdown();
        super.onDestroy();
    }
}
