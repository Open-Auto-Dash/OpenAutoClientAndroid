package com.openautodash.client.ui.main;

import androidx.lifecycle.LiveData;
import androidx.lifecycle.MutableLiveData;
import androidx.lifecycle.ViewModel;

import java.util.HashMap;
import java.util.Map;

public class MainViewModel extends ViewModel {
    private final MutableLiveData<String> connectionStatus = new MutableLiveData<>("Checking connection...");
    private final MutableLiveData<TelemetryState> telemetry = new MutableLiveData<>(TelemetryState.empty());

    public LiveData<String> getConnectionStatus() {
        return connectionStatus;
    }

    public LiveData<TelemetryState> getTelemetry() {
        return telemetry;
    }

    public void updateConnectionStatus(String status) {
        if (status != null) connectionStatus.setValue(status);
    }

    public void updateTelemetry(String payload) {
        if (payload == null) return;
        Map<String, String> values = parsePayload(payload);
        telemetry.setValue(new TelemetryState(
                parseDouble(values, "speed_kmh"),
                parseDouble(values, "speed_mps"),
                parseDouble(values, "lat"),
                parseDouble(values, "lon"),
                parseDouble(values, "alt"),
                parseDouble(values, "bearing"),
                parseDouble(values, "accuracy"),
                parseDouble(values, "outside_temp_c"),
                values.get("updated_at")
        ));
    }

    private Map<String, String> parsePayload(String payload) {
        Map<String, String> values = new HashMap<>();
        String data = payload.startsWith("TELEMETRY:") ? payload.substring("TELEMETRY:".length()) : payload;
        String[] entries = data.split(",");
        for (String entry : entries) {
            String[] pair = entry.split("=", 2);
            if (pair.length == 2) values.put(pair[0], pair[1]);
        }
        return values;
    }

    private double parseDouble(Map<String, String> values, String key) {
        try {
            String value = values.get(key);
            return value == null || value.isEmpty() ? Double.NaN : Double.parseDouble(value);
        } catch (Exception ignored) {
            return Double.NaN;
        }
    }

    public static class TelemetryState {
        public final double speedKmh;
        public final double speedMps;
        public final double latitude;
        public final double longitude;
        public final double altitude;
        public final double bearing;
        public final double accuracy;
        public final double outsideTempC;
        public final String updatedAt;

        TelemetryState(double speedKmh, double speedMps, double latitude, double longitude,
                       double altitude, double bearing, double accuracy, double outsideTempC, String updatedAt) {
            this.speedKmh = speedKmh;
            this.speedMps = speedMps;
            this.latitude = latitude;
            this.longitude = longitude;
            this.altitude = altitude;
            this.bearing = bearing;
            this.accuracy = accuracy;
            this.outsideTempC = outsideTempC;
            this.updatedAt = updatedAt;
        }

        static TelemetryState empty() {
            return new TelemetryState(Double.NaN, Double.NaN, Double.NaN, Double.NaN,
                    Double.NaN, Double.NaN, Double.NaN, Double.NaN, null);
        }

        public String speedDisplay() {
            return Double.isNaN(speedKmh) ? "0" : String.valueOf(Math.round(speedKmh));
        }

        public String outsideTempDisplay() {
            return Double.isNaN(outsideTempC) ? "--" : Math.round(outsideTempC) + "°";
        }

    }
}
