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
import android.util.Log;

import androidx.core.app.ActivityCompat;

import java.util.ArrayDeque;
import java.util.HashSet;
import java.util.Locale;
import java.util.Queue;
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
    private BluetoothGattDescriptor clientConfigDescriptor;
    private boolean advertising;
    private boolean startRequested;
    private final Set<BluetoothDevice> connectedDevices = new HashSet<>();
    private final Set<BluetoothDevice> subscribedDevices = new HashSet<>();
    private final Queue<String> notificationQueue = new ArrayDeque<>();
    private boolean notificationInFlight;
    private static final int CHUNK_DATA_SIZE = 140;

    public BLEPeripheralAdvertiser(Context context, MessageHandler handler) {
        this.context = context;
        this.messageHandler = handler;
    }

    @SuppressLint("MissingPermission")
    public void start() {
        if (advertising || startRequested) {
            Log.d(TAG, "BLE advertiser already running");
            return;
        }
        bluetoothManager = (BluetoothManager) context.getSystemService(Context.BLUETOOTH_SERVICE);
        if (bluetoothManager == null) {
            emitStatus("BLE advertiser failed: Bluetooth manager unavailable");
            return;
        }
        bluetoothAdapter = bluetoothManager.getAdapter();
        if (bluetoothAdapter == null) {
            emitStatus("BLE advertiser failed: Bluetooth adapter unavailable");
            return;
        }
        if (!bluetoothAdapter.isEnabled()) {
            emitStatus("BLE advertiser waiting: Bluetooth disabled");
            return;
        }
        advertiser = bluetoothAdapter.getBluetoothLeAdvertiser();
        if (!hasBlePermissions()) {
            emitStatus("BLE advertiser failed: missing permissions");
            return;
        }
        if (advertiser == null) {
            emitStatus("BLE advertiser failed: advertiser unavailable");
            return;
        }

        bluetoothAdapter.setName("OpenAutoClient");
        Log.d(TAG, "Configuring BLE GATT server");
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
        startRequested = true;
        advertiser.startAdvertising(settings, data, advertiseCallback);
        Log.d(TAG, "BLE advertiser start requested");
    }

    @SuppressLint("MissingPermission")
    public void stop() {
        if (advertiser != null && advertising) advertiser.stopAdvertising(advertiseCallback);
        if (gattServer != null) gattServer.close();
        connectedDevices.clear();
        subscribedDevices.clear();
        notificationQueue.clear();
        notificationInFlight = false;
        advertising = false;
        startRequested = false;
        advertiser = null;
        gattServer = null;
        characteristic = null;
        clientConfigDescriptor = null;
        emitStatus("BLE advertiser stopped");
        if (messageHandler != null) messageHandler.onConnectionChanged(false);
    }

    @SuppressLint("MissingPermission")
    public boolean sendMessage(String message) {
        if (gattServer == null || characteristic == null || connectedDevices.isEmpty()) return false;
        if (message == null) return false;
        if (message.length() <= CHUNK_DATA_SIZE) {
            return notifyAllDevices(message);
        }

        String chunkId = Long.toHexString(System.currentTimeMillis()).toLowerCase(Locale.US);
        int total = (message.length() + CHUNK_DATA_SIZE - 1) / CHUNK_DATA_SIZE;
        Log.d(TAG, "BLE message chunking id=" + chunkId + " parts=" + total);
        boolean started = false;
        for (int i = 0; i < total; i++) {
            int start = i * CHUNK_DATA_SIZE;
            int end = Math.min(message.length(), start + CHUNK_DATA_SIZE);
            String part = message.substring(start, end);
            String framed = "CHUNK:" + chunkId + ":" + (i + 1) + ":" + total + ":" + part;
            started |= notifyAllDevices(framed);
        }
        return started;
    }

    public boolean isConnected() {
        return !connectedDevices.isEmpty();
    }

    private final AdvertiseCallback advertiseCallback = new AdvertiseCallback() {
        @Override public void onStartSuccess(AdvertiseSettings settingsInEffect) {
            startRequested = false;
            advertising = true;
            Log.d(TAG, "Client BLE advertising started");
            emitStatus("BLE advertiser started");
        }

        @Override public void onStartFailure(int errorCode) {
            startRequested = false;
            if (errorCode == AdvertiseCallback.ADVERTISE_FAILED_ALREADY_STARTED) {
                advertising = true;
                Log.d(TAG, "Client BLE advertising was already started");
                emitStatus("BLE advertiser started");
                return;
            }
            advertising = false;
            Log.e(TAG, "Client BLE advertising failed: " + errorCode);
            emitStatus("BLE advertiser failed: " + errorCode);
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
            emitStatus("BLE advertiser failed: GATT server unavailable");
            return;
        }

        BluetoothGattService service = new BluetoothGattService(SERVICE_UUID, BluetoothGattService.SERVICE_TYPE_PRIMARY);
        characteristic = new BluetoothGattCharacteristic(
                CHARACTERISTIC_UUID,
                BluetoothGattCharacteristic.PROPERTY_READ | BluetoothGattCharacteristic.PROPERTY_WRITE | BluetoothGattCharacteristic.PROPERTY_NOTIFY,
                BluetoothGattCharacteristic.PERMISSION_READ | BluetoothGattCharacteristic.PERMISSION_WRITE
        );
        clientConfigDescriptor = new BluetoothGattDescriptor(
                CLIENT_CHARACTERISTIC_CONFIG,
                BluetoothGattDescriptor.PERMISSION_READ | BluetoothGattDescriptor.PERMISSION_WRITE
        );
        characteristic.addDescriptor(clientConfigDescriptor);
        service.addCharacteristic(characteristic);
        gattServer.addService(service);
        Log.d(TAG, "BLE advertiser GATT service added");
    }

    private final BluetoothGattServerCallback gattServerCallback = new BluetoothGattServerCallback() {
        @Override
        public void onConnectionStateChange(BluetoothDevice device, int status, int newState) {
            Log.d(TAG, "GATT state change addr=" + device.getAddress() + " status=" + status + " newState=" + newState);
            if (status != BluetoothGatt.GATT_SUCCESS) return;
            if (newState == BluetoothGatt.STATE_CONNECTED) connectedDevices.add(device);
            if (newState == BluetoothGatt.STATE_DISCONNECTED) {
                connectedDevices.remove(device);
                subscribedDevices.remove(device);
                notificationQueue.clear();
                notificationInFlight = false;
                emitStatus("BLE central disconnected");
                if (messageHandler != null) messageHandler.onConnectionChanged(!connectedDevices.isEmpty());
                return;
            }
            emitStatus("BLE central connected");
            if (messageHandler != null) messageHandler.onConnectionChanged(true);
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onCharacteristicWriteRequest(BluetoothDevice device, int requestId, BluetoothGattCharacteristic characteristic,
                                                  boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            Log.d(TAG, "Characteristic write request responseNeeded=" + responseNeeded
                    + " offset=" + offset
                    + " value=" + (value == null ? "null" : new String(value)));
            if (responseNeeded && gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            }
            if (messageHandler != null && value != null) {
                messageHandler.onMessageReceived(new String(value));
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onDescriptorReadRequest(BluetoothDevice device, int requestId, int offset, BluetoothGattDescriptor descriptor) {
            Log.d(TAG, "Descriptor read request uuid=" + descriptor.getUuid() + " offset=" + offset);
            if (gattServer == null) return;
            if (CLIENT_CHARACTERISTIC_CONFIG.equals(descriptor.getUuid())) {
                byte[] value = descriptor.getValue();
                if (value == null) value = BluetoothGattDescriptor.DISABLE_NOTIFICATION_VALUE;
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
            } else {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, null);
            }
        }

        @SuppressLint("MissingPermission")
        @Override
        public void onDescriptorWriteRequest(BluetoothDevice device, int requestId, BluetoothGattDescriptor descriptor,
                                              boolean preparedWrite, boolean responseNeeded, int offset, byte[] value) {
            Log.d(TAG, "Descriptor write request uuid=" + descriptor.getUuid()
                    + " responseNeeded=" + responseNeeded
                    + " offset=" + offset
                    + " valueLength=" + (value == null ? 0 : value.length));
            if (CLIENT_CHARACTERISTIC_CONFIG.equals(descriptor.getUuid())) {
                descriptor.setValue(value);
                if (responseNeeded && gattServer != null) {
                    gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_SUCCESS, offset, value);
                }
                if (BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE.length == (value == null ? 0 : value.length)
                        && value[0] == BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE[0]
                        && value[1] == BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE[1]) {
                    subscribedDevices.add(device);
                    emitStatus("BLE central subscribed");
                } else {
                    subscribedDevices.remove(device);
                    emitStatus("BLE central unsubscribed");
                }
            } else if (responseNeeded && gattServer != null) {
                gattServer.sendResponse(device, requestId, BluetoothGatt.GATT_FAILURE, offset, value);
            }
        }

        @Override
        public void onNotificationSent(BluetoothDevice device, int status) {
            Log.d(TAG, "Notification sent addr=" + device.getAddress() + " status=" + status);
            synchronized (BLEPeripheralAdvertiser.this) {
                notificationInFlight = false;
                drainNotificationQueueLocked();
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

    @SuppressLint("MissingPermission")
    private synchronized boolean notifyAllDevices(String payload) {
        Set<BluetoothDevice> targets = subscribedDevices.isEmpty() ? connectedDevices : subscribedDevices;
        if (targets.isEmpty()) return false;
        notificationQueue.add(payload);
        drainNotificationQueueLocked();
        return true;
    }

    @SuppressLint("MissingPermission")
    private void drainNotificationQueueLocked() {
        if (notificationInFlight || gattServer == null || characteristic == null || notificationQueue.isEmpty()) return;
        Set<BluetoothDevice> targets = subscribedDevices.isEmpty() ? connectedDevices : subscribedDevices;
        if (targets.isEmpty()) return;

        String payload = notificationQueue.poll();
        characteristic.setValue(payload.getBytes());
        boolean started = false;
        for (BluetoothDevice device : new HashSet<>(targets)) {
            started |= gattServer.notifyCharacteristicChanged(device, characteristic, false);
        }
        notificationInFlight = started;
        Log.d(TAG, "notify payloadType=" + payload.split(":", 2)[0]
                + " targets=" + targets.size()
                + " started=" + started
                + " queued=" + notificationQueue.size());
        if (!started) {
            drainNotificationQueueLocked();
        }
    }
}
