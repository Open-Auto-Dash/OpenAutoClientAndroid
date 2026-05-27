package com.openautodash.client.pairing;

import android.content.Context;
import android.content.SharedPreferences;

import org.json.JSONObject;

import java.security.KeyPair;
import java.util.ArrayList;
import java.util.List;

public class ClientPairingManager {
    private static final String PREFS = "client_pairing";
    private static final String KEY_PHONE_ID = "phone_id";
    private static final String KEY_DASH = "paired_dash";

    private final SharedPreferences prefs;

    public ClientPairingManager(Context context) {
        prefs = context.getApplicationContext().getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public synchronized PairingResult pairFromDashQr(String qrPayload) {
        try {
            JSONObject dash = new JSONObject(qrPayload);
            if (System.currentTimeMillis() > dash.optLong("expiresAt", 0)) {
                return PairingResult.error("QR expired");
            }

            String pairingId = dash.optString("pairingId");
            String dashPublicKey = dash.optString("dashPublicKey");
            String dashId = dash.optString("dashId");
            String dashName = dash.optString("dashName", "OpenAutoDash");
            if (pairingId.isEmpty() || dashPublicKey.isEmpty() || dashId.isEmpty()) {
                return PairingResult.error("Invalid QR payload");
            }

            KeyPair phonePair = CryptoUtils.generateEcKeyPair();
            byte[] shared = CryptoUtils.sharedSecret(phonePair, dashPublicKey);
            byte[] root = CryptoUtils.hkdf(shared, pairingId, "oad-pair-root", 32);

            String phoneId = getPhoneId();
            JSONObject phoneHello = new JSONObject();
            phoneHello.put("pairingId", pairingId);
            phoneHello.put("phoneId", phoneId);
            phoneHello.put("displayName", android.os.Build.MODEL == null ? "Android Phone" : android.os.Build.MODEL);
            phoneHello.put("phonePublicKey", CryptoUtils.encodePublicKey(phonePair.getPublic()));

            JSONObject saved = new JSONObject();
            saved.put("dashId", dashId);
            saved.put("dashName", dashName);
            saved.put("rootSecret", CryptoUtils.b64(root));
            saved.put("pairedAt", System.currentTimeMillis());
            prefs.edit().putString(KEY_DASH, saved.toString()).apply();

            return PairingResult.success(phoneHello.toString(), dashName);
        } catch (Exception e) {
            return PairingResult.error("Pairing parse/crypto failed");
        }
    }

    public String getPhoneId() {
        String id = prefs.getString(KEY_PHONE_ID, null);
        if (id == null) {
            id = CryptoUtils.randomId();
            prefs.edit().putString(KEY_PHONE_ID, id).apply();
        }
        return id;
    }

    public synchronized String getPairedDashId() {
        String saved = prefs.getString(KEY_DASH, null);
        if (saved == null) return null;
        try {
            return new JSONObject(saved).optString("dashId", null);
        } catch (Exception ignored) {
            return null;
        }
    }

    public synchronized String getRootSecret() {
        String saved = prefs.getString(KEY_DASH, null);
        if (saved == null) return null;
        try {
            return new JSONObject(saved).optString("rootSecret", null);
        } catch (Exception ignored) {
            return null;
        }
    }

    public synchronized List<PairedDash> getPairedDashes() {
        List<PairedDash> dashes = new ArrayList<>();
        String saved = prefs.getString(KEY_DASH, null);
        if (saved == null) return dashes;
        try {
            JSONObject dash = new JSONObject(saved);
            dashes.add(new PairedDash(
                    dash.optString("dashId"),
                    dash.optString("dashName", "OpenAutoDash"),
                    dash.optLong("pairedAt", 0),
                    dash.optString("rootSecret", "")
            ));
        } catch (Exception ignored) {}
        return dashes;
    }

    public synchronized void deletePairedDash(String dashId) {
        String saved = prefs.getString(KEY_DASH, null);
        if (saved == null) return;
        try {
            JSONObject dash = new JSONObject(saved);
            if (dashId == null || dashId.equals(dash.optString("dashId"))) {
                prefs.edit().remove(KEY_DASH).apply();
            }
        } catch (Exception ignored) {
            prefs.edit().remove(KEY_DASH).apply();
        }
    }

    public synchronized String createAuthResponse(String challenge) {
        if (challenge == null || challenge.isEmpty()) return null;
        String saved = prefs.getString(KEY_DASH, null);
        if (saved == null) return null;
        try {
            JSONObject dash = new JSONObject(saved);
            String rootSecret = dash.optString("rootSecret");
            if (rootSecret.isEmpty()) return null;
            String mac = CryptoUtils.hmacSha256B64(rootSecret, "AUTH:" + challenge);
            return "AUTH_RESPONSE:" + getPhoneId() + "," + mac;
        } catch (Exception ignored) {
            return null;
        }
    }

    public static class PairedDash {
        public final String dashId;
        public final String dashName;
        public final long pairedAt;
        public final String rootSecret;

        public PairedDash(String dashId, String dashName, long pairedAt, String rootSecret) {
            this.dashId = dashId;
            this.dashName = dashName;
            this.pairedAt = pairedAt;
            this.rootSecret = rootSecret;
        }
    }

    public static class PairingResult {
        public final boolean success;
        public final String phoneHelloJson;
        public final String dashName;
        public final String error;

        private PairingResult(boolean success, String phoneHelloJson, String dashName, String error) {
            this.success = success;
            this.phoneHelloJson = phoneHelloJson;
            this.dashName = dashName;
            this.error = error;
        }

        public static PairingResult success(String phoneHelloJson, String dashName) {
            return new PairingResult(true, phoneHelloJson, dashName, null);
        }

        public static PairingResult error(String error) {
            return new PairingResult(false, null, null, error);
        }
    }
}
