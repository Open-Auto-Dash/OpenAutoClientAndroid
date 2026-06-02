package com.openautodash.client.services;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.bluetooth.BluetoothAdapter;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.IBinder;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

// IMPORT THE APP CLASS TO GET THE CORRECT CHANNEL ID
import com.openautodash.client.App;
import com.openautodash.client.MainActivity;
import com.openautodash.client.R;
import com.openautodash.client.bluetooth.BLEPeripheralAdvertiser;
import com.openautodash.client.cloud.CloudCommandSender;
import com.openautodash.client.cloud.CloudConnectionManager;
import com.openautodash.client.pairing.ClientPairingManager;

import java.util.Locale;

public class ForegroundService extends Service implements BLEPeripheralAdvertiser.MessageHandler {
    private static final String TAG = "ForeGroundService";
    public static final String ACTION_REQUEST_STATUS = "REQUEST_STATUS";
    public static final String ACTION_REQUEST_TELEMETRY = "REQUEST_TELEMETRY";
    public static final String ACTION_SEND_COMMAND = "SEND_COMMAND";
    public static final String STATUS_PREFS = "client_status";
    public static final String KEY_LAST_STATUS = "last_status";
    public static final String KEY_BLE_CONNECTED = "ble_connected";
    public static final String KEY_BLE_AUTHENTICATED = "ble_authenticated";
    public static final String KEY_CLOUD_KNOWN = "cloud_known";
    public static final String KEY_CLOUD_CONNECTED = "cloud_connected";
    public static final String KEY_CLOUD_ONLINE = "cloud_online";
    public static final String KEY_CAR_ON = "car_on";
    // Use the exact ID from your App.java
    private static final int NOTIFICATION_ID = 42069;
    private static final boolean ROUTE_START_COMMANDS_THROUGH_CLOUD = true;

    private BLEPeripheralAdvertiser bleAdvertiser;
    private ClientPairingManager pairingManager;
    private CloudCommandSender cloudCommandSender;
    private CloudConnectionManager cloudConnectionManager;
    private String pendingPairHello;
    private String pendingPinMessage;
    private String pendingPinId;
    private int pendingPinAttempts;
    private boolean authenticated;
    private boolean bleConnected;
    private boolean cloudStateKnown;
    private boolean cloudTelemetryTimeoutPending;
    private boolean cloudStreamTimedOut;
    private Boolean cloudCarOn;
    private String cloudStatus;
    private final Handler bleHandler = new Handler(Looper.getMainLooper());
    private static final int MAX_PIN_SEND_ATTEMPTS = 8;
    private static final long CLOUD_STREAM_TIMEOUT_MS = 5000;

    private final Runnable cloudTelemetryTimeout = new Runnable() {
        @Override
        public void run() {
            cloudTelemetryTimeoutPending = false;
            cloudStreamTimedOut = true;
            cloudStateKnown = true;
            cloudStatus = "cloud connected: ESP32 offline";
            sendConnectionStatus();
        }
    };

    private final Runnable ensureAdvertiserRunning = new Runnable() {
        @Override
        public void run() {
            if (bleAdvertiser != null) {
                bleAdvertiser.start();
            }
            bleHandler.postDelayed(this, 5000);
        }
    };

