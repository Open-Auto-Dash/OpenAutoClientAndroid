package com.openautodash.client.cloud;

import android.content.Context;
import android.util.Log;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.database.DataSnapshot;
import com.google.firebase.database.DatabaseError;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.google.firebase.database.ValueEventListener;
import com.openautodash.client.pairing.ClientPairingManager;

public class CloudConnectionManager {
    private static final String TAG = "CloudConnectionManager";
    public static final String DATABASE_URL = "https://open-autodash-default-rtdb.firebaseio.com/";

    public interface Listener {
        void onCloudStatus(String status);
        void onVehiclePowerState(boolean carOn);
    }

    private final Listener listener;
    private final ClientPairingManager pairingManager;
    private DatabaseReference statusRef;
    private DatabaseReference ackRef;
    private ValueEventListener statusListener;
    private ValueEventListener ackListener;
    private boolean started;
    private String lastAckKey;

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
        statusRef = null;
        ackRef = null;
        statusListener = null;
        ackListener = null;
        lastAckKey = null;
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

        statusListener = new ValueEventListener() {
            @Override
            public void onDataChange(DataSnapshot snapshot) {
                if (!snapshot.exists()) {
                    emit("cloud connected, waiting for ESP32");
                    return;
                }
                Boolean online = snapshot.child("online").getValue(Boolean.class);
                Boolean carOn = snapshot.child("carOn").getValue(Boolean.class);
                String state = Boolean.TRUE.equals(online) ? "ESP32 online" : "ESP32 offline";
                if (carOn != null) {
                    listener.onVehiclePowerState(carOn);
                    state += carOn ? ", car on" : ", car off";
                }
                emit("cloud connected: " + state);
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
                if (status != null) emit("command " + status + (message == null ? "" : ": " + message));
                latest.getRef().removeValue()
                        .addOnFailureListener(e -> Log.e(TAG, "Command ack delete failed", e));
            }

            @Override
            public void onCancelled(DatabaseError error) {
                Log.e(TAG, "Command ack listener cancelled: " + error.getMessage());
            }
        };

        statusRef.addValueEventListener(statusListener);
        ackRef.addValueEventListener(ackListener);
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
