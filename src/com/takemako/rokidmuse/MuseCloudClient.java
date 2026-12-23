package com.takemako.rokidmuse;

import android.util.Base64;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okio.ByteString;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Direct Meta Muse Cloud client over HTTPS + Noise_XX_25519_AESGCM_SHA256 WebSocket.
 * Handles token refresh, /fetch_vms, /link-control registration, /chat/subscribe streaming,
 * /chat/history, and /chat/stream voice note & text message submission.
 */
final class MuseCloudClient {
    private static final String TAG = "RokidMuseCloud";
    private static final MediaType JSON_MEDIA = MediaType.parse("application/json; charset=utf-8");

    static final class ChatMessage {
        final String id;
        final String role; // "user" or "assistant"
        String text;
        boolean done;

        ChatMessage(String id, String role, String text, boolean done) {
            this.id = id;
            this.role = role;
            this.text = text;
            this.done = done;
        }
    }

    interface Listener {
        void onConnectionState(String state, String detail);
        void onMessagesUpdated(List<ChatMessage> messages);
        void onUserTranscript(String transcript);
        void onAssistantReplyDone(String finalText);
        void onAuthExpired();
    }

    private final CredentialStore store;
    private final Listener listener;
    private final OkHttpClient http;
    private final ExecutorService io = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService scheduler = Executors.newSingleThreadScheduledExecutor();

    private volatile boolean active;
    private volatile boolean revoked;
    private volatile boolean sending;
    private final AtomicInteger generation = new AtomicInteger(0);
    private ScheduledFuture<?> retryTask;

    private JSONObject record;
    private Session session;

    // Reply tracking state (with Rokid RV101 Issue #3 unparented-delta acceptance fix)
    private final LinkedHashMap<String, ChatMessage> items = new LinkedHashMap<>();
    private final Set<String> parents = new HashSet<>();
    private final Set<String> seenIds = new HashSet<>();
    private final Set<String> seenEventDigests = new HashSet<>();
    private final List<JSONObject> bufferedEvents = new ArrayList<>();
    private boolean waitingAck;
    private long turnStartedMs;
    private String turnSessionId;
    private final Set<String> turnUserIds = new HashSet<>();
    private boolean turnOpen;
    private String lastSpokenId = "";

    MuseCloudClient(CredentialStore store, Listener listener) {
        this.store = store;
        this.listener = listener;
        this.http =
                new OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(0, TimeUnit.MILLISECONDS) // WebSocket keepalive
                        .writeTimeout(25, TimeUnit.SECONDS)
                        .pingInterval(25, TimeUnit.SECONDS)
                        .build();
    }

    synchronized boolean isConnected() {
        return session != null && session.ready;
    }

    synchronized boolean isSending() {
        return sending;
    }

    void start() {
        if (active) return;
        active = true;
        revoked = false;
        connectAsync();
    }

    void reconnect() {
        stop();
        start();
    }

    void stop() {
        active = false;
        generation.incrementAndGet();
        cancelRetry();
        Session s;
        synchronized (this) {
            s = session;
            session = null;
        }
        if (s != null) s.close();
    }

    void shutdown() {
        stop();
        io.shutdownNow();
        scheduler.shutdownNow();
    }

    void sendVoiceNote(byte[] wavBytes, float durationSec) {
        io.execute(
                () -> {
                    try {
                        String b64 = Base64.encodeToString(wavBytes, Base64.NO_WRAP);
                        JSONObject item =
                                new JSONObject()
                                        .put("type", "file")
                                        .put("mime_type", "audio/wav")
                                        .put("filename", "voice_note.wav")
                                        .put("data_base64", b64);
                        JSONObject body =
                                new JSONObject()
                                        .put("message", "")
                                        .put("output_modality", "text")
                                        .put("items", new JSONArray().put(item));
                        String placeholder = String.format("🎤 音声送信中 (%.1f秒)...", durationSec);
                        sendChatBody(body, placeholder);
                    } catch (Exception e) {
                        Log.e(TAG, "sendVoiceNote error", e);
                        listener.onConnectionState("error", "送信失敗: " + e.getMessage());
                    }
                });
    }