    private final BroadcastReceiver bluetoothStateReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            if (!BluetoothAdapter.ACTION_STATE_CHANGED.equals(intent.getAction())) return;
            int state = intent.getIntExtra(BluetoothAdapter.EXTRA_STATE, BluetoothAdapter.ERROR);
            if (state == BluetoothAdapter.STATE_ON) {
                if (bleAdvertiser != null) bleAdvertiser.start();
                sendConnectionStatus();
            } else if (state == BluetoothAdapter.STATE_OFF) {
                bleConnected = false;
                authenticated = false;
                updateCloudConnection();
                if (bleAdvertiser != null) bleAdvertiser.stop();
                sendConnectionStatus();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        bleAdvertiser = new BLEPeripheralAdvertiser(this, this);
        pairingManager = new ClientPairingManager(this);
        cloudCommandSender = new CloudCommandSender(this);
        cloudConnectionManager = new CloudConnectionManager(this, new CloudConnectionManager.Listener() {
            @Override
            public void onCloudStatus(String status) {
                if (status != null && status.trim().toLowerCase(Locale.US).startsWith("cloud ")) {
                    String normalizedStatus = status.trim().toLowerCase(Locale.US);
                    if (cloudStreamTimedOut && normalizedStatus.contains("esp32 online")) {
                        cloudStatus = "cloud connected: ESP32 offline";
                    } else {
                        cloudStatus = status;
                    }
                    if (status.trim().toLowerCase(Locale.US).startsWith("cloud connected:")) {
                        cloudStateKnown = true;
                    }
                }
                sendConnectionStatus();
            }

            @Override
            public void onCloudSignalReceived() {
                cloudStreamTimedOut = false;
                cloudStateKnown = true;
                bleHandler.removeCallbacks(cloudTelemetryTimeout);
                cloudTelemetryTimeoutPending = false;
                if (cloudStatus == null || cloudStatus.trim().isEmpty()
                        || cloudStatus.trim().toLowerCase(Locale.US).contains("esp32 offline")) {
                    cloudStatus = "cloud connected: ESP32 online";
                }
                sendConnectionStatus();
            }

            @Override
            public void onVehiclePowerState(boolean carOn) {
                cloudCarOn = carOn;
                sendConnectionStatus();
            }

            @Override
            public void onTelemetry(String payload) {
                cloudStreamTimedOut = false;
                cloudStateKnown = true;
                bleHandler.removeCallbacks(cloudTelemetryTimeout);
                cloudTelemetryTimeoutPending = false;
                sendTelemetry(payload);
            }
        });
        registerReceiver(bluetoothStateReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        bleHandler.post(ensureAdvertiserRunning);
        updateCloudConnection();
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        String action = intent != null ? intent.getAction() : "";
        Log.d(TAG, "onStartCommand: " + action);

        // 1. Handle Commands (SEND_PIN)
        if ("SEND_PIN".equals(action)) {
            double lat = intent.getDoubleExtra("lat", 0);
            double lng = intent.getDoubleExtra("lng", 0);
            String label = intent.getStringExtra("label");
            String placeId = intent.getStringExtra("placeId");

            String safeLabel = label == null ? "" : label.replace(',', ' ');
            pendingPinId = Long.toHexString(System.currentTimeMillis());
            pendingPinAttempts = 0;
            pendingPinMessage = String.format(Locale.US, "PIN:%f,%f,%s,%s,%s", lat, lng, safeLabel, placeId == null ? "" : placeId, pendingPinId);
            sendStatus("pin queued");
        }

        if ("PAIR_QR".equals(action)) {
            String qrPayload = intent.getStringExtra("qrPayload");
            if (qrPayload != null && pairingManager != null) {
                ClientPairingManager.PairingResult result = pairingManager.pairFromDashQr(qrPayload);
                if (result.success) {
                    pendingPairHello = result.phoneHelloJson;
                    sendStatus("pairing hello queued");
                    flushPendingMessages();
                    restartCloudConnectionIfNeeded();
                    Log.d(TAG, "Pairing hello queued for dash: " + result.dashName);
                } else {
                    Log.e(TAG, "Pairing failed: " + result.error);
                }
            }
        }

        if ("PAIRING_DELETED".equals(action)) {
            authenticated = false;
            cloudStateKnown = false;
            cloudStatus = null;
            if (cloudConnectionManager != null) cloudConnectionManager.stop();
            if (bleAdvertiser != null && bleAdvertiser.isConnected()) {
                bleAdvertiser.sendMessage("AUTH_LOGOUT:");
            }
            sendStatus("pairing deleted");
            updateCloudConnection();
        }

        if (ACTION_REQUEST_STATUS.equals(action)) {
            cloudStateKnown = false;
            sendConnectionStatus();
            requestAuthCheck();
        }

        if (ACTION_REQUEST_TELEMETRY.equals(action)) {
            requestTelemetry();
        }

        if (ACTION_SEND_COMMAND.equals(action)) {
            String command = intent != null ? intent.getStringExtra("command") : null;
            sendVehicleCommand(command);
        }

        // 2. Build Notification
        // We use App.ForeGroundService ("foreground_service") to match App.java
        Intent notificationIntent = new Intent(this, MainActivity.class);
        PendingIntent pendingIntent = PendingIntent.getActivity(this,
                0, notificationIntent, PendingIntent.FLAG_IMMUTABLE);

        Notification notification = new NotificationCompat.Builder(this, App.ForeGroundService)
                .setContentTitle("AutoDash Connected")
                .setSmallIcon(R.drawable.ic_ignition_on) // Ensure this icon exists in res/drawable!
                .setPriority(NotificationCompat.PRIORITY_LOW)
                .setContentIntent(pendingIntent)
                .build();

        // 3. Start Foreground
        try {
            startForeground(NOTIFICATION_ID, notification);
        } catch (Exception e) {
            Log.e(TAG, "Error starting foreground service", e);
        }

        if (bleAdvertiser != null) bleAdvertiser.start();
        flushPendingMessages();
        return START_STICKY;
    }

    private void flushPendingMessages() {
        if (bleAdvertiser == null) return;
        if (!bleAdvertiser.isConnected()) {
            if (pendingPairHello != null) sendStatus("pairing hello waiting for ble connection");
            if (pendingPinMessage != null) sendStatus("pin waiting for ble connection");
            return;
        }
        if (pendingPairHello != null) {
            String encoded = android.util.Base64.encodeToString(pendingPairHello.getBytes(), android.util.Base64.NO_WRAP);
            bleAdvertiser.sendMessage("CMD:PAIR_HELLO," + encoded);
            sendStatus("pairing hello sending");
            pendingPairHello = null;
        }
        if (pendingPinMessage != null) {
            pendingPinAttempts++;
            boolean started = bleAdvertiser.sendMessage(pendingPinMessage);
            sendStatus(started ? "pin sent, waiting for dash" : "pin send failed");
            if (pendingPinAttempts < MAX_PIN_SEND_ATTEMPTS) {
                bleHandler.postDelayed(this::flushPendingMessages, 1000);
            } else {
                sendStatus("pin not acknowledged");
                pendingPinMessage = null;
                pendingPinId = null;
                pendingPinAttempts = 0;
            }
        }
    }

    @Override
    public void onMessageReceived(String message) {
        if (message == null) return;
        if (message.startsWith("AUTH_CHALLENGE:")) {
            String challenge = message.substring("AUTH_CHALLENGE:".length());
            String response = pairingManager != null ? pairingManager.createAuthResponse(challenge) : null;
            if (response != null && bleAdvertiser != null && bleAdvertiser.isConnected()) {
                bleAdvertiser.sendMessage(response);
                sendStatus("auth response sent");
            } else {
                authenticated = false;
                sendStatus("not paired");
            }
            return;
        }
        if (message.startsWith("AUTH_RESULT:")) {
            authenticated = "AUTH_RESULT:OK".equals(message);
            updateCloudConnection();
            sendConnectionStatus();
            return;
        }
        if (message.startsWith("ACK:PIN")) {
            String[] parts = message.split(",", 2);
            String ackId = parts.length > 1 ? parts[1] : "";
            if (pendingPinId == null || pendingPinId.equals(ackId)) {
                pendingPinMessage = null;
                pendingPinId = null;
                pendingPinAttempts = 0;
                sendStatus("pin delivered");
            }
            return;
        }
        if (message.startsWith("TELEMETRY:")) {
            Log.d(TAG, "Telemetry message received: " + message);
            sendTelemetry(message);
        }
    }

    @Override
    public void onConnectionChanged(boolean connected) {
        bleConnected = connected;
        if (!connected) authenticated = false;
        updateCloudConnection();
        sendConnectionStatus();
        if (connected) bleHandler.postDelayed(this::flushPendingMessages, 750);
    }

    @Override
    public void onDebugStatus(String status) {
        Log.d(TAG, status);
    }

    private void sendStatus(String data) {
        getSharedPreferences(STATUS_PREFS, MODE_PRIVATE)
                .edit()
                .putString(KEY_LAST_STATUS, data)
                .putBoolean(KEY_BLE_CONNECTED, bleConnected)
                .putBoolean(KEY_BLE_AUTHENTICATED, authenticated)
                .putBoolean(KEY_CLOUD_KNOWN, cloudStateKnown)
                .putBoolean(KEY_CLOUD_CONNECTED, isCloudConnected())
                .putBoolean(KEY_CLOUD_ONLINE, isCloudOnline())
                .putBoolean(KEY_CAR_ON, Boolean.TRUE.equals(cloudCarOn))
                .apply();
        Intent intent = new Intent("MyServiceData");
        intent.putExtra("data", data);
        putConnectionStateExtras(intent);
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent);
    }

