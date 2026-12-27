package com.bloxywave.itimeextra;

import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothGattService;
import android.bluetooth.BluetoothProfile;
import android.content.Context;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;

import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import java.util.UUID;

/**
 * BLE transport modeled on the official iTime app's BLEAgmHelper / BLESend /
 * BLENotification / BLEDiscoverServices sequence.
 *
 * The watch protocol is not announced as connected until GATT discovery,
 * AE02 notification subscription, and MTU negotiation have completed.
 */
public final class ItimeBleTransport {
    public static final UUID JL_SERVICE =
            UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb");
    public static final UUID JL_WRITE =
            UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb");
    public static final UUID JL_NOTIFY =
            UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb");
    private static final UUID CCCD =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");
    private static final UUID RTK_SERVICE =
            UUID.fromString("6e40ab01-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID RTK_NOTIFY =
            UUID.fromString("6e40ab03-b5a3-f393-e0a9-e50e24dcca9e");
    private static final UUID OTHER_SERVICE =
            UUID.fromString("00003802-0000-1000-8000-00805f9b34fb");
    private static final UUID OTHER_NOTIFY =
            UUID.fromString("00004a02-0000-1000-8000-00805f9b34fb");

    // Official iTime transport uses a 206-byte data block and requests 209
    // at the GATT layer (three bytes are ATT overhead).
    private static final int TARGET_BLOCK = 206;
    private static final int REQUESTED_GATT_MTU = TARGET_BLOCK + 3;
    private static final int MAX_RETRIES = 3;

    public interface Listener {
        void onStatus(String message);
        void onReady(BluetoothDevice device);
        void onData(BluetoothDevice device, byte[] data);
        void onDisconnected(BluetoothDevice device, String reason);
        void onError(String message);
    }

    private final Context context;
    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Listener listener;
    private final Queue<byte[]> writeQueue = new ArrayDeque<>();
    private final Queue<NotifyTarget> notificationQueue = new ArrayDeque<>();
    private NotifyTarget currentNotifyTarget;
    private int notificationsEnabled;

    private static final class NotifyTarget {
        final UUID service;
        final UUID characteristic;
        final boolean required;

        NotifyTarget(UUID service, UUID characteristic, boolean required) {
            this.service = service;
            this.characteristic = characteristic;
            this.required = required;
        }
    }

    private BluetoothGatt gatt;
    private BluetoothDevice device;
    private BluetoothGattCharacteristic writeCharacteristic;
    private BluetoothGattCharacteristic notifyCharacteristic;
    private boolean physicalConnected;
    private boolean ready;
    private boolean released;
    private boolean writeInFlight;
    private byte[] currentWrite;
    private int writeRetries;
    private int serviceRetries;
    private int notificationRetries;
    private int mtuRetries;
    private int negotiatedMtu = 23;
    private int dataBlock = 20;
    private int notificationsReceived;
    private int characteristicChangesReceived;
    private String lastNotificationUuid = "none";
    private int lastNotificationLength;
    private int writesAccepted;
    private int writesCompleted;
    private int lastGattStatus = -1;
    private String stage = "idle";
    private String lastError = "";

    private Runnable stageTimeout;
    private Runnable writeTimeout;

    public ItimeBleTransport(Context context, Listener listener) {
        this.context = context.getApplicationContext();
        this.listener = listener;
    }

    public boolean connect(BluetoothDevice target) {
        if (released || target == null) {
            reportError("BLE transport is not available.");
            return false;
        }
        closeGatt(false);
        device = target;
        ready = false;
        physicalConnected = false;
        serviceRetries = 0;
        notificationRetries = 0;
        mtuRetries = 0;
        notificationsReceived = 0;
        notificationsEnabled = 0;
        notificationQueue.clear();
        currentNotifyTarget = null;
        writesAccepted = 0;
        writesCompleted = 0;
        lastGattStatus = -1;
        lastError = "";
        stage = "connecting";
        writeQueue.clear();
        writeInFlight = false;
        currentWrite = null;
        notifyStatus("Connecting to iTime over BLE...");
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                gatt = target.connectGatt(context, false, callback,
                        BluetoothDevice.TRANSPORT_LE);
            } else {
                gatt = target.connectGatt(context, false, callback);
            }
            if (gatt == null) {
                reportError("Android did not create a BLE GATT connection.");
                return false;
            }
            return true;
        } catch (SecurityException error) {
            reportError("Bluetooth connect permission is missing.");
            return false;
        } catch (RuntimeException error) {
            reportError("Could not start BLE connection: " + error.getMessage());
            return false;
        }
    }

    public boolean isConnected(BluetoothDevice target) {
        return physicalConnected && device != null && target != null
                && device.getAddress().equalsIgnoreCase(target.getAddress());
    }

    public boolean isReady() {
        return ready && physicalConnected && gatt != null;
    }

    public BluetoothDevice getConnectedDevice() {
        return physicalConnected ? device : null;
    }

    public int getNegotiatedMtu() {
        return negotiatedMtu;
    }

    public int getDataBlockSize() {
        return dataBlock;
    }

    public int getNotificationsReceived() {
        return notificationsReceived;
    }

    public String getNotificationDiagnostics() {
        return "callbacks=" + characteristicChangesReceived
                + ", AE02 RX=" + notificationsReceived
                + ", last UUID=" + lastNotificationUuid
                + ", last bytes=" + lastNotificationLength;
    }

    public int getWritesAccepted() {
        return writesAccepted;
    }

    public int getWritesCompleted() {
        return writesCompleted;
    }

    public String getStage() {
        return stage;
    }

    public String getLastError() {
        return lastError;
    }

    public int getLastGattStatus() {
        return lastGattStatus;
    }

    public boolean sendData(BluetoothDevice target, byte[] data) {
        if (!isReady() || target == null || device == null
                || !device.getAddress().equalsIgnoreCase(target.getAddress())
                || data == null || data.length == 0) {
            return false;
        }
        int chunkSize = dataBlock;
        // Match the official iTime BLESend payload calculation.
        if (chunkSize > 128) chunkSize -= 6;
        if (chunkSize < 20) chunkSize = 20;
        final int packetSize = chunkSize;

        final byte[] copy = Arrays.copyOf(data, data.length);
        handler.post(() -> {
            for (int offset = 0; offset < copy.length; offset += packetSize) {
                int count = Math.min(packetSize, copy.length - offset);
                writeQueue.offer(Arrays.copyOfRange(copy, offset, offset + count));
            }
            if (!writeInFlight) writeNext();
        });
        return true;
    }

    public void disconnect() {
        closeGatt(true);
    }

    public void release() {
        if (released) return;
        released = true;
        handler.removeCallbacksAndMessages(null);
        closeGatt(false);
        writeQueue.clear();
        listenerSafeDisconnected("BLE transport released.");
    }

    private final BluetoothGattCallback callback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt source, int status, int newState) {
            lastGattStatus = status;
            if (source != gatt) {
                try { source.close(); } catch (Exception ignored) { }
                return;
            }
            if (status != BluetoothGatt.GATT_SUCCESS) {
                failConnection("GATT connection failed (status " + status + ").");
                return;
            }
            if (newState == BluetoothProfile.STATE_CONNECTED) {
                physicalConnected = true;
                stage = "service-discovery";
                notifyStatus("BLE link established. Discovering watch services...");
                // The official iTime transport waits briefly before discovery.
                handler.postDelayed(ItimeBleTransport.this::discoverServices, 1000L);
            } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                String reason = lastError.isEmpty()
                        ? "The watch disconnected from BLE."
                        : lastError;
                closeGatt(false);
                listenerSafeDisconnected(reason);
            }
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt source, int status) {
            if (source != gatt) return;
            cancelStageTimeout();
            lastGattStatus = status;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                retryServiceDiscovery("GATT service discovery failed (status " + status + ").");
                return;
            }
            BluetoothGattService service = source.getService(JL_SERVICE);
            if (service == null) {
                failConnection("The official iTime Jieli service AE00 was not found.");
                return;
            }
            writeCharacteristic = service.getCharacteristic(JL_WRITE);
            notifyCharacteristic = service.getCharacteristic(JL_NOTIFY);
            notifyStatus("GATT inventory: " + describeGattServices(source));
            if (writeCharacteristic == null || notifyCharacteristic == null) {
                failConnection("The iTime Jieli service is missing AE01 or AE02.");
                return;
            }
            stage = "enable-notifications";
            notificationRetries = 0;
            // Match official iTime platform 4: optional Realtek notify,
            // required Jieli AE02 notify, then the auxiliary Nordic notify.
            notificationQueue.clear();
            notificationQueue.offer(new NotifyTarget(RTK_SERVICE, RTK_NOTIFY, false));
            notificationQueue.offer(new NotifyTarget(JL_SERVICE, JL_NOTIFY, true));
            notificationQueue.offer(new NotifyTarget(OTHER_SERVICE, OTHER_NOTIFY, false));
            notifyStatus("Jieli service found. Registering the official iTime notification set...");
            handler.postDelayed(ItimeBleTransport.this::enableNextNotification, 100L);
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt source,
                                      BluetoothGattDescriptor descriptor, int status) {
            if (source != gatt || descriptor == null
                    || !CCCD.equals(descriptor.getUuid())
                    || currentNotifyTarget == null
                    || descriptor.getCharacteristic() == null
                    || !currentNotifyTarget.characteristic.equals(
                            descriptor.getCharacteristic().getUuid())) return;
            cancelStageTimeout();
            lastGattStatus = status;
            if (status != BluetoothGatt.GATT_SUCCESS) {
                retryNotificationEnable("Notification descriptor "
                        + currentNotifyTarget.characteristic + " failed (status " + status + ").");
                return;
            }
            notificationsEnabled++;
            notificationRetries = 0;
            notificationQueue.poll();
            currentNotifyTarget = null;
            handler.postDelayed(ItimeBleTransport.this::enableNextNotification, 100L);
        }

        @Override
        public void onMtuChanged(BluetoothGatt source, int mtu, int status) {
            if (source != gatt || !"mtu-negotiation".equals(stage)) return;
            cancelStageTimeout();
            lastGattStatus = status;
            if (status == BluetoothGatt.GATT_SUCCESS) {
                negotiatedMtu = mtu;
                dataBlock = mtu <= 23 ? 20 : Math.min(TARGET_BLOCK, mtu - 3);
                if (dataBlock < 20) dataBlock = 20;
                // The official iTime state machine posts its ready state
                // shortly after the MTU callback rather than inline.
                handler.postDelayed(ItimeBleTransport.this::finishTransportSetup, 100L);
            } else {
                retryMtu("MTU negotiation failed (status " + status + ").");
            }
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt source,
                                            BluetoothGattCharacteristic characteristic) {
            if (source == gatt && characteristic != null) {
                handleNotification(characteristic.getUuid(), characteristic.getValue());
            }
        }

        // Android 13+ callback. Keep the legacy overload above for older
        // Android releases and route both through the same data path.
        @Override
        public void onCharacteristicChanged(BluetoothGatt source,
                                            BluetoothGattCharacteristic characteristic,
                                            byte[] value) {
            if (source == gatt && characteristic != null) {
                handleNotification(characteristic.getUuid(), value);
            }
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt source,
                                          BluetoothGattCharacteristic characteristic,
                                          int status) {
            if (source != gatt || characteristic == null
                    || !JL_WRITE.equals(characteristic.getUuid()) || !writeInFlight) return;
            cancelWriteTimeout();
            lastGattStatus = status;
            if (status == BluetoothGatt.GATT_SUCCESS) {
                writesCompleted++;
                writeRetries = 0;
                currentWrite = null;
                writeInFlight = false;
                // The official iTime sender serializes writes with a 300 ms gap.
                handler.postDelayed(ItimeBleTransport.this::writeNext, 300L);
            } else {
                retryWrite("BLE write failed (status " + status + ").");
            }
        }
    };

    private void discoverServices() {
        if (gatt == null || !physicalConnected) return;
        stage = "service-discovery";
        boolean started;
        try {
            started = gatt.discoverServices();
        } catch (SecurityException error) {
            failConnection("Bluetooth permission was lost during service discovery.");
            return;
        }
        if (!started) {
            retryServiceDiscovery("Android rejected GATT service discovery.");
            return;
        }
        scheduleStageTimeout(1800L, () ->
                retryServiceDiscovery("GATT service discovery timed out."));
    }

    private void retryServiceDiscovery(String message) {
        cancelStageTimeout();
        if (++serviceRetries >= MAX_RETRIES) {
            failConnection(message + " Retries exhausted.");
            return;
        }
        notifyStatus(message + " Retrying...");
        handler.postDelayed(this::discoverServices, 500L);
    }

    private void enableNextNotification() {
        if (gatt == null || !physicalConnected) return;
        stage = "enable-notifications";
        currentNotifyTarget = notificationQueue.peek();
        if (currentNotifyTarget == null) {
            stage = "notifications-enabled";
            notifyStatus("iTime notification queue completed (" + notificationsEnabled
                    + " characteristics enabled). Preparing BLE transfer size...");
            // Official iTime waits after the sequential descriptor queue.
            handler.postDelayed(this::requestMtu, 1000L);
            return;
        }
        try {
            BluetoothGattService service = gatt.getService(currentNotifyTarget.service);
            BluetoothGattCharacteristic characteristic = service == null ? null
                    : service.getCharacteristic(currentNotifyTarget.characteristic);
            if (characteristic == null) {
                if (currentNotifyTarget.required) {
                    failConnection("Required Jieli notification characteristic AE02 was not found.");
                } else {
                    notificationQueue.poll();
                    currentNotifyTarget = null;
                    handler.postDelayed(this::enableNextNotification, 100L);
                }
                return;
            }
            if (currentNotifyTarget.required) notifyCharacteristic = characteristic;
            if (!gatt.setCharacteristicNotification(characteristic, true)) {
                retryNotificationEnable("Android could not enable "
                        + currentNotifyTarget.characteristic + ".");
                return;
            }
            BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCCD);
            if (descriptor == null) {
                if (!currentNotifyTarget.required) {
                    notificationQueue.poll();
                    currentNotifyTarget = null;
                    handler.postDelayed(this::enableNextNotification, 100L);
                    return;
                }
                failConnection("The AE02 characteristic has no CCCD descriptor.");
                return;
            }
            int properties = characteristic.getProperties();
            if ((properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0) {
                descriptor.setValue(BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE);
            } else if ((properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0) {
                descriptor.setValue(BluetoothGattDescriptor.ENABLE_INDICATION_VALUE);
            } else {
                if (!currentNotifyTarget.required) {
                    notificationQueue.poll();
                    currentNotifyTarget = null;
                    handler.postDelayed(this::enableNextNotification, 100L);
                    return;
                }
                failConnection("AE02 does not support notifications or indications.");
                return;
            }
            if (!gatt.writeDescriptor(descriptor)) {
                retryNotificationEnable("Android rejected notification descriptor write for "
                        + currentNotifyTarget.characteristic + ".");
                return;
            }
            scheduleStageTimeout(2500L, () ->
                    retryNotificationEnable("Notification descriptor write timed out for "
                            + currentNotifyTarget.characteristic + "."));
        } catch (SecurityException error) {
            failConnection("Bluetooth permission was lost while enabling notifications.");
        } catch (RuntimeException error) {
            retryNotificationEnable("Could not enable notification: " + error.getMessage());
        }
    }

    private void retryNotificationEnable(String message) {
        cancelStageTimeout();
        if (currentNotifyTarget == null) return;
        if (++notificationRetries >= MAX_RETRIES) {
            if (!currentNotifyTarget.required) {
                notifyStatus(message + " Skipping optional notification.");
                notificationQueue.poll();
                currentNotifyTarget = null;
                notificationRetries = 0;
                handler.postDelayed(this::enableNextNotification, 100L);
                return;
            }
            failConnection(message + " Retries exhausted.");
            return;
        }
        notifyStatus(message + " Retrying...");
        handler.postDelayed(this::enableNextNotification, 500L);
    }

    private void requestMtu() {
        if (gatt == null || !physicalConnected) return;
        stage = "mtu-negotiation";
        if (mtuRetries >= MAX_RETRIES) {
            negotiatedMtu = 23;
            dataBlock = 20;
            finishTransportSetup();
            return;
        }
        mtuRetries++;
        boolean started;
        try {
            started = gatt.requestMtu(REQUESTED_GATT_MTU);
        } catch (SecurityException error) {
            negotiatedMtu = 23;
            dataBlock = 20;
            finishTransportSetup();
            return;
        } catch (RuntimeException error) {
            started = false;
        }
        if (!started) {
            handler.postDelayed(this::requestMtu, 500L);
            return;
        }
        scheduleStageTimeout(3000L, () ->
                handler.postDelayed(this::requestMtu, 500L));
    }

    private void retryMtu(String message) {
        cancelStageTimeout();
        if (mtuRetries >= MAX_RETRIES) {
            negotiatedMtu = 23;
            dataBlock = 20;
            notifyStatus(message + " Continuing with the safe 20-byte BLE payload.");
            finishTransportSetup();
            return;
        }
        notifyStatus(message + " Retrying...");
        handler.postDelayed(this::requestMtu, 500L);
    }

    private void finishTransportSetup() {
        if (gatt == null || !physicalConnected || ready) return;
        cancelStageTimeout();
        stage = "ready";
        ready = true;
        notifyStatus("iTime BLE transport ready. MTU " + negotiatedMtu
                + ", data block " + dataBlock + ". Starting watch protocol...");
        Listener current = listener;
        if (current != null && device != null) current.onReady(device);
    }

    private String describeGattServices(BluetoothGatt source) {
        StringBuilder result = new StringBuilder();
        for (BluetoothGattService service : source.getServices()) {
            if (result.length() > 0) result.append(" | ");
            result.append(service.getUuid()).append("[");
            boolean first = true;
            for (BluetoothGattCharacteristic characteristic : service.getCharacteristics()) {
                if (!first) result.append(",");
                first = false;
                result.append(characteristic.getUuid()).append(" props=0x")
                        .append(Integer.toHexString(characteristic.getProperties()));
                BluetoothGattDescriptor descriptor = characteristic.getDescriptor(CCCD);
                if (descriptor != null) result.append(" CCCD");
            }
            result.append("]");
        }
        return result.toString();
    }

    private void handleNotification(UUID characteristicUuid, byte[] value) {
        characteristicChangesReceived++;
        lastNotificationUuid = characteristicUuid == null ? "null" : characteristicUuid.toString();
        lastNotificationLength = value == null ? 0 : value.length;
        if (!JL_NOTIFY.equals(characteristicUuid) || value == null || value.length == 0) return;
        notificationsReceived++;
        Listener current = listener;
        BluetoothDevice source = device;
        if (current != null && source != null) {
            byte[] copy = Arrays.copyOf(value, value.length);
            handler.post(() -> current.onData(source, copy));
        }
    }

    private void writeNext() {
        if (!ready || gatt == null || writeInFlight) return;
        byte[] packet = writeQueue.poll();
        if (packet == null) return;
        currentWrite = packet;
        writeInFlight = true;
        writeRetries = 0;
        performWrite();
    }

    private void performWrite() {
        if (!ready || gatt == null || currentWrite == null) {
            writeInFlight = false;
            return;
        }
        try {
            if (Build.VERSION.SDK_INT >= 33) {
                int result = gatt.writeCharacteristic(writeCharacteristic, currentWrite,
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                if (result != android.bluetooth.BluetoothStatusCodes.SUCCESS) {
                    retryWrite("Android rejected the Jieli AE01 write (code " + result + ").");
                    return;
                }
            } else {
                writeCharacteristic.setWriteType(
                        BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE);
                writeCharacteristic.setValue(currentWrite);
                if (!gatt.writeCharacteristic(writeCharacteristic)) {
                    retryWrite("Android rejected the Jieli AE01 write.");
                    return;
                }
            }
            writesAccepted++;
            scheduleWriteTimeout(2500L, () ->
                    retryWrite("Jieli AE01 write callback timed out."));
        } catch (SecurityException error) {
            retryWrite("Bluetooth permission was lost during AE01 write.");
        } catch (RuntimeException error) {
            retryWrite("AE01 write error: " + error.getMessage());
        }
    }

    private void retryWrite(String message) {
        cancelWriteTimeout();
        if (++writeRetries >= MAX_RETRIES) {
            lastError = message;
            failConnection(message + " Retries exhausted.");
            return;
        }
        handler.postDelayed(this::performWrite, 150L);
    }

    private void scheduleStageTimeout(long delay, Runnable action) {
        cancelStageTimeout();
        stageTimeout = action;
        handler.postDelayed(stageTimeout, delay);
    }

    private void cancelStageTimeout() {
        if (stageTimeout != null) handler.removeCallbacks(stageTimeout);
        stageTimeout = null;
    }

    private void scheduleWriteTimeout(long delay, Runnable action) {
        cancelWriteTimeout();
        writeTimeout = action;
        handler.postDelayed(writeTimeout, delay);
    }

    private void cancelWriteTimeout() {
        if (writeTimeout != null) handler.removeCallbacks(writeTimeout);
        writeTimeout = null;
    }

    private void failConnection(String message) {
        lastError = message;
        stage = "failed";
        ready = false;
        notifyError(message);
        closeGatt(false);
        listenerSafeDisconnected(message);
    }

    private void reportError(String message) {
        lastError = message;
        notifyError(message);
    }

    private void notifyStatus(String message) {
        Listener current = listener;
        if (current != null) current.onStatus(message);
    }

    private void notifyError(String message) {
        Listener current = listener;
        if (current != null) current.onError(message);
    }

    private void listenerSafeDisconnected(String reason) {
        Listener current = listener;
        BluetoothDevice old = device;
        if (current != null && old != null) current.onDisconnected(old, reason);
    }

    private void closeGatt(boolean notify) {
        cancelStageTimeout();
        cancelWriteTimeout();
        handler.removeCallbacksAndMessages(null);
        BluetoothGatt oldGatt = gatt;
        BluetoothDevice oldDevice = device;
        gatt = null;
        physicalConnected = false;
        ready = false;
        writeInFlight = false;
        currentWrite = null;
        writeQueue.clear();
        writeCharacteristic = null;
        notifyCharacteristic = null;
        if (oldGatt != null) {
            try { oldGatt.disconnect(); } catch (Exception ignored) { }
            try { oldGatt.close(); } catch (Exception ignored) { }
        }
        if (notify && oldDevice != null) {
            Listener current = listener;
            if (current != null) current.onDisconnected(oldDevice, "Disconnected from iTime.");
        }
    }
}
