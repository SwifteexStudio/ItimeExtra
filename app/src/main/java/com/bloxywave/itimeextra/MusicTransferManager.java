package com.bloxywave.itimeextra;

import android.content.ContentResolver;
import android.content.Context;
import android.net.Uri;
import android.os.Build;
import android.bluetooth.BluetoothDevice;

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

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/** Transfers selected local MP3 files into the watch's own music storage. */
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
    private final JieliWatchBridge watch;
    private Listener listener;
    private List<Track> tracks = new ArrayList<>();
    private SDCardBean targetStorage;
    private ITask currentTask;
    private int index;
    private boolean batch;
    private boolean cancelled;

    public MusicTransferManager(Context context, JieliWatchBridge watch) {
        this.context = context.getApplicationContext();
        this.watch = watch;
    }

    public void transfer(List<Track> selected, Listener listener) {
        if (selected == null || selected.isEmpty()) {
            listener.onError("Choose at least one MP3 file.");
            return;
        }
        if (!watch.isReady()) {
            listener.onError("The watch is not ready. Connect and wait for watch initialization.");
            return;
        }
        List<SDCardBean> online = FileBrowseManager.getInstance().getOnlineDev();
        if (online == null || online.isEmpty()) {
            listener.onError("The watch has not exposed writable music storage. Check its storage/firmware support.");
            return;
        }

        // Match Jieli Health's official music workflow: use its selected target
        // storage instead of assuming the first online device is the music target.
        SDCardBean selectedStorage = DeviceChoseUtil.getTargetDev();
        if (selectedStorage == null || !online.contains(selectedStorage)) {
            listener.onError("The watch is connected, but Jieli has not selected an online music storage target.");
            return;
        }

        cancel();
        this.listener = listener;
        this.tracks = new ArrayList<>(selected);
        this.targetStorage = selectedStorage;
        notifyStatus("Using watch music storage (device handler " +
                targetStorage.getDevHandler() + ").");
        this.index = 0;
        this.batch = tracks.size() > 1;
        this.cancelled = false;

        if (batch) {
            notifyStatus("Preparing multi-file transfer...");
            sendBatchCommand(BatchCmd.OP_START, this::transferNext,
                    error -> fail("Could not start batch transfer: " + error));
        } else {
            transferNext();
        }
    }

    public void cancel() {
        cancelled = true;
        if (currentTask != null) {
            currentTask.cancel((byte) 0x00);
            currentTask = null;
        }
        if (batch && watch.isReady()) {
            sendBatchCommand(BatchCmd.OP_STOP, () -> {}, error -> {});
        }
    }

    private void transferNext() {
        if (cancelled) return;
        if (index >= tracks.size()) {
            currentTask = null;
            if (batch) {
                sendBatchCommand(BatchCmd.OP_STOP,
                        () -> {
                            notifyStatus("All tracks were transferred to watch storage.");
                            if (listener != null) listener.onComplete(tracks.size());
                        },
                        error -> fail("Tracks transferred, but watch did not confirm batch completion: " + error));
            } else {
                notifyStatus("Track transferred to watch storage.");
                if (listener != null) listener.onComplete(tracks.size());
            }
            return;
        }

        Track track = tracks.get(index);
        TransferTask.Param param = new TransferTask.Param();
        param.devHandler = targetStorage.getDevHandler();

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                currentTask = new UriTransferTask(context, watch, track.uri.toString(), track.name, param);
            } else {
                File cached = copyToCache(track);
                currentTask = new TransferTask(watch, cached.getAbsolutePath(), param);
            }
        } catch (Exception error) {
            fail("Could not prepare " + track.name + ": " + error.getMessage());
            return;
        }

        final int currentIndex = index + 1;
        currentTask.setListener(new TaskListener() {
            @Override
            public void onBegin() {
                if (listener != null) listener.onProgress(currentIndex, tracks.size(), 0, track.name);
                notifyStatus("Sending " + track.name + "...");
            }

            @Override
            public void onProgress(int progress) {
                if (listener != null) listener.onProgress(currentIndex, tracks.size(), progress, track.name);
            }

            @Override
            public void onFinish() {
                currentTask = null;
                index++;
                transferNext();
            }

            @Override
            public void onError(int code, String message) {
                currentTask = null;
                fail("Transfer failed for " + track.name + " (" + code + "): " + message);
            }

            @Override
            public void onCancel(int reason) {
                currentTask = null;
                if (!cancelled) fail("Transfer cancelled for " + track.name + " (" + reason + ").");
            }
        });
        currentTask.start();
    }

    private File copyToCache(Track track) throws Exception {
        File target = new File(context.getCacheDir(), safeName(track.name));
        ContentResolver resolver = context.getContentResolver();
        try (InputStream input = resolver.openInputStream(track.uri);
             FileOutputStream output = new FileOutputStream(target)) {
            if (input == null) throw new IllegalStateException("Cannot open selected MP3.");
            byte[] buffer = new byte[32 * 1024];
            int count;
            while ((count = input.read(buffer)) != -1) output.write(buffer, 0, count);
            output.flush();
        }
        return target;
    }

    private String safeName(String name) {
        String clean = name == null ? "track.mp3" : name.replaceAll("[^A-Za-z0-9._ -]", "_");
        if (!clean.toLowerCase().endsWith(".mp3")) clean += ".mp3";
        return clean;
    }

    private interface Success {
        void run();
    }

    private interface Failure {
        void run(String message);
    }

    private void sendBatchCommand(int operation, Success success, Failure failure) {
        BluetoothDevice device = watch.getConnectedDevice();
        if (device == null) {
            failure.run("No connected watch.");
            return;
        }
        BatchCmd command = new BatchCmd(new BatchCmd.Param(
                CHexConver.intToByte(operation), new byte[]{0x02}));
        OnOperationCallback<Boolean> operationCallback = new OnOperationCallback<Boolean>() {
            @Override
            public void onSuccess(Boolean result) {
                success.run();
            }

            @Override
            public void onFailed(BaseError error) {
                failure.run(String.valueOf(error));
            }
        };
        IHandleResult<Boolean, BatchCmd> resultHandler = new IHandleResult<Boolean, BatchCmd>() {
            @Override
            public int hasResult(BluetoothDevice target, BatchCmd result) {
                if (result == null || result.getResponse() == null) return StateCode.STATUS_UNKNOWN;
                return CHexConver.byteToInt(result.getResponse().getRet());
            }

            @Override
            public Boolean handleResult(BluetoothDevice target, BatchCmd result) {
                return true;
            }
        };
        watch.sendRcspCommand(device, command,
                new CustomRcspActionCallback<Boolean, BatchCmd>("iTimeExtra-Batch", operationCallback, resultHandler));
    }

    private void fail(String message) {
        if (batch && watch.isReady()) {
            sendBatchCommand(BatchCmd.OP_STOP, () -> {}, error -> {});
        }
        notifyStatus(message);
        if (listener != null) listener.onError(message);
    }

    private void notifyStatus(String message) {
        if (listener != null) listener.onStatus(message);
    }
}
