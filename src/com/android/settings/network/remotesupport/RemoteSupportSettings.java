/*
 * Copyright (C) 2026 The Android Open Source Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.settings.network.remotesupport;

import android.app.settings.SettingsEnums;
import android.content.Context;
import android.graphics.Matrix;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.hardware.Camera;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemProperties;
import android.provider.Settings;
import android.system.Os;
import android.text.InputType;
import android.text.TextUtils;
import android.util.Log;
import android.util.Size;
import android.view.TextureView;
import android.widget.EditText;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.preference.Preference;
import androidx.preference.TwoStatePreference;

import com.android.settings.R;
import com.android.settings.dashboard.DashboardFragment;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Remote support (hardware/radicales/remotesupport): joins a Tailscale tailnet so the device's
 * network adb can be reached from a support machine. The auth key is entered here once and kept in
 * /data/misc/remotesupport; the switch turns adb on and starts tailscaled through
 * persist.sys.remote_support (see remotesupport.rc). Status comes from tailscaled's LocalAPI.
 */
public class RemoteSupportSettings extends DashboardFragment {

    private static final String TAG = "RemoteSupportSettings";

    static final String DIR = "/data/misc/remotesupport";
    static final String CONFIG = DIR + "/config.json";
    static final String SOCKET = DIR + "/tailscaled.sock";
    static final String PROP_ENABLED = "persist.sys.remote_support";

    private static final String KEY_SWITCH = "remote_support_switch";
    private static final String KEY_STATUS = "remote_support_status";
    private static final String KEY_AUTHKEY = "remote_support_authkey";
    private static final String KEY_SCAN = "remote_support_scan";
    private static final String KEY_PREFIX = "tskey-";
    private static final long POLL_MS = 2000;
    /** The last BackendState logged, so the log shows changes only (polled on the executor thread). */
    private volatile String mLastState = "";

    private final Handler mHandler = new Handler(Looper.getMainLooper());
    private final ExecutorService mExecutor = Executors.newSingleThreadExecutor();
    private final Runnable mPoll = this::poll;

    private TwoStatePreference mSwitch;
    private Preference mStatus;
    private Preference mAuthKey;

    @Override
    protected int getPreferenceScreenResId() {
        return R.xml.remote_support_settings;
    }

    @Override
    public int getMetricsCategory() {
        return SettingsEnums.SETTINGS_NETWORK_CATEGORY;
    }

    @Override
    protected String getLogTag() {
        return TAG;
    }

    @Override
    public void onResume() {
        super.onResume();
        mSwitch = findPreference(KEY_SWITCH);
        mStatus = findPreference(KEY_STATUS);
        mAuthKey = findPreference(KEY_AUTHKEY);
        if (mSwitch != null) {
            mSwitch.setOnPreferenceChangeListener((pref, value) -> {
                setEnabled((Boolean) value);
                return true;
            });
        }
        refreshStatic();
        poll();
    }

    @Override
    public void onPause() {
        super.onPause();
        mHandler.removeCallbacks(mPoll);
    }

    @Override
    public void onDestroy() {
        super.onDestroy();
        mExecutor.shutdownNow();
    }

    @Override
    public boolean onPreferenceTreeClick(Preference preference) {
        if (KEY_AUTHKEY.equals(preference.getKey())) {
            showAuthKeyDialog();
            return true;
        }
        if (KEY_SCAN.equals(preference.getKey())) {
            showScanDialog();
            return true;
        }
        return super.onPreferenceTreeClick(preference);
    }

    static boolean hasKey() {
        return new File(CONFIG).length() > 0;
    }

    static boolean isEnabled() {
        return "1".equals(SystemProperties.get(PROP_ENABLED));
    }

    private void refreshStatic() {
        final boolean hasKey = hasKey();
        if (mAuthKey != null) {
            mAuthKey.setSummary(hasKey ? R.string.remote_support_authkey_set
                    : R.string.remote_support_authkey_not_set);
        }
        if (mSwitch != null) {
            mSwitch.setEnabled(hasKey || isEnabled());
            mSwitch.setChecked(isEnabled());
        }
    }

    private void setEnabled(boolean on) {
        if (on) {
            // adb must listen for the support machine to connect.
            Settings.Global.putInt(getContext().getContentResolver(),
                    Settings.Global.ADB_ENABLED, 1);
        }
        SystemProperties.set(PROP_ENABLED, on ? "1" : "0");
        mHandler.postDelayed(this::refreshStatic, 200);
        mHandler.removeCallbacks(mPoll);
        mHandler.postDelayed(mPoll, 500);
    }

