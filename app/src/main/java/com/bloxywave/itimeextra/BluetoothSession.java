package com.bloxywave.itimeextra;

import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.os.Handler;
import android.os.Looper;

import com.jieli.bluetooth_connect.bean.BluetoothOption;
import com.jieli.bluetooth_connect.bean.ErrorInfo;
import com.jieli.bluetooth_connect.constant.BluetoothConstant;
import com.jieli.bluetooth_connect.impl.BluetoothCore;
import com.jieli.bluetooth_connect.impl.BluetoothManager;
import com.jieli.bluetooth_connect.interfaces.callback.BluetoothEventCallback;
import com.jieli.jl_rcsp.impl.RcspAuth;

import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.HashSet;
import java.util.UUID;

/** Owns the single Jieli Bluetooth transport and its single RCSP authentication flow. */
public final class BluetoothSession implements ItimeWatchManager.Diagnostics {
    public interface Listener {
        void onStatus(String message);
        void onReady();
        void onError(String message);
    }

    private static final long MTU_TIMEOUT_MS = 5000L;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Map<String, Boolean> authenticated = new HashMap<>();
    // A connection callback and the immediate connected-state check can both fire.
    // Keep exactly one RCSP authentication exchange active per device.
    private final Set<String> authInProgress = new HashSet<>();
    private Listener listener;
    private BluetoothOption option;
    private BluetoothManager bluetooth;
    private RcspAuth auth;
    private ItimeWatchManager watch;
    private BluetoothDevice mtuWaitingDevice;
    private Runnable mtuTimeout;
    private boolean released;
    private String lastFailure;
    private int authPacketsSent;
    private int authPacketsReceived;
    private int rcspPacketsReceived;
    private int bleNotificationsSeen;
    private int bleNotificationsMatched;
    private boolean lastAuthSendAccepted;
    private String lastNotificationUuid = "none";

    private final BluetoothEventCallback bluetoothCallback = new BluetoothEventCallback() {
        @Override
        public void onConnection(BluetoothDevice device, int status) {
            if (device == null) return;
            if (status == BluetoothConstant.CONNECT_STATE_CONNECTED) {
                handleConnected(device);
            } else if (status == BluetoothConstant.CONNECT_STATE_DISCONNECT) {
                handler.post(() -> {
                    authenticated.remove(device.getAddress());
                    authInProgress.remove(device.getAddress());
                    auth.stopAuth(device, false);
                    stopMtuWait();
                    if (watch != null) watch.onDisconnected(device);
                    String disconnected = "Disconnected from " + safeName(device) + ".";
                    if (lastFailure != null && !lastFailure.isEmpty()) {
                        notifyError(disconnected + " Last reported failure: " + lastFailure);
                    } else {
                        notifyStatus(disconnected + " No RCSP/authentication error was reported before the link closed.");
                    }
                });
            }
        }

        @Override
        public void onBleDataNotification(BluetoothDevice device, UUID serviceUuid,
                                          UUID characteristicUuid, byte[] data) {
            if (device == null || data == null || option == null) return;
            bleNotificationsSeen++;
            lastNotificationUuid = serviceUuid + "/" + characteristicUuid;
            if (option.getBleServiceUUID().equals(serviceUuid)
                    && option.getBleNotificationUUID().equals(characteristicUuid)) {
                bleNotificationsMatched++;
                handleRawData(device, data);
            }
        }

        @Override
        public void onSppDataNotification(BluetoothDevice device, UUID sppUuid, byte[] data) {
            if (device == null || data == null || option == null) return;
            if (option.getSppUUID().equals(sppUuid)) handleRawData(device, data);
        }

        @Override
        public void onBleDataBlockChanged(BluetoothDevice device, int block, int status) {
            if (device == null || mtuWaitingDevice == null
                    || !device.equals(mtuWaitingDevice)) return;
            if (status == android.bluetooth.BluetoothGatt.GATT_SUCCESS) {
                stopMtuWait();
                notifyWatchConnected(device);
            }
        }

        @Override
        public void onError(ErrorInfo error) {
            notifyError("Jieli Bluetooth error: " + error);
        }
    };

