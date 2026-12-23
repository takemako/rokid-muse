package com.takemako.rokidmuse;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothManager;
import android.content.Context;
import android.util.AtomicFile;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Locale;
import org.json.JSONObject;

/** Device-local persistent identity for Muse Gadget pairing & cloud registration. */
final class DeviceIdentity {
    static String originalName = "Rokid_Glasses";
    static String bleName = "MuseGadget000000";
    static boolean initialized;

    static synchronized void init(Context context) throws Exception {
        if (initialized) return;
        AtomicFile file = new AtomicFile(new File(context.getFilesDir(), "identity.json"));
        JSONObject data;
        BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        BluetoothAdapter adapter = bm != null ? bm.getAdapter() : null;

        if (file.getBaseFile().exists()) {
            data = new JSONObject(new String(file.readFully(), StandardCharsets.UTF_8));
        } else {
            String original = null;
            try {
                if (adapter != null) original = adapter.getName();
            } catch (SecurityException ignored) {
            }
            if (original == null || original.isEmpty() || original.startsWith("MuseGadget")) {
                original = "Rokid_Glasses";
            }
            byte[] bytes = new byte[6];
            new SecureRandom().nextBytes(bytes);
            bytes[0] = (byte) ((bytes[0] | 2) & 254);
            StringBuilder macBuilder = new StringBuilder();
            for (byte b : bytes) {
                if (macBuilder.length() > 0) macBuilder.append(':');
                macBuilder.append(String.format(Locale.ROOT, "%02x", b & 255));
            }
            String mac = macBuilder.toString();
            String node = "homelink-" + mac.replace(":", "");
            data = new JSONObject()
                    .put("device_id", node)
                    .put("mac", mac)
                    .put("original_name", original);
            FileOutputStream out = null;
            try {
                out = file.startWrite();
                out.write(data.toString().getBytes(StandardCharsets.UTF_8));
                file.finishWrite(out);
            } catch (Exception e) {
                if (out != null) file.failWrite(out);
                throw e;
            }
        }

        if (!data.getString("device_id").matches("homelink-[0-9a-f]{6,12}")
                || !data.getString("mac").matches("([0-9a-f]{2}:){5}[0-9a-f]{2}")) {
            throw new IOException("invalid identity");
        }
        PairProtocol.NODE = data.getString("device_id");
        PairProtocol.MAC = data.getString("mac");
        PairProtocol.DEVICE = "hatch-link:" + PairProtocol.MAC;
        originalName = data.optString("original_name", "Rokid_Glasses");
        try {
            if (adapter != null && adapter.getName() != null && adapter.getName().startsWith("MuseGadget")) {
                adapter.setName(originalName);
            }
        } catch (SecurityException ignored) {
        }
        bleName = "MuseGadget" + PairProtocol.MAC.replace(":", "").substring(6).toUpperCase(Locale.ROOT);
        initialized = true;
    }
}