    void sendTextMessage(String text) {
        io.execute(
                () -> {
                    try {
                        JSONObject body =
                                new JSONObject()
                                        .put("message", text)
                                        .put("output_modality", "text");
                        sendChatBody(body, text);
                    } catch (Exception e) {
                        Log.e(TAG, "sendTextMessage error", e);
                        listener.onConnectionState("error", "送信失敗: " + e.getMessage());
                    }
                });
    }

    private void sendChatBody(JSONObject body, String localUserLabel) throws Exception {
        Session s;
        synchronized (this) {
            s = session;
            if (s == null || !s.ready) {
                throw new IOException("Museクラウド未接続です");
            }
            if (sending) {
                throw new IOException("前のメッセージを送信中です");
            }
            sending = true;
        }

        String localUserId = "local-user-" + System.currentTimeMillis();
        synchronized (this) {
            waitingAck = true;
            bufferedEvents.clear();
            turnStartedMs = System.currentTimeMillis();
            turnSessionId = null;
            turnUserIds.clear();
            turnOpen = true;
            items.put(localUserId, new ChatMessage(localUserId, "user", localUserLabel, true));
            trimItems();
        }
        emitSnapshot();

        try {
            body.put("device_id", currentNodeId());
            List<String[]> headers =
                    Arrays.asList(
                            new String[] {"Content-Type", "application/json"},
                            new String[] {"x-request-id", UUID.randomUUID().toString()},
                            new String[] {"x-app-id", "hatch-web"});
            PendingHttp resp =
                    s.httpJson(
                            "/chat/stream",
                            body.toString().getBytes(StandardCharsets.UTF_8),
                            headers,
                            "POST",
                            65_000L);
            if (resp.status < 200 || resp.status >= 300) {
                throw new IOException("Muse応答エラー (HTTP " + resp.status + ")");
            }
            acknowledge(resp.json);
        } catch (Exception e) {
            synchronized (this) {
                waitingAck = false;
                bufferedEvents.clear();
                turnOpen = false;
            }
            throw e;
        } finally {
            sending = false;
        }
    }

    private void connectAsync() {
        int gen = generation.incrementAndGet();
        cancelRetry();
        io.execute(() -> connectBlocking(gen));
    }

    private void connectBlocking(int gen) {
        if (!active || gen != generation.get()) return;
        listener.onConnectionState("connecting", "Museクラウドへ接続中...");
        try {
            JSONObject rec = store.loadAuth();
            if (rec == null
                    || rec.optString("access_token").isEmpty()
                    || rec.optString("refresh_token").isEmpty()) {
                listener.onConnectionState("unpaired", "未ペアリング（ペアリングを実行してください）");
                return;
            }
            record = rec;
            String root = rec.optString("api_url_v2", "https://api.muse.ai").replaceAll("/+$", "");
            if (!root.startsWith("https://")) {
                throw new IOException("API URLはHTTPSである必要があります");
            }

            JSONObject vms;
            try {
                vms = restJson(root + "/fetch_vms", rec.getString("access_token"), null);
            } catch (HttpStatusException hse) {
                if (hse.status != 401) throw hse;
                rec = refreshToken(rec, root, gen);
                record = rec;
                vms = restJson(root + "/fetch_vms", rec.getString("access_token"), null);
            }
            if (!active || gen != generation.get()) return;

            JSONArray vmList = vms.optJSONArray("vm_list");
            JSONObject chosen = null;
            if (vmList != null) {
                for (int i = 0; i < vmList.length(); i++) {
                    JSONObject vm = vmList.optJSONObject(i);
                    if (vm == null || vm.optString("vm_auth_token").isEmpty()) continue;
                    if (vm.optString("vm_ws_url").isEmpty() && vm.optString("vm_url").isEmpty()) continue;
                    if (chosen == null || vm.optBoolean("default", false)) {
                        chosen = vm;
                        if (vm.optBoolean("default", false)) break;
                    }
                }
            }
            if (chosen == null) {
                throw new IOException("利用可能なMuseクラウドVMが見つかりません");
            }

            String host = rec.optString("noise_host", "hatch.metaaivm.com");
            String vmId = chosen.optString("vm_id", chosen.optString("vm_name"));
            String wsUrl = "wss://" + host + "/v1/noise?vm_id=" + java.net.URLEncoder.encode(vmId, "UTF-8");
            String vmToken = chosen.getString("vm_auth_token");

            Session nextSession = new Session(gen, wsUrl, vmToken);
            Session old;
            synchronized (this) {
                old = session;
                session = nextSession;
            }
            if (old != null) old.close();
            nextSession.open();
        } catch (Exception e) {
            if (!active || gen != generation.get()) return;
            Log.w(TAG, "Connect failed: " + e.getMessage());
            if (revoked) {
                listener.onConnectionState("unpaired", "認証期限切れ：再ペアリングしてください");
                listener.onAuthExpired();
            } else {
                listener.onConnectionState("reconnecting", "接続待ち: " + e.getMessage());
                scheduleRetry(gen, 6000L);
            }
        }
    }