    private final RcspAuth.OnRcspAuthListener authListener = new RcspAuth.OnRcspAuthListener() {
        @Override
        public void onInitResult(boolean initialized) {
            notifyStatus(initialized ? "Jieli authentication module initialized."
                    : "Jieli authentication module failed to initialize.");
        }

        @Override
        public void onAuthSuccess(BluetoothDevice device) {
            if (device == null) return;
            authenticated.put(device.getAddress(), true);
            authInProgress.remove(device.getAddress());
            notifyStatus("Watch authenticated. Negotiating BLE transfer size...");
            finishAuthentication(device);
        }

        @Override
        public void onAuthFailed(BluetoothDevice device, int code, String message) {
            if (device == null) return;
            authInProgress.remove(device.getAddress());

            // Match Jieli's official Health SDK BluetoothHelper behavior:
            // ERR_AUTH_DEVICE_TIMEOUT can mean the watch's auth identifier does
            // not match the app's configured identifier. In that case Jieli
            // continues with the connected-device initialization path instead
            // of disconnecting. Do not apply this fallback to other auth errors.
            if (code == RcspAuth.ERR_AUTH_DEVICE_TIMEOUT) {
                authenticated.put(device.getAddress(), true);
                notifyStatus("Jieli auth timed out; using the official connected-device fallback and testing RCSP initialization...");
                finishAuthentication(device);
                return;
            }

            authenticated.put(device.getAddress(), false);
            notifyError("Watch authentication failed (" + code + "): " + message
                    + " | Auth TX packets: " + authPacketsSent
                    + ", last TX accepted: " + lastAuthSendAccepted
                    + ", BLE notifications: " + bleNotificationsSeen
                    + ", matching notifications: " + bleNotificationsMatched
                    + ", auth RX packets: " + authPacketsReceived
                    + ", last notification UUID: " + lastNotificationUuid);
            if (bluetooth != null) bluetooth.disconnectBtDevice(device);
        }
    };

    public void initialize(android.content.Context context, Listener listener) {
        if (bluetooth != null) {
            this.listener = listener;
            return;
        }
        this.listener = listener;
        released = false;
        option = BluetoothOption.createDefaultOption()
                .setPriority(BluetoothConstant.PROTOCOL_TYPE_BLE)
                .setScanFilterData("")
                // iTime exposes the standard Jieli BLE transport:
                // AE00 service, AE01 write, AE02 notifications.
                // Pin the UUIDs instead of relying on SDK defaults so the
                // authentication response characteristic is subscribed.
                .setBleUUID(
                        UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb"),
                        UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb"),
                        UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb"))
                // Match Jieli's documented WatchOpImpl transport setup:
                // authenticate explicitly, then negotiate the BLE data block.
                .setMtu(509)
                .setNeedChangeBleMtu(true)
                .setUseDeviceAuth(true)
                .setUseMultiDevice(false)
                .setReconnect(false);
        try {
            if (!BluetoothCore.isInit()) {
                BluetoothCore.init(context.getApplicationContext(), option);
            }
            bluetooth = BluetoothManager.getInstance();
            if (bluetooth == null) throw new IllegalStateException("Jieli Bluetooth manager is unavailable.");
            watch = new ItimeWatchManager(bluetooth);
            watch.setDiagnostics(this);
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
            auth = new RcspAuth(this::sendDataToDevice, authListener);
            bluetooth.registerBluetoothCallback(bluetoothCallback);
            notifyStatus("Jieli Bluetooth transport initialized.");
        } catch (RuntimeException | LinkageError error) {
            release();
            throw error;
        }
    }

    public boolean connectSavedWatch(String address) {
        if (bluetooth == null || released) {
            notifyError("Bluetooth session is not initialized.");
            return false;
        }
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) {
                notifyError("Turn on Bluetooth first.");
                return false;
            }
            BluetoothDevice device = adapter.getRemoteDevice(address);
            lastFailure = null;
            authenticated.remove(address);
            authInProgress.remove(address);
            authPacketsSent = 0;
            authPacketsReceived = 0;
            rcspPacketsReceived = 0;
            bleNotificationsSeen = 0;
            bleNotificationsMatched = 0;
            lastAuthSendAccepted = false;
            lastNotificationUuid = "none";
            notifyStatus("Connecting to iTime watch " + address + "...");
            boolean started = bluetooth.connectBtDevice(device, BluetoothConstant.PROTOCOL_TYPE_BLE);
            if (!started && !bluetooth.isConnectedDevice(device)) {
                notifyError("The Bluetooth connection could not be started.");
                return false;
            }
            if (bluetooth.isConnectedDevice(device)) handleConnected(device);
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
        BluetoothDevice device = bluetooth == null ? null : bluetooth.getConnectedDevice();
        if (device != null) bluetooth.disconnectBtDevice(device);
        else notifyStatus("No connected watch.");
    }

