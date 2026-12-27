package com.bloxywave.itimeextra;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.OpenableColumns;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final int REQUEST_PERMISSIONS = 70;
    private static final int REQUEST_MUSIC = 71;
    private static final String WATCH_ADDRESS = "96:43:6C:94:22:FD";

    private BluetoothSession bluetoothSession;
    private MusicTransferManager transferManager;
    private final List<MusicTransferManager.Track> selectedTracks = new ArrayList<>();

    private TextView watchStatus;
    private TextView selectedStatus;
    private TextView transferStatus;
    private Button connectButton;
    private Button sendButton;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildInterface();
        updateControls();
    }

    private void buildInterface() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(26), dp(22), dp(24));

        TextView title = new TextView(this);
        title.setText("iTime Music");
        title.setTextSize(30);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 0, 0, dp(6));

        TextView subtitle = new TextView(this);
        subtitle.setText("Send MP3 files to your watch");
        subtitle.setTextSize(15);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, 0, 0, dp(24));

        watchStatus = section("Watch: disconnected");
        selectedStatus = section("No MP3 files selected");
        transferStatus = section("Transfer: idle");

        root.addView(title);
        root.addView(subtitle);
        root.addView(watchStatus);

        connectButton = actionButton("Connect to iTime", v -> connectWatch());
        root.addView(connectButton);
        root.addView(actionButton("Choose MP3 files", v -> chooseMusic()));
        root.addView(selectedStatus);

        sendButton = actionButton("Send to watch", v -> sendMusic());
        root.addView(sendButton);
        root.addView(actionButton("Cancel transfer", v -> cancelTransfer()));
        root.addView(transferStatus);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    private TextView section(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(15);
        view.setPadding(0, dp(13), 0, dp(13));
        return view;
    }

    private Button actionButton(String text, View.OnClickListener listener) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setOnClickListener(listener);
        return button;
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }

    private void connectWatch() {
        if (!hasBluetoothPermission()) {
            requestBluetoothPermission();
            return;
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            setWatchStatus("Bluetooth is not supported on this phone.");
            return;
        }
        if (!adapter.isEnabled()) {
            setWatchStatus("Turn on Bluetooth, then connect again.");
            return;
        }

        try {
            if (bluetoothSession == null) {
                bluetoothSession = new BluetoothSession();
                bluetoothSession.initialize(getApplicationContext(), new BluetoothSession.Listener() {
                    @Override
                    public void onStatus(String message) {
                        runOnUiThread(() -> {
                            setWatchStatus(message);
                            updateControls();
                        });
                    }

                    @Override
                    public void onReady() {
                        runOnUiThread(() -> {
                            setWatchStatus("Connected and ready for music.");
                            updateControls();
                        });
                    }

                    @Override
                    public void onError(String message) {
                        runOnUiThread(() -> {
                            setWatchStatus(message);
                            updateControls();
                        });
                    }
                });
                transferManager = new MusicTransferManager(this, bluetoothSession.getWatchManager());
            }

            connectButton.setEnabled(false);
            if (!bluetoothSession.connectSavedWatch(WATCH_ADDRESS)) {
                connectButton.setEnabled(true);
            }
        } catch (RuntimeException | LinkageError error) {
            connectButton.setEnabled(true);
            setWatchStatus("Bluetooth setup failed: " + error.getMessage());
        }
    }

    private void chooseMusic() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("audio/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        startActivityForResult(intent, REQUEST_MUSIC);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_MUSIC || resultCode != RESULT_OK || data == null) return;

        selectedTracks.clear();
        if (data.getClipData() != null) {
            for (int i = 0; i < data.getClipData().getItemCount(); i++) {
                addSelectedTrack(data.getClipData().getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            addSelectedTrack(data.getData());
        }

        if (selectedTracks.isEmpty()) {
            selectedStatus.setText("No MP3 files selected");
        } else {
            selectedStatus.setText(selectedTracks.size() + " MP3 file(s) selected:\n" + trackNames());
        }
        transferStatus.setText("Transfer: idle");
        updateControls();
    }

    private void addSelectedTrack(Uri uri) {
        if (uri == null) return;
        try {
            getContentResolver().takePersistableUriPermission(
                    uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
        }

        String name = queryDisplayName(uri);
        if (!name.toLowerCase(Locale.ROOT).endsWith(".mp3")) return;

        for (MusicTransferManager.Track track : selectedTracks) {
            if (track.uri.equals(uri)) return;
        }
        selectedTracks.add(new MusicTransferManager.Track(uri, name));
    }

    private String queryDisplayName(Uri uri) {
        String name = "track.mp3";
        try (Cursor cursor = getContentResolver().query(
                uri, new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) {
                int index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME);
                if (index >= 0) name = cursor.getString(index);
            }
        } catch (Exception ignored) {
        }
        return name == null ? "track.mp3" : name;
    }

    private String trackNames() {
        StringBuilder builder = new StringBuilder();
        for (MusicTransferManager.Track track : selectedTracks) {
            if (builder.length() > 0) builder.append('\n');
            builder.append("• ").append(track.name);
        }
        return builder.toString();
    }

    private void sendMusic() {
        if (bluetoothSession == null || !bluetoothSession.isReady() || transferManager == null) {
            setTransferStatus("Connect to the watch and wait until it is ready.");
            return;
        }
        if (selectedTracks.isEmpty()) {
            setTransferStatus("Choose at least one MP3 file first.");
            return;
        }

        sendButton.setEnabled(false);
        transferManager.transfer(new ArrayList<>(selectedTracks), new MusicTransferManager.Listener() {
            @Override
            public void onStatus(String message) {
                runOnUiThread(() -> transferStatus.setText("Transfer: " + message));
            }

            @Override
            public void onProgress(int index, int total, int percent, String name) {
                runOnUiThread(() -> transferStatus.setText(
                        "Transfer " + index + "/" + total + " · " + name + " · " + percent + "%"));
            }

            @Override
            public void onComplete(int total) {
                runOnUiThread(() -> {
                    transferStatus.setText("Done. " + total + " MP3 file(s) sent to the watch.");
                    sendButton.setEnabled(true);
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    transferStatus.setText("Transfer failed: " + message);
                    sendButton.setEnabled(true);
                });
            }
        });
    }

    private void cancelTransfer() {
        if (transferManager != null) {
            transferManager.cancel();
            transferStatus.setText("Transfer: cancelled");
            updateControls();
        }
    }

    private boolean hasBluetoothPermission() {
        return Build.VERSION.SDK_INT < 31
                || checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBluetoothPermission() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(
                    new String[]{Manifest.permission.BLUETOOTH_CONNECT},
                    REQUEST_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_PERMISSIONS) return;
        if (grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            connectWatch();
        } else {
            setWatchStatus("Bluetooth permission was denied.");
        }
    }

    private void setWatchStatus(String message) {
        if (watchStatus != null) watchStatus.setText("Watch: " + message);
    }

    private void setTransferStatus(String message) {
        if (transferStatus != null) transferStatus.setText("Transfer: " + message);
    }

    private void updateControls() {
        boolean ready = bluetoothSession != null && bluetoothSession.isReady();
        if (sendButton != null) sendButton.setEnabled(ready && !selectedTracks.isEmpty());
        if (connectButton != null) connectButton.setEnabled(true);
    }

    @Override
    protected void onDestroy() {
        if (transferManager != null) transferManager.cancel();
        if (bluetoothSession != null) bluetoothSession.release();
        super.onDestroy();
    }
}