    private void showAuthKeyDialog() {
        final Context context = getContext();
        final EditText input = new EditText(context);
        input.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        input.setHint(R.string.remote_support_authkey_hint);
        final int pad = (int) (20 * context.getResources().getDisplayMetrics().density);
        input.setPadding(pad, pad, pad, pad);
        new AlertDialog.Builder(context)
                .setTitle(R.string.remote_support_authkey_title)
                .setView(input)
                .setPositiveButton(R.string.save, (d, w) -> {
                    final String key = input.getText().toString().trim();
                    if (!TextUtils.isEmpty(key)) {
                        writeConfig(context, key);
                    }
                    refreshStatic();
                })
                .setNeutralButton(R.string.remote_support_authkey_clear, (d, w) -> {
                    SystemProperties.set(PROP_ENABLED, "0");
                    new File(CONFIG).delete();
                    refreshStatic();
                })
                .setNegativeButton(android.R.string.cancel, null)
                .show();
    }

    /**
     * Reads the auth key from a QR code. Starts on the front camera (on a kiosk, the face camera: hold
     * the phone up to it); "Switch camera" steps through the others. A camera with a torch, such as a
     * document scanner, scans with it lit, so a printed code can be laid on the glass.
     */
    private void showScanDialog() {
        final Context context = getContext();
        final List<Integer> cameras = scanCameraOrder();
        if (cameras.isEmpty()) {
            Toast.makeText(context, R.string.remote_support_scan_failed, Toast.LENGTH_LONG).show();
            return;
        }
        final float density = context.getResources().getDisplayMetrics().density;
        final int width = (int) (384 * density);
        final int height = (int) (216 * density);
        final TextureView preview = new TextureView(context);
        final android.widget.FrameLayout frame = new android.widget.FrameLayout(context);
        frame.addView(preview, new android.widget.FrameLayout.LayoutParams(width, height,
                android.view.Gravity.CENTER));

        final AlertDialog[] dialog = new AlertDialog[1];
        final RemoteSupportQrCamera[] camera = new RemoteSupportQrCamera[1];
        final int[] index = {0};
        final RemoteSupportQrCamera.ScannerCallback callback =
                new RemoteSupportQrCamera.ScannerCallback() {
            @Override
            public void handleSuccessfulResult(String result) {
                writeConfig(context, result.trim());
                refreshStatic();
                Toast.makeText(context, R.string.remote_support_scan_done, Toast.LENGTH_SHORT)
                        .show();
                if (dialog[0] != null) {
                    dialog[0].dismiss();
                }
            }

            @Override
            public void handleCameraFailure() {
                mHandler.post(() -> Toast.makeText(context, R.string.remote_support_scan_failed,
                        Toast.LENGTH_LONG).show());
            }

            @Override
            public Size getViewSize() {
                return new Size(width, height);
            }

            @Override
            public Rect getFramePosition(Size previewSize, int cameraOrientation) {
                // Decode the whole frame: the code can be anywhere in view.
                return new Rect(0, 0, previewSize.getWidth(), previewSize.getHeight());
            }

            @Override
            public void setTransform(Matrix transform) {
                mHandler.post(() -> preview.setTransform(transform));
            }

            @Override
            public boolean isValid(String qrCode) {
                return qrCode != null && qrCode.trim().startsWith(KEY_PREFIX);
            }
        };
        final Runnable startCamera = () -> {
            if (camera[0] != null) {
                camera[0].stop();
            }
            final SurfaceTexture surface = preview.getSurfaceTexture();
            camera[0] = new RemoteSupportQrCamera(context, cameras.get(index[0]), callback);
            if (surface != null) {
                camera[0].start(surface);
            }
        };
        preview.setSurfaceTextureListener(new TextureView.SurfaceTextureListener() {
            @Override
            public void onSurfaceTextureAvailable(SurfaceTexture surface, int w, int h) {
                startCamera.run();
            }

            @Override
            public void onSurfaceTextureSizeChanged(SurfaceTexture surface, int w, int h) {
            }

            @Override
            public boolean onSurfaceTextureDestroyed(SurfaceTexture surface) {
                if (camera[0] != null) {
                    camera[0].stop();
                }
                return true;
            }

            @Override
            public void onSurfaceTextureUpdated(SurfaceTexture surface) {
            }
        });
        final AlertDialog.Builder builder = new AlertDialog.Builder(context)
                .setTitle(R.string.remote_support_scan_title)
                .setMessage(R.string.remote_support_scan_message)
                .setView(frame)
                .setNegativeButton(android.R.string.cancel, null)
                .setOnDismissListener(d -> {
                    if (camera[0] != null) {
                        camera[0].stop();
                    }
                });
        if (cameras.size() > 1) {
            builder.setNeutralButton(R.string.remote_support_scan_switch, null);
        }
        dialog[0] = builder.show();
        if (cameras.size() > 1) {
            // Set here so the button doesn't close the dialog.
            dialog[0].getButton(AlertDialog.BUTTON_NEUTRAL).setOnClickListener(v -> {
                index[0] = (index[0] + 1) % cameras.size();
                startCamera.run();
            });
        }
    }

