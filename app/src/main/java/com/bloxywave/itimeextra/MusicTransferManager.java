package com.bloxywave.itimeextra;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Build;

import com.jieli.jl_filebrowse.FileBrowseManager;
import com.jieli.jl_filebrowse.bean.SDCardBean;
import com.jieli.jl_filebrowse.util.DeviceChoseUtil;
import com.jieli.jl_rcsp.constant.StateCode;
import com.jieli.jl_rcsp.interfaces.IHandleResult;
import com.jieli.jl_rcsp.interfaces.OnOperationCallback;
import com.jieli.jl_rcsp.model.base.BaseError;
import com.jieli.jl_rcsp.model.command.BatchCmd;
import com.jieli.jl_rcsp.task.ITask;
import com.jieli.jl_rcsp.task.TaskListener;
import com.jieli.jl_rcsp.task.TransferTask;
import com.jieli.jl_rcsp.task.UriTransferTask;
import com.jieli.jl_rcsp.tool.CustomRcspActionCallback;
import com.jieli.jl_rcsp.util.CHexConver;

import android.bluetooth.BluetoothDevice;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Serializes Jieli file-transfer tasks and targets the watch's online storage. */
public final class MusicTransferManager {
    public static final class Track {
        public final Uri uri;
        public final String name;

        public Track(Uri uri, String name) {
            this.uri = uri;
            this.name = name;
        }
    }

    public interface Listener {
        void onStatus(String message);
        void onProgress(int index, int total, int percent, String name);
        void onComplete(int total);
        void onError(String message);
    }

    private final Context context;
    private final ItimeWatchManager watch;
    private Listener listener;
    private List<Track> tracks = new ArrayList<>();
    private ITask currentTask;
    private boolean batchTransfer;
    private boolean batchStarted;
    private boolean cancelled;

    public MusicTransferManager(Context context, ItimeWatchManager watch) {
        this.context = context.getApplicationContext();
        this.watch = watch;
    }

    public void transfer(List<Track> selected, Listener listener) {
        cancel();
        this.listener = listener;

        if (selected == null || selected.isEmpty()) {
            fail("Choose at least one MP3 file.");
            return;
        }
        if (watch == null || !watch.isReady()) {
            fail("The watch has not finished initializing.");
            return;
        }

        List<SDCardBean> onlineDevices = FileBrowseManager.getInstance().getOnlineDev();
        if (onlineDevices == null || onlineDevices.isEmpty()) {
            fail("The watch has not exposed an online storage device.");
            return;
        }

        SDCardBean storage = DeviceChoseUtil.getTargetDev();
        if (storage == null || !onlineDevices.contains(storage)) {
            storage = onlineDevices.get(0);
        }
        if (storage == null) {
            fail("No writable watch storage was found.");
            return;
        }

        tracks = new ArrayList<>(selected);
        cancelled = false;
        batchTransfer = tracks.size() > 1;
        batchStarted = false;
        notifyStatus("Preparing " + tracks.size() + " MP3 file(s) for watch storage...");

        ITask previous = null;
        for (int i = tracks.size() - 1; i >= 0; i--) {
            Track track = tracks.get(i);
            TransferTask.Param param = new TransferTask.Param();
            param.devHandler = storage.getDevHandler();

            // The original iTime app uses UTF-16LE for the watch-side path.
            param.isOtherEncode = true;
            param.encodeType = StandardCharsets.UTF_16LE.name();
            param.useFlash = isFlashStorage(storage);

            ITask task;
            try {
                if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                    task = new UriTransferTask(context, watch, track.uri.toString(), track.name, param);
                } else {
                    File cached = copyToCache(track, i);
                    task = new TransferTask(watch, cached.getAbsolutePath(), param);
                }
            } catch (Exception error) {
                fail("Could not prepare " + track.name + ": " + error.getMessage());
                return;
            }

            task.setListener(new ChainedTaskListener(previous, i + 1, tracks.size(), track.name));
            previous = task;
        }
        currentTask = previous;

