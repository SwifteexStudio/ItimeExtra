package com.bloxywave.itimeextra;

import android.bluetooth.BluetoothDevice;

import com.jieli.jl_rcsp.constant.StateCode;
import com.jieli.jl_rcsp.impl.RcspAuth;
import com.jieli.jl_rcsp.impl.WatchOpImpl;
import com.jieli.jl_rcsp.interfaces.watch.OnWatchCallback;
import com.jieli.jl_rcsp.interfaces.rcsp.OnRcspEventListener;
import com.jieli.jl_rcsp.model.device.MusicNameInfo;
import com.jieli.jl_rcsp.model.device.MusicStatusInfo;
import com.jieli.jl_rcsp.tool.BooleanRcspActionCallback;
import com.jieli.jl_rcsp.interfaces.OnOperationCallback;
import com.jieli.jl_rcsp.model.base.BaseError;
import com.jieli.jl_rcsp.util.CommandBuilder;

import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Jieli RCSP bridge. The BLE transport is supplied by MainActivity. */
public final class JieliWatchBridge extends WatchOpImpl {
    public interface DataSender {
        boolean send(BluetoothDevice device, byte[] data);
    }

    public interface Listener {
        void onStatus(String message);
        void onReady();
        void onMusicInfo(String name, boolean playing, int currentMs, int totalMs);
    }

    private volatile BluetoothDevice targetDevice;
    private volatile DataSender dataSender;
    private volatile Listener listener;
    private final Map<String, Boolean> authResults = new ConcurrentHashMap<>();

    private final RcspAuth rcspAuth;
    private final OnWatchCallback watchCallback = new OnWatchCallback() {
        @Override
        public void onRcspInit(BluetoothDevice device, boolean initialized) {
            notifyStatus("RCSP initialization: " + (initialized ? "success" : "failed"));
        }

        @Override
        public void onWatchSystemInit(int code) {
            if (code == 0) {
                Listener current = listener;
                if (current != null) {
                    current.onStatus("Watch system ready. Music transfer is available.");
                    current.onReady();
                }
                requestMusicInfo();
            } else {
                notifyStatus("Watch system initialization failed: " + code);
            }
        }

    };

    private final OnRcspEventListener rcspEventListener = new OnRcspEventListener() {
        @Override
        public void onMusicNameChange(BluetoothDevice device, MusicNameInfo info) {
            publishMusicInfo();
        }

        @Override
        public void onMusicStatusChange(BluetoothDevice device, MusicStatusInfo info) {
            publishMusicInfo();
        }
    };

    public JieliWatchBridge() {
        super(FUNC_WATCH);
        rcspAuth = new RcspAuth(this::sendDataToDevice, new RcspAuth.OnRcspAuthListener() {
            @Override
            public void onInitResult(boolean result) {
                notifyStatus(result ? "Bluetooth authentication module initialized." :
                        "Bluetooth authentication module failed to initialize.");
            }

            @Override
            public void onAuthSuccess(BluetoothDevice device) {
                if (device == null || !device.equals(targetDevice)) return;
                authResults.put(device.getAddress(), true);
                notifyStatus("Starting watch system initialization...");
                notifyBtDeviceConnection(device, StateCode.CONNECTION_OK);
            }

            @Override
            public void onAuthFailed(BluetoothDevice device, int code, String message) {
                if (device == null || !device.equals(targetDevice)) return;
                // Match Jieli Health's BluetoothHelper timeout compatibility path.
                // System readiness is still required before enabling music operations.
                if (code == RcspAuth.ERR_AUTH_DEVICE_TIMEOUT) {
                    onAuthSuccess(device);
                    return;
                }
                authResults.put(device.getAddress(), false);
                notifyStatus("Watch authentication failed (" + code + "): " + message);
            }
        });
        registerOnWatchCallback(watchCallback);
        registerOnRcspEventListener(rcspEventListener);
    }

