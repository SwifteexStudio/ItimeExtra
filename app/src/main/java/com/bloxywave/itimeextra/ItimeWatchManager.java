package com.bloxywave.itimeextra;

import android.bluetooth.BluetoothDevice;

import com.jieli.jl_rcsp.constant.StateCode;
import com.jieli.jl_rcsp.impl.WatchOpImpl;
import com.jieli.jl_rcsp.interfaces.watch.OnWatchCallback;

/**
 * iTime watch protocol endpoint. The BLE transport is supplied by the
 * official-iTime-style GATT implementation; WatchOpImpl owns RCSP parsing,
 * authentication, and watch-system initialization.
 */
public final class ItimeWatchManager extends WatchOpImpl {
    public interface Listener {
        void onStatus(String message);
        void onWatchReady();
        void onWatchUnavailable(String message);
    }

    private final ItimeBleTransport transport;
    private volatile BluetoothDevice targetDevice;
    private volatile Listener listener;
    private volatile boolean watchReady;

    private final OnWatchCallback watchCallback = new OnWatchCallback() {
        @Override
        public void onRcspInit(BluetoothDevice device, boolean initialized) {
            if (!initialized) {
                watchReady = false;
                String message = "RCSP protocol initialization failed. "
                        + "BLE stage=" + transport.getStage()
                        + ", MTU=" + transport.getNegotiatedMtu()
                        + ", data block=" + transport.getDataBlockSize()
                        + ", notifications RX=" + transport.getNotificationsReceived()
                        + ", notification diagnostics=" + transport.getNotificationDiagnostics()
                        + ", writes accepted=" + transport.getWritesAccepted()
                        + ", writes completed=" + transport.getWritesCompleted()
                        + ", last GATT status=" + transport.getLastGattStatus()
                        + ", transport error=" + transport.getLastError() + ".";
                notifyStatus(message);
                Listener current = listener;
                if (current != null) current.onWatchUnavailable(message);
                // Match the official iTime WatchManager: a failed RCSP init
                // is not left as a half-connected session.
                transport.disconnect();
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
                transport.disconnect();
            }
        }
    };

    public ItimeWatchManager(ItimeBleTransport transport) {
        super(FUNC_WATCH);
        this.transport = transport;
        registerOnWatchCallback(watchCallback);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    /** Called only after AE02 notification setup and MTU negotiation succeed. */
    public void onTransportReady(BluetoothDevice device) {
        if (device == null) return;
        targetDevice = device;
        watchReady = false;
        notifyBtDeviceConnection(device, StateCode.CONNECTION_OK);
        notifyStatus("Official iTime BLE transport is ready. Initializing RCSP...");
    }

    public void onTransportConnecting(BluetoothDevice device) {
        if (device != null) {
            notifyBtDeviceConnection(device, StateCode.CONNECTION_CONNECTING);
        }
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

    public void onReceiveData(BluetoothDevice device, byte[] data) {
        if (device == null || data == null || data.length == 0) return;
        if (targetDevice == null || targetDevice.equals(device)) {
            notifyReceiveDeviceData(device, data);
        }
    }

    public boolean isReady() {
        return targetDevice != null && watchReady && isRcspInit() && isWatchSystemOk();
    }

    @Override
    public BluetoothDevice getConnectedDevice() {
        return targetDevice;
    }

    @Override
    public boolean isDeviceConnected(BluetoothDevice device) {
        return transport != null && transport.isConnected(device);
    }

    @Override
    public boolean sendDataToDevice(BluetoothDevice device, byte[] data) {
        return transport != null && transport.sendData(device, data);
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
