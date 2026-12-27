package com.bloxywave.itimeextra;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothGatt;
import android.bluetooth.BluetoothGattCallback;
import android.bluetooth.BluetoothGattCharacteristic;
import android.bluetooth.BluetoothGattDescriptor;
import android.bluetooth.BluetoothManager;
import android.bluetooth.BluetoothProfile;
import android.bluetooth.le.ScanCallback;
import android.bluetooth.le.ScanResult;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import com.jieli.bluetooth_connect.bean.BluetoothOption;
import com.jieli.bluetooth_connect.bean.ErrorInfo;
import com.jieli.bluetooth_connect.constant.BluetoothConstant;
import com.jieli.bluetooth_connect.impl.BluetoothCore;
import com.jieli.bluetooth_connect.interfaces.callback.BluetoothEventCallback;
import com.jieli.jl_filebrowse.FileBrowseManager;
import com.jieli.jl_filebrowse.bean.SDCardBean;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Queue;
import java.util.UUID;

public final class MainActivity extends Activity {
    private static final int REQUEST_PERMISSIONS = 41;
    private static final int REQUEST_MP3 = 42;
    private static final String WATCH_ADDRESS = "96:43:6C:94:22:FD";

    private static final UUID UUID_JIELI_SERVICE = UUID.fromString("0000ae00-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_JIELI_WRITE = UUID.fromString("0000ae01-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_JIELI_NOTIFY = UUID.fromString("0000ae02-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_HEART_SERVICE = UUID.fromString("0000180d-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_HEART_MEASURE = UUID.fromString("00002a37-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_BATTERY_SERVICE = UUID.fromString("0000180f-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_BATTERY_LEVEL = UUID.fromString("00002a19-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_DEVICE_INFO = UUID.fromString("0000180a-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_SERIAL = UUID.fromString("00002a25-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_FIRMWARE = UUID.fromString("00002a26-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_SOFTWARE = UUID.fromString("00002a28-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_MANUFACTURER = UUID.fromString("00002a29-0000-1000-8000-00805f9b34fb");
    private static final UUID UUID_CCCD = UUID.fromString("00002902-0000-1000-8000-00805f9b34fb");

    private BluetoothAdapter bluetoothAdapter;
    private com.jieli.bluetooth_connect.impl.BluetoothManager jieliBluetoothManager;
    private BluetoothOption jieliBluetoothOption;
    private final BluetoothEventCallback jieliBluetoothCallback = new BluetoothEventCallback() {
        @Override
        public void onConnection(BluetoothDevice device, int status) {
            runOnUiThread(() -> {
                log("Jieli transport connection status: " + status);
                if (status == BluetoothConstant.CONNECT_STATE_CONNECTED) {
                    connectedDevice = device;
                    connectionText.setText("Bluetooth transport connected. Authenticating RCSP...");
                    watchBridge.attach(device, MainActivity.this::sendJieliData);
                } else if (status == BluetoothConstant.CONNECT_STATE_DISCONNECT) {
                    if (watchBridge != null) watchBridge.detach(device);
                    connectedDevice = null;
                    connectionText.setText("Disconnected");
                    storageText.setText("Watch storage: not connected");
                    playerText.setText("Player: not connected");
                }
            });
        }

        @Override
        public void onBleDataNotification(BluetoothDevice device, UUID serviceUuid,
                                          UUID characteristicUuid, byte[] data) {
            if (data == null || jieliBluetoothOption == null) return;
            if (jieliBluetoothOption.getBleServiceUUID().equals(serviceUuid) &&
                    jieliBluetoothOption.getBleNotificationUUID().equals(characteristicUuid)) {
                log("RCSP RX: " + toHex(data));
                watchBridge.receive(device, data);
            }
        }

        @Override
        public void onError(ErrorInfo error) {
            runOnUiThread(() -> log("Jieli Bluetooth transport error: " + error));
        }
    };
    private BluetoothGatt gatt;
    private BluetoothDevice connectedDevice;
    private BluetoothGattCharacteristic jieliWriteCharacteristic;
    private BluetoothGattCharacteristic jieliNotifyCharacteristic;
    private int mtu = 23;
    private boolean sdkAttachStarted;
    private boolean writeInFlight;
    private int writeGeneration;

    private final Handler mainHandler = new Handler(Looper.getMainLooper());
    private final Queue<BluetoothGattDescriptor> descriptorQueue = new ArrayDeque<>();
    private final Queue<BluetoothGattCharacteristic> readQueue = new ArrayDeque<>();
    private final Queue<byte[]> writeQueue = new ArrayDeque<>();
    private final List<MusicTransferManager.Track> selectedTracks = new ArrayList<>();

    private JieliWatchBridge watchBridge;
    private MusicTransferManager transferManager;

    private TextView connectionText;
    private TextView storageText;
    private TextView selectionText;
    private TextView transferText;
    private TextView playerText;
    private TextView healthText;
    private TextView deviceInfoText;
    private TextView logText;

    private ScanCallback scanCallback;

    private final BluetoothGattCallback gattCallback = new BluetoothGattCallback() {
        @Override
        public void onConnectionStateChange(BluetoothGatt bluetoothGatt, int status, int newState) {
            runOnUiThread(() -> {
                log("GATT connection callback: status=" + status + ", state=" + newState);
                if (newState == BluetoothProfile.STATE_CONNECTED) {
                    connectedDevice = bluetoothGatt.getDevice();
                    gatt = bluetoothGatt;
                    connectionText.setText("Connected. Negotiating Bluetooth MTU...");
                    bluetoothGatt.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH);
                    boolean requested = bluetoothGatt.requestMtu(247);
                    if (!requested) bluetoothGatt.discoverServices();
                } else if (newState == BluetoothProfile.STATE_DISCONNECTED) {
                    if (watchBridge != null) watchBridge.detach(bluetoothGatt.getDevice());
                    gatt = null;
                    connectedDevice = null;
                    jieliWriteCharacteristic = null;
                    jieliNotifyCharacteristic = null;
                    sdkAttachStarted = false;
                    synchronized (writeQueue) {
                        writeQueue.clear();
                        writeInFlight = false;
                        writeGeneration++;
                    }
                    connectionText.setText("Disconnected");
                    storageText.setText("Watch storage: not connected");
                    playerText.setText("Player: not connected");
                }
            });
        }

        @Override
        public void onMtuChanged(BluetoothGatt bluetoothGatt, int newMtu, int status) {
            mtu = status == BluetoothGatt.GATT_SUCCESS ? newMtu : 23;
            runOnUiThread(() -> {
                log("Negotiated MTU: " + mtu);
                bluetoothGatt.discoverServices();
            });
        }

        @Override
        public void onServicesDiscovered(BluetoothGatt bluetoothGatt, int status) {
            runOnUiThread(() -> {
                if (status != BluetoothGatt.GATT_SUCCESS) {
                    log("Service discovery failed: " + status);
                    connectionText.setText("Connected, but GATT discovery failed");
                    return;
                }
                configureGatt(bluetoothGatt);
            });
        }

        @Override
        public void onDescriptorWrite(BluetoothGatt bluetoothGatt, BluetoothGattDescriptor descriptor, int status) {
            runOnUiThread(() -> {
                log("CCCD write " + descriptor.getCharacteristic().getUuid() + ": " + status);
                if (status != BluetoothGatt.GATT_SUCCESS && descriptor.getCharacteristic().getUuid().equals(UUID_JIELI_NOTIFY)) {
                    connectionText.setText("Watch notification subscription failed. Reconnect.");
                    log("Required AE02 subscription failed: " + status);
                    descriptorQueue.clear();
                    return;
                }
                writeNextDescriptor(bluetoothGatt);
            });
        }

        @Override
        public void onCharacteristicWrite(BluetoothGatt bluetoothGatt,
                                          BluetoothGattCharacteristic characteristic, int status) {
            runOnUiThread(() -> {
                if (bluetoothGatt != gatt || !writeInFlight ||
                        !characteristic.getUuid().equals(UUID_JIELI_WRITE)) return;
                writeInFlight = false;
                if (status == BluetoothGatt.GATT_SUCCESS) {
                    synchronized (writeQueue) { writeQueue.poll(); }
                    log("AE01 write completed: " + status);
                    mainHandler.postDelayed(this::continueWrites, 30);
                } else {
                    log("AE01 write failed: " + status + "; retrying");
                    mainHandler.postDelayed(this::continueWrites, 100);
                }
            });
        }

        private void continueWrites() {
            writeNextChunk();
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt bluetoothGatt,
                                         BluetoothGattCharacteristic characteristic, int status) {
            byte[] value = characteristic.getValue();
            runOnUiThread(() -> {
                if (status == BluetoothGatt.GATT_SUCCESS && value != null) handleCharacteristicValue(characteristic, value);
                readNextCharacteristic(bluetoothGatt);
            });
        }

        @Override
        public void onCharacteristicRead(BluetoothGatt bluetoothGatt,
                                         BluetoothGattCharacteristic characteristic,
                                         byte[] value, int status) {
            runOnUiThread(() -> {
                if (status == BluetoothGatt.GATT_SUCCESS && value != null) handleCharacteristicValue(characteristic, value);
                readNextCharacteristic(bluetoothGatt);
            });
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt bluetoothGatt,
                                             BluetoothGattCharacteristic characteristic) {
            byte[] value = characteristic.getValue();
            if (value != null) runOnUiThread(() -> handleCharacteristicValue(characteristic, value));
        }

        @Override
        public void onCharacteristicChanged(BluetoothGatt bluetoothGatt,
                                             BluetoothGattCharacteristic characteristic, byte[] value) {
            if (value != null) runOnUiThread(() -> handleCharacteristicValue(characteristic, value));
        }
    };

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        BluetoothManager manager = (BluetoothManager) getSystemService(BLUETOOTH_SERVICE);
        bluetoothAdapter = manager == null ? null : manager.getAdapter();
        // Keep startup independent from the optional Bluetooth SDK. The SDK is
        // initialized only when the user requests a watch connection.
        buildInterface();
        requestBluetoothPermissions();
    }

    private boolean initializeJieli() {
        if (jieliBluetoothManager != null && watchBridge != null) return true;
        try {
            jieliBluetoothOption = BluetoothOption.createDefaultOption()
                    .setNeedChangeBleMtu(true).setMtu(247).setUseMultiDevice(false);
            if (!BluetoothCore.isInit()) {
                BluetoothCore.init(getApplicationContext(), jieliBluetoothOption);
            }
            jieliBluetoothManager = com.jieli.bluetooth_connect.impl.BluetoothManager.getInstance();
            if (jieliBluetoothManager == null) {
                throw new IllegalStateException("Jieli Bluetooth manager is unavailable.");
            }
            jieliBluetoothManager.registerBluetoothCallback(jieliBluetoothCallback);

            watchBridge = new JieliWatchBridge();
            watchBridge.setListener(new JieliWatchBridge.Listener() {
                @Override
                public void onStatus(String message) {
                    runOnUiThread(() -> {
                        if (connectionText != null) connectionText.setText(message);
                        log(message);
                        refreshStorageStatus();
                    });
                }

                @Override
                public void onReady() {
                    runOnUiThread(() -> {
                        if (connectionText != null) connectionText.setText("Watch ready. Jieli music transfer enabled.");
                        refreshStorageStatus();
                        if (gatt != null) readNextCharacteristic(gatt);
                    });
                }

                @Override
                public void onMusicInfo(String name, boolean playing, int currentMs, int totalMs) {
                    runOnUiThread(() -> {
                        if (playerText != null) playerText.setText(
                                "Watch player: " + name + "\\n" +
                                (playing ? "Playing" : "Paused / stopped"));
                    });
                }
            });
            transferManager = new MusicTransferManager(this, watchBridge);
            log("Jieli Bluetooth SDK initialized.");
            return true;
        } catch (RuntimeException | LinkageError error) {
            log("Jieli SDK initialization failed: " + error.getClass().getSimpleName()
                    + ": " + error.getMessage());
            connectionText.setText("Bluetooth SDK could not initialize. See diagnostics.");
            jieliBluetoothManager = null;
            watchBridge = null;
            transferManager = null;
            return false;
        }
    }

    private void buildInterface() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(22, 20, 22, 20);

        TextView title = new TextView(this);
        title.setText("iTimeExtra");
        title.setTextSize(28);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 0, 0, 8);

        TextView subtitle = new TextView(this);
        subtitle.setText("Watch music transfer · built-in player · health · diagnostics");
        subtitle.setTextSize(13);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, 0, 0, 16);

        connectionText = section("Watch: disconnected");
        storageText = section("Watch storage: waiting for connection");
        selectionText = section("No MP3 files selected");
        transferText = section("Transfer: idle");
        playerText = section("Watch player: waiting for connection");
        healthText = section("Heart rate: -- bpm     Battery: --%");
        deviceInfoText = section("Device information: not read");
        logText = section("Diagnostics log");

        root.addView(title);
        root.addView(subtitle);
        root.addView(connectionText);
        root.addView(actionButton("Open diagnostics", v -> showDiagnostics()));
        root.addView(storageText);

        root.addView(actionButton("Connect to iTime", v -> connectSavedWatch()));
        root.addView(actionButton("Scan for nearby iTime watches", v -> startScan()));
        root.addView(actionButton("Choose MP3 files", v -> chooseMp3Files()));
        root.addView(actionButton("Send selected MP3s to watch", v -> sendSelectedTracks()));
        root.addView(selectionText);
        root.addView(transferText);

        TextView playerHeading = section("WATCH MUSIC PLAYER");
        root.addView(playerHeading);
        root.addView(playerText);
        root.addView(actionButton("Play / Pause on watch", v -> { if (watchBridge != null) watchBridge.togglePlayPause(); else log("Connect to the watch first."); }));
        root.addView(actionButton("Refresh player status", v -> { if (watchBridge != null) watchBridge.requestMusicInfo(); else log("Connect to the watch first."); }));
        TextView playerHint = section("Tracks are stored in the watch's music storage. Use the watch's own Music screen to browse and play them.");
        root.addView(playerHint);

        TextView healthHeading = section("WATCH STATUS");
        root.addView(healthHeading);
        root.addView(healthText);
        root.addView(deviceInfoText);

        root.addView(actionButton("Disconnect", v -> closeGatt()));
        root.addView(section("BLUETOOTH DIAGNOSTICS"));
        root.addView(logText);
        ScrollView page = new ScrollView(this);
        page.setFillViewport(false);
        page.addView(root);
        setContentView(page);
    }

    private TextView section(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(14);
        view.setPadding(0, 8, 0, 8);
        return view;
    }

    private Button actionButton(String text, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setOnClickListener(listener);
        return button;
    }

    private void requestBluetoothPermissions() {
        String[] needed;
        if (Build.VERSION.SDK_INT >= 31) {
            needed = new String[]{Manifest.permission.BLUETOOTH_SCAN, Manifest.permission.BLUETOOTH_CONNECT};
        } else {
            needed = new String[]{Manifest.permission.ACCESS_FINE_LOCATION};
        }
        List<String> missing = new ArrayList<>();
        for (String permission : needed) {
            if (checkSelfPermission(permission) != PackageManager.PERMISSION_GRANTED) missing.add(permission);
        }
        if (!missing.isEmpty()) requestPermissions(missing.toArray(new String[0]), REQUEST_PERMISSIONS);
    }

    private boolean hasConnectPermission() {
        return Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean hasScanPermission() {
        return Build.VERSION.SDK_INT < 31 ||
                checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
    }

    private void startScan() {
        if (!hasScanPermission()) {
            requestBluetoothPermissions();
            return;
        }
        if (bluetoothAdapter == null || bluetoothAdapter.getBluetoothLeScanner() == null) {
            log("Bluetooth LE scanner is unavailable. Turn Bluetooth on.");
            return;
        }
        stopScan();
        scanCallback = new ScanCallback() {
            @Override
            public void onScanResult(int callbackType, ScanResult result) {
                BluetoothDevice device = result.getDevice();
                String name = "Unknown";
                try {
                    if (device.getName() != null) name = device.getName();
                    else if (result.getScanRecord() != null && result.getScanRecord().getDeviceName() != null)
                        name = result.getScanRecord().getDeviceName();
                } catch (SecurityException ignored) {}
                if (name.toLowerCase(Locale.ROOT).contains("itime") || WATCH_ADDRESS.equalsIgnoreCase(device.getAddress())) {
                    String found = name + " · " + device.getAddress() + " · RSSI " + result.getRssi() + " dBm";
                    runOnUiThread(() -> log("Found watch: " + found));
                }
            }

            @Override
            public void onScanFailed(int errorCode) {
                runOnUiThread(() -> log("BLE scan failed: " + errorCode));
            }
        };
        bluetoothAdapter.getBluetoothLeScanner().startScan(scanCallback);
        log("Scanning for iTime watches for 12 seconds...");
        mainHandler.postDelayed(this::stopScan, 12_000);
    }

    private void stopScan() {
        if (scanCallback != null && bluetoothAdapter != null && bluetoothAdapter.getBluetoothLeScanner() != null) {
            try {
                bluetoothAdapter.getBluetoothLeScanner().stopScan(scanCallback);
            } catch (SecurityException ignored) {}
        }
        scanCallback = null;
    }

    private void connectSavedWatch() {
        if (!hasConnectPermission()) {
            requestBluetoothPermissions();
            return;
        }
        if (bluetoothAdapter == null || !bluetoothAdapter.isEnabled()) {
            log("Enable Bluetooth first.");
            return;
        }
        if (!initializeJieli()) return;
        try {
            BluetoothDevice device = bluetoothAdapter.getRemoteDevice(WATCH_ADDRESS);
            closeGatt();
            connectionText.setText("Connecting through Jieli Bluetooth transport...");
            log("Connecting to saved iTime device through Jieli transport: " + WATCH_ADDRESS);
            boolean started = jieliBluetoothManager.connectBtDevice(
                    device, BluetoothConstant.PROTOCOL_TYPE_BLE);
            if (!started) {
                connectionText.setText("Jieli transport could not start connection.");
                log("Jieli BluetoothManager rejected the connection request.");
            }
        } catch (IllegalArgumentException | SecurityException error) {
            log("Could not connect: " + error.getMessage());
        }
    }

    private void configureGatt(BluetoothGatt bluetoothGatt) {
        BluetoothGattServiceHolder services = findJieliServices(bluetoothGatt);
        if (services.write == null || services.notify == null) {
            connectionText.setText("Bluetooth connected, but Jieli music service was not found.");
            log("Required Jieli service AE00 with AE01/AE02 characteristics is missing.");
            return;
        }
        jieliWriteCharacteristic = services.write;
        jieliNotifyCharacteristic = services.notify;
        log("AE01 properties: " + services.write.getProperties() +
                "; AE02 properties: " + services.notify.getProperties());
        descriptorQueue.clear();
        readQueue.clear();

        subscribe(bluetoothGatt, services.notify);
        subscribe(bluetoothGatt, findCharacteristic(bluetoothGatt, UUID_HEART_SERVICE, UUID_HEART_MEASURE));
        subscribe(bluetoothGatt, findCharacteristic(bluetoothGatt, UUID_BATTERY_SERVICE, UUID_BATTERY_LEVEL));

        enqueueRead(bluetoothGatt, UUID_DEVICE_INFO, UUID_MANUFACTURER);
        enqueueRead(bluetoothGatt, UUID_DEVICE_INFO, UUID_FIRMWARE);
        enqueueRead(bluetoothGatt, UUID_DEVICE_INFO, UUID_SOFTWARE);
        enqueueRead(bluetoothGatt, UUID_DEVICE_INFO, UUID_SERIAL);
        enqueueRead(bluetoothGatt, UUID_BATTERY_SERVICE, UUID_BATTERY_LEVEL);

        connectionText.setText("GATT ready. Enabling watch notifications...");
        if (descriptorQueue.isEmpty()) {
            finishGattSetup(bluetoothGatt);
        } else {
            writeNextDescriptor(bluetoothGatt);
        }
    }

    private static final class BluetoothGattServiceHolder {
        BluetoothGattCharacteristic write;
        BluetoothGattCharacteristic notify;
    }

    private BluetoothGattServiceHolder findJieliServices(BluetoothGatt bluetoothGatt) {
        BluetoothGattServiceHolder result = new BluetoothGattServiceHolder();
        android.bluetooth.BluetoothGattService service = bluetoothGatt.getService(UUID_JIELI_SERVICE);
        if (service != null) {
            result.write = service.getCharacteristic(UUID_JIELI_WRITE);
            result.notify = service.getCharacteristic(UUID_JIELI_NOTIFY);
        }
        return result;
    }

    private BluetoothGattCharacteristic findCharacteristic(BluetoothGatt bluetoothGatt, UUID serviceId, UUID characteristicId) {
        android.bluetooth.BluetoothGattService service = bluetoothGatt.getService(serviceId);
        return service == null ? null : service.getCharacteristic(characteristicId);
    }

    private void subscribe(BluetoothGatt bluetoothGatt, BluetoothGattCharacteristic characteristic) {
        if (characteristic == null) return;
        int properties = characteristic.getProperties();
        boolean notify = (properties & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0;
        boolean indicate = (properties & BluetoothGattCharacteristic.PROPERTY_INDICATE) != 0;
        if (!notify && !indicate) return;
        BluetoothGattDescriptor descriptor = characteristic.getDescriptor(UUID_CCCD);
        if (descriptor == null) return;
        if (!bluetoothGatt.setCharacteristicNotification(characteristic, true)) {
            log("Could not enable notification routing for " + characteristic.getUuid());
            return;
        }
        descriptorQueue.add(descriptor);
    }

    private void enqueueRead(BluetoothGatt bluetoothGatt, UUID serviceId, UUID characteristicId) {
        BluetoothGattCharacteristic characteristic = findCharacteristic(bluetoothGatt, serviceId, characteristicId);
        if (characteristic != null &&
                (characteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_READ) != 0) {
            readQueue.add(characteristic);
        }
    }

    private void writeNextDescriptor(BluetoothGatt bluetoothGatt) {
        BluetoothGattDescriptor descriptor = descriptorQueue.poll();
        if (descriptor == null) {
            finishGattSetup(bluetoothGatt);
            return;
        }
        BluetoothGattCharacteristic characteristic = descriptor.getCharacteristic();
        byte[] value = (characteristic.getProperties() & BluetoothGattCharacteristic.PROPERTY_NOTIFY) != 0
                ? BluetoothGattDescriptor.ENABLE_NOTIFICATION_VALUE
                : BluetoothGattDescriptor.ENABLE_INDICATION_VALUE;
        boolean started;
        if (Build.VERSION.SDK_INT >= 33) {
            started = bluetoothGatt.writeDescriptor(descriptor, value) == BluetoothGatt.GATT_SUCCESS;
        } else {
            descriptor.setValue(value);
            started = bluetoothGatt.writeDescriptor(descriptor);
        }
        if (!started) {
            log("Could not subscribe to " + characteristic.getUuid());
            if (characteristic.getUuid().equals(UUID_JIELI_NOTIFY)) {
                connectionText.setText("Required watch notification subscription failed. Reconnect.");
                descriptorQueue.clear();
                return;
            }
            mainHandler.post(() -> writeNextDescriptor(bluetoothGatt));
        }
    }

    private void finishGattSetup(BluetoothGatt bluetoothGatt) {
        if (sdkAttachStarted) return;
        sdkAttachStarted = true;
        BluetoothDevice device = bluetoothGatt.getDevice();
        connectionText.setText("Bluetooth connected. Authenticating watch...");
        watchBridge.attach(device, this::sendJieliData);
        mainHandler.postDelayed(() -> {
            if (gatt == bluetoothGatt && !watchBridge.isReady()) {
                log("Watch initialization still pending. Check RCSP and notification logs above.");
            }
        }, 20000);
    }

    private void readNextCharacteristic(BluetoothGatt bluetoothGatt) {
        BluetoothGattCharacteristic characteristic = readQueue.poll();
        if (characteristic == null) return;
        if (!bluetoothGatt.readCharacteristic(characteristic)) {
            log("Could not read " + characteristic.getUuid());
            mainHandler.post(() -> readNextCharacteristic(bluetoothGatt));
        }
    }

    private boolean sendJieliData(BluetoothDevice device, byte[] data) {
        if (device == null || data == null || data.length == 0 || jieliBluetoothManager == null) return false;
        boolean accepted = jieliBluetoothManager.sendDataToDevice(device, data);
        log("Jieli transport TX: " + data.length + " bytes, accepted=" + accepted);
        return accepted;
    }

    private void writeNextChunk() {
        if (writeInFlight || gatt == null || jieliWriteCharacteristic == null) return;
        byte[] chunk;
        synchronized (writeQueue) {
            chunk = writeQueue.peek();
        }
        if (chunk == null) return;

        int properties = jieliWriteCharacteristic.getProperties();
        int writeType = (properties & BluetoothGattCharacteristic.PROPERTY_WRITE) != 0
                ? BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT : BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE;
        boolean started;
        try {
            jieliWriteCharacteristic.setWriteType(writeType);
            if (Build.VERSION.SDK_INT >= 33) {
                started = gatt.writeCharacteristic(jieliWriteCharacteristic, chunk,
                        writeType) == BluetoothGatt.GATT_SUCCESS;
            } else {
                jieliWriteCharacteristic.setValue(chunk);
                started = gatt.writeCharacteristic(jieliWriteCharacteristic);
            }
        } catch (SecurityException error) {
            log("Bluetooth write permission was lost: " + error.getMessage());
            return;
        }

        if (!started) {
            mainHandler.postDelayed(this::writeNextChunk, 35);
            return;
        }
        log("TX accepted by Android: " + chunk.length + " bytes, write type " + writeType);
        writeInFlight = true;
        // Wait for onCharacteristicWrite before dequeuing. Android can accept a
        // request while the controller is still busy with the previous write.
        int generation = ++writeGeneration;
        mainHandler.postDelayed(() -> {
            if (writeInFlight && generation == writeGeneration) {
                log("AE01 write callback timed out; reconnect required.");
                writeInFlight = false;
                closeGatt();
            }
        }, 3000);
    }

    private void handleCharacteristicValue(BluetoothGattCharacteristic characteristic, byte[] value) {
        UUID id = characteristic.getUuid();
        if (id.equals(UUID_JIELI_NOTIFY)) {
            watchBridge.receive(connectedDevice, value);
            log("RCSP notification: " + toHex(value));
        } else if (id.equals(UUID_HEART_MEASURE)) {
            if (value.length >= 2) {
                int flags = value[0] & 0xff;
                heartRate = (flags & 1) == 0 || value.length < 3
                        ? value[1] & 0xff
                        : ((value[2] & 0xff) << 8) | (value[1] & 0xff);
                healthText.setText(heartRateLabel() + "     " + batteryLabel());
            }
        } else if (id.equals(UUID_BATTERY_LEVEL)) {
            if (value.length > 0) {
                batteryPercent = value[0] & 0xff;
                healthText.setText(heartRateLabel() + "     Battery: " + batteryPercent + "%");
            }
        } else if (id.equals(UUID_MANUFACTURER)) {
            manufacturer = new String(value).trim();
            updateDeviceInfo();
        } else if (id.equals(UUID_FIRMWARE)) {
            firmware = new String(value).trim();
            updateDeviceInfo();
        } else if (id.equals(UUID_SOFTWARE)) {
            software = new String(value).trim();
            updateDeviceInfo();
        } else if (id.equals(UUID_SERIAL)) {
            serial = new String(value).trim();
            updateDeviceInfo();
        } else {
            log("GATT " + id + ": " + toHex(value));
        }
    }

    private int batteryPercent = -1;
    private int heartRate = -1;
    private String manufacturer = "--";
    private String firmware = "--";
    private String software = "--";
    private String serial = "--";

    private String batteryLabel() {
        return batteryPercent < 0 ? "Battery: --%" : "Battery: " + batteryPercent + "%";
    }

    private String heartRateLabel() {
        return heartRate < 0 ? "Heart rate: -- bpm" : "Heart rate: " + heartRate + " bpm";
    }

    private void updateDeviceInfo() {
        deviceInfoText.setText("Manufacturer: " + manufacturer +
                "\nFirmware: " + firmware +
                "\nSoftware: " + software +
                "\nSerial: " + serial);
    }

    private void refreshStorageStatus() {
        try {
            List<SDCardBean> devices = FileBrowseManager.getInstance().getOnlineDev();
            int count = devices == null ? 0 : devices.size();
            storageText.setText(count == 0
                    ? "Watch storage: no writable storage reported yet"
                    : "Watch storage: " + count + " storage target(s) detected");
        } catch (Exception error) {
            storageText.setText("Watch storage: waiting for RCSP initialization");
        }
    }

    private void chooseMp3Files() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("audio/*");
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_MP3);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_MP3 || resultCode != RESULT_OK || data == null) return;
        List<Uri> uris = new ArrayList<>();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                uris.add(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }

        selectedTracks.clear();
        for (Uri uri : uris) {
            try {
                getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
            } catch (SecurityException ignored) {}
            String name = queryDisplayName(uri);
            if (name.toLowerCase(Locale.ROOT).endsWith(".mp3")) {
                selectedTracks.add(new MusicTransferManager.Track(uri, name));
            } else {
                log("Skipped non-MP3 file: " + name);
            }
        }
        selectionText.setText(selectedTracks.isEmpty()
                ? "No MP3 files selected"
                : "Selected " + selectedTracks.size() + " MP3 file(s):\n" + trackNames());
    }

