package com.openautodash.client.cloud;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;
import com.openautodash.client.pairing.ClientPairingManager;

import java.util.HashMap;
import java.util.Map;

public class CloudConnectionManager {
    private static final String TAG = "CloudConnectionManager";
    public static final String DATABASE_URL = "https://open-autodash-default-rtdb.firebaseio.com/";
    private static final long ESP32_HEARTBEAT_TIMEOUT_MS = 180_000;
    private static final long STALE_CHECK_INTERVAL_MS = 15_000;

    public interface Listener {
        void onCloudStatus(String status);
        void onCloudSignalReceived();
        void onVehiclePowerState(boolean carOn);
        void onTelemetry(String payload);
    }

    private final Listener listener;
    private final ClientPairingManager pairingManager;
    private DatabaseReference statusRef;
    private DatabaseReference ackRef;
    private DatabaseReference telemetryRef;
    private DatabaseReference telemetryRequestRef;
    private ValueEventListener statusListener;
    private ValueEventListener ackListener;
    private ValueEventListener telemetryListener;
    private boolean started;
    private boolean ackInitialSnapshotSeen;
    private String lastAckKey;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private boolean statusSnapshotSeen;
    private boolean lastKnownCarOn;
    private long lastEsp32SeenAtMs;
    private final Runnable staleCheckRunnable = new Runnable() {
        @Override
        public void run() {
            emitCurrentCloudState();
            if (started) handler.postDelayed(this, STALE_CHECK_INTERVAL_MS);
        }
    };

    public CloudConnectionManager(Context context, Listener listener) {
        this.listener = listener;
        this.pairingManager = new ClientPairingManager(context.getApplicationContext());
    }

    public void start() {
        if (started) return;
        started = true;
        emit("cloud connecting");

        FirebaseAuth auth = FirebaseAuth.getInstance();
        FirebaseUser user = auth.getCurrentUser();
        if (user != null) {
            attachListeners();
            return;
        }

        auth.signInAnonymously()
                .addOnSuccessListener(result -> attachListeners())
                .addOnFailureListener(e -> {
                    Log.e(TAG, "Anonymous Firebase auth failed", e);
                    String message = e.getMessage();
                    if (message != null && message.toLowerCase().contains("restricted to administrators")) {
                        emit("enable Firebase anonymous auth");
                    } else {
                        emit("cloud auth failed");
                    }
                    started = false;
                });
    }

    public void stop() {
        if (statusRef != null && statusListener != null) statusRef.removeEventListener(statusListener);
        if (ackRef != null && ackListener != null) ackRef.removeEventListener(ackListener);
        if (telemetryRef != null && telemetryListener != null) telemetryRef.removeEventListener(telemetryListener);
        statusRef = null;
        ackRef = null;
        telemetryRef = null;
        if (telemetryRequestRef != null) telemetryRequestRef.removeValue();
        telemetryRequestRef = null;
        statusListener = null;
        ackListener = null;
        telemetryListener = null;
        ackInitialSnapshotSeen = false;
        lastAckKey = null;
        statusSnapshotSeen = false;
        lastEsp32SeenAtMs = 0;
        handler.removeCallbacks(staleCheckRunnable);
        started = false;
    }

    private void attachListeners() {
        String vehicleId = pairingManager.getPairedDashId();
        if (vehicleId == null || vehicleId.isEmpty()) {
            emit("cloud waiting for paired vehicle");
            started = false;
            return;
        }

        FirebaseDatabase database = FirebaseDatabase.getInstance(DATABASE_URL);
        statusRef = database.getReference("vehicles")
                .child(vehicleId)
                .child("esp32")
                .child("status");
        ackRef = database.getReference("vehicles")
                .child(vehicleId)
                .child("commandAcks");
        telemetryRef = database.getReference("vehicles")
                .child(vehicleId)
                .child("telemetry");
        telemetryRequestRef = database.getReference("vehicles")
                .child(vehicleId)
                .child("streamRequests")
                .child(pairingManager.getPhoneId());

        statusListener = new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                if (!snapshot.exists()) {
                    statusSnapshotSeen = false;
                    lastEsp32SeenAtMs = 0;
                    emit("cloud connected, waiting for ESP32");
                    return;
                }
                Boolean carOn = snapshot.child("carOn").getValue(Boolean.class);
                if (carOn != null) {
                    lastKnownCarOn = carOn;
                    listener.onVehiclePowerState(carOn);
                }
                long lastSeenAt = getLongValue(snapshot.child("lastSeenAt"));
                lastEsp32SeenAtMs = lastSeenAt > 0 ? lastSeenAt : System.currentTimeMillis();
                statusSnapshotSeen = true;
                if (isEsp32Online()) listener.onCloudSignalReceived();
                emitCurrentCloudState();
            }

