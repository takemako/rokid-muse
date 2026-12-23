package com.takemako.rokidmuse;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattServer;
import android.bluetooth.BluetoothGattServerCallback;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothManager;
import android.bluetooth.le.AdvertiseCallback;
import android.bluetooth.le.AdvertiseData;
import android.bluetooth.le.AdvertiseSettings;
import android.bluetooth.le.BluetoothLeAdvertiser;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelUuid;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Built-in BLE GATT server & advertiser for Meta Muse Gadget v5 pairing.
 * Saves received Muse device credentials directly into CredentialStore.
 */
final class BlePairManager {
    private static final String TAG = "RokidMuseBLE";
    private static final UUID SERVICE = UUID.fromString("7fdd3d1c-38ea-46cf-8b46-314ecf5f240c");
    private static final UUID RX = UUID.fromString("4d593029-28a2-4a6e-a1f0-3c2d5e8f9b01");
    private static final UUID TX = UUID.fromString("d75dc4ca-7b2b-4e9c-8f0a-1d2e3f4a5b6c");
    private static final UUID CCC = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    interface Listener {
        void onPairStatus(String message);
        void onPaired(JSONObject authRecord);
        void onPairError(String message);
    }

    private final Context context;
    private final CredentialStore store;
    private final Listener listener;
    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final PairProtocol pairing = new PairProtocol();
    private final Semaphore ack = new Semaphore(0);

    private ExecutorService work;
    private BluetoothAdapter adapter;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattServer server;
    private BluetoothGattCharacteristic tx;
    private volatile BluetoothDevice client;
    private volatile boolean active;
    private volatile boolean subscribed;
    private volatile boolean pairedDone;
    private boolean nameChanged;

    private final ByteArrayOutputStream buffer = new ByteArrayOutputStream();
    private int total;
    private int next;
    private int mtu = 23;
    private boolean blocked;
    private String sdkToken;
    private Runnable timeoutTask;

    BlePairManager(Context context, CredentialStore store, Listener listener) {
        this.context = context.getApplicationContext();
        this.store = store;
        this.listener = listener;
    }

    boolean isActive() {
        return active;
    }

    synchronized void start() {
        stop();
        try {
            DeviceIdentity.init(context);
            sdkToken = store.loadSdkToken();
            if (sdkToken.isEmpty()) {
                listener.onPairError("SDKトークン未設定\nMacから deploy.sh を実行してください");
                return;
            }
            BluetoothManager bm = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
            adapter = bm != null ? bm.getAdapter() : null;
            if (adapter == null || !adapter.isEnabled()) {
                listener.onPairError("Bluetoothが無効です");
                return;
            }
            advertiser = adapter.getBluetoothLeAdvertiser();
            if (advertiser == null) {
                listener.onPairError("BLEアドバタイズ非対応です");
                return;
            }

            active = true;
            pairedDone = false;
            subscribed = false;
            client = null;
            blocked = false;
            mtu = 23;
            buffer.reset();
            total = 0;
            next = 0;
            pairing.reset();
            work = Executors.newSingleThreadExecutor();

            server = bm.openGattServer(context, gattCallback);
            if (server == null) {
                throw new Exception("GATTサーバー起動失敗");
            }

            BluetoothGattService svc =
                    new BluetoothGattService(SERVICE, BluetoothGattService.SERVICE_TYPE_PRIMARY);
            BluetoothGattCharacteristic rxChar =
                    new BluetoothGattCharacteristic(
                            RX,
                            BluetoothGattCharacteristic.PROPERTY_WRITE
                                    | BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE,
                            BluetoothGattCharacteristic.PERMISSION_WRITE);
            tx =
                    new BluetoothGattCharacteristic(
                            TX,
                            BluetoothGattCharacteristic.PROPERTY_READ
                                    | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                            BluetoothGattCharacteristic.PERMISSION_READ);
            tx.addDescriptor(
                    new BluetoothGattDescriptor(
                            CCC,
                            BluetoothGattDescriptor.PERMISSION_READ
                                    | BluetoothGattDescriptor.PERMISSION_WRITE));
            svc.addCharacteristic(rxChar);
            svc.addCharacteristic(tx);
            server.addService(svc);

            timeoutTask =
                    () -> {
                        if (active && !pairedDone) {
                            stop();
                            listener.onPairStatus("ペアリング待機タイムアウト\nメニューから再開できます");
                        }
                    };
            mainHandler.postDelayed(timeoutTask, 600_000L);
            listener.onPairStatus("BLEペアリング初期化中...");
        } catch (SecurityException se) {
            Log.e(TAG, "Bluetooth permission error", se);
            stop();
            listener.onPairError("Bluetooth権限エラー: " + se.getMessage());
        } catch (Exception e) {
            Log.e(TAG, "Pair start failed", e);
            stop();
            listener.onPairError("ペアリング起動失敗: " + e.getMessage());
        }
    }

