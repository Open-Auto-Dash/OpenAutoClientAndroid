package com.openautodash.client.bluetooth;

import android.Manifest;
import android.annotation.SuppressLint;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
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
import android.content.pm.PackageManager;
import android.os.ParcelUuid;
import android.os.SystemClock;
import android.util.Log;

import androidx.core.app.ActivityCompat;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;

public class BLEPeripheralAdvertiser {
    private static final String TAG = "BLEPeripheralAdvertiser";
    private static final UUID SERVICE_UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB");
    private static final UUID CHARACTERISTIC_UUID = UUID.fromString("3de187e2-5864-435e-b11b-e1e04ab27579");
    private static final UUID CLIENT_CHARACTERISTIC_CONFIG = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    public interface MessageHandler {
        void onMessageReceived(String message);
        void onConnectionChanged(boolean connected);
        void onDebugStatus(String status);
    }

    private final Context context;
    private final MessageHandler messageHandler;
    private BluetoothManager bluetoothManager;
    private BluetoothAdapter bluetoothAdapter;
    private BluetoothLeAdvertiser advertiser;
    private BluetoothGattServer gattServer;
    private BluetoothGattCharacteristic characteristic;
    private boolean advertising;
    private final Set<BluetoothDevice> connectedDevices = new HashSet<>();
    private static final int CHUNK_DATA_SIZE = 140;
    private static final long DEBUG_EPOCH_MS = SystemClock.elapsedRealtime();

    public BLEPeripheralAdvertiser(Context context, MessageHandler handler) {
        this.context = context;
        this.messageHandler = handler;
    }

    @SuppressLint("MissingPermission")
    public void start() {
        if (advertising) {
            emitStatus(dbg("start skipped: already advertising"));
            return;
        }
        bluetoothManager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bluetoothManager == null) {
            emitStatus(dbg("ble advertiser failed: bt manager null"));
            return;
        }
        bluetoothAdapter = bluetoothManager.getAdapter();
        if (bluetoothAdapter == null) {
            emitStatus(dbg("ble advertiser failed: bt adapter null"));
            return;
        }
        if (!bluetoothAdapter.isEnabled()) {
            emitStatus(dbg("ble advertiser waiting: bluetooth disabled"));
            return;
        }
        advertiser = bluetoothAdapter.getBluetoothLeAdvertiser();
        if (!hasBlePermissions()) {
            emitStatus(dbg("ble advertiser failed: missing permissions"));
            return;
        }
        if (advertiser == null) {
            emitStatus(dbg("ble advertiser failed: advertiser null"));
            return;
        }

        bluetoothAdapter.setName("OpenAutoClient");
        emitStatus(dbg("ble advertiser configuring gatt"));
        setupGattServer();

