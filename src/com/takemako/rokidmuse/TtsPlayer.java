package com.takemako.rokidmuse;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.MediaPlayer;
import android.util.Log;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import okhttp3.Call;
import okhttp3.MediaType;
import okhttp3.OkHttpClient;
import okhttp3.Request;
import okhttp3.RequestBody;
import okhttp3.Response;
import org.json.JSONObject;

/**
 * Sakura Cloud AppRun Japanese TTS client (POST /tts with X-Key -> MP3 -> MediaPlayer).
 * Matches the M5Stack StopWatch Muse TTS architecture with generation-based instant barge-in cancel.
 */
final class TtsPlayer {
    private static final String TAG = "RokidMuseTTS";
    private static final MediaType JSON = MediaType.parse("application/json; charset=utf-8");

    interface Listener {
        void onTtsStateChanged(boolean speaking);
    }

    private final Context context;
    private final CredentialStore store;
    private final Listener listener;
    private final OkHttpClient http;
    private final ExecutorService executor = Executors.newSingleThreadExecutor();
    private final AtomicInteger generation = new AtomicInteger(0);

    private volatile Call activeCall;
    private MediaPlayer mediaPlayer;

    TtsPlayer(Context context, CredentialStore store, Listener listener) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.listener = listener;
        this.http =
                new OkHttpClient.Builder()
                        .connectTimeout(15, TimeUnit.SECONDS)
                        .readTimeout(25, TimeUnit.SECONDS)
                        .writeTimeout(15, TimeUnit.SECONDS)
                        .build();
    }

    void speak(String rawText) {
        if (!store.isSpeakerOn()) return;
        JSONObject cfg = store.loadTtsConfig();
        if (cfg == null) return;
        String url = cfg.optString("url", "").trim();
        String key = cfg.optString("key", "").trim();
        if (url.isEmpty()) return;

        String cleaned = sanitizeForSpeech(rawText);
        if (cleaned.isEmpty()) return;

        int gen = generation.incrementAndGet();
        stopCurrent();
        executor.execute(() -> fetchAndPlay(gen, url, key, cleaned));
    }

    void cancel() {
        generation.incrementAndGet();
        stopCurrent();
        listener.onTtsStateChanged(false);
    }

    void shutdown() {
        cancel();
        executor.shutdownNow();
    }

    private synchronized void stopCurrent() {
        Call c = activeCall;
        activeCall = null;
        if (c != null) {
            try {
                c.cancel();
            } catch (Exception ignored) {
            }
        }
        if (mediaPlayer != null) {
            try {
                if (mediaPlayer.isPlaying()) mediaPlayer.stop();
            } catch (Exception ignored) {
            }
            try {
                mediaPlayer.release();
            } catch (Exception ignored) {
            }
            mediaPlayer = null;
        }
    }

    private void fetchAndPlay(int gen, String url, String key, String text) {
        try {
            if (gen != generation.get()) return;
            listener.onTtsStateChanged(true);

            JSONObject payload = new JSONObject().put("text", text);
            Request.Builder rb =
                    new Request.Builder()
                            .url(url)
                            .post(RequestBody.create(JSON, payload.toString()));
            if (!key.isEmpty()) {
                rb.header("X-Key", key);
            }
            Call call = http.newCall(rb.build());
            activeCall = call;

            File outFile = new File(context.getCacheDir(), "tts_reply_" + gen + ".mp3");
            try (Response resp = call.execute()) {
                if (gen != generation.get()) return;
                if (!resp.isSuccessful() || resp.body() == null) {
                    Log.w(TAG, "TTS HTTP " + resp.code());
                    listener.onTtsStateChanged(false);
                    return;
                }
                try (InputStream in = resp.body().byteStream();
                        FileOutputStream fos = new FileOutputStream(outFile)) {
                    byte[] buf = new byte[8192];
                    int n;
                    while ((n = in.read(buf)) != -1) {
                        if (gen != generation.get()) {
                            outFile.delete();
                            return;
                        }
                        fos.write(buf, 0, n);
                    }
                }
            } finally {
                if (activeCall == call) activeCall = null;
            }

            if (gen != generation.get() || outFile.length() < 256) {
                outFile.delete();
                if (gen == generation.get()) listener.onTtsStateChanged(false);
                return;
            }

            playFile(gen, outFile);
        } catch (Exception e) {
            if (gen == generation.get()) {
                Log.w(TAG, "TTS playback failed: " + e.getMessage());
                listener.onTtsStateChanged(false);
            }
        }
    }

    private synchronized void playFile(int gen, File file) throws Exception {
        if (gen != generation.get()) {
            file.delete();
            return;
        }
        stopCurrent();
        MediaPlayer mp = new MediaPlayer();
        mp.setAudioAttributes(
                new AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build());
        mp.setDataSource(file.getAbsolutePath());
        mp.setOnCompletionListener(
                player -> {
                    file.delete();
                    synchronized (TtsPlayer.this) {
                        if (mediaPlayer == player) {
                            try {
                                player.release();
                            } catch (Exception ignored) {
                            }
                            mediaPlayer = null;
                        }
                    }
                    if (gen == generation.get()) listener.onTtsStateChanged(false);
                });
        mp.setOnErrorListener(
                (player, what, extra) -> {
                    file.delete();
                    synchronized (TtsPlayer.this) {
                        if (mediaPlayer == player) {
                            try {
                                player.release();
                            } catch (Exception ignored) {
                            }
                            mediaPlayer = null;
                        }
                    }
                    if (gen == generation.get()) listener.onTtsStateChanged(false);
                    return true;
                });
        mp.prepare();
        mediaPlayer = mp;
        mp.start();
    }

    private static String sanitizeForSpeech(String text) {
        if (text == null) return "";
        String s = text.replaceAll("\\[\\[hatch_widget:[^\\]\\r\\n]+\\]\\]", "");
        s = s.replaceAll("```[\\s\\S]*?```", " ");
        s = s.replaceAll("[*_`#>]+", " ");
        s = s.replaceAll("\\s+", " ").trim();
        if (s.length() > 600) s = s.substring(0, 600);
        return s;
    }
}
