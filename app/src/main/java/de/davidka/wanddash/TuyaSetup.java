package de.davidka.wanddash;

import android.content.Context;
import android.net.wifi.WifiManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.HttpURLConnection;
import java.net.InetSocketAddress;
import java.net.SocketTimeoutException;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** One-time Tuya setup: local key from the Tuya cloud, IP + version from LAN broadcast. */
public class TuyaSetup {
    private static final String HOST = "https://openapi.tuyaeu.com";

    private static String hex(byte[] b) {
        StringBuilder s = new StringBuilder();
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    private static String hmac(String secret, String msg) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
        return hex(m.doFinal(msg.getBytes(StandardCharsets.UTF_8))).toUpperCase(Locale.ROOT);
    }

    private static JSONObject get(String id, String secret, String token, String path) throws Exception {
        String t = String.valueOf(System.currentTimeMillis());
        String nonce = UUID.randomUUID().toString();
        String emptyHash = hex(MessageDigest.getInstance("SHA-256").digest(new byte[0]));
        String stringToSign = "GET\n" + emptyHash + "\n\n" + path;
        String sign = hmac(secret, id + (token == null ? "" : token) + t + nonce + stringToSign);
        HttpURLConnection c = (HttpURLConnection) new URL(HOST + path).openConnection();
        c.setConnectTimeout(8000);
        c.setReadTimeout(8000);
        c.setRequestProperty("client_id", id);
        c.setRequestProperty("sign", sign);
        c.setRequestProperty("t", t);
        c.setRequestProperty("nonce", nonce);
        c.setRequestProperty("sign_method", "HMAC-SHA256");
        if (token != null) c.setRequestProperty("access_token", token);
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        JSONObject j = new JSONObject(Govee.read(in));
        if (!j.optBoolean("success")) {
            String msg = j.optString("msg", "unbekannt");
            int ec = j.optInt("code");
            if (ec == 1004 || ec == 1005 || ec == 2009) msg = "Access ID oder Secret falsch";
            if (ec == 1106 || ec == 2008) msg = "Keine Berechtigung: ist die Leiste im Projekt verknüpft?";
            throw new Exception("Tuya Cloud: " + msg);
        }
        return j;
    }

    /** Returns {key, name, outlets:[{dp,name}]} */
    public static JSONObject cloud(String id, String secret, String deviceId) throws Exception {
        if (id.isEmpty() || secret.isEmpty()) throw new Exception("Access ID und Access Secret eintragen");
        if (deviceId.isEmpty()) throw new Exception("Geräte ID eintragen");
        String token = get(id, secret, null, "/v1.0/token?grant_type=1").getJSONObject("result").getString("access_token");
        JSONObject dev = get(id, secret, token, "/v1.0/devices/" + deviceId).getJSONObject("result");
        JSONObject out = new JSONObject();
        out.put("key", dev.optString("local_key"));
        out.put("name", dev.optString("name"));
        JSONArray outlets = new JSONArray();
        JSONArray status = dev.optJSONArray("status");
        Pattern p = Pattern.compile("^switch_(\\d+)$");
        if (status != null) for (int i = 0; i < status.length(); i++) {
            Matcher m = p.matcher(status.getJSONObject(i).optString("code"));
            if (m.find()) {
                int n = Integer.parseInt(m.group(1));
                outlets.put(new JSONObject().put("dp", n).put("name", "Steckdose " + n));
            }
        }
        out.put("outlets", outlets);
        return out;
    }

    /** Listens for the device's LAN broadcast. Returns {ip, version} or throws. */
    public static JSONObject discover(Context ctx, String deviceId, int ms) throws Exception {
        WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
        WifiManager.MulticastLock lock = wm == null ? null : wm.createMulticastLock("wanddash");
        if (lock != null) lock.acquire();
        byte[] udpKey = MessageDigest.getInstance("MD5").digest("yGAdlopoPVldABfn".getBytes(StandardCharsets.US_ASCII));
        long end = System.currentTimeMillis() + ms;
        try {
            for (int port : new int[]{6667, 7000, 6666}) {
                try (DatagramSocket s = new DatagramSocket(null)) {
                    s.setReuseAddress(true);
                    s.setBroadcast(true);
                    s.bind(new InetSocketAddress(port));
                    long portEnd = Math.min(end, System.currentTimeMillis() + (port == 6666 ? ms / 5 : ms * 2 / 5));
                    byte[] buf = new byte[2048];
                    while (System.currentTimeMillis() < portEnd) {
                        s.setSoTimeout((int) Math.max(200, portEnd - System.currentTimeMillis()));
                        DatagramPacket pk = new DatagramPacket(buf, buf.length);
                        try { s.receive(pk); } catch (SocketTimeoutException e) { break; }
                        JSONObject j = parse(Arrays.copyOf(pk.getData(), pk.getLength()), udpKey);
                        if (j == null) continue;
                        if (deviceId.isEmpty() || deviceId.equals(j.optString("gwId"))) {
                            JSONObject o = new JSONObject();
                            o.put("ip", j.optString("ip", pk.getAddress().getHostAddress()));
                            o.put("version", j.optString("version", "3.3"));
                            return o;
                        }
                    }
                }
            }
        } finally {
            if (lock != null) lock.release();
        }
        throw new Exception("Leiste nicht im WLAN gefunden. IP bitte von Hand eintragen");
    }

    private static JSONObject parse(byte[] d, byte[] key) {
        if (d.length > 40 && ByteBuffer.wrap(d, 0, 4).getInt() == 0x00006699) {
            try {
                int len = ByteBuffer.wrap(d, 14, 4).getInt();
                byte[] plain = Tuya.gcm(key, Arrays.copyOfRange(d, 18, 30), Arrays.copyOfRange(d, 4, 18), Arrays.copyOfRange(d, 30, 18 + len), false);
                String txt = new String(plain, StandardCharsets.UTF_8);
                int b = txt.indexOf('{');
                if (b >= 0) { JSONObject j = new JSONObject(txt.substring(b, txt.lastIndexOf('}') + 1)); if (!j.has("version")) j.put("version", "3.5"); return j; }
            } catch (Exception ignored) {}
            return null;
        }
        if (d.length < 28 || ByteBuffer.wrap(d, 0, 4).getInt() != 0x000055AA) return null;
        int len = ByteBuffer.wrap(d, 12, 4).getInt();
        int end = Math.min(d.length, 16 + len) - 8;
        for (int start : new int[]{20, 16}) {
            if (end <= start) continue;
            byte[] p = Arrays.copyOfRange(d, start, end);
            String txt = null;
            try { txt = new String(Tuya.aes(key, p, false, true), StandardCharsets.UTF_8); } catch (Exception ignored) {}
            if (txt == null || !txt.contains("{")) txt = new String(p, StandardCharsets.UTF_8);
            int b = txt.indexOf('{');
            if (b < 0) continue;
            try { return new JSONObject(txt.substring(b, txt.lastIndexOf('}') + 1)); } catch (Exception ignored) {}
        }
        return null;
    }
}