    public void setListener(Listener listener) {
        this.listener = listener;
    }

    public boolean isReady() {
        // Music/file-transfer commands require both protocol initialization and
        // the watch system initialization to have completed successfully.
        return targetDevice != null && isRcspInit() && isWatchSystemOk();
    }

    public BluetoothDevice getTargetDevice() {
        return targetDevice;
    }

    public void attach(BluetoothDevice device, DataSender sender) {
        targetDevice = device;
        dataSender = sender;
        authResults.remove(device.getAddress());
        rcspAuth.stopAuth(device, false);
        boolean started = rcspAuth.startAuth(device);
        notifyStatus(started ? "Bluetooth connected. Authenticating watch..." :
                "Could not start watch authentication.");
    }

    public void receive(BluetoothDevice device, byte[] data) {
        if (device == null || data == null) return;
        Boolean passed = authResults.get(device.getAddress());
        if (passed == null || !passed) {
            rcspAuth.handleAuthData(device, data);
            return;
        }
        notifyReceiveDeviceData(device, data);
    }

    public void detach(BluetoothDevice device) {
        if (device != null) {
            authResults.remove(device.getAddress());
            rcspAuth.stopAuth(device, false);
            notifyBtDeviceConnection(device, StateCode.CONNECTION_DISCONNECT);
        }
        targetDevice = null;
        dataSender = null;
        notifyStatus("Watch disconnected.");
    }

    public void requestMusicInfo() {
        if (!isReady()) return;
        sendRcspCommand(CommandBuilder.buildGetMusicSysInfoCmd(),
                new BooleanRcspActionCallback("iTimeExtra", "getMusicInfo",
                        new OnOperationCallback<Boolean>() {
                            @Override
                            public void onSuccess(Boolean result) {
                                publishMusicInfo();
                            }

                            @Override
                            public void onFailed(BaseError error) {
                                notifyStatus("Could not read watch music status: " + error);
                            }
                        }));
    }

    public void togglePlayPause() {
        if (!isReady()) {
            notifyStatus("Connect and initialize the watch first.");
            return;
        }
        sendRcspCommand(CommandBuilder.buildPlayOrPauseCmd(),
                new BooleanRcspActionCallback("iTimeExtra", "playPause",
                        new OnOperationCallback<Boolean>() {
                            @Override
                            public void onSuccess(Boolean result) {
                                requestMusicInfo();
                            }

                            @Override
                            public void onFailed(BaseError error) {
                                notifyStatus("Watch play/pause command failed: " + error);
                            }
                        }));
    }

    private void publishMusicInfo() {
        BluetoothDevice device = targetDevice;
        if (device == null) return;
        com.jieli.jl_rcsp.model.device.DeviceInfo info = getDeviceInfo(device);
        if (info == null) return;
        MusicNameInfo nameInfo = info.getMusicNameInfo();
        MusicStatusInfo statusInfo = info.getMusicStatusInfo();
        String name = nameInfo == null ? "No track reported" : "Track ID " + nameInfo.getCluster();
        boolean playing = statusInfo != null && statusInfo.isPlay();
        int current = 0;
        int total = 0;
        Listener currentListener = listener;
        if (currentListener != null) {
            currentListener.onMusicInfo(name, playing, current, total);
        }
    }

    private void notifyStatus(String message) {
        Listener current = listener;
        if (current != null) current.onStatus(message);
    }

    @Override
    public BluetoothDevice getConnectedDevice() {
        return targetDevice;
    }

    @Override
    public boolean sendDataToDevice(BluetoothDevice device, byte[] data) {
        DataSender sender = dataSender;
        return sender != null && sender.send(device, data);
    }

    @Override
    public void release() {
        BluetoothDevice device = targetDevice;
        if (device != null) detach(device);
        unregisterOnWatchCallback(watchCallback);
        unregisterOnRcspEventListener(rcspEventListener);
        rcspAuth.destroy();
        super.release();
    }
}
