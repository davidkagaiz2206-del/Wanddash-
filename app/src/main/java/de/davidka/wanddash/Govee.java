package de.davidka.wanddash;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.UUID;

/** Govee cloud Open API (router/api/v1). */
public class Govee {
    private static final String BASE = "https://openapi.api.govee.com/router/api/v1";

    private static JSONObject http(String key, String method, String path, JSONObject body) throws Exception {
        if (key == null || key.trim().isEmpty()) throw new Exception("Govee API Key fehlt in den Einstellungen");
        HttpURLConnection c = (HttpURLConnection) new URL(BASE + path).openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(8000);
        c.setRequestMethod(method);
        c.setRequestProperty("Govee-API-Key", key.trim());
        c.setRequestProperty("Content-Type", "application/json");
        if (body != null) {
            c.setDoOutput(true);
            try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
        }
        int code = c.getResponseCode();
        InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
        String text = in == null ? "" : read(in);
        if (code == 401 || code == 403) throw new Exception("Govee API Key ungültig");
        if (code == 429) throw new Exception("Govee Limit erreicht, kurz warten");
        if (code >= 400) throw new Exception("Govee Fehler " + code);
        JSONObject j = new JSONObject(text);
        int apiCode = j.optInt("code", 200);
        if (apiCode != 200) throw new Exception("Govee: " + j.optString("msg", "Fehler " + apiCode));
        return j;
    }

    static String read(InputStream in) throws Exception {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[4096];
        int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        return b.toString("UTF-8");
    }

    public static JSONArray list(String key) throws Exception {
        JSONArray data = http(key, "GET", "/user/devices", null).optJSONArray("data");
        JSONArray out = new JSONArray();
        if (data == null) return out;
        for (int i = 0; i < data.length(); i++) {
            JSONObject d = data.getJSONObject(i);
            JSONObject o = new JSONObject();
            o.put("sku", d.optString("sku"));
            o.put("device", d.optString("device"));
            o.put("name", d.optString("deviceName", d.optString("sku")));
            JSONArray caps = d.optJSONArray("capabilities");
            JSONArray inst = new JSONArray();
            if (caps != null) for (int k = 0; k < caps.length(); k++) inst.put(caps.getJSONObject(k).optString("instance"));
            o.put("caps", inst);
            out.put(o);
        }
        return out;
    }

    public static JSONObject state(String key, String sku, String device) throws Exception {
        JSONObject payload = new JSONObject().put("sku", sku).put("device", device);
        JSONObject body = new JSONObject().put("requestId", UUID.randomUUID().toString()).put("payload", payload);
        JSONObject p = http(key, "POST", "/device/state", body).optJSONObject("payload");
        JSONObject out = new JSONObject();
        JSONArray caps = p == null ? null : p.optJSONArray("capabilities");
        if (caps != null) for (int i = 0; i < caps.length(); i++) {
            JSONObject c = caps.getJSONObject(i);
            JSONObject st = c.optJSONObject("state");
            if (st != null && st.has("value")) out.put(c.optString("instance"), st.get("value"));
        }
        return out;
    }

    public static void control(String key, String sku, String device, String type, String instance, Object value) throws Exception {
        JSONObject cap = new JSONObject().put("type", type).put("instance", instance).put("value", value);
        JSONObject payload = new JSONObject().put("sku", sku).put("device", device).put("capability", cap);
        JSONObject body = new JSONObject().put("requestId", UUID.randomUUID().toString()).put("payload", payload);
        http(key, "POST", "/device/control", body);
    }
}