    private JSONObject refreshToken(JSONObject rec, String root, int gen) throws Exception {
        String rt = rec.getString("refresh_token");
        String raw = rt.contains(":") ? rt.substring(rt.lastIndexOf(':') + 1) : rt;
        JSONObject req = new JSONObject().put("device_id", currentNodeId());
        JSONObject resp;
        try {
            resp = restJson(root + "/device_token/refresh", "hatch_refresh:" + raw, req);
        } catch (HttpStatusException hse) {
            if (hse.status == 401) {
                revoked = true;
            }
            throw hse;
        }
        JSONObject payload = resp.optJSONObject("payload");
        if (payload == null) payload = resp;
        String newAccess = payload.optString("access_token", "");
        String newRefresh = payload.optString("refresh_token", "");
        if (newAccess.isEmpty() || newRefresh.isEmpty()) {
            throw new IOException("トークン更新レスポンス不正");
        }
        JSONObject next = new JSONObject(rec.toString());
        next.put("access_token", newAccess);
        next.put("refresh_token", newRefresh);
        next.put("access_token_saved_at", System.currentTimeMillis() / 1000L);
        if (payload.has("expires_in")) next.put("expires_in", payload.optInt("expires_in", 14400));
        store.saveAuth(next);
        return next;
    }

    private static final class HttpStatusException extends IOException {
        final int status;

        HttpStatusException(int status) {
            super("Muse HTTP " + status);
            this.status = status;
        }
    }

    private JSONObject restJson(String url, String bearer, JSONObject body) throws Exception {
        Request.Builder rb =
                new Request.Builder()
                        .url(url)
                        .header("Authorization", "Bearer " + bearer)
                        .header("X-API-Version", "1.0.0")
                        .header("Content-Type", "application/json");
        if (body != null) {
            rb.post(RequestBody.create(JSON_MEDIA, body.toString()));
        } else {
            rb.get();
        }
        OkHttpClient restClient =
                http.newBuilder().readTimeout(15, TimeUnit.SECONDS).build();
        try (Response resp = restClient.newCall(rb.build()).execute()) {
            int code = resp.code();
            String respStr = resp.body() != null ? resp.body().string() : "{}";
            Log.i(TAG, "REST " + url + " -> HTTP " + code);
            if (code < 200 || code >= 300) {
                throw new HttpStatusException(code);
            }
            return new JSONObject(respStr);
        }
    }

    private String currentNodeId() {
        if (record != null && !record.optString("device_id").isEmpty()) {
            return record.optString("device_id");
        }
        return PairProtocol.NODE;
    }

    private void scheduleRetry(int gen, long delayMs) {
        cancelRetry();
        if (!active || revoked || gen != generation.get()) return;
        retryTask =
                scheduler.schedule(
                        () -> {
                            if (active && !revoked && gen == generation.get()) {
                                connectAsync();
                            }
                        },
                        delayMs,
                        TimeUnit.MILLISECONDS);
    }

    private synchronized void cancelRetry() {
        if (retryTask != null) {
            retryTask.cancel(false);
            retryTask = null;
        }
    }

    private synchronized void acknowledge(JSONObject response) {
        JSONObject p = response != null ? response.optJSONObject("result") : null;
        if (p == null && response != null) p = response.optJSONObject("payload");
        if (p == null) p = response != null ? response : new JSONObject();

        for (String k : new String[] {"message_id", "reply_to_message_id"}) {
            String v = p.optString(k, "");
            if (!v.isEmpty()) {
                parents.add(v);
                turnUserIds.add(v);
            }
        }
        String sid = p.optString("session_id", response != null ? response.optString("session_id", "") : "");
        if (!sid.isEmpty()) {
            turnSessionId = sid;
        }
        waitingAck = false;
        List<JSONObject> pending = new ArrayList<>(bufferedEvents);
        bufferedEvents.clear();
        for (JSONObject ev : pending) {
            consumeEvent(ev);
        }
    }

