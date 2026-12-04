package com.vidaaremote.app;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.net.ConnectivityManager;
import android.net.LinkAddress;
import android.net.LinkProperties;
import android.net.Network;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.InputFilter;
import android.text.InputType;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.security.cert.CertificateFactory;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class MainActivity extends Activity implements VidaaClient.Callback {

    private static final int PICK_CERT = 1;
    private static final int PICK_KEY = 2;

    private static final String P_IP = "tv_ip";
    private static final String P_TV_MAC = "tv_mac";
    private static final String P_DEVICE_ID = "device_id";
    private static final String P_MODE = "auth_mode";
    private static final String P_CERT = "client_cert";
    private static final String P_KEY = "client_key";

    private static final Set<String> REPEATING = new HashSet<>();
    static {
        Collections.addAll(REPEATING, "KEY_UP", "KEY_DOWN", "KEY_LEFT", "KEY_RIGHT",
                "KEY_VOLUMEUP", "KEY_VOLUMEDOWN", "KEY_CHANNELUP", "KEY_CHANNELDOWN");
    }

    private final Handler ui = new Handler(Looper.getMainLooper());
    private SharedPreferences prefs;
    private VidaaClient client;

    private TextView statusText;
    private View statusDot;
    private AlertDialog pinDialog;
    private AlertDialog settingsDialog;
    private TextView settingsCertLabel;
    private EditText settingsIp;
    private boolean paired;
    private int wakeRetries;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);
        prefs = getSharedPreferences("remote", MODE_PRIVATE);
        if (!prefs.contains(P_DEVICE_ID)) prefs.edit().putString(P_DEVICE_ID, randomDeviceId()).apply();

        statusText = findViewById(R.id.status);
        statusDot = findViewById(R.id.statusDot);
        client = new VidaaClient(this);

        wireKeys(findViewById(android.R.id.content));
        findViewById(R.id.btnSettings).setOnClickListener(v -> showSettings());
        findViewById(R.id.statusBox).setOnClickListener(v -> connect());
        findViewById(R.id.btnPower).setOnClickListener(v -> {
            haptic(v);
            onPower();
        });
        findViewById(R.id.btnNumbers).setOnClickListener(v -> {
            View pad = findViewById(R.id.numberPad);
            pad.setVisibility(pad.getVisibility() == View.VISIBLE ? View.GONE : View.VISIBLE);
        });

        if (TextUtils.isEmpty(prefs.getString(P_IP, ""))) {
            ui.post(this::showSettings);
        }
    }

    @Override
    protected void onStart() {
        super.onStart();
        if (!TextUtils.isEmpty(prefs.getString(P_IP, ""))) connect();
    }

    @Override
    protected void onStop() {
        super.onStop();
        client.disconnect();
    }

    @Override
    protected void onDestroy() {
        super.onDestroy();
        client.shutdown();
    }

    // ------------------------------------------------------------ keys

    private void wireKeys(View root) {
        Object tag = root.getTag();
        if (tag instanceof String && ((String) tag).startsWith("KEY_")) {
            attachKey(root, (String) tag);
        }
        if (root instanceof ViewGroup) {
            ViewGroup g = (ViewGroup) root;
            for (int i = 0; i < g.getChildCount(); i++) wireKeys(g.getChildAt(i));
        }
    }

    private void attachKey(View v, String key) {
        v.setClickable(true);
        v.setOnClickListener(x -> { /* handled on touch; kept for accessibility */ });
        final boolean repeat = REPEATING.contains(key);
        final Runnable[] repeater = new Runnable[1];
        v.setOnTouchListener((view, e) -> {
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN:
                    view.setPressed(true);
                    haptic(view);
                    press(key);
                    if (repeat) {
                        repeater[0] = new Runnable() {
                            @Override public void run() {
                                press(key);
                                ui.postDelayed(this, 140);
                            }
                        };
                        ui.postDelayed(repeater[0], 450);
                    }
                    return true;
                case MotionEvent.ACTION_UP:
                    view.performClick();
                    // fall through
                case MotionEvent.ACTION_CANCEL:
                    view.setPressed(false);
                    if (repeater[0] != null) ui.removeCallbacks(repeater[0]);
                    repeater[0] = null;
                    return true;
            }
            return false;
        });
    }

    private void press(String key) {
        if (client.isConnected()) {
            client.sendKey(key);
        } else {
            toast("Not connected — reconnecting…");
            connect();
        }
    }

    private void onPower() {
        if (client.isConnected()) {
            client.sendKey("KEY_POWER");
            return;
        }
        String mac = prefs.getString(P_TV_MAC, "");
        String ip = prefs.getString(P_IP, "");
        if (TextUtils.isEmpty(mac)) {
            toast("TV seems off. Add the TV's MAC address in Settings to switch it on from the phone.");
            connect();
            return;
        }
        setStatus("Waking the TV…", false);
        new Thread(() -> {
            try {
                VidaaClient.wakeOnLan(mac, ip);
                wakeRetries = 4;
                ui.postDelayed(this::connect, 5000);
            } catch (IOException e) {
                ui.post(() -> setStatus("Wake-on-LAN failed: " + e.getMessage(), false));
            }
        }).start();
    }

    private void haptic(View v) {
        v.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY);
    }

    // ------------------------------------------------------------ connection

    private void connect() {
        if (client.isConnecting()) return;
        VidaaAuth.Mode mode = null;
        String saved = prefs.getString(P_MODE, null);
        if (saved != null) {
            try { mode = VidaaAuth.Mode.valueOf(saved); } catch (IllegalArgumentException ignored) { }
        }
        paired = false;
        client.connect(prefs.getString(P_IP, ""), prefs.getString(P_DEVICE_ID, ""),
                certPem(), keyPem(), mode);
    }

    private String certPem() {
        String s = prefs.getString(P_CERT, null);
        return s != null ? s : readAsset("client_cert.pem");
    }

    private String keyPem() {
        String s = prefs.getString(P_KEY, null);
        return s != null ? s : readAsset("client_key.pem");
    }

    private String readAsset(String name) {
        try (InputStream in = getAssets().open(name)) {
            return readAll(in);
        } catch (IOException e) {
            return null;
        }
    }

    private void setStatus(String text, boolean ok) {
        statusText.setText(text);
        statusDot.setBackgroundTintList(ColorStateList.valueOf(
                ok ? getColor(R.color.accent) : getColor(R.color.text_dim)));
    }

    @Override
    public void onStatus(String message) {
        ui.post(() -> setStatus(message, false));
    }

    @Override
    public void onConnected(VidaaAuth.Mode mode) {
        prefs.edit().putString(P_MODE, mode.name()).apply();
        wakeRetries = 0;
        // Some firmware never answers the connect handshake; keys still work.
        ui.postDelayed(() -> {
            if (client.isConnected() && !paired && (pinDialog == null || !pinDialog.isShowing())) {
                setStatus("Connected", true);
            }
        }, 4000);
    }

    @Override
    public void onPinRequested() {
        ui.post(this::showPinDialog);
    }

    @Override
    public void onPinDialogClosed() {
        ui.post(() -> {
            if (pinDialog != null && pinDialog.isShowing() && paired) pinDialog.dismiss();
        });
    }

    @Override
    public void onPaired() {
        ui.post(() -> {
            paired = true;
            if (pinDialog != null && pinDialog.isShowing()) pinDialog.dismiss();
            setStatus("Connected", true);
        });
    }

    @Override
    public void onDisconnected(String reason) {
        ui.post(() -> {
            if (wakeRetries > 0) {
                wakeRetries--;
                setStatus("Waiting for the TV to start…", false);
                ui.postDelayed(this::connect, 3000);
                return;
            }
            setStatus(reason + "\nTap here to retry.", false);
        });
    }

    // ------------------------------------------------------------ PIN pairing

    private void showPinDialog() {
        if (pinDialog != null && pinDialog.isShowing()) return;
        EditText pin = new EditText(this);
        pin.setInputType(InputType.TYPE_CLASS_NUMBER);
        pin.setFilters(new InputFilter[]{new InputFilter.LengthFilter(4)});
        pin.setGravity(Gravity.CENTER);
        pin.setTextSize(28);
        pin.setLetterSpacing(0.5f);
        pin.setHint("0000");

        pinDialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("Enter the code on your TV")
                .setMessage("A 4-digit code is showing on the TV screen.")
                .setView(pad(pin))
                .setPositiveButton("Pair", (d, w) -> client.submitPin(pin.getText().toString()))
                .setNegativeButton("Cancel", null)
                .create();
        pin.addTextChangedListener(new SimpleWatcher(s -> {
            if (s.length() == 4) {
                client.submitPin(s);
                pinDialog.dismiss();
            }
        }));
        pinDialog.show();
        pin.requestFocus();
    }

    // ------------------------------------------------------------ settings

    private void showSettings() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);

        settingsIp = field(box, "TV IP address", "e.g. 192.168.1.50", prefs.getString(P_IP, ""),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        Button find = button(box, "Find my TV on Wi-Fi");
        find.setOnClickListener(v -> scanForTv(find));

        EditText mac = field(box, "TV MAC address (optional, for power on)",
                "TV Settings → Network → Network information",
                prefs.getString(P_TV_MAC, ""), InputType.TYPE_CLASS_TEXT);

        label(box, "Client certificate (needed by most 2020+ VIDAA TVs)");
        settingsCertLabel = new TextView(this);
        settingsCertLabel.setTextColor(getColor(R.color.text_dim));
        box.addView(settingsCertLabel);
        refreshCertLabel();
        LinearLayout row = new LinearLayout(this);
        box.addView(row);
        Button bc = button(row, "Load certificate");
        bc.setOnClickListener(v -> pickFile(PICK_CERT));
        Button bk = button(row, "Load key");
        bk.setOnClickListener(v -> pickFile(PICK_KEY));
        Button clear = button(box, "Forget pairing & certificates");
        clear.setOnClickListener(v -> {
            prefs.edit().remove(P_CERT).remove(P_KEY).remove(P_MODE)
                    .putString(P_DEVICE_ID, randomDeviceId()).apply();
            refreshCertLabel();
            toast("Cleared. The TV will ask for a new code.");
        });

        TextView id = new TextView(this);
        id.setText("This phone's remote ID: " + prefs.getString(P_DEVICE_ID, ""));
        id.setTextColor(getColor(R.color.text_dim));
        id.setTextSize(11);
        id.setPadding(0, dp(14), 0, 0);
        box.addView(id);

        ScrollView sv = new ScrollView(this);
        sv.addView(pad(box));

        settingsDialog = new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                .setTitle("TV settings")
                .setView(sv)
                .setPositiveButton("Save & connect", (d, w) -> {
                    prefs.edit()
                            .putString(P_IP, settingsIp.getText().toString().trim())
                            .putString(P_TV_MAC, mac.getText().toString().trim())
                            .apply();
                    connect();
                })
                .setNegativeButton("Close", null)
                .create();
        settingsDialog.show();
    }

    private void refreshCertLabel() {
        if (settingsCertLabel == null) return;
        boolean c = !TextUtils.isEmpty(certPem());
        boolean k = !TextUtils.isEmpty(keyPem());
        settingsCertLabel.setText("Certificate: " + (c ? "loaded ✓" : "not set")
                + "    Key: " + (k ? "loaded ✓" : "not set"));
    }

    private void pickFile(int request) {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, request);
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        try (InputStream in = getContentResolver().openInputStream(uri)) {
            String text = readAll(in);
            if (requestCode == PICK_CERT) {
                if (CertificateFactory.getInstance("X.509").generateCertificates(
                        new java.io.ByteArrayInputStream(text.getBytes(StandardCharsets.US_ASCII))).isEmpty()) {
                    throw new IllegalArgumentException("No certificate in that file");
                }
                prefs.edit().putString(P_CERT, text).remove(P_MODE).apply();
                toast("Certificate loaded");
            } else if (requestCode == PICK_KEY) {
                TlsFactory.parsePrivateKey(text);
                prefs.edit().putString(P_KEY, text).remove(P_MODE).apply();
                toast("Key loaded");
            }
        } catch (Exception e) {
            toast("Couldn't use that file: " + e.getMessage());
        }
        refreshCertLabel();
    }

    // ------------------------------------------------------------ TV finder

    private void scanForTv(Button button) {
        String base = localSubnetPrefix();
        if (base == null) {
            toast("Connect the phone to Wi-Fi first");
            return;
        }
        button.setEnabled(false);
        button.setText("Searching " + base + "x …");
        new Thread(() -> {
            ExecutorService pool = Executors.newFixedThreadPool(48);
            List<Future<String>> jobs = new ArrayList<>();
            for (int i = 1; i < 255; i++) {
                final String host = base + i;
                jobs.add(pool.submit(() -> {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(host, VidaaClient.PORT), 1200);
                        return host;
                    } catch (IOException e) {
                        return null;
                    }
                }));
            }
            List<String> found = new ArrayList<>();
            for (Future<String> f : jobs) {
                try {
                    String h = f.get(8, TimeUnit.SECONDS);
                    if (h != null) found.add(h);
                } catch (Exception ignored) { }
            }
            pool.shutdownNow();
            ui.post(() -> {
                button.setEnabled(true);
                button.setText("Find my TV on Wi-Fi");
                if (found.isEmpty()) {
                    toast("No VIDAA TV found. Make sure the TV is on and on the same Wi-Fi.");
                } else if (found.size() == 1) {
                    settingsIp.setText(found.get(0));
                    toast("Found TV at " + found.get(0));
                } else {
                    String[] items = found.toArray(new String[0]);
                    new AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
                            .setTitle("Pick your TV")
                            .setItems(items, (d, w) -> settingsIp.setText(items[w]))
                            .show();
                }
            });
        }).start();
    }

    private String localSubnetPrefix() {
        // Use the Wi-Fi network specifically: with a VPN on, the "active" network is the VPN.
        ConnectivityManager cm = getSystemService(ConnectivityManager.class);
        for (Network n : cm.getAllNetworks()) {
            android.net.NetworkCapabilities caps = cm.getNetworkCapabilities(n);
            if (caps == null || !caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI)) continue;
            LinkProperties lp = cm.getLinkProperties(n);
            if (lp == null) continue;
            for (LinkAddress la : lp.getLinkAddresses()) {
                if (la.getAddress() instanceof Inet4Address) {
                    String ip = la.getAddress().getHostAddress();
                    return ip.substring(0, ip.lastIndexOf('.') + 1);
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------ helpers

    private static String randomDeviceId() {
        byte[] b = new byte[6];
        new SecureRandom().nextBytes(b);
        b[0] = (byte) ((b[0] & 0xFC) | 0x02); // locally administered, unicast
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < 6; i++) {
            if (i > 0) sb.append(':');
            sb.append(String.format("%02x", b[i]));
        }
        return sb.toString();
    }

    private static String readAll(InputStream in) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        return o.toString("UTF-8");
    }

    private EditText field(LinearLayout parent, String label, String hint, String value, int type) {
        label(parent, label);
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        e.setInputType(type);
        e.setSingleLine(true);
        parent.addView(e);
        return e;
    }

    private void label(LinearLayout parent, String text) {
        TextView t = new TextView(this);
        t.setText(text);
        t.setTextColor(Color.WHITE);
        t.setPadding(0, dp(14), 0, dp(2));
        parent.addView(t);
    }

    private Button button(LinearLayout parent, String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setAllCaps(false);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1);
        if (parent.getOrientation() == LinearLayout.VERTICAL) {
            lp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        }
        parent.addView(b, lp);
        return b;
    }

    private View pad(View v) {
        LinearLayout wrap = new LinearLayout(this);
        wrap.setPadding(dp(22), dp(8), dp(22), dp(8));
        wrap.addView(v, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        return wrap;
    }

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String s) {
        Toast.makeText(this, s, Toast.LENGTH_LONG).show();
    }
}
