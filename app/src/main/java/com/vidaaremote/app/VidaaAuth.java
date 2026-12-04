package com.vidaaremote.app;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Generates the MQTT login used by the VIDAA phone app.
 *
 * Three schemes exist depending on TV firmware:
 *  - CURRENT (2024+ firmware): username = "his$" + (timestamp XOR mask)
 *  - TIMED   (2022-2023):      username = "his$" + timestamp, older salt
 *  - STATIC  (pre-2022):       hisenseservice / multimqttservice
 * The app tries them in that order and remembers which one the TV accepted.
 */
public final class VidaaAuth {

    public enum Mode { CURRENT, TIMED, STATIC }

    public static final class Credentials {
        public final Mode mode;
        public final String clientId;
        public final String username;
        public final String password;

        Credentials(Mode mode, String clientId, String username, String password) {
            this.mode = mode;
            this.clientId = clientId;
            this.username = username;
            this.password = password;
        }
    }

    private static final String BRAND = "his";
    private static final String APP_PATTERN = "&vidaa#^app";
    private static final long USERNAME_XOR_MASK = 6239759785777146216L;
    private static final String SALT_CURRENT = "h!i@s#$v%i^d&a*a";
    private static final String SALT_TIMED = "h*i&s%e!r^v0i1c9";

    private VidaaAuth() { }

    /**
     * @param deviceId a MAC-style id for this phone, e.g. "56:b8:88:4e:f7:19"
     * @param timestamp unix seconds; the TV's clock must roughly agree with the phone's
     */
    public static Credentials generate(Mode mode, String deviceId, long timestamp) {
        if (mode == Mode.STATIC) {
            return new Credentials(mode, deviceId + "$normal", "hisenseservice", "multimqttservice");
        }
        String clientHash = md5(md5(APP_PATTERN) + "$" + deviceId).substring(0, 6);
        String clientId = deviceId + "$" + BRAND + "$" + clientHash + "_vidaacommon_001";

        String salt = mode == Mode.CURRENT ? SALT_CURRENT : SALT_TIMED;
        String value = BRAND + (digitSum(timestamp) % 10) + salt;
        String password = md5(timestamp + "$" + md5(value).substring(0, 6));

        String username = mode == Mode.CURRENT
                ? BRAND + "$" + (timestamp ^ USERNAME_XOR_MASK)
                : BRAND + "$" + timestamp;
        return new Credentials(mode, clientId, username, password);
    }

    static int digitSum(long n) {
        int sum = 0;
        for (char c : Long.toString(Math.abs(n)).toCharArray()) sum += c - '0';
        return sum;
    }

    static String md5(String s) {
        try {
            byte[] d = MessageDigest.getInstance("MD5").digest(s.getBytes(StandardCharsets.UTF_8));
            StringBuilder sb = new StringBuilder(32);
            for (byte b : d) sb.append(String.format("%02X", b));
            return sb.toString();
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