    private void onSubscriptionEvent(JSONObject event, byte[] rawLine) {
        String completedReply = null;
        String transcript = null;
        boolean updated = false;

        synchronized (this) {
            long seq = event.optLong("seq", -1);
            if (seq > 0) {
                try {
                    String digest = Base64.encodeToString(Noise.hash(rawLine), Base64.NO_WRAP);
                    if (!seenEventDigests.add(digest)) return;
                    if (seenEventDigests.size() > 800) seenEventDigests.clear();
                } catch (Exception ignored) {
                }
            }
            if (waitingAck) {
                bufferedEvents.add(event);
                if (bufferedEvents.size() > 200) bufferedEvents.remove(0);
                return;
            }
            Result r = consumeEvent(event);
            updated = r.updated;
            completedReply = r.completedReply;
            transcript = r.transcript;
        }

        if (transcript != null) {
            listener.onUserTranscript(transcript);
        }
        if (updated) {
            emitSnapshot();
        }
        if (completedReply != null && !completedReply.isEmpty()) {
            listener.onAssistantReplyDone(completedReply);
        }
    }

    private static final class Result {
        boolean updated;
        String completedReply;
        String transcript;
    }

    private Result consumeEvent(JSONObject event) {
        Result res = new Result();
        if (!"event".equals(event.optString("type"))) return res;
        JSONObject p = event.optJSONObject("payload");
        if (p == null) return res;
        String kind = event.optString("event", "");

        if ("message.user".equals(kind)) {
            String mid = p.optString("message_id", p.optString("id", ""));
            String displayText = p.optString("display_text", p.optString("text", ""));
            if (!displayText.isEmpty()) {
                int idx = displayText.indexOf("\n[file:");
                if (idx >= 0) displayText = displayText.substring(0, idx).trim();
            }
            if (turnOpen && !displayText.isEmpty()) {
                // Replace temporary local user placeholder with actual speech transcript
                String lastLocalKey = null;
                for (String k : items.keySet()) {
                    if (k.startsWith("local-user-")) lastLocalKey = k;
                }
                if (lastLocalKey != null) {
                    items.remove(lastLocalKey);
                }
                String key = mid.isEmpty() ? ("user-" + System.currentTimeMillis()) : mid;
                items.put(key, new ChatMessage(key, "user", displayText, true));
                trimItems();
                res.transcript = displayText;
                res.updated = true;
            }
            return res;
        }

        if (!"delta.message_start".equals(kind)
                && !"delta.text_append".equals(kind)
                && !"delta.message_done".equals(kind)
                && !"message.assistant".equals(kind)) {
            return res;
        }

        String sid = p.optString("session_id", event.optString("session_id", ""));
        String mid = p.optString("message_id", event.optString("message_id", p.optString("id", "")));
        String parent = p.optString("reply_to_message_id", p.optString("parent_message_id", ""));
        if (mid.isEmpty()) return res;

        boolean withinTurnWindow =
                turnOpen
                        && (System.currentTimeMillis() - turnStartedMs) <= 120_000L
                        && (turnSessionId == null || sid.isEmpty() || sid.equals(turnSessionId))
                        && !p.optBoolean("is_thread", false);

        boolean linked =
                withinTurnWindow
                        || (!parent.isEmpty() && (parents.contains(parent) || seenIds.contains(parent)))
                        || seenIds.contains(mid);

        if (!linked) return res;
        if ("message.assistant".equals(kind) && !p.optBoolean("display_text_ready", true)) {
            return res;
        }

        seenIds.add(mid);
        ChatMessage item = items.get(mid);
        if (item == null) {
            item = new ChatMessage(mid, "assistant", "", false);
            items.put(mid, item);
        }

        if ("delta.text_append".equals(kind)) {
            String chunk = p.optString("text", "");
            if (!chunk.isEmpty()) {
                item.text += chunk;
                res.updated = true;
            }
        } else if ("delta.message_done".equals(kind) || "message.assistant".equals(kind)) {
            String fin = p.optString("text", "");
            if (fin.isEmpty()) fin = p.optString("display_text", "");
            if (fin.isEmpty()) fin = p.optString("content", "");
            if (!fin.isEmpty()) item.text = fin;
            item.done = true;
            turnOpen = false;
            res.updated = true;
            String cleaned = cleanDisplayText(item.text, false);
            if (!cleaned.isEmpty() && !mid.equals(lastSpokenId)) {
                lastSpokenId = mid;
                res.completedReply = cleaned;
            }
        }

        if (item.text.length() > 12000) {
            item.text = item.text.substring(item.text.length() - 12000);
        }
        trimItems();
        return res;
    }

