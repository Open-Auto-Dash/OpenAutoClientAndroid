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
import android.os.SystemClock;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;
import androidx.localbroadcastmanager.content.LocalBroadcastManager;

// IMPORT THE APP CLASS TO GET THE CORRECT CHANNEL ID
import com.openautodash.client.App;
import com.openautodash.client.MainActivity;
import com.openautodash.client.R;
import com.openautodash.client.bluetooth.BLEPeripheralAdvertiser;
import com.openautodash.client.pairing.ClientPairingManager;

public class ForegroundService extends Service implements BLEPeripheralAdvertiser.MessageHandler {
    private static final String TAG = "ForeGroundService";
    private static final long DEBUG_EPOCH_MS = SystemClock.elapsedRealtime();

    // Use the exact ID from your App.java
    private static final int NOTIFICATION_ID = 42069;

    private BLEPeripheralAdvertiser bleAdvertiser;
    private ClientPairingManager pairingManager;
    private String pendingPairHello;
    private String pendingPinMessage;
    private final Handler bleHandler = new Handler(Looper.getMainLooper());

    private final Runnable ensureAdvertiserRunning = new Runnable() {
        @Override
        public void run() {
            if (bleAdvertiser != null) {
                sendStatus(diag("ensureAdvertiserRunning tick"));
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
                sendStatus(diag("bluetooth on, starting advertiser"));
                if (bleAdvertiser != null) bleAdvertiser.start();
            } else if (state == BluetoothAdapter.STATE_OFF) {
                sendStatus(diag("bluetooth off, advertiser paused"));
                if (bleAdvertiser != null) bleAdvertiser.stop();
            }
        }
    };

    @Override
    public void onCreate() {
        super.onCreate();
        bleAdvertiser = new BLEPeripheralAdvertiser(this, this);
        pairingManager = new ClientPairingManager(this);
        registerReceiver(bluetoothStateReceiver, new IntentFilter(BluetoothAdapter.ACTION_STATE_CHANGED));
        bleHandler.post(ensureAdvertiserRunning);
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

            pendingPinMessage = String.format("PIN:%f,%f,%s,%s", lat, lng, label, placeId == null ? "" : placeId);
            flushPendingMessages();
        }

        if ("PAIR_QR".equals(action)) {
            String qrPayload = intent.getStringExtra("qrPayload");
            if (qrPayload != null && pairingManager != null) {
                ClientPairingManager.PairingResult result = pairingManager.pairFromDashQr(qrPayload);
                if (result.success) {
                    pendingPairHello = result.phoneHelloJson;
                    sendStatus("pairing hello queued");
                    flushPendingMessages();
                    Log.d(TAG, "Pairing hello sent for dash: " + result.dashName);
                } else {
                    Log.e(TAG, "Pairing failed: " + result.error);
                }
            }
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
            sendStatus("pairing hello sent");
            pendingPairHello = null;
        }
        if (pendingPinMessage != null) {
            bleAdvertiser.sendMessage(pendingPinMessage);
            sendStatus("pin sent");
            pendingPinMessage = null;
        }
    }

    @Override
    public void onMessageReceived(String message) {
        if (message == null) return;
        if (message.startsWith("TELEMETRY:")) {
            // Placeholder for future telemetry request handling.
            Log.d(TAG, "Telemetry message received: " + message);
        }
    }

    @Override
    public void onConnectionChanged(boolean connected) {
        sendStatus(diag(connected ? "ble connected" : "ble disconnected"));
        if (connected) flushPendingMessages();
    }

    @Override
    public void onDebugStatus(String status) {
        sendStatus(diag(status));
    }

    private String diag(String msg) {
        return "[diag t+" + (SystemClock.elapsedRealtime() - DEBUG_EPOCH_MS) + "ms] " + msg;
    }

    private void sendStatus(String data) {
        Intent intent = new Intent("MyServiceData");
        intent.putExtra("data", data);
        LocalBroadcastManager.getInstance(this).sendBroadcast(intent);
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        super.onDestroy();
        bleHandler.removeCallbacks(ensureAdvertiserRunning);
        try {
            unregisterReceiver(bluetoothStateReceiver);
        } catch (Exception ignored) {}
        if (bleAdvertiser != null) bleAdvertiser.stop();
    }
}