        if (batchTransfer) {
            sendBatchCommand(BatchCmd.OP_START, () -> {
                if (cancelled || currentTask == null) return;
                batchStarted = true;
                currentTask.start();
            }, error -> fail("The watch rejected the multi-file transfer: " + error));
        } else if (currentTask != null) {
            currentTask.start();
        }
    }

    public void cancel() {
        cancelled = true;
        if (currentTask != null) {
            try {
                currentTask.cancel((byte) 0x00);
            } catch (RuntimeException ignored) {
            }
            currentTask = null;
        }
        if (batchStarted && watch != null && watch.isReady()) {
            sendBatchCommand(BatchCmd.OP_STOP, () -> {}, error -> {});
        }
        batchStarted = false;
    }

    private final class ChainedTaskListener implements TaskListener {
        private final ITask previous;
        private final int index;
        private final int total;
        private final String name;

        ChainedTaskListener(ITask previous, int index, int total, String name) {
            this.previous = previous;
            this.index = index;
            this.total = total;
            this.name = name;
        }

        @Override
        public void onBegin() {
            if (listener != null) listener.onProgress(index, total, 0, name);
            notifyStatus("Sending " + name + "...");
        }

        @Override
        public void onProgress(int progress) {
            if (listener != null) listener.onProgress(index, total, progress, name);
        }

        @Override
        public void onFinish() {
            if (cancelled) return;
            currentTask = previous;
            if (previous != null) {
                previous.start();
                return;
            }
            if (batchStarted) {
                sendBatchCommand(BatchCmd.OP_STOP, () -> complete(), error ->
                        fail("Tracks transferred, but the watch did not confirm batch completion: " + error));
            } else {
                complete();
            }
        }

        @Override
        public void onError(int code, String message) {
            if (!cancelled) {
                stopBatchQuietly();
                fail("Transfer failed for " + name + " (" + code + "): " + message);
            }
        }

        @Override
        public void onCancel(int reason) {
            if (!cancelled) {
                stopBatchQuietly();
                fail("Transfer cancelled for " + name + " (" + reason + ").");
            }
        }
    }

    private void sendBatchCommand(int operation, Runnable success,
                                  java.util.function.Consumer<String> failure) {
        BluetoothDevice device = watch.getConnectedDevice();
        if (device == null) {
            failure.accept("No connected watch.");
            return;
        }

        BatchCmd command = new BatchCmd(new BatchCmd.Param(
                CHexConver.intToByte(operation), new byte[]{0x02}));
        OnOperationCallback<Boolean> callback = new OnOperationCallback<Boolean>() {
            @Override
            public void onSuccess(Boolean result) {
                if (success != null) success.run();
            }

            @Override
            public void onFailed(BaseError error) {
                if (failure != null) failure.accept(String.valueOf(error));
            }
        };
        IHandleResult<Boolean, BatchCmd> resultHandler = new IHandleResult<Boolean, BatchCmd>() {
            @Override
            public int hasResult(BluetoothDevice target, BatchCmd result) {
                if (result == null || result.getResponse() == null) {
                    return StateCode.STATUS_UNKNOWN;
                }
                return CHexConver.byteToInt(result.getResponse().getRet());
            }

            @Override
            public Boolean handleResult(BluetoothDevice target, BatchCmd result) {
                return true;
            }
        };
        watch.sendRcspCommand(device, command,
                new CustomRcspActionCallback<Boolean, BatchCmd>("iTimeMusicBatch", callback, resultHandler));
    }

    private void stopBatchQuietly() {
        if (batchStarted && watch != null && watch.isReady()) {
            batchStarted = false;
            sendBatchCommand(BatchCmd.OP_STOP, () -> {}, error -> {});
        }
    }

    private boolean isFlashStorage(SDCardBean storage) {
        try {
            Object value;
            try {
                value = storage.getClass().getMethod("getType").invoke(storage);
            } catch (NoSuchMethodException ignored) {
                value = storage.getClass().getMethod("j").invoke(storage);
            }
            if (value instanceof Number) {
                int type = ((Number) value).intValue();
                return type == 2 || type == 4;
            }
        } catch (Exception ignored) {
        }
        return false;
    }

    private File copyToCache(Track track, int index) throws Exception {
        File directory = new File(context.getCacheDir(), "itime-music");
        if (!directory.exists() && !directory.mkdirs()) {
            throw new IllegalStateException("Cannot create temporary music folder.");
        }
        String safeName = track.name.replaceAll("[^A-Za-z0-9._ -]", "_");
        File target = new File(directory, index + "_" + safeName);
        ContentResolver resolver = context.getContentResolver();
        try (InputStream input = resolver.openInputStream(track.uri);
             FileOutputStream output = new FileOutputStream(target)) {
            if (input == null) throw new IllegalStateException("Cannot read selected MP3.");
            byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.flush();
        }
        return target;
    }

    private void complete() {
        currentTask = null;
        batchStarted = false;
        batchTransfer = false;
        notifyStatus("All selected tracks were transferred to watch storage.");
        if (listener != null) listener.onComplete(tracks.size());
    }

    private void fail(String message) {
        currentTask = null;
        batchStarted = false;
        notifyStatus(message);
        if (listener != null) listener.onError(message);
    }

    private void notifyStatus(String message) {
        if (listener != null) listener.onStatus(message);
    }
}