    private void trimItems() {
        while (items.size() > 24) {
            String firstKey = items.keySet().iterator().next();
            items.remove(firstKey);
        }
    }

    private void emitSnapshot() {
        List<ChatMessage> out = new ArrayList<>();
        synchronized (this) {
            for (ChatMessage m : items.values()) {
                String t = cleanDisplayText(m.text, !m.done);
                if (!t.trim().isEmpty()) {
                    out.add(new ChatMessage(m.id, m.role, t, m.done));
                }
            }
        }
        listener.onMessagesUpdated(out);
    }

    static String cleanDisplayText(String text, boolean streaming) {
        if (text == null) return "";
        String s = text;
        if (streaming) {
            int start = s.lastIndexOf("[[");
            if (start >= 0) {
                String tail = s.substring(start);
                if ("[[hatch_widget:".startsWith(tail)
                        || tail.matches("^\\[\\[hatch_widget:[^\\]\\r\\n]*\\]?$")) {
                    s = s.substring(0, start);
                }
            } else if (s.endsWith("[")) {
                s = s.substring(0, s.length() - 1);
            }
        }
        return s.replaceAll("\\[\\[hatch_widget:[^\\]\\r\\n]+\\]\\]", "[ウィジェット]");
    }

    private static final class PendingHttp {
        int status;
        final ByteArrayOutputStream body = new ByteArrayOutputStream();
        JSONObject json;
        Exception error;
        boolean done;
    }

    private final class Session extends WebSocketListener {
        final int gen;
        final String url;
        String token;
        WebSocket ws;
        Noise noise;
        Noise.CipherState sendCipher;
        Noise.CipherState recvCipher;
        final MuseWire.Decoder decoder = new MuseWire.Decoder();
        int phase;
        final AtomicInteger nextStreamId = new AtomicInteger(1);
        int controlStreamId;
        int subscribeStreamId;
        String registerReqId;
        volatile boolean ready;
        volatile boolean closed;

        final ByteArrayOutputStream controlBuf = new ByteArrayOutputStream();
        final ByteArrayOutputStream eventBuf = new ByteArrayOutputStream();
        final Map<Integer, PendingHttp> pending = new ConcurrentHashMap<>();
        ScheduledFuture<?> heartbeatTask;
        ScheduledFuture<?> deadlineTask;

        Session(int gen, String url, String token) {
            this.gen = gen;
            this.url = url;
            this.token = token;
        }

        void open() {
            Request req =
                    new Request.Builder()
                            .url(url)
                            .header("Authorization", "Bearer " + token)
                            .build();
            token = "";
            ws = http.newWebSocket(req, this);
            deadlineTask =
                    scheduler.schedule(
                            () -> fail("Museクラウド接続タイムアウト"), 40, TimeUnit.SECONDS);
        }

        @Override
        public void onOpen(WebSocket webSocket, Response response) {
            try {
                if (closed) return;
                noise = new Noise();
                phase = 1;
                webSocket.send(ByteString.of(noise.message1()));
            } catch (Exception e) {
                fail("Noise暗号ハンドシェイク失敗: " + e.getMessage());
            }
        }

        @Override
        public void onMessage(WebSocket webSocket, ByteString bytes) {
            try {
                if (closed) return;
                byte[] raw = bytes.toByteArray();
                if (phase == 1) {
                    noise.message2(raw);
                    webSocket.send(ByteString.of(noise.message3()));
                    Noise.CipherState[] ciphers = noise.split();
                    sendCipher = ciphers[0];
                    recvCipher = ciphers[1];
                    noise = null;
                    phase = 2;
                    Log.i(TAG, "Noise XX established");
                    startControlStream();
                    return;
                }
                if (phase != 2 || raw.length > 65535) {
                    throw new IOException("不正なMuseフレーム");
                }
                byte[] plain = recvCipher.apply(false, Noise.EMPTY, raw);
                MuseWire.Frame frame = decoder.decode(plain);
                if (frame != null) {
                    handleFrame(frame);
                }
            } catch (Exception e) {
                fail("Muse通信エラー: " + e.getMessage());
            }
        }

