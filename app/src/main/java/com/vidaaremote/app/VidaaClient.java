package com.vidaaremote.app;

import java.io.IOException;
import java.net.ConnectException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.NoRouteToHostException;
import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Pattern;

import javax.net.SocketFactory;
import javax.net.ssl.SSLException;

/**
 * Talks to a Hisense VIDAA TV: connect, pair with the on-screen PIN, send keys.
 * All network work runs on one background thread; callbacks arrive on that thread.
 */
public class VidaaClient {

    public static final int PORT = 36669;

    public interface Callback {
        void onStatus(String message);
        void onConnected(VidaaAuth.Mode mode);
        void onPinRequested();
        void onPinDialogClosed();
        void onPaired();
        void onDisconnected(String reason);
    }

    private static final Pattern CONNECTED_OK = Pattern.compile("\"connect_result\"\\s*:\\s*1");

    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private final Callback callback;
    private volatile MqttLite mqtt;
    private volatile VidaaAuth.Credentials creds;
    private volatile boolean connecting;
    private volatile boolean pinSubmitted;

    public VidaaClient(Callback callback) {
        this.callback = callback;
    }

    public boolean isConnected() {
        MqttLite m = mqtt;
        return m != null && m.isConnected();
    }

    public boolean isConnecting() {
        return connecting;
    }

    public void connect(String host, String deviceId, String certPem, String keyPem,
                        VidaaAuth.Mode preferred) {
        if (connecting) return;
        connecting = true;
        worker.execute(() -> {
            try {
                doConnect(host, deviceId, certPem, keyPem, preferred);
            } finally {
                connecting = false;
            }
        });
    }

    private void doConnect(String host, String deviceId, String certPem, String keyPem,
                           VidaaAuth.Mode preferred) {
        closeQuietly();
        pinSubmitted = false;
        if (host == null || host.trim().isEmpty()) {
            callback.onDisconnected("Set your TV's IP address in Settings");
            return;
        }
        host = host.trim();
        callback.onStatus("Connecting to " + host + "…");

        SocketFactory tls;
        try {
            tls = TlsFactory.create(certPem, keyPem);
        } catch (Exception e) {
            callback.onDisconnected("Certificate problem: " + e.getMessage());
            return;
        }

        List<VidaaAuth.Mode> order = new ArrayList<>();
        if (preferred != null) order.add(preferred);
        for (VidaaAuth.Mode m : VidaaAuth.Mode.values()) if (!order.contains(m)) order.add(m);

        String lastError = null;
        boolean tlsFailed = false;
        for (VidaaAuth.Mode mode : order) {
            List<SocketFactory> factories = new ArrayList<>();
            factories.add(tls);
            if (mode == VidaaAuth.Mode.STATIC) factories.add(SocketFactory.getDefault()); // very old TVs: no TLS
            for (SocketFactory factory : factories) {
                VidaaAuth.Credentials c = VidaaAuth.generate(mode, deviceId, System.currentTimeMillis() / 1000);
                MqttLite m = new MqttLite();
                try {
                    m.connect(factory, host, PORT, c.clientId, c.username, c.password, 30, 6000, listener);
                    mqtt = m;
                    creds = c;
                    afterConnect(mode);
                    return;
                } catch (MqttLite.ConnectRefused e) {
                    lastError = "TV rejected login (code " + e.code + ")";
                } catch (SSLException e) {
                    tlsFailed = true;
                    lastError = "Secure connection failed: " + e.getMessage();
                } catch (ConnectException | NoRouteToHostException e) {
                    callback.onDisconnected("Can't reach the TV at " + host
                            + ". Is it switched on and on the same Wi-Fi?");
                    return;
                } catch (SocketTimeoutException e) {
                    lastError = "TV did not answer in time";
                } catch (IOException e) {
                    lastError = e.getMessage();
                }
            }
        }
        StringBuilder msg = new StringBuilder("Could not log in to the TV. ").append(lastError == null ? "" : lastError);
        if (tlsFailed && (certPem == null || certPem.trim().isEmpty())) {
            msg.append("\nThis TV probably needs the client certificate — add it in Settings.");
        } else {
            msg.append("\nCheck the TV's date & time are correct (Settings → System → Time).");
        }
        callback.onDisconnected(msg.toString());
    }

