package de.davidka.wanddash;

import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.spec.IvParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/** Local Tapo plug control via the KLAP protocol (current Tapo firmware). */
public class Tapo {
    private final String ip;
    private final byte[] authHash;
    private String cookie;
    private byte[] key, ivBase, sig;
    private int seq;
    private long expires;

    public Tapo(String ip, String user, String pass) throws Exception {
        this.ip = ip.trim();
        this.authHash = sha256(cat(sha1(user.getBytes(StandardCharsets.UTF_8)), sha1(pass.getBytes(StandardCharsets.UTF_8))));
    }

    static byte[] sha256(byte[] b) throws Exception { return MessageDigest.getInstance("SHA-256").digest(b); }
    static byte[] sha1(byte[] b) throws Exception { return MessageDigest.getInstance("SHA-1").digest(b); }

    static byte[] cat(byte[]... parts) {
        int n = 0;
        for (byte[] p : parts) n += p.length;
        byte[] out = new byte[n];
        int o = 0;
        for (byte[] p : parts) { System.arraycopy(p, 0, out, o, p.length); o += p.length; }
        return out;
    }

    private static class Resp { int code; byte[] body; String setCookie; }

    private Resp post(String path, byte[] body, String cookieHdr) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("http://" + ip + path).openConnection();
        c.setConnectTimeout(4000);
        c.setReadTimeout(5000);
        c.setRequestMethod("POST");
        c.setDoOutput(true);
        c.setRequestProperty("Content-Type", "application/octet-stream");
        if (cookieHdr != null) c.setRequestProperty("Cookie", cookieHdr);
        try (OutputStream o = c.getOutputStream()) { o.write(body); }
        Resp r = new Resp();
        r.code = c.getResponseCode();
        r.setCookie = c.getHeaderField("Set-Cookie");
        InputStream in = r.code >= 400 ? c.getErrorStream() : c.getInputStream();
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        if (in != null) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        }
        r.body = b.toByteArray();
        return r;
    }

    private void handshake() throws Exception {
        byte[] local = new byte[16];
        new SecureRandom().nextBytes(local);
        Resp r1;
        try {
            r1 = post("/app/handshake1", local, null);
        } catch (Exception e) {
            throw new Exception("Tapo " + ip + " nicht erreichbar");
        }
        if (r1.code != 200 || r1.body.length < 48) throw new Exception("Tapo " + ip + ": Handshake fehlgeschlagen (" + r1.code + ")");
        byte[] remote = Arrays.copyOfRange(r1.body, 0, 16);
        byte[] serverHash = Arrays.copyOfRange(r1.body, 16, 48);
        if (!Arrays.equals(serverHash, sha256(cat(local, remote, authHash))))
            throw new Exception("Tapo Login falsch (E-Mail oder Passwort prüfen)");
        String ck = r1.setCookie == null ? "" : r1.setCookie.split(";")[0];
        Resp r2 = post("/app/handshake2", sha256(cat(remote, local, authHash)), ck);
        if (r2.code != 200) throw new Exception("Tapo " + ip + ": Handshake 2 fehlgeschlagen");
        cookie = ck;
        key = Arrays.copyOf(sha256(cat("lsk".getBytes(), local, remote, authHash)), 16);
        byte[] ivFull = sha256(cat("iv".getBytes(), local, remote, authHash));
        ivBase = Arrays.copyOf(ivFull, 12);
        seq = ByteBuffer.wrap(ivFull, 28, 4).getInt();
        sig = Arrays.copyOf(sha256(cat("ldk".getBytes(), local, remote, authHash)), 28);
        expires = System.currentTimeMillis() + 20 * 60 * 1000L;
    }

    public synchronized JSONObject request(String method, JSONObject params) throws Exception {
        JSONObject req = new JSONObject().put("method", method);
        if (params != null) req.put("params", params);
        try {
            return send(req);
        } catch (SessionException e) {
            cookie = null;
            return send(req);
        }
    }

    private static class SessionException extends Exception {}

    private JSONObject send(JSONObject req) throws Exception {
        if (cookie == null || System.currentTimeMillis() > expires) handshake();
        seq++;
        byte[] seqB = ByteBuffer.allocate(4).putInt(seq).array();
        byte[] iv = cat(ivBase, seqB);
        Cipher c = Cipher.getInstance("AES/CBC/PKCS5Padding");
        c.init(Cipher.ENCRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        byte[] enc = c.doFinal(req.toString().getBytes(StandardCharsets.UTF_8));
        byte[] signature = sha256(cat(sig, seqB, enc));
        Resp r = post("/app/request?seq=" + seq, cat(signature, enc), cookie);
        if (r.code != 200 || r.body.length <= 32) throw new SessionException();
        Cipher d = Cipher.getInstance("AES/CBC/PKCS5Padding");
        d.init(Cipher.DECRYPT_MODE, new SecretKeySpec(key, "AES"), new IvParameterSpec(iv));
        String text = new String(d.doFinal(Arrays.copyOfRange(r.body, 32, r.body.length)), StandardCharsets.UTF_8);
        JSONObject j = new JSONObject(text);
        int err = j.optInt("error_code", 0);
        if (err == 9999 || err == -1012) throw new SessionException();
        if (err != 0) throw new Exception("Tapo Fehler " + err);
        JSONObject res = j.optJSONObject("result");
        return res == null ? new JSONObject() : res;
    }
}
