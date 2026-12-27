package com.bloxywave.itimeextra;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;

import java.util.UUID;

/**
 * Owns the iTime BLE transport and Jieli watch protocol endpoint.
 *
 * Unlike the previous implementation, this does not start authentication
 * immediately on the physical GATT connection. It follows the official iTime
 * order: GATT discovery -> AE02 CCCD subscription -> MTU negotiation ->
 * WatchOpImpl connection notification. WatchOpImpl then owns RCSP/auth.
 */
public final class BluetoothSession {
    public interface Listener {
        void onStatus(String message);
        void onReady();
        void onError(String message);
    }

    private Listener listener;
    private ItimeBleTransport transport;
    private ItimeWatchManager watch;
    private boolean released;
    private String lastFailure;

    public void initialize(android.content.Context context, Listener listener) {
        this.listener = listener;
        if (transport != null) return;
        released = false;
        lastFailure = null;

        transport = new ItimeBleTransport(context, new ItimeBleTransport.Listener() {
            @Override
            public void onStatus(String message) {
                notifyStatus(message);
            }

            @Override
            public void onReady(BluetoothDevice device) {
                if (watch != null) watch.onTransportReady(device);
            }

            @Override
            public void onData(BluetoothDevice device, byte[] data) {
                if (watch != null) watch.onReceiveData(device, data);
            }

            @Override
            public void onDisconnected(BluetoothDevice device, String reason) {
                if (watch != null) watch.onDisconnected(device);
                if (reason != null && !reason.isEmpty()) {
                    notifyStatus(reason);
                }
            }

            @Override
            public void onError(String message) {
                notifyError(message);
            }
        });

        watch = new ItimeWatchManager(transport);
        watch.setListener(new ItimeWatchManager.Listener() {
            @Override
            public void onStatus(String message) {
                notifyStatus(message);
            }

            @Override
            public void onWatchReady() {
                Listener current = BluetoothSession.this.listener;
                if (current != null) current.onReady();
            }

            @Override
            public void onWatchUnavailable(String message) {
                notifyError(message);
            }
        });

        notifyStatus("iTime BLE transport initialized using the official connection sequence.");
    }

    public boolean connectSavedWatch(String address) {
        if (transport == null || released) {
            notifyError("Bluetooth session is not initialized.");
            return false;
        }
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                notifyError("Turn on Bluetooth first.");
                return false;
            }
            if (!BluetoothAdapter.checkBluetoothAddress(address)) {
                notifyError("The saved watch address is invalid: " + address);
                return false;
            }
            BluetoothDevice device = adapter.getRemoteDevice(address);
            lastFailure = null;
            notifyStatus("Connecting to saved iTime watch " + address + "...");
            boolean started = transport.connect(device);
            if (!started) {
                notifyError("The iTime BLE connection could not be started.");
                return false;
            }
            return true;
        } catch (IllegalArgumentException error) {
            notifyError("The saved watch address is invalid: " + address);
            return false;
        } catch (SecurityException error) {
            notifyError("Bluetooth permission is missing.");
            return false;
        }
    }

    public void disconnect() {
        if (transport == null || !transport.isConnected(transport.getConnectedDevice())) {
            notifyStatus("No connected watch.");
            return;
        }
        transport.disconnect();
    }

    public ItimeWatchManager getWatchManager() {
        return watch;
    }

    public boolean isReady() {
        return watch != null && watch.isReady();
    }

    private void notifyStatus(String message) {
        Listener current = listener;
        if (current != null) current.onStatus(message);
    }

    private void notifyError(String message) {
        lastFailure = message;
        Listener current = listener;
        if (current != null) current.onError(message);
    }

    public void release() {
        if (released) return;
        released = true;
        if (transport != null) {
            transport.release();
            transport = null;
        }
        if (watch != null) {
            watch.release();
            watch = null;
        }
        listener = null;
    }
}
