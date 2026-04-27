package com.openautodash.client.services;

import android.app.Notification;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.util.Log;

import androidx.core.app.NotificationCompat;
import androidx.core.app.NotificationManagerCompat;

// IMPORT THE APP CLASS TO GET THE CORRECT CHANNEL ID
import com.openautodash.client.App;
import com.openautodash.client.MainActivity;
import com.openautodash.client.R;
import com.openautodash.client.bluetooth.BLEScanner;

public class ForegroundService extends Service {
    private static final String TAG = "ForeGroundService";

    // Use the exact ID from your App.java
    private static final int NOTIFICATION_ID = 42069;

    private static final long SCAN_INTERVAL_MS = 10000;
    private static final long SCAN_DURATION_MS = 3000;

    private BLEScanner bleScanner;
    private Handler handler;
    private boolean isScanning = false;

    @Override
    public void onCreate() {
        super.onCreate();
        bleScanner = new BLEScanner(this);
        handler = new Handler(Looper.getMainLooper());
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

            if (bleScanner != null) {
                bleScanner.sendLocationPin(lat, lng, label, placeId);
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

        startScanning();
        return START_STICKY;
    }

    private void startScanning() {
        if (!isScanning) {
            isScanning = true;
            scanCycle();
        }
    }

    private void scanCycle() {
        bleScanner.startScanning();
        handler.postDelayed(() -> {
            bleScanner.stopScanning();
            handler.postDelayed(this::scanCycle, SCAN_INTERVAL_MS - SCAN_DURATION_MS);
        }, SCAN_DURATION_MS);
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }

    @Override
    public void onDestroy() {
        super.onDestroy();
        isScanning = false;
        handler.removeCallbacksAndMessages(null);
        if (bleScanner != null) bleScanner.cleanup();
    }
}