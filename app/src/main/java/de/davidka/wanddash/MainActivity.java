package de.davidka.wanddash;

import android.annotation.SuppressLint;
import android.app.Activity;
import android.content.SharedPreferences;
import android.graphics.Color;
import android.os.Build;
import android.os.Bundle;
import android.view.View;
import android.view.WindowManager;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;

import org.json.JSONObject;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class MainActivity extends Activity {
    private WebView web;
    private final ExecutorService pool = Executors.newFixedThreadPool(4);
    private SharedPreferences prefs;
    private Devices devices;

    @SuppressLint({"SetJavaScriptEnabled", "AddJavascriptInterface"})
    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        prefs = getSharedPreferences("wanddash", MODE_PRIVATE);
        devices = new Devices(this);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        web = new WebView(this);
        web.setBackgroundColor(Color.parseColor("#0E0F12"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setAllowFileAccess(true);
        web.addJavascriptInterface(new Bridge(), "Native");
        setContentView(web);
        hideBars();
        web.loadUrl("file:///android_asset/index.html");
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) hideBars();
    }

    @Override
    public void onBackPressed() {
        web.evaluateJavascript("window.onBack && window.onBack()", null);
    }

    @SuppressWarnings("deprecation")
    private void hideBars() {
        web.setSystemUiVisibility(View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                | View.SYSTEM_UI_FLAG_FULLSCREEN
                | View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                | View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                | View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN);
    }

    private void reply(String cbId, boolean ok, String data) {
        String js = "window.__cb(" + JSONObject.quote(cbId) + "," + ok + "," + JSONObject.quote(data) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    class Bridge {
        @JavascriptInterface
        public String getConfig() {
            return prefs.getString("config", "{}");
        }

        @JavascriptInterface
        public void saveConfig(String json) {
            prefs.edit().putString("config", json).apply();
            devices.reset();
        }

        @JavascriptInterface
        public String battery() {
            android.content.Intent b = registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            if (b == null) return "{}";
            int level = b.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
            int scale = b.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
            int status = b.getIntExtra(android.os.BatteryManager.EXTRA_STATUS, -1);
            boolean charging = status == android.os.BatteryManager.BATTERY_STATUS_CHARGING || status == android.os.BatteryManager.BATTERY_STATUS_FULL;
            int pct = scale > 0 ? Math.round(level * 100f / scale) : level;
            return "{\"pct\":" + pct + ",\"charging\":" + charging + "}";
        }

        @JavascriptInterface
        public boolean blePermission() {
            if (Build.VERSION.SDK_INT < 23) return true;
            String[] perms = Build.VERSION.SDK_INT >= 31
                    ? new String[]{"android.permission.BLUETOOTH_SCAN", "android.permission.BLUETOOTH_CONNECT"}
                    : new String[]{android.Manifest.permission.ACCESS_FINE_LOCATION};
            boolean ok = true;
            for (String p : perms) if (checkSelfPermission(p) != android.content.pm.PackageManager.PERMISSION_GRANTED) ok = false;
            if (!ok) runOnUiThread(() -> requestPermissions(perms, 1));
            return ok;
        }

        @JavascriptInterface
        public void call(String cbId, String action, String args) {
            pool.execute(() -> {
                try {
                    JSONObject cfg = new JSONObject(prefs.getString("config", "{}"));
                    JSONObject a = new JSONObject(args == null || args.isEmpty() ? "{}" : args);
                    String out;
                    if ("update.check".equals(action)) out = Updater.check(MainActivity.this).toString();
                    else if ("update.install".equals(action)) { Updater.install(MainActivity.this, a.getString("url")); out = "{}"; }
                    else out = devices.run(cfg, action, a);
                    reply(cbId, true, out);
                } catch (Throwable t) {
                    String msg = t.getMessage();
                    reply(cbId, false, msg == null ? t.getClass().getSimpleName() : msg);
                }
            });
        }
    }
}
