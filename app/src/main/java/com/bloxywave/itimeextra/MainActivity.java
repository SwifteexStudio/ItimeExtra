package com.bloxywave.itimeextra;

import android.Manifest;
import android.app.Activity;
import android.bluetooth.BluetoothAdapter;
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
    private TextView diagnostics;
    private Button connectButton;
    private Button sendButton;
    private final List<String> diagnosticLines = new ArrayList<>();

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        buildInterface();
        updateControls();
    }

    private void buildInterface() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setPadding(dp(22), dp(24), dp(22), dp(24));

        TextView title = new TextView(this);
        title.setText("iTime Music");
        title.setTextSize(30);
        title.setGravity(Gravity.CENTER);
        title.setPadding(0, 0, 0, dp(5));

        TextView subtitle = new TextView(this);
        subtitle.setText("Transfer MP3 files to your watch's local music storage");
        subtitle.setTextSize(14);
        subtitle.setGravity(Gravity.CENTER);
        subtitle.setPadding(0, 0, 0, dp(22));

        watchStatus = section("Watch: disconnected");
        selectedStatus = section("No MP3 files selected");
        transferStatus = section("Transfer: idle");
        diagnostics = section("Ready.");

        root.addView(title);
        root.addView(subtitle);
        root.addView(watchStatus);

        connectButton = actionButton("Connect to iTime ITA 4908", v -> connectWatch());
        root.addView(connectButton);
        root.addView(actionButton("Choose MP3 files", v -> chooseMusic()));
        root.addView(selectedStatus);
        sendButton = actionButton("Send MP3s to watch", v -> sendMusic());
        root.addView(sendButton);
        root.addView(actionButton("Cancel transfer", v -> cancelTransfer()));
        root.addView(transferStatus);
        root.addView(actionButton("Disconnect watch", v -> disconnectWatch()));
        root.addView(section("DIAGNOSTICS"));
        root.addView(diagnostics);

        ScrollView scroll = new ScrollView(this);
        scroll.addView(root);
        setContentView(scroll);
    }

    private TextView section(String text) {
        TextView view = new TextView(this);
        view.setText(text);
        view.setTextSize(15);
        view.setPadding(0, dp(12), 0, dp(12));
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
        if (!hasBluetoothPermissions()) {
            requestBluetoothPermissions();
            return;
        }
        BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
        if (adapter == null) {
            setDiagnostic("This phone does not have Bluetooth support.");
            return;
        }
        if (!adapter.isEnabled()) {
            setDiagnostic("Turn on Bluetooth, then tap Connect again.");
            return;
        }

        try {
            if (bluetoothSession == null) {
                bluetoothSession = new BluetoothSession();
                bluetoothSession.initialize(getApplicationContext(), new BluetoothSession.Listener() {
                    @Override
                    public void onStatus(String message) {
                        runOnUiThread(() -> {
                            watchStatus.setText("Watch: " + message);
                            setDiagnostic(message);
                            updateControls();
                        });
                    }

                    @Override
                    public void onReady() {
                        runOnUiThread(() -> {
                            watchStatus.setText("Watch: ready for music transfer");
                            setDiagnostic("Watch system initialized successfully.");
                            updateControls();
                        });
                    }

                    @Override
                    public void onError(String message) {
                        runOnUiThread(() -> {
                            watchStatus.setText("Watch: " + message);
                            setDiagnostic(message);
                            updateControls();
                        });
                    }
                });
                transferManager = new MusicTransferManager(this, bluetoothSession.getWatchManager());
            }
            connectButton.setEnabled(false);
            bluetoothSession.connectSavedWatch(WATCH_ADDRESS);
        } catch (RuntimeException | LinkageError error) {
            connectButton.setEnabled(true);
            setDiagnostic("Bluetooth setup failed: " + error.getClass().getSimpleName()
                    + ": " + error.getMessage());
        }
    }

    private void chooseMusic() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.setType("audio/*");
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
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
        selectedStatus.setText(selectedTracks.isEmpty()
                ? "No MP3 files selected"
                : selectedTracks.size() + " MP3 file(s) selected:\n" + trackNames());
        transferStatus.setText("Transfer: idle");
        updateControls();
    }

    private void addSelectedTrack(Uri uri) {
        if (uri == null) return;
        try {
            getContentResolver().takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (SecurityException ignored) {
        }
        String name = queryDisplayName(uri);
        if (!name.toLowerCase(Locale.ROOT).endsWith(".mp3")) {
            setDiagnostic("Skipped non-MP3 file: " + name);
            return;
        }
        for (MusicTransferManager.Track track : selectedTracks) {
            if (track.uri.equals(uri)) return;
        }
        selectedTracks.add(new MusicTransferManager.Track(uri, name));
    }

    private String queryDisplayName(Uri uri) {
        String name = "track.mp3";
        try (Cursor cursor = getContentResolver().query(uri,
                new String[]{OpenableColumns.DISPLAY_NAME}, null, null, null)) {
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
            setDiagnostic("Connect to the watch and wait until its system is ready first.");
            return;
        }
        if (selectedTracks.isEmpty()) {
            setDiagnostic("Choose at least one MP3 file first.");
            return;
        }
        sendButton.setEnabled(false);
        transferStatus.setText("Transfer: preparing...");
        transferManager.transfer(new ArrayList<>(selectedTracks), new MusicTransferManager.Listener() {
            @Override
            public void onStatus(String message) {
                runOnUiThread(() -> {
                    transferStatus.setText("Transfer: " + message);
                    setDiagnostic(message);
                });
            }

            @Override
            public void onProgress(int index, int total, int percent, String name) {
                runOnUiThread(() -> transferStatus.setText(
                        "Transfer " + index + "/" + total + " · " + name + " · " + percent + "%"));
            }

            @Override
            public void onComplete(int total) {
                runOnUiThread(() -> {
                    transferStatus.setText("Transfer complete. " + total + " MP3 file(s) sent.");
                    setDiagnostic("Jieli confirmed the transfer task(s) finished.");
                    sendButton.setEnabled(true);
                });
            }

            @Override
            public void onError(String message) {
                runOnUiThread(() -> {
                    transferStatus.setText("Transfer failed: " + message);
                    setDiagnostic(message);
                    sendButton.setEnabled(true);
                });
            }
        });
    }

    private void cancelTransfer() {
        if (transferManager != null) {
            transferManager.cancel();
            transferStatus.setText("Transfer: cancelled");
            setDiagnostic("Transfer cancellation requested.");
            sendButton.setEnabled(true);
        }
    }

    private void disconnectWatch() {
        if (bluetoothSession != null) bluetoothSession.disconnect();
    }

    private boolean hasBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            return checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) == PackageManager.PERMISSION_GRANTED
                    && checkSelfPermission(Manifest.permission.BLUETOOTH_SCAN) == PackageManager.PERMISSION_GRANTED;
        }
        return Build.VERSION.SDK_INT < 23
                || checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED;
    }

    private void requestBluetoothPermissions() {
        if (Build.VERSION.SDK_INT >= 31) {
            requestPermissions(new String[]{
                    Manifest.permission.BLUETOOTH_SCAN,
                    Manifest.permission.BLUETOOTH_CONNECT
            }, REQUEST_PERMISSIONS);
        } else if (Build.VERSION.SDK_INT >= 23) {
            requestPermissions(new String[]{Manifest.permission.ACCESS_FINE_LOCATION}, REQUEST_PERMISSIONS);
        }
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_PERMISSIONS) return;
        boolean granted = grantResults.length > 0;
        for (int result : grantResults) granted &= result == PackageManager.PERMISSION_GRANTED;
        if (granted) connectWatch();
        else setDiagnostic("Bluetooth permission was denied.");
    }

    private void setDiagnostic(String message) {
        if (message == null || message.trim().isEmpty()) return;
        String line = new java.text.SimpleDateFormat("HH:mm:ss", Locale.ROOT)
                .format(new java.util.Date()) + "  " + message;
        diagnosticLines.add(line);
        while (diagnosticLines.size() > 40) diagnosticLines.remove(0);
        StringBuilder history = new StringBuilder();
        for (String entry : diagnosticLines) {
            if (history.length() > 0) history.append('\n');
            history.append(entry);
        }
        diagnostics.setText(history.toString());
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