    private String queryDisplayName(Uri uri) {
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) return cursor.getString(index);
            }
        } catch (Exception ignored) {}
        String fallback = uri.getLastPathSegment();
        return fallback == null ? "track.mp3" : fallback;
    }

    private String trackNames() {
        StringBuilder result = new StringBuilder();
        for (MusicTransferManager.Track track : selectedTracks) result.append("• ").append(track.name).append("\n");
        return result.toString().trim();
    }

    private void sendSelectedTracks() {
        if (selectedTracks.isEmpty()) {
            Toast.makeText(this, "Choose MP3 files first.", Toast.LENGTH_SHORT).show();
            return;
        }
        if (transferManager == null) { Toast.makeText(this, "Connect to the watch first.", Toast.LENGTH_SHORT).show(); return; }
        transferManager.transfer(selectedTracks, new MusicTransferManager.Listener() {
            @Override
            public void onStatus(String message) {
                runOnUiThread(() -> transferText.setText("Transfer: " + message));
                log(message);
            }

            @Override
            public void onProgress(int index, int total, int percent, String name) {
                runOnUiThread(() -> transferText.setText(
                        "Transfer " + index + "/" + total + ": " + name + " · " + percent + "%"));
            }

            @Override
            public void onComplete(int total) {
                runOnUiThread(() -> {
                    transferText.setText("Transfer complete: " + total + " track(s) saved to watch storage.");
                    Toast.makeText(MainActivity.this, "MP3 transfer complete.", Toast.LENGTH_LONG).show();
                    watchBridge.requestMusicInfo();
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> transferText.setText("Transfer error: " + message));
            }
        });
    }

    private void closeGatt() {
        stopScan();
        if (transferManager != null) transferManager.cancel();
        BluetoothDevice device = connectedDevice;
        connectedDevice = null;
        if (device != null && jieliBluetoothManager != null) {
            try {
                jieliBluetoothManager.disconnectBtDevice(device);
            } catch (SecurityException ignored) {}
            if (watchBridge != null) watchBridge.detach(device);
        }
        gatt = null;
        jieliWriteCharacteristic = null;
        jieliNotifyCharacteristic = null;
        sdkAttachStarted = false;
        synchronized (writeQueue) {
            writeQueue.clear();
            writeInFlight = false;
            writeGeneration++;
        }
        connectionText.setText("Disconnected");
        storageText.setText("Watch storage: not connected");
        log("Jieli Bluetooth transport disconnected.");
    }

    private void showDiagnostics() {
        TextView output = new TextView(this);
        output.setText(logText.getText());
        output.setTextIsSelectable(true);
        output.setPadding(24, 24, 24, 24);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(output);
        new android.app.AlertDialog.Builder(this)
                .setTitle("Bluetooth diagnostics")
                .setView(scroll)
                .setPositiveButton("Close", null)
                .setNeutralButton("Copy", (dialog, which) -> {
                    android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                            getSystemService(CLIPBOARD_SERVICE);
                    if (clipboard != null) clipboard.setPrimaryClip(
                            android.content.ClipData.newPlainText("Diagnostics", output.getText()));
                }).show();
    }

    private void log(String message) {
        if (logText == null) return;
        logText.append("\n" + message);
    }

    private String toHex(byte[] value) {
        StringBuilder result = new StringBuilder();
        for (byte b : value) result.append(String.format(Locale.ROOT, "%02X ", b));
        return result.toString().trim();
    }

    private String formatTime(int milliseconds) {
        int seconds = Math.max(0, milliseconds / 1000);
        return String.format(Locale.ROOT, "%d:%02d", seconds / 60, seconds % 60);
    }

    @Override
    protected void onDestroy() {
        closeGatt();
        if (jieliBluetoothManager != null) {
            jieliBluetoothManager.unregisterBluetoothCallback(jieliBluetoothCallback);
        }
        if (watchBridge != null) watchBridge.release();
        if (jieliBluetoothManager != null && BluetoothCore.isInit()) BluetoothCore.getInstance().release();
        super.onDestroy();
    }
}