    synchronized void stop() {
        active = false;
        if (timeoutTask != null) {
            mainHandler.removeCallbacks(timeoutTask);
            timeoutTask = null;
        }
        mainHandler.removeCallbacksAndMessages(null);
        try {
            if (advertiser != null) advertiser.stopAdvertising(advCallback);
        } catch (Exception ignored) {
        }
        try {
            if (server != null) server.close();
        } catch (Exception ignored) {
        }
        server = null;
        client = null;
        subscribed = false;
        pairing.reset();
        if (work != null) {
            work.shutdownNow();
            work = null;
        }
        restoreName();
    }

    private void restoreName() {
        if (!nameChanged || adapter == null) return;
        nameChanged = false;
        try {
            adapter.setName(DeviceIdentity.originalName);
            Log.i(TAG, "Restored BT name to " + DeviceIdentity.originalName);
        } catch (Exception ignored) {
        }
    }

    private void startNamedBroadcast(int attempt) {
        if (!active) {
            restoreName();
            return;
        }
        try {
            if (!DeviceIdentity.bleName.equals(adapter.getName())) {
                if (attempt < 20) {
                    mainHandler.postDelayed(() -> startNamedBroadcast(attempt + 1), 100);
                    return;
                }
                restoreName();
                listener.onPairError("BLE名変更に失敗しました");
                return;
            }
            AdvertiseData data =
                    new AdvertiseData.Builder()
                            .addServiceUuid(new ParcelUuid(SERVICE))
                            .addManufacturerData(65535, new byte[] {0})
                            .build();
            AdvertiseData scan = new AdvertiseData.Builder().setIncludeDeviceName(true).build();
            AdvertiseSettings settings =
                    new AdvertiseSettings.Builder()
                            .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_LATENCY)
                            .setConnectable(true)
                            .setTimeout(0)
                            .build();
            advertiser.startAdvertising(settings, data, scan, advCallback);
        } catch (Exception e) {
            restoreName();
            listener.onPairError("BLE広告開始失敗: " + e.getMessage());
        }
    }

    private final AdvertiseCallback advCallback =
            new AdvertiseCallback() {
                @Override
                public void onStartSuccess(AdvertiseSettings settingsInEffect) {
                    Log.i(TAG, "BLE advertising started as " + DeviceIdentity.bleName);
                    listener.onPairStatus(
                            "スマホのMuseアプリで追加してください\n\n"
                                    + "デバイス名: " + DeviceIdentity.bleName + "\n"
                                    + "設定 > デバイス > 開発者モード > デバイス追加\n"
                                    + "Wi-Fi選択が出たら「Use current connection」を選択");
                }

                @Override
                public void onStartFailure(int errorCode) {
                    Log.e(TAG, "BLE advertising failed: " + errorCode);
                    restoreName();
                    listener.onPairError("BLE広告失敗 (code=" + errorCode + ")");
                }
            };

    private final BluetoothGattServerCallback gattCallback =
            new BluetoothGattServerCallback() {
                @Override
                public void onServiceAdded(int status, BluetoothGattService service) {
                    if (status != 0) {
                        listener.onPairError("GATTサービス追加失敗: " + status);
                        return;
                    }
                    try {
                        nameChanged = true;
                        if (!adapter.setName(DeviceIdentity.bleName)) {
                            restoreName();
                            listener.onPairError("BLE名設定に失敗");
                            return;
                        }
                        mainHandler.postDelayed(() -> startNamedBroadcast(0), 150);
                    } catch (Exception e) {
                        restoreName();
                        listener.onPairError("BLE名設定エラー: " + e.getMessage());
                    }
                }

                @Override
                public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
                    Log.i(TAG, "GATT connection state=" + newState);
                    if (newState != 2 && device.equals(client)) {
                        client = null;
                        subscribed = false;
                        ExecutorService exec = work;
                        if (exec != null && !exec.isShutdown()) {
                            exec.execute(
                                    () -> {
                                        pairing.reset();
                                        buffer.reset();
                                        total = 0;
                                        next = 0;
                                        blocked = false;
                                    });
                        }
                    }
                }

                @Override
                public void onMtuChanged(BluetoothDevice device, int value) {
                    mtu = Math.max(23, Math.min(517, value));
                    Log.i(TAG, "GATT MTU=" + mtu);
                }

                @Override
                public void onCharacteristicWriteRequest(
                        BluetoothDevice device,
                        int requestId,
                        BluetoothGattCharacteristic characteristic,
                        boolean preparedWrite,
                        boolean responseNeeded,
                        int offset,
                        byte[] value) {
                    boolean valid =
                            characteristic.getUuid().equals(RX)
                                    && !preparedWrite
                                    && offset == 0
                                    && (client == null || device.equals(client));
                    if (responseNeeded && server != null) {
                        try {
                            server.sendResponse(device, requestId, valid ? 0 : 7, offset, null);
                        } catch (Exception ignored) {
                        }
                    }
                    if (!valid) return;
                    client = device;
                    byte[] packet = value.clone();
                    ExecutorService exec = work;
                    if (exec != null && !exec.isShutdown()) {
                        exec.execute(
                                () -> {
                                    try {
                                        receive(packet);
                                    } catch (Exception e) {
                                        String err = e.getMessage();
                                        if (!"error_pairing_invalid_hello".equals(err)) {
                                            err = "error_pairing_decrypt";
                                        }
                                        try {
                                            sendRaw(err.getBytes(StandardCharsets.UTF_8));
                                        } catch (Exception ignored) {
                                        }
                                        pairing.reset();
                                        try {
                                            if (client != null && server != null) {
                                                server.cancelConnection(client);
                                            }
                                        } catch (Exception ignored) {
                                        }
                                        Log.w(TAG, "Pairing rejected: " + err);
                                    }
                                });
                    }
                }

                @Override
                public void onDescriptorWriteRequest(
                        BluetoothDevice device,
                        int requestId,
                        BluetoothGattDescriptor descriptor,
                        boolean preparedWrite,
                        boolean responseNeeded,
                        int offset,
                        byte[] value) {
                    boolean valid =
                            descriptor.getUuid().equals(CCC)
                                    && !preparedWrite
                                    && offset == 0
                                    && (client == null || device.equals(client));
                    if (valid) {
                        client = device;
                        subscribed = Arrays.equals(value, BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
                    }
                    if (responseNeeded && server != null) {
                        try {
                            server.sendResponse(device, requestId, valid ? 0 : 7, offset, null);
                        } catch (Exception ignored) {
                        }
                    }
                    Log.i(TAG, "NOTIFY_SUBSCRIBED=" + subscribed);
                }

                @Override
                public void onDescriptorReadRequest(
                        BluetoothDevice device,
                        int requestId,
                        int offset,
                        BluetoothGattDescriptor descriptor) {
                    if (server != null) {
                        try {
                            server.sendResponse(
                                    device,
                                    requestId,
                                    0,
                                    offset,
                                    subscribed
                                            ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                                            : BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE);
                        } catch (Exception ignored) {
                        }
                    }
                }

                @Override
                public void onCharacteristicReadRequest(
                        BluetoothDevice device,
                        int requestId,
                        int offset,
                        BluetoothGattCharacteristic characteristic) {
                    if (server != null) {
                        try {
                            server.sendResponse(device, requestId, 0, offset, new byte[0]);
                        } catch (Exception ignored) {
                        }
                    }
                }

                @Override
                public void onNotificationSent(BluetoothDevice device, int status) {
                    if (status == 0) {
                        ack.release();
                    } else {
                        Log.w(TAG, "NOTIFY_FAILED=" + status);
                    }
                }
            };

    private void receive(byte[] p) throws Exception {
        if (p.length >= 3 && (p[0] & 255) == 254) {
            int index = p[1] & 255;
            int count = p[2] & 255;
            if (count == 0) {
                buffer.reset();
                total = next = 0;
                return;
            }
            if (index == 0 || count != total) {
                buffer.reset();
                total = count;
                next = 0;
            }
            if (index != next || index >= total || buffer.size() + p.length - 3 > 8192) {
                buffer.reset();
                total = next = 0;
                return;
            }
            buffer.write(p, 3, p.length - 3);
            next++;
            if (next < total) return;
            p = buffer.toByteArray();
            buffer.reset();
            total = next = 0;
        }
        if (p.length > 8192) throw new Exception("packet too large");
        dispatch(new JSONObject(new String(p, StandardCharsets.UTF_8)), false);
    }

    private void dispatch(JSONObject c, boolean encrypted) throws Exception {
        String action = c.optString("action");
        Log.i(TAG, "RX_ACTION=" + action + " encrypted=" + encrypted);
        if (!encrypted && action.equals("pairing_client_hello")) {
            listener.onPairStatus("スマホと暗号化ハンドシェイク中...");
            send(pairing.hello(c));
            blocked = true;
        } else if (!encrypted && action.equals("pairing_encrypted")) {
            dispatch(pairing.decrypt(c), true);
        } else if (action.equals("get_device_info")) {
            send(pairing.info(true));
        } else if (!encrypted) {
            if (!blocked) sendRaw("error_encryption_required".getBytes(StandardCharsets.UTF_8));
        } else if (action.equals("pairing_client_finished")) {
            pairing.finished(c);
            sendStatus("pairing_confirmed");
            listener.onPairStatus("ペアリング確認完了！認証待機中...");
        } else if (pairing.state != 2) {
            sendStatus("error_pairing_confirm_required");
        } else if (action.equals("wifi_scan")) {
            JSONArray nets =
                    new JSONArray()
                            .put(
                                    new JSONObject()
                                            .put("ssid", "Use current connection")
                                            .put("rssi", -40)
                                            .put("secure", false));
            send(pairing.encrypt(new JSONObject().put("type", "wifi_scan_result").put("networks", nets)));
        } else if (action.equals("provision_v2")) {
            provision(c);
        } else {
            sendStatus("error_unknown_action");
        }
    }

    private void provision(JSONObject c) throws Exception {
        if (!(c.opt("ssid") instanceof String)
                || !(c.opt("password") instanceof String)
                || c.optString("access_token").isEmpty()
                || c.optString("refresh_token").isEmpty()
                || !c.optString("token_type").equals("device")) {
            sendStatus("error_missing_credentials");
            return;
        }
        long g = pairing.provisioning();
        sendStatus("wifi_connecting");
        sendStatus("wifi_connected");

        JSONObject record = new JSONObject();
        for (String k :
                new String[] {"access_token", "refresh_token", "username", "api_url_v2", "noise_host"}) {
            String val = c.optString(k, "");
            if (!val.isEmpty()) record.put(k, val);
        }
        record.put("device_id", PairProtocol.NODE);
        record.put("display_name", DeviceIdentity.originalName);
        record.put("token_type", "device");
        record.put("access_token_saved_at", System.currentTimeMillis() / 1000L);
        record.put("expires_in", 14400);

        synchronized (pairing) {
            if (!pairing.current(g)) return;
            store.saveAuth(record);
        }

        sendStatus("auth_ok");
        pairedDone = true;
        Log.i(TAG, "PAIRING_CREDENTIALS_SAVED");
        mainHandler.post(
                () -> {
                    stop();
                    listener.onPaired(record);
                });
    }

    private void sendStatus(String status) throws Exception {
        JSONObject obj = new JSONObject().put("type", "status").put("status", status);
        if (status.equals("pairing_confirmed")) {
            obj.put("sdk_token", sdkToken);
        }
        send(pairing.encrypt(obj));
    }

    private void send(JSONObject obj) throws Exception {
        byte[] bytes = obj.toString().getBytes(StandardCharsets.UTF_8);
        int size = Math.min(mtu - 3, 160) - 3;
        int count = Math.max(1, (bytes.length + size - 1) / size);
        if (count > 255) throw new Exception("response too large");
        for (int i = 0; i < count; i++) {
            int n = Math.min(size, bytes.length - i * size);
            byte[] p = new byte[n + 3];
            p[0] = (byte) 254;
            p[1] = (byte) i;
            p[2] = (byte) count;
            System.arraycopy(bytes, i * size, p, 3, n);
            sendRaw(p);
            Thread.sleep(30);
        }
    }

    private void sendRaw(byte[] packet) throws Exception {
        BluetoothDevice d = client;
        BluetoothGattServer s = server;
        if (d == null || s == null || !subscribed) throw new Exception("not subscribed");
        ack.drainPermits();
        tx.setValue(packet);
        if (!s.notifyCharacteristicChanged(d, tx, false) || !ack.tryAcquire(2, TimeUnit.SECONDS)) {
            throw new Exception("notify timeout");
        }
    }
}