        AdvertiseSettings settings = new AdvertiseSettings.Builder()
                .setAdvertiseMode(AdvertiseSettings.ADVERTISE_MODE_LOW_POWER)
                .setConnectable(true)
                .setTxPowerLevel(AdvertiseSettings.ADVERTISE_TX_POWER_LOW)
                .build();
        AdvertiseData data = new AdvertiseData.Builder()
                .setIncludeDeviceName(false)
                .addServiceUuid(new ParcelUuid(SERVICE_UUID))
                .build();
        advertiser.startAdvertising(settings, data, advertiseCallback);
        emitStatus(dbg("ble advertiser start requested"));
    }

    @SuppressLint("MissingPermission")
    public void stop() {
        if (advertiser != null && advertising) advertiser.stopAdvertising(advertiseCallback);
        if (gattServer != null) gattServer.close();
        connectedDevices.clear();
        advertising = false;
        advertiser = null;
        gattServer = null;
        characteristic = null;
        emitStatus(dbg("ble advertiser stopped"));
        if (messageHandler != null) messageHandler.onConnectionChanged(false);
    }

    @SuppressLint("MissingPermission")
    public void sendMessage(String message) {
        if (gattServer == null || characteristic == null || connectedDevices.isEmpty()) return;
        if (message == null) return;
        if (message.length() <= CHUNK_DATA_SIZE) {
            notifyAllDevices(message);
            return;
        }

        String chunkId = Long.toHexString(System.currentTimeMillis()).toLowerCase(Locale.US);
        int total = (message.length() + CHUNK_DATA_SIZE - 1) / CHUNK_DATA_SIZE;
        emitStatus("ble message chunking id=" + chunkId + " parts=" + total);
        for (int i = 0; i < total; i++) {
            int start = i * CHUNK_DATA_SIZE;
            int end = Math.min(message.length(), start + CHUNK_DATA_SIZE);
            String part = message.substring(start, end);
            String framed = "CHUNK:" + chunkId + ":" + (i + 1) + ":" + total + ":" + part;
            notifyAllDevices(framed);
        }
    }

    public boolean isConnected() {
        return !connectedDevices.isEmpty();
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            advertising = true;
            Log.d(TAG, "Client BLE advertising started");
            emitStatus(dbg("ble advertiser started"));
        }

        @Override public void onStartFailure(int errorCode) {
            advertising = false;
            Log.e(TAG, "Client BLE advertising failed: " + errorCode);
            emitStatus(dbg("ble advertiser failed code=" + errorCode));
        }
    };

    @SuppressLint("MissingPermission")
    private void setupGattServer() {
        if (gattServer != null) {
            try {
                gattServer.close();
            } catch (Exception ignored) {}
            gattServer = null;
        }
        gattServer = bluetoothManager.openGattServer(context, gattServerCallback);
        if (gattServer == null) {
            emitStatus(dbg("ble advertiser failed: gatt server null"));
            return;
        }

        BluetoothGattService service = new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        characteristic = new BluetoothGattCharacteristic(
                CHARACTERISTIC_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ | BluetoothGattCharacteristic.PERMISSION_WRITE
        );
        characteristic.addDescriptor(new BluetoothGattDescriptor(
                CLIENT_CHARACTERISTIC_CONFIG,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE
        ));
        service.addCharacteristic(characteristic);
        gattServer.addService(service);
        emitStatus(dbg("ble advertiser gatt service added"));
    }

    private final BluetoothGattServerCallback gattServerCallback = new BluetoothGattServerCallback() {
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            emitStatus(dbg("gatt state change addr=" + device.getAddress() + " status=" + status + " newState=" + newState));
            if (status != BluetoothGatt.GATT_SUCCESS) return;
            if (newState == BluetoothGatt.STATE_CONNECTED) connectedDevices.add(device);
            if (newState == BluetoothGatt.STATE_DISCONNECTED) connectedDevices.remove(device);
            emitStatus(dbg(newState == BluetoothGatt.STATE_CONNECTED ? "ble central connected" : "ble central disconnected"));
            if (messageHandler != null) messageHandler.onConnectionChanged(!connectedDevices.isEmpty());
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId, BluetoothGattCharacteristic characteristic,
                                                 boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            if (responseNeeded && gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
            if (messageHandler != null && value != null) {
                messageHandler.onMessageReceived(new String(value));
            }
        }
    };

    private boolean hasBlePermissions() {
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.S) return true;
        return ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_ADVERTISE) == PackageManager.PERMISSION_GRANTED
                && ActivityCompat.checkSelfPermission(context, Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private void emitStatus(String status) {
        Log.d(TAG, status);
        if (messageHandler != null) {
            messageHandler.onDebugStatus(status);
        }
    }

    private String dbg(String msg) {
        return "[diag t+" + (SystemClock.elapsedRealtime() - DEBUG_EPOCH_MS) + "ms] " + msg;
    }

    @SuppressLint("MissingPermission")
    private void notifyAllDevices(String payload) {
        characteristic.setValue(payload.getBytes());
        for (BluetoothDevice device : new HashSet<>(connectedDevices)) {
            gattServer.notifyCharacteristicChanged(device, characteristic, false);
        }
    }
}
