package com.bloxywave.itimeextra;

import android.bluetooth.BluetoothDevice;

import com.jieli.bluetooth_connect.impl.BluetoothManager;
import com.jieli.jl_rcsp.constant.StateCode;
import com.jieli.jl_rcsp.impl.WatchOpImpl;
import com.jieli.jl_rcsp.interfaces.watch.OnWatchCallback;

/** Minimal RCSP watch endpoint used only for music file transfer. */
public final class ItimeWatchManager extends WatchOpImpl {
    public interface Listener {
        void onStatus(String message);
        void onWatchReady();
        void onWatchUnavailable(String message);
    }

    private final BluetoothManager bluetooth;
    private volatile BluetoothDevice targetDevice;
    private volatile Listener listener;
    private volatile boolean watchReady;
    private volatile Diagnostics diagnostics;

    public interface Diagnostics {
        int getBleNotificationsSeen();
        int getBleNotificationsMatched();
        int getAuthPacketsSent();
        int getAuthPacketsReceived();
        int getRcspPacketsReceived();
        String getLastNotificationUuid();
    }

    public void setDiagnostics(Diagnostics diagnostics) {
        this.diagnostics = diagnostics;
    }

    private final OnWatchCallback watchCallback = new OnWatchCallback() {
        @Override
        public void onRcspInit(BluetoothDevice device, boolean initialized) {
            if (!initialized) {
                watchReady = false;
                boolean transportConnected = device != null && isDeviceConnected(device);
                String message = "RCSP protocol initialization failed (Bluetooth transport connected: "
                        + transportConnected + ")."
                        + " BLE notifications=" + (diagnostics == null ? "n/a" : diagnostics.getBleNotificationsSeen())
                        + ", matching=" + (diagnostics == null ? "n/a" : diagnostics.getBleNotificationsMatched())
                        + ", auth TX=" + (diagnostics == null ? "n/a" : diagnostics.getAuthPacketsSent())
                        + ", auth RX=" + (diagnostics == null ? "n/a" : diagnostics.getAuthPacketsReceived())
                        + ", RCSP RX=" + (diagnostics == null ? "n/a" : diagnostics.getRcspPacketsReceived())
                        + ", last UUID=" + (diagnostics == null ? "n/a" : diagnostics.getLastNotificationUuid()) + ".";
                notifyStatus(message);
                Listener current = listener;
                if (current != null) current.onWatchUnavailable(message);
            } else {
                notifyStatus("RCSP initialized. Preparing watch storage...");
            }
        }

        @Override
        public void onWatchSystemInit(int code) {
            watchReady = code == 0;
            if (watchReady) {
                notifyStatus("Watch system ready. Music transfer is available.");
                Listener current = listener;
                if (current != null) current.onWatchReady();
            } else {
                String message = "Watch system initialization failed: " + code;
                notifyStatus(message);
                Listener current = listener;
                if (current != null) current.onWatchUnavailable(message);
            }
        }
    };

    public ItimeWatchManager(BluetoothManager bluetooth) {
        super(FUNC_WATCH);
        this.bluetooth = bluetooth;
        registerOnWatchCallback(watchCallback);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public void onAuthenticated(BluetoothDevice device) {
        targetDevice = device;
        watchReady = false;
        notifyBtDeviceConnection(device, StateCode.CONNECTION_OK);
        notifyStatus("Authentication accepted. Initializing watch services...");
    }

    public void onDisconnected(BluetoothDevice device) {
        watchReady = false;
        if (device != null) {
            notifyBtDeviceConnection(device, StateCode.CONNECTION_DISCONNECT);
        }
        if (targetDevice == null || device == null || targetDevice.equals(device)) {
            targetDevice = null;
        }
        notifyStatus("Watch disconnected.");
    }

    public boolean isReady() {
        return targetDevice != null && watchReady && isRcspInit() && isWatchSystemOk();
    }

    public BluetoothDevice getTargetDevice() {
        return targetDevice;
    }

    @Override
    public BluetoothDevice getConnectedDevice() {
        return targetDevice;
    }

    /**
     * RcspOpImpl uses this transport-state check during protocol initialization.
     * Keep it backed by Jieli's actual BluetoothManager instead of relying on
     * the base implementation's default state.
     */
    @Override
    public boolean isDeviceConnected(BluetoothDevice device) {
        return bluetooth != null && device != null && bluetooth.isConnectedDevice(device);
    }

    @Override
    public boolean sendDataToDevice(BluetoothDevice device, byte[] data) {
        return bluetooth != null && bluetooth.isConnectedDevice(device)
                && bluetooth.sendDataToDevice(device, data);
    }

    private void notifyStatus(String message) {
        Listener current = listener;
        if (current != null) current.onStatus(message);
    }

    @Override
    public void release() {
        BluetoothDevice device = targetDevice;
        if (device != null) {
            notifyBtDeviceConnection(device, StateCode.CONNECTION_DISCONNECT);
        }
        targetDevice = null;
        watchReady = false;
        unregisterOnWatchCallback(watchCallback);
        super.release();
    }
}