        @Override
        public void onMessage(WebSocket webSocket, String text) {
            fail("予期しないテキストフレームを受信しました");
        }

        @Override
        public void onFailure(WebSocket webSocket, Throwable t, Response response) {
            fail("ネットワーク切断: " + (t != null ? t.getMessage() : "unknown"));
        }

        @Override
        public void onClosed(WebSocket webSocket, int code, String reason) {
            fail("Museクラウド接続終了 (" + code + ")");
        }

        private void startControlStream() throws Exception {
            controlStreamId = openStream("/link-control", Collections.emptyList());
            registerReqId = UUID.randomUUID().toString();
            String disp =
                    (record != null ? record.optString("display_name", "Rokid") : "Rokid")
                            + " · Muse";
            JSONObject params =
                    new JSONObject()
                            .put("node_id", currentNodeId())
                            .put("display_name", disp)
                            .put("platform", "android")
                            .put("version", "0.4.0")
                            .put("device_family", "homehub")
                            .put("model_id", "rokid-muse-native")
                            .put("is_wakeup_supported", false)
                            .put("commands_v2", new JSONObject());
            JSONObject reg =
                    new JSONObject()
                            .put("type", "req")
                            .put("id", registerReqId)
                            .put("method", "link.register")
                            .put("params", params);
            controlSend(reg);
        }

        private synchronized void sendEncrypted(byte[] envelope) throws Exception {
            if (closed || ws == null || sendCipher == null) {
                throw new IOException("Muse接続が閉じています");
            }
            for (byte[] chunk : MuseWire.chunks(envelope)) {
                byte[] cipher = sendCipher.apply(true, Noise.EMPTY, chunk);
                if (!ws.send(ByteString.of(cipher))) {
                    throw new IOException("WebSocket送信失敗");
                }
            }
        }

        private int openStream(String path, List<String[]> headers) throws Exception {
            int id = nextStreamId.getAndIncrement();
            sendEncrypted(MuseWire.request(id, path, Noise.EMPTY, false, headers, "POST"));
            return id;
        }

        private void controlSend(JSONObject obj) throws Exception {
            byte[] data = obj.toString().getBytes(StandardCharsets.UTF_8);
            byte[] prefix =
                    ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(data.length).array();
            sendEncrypted(MuseWire.bodyChunk(controlStreamId, Noise.concat(prefix, data), false));
        }

        PendingHttp httpJson(
                String path, byte[] body, List<String[]> headers, String method, long timeoutMs)
                throws Exception {
            int id = nextStreamId.getAndIncrement();
            PendingHttp p = new PendingHttp();
            pending.put(id, p);
            try {
                sendEncrypted(MuseWire.request(id, path, body, true, headers, method));
                long deadline = System.currentTimeMillis() + timeoutMs;
                synchronized (p) {
                    while (!p.done) {
                        long rem = deadline - System.currentTimeMillis();
                        if (rem <= 0) {
                            throw new IOException("Museリクエストがタイムアウトしました");
                        }
                        p.wait(rem);
                    }
                }
                if (p.error != null) throw p.error;
                return p;
            } finally {
                pending.remove(id);
            }
        }

