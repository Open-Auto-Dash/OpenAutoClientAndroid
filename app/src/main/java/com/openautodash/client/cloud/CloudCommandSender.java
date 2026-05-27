package com.openautodash.client.cloud;

import android.content.Context;
import android.util.Log;

import com.google.firebase.auth.FirebaseAuth;
import com.google.firebase.auth.FirebaseUser;
import com.google.firebase.database.DatabaseReference;
import com.google.firebase.database.FirebaseDatabase;
import com.openautodash.client.pairing.ClientPairingManager;
import com.openautodash.client.pairing.CryptoUtils;

import java.util.HashMap;
import java.util.Map;

public class CloudCommandSender {
    private static final String TAG = "CloudCommandSender";
    private final ClientPairingManager pairingManager;

    public interface Callback {
        void onResult(boolean success, String status);
    }

    public CloudCommandSender(Context context) {
        pairingManager = new ClientPairingManager(context.getApplicationContext());
    }

    public void sendCommand(String type) {
        sendCommand(type, null);
    }

    public void sendCommand(String type, Callback callback) {
        FirebaseAuth auth = FirebaseAuth.getInstance();
        if (auth.getCurrentUser() != null) {
            sendAuthenticated(type, auth.getCurrentUser(), callback);
            return;
        }
        auth.signInAnonymously()
                .addOnSuccessListener(result -> sendAuthenticated(type, result.getUser(), callback))
                .addOnFailureListener(e -> {
                    Log.e(TAG, "Anonymous Firebase auth failed", e);
                    String message = e.getMessage();
                    if (callback != null && message != null && message.toLowerCase().contains("restricted to administrators")) {
                        callback.onResult(false, "enable Firebase anonymous auth");
                    } else if (callback != null) {
                        callback.onResult(false, "cloud auth failed");
                    }
                });
    }

    private void sendAuthenticated(String type, FirebaseUser user, Callback callback) {
        if (user == null) {
            if (callback != null) callback.onResult(false, "cloud auth unavailable");
            return;
        }
        String vehicleId = pairingManager.getPairedDashId();
        String rootSecret = pairingManager.getRootSecret();
        if (vehicleId == null || vehicleId.isEmpty() || rootSecret == null || rootSecret.isEmpty()) {
            Log.w(TAG, "Cannot send cloud command without paired vehicle secret");
            if (callback != null) callback.onResult(false, "cloud command needs paired vehicle");
            return;
        }

        long now = System.currentTimeMillis();
        String commandId = "cmd_" + CryptoUtils.randomId();
        String nonce = CryptoUtils.randomId();
        long expiresAt = now + 30_000;
        String canonical = commandId + "|" + type + "|" + user.getUid() + "|" + nonce + "|" + now + "|" + expiresAt;

        try {
            String signature = CryptoUtils.hmacSha256Hex(rootSecret, canonical);
            Map<String, Object> command = new HashMap<>();
            command.put("id", commandId);
            command.put("type", type);
            command.put("createdAt", now);
            command.put("expiresAt", expiresAt);
            command.put("requestedByUid", user.getUid());
            command.put("phoneId", pairingManager.getPhoneId());
            command.put("nonce", nonce);
            command.put("status", "pending");
            command.put("signature", signature);

            DatabaseReference ref = FirebaseDatabase.getInstance(CloudConnectionManager.DATABASE_URL)
                    .getReference("vehicles")
                    .child(vehicleId)
                    .child("commands")
                    .child(commandId);
            ref.setValue(command)
                    .addOnSuccessListener(unused -> {
                        Log.d(TAG, "Cloud command queued: " + type);
                        if (callback != null) callback.onResult(true, "command queued by cloud");
                    })
                    .addOnFailureListener(e -> {
                        Log.e(TAG, "Cloud command write failed", e);
                        if (callback != null) callback.onResult(false, "cloud command failed");
                    });
        } catch (Exception e) {
            Log.e(TAG, "Cloud command signing failed", e);
            if (callback != null) callback.onResult(false, "cloud command signing failed");
        }
    }
}
