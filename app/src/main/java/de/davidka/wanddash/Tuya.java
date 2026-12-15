package de.davidka.wanddash;

import org.json.JSONObject;

import java.io.DataInputStream;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.Arrays;
import java.util.zip.CRC32;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/** Local Tuya / Smart Life control, protocol 3.3 and 3.4 (port 6668). */
public class Tuya {
    private static final int CONTROL = 7, DP_QUERY = 10, CONTROL_NEW = 13, DP_QUERY_NEW = 16;
    private static final int NEG_START = 3, NEG_RESP = 4, NEG_FINISH = 5;

    private final String ip, id, version;
    private final byte[] localKey;
    private int seqNo = 1;
    private boolean device22 = false;

    public Tuya(String ip, String id, String key, String version) {
        this.ip = ip; this.id = id; this.version = version;
        this.localKey = key.getBytes(StandardCharsets.UTF_8);
    }

    private boolean v35() { return "3.5".equals(version); }
    private boolean v34() { return "3.4".equals(version) || v35(); }

    static byte[] gcm(byte[] key, byte[] iv, byte[] aad, byte[] data, boolean enc) throws Exception {
        Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
        c.init(enc ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new javax.crypto.spec.GCMParameterSpec(128, iv));
        c.updateAAD(aad);
        return c.doFinal(data);
    }

    static byte[] aes(byte[] key, byte[] data, boolean enc, boolean pad) throws Exception {
        Cipher c = Cipher.getInstance(pad ? "AES/ECB/PKCS5Padding" : "AES/ECB/NoPadding");
        c.init(enc ? Cipher.ENCRYPT_MODE : Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"));
        return c.doFinal(data);
    }

    static byte[] hmac(byte[] key, byte[] data) throws Exception {
        Mac m = Mac.getInstance("HmacSHA256");
        m.init(new SecretKeySpec(key, "HmacSHA256"));
        return m.doFinal(data);
    }

    private static class Msg { int cmd; byte[] payload; boolean plain; }

    /** One TCP session; for 3.4 it negotiates a session key first. */
    private class Session implements AutoCloseable {
        final Socket s;
        final DataInputStream in;
        final OutputStream out;
        byte[] key = localKey;

        Session() throws Exception {
            s = new Socket();
            try {
                s.connect(new InetSocketAddress(ip, 6668), 4000);
            } catch (Exception e) {
                throw new Exception("Steckdosenleiste " + ip + " nicht erreichbar");
            }
            s.setSoTimeout(5000);
            in = new DataInputStream(s.getInputStream());
            out = s.getOutputStream();
            if (v34()) negotiate();
        }

        void write(int cmd, byte[] payload) throws Exception {
            if (v35()) {
                byte[] iv = new byte[12];
                new SecureRandom().nextBytes(iv);
                ByteBuffer h = ByteBuffer.allocate(18);
                h.putInt(0x00006699).putShort((short) 0).putInt(seqNo++).putInt(cmd).putInt(12 + payload.length + 16);
                byte[] head = h.array();
                byte[] ct = gcm(key, iv, Arrays.copyOfRange(head, 4, 18), payload, true);
                out.write(Tapo.cat(head, iv, ct, new byte[]{0, 0, (byte) 0x99, 0x66}));
                out.flush();
                return;
            }
            int tail = v34() ? 32 : 4;
            ByteBuffer h = ByteBuffer.allocate(16);
            h.putInt(0x000055AA).putInt(seqNo++).putInt(cmd).putInt(payload.length + tail + 4);
            byte[] head = Tapo.cat(h.array(), payload);
            byte[] check;
            if (v34()) check = hmac(key, head);
            else {
                CRC32 crc = new CRC32();
                crc.update(head);
                check = ByteBuffer.allocate(4).putInt((int) crc.getValue()).array();
            }
            out.write(Tapo.cat(head, check, new byte[]{0, 0, (byte) 0xAA, 0x55}));
            out.flush();
        }

        Msg read() throws Exception {
            if (v35()) {
                byte[] head = new byte[18];
                in.readFully(head);
                ByteBuffer hb = ByteBuffer.wrap(head);
                if (hb.getInt() != 0x00006699) throw new Exception("Tuya: unerwartete Antwort (Version prüfen)");
                hb.getShort(); hb.getInt();
                Msg m = new Msg();
                m.cmd = hb.getInt();
                int len = hb.getInt();
                byte[] data = new byte[len + 4];
                in.readFully(data);
                byte[] iv = Arrays.copyOfRange(data, 0, 12);
                byte[] ct = Arrays.copyOfRange(data, 12, len);
                byte[] plain = gcm(key, iv, Arrays.copyOfRange(head, 4, 18), ct, false);
                int start = 0;
                if (plain.length >= 4 && (ByteBuffer.wrap(plain, 0, 4).getInt() & 0xFFFFFF00) == 0) start = 4;
                if (plain.length > start + 15 && plain[start] == '3' && plain[start + 1] == '.') start += 15;
                m.payload = Arrays.copyOfRange(plain, start, plain.length);
                m.plain = true;
                return m;
            }
            int prefix = in.readInt();
            if (prefix != 0x000055AA) throw new Exception("Tuya: unerwartete Antwort (Version prüfen)");
            in.readInt();
            Msg m = new Msg();
            m.cmd = in.readInt();
            int len = in.readInt();
            byte[] data = new byte[len];
            in.readFully(data);
            int tail = (v34() ? 32 : 4) + 4;
            int start = 0;
            if (data.length >= 4 && (ByteBuffer.wrap(data, 0, 4).getInt() & 0xFFFFFF00) == 0) start = 4;
            m.payload = Arrays.copyOfRange(data, start, Math.max(start, data.length - tail));
            return m;
        }

        byte[] decrypt(Msg m) throws Exception {
            byte[] p = m.payload;
            if (p.length == 0 || m.plain) return p;
            if (!v34() && p.length > 15 && p[0] == '3' && p[1] == '.') p = Arrays.copyOfRange(p, 15, p.length);
            byte[] d = aes(key, p, false, true);
            if (v34() && d.length > 15 && d[0] == '3' && d[1] == '.') d = Arrays.copyOfRange(d, 15, d.length);
            return d;
        }

        void negotiate() throws Exception {
            byte[] localNonce = new byte[16];
            new SecureRandom().nextBytes(localNonce);
            for (int i = 0; i < 16; i++) localNonce[i] = (byte) ("0123456789abcdef".charAt(Math.abs(localNonce[i]) % 16));
            write(NEG_START, v35() ? localNonce : aes(localKey, localNonce, true, true));
            Msg r;
            try { r = read(); } catch (javax.crypto.AEADBadTagException e) { throw new Exception("Tuya: Local Key falsch"); }
            if (r.cmd != NEG_RESP) throw new Exception("Tuya Schlüsselaustausch fehlgeschlagen");
            byte[] d = r.plain ? r.payload : aes(localKey, r.payload, false, true);
            if (d.length < 48) throw new Exception("Tuya: Local Key falsch?");
            byte[] remoteNonce = Arrays.copyOf(d, 16);
            byte[] check = Arrays.copyOfRange(d, 16, 48);
            if (!Arrays.equals(check, hmac(localKey, localNonce))) throw new Exception("Tuya: Local Key falsch");
            write(NEG_FINISH, v35() ? hmac(localKey, remoteNonce) : aes(localKey, hmac(localKey, remoteNonce), true, true));
            byte[] x = new byte[16];
            for (int i = 0; i < 16; i++) x[i] = (byte) (localNonce[i] ^ remoteNonce[i]);
            if (v35()) {
                byte[] iv = Arrays.copyOf(localNonce, 12);
                Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
                c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(localKey, "AES"), new javax.crypto.spec.GCMParameterSpec(128, iv));
                key = Arrays.copyOf(c.doFinal(x), 16);
            } else key = aes(localKey, x, true, false);
        }

        @Override public void close() { try { s.close(); } catch (Exception ignored) {} }
    }