    /** Camera API indices, front-facing first, then back, then the rest. */
    private static List<Integer> scanCameraOrder() {
        final List<Integer> front = new ArrayList<>();
        final List<Integer> back = new ArrayList<>();
        final List<Integer> other = new ArrayList<>();
        final Camera.CameraInfo info = new Camera.CameraInfo();
        final int count = Camera.getNumberOfCameras();
        for (int i = 0; i < count; i++) {
            try {
                Camera.getCameraInfo(i, info);
            } catch (RuntimeException e) {
                continue;
            }
            if (info.facing == Camera.CameraInfo.CAMERA_FACING_FRONT) {
                front.add(i);
            } else if (info.facing == Camera.CameraInfo.CAMERA_FACING_BACK) {
                back.add(i);
            } else {
                other.add(i);
            }
        }
        front.addAll(back);
        front.addAll(other);
        return front;
    }

    /** Writes tailscaled's config file: the auth key and this device's name, readable by system only. */
    private static void writeConfig(Context context, String key) {
        String name = Settings.Global.getString(context.getContentResolver(),
                Settings.Global.DEVICE_NAME);
        if (TextUtils.isEmpty(name)) {
            name = "device";
        }
        try {
            final JSONObject cfg = new JSONObject()
                    .put("version", "alpha0")
                    .put("authKey", key)
                    .put("hostname", name)
                    .put("enabled", true)
                    .put("acceptDNS", false)
                    .put("acceptRoutes", false);
            final File tmp = new File(CONFIG + ".tmp");
            try (FileOutputStream out = new FileOutputStream(tmp)) {
                out.write(cfg.toString().getBytes(StandardCharsets.UTF_8));
            }
            Os.chmod(tmp.getPath(), 0600);
            if (!tmp.renameTo(new File(CONFIG))) {
                Log.w(TAG, "could not save the config");
            }
        } catch (Exception e) {
            Log.w(TAG, "could not save the config", e);
        }
    }

    private void poll() {
        if (!isResumed()) {
            return;
        }
        final boolean enabled = isEnabled();
        mExecutor.execute(() -> {
            final String text = statusText(enabled);
            mHandler.post(() -> {
                if (mStatus != null) {
                    mStatus.setSummary(text);
                }
                refreshStatic();
            });
        });
        mHandler.postDelayed(mPoll, POLL_MS);
    }

    private String statusText(boolean enabled) {
        final Context context = getContext();
        if (context == null) {
            return "";
        }
        if (!enabled) {
            return context.getString(R.string.remote_support_status_off);
        }
        final JSONObject status = localApi("/localapi/v0/status");
        if (status == null) {
            return context.getString(R.string.remote_support_status_starting);
        }
        final String state = status.optString("BackendState");
        final JSONObject self = status.optJSONObject("Self");
        final JSONArray selfIps = self != null ? self.optJSONArray("TailscaleIPs") : null;
        final boolean hasIp = selfIps != null && selfIps.length() > 0;
        final boolean online = self != null && self.optBoolean("Online", true);
        if (!state.equals(mLastState)) {
            mLastState = state;
            Log.i(TAG, "tailscaled state " + state + ", tailnet address " + hasIp + ", online " + online);
        }
        // In userspace networking tailscaled can stay "Starting" while it is on the tailnet and
        // reachable: count it as connected once it has a tailnet address, unless it says it is offline.
        if ("Running".equals(state) || ("Starting".equals(state) && hasIp && online)) {
            String host = self != null ? self.optString("DNSName") : "";
            if (host.endsWith(".")) {
                host = host.substring(0, host.length() - 1);
            }
            final String ip = hasIp ? selfIps.optString(0) : "";
            return context.getString(R.string.remote_support_status_connected, host, ip);
        }
        if ("NeedsLogin".equals(state) || "NeedsMachineAuth".equals(state)) {
            return context.getString(R.string.remote_support_status_needs_login);
        }
        return context.getString(R.string.remote_support_status_starting);
    }

    /** GET on tailscaled's LocalAPI over its unix socket; null when it isn't answering. */
    private static JSONObject localApi(String path) {
        try (LocalSocket socket = new LocalSocket()) {
            socket.connect(new LocalSocketAddress(SOCKET, LocalSocketAddress.Namespace.FILESYSTEM));
            socket.setSoTimeout(1500);
            final OutputStream out = socket.getOutputStream();
            out.write(("GET " + path + " HTTP/1.0\r\nHost: local-tailscaled.sock\r\n"
                    + "Sec-Tailscale: localapi\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.US_ASCII));
            out.flush();
            final InputStream in = socket.getInputStream();
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();
            final byte[] chunk = new byte[8192];
            int n;
            while ((n = in.read(chunk)) > 0) {
                buf.write(chunk, 0, n);
            }
            final String resp = buf.toString(StandardCharsets.UTF_8.name());
            final int body = resp.indexOf("\r\n\r\n");
            if (!resp.startsWith("HTTP/1.") || !resp.contains(" 200 ") || body < 0) {
                final int eol = resp.indexOf("\r\n");
                Log.w(TAG, "LocalAPI " + path + ": " + (eol > 0 ? resp.substring(0, eol)
                        : "no response (" + resp.length() + " bytes)"));
                return null;
            }
            return new JSONObject(resp.substring(body + 4));
        } catch (Exception e) {
            Log.w(TAG, "LocalAPI " + path + ": " + e);
            return null;
        }
    }
}