    @Override
    public int getBleNotificationsSeen() { return bleNotificationsSeen; }

    @Override
    public int getBleNotificationsMatched() { return bleNotificationsMatched; }

    @Override
    public int getAuthPacketsSent() { return authPacketsSent; }

    @Override
    public int getAuthPacketsReceived() { return authPacketsReceived; }

    @Override
    public int getRcspPacketsReceived() { return rcspPacketsReceived; }

    @Override
    public String getLastNotificationUuid() { return lastNotificationUuid; }

    public ItimeWatchManager getWatchManager() {
        return watch;
    }

    public boolean isReady() {
        return watch != null && watch.isReady();
    }

    private void handleConnected(BluetoothDevice device) {
        handler.post(() -> {
            if (auth == null || bluetooth == null) return;
            notifyStatus("Bluetooth connected. Authenticating watch...");
            String address = device.getAddress();
            if (Boolean.TRUE.equals(authenticated.get(address))) {
                finishAuthentication(device);
                return;
            }
            // connectBtDevice() may synchronously make isConnectedDevice() true,
            // then deliver onConnection() as well. Never restart an active auth task.
            if (!authInProgress.add(address)) return;
            auth.stopAuth(device, false);
            boolean started = auth.startAuth(device);
            if (!started) {
                authInProgress.remove(address);
                notifyError("Jieli authentication could not be started.");
                bluetooth.disconnectBtDevice(device);
            }
        });
    }

    private void handleRawData(BluetoothDevice device, byte[] data) {
        Boolean isAuthenticated = authenticated.get(device.getAddress());
        if (isAuthenticated == null || !isAuthenticated) {
            authPacketsReceived++;
            if (auth != null) auth.handleAuthData(device, data);
        } else if (watch != null) {
            rcspPacketsReceived++;
            watch.notifyReceiveDeviceData(device, data);
        }
    }

    private void finishAuthentication(BluetoothDevice device) {
        if (bluetooth == null || watch == null) return;
        int currentMtu = bluetooth.getBleMtu(device);
        int requestedMtu = bluetooth.getBluetoothOption().getMtu();
        if (bluetooth.isConnectedBLEDevice(device) && currentMtu < requestedMtu) {
            // Register the waiter before requesting MTU. Some Android stacks can
            // deliver onBleDataBlockChanged immediately after the request.
            stopMtuWait();
            mtuWaitingDevice = device;
            mtuTimeout = () -> {
                if (bluetooth != null && bluetooth.isConnectedDevice(device)) {
                    stopMtuWait();
                    notifyWatchConnected(device);
                } else {
                    stopMtuWait();
                    notifyError("Bluetooth disconnected while negotiating MTU.");
                }
            };
            handler.postDelayed(mtuTimeout, MTU_TIMEOUT_MS);
            boolean requested = bluetooth.requestBleMtu(device, requestedMtu);
            if (requested) return;
            stopMtuWait();
        }
        notifyWatchConnected(device);
    }

    private void notifyWatchConnected(BluetoothDevice device) {
        if (watch == null) return;
        watch.onAuthenticated(device);
        notifyStatus("Authenticated. Initializing watch services...");
    }

    private void stopMtuWait() {
        if (mtuTimeout != null) handler.removeCallbacks(mtuTimeout);
        mtuTimeout = null;
        mtuWaitingDevice = null;
    }

    private boolean sendDataToDevice(BluetoothDevice device, byte[] data) {
        boolean accepted = bluetooth != null && bluetooth.sendDataToDevice(device, data);
        authPacketsSent++;
        lastAuthSendAccepted = accepted;
        return accepted;
    }

    private String safeName(BluetoothDevice device) {
        try {
            String name = device.getName();
            return name == null || name.trim().isEmpty() ? device.getAddress() : name;
        } catch (SecurityException error) {
            return device.getAddress();
        }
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
        stopMtuWait();
        handler.removeCallbacksAndMessages(null);
        if (bluetooth != null) {
            try {
                bluetooth.unregisterBluetoothCallback(bluetoothCallback);
            } catch (RuntimeException ignored) {
            }
        }
        if (auth != null) {
            auth.removeListener(authListener);
            auth.destroy();
            auth = null;
        }
        if (watch != null) {
            watch.release();
            watch = null;
        }
        authenticated.clear();
        authInProgress.clear();
        if (BluetoothCore.isInit()) {
            BluetoothCore.getInstance().release();
        }
        bluetooth = null;
    }
}
