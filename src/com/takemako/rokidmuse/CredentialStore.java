package com.takemako.rokidmuse;

import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;

/** App-private storage for Muse tokens, SDK token, TTS config, and preferences. */
final class CredentialStore {
    private final Context context;

    CredentialStore(Context context) {
        this.context = context.getApplicationContext();
    }

    synchronized JSONObject loadAuth() {
        return readJson("muse-auth.json");
    }

    synchronized void saveAuth(JSONObject record) throws Exception {
        writeJson("muse-auth.json", record);
    }

    synchronized void clearAuth() {
        new File(context.getFilesDir(), "muse-auth.json").delete();
    }

    synchronized String loadSdkToken() {
        File f = new File(context.getFilesDir(), "sdk-token");
        if (!f.exists()) return "";
        try {
            return new String(new AtomicFile(f).readFully(), StandardCharsets.UTF_8).trim();
        } catch (Exception e) {
            return "";
        }
    }

    synchronized JSONObject loadTtsConfig() {
        return readJson("tts-config.json");
    }

    synchronized boolean isSpeakerOn() {
        JSONObject prefs = readJson("prefs.json");
        return prefs == null || prefs.optBoolean("speaker_on", true);
    }

    synchronized void setSpeakerOn(boolean on) {
        try {
            JSONObject prefs = readJson("prefs.json");
            if (prefs == null) prefs = new JSONObject();
            prefs.put("speaker_on", on);
            writeJson("prefs.json", prefs);
        } catch (Exception ignored) {
        }
    }

    private JSONObject readJson(String name) {
        File f = new File(context.getFilesDir(), name);
        if (!f.exists()) return null;
        try {
            return new JSONObject(new String(new AtomicFile(f).readFully(), StandardCharsets.UTF_8));
        } catch (Exception e) {
            return null;
        }
    }

    private void writeJson(String name, JSONObject obj) throws Exception {
        AtomicFile file = new AtomicFile(new File(context.getFilesDir(), name));
        FileOutputStream out = null;
        try {
            out = file.startWrite();
            out.write(obj.toString().getBytes(StandardCharsets.UTF_8));
            file.finishWrite(out);
        } catch (Exception e) {
            if (out != null) file.failWrite(out);
            throw e;
        }
    }
}