    private void afterConnect(VidaaAuth.Mode mode) {
        try {
            String id = creds.clientId;
            mqtt.subscribe("/remoteapp/mobile/" + id + "/#");
            mqtt.subscribe("/remoteapp/mobile/broadcast/#");
            callback.onConnected(mode);
            if (mode == VidaaAuth.Mode.STATIC) {
                callback.onPaired();
            } else {
                mqtt.publish("/remoteapp/tv/ui_service/" + id + "/actions/vidaa_app_connect",
                        "{\"app_version\":2,\"connect_result\":0,\"device_type\":\"Mobile App\"}");
                callback.onStatus("Connected — waiting for the TV…");
            }
        } catch (IOException e) {
            closeQuietly();
            callback.onDisconnected("Connection dropped: " + e.getMessage());
        }
    }

    private final MqttLite.Listener listener = new MqttLite.Listener() {
        @Override
        public void onMessage(String topic, String payload) {
            if (topic.endsWith("/ui_service/data/authentication")) {
                callback.onPinRequested();
            } else if (topic.endsWith("/authenticationcodeclose")) {
                // Older firmware authorises straight after the PIN without issuing a token
                if (pinSubmitted) callback.onPaired();
                callback.onPinDialogClosed();
            } else if (topic.endsWith("/tokenissuance")) {
                callback.onPaired();
            } else if (topic.endsWith("/vidaa_app_connect") && CONNECTED_OK.matcher(payload).find()) {
                callback.onPaired();
            }
        }

        @Override
        public void onConnectionLost(Exception cause) {
            callback.onDisconnected("Disconnected: " + cause.getMessage());
        }
    };

    public void submitPin(String pin) {
        worker.execute(() -> {
            try {
                requireConnected();
                pinSubmitted = true;
                mqtt.publish("/remoteapp/tv/ui_service/" + creds.clientId + "/actions/authenticationcode",
                        "{\"authNum\":\"" + pin.replaceAll("[^0-9]", "") + "\"}");
                callback.onStatus("Checking code…");
            } catch (IOException e) {
                callback.onDisconnected(e.getMessage());
            }
        });
    }

    public void sendKey(String key) {
        worker.execute(() -> {
            try {
                requireConnected();
                mqtt.publish("/remoteapp/tv/remote_service/" + creds.clientId + "/actions/sendkey", key);
            } catch (IOException e) {
                callback.onDisconnected(e.getMessage());
            }
        });
    }

    private void requireConnected() throws IOException {
        if (!isConnected() || creds == null) throw new IOException("Not connected to the TV");
    }

    public void disconnect() {
        worker.execute(this::closeQuietly);
    }

    public void shutdown() {
        worker.execute(this::closeQuietly);
        worker.shutdown();
    }

    private void closeQuietly() {
        MqttLite m = mqtt;
        mqtt = null;
        if (m != null) m.disconnect();
    }

    /** Wake-on-LAN magic packet, used to switch the TV on when it's in standby. */
    public static void wakeOnLan(String mac, String host) throws IOException {
        String hex = mac.replaceAll("[^0-9A-Fa-f]", "");
        if (hex.length() != 12) throw new IOException("TV MAC address looks wrong");
        byte[] macBytes = new byte[6];
        for (int i = 0; i < 6; i++) macBytes[i] = (byte) Integer.parseInt(hex.substring(i * 2, i * 2 + 2), 16);
        byte[] pkt = new byte[6 + 16 * 6];
        for (int i = 0; i < 6; i++) pkt[i] = (byte) 0xFF;
        for (int i = 6; i < pkt.length; i += 6) System.arraycopy(macBytes, 0, pkt, i, 6);
        try (DatagramSocket s = new DatagramSocket()) {
            s.setBroadcast(true);
            List<InetAddress> targets = new ArrayList<>();
            targets.add(InetAddress.getByName("255.255.255.255"));
            if (host != null && host.matches("\\d+\\.\\d+\\.\\d+\\.\\d+")) {
                targets.add(InetAddress.getByName(host.substring(0, host.lastIndexOf('.')) + ".255"));
                targets.add(InetAddress.getByName(host));
            }
            for (int round = 0; round < 3; round++) {
                for (InetAddress a : targets) {
                    for (int port : new int[]{9, 7}) {
                        try { s.send(new DatagramPacket(pkt, pkt.length, a, port)); } catch (IOException ignored) { }
                    }
                }
            }
        }
    }
}
