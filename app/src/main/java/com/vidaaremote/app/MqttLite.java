package com.vidaaremote.app;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;

import javax.net.SocketFactory;
import javax.net.ssl.SSLSocket;

/**
 * Minimal MQTT 3.1.1 client (QoS 0/1 receive, QoS 0 publish).
 * Just enough to talk to the broker that runs inside a Hisense VIDAA TV.
 */
public class MqttLite {

    public interface Listener {
        void onMessage(String topic, String payload);
        void onConnectionLost(Exception cause);
    }

    /** Thrown when the broker answers CONNECT with a non-zero return code. */
    public static class ConnectRefused extends IOException {
        public final int code;
        ConnectRefused(int code) {
            super("Broker refused connection (code " + code + ")");
            this.code = code;
        }
    }

    private Socket socket;
    private DataInputStream in;
    private OutputStream out;
    private volatile boolean running;
    private Thread readerThread;
    private Thread pingThread;
    private int packetId = 1;
    private final Object writeLock = new Object();

    public void connect(SocketFactory factory, String host, int port, String clientId,
                        String username, String password, int keepAliveSec,
                        int timeoutMs, Listener listener) throws IOException {
        Socket s = factory.createSocket();
        s.connect(new InetSocketAddress(host, port), timeoutMs);
        s.setSoTimeout(timeoutMs);
        s.setTcpNoDelay(true);
        if (s instanceof SSLSocket) ((SSLSocket) s).startHandshake();
        socket = s;
        in = new DataInputStream(s.getInputStream());
        out = s.getOutputStream();

        // ---- CONNECT ----
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeString(body, "MQTT");
        body.write(4); // protocol level 3.1.1
        int flags = 0x02; // clean session
        if (username != null) flags |= 0x80;
        if (password != null) flags |= 0x40;
        body.write(flags);
        body.write((keepAliveSec >> 8) & 0xFF);
        body.write(keepAliveSec & 0xFF);
        writeString(body, clientId);
        if (username != null) writeString(body, username);
        if (password != null) writeString(body, password);
        sendPacket(0x10, body.toByteArray());

        // ---- CONNACK ----
        int header = in.readUnsignedByte();
        int len = readRemainingLength();
        byte[] ack = new byte[len];
        in.readFully(ack);
        if ((header & 0xF0) != 0x20 || len < 2) {
            close();
            throw new IOException("Unexpected reply from TV (not an MQTT CONNACK)");
        }
        int rc = ack[1] & 0xFF;
        if (rc != 0) {
            close();
            throw new ConnectRefused(rc);
        }

        s.setSoTimeout(0);
        running = true;
        readerThread = new Thread(() -> readLoop(listener), "mqtt-reader");
        readerThread.setDaemon(true);
        readerThread.start();

        final long pingEveryMs = Math.max(5, keepAliveSec * 2 / 3) * 1000L;
        pingThread = new Thread(() -> {
            while (running) {
                try {
                    Thread.sleep(pingEveryMs);
                    if (running) sendPacket(0xC0, new byte[0]);
                } catch (InterruptedException e) {
                    return;
                } catch (IOException e) {
                    // reader thread will report the loss
                    return;
                }
            }
        }, "mqtt-ping");
        pingThread.setDaemon(true);
        pingThread.start();
    }

    public boolean isConnected() {
        return running && socket != null && !socket.isClosed();
    }

    public void subscribe(String topic) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        int id = nextId();
        body.write((id >> 8) & 0xFF);
        body.write(id & 0xFF);
        writeString(body, topic);
        body.write(0); // QoS 0
        sendPacket(0x82, body.toByteArray());
    }

    public void publish(String topic, String payload) throws IOException {
        ByteArrayOutputStream body = new ByteArrayOutputStream();
        writeString(body, topic);
        byte[] p = payload == null ? new byte[0] : payload.getBytes(StandardCharsets.UTF_8);
        body.write(p, 0, p.length);
        sendPacket(0x30, body.toByteArray());
    }

    public void disconnect() {
        if (running) {
            try { sendPacket(0xE0, new byte[0]); } catch (IOException ignored) { }
        }
        close();
    }

    private void close() {
        running = false;
        if (pingThread != null) pingThread.interrupt();
        try { if (socket != null) socket.close(); } catch (IOException ignored) { }
    }

    private void readLoop(Listener listener) {
        try {
            while (running) {
                int header = in.readUnsignedByte();
                int len = readRemainingLength();
                byte[] data = new byte[len];
                in.readFully(data);
                int type = header >> 4;
                if (type == 3) { // PUBLISH
                    int qos = (header >> 1) & 0x03;
                    int tlen = ((data[0] & 0xFF) << 8) | (data[1] & 0xFF);
                    String topic = new String(data, 2, tlen, StandardCharsets.UTF_8);
                    int pos = 2 + tlen;
                    if (qos > 0) {
                        int id = ((data[pos] & 0xFF) << 8) | (data[pos + 1] & 0xFF);
                        pos += 2;
                        if (qos == 1) sendPacket(0x40, new byte[]{(byte) (id >> 8), (byte) id});
                        else if (qos == 2) sendPacket(0x50, new byte[]{(byte) (id >> 8), (byte) id});
                    }
                    String payload = new String(data, pos, len - pos, StandardCharsets.UTF_8);
                    try {
                        listener.onMessage(topic, payload);
                    } catch (RuntimeException ignored) { }
                } else if (type == 6) { // PUBREL (QoS 2 flow)
                    sendPacket(0x70, new byte[]{data[0], data[1]});
                }
                // SUBACK, PINGRESP, PUBACK etc. need no action
            }
        } catch (IOException e) {
            boolean wasRunning = running;
            close();
            if (wasRunning) listener.onConnectionLost(e instanceof EOFException
                    ? new IOException("TV closed the connection") : e);
        }
    }

    private int readRemainingLength() throws IOException {
        int multiplier = 1, value = 0, b;
        do {
            b = in.readUnsignedByte();
            value += (b & 0x7F) * multiplier;
            multiplier *= 128;
            if (multiplier > 128 * 128 * 128 * 128) throw new IOException("Bad packet length");
        } while ((b & 0x80) != 0);
        return value;
    }

    private void sendPacket(int header, byte[] body) throws IOException {
        ByteArrayOutputStream pkt = new ByteArrayOutputStream(body.length + 5);
        pkt.write(header);
        int len = body.length;
        do {
            int digit = len % 128;
            len /= 128;
            if (len > 0) digit |= 0x80;
            pkt.write(digit);
        } while (len > 0);
        pkt.write(body, 0, body.length);
        synchronized (writeLock) {
            if (out == null) throw new IOException("Not connected");
            out.write(pkt.toByteArray());
            out.flush();
        }
    }

    private synchronized int nextId() {
        int id = packetId++;
        if (packetId > 0xFFFF) packetId = 1;
        return id;
    }

    private static void writeString(ByteArrayOutputStream o, String s) {
        byte[] b = s.getBytes(StandardCharsets.UTF_8);
        o.write((b.length >> 8) & 0xFF);
        o.write(b.length & 0xFF);
        o.write(b, 0, b.length);
    }
}