        private void handleFrame(MuseWire.Frame f) throws Exception {
            if (f.kind == 5) {
                if (f.id == controlStreamId || f.id == subscribeStreamId) {
                    throw new IOException("Museチャネルがリセットされました");
                }
                PendingHttp p = pending.get(f.id);
                if (p != null) {
                    synchronized (p) {
                        p.error = new IOException("リクエストがリセットされました");
                        p.done = true;
                        p.notifyAll();
                    }
                }
                return;
            }

            if (f.id == controlStreamId) {
                if (f.kind == 3 && f.status >= 400) {
                    throw new IOException("デバイス登録エラー HTTP " + f.status);
                }
                if (f.data.length > 0) controlBuf.write(f.data);
                byte[] buf = controlBuf.toByteArray();
                int offset = 0;
                while (buf.length - offset >= 4) {
                    int len =
                            ByteBuffer.wrap(buf, offset, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
                    if (len < 0 || len > 4 * 1024 * 1024) {
                        throw new IOException("制御メッセージサイズ異常");
                    }
                    if (buf.length - offset < 4 + len) break;
                    if (len > 0) {
                        String msgStr = new String(buf, offset + 4, len, StandardCharsets.UTF_8);
                        handleControlMessage(new JSONObject(msgStr));
                    }
                    offset += 4 + len;
                }
                if (offset > 0) {
                    controlBuf.reset();
                    if (offset < buf.length) controlBuf.write(buf, offset, buf.length - offset);
                }
                if (f.end) throw new IOException("制御チャネル終了");
                return;
            }

            if (f.id == subscribeStreamId) {
                if (f.kind == 3) {
                    Log.i(TAG, "/chat/subscribe HTTP " + f.status);
                    if (f.status != 200) {
                        throw new IOException("購読エラー HTTP " + f.status);
                    }
                    ready = true;
                    if (deadlineTask != null) {
                        deadlineTask.cancel(false);
                        deadlineTask = null;
                    }
                    heartbeatTask =
                            scheduler.scheduleAtFixedRate(
                                    () -> {
                                        try {
                                            sendEncrypted(
                                                    MuseWire.bodyChunk(
                                                            controlStreamId, new byte[4], false));
                                        } catch (Exception e) {
                                            fail("ハートビート失敗");
                                        }
                                    },
                                    20,
                                    20,
                                    TimeUnit.SECONDS);
                    listener.onConnectionState("connected", "オンライン（タップして話す）");
                    io.execute(this::loadRecentHistory);
                }
                if (f.data.length > 0) eventBuf.write(f.data);
                byte[] buf = eventBuf.toByteArray();
                int start = 0;
                for (int i = 0; i < buf.length; i++) {
                    if (buf[i] == '\n') {
                        if (i > start) {
                            byte[] line = Arrays.copyOfRange(buf, start, i);
                            try {
                                JSONObject ev =
                                        new JSONObject(new String(line, StandardCharsets.UTF_8));
                                onSubscriptionEvent(ev, line);
                            } catch (Exception e) {
                                Log.w(TAG, "NDJSON parse warning: " + e.getMessage());
                            }
                        }
                        start = i + 1;
                    }
                }
                if (start > 0) {
                    eventBuf.reset();
                    if (start < buf.length) eventBuf.write(buf, start, buf.length - start);
                }
                if (f.end) throw new IOException("購読チャネル終了");
                return;
            }

            PendingHttp p = pending.get(f.id);
            if (p != null) {
                synchronized (p) {
                    if (f.kind == 3) p.status = f.status;
                    if (f.data.length > 0) p.body.write(f.data);
                    if (f.end) {
                        byte[] raw = p.body.toByteArray();
                        try {
                            p.json =
                                    raw.length > 0
                                            ? new JSONObject(new String(raw, StandardCharsets.UTF_8))
                                            : new JSONObject();
                        } catch (Exception ignored) {
                            p.json = new JSONObject();
                        }
                        p.done = true;
                        p.notifyAll();
                    }
                }
            }
        }

        private void handleControlMessage(JSONObject msg) throws Exception {
            if (registerReqId.equals(msg.optString("id")) && msg.optString("method").isEmpty()) {
                if (msg.has("error") && !msg.isNull("error")) {
                    throw new IOException("Museデバイス登録が拒否されました");
                }
                Log.i(TAG, "Device registered; opening /chat/subscribe");
                List<String[]> headers =
                        Arrays.asList(
                                new String[] {"Content-Type", "application/json"},
                                new String[] {"Accept", "application/x-ndjson"},
                                new String[] {"x-request-id", UUID.randomUUID().toString()},
                                new String[] {"x-app-id", "hatch-web"});
                subscribeStreamId = openStream("/chat/subscribe", headers);
                sendEncrypted(
                        MuseWire.bodyChunk(
                                subscribeStreamId, "{}".getBytes(StandardCharsets.UTF_8), true));
            }
            String ev = msg.optString("event", "");
            if ("link.unpaired".equals(ev) || "node.unpaired".equals(ev)) {
                revoked = true;
                throw new IOException("ペアリングが解除されました");
            }
            if ("link.invoke".equals(msg.optString("method"))) {
                JSONObject reply =
                        new JSONObject()
                                .put("method", "link.result")
                                .put("id", msg.optString("id"))
                                .put("ok", false)
                                .put(
                                        "error",
                                        new JSONObject()
                                                .put("code", "unsupported")
                                                .put("message", "Remote execution is not supported"));
                controlSend(reply);
            }
        }

        private void loadRecentHistory() {
            try {
                PendingHttp resp =
                        httpJson("/chat/history?limit=4", Noise.EMPTY, Collections.emptyList(), "GET", 12_000L);
                if (resp.status < 200 || resp.status >= 300 || resp.json == null) return;
                JSONObject root = resp.json.optJSONObject("result");
                if (root == null) root = resp.json.optJSONObject("payload");
                if (root == null) root = resp.json;
                JSONArray rows = root.optJSONArray("chat_events");
                if (rows == null) rows = root.optJSONArray("messages");
                if (rows == null) rows = root.optJSONArray("items");
                if (rows == null) return;

                List<JSONObject> list = new ArrayList<>();
                for (int i = 0; i < rows.length(); i++) {
                    JSONObject row = rows.optJSONObject(i);
                    if (row != null) list.add(row);
                }
                list.sort(
                        (a, b) ->
                                Long.compare(
                                        a.optLong("occurred_at_ms", 0L),
                                        b.optLong("occurred_at_ms", 0L)));

                boolean changed = false;
                synchronized (MuseCloudClient.this) {
                    for (JSONObject row : list) {
                        String ev = row.optString("event_name", row.optString("event", row.optString("type", "")));
                        JSONObject payload = row.optJSONObject("payload");
                        if (payload == null) payload = row;
                        String role =
                                "message.user".equals(ev)
                                        ? "user"
                                        : ("message.assistant".equals(ev) || "delta.message_done".equals(ev))
                                                ? "assistant"
                                                : row.optString("role", payload.optString("role", ""));
                        if (!"user".equals(role) && !"assistant".equals(role)) continue;
                        String id =
                                row.optString(
                                        "message_id",
                                        payload.optString("message_id", payload.optString("id", "")));
                        String content = row.optString("display_text", "");
                        if (content.isEmpty()) content = payload.optString("display_text", "");
                        if (content.isEmpty()) content = payload.optString("text", "");
                        if (content.isEmpty()) content = payload.optString("content", "");
                        int fileTagIdx = content.indexOf("\n[file:");
                        if (fileTagIdx >= 0) content = content.substring(0, fileTagIdx).trim();
                        if (id.isEmpty() || content.isEmpty()) continue;
                        if (!items.containsKey(id)) {
                            items.put(id, new ChatMessage(id, role, cleanDisplayText(content, false), true));
                            seenIds.add(id);
                            changed = true;
                        }
                    }
                    trimItems();
                }
                if (changed) emitSnapshot();
            } catch (Exception e) {
                Log.w(TAG, "History load skipped: " + e.getMessage());
            }
        }

        void fail(String reason) {
            if (closed) return;
            close();
            if (!active || gen != generation.get()) return;
            Log.w(TAG, "Session failed: " + reason);
            if (revoked) {
                listener.onConnectionState("unpaired", "認証が解除されました。再ペアリングしてください");
                listener.onAuthExpired();
            } else {
                listener.onConnectionState("reconnecting", reason + "（再接続中...）");
                scheduleRetry(gen, 5000L);
            }
        }

        void close() {
            if (closed) return;
            closed = true;
            ready = false;
            if (deadlineTask != null) {
                deadlineTask.cancel(false);
                deadlineTask = null;
            }
            if (heartbeatTask != null) {
                heartbeatTask.cancel(false);
                heartbeatTask = null;
            }
            for (PendingHttp p : pending.values()) {
                synchronized (p) {
                    p.error = new IOException("接続が中断されました");
                    p.done = true;
                    p.notifyAll();
                }
            }
            pending.clear();
            if (sendCipher != null) sendCipher.destroy();
            if (recvCipher != null) recvCipher.destroy();
            try {
                if (ws != null) ws.close(1000, "closed");
            } catch (Exception ignored) {
            }
            ws = null;
        }
    }
}
