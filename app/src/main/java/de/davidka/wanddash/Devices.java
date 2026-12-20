package de.davidka.wanddash;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.HashMap;
import java.util.Map;

/** Routes dashboard actions to the right device protocol. */
public class Devices {
    private final Ble ble;
    private final android.content.Context ctx;
    public Devices(android.content.Context ctx) { this.ctx = ctx.getApplicationContext(); ble = new Ble(ctx); }
    private final Map<String, Tapo> tapos = new HashMap<>();
    private final Map<String, Tuya> tuyas = new HashMap<>();

    private String autoVer;

    /** Tries every protocol version until the strip answers. */
    private JSONObject tuyaStatusAuto(JSONObject strip, int[] dps) throws Exception {
        if (!"auto".equals(strip.optString("version", "auto")) || autoVer != null) return tuya(strip).status(dps);
        Exception last = null;
        for (String v : new String[]{"3.3", "3.4", "3.5"}) {
            try {
                JSONObject s = new JSONObject(strip.toString()).put("version", v);
                JSONObject r = tuya(s).status(dps);
                autoVer = v;
                return r;
            } catch (Exception e) { last = e; }
        }
        throw last;
    }

    public synchronized void reset() {
        autoVer = null;
        tapos.clear();
        tuyas.clear();
    }

    private synchronized Tapo tapo(JSONObject cfg, String ip) throws Exception {
        String user = cfg.optString("tapoUser", "").trim();
        String pass = cfg.optString("tapoPass", "");
        if (user.isEmpty() || pass.isEmpty()) throw new Exception("Tapo Login fehlt in den Einstellungen");
        String k = ip + "|" + user;
        Tapo t = tapos.get(k);
        if (t == null) { t = new Tapo(ip, user, pass); tapos.put(k, t); }
        return t;
    }

    private synchronized Tuya tuya(JSONObject strip) throws Exception {
        String id = strip.optString("id").trim(), key = strip.optString("key").trim(), ip = strip.optString("ip").trim();
        if (id.isEmpty() || key.isEmpty() || ip.isEmpty()) throw new Exception("Tuya Daten unvollständig");
        if (key.length() != 16) throw new Exception("Tuya Local Key muss 16 Zeichen lang sein");
        String ver = strip.optString("version", "auto");
        if ("auto".equals(ver)) ver = autoVer == null ? "3.3" : autoVer;
        String k = id + "|" + ip + "|" + key + "|" + ver;
        Tuya t = tuyas.get(k);
        if (t == null) { t = new Tuya(ip, id, key, ver); tuyas.put(k, t); }
        return t;
    }

    public String run(JSONObject cfg, String action, JSONObject a) throws Exception {
        switch (action) {
            case "govee.list":
                return Govee.list(a.optString("key", cfg.optString("goveeKey"))).toString();
            case "govee.state":
                return Govee.state(cfg.optString("goveeKey"), a.getString("sku"), a.getString("device")).toString();
            case "govee.control":
                Govee.control(cfg.optString("goveeKey"), a.getString("sku"), a.getString("device"),
                        a.getString("type"), a.getString("instance"), a.get("value"));
                return "{}";
            case "tapo.get": {
                JSONObject r = tapo(cfg, a.getString("ip")).request("get_device_info", null);
                JSONObject out = new JSONObject();
                out.put("on", r.optBoolean("device_on"));
                out.put("model", r.optString("model"));
                return out.toString();
            }
            case "tapo.set": {
                JSONObject p = new JSONObject();
                p.put("device_on", a.getBoolean("on"));
                tapo(cfg, a.getString("ip")).request("set_device_info", p);
                return "{}";
            }
            case "tuya.get": {
                JSONObject strip = cfg.getJSONObject("tuya");
                JSONArray outlets = strip.optJSONArray("outlets");
                int[] dps = new int[outlets == null ? 0 : outlets.length()];
                for (int i = 0; i < dps.length; i++) dps[i] = outlets.getJSONObject(i).optInt("dp", i + 1);
                return tuyaStatusAuto(strip, dps).toString();
            }
            case "tuya.set": {
                JSONObject strip = cfg.getJSONObject("tuya");
                JSONObject dps = new JSONObject();
                dps.put(String.valueOf(a.getInt("dp")), a.getBoolean("on"));
                tuya(strip).set(dps);
                return "{}";
            }
            case "tuya.setup": {
                JSONObject r = TuyaSetup.cloud(a.optString("accessId").trim(), a.optString("secret").trim(), a.optString("id").trim());
                try {
                    JSONObject d = TuyaSetup.discover(ctx, a.optString("id").trim(), 9000);
                    r.put("ip", d.optString("ip"));
                    r.put("version", d.optString("version"));
                } catch (Exception e) {
                    r.put("ipError", e.getMessage());
                }
                return r.toString();
            }
            case "octo.state":
                return Octo.state(a.has("octo") ? new JSONObject(cfg.toString()).put("octo", a.getJSONObject("octo")) : cfg).toString();
            case "octo.job":
                Octo.job(cfg, a.getString("cmd"));
                return "{}";
            case "octo.webcam":
                return Octo.webcam(cfg).toString();
            case "octo.connect":
                Octo.connect(cfg);
                return "{}";
            case "ble.scan":
                return ble.scan(8000).toString();
            case "ble.set":
                ble.power(a.getString("mac"), a.getBoolean("on"));
                return "{}";
            case "ble.bri":
                ble.brightness(a.getString("mac"), a.getInt("v"));
                return "{}";
            case "ble.color":
                ble.color(a.getString("mac"), a.getInt("rgb"));
                return "{}";
            case "ble.get":
                return ble.state(a.getString("mac")).toString();
            default:
                throw new Exception("Unbekannte Aktion " + action);
        }
    }
}