    private void sendTelemetry(String payload) {
        Intent intent = new Intent("MyServiceData");
        intent.putExtra("telemetry", payload);
        putConnectionStateExtras(intent);
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent);
    }

    private String getCurrentStatus() {
        if (bleAdvertiser == null) return "ble starting";
        if (authenticated) return "BLE connected";
        if (bleConnected || bleAdvertiser.isConnected()) return "BLE connected, authenticating";
        if (cloudStatus != null && !cloudStatus.trim().isEmpty()) return formatCloudStatus(cloudStatus);
        return "Disconnected";
    }

    private void sendConnectionStatus() {
        sendStatus(getCurrentStatus());
    }

    private String formatCloudStatus(String status) {
        if (status == null || status.trim().isEmpty()) return "Disconnected";
        String trimmed = status.trim();
        if (trimmed.startsWith("cloud connected")) return "Cloud connected" + trimmed.substring("cloud connected".length());
        if (trimmed.startsWith("cloud connecting")) return "Cloud connecting";
        if (trimmed.startsWith("cloud waiting")) return "Cloud waiting for paired vehicle";
        if (trimmed.startsWith("cloud auth failed")) return "Cloud auth failed";
        if (trimmed.startsWith("enable Firebase anonymous auth")) return "Cloud auth setup needed";
        return trimmed;
    }

    private boolean isCloudConnected() {
        return cloudStatus != null && cloudStatus.trim().toLowerCase(Locale.US).startsWith("cloud connected");
    }

    private boolean isCloudOnline() {
        return cloudStatus != null && cloudStatus.trim().toLowerCase(Locale.US).contains("esp32 online");
    }

    private void putConnectionStateExtras(Intent intent) {
        intent.putExtra(KEY_BLE_CONNECTED, bleConnected);
        intent.putExtra(KEY_BLE_AUTHENTICATED, authenticated);
        intent.putExtra(KEY_CLOUD_KNOWN, cloudStateKnown);
        intent.putExtra(KEY_CLOUD_CONNECTED, isCloudConnected());
        intent.putExtra(KEY_CLOUD_ONLINE, isCloudOnline());
        intent.putExtra(KEY_CAR_ON, Boolean.TRUE.equals(cloudCarOn));
    }

    private void requestAuthCheck() {
        if (bleAdvertiser == null) {
            sendConnectionStatus();
            return;
        }
        if (!bleAdvertiser.isConnected()) {
            authenticated = false;
            updateCloudConnection();
            sendConnectionStatus();
            return;
        }
        authenticated = false;
        boolean started = bleAdvertiser.sendMessage("AUTH_CHECK_REQUEST:");
        sendStatus(started ? "Checking authentication..." : getCurrentStatus());
    }

    private void requestTelemetry() {
        if (bleAdvertiser != null && bleAdvertiser.isConnected() && authenticated) {
            bleAdvertiser.sendMessage("TELEMETRY:GET_STATUS");
            return;
        }
        if (cloudConnectionManager != null) {
            cloudConnectionManager.requestTelemetryWindow();
            if (!cloudTelemetryTimeoutPending) {
                cloudTelemetryTimeoutPending = true;
                bleHandler.postDelayed(cloudTelemetryTimeout, CLOUD_STREAM_TIMEOUT_MS);
            }
        }
    }

    private void sendVehicleCommand(String command) {
        if (command == null || command.trim().isEmpty()) return;
        String normalized = command.trim().toUpperCase(Locale.US);
        if (bleAdvertiser != null && bleAdvertiser.isConnected() && authenticated && !shouldRouteThroughCloud(normalized)) {
            bleAdvertiser.sendMessage("CMD:" + normalized);
            sendStatus("command sent by bluetooth");
            return;
        }
        if (cloudCommandSender != null) {
            updateCloudConnection();
            sendStatus("queueing cloud command");
            cloudCommandSender.sendCommand(normalized, (success, status) -> sendStatus(status));
        }
    }

    private boolean shouldRouteThroughCloud(String command) {
        if (!ROUTE_START_COMMANDS_THROUGH_CLOUD) return false;
        return "REMOTE_START".equals(command)
                || "POWER_OFF".equals(command)
                || "POWER_TOGGLE".equals(command);
    }

    private void updateCloudConnection() {
        if (cloudConnectionManager == null) return;
        cloudConnectionManager.start();
    }

    private void restartCloudConnectionIfNeeded() {
        if (cloudConnectionManager == null) return;
        cloudConnectionManager.stop();
        cloudConnectionManager.start();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        super.onDestroy();
        bleHandler.removeCallbacks(ensureAdvertiserRunning);
        bleHandler.removeCallbacks(cloudTelemetryTimeout);
        try {
            unregisterReceiver(bluetoothStateReceiver);
        } catch (Exception ignored) {}
        if (cloudConnectionManager != null) cloudConnectionManager.stop();
        if (bleAdvertiser != null) bleAdvertiser.stop();
    }
}