    private byte[] header(byte[] enc) {
        byte[] h = new byte[15];
        byte[] v = version.getBytes(StandardCharsets.US_ASCII);
        System.arraycopy(v, 0, h, 0, Math.min(3, v.length));
        return Tapo.cat(h, enc);
    }

    private String ts() { return String.valueOf(System.currentTimeMillis() / 1000); }

    public synchronized void set(JSONObject dps) throws Exception {
        try (Session s = new Session()) {
            if (v34()) {
                JSONObject j = new JSONObject().put("protocol", 5).put("t", Long.parseLong(ts()))
                        .put("data", new JSONObject().put("dps", dps));
                byte[] plain = header(j.toString().getBytes(StandardCharsets.UTF_8));
                s.write(CONTROL_NEW, v35() ? plain : aes(s.key, plain, true, true));
            } else {
                JSONObject j = new JSONObject().put("devId", id).put("uid", id).put("t", ts()).put("dps", dps);
                s.write(CONTROL, header(aes(localKey, j.toString().getBytes(StandardCharsets.UTF_8), true, true)));
            }
            try { s.read(); } catch (Exception ignored) { }
        }
    }

    public synchronized JSONObject status(int[] dpList) throws Exception {
        try (Session s = new Session()) {
            if (v34()) {
                byte[] q = "{}".getBytes(StandardCharsets.UTF_8);
                s.write(DP_QUERY_NEW, v35() ? q : aes(s.key, q, true, true));
            } else if (device22) {
                s.write(CONTROL_NEW, header(aes(localKey, query22(dpList), true, true)));
            } else {
                JSONObject j = new JSONObject().put("gwId", id).put("devId", id).put("uid", id).put("t", ts());
                s.write(DP_QUERY, aes(localKey, j.toString().getBytes(StandardCharsets.UTF_8), true, true));
            }
            for (int tries = 0; tries < 3; tries++) {
                Msg m = s.read();
                if (m.payload.length == 0) continue;
                String text;
                try {
                    text = new String(s.decrypt(m), StandardCharsets.UTF_8);
                } catch (Exception e) {
                    throw new Exception("Tuya: Local Key oder Version falsch");
                }
                if (text.contains("data unvalid") && !device22 && !v34()) {
                    device22 = true;
                    s.close();
                    return status(dpList);
                }
                int b = text.indexOf('{');
                if (b < 0) continue;
                JSONObject j = new JSONObject(text.substring(b));
                JSONObject dps = j.optJSONObject("dps");
                if (dps == null && j.optJSONObject("data") != null) dps = j.getJSONObject("data").optJSONObject("dps");
                if (dps != null) return dps;
            }
            throw new Exception("Tuya: keine Statusantwort");
        }
    }

    private byte[] query22(int[] dpList) throws Exception {
        JSONObject dps = new JSONObject();
        for (int dp : dpList) dps.put(String.valueOf(dp), JSONObject.NULL);
        JSONObject j = new JSONObject().put("devId", id).put("uid", id).put("t", ts()).put("dps", dps);
        return j.toString().getBytes(StandardCharsets.UTF_8);
    }
}