            @Override
            public void onCancelled(DatabaseError error) {
                Log.e(TAG, "ESP32 status listener cancelled: " + error.getMessage());
                emit("cloud status failed");
            }
        };

        ackListener = new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                if (!ackInitialSnapshotSeen) {
                    ackInitialSnapshotSeen = true;
                    if (snapshot.exists()) {
                        snapshot.getRef().removeValue()
                                .addOnFailureListener(e -> Log.e(TAG, "Stale command ack cleanup failed", e));
                    }
                    return;
                }

                DataSnapshot latest = null;
                long latestAt = Long.MIN_VALUE;
                for (DataSnapshot child : snapshot.getChildren()) {
                    long value = getLongValue(child.child("at"));
                    if (latest == null || value >= latestAt) {
                        latest = child;
                        latestAt = value;
                    }
                }
                if (latest == null) return;
                String key = latest.getKey();
                if (key != null && key.equals(lastAckKey)) return;
                lastAckKey = key;
                String status = latest.child("status").getValue(String.class);
                String message = latest.child("message").getValue(String.class);
                listener.onCloudSignalReceived();
                if (status != null) emit("command " + status + (message == null ? "" : ": " + message));
                latest.getRef().removeValue()
                        .addOnFailureListener(e -> Log.e(TAG, "Command ack delete failed", e));
            }

            @Override
            public void onCancelled(DatabaseError error) {
                Log.e(TAG, "Command ack listener cancelled: " + error.getMessage());
            }
        };

        telemetryListener = new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                if (!snapshot.exists()) return;
                String payload = telemetrySnapshotToPayload(snapshot);
                if (!payload.isEmpty()) {
                    listener.onCloudSignalReceived();
                    listener.onTelemetry("TELEMETRY:" + payload);
                }
            }

            @Override
            public void onCancelled(DatabaseError error) {
                Log.e(TAG, "Telemetry listener cancelled: " + error.getMessage());
            }
        };

        statusRef.addValueEventListener(statusListener);
        ackRef.addValueEventListener(ackListener);
        telemetryRef.addValueEventListener(telemetryListener);
        handler.removeCallbacks(staleCheckRunnable);
        handler.postDelayed(staleCheckRunnable, STALE_CHECK_INTERVAL_MS);
    }

    private void emitCurrentCloudState() {
        if (!statusSnapshotSeen) {
            emit("cloud connected, waiting for ESP32");
            return;
        }
        boolean online = isEsp32Online();
        String state = online ? "ESP32 online" : "ESP32 offline";
        state += lastKnownCarOn ? ", car on" : ", car off";
        emit("cloud connected: " + state);
    }

    private boolean isEsp32Online() {
        return lastEsp32SeenAtMs > 0
                && System.currentTimeMillis() - lastEsp32SeenAtMs <= ESP32_HEARTBEAT_TIMEOUT_MS;
    }

    public void requestTelemetryWindow() {
        if (!started) start();
        if (telemetryRequestRef == null) return;
        Map<String, Object> request = new HashMap<>();
        request.put("expiresAt", System.currentTimeMillis() + 15000);
        telemetryRequestRef.setValue(request)
                .addOnFailureListener(e -> Log.e(TAG, "Telemetry request update failed", e));
    }

    private String telemetrySnapshotToPayload(DataSnapshot snapshot) {
        StringBuilder builder = new StringBuilder();
        for (DataSnapshot child : snapshot.getChildren()) {
            Object value = child.getValue();
            if (value == null) continue;
            String key = child.getKey();
            if (key == null || key.isEmpty()) continue;
            if (builder.length() > 0) builder.append(',');
            builder.append(key).append('=').append(value);
        }
        return builder.toString();
    }

    private long getLongValue(DataSnapshot snapshot) {
        Object value = snapshot.getValue();
        if (value instanceof Long) return (Long) value;
        if (value instanceof Double) return ((Double) value).longValue();
        if (value instanceof String) {
            try {
                return Long.parseLong((String) value);
            } catch (NumberFormatException ignored) {
                return 0;
            }
        }
        return 0;
    }

    private void emit(String status) {
        Log.d(TAG, status);
        if (listener != null) listener.onCloudStatus(status);
    }
}
