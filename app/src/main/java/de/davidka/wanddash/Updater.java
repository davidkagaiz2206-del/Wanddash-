package de.davidka.wanddash;

import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageInstaller;
import android.net.Uri;
import android.os.Build;
import android.provider.Settings;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;

/** Checks GitHub releases for a newer build and installs it via PackageInstaller. */
public class Updater {
    static final String REPO = "davidkagaiz2206-del/Wanddash-";

    public static int installedVersion(Context ctx) {
        try {
            return ctx.getPackageManager().getPackageInfo(ctx.getPackageName(), 0).versionCode;
        } catch (Exception e) { return 0; }
    }

    /** {current, latest, name, url, notes, available} */
    public static JSONObject check(Context ctx) throws Exception {
        HttpURLConnection c = (HttpURLConnection) new URL("https://api.github.com/repos/" + REPO + "/releases/latest").openConnection();
        c.setConnectTimeout(6000);
        c.setReadTimeout(8000);
        c.setRequestProperty("Accept", "application/vnd.github+json");
        int code = c.getResponseCode();
        JSONObject out = new JSONObject().put("current", installedVersion(ctx)).put("available", false);
        if (code == 404) return out;
        if (code >= 400) throw new Exception("Update Check fehlgeschlagen (" + code + ")");
        JSONObject r = new JSONObject(Govee.read(c.getInputStream()));
        int latest = Integer.parseInt(r.optString("tag_name", "v0").replaceAll("[^0-9]", "") + "0") / 10;
        String url = null;
        JSONArray assets = r.optJSONArray("assets");
        if (assets != null) for (int i = 0; i < assets.length(); i++) {
            JSONObject a = assets.getJSONObject(i);
            if (a.optString("name").endsWith(".apk")) url = a.optString("browser_download_url");
        }
        out.put("latest", latest).put("name", r.optString("name")).put("notes", r.optString("body")).put("url", url);
        out.put("available", url != null && latest > installedVersion(ctx));
        return out;
    }

    public static void install(Activity act, String url) throws Exception {
        if (Build.VERSION.SDK_INT >= 26 && !act.getPackageManager().canRequestPackageInstalls()) {
            act.startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.getPackageName())));
            throw new Exception("Bitte \"Aus dieser Quelle zulassen\" einschalten und nochmal auf Update tippen");
        }
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setInstanceFollowRedirects(true);
        c.setConnectTimeout(8000);
        c.setReadTimeout(30000);
        int code = c.getResponseCode();
        if (code >= 300 && code < 400) {
            c = (HttpURLConnection) new URL(c.getHeaderField("Location")).openConnection();
            code = c.getResponseCode();
        }
        if (code != 200) throw new Exception("Download fehlgeschlagen (" + code + ")");
        PackageInstaller pi = act.getPackageManager().getPackageInstaller();
        PackageInstaller.SessionParams p = new PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL);
        int id = pi.createSession(p);
        try (PackageInstaller.Session s = pi.openSession(id)) {
            try (InputStream in = c.getInputStream(); OutputStream o = s.openWrite("wanddash.apk", 0, -1)) {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
                s.fsync(o);
            }
            Intent i = new Intent(act, Receiver.class);
            int flags = PendingIntent.FLAG_UPDATE_CURRENT | (Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0);
            PendingIntent pend = PendingIntent.getBroadcast(act, id, i, flags);
            s.commit(pend.getIntentSender());
        }
    }

    public static class Receiver extends BroadcastReceiver {
        @Override public void onReceive(Context ctx, Intent intent) {
            int status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1);
            if (status == PackageInstaller.STATUS_PENDING_USER_ACTION) {
                Intent confirm = intent.getParcelableExtra(Intent.EXTRA_INTENT);
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    ctx.startActivity(confirm);
                }
            }
        }
    }
}
