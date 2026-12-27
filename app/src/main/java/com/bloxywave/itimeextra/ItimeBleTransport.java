package com.bloxywave.itimeextra;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.content.Context;

import com.rd.rdnordic.main.BLEAgmHelper;
import com.rd.rdnordic.platform.jieli.RDJieLiBase;

import java.util.UUID;

import va.a;

/**
 * Adapter around the same BLEAgmHelper used by the original iTime app.
 *
 * BLEAgmHelper owns GATT connection, service discovery, notification setup,
 * MTU negotiation, and serialized characteristic writes. WatchOpImpl remains
 * responsible for RCSP parsing, authentication, and watch initialization.
 */
public final class ItimeBleTransport {
    public static final UUID JL_SERVICE =
            UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb");
    public static final UUID JL_WRITE =
            UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb");
    public static final UUID JL_NOTIFY =
            UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb");

    public interface Listener {
        void onStatus(String message);
        void onReady(BluetoothDevice device);
        void onData(BluetoothDevice device, byte[] data);
        void onDisconnected(BluetoothDevice device, String reason);
        void onError(String message);
    }

    private final Listener listener;
    private final BLEAgmHelper helper;
    private final BleListener bleListener = new BleListener();

    private BluetoothDevice device;
    private boolean ready;
    private boolean released;
    private int negotiatedMtu = 206;
    private int notificationsReceived;
    private int writesAccepted;
    private String stage = "idle";
    private String lastError = "";

    private final class BleListener extends a {
        @Override
        public void notifyDeviceEnableNotification(int status) {
            stage = "notifications-enabled";
            notifyStatus("Original iTime BLE notification setup completed.");
        }

        @Override
        public void onConnectChange(BluetoothDevice connectedDevice, int status) {
            if (connectedDevice != null) {
                device = connectedDevice;
            }

            // Match the original RDJieLiBase status translation exactly:
            // raw BLE status 3 -> connected, 1/2 -> connecting, others -> disconnected.
            int mappedStatus = RDJieLiBase.changeConnectStatus(status);
            if (mappedStatus == 1) {
                ready = true;
                stage = "connected";
                lastError = "";
                negotiatedMtu = Math.max(23, helper.getMtuSize());
                notifyStatus("Original iTime BLE transport connected. Starting RCSP initialization...");
                if (listener != null && device != null) {
                    listener.onReady(device);
                }
            } else if (mappedStatus == 3) {
                ready = false;
                stage = "connecting";
                notifyStatus("Original iTime BLE helper is connecting...");
            } else {
                ready = false;
                stage = "disconnected";
                BluetoothDevice disconnectedDevice = device;
                device = null;
                if (listener != null && disconnectedDevice != null) {
                    listener.onDisconnected(disconnectedDevice, "The watch disconnected from BLE.");
                }
            }
        }

        @Override
        public void onMtuChange(BluetoothGatt gatt, int mtu, int status) {
            if (status == 0 && mtu > 0) {
                negotiatedMtu = mtu;
                notifyStatus("Original iTime BLE helper negotiated MTU " + mtu + ".");
            } else {
                notifyStatus("Original iTime BLE helper retained MTU " + negotiatedMtu + ".");
            }
        }

        @Override
        public void onReceiveData(BluetoothDevice source, UUID characteristic, byte[] data) {
            if (source == null || data == null || data.length == 0) return;
            if (device != null && !device.getAddress().equalsIgnoreCase(source.getAddress())) return;
            notificationsReceived++;
            if (listener != null) {
                listener.onData(source, data);
            }
        }
    }

    public ItimeBleTransport(Context context, Listener listener) {
        this.listener = listener;
        helper = BLEAgmHelper.getInstance();
        helper.initBLEAgmHelper(context.getApplicationContext());
        helper.addBLEListener(bleListener);
    }

    public boolean connect(BluetoothDevice target) {
        if (released || target == null) {
            reportError("BLE transport is not available.");
            return false;
        }

        ready = false;
        device = target;
        stage = "connecting";
        lastError = "";
        notificationsReceived = 0;
        writesAccepted = 0;
        notifyStatus("Connecting with the original iTime BLE helper...");

        try {
            boolean started = helper.connectDevice(target, BLEAgmHelper.PLATFORM_JL);
            if (!started) {
                reportError("The original iTime BLE helper rejected the connection request.");
                return false;
            }
            return true;
        } catch (SecurityException error) {
            reportError("Bluetooth connect permission is missing.");
            return false;
        } catch (RuntimeException error) {
            reportError("Could not start the original iTime BLE connection: " + error.getMessage());
            return false;
        }
    }

    public boolean isConnected(BluetoothDevice target) {
        if (released || target == null || device == null) return false;
        try {
            return helper.isConnected()
                    && device.getAddress().equalsIgnoreCase(target.getAddress());
        } catch (RuntimeException error) {
            return false;
        }
    }

    public boolean isReady() {
        return ready && device != null && isConnected(device);
    }

    public BluetoothDevice getConnectedDevice() {
        try {
            BluetoothDevice connected = helper.getConnectedDevice();
            return connected != null ? connected : (ready ? device : null);
        } catch (RuntimeException error) {
            return ready ? device : null;
        }
    }

    public int getNegotiatedMtu() {
        try {
            int mtu = helper.getMtuSize();
            return mtu > 0 ? mtu : negotiatedMtu;
        } catch (RuntimeException error) {
            return negotiatedMtu;
        }
    }

    public int getDataBlockSize() {
        return Math.max(20, getNegotiatedMtu() - 3);
    }

    public int getNotificationsReceived() {
        return notificationsReceived;
    }

    public int getWritesAccepted() {
        return writesAccepted;
    }

    public int getWritesCompleted() {
        // The original helper owns write completion internally.
        return writesAccepted;
    }

    public String getStage() {
        return stage;
    }

    public String getLastError() {
        return lastError;
    }

    public int getLastGattStatus() {
        return -1;
    }

    public boolean sendData(BluetoothDevice target, byte[] data) {
        if (!isReady() || target == null || data == null || data.length == 0
                || device == null
                || !device.getAddress().equalsIgnoreCase(target.getAddress())) {
            return false;
        }

        try {
            // This is the same service/write pair passed by the original
            // Jieli platform manager to BLEAgmHelper.sendData().
            boolean accepted = helper.sendData(JL_SERVICE, JL_WRITE, data);
            if (accepted) {
                writesAccepted++;
            }
            return accepted;
        } catch (SecurityException error) {
            reportError("Bluetooth permission was lost during data transfer.");
            return false;
        } catch (RuntimeException error) {
            reportError("Original iTime BLE write failed: " + error.getMessage());
            return false;
        }
    }

    public void disconnect() {
        ready = false;
        stage = "disconnecting";
        try {
            helper.disconnectDevice();
        } catch (RuntimeException error) {
            reportError("Could not disconnect the original iTime BLE helper: " + error.getMessage());
        }
    }

    public void release() {
        if (released) return;
        released = true;
        ready = false;
        stage = "released";
        try {
            helper.removeBLEListener(bleListener);
            helper.disconnectDevice();
        } catch (RuntimeException ignored) {
        }
        device = null;
    }

    private void reportError(String message) {
        lastError = message;
        stage = "failed";
        notifyStatus(message);
        if (listener != null) listener.onError(message);
    }

    private void notifyStatus(String message) {
        if (listener != null) listener.onStatus(message);
    }
}
