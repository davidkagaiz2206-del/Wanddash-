package de.davidka.wanddash;

import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;

/** OctoPrint REST API (local network, API key). */
public class Octo {

    private static String base(JSONObject cfg) throws Exception {
        JSONObject o = cfg.optJSONObject("octo");
        String url = o == null ? "" : o.optString("url", "").trim();
        if (url.isEmpty()) throw new Exception("OctoPrint Adresse fehlt in den Einstellungen");
        if (!url.startsWith("http://") && !url.startsWith("https://")) url = "http://" + url;
        while (url.endsWith("/")) url = url.substring(0, url.length() - 1);
        return url;
    }

    private static String key(JSONObject cfg) throws Exception {
        JSONObject o = cfg.optJSONObject("octo");
        String k = o == null ? "" : o.optString("key", "").trim();
        if (k.isEmpty()) throw new Exception("OctoPrint API Key fehlt in den Einstellungen");
        return k;
    }

    /** Returns [statusCode, body]. */
    private static Object[] http(JSONObject cfg, String method, String path, JSONObject body) throws Exception {
        HttpURLConnection c;
        try {
            c = (HttpURLConnection) new URL(base(cfg) + path).openConnection();
        } catch (java.net.MalformedURLException e) {
            throw new Exception("OctoPrint Adresse ungültig");
        }
        c.setConnectTimeout(4000);
        c.setReadTimeout(6000);
        c.setRequestMethod(method);
        c.setRequestProperty("X-Api-Key", key(cfg));
        c.setRequestProperty("Content-Type", "application/json");
        try {
            if (body != null) {
                c.setDoOutput(true);
                try (OutputStream o = c.getOutputStream()) { o.write(body.toString().getBytes(StandardCharsets.UTF_8)); }
            }
            int code = c.getResponseCode();
            InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
            String text = in == null ? "" : Govee.read(in);
            if (code == 401 || code == 403) throw new Exception("OctoPrint API Key ungültig");
            return new Object[]{code, text};
        } catch (java.net.UnknownHostException e) {
            throw new Exception("OctoPrint nicht gefunden, IP statt octopi.local eintragen");
        } catch (java.net.SocketTimeoutException | java.net.ConnectException e) {
            throw new Exception("OctoPrint nicht erreichbar");
        } finally {
            c.disconnect();
        }
    }

    public static JSONObject state(JSONObject cfg) throws Exception {
        JSONObject out = new JSONObject();
        Object[] conn = http(cfg, "GET", "/api/connection", null);
        JSONObject cur = new JSONObject((String) conn[1]).optJSONObject("current");
        String connState = cur == null ? "Closed" : cur.optString("state", "Closed");
        out.put("connection", connState);
        boolean connected = !connState.startsWith("Closed") && !connState.startsWith("Offline") && !connState.startsWith("Error");
        out.put("connected", connected);
        if (!connected) return out;

        Object[] pr = http(cfg, "GET", "/api/printer?exclude=sd", null);
        if ((int) pr[0] == 200) {
            JSONObject p = new JSONObject((String) pr[1]);
            JSONObject t = p.optJSONObject("temperature");
            if (t != null) {
                JSONObject tool = t.optJSONObject("tool0"), bed = t.optJSONObject("bed");
                if (tool != null) { out.put("tool", tool.optDouble("actual", 0)); out.put("toolTarget", tool.optDouble("target", 0)); }
                if (bed != null) { out.put("bed", bed.optDouble("actual", 0)); out.put("bedTarget", bed.optDouble("target", 0)); }
            }
        }

        Object[] jb = http(cfg, "GET", "/api/job", null);
        if ((int) jb[0] == 200) {
            JSONObject j = new JSONObject((String) jb[1]);
            out.put("state", j.optString("state"));
            JSONObject job = j.optJSONObject("job");
            JSONObject file = job == null ? null : job.optJSONObject("file");
            if (file != null && !file.isNull("display")) out.put("file", file.optString("display", file.optString("name")));
            JSONObject prog = j.optJSONObject("progress");
            if (prog != null) {
                if (!prog.isNull("completion")) out.put("pct", prog.optDouble("completion", 0));
                if (!prog.isNull("printTime")) out.put("printTime", prog.optInt("printTime", 0));
                if (!prog.isNull("printTimeLeft")) out.put("left", prog.optInt("printTimeLeft", 0));
            }
        }
        return out;
    }

    /** cmd: pause | resume | cancel */
    public static void job(JSONObject cfg, String cmd) throws Exception {
        JSONObject body = new JSONObject();
        if ("cancel".equals(cmd)) body.put("command", "cancel");
        else body.put("command", "pause").put("action", cmd);
        Object[] r = http(cfg, "POST", "/api/job", body);
        if ((int) r[0] == 409) throw new Exception("Geht gerade nicht, Drucker ist nicht in dem Zustand");
        if ((int) r[0] >= 400) throw new Exception("OctoPrint Fehler " + r[0]);
    }

    /** Webcam stream URL from OctoPrint's settings (absolute). */
    public static JSONObject webcam(JSONObject cfg) throws Exception {
        String stream = "/webcam/?action=stream";
        try {
            Object[] r = http(cfg, "GET", "/api/settings", null);
            if ((int) r[0] == 200) {
                JSONObject w = new JSONObject((String) r[1]).optJSONObject("webcam");
                if (w != null && !w.optString("streamUrl", "").isEmpty()) stream = w.optString("streamUrl");
            }
        } catch (Exception ignored) { }
        if (!stream.startsWith("http")) stream = base(cfg) + (stream.startsWith("/") ? "" : "/") + stream;
        return new JSONObject().put("stream", stream);
    }

    public static void connect(JSONObject cfg) throws Exception {
        JSONObject body = new JSONObject().put("command", "connect").put("autoconnect", true);
        Object[] r = http(cfg, "POST", "/api/connection", body);
        if ((int) r[0] >= 400) throw new Exception("Verbinden fehlgeschlagen (" + r[0] + ")");
    }
}
